package io.github.salazarprime.droid2droid;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Decodes the mirrored phone's H.264 stream straight onto a surface, favouring low delay. */
final class VideoDecoder {
    private static final long INPUT_WAIT_US = 20_000;
    private static final long OUTPUT_WAIT_US = 20_000;

    private final Surface surface;
    private MediaCodec codec;
    private Thread renderer;
    private volatile boolean rendering;

    VideoDecoder(Surface surface) {
        this.surface = surface;
    }

    /**
     * Starts a decoder for a new set of codec parameters. The other phone sends new
     * parameters whenever its picture size changes (rotation, folding), and a fresh
     * decoder is the one way every device handles that reliably.
     */
    void configure(byte[] parameters, int length, int width, int height) throws IOException {
        release();
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(width * height, 1024 * 1024));
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        if (Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        MediaCodec created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            created.configure(format, surface, null, 0);
            created.start();
        } catch (RuntimeException e) {
            created.release();
            throw new IOException("This phone could not start its video decoder", e);
        }
        codec = created;
        rendering = true;
        renderer = new Thread(() -> render(created), "mirror-render");
        renderer.start();
        queue(parameters, length, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
    }

    void decode(ScrcpySession.Packet packet) throws IOException {
        if (codec == null) return;
        queue(packet.data, packet.length, packet.ptsUs, packet.keyFrame ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
    }

    void release() {
        rendering = false;
        if (renderer != null) {
            try {
                renderer.join(1_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            renderer = null;
        }
        if (codec != null) {
            try {
                codec.stop();
            } catch (RuntimeException ignored) {
                // Already failed; releasing is what matters.
            }
            codec.release();
            codec = null;
        }
    }

    private void queue(byte[] data, int length, long ptsUs, int flags) throws IOException {
        try {
            while (rendering) {
                int index = codec.dequeueInputBuffer(INPUT_WAIT_US);
                if (index < 0) continue;
                ByteBuffer buffer = codec.getInputBuffer(index);
                if (buffer == null || buffer.capacity() < length) {
                    // Too large for this decoder: give the buffer back empty and wait for the next frame.
                    codec.queueInputBuffer(index, 0, 0, ptsUs, 0);
                    return;
                }
                buffer.clear();
                buffer.put(data, 0, length);
                codec.queueInputBuffer(index, 0, length, ptsUs, flags);
                return;
            }
        } catch (RuntimeException e) {
            throw new IOException("The video decoder stopped", e);
        }
    }

    private void render(MediaCodec target) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            while (rendering) {
                int index = target.dequeueOutputBuffer(info, OUTPUT_WAIT_US);
                // Show every frame as soon as it is decoded; a mirror has no use for pacing.
                if (index >= 0) target.releaseOutputBuffer(index, true);
            }
        } catch (RuntimeException ended) {
            // The decoder was stopped or its surface went away; the feeding side reports it.
        }
    }
}
