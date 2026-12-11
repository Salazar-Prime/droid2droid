package io.github.salazarprime.phonemirror;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * Drives the real client code against a running device or emulator from the host:
 * connect, run a shell command, start the mirror, read video, inject input.
 *
 * Usage: DeviceProbe host port keyFile serverJar [pair pairingPort code] [audio]
 */
public final class DeviceProbe {
    public static void main(String[] args) throws Exception {
        String host = args[0];
        int port = Integer.parseInt(args[1]);
        AdbKey key = AdbKey.loadOrCreate(new File(args[2]));
        byte[] serverJar = Files.readAllBytes(Paths.get(args[3]));
        boolean audio = false;
        for (int i = 4; i < args.length; i++) {
            if ("pair".equals(args[i])) {
                String guid = AdbPairing.pair(host, Integer.parseInt(args[i + 1]), args[i + 2], key,
                        "phone-mirror-probe", 10_000);
                System.out.println("paired guid=" + guid);
                i += 2;
            } else if ("audio".equals(args[i])) {
                audio = true;
            }
        }

        long started = System.currentTimeMillis();
        try (AdbConnection adb = AdbConnection.connect(host, port, key, "phone-mirror-probe", 5_000,
                () -> System.out.println("approval needed on the device"))) {
            System.out.println("connected tls=" + adb.isTls() + " model=" + adb.bannerProperty("ro.product.model")
                    + " maxPayload=" + adb.maxPayload() + " in " + (System.currentTimeMillis() - started) + " ms");
            String echoed = adb.shell("echo probe-$((6*7))").trim();
            check("probe-42".equals(echoed), "shell output was: " + echoed);
            adb.ping(3_000);

            // A payload larger than one packet exercises write flow control and chunking.
            byte[] large = new byte[900_000];
            for (int i = 0; i < large.length; i++) large[i] = (byte) (i * 31 + (i >> 8));
            AdbSync.push(adb, large, "/data/local/tmp/phone-mirror-probe.bin", 0644);
            String size = adb.shell("stat -c %s /data/local/tmp/phone-mirror-probe.bin; "
                    + "rm /data/local/tmp/phone-mirror-probe.bin").trim();
            check("900000".equals(size), "pushed size was: " + size);

            ScrcpySession.Options options = new ScrcpySession.Options();
            options.maxSize = 1280;
            options.audio = audio;
            started = System.currentTimeMillis();
            try (ScrcpySession session = ScrcpySession.start(adb, serverJar, options)) {
                System.out.println("mirror started in " + (System.currentTimeMillis() - started) + " ms: "
                        + session.deviceName + " " + session.width + "x" + session.height
                        + " codec=" + Integer.toHexString(session.videoCodec));
                check(session.videoCodec == ScrcpySession.CODEC_H264, "unexpected codec");

                if (audio) {
                    int codec = session.readAudioCodec();
                    System.out.println("audio codec=" + Integer.toHexString(codec));
                    if (codec == ScrcpySession.AUDIO_CODEC_RAW) {
                        ScrcpySession.Packet sound = new ScrcpySession.Packet();
                        int bytes = 0;
                        for (int i = 0; i < 20; i++) {
                            session.readAudioPacket(sound);
                            bytes += sound.length;
                        }
                        System.out.println("audio packets=20 bytes=" + bytes);
                    }
                }

                ScrcpySession.Packet packet = new ScrcpySession.Packet();
                session.readVideoPacket(packet);
                check(packet.config, "first packet should carry codec parameters");
                H264Sps sps = H264Sps.find(packet.data, packet.length);
                check(sps != null, "no SPS in the first packet");
                check(sps.width == session.width && sps.height == session.height,
                        "SPS says " + sps.width + "x" + sps.height);
                session.readVideoPacket(packet);
                check(packet.keyFrame && !packet.config, "second packet should be a key frame");

                // Input: wake the screen, open the notification shade (which redraws), then go home.
                session.send(ControlMessages.backOrScreenOn(ControlMessages.ACTION_DOWN));
                session.send(ControlMessages.backOrScreenOn(ControlMessages.ACTION_UP));
                session.send(ControlMessages.expandNotifications());
                int frames = 0;
                long bytes = 0;
                long until = System.currentTimeMillis() + 2_500;
                Thread closer = new Thread(() -> {
                    try {
                        Thread.sleep(3_000);
                    } catch (InterruptedException ignored) {
                        return;
                    }
                    session.send(ControlMessages.collapsePanels());
                    session.send(ControlMessages.key(ControlMessages.ACTION_DOWN, ControlMessages.KEYCODE_HOME, 0, 0));
                    session.send(ControlMessages.key(ControlMessages.ACTION_UP, ControlMessages.KEYCODE_HOME, 0, 0));
                });
                closer.start();
                String focusDuring = null;
                while (System.currentTimeMillis() < until) {
                    session.readVideoPacket(packet);
                    frames++;
                    bytes += packet.length;
                }
                focusDuring = adb.shell("dumpsys window | grep -E 'mCurrentFocus|NotificationShade.*isVisible' | head -3");
                closer.join();
                Thread.sleep(700);
                System.out.println("frames after input=" + frames + " bytes=" + bytes);
                System.out.println("focus with shade open: " + focusDuring.trim().replace('\n', ' '));
                check(frames >= 3, "expanding the notification shade should have redrawn the screen");
                check(focusDuring.contains("NotificationShade"), "the notification shade did not open");
                System.out.println("server log: " + session.serverLog().replace('\n', '|'));
            }
            // The link must stay usable after a session ends.
            check("still-here".equals(adb.shell("echo still-here").trim()), "connection died with the session");
        }
        System.out.println("DEVICE_PROBE_OK");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
