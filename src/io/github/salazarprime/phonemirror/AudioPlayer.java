package io.github.salazarprime.phonemirror;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

import java.io.IOException;

/** Plays the mirrored phone's sound, which arrives as uncompressed 48 kHz stereo. */
final class AudioPlayer {
    interface Listener {
        /** The other phone could not share its sound (it needs Android 11 or newer, unlocked). */
        void onAudioUnavailable();
    }

    private static final int BYTES_PER_FRAME = 2 * ScrcpySession.AUDIO_CHANNELS;
    private static final int FRAMES_PER_MS = ScrcpySession.AUDIO_SAMPLE_RATE / 1000;
    /** What is kept waiting in normal running: enough to cover ordinary Wi-Fi jitter. */
    private static final int CUSHION_FRAMES = FRAMES_PER_MS * 60;
    /** More than this waiting means the sound has fallen noticeably behind the picture. */
    private static final int BACKLOG_FRAMES = FRAMES_PER_MS * 150;

    private AudioPlayer() {
    }

    /** Runs until the session ends. Reads the stream even when it cannot play, so it never backs up. */
    static void start(ScrcpySession session, Listener listener) {
        Thread thread = new Thread(() -> run(session, listener), "mirror-audio");
        thread.setDaemon(true);
        thread.start();
    }

    private static void run(ScrcpySession session, Listener listener) {
        AudioTrack track = null;
        try {
            if (session.readAudioCodec() != ScrcpySession.AUDIO_CODEC_RAW) {
                listener.onAudioUnavailable();
                return;
            }
            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(ScrcpySession.AUDIO_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build();
            int minimum = AudioTrack.getMinBufferSize(ScrcpySession.AUDIO_SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            // Room for a fifth of a second, so a burst after a Wi-Fi hiccup is not lost at once.
            int bufferBytes = Math.max(minimum, FRAMES_PER_MS * 200 * BYTES_PER_FRAME);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track.play();
            ScrcpySession.Packet packet = new ScrcpySession.Packet();
            int written = 0;
            boolean playing = false;
            boolean catchingUp = false;
            while (true) {
                session.readAudioPacket(packet);
                if (packet.config) continue;
                // Sound that queues up plays late for the rest of the session, behind the
                // picture. So when too much is waiting (after a network stall), skip ahead
                // until only a short cushion is left. The start counts as a backlog too:
                // Android plays nothing until a new track has been filled to the top.
                int played = track.getPlaybackHeadPosition();
                if (!playing && played != 0) {
                    playing = true;
                    catchingUp = true;
                }
                if (playing && written - played > (catchingUp ? CUSHION_FRAMES : BACKLOG_FRAMES)) {
                    catchingUp = true;
                    continue;
                }
                catchingUp = false;
                int accepted = track.write(packet.data, 0, packet.length, AudioTrack.WRITE_NON_BLOCKING);
                if (accepted > 0) written += accepted / BYTES_PER_FRAME;
            }
        } catch (IOException | RuntimeException ended) {
            // The session closed, or this phone could not open an audio output.
        } finally {
            if (track != null) track.release();
        }
    }
}
