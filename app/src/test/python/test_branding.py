"""Static Android branding/resource checks; not a device or Compose UI test."""
import hashlib
import re
import struct
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2] / "main"
RES = ROOT / "res"
ANDROID = "{http://schemas.android.com/apk/res/android}"


def luminance(rgb):
    def linear(c):
        v = c / 255
        return v / 12.92 if v <= 0.04045 else ((v + 0.055) / 1.055) ** 2.4
    return sum(weight * linear(c) for weight, c in zip((0.2126, 0.7152, 0.0722), rgb))


def contrast(a, b):
    x, y = sorted((luminance(a), luminance(b)))
    return (y + 0.05) / (x + 0.05)


class BrandingChecks(unittest.TestCase):
    def test_launcher_name_and_icon_are_resource_backed(self):
        application = ET.parse(ROOT / "AndroidManifest.xml").find("application")
        self.assertEqual(application.attrib[ANDROID + "label"], "@string/app_name")
        self.assertEqual(application.attrib[ANDROID + "icon"], "@mipmap/ic_launcher")
        self.assertEqual(application.attrib[ANDROID + "roundIcon"], "@mipmap/ic_launcher")
        labels = ET.parse(RES / "values/strings.xml").findall("string")
        self.assertEqual(next(s.text for s in labels if s.attrib["name"] == "app_name"), "Ghostline")

    def test_adaptive_icon_has_named_layers(self):
        adaptive = ET.parse(RES / "mipmap-anydpi-v26/ic_launcher.xml").getroot()
        self.assertEqual(adaptive.tag, "adaptive-icon")
        self.assertEqual(adaptive.find("background").attrib[ANDROID + "drawable"], "@color/ghostline_icon_background")
        self.assertEqual(adaptive.find("foreground").attrib[ANDROID + "drawable"], "@drawable/icon_foreground")
        self.assertEqual(adaptive.find("monochrome").attrib[ANDROID + "drawable"], "@drawable/icon_monochrome")
        colors = ET.parse(RES / "values/colors.xml").findall("color")
        self.assertEqual(next(c.text for c in colors if c.attrib["name"] == "ghostline_icon_background"), "#000000")
        # Pin the exact approved resized cinematic art, not an unrelated source,
        # scratch preview, or stale vector. PNG headers also verify density geometry.
        for relative, size, sha256 in (
            ("drawable-xxxhdpi/icon_foreground.png", 432,
             "3cb1104d9f1139b20a69e5c3d80ec03a977dfda3d12968b36e9dea9d5360db68"),
            ("drawable-nodpi/icon.png", 224,
             "4275a7e3d5ce820b8bb30360ed0e4527aaf69653ee3fc9d468b4e00768526236"),
        ):
            with self.subTest(asset=relative):
                data = (RES / relative).read_bytes()
                self.assertEqual(data[:8], b"\x89PNG\r\n\x1a\n")
                self.assertEqual(data[12:16], b"IHDR")
                self.assertEqual(struct.unpack(">II", data[16:24]), (size, size))
                self.assertEqual(hashlib.sha256(data).hexdigest(), sha256)
                self.assertLess(len(data), 150_000)
        self.assertFalse((RES / "drawable/icon.xml").exists())
        self.assertFalse((RES / "drawable/icon_foreground.xml").exists())
        monochrome = ET.parse(RES / "drawable/icon_monochrome.xml").getroot()
        self.assertEqual(monochrome.tag, "vector")

    def test_dark_theme_contrast(self):
        theme = (ROOT / "java/dev/dell/rsv/GhostlineTheme.kt").read_text()
        colors = {}
        for key, hex_value in re.findall(r"^\s*(\w+)\s*=\s*Color\(0xFF([A-F0-9]{6})\)", theme, re.MULTILINE):
            colors[key] = tuple(bytes.fromhex(hex_value))
        for bg, fg in (("primary", "onPrimary"), ("primaryContainer", "onPrimaryContainer"),
                       ("background", "onBackground"), ("surface", "onSurface"),
                       ("surfaceVariant", "onSurfaceVariant"), ("error", "onError")):
            with self.subTest(background=bg, foreground=fg):
                self.assertIn(bg, colors)
                self.assertIn(fg, colors)
                self.assertGreaterEqual(contrast(colors[bg], colors[fg]), 4.5)

    def test_security_manifest_settings_preserved(self):
        manifest = ET.parse(ROOT / "AndroidManifest.xml").getroot()
        permissions = [p.attrib[ANDROID + "name"] for p in manifest.findall("uses-permission")]
        self.assertCountEqual(permissions, ["android.permission.INTERNET",
                                            "android.permission.WRITE_EXTERNAL_STORAGE",
                                            "android.permission.POST_NOTIFICATIONS",
                                            "android.permission.FOREGROUND_SERVICE",
                                            "android.permission.FOREGROUND_SERVICE_DATA_SYNC"])
        service = manifest.find("application/service")
        self.assertIsNotNone(service)
        self.assertEqual(service.attrib[ANDROID + "name"], ".BackgroundProgressService")
        self.assertEqual(service.attrib[ANDROID + "exported"], "false")
        self.assertEqual(service.attrib[ANDROID + "foregroundServiceType"], "dataSync")
        self.assertEqual(service.attrib[ANDROID + "stopWithTask"], "true")
        self.assertEqual(manifest.find("application").attrib[ANDROID + "allowBackup"], "false")


if __name__ == "__main__":
    unittest.main()
