package io.github.salazarprime.phonemirror;

import java.io.File;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.util.Arrays;
import java.util.Base64;

/** Host tests for the parts of the mirror client that need no Android device. */
public final class CoreTest {
    public static void main(String[] args) throws Exception {
        adbKeyHasAndroidPublicKeyFormAndStableStorage();
        spake2AgreesOnlyOnTheSamePassword();
        controlMessagesMatchScrcpyLayouts();
        spsGivesPictureSize();
        pairingDeliversKeyAndRejectsWrongCode();
        challengeAuthentication();
        tlsAuthentication();
        System.out.println("PHONE_MIRROR_CORE_OK");
    }

    /** Parses the text the way adbd does and checks the precomputed Montgomery values. */
    static PublicKey checkPublicKeyText(String text, AdbKey expected) throws Exception {
        int space = text.indexOf(' ');
        check(space > 0, "public key text needs a name");
        byte[] struct = Base64.getDecoder().decode(text.substring(0, space));
        check(struct.length == 524, "public key struct is " + struct.length + " bytes");
        ByteBuffer buffer = ByteBuffer.wrap(struct).order(ByteOrder.LITTLE_ENDIAN);
        check(buffer.getInt() == 64, "modulus must be 64 words");
        long n0inv = buffer.getInt() & 0xffffffffL;
        byte[] modulusLe = new byte[256];
        buffer.get(modulusLe);
        byte[] rrLe = new byte[256];
        buffer.get(rrLe);
        int exponent = buffer.getInt();
        BigInteger modulus = fromLittleEndian(modulusLe);
        BigInteger word = BigInteger.ONE.shiftLeft(32);
        check(modulus.multiply(BigInteger.valueOf(n0inv)).mod(word).equals(word.subtract(BigInteger.ONE)),
                "n0inv is not -1/n mod 2^32");
        check(fromLittleEndian(rrLe).equals(BigInteger.ONE.shiftLeft(4096).mod(modulus)), "rr is not R^2 mod n");
        check(exponent == 65537, "unexpected exponent");
        if (expected != null) check(modulus.equals(expected.publicKey.getModulus()), "modulus mismatch");
        return KeyFactory.getInstance("RSA").generatePublic(
                new RSAPublicKeySpec(modulus, BigInteger.valueOf(exponent)));
    }

    private static void adbKeyHasAndroidPublicKeyFormAndStableStorage() throws Exception {
        File directory = Files.createTempDirectory("phone-mirror-key").toFile();
        File file = new File(directory, "adb-key.pk8");
        AdbKey key = AdbKey.loadOrCreate(file);
        check(file.length() > 1000, "key was not stored");
        AdbKey again = AdbKey.loadOrCreate(file);
        check(key.publicKeyText("a").equals(again.publicKeyText("a")), "stored key did not reload");
        check(key.publicKeyText("me@phone").endsWith(" me@phone"), "name suffix");
        checkPublicKeyText(key.publicKeyText("me@phone"), key);

        key.certificate.verify(key.publicKey);
        key.certificate.checkValidity();
        check(key.certificate.getVersion() == 3, "certificate version");
        check(key.certificate.getBasicConstraints() >= 0, "certificate must be a CA like adb's");
        String subject = key.certificate.getSubjectX500Principal().getName();
        check(subject.contains("CN=Adb") && subject.contains("O=Android") && subject.contains("C=US"), subject);
        check(((RSAPublicKey) key.certificate.getPublicKey()).getModulus().equals(key.publicKey.getModulus()),
                "certificate carries a different key");

        Files.write(file.toPath(), new byte[]{1, 2, 3});
        AdbKey replaced = AdbKey.loadOrCreate(file);
        check(!replaced.publicKeyText("a").equals(key.publicKeyText("a")), "damaged key must be replaced");
        check(file.delete() && directory.delete(), "cleanup");
    }

    private static void spake2AgreesOnlyOnTheSamePassword() throws Exception {
        SecureRandom random = new SecureRandom();
        byte[] password = "123456-with-exported-key-material".getBytes(StandardCharsets.UTF_8);
        for (int round = 0; round < 8; round++) {
            Spake2 alice = new Spake2(true, AdbPairing.CLIENT_NAME, AdbPairing.SERVER_NAME);
            Spake2 bob = new Spake2(false, AdbPairing.SERVER_NAME, AdbPairing.CLIENT_NAME);
            byte[] fromAlice = alice.generateMessage(password, random);
            byte[] fromBob = bob.generateMessage(password, random);
            check(fromAlice.length == 32 && fromBob.length == 32, "message size");
            byte[] aliceKey = alice.processMessage(fromBob);
            check(aliceKey.length == 64, "key size");
            check(Arrays.equals(aliceKey, bob.processMessage(fromAlice)), "keys differ for the same password");
        }
        Spake2 alice = new Spake2(true, AdbPairing.CLIENT_NAME, AdbPairing.SERVER_NAME);
        Spake2 bob = new Spake2(false, AdbPairing.SERVER_NAME, AdbPairing.CLIENT_NAME);
        byte[] fromAlice = alice.generateMessage(password, random);
        byte[] fromBob = bob.generateMessage("654321".getBytes(StandardCharsets.UTF_8), random);
        check(!Arrays.equals(alice.processMessage(fromBob), bob.processMessage(fromAlice)),
                "different passwords must not agree");

        // y = 2 has no matching x on edwards25519.
        byte[] offCurve = new byte[32];
        offCurve[0] = 2;
        Spake2 victim = new Spake2(true, AdbPairing.CLIENT_NAME, AdbPairing.SERVER_NAME);
        victim.generateMessage(password, random);
        try {
            victim.processMessage(offCurve);
            throw new AssertionError("off-curve point accepted");
        } catch (java.security.GeneralSecurityException expected) {
            // Rejected.
        }
    }

    private static void controlMessagesMatchScrcpyLayouts() {
        check(hex(ControlMessages.key(ControlMessages.ACTION_UP, ControlMessages.KEYCODE_ENTER, 5, 0x41))
                .equals("0001000000420000000500000041"), "key layout");
        // Mirrors scrcpy's own serialisation test for a touch event.
        check(hex(ControlMessages.touch(ControlMessages.ACTION_DOWN, 0x1234567887654321L, 100, 200, 1080, 1920))
                .equals("02" + "00" + "1234567887654321" + "00000064" + "000000c8" + "0438" + "0780" + "ffff"
                        + "00000000" + "00000000"), "touch layout");
        check(hex(ControlMessages.touch(ControlMessages.ACTION_UP, 3, 1, 2, 3, 4)).startsWith("0201"), "touch up");
        check(hex(ControlMessages.touch(ControlMessages.ACTION_UP, 3, 1, 2, 3, 4)).substring(44, 48).equals("0000"),
                "a lifted finger has no pressure");
        check(hex(ControlMessages.scroll(260, 1026, 1080, 1920, 16, -16))
                .equals("03" + "00000104" + "00000402" + "0438" + "0780" + "7fff" + "8000" + "00000000"),
                "scroll layout");
        check(hex(ControlMessages.text("hé")).equals("010000000368c3a9"), "text layout");
        check(ControlMessages.text(repeat("a", 149) + "ééé").length == 5 + 155, "short text is not cut");
        byte[] cut = ControlMessages.text("a" + repeat("é", 200));
        check(cut.length == 5 + 299, "text must be cut on a character boundary, got " + (cut.length - 5));
        check(hex(ControlMessages.backOrScreenOn(ControlMessages.ACTION_DOWN)).equals("0400"), "back");
        check(hex(ControlMessages.displayPower(false)).equals("0a00"), "display power");
        check(hex(ControlMessages.rotate()).equals("0b"), "rotate");
    }

    private static void spsGivesPictureSize() {
        byte[] hd = unhex("00000001" + "6764001facd9405005bb011000000300100000030" + "3c0f1831960"
                + "00000001" + "68ebecb22c");
        H264Sps sps = H264Sps.find(hd, hd.length);
        check(sps != null && sps.width == 1280 && sps.height == 720, "1280x720 SPS: " + describe(sps));
        byte[] fullHd = unhex("000001" + "67640028acd940780227e584000003000400000300f03c60c658");
        sps = H264Sps.find(fullHd, fullHd.length);
        check(sps != null && sps.width == 1920 && sps.height == 1080, "1920x1080 SPS: " + describe(sps));
        check(H264Sps.find(unhex("0000000168ebecb22c"), 9) == null, "a PPS alone has no size");
        check(H264Sps.find(unhex("0000000167"), 5) == null, "a truncated SPS must not throw");
    }

    private static void pairingDeliversKeyAndRejectsWrongCode() throws Exception {
        AdbKey key = AdbKey.generate();
        try (PairingTestServer server = new PairingTestServer("482913")) {
            String guid = AdbPairing.pair("127.0.0.1", server.port, "482913", key, "me@phone", 5_000);
            check(PairingTestServer.GUID.equals(guid), "guid was " + guid);
            String delivered = server.awaitClientKey(5_000);
            check(key.publicKeyText("me@phone").equals(delivered), "server received a different key");
        }
        try (PairingTestServer server = new PairingTestServer("482913")) {
            try {
                AdbPairing.pair("127.0.0.1", server.port, "000000", key, "me@phone", 5_000);
                throw new AssertionError("wrong code was accepted");
            } catch (AdbPairing.WrongCodeException expected) {
                // The right failure.
            }
            check(server.awaitClientKey(5_000) == null, "server must not learn a key from a wrong code");
        }
    }

    private static void challengeAuthentication() throws Exception {
        AdbKey key = AdbKey.generate();
        // A key the device already trusts signs the challenge and gets in without a prompt.
        try (MockAdbd device = new MockAdbd(MockAdbd.Mode.CHALLENGE, key.publicKey, false)) {
            boolean[] prompted = new boolean[1];
            try (AdbConnection adb = AdbConnection.connect("127.0.0.1", device.port, key, "me@phone", 2_000,
                    () -> prompted[0] = true)) {
                check(!adb.isTls() && "Mock Phone".equals(adb.bannerProperty("ro.product.model")), adb.banner());
                check("hello".equals(adb.shell("echo hello").trim()), "shell after challenge");
                try {
                    adb.open("localabstract:nothing-here");
                    throw new AssertionError("refused service opened");
                } catch (AdbConnection.RefusedException expected) {
                    // Refusals are distinguishable from a dead link.
                }
                adb.ping(2_000);
            }
            check(!prompted[0] && device.offeredKey == null, "a trusted key must not be offered again");
        }
        // An unknown key is offered for approval, and approval lets it in.
        try (MockAdbd device = new MockAdbd(MockAdbd.Mode.CHALLENGE, null, true)) {
            boolean[] prompted = new boolean[1];
            try (AdbConnection adb = AdbConnection.connect("127.0.0.1", device.port, key, "me@phone", 2_000,
                    () -> prompted[0] = true)) {
                check("ok".equals(adb.shell("echo ok").trim()), "shell after approval");
            }
            check(prompted[0], "approval listener was not told");
            check(key.publicKeyText("me@phone").equals(device.offeredKey), "offered key text");
        }
        // Declining the prompt is reported as an authorization problem, not a network one.
        try (MockAdbd device = new MockAdbd(MockAdbd.Mode.CHALLENGE, AdbKey.generate().publicKey, false)) {
            try {
                AdbConnection.connect("127.0.0.1", device.port, key, "me@phone", 2_000, null).close();
                throw new AssertionError("unapproved key connected");
            } catch (AdbConnection.NotAuthorizedException expected) {
                // The right failure.
            }
        }
    }

    private static void tlsAuthentication() throws Exception {
        AdbKey key = AdbKey.generate();
        try (MockAdbd device = new MockAdbd(MockAdbd.Mode.TLS, key.publicKey, false)) {
            try (AdbConnection adb = AdbConnection.connect("127.0.0.1", device.port, key, "me@phone", 2_000, null)) {
                check(adb.isTls(), "connection should be encrypted");
                check("secure".equals(adb.shell("echo secure").trim()), "shell over TLS");
            }
            // The same device does not know a second key: that must read as "pair first".
            try {
                AdbConnection.connect("127.0.0.1", device.port, AdbKey.generate(), "other", 2_000, null).close();
                throw new AssertionError("unpaired key connected");
            } catch (AdbConnection.NotAuthorizedException expected) {
                // The right failure.
            }
        }
    }

    private static BigInteger fromLittleEndian(byte[] little) {
        byte[] big = new byte[little.length];
        for (int i = 0; i < little.length; i++) big[i] = little[little.length - 1 - i];
        return new BigInteger(1, big);
    }

    private static String describe(H264Sps sps) {
        return sps == null ? "none" : sps.width + "x" + sps.height;
    }

    private static String repeat(String text, int count) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < count; i++) out.append(text);
        return out.toString();
    }

    private static String hex(byte[] data) {
        StringBuilder out = new StringBuilder();
        for (byte b : data) out.append(String.format("%02x", b));
        return out.toString();
    }

    private static byte[] unhex(String text) {
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(text.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
