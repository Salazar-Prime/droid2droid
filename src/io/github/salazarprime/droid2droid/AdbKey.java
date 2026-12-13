package io.github.salazarprime.droid2droid;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.text.SimpleDateFormat;
import java.util.Base64;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedKeyManager;

/**
 * This app's ADB identity: one RSA-2048 key, its ADB public-key text and the
 * self-signed certificate that wireless debugging matches against paired keys.
 */
final class AdbKey {
    private static final int MODULUS_BYTES = 256;
    private static final String ALIAS = "adb";
    /** DER prefix of a SHA-1 DigestInfo; ADB signs its 20-byte token as if it were a SHA-1 digest. */
    private static final byte[] SHA1_DIGEST_INFO = {
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14};
    private static final byte[] OID_SHA256_WITH_RSA = {
            0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0b};
    private static final long TEN_YEARS_MS = 10L * 365 * 24 * 60 * 60 * 1000;
    private static final long ONE_DAY_MS = 24L * 60 * 60 * 1000;

    final RSAPrivateCrtKey privateKey;
    final RSAPublicKey publicKey;
    final X509Certificate certificate;

    private AdbKey(RSAPrivateCrtKey privateKey) throws GeneralSecurityException {
        this.privateKey = privateKey;
        this.publicKey = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(
                new RSAPublicKeySpec(privateKey.getModulus(), privateKey.getPublicExponent()));
        if (publicKey.getModulus().bitLength() != MODULUS_BYTES * 8) {
            throw new GeneralSecurityException("ADB requires a 2048-bit RSA key");
        }
        this.certificate = selfSign();
    }

    static AdbKey generate() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(MODULUS_BYTES * 8);
        KeyPair pair = generator.generateKeyPair();
        return new AdbKey((RSAPrivateCrtKey) pair.getPrivate());
    }

    static AdbKey fromPkcs8(byte[] encoded) throws GeneralSecurityException {
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(encoded));
        if (!(key instanceof RSAPrivateCrtKey)) throw new GeneralSecurityException("Unsupported ADB key");
        return new AdbKey((RSAPrivateCrtKey) key);
    }

    /** Loads the identity stored in {@code file}, creating it on first use. */
    static AdbKey loadOrCreate(File file) throws IOException, GeneralSecurityException {
        if (file.isFile()) {
            try {
                return fromPkcs8(Files.readAllBytes(file.toPath()));
            } catch (GeneralSecurityException damaged) {
                // A damaged key cannot be repaired; a new one simply needs pairing again.
            }
        }
        AdbKey created = generate();
        File temporary = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temporary)) {
            out.write(created.privateKey.getEncoded());
            out.getFD().sync();
        }
        if (!temporary.renameTo(file)) {
            throw new IOException("Could not store the ADB key");
        }
        return created;
    }

    byte[] pkcs8() {
        return privateKey.getEncoded();
    }

    /**
     * The key in Android's {@code adb_keys} text form: base64 of the little-endian
     * RSAPublicKey struct, a space, then a display name.
     */
    String publicKeyText(String name) {
        BigInteger modulus = publicKey.getModulus();
        BigInteger word = BigInteger.ONE.shiftLeft(32);
        int n0inv = word.subtract(modulus.mod(word).modInverse(word)).intValue();
        BigInteger rr = BigInteger.ONE.shiftLeft(MODULUS_BYTES * 8).modPow(BigInteger.valueOf(2), modulus);
        ByteBuffer struct = ByteBuffer.allocate(4 + 4 + MODULUS_BYTES + MODULUS_BYTES + 4)
                .order(ByteOrder.LITTLE_ENDIAN);
        struct.putInt(MODULUS_BYTES / 4);
        struct.putInt(n0inv);
        struct.put(littleEndian(modulus));
        struct.put(littleEndian(rr));
        struct.putInt(publicKey.getPublicExponent().intValue());
        return Base64.getEncoder().encodeToString(struct.array()) + " " + name;
    }

    /** Signs the 20-byte challenge from a legacy (non-TLS) ADB daemon. */
    byte[] signToken(byte[] token) throws GeneralSecurityException {
        if (token.length != 20) throw new GeneralSecurityException("Unexpected ADB token length");
        Signature signature = Signature.getInstance("NONEwithRSA");
        signature.initSign(privateKey);
        signature.update(SHA1_DIGEST_INFO);
        signature.update(token);
        return signature.sign();
    }

    /** Presents this identity as the client certificate of a TLS session. */
    X509ExtendedKeyManager keyManager() {
        return new X509ExtendedKeyManager() {
            @Override public String[] getClientAliases(String keyType, Principal[] issuers) {
                return new String[]{ALIAS};
            }
            @Override public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
                return ALIAS;
            }
            @Override public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) {
                return ALIAS;
            }
            @Override public String[] getServerAliases(String keyType, Principal[] issuers) {
                return null;
            }
            @Override public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
                return null;
            }
            @Override public X509Certificate[] getCertificateChain(String alias) {
                return new X509Certificate[]{certificate};
            }
            @Override public PrivateKey getPrivateKey(String alias) {
                return privateKey;
            }
        };
    }

    private static byte[] littleEndian(BigInteger value) {
        byte[] big = value.toByteArray();
        byte[] little = new byte[MODULUS_BYTES];
        for (int i = 0; i < MODULUS_BYTES && i < big.length; i++) {
            little[i] = big[big.length - 1 - i];
        }
        return little;
    }

    /** Builds the same shape of certificate that adb itself presents (C=US, O=Android, CN=Adb). */
    private X509Certificate selfSign() throws GeneralSecurityException {
        long now = System.currentTimeMillis();
        byte[] algorithm = der(0x30, OID_SHA256_WITH_RSA, new byte[]{0x05, 0x00});
        byte[] name = der(0x30,
                attribute(0x06, "US"), attribute(0x0a, "Android"), attribute(0x03, "Adb"));
        byte[] validity = der(0x30, utcTime(now - ONE_DAY_MS), utcTime(now + TEN_YEARS_MS));
        byte[] basicConstraints = der(0x30,
                new byte[]{0x06, 0x03, 0x55, 0x1d, 0x13},
                new byte[]{0x01, 0x01, (byte) 0xff},
                der(0x04, der(0x30, new byte[]{0x01, 0x01, (byte) 0xff})));
        byte[] tbs = der(0x30,
                der(0xa0, new byte[]{0x02, 0x01, 0x02}),
                new byte[]{0x02, 0x01, 0x01},
                algorithm, name, validity, name,
                publicKey.getEncoded(),
                der(0xa3, der(0x30, basicConstraints)));
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(privateKey);
        signer.update(tbs);
        byte[] signature = signer.sign();
        byte[] bitString = new byte[signature.length + 1];
        System.arraycopy(signature, 0, bitString, 1, signature.length);
        byte[] encoded = der(0x30, tbs, algorithm, der(0x03, bitString));
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(encoded));
    }

    private static byte[] attribute(int lastOidByte, String value) {
        byte[] oid = {0x06, 0x03, 0x55, 0x04, (byte) lastOidByte};
        return der(0x31, der(0x30, oid, der(0x13, value.getBytes(StandardCharsets.US_ASCII))));
    }

    private static byte[] utcTime(long millis) {
        SimpleDateFormat format = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return der(0x17, format.format(new Date(millis)).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] der(int tag, byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) length += part.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(length + 4);
        out.write(tag);
        if (length < 0x80) {
            out.write(length);
        } else if (length < 0x100) {
            out.write(0x81);
            out.write(length);
        } else {
            out.write(0x82);
            out.write(length >> 8);
            out.write(length);
        }
        for (byte[] part : parts) out.write(part, 0, part.length);
        return out.toByteArray();
    }
}
