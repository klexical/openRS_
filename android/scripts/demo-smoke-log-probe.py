#!/usr/bin/env python3
"""Read-only logcat comparison for the separate smoke diagnostic. Never print log content."""
import re
import subprocess
import sys
import time
import uuid

PKG = "com.openrs.dash.debug"
# The bare command uses logcat's default format. On API 36 this is normally
# threadtime; also recognize brief/tag formats, not arbitrary text or headers.
RECORD = re.compile(
    rb"^(?:\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+\s+\d+\s+\d+\s+[VDIWEFAS]\s+[^:]+:"
    rb"|[VDIWEFAS][/ ][^:]+:)"
)

# A fixed, exact service marker written only after DemoMode.start makes the
# simulated scenario active. Match the PID in threadtime, not any raw text.
DEMO_MARKER = "Demo mode on (DRIVING) — adapter traffic stopped".encode()
DEMO_RECORD = re.compile(
    rb"^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+\s+([1-9]\d*)\s+\d+\s+I\s+CAN\s*:\s+"
    + re.escape(DEMO_MARKER) + rb"$"
)


def indicators(data):
    # Same four checks as demo-smoke.sh, including unowned Java fatal lines
    # from a truncated read (absence of a Process line isn't exculpatory).
    lines = data.decode("utf-8", "replace").splitlines()
    verifier = sum("Verifier rejected" in line for line in lines)
    anr = sum(f"ANR in {PKG}" in line for line in lines)
    signal = sum("Fatal signal" in line and PKG in line for line in lines)
    fatals = 0
    for i, line in enumerate(lines):
        if "FATAL EXCEPTION" not in line:
            continue
        own = True
        for following in lines[i + 1:i + 4]:
            if "FATAL EXCEPTION" in following:
                break
            match = re.search(r"AndroidRuntime: Process: ([^,]+)", following)
            if match:
                name = match.group(1)
                own = name == PKG or name.startswith(PKG + ":")
                break
        fatals += own
    return verifier, fatals, anr, signal


def read(label, args, limit, token=None, metadata=False, marker_pid=None):
    before = time.monotonic()
    try:
        result = subprocess.run(["adb", *args], capture_output=True, timeout=limit, check=False)
        status, stdout, stderr = result.returncode, result.stdout, result.stderr
    except subprocess.TimeoutExpired as exc:
        status, stdout, stderr = 124, exc.stdout or b"", exc.stderr or b""
    except OSError:
        status, stdout, stderr = 127, b"", b""
    ms = round((time.monotonic() - before) * 1000)
    raw_bytes = len(stdout)
    remote = "n/a"
    if token is not None:
        # The last exact footer is emitted only after remote logcat returns.
        # A host success on truncated output is not sufficient.
        lines = stdout.splitlines()
        prefix = token.encode() + b":"
        matches = [line for line in lines if line.startswith(prefix)]
        if len(matches) == 1 and matches[0] == lines[-1]:
            value = matches[0][len(prefix):]
            if value.isdigit() and int(value) <= 255:
                remote = int(value)
                stdout = b"\n".join(lines[:-1])
        if remote == "n/a":
            remote = "missing"
    records = sum(bool(RECORD.match(line)) for line in stdout.splitlines())
    # Even when a read fails or is incomplete, positive crash evidence must not
    # be discarded, and nothing from either stream may reach the public log.
    findings = tuple(a + b for a, b in zip(indicators(stdout), indicators(stderr)))
    usable = (
        status == 0 and records > 0 and (token is None or remote == 0)
    ) if not metadata else status == 0 and raw_bytes > 0
    print(
        f"Log probe {label}: exit={status} remote_exit={remote} elapsed_ms={ms} "
        f"stdout_bytes={raw_bytes} stderr_bytes={len(stderr)} records={records} "
        f"usable={'yes' if usable else 'no'} verifier={findings[0]} "
        f"java_fatal={findings[1]} anr={findings[2]} native_fatal={findings[3]}",
        flush=True,
    )
    if marker_pid is not None:
        # A complete tag-filtered read can legitimately have no records yet.
        # Footer proves remote completion; an error or ambiguous marker cannot
        # be turned into readiness by retrying.
        marker_lines = [line for line in stdout.splitlines() if DEMO_MARKER in line]
        matches = [DEMO_RECORD.fullmatch(line) for line in marker_lines]
        marker = (
            "absent" if not marker_lines else
            "matched" if len(matches) == 1 and matches[0] and
            int(matches[0].group(1)) == marker_pid else "wrong-or-ambiguous"
        )
        filtered_usable = status == 0 and remote == 0 and (
            records > 0 or all(not line or line in (
                b"--------- beginning of main", b"--------- switch to main"
            ) for line in stdout.splitlines())
        )
        print(
            f"Demo readiness marker: {'usable' if filtered_usable else 'unusable'} "
            f"marker={marker}", flush=True
        )
        return filtered_usable, any(findings), marker
    return usable, any(findings)


def readiness(limit, pid):
    # Observe only the fresh interval (the caller cleared the logs before
    # starting the app). A shell-generated footer must prove completion.
    # Never use the marker as a substitute for a full crash-evidence read.
    token = "OPENRS_DEMO_READY_" + uuid.uuid4().hex
    command = "logcat -d -b main -v threadtime -s CAN:I"
    remote = f'{command}; rc=$?; printf "\\n%s:%d\\n" {token} "$rc"; exit "$rc"'
    ok, positive, marker = read(
        "demo-ready/marker", ["shell", "-T", remote], limit, token=token, marker_pid=pid
    )
    if positive:
        return 1
    # Scan complete main/system/crash evidence even on an absent or unusable
    # marker. This read is separate from the original cold and TRIP probes.
    token = "OPENRS_DEMO_READY_" + uuid.uuid4().hex
    command = "logcat -d -b main,system,crash -v threadtime"
    remote = f'{command}; rc=$?; printf "\\n%s:%d\\n" {token} "$rc"; exit "$rc"'
    clean, positive = read("demo-ready/crash", ["shell", "-T", remote], limit, token=token)
    if not ok or not clean or positive or marker == "wrong-or-ambiguous":
        return 1
    return 0 if marker == "matched" else 2


def main():
    if len(sys.argv) == 4 and sys.argv[1] == "demo-ready":
        try:
            limit = float(sys.argv[2])
            pid = int(sys.argv[3])
            if not 0 < limit <= 10 or not re.fullmatch(r"[1-9]\d*", sys.argv[3]):
                raise ValueError
        except ValueError:
            print("Invalid demo readiness timeout or process identity")
            return 1
        return readiness(limit, pid)
    if len(sys.argv) != 3 or sys.argv[1] not in ("cold-start", "pre-trip-frames", "post-trip-frames"):
        print("Usage: demo-smoke-log-probe.py <cold-start|pre-trip-frames|post-trip-frames> <timeout seconds>")
        return 2
    try:
        limit = float(sys.argv[2])
        if not 0 < limit <= 120:
            raise ValueError
    except ValueError:
        print("Invalid log probe timeout (must be 0 < seconds <= 120)")
        return 2
    phase = sys.argv[1]
    # These two reads are consecutive, in the observed failure/fallback order.
    # No retry changes an audit result, and no buffers are cleared here.
    bare, positive = read(phase + "/bare", ["logcat", "-d"], limit)
    if positive:
        return 1
    if phase == "cold-start":
        # Same bare read at cold-start as ordinary smoke, but privately scan even
        # a partial failure and never print the usual crash-line fallback.
        return 0 if bare else 2
    explicit, positive = read(phase + "/explicit", ["logcat", "-d", "-b", "main,system,crash"], limit)
    if positive:
        return 1
    # On an unsuccessful direct read, a separately identified shell invocation
    # of that command helps distinguish a remote exit from transport loss.
    # This is another timed observation, not a recovery of a failed snapshot.
    for name, ok, command in (
        ("bare", bare, "logcat -d"),
        ("explicit", explicit, "logcat -d -b main,system,crash"),
    ):
        if not ok:
            token = "OPENRS_LOG_PROBE_" + uuid.uuid4().hex
            remote = f'{command}; rc=$?; printf "\\n%s:%d\\n" {token} "$rc"; exit "$rc"'
            _, positive = read(
                phase + "/" + name + "-remote", ["shell", "-T", remote], limit, token=token
            )
            if positive:
                return 1
    # Default buffers can include kernel on some images. Report accessibility
    # rather than infer that the explicit set has equivalent scope or that an
    # empty individual buffer is a failed audit. Size queries are read-only.
    for buffer in ("main", "system", "crash", "kernel"):
        _, positive = read(
            phase + "/size-" + buffer, ["logcat", "-g", "-b", buffer], min(limit, 10), metadata=True
        )
        if positive:
            return 1
    _, positive = read(phase + "/kernel", ["logcat", "-d", "-b", "kernel"], limit)
    if positive:
        return 1
    result = (
        "both-usable" if bare and explicit else
        "explicit-only-usable" if explicit else
        "bare-only-usable" if bare else "neither-usable"
    )
    print(f"Log probe {phase}: comparison={result}; diagnostic only, no smoke clearance", flush=True)
    return 0 if bare or explicit else 2


if __name__ == "__main__":
    sys.exit(main())
