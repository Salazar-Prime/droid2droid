#!/usr/bin/env python3
"""Screen helper for emulator.sh. Usage: emulator_ui.py SERIAL COMMAND [ARGUMENT...]

  tap TEXT         tap the item with that text or description, scrolling down to find it
  tap-picture OTHER TEXT
                   find TEXT on emulator OTHER's own screen and tap that spot of its
                   picture in the mirror
  shows TEXT       succeed if an item with that text or description is on screen
  size             print the size of the main screen as it is turned now, e.g. 1080x2400
  field N TEXT     type TEXT into the Nth text field (from 0)
  has-text         succeed if any text is on screen (the mirror shows text only in its status)
  colours          print how many different colours the middle of the screen shows
"""
import re
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

serial, command, arguments = sys.argv[1], sys.argv[2], sys.argv[3:]
# The mirror's description of its picture (the "picture" string of the app).
PICTURE = "the other phone's screen"


def adb(*args, binary=False, device=None):
    result = subprocess.run(["adb", "-s", device or serial, *args], capture_output=True, text=not binary)
    return result.stdout


def screen(device=None):
    # /dev/tty sends the dump straight back, so no file is left on the emulator.
    for _ in range(3):
        output = adb("exec-out", "uiautomator", "dump", "/dev/tty", device=device)
        end = output.rfind("</hierarchy>")
        if end >= 0:
            root = ET.fromstring(output[output.index("<?xml"):end + len("</hierarchy>")])
            return list(root.iter("node"))
        time.sleep(1)
    sys.exit("Could not read the screen of " + (device or serial))


def named(nodes, wanted):
    wanted = wanted.lower()
    for node in nodes:
        if wanted in ((node.get("text") or "").lower(), (node.get("content-desc") or "").lower()):
            return node
    return None


def main_screen(device=None):
    # A mirrored emulator also lists the display the mirror reads from, and lists it first.
    displays = adb("shell", "dumpsys", "window", "displays", device=device)
    main = displays.find("mDisplayId=0")
    size = re.search(r"cur=(\d+)x(\d+)", displays[main:]) if main >= 0 else None
    if size is None:
        sys.exit("Could not read the screen size of " + (device or serial))
    return int(size.group(1)), int(size.group(2))


def bounds(node):
    return [int(value) for value in re.findall(r"\d+", node.get("bounds"))]


def tap_node(node):
    left, top, right, bottom = bounds(node)
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))


if command == "tap":
    for attempt in range(5):
        nodes = screen()
        node = named(nodes, arguments[0])
        if node is not None:
            tap_node(node)
            sys.exit(0)
        left, top, right, bottom = bounds(nodes[0])
        middle = str((left + right) // 2)
        adb("shell", "input", "swipe", middle, str(bottom * 3 // 4), middle, str(bottom // 4), "300")
        time.sleep(1)
    sys.exit("Not on screen: " + arguments[0])
elif command == "tap-picture":
    other, wanted = arguments
    width, height = main_screen(other)
    there = named(screen(device=other), wanted)
    picture = named(screen(), PICTURE)
    if there is None:
        sys.exit("Not on the screen of " + other + ": " + wanted)
    if picture is None:
        sys.exit("No picture on screen")
    left, top, right, bottom = bounds(there)
    across = (left + right) / 2 / width
    down = (top + bottom) / 2 / height
    left, top, right, bottom = bounds(picture)
    adb("shell", "input", "tap", str(round(left + across * (right - left))),
        str(round(top + down * (bottom - top))))
elif command == "shows":
    sys.exit(0 if named(screen(), arguments[0]) is not None else 1)
elif command == "size":
    print("%dx%d" % main_screen())
elif command == "field":
    fields = [node for node in screen() if node.get("class") == "android.widget.EditText"]
    index = int(arguments[0])
    if index >= len(fields):
        sys.exit("No text field " + arguments[0])
    tap_node(fields[index])
    time.sleep(0.5)
    adb("shell", "input", "text", arguments[1])
elif command == "has-text":
    sys.exit(0 if any(node.get("text") for node in screen()) else 1)
elif command == "colours":
    raw = adb("exec-out", "screencap", binary=True)
    width, height = struct.unpack_from("<II", raw)
    start = len(raw) - width * height * 4
    if width == 0 or height == 0 or start < 0:
        sys.exit("Could not read a screenshot of " + serial)
    seen = set()
    for y in range(height // 5, height * 7 // 10, max(1, height // 60)):
        for x in range(width // 10, width * 9 // 10, max(1, width // 40)):
            at = start + (y * width + x) * 4
            seen.add(raw[at:at + 3])
    print(len(seen))
else:
    sys.exit(__doc__)
