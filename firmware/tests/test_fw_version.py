# Host test: build.sh's image name comes from the version the firmware reports (patches/fw_version.py).
import os
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "patches"))
import fw_version  # noqa: E402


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


if __name__ == "__main__":
    unittest.main()
