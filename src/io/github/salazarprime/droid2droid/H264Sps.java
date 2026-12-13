package io.github.salazarprime.droid2droid;

/**
 * Reads the picture size out of an H.264 sequence parameter set. The mirrored phone
 * announces its size once, then only a new parameter set says it has rotated.
 */
final class H264Sps {
    final int width;
    final int height;

    private H264Sps(int width, int height) {
        this.width = width;
        this.height = height;
    }

    /** Finds the SPS in an Annex-B buffer (start-code separated); null if there is none or it is malformed. */
    static H264Sps find(byte[] data, int length) {
        for (int i = 0; i + 3 < length; i++) {
            if (data[i] != 0 || data[i + 1] != 0 || data[i + 2] != 1) continue;
            int start = i + 3;
            if ((data[start] & 0x1f) != 7) continue;
            int end = length;
            for (int j = start; j + 2 < length; j++) {
                if (data[j] == 0 && data[j + 1] == 0 && (data[j + 2] == 1 || data[j + 2] == 0)) {
                    end = j;
                    break;
                }
            }
            try {
                return parse(unescape(data, start + 1, end));
            } catch (RuntimeException malformed) {
                return null;
            }
        }
        return null;
    }

    private static H264Sps parse(byte[] payload) {
        Bits bits = new Bits(payload);
        int profile = bits.read(8);
        bits.read(16);
        bits.unsignedExpGolomb();
        int chromaFormat = 1;
        boolean separateColourPlane = false;
        if (profile == 100 || profile == 110 || profile == 122 || profile == 244 || profile == 44
                || profile == 83 || profile == 86 || profile == 118 || profile == 128 || profile == 138
                || profile == 139 || profile == 134 || profile == 135) {
            chromaFormat = bits.unsignedExpGolomb();
            if (chromaFormat == 3) separateColourPlane = bits.read(1) == 1;
            bits.unsignedExpGolomb();
            bits.unsignedExpGolomb();
            bits.read(1);
            if (bits.read(1) == 1) {
                int lists = chromaFormat == 3 ? 12 : 8;
                for (int i = 0; i < lists; i++) {
                    if (bits.read(1) == 1) skipScalingList(bits, i < 6 ? 16 : 64);
                }
            }
        }
        bits.unsignedExpGolomb();
        int picOrderCountType = bits.unsignedExpGolomb();
        if (picOrderCountType == 0) {
            bits.unsignedExpGolomb();
        } else if (picOrderCountType == 1) {
            bits.read(1);
            bits.signedExpGolomb();
            bits.signedExpGolomb();
            int cycle = bits.unsignedExpGolomb();
            for (int i = 0; i < cycle; i++) bits.signedExpGolomb();
        }
        bits.unsignedExpGolomb();
        bits.read(1);
        int widthInMacroblocks = bits.unsignedExpGolomb() + 1;
        int heightInMapUnits = bits.unsignedExpGolomb() + 1;
        int frameMacroblocksOnly = bits.read(1);
        if (frameMacroblocksOnly == 0) bits.read(1);
        bits.read(1);
        int cropLeft = 0;
        int cropRight = 0;
        int cropTop = 0;
        int cropBottom = 0;
        if (bits.read(1) == 1) {
            cropLeft = bits.unsignedExpGolomb();
            cropRight = bits.unsignedExpGolomb();
            cropTop = bits.unsignedExpGolomb();
            cropBottom = bits.unsignedExpGolomb();
        }
        boolean monochromeOrPlanar = chromaFormat == 0 || separateColourPlane;
        int cropUnitX = monochromeOrPlanar || chromaFormat == 3 ? 1 : 2;
        int cropUnitY = (monochromeOrPlanar || chromaFormat != 1 ? 1 : 2) * (2 - frameMacroblocksOnly);
        int width = widthInMacroblocks * 16 - (cropLeft + cropRight) * cropUnitX;
        int height = heightInMapUnits * 16 * (2 - frameMacroblocksOnly) - (cropTop + cropBottom) * cropUnitY;
        if (width <= 0 || height <= 0 || width > 16384 || height > 16384) {
            throw new IllegalArgumentException("Implausible picture size");
        }
        return new H264Sps(width, height);
    }

    private static void skipScalingList(Bits bits, int size) {
        int last = 8;
        int next = 8;
        for (int i = 0; i < size; i++) {
            if (next != 0) next = (last + bits.signedExpGolomb() + 256) % 256;
            if (next != 0) last = next;
        }
    }

    /** Removes the emulation-prevention byte from every 00 00 03 sequence. */
    private static byte[] unescape(byte[] data, int start, int end) {
        byte[] out = new byte[end - start];
        int length = 0;
        int zeros = 0;
        for (int i = start; i < end; i++) {
            byte value = data[i];
            if (zeros >= 2 && value == 3) {
                zeros = 0;
                continue;
            }
            zeros = value == 0 ? zeros + 1 : 0;
            out[length++] = value;
        }
        byte[] exact = new byte[length];
        System.arraycopy(out, 0, exact, 0, length);
        return exact;
    }

    private static final class Bits {
        private final byte[] data;
        private int position;

        Bits(byte[] data) {
            this.data = data;
        }

        int read(int count) {
            int value = 0;
            for (int i = 0; i < count; i++) {
                int bit = (data[position >> 3] >> (7 - (position & 7))) & 1;
                value = (value << 1) | bit;
                position++;
            }
            return value;
        }

        int unsignedExpGolomb() {
            int zeros = 0;
            while (read(1) == 0) {
                if (++zeros > 31) throw new IllegalArgumentException("Bad exp-Golomb code");
            }
            return (1 << zeros) - 1 + read(zeros);
        }

        int signedExpGolomb() {
            int code = unsignedExpGolomb();
            return (code & 1) == 1 ? (code + 1) / 2 : -(code / 2);
        }
    }
}
