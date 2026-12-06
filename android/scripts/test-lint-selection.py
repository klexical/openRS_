"""Exercise the PR selector on shallow merge checkouts without an Android SDK."""
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest


class SelectionTest(unittest.TestCase):
    def test_single_path_merges(self):
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "source"
            scripts = source / "android/scripts"
            scripts.mkdir(parents=True)
            shutil.copy(Path(__file__).with_name("test-lint-policy.py"), scripts)
            # A selected probe must reach Gradle and reject the missing XML report.
            (source / "android/gradlew").write_text("echo reached-fixture-gradle\nexit 47\n")

            def git(*args, cwd=source):
                subprocess.run(["git", "-c", "user.name=Fixture", "-c",
                                "user.email=test@example.invalid", "-c", "commit.gpgSign=false",
                                "-c", "core.hooksPath=/dev/null", *args], cwd=cwd, check=True)

            git("init", "-q", "-b", "base")
            git("add", "-f", "android")
            git("commit", "-qm", "base")
            cases = {
                "README.md": False,
                "android/changelog.d/fixed/21-android-lint.md": False,
                "android/app/build.gradle.kts": True,
                "android/app/lint.xml": True,
                ".github/workflows/ci.yml": True,
                ".github/workflows/nightly.yml": True,
            }
            for n, (name, selected) in enumerate(cases.items()):
                git("checkout", "-qb", f"topic{n}", "base")
                path = source / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("fixture\n")
                git("add", "-f", name)
                git("commit", "-qm", "single change")
                git("checkout", "-qb", f"merge{n}", "base")
                git("merge", "--no-ff", "-qm", "merge", f"topic{n}")
                checkout = Path(tmp) / str(n)
                git("clone", "-q", "--depth=2", source.as_uri(), str(checkout))
                for relative in ("false", "true"):
                    with self.subTest(path=name, relative=relative):
                        git("config", "diff.relative", relative, cwd=checkout)
                        result = subprocess.run(
                            [sys.executable, "-I", "scripts/test-lint-policy.py", "--pr"],
                            cwd=checkout / "android", text=True, capture_output=True)
                        if selected:
                            self.assertIn("reached-fixture-gradle", result.stdout, result.stderr)
                            self.assertNotEqual(result.returncode, 0)
                        else:
                            self.assertEqual(result.returncode, 0, result.stderr)
                            self.assertIn("No lint policy inputs changed", result.stdout)


if __name__ == "__main__":
    unittest.main()
