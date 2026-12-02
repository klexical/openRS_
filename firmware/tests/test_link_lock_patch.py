# Host test (#640): the patched config server registers the link-default check with focusrs, refuses car commands over
# REST while it reports a default, and the check itself flags each factory default. The check's C is cut from the
# patch text and compiled against a stub device_config; nothing is built for or flashed to an adapter.
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "patches"))
import apply_patches  # noqa: E402

FAKE_CONFIG_SERVER = r'''
#include "autopid.h"
const char device_config_default[] = "{\"ap_pass\":\"@meatpi#\",\"ble_pass\":\"123456\"}";
static httpd_handle_t config_server_init(void)
{
    httpd_register_uri_handler(server, &scan_available_pids_uri);
}
'''


def patched_config_server():
    tmp = tempfile.mkdtemp()
    try:
        os.makedirs(os.path.join(tmp, "main"))
        with open(os.path.join(tmp, "main", "config_server.c"), "w") as f:
            f.write(FAKE_CONFIG_SERVER)
        apply_patches.patch_config_server(tmp)
        with open(os.path.join(tmp, "main", "config_server.c")) as f:
            return f.read()
    finally:
        shutil.rmtree(tmp)


class LinkLockPatchTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.c = patched_config_server()

    def test_check_is_registered_with_focusrs(self):
        self.assertIn("frs_set_link_defaults_fn(openrs_link_defaults);", self.c)

    def test_rest_refuses_car_commands_while_locked(self):
        post = self.c[self.c.index("static esp_err_t frs_post_handler"):]
        lock = post.index("frs_car_commands_locked()")
        self.assertLess(lock, post.index("frs_set_drive_mode("), "lock check comes before any car command")
        self.assertIn('{\\"ok\\":false,\\"locked\\":true}', post)

    def test_rest_start_stop_is_a_locked_car_command(self):
        # #642: {"startStop":…} presses the 0x260 button, so the lock check names it and comes before the press
        post = self.c[self.c.index("static esp_err_t frs_post_handler"):]
        lock = post.index("frs_car_commands_locked()")
        self.assertIn('cJSON_GetObjectItem(root, "startStop")', post[:lock])
        self.assertLess(lock, post.index("frs_set_start_stop("))

    def test_check_flags_each_factory_default(self):
        defines = re.search(r"#define OPENRS_AP_PASS_DEFAULT.*?#define UPSTREAM_BLE_PIN_DEFAULT \d+", self.c, re.S).group(0)
        fn = re.search(r"static bool openrs_link_defaults\(void\)\n\{.*?\n\}", self.c, re.S).group(0)
        src = (
            "#include <stdbool.h>\n#include <stdlib.h>\n#include <string.h>\n#include <stdio.h>\n"
            "static struct { char ap_pass[65]; char ble_pass[17]; } device_config;\n"
            + defines + "\n" + fn + "\n"
            "static int t(const char *ap, const char *pin) { strcpy(device_config.ap_pass, ap);"
            " strcpy(device_config.ble_pass, pin); return openrs_link_defaults(); }\n"
            "int main(void) {\n"
            "  printf(\"%d%d%d%d%d%d%d%d\\n\",\n"
            "    t(OPENRS_AP_PASS_DEFAULT, \"482913\"), t(UPSTREAM_AP_PASS_DEFAULT, \"482913\"),\n"
            "    t(\"changed-wifi-pass\", \"123456\"), t(\"changed-wifi-pass\", \"0123456\"),\n"
            "    t(\"changed-wifi-pass\", \"\"), t(\"changed-wifi-pass\", \"0\"),\n"
            "    t(\"changed-wifi-pass\", \"1000000\"), t(\"changed-wifi-pass\", \"482913\"));\n"
            "  return 0; }\n")
        out_dir = tempfile.mkdtemp()
        try:
            c_path = os.path.join(out_dir, "check.c")
            with open(c_path, "w") as f:
                f.write(src)
            exe = os.path.join(out_dir, "check")
            subprocess.run(["cc", "-std=c99", "-Wall", "-Werror", c_path, "-o", exe], check=True)
            result = subprocess.run([exe], check=True, capture_output=True, text=True).stdout.strip()
        finally:
            shutil.rmtree(out_dir)
        # openRS_ AP default, upstream AP default, upstream PIN, the same PIN with a leading zero, an empty PIN, PIN 0,
        # a PIN above 999999: locked; both changed: unlocked
        self.assertEqual(result, "11111110")


if __name__ == "__main__":
    unittest.main()
