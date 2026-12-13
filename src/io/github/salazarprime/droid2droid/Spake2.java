package io.github.salazarprime.droid2droid;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * SPAKE2 over edwards25519 exactly as BoringSSL's {@code spake25519} computes it,
 * which is what ADB pairing uses. BoringSSL's M and N points and its password-scalar
 * adjustment differ from RFC 9382, so a generic SPAKE2 library does not interoperate.
 *
 * This runs once per pairing on a six-digit code that expires with the dialog, so it
 * favours being small and checkable over constant-time arithmetic.
 */
final class Spake2 {
    static final int MESSAGE_SIZE = 32;

    private static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger ORDER = BigInteger.ONE.shiftLeft(252)
            .add(new BigInteger("27742317777372353535851937790883648493"));
    private static final BigInteger D = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    private static final BigInteger SQRT_MINUS_ONE =
            BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).shiftRight(2), P);
    private static final BigInteger[] IDENTITY = {BigInteger.ZERO, BigInteger.ONE};
    private static final BigInteger[] BASE = decode(hex(
            "5866666666666666666666666666666666666666666666666666666666666666"));
    private static final BigInteger[] M = decode(hex(
            "5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"));
    private static final BigInteger[] N = decode(hex(
            "10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"));

    private final boolean alice;
    private final byte[] myName;
    private final byte[] theirName;
    private BigInteger privateScalar;
    private BigInteger passwordScalar;
    private byte[] passwordHash;
    private byte[] myMessage;

    /** Alice is the pairing client; Bob is the device being paired with. */
    Spake2(boolean alice, byte[] myName, byte[] theirName) {
        this.alice = alice;
        this.myName = myName.clone();
        this.theirName = theirName.clone();
    }

    byte[] generateMessage(byte[] password, SecureRandom random) throws GeneralSecurityException {
        if (myMessage != null) throw new IllegalStateException("Message already generated");
        byte[] seed = new byte[64];
        random.nextBytes(seed);
        // Multiplying by the cofactor clears small-order components of the peer's point.
        privateScalar = littleEndian(seed).mod(ORDER).shiftLeft(3);

        passwordHash = MessageDigest.getInstance("SHA-512").digest(password);
        BigInteger scalar = littleEndian(passwordHash).mod(ORDER);
        // BoringSSL makes the scalar a multiple of eight by adding multiples of the group
        // order, checking each low bit of the running total in turn.
        if (scalar.testBit(0)) scalar = scalar.add(ORDER);
        if (scalar.testBit(1)) scalar = scalar.add(ORDER.shiftLeft(1));
        if (scalar.testBit(2)) scalar = scalar.add(ORDER.shiftLeft(2));
        passwordScalar = scalar;

        BigInteger[] masked = add(multiply(BASE, privateScalar), multiply(alice ? M : N, passwordScalar));
        myMessage = encode(masked);
        return myMessage.clone();
    }

    /** Returns the 64-byte shared key, or throws if the peer's message is not a curve point. */
    byte[] processMessage(byte[] theirMessage) throws GeneralSecurityException {
        if (myMessage == null) throw new IllegalStateException("Generate a message first");
        if (theirMessage.length != MESSAGE_SIZE) throw new GeneralSecurityException("Bad SPAKE2 message size");
        BigInteger[] theirs = decode(theirMessage);
        if (theirs == null) throw new GeneralSecurityException("SPAKE2 message is not on the curve");
        BigInteger[] unmasked = add(theirs, negate(multiply(alice ? N : M, passwordScalar)));
        byte[] shared = encode(multiply(unmasked, privateScalar));

        MessageDigest transcript = MessageDigest.getInstance("SHA-512");
        updateWithLength(transcript, alice ? myName : theirName);
        updateWithLength(transcript, alice ? theirName : myName);
        updateWithLength(transcript, alice ? myMessage : theirMessage);
        updateWithLength(transcript, alice ? theirMessage : myMessage);
        updateWithLength(transcript, shared);
        updateWithLength(transcript, passwordHash);
        return transcript.digest();
    }

    private static void updateWithLength(MessageDigest digest, byte[] data) {
        byte[] length = new byte[8];
        for (int i = 0; i < 8; i++) length[i] = (byte) ((long) data.length >>> (8 * i));
        digest.update(length);
        digest.update(data);
    }

    // Affine twisted-Edwards arithmetic (a = -1). The addition law is complete on this
    // curve, so the same formula covers doubling, the identity and small-order points.

    private static BigInteger[] add(BigInteger[] a, BigInteger[] b) {
        BigInteger x1y2 = a[0].multiply(b[1]);
        BigInteger x2y1 = b[0].multiply(a[1]);
        BigInteger y1y2 = a[1].multiply(b[1]);
        BigInteger x1x2 = a[0].multiply(b[0]);
        BigInteger product = D.multiply(x1x2).mod(P).multiply(y1y2).mod(P);
        BigInteger x = x1y2.add(x2y1).multiply(BigInteger.ONE.add(product).modInverse(P)).mod(P);
        BigInteger y = y1y2.add(x1x2).multiply(BigInteger.ONE.subtract(product).mod(P).modInverse(P)).mod(P);
        return new BigInteger[]{x, y};
    }

    private static BigInteger[] negate(BigInteger[] point) {
        return new BigInteger[]{point[0].negate().mod(P), point[1]};
    }

    private static BigInteger[] multiply(BigInteger[] point, BigInteger scalar) {
        BigInteger[] result = IDENTITY;
        for (int bit = scalar.bitLength() - 1; bit >= 0; bit--) {
            result = add(result, result);
            if (scalar.testBit(bit)) result = add(result, point);
        }
        return result;
    }

    private static byte[] encode(BigInteger[] point) {
        byte[] out = new byte[32];
        byte[] big = point[1].toByteArray();
        for (int i = 0; i < 32 && i < big.length; i++) out[i] = big[big.length - 1 - i];
        if (point[0].testBit(0)) out[31] |= (byte) 0x80;
        return out;
    }

    private static BigInteger[] decode(byte[] encoded) {
        byte[] copy = encoded.clone();
        boolean oddX = (copy[31] & 0x80) != 0;
        copy[31] &= 0x7f;
        BigInteger y = littleEndian(copy);
        if (y.compareTo(P) >= 0) return null;
        BigInteger ySquared = y.multiply(y).mod(P);
        BigInteger u = ySquared.subtract(BigInteger.ONE).mod(P);
        BigInteger v = D.multiply(ySquared).add(BigInteger.ONE).mod(P);
        BigInteger xSquared = u.multiply(v.modInverse(P)).mod(P);
        BigInteger x = xSquared.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P);
        if (!x.multiply(x).mod(P).equals(xSquared)) {
            x = x.multiply(SQRT_MINUS_ONE).mod(P);
            if (!x.multiply(x).mod(P).equals(xSquared)) return null;
        }
        if (x.testBit(0) != oddX) x = x.negate().mod(P);
        return new BigInteger[]{x, y};
    }

    private static BigInteger littleEndian(byte[] bytes) {
        byte[] big = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) big[i] = bytes[bytes.length - 1 - i];
        return new BigInteger(1, big);
    }

    private static byte[] hex(String text) {
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(text.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }
}
