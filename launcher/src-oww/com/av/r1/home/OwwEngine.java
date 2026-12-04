package com.av.r1.home;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * MuseWakeWord's engine for openWakeWord. Compiled only when
 * launcher/fetch-wakeword.sh has fetched ONNX Runtime and the models;
 * MuseWakeWord loads it by name and falls back when it isn't there.
 */
final class OwwEngine implements MuseWakeWord.Engine {
    /** openWakeWord's recommended threshold; "hey travis" peaked at 0.36 in testing. */
    private static final float THRESHOLD = 0.5f;
    private final OwwDetector detector;

    private OwwEngine(OwwDetector d) {
        this.detector = d;
    }

    /** Called reflectively by MuseWakeWord. */
    static MuseWakeWord.Engine create(Context ctx) throws Exception {
        return new OwwEngine(new OwwDetector(
                asset(ctx, "oww/melspectrogram.onnx"),
                asset(ctx, "oww/embedding_model.onnx"),
                asset(ctx, "oww/hey_jarvis_v0.1.onnx")));
    }

    @Override public int chunkSamples() { return OwwDetector.CHUNK; }

    @Override public boolean feed(short[] chunk) throws Exception {
        return detector.feed(chunk) >= THRESHOLD;
    }

    @Override public String name() { return "openwakeword:hey_jarvis"; }

    @Override public void reset() { detector.reset(); }

    @Override public void close() { detector.close(); }

    private static byte[] asset(Context ctx, String name) throws Exception {
        try (InputStream in = ctx.getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }
}
