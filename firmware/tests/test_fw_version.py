# Host test: build.sh's image name comes from the release name, and the firmware reports the release name plus the build
# stamp (patches/fw_version.py). The stamp tests build throwaway git repositories; nothing is built for an adapter.
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "patches"))
import fw_version  # noqa: E402
import apply_patches  # noqa: E402

SOURCE = 'OPENRS_FW_VERSIONS = {{\n    "usb": "{usb}",\n    "pro": "PRO v1.4-rc.1",\n}}\n'
SLCAN_C = "char* slcan_parse_str(uint8_t *buf, uint8_t len, twai_message_t *frame, QueueHandle_t *q)\n{\n    return 0;\n}\n"


def git(repo, *args):
    return subprocess.run(["git", "-C", repo, "-c", "user.name=t", "-c", "user.email=t@example.invalid",
                           "-c", "commit.gpgsign=false", *args],
                          capture_output=True, text=True, check=True).stdout.strip()


class Repo:
    """A repository shaped like this one: firmware/patches/apply_patches.py holds the release names."""

    def __init__(self):
        self.top = tempfile.mkdtemp()
        git(self.top, "init", "-q")
        self.path = os.path.join(self.top, "firmware", "patches", "apply_patches.py")
        os.makedirs(os.path.dirname(self.path))
        os.makedirs(os.path.join(self.top, "firmware", "release"))
        os.makedirs(os.path.join(self.top, "android"))

    def write(self, rel, text):
        with open(os.path.join(self.top, rel), "w") as f:
            f.write(text)

    def commit(self, rel, text, msg="c"):
        self.write(rel, text)
        git(self.top, "add", "-A")
        git(self.top, "commit", "-q", "-m", msg)
        return git(self.top, "rev-parse", "--short=7", "HEAD")

    def set_release(self, usb):
        return self.commit("firmware/patches/apply_patches.py", SOURCE.format(usb=usb))

    def close(self):
        shutil.rmtree(self.top)


class FwVersionTest(unittest.TestCase):
    def test_reads_both_targets(self):
        v = fw_version.versions()
        self.assertTrue(v["usb"].startswith("USB v"))
        self.assertTrue(v["pro"].startswith("PRO v"))

    def test_bin_name_matches_the_reported_version(self):
        self.assertEqual(fw_version.bin_name("usb", "USB v1.62-rc.1"), "openrs-fw-usb_v1.62-rc.1")
        self.assertEqual(fw_version.bin_name("pro", "PRO v1.3"), "openrs-fw-pro_v1.3")

    def test_current_names_follow_the_source(self):
        v = fw_version.versions()
        self.assertEqual(fw_version.bin_name("usb", v["usb"]), "openrs-fw-usb_v" + v["usb"][len("USB v"):])

    def test_wrong_prefix_is_refused(self):
        with self.assertRaises(SystemExit):
            fw_version.bin_name("usb", "PRO v1.3")


class BuildStampTest(unittest.TestCase):
    def setUp(self):
        self.repo = Repo()
        self.addCleanup(self.repo.close)
        self.repo.commit("android/a.txt", "before")
        self.repo.set_release("USB v1.0")

    def stamp(self, target="usb"):
        return fw_version.build_stamp(target, path=self.repo.path)

    def test_counts_commits_since_the_release_name_was_set(self):
        sha = self.repo.set_release("USB v1.63-rc.1")
        self.assertEqual(self.stamp(), "+0.g" + sha)
        self.repo.commit("android/a.txt", "one")
        sha = self.repo.commit("firmware/b.txt", "two")
        self.assertEqual(self.stamp(), "+2.g" + sha)

    def test_a_new_release_name_starts_the_count_again(self):
        self.repo.set_release("USB v1.63-rc.1")
        self.repo.commit("android/a.txt", "one")
        sha = self.repo.set_release("USB v1.63-rc.2")
        self.assertEqual(self.stamp(), "+0.g" + sha)

    def test_moving_the_line_without_changing_the_name_keeps_the_count(self):
        set_at = self.repo.set_release("USB v1.63-rc.1")
        sha = self.repo.commit("firmware/patches/apply_patches.py",
                               "# moved\n" + SOURCE.format(usb="USB v1.63-rc.1"))
        self.assertEqual(self.stamp(), "+1.g" + sha)
        self.assertNotEqual(set_at, sha)

    def test_each_target_counts_from_its_own_name(self):
        # PRO's name was set in the first release commit (setUp), USB's again afterwards
        self.repo.commit("android/a.txt", "one")
        sha = self.repo.set_release("USB v2.0")
        self.assertEqual(self.stamp("usb"), "+0.g" + sha)
        self.assertEqual(self.stamp("pro"), "+2.g" + sha)

    def test_changed_firmware_source_is_dirty(self):
        sha = self.repo.set_release("USB v1.63-rc.1")
        self.repo.write("firmware/patches/apply_patches.py", "# edit\n" + SOURCE.format(usb="USB v1.63-rc.1"))
        self.assertEqual(self.stamp(), "+0.g" + sha + ".dirty")

    def test_release_images_and_other_folders_are_not_dirt(self):
        self.repo.commit("firmware/release/BUILD_MANIFEST_usb.json", "{}")
        sha = self.repo.set_release("USB v1.63-rc.1")
        self.repo.write("firmware/release/BUILD_MANIFEST_usb.json", '{"rebuilt": true}')
        self.repo.write("android/a.txt", "edited")
        self.assertEqual(self.stamp(), "+0.g" + sha)

    def test_a_shallow_clone_has_no_stamp(self):
        self.repo.set_release("USB v1.63-rc.1")
        self.repo.commit("android/a.txt", "one")
        clone = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, clone)
        subprocess.run(["git", "clone", "-q", "--depth", "1", "file://" + self.repo.top, clone + "/r"], check=True,
                       capture_output=True)
        self.assertEqual(fw_version.build_stamp("usb", path=os.path.join(clone, "r", "firmware", "patches",
                                                                         "apply_patches.py")), "")

    def test_no_repository_has_no_stamp(self):
        loose = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, loose)
        path = os.path.join(loose, "apply_patches.py")
        with open(path, "w") as f:
            f.write(SOURCE.format(usb="USB v1.63-rc.1"))
        self.assertEqual(fw_version.build_stamp("usb", path=path), "")

    def test_a_name_no_commit_set_has_no_stamp(self):
        self.repo.write("firmware/patches/apply_patches.py", SOURCE.format(usb="USB v9.9"))
        self.assertEqual(self.stamp(), "")


class MergeBuildStampTest(unittest.TestCase):
    """CI builds a pull request as GitHub's merge of it into the base, a commit that is never pushed. The stamp then
    names the pull request's head (OPENRS_FW_STAMP_REV), and is .dirty when the merge brought firmware sources the head
    does not have."""

    def setUp(self):
        self.repo = Repo()
        self.addCleanup(self.repo.close)
        self.repo.set_release("USB v1.63-rc.1")
        git(self.repo.top, "branch", "-M", "base")
        git(self.repo.top, "checkout", "-q", "-b", "pr")
        self.head = self.repo.commit("firmware/pr.txt", "the change")
        self.head_full = git(self.repo.top, "rev-parse", "HEAD")
        git(self.repo.top, "checkout", "-q", "base")

    def merge(self):
        git(self.repo.top, "merge", "-q", "--no-ff", "-m", "merge", "pr")
        return git(self.repo.top, "rev-parse", "--short=7", "HEAD")

    def stamp(self, rev):
        return fw_version.build_stamp("usb", path=self.repo.path, rev=rev)

    def test_base_unchanged_names_the_head_cleanly(self):
        merged = self.merge()
        self.assertEqual(self.stamp(self.head_full), "+1.g" + self.head)
        self.assertNotEqual(merged, self.head)

    def test_base_moved_outside_firmware_is_still_clean(self):
        self.repo.commit("android/a.txt", "staging moved")
        self.merge()
        self.assertEqual(self.stamp(self.head_full), "+1.g" + self.head)

    def test_base_moved_inside_firmware_is_dirty(self):
        self.repo.commit("firmware/other.txt", "staging firmware change")
        self.merge()
        self.assertEqual(self.stamp(self.head_full), "+1.g" + self.head + ".dirty")

    def test_no_rev_names_the_checked_out_commit(self):
        merged = self.merge()
        self.assertEqual(self.stamp(None), "+2.g" + merged)

    def test_a_rev_not_in_the_clone_fails_the_build(self):
        self.merge()
        with self.assertRaises(SystemExit):
            self.stamp("0123456789abcdef0123456789abcdef01234567")


class ReportedVersionTest(unittest.TestCase):
    def test_release_name_then_stamp(self):
        name = fw_version.versions()["usb"]
        self.assertEqual(apply_patches.reported_version("usb", "+42.g1a2b3c4"), name + "+42.g1a2b3c4")
        self.assertEqual(apply_patches.reported_version("pro", "+42.g1a2b3c4.dirty"),
                         fw_version.versions()["pro"] + "+42.g1a2b3c4.dirty")

    def test_no_stamp_is_the_release_name(self):
        self.assertEqual(apply_patches.reported_version("usb", ""), fw_version.versions()["usb"])

    def test_anything_else_is_refused(self):
        for bad in ('+1.g1a2b3c4"; x', "+1.gXYZ1234", "1.g1a2b3c4", "+1.g1a2b3c4\r\nOPENRS:", "+1.g123",
                    "+1.g1a2b3c4d5e6", "+123456.g1a2b3c4"):
            with self.assertRaises(SystemExit, msg=bad):
                apply_patches.reported_version("usb", bad)

    def test_the_longest_stamp_fits_the_app_with_both_release_names(self):
        longest = "+99999.g1a2b3c4d5e.dirty"
        self.assertTrue(fw_version.STAMP.fullmatch(longest))
        for target in ("usb", "pro"):
            self.assertLessEqual(len(apply_patches.reported_version(target, longest)), fw_version.MAX_REPORTED)

    def test_a_version_the_app_would_cut_is_refused(self):
        with self.assertRaises(SystemExit):
            fw_version.reported("USB v1.63-rc.1-a-very-long-name", "+99999.g1a2b3c4d5e.dirty")

    def test_the_probe_reply_carries_the_full_version(self):
        # The OPENRS? reply is built from OPENRS_FW_VERSION when the SLCAN probe is patched in
        tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, tmp)
        os.makedirs(os.path.join(tmp, "main"))
        with open(os.path.join(tmp, "main", "slcan.c"), "w") as f:
            f.write(SLCAN_C)
        saved = apply_patches.OPENRS_FW_VERSION
        self.addCleanup(setattr, apply_patches, "OPENRS_FW_VERSION", saved)
        apply_patches.OPENRS_FW_VERSION = apply_patches.reported_version("usb", "+42.g1a2b3c4")
        apply_patches.patch_slcan_probe(tmp)
        with open(os.path.join(tmp, "main", "slcan.c")) as f:
            c = f.read()
        self.assertIn('"OPENRS:' + fw_version.versions()["usb"] + '+42.g1a2b3c4\\r\\n"', c)


if __name__ == "__main__":
    unittest.main()
