"""The firmware version text and image name for one target, from OPENRS_FW_VERSIONS in apply_patches.py (one place).

    python3 firmware/patches/fw_version.py usb          → USB v1.62-rc.1
    python3 firmware/patches/fw_version.py usb --bin    → openrs-fw-usb_v1.62-rc.1

build.sh names its output image from this, so the file name always matches the version the firmware reports.
"""
import ast
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))


def versions(path=os.path.join(HERE, "apply_patches.py")):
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


if __name__ == "__main__":
    if len(sys.argv) < 2 or sys.argv[1] not in ("usb", "pro"):
        raise SystemExit("usage: fw_version.py usb|pro [--bin]")
    t = sys.argv[1]
    v = versions()[t]
    print(bin_name(t, v) if "--bin" in sys.argv[2:] else v)
