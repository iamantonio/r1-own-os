package com.av.r1.home;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.nio.FloatBuffer;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Map;
import java.util.Random;

/**
 * On-device wake word with openWakeWord's models: 16 kHz audio -> mel
 * spectrogram -> speech embeddings -> a small per-phrase classifier. (The
 * openWakeWord code is Apache-2.0; its pretrained models are CC BY-NC-SA 4.0.)
 * Feed 80 ms chunks (1280 samples); each returns the phrase score (0..1).
 * Plain Java (no Android classes) so the same file is tested on a desktop.
 */
final class OwwDetector implements AutoCloseable {
    static final int CHUNK = 1280;          // 80 ms at 16 kHz
    private static final int MEL_CONTEXT = 160 * 3;
    private static final int MEL_BINS = 32;
    private static final int EMB_WINDOW = 76; // mel frames per embedding
    private static final int EMB_STEP = 8;
    private static final int EMB_DIM = 96;
    private static final int FEATURES = 16; // embeddings the classifier sees
    private static final int MEL_MAX = 10 * 97;
    private static final int FEATURE_MAX = 120;
    /** The classifier's first few scores after start are unreliable. */
    private static final int WARMUP_CHUNKS = 5;

    private final OrtEnvironment env;
    private final OrtSession mel;
    private final OrtSession emb;
    private final OrtSession clf;
    private final String melIn, embIn, clfIn;

    private final float[] raw = new float[CHUNK + MEL_CONTEXT];
    private final ArrayDeque<float[]> melFrames = new ArrayDeque<>();
    private final ArrayDeque<float[]> features = new ArrayDeque<>();
    /** The embeddings of 4 s of noise every run starts from (computed once). */
    private final ArrayDeque<float[]> seed = new ArrayDeque<>();
    private int chunksSeen = 0;

    OwwDetector(byte[] melModel, byte[] embModel, byte[] phraseModel) throws OrtException {
        env = OrtEnvironment.getEnvironment();
        try (OrtSession.SessionOptions opts = new OrtSession.SessionOptions()) {
            opts.setIntraOpNumThreads(1); // one small core is plenty and saves power
            mel = env.createSession(melModel, opts);
            emb = env.createSession(embModel, opts);
            clf = env.createSession(phraseModel, opts);
        }
        melIn = mel.getInputNames().iterator().next();
        embIn = emb.getInputNames().iterator().next();
        clfIn = clf.getInputNames().iterator().next();
        seedFeatures();
        reset();
    }

    /**
     * Forgets all audio heard so far. Call before each listening run: a model kept
     * loaded across runs must not still "hear" the phrase that triggered last time.
     */
    void reset() {
        java.util.Arrays.fill(raw, 0f);
        melFrames.clear();
        for (int i = 0; i < EMB_WINDOW; i++) {
            float[] f = new float[MEL_BINS];
            java.util.Arrays.fill(f, 1f);
            melFrames.addLast(f);
        }
        features.clear();
        for (float[] e : seed) features.addLast(e.clone());
        chunksSeen = 0;
    }

    /** Feeds one 80 ms chunk (exactly CHUNK samples) and returns the phrase score. */
    float feed(short[] pcm) throws OrtException {
        if (pcm.length != CHUNK) throw new IllegalArgumentException("need " + CHUNK + " samples");
        System.arraycopy(raw, CHUNK, raw, 0, MEL_CONTEXT);
        for (int i = 0; i < CHUNK; i++) raw[MEL_CONTEXT + i] = pcm[i];
        for (float[] f : melSpectrogram(raw)) melFrames.addLast(f);
        while (melFrames.size() > MEL_MAX) melFrames.removeFirst();
        features.addLast(embedding(lastMelWindow()));
        while (features.size() > FEATURE_MAX) features.removeFirst();
        chunksSeen++;
        float score = classify();
        return chunksSeen <= WARMUP_CHUNKS ? 0f : score;
    }

    private float[][] melSpectrogram(float[] samples) throws OrtException {
        try (OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(samples), new long[]{1, samples.length});
             OrtSession.Result r = mel.run(Collections.singletonMap(melIn, in))) {
            float[][][][] out = (float[][][][]) r.get(0).getValue(); // [1][1][frames][32]
            float[][] frames = out[0][0];
            for (float[] f : frames) for (int j = 0; j < f.length; j++) f[j] = f[j] / 10f + 2f;
            return frames;
        }
    }

    private float[] lastMelWindow() {
        float[] w = new float[EMB_WINDOW * MEL_BINS];
        int skip = melFrames.size() - EMB_WINDOW, i = 0, k = 0;
        for (float[] f : melFrames) {
            if (i++ < skip) continue;
            System.arraycopy(f, 0, w, k, MEL_BINS);
            k += MEL_BINS;
        }
        return w;
    }

    private float[] embedding(float[] window) throws OrtException {
        return embeddings(window, 1)[0];
    }

    private float[][] embeddings(float[] windows, int batch) throws OrtException {
        try (OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(windows), new long[]{batch, EMB_WINDOW, MEL_BINS, 1});
             OrtSession.Result r = emb.run(Collections.singletonMap(embIn, in))) {
            float[][][][] out = (float[][][][]) r.get(0).getValue(); // [batch][1][1][96]
            float[][] e = new float[batch][];
            for (int b = 0; b < batch; b++) e[b] = out[b][0][0];
            return e;
        }
    }

    private float classify() throws OrtException {
        float[] x = new float[FEATURES * EMB_DIM];
        int skip = features.size() - FEATURES, i = 0, k = 0;
        for (float[] f : features) {
            if (i++ < skip) continue;
            System.arraycopy(f, 0, x, k, EMB_DIM);
            k += EMB_DIM;
        }
        try (OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(x), new long[]{1, FEATURES, EMB_DIM});
             OrtSession.Result r = clf.run(Collections.singletonMap(clfIn, in))) {
            return ((float[][]) r.get(0).getValue())[0][0];
        }
    }

    /** Starts the embedding history from 4 s of low noise, as openWakeWord does. */
    private void seedFeatures() throws OrtException {
        Random rnd = new Random(7);
        float[] noise = new float[16000 * 4];
        for (int i = 0; i < noise.length; i++) noise[i] = rnd.nextInt(2000) - 1000;
        float[][] spec = melSpectrogram(noise);
        int n = 0;
        for (int s = 0; s + EMB_WINDOW <= spec.length; s += EMB_STEP) n++;
        float[] windows = new float[n * EMB_WINDOW * MEL_BINS];
        int k = 0;
        for (int s = 0; s + EMB_WINDOW <= spec.length; s += EMB_STEP) {
            for (int f = 0; f < EMB_WINDOW; f++) {
                System.arraycopy(spec[s + f], 0, windows, k, MEL_BINS);
                k += MEL_BINS;
            }
        }
        for (float[] e : embeddings(windows, n)) seed.addLast(e);
        while (seed.size() > FEATURE_MAX) seed.removeFirst();
    }

    @Override
    public void close() {
        for (OrtSession s : new OrtSession[]{mel, emb, clf}) {
            try { s.close(); } catch (Exception ignored) { }
        }
    }
}
