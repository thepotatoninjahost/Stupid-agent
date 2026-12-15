#!/usr/bin/env python3
"""ADB/uiautomator driver for Vorv's real signed APK on the API 34 emulator.

Usage examples:
  python3 tools/emulator/vorv_emu.py status
  python3 tools/emulator/vorv_emu.py shot 00-setup/01-first-screen
  python3 tools/emulator/vorv_emu.py tap "Setup"
  python3 tools/emulator/vorv_emu.py scroll_to "Clear ALL data"
  python3 tools/emulator/vorv_emu.py mode http_401
"""
import json
import os
import re
import shlex
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ADB = os.environ.get("ADB", "/tmp/tools/sdk/platform-tools/adb")
SHOTS = ROOT / "dist" / "screenshots"
MODE_FILE = os.environ.get("FAKE_MODE_FILE", "/tmp/fake_openai_mode.json")
LOG = ROOT / "dist" / "screenshots" / "pass-log.txt"
BOUNDS_RE = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")


def sh(args, timeout=30, binary=False):
    p = subprocess.run([ADB] + args, capture_output=True, timeout=timeout)
    if binary:
        return p.stdout
    return p.stdout.decode("utf-8", "replace") + p.stderr.decode("utf-8", "replace")


def note(text):
    LOG.parent.mkdir(parents=True, exist_ok=True)
    with open(LOG, "a", encoding="utf-8") as f:
        f.write(time.strftime("%H:%M:%S ") + str(text) + "\n")


def dump():
    sh(["shell", "uiautomator", "dump", "/sdcard/window.xml"], timeout=40)
    xml = sh(["shell", "cat", "/sdcard/window.xml"], timeout=20)
    try:
        return ET.fromstring(xml)
    except Exception:
        start = xml.find("<?xml")
        return ET.fromstring(xml[start:] if start >= 0 else xml)


def nodes():
    for n in dump().iter("node"):
        a = n.attrib
        yield a.get("text", ""), a.get("content-desc", ""), a.get("bounds", ""), a.get("class", "")


def texts():
    return [t or d for t, d, _, _ in nodes() if t or d]


def parse_bounds(b):
    m = BOUNDS_RE.match(b or "")
    return tuple(map(int, m.groups())) if m else None


def find(needle, exact=False, scroll=False, tries=8):
    for attempt in range(tries if scroll else 1):
        for t, d, b, c in nodes():
            for s in (t, d):
                if (s == needle if exact else needle.lower() in s.lower()):
                    pb = parse_bounds(b)
                    if pb:
                        return t, d, b, pb
        if scroll and attempt < tries - 1:
            sh(["shell", "input", "swipe", "540", "1700", "540", "600", "300"])
            time.sleep(0.35)
    return None


def tap(needle, exact=False, wait=0.6, scroll=False, optional=False):
    hit = find(needle, exact=exact, scroll=scroll)
    if not hit:
        if optional:
            return False
        raise RuntimeError("NOT FOUND: " + needle)
    x1, y1, x2, y2 = hit[3]
    x, y = (x1 + x2) // 2, (y1 + y2) // 2
    sh(["shell", "input", "tap", str(x), str(y)])
    note(f"TAP {needle!r} at {x},{y}")
    time.sleep(wait)
    return True


def tap_bounds(b, wait=0.6):
    x1, y1, x2, y2 = b
    x, y = (x1 + x2) // 2, (y1 + y2) // 2
    sh(["shell", "input", "tap", str(x), str(y)])
    time.sleep(wait)


def type_text(text, wait=0.5):
    escaped = text.replace(" ", "%s")
    sh(["shell", "input text " + shlex.quote(escaped)])
    time.sleep(wait)


def clear_field(times=3):
    # Ctrl+A selects all, then DEL clears the selected text. This handles long values.
    sh(["shell", "input", "keycombination", "113", "29"])
    time.sleep(0.15)
    sh(["shell", "input", "keyevent", "KEYCODE_DEL"])
    time.sleep(0.15)


def back(wait=0.5):
    sh(["shell", "input keyevent", "KEYCODE_BACK"])
    time.sleep(wait)


def enter(wait=0.5):
    sh(["shell", "input keyevent", "KEYCODE_ENTER"])
    time.sleep(wait)


def key(code, wait=0.4):
    sh(["shell", "input keyevent", code])
    time.sleep(wait)


def swipe_up(wait=0.4):
    sh(["shell", "input", "swipe", "540", "1700", "540", "500", "300"])
    time.sleep(wait)


def swipe_down(wait=0.4):
    sh(["shell", "input", "swipe", "540", "600", "540", "1700", "300"])
    time.sleep(wait)


def scroll_to(needle, exact=False, tries=10):
    return find(needle, exact=exact, scroll=True, tries=tries)


def shot(name):
    p = SHOTS / (name if name.endswith(".png") else name + ".png")
    p.parent.mkdir(parents=True, exist_ok=True)
    data = sh(["exec-out", "screencap", "-p"], binary=True, timeout=40)
    p.write_bytes(data)
    note(f"SHOT {p.relative_to(ROOT)}")
    return str(p.relative_to(ROOT))


def set_mode(mode, **extra):
    cfg = {"mode": mode}
    cfg.update(extra)
    Path(MODE_FILE).write_text(json.dumps(cfg), encoding="utf-8")
    note(f"MODE {cfg}")
    time.sleep(0.15)


def wait_text(needle, timeout=25, exact=False):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if find(needle, exact=exact):
            return True
        time.sleep(0.5)
    return False


def wait_gone(needle, timeout=25):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if not find(needle):
            return True
        time.sleep(0.5)
    return False


def launch(fresh=False):
    if fresh:
        sh(["shell", "am", "force-stop", "host.vorv"])
        time.sleep(0.4)
    sh(["shell", "am", "start", "-n", "host.vorv/.MainActivity"])
    time.sleep(2.0)


def reset_app(clear=True, grant_notifications=True):
    sh(["shell", "am", "force-stop", "host.vorv"])
    if clear:
        sh(["shell", "pm", "clear", "host.vorv"])
        time.sleep(0.5)
    sh(["shell", "pm", "grant", "host.vorv", "android.permission.POST_NOTIFICATIONS"])
    launch()
    time.sleep(2.0)


def tap_tab(label, wait=0.8):
    # Bottom tab labels are exact, short text nodes.
    hit = find(label, exact=True)
    if not hit:
        hit = find(label)
    if not hit:
        raise RuntimeError("TAB NOT FOUND: " + label)
    x1, y1, x2, y2 = hit[3]
    sh(["shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2)])
    time.sleep(wait)


def send_message(text, wait=0.8):
    field = find("Message Vorv…") or find("Message Vorv...")
    if not field:
        raise RuntimeError("chat composer not found")
    x1, y1, x2, y2 = field[3]
    sh(["shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2)])
    time.sleep(0.3)
    type_text(text)
    hit = find("Send", exact=True) or find("Send")
    if not hit:
        # content-desc node may be the FilledIconButton itself
        raise RuntimeError("send button not found")
    x1, y1, x2, y2 = hit[3]
    sh(["shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2)])
    time.sleep(wait)


def set_field(placeholder, value, wait=0.4, bounds=None):
    hit = find(placeholder)
    if bounds is not None:
        x1, y1, x2, y2 = bounds
    elif hit:
        x1, y1, x2, y2 = hit[3]
    else:
        raise RuntimeError("FIELD NOT FOUND: " + placeholder)
    sh(["shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2)])
    time.sleep(0.3)
    clear_field()
    type_text(value)
    time.sleep(wait)
    back(0.3)


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else "texts"
    args = sys.argv[2:]
    if cmd == "texts":
        for t in texts():
            print(repr(t))
    elif cmd == "shot":
        print(shot(args[0]))
    elif cmd == "tap":
        tap(args[0], scroll=False)
    elif cmd == "tapq":
        tap(" ".join(args), scroll=False)
    elif cmd == "scroll_to":
        print(scroll_to(" ".join(args)))
    elif cmd == "mode":
        set_mode(args[0])
    elif cmd == "reset":
        reset_app()
    elif cmd == "launch":
        launch(fresh=True)
    elif cmd == "status":
        print(sh(["shell", "dumpsys", "activity", "activities"]).split("mResumedActivity")[-1][:300])
        for t in texts()[:30]:
            print(repr(t))
    else:
        raise SystemExit("unknown command " + cmd)
