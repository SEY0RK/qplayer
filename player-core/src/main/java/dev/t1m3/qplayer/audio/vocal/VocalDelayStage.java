package dev.t1m3.qplayer.audio.vocal;

import dev.t1m3.qplayer.util.Logger;

import java.util.ArrayDeque;

/**
 * Platform-neutral fixed-delay separation stage used by the desktop host.
 *
 * <p>Mirrors the proven Android playback design (fixed delay + unified output
 * cursor + positioned separation blocks + 20 ms cross-fade) and adds the
 * first-use delay measurement agreed for Windows:
 *
 * <ol>
 *   <li>On the first use of separation, {@link #measureDelayMs()} runs three
 *       full STFT/MDX/ISTFT passes on a silent window using THIS playback
 *       engine (no second ONNX session), takes the maximum, and derives
 *       {@code D = step(859ms + inferMax + max(150ms, inferMax/6))}.</li>
 *   <li>The caller persists D and calls {@link #setPresetDelayMs(int)}. From
 *       then on D is fixed; playback starts with it from the first frame.</li>
 *   <li>Once {@code engaged}, the engine is drained every block regardless of
 *       {@link #setEnabled(boolean)} so switching separation on/off is a pure
 *       20 ms cross-fade with no catch-up cost.</li>
 * </ol>
 *
 * <p>Input/output is interleaved signed 16-bit PCM at 44.1 kHz, mono or stereo.
 * One instance belongs to one audio thread for {@link #process} / {@link #drain}
 * / {@link #flush}; setters are safe from the UI thread (volatile fields).
 */
public final class VocalDelayStage {

    public static final int SAMPLE_RATE = 44100;
    public static final int DEFAULT_DELAY_MS = 1500;
    public static final int MIN_DELAY_MS = 1000;
    public static final int MAX_DELAY_MS = 4000;

    private static final int XFADE_FRAMES = 882;          // 20 ms @ 44.1 kHz
    private static final int MAX_QUEUE = 16;
    private static final int CALIBRATION_RUNS = 3;
    private static final int DELAY_STEP_MS = 100;         // finer than Android's 250 ms step
    private static final int ALGO_WINDOW_MS =
            StreamingSeparator.CHUNK_FRAMES * 1000 / StreamingSeparator.SAMPLE_RATE; // 859

    private final String modelPath;
    private volatile int channels = 2;
    private volatile StreamingSeparator engine;
    private volatile boolean engineFailed;

    // ---- configuration ---------------------------------------------------
    private volatile int delayFrames = DEFAULT_DELAY_MS * SAMPLE_RATE / 1000;
    private volatile boolean enabled;
    private volatile boolean engaged;
    private volatile boolean hasPreset;
    private volatile float slider = 0.5f;

    // ---- dry ring (frames [outputCursor, inputCursor)) -------------------
    private short[] dryRing;
    private int dryRead, dryWrite, drySize;

    // ---- separated blocks, ordered by startFrame -------------------------
    private final ArrayDeque<StreamingSeparator.Segment> queue = new ArrayDeque<>();

    // ---- cursors (frames, relative to the current seek base) -------------
    private long outputCursor;
    private long inputCursor;
    private boolean primed;
    /** 0 = emitting dry, 1 = emitting separated; ramps over XFADE_FRAMES. */
    private float sepBlend;
    /** Smoothed slider position so dragging produces a continuous gain change, not block steps. */
    private float curSlider = 0.5f;

    // ---- diagnostics ------------------------------------------------------
    private long starvedBlocks;
    private long emittedSilenceFrames;

    public VocalDelayStage(String modelPath) {
        this.modelPath = modelPath;
    }

    // ---- engine / configuration ------------------------------------------

    /** Configure channel count. Reallocates the ring and drops any loaded engine when changed. */
    public synchronized boolean configure(int channels) {
        if (channels != 1 && channels != 2) return false;
        if (this.channels == channels && dryRing != null) return true;
        closeEngineLocked();
        this.channels = channels;
        int capFrames = MAX_DELAY_MS * SAMPLE_RATE / 1000
                + StreamingSeparator.CHUNK_FRAMES * 2;
        dryRing = new short[capFrames * channels];
        dryRead = dryWrite = drySize = 0;
        queue.clear();
        outputCursor = inputCursor = 0;
        primed = false;
        sepBlend = 0f;
        return true;
    }

    /** Create the native separator for the configured channel count (idempotent). */
    public synchronized boolean ensureEngine() {
        StreamingSeparator eng = engine;
        if (eng != null && eng.isReady()) return true;
        if (engineFailed) return false;
        try {
            StreamingSeparator created = new StreamingSeparator(modelPath, channels);
            if (!created.isReady()) {
                created.close();
                engineFailed = true;
                Logger.warn("vocal: separator engine not ready");
                return false;
            }
            engine = created;
            return true;
        } catch (Throwable t) {
            engineFailed = true;
            Logger.warn("vocal: separator init failed: " + t);
            return false;
        }
    }

    /** Background preload helper: configures channels and loads the model. */
    public boolean prewarm(int channels) {
        configure(channels);
        return ensureEngine();
    }

    public boolean isEngineReady() {
        StreamingSeparator eng = engine;
        return eng != null && eng.isReady();
    }

    private void closeEngineLocked() {
        StreamingSeparator eng = engine;
        engine = null;
        engineFailed = false;
        if (eng != null) {
            try { eng.close(); } catch (Throwable ignored) { }
        }
    }

    // ---- first-use delay measurement --------------------------------------

    /**
     * Run three timed full windows on silence using the playback engine and
     * derive the fixed delay. Returns milliseconds, or -1 when the engine is
     * unavailable / a pass failed. Does not modify the stage state; the caller
     * persists the result and calls {@link #setPresetDelayMs(int)}.
     */
    public int measureDelayMs() {
        if (!ensureEngine()) return -1;
        StreamingSeparator eng = engine;
        if (eng == null || !eng.isReady()) return -1;
        long maxNanos = 0;
        for (int i = 0; i < CALIBRATION_RUNS; i++) {
            long dt = eng.calibrateSilenceOnce();
            if (dt <= 0) return -1;
            if (dt > maxNanos) maxNanos = dt;
        }
        int inferMs = (int) (maxNanos / 1_000_000L);
        int margin = Math.max(150, inferMs / 6);
        int raw = ALGO_WINDOW_MS + inferMs + margin;
        int stepped = ((raw + DELAY_STEP_MS - 1) / DELAY_STEP_MS) * DELAY_STEP_MS;
        int delay = Math.max(MIN_DELAY_MS, Math.min(MAX_DELAY_MS, stepped));
        Logger.info("vocal: measured inferMax=" + inferMs + "ms algoMs=" + ALGO_WINDOW_MS
                + " margin=" + margin + "ms raw=" + raw + "ms -> delay=" + delay + "ms");
        return delay;
    }

    /**
     * Install a fixed delay (measured on this device or loaded from config) and
     * engage the delay from the first playback frame.
     */
    public void setPresetDelayMs(int ms) {
        if (ms <= 0) return;
        int clamped = Math.max(MIN_DELAY_MS, Math.min(MAX_DELAY_MS, ms));
        delayFrames = clamped * SAMPLE_RATE / 1000;
        hasPreset = true;
        engaged = true;
        Logger.info("vocal: fixed delay " + clamped + "ms (" + delayFrames
                + " frames), engaged from playback start");
    }

    /** Drop engagement after a failed measurement so playback stays zero-latency dry. */
    public void clearEngagement() {
        engaged = false;
        primed = false;
        sepBlend = 0f;
    }

    public boolean hasPreset() { return hasPreset; }
    public boolean isEngaged() { return engaged; }
    public int delayMs() { return delayFrames * 1000 / SAMPLE_RATE; }
    /** Latency the UI must subtract from the player position; 0 before engagement. */
    public int activeDelayMs() { return engaged ? delayMs() : 0; }

    // ---- controls ----------------------------------------------------------

    public void setEnabled(boolean on) { this.enabled = on; }
    public boolean isEnabled() { return enabled; }

    public void setSlider(float p) {
        if (Float.isNaN(p)) p = 0.5f;
        float clamped = Math.max(0f, Math.min(1f, p));
        this.slider = clamped;
        if (!primed) curSlider = clamped; // not emitting yet: no ramp needed
    }

    public boolean isPrimed() { return primed; }
    public long outputPositionFrames() { return outputCursor; }
    public long queuedBlocks() { return queue.size(); }
    public long starvedBlocks() { return starvedBlocks; }

    public String diagnostics() {
        StreamingSeparator eng = engine;
        return "primed=" + primed + " queue=" + queue.size()
                + " out=" + outputCursor + " in=" + inputCursor
                + " lead=" + (inputCursor - outputCursor)
                + " starved=" + starvedBlocks + " silence=" + emittedSilenceFrames
                + " delayMs=" + delayMs()
                + " rtFactor=" + (eng == null ? "n/a" : String.format("%.2f", eng.lastRealtimeFactor()))
                + " inferAvgMs=" + (eng == null ? -1 : eng.averageInferenceMs());
    }

    // ---- audio path --------------------------------------------------------

    /**
     * Process one interleaved int16 block in place. When not engaged this is a
     * byte-for-byte passthrough; when engaged it writes dry PCM into the delay
     * ring, drains the engine (regardless of {@link #enabled}), emits silence
     * until primed and otherwise emits the mixed output at the output cursor.
     */
    public void process(short[] pcm, int frames) {
        if (frames <= 0) return;
        short[] ring = dryRing;
        if (!engaged || ring == null) return;
        int ch = channels;
        int samples = frames * ch;
        writeDry(pcm, samples, ch);
        inputCursor += frames;

        StreamingSeparator eng = engine;
        if (eng != null && eng.isReady()) {
            eng.feed(pcm, 0, frames);
            // Drain regardless of `enabled`: keeping the queue in lock-step is what
            // makes both toggle directions a pure 20 ms cross-fade.
            StreamingSeparator.Segment seg;
            while ((seg = eng.poll()) != null) {
                if (seg.endFrame() <= outputCursor) continue;
                while (queue.size() >= MAX_QUEUE) queue.pollFirst();
                queue.addLast(seg);
            }
        }

        if (!primed) {
            if (inputCursor >= delayFrames) {
                primed = true;
                // Nothing audible was emitted during priming, so start directly at the
                // requested blend instead of cross-fading from dry (which would leak the
                // other stem for the first 20 ms after every seek).
                sepBlend = enabled ? 1f : 0f;
                Logger.info("vocal: PRIMED in=" + inputCursor + " delay=" + delayFrames);
            } else {
                java.util.Arrays.fill(pcm, 0, samples, (short) 0);
                emittedSilenceFrames += frames;
                return;
            }
        }

        emitFrames(pcm, frames, ch);
        outputCursor += frames;
    }

    /**
     * Emit the remaining delayed dry/separated audio after the decoder reached
     * EOF. Returns frames written (0 when the delay ring is empty).
     */
    public int drain(short[] out, int maxFrames) {
        short[] ring = dryRing;
        if (!engaged || ring == null || drySize <= 0 || maxFrames <= 0) return 0;
        int ch = channels;
        int availFrames = drySize / ch;
        if (availFrames <= 0) return 0;
        int frames = Math.min(maxFrames, availFrames);
        if (!primed) {
            // Track shorter than the delay window: emit the remaining dry tail.
            primed = true;
            readDry(out, frames * ch);
            outputCursor += frames;
            return frames;
        }
        emitFrames(out, frames, ch);
        outputCursor += frames;
        return frames;
    }

    private void emitFrames(short[] out, int frames, int ch) {
        int samples = frames * ch;
        readDry(out, samples);

        StreamingSeparator eng = engine;
        boolean sepPossible = enabled && eng != null && eng.isReady();

        float targetSlider = slider;
        int rampFrames = Math.max(1, Math.min(frames, XFADE_FRAMES));
        float startSlider = curSlider;
        float step = 1f / XFADE_FRAMES;

        StreamingSeparator.Segment cur = null;
        int starvedFrames = 0;
        long starvedAt = -1;

        for (int f = 0; f < frames; f++) {
            float s = f < rampFrames ? startSlider + (targetSlider - startSlider) * ((float) f / rampFrames) : targetSlider;
            float dg = s <= 0.5f ? 1f : 2f * (1f - s);
            float vg = 2f * s - 1f;
            long pos = outputCursor + f;
            if (cur == null || pos < cur.startFrame || pos >= cur.endFrame()) {
                cur = findSegmentAt(pos);
            }
            boolean haveSep = sepPossible && cur != null;
            if (sepPossible && !haveSep) {
                if (starvedAt < 0) starvedAt = pos;
                starvedFrames++;
            }

            float target = haveSep ? 1f : 0f;
            if (sepBlend < target) sepBlend = Math.min(target, sepBlend + step);
            else if (sepBlend > target) sepBlend = Math.max(target, sepBlend - step);

            // Starved: no separated data covers this frame, so keep dry and let the
            // blend decay on its own (substituting dry for voc would fade out).
            if (sepBlend <= 0f || !haveSep) continue;

            int base = f * ch;
            int segOff = (int) (pos - cur.startFrame) * ch;
            for (int c = 0; c < ch; c++) {
                short dry = out[base + c];
                int so = segOff + c;
                short voc = so >= 0 && so < cur.pcm.length ? cur.pcm[so] : dry;
                float mixed = dry * dg + voc * vg;
                float blended = dry + (mixed - dry) * sepBlend;
                int v = (int) blended;
                if (v > Short.MAX_VALUE) v = Short.MAX_VALUE;
                if (v < Short.MIN_VALUE) v = Short.MIN_VALUE;
                out[base + c] = (short) v;
            }
        }

        curSlider = targetSlider;

        if (sepPossible && starvedFrames > 0) {
            starvedBlocks++;
            if (starvedBlocks <= 30) {
                long first = queue.isEmpty() ? -1 : queue.peekFirst().startFrame;
                Logger.warn("vocal: STARVED out=" + outputCursor + " starvedFrames=" + starvedFrames
                        + "/" + frames + " firstAt=" + starvedAt + " queue=" + queue.size()
                        + " firstSeg=" + first + " in=" + inputCursor
                        + " lead=" + (inputCursor - outputCursor));
            }
        }
    }

    private StreamingSeparator.Segment findSegmentAt(long pos) {
        for (StreamingSeparator.Segment s : queue) {
            if (pos >= s.startFrame && pos < s.endFrame()) return s;
            if (s.startFrame > pos) break;
        }
        return null;
    }

    // ---- dry ring ---------------------------------------------------------

    private void writeDry(short[] src, int samples, int ch) {
        int cap = dryRing.length;
        if (cap == 0) return;
        int free = cap - drySize;
        if (samples > free) {
            int drop = samples - free;
            drop -= drop % ch;
            dryRead = (dryRead + drop) % cap;
            drySize -= drop;
            Logger.warn("vocal: dry ring overrun, dropped " + (drop / ch) + " frames");
        }
        int contiguous = Math.min(samples, cap - dryWrite);
        System.arraycopy(src, 0, dryRing, dryWrite, contiguous);
        if (contiguous < samples) {
            System.arraycopy(src, contiguous, dryRing, 0, samples - contiguous);
        }
        dryWrite = (dryWrite + samples) % cap;
        drySize += samples;
    }

    private void readDry(short[] dst, int samples) {
        int cap = dryRing.length;
        int n = Math.min(samples, drySize);
        int contiguous = Math.min(n, cap - dryRead);
        System.arraycopy(dryRing, dryRead, dst, 0, contiguous);
        if (contiguous < n) System.arraycopy(dryRing, 0, dst, contiguous, n - contiguous);
        for (int i = n; i < samples; i++) dst[i] = 0;
        int advance = Math.min(samples, drySize);
        dryRead = (dryRead + advance) % cap;
        drySize -= advance;
    }

    /**
     * Feed pre-roll source frames (decoded slightly BEFORE the seek target) only into
     * the separator engine, not into the dry output ring. Pair with
     * {@link #flushWithPreroll()} so the first segment covers output frame 0 and seek
     * never needs to fall back to dry for the initial 6656 frames.
     */
    public void feedPreroll(short[] pcm, int frames) {
        if (frames <= 0) return;
        StreamingSeparator eng = engine;
        if (eng != null && eng.isReady()) eng.feed(pcm, 0, frames);
    }

    /** Seek / track switch without engine pre-roll. */
    public void flush() { flushInternal(false); }

    /**
     * Seek / track switch with engine pre-roll: engine base starts at
     * {@code -EXTRACT_OFFSET}; the caller must then feed exactly
     * {@link StreamingSeparator#EXTRACT_OFFSET} source frames via {@link #feedPreroll}
     * before passing post-target frames to {@link #process}.
     */
    public void flushWithPreroll() { flushInternal(true); }

    private void flushInternal(boolean prerollBase) {
        dryRead = dryWrite = drySize = 0;
        queue.clear();
        outputCursor = 0;
        inputCursor = 0;
        primed = false;
        sepBlend = 0f;
        curSlider = slider;
        StreamingSeparator eng = engine;
        if (eng != null) {
            if (prerollBase) eng.resetAt(-StreamingSeparator.EXTRACT_OFFSET);
            else eng.reset();
        }
        Logger.info("vocal: FLUSH" + (prerollBase ? " (preroll)" : ""));
    }

    public void close() {
        synchronized (this) {
            closeEngineLocked();
        }
    }
}
