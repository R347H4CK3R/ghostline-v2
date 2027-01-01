"""Static Android branding/resource checks; not a device or Compose UI test."""
import re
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
        foreground = ET.parse(RES / "drawable/icon_foreground.xml").getroot()
        self.assertEqual((foreground.attrib[ANDROID + "viewportWidth"], foreground.attrib[ANDROID + "viewportHeight"]), ("108", "108"))
        colors = {p.attrib.get(ANDROID + "fillColor", "") for p in foreground.iter("path")}
        self.assertIn("#FFF4F2", colors)
        self.assertIn("#FF334F", colors)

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
                                            "android.permission.WRITE_EXTERNAL_STORAGE"])
        self.assertEqual(manifest.find("application").attrib[ANDROID + "allowBackup"], "false")


if __name__ == "__main__":
    unittest.main()
