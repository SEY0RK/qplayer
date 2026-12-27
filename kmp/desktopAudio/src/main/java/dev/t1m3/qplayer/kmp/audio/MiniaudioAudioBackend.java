package dev.t1m3.qplayer.kmp.audio;

import dev.t1m3.qplayer.audio.AudioBackend;
import dev.t1m3.qplayer.util.Logger;

import com.example.media.audio.VocalRemovalProcessor;
import dev.t1m3.qplayer.audio.vocal.StreamingSeparator;
import dev.t1m3.qplayer.audio.vocal.VocalDelayStage;
import dev.t1m3.qplayer.store.AppDirs;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link AudioBackend} over miniaudio. A single decoder thread owns the output
 * and keeps its PCM ring topped up from a {@link PcmSource}; control methods
 * mutate atomics the loop polls. miniaudio's device thread drains the ring and
 * counts the frames it played, which is the playhead the UI reads off a volatile.
 *
 * <p>miniaudio follows default-output changes on WASAPI and CoreAudio, and
 * PulseAudio moves the stream server-side. A device that disappears is reopened
 * and refilled from the last published position.
 */
public final class MiniaudioAudioBackend implements AudioBackend {

    /** Ring depth and priming in decoder chunks of 16 KiB: 16 primed chunks are
     *  ~1.5 s of 44.1 kHz stereo before a track starts sounding; the full ring of
     *  48 builds ~4.5 s of cushion against a mid-song stall while the download
     *  is ahead. Fine-grained chunks keep seek/pause refill cheap. */
    private static final int RING_CHUNKS = 48;
    private static final int PRIME_CHUNKS = 16;
    private static final int CHUNK_BYTES = 16 * 1024;
    /** Low-latency queue used while vocal separation is available. */
    private static final int VOCAL_CHUNK_BYTES = 8 * 1024;
    private static final int VOCAL_RING_CHUNKS = 6;
    private static final int VOCAL_PRIME_CHUNKS = 2;
    private static final String VOCAL_CONFIG_NAME = "vocal-delay.json";
    private static final String KEY_DELAY_MS = "delay_ms_v1";
    private static final long DEVICE_RETRY_NANOS = 400_000_000L;

    private final AtomicBoolean playing = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    /** -1 = no seek pending; ≥0 = jump to that ms on the next loop pass. */
    private final AtomicLong seekTargetMs = new AtomicLong(-1L);
    /** Distinguishes rapid replacements even when the same path/URL is replayed. */
    private final AtomicLong sourceRevision = new AtomicLong();
    private final AtomicBoolean simulatedLoss = new AtomicBoolean();
    private final boolean nullOutput;

    private volatile String source;
    private volatile Map<String, String> sourceHeaders = Collections.emptyMap();
    private volatile float volume = 0.8f;
    private volatile Thread audioThread;
    private volatile Runnable onComplete;
    private volatile Runnable onStarted;
    private volatile Runnable onError;
    /** Frozen at play(), guarded by this, not replaced by setters for a later request. */
    private Runnable requestOnComplete;
    private Runnable requestOnStarted;
    private Runnable requestOnError;
    /** Guarded by this; a prepared decoder and its queued PCM survive an ordinary pause. */
    private boolean decoderReady;
    private volatile long positionMs = 0L;
    private volatile long durationMs = 0L;
    /** Published before decoder construction; controls cancel IO, never native decoders. */
    private volatile SeekableByteSource activeBytes;
    private volatile SeekableByteSource liveBytesInUse;

    // Output + current-track format. Audio-thread only.
    private MiniaudioOutput output;
    private int sampleRate = 44100;
    private int channels = 2;
    private boolean outputLost;
    private boolean outputNeedsReprime;
    private long nextReopenNanos;
    /** One reopen-failure warning per outage; cleared by the next successful reopen. */
    private boolean reopenFailureLogged;
    private int seenReroutes;
    private byte[] stagingChunk;
    private long seekBaseMs = 0L;

    // ---- vocal separation (fixed-delay stage) ----
    private VocalDelayStage vocalStage;
    private File vocalConfigFile;
    private boolean vocalAvailable;
    private boolean vocalMeasureRequested;
    private int sourceSampleRate = 44100;
    private PcmResampler resampler;
    private byte[] vocalOutBytes = new byte[VOCAL_CHUNK_BYTES];
    private short[] pcmShortIn = new short[VOCAL_CHUNK_BYTES];
    private short[] pcmShortOut = new short[VOCAL_CHUNK_BYTES];
    private int prerollFramesRemaining;
    private volatile boolean vocalOn;
    private volatile boolean vocalFailed;
    private volatile int vocalMixPercent = 50;
    private volatile int vocalDelayMs = VocalDelayStage.DEFAULT_DELAY_MS;
    private volatile String cachePendingPath;
    private volatile String cacheCompletePath;

    public MiniaudioAudioBackend() {
        this(false);
    }

    /** @param nullOutput play into miniaudio's silent null device (tests) */
    MiniaudioAudioBackend(boolean nullOutput) {
        this.nullOutput = nullOutput;
        initVocal();
        stagingChunk = new byte[chunkBytes()];
    }

    @Override
    public void play(String src, long startMs) {
        play(src, Collections.emptyMap(), startMs);
    }

    @Override
    public synchronized void play(String src, Map<String, String> headers, long startMs) {
        if (src == null || src.isEmpty()) return;
        long target = Math.max(0L, startMs);
        this.source = src;
        this.sourceHeaders = headers == null || headers.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        // Drop a previous remote track's cache binding before the audio thread can
        // see the new source; a stale binding would switch a local file to it.
        // bindGrowingCache() re-applies a real binding right after play().
        this.cachePendingPath = null;
        this.cacheCompletePath = null;
        requestOnComplete = onComplete;
        requestOnStarted = onStarted;
        requestOnError = onError;
        decoderReady = false;
        sourceRevision.incrementAndGet();
        cancelReads();
        // Publish the new track's baseline synchronously, so media sessions never
        // see the old track's final position while the new one opens.
        seekTargetMs.set(target);
        positionMs = target;
        playing.set(true);
        ensureAudioThread();
    }

    @Override
    public synchronized void pause() {
        playing.set(false);
        // Only an unfinished open needs cancellation. Reopening a prepared source on
        // resume discards queued PCM, repeats decoder seeking and restarts onStarted.
        if (!decoderReady) {
            sourceRevision.incrementAndGet();
            seekTargetMs.set(positionMs);
            cancelReads();
        }
    }

    @Override
    public synchronized void resume() {
        if (source != null) playing.set(true);
    }

    @Override
    public boolean isPlaying() {
        return playing.get();
    }

    @Override
    public void seek(long ms) {
        long target = Math.max(0L, ms);
        seekTargetMs.set(target);
        positionMs = target;
    }

    @Override
    public long position() {
        return positionMs;
    }

    @Override
    public long duration() {
        return durationMs;
    }

    @Override
    public void setVolume(float v) {
        volume = Math.max(0f, Math.min(1f, v));
    }

    @Override
    public void setOnComplete(Runnable callback) {
        this.onComplete = callback;
    }

    @Override
    public void setOnStarted(Runnable callback) {
        this.onStarted = callback;
    }

    @Override
    public void setOnError(Runnable callback) {
        this.onError = callback;
    }

    @Override
    public void bindGrowingCache(String pendingPath, String completePath, long durationMs) {
        this.cachePendingPath = pendingPath;
        this.cacheCompletePath = completePath;
    }

    @Override
    public synchronized void release() {
        shuttingDown.set(true);
        playing.set(false);
        sourceRevision.incrementAndGet();
        cancelReads();
        Thread t = audioThread;
        if (t != null) t.interrupt();
    }

    /** Behave as if the output device disappeared; the loop reopens it. */
    void simulateOutputLoss() {
        simulatedLoss.set(true);
    }

    private void cancelReads() {
        SeekableByteSource active = activeBytes;
        SeekableByteSource live = liveBytesInUse;
        if (active != null) active.close();
        if (live != null && live != active) live.close();
    }

    private synchronized void activateBytes(SeekableByteSource bytes, long revision) throws IOException {
        if (shuttingDown.get() || revision != sourceRevision.get() || (!playing.get() && !decoderReady)) {
            bytes.close();
            throw new java.io.InterruptedIOException("audio request cancelled");
        }
        activeBytes = bytes;
    }

    private void ensureAudioThread() {
        if (audioThread != null && audioThread.isAlive()) return;
        Thread t = new Thread(this::audioLoop, "qplayer-audio");
        t.setDaemon(true);
        audioThread = t;
        t.start();
    }

    private void audioLoop() {
        try {
            output = new MiniaudioOutput(nullOutput);
        } catch (Throwable e) {
            Logger.exception(e);
            return;
        }
        try {
            while (!shuttingDown.get()) {
                // After a decoder failure, do not silently reopen the same source at 0
                // while paused. Wait for the controller's error handler to request a
                // retry (play() publishes a seek target) or for normal playback state.
                if (!followOutput() || !playing.get()) {
                    try {
                        Thread.sleep(60L);
                    } catch (InterruptedException e) {
                        break;
                    }
                    continue;
                }
                boolean reachedEnd = false;
                long attemptRevision;
                Runnable attemptComplete;
                Runnable attemptStarted;
                Runnable attemptError;
                synchronized (this) {
                    attemptRevision = sourceRevision.get();
                    attemptComplete = requestOnComplete;
                    attemptStarted = requestOnStarted;
                    attemptError = requestOnError;
                }
                try {
                    reachedEnd = playCurrentSource(attemptRevision, attemptStarted);
                } catch (InterruptedException e) {
                    // Shutdown interrupts this thread mid-sleep; that is the way out.
                    Thread.currentThread().interrupt();
                    break;
                } catch (Throwable e) {
                    synchronized (this) {
                        if (shuttingDown.get() || attemptRevision != sourceRevision.get()) continue;
                        playing.set(false);
                    }
                    Logger.exception(e);
                    if (attemptError != null) attemptError.run();
                }
                if (reachedEnd) {
                    synchronized (this) {
                        if (attemptRevision != sourceRevision.get() || !playing.get()) continue;
                        playing.set(false);
                    }
                    if (attemptComplete != null) attemptComplete.run();
                }
            }
        } finally {
            output.close();
        }
    }

    /** Play {@link #source} until it ends, the source changes, or shutdown.
     *  @return true only on a natural end-of-track (so the loop fires onComplete). */
    private boolean playCurrentSource(long expectedRevision, Runnable startedCallback) throws Exception {
        long openRevision;
        String openSrc;
        Map<String, String> openHeaders;
        long startMs;
        synchronized (this) {
            openRevision = sourceRevision.get();
            openSrc = source;
            openHeaders = sourceHeaders;
            if (openRevision != expectedRevision || openSrc == null || !playing.get()) return false;
            startMs = Math.max(0L, seekTargetMs.getAndSet(-1L));
        }
        boolean remote = openSrc.startsWith("http://") || openSrc.startsWith("https://");
        long tOpen0 = System.currentTimeMillis();
        final SeekableByteSource liveBytes;
        PcmSource pcm;
        if (remote) {
            liveBytes = SeekableByteSource.open(openSrc, openHeaders);
            try {
                activateBytes(liveBytes, openRevision);
                liveBytesInUse = liveBytes;
                pcm = PcmSource.decode(new UnclosedByteSource(liveBytes));
            } catch (IOException | RuntimeException e) {
                liveBytes.close();
                throw e;
            }
        } else {
            liveBytes = null;
            pcm = new FfmpegPcmSource(openSrc);
        }
        Logger.info("audio: timing PcmSource.open() {}ms", System.currentTimeMillis() - tOpen0);
        feedLive = liveBytes;
        feedCache = null;
        feedMode = remote ? 0 : 1;
        feedLastCheckMs = 0L;
        feedLastSwitchMs = 0L;
        feedRevision = openRevision;
        try {
            if (!remote && openRevision != sourceRevision.get()) return false;
            sampleRate = pcm.sampleRate();
            channels = Math.max(1, Math.min(2, pcm.channels()));
            durationMs = pcm.durationMs();
            ensureOutput();
            configureVocalForTrack();

            seekBaseMs = startMs > 0 ? pcm.seek(startMs) : 0L;
            long tPrime0 = System.currentTimeMillis();
            boolean primed = primeFromCurrent(pcm);
            Logger.info("audio: timing primeFromCurrent {}ms, total open-to-play {}ms",
                    System.currentTimeMillis() - tPrime0, System.currentTimeMillis() - tOpen0);
            boolean draining = !primed;
            boolean startPending = true;
            boolean started = false;
            // Opening/priming can take long enough for play() to replace the request.
            // Do not announce or start the stale decoder; in particular, its
            // onStarted must not cancel the new track's volume transition.
            synchronized (this) {
                if (openRevision != sourceRevision.get()) return false;
                decoderReady = true;
            }

            while (!shuttingDown.get()) {
                // A different track requested → bail so the loop reopens it.
                if (openRevision != sourceRevision.get()) return false;
                if (!followOutput()) {
                    Thread.sleep(60L);
                    continue;
                }

                long seek = seekTargetMs.getAndSet(-1L);
                if (seek >= 0L || outputNeedsReprime) {
                    // A reopened device starts empty; resume from the last published position.
                    configureVocalForTrack();
                    long target = seek >= 0L ? seek : positionMs;
                    if (measureVocalIfNeeded(pcm)) {
                        outputNeedsReprime = false;
                        startPending = true;
                        draining = false;
                        continue;
                    }
                    long preRollMs = vocalPreRollMs(target);
                    seekBaseMs = pcm.seek(Math.max(0L, target - preRollMs)) + preRollMs;
                    draining = !primeFromCurrent(pcm);
                    outputNeedsReprime = false;
                    startPending = true;
                }

                output.setVolume(volume);

                if (!playing.get()) {
                    if (output.running()) output.stop();
                    publishPosition(openRevision);
                    Thread.sleep(20L);
                    continue;
                }
                if ((startPending || !output.running()) && output.queuedFrames() > 0) {
                    if (!output.start()) {
                        markOutputLost("could not start");
                        continue;
                    }
                    startPending = false;
                    if (!started) {
                        started = true;
                        if (startedCallback != null) startedCallback.run();
                    }
                }

                if (!draining) draining = !fillRing(pcm);

                PcmSource switched = maybeSwitchFeed(pcm, output.queuedFrames() / framesPerChunk());
                if (switched != pcm) {
                    pcm = switched;
                    draining = false;
                }
                if (draining && output.queuedFrames() == 0
                        && (vocalStage == null || !vocalStage.isEngaged())) {
                    publishPosition(openRevision);
                    return true; // natural end of track
                }

                publishPosition(openRevision);
                Thread.sleep(8L);
            }
            return false;
        } finally {
            synchronized (this) {
                if (openRevision == sourceRevision.get()) decoderReady = false;
            }
            if (output.isOpen()) output.flush();
            try { pcm.close(); } catch (Throwable ignored) { }
            if (feedCache != null) {
                try { feedCache.close(); } catch (Throwable ignored) { }
                feedCache = null;
            }
            if (liveBytes != null) liveBytes.close();
            feedLive = null;
            activeBytes = null;
            liveBytesInUse = null;
        }
    }

    private static final long FEED_CHECK_MS = 400L;
    private static final long FEED_COOLDOWN_MS = 2_000L;
    private static final long CACHE_AHEAD_BYTES = 64L * 1024L;
    private SeekableByteSource feedLive;
    private GrowingFileByteSource feedCache;
    private int feedMode; // 0 live, 1 cache
    private long feedLastCheckMs;
    private long feedLastSwitchMs;
    private long feedRevision;

    /** @param queuedChunks decoded chunks still waiting in the ring */
    private PcmSource maybeSwitchFeed(PcmSource pcm, int queuedChunks) throws Exception {
        // Feed switching only makes sense for a remote stream shadowed by a
        // background cache download; a local file has nothing to switch to.
        if (feedLive == null || !(feedLive instanceof HttpByteSource)) return pcm;
        long now = System.currentTimeMillis();
        if (now - feedLastCheckMs < FEED_CHECK_MS) return pcm;
        feedLastCheckMs = now;
        if (now - feedLastSwitchMs < FEED_COOLDOWN_MS) return pcm;

        String completePath = cacheCompletePath;
        String pendingPath = cachePendingPath;
        java.io.File complete = completePath == null ? null : new java.io.File(completePath);
        boolean completeReady = complete != null && complete.isFile() && complete.length() > 0;
        long cacheLen = 0L;
        if (completeReady && complete != null) cacheLen = complete.length();
        else if (pendingPath != null) {
            java.io.File pending = new java.io.File(pendingPath);
            if (pending.isFile()) cacheLen = pending.length();
        }
        long liveDl = feedLive.downloadedBytes();
        boolean starving = queuedChunks <= 3;

        if (completeReady && feedMode != 1 && starving && !pcm.hasBuffered(chunkBytes() / 4)) {
            return switchToCache(pcm, completePath, true, now, "complete cache");
        }
        if (feedMode == 1 && completeReady && feedCache != null) {
            feedCache.markComplete();
            return pcm;
        }
        if (feedMode == 0 && starving && cacheLen > liveDl + CACHE_AHEAD_BYTES) {
            String path = completeReady ? completePath : pendingPath;
            if (path != null && new java.io.File(path).isFile()) {
                return switchToCache(pcm, path, completeReady, now,
                        "live stalled, cache ahead " + cacheLen + " vs " + liveDl);
            }
        }
        if (feedMode == 1 && !completeReady && liveDl > cacheLen + CACHE_AHEAD_BYTES) {
            Logger.info("audio: live recovered, switching back from cache");
            pcm.close();
            if (feedCache != null) {
                feedCache.close();
                feedCache = null;
            }
            activateBytes(feedLive, feedRevision);
            PcmSource next = PcmSource.decode(new UnclosedByteSource(feedLive));
            retune(pcm, next, positionMs);
            feedMode = 0;
            feedLastSwitchMs = now;
            return next;
        }
        return pcm;
    }

    private PcmSource switchToCache(PcmSource pcm, String path, boolean complete,
                                    long now, String reason) throws Exception {
        Logger.info("audio: switching to {} ({})", path, reason);
        pcm.close();
        if (feedCache != null) {
            feedCache.close();
            feedCache = null;
        }
        feedCache = new GrowingFileByteSource(path, complete, cacheCompletePath);
        activateBytes(feedCache, feedRevision);
        PcmSource next = PcmSource.decode(feedCache);
        retune(pcm, next, positionMs);
        feedMode = 1;
        feedLastSwitchMs = now;
        return next;
    }

    private void retune(PcmSource previous, PcmSource pcm, long posMs) throws Exception {
        if (previous instanceof Mp3PcmSource oldMp3 && pcm instanceof Mp3PcmSource newMp3) {
            newMp3.reuseSeekIndex(oldMp3);
        }
        sampleRate = pcm.sampleRate();
        channels = Math.max(1, Math.min(2, pcm.channels()));
        long reported = pcm.durationMs();
        if (reported > 0) durationMs = reported;
        ensureOutput();
        seekBaseMs = posMs > 0 ? pcm.seek(posMs) : 0L;
        boolean primed = primeFromCurrent(pcm);
        if (playing.get() && primed && output.queuedFrames() > 0 && !output.start()) {
            markOutputLost("could not start");
        }
    }

    private int framesPerChunk() {
        int frameBytes = channels * 2;
        return chunkBytes() / frameBytes;
    }

    /** Open the device for the current format unless it already matches. */
    private void ensureOutput() {
        if (vocalAvailable) {
            sourceSampleRate = sampleRate;
            sampleRate = VocalDelayStage.SAMPLE_RATE;
            resampler = null;
        }
        if (outputLost || output.matches(sampleRate, channels)) return;
        if (output.open(sampleRate, channels, ringChunks() * framesPerChunk())) {
            seenReroutes = output.reroutes();
            Logger.info("audio: opened output {} ({} Hz, {} ch)", output.describe(), sampleRate, channels);
        } else {
            markOutputLost("could not open");
        }
    }

    /**
     * Notice a lost device and reopen it at most every {@link #DEVICE_RETRY_NANOS}.
     * @return false while the output is unusable; the caller holds position
     */
    private boolean followOutput() {
        if (simulatedLoss.getAndSet(false)) markOutputLost("simulated loss");
        if (output.isOpen() && output.lost()) markOutputLost("device stopped");
        if (output.isOpen()) {
            int reroutes = output.reroutes();
            if (reroutes != seenReroutes) {
                seenReroutes = reroutes;
                Logger.info("audio: output rerouted to {} (position {} ms)", output.describe(), positionMs);
            }
        }
        if (!outputLost) return true;
        long now = System.nanoTime();
        if (now - nextReopenNanos < 0) return false;
        if (!output.open(sampleRate, channels, ringChunks() * framesPerChunk())) {
            nextReopenNanos = now + DEVICE_RETRY_NANOS;
            if (!reopenFailureLogged) {
                reopenFailureLogged = true;
                Logger.warn("audio: could not reopen output; retrying");
            }
            return false;
        }
        outputLost = false;
        reopenFailureLogged = false;
        seenReroutes = output.reroutes();
        Logger.info("audio: reopened output {} (position {} ms)", output.describe(), positionMs);
        return true;
    }

    private void markOutputLost(String reason) {
        outputNeedsReprime = true;
        if (outputLost) return;
        outputLost = true;
        nextReopenNanos = System.nanoTime();
        Logger.warn("audio: output unavailable ({}); holding playback position {} ms", reason, positionMs);
    }

    /** Flush the ring and prime it. @return false only after a real EOF;
     *  an empty, temporarily starved ring remains eligible for refill. */
    private boolean primeFromCurrent(PcmSource pcm) throws Exception {
        output.flush();
        for (int chunk = 0; chunk < primeChunks(); chunk++) {
            int frames = decodeChunk(pcm);
            if (frames < 0) return true;
            if (frames == 0) return false;
        }
        return true;
    }

    /** @return false when the decoder hit a real EOF. */
    private boolean fillRing(PcmSource pcm) throws Exception {
        while (true) {
            int frames = decodeChunk(pcm);
            if (frames < 0) return true;
            if (frames == 0) return false;
        }
    }

    /** Decode one chunk of PCM into the ring.
     *  @return frame count, 0 at EOF, or -1 when the ring is full or the remote
     *  download has not caught up yet (caller must retry, not treat as end of track). */
    private int decodeChunk(PcmSource pcm) throws Exception {
        int frameBytes = channels * 2;
        VocalDelayStage stage = vocalStage;
        if (stage != null && stage.isEngaged()) {
            int targetOutFrames = VOCAL_CHUNK_BYTES / frameBytes;
            for (int guard = 0; guard < 128; guard++) {
                int srcRate = sourceSampleRate;
                int inFramesWanted = srcRate == 44100
                        ? targetOutFrames
                        : (int) Math.ceil(targetOutFrames * (double) srcRate / 44100.0) + 2;
                int wantBytes = inFramesWanted * frameBytes;
                if (stagingChunk.length < wantBytes) stagingChunk = new byte[wantBytes];
                int bufferedBytes = Math.max(frameBytes, wantBytes / 4);
                if (!pcm.hasBuffered(bufferedBytes)) return -1;
                int got = 0;
                boolean eof = false;
                while (got < wantBytes) {
                    int r = pcm.read(stagingChunk, got, wantBytes - got);
                    if (r < 0) { eof = true; break; }
                    if (r == 0) break;
                    got += r;
                }
                got -= got % frameBytes;
                if (got <= 0) return eof ? 0 : -1;
                int framesIn = got / frameBytes;
                int samplesIn = framesIn * channels;
                if (pcmShortIn.length < samplesIn) pcmShortIn = new short[samplesIn];
                for (int i = 0; i < samplesIn; i++) {
                    int lo = stagingChunk[i * 2] & 0xFF;
                    int hi = stagingChunk[i * 2 + 1] & 0xFF;
                    pcmShortIn[i] = (short) (lo | (hi << 8));
                }
                int framesOut;
                short[] outShorts;
                if (srcRate == 44100) {
                    framesOut = framesIn;
                    outShorts = pcmShortIn;
                } else {
                    if (resampler == null) resampler = new PcmResampler(srcRate, 44100, channels);
                    int maxOut = targetOutFrames + 8;
                    if (pcmShortOut.length < maxOut * channels) pcmShortOut = new short[maxOut * channels];
                    framesOut = resampler.process(pcmShortIn, framesIn, pcmShortOut, maxOut);
                    outShorts = pcmShortOut;
                }
                if (prerollFramesRemaining > 0) {
                    int take = (int) Math.min((long) framesOut, prerollFramesRemaining);
                    stage.feedPreroll(outShorts, take);
                    prerollFramesRemaining -= take;
                    if (take >= framesOut) continue;
                    int rem = framesOut - take;
                    System.arraycopy(outShorts, take * channels, outShorts, 0, rem * channels);
                    framesOut = rem;
                }
                if (framesOut <= 0) continue;
                stage.process(outShorts, framesOut);
                if (!stage.isPrimed()) continue;
                if (output.freeFrames() < framesOut) return -1;
                int outSamples = framesOut * channels;
                if (vocalOutBytes.length < outSamples * 2) vocalOutBytes = new byte[outSamples * 2];
                for (int i = 0; i < outSamples; i++) {
                    short v = outShorts[i];
                    vocalOutBytes[i * 2] = (byte) (v & 0xFF);
                    vocalOutBytes[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
                }
                return output.write(vocalOutBytes, 0, framesOut);
            }
            return -1;
        }
        int want = chunkBytes() - (chunkBytes() % frameBytes);
        if (stagingChunk.length < want) stagingChunk = new byte[want];
        if (output.freeFrames() < want / frameBytes) return -1;
        int bufferedBytes = Math.max(frameBytes, want / 4);
        int got = 0;
        boolean eof = false;
        while (got < want) {
            if (!pcm.hasBuffered(bufferedBytes)) break;
            int r = pcm.read(stagingChunk, got, want - got);
            if (r < 0) { eof = true; break; }
            if (r == 0) break;
            got += r;
        }
        got -= got % frameBytes;
        if (got <= 0) return eof ? 0 : -1;
        return output.write(stagingChunk, 0, got / frameBytes);
    }


    // ---- vocal separation helpers -----------------------------------------

    private int chunkBytes() { return vocalAvailable ? VOCAL_CHUNK_BYTES : CHUNK_BYTES; }
    private int ringChunks() { return vocalAvailable ? VOCAL_RING_CHUNKS : RING_CHUNKS; }
    private int primeChunks() { return vocalAvailable ? VOCAL_PRIME_CHUNKS : PRIME_CHUNKS; }

    private long vocalPreRollMs(long target) {
        VocalDelayStage stage = vocalStage;
        prerollFramesRemaining = 0;
        if (stage == null || !stage.isEngaged() || target < 200 || sourceSampleRate != 44100) return 0L;
        prerollFramesRemaining = StreamingSeparator.EXTRACT_OFFSET;
        return StreamingSeparator.EXTRACT_OFFSET * 1000L / StreamingSeparator.SAMPLE_RATE;
    }

    public boolean supportsVocalMix() { return vocalAvailable; }

    public void setVocalOn(boolean on) {
        vocalOn = on;
        vocalFailed = false;
        VocalDelayStage stage = vocalStage;
        if (stage != null && !stage.hasPreset()) vocalMeasureRequested = true;
    }

    public void setVocalMix(int percent) {
        vocalMixPercent = Math.max(0, Math.min(100, percent));
        VocalDelayStage stage = vocalStage;
        if (stage != null) stage.setSlider(vocalMixPercent / 100f);
    }

    public int vocalState() {
        if (!vocalAvailable) return -1;
        if (!vocalOn) return 0;
        if (vocalFailed) return 4;
        VocalDelayStage stage = vocalStage;
        if (stage == null) return 0;
        if (!stage.hasPreset()) return 1;
        if (!stage.isPrimed()) return 2;
        return 3;
    }

    public int vocalDelayMs() { return vocalDelayMs; }

    private void initVocal() {
        File dir = resolveVocalDir();
        if (dir == null) {
            Logger.info("vocal: runtime directory not found; feature disabled");
            return;
        }
        File model = new File(dir, "vocal_separation_core.bin");
        if (!model.isFile() || model.length() < 1_000_000L) {
            Logger.warn("vocal: model missing at " + model);
            return;
        }
        if (!VocalRemovalProcessor.ensureLoaded(dir)) {
            Logger.warn("vocal: native library load failed from " + dir);
            return;
        }
        vocalConfigFile = AppDirs.configFile(VOCAL_CONFIG_NAME).toFile();
        VocalDelayStage stage = new VocalDelayStage(model.getAbsolutePath());
        int saved = readSavedDelay();
        if (saved > 0) {
            stage.setPresetDelayMs(saved);
            vocalDelayMs = stage.delayMs();
        }
        vocalStage = stage;
        vocalAvailable = true;
        Logger.info("vocal: runtime ready at " + dir + " (preset=" + saved + "ms)");
        if (saved > 0) {
            Thread preload = new Thread(() -> {
                try { stage.prewarm(2); } catch (Throwable t) { Logger.warn("vocal: preload failed: " + t); }
            }, "qplayer-vocal-preload");
            preload.setDaemon(true);
            preload.start();
        }
    }

    private static File resolveVocalDir() {
        String prop = System.getProperty("qplayer.vocal.dir", "").trim();
        if (!prop.isEmpty()) {
            File d = new File(prop);
            if (d.isDirectory()) return d;
        }
        File[] candidates = new File[] {
            new File("app/vocal"),
            new File("vocal"),
            new File("kmp/desktopApp/native/vocal"),
        };
        for (File d : candidates) {
            if (d.isDirectory() && new File(d, "vocal_separation_core.bin").isFile()) return d;
        }
        return null;
    }

    private int readSavedDelay() {
        try {
            File f = vocalConfigFile;
            if (f == null || !f.isFile()) return 0;
            String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            int idx = text.indexOf(KEY_DELAY_MS);
            if (idx < 0) return 0;
            int colon = text.indexOf(':', idx + KEY_DELAY_MS.length());
            if (colon < 0) return 0;
            int p = colon + 1;
            while (p < text.length() && !Character.isDigit(text.charAt(p))) p++;
            int end = p;
            while (end < text.length() && Character.isDigit(text.charAt(end))) end++;
            if (end == p) return 0;
            int ms = Integer.parseInt(text.substring(p, end));
            if (ms >= VocalDelayStage.MIN_DELAY_MS && ms <= VocalDelayStage.MAX_DELAY_MS) return ms;
        } catch (Throwable t) { Logger.warn("vocal: read delay config failed: " + t); }
        return 0;
    }

    private void saveDelay(int ms) {
        try {
            File f = vocalConfigFile;
            if (f == null) return;
            File parent = f.getParentFile();
            if (parent != null) parent.mkdirs();
            Files.write(f.toPath(), ("{\"" + KEY_DELAY_MS + "\":" + ms + "}").getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) { Logger.warn("vocal: save delay config failed: " + t); }
    }

    private void configureVocalForTrack() {
        VocalDelayStage stage = vocalStage;
        if (stage == null) return;
        stage.configure(channels);
        stage.setSlider(vocalMixPercent / 100f);
        stage.setEnabled(vocalOn && stage.isEngaged());
        if (stage.isEngaged() && !stage.ensureEngine()) {
            Logger.warn("vocal: engine unavailable; falling back to original PCM");
            stage.clearEngagement();
            vocalFailed = true;
        }
    }

    /** First-use delay measurement: three silent passes on this engine, then fix D. */
    private boolean measureVocalIfNeeded(PcmSource pcm) {
        VocalDelayStage stage = vocalStage;
        if (stage == null || !vocalMeasureRequested) return false;
        vocalMeasureRequested = false;
        if (stage.hasPreset()) return false;
        long resumeMs = Math.max(0L, positionMs);
        Logger.info("vocal: first-use measurement at " + resumeMs + "ms");
        stage.configure(channels);
        stage.setSlider(vocalMixPercent / 100f);
        stage.flush();
        stage.setEnabled(true);
        int measured = stage.measureDelayMs();
        boolean ok = measured > 0 && stage.isEngineReady();
        if (ok) {
            saveDelay(measured);
            stage.setPresetDelayMs(measured);
            vocalDelayMs = stage.delayMs();
            vocalFailed = false;
            Logger.info("vocal: first-use delay fixed at " + measured + "ms (saved)");
        } else {
            vocalFailed = true;
            stage.setEnabled(false);
            stage.clearEngagement();
            Logger.warn("vocal: measurement failed; staying on original PCM");
        }
        try {
            long preRollMs = vocalPreRollMs(Math.max(0L, resumeMs));
            seekBaseMs = pcm.seek(Math.max(0L, resumeMs - preRollMs)) + preRollMs;
            return primeFromCurrent(pcm);
        } catch (Exception e) {
            Logger.warn("vocal: measurement reprime failed: " + e);
            return false;
        }
    }

    private void publishPosition(long expectedRevision) {
        // A play/seek request can arrive between this loop's source check and its
        // position publication. Do not overwrite the synchronous new baseline
        // with samples belonging to the previous source/seek epoch.
        if (expectedRevision != sourceRevision.get() || seekTargetMs.get() >= 0L || outputLost) return;
        positionMs = seekBaseMs + output.playedFrames() * 1000L / sampleRate;
    }
}
