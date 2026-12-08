package com.av.r1.home;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * MuseWakeWord's engine for openWakeWord. Compiled only when
 * launcher/fetch-wakeword.sh has fetched ONNX Runtime and the models;
 * MuseWakeWord loads it by name and falls back when it isn't there.
 */
final class OwwEngine implements MuseWakeWord.Engine {
    private static final String TAG = "OwwEngine";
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
                asset(ctx, "oww/hey_edison.onnx")));
    }

    @Override public int chunkSamples() { return OwwDetector.CHUNK; }

    @Override public boolean feed(short[] chunk) throws Exception {
        float score = detector.feed(chunk);
        if (score >= 0.15f) {
            Log.i(TAG, String.format("score=%.3f%s", score, score >= THRESHOLD ? " TRIGGER" : ""));
        }
        return score >= THRESHOLD;
    }

    @Override public String name() { return "openwakeword:hey_edison"; }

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
