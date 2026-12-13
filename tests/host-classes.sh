# Sourced by the test scripts after deps.sh: compiles the device-independent classes
# and the tests with a plain JDK, which also proves they do not depend on Android.

HOST_CLASSES="$MIRROR_DIR/out/host-tests"
HOST_CLASSPATH="$HOST_CLASSES:$BOUNCY_CASTLE"
MIRROR_SRC="$MIRROR_DIR/src/io/github/salazarprime/droid2droid"

rm -rf "$HOST_CLASSES"
mkdir -p "$HOST_CLASSES"
javac --release 8 -Xlint:-options -classpath "$BOUNCY_CASTLE" -d "$HOST_CLASSES" \
  "$MIRROR_SRC/AdbKey.java" "$MIRROR_SRC/AdbConnection.java" "$MIRROR_SRC/AdbStream.java" \
  "$MIRROR_SRC/AdbSync.java" "$MIRROR_SRC/AdbPairing.java" "$MIRROR_SRC/Spake2.java" \
  "$MIRROR_SRC/ScrcpySession.java" "$MIRROR_SRC/ControlMessages.java" "$MIRROR_SRC/H264Sps.java" \
  "$TEST_DIR"/*.java
