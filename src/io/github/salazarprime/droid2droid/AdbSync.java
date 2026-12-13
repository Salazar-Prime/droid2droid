package io.github.salazarprime.droid2droid;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** The one part of ADB's file-sync service this app needs: writing a small file to the device. */
final class AdbSync {
    private static final int MAX_CHUNK = 64 * 1024;
    private static final int REGULAR_FILE = 0100000;

    private AdbSync() {
    }

    /** Writes {@code content} to {@code remotePath} with Unix permission bits {@code mode} (e.g. 0644). */
    static void push(AdbConnection adb, byte[] content, String remotePath, int mode) throws IOException {
        try (AdbStream stream = adb.open("sync:")) {
            ByteArrayOutputStream request = new ByteArrayOutputStream(content.length + 256);
            byte[] target = (remotePath + "," + (REGULAR_FILE | mode)).getBytes(StandardCharsets.UTF_8);
            command(request, "SEND", target.length);
            request.write(target);
            for (int offset = 0; offset < content.length; offset += MAX_CHUNK) {
                int length = Math.min(MAX_CHUNK, content.length - offset);
                command(request, "DATA", length);
                request.write(content, offset, length);
            }
            command(request, "DONE", (int) (System.currentTimeMillis() / 1000));
            stream.out().write(request.toByteArray());

            stream.setReadTimeout(20_000);
            DataInputStream reply = new DataInputStream(stream.in());
            byte[] header = new byte[8];
            reply.readFully(header);
            String status = new String(header, 0, 4, StandardCharsets.US_ASCII);
            int length = ByteBuffer.wrap(header, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            if ("OKAY".equals(status)) return;
            String message = "";
            if ("FAIL".equals(status) && length > 0 && length <= 4096) {
                byte[] text = new byte[length];
                reply.readFully(text);
                message = new String(text, StandardCharsets.UTF_8);
            }
            throw new IOException("Could not copy the mirroring helper to the other phone: " + message);
        }
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[16 * 1024];
        for (int n; (n = in.read(buffer)) >= 0; ) out.write(buffer, 0, n);
        return out.toByteArray();
    }

    private static void command(ByteArrayOutputStream out, String id, int value) {
        out.write(id.getBytes(StandardCharsets.US_ASCII), 0, 4);
        byte[] number = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array();
        out.write(number, 0, 4);
    }
}
