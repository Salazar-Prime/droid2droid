package io.github.salazarprime.droid2droid;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.bouncycastle.crypto.params.AsymmetricKeyParameter;
import org.bouncycastle.crypto.util.PrivateKeyFactory;
import org.bouncycastle.tls.Certificate;
import org.bouncycastle.tls.CertificateEntry;
import org.bouncycastle.tls.CertificateRequest;
import org.bouncycastle.tls.DefaultTlsClient;
import org.bouncycastle.tls.ProtocolVersion;
import org.bouncycastle.tls.SignatureAndHashAlgorithm;
import org.bouncycastle.tls.TlsAuthentication;
import org.bouncycastle.tls.TlsClientProtocol;
import org.bouncycastle.tls.TlsCredentials;
import org.bouncycastle.tls.TlsServerCertificate;
import org.bouncycastle.tls.crypto.TlsCryptoParameters;
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner;
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto;

/**
 * The "Pair device with pairing code" exchange of Android 11+ wireless debugging:
 * a TLS session whose exported keying material is mixed with the six-digit code into
 * SPAKE2, after which each side sends the other an encrypted PeerInfo record.
 *
 * Android's own TLS classes do not expose keying-material export to apps, so this one
 * short session uses BouncyCastle's TLS implementation instead.
 */
final class AdbPairing {
    /** The exchange ran but the device could not read our record: the code did not match. */
    static final class WrongCodeException extends IOException {
        WrongCodeException(Throwable cause) {
            super("The pairing code was not accepted", cause);
        }
    }

    static final byte[] CLIENT_NAME = "adb pair client\0".getBytes(StandardCharsets.US_ASCII);
    static final byte[] SERVER_NAME = "adb pair server\0".getBytes(StandardCharsets.US_ASCII);
    static final String EXPORT_LABEL = "adb-label\0";
    static final int EXPORT_SIZE = 64;
    static final int PEER_INFO_SIZE = 8192;
    static final int HEADER_VERSION = 1;
    static final int TYPE_SPAKE2_MSG = 0;
    static final int TYPE_PEER_INFO = 1;
    static final int PEER_RSA_PUB_KEY = 0;
    static final int PEER_DEVICE_GUID = 1;
    private static final int MAX_PAYLOAD = PEER_INFO_SIZE * 2;
    private static final byte[] KEY_INFO =
            "adb pairing_auth aes-128-gcm key".getBytes(StandardCharsets.US_ASCII);

    private AdbPairing() {
    }

    /**
     * Pairs this app's key with the device showing {@code code} and returns the device's
     * GUID. Afterwards the device accepts {@link AdbConnection} from the same key.
     */
    static String pair(String host, int port, String code, AdbKey key, String keyName, int timeoutMs)
            throws IOException {
        try (Socket socket = new Socket()) {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            SecureRandom random = new SecureRandom();
            byte[][] exported = new byte[1][];
            TlsClientProtocol tls = new TlsClientProtocol(socket.getInputStream(), socket.getOutputStream());
            tls.connect(new PairingTlsClient(new BcTlsCrypto(random), key, exported));
            if (exported[0] == null) throw new IOException("TLS session did not export a key");
            try {
                byte[] peerInfo = new byte[PEER_INFO_SIZE];
                peerInfo[0] = PEER_RSA_PUB_KEY;
                byte[] publicKey = key.publicKeyText(keyName).getBytes(StandardCharsets.UTF_8);
                System.arraycopy(publicKey, 0, peerInfo, 1, publicKey.length);
                byte[] theirs = exchange(tls.getInputStream(), tls.getOutputStream(), true,
                        concat(code.getBytes(StandardCharsets.UTF_8), exported[0]), peerInfo, random);
                if (theirs[0] != PEER_DEVICE_GUID) throw new IOException("Unexpected pairing reply");
                return cString(theirs, 1);
            } finally {
                try {
                    tls.close();
                } catch (IOException ignored) {
                    // The device hangs up as soon as it has what it needs.
                }
            }
        }
    }

    /**
     * Runs the SPAKE2 and PeerInfo exchange over an established secure channel and
     * returns the peer's decrypted PeerInfo. Both roles send before they read.
     */
    static byte[] exchange(InputStream in, OutputStream out, boolean client, byte[] password,
            byte[] peerInfo, SecureRandom random) throws IOException {
        try {
            Spake2 spake = client ? new Spake2(true, CLIENT_NAME, SERVER_NAME)
                    : new Spake2(false, SERVER_NAME, CLIENT_NAME);
            writePacket(out, TYPE_SPAKE2_MSG, spake.generateMessage(password, random));
            byte[] secret = spake.processMessage(readPacket(in, TYPE_SPAKE2_MSG));
            SecretKeySpec aesKey = new SecretKeySpec(hkdf(secret), "AES");
            writePacket(out, TYPE_PEER_INFO, crypt(Cipher.ENCRYPT_MODE, aesKey, peerInfo));
            byte[] sealed;
            try {
                sealed = readPacket(in, TYPE_PEER_INFO);
            } catch (IOException e) {
                // A peer that cannot decrypt our record simply hangs up.
                throw new WrongCodeException(e);
            }
            byte[] theirs;
            try {
                theirs = crypt(Cipher.DECRYPT_MODE, aesKey, sealed);
            } catch (GeneralSecurityException e) {
                throw new WrongCodeException(e);
            }
            if (theirs.length != PEER_INFO_SIZE) throw new IOException("Unexpected pairing record size");
            return theirs;
        } catch (GeneralSecurityException e) {
            throw new IOException("Pairing failed", e);
        }
    }

    private static void writePacket(OutputStream out, int type, byte[] payload) throws IOException {
        ByteBuffer packet = ByteBuffer.allocate(6 + payload.length).order(ByteOrder.BIG_ENDIAN);
        packet.put((byte) HEADER_VERSION).put((byte) type).putInt(payload.length).put(payload);
        out.write(packet.array());
        out.flush();
    }

    private static byte[] readPacket(InputStream in, int expectedType) throws IOException {
        DataInputStream data = new DataInputStream(in);
        int version;
        try {
            version = data.readUnsignedByte();
        } catch (EOFException e) {
            throw e;
        }
        int type = data.readUnsignedByte();
        int length = data.readInt();
        if (version != HEADER_VERSION || type != expectedType || length <= 0 || length > MAX_PAYLOAD) {
            throw new IOException("Malformed pairing packet");
        }
        byte[] payload = new byte[length];
        data.readFully(payload);
        return payload;
    }

    /** HKDF-SHA256 with an empty salt, expanded to one AES-128 key. */
    private static byte[] hkdf(byte[] secret) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(new byte[32], "HmacSHA256"));
        byte[] pseudoRandomKey = mac.doFinal(secret);
        mac.init(new SecretKeySpec(pseudoRandomKey, "HmacSHA256"));
        mac.update(KEY_INFO);
        mac.update((byte) 1);
        byte[] key = new byte[16];
        System.arraycopy(mac.doFinal(), 0, key, 0, key.length);
        return key;
    }

    /** Each direction encrypts exactly one record, so its nonce is the counter value zero. */
    private static byte[] crypt(int mode, SecretKeySpec key, byte[] input) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, new byte[12]));
        return cipher.doFinal(input);
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] joined = new byte[first.length + second.length];
        System.arraycopy(first, 0, joined, 0, first.length);
        System.arraycopy(second, 0, joined, first.length, second.length);
        return joined;
    }

    static String cString(byte[] data, int offset) {
        int end = offset;
        while (end < data.length && data[end] != 0) end++;
        return new String(data, offset, end - offset, StandardCharsets.UTF_8);
    }

    private static final class PairingTlsClient extends DefaultTlsClient {
        private final BcTlsCrypto crypto;
        private final AdbKey key;
        private final byte[][] exported;

        PairingTlsClient(BcTlsCrypto crypto, AdbKey key, byte[][] exported) {
            super(crypto);
            this.crypto = crypto;
            this.key = key;
            this.exported = exported;
        }

        @Override protected ProtocolVersion[] getSupportedVersions() {
            return ProtocolVersion.TLSv13.only();
        }

        @Override public TlsAuthentication getAuthentication() {
            return new TlsAuthentication() {
                @Override public void notifyServerCertificate(TlsServerCertificate serverCertificate) {
                    // The pairing code, not the certificate, authenticates the device.
                }

                @Override public TlsCredentials getClientCredentials(CertificateRequest request)
                        throws IOException {
                    try {
                        Certificate chain = new Certificate(request.getCertificateRequestContext(),
                                new CertificateEntry[]{new CertificateEntry(
                                        crypto.createCertificate(key.certificate.getEncoded()), null)});
                        AsymmetricKeyParameter privateKey = PrivateKeyFactory.createKey(key.pkcs8());
                        return new BcDefaultTlsCredentialedSigner(new TlsCryptoParameters(context), crypto,
                                privateKey, chain, SignatureAndHashAlgorithm.rsa_pss_rsae_sha256);
                    } catch (GeneralSecurityException e) {
                        throw new IOException("Could not present the ADB certificate", e);
                    }
                }
            };
        }

        @Override public void notifyHandshakeComplete() throws IOException {
            super.notifyHandshakeComplete();
            exported[0] = context.exportKeyingMaterial(EXPORT_LABEL, null, EXPORT_SIZE);
        }
    }
}
