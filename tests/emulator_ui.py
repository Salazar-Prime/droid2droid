#!/usr/bin/env python3
"""Screen helper for emulator.sh. Usage: emulator_ui.py SERIAL COMMAND [ARGUMENT...]

  tap TEXT         tap the item with that text or description, scrolling down to find it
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


def adb(*args, binary=False):
    result = subprocess.run(["adb", "-s", serial, *args], capture_output=True, text=not binary)
    return result.stdout


def screen():
    # /dev/tty sends the dump straight back, so no file is left on the emulator.
    for _ in range(3):
        output = adb("exec-out", "uiautomator", "dump", "/dev/tty")
        end = output.rfind("</hierarchy>")
        if end >= 0:
            root = ET.fromstring(output[output.index("<?xml"):end + len("</hierarchy>")])
            return list(root.iter("node"))
        time.sleep(1)
    sys.exit("Could not read the screen of " + serial)


def bounds(node):
    return [int(value) for value in re.findall(r"\d+", node.get("bounds"))]


def tap_node(node):
    left, top, right, bottom = bounds(node)
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))


if command == "tap":
    wanted = arguments[0].lower()
    for attempt in range(5):
        nodes = screen()
        for node in nodes:
            if wanted in ((node.get("text") or "").lower(), (node.get("content-desc") or "").lower()):
                tap_node(node)
                sys.exit(0)
        left, top, right, bottom = bounds(nodes[0])
        middle = str((left + right) // 2)
        adb("shell", "input", "swipe", middle, str(bottom * 3 // 4), middle, str(bottom // 4), "300")
        time.sleep(1)
    sys.exit("Not on screen: " + arguments[0])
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
