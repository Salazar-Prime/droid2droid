package io.github.salazarprime.phonemirror;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * A stand-in for a phone's ADB daemon that enforces authentication the way adbd does,
 * for the cases the emulator cannot show (its daemon accepts every key).
 */
final class MockAdbd implements Closeable {
    enum Mode {
        /** Legacy {@code adb tcpip}: RSA challenge, then an on-device approval prompt. */
        CHALLENGE,
        /** Wireless debugging: TLS 1.3 with the client identified by its certificate key. */
        TLS
    }

    final int port;
    /** Set when a client offered its public key for approval. */
    volatile String offeredKey;
    /** Why the most recent client was dropped, for diagnosing a failing test. */
    volatile Exception lastFailure;
    private final ServerSocket listener;
    private final Mode mode;
    private volatile PublicKey trusted;
    private final boolean approveOfferedKeys;
    private final AdbKey identity;

    /**
     * @param trusted the key already authorized, or null for none
     * @param approveOfferedKeys whether the imaginary user taps "Allow" on the prompt
     */
    MockAdbd(Mode mode, PublicKey trusted, boolean approveOfferedKeys) throws Exception {
        this.mode = mode;
        this.trusted = trusted;
        this.approveOfferedKeys = approveOfferedKeys;
        this.identity = AdbKey.generate();
        listener = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        port = listener.getLocalPort();
        Thread thread = new Thread(() -> {
            while (!listener.isClosed()) {
                try (Socket socket = listener.accept()) {
                    socket.setSoTimeout(5_000);
                    serve(socket);
                } catch (Exception rejected) {
                    // A rejected client simply sees the connection drop, as with adbd.
                    lastFailure = rejected;
                }
            }
        }, "mock-adbd");
        thread.setDaemon(true);
        thread.start();
    }

    @Override public void close() throws IOException {
        listener.close();
    }

    private void serve(Socket socket) throws Exception {
        InputStream in = socket.getInputStream();
        OutputStream out = socket.getOutputStream();
        Object[] hello = read(in);
        if ((int) hello[0] != AdbConnection.A_CNXN) throw new IOException("expected CNXN");

        if (mode == Mode.TLS) {
            write(out, AdbConnection.A_STLS, 0x01000000, 0, new byte[0]);
            if ((int) read(in)[0] != AdbConnection.A_STLS) throw new IOException("expected STLS");
            SSLSocket secure = serverTls(socket);
            secure.startHandshake();
            X509Certificate presented = (X509Certificate) secure.getSession().getPeerCertificates()[0];
            if (trusted == null || !presented.getPublicKey().equals(trusted)) {
                throw new SSLPeerUnverifiedException("unknown key");
            }
            in = secure.getInputStream();
            out = secure.getOutputStream();
        } else {
            byte[] token = new byte[20];
            new SecureRandom().nextBytes(token);
            write(out, AdbConnection.A_AUTH, 1, 0, token);
            while (true) {
                Object[] reply = read(in);
                if ((int) reply[0] != AdbConnection.A_AUTH) throw new IOException("expected AUTH");
                byte[] data = (byte[]) reply[3];
                if ((int) reply[1] == 2) {
                    if (trusted != null && signatureMatches(trusted, token, data)) break;
                    new SecureRandom().nextBytes(token);
                    write(out, AdbConnection.A_AUTH, 1, 0, token);
                } else if ((int) reply[1] == 3) {
                    if (data[data.length - 1] != 0) throw new IOException("public key must be NUL-terminated");
                    offeredKey = new String(data, 0, data.length - 1, StandardCharsets.UTF_8);
                    trusted = CoreTest.checkPublicKeyText(offeredKey, null);
                    if (!approveOfferedKeys) {
                        trusted = null;
                        return;
                    }
                    break;
                } else {
                    throw new IOException("unexpected AUTH type");
                }
            }
        }

        write(out, AdbConnection.A_CNXN, 0x01000001, 256 * 1024,
                "device::ro.product.name=mock;ro.product.model=Mock Phone;features=shell_v2".getBytes(
                        StandardCharsets.UTF_8));
        // Serve "shell:echo <text>" so a test can prove the stream layer works after auth.
        while (true) {
            Object[] packet = read(in);
            if ((int) packet[0] != AdbConnection.A_OPEN) continue;
            int remote = (int) packet[1];
            String service = new String((byte[]) packet[3], StandardCharsets.UTF_8).replace("\0", "");
            if (!service.startsWith("shell:echo ")) {
                write(out, AdbConnection.A_CLSE, 0, remote, new byte[0]);
                continue;
            }
            write(out, AdbConnection.A_OKAY, 7, remote, new byte[0]);
            write(out, AdbConnection.A_WRTE, 7, remote,
                    (service.substring("shell:echo ".length()) + "\n").getBytes(StandardCharsets.UTF_8));
            write(out, AdbConnection.A_CLSE, 7, remote, new byte[0]);
        }
    }

    /** What adbd's {@code RSA_verify(NID_sha1, token, ...)} accepts: PKCS#1 v1.5 over a SHA-1 DigestInfo. */
    private static boolean signatureMatches(PublicKey key, byte[] token, byte[] signature) throws Exception {
        Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsa.init(Cipher.DECRYPT_MODE, key);
        byte[] recovered;
        try {
            recovered = rsa.doFinal(signature);
        } catch (Exception e) {
            return false;
        }
        byte[] expected = new byte[15 + 20];
        byte[] prefix = {0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14};
        System.arraycopy(prefix, 0, expected, 0, prefix.length);
        System.arraycopy(token, 0, expected, prefix.length, token.length);
        return Arrays.equals(recovered, expected);
    }

    private SSLSocket serverTls(Socket socket) throws Exception {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        store.setKeyEntry("adbd", identity.privateKey, new char[0], new X509Certificate[]{identity.certificate});
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, new char[0]);
        SSLContext context = SSLContext.getInstance("TLSv1.3");
        context.init(keys.getKeyManagers(), new TrustManager[]{new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }
            @Override public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }}, new SecureRandom());
        SSLSocket secure = (SSLSocket) context.getSocketFactory().createSocket(socket, null, socket.getPort(), true);
        secure.setUseClientMode(false);
        secure.setNeedClientAuth(true);
        secure.setEnabledProtocols(new String[]{"TLSv1.3"});
        return secure;
    }

    private static Object[] read(InputStream in) throws IOException {
        DataInputStream data = new DataInputStream(in);
        byte[] header = new byte[24];
        data.readFully(header);
        ByteBuffer buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        int command = buffer.getInt();
        int arg0 = buffer.getInt();
        int arg1 = buffer.getInt();
        byte[] payload = new byte[buffer.getInt()];
        buffer.getInt();
        if (buffer.getInt() != ~command) throw new IOException("bad magic");
        data.readFully(payload);
        return new Object[]{command, arg0, arg1, payload};
    }

    private static void write(OutputStream out, int command, int arg0, int arg1, byte[] payload) throws IOException {
        int checksum = 0;
        for (byte b : payload) checksum += b & 0xff;
        ByteBuffer packet = ByteBuffer.allocate(24 + payload.length).order(ByteOrder.LITTLE_ENDIAN);
        packet.putInt(command).putInt(arg0).putInt(arg1).putInt(payload.length).putInt(checksum).putInt(~command);
        packet.put(payload);
        out.write(packet.array());
        out.flush();
    }
}
