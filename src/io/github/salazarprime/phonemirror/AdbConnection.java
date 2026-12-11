package io.github.salazarprime.phonemirror;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * A direct ADB client connection to one device over TCP: the wire protocol that the
 * {@code adb} host server normally speaks, covering Android 11+ wireless debugging
 * (TLS) and the older {@code adb tcpip} mode (RSA challenge).
 */
final class AdbConnection implements Closeable {
    /** The device will not talk to this key until it has been paired or approved. */
    static final class NotAuthorizedException extends IOException {
        NotAuthorizedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The device answered, but has no such service or nothing is listening on it. */
    static final class RefusedException extends IOException {
        RefusedException(String message) {
            super(message);
        }
    }

    interface ApprovalListener {
        /** The device is now showing its "Allow debugging?" prompt for this key. */
        void onApprovalNeeded();
    }

    static final int A_CNXN = 0x4e584e43;
    static final int A_AUTH = 0x48545541;
    static final int A_OPEN = 0x4e45504f;
    static final int A_OKAY = 0x59414b4f;
    static final int A_CLSE = 0x45534c43;
    static final int A_WRTE = 0x45545257;
    static final int A_STLS = 0x534c5453;

    private static final int VERSION = 0x01000001;
    private static final int VERSION_SKIP_CHECKSUM = 0x01000001;
    private static final int STLS_VERSION = 0x01000000;
    private static final int MAX_PAYLOAD = 1024 * 1024;
    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;
    private static final int HANDSHAKE_TIMEOUT_MS = 10_000;
    private static final int APPROVAL_TIMEOUT_MS = 120_000;
    private static final int OPEN_TIMEOUT_MS = 10_000;
    private static final String NOT_PAIRED = "This phone is not paired with that device yet";
    private static final String BANNER =
            "host::features=shell_v2,cmd,stat_v2,ls_v2,fixed_push_mkdir,abb,abb_exec";

    private static final class Packet {
        int command;
        int arg0;
        int arg1;
        byte[] data;
    }

    private final Object writeLock = new Object();
    private final Map<Integer, AdbStream> streams = new HashMap<>();
    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private int nextLocalId = 1;
    private int peerVersion;
    private int peerMaxPayload = 4096;
    private String banner = "";
    private boolean tls;
    private volatile boolean closed;
    private volatile IOException failure;
    private volatile long lastReceivedAt;

    private AdbConnection(Socket socket) throws IOException {
        this.socket = socket;
        this.in = new BufferedInputStream(socket.getInputStream(), 64 * 1024);
        this.out = new BufferedOutputStream(socket.getOutputStream(), 64 * 1024);
    }

    /**
     * Connects and authenticates. {@code keyName} is the label the device shows for this
     * key; {@code listener} may be null.
     */
    static AdbConnection connect(String host, int port, AdbKey key, String keyName,
            int connectTimeoutMs, ApprovalListener listener) throws IOException {
        Socket socket = new Socket();
        AdbConnection connection = null;
        try {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            connection = new AdbConnection(socket);
            connection.handshake(host, port, key, keyName, listener);
            connection.socket.setSoTimeout(0);
            connection.socket.setKeepAlive(true);
            connection.startReader();
            return connection;
        } catch (IOException | RuntimeException e) {
            if (connection != null) connection.closed = true;
            closeQuietly(connection != null ? connection.socket : socket);
            closeQuietly(socket);
            throw e;
        }
    }

    boolean isTls() {
        return tls;
    }

    /** The device's identity string, e.g. {@code device::ro.product.model=Pixel 8;...}. */
    String banner() {
        return banner;
    }

    /** A property from the device banner such as {@code ro.product.model}, or null. */
    String bannerProperty(String name) {
        int start = banner.indexOf("::");
        if (start < 0) return null;
        for (String entry : banner.substring(start + 2).split(";")) {
            int equals = entry.indexOf('=');
            if (equals > 0 && entry.substring(0, equals).equals(name)) return entry.substring(equals + 1);
        }
        return null;
    }

    int maxPayload() {
        return peerMaxPayload;
    }

    boolean isClosed() {
        return closed;
    }

    long millisSinceLastPacket() {
        return System.currentTimeMillis() - lastReceivedAt;
    }

    /** Opens a device service such as {@code shell:ls}, {@code sync:} or {@code localabstract:name}. */
    AdbStream open(String destination) throws IOException {
        return open(destination, OPEN_TIMEOUT_MS);
    }

    AdbStream open(String destination, int timeoutMs) throws IOException {
        AdbStream stream;
        synchronized (streams) {
            ensureOpen();
            stream = new AdbStream(this, nextLocalId++);
            streams.put(stream.localId, stream);
        }
        try {
            write(A_OPEN, stream.localId, 0, (destination + "\0").getBytes(StandardCharsets.UTF_8));
            stream.awaitOpen(destination, timeoutMs);
            return stream;
        } catch (IOException e) {
            forget(stream);
            throw e;
        }
    }

    /** Runs a shell command and returns everything it printed. */
    String shell(String command) throws IOException {
        try (AdbStream stream = open("shell:" + command)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            InputStream input = stream.in();
            for (int n; (n = input.read(buffer)) >= 0; ) output.write(buffer, 0, n);
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Confirms the device still answers. An idle mirror sends nothing, so silence alone
     * does not mean the link is gone; asking for a service that does not exist costs the
     * device one refusal packet.
     */
    void ping(int timeoutMs) throws IOException {
        try {
            open("phone-mirror-ping:", timeoutMs).close();
        } catch (RefusedException alive) {
            // Any answer proves the link is up.
        }
    }

    @Override public void close() {
        fail(new IOException("Connection closed"));
    }

    // ---- stream support (package-private for AdbStream) ----

    void sendOkay(AdbStream stream) throws IOException {
        write(A_OKAY, stream.localId, stream.remoteId(), null, 0, 0);
    }

    void sendData(AdbStream stream, byte[] data, int offset, int length) throws IOException {
        write(A_WRTE, stream.localId, stream.remoteId(), data, offset, length);
    }

    void sendClose(AdbStream stream) {
        forget(stream);
        int remoteId = stream.remoteId();
        if (remoteId == 0 || closed) return;
        try {
            write(A_CLSE, stream.localId, remoteId, null, 0, 0);
        } catch (IOException ignored) {
            // The reader thread reports a dead connection.
        }
    }

    private void forget(AdbStream stream) {
        synchronized (streams) {
            streams.remove(stream.localId);
        }
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            IOException cause = failure;
            throw new IOException(cause != null ? cause.getMessage() : "Connection closed", cause);
        }
    }

    // ---- handshake ----

    private void handshake(String host, int port, AdbKey key, String keyName, ApprovalListener listener)
            throws IOException {
        write(A_CNXN, VERSION, MAX_PAYLOAD, (BANNER + "\0").getBytes(StandardCharsets.UTF_8));
        boolean signatureSent = false;
        boolean keySent = false;
        while (true) {
            Packet packet;
            try {
                packet = read();
            } catch (IOException e) {
                if (keySent) {
                    throw new NotAuthorizedException("The debugging prompt on the other phone was not accepted", e);
                }
                // TLS 1.3 lets the client finish its handshake before the device has checked
                // the client certificate, so an unpaired key surfaces as this first read failing.
                if (tls && !(e instanceof SocketTimeoutException)) {
                    throw new NotAuthorizedException(NOT_PAIRED, e);
                }
                throw e;
            }
            switch (packet.command) {
                case A_STLS:
                    write(A_STLS, STLS_VERSION, 0, null, 0, 0);
                    upgradeToTls(host, port, key);
                    break;
                case A_AUTH:
                    if (packet.arg0 != AUTH_TOKEN) throw new IOException("Unexpected ADB auth request");
                    if (!signatureSent) {
                        signatureSent = true;
                        try {
                            write(A_AUTH, AUTH_SIGNATURE, 0, key.signToken(packet.data));
                        } catch (GeneralSecurityException e) {
                            throw new IOException("Could not sign the ADB challenge", e);
                        }
                    } else if (!keySent) {
                        keySent = true;
                        write(A_AUTH, AUTH_RSAPUBLICKEY, 0,
                                (key.publicKeyText(keyName) + "\0").getBytes(StandardCharsets.UTF_8));
                        socket.setSoTimeout(APPROVAL_TIMEOUT_MS);
                        if (listener != null) listener.onApprovalNeeded();
                    } else {
                        throw new NotAuthorizedException("The other phone rejected this phone's key", null);
                    }
                    break;
                case A_CNXN:
                    peerVersion = packet.arg0;
                    peerMaxPayload = Math.max(4096, Math.min(packet.arg1, MAX_PAYLOAD));
                    banner = text(packet.data);
                    return;
                default:
                    throw new IOException("Unexpected ADB packet during connect");
            }
        }
    }

    private void upgradeToTls(String host, int port, AdbKey key) throws IOException {
        try {
            SSLContext context = SSLContext.getInstance("TLSv1.3");
            context.init(new KeyManager[]{key.keyManager()}, new TrustManager[]{ANY_DEVICE}, new SecureRandom());
            SSLSocket secure = (SSLSocket) context.getSocketFactory().createSocket(socket, host, port, true);
            secure.setUseClientMode(true);
            secure.setEnabledProtocols(new String[]{"TLSv1.3"});
            secure.startHandshake();
            socket = secure;
            in = new BufferedInputStream(secure.getInputStream(), 64 * 1024);
            out = new BufferedOutputStream(secure.getOutputStream(), 64 * 1024);
            tls = true;
        } catch (GeneralSecurityException e) {
            throw new IOException("TLS 1.3 is unavailable on this phone", e);
        } catch (SocketTimeoutException e) {
            throw e;
        } catch (IOException e) {
            // adbd drops the handshake when the client certificate's key is not paired.
            throw new NotAuthorizedException(NOT_PAIRED, e);
        }
    }

    /**
     * ADB identifies the client by its key and gives the daemon a throwaway certificate
     * on each boot, so there is no device certificate to validate; adb accepts any too.
     */
    private static final X509TrustManager ANY_DEVICE = new X509TrustManager() {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }
        @Override public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    };

    // ---- packet I/O ----

    private void startReader() {
        lastReceivedAt = System.currentTimeMillis();
        Thread reader = new Thread(() -> {
            try {
                while (!closed) dispatch(read());
            } catch (IOException e) {
                fail(e);
            } catch (RuntimeException e) {
                fail(new IOException("ADB protocol error", e));
            }
        }, "adb-reader");
        reader.setDaemon(true);
        reader.start();
    }

    private void dispatch(Packet packet) throws IOException {
        lastReceivedAt = System.currentTimeMillis();
        AdbStream stream;
        switch (packet.command) {
            case A_OKAY:
                stream = find(packet.arg1);
                if (stream != null) stream.onOkay(packet.arg0);
                break;
            case A_WRTE:
                stream = find(packet.arg1);
                if (stream != null) {
                    stream.onData(packet.data);
                } else if (packet.arg0 != 0) {
                    write(A_CLSE, packet.arg1, packet.arg0, null, 0, 0);
                }
                break;
            case A_CLSE:
                stream = find(packet.arg1);
                if (stream != null) {
                    forget(stream);
                    stream.onRemoteClose();
                }
                break;
            case A_OPEN:
                // This client offers no services of its own to the device.
                write(A_CLSE, 0, packet.arg0, null, 0, 0);
                break;
            default:
                break;
        }
    }

    private AdbStream find(int localId) {
        synchronized (streams) {
            return streams.get(localId);
        }
    }

    private Packet read() throws IOException {
        byte[] header = new byte[24];
        readFully(header, header.length);
        ByteBuffer buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        Packet packet = new Packet();
        packet.command = buffer.getInt();
        packet.arg0 = buffer.getInt();
        packet.arg1 = buffer.getInt();
        int length = buffer.getInt();
        buffer.getInt();
        if (buffer.getInt() != ~packet.command || length < 0 || length > MAX_PAYLOAD) {
            throw new IOException("Malformed ADB packet");
        }
        packet.data = new byte[length];
        readFully(packet.data, length);
        return packet;
    }

    private void readFully(byte[] target, int length) throws IOException {
        int done = 0;
        while (done < length) {
            int n = in.read(target, done, length - done);
            if (n < 0) throw new EOFException("The other phone closed the connection");
            done += n;
        }
    }

    private void write(int command, int arg0, int arg1, byte[] data) throws IOException {
        write(command, arg0, arg1, data, 0, data.length);
    }

    private void write(int command, int arg0, int arg1, byte[] data, int offset, int length) throws IOException {
        int checksum = 0;
        if (peerVersion < VERSION_SKIP_CHECKSUM) {
            for (int i = 0; i < length; i++) checksum += data[offset + i] & 0xff;
        }
        ByteBuffer header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(command).putInt(arg0).putInt(arg1).putInt(length).putInt(checksum).putInt(~command);
        synchronized (writeLock) {
            try {
                out.write(header.array());
                if (length > 0) out.write(data, offset, length);
                out.flush();
            } catch (IOException e) {
                if (closed && failure != null) throw new IOException(failure.getMessage(), e);
                throw e;
            }
        }
    }

    private void fail(IOException cause) {
        List<AdbStream> open;
        synchronized (streams) {
            if (closed) return;
            closed = true;
            failure = cause;
            open = new ArrayList<>(streams.values());
            streams.clear();
        }
        closeQuietly(socket);
        for (AdbStream stream : open) stream.onConnectionLost(cause);
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
            // Nothing useful to do with a failed close.
        }
    }

    private static String text(byte[] data) {
        int length = data.length;
        while (length > 0 && data[length - 1] == 0) length--;
        return new String(data, 0, length, StandardCharsets.UTF_8);
    }
}
