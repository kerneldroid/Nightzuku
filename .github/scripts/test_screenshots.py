"""Replay ADB responses without a device, SDK or writable repository."""

import base64
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from xml.etree import ElementTree as ET

import screenshots as ui

PNG = base64.b64decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII="
)
RUNNING = "Nightzuku is running"
GRANTED = "Authorized 1 application"


def window(*titles, description="", focus=None, package=ui.PACKAGE):
    root = ET.Element("hierarchy")
    for y, title in enumerate(titles, start=1):
        ET.SubElement(root, "node", package=package, text=title, bounds=f"[10,{y*40}][110,{y*40+40}]")
    if description:
        ET.SubElement(root, "node", package=package, bounds="[100,0][140,40]", **{"content-desc": description})
    if focus:
        ET.SubElement(root, "node", package=package, bounds=focus, focused="true")
    return ET.tostring(root)


class ScreenshotTest(unittest.TestCase):
    def replay(self, screen, windows, expected):
        frames = iter(windows)
        gestures = []

        def adb(*args):
            if args == ("exec-out", "screencap", "-p"):
                return PNG
            if args == ("shell", "wm", "size"):
                return b"Physical size: 384x384\nOverride size: 360x360"
            if args[:2] == ("shell", "input"):
                gestures.append(args[2:])
            elif args[0] == "shell" and "uiautomator dump" in args[1]:
                return next(frames)
            else:
                self.fail(f"Unexpected ADB command: {args}")

        with tempfile.TemporaryDirectory() as folder, patch.object(ui, "adb", adb), patch("time.sleep"):
            ui.capture(screen, Path(folder))
            self.assertEqual({p.name for p in Path(folder).iterdir()}, expected)
        self.assertIsNone(next(frames, None))
        return gestures

    def test_phone_uses_icon_description_and_recovers_from_transient_dump(self):
        gestures = self.replay("phone", [
            b"", window("Got it"), window(RUNNING, GRANTED), window(GRANTED),
            window("ShizuTest"), window(description="Settings"), window("Startup")
        ], {"main.png", "apps.png", "settings.png"})
        self.assertEqual(gestures[-2:], [("keyevent", "KEYCODE_BACK"), ("tap", 120, 20)])

    def test_watch_scrolls_to_theme_and_requires_dialog(self):
        gestures = self.replay("wearos", [
            window("Running"), window("Apps"), window("ShizuTest"),
            window("Settings"), window("Startup"), window("Appearance and language"),
            window("Language"), window("Dark theme"),
            window("Always on", "Always off")
        ], {"main.png", "apps.png", "settings.png", "dialog.png"})
        self.assertIn(("swipe", 180, 270, 180, 120, 500), gestures)

    def test_tv_uses_dpad_and_uppercase_header(self):
        gestures = self.replay("tv", [
            window("Got it"), window(RUNNING, GRANTED), window("Settings", focus="[200,0][400,150]"),
            window("Settings", focus="[0,0][120,35]"), window("Settings", focus="[0,40][120,80]"),
            window("STARTUP")
        ], {"main.png", "settings.png"})
        self.assertEqual(
            gestures,
            [("keyevent", "KEYCODE_DPAD_" + key) for key in ("CENTER", "LEFT", "DOWN", "CENTER")]
        )

    def test_wrong_app_or_missing_row_fails_closed(self):
        with patch.object(ui, "adb", return_value=window("ShizuTest", package="other.app")), \
                patch("time.monotonic", side_effect=[0, 1, 80]), patch("time.sleep"):
            with self.assertRaisesRegex(RuntimeError, "shizutest"):
                ui.wait_for("shizutest")

    def test_incomplete_capture_is_not_written(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(ui, "adb", return_value=PNG[:-4]):
            target = Path(folder) / "main.png"
            with self.assertRaisesRegex(RuntimeError, "incomplete"):
                ui.shot(target)
            self.assertFalse(target.exists())
