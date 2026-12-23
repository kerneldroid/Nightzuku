"""Capture only verified Nightzuku screens on a fresh English-language AVD."""

import os
import re
import subprocess
import sys
import time
from pathlib import Path
from xml.etree import ElementTree as ET

PACKAGE = "kerneldroid.nightzuku"
DUMP = "/data/local/tmp/nightzuku-window.xml"


def adb(*args):
    return subprocess.check_output([os.getenv("ADB", "adb"), *map(str, args)], timeout=20)


def parse_ui(xml):
    """Index visible app labels and keep TV focus bounds, including parent surfaces."""
    labels = {}
    focus = None
    for node in ET.fromstring(xml).iter("node"):
        if node.get("package") != PACKAGE or node.get("enabled") == "false":
            continue
        match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
        if not match:
            continue
        left, top, right, bottom = map(int, match.groups())
        if right <= left or bottom <= top:
            continue
        if node.get("focused") == "true":
            focus = left, top, right, bottom
        for attr in ("text", "content-desc"):
            for label in node.get(attr, "").splitlines():
                labels[label.strip().casefold()] = ((left + right) // 2, (top + bottom) // 2)
    return labels, focus


def read_ui():
    # A failed dump can exit zero. Never read a previous window in that case.
    return parse_ui(adb("shell", f"rm -f {DUMP} && uiautomator dump {DUMP} >/dev/null && cat {DUMP}"))


def gesture(*args):
    adb("shell", "input", *args)
    time.sleep(0.4)


def wait_for(*required, scroll=False, dismiss=False, tv=False, relaunch=False):
    deadline = time.monotonic() + 75
    swipes = 0
    empty_polls = 0
    last_labels = []
    last_error = None
    while time.monotonic() < deadline:
        try:
            labels, focus = read_ui()
            last_labels = sorted(labels.keys())
            last_error = None
        except (ET.ParseError, subprocess.SubprocessError) as exc:
            last_error = str(exc)
            time.sleep(1)
            continue
        if dismiss and (button := labels.get("got it") or labels.get("close")):
            if tv:
                gesture("keyevent", "KEYCODE_DPAD_CENTER")
            else:
                gesture("tap", *button)
            continue
        if all(label in labels for label in required):
            coord = labels[required[0]]
            if scroll:
                sizes = re.findall(rb"(\d+)x(\d+)", adb("shell", "wm", "size"))
                if sizes and swipes < 10:
                    width, height = map(int, sizes[-1])
                    if coord[1] > height * 0.80:
                        gesture("swipe", width // 2, height * 3 // 4, width // 2, height // 3, 500)
                        swipes += 1
                        continue
            return coord, focus
        if not labels:
            empty_polls += 1
            if relaunch and empty_polls in (2, 5):
                adb("shell", "am", "start", "-n", f"{PACKAGE}/moe.shizuku.manager.MainActivity")
                time.sleep(1)
                continue
        else:
            empty_polls = 0
        if scroll and labels and swipes < 10:
            # The round display clips rows at the rim. Move less than half a page.
            sizes = re.findall(rb"(\d+)x(\d+)", adb("shell", "wm", "size"))
            if not sizes:
                raise RuntimeError("Cannot determine watch display size")
            width, height = map(int, sizes[-1])
            gesture("swipe", width // 2, height * 3 // 4, width // 2, height // 3, 500)
            swipes += 1
        else:
            time.sleep(1)
    detail = f"last_labels={last_labels[:25]}"
    if last_error:
        detail += f", last_error={last_error}"
    raise RuntimeError(f"Nightzuku did not show: {', '.join(required)} ({detail})")


def tv_settings():
    # TV surfaces activate on D-pad center, not necessarily on a pointer tap.
    for _ in range(8):
        (x, y), focus = wait_for("settings", tv=True)
        if not focus or x < focus[0]:
            key = "LEFT"
        elif x > focus[2]:
            key = "RIGHT"
        elif y < focus[1]:
            key = "UP"
        elif y > focus[3]:
            key = "DOWN"
        else:
            gesture("keyevent", "KEYCODE_DPAD_CENTER")
            return
        gesture("keyevent", "KEYCODE_DPAD_" + key)
    raise RuntimeError("TV focus did not reach Settings")


def shot(path):
    data = adb("exec-out", "screencap", "-p")
    if not data.startswith(b"\x89PNG\r\n\x1a\n") or not data.endswith(b"\x00\x00\x00\x00IEND\xaeB\x60\x82"):
        raise RuntimeError(f"Invalid or incomplete screenshot: {path.name}")
    path.write_bytes(data)
    print("Captured", path, flush=True)


def capture(screen, output):
    output.mkdir(exist_ok=True, parents=True)
    watch = screen == "wearos"
    tv = screen == "tv"
    running = "running" if watch else "nightzuku is running"
    authorized = "authorized 1 application"
    if watch:
        wait_for(running, scroll=True, dismiss=True, relaunch=True)
    else:
        wait_for(running, authorized, dismiss=True, tv=tv)
    shot(output / "main.png")

    if tv:
        tv_settings()
    else:
        apps = "apps" if watch else authorized
        gesture("tap", *wait_for(apps, scroll=watch, relaunch=watch)[0])
        wait_for("shizutest", scroll=watch, relaunch=watch)
        shot(output / "apps.png")
        gesture("keyevent", "KEYCODE_BACK")
        gesture("tap", *wait_for("settings", scroll=watch, relaunch=watch)[0])

    wait_for("startup", relaunch=watch)
    shot(output / "settings.png")
    if watch:
        gesture("tap", *wait_for("appearance and language", scroll=True, relaunch=True)[0])
        gesture("tap", *wait_for("dark theme", scroll=True, relaunch=True)[0])
        wait_for("always off", "always on", relaunch=True)
        shot(output / "dialog.png")


if __name__ == "__main__":
    capture(sys.argv[1], Path(sys.argv[2]))
