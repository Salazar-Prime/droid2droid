#!/usr/bin/env bash
# Host tests for the mirror client: no phone or emulator needed.
set -euo pipefail

TEST_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MIRROR_DIR="$(cd "$TEST_DIR/.." && pwd)"
source "$MIRROR_DIR/deps.sh"
source "$TEST_DIR/host-classes.sh"

java -cp "$HOST_CLASSPATH" io.github.salazarprime.droid2droid.CoreTest

# The same pairing code path, device side, against Google's own client.
if ! command -v adb >/dev/null 2>&1; then
  printf 'ADB_PAIR_INTEROP_SKIPPED adb is not installed\n'
  exit 0
fi
WORK="$(mktemp -d)"
ADB_PORT="$((20000 + RANDOM % 20000))"
SERVER_PID=''
# A private adb server with a throwaway key, so the real one and its keys are untouched.
private_adb() {
  HOME="$WORK/home" ANDROID_ADB_SERVER_PORT="$ADB_PORT" ADB_MDNS_AUTO_CONNECT=0 adb "$@"
}
cleanup() {
  private_adb kill-server >/dev/null 2>&1 || true
  [[ -z "$SERVER_PID" ]] || kill "$SERVER_PID" >/dev/null 2>&1 || true
  rm -r "$WORK"
}
trap cleanup EXIT
mkdir -p "$WORK/home"

java -cp "$HOST_CLASSPATH" io.github.salazarprime.droid2droid.PairingTestServer 739205 "$WORK/port" \
  > "$WORK/server.log" 2>&1 &
SERVER_PID="$!"
for _ in $(seq 1 100); do
  [[ -s "$WORK/port" ]] && break
  sleep 0.1
done
[[ -s "$WORK/port" ]] || { cat "$WORK/server.log" >&2; printf 'Pairing test server did not start.\n' >&2; exit 1; }

PAIR_OUTPUT="$(private_adb pair "127.0.0.1:$(cat "$WORK/port")" 739205 2>&1)" || true
wait "$SERVER_PID" || true
SERVER_PID=''
cat "$WORK/server.log"
[[ -f "$WORK/home/.android/adbkey" ]] || { printf 'adb did not use the throwaway key directory.\n' >&2; exit 1; }
grep -q 'PAIRING_SERVER_OK' "$WORK/server.log" || { printf '%s\n' "$PAIR_OUTPUT" >&2; exit 1; }
grep -q 'Successfully paired to .*guid=adb-TESTSERIAL-abc123' <<<"$PAIR_OUTPUT" \
  || { printf 'adb pair said: %s\n' "$PAIR_OUTPUT" >&2; exit 1; }
printf 'ADB_PAIR_INTEROP_OK\n'
