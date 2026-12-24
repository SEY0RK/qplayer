package dev.t1m3.qplayer.desktop.audio;

/**
 * Streaming linear resampler for interleaved 16-bit PCM, used only when the
 * vocal separation stage is engaged and the decoded source is not 44.1 kHz
 * (the separation model is fixed at 44.1 kHz).
 *
 * <p>State carries one frame of history and a fractional position across
 * chunks, so output is continuous across arbitrary chunk boundaries. Linear
 * interpolation is intentional: this is a playback-only adaptation and the
 * cost must stay negligible next to ONNX inference.
 */
final class PcmResampler {

    private final double ratio;       // source frames per output frame
    private final int channels;
    private final short[] prevLast;
    private boolean hasPrev;
    private double pos;               // position in the current input chunk (can start slightly < 0)

    PcmResampler(int sourceRate, int targetRate, int channels) {
        this.ratio = (double) sourceRate / (double) targetRate;
        this.channels = channels;
        this.prevLast = new short[channels];
    }

    /**
     * Resample up to {@code maxOutFrames} frames from {@code in} into {@code out}.
     *
     * @param inFrames number of interleaved frames in {@code in}
     * @return number of frames written to {@code out}
     */
    int process(short[] in, int inFrames, short[] out, int maxOutFrames) {
        if (inFrames <= 0 || maxOutFrames <= 0) return 0;
        int outFrames = 0;
        double p = pos;
        while (outFrames < maxOutFrames) {
            int i0 = (int) Math.floor(p);
            double frac = p - i0;
            int i1 = i0 + 1;
            if (i1 > inFrames - 1) break;
            for (int c = 0; c < channels; c++) {
                short s0;
                if (i0 < 0) s0 = hasPrev ? prevLast[c] : in[c];
                else s0 = in[i0 * channels + c];
                short s1 = in[i1 * channels + c];
                float v = s0 + (s1 - s0) * (float) frac;
                int iv = Math.round(v);
                if (iv > Short.MAX_VALUE) iv = Short.MAX_VALUE;
                if (iv < Short.MIN_VALUE) iv = Short.MIN_VALUE;
                out[outFrames * channels + c] = (short) iv;
            }
            outFrames++;
            p += ratio;
        }
        pos = p - inFrames;
        int lastBase = (inFrames - 1) * channels;
        for (int c = 0; c < channels; c++) prevLast[c] = in[lastBase + c];
        hasPrev = true;
        return outFrames;
    }
}
