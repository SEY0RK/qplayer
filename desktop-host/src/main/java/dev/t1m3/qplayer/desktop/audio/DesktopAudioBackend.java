package dev.t1m3.qplayer.desktop.audio;

import com.example.media.audio.VocalRemovalProcessor;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.t1m3.qplayer.audio.AudioBackend;
import dev.t1m3.qplayer.audio.vocal.StreamingSeparator;
import dev.t1m3.qplayer.audio.vocal.VocalDelayStage;
import dev.t1m3.qplayer.store.AppDirs;
import dev.t1m3.qplayer.util.Logger;
import org.lwjgl.openal.AL;
import org.lwjgl.openal.ALC;
import org.lwjgl.openal.ALCCapabilities;
import org.lwjgl.openal.SOFTReopenDevice;
import org.lwjgl.system.MemoryUtil;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.lwjgl.openal.AL10.*;
import static org.lwjgl.openal.AL11.AL_SAMPLE_OFFSET;
import static org.lwjgl.openal.ALC10.*;
import static org.lwjgl.openal.ALC11.ALC_DEFAULT_ALL_DEVICES_SPECIFIER;
import static org.lwjgl.openal.EXTDisconnect.ALC_CONNECTED;
import static org.lwjgl.system.MemoryUtil.NULL;

/**
 * {@link AudioBackend} over OpenAL Soft (LWJGL). A single decoder thread owns
 * the OpenAL context, a streaming source and a small ring of buffers it keeps
 * topped up from a {@link PcmSource}; control methods mutate atomics the loop
 * polls. OpenAL replaces {@code javax.sound.sampled}, which has no usable Mixer
 * in the native image on macOS; the {@link PcmSource} decoders seek for real,
 * so dragging the progress bar no longer re-decodes from the start.
 *
 * <p>OpenAL is touched only from the audio thread (it is not safe to call
 * concurrently); the UI reads {@link #position()} off a volatile the loop
 * publishes.
 */
public final class DesktopAudioBackend implements AudioBackend {

    /** Buffer ring depth and per-buffer size. primeFromCurrent() fills every
     *  buffer before alSourcePlay() is called, so this ring is also the
     *  pre-read buffer: 16 x ~93ms (each ~93ms at 44.1kHz/16-bit stereo)
     *  totals ~1.5s of decoded audio queued before a track actually starts
     *  sounding -- start-up still primes that many so the first note isn't
     *  delayed. Extra slots fill while playing whenever the download is
     *  ahead, building up to ~4.5s of cushion against a mid-song stall.
     *  Fine-grained per-buffer so seek/pause refill stays cheap.
     */
    private static final int NUM_BUFFERS = 48;
    private static final int PRIME_BUFFERS = 16;
    private static final int CHUNK_BYTES = 16 * 1024;
    /** When the vocal stage is engaged, keep the OpenAL queue small so slider / switch changes
     *  reach the speaker quickly (controls modify newly processed PCM, not already queued buffers). */
    private static final int VOCAL_CHUNK_BYTES = 8192;      // ~46 ms stereo 44.1 kHz
    private static final int VOCAL_QUEUE_TARGET = 6;        // ~280 ms of queued audio
    private static final long DEVICE_CHECK_NANOS = 400_000_000L;

    private final AtomicBoolean playing = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    /** -1 = no seek pending; ≥0 = jump to that ms on the next loop pass. */
    private final AtomicLong seekTargetMs = new AtomicLong(-1L);
    /** Distinguishes rapid replacements even when the same path/URL is replayed. */
    private final AtomicLong sourceRevision = new AtomicLong();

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
    private volatile long positionMs = 0L;
    private volatile long durationMs = 0L;
    /** Published before decoder construction; controls cancel IO, never native decoders. */
    private volatile SeekableByteSource activeBytes;
    private volatile SeekableByteSource liveBytesInUse;

    // OpenAL handles + current-track format. Audio-thread only.
    private long device = NULL;
    private long context = NULL;
    private int sourceId = 0;
    private int[] buffers;
    private int sampleRate = 44100;
    private int channels = 2;
    private int alFormat = AL_FORMAT_STEREO16;
    private boolean reopenDeviceSupported;
    private boolean disconnectSupported;
    private boolean outputNeedsReprime;
    private String lastDefaultDevice = "";
    private long lastDeviceCheckNanos;
    private ByteBuffer nativeChunk;
    private byte[] stagingChunk = new byte[64 * 1024];
    private final ArrayDeque<Integer> queuedFrames = new ArrayDeque<>();
    /** OpenAL buffers waiting to be filled. Starved fills leave them here
     *  instead of treating a network hiccup as end-of-track. */
    private final ArrayDeque<Integer> idleBuffers = new ArrayDeque<>();
    private long seekBaseMs = 0L;
    private long framesSinceBase = 0L;
    private volatile String cachePendingPath;
    private volatile String cacheCompletePath;

    // ---- vocal separation (fixed-delay stage) ------------------------------
    private static final String KEY_DELAY_MS = "delay_ms_v1";
    private static final String VOCAL_CONFIG_NAME = "vocal-delay.json";
    private volatile VocalDelayStage vocalStage;
    private volatile File vocalConfigFile;
    private volatile boolean vocalAvailable;
    private volatile boolean vocalOn;
    private volatile boolean vocalFailed;
    private volatile int vocalMixPercent = 50;
    private volatile int vocalDelayMs = VocalDelayStage.DEFAULT_DELAY_MS;
    private final AtomicBoolean vocalMeasureRequested = new AtomicBoolean(false);
    private int sourceSampleRate = 44100;
    private PcmResampler resampler;
    private short[] pcmShortIn = new short[0];
    private short[] pcmShortOut = new short[0];
    private boolean stageTailPending;
    private long prerollFramesRemaining;
    private final short[] drainScratch = new short[8192 * 2];

    public DesktopAudioBackend() {
        initVocal();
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
        // Drop a previous remote track's cache binding before the audio thread
        // can see the new source. A stale pending path plus feedMode=1 (local)
        // used to fire "live recovered, switching back from cache" on local
        // files (issue #59). bindGrowingCacheForCurrent() re-applies a real
        // binding right after play() for remote tracks.
        this.cachePendingPath = null;
        this.cacheCompletePath = null;
        requestOnComplete = onComplete;
        requestOnStarted = onStarted;
        requestOnError = onError;
        sourceRevision.incrementAndGet();
        cancelReads();
        // Publish the new track's baseline synchronously. Until the audio thread
        // opens/decodes/primes the source it would otherwise keep exposing the old
        // track's final position, which makes MPRIS clients start the new progress
        // bar several seconds ahead.
        seekTargetMs.set(target);
        positionMs = target;
        playing.set(true);
        ensureAudioThread();
    }

    @Override
    public synchronized void pause() {
        playing.set(false);
        sourceRevision.incrementAndGet();
        seekTargetMs.set(positionMs);
        cancelReads();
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

    private void cancelReads() {
        SeekableByteSource active = activeBytes;
        SeekableByteSource live = liveBytesInUse;
        if (active != null) active.close();
        if (live != null && live != active) live.close();
    }

    private synchronized void activateBytes(SeekableByteSource bytes, long revision) throws IOException {
        if (shuttingDown.get() || revision != sourceRevision.get() || !playing.get()) {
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
        // The decoders resolve native libs / context CL just like the graphics
        // side already does; pin our class loader so anything ServiceLoader-y
        // resolves regardless of how the host launched us.
        Thread.currentThread().setContextClassLoader(DesktopAudioBackend.class.getClassLoader());
        try {
            initOpenAl();
        } catch (Throwable e) {
            Logger.exception(e);
            return;
        }
        while (!shuttingDown.get()) {
            // After a decoder/OpenAL failure, do not silently reopen the same source
            // at 0 while paused. Wait for the controller's error handler to request
            // a retry (play() publishes a seek target) or for normal playback state.
            if (!followDefaultOutputDevice() || !playing.get()) {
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
                // Shutdown interrupts this thread mid-sleep; that's the intended
                // way out, not a fault worth an ERROR + stack trace on every exit.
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
        releaseOpenAl();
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
        // Kept permanently alongside PlayerController's own resolve-stage timing --
        // together they cover the whole click-to-audible path for the still-open
        // "switching feels like 3-5s" report. Measured 2-80ms per switch so far
        // (open + prime), nowhere close to accounting for that gap on its own.
        long tOpen0 = System.currentTimeMillis();
        SeekableByteSource liveBytes = SeekableByteSource.open(openSrc, openHeaders);
        PcmSource pcm;
        try {
            activateBytes(liveBytes, openRevision);
            liveBytesInUse = liveBytes;
            pcm = PcmSource.decode(remote ? new UnclosedByteSource(liveBytes) : liveBytes);
        } catch (IOException | RuntimeException e) {
            liveBytes.close();
            throw e;
        }
        Logger.info("audio: timing PcmSource.open() {}ms", System.currentTimeMillis() - tOpen0);
        feedLive = liveBytes;
        feedCache = null;
        feedMode = remote ? 0 : 1;
        feedLastCheckMs = 0L;
        feedLastSwitchMs = 0L;
        feedRevision = openRevision;
        try {
            sourceSampleRate = pcm.sampleRate();
            channels = Math.max(1, Math.min(2, pcm.channels()));
            alFormat = channels == 1 ? AL_FORMAT_MONO16 : AL_FORMAT_STEREO16;
            durationMs = pcm.durationMs();
            configureVocalForTrack();

            seekBaseMs = positionDecoder(pcm, startMs);
            long tPrime0 = System.currentTimeMillis();
            boolean primed = primeFromCurrent(pcm);
            Logger.info("audio: timing primeFromCurrent {}ms, total open-to-play {}ms",
                    System.currentTimeMillis() - tPrime0, System.currentTimeMillis() - tOpen0);
            boolean draining = !primed;
            boolean startPending = true;
            boolean started = false;
            outputNeedsReprime = false;
            // Opening/priming can take long enough for play() to replace the request.
            // Do not announce or start the stale decoder; in particular, its
            // onStarted must not cancel the new track's volume transition.
            if (openRevision != sourceRevision.get()) return false;

            while (!shuttingDown.get()) {
                // A different track requested → bail so the loop reopens it.
                if (openRevision != sourceRevision.get()) return false;
                if (!followDefaultOutputDevice()) {
                    Thread.sleep(60L);
                    continue;
                }

                long seek = seekTargetMs.getAndSet(-1L);
                if (seek >= 0L || outputNeedsReprime) {
                    // A disconnected source reports all queued buffers as processed.
                    // Discard that queue and resume from the last published position.
                    seekBaseMs = positionDecoder(pcm, seek >= 0L ? seek : positionMs);
                    draining = !primeFromCurrent(pcm);
                    outputNeedsReprime = false;
                    startPending = true;
                }

                if (vocalMeasureRequested.compareAndSet(true, false)) {
                    boolean measurePrimed = handleVocalMeasure(pcm);
                    draining = !measurePrimed;
                    stageTailPending = draining && vocalStage != null && vocalStage.isEngaged();
                    startPending = true;
                    continue;
                }

                alSourcef(sourceId, AL_GAIN, volume);

                if (!playing.get()) {
                    if (alGetSourcei(sourceId, AL_SOURCE_STATE) == AL_PLAYING) alSourcePause(sourceId);
                    publishPosition(openRevision);
                    Thread.sleep(20L);
                    continue;
                }
                if ((startPending || alGetSourcei(sourceId, AL_SOURCE_STATE) == AL_PAUSED)
                        && alGetSourcei(sourceId, AL_BUFFERS_QUEUED) > 0) {
                    alSourcePlay(sourceId);
                    startPending = false;
                    if (!isOutputConnected()) continue;
                    if (!started) {
                        started = true;
                        if (startedCallback != null) startedCallback.run();
                    }
                }

                // Recycle every buffer OpenAL is done with; refill unless drained.
                int processed = alGetSourcei(sourceId, AL_BUFFERS_PROCESSED);
                if (!isOutputConnected()) continue;
                while (processed-- > 0) {
                    int buf = alSourceUnqueueBuffers(sourceId);
                    Integer frames = queuedFrames.pollFirst();
                    if (frames != null) framesSinceBase += frames;
                    idleBuffers.addLast(buf);
                }
                if (!draining) {
                    draining = !fillIdleBuffers(pcm);
                    if (draining) stageTailPending = vocalStage != null && vocalStage.isEngaged();
                }
                if (draining && stageTailPending) fillStageTail();

                int queued = alGetSourcei(sourceId, AL_BUFFERS_QUEUED);
                PcmSource switched = maybeSwitchFeed(pcm, queued);
                if (switched != pcm) {
                    pcm = switched;
                    draining = false;
                }
                if (!isOutputConnected()) continue;
                int state = alGetSourcei(sourceId, AL_SOURCE_STATE);
                if (draining && queued == 0 && !stageTailPending) {
                    publishPosition(openRevision);
                    return true; // natural end of track
                }
                if (state == AL_STOPPED && queued > 0) {
                    alSourcePlay(sourceId); // underran — kick it back to life
                }

                publishPosition(openRevision);
                Thread.sleep(8L);
            }
            return false;
        } finally {
            alSourceStop(sourceId);
            alSourcei(sourceId, AL_BUFFER, 0);
            queuedFrames.clear();
            idleBuffers.clear();
            try { pcm.close(); } catch (Throwable ignored) { }
            if (feedCache != null) {
                try { feedCache.close(); } catch (Throwable ignored) { }
                feedCache = null;
            }
            try { liveBytes.close(); } catch (Throwable ignored) { }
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

    private PcmSource maybeSwitchFeed(PcmSource pcm, int queued) throws Exception {
        // Feed switching only makes sense for a remote stream being shadowed by
        // a background cache download. A local file has nothing to switch to,
        // and leaving this armed for local sources lets a stale bound cache path
        // reopen the decoder mid-play (the "Stream Closed" / silent-stop crash
        // from issue #59's log).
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
        boolean starving = queued <= 3;

        if (completeReady && feedMode != 1 && starving && !pcm.hasBuffered(CHUNK_BYTES / 4)) {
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
        sourceSampleRate = pcm.sampleRate();
        channels = Math.max(1, Math.min(2, pcm.channels()));
        alFormat = channels == 1 ? AL_FORMAT_MONO16 : AL_FORMAT_STEREO16;
        long reported = pcm.durationMs();
        if (reported > 0) durationMs = reported;
        configureVocalForTrack();
        seekBaseMs = positionDecoder(pcm, posMs);
        boolean primed = primeFromCurrent(pcm);
        if (playing.get() && primed) alSourcePlay(sourceId);
    }

    /** Stop and prime the decoder. @return false only after a real EOF;
     *  an empty, temporarily starved ring remains eligible for refill. */
    private boolean primeFromCurrent(PcmSource pcm) throws Exception {
        alSourceStop(sourceId);
        alSourcei(sourceId, AL_BUFFER, 0);
        queuedFrames.clear();
        idleBuffers.clear();
        framesSinceBase = 0L;
        for (int b : buffers) idleBuffers.addLast(b);
        int primeTarget = (vocalStage != null && vocalStage.isEngaged()) ? VOCAL_QUEUE_TARGET : PRIME_BUFFERS;
        int primed = 0;
        while (primed < primeTarget && !idleBuffers.isEmpty()) {
            int b = idleBuffers.peekFirst();
            int f = decodeInto(pcm, b);
            if (f < 0) return true;
            if (f == 0) return false;
            idleBuffers.pollFirst();
            alSourceQueueBuffers(sourceId, b);
            queuedFrames.addLast(f);
            primed++;
        }
        return true;
    }

    /** @return false when the decoder hit a real EOF. */
    private boolean fillIdleBuffers(PcmSource pcm) throws Exception {
        boolean vocalEngaged = vocalStage != null && vocalStage.isEngaged();
        while (!idleBuffers.isEmpty()) {
            if (vocalEngaged && alGetSourcei(sourceId, AL_BUFFERS_QUEUED) >= VOCAL_QUEUE_TARGET) return true;
            int buf = idleBuffers.peekFirst();
            int f = decodeInto(pcm, buf);
            if (f < 0) return true;
            if (f == 0) return false;
            idleBuffers.pollFirst();
            alSourceQueueBuffers(sourceId, buf);
            queuedFrames.addLast(f);
        }
        return true;
    }

    /** Decode one buffer's worth of PCM into {@code buf}.
     *  @return frame count, 0 at EOF, or -1 if the remote download has not
     *  caught up yet (caller must retry, not treat as end of track). */
    private int decodeInto(PcmSource pcm, int buf) throws Exception {
        int frameBytes = channels * 2;
        VocalDelayStage stage = vocalStage;
        boolean useStage = stage != null && stage.isEngaged();

        if (!useStage) {
            int want = CHUNK_BYTES - (CHUNK_BYTES % frameBytes);
            int got = readPcm(pcm, want);
            if (got < 0) return -1;
            if (got == 0) return 0;
            nativeChunk.clear();
            nativeChunk.put(stagingChunk, 0, got).flip();
            alBufferData(buf, alFormat, nativeChunk, sampleRate);
            return got / frameBytes;
        }

        int targetOutFrames = VOCAL_CHUNK_BYTES / frameBytes;
        // Priming may discard several chunks (the delay window fills before the first
        // real frame is emitted), so keep decoding until the stage is primed or the
        // source needs to wait for the network / reached EOF.
        for (int guard = 0; guard < 128; guard++) {
            int srcRate = sourceSampleRate;
            int inFramesWanted = srcRate == 44100
                    ? targetOutFrames
                    : (int) Math.ceil(targetOutFrames * (double) srcRate / 44100.0) + 2;
            int got = readPcm(pcm, inFramesWanted * frameBytes);
            if (got < 0) return -1;
            if (got == 0) return 0;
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
            if (!stage.isPrimed()) continue; // priming silence: do not queue it

            nativeChunk.clear();
            int outSamples = framesOut * channels;
            for (int i = 0; i < outSamples; i++) {
                short v = outShorts[i];
                nativeChunk.put((byte) (v & 0xFF)).put((byte) ((v >> 8) & 0xFF));
            }
            nativeChunk.flip();
            alBufferData(buf, alFormat, nativeChunk, 44100);
            return framesOut;
        }
        return -1;
    }

    /** Read up to {@code wantBytes} aligned PCM bytes into {@code stagingChunk}.
     *  @return bytes read, 0 at EOF, or -1 when the remote source has not buffered enough yet. */
    private int readPcm(PcmSource pcm, int wantBytes) throws Exception {
        int frameBytes = channels * 2;
        if (stagingChunk.length < wantBytes) stagingChunk = new byte[wantBytes];
        if (!pcm.hasBuffered(Math.max(frameBytes, wantBytes / 4))) return -1;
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
        return got;
    }

    // ---- vocal separation helpers -----------------------------------------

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
            Logger.info("vocal: loaded fixed delay " + saved + "ms from " + vocalConfigFile);
        }
        vocalStage = stage;
        vocalAvailable = true;
        Logger.info("vocal: runtime ready at " + dir + " (preset=" + saved + "ms)");
        if (saved > 0) {
            Thread preload = new Thread(() -> {
                try {
                    boolean ok = stage.prewarm(2);
                    Logger.info("vocal: preload finished ready=" + ok);
                } catch (Throwable t) {
                    Logger.warn("vocal: preload failed: " + t);
                }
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
        try {
            File loc = new File(DesktopAudioBackend.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            File appDir = loc.isFile() ? loc.getParentFile() : loc;
            if (appDir != null) {
                File d = new File(appDir, "vocal");
                if (d.isDirectory()) return d;
            }
        } catch (Throwable ignored) { }
        File dev = new File("desktop-host/native");
        if (new File(dev, "vocal_separation_core.bin").isFile()) return dev;
        return null;
    }

    private int readSavedDelay() {
        try {
            File f = vocalConfigFile;
            if (f == null || !f.isFile()) return 0;
            String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(text).getAsJsonObject();
            if (o.has(KEY_DELAY_MS)) {
                int ms = o.get(KEY_DELAY_MS).getAsInt();
                if (ms >= VocalDelayStage.MIN_DELAY_MS && ms <= VocalDelayStage.MAX_DELAY_MS) return ms;
            }
        } catch (Throwable t) {
            Logger.warn("vocal: read delay config failed: " + t);
        }
        return 0;
    }

    private void saveDelay(int ms) {
        try {
            File f = vocalConfigFile;
            if (f == null) return;
            File parent = f.getParentFile();
            if (parent != null) parent.mkdirs();
            JsonObject o = new JsonObject();
            o.addProperty(KEY_DELAY_MS, ms);
            Files.write(f.toPath(), o.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Logger.warn("vocal: save delay config failed: " + t);
        }
    }

    /** Prepare the stage for the current track format (called at track open / cache retune). */
    private void configureVocalForTrack() {
        VocalDelayStage stage = vocalStage;
        stageTailPending = false;
        if (stage == null) {
            sampleRate = sourceSampleRate;
            resampler = null;
            return;
        }
        stage.configure(channels);
        stage.setSlider(vocalMixPercent / 100f);
        stage.setEnabled(vocalOn && stage.isEngaged());
        if (stage.isEngaged()) {
            if (!stage.ensureEngine()) {
                Logger.warn("vocal: engine unavailable; falling back to original PCM");
                stage.clearEngagement();
                vocalFailed = true;
                sampleRate = sourceSampleRate;
                resampler = null;
                return;
            }
            sampleRate = 44100;
            resampler = new PcmResampler(sourceSampleRate, 44100, channels);
        } else {
            sampleRate = sourceSampleRate;
            resampler = null;
        }
    }

    /**
     * Position the decoder for {@code targetMs} (content position). When separation is
     * engaged, decode {@code EXTRACT_OFFSET} frames BEFORE the target and feed only those
     * to the engine so its first output block covers source position 0 of the stage —
     * playback therefore starts at exactly {@code targetMs} with pure separated audio and
     * never leaks dry PCM from an uncovered head.
     *
     * @return the content position of the first frame that will be played
     */
    private long positionDecoder(PcmSource pcm, long targetMs) throws Exception {
        VocalDelayStage stage = vocalStage;
        sourceSampleRate = pcm.sampleRate();
        boolean engaged = stage != null && stage.isEngaged();
        boolean canPreroll = engaged && targetMs >= 200 && stage.isEngineReady();
        if (stage != null) {
            if (canPreroll) stage.flushWithPreroll();
            else stage.flush();
        }
        long prerollMs = Math.round(StreamingSeparator.EXTRACT_OFFSET * 1000.0 / 44100.0); // 151 ms
        prerollFramesRemaining = canPreroll ? StreamingSeparator.EXTRACT_OFFSET : 0;
        long decodeStart = canPreroll ? Math.max(0L, targetMs - prerollMs) : targetMs;
        long landed = pcm.seek(decodeStart);
        if (engaged) {
            sampleRate = 44100;
            resampler = new PcmResampler(sourceSampleRate, 44100, channels);
        } else {
            sampleRate = sourceSampleRate;
            resampler = null;
        }
        stageTailPending = false;
        return landed + (canPreroll ? prerollMs : 0L);
    }

    /**
     * First-ever use of separation on this device: stop output, measure three
     * silent passes on the playback engine, derive and persist the fixed delay,
     * then re-decode from the current content position with the new delay.
     *
     * @return true when the delay window is primed and content buffers are queued
     */
    private boolean handleVocalMeasure(PcmSource pcm) throws Exception {
        VocalDelayStage stage = vocalStage;
        if (stage == null) return false;
        long resumeMs = Math.max(0L, positionMs);
        Logger.info("vocal: first-use measurement at " + resumeMs + "ms");
        alSourceStop(sourceId);
        alSourcei(sourceId, AL_BUFFER, 0);
        queuedFrames.clear();
        idleBuffers.clear();
        for (int b : buffers) idleBuffers.addLast(b);
        framesSinceBase = 0L;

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
        seekBaseMs = positionDecoder(pcm, resumeMs);
        return primeFromCurrent(pcm);
    }

    /** Feed the remaining delayed audio after decoder EOF into idle OpenAL buffers. */
    private void fillStageTail() {
        VocalDelayStage stage = vocalStage;
        if (stage == null || !stage.isEngaged()) {
            stageTailPending = false;
            return;
        }
        int ch = channels;
        int maxFrames = Math.min(drainScratch.length / ch, VOCAL_CHUNK_BYTES / (ch * 2));
        while (!idleBuffers.isEmpty()) {
            if (alGetSourcei(sourceId, AL_BUFFERS_QUEUED) >= VOCAL_QUEUE_TARGET) return;
            int frames = stage.drain(drainScratch, maxFrames);
            if (frames <= 0) {
                stageTailPending = false;
                return;
            }
            nativeChunk.clear();
            int samples = frames * ch;
            for (int i = 0; i < samples; i++) {
                short v = drainScratch[i];
                nativeChunk.put((byte) (v & 0xFF)).put((byte) ((v >> 8) & 0xFF));
            }
            nativeChunk.flip();
            int buf = idleBuffers.pollFirst();
            alBufferData(buf, alFormat, nativeChunk, 44100);
            alSourceQueueBuffers(sourceId, buf);
            queuedFrames.addLast(frames);
        }
    }

    // ---- vocal mix control -------------------------------------------------

    @Override
    public boolean supportsVocalMix() {
        return vocalAvailable;
    }

    @Override
    public void setVocalOn(boolean on) {
        VocalDelayStage stage = vocalStage;
        vocalOn = on;
        if (stage == null) return;
        if (!on) {
            stage.setEnabled(false);
            return;
        }
        vocalFailed = false;
        if (stage.isEngaged()) {
            stage.setEnabled(true);
        } else {
            // No fixed delay on this device yet: measure on the next audio-thread pass.
            vocalMeasureRequested.set(true);
        }
    }

    @Override
    public void setVocalMix(int percent) {
        int p = Math.max(0, Math.min(100, percent));
        vocalMixPercent = p;
        VocalDelayStage stage = vocalStage;
        if (stage != null) stage.setSlider(p / 100f);
    }

    @Override
    public int vocalState() {
        if (!vocalAvailable) return -1;
        if (!vocalOn) return 0;
        if (vocalFailed) return 4;
        VocalDelayStage stage = vocalStage;
        if (stage == null) return 4;
        return stage.isPrimed() ? 2 : 1;
    }

    @Override
    public boolean vocalReady() {
        VocalDelayStage stage = vocalStage;
        return stage != null && stage.isPrimed();
    }

    @Override
    public long vocalProcessedFrames() {
        VocalDelayStage stage = vocalStage;
        return stage == null ? 0L : stage.outputPositionFrames();
    }

    @Override
    public long vocalFallbackFrames() {
        VocalDelayStage stage = vocalStage;
        return stage == null ? 0L : stage.starvedBlocks();
    }

    public int vocalDelayMs() {
        return vocalDelayMs;
    }

    private void publishPosition(long expectedRevision) {
        // A play/seek request can arrive between this loop's source check and its
        // position publication. Do not overwrite the synchronous new baseline
        // with samples belonging to the previous source/seek epoch.
        if (expectedRevision != sourceRevision.get() || seekTargetMs.get() >= 0L) return;
        int offset = alGetSourcei(sourceId, AL_SAMPLE_OFFSET); // frames into the head buffer
        if (!isOutputConnected()) return;
        long frames = framesSinceBase + Math.max(0, offset);
        positionMs = seekBaseMs + frames * 1000L / sampleRate;
    }

    private void initOpenAl() {
        device = alcOpenDevice((ByteBuffer) null);
        if (device == NULL) throw new IllegalStateException("OpenAL: no audio device");
        ALCCapabilities alcCaps = ALC.createCapabilities(device);
        context = alcCreateContext(device, (IntBuffer) null);
        if (context == NULL || !alcMakeContextCurrent(context)) {
            throw new IllegalStateException("OpenAL: failed to create/make context current");
        }
        AL.createCapabilities(alcCaps);
        reopenDeviceSupported = alcCaps.ALC_SOFT_reopen_device;
        disconnectSupported = alcCaps.ALC_EXT_disconnect;
        lastDefaultDevice = defaultPlaybackDevice();
        sourceId = alGenSources();
        buffers = new int[NUM_BUFFERS];
        for (int i = 0; i < NUM_BUFFERS; i++) buffers[i] = alGenBuffers();
        nativeChunk = MemoryUtil.memAlloc(64 * 1024);
    }

    private boolean isOutputConnected() {
        return !disconnectSupported || alcGetInteger(device, ALC_CONNECTED) != ALC_FALSE;
    }

    /**
     * Follow default-output changes and recover a disconnected session even when
     * its device name is unchanged after sleep. Never drain a disconnected source:
     * OpenAL marks its entire queue processed without rendering those samples.
     */
    private boolean followDefaultOutputDevice() {
        boolean connected = isOutputConnected();
        if (!connected && !outputNeedsReprime) {
            outputNeedsReprime = true;
            Logger.warn("audio: output device disconnected; holding playback position");
        }
        if (!reopenDeviceSupported || device == NULL) return connected;
        long now = System.nanoTime();
        if (now - lastDeviceCheckNanos < DEVICE_CHECK_NANOS) return connected;
        lastDeviceCheckNanos = now;
        String current = defaultPlaybackDevice();
        if (connected && (current.isEmpty() || current.equals(lastDefaultDevice))) return true;
        if (!SOFTReopenDevice.alcReopenDeviceSOFT(device, (ByteBuffer) null, (IntBuffer) null)) {
            if (connected) Logger.warn("audio: failed to reopen OpenAL on {}", current);
            return isOutputConnected();
        }
        lastDefaultDevice = current;
        Logger.info("audio: reopened OpenAL on {}", current);
        return isOutputConnected();
    }

    private static String defaultPlaybackDevice() {
        String name = alcGetString(NULL, ALC_DEFAULT_ALL_DEVICES_SPECIFIER);
        return name == null ? "" : name;
    }

    private void releaseOpenAl() {
        try {
            if (sourceId != 0) {
                alSourceStop(sourceId);
                alSourcei(sourceId, AL_BUFFER, 0);
                alDeleteSources(sourceId);
            }
            if (buffers != null) {
                for (int b : buffers) alDeleteBuffers(b);
            }
            if (context != NULL) {
                alcMakeContextCurrent(NULL);
                alcDestroyContext(context);
            }
            if (device != NULL) alcCloseDevice(device);
        } catch (Throwable ignored) {
        } finally {
            if (nativeChunk != null) {
                MemoryUtil.memFree(nativeChunk);
                nativeChunk = null;
            }
        }
    }
}
