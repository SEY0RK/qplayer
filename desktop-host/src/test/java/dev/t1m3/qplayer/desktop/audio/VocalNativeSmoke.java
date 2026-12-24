package dev.t1m3.qplayer.desktop.audio;

import com.example.media.audio.VocalRemovalProcessor;
import dev.t1m3.qplayer.audio.vocal.VocalDelayStage;

import java.io.File;

/**
 * Headless smoke test for the Windows vocal-separation native runtime and the
 * shared fixed-delay stage. Run by CI on windows-latest after building the DLL
 * and fetching the model. No audio device is required.
 */
public final class VocalNativeSmoke {

    private VocalNativeSmoke() { }

    public static void main(String[] args) {
        File dir = new File(args.length > 0 ? args[0] : "desktop-host/native").getAbsoluteFile();
        System.out.println("smoke: native dir = " + dir); System.out.flush();
        boolean loaded = VocalRemovalProcessor.ensureLoaded(dir);
        System.out.println("smoke: native loaded = " + loaded); System.out.flush();
        if (!loaded) {
            throw new IllegalStateException("native library load failed from " + dir);
        }
        File model = new File(dir, "vocal_separation_core.bin");
        if (!model.isFile()) {
            throw new IllegalStateException("model missing: " + model);
        }
        VocalDelayStage stage = new VocalDelayStage(model.getAbsolutePath());
        try {
            System.out.println("smoke: prewarm (loading model)"); System.out.flush();
            if (!stage.prewarm(2)) {
                throw new IllegalStateException("separator engine not ready");
            }
            System.out.println("smoke: engine ready, measuring delay"); System.out.flush();
            int delayMs = stage.measureDelayMs();
            System.out.println("smoke: measured delay = " + delayMs); System.out.flush();
            if (delayMs < VocalDelayStage.MIN_DELAY_MS || delayMs > VocalDelayStage.MAX_DELAY_MS) {
                throw new IllegalStateException("measured delay out of range: " + delayMs);
            }
            stage.setPresetDelayMs(delayMs);
            stage.flush();
            stage.setEnabled(true);
            short[] block = new short[1024 * 2];
            boolean primed = false;
            for (int i = 0; i < 200 && !primed; i++) {
                stage.process(block, 1024);
                primed = stage.isPrimed();
            }
            if (!primed) {
                throw new IllegalStateException("stage never primed: " + stage.diagnostics());
            }
            short[] tail = new short[4096 * 2];
            int drained = stage.drain(tail, 4096);
            if (drained <= 0) {
                throw new IllegalStateException("drain returned no frames");
            }
            System.out.println("VOCAL_SMOKE_OK delayMs=" + delayMs + " drainedFrames=" + drained
                    + " diag=" + stage.diagnostics());
        } finally {
            stage.close();
        }
    }
}
