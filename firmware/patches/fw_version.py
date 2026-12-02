"""The firmware version text and image name for one target, from OPENRS_FW_VERSIONS in apply_patches.py (one place).

    python3 firmware/patches/fw_version.py usb          → USB v1.62-rc.1
    python3 firmware/patches/fw_version.py usb --bin    → openrs-fw-usb_v1.62-rc.1
    python3 firmware/patches/fw_version.py usb --stamp  → +42.g1a2b3c4
    python3 firmware/patches/fw_version.py usb --full   → USB v1.62-rc.1+42.g1a2b3c4

build.sh names its output image from the release name, so the file name always matches the release, and builds the
firmware to report the full version: the release name plus the build stamp. The stamp is the number of commits since
the commit that set this target's release name in OPENRS_FW_VERSIONS, and the source commit (like `git describe`, with
no tag needed); ".dirty" when tracked files under firmware/ (release images aside) differ from that commit. It is empty
when git can't say: no git, not a repository, a shallow clone, or a release name no commit set.

OPENRS_FW_STAMP_REV (environment) names the commit to stamp when the checkout is not one anyone keeps: CI sets it to a
pull request's head while it builds GitHub's merge of that pull request into its base (build_stamp).
"""
import ast
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
APPLY_PATCHES = os.path.join(HERE, "apply_patches.py")

# What a build stamp may be. apply_patches.py refuses anything else: the text goes into a C string literal, and the app
# masks 10 or more hex digits in a row (LogText), which the "g" before the commit keeps from matching.
STAMP = re.compile(r"\+\d{1,5}\.g[0-9a-f]{7,10}(\.dirty)?")

# The app keeps the first 40 characters of the reply's version (SlcanConnection, LogText.sanitize); a longer one
# would show and export cut short.
MAX_REPORTED = 40


def reported(name, stamp):
    """The version the firmware reports: the release name, then the stamp. Refuses a stamp of any other form, or a
    result the app would cut."""
    if stamp and not STAMP.fullmatch(stamp):
        raise SystemExit(f"build stamp {stamp!r} is not of the form +N.g<commit>[.dirty]")
    full = name + stamp
    if len(full) > MAX_REPORTED:
        raise SystemExit(f"version {full!r} is longer than the {MAX_REPORTED} characters the app keeps")
    return full


def versions(path=APPLY_PATCHES):
    """OPENRS_FW_VERSIONS read from the source without importing (or running) apply_patches.py."""
    with open(path, encoding="utf-8") as f:
        tree = ast.parse(f.read())
    for node in tree.body:
        if isinstance(node, ast.Assign) and any(getattr(t, "id", None) == "OPENRS_FW_VERSIONS" for t in node.targets):
            return ast.literal_eval(node.value)
    raise SystemExit("OPENRS_FW_VERSIONS not found in apply_patches.py")


def bin_name(target, version):
    """'usb', 'USB v1.62-rc.1' → 'openrs-fw-usb_v1.62-rc.1'."""
    prefix = target.upper() + " v"
    if not version.startswith(prefix):
        raise SystemExit(f"version {version!r} does not start with {prefix!r}")
    return f"openrs-fw-{target}_v{version[len(prefix):]}"


def _git(repo, *args):
    return subprocess.run(["git", "-C", repo, *args], capture_output=True, text=True, check=True).stdout.strip()


def build_stamp(target, path=APPLY_PATCHES, rev=None):
    """'+42.g1a2b3c4' for the source [path] is in, or '' when git can't say (see the module text).

    [rev] names the commit the stamp is counted to and names, when what is checked out is not a commit anyone keeps:
    CI builds a pull request as GitHub's temporary merge of it into its base, and passes the pull request's head
    (OPENRS_FW_STAMP_REV in build.sh). The checked-out firmware sources are compared with [rev], so a merge that
    brought firmware changes the head lacks reads .dirty. None: the checked-out commit (HEAD). A [rev] the clone does
    not hold stops the build."""
    version = versions(path)[target]
    try:
        repo = os.path.dirname(os.path.realpath(path))
        top = _git(repo, "rev-parse", "--show-toplevel")
        if _git(top, "rev-parse", "--is-shallow-repository") != "false":
            return ""                                  # a shallow clone's first commit would read as the one that set it
    except (OSError, subprocess.CalledProcessError):
        return ""
    if rev:
        try:
            _git(top, "rev-parse", "--verify", "--quiet", rev + "^{commit}")
        except subprocess.CalledProcessError:
            raise SystemExit(f"build stamp: commit {rev!r} is not in this clone")
    else:
        rev = "HEAD"
    try:
        rel = os.path.relpath(os.path.realpath(path), os.path.realpath(top))
        base = _git(top, "log", "-1", "--format=%H", "-S", '"' + version + '"', rev, "--", rel)
        if not base:
            return ""
        count = _git(top, "rev-list", "--count", base + ".." + rev)
        sha = _git(top, "rev-parse", "--short=7", rev)
        firmware = os.path.dirname(os.path.dirname(rel)) or "."
        dirty = subprocess.run(
            ["git", "-C", top, "diff", "--quiet", rev, "--", firmware, ":(exclude)" + firmware + "/release"],
            capture_output=True).returncode != 0
    except (OSError, subprocess.CalledProcessError):
        return ""
    stamp = "+" + count + ".g" + sha + (".dirty" if dirty else "")
    reported(version, stamp)
    return stamp


if __name__ == "__main__":
    if len(sys.argv) < 2 or sys.argv[1] not in ("usb", "pro"):
        raise SystemExit("usage: fw_version.py usb|pro [--bin | --stamp | --full]")
    t = sys.argv[1]
    v = versions()[t]
    flags = sys.argv[2:]
    if "--bin" in flags:
        print(bin_name(t, v))
    elif "--stamp" in flags:
        print(build_stamp(t, rev=os.environ.get("OPENRS_FW_STAMP_REV") or None))
    elif "--full" in flags:
        print(reported(v, build_stamp(t, rev=os.environ.get("OPENRS_FW_STAMP_REV") or None)))
    else:
        print(v)
