#!/usr/bin/env python3
"""Run real Android lint in a disposable copy of tracked working files.

Run from a trusted checkout with JDK 17 and ANDROID_HOME set. Use --offline
with a populated Gradle cache. No signing credentials or device are needed.
The Git index selects the paths. The working tree supplies their contents.
Review and stage intentional deletions before running. Untracked files are excluded.
"""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ANDROID = Path(__file__).resolve().parents[1]
FIXTURE = "app/src/debug/res/layout/openrs_lint_policy_probe.xml"
LAYOUT = """<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent" android:layout_height="match_parent"
    android:orientation="vertical">
    <TextView android:id="@+id/lint_probe_one" android:text="Synthetic lint warning"
        android:layout_width="wrap_content" android:layout_height="wrap_content"/>
    <View android:id="@+id/lint_probe_two"
        android:layout_width="1dp" android:layout_height="1dp"/>
</LinearLayout>
"""


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ANDROID)


def relevant(path):
    return (path in {".github/workflows/ci.yml", ".github/workflows/nightly.yml",
                     "android/scripts/test-release-workflows.rb", "android/scripts/test-lint-policy.py"}
            or path.startswith(("android/gradle/", "android/buildSrc/", "android/gradlew"))
            or (path.startswith("android/") and
                (path.endswith((".gradle", ".gradle.kts", "/gradle.properties", ".toml"))
                 or ("lint" in Path(path).name.lower() and Path(path).suffix.lower() != ".md"))))


def copy_sources(root):
    for raw in git("ls-files", "-z", "--", ".").split(b"\0"):
        if not raw:
            continue
        path = Path(os.fsdecode(raw))
        src = ANDROID / path
        ordinary_path = src.resolve() == src and not src.is_symlink()
        if ordinary_path and not src.exists():
            raise SystemExit(
                f"Missing tracked Android file {str(Path('android') / path)!r}. "
                "Inspect the change. Restore the file if it should be present, "
                "or stage only that deletion if intentional, then rerun.")
        if not ordinary_path or not src.is_file():
            raise RuntimeError(f"Expected ordinary tracked file: {path}")
        if path.name in {"local.properties", "keystore.properties"} or path.suffix in {".jks", ".keystore"}:
            raise RuntimeError("Unexpected tracked local configuration or signing material")
        dest = root / path
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(src, dest)


def validate(report, code, output, duplicate):
    tree = ET.parse(report).getroot()
    issues = tree.findall("issue")
    errors = [i for i in issues if i.get("severity") in ("Fatal", "Error")]

    def here(issue):
        return any(Path(loc.get("file", "")).parts[-5:] == Path(FIXTURE).parts[-5:]
                   for loc in issue.findall("location"))

    warnings = [i for i in issues if i.get("id") == "HardcodedText" and
                i.get("severity") == "Warning" and here(i)]
    expected = [i for i in errors if i.get("id") == "DuplicateIds" and here(i)]
    print(f"exit {code}, fixture warnings {len(warnings)}, duplicate ID errors {len(expected)}, "
          f"total errors {len(errors)}", flush=True)
    if tree.tag != "issues" or not warnings or len(expected) != int(duplicate) or len(errors) != len(expected):
        raise RuntimeError("Unexpected lint report")
    if code != int(duplicate) or (duplicate and "Lint found errors" not in output):
        raise RuntimeError("Expected warnings to pass and the duplicate ID to fail lint")


def run(root, offline):
    probe = root / FIXTURE
    probe.parent.mkdir(parents=True, exist_ok=True)
    report = root / "app/build/reports/lint-results-debug.xml"
    cmd = ["bash", "gradlew", "lint", "--no-daemon", "--no-build-cache", "--console=plain"]
    if offline:
        cmd.append("--offline")
    env = os.environ.copy()
    for key in ("MAPS_API_KEY", "OPENWEATHER_API_KEY"):
        env.pop(key, None)
    with probe.open("x", encoding="utf-8") as f:
        f.write(LAYOUT)
    for duplicate in (False, True):
        print("Checking duplicate ID rejection" if duplicate else "Checking advisory warning", flush=True)
        if duplicate:
            probe.write_text(LAYOUT.replace("lint_probe_two", "lint_probe_one"), encoding="utf-8")
        report.unlink(missing_ok=True)
        result = subprocess.run(cmd, cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT)
        try:
            validate(report, result.returncode, result.stdout, duplicate)
        except (OSError, ET.ParseError, RuntimeError):
            print(result.stdout[-3000:])
            raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--pr", action="store_true", help="Filter against the merge commit's first parent")
    args = parser.parse_args()
    if args.pr:
        # Match repository paths even when Git defaults to paths relative to android/.
        changed = git("diff", "--no-relative", "--no-renames", "--name-only", "-z",
                      "HEAD^1", "HEAD", "--", ":/").split(b"\0")
        if not any(relevant(os.fsdecode(p)) for p in changed):
            print("No lint policy inputs changed. Ordinary lint runs separately.")
            return
    print("Checkout HEAD", git("rev-parse", "HEAD").decode().strip(), flush=True)
    with tempfile.TemporaryDirectory(prefix="openrs-lint-") as folder:
        root = Path(folder)
        copy_sources(root)
        run(root, args.offline)
    print("PASS  Real lint accepted the warning and rejected the duplicate ID. Temporary copy removed.")


if __name__ == "__main__":
    main()
