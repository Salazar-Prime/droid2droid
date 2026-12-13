#!/usr/bin/env bash
# End-to-end check with two emulators on the same virtual Wi-Fi: the first runs Phone
# Mirror and mirrors the second. Physical devices are refused, and nothing is installed
# on the mirrored emulator.
set -euo pipefail
if [[ $# -ne 2 || ! "$1" =~ ^emulator-[0-9]+$ || ! "$2" =~ ^emulator-[0-9]+$ || "$1" == "$2" ]]; then
  echo "Usage: bash phone-mirror/tests/emulator.sh <viewer emulator-NNNN> <mirrored emulator-NNNN>" >&2
  exit 2
fi
VIEWER="$1"
MIRRORED="$2"
TEST_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MIRROR_DIR="$(cd "$TEST_DIR/.." && pwd)"
PACKAGE=io.github.salazarprime.phonemirror

viewer() { adb -s "$VIEWER" "$@"; }
mirrored() { adb -s "$MIRRORED" "$@"; }
ui() { python3 "$TEST_DIR/emulator_ui.py" "$VIEWER" "$@"; }
property() { adb -s "$1" shell getprop "$2" | tr -d '\r'; }
fail() {
  printf 'FAILED: %s\n' "$1" >&2
  viewer logcat -d -s PhoneMirror:V AndroidRuntime:E 2>/dev/null | tail -n 30 >&2 || true
  exit 1
}
wait_for() {
  local deadline=$((SECONDS + $1)) what="$2"
  shift 2
  until "$@"; do
    (( SECONDS < deadline )) || fail "timed out waiting for $what"
    sleep 1
  done
}
focus() { adb -s "$1" shell dumpsys window | grep mCurrentFocus || true; }
viewer_shows() { [[ "$(focus "$VIEWER")" == *"$1"* ]]; }
settings_open() { [[ "$(focus "$MIRRORED")" == *com.android.settings* ]]; }
# What the mirrored emulator's own screen shows, and which way up it is.
mirrored_shows() { python3 "$TEST_DIR/emulator_ui.py" "$MIRRORED" shows "$1"; }
shape() { python3 "$TEST_DIR/emulator_ui.py" "$MIRRORED" size; }
shape_is() { [[ "$(shape)" == "$1" ]]; }
shape_is_not() { local now; now="$(shape)" && [[ -n "$now" && "$now" != "$1" ]]; }
# One item of the floating button's menu.
control() {
  ui tap "Controls for the other phone"
  sleep 1
  ui tap "$1"
}
# The brackets keep the pattern from matching the shell that runs it.
servers() { mirrored shell "pgrep -f 'com.genymobile.scrcpy.[S]erver' | wc -l" | tr -d '[:space:]'; }
server_running() { [[ "$(servers)" != 0 ]]; }
server_stopped() { [[ "$(servers)" == 0 ]]; }
picture_showing() { ! ui has-text && (( $(ui colours) >= 8 )); }

for serial in "$VIEWER" "$MIRRORED"; do
  [[ "$(adb -s "$serial" get-state 2>/dev/null)" == device ]] || { echo "Not online: $serial" >&2; exit 2; }
  [[ "$(property "$serial" ro.kernel.qemu)" == 1 ]] || { echo "Not an emulator: $serial" >&2; exit 2; }
done
# An image that asks to allow each debugging key would stop at a prompt nobody taps.
[[ "$(property "$MIRRORED" ro.adb.secure)" != 1 ]] \
  || { echo "$MIRRORED asks to approve debugging keys; use a Google APIs image, not a Google Play one." >&2; exit 2; }
ADDRESS="$(mirrored shell ip -4 -o addr show wlan0 | awk '{print $4}' | cut -d/ -f1 | head -n 1)"
[[ -n "$ADDRESS" ]] || { echo "$MIRRORED has no Wi-Fi address." >&2; exit 2; }
viewer shell ping -c 1 -W 3 "$ADDRESS" >/dev/null \
  || { echo "$VIEWER cannot reach $MIRRORED at $ADDRESS; the two emulators are not on one network." >&2; exit 2; }

bash "$MIRROR_DIR/build.sh"
viewer install -r "$MIRROR_DIR/phone-mirror.apk"
for serial in "$VIEWER" "$MIRRORED"; do
  adb -s "$serial" shell input keyevent KEYCODE_WAKEUP
  adb -s "$serial" shell wm dismiss-keyguard
done
viewer shell am force-stop "$PACKAGE"
wait_for 15 "an earlier mirror of $MIRRORED to end" server_stopped
# Something with detail in it to look at, and a list whose first item a touch can open.
mirrored shell am start --activity-clear-task -a android.settings.SETTINGS >/dev/null
wait_for 15 "Settings on $MIRRORED" settings_open
# Rotate holds only while auto-rotate is off: with it on, the emulator's sensor turns the
# screen straight back. Lock it upright for the test and put its setting back afterwards.
TURNING="$(mirrored shell wm user-rotation | tr -d '\r')"
trap 'mirrored shell wm user-rotation $TURNING >/dev/null 2>&1 || true' EXIT
mirrored shell wm user-rotation lock 0

viewer shell am start -n "$PACKAGE/.MainActivity" >/dev/null
wait_for 15 "the list of phones" viewer_shows MainActivity
ui tap "Connect by address"
ui field 0 "$ADDRESS"
ui tap "Connect"
wait_for 40 "the mirror screen" viewer_shows MirrorActivity
wait_for 20 "the mirror server on $MIRRORED" server_running
wait_for 30 "the picture" picture_showing
echo "Picture is showing"

# "Airplane mode" is on the Network & internet page and not on the first page of Settings,
# so it shows only if the touch landed on that item and not on a neighbour.
if mirrored_shows "Airplane mode"; then fail "Settings on $MIRRORED did not open on its first page"; fi
ui tap-picture "$MIRRORED" "Network & internet"
wait_for 15 "the touch to open Network & internet on $MIRRORED" mirrored_shows "Airplane mode"
echo "A touch on the picture landed on the same spot of $MIRRORED"

UPRIGHT="$(shape)"
control "Rotate"
wait_for 15 "Rotate to turn $MIRRORED" shape_is_not "$UPRIGHT"
control "Rotate"
wait_for 15 "Rotate to turn $MIRRORED back" shape_is "$UPRIGHT"
echo "The floating button's Rotate turned $MIRRORED and turned it back"

control "Stop mirroring"
wait_for 15 "the list of phones after stopping" viewer_shows MainActivity
wait_for 15 "the mirror server on $MIRRORED to exit" server_stopped
echo PHONE_MIRROR_EMULATOR_OK
