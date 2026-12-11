package io.github.salazarprime.phonemirror;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.Vector;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.bouncycastle.crypto.util.PrivateKeyFactory;
import org.bouncycastle.tls.Certificate;
import org.bouncycastle.tls.CertificateEntry;
import org.bouncycastle.tls.CertificateRequest;
import org.bouncycastle.tls.DefaultTlsServer;
import org.bouncycastle.tls.ProtocolVersion;
import org.bouncycastle.tls.SignatureAndHashAlgorithm;
import org.bouncycastle.tls.TlsCredentials;
import org.bouncycastle.tls.TlsServerProtocol;
import org.bouncycastle.tls.TlsUtils;
import org.bouncycastle.tls.crypto.TlsCryptoParameters;
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner;
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto;

/**
 * The device side of ADB pairing, for tests: what a phone's "Pair device with pairing
 * code" dialog runs. Run as a program it serves one pairing for the real {@code adb pair}
 * to talk to, which proves the shared exchange code against Google's implementation.
 *
 * Usage: PairingTestServer code portFile
 */
public final class PairingTestServer implements Closeable {
    static final String GUID = "adb-TESTSERIAL-abc123";

    final int port;
    private final ServerSocket listener;
    private final CountDownLatch done = new CountDownLatch(1);
    private volatile String clientKey;
    private volatile Throwable failure;

    PairingTestServer(String code) throws Exception {
        AdbKey identity = AdbKey.generate();
        listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        port = listener.getLocalPort();
        Thread thread = new Thread(() -> {
            try (Socket socket = listener.accept()) {
                socket.setSoTimeout(10_000);
                clientKey = serve(socket, code, identity);
            } catch (Throwable e) {
                failure = e;
            } finally {
                done.countDown();
            }
        }, "pairing-test-server");
        thread.setDaemon(true);
        thread.start();
    }

    /** The public key text the client asked to have trusted, or null if pairing failed. */
    String awaitClientKey(long timeoutMs) throws InterruptedException {
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) throw new AssertionError("pairing server timed out");
        return clientKey;
    }

    Throwable failure() {
        return failure;
    }

    @Override public void close() throws IOException {
        listener.close();
    }

    private static String serve(Socket socket, String code, AdbKey identity) throws Exception {
        SecureRandom random = new SecureRandom();
        BcTlsCrypto crypto = new BcTlsCrypto(random);
        byte[][] exported = new byte[1][];
        TlsServerProtocol tls = new TlsServerProtocol(socket.getInputStream(), socket.getOutputStream());
        tls.accept(new DefaultTlsServer(crypto) {
            @Override protected ProtocolVersion[] getSupportedVersions() {
                return ProtocolVersion.TLSv13.only();
            }

            @Override public TlsCredentials getCredentials() throws IOException {
                try {
                    Certificate chain = new Certificate(TlsUtils.EMPTY_BYTES, new CertificateEntry[]{
                            new CertificateEntry(crypto.createCertificate(identity.certificate.getEncoded()), null)});
                    return new BcDefaultTlsCredentialedSigner(new TlsCryptoParameters(context), crypto,
                            PrivateKeyFactory.createKey(identity.pkcs8()), chain,
                            SignatureAndHashAlgorithm.rsa_pss_rsae_sha256);
                } catch (java.security.GeneralSecurityException e) {
                    throw new IOException(e);
                }
            }

            // Like adbd, demand a client certificate but accept whichever one arrives.
            @Override public CertificateRequest getCertificateRequest() throws IOException {
                Vector<SignatureAndHashAlgorithm> algorithms = new Vector<>();
                algorithms.add(SignatureAndHashAlgorithm.rsa_pss_rsae_sha256);
                return new CertificateRequest(TlsUtils.EMPTY_BYTES, algorithms, null, null);
            }

            @Override public void notifyClientCertificate(Certificate clientCertificate) throws IOException {
                if (clientCertificate == null || clientCertificate.isEmpty()) {
                    throw new IOException("client sent no certificate");
                }
            }

            @Override public void notifyHandshakeComplete() throws IOException {
                super.notifyHandshakeComplete();
                exported[0] = context.exportKeyingMaterial(AdbPairing.EXPORT_LABEL, null, AdbPairing.EXPORT_SIZE);
            }
        });

        byte[] code8 = code.getBytes(StandardCharsets.UTF_8);
        byte[] password = new byte[code8.length + exported[0].length];
        System.arraycopy(code8, 0, password, 0, code8.length);
        System.arraycopy(exported[0], 0, password, code8.length, exported[0].length);
        byte[] mine = new byte[AdbPairing.PEER_INFO_SIZE];
        mine[0] = AdbPairing.PEER_DEVICE_GUID;
        byte[] guid = GUID.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(guid, 0, mine, 1, guid.length);
        byte[] theirs = AdbPairing.exchange(tls.getInputStream(), tls.getOutputStream(), false, password, mine, random);
        if (theirs[0] != AdbPairing.PEER_RSA_PUB_KEY) throw new IOException("client did not send a public key");
        try {
            tls.close();
        } catch (IOException ignored) {
            // The client may already have hung up.
        }
        return AdbPairing.cString(theirs, 1);
    }

    public static void main(String[] args) throws Exception {
        try (PairingTestServer server = new PairingTestServer(args[0])) {
            Files.write(Paths.get(args[1]), Integer.toString(server.port).getBytes(StandardCharsets.US_ASCII));
            String key = server.awaitClientKey(60_000);
            if (key == null) {
                System.out.println("PAIRING_SERVER_FAILED " + server.failure());
                System.exit(1);
            }
            CoreTest.checkPublicKeyText(key, null);
            System.out.println("PAIRING_SERVER_OK key-name=" + key.substring(key.indexOf(' ') + 1));
        }
    }
}
