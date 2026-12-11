package io.github.salazarprime.phonemirror;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Locale;

/**
 * One mirroring session: copies the scrcpy server to the other phone, starts it over
 * ADB and speaks scrcpy's own protocol on the sockets it opens. This is the role the
 * desktop {@code scrcpy} program plays, minus the {@code adb} binary.
 */
final class ScrcpySession implements Closeable {
    /** Must equal the version of the bundled server exactly; the server refuses any other client. */
    static final String SERVER_VERSION = "3.3.4";
    static final int CODEC_H264 = 0x68323634;
    static final int AUDIO_CODEC_RAW = 0x00726177;
    static final int AUDIO_SAMPLE_RATE = 48_000;
    static final int AUDIO_CHANNELS = 2;

    private static final String REMOTE_JAR = "/data/local/tmp/phone-mirror-scrcpy-server.jar";
    private static final int START_ATTEMPTS = 100;
    private static final int START_RETRY_MS = 100;
    private static final int HEADER_TIMEOUT_MS = 15_000;
    private static final int IDLE_CHECK_MS = 3_000;
    private static final int PING_TIMEOUT_MS = 6_000;
    private static final int MAX_PACKET_BYTES = 16 * 1024 * 1024;
    private static final int MAX_PENDING_CONTROL = 256;
    private static final int MAX_LOG_CHARS = 4_000;
    private static final long FLAG_CONFIG = 1L << 63;
    private static final long FLAG_KEY_FRAME = 1L << 62;
    private static final int TYPE_INJECT_TOUCH_EVENT = 2;

    static final class Options {
        /** Longest side of the video in pixels; zero keeps the other phone's own resolution. */
        int maxSize;
        int bitRate = 8_000_000;
        int maxFps = 60;
        /** Play the other phone's sound here instead of on its own speaker (Android 11+ there). */
        boolean audio;
    }

    /** A reusable holder for one encoded packet. */
    static final class Packet {
        /** Codec parameters (for H.264: SPS and PPS) rather than a picture or sound. */
        boolean config;
        boolean keyFrame;
        long ptsUs;
        byte[] data = new byte[64 * 1024];
        int length;
    }

    final String deviceName;
    final int videoCodec;
    final int width;
    final int height;

    private final AdbConnection adb;
    private final AdbStream shell;
    private final AdbStream video;
    private final AdbStream audio;
    private final AdbStream control;
    private final DataInputStream videoIn;
    private final DataInputStream audioIn;
    private final ArrayDeque<byte[]> pendingControl = new ArrayDeque<>();
    private final StringBuilder log;
    private final byte[] header = new byte[12];
    private volatile boolean closed;

    private ScrcpySession(AdbConnection adb, AdbStream shell, StringBuilder log, AdbStream video,
            AdbStream audio, AdbStream control) throws IOException {
        this.adb = adb;
        this.shell = shell;
        this.log = log;
        this.video = video;
        this.audio = audio;
        this.control = control;
        this.videoIn = new DataInputStream(video.in());
        this.audioIn = audio != null ? new DataInputStream(audio.in()) : null;

        video.setReadTimeout(HEADER_TIMEOUT_MS);
        byte[] name = new byte[64];
        videoIn.readFully(name);
        deviceName = AdbPairing.cString(name, 0);
        videoCodec = videoIn.readInt();
        width = videoIn.readInt();
        height = videoIn.readInt();
        // A still screen sends nothing, so from here on silence is normal.
        video.setReadTimeout(0);
    }

    /** Starts mirroring over an authenticated connection. {@code serverJar} is the bundled scrcpy server. */
    static ScrcpySession start(AdbConnection adb, byte[] serverJar, Options options) throws IOException {
        AdbSync.push(adb, serverJar, REMOTE_JAR, 0644);
        int scid = new SecureRandom().nextInt() & 0x7fffffff;
        String socketName = String.format(Locale.ROOT, "localabstract:scrcpy_%08x", scid);
        StringBuilder command = new StringBuilder()
                .append("CLASSPATH=").append(REMOTE_JAR)
                .append(" app_process / com.genymobile.scrcpy.Server ").append(SERVER_VERSION)
                .append(String.format(Locale.ROOT, " scid=%08x", scid))
                .append(" log_level=info tunnel_forward=true control=true")
                .append(" video_codec=h264 video_bit_rate=").append(options.bitRate)
                .append(" max_fps=").append(options.maxFps)
                .append(" clipboard_autosync=false stay_awake=true");
        if (options.maxSize > 0) command.append(" max_size=").append(options.maxSize);
        command.append(options.audio ? " audio=true audio_codec=raw" : " audio=false");

        AdbStream shell = adb.open("shell:" + command);
        StringBuilder log = new StringBuilder();
        boolean[] exited = new boolean[1];
        Thread logReader = new Thread(() -> drainLog(shell, log, exited), "scrcpy-log");
        logReader.setDaemon(true);
        logReader.start();

        AdbStream video = null;
        AdbStream audio = null;
        AdbStream control = null;
        try {
            video = openWhenListening(adb, socketName, log, exited);
            video.setReadTimeout(HEADER_TIMEOUT_MS);
            // The server sends one byte as soon as it accepts the first socket.
            if (video.in().read() < 0) throw new EOFException("The mirroring helper stopped early");
            if (options.audio) audio = adb.open(socketName);
            control = adb.open(socketName);
            ScrcpySession session = new ScrcpySession(adb, shell, log, video, audio, control);
            session.startControlThreads();
            return session;
        } catch (IOException e) {
            close(control);
            close(audio);
            close(video);
            close(shell);
            String detail = text(log);
            throw detail.isEmpty() ? e : new IOException(e.getMessage() + "\n" + detail, e);
        }
    }

    /**
     * Reads the next video packet into {@code packet}, blocking until the picture changes.
     * Throws when the session ends for any reason.
     */
    void readVideoPacket(Packet packet) throws IOException {
        readPacket(videoIn, packet);
    }

    boolean hasAudio() {
        return audio != null;
    }

    /**
     * Reads the audio stream header: the codec identifier, or 0 when the other phone
     * cannot capture audio and 1 when its capture failed to start.
     */
    int readAudioCodec() throws IOException {
        audio.setReadTimeout(HEADER_TIMEOUT_MS);
        int codec = audioIn.readInt();
        audio.setReadTimeout(0);
        return codec;
    }

    void readAudioPacket(Packet packet) throws IOException {
        readPacket(audioIn, packet);
    }

    /**
     * Queues a control message; never blocks, so it is safe on the UI thread. A finger's
     * unsent movement is replaced by its newer position when the link is slow.
     */
    void send(byte[] message) {
        synchronized (pendingControl) {
            if (closed) return;
            byte[] last = pendingControl.peekLast();
            if (isTouchMove(message) && last != null && isTouchMove(last) && samePointer(message, last)) {
                pendingControl.pollLast();
            } else if (pendingControl.size() >= MAX_PENDING_CONTROL) {
                return;
            }
            pendingControl.addLast(message);
            pendingControl.notifyAll();
        }
    }

    /** What the server printed on the other phone, for error reports. */
    String serverLog() {
        return text(log);
    }

    @Override public void close() {
        synchronized (pendingControl) {
            if (closed) return;
            closed = true;
            pendingControl.clear();
            pendingControl.notifyAll();
        }
        // Closing its sockets is what tells the server to exit and remove its file.
        close(control);
        close(audio);
        close(video);
        close(shell);
    }

    private void readPacket(DataInputStream in, Packet packet) throws IOException {
        in.readFully(header);
        long ptsAndFlags = ((long) readInt(header, 0) << 32) | (readInt(header, 4) & 0xffffffffL);
        int length = readInt(header, 8);
        if (length < 0 || length > MAX_PACKET_BYTES) throw new IOException("Malformed mirror packet");
        packet.config = (ptsAndFlags & FLAG_CONFIG) != 0;
        packet.keyFrame = (ptsAndFlags & FLAG_KEY_FRAME) != 0;
        packet.ptsUs = packet.config ? 0 : ptsAndFlags & ~(FLAG_CONFIG | FLAG_KEY_FRAME);
        if (packet.data.length < length) packet.data = new byte[Math.max(length, packet.data.length * 2)];
        in.readFully(packet.data, 0, length);
        packet.length = length;
    }

    private static int readInt(byte[] data, int offset) {
        return (data[offset] & 0xff) << 24 | (data[offset + 1] & 0xff) << 16
                | (data[offset + 2] & 0xff) << 8 | (data[offset + 3] & 0xff);
    }

    private static AdbStream openWhenListening(AdbConnection adb, String socketName, StringBuilder log,
            boolean[] exited) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try {
                return adb.open(socketName);
            } catch (AdbConnection.RefusedException notListeningYet) {
                boolean gone;
                synchronized (log) {
                    gone = exited[0];
                }
                if (gone || attempt >= START_ATTEMPTS) {
                    throw new IOException("The mirroring helper did not start on the other phone");
                }
                try {
                    Thread.sleep(START_RETRY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted", e);
                }
            }
        }
    }

    private void startControlThreads() {
        Thread sender = new Thread(this::runSender, "scrcpy-control");
        sender.setDaemon(true);
        sender.start();
        // Device messages (clipboard, acknowledgements) are not used; discard them so the
        // stream never backs up.
        Thread receiver = new Thread(() -> {
            byte[] sink = new byte[4096];
            try {
                while (control.in().read(sink) >= 0) {
                    // Discard.
                }
            } catch (IOException ignored) {
                // The video reader reports the end of the session.
            }
        }, "scrcpy-device-messages");
        receiver.setDaemon(true);
        receiver.start();
    }

    private void runSender() {
        try {
            while (true) {
                byte[] batch;
                synchronized (pendingControl) {
                    if (!closed && pendingControl.isEmpty()) pendingControl.wait(IDLE_CHECK_MS);
                    if (closed) return;
                    int total = 0;
                    for (byte[] message : pendingControl) total += message.length;
                    batch = new byte[total];
                    int offset = 0;
                    for (byte[] message : pendingControl) {
                        System.arraycopy(message, 0, batch, offset, message.length);
                        offset += message.length;
                    }
                    pendingControl.clear();
                }
                if (batch.length > 0) {
                    control.out().write(batch);
                } else if (adb.millisSinceLastPacket() >= IDLE_CHECK_MS) {
                    adb.ping(PING_TIMEOUT_MS);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // A dead link leaves the video reader blocked forever unless the connection is
            // torn down here.
            if (!closed) adb.close();
        }
    }

    private static boolean isTouchMove(byte[] message) {
        return message.length == 32 && message[0] == TYPE_INJECT_TOUCH_EVENT
                && message[1] == ControlMessages.ACTION_MOVE;
    }

    private static boolean samePointer(byte[] a, byte[] b) {
        for (int i = 2; i < 10; i++) {
            if (a[i] != b[i]) return false;
        }
        return true;
    }

    private static void drainLog(AdbStream shell, StringBuilder log, boolean[] exited) {
        byte[] buffer = new byte[2048];
        try {
            InputStream in = shell.in();
            for (int n; (n = in.read(buffer)) >= 0; ) {
                synchronized (log) {
                    log.append(new String(buffer, 0, n, StandardCharsets.UTF_8));
                    if (log.length() > MAX_LOG_CHARS) log.delete(0, log.length() - MAX_LOG_CHARS);
                }
            }
        } catch (IOException ignored) {
            // Ends with the session.
        } finally {
            synchronized (log) {
                exited[0] = true;
            }
        }
    }

    private static String text(StringBuilder log) {
        synchronized (log) {
            return log.toString().trim();
        }
    }

    private static void close(AdbStream stream) {
        if (stream != null) stream.close();
    }
}
