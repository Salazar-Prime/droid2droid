package io.github.salazarprime.droid2droid;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Encoders for the scrcpy 3.3.4 control protocol (big-endian, one type byte first). */
final class ControlMessages {
    static final int ACTION_DOWN = 0;
    static final int ACTION_UP = 1;
    static final int ACTION_MOVE = 2;

    static final int KEYCODE_HOME = 3;
    static final int KEYCODE_BACK = 4;
    static final int KEYCODE_VOLUME_UP = 24;
    static final int KEYCODE_VOLUME_DOWN = 25;
    static final int KEYCODE_POWER = 26;
    static final int KEYCODE_ENTER = 66;
    static final int KEYCODE_DEL = 67;
    static final int KEYCODE_APP_SWITCH = 187;

    private static final int TYPE_INJECT_KEYCODE = 0;
    private static final int TYPE_INJECT_TEXT = 1;
    private static final int TYPE_INJECT_TOUCH_EVENT = 2;
    private static final int TYPE_INJECT_SCROLL_EVENT = 3;
    private static final int TYPE_BACK_OR_SCREEN_ON = 4;
    private static final int TYPE_EXPAND_NOTIFICATION_PANEL = 5;
    private static final int TYPE_COLLAPSE_PANELS = 7;
    private static final int TYPE_SET_DISPLAY_POWER = 10;
    private static final int TYPE_ROTATE_DEVICE = 11;
    /** scrcpy drops text longer than this many UTF-8 bytes. */
    private static final int MAX_TEXT_BYTES = 300;

    private ControlMessages() {
    }

    static byte[] key(int action, int keyCode, int repeat, int metaState) {
        return ByteBuffer.allocate(14).put((byte) TYPE_INJECT_KEYCODE).put((byte) action)
                .putInt(keyCode).putInt(repeat).putInt(metaState).array();
    }

    /** Text is split by the caller if needed; anything past scrcpy's limit is cut at a character boundary. */
    static byte[] text(String text) {
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        int length = utf8.length;
        if (length > MAX_TEXT_BYTES) {
            length = MAX_TEXT_BYTES;
            while (length > 0 && (utf8[length] & 0xc0) == 0x80) length--;
        }
        return ByteBuffer.allocate(5 + length).put((byte) TYPE_INJECT_TEXT).putInt(length)
                .put(utf8, 0, length).array();
    }

    /**
     * One finger going down, moving or lifting at ({@code x}, {@code y}) in a video frame of
     * {@code width} x {@code height}. Every finger uses plain down/up with its own
     * {@code pointerId}; the device works out which are secondary pointers. It ignores
     * touches whose frame size is not the size it is currently sending.
     */
    static byte[] touch(int action, long pointerId, int x, int y, int width, int height) {
        return ByteBuffer.allocate(32).put((byte) TYPE_INJECT_TOUCH_EVENT).put((byte) action)
                .putLong(pointerId).putInt(x).putInt(y).putShort((short) width).putShort((short) height)
                .putShort(action == ACTION_UP ? 0 : (short) 0xffff)
                .putInt(0).putInt(0).array();
    }

    /** Scroll amounts are in wheel notches; scrcpy accepts the range -16 to 16. */
    static byte[] scroll(int x, int y, int width, int height, float horizontal, float vertical) {
        return ByteBuffer.allocate(21).put((byte) TYPE_INJECT_SCROLL_EVENT)
                .putInt(x).putInt(y).putShort((short) width).putShort((short) height)
                .putShort(signedFixedPoint(horizontal / 16f)).putShort(signedFixedPoint(vertical / 16f))
                .putInt(0).array();
    }

    /** Back, or wake the screen if it is off. */
    static byte[] backOrScreenOn(int action) {
        return new byte[]{TYPE_BACK_OR_SCREEN_ON, (byte) action};
    }

    static byte[] expandNotifications() {
        return new byte[]{TYPE_EXPAND_NOTIFICATION_PANEL};
    }

    static byte[] collapsePanels() {
        return new byte[]{TYPE_COLLAPSE_PANELS};
    }

    /** Turns the mirrored phone's own panel off or on while it keeps running and streaming. */
    static byte[] displayPower(boolean on) {
        return new byte[]{TYPE_SET_DISPLAY_POWER, (byte) (on ? 1 : 0)};
    }

    static byte[] rotate() {
        return new byte[]{TYPE_ROTATE_DEVICE};
    }

    private static short signedFixedPoint(float value) {
        if (value >= 1f) return 0x7fff;
        if (value <= -1f) return (short) 0x8000;
        return (short) (int) (value * 32768f);
    }
}
