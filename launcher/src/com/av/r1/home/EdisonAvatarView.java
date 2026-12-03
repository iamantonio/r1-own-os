package com.av.r1.home;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.util.Log;
import android.view.TextureView;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.Calendar;
import java.util.Random;

/**
 * Real-time OpenGL ES 2.0 3D Companion Robot Avatar ("Edison") for Rabbit R1.
 *
 * Aesthetic: Warm Obsidian Satin Ceramic + Machined Brushed Amber/Gold + Smoked Sapphire Visor
 * (Astro Bot x EVE x Teenage Engineering).
 *
 * Features:
 * - True 3D sculpted procedural geometry rendered on the R1 PowerVR GPU at 60 fps via TextureView + EGL14.
 * - Three-point studio lighting + Fresnel golden rim light + high-gloss visor specular.
 * - Articulated 3D head, floating shoulders, side ear-pods, crown fins, expressive eyes, 3D curved
 *   eyelid shutters (blinking + smiling squints), floating metallic eyebrows, and a hinged 3D lower jaw!
 * - Real-time 40 Hz acoustic viseme lip-sync (mouthOpen + mouthWide + syllable emphasis head nods)
 *   driven directly by live ElevenLabs PCM playback.
 * - Distinct state choreography: idle (breathing, natural blinks, curious glances, accelerometer eye contact),
 *   listening (leaning in, wide attentive eyes, coral ear-pod pulse), thinking (head tilt, upward gaze,
 *   asymmetric brow, orbiting 3D golden thought sparks), speaking (full 3D jaw + multi-viseme mouth + nods),
 *   offline (drowsy half-lidded eyes, cool dim rim).
 */
public final class EdisonAvatarView extends TextureView implements TextureView.SurfaceTextureListener {
    private static final String TAG = "EdisonAvatar3D";

    // Volatile inputs written from UI / Audio / Sensor threads, read smoothly by GL render thread
    private volatile String state = "idle";
    private volatile String emotion = "neutral";
    private volatile long emotionSetAtMs = 0L;
    private volatile boolean offline = false;
    private volatile boolean charging = false;
    private volatile boolean lowBattery = false;
    private volatile boolean agentAttention = false;
    private volatile float tiltTargetX = 0f;
    private volatile float tiltTargetY = 0f;
    private volatile float micEnergyTarget = 0f;

    // Live 40 Hz speech viseme targets from AudioEngine
    private volatile float speechRmsTarget = 0f;
    private volatile float speechOpenTarget = 0f;
    private volatile float speechWideTarget = 0.5f;
    private volatile float speechEmphasisTarget = 0f;
    private volatile long lastVisemeMs = 0L;

    // Interactive poke/wake, shake/dizzy, flip-tumble, USB-C charge surprise & daily outfit palettes
    private volatile float happyPulseTrigger = 0f;
    private volatile float dizzyPulseTrigger = 0f;
    private volatile float flipTumbleTrigger = 0f;
    private volatile float chargeSurpriseTrigger = 0f;
    private volatile int outfitOverride = -1; // -1 = automatic Daily Outfit rotation
    private volatile boolean hostPaused = false;
    private final AvatarFramePacer pacer = new AvatarFramePacer();
    /** SurfaceTexture kept across a detach so a re-attached view resumes its GL thread. */
    private SurfaceTexture retainedSurface;
    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable releaseIfOrphaned = () -> {
        if (!isAttachedToWindow()) release();
    };

    public static final String[] OUTFIT_NAMES = {
            "OBSIDIAN GOLD",
            "RABBIT CORAL",
            "COBALT CYAN",
            "FIELD SAGE",
            "RACING CRIMSON",
            "NEBULA VIOLET",
            "CHALK EMERALD"
    };
    private static final float[][] OUTFIT_SHELL = {
            {0.145f, 0.150f, 0.175f}, // Obsidian
            {0.240f, 0.225f, 0.215f}, // Warm Graphite/Porcelain
            {0.105f, 0.140f, 0.235f}, // Midnight Cobalt
            {0.125f, 0.185f, 0.155f}, // Forest Sage
            {0.235f, 0.105f, 0.120f}, // Racing Crimson
            {0.175f, 0.125f, 0.230f}, // Nebula Violet
            {0.255f, 0.260f, 0.245f}  // Chalk Titanium
    };
    private static final float[][] OUTFIT_TRIM = {
            {0.74f, 0.54f, 0.20f}, // Gold
            {0.92f, 0.36f, 0.18f}, // Rabbit Orange-Coral
            {0.26f, 0.72f, 0.88f}, // Electric Cyan
            {0.76f, 0.64f, 0.30f}, // Field Brass
            {0.78f, 0.78f, 0.82f}, // Brushed Titanium
            {0.85f, 0.54f, 0.62f}, // Rose Gold
            {0.28f, 0.78f, 0.52f}  // Emerald Anodized
    };
    private static final float[][] OUTFIT_ACCENT = {
            {0.95f, 0.68f, 0.24f}, // Warm Amber
            {1.00f, 0.44f, 0.26f}, // Rabbit Coral
            {0.34f, 0.84f, 1.00f}, // Studio Cyan
            {0.88f, 0.78f, 0.38f}, // Field Gold
            {0.98f, 0.38f, 0.36f}, // Racing Red
            {0.94f, 0.62f, 0.88f}, // Nebula Pink
            {0.38f, 0.92f, 0.62f}  // Botanical Mint
    };

    private RenderThread renderThread;

    public EdisonAvatarView(Context ctx) {
        super(ctx);
        setOpaque(true);
        setSurfaceTextureListener(this);
    }

    public int getActiveOutfitIndex() {
        int ov = outfitOverride;
        if (ov >= 0 && ov < OUTFIT_NAMES.length) return ov;
        int day = Calendar.getInstance().get(Calendar.DAY_OF_YEAR);
        return Math.abs(day) % OUTFIT_NAMES.length;
    }

    public String getActiveOutfitName() {
        int idx = getActiveOutfitIndex();
        return (outfitOverride < 0 ? "DAILY · " : "") + OUTFIT_NAMES[idx];
    }

    public void setOutfitIndex(int idx) {
        if (idx < 0) {
            outfitOverride = -1;
        } else {
            outfitOverride = idx % OUTFIT_NAMES.length;
        }
        pacer.kick();
    }

    public int cycleOutfit() {
        int next = (outfitOverride < 0) ? 0 : (outfitOverride + 1);
        if (next >= OUTFIT_NAMES.length) next = -1;
        outfitOverride = next;
        happyPulseTrigger = 1f;
        pacer.kick();
        return outfitOverride;
    }

    public void triggerFlipTumble() {
        flipTumbleTrigger = 1f;
        pacer.kick();
    }

    public void triggerChargeSurprise() {
        chargeSurpriseTrigger = 1f;
        happyPulseTrigger = 1f;
        pacer.kick();
    }

    public void setState(String s) {
        String next = (s == null) ? "idle" : s;
        if (!next.equals(this.state)) pacer.kick();
        this.state = next;
    }

    public void setEmotion(String e) {
        String next = (e == null || e.isEmpty()) ? "neutral" : e.toLowerCase();
        if (!next.equals(this.emotion)) pacer.kick();
        this.emotion = next;
        this.emotionSetAtMs = System.currentTimeMillis();
    }

    public void setOffline(boolean off) {
        if (off != this.offline) pacer.kick();
        this.offline = off;
    }

    public void setCharging(boolean chg) {
        if (chg != this.charging) pacer.kick();
        this.charging = chg;
    }

    public void setLowBattery(boolean low) {
        this.lowBattery = low;
    }

    /** Drops to 20 fps and idles sooner (on battery and low, battery saver, or hot). */
    public void setPowerSave(boolean on) {
        pacer.setPowerSave(on);
    }

    public void setAgentAttention(boolean attn) {
        if (attn != this.agentAttention) pacer.kick();
        this.agentAttention = attn;
    }

    public void triggerDizzy() {
        dizzyPulseTrigger = 1f;
        pacer.kick();
    }

    public void setTilt(float gx, float gy) {
        float tx = Math.max(-1f, Math.min(1f, -gx / 6.2f));
        float ty = Math.max(-1f, Math.min(1f, (gy - 4.5f) / 6.2f));
        if (Math.abs(tx - tiltTargetX) > 0.04f || Math.abs(ty - tiltTargetY) > 0.04f) pacer.kick();
        tiltTargetX = tx;
        tiltTargetY = ty;
    }

    public void pushEnergy(float rmsNorm) {
        micEnergyTarget = Math.max(micEnergyTarget * 0.65f, Math.min(1f, rmsNorm * 1.75f));
        if (rmsNorm > 0.03f) pacer.kick();
    }

    public void pushSpeechViseme(float rms, float mouthOpen, float mouthWide, float emphasis) {
        speechRmsTarget = Math.max(0f, Math.min(1f, rms));
        speechOpenTarget = Math.max(0f, Math.min(1f, mouthOpen));
        speechWideTarget = Math.max(0.05f, Math.min(1f, mouthWide));
        if (emphasis > speechEmphasisTarget) {
            speechEmphasisTarget = Math.min(1f, emphasis);
        }
        lastVisemeMs = System.currentTimeMillis();
        pacer.kick();
    }

    public void triggerWakeRipple() {
        happyPulseTrigger = 1f;
        pacer.kick();
    }

    public void onHostPause() {
        hostPaused = true;
        RenderThread rt = renderThread;
        if (rt != null) rt.setPaused(true);
    }

    public void onHostResume() {
        hostPaused = false;
        RenderThread rt = renderThread;
        if (rt != null && isAttachedToWindow()) rt.setPaused(false);
        pacer.kick();
    }

    /** Ends the GL thread and frees the retained surface; re-attaching starts fresh. */
    public void release() {
        MAIN.removeCallbacks(releaseIfOrphaned);
        stopRenderThread();
        if (retainedSurface != null) {
            retainedSurface.release();
            retainedSurface = null;
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        MAIN.removeCallbacks(releaseIfOrphaned);
        if (retainedSurface != null) {
            setSurfaceTexture(retainedSurface);
            retainedSurface = null;
            RenderThread rt = renderThread;
            if (rt != null && !hostPaused) rt.setPaused(false);
            pacer.kick();
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        RenderThread rt = renderThread;
        if (rt != null && w > 0 && h > 0) {
            rt.resize(w, h);
            pacer.kick();
        }
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
        stopRenderThread();
        renderThread = new RenderThread(surface, width, height, hostPaused);
        renderThread.start();
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
        RenderThread rt = renderThread;
        if (rt != null) rt.resize(width, height);
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
        RenderThread rt = renderThread;
        if (rt != null && rt.isAlive()) {
            rt.setPaused(true);
            retainedSurface = surface;
            MAIN.removeCallbacks(releaseIfOrphaned);
            MAIN.postDelayed(releaseIfOrphaned, 8000L);
            return false;
        }
        stopRenderThread();
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture surface) {
        // No-op
    }

    private void stopRenderThread() {
        RenderThread rt = renderThread;
        renderThread = null;
        if (rt != null) {
            rt.requestStop();
            try { rt.join(600); } catch (InterruptedException ignored) { }
        }
    }

    // =========================================================================
    // OpenGL ES 2.0 Studio Shaders
    // =========================================================================

    private static final String VERT_SHADER =
            "uniform mat4 uMVP;\n" +
            "uniform mat4 uModel;\n" +
            "attribute vec3 aPos;\n" +
            "attribute vec3 aNorm;\n" +
            "varying vec3 vWorldPos;\n" +
            "varying vec3 vWorldNorm;\n" +
            "void main() {\n" +
            "  vec4 wp = uModel * vec4(aPos, 1.0);\n" +
            "  vWorldPos = wp.xyz;\n" +
            "  vWorldNorm = normalize(mat3(uModel) * aNorm);\n" +
            "  gl_Position = uMVP * vec4(aPos, 1.0);\n" +
            "}\n";

    private static final String FRAG_SHADER =
            "precision mediump float;\n" +
            "uniform vec3 uCamPos;\n" +
            "uniform vec3 uBaseColor;\n" +
            "uniform vec3 uRimColor;\n" +
            "uniform vec3 uEmissive;\n" +
            "uniform float uShininess;\n" +
            "uniform float uSpecStrength;\n" +
            "uniform float uRimStrength;\n" +
            "uniform float uRimPower;\n" +
            "uniform float uAlpha;\n" +
            "varying vec3 vWorldPos;\n" +
            "varying vec3 vWorldNorm;\n" +
            "void main() {\n" +
            "  vec3 N = normalize(vWorldNorm);\n" +
            "  vec3 V = normalize(uCamPos - vWorldPos);\n" +
            "  // Warm overhead studio key light\n" +
            "  vec3 L1 = normalize(vec3(0.55, 0.80, 0.85));\n" +
            "  float diff1 = max(dot(N, L1), 0.0);\n" +
            "  vec3 H1 = normalize(L1 + V);\n" +
            "  float spec1 = pow(max(dot(N, H1), 0.0), uShininess) * uSpecStrength;\n" +
            "  // Cool-slate low fill light for sculpted obsidian volume\n" +
            "  vec3 L2 = normalize(vec3(-0.80, -0.30, 0.45));\n" +
            "  float diff2 = max(dot(N, L2), 0.0);\n" +
            "  // Overhead soft dome bounce\n" +
            "  float hemi = 0.5 + 0.5 * N.y;\n" +
            "  vec3 ambient = uBaseColor * mix(vec3(0.18, 0.19, 0.24), vec3(0.46, 0.43, 0.40), hemi);\n" +
            "  vec3 keyCol = vec3(1.0, 0.94, 0.84) * (diff1 * 0.92);\n" +
            "  vec3 fillCol = vec3(0.38, 0.43, 0.56) * (diff2 * 0.42);\n" +
            "  vec3 specCol = mix(vec3(1.0, 0.95, 0.86), uRimColor, 0.25) * spec1;\n" +
            "  // Fresnel studio rim light\n" +
            "  float ndotv = max(dot(N, V), 0.0);\n" +
            "  float fresnel = pow(1.0 - ndotv, uRimPower) * uRimStrength;\n" +
            "  vec3 rim = uRimColor * fresnel;\n" +
            "  // Self-lit emissive with gentle OLED center fullness\n" +
            "  vec3 emi = uEmissive * (0.72 + 0.35 * ndotv);\n" +
            "  vec3 color = ambient + uBaseColor * (keyCol + fillCol) + specCol + rim + emi;\n" +
            "  gl_FragColor = vec4(color, uAlpha);\n" +
            "}\n";

    // =========================================================================
    // Procedural 3D Mesh Builder (positions + smooth normals + triangle indices)
    // =========================================================================

    private static final class Mesh {
        final FloatBuffer posBuf;
        final FloatBuffer normBuf;
        final ShortBuffer idxBuf;
        final int indexCount;

        Mesh(float[] pos, float[] norm, short[] idx) {
            posBuf = toFloatBuffer(pos);
            normBuf = toFloatBuffer(norm);
            idxBuf = toShortBuffer(idx);
            indexCount = idx.length;
        }

        private static FloatBuffer toFloatBuffer(float[] a) {
            FloatBuffer fb = ByteBuffer.allocateDirect(a.length * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            fb.put(a).position(0);
            return fb;
        }

        private static ShortBuffer toShortBuffer(short[] a) {
            ShortBuffer sb = ByteBuffer.allocateDirect(a.length * 2)
                    .order(ByteOrder.nativeOrder()).asShortBuffer();
            sb.put(a).position(0);
            return sb;
        }
    }

    private static float spow(float v, float p) {
        return (float) (Math.signum(v) * Math.pow(Math.abs(v), p));
    }

    /**
     * Smooth superellipsoid: e1=e2=1 is a sphere; e1=e2=0.58 is an iconic rounded pillow/helmet!
     */
    private static Mesh buildSuperEllipsoid(float rx, float ry, float rz, float e1, float e2, int stacks, int slices) {
        int verts = (stacks + 1) * (slices + 1);
        float[] pos = new float[verts * 3];
        float[] norm = new float[verts * 3];
        short[] idx = new short[stacks * slices * 6];

        int p = 0;
        for (int i = 0; i <= stacks; i++) {
            // Avoid exact poles where spow normal derivative degenerates
            double u = -Math.PI * 0.498 + (Math.PI * 0.996) * i / stacks;
            float cu = (float) Math.cos(u);
            float su = (float) Math.sin(u);
            float c1 = spow(cu, e1);
            float s1 = spow(su, e1);
            float nc1 = spow(cu, 2f - e1);
            float ns1 = spow(su, 2f - e1);

            for (int j = 0; j <= slices; j++) {
                double v = -Math.PI + (2.0 * Math.PI) * j / slices;
                float cv = (float) Math.cos(v);
                float sv = (float) Math.sin(v);

                float x = rx * c1 * spow(cv, e2);
                float y = ry * s1;
                float z = rz * c1 * spow(sv, e2);

                float nx = (nc1 * spow(cv, 2f - e2)) / rx;
                float ny = ns1 / ry;
                float nz = (nc1 * spow(sv, 2f - e2)) / rz;
                float nl = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
                if (nl < 1e-5f) { nx = 0f; ny = 1f; nz = 0f; nl = 1f; }

                pos[p] = x; pos[p + 1] = y; pos[p + 2] = z;
                norm[p] = nx / nl; norm[p + 1] = ny / nl; norm[p + 2] = nz / nl;
                p += 3;
            }
        }

        int k = 0;
        for (int i = 0; i < stacks; i++) {
            for (int j = 0; j < slices; j++) {
                int a = i * (slices + 1) + j;
                int b = a + slices + 1;
                idx[k++] = (short) a;
                idx[k++] = (short) (a + 1);
                idx[k++] = (short) b;
                idx[k++] = (short) (a + 1);
                idx[k++] = (short) (b + 1);
                idx[k++] = (short) b;
            }
        }
        return new Mesh(pos, norm, idx);
    }

    /**
     * Sculpted torus lying in the XY plane (axis along Z) — ideal for visor bezels & halo rings.
     */
    private static Mesh buildTorusXY(float rx, float ry, float tubeR, float squareness, int segsU, int segsV) {
        int verts = (segsU + 1) * (segsV + 1);
        float[] pos = new float[verts * 3];
        float[] norm = new float[verts * 3];
        short[] idx = new short[segsU * segsV * 6];

        int p = 0;
        for (int i = 0; i <= segsU; i++) {
            double u = 2.0 * Math.PI * i / segsU;
            float cu = (float) Math.cos(u);
            float su = (float) Math.sin(u);
            float cx = rx * spow(cu, squareness);
            float cy = ry * spow(su, squareness);
            // Outward radial direction in XY
            float ox = spow(cu, 2f - squareness) / rx;
            float oy = spow(su, 2f - squareness) / ry;
            float ol = (float) Math.sqrt(ox * ox + oy * oy);
            if (ol < 1e-5f) ol = 1f;
            ox /= ol;
            oy /= ol;

            for (int j = 0; j <= segsV; j++) {
                double v = 2.0 * Math.PI * j / segsV;
                float cv = (float) Math.cos(v);
                float sv = (float) Math.sin(v);
                float nx = ox * cv;
                float ny = oy * cv;
                float nz = sv;
                pos[p] = cx + tubeR * nx;
                pos[p + 1] = cy + tubeR * ny;
                pos[p + 2] = tubeR * nz;
                norm[p] = nx;
                norm[p + 1] = ny;
                norm[p + 2] = nz;
                p += 3;
            }
        }

        int k = 0;
        for (int i = 0; i < segsU; i++) {
            for (int j = 0; j < segsV; j++) {
                int a = i * (segsV + 1) + j;
                int b = a + segsV + 1;
                idx[k++] = (short) a;
                idx[k++] = (short) b;
                idx[k++] = (short) (a + 1);
                idx[k++] = (short) (a + 1);
                idx[k++] = (short) b;
                idx[k++] = (short) (b + 1);
            }
        }
        return new Mesh(pos, norm, idx);
    }

    /**
     * Smooth capsule aligned along X axis (used for sculpted 3D brows, lips, jaw trim).
     */
    private static Mesh buildCapsuleX(float halfLen, float radius, int stacks, int slices) {
        int verts = (stacks + 1) * (slices + 1);
        float[] pos = new float[verts * 3];
        float[] norm = new float[verts * 3];
        short[] idx = new short[stacks * slices * 6];

        int p = 0;
        for (int i = 0; i <= stacks; i++) {
            double phi = -Math.PI * 0.5 + Math.PI * i / stacks;
            float cp = (float) Math.cos(phi);
            float sp = (float) Math.sin(phi);
            float xOff = (i < stacks / 2) ? -halfLen : (i > stacks / 2 ? halfLen : 0f);
            if (i == stacks / 2) sp = 0f;
            float x = xOff + radius * sp;

            for (int j = 0; j <= slices; j++) {
                double th = 2.0 * Math.PI * j / slices;
                float ct = (float) Math.cos(th);
                float st = (float) Math.sin(th);
                float ny = cp * ct;
                float nz = cp * st;
                pos[p] = x;
                pos[p + 1] = radius * ny;
                pos[p + 2] = radius * nz;
                norm[p] = sp;
                norm[p + 1] = ny;
                norm[p + 2] = nz;
                p += 3;
            }
        }

        int k = 0;
        for (int i = 0; i < stacks; i++) {
            for (int j = 0; j < slices; j++) {
                int a = i * (slices + 1) + j;
                int b = a + slices + 1;
                idx[k++] = (short) a;
                idx[k++] = (short) b;
                idx[k++] = (short) (a + 1);
                idx[k++] = (short) (a + 1);
                idx[k++] = (short) b;
                idx[k++] = (short) (b + 1);
            }
        }
        return new Mesh(pos, norm, idx);
    }

    /**
     * Curved 3D lip arc along X (curves gently forward in Z and smiles/frowns in Y).
     */
    private static Mesh buildLipArc(float halfWidth, float tubeR, float curveY, float curveZ, int segsU, int segsV) {
        int verts = (segsU + 1) * (segsV + 1);
        float[] pos = new float[verts * 3];
        float[] norm = new float[verts * 3];
        short[] idx = new short[segsU * segsV * 6];

        int p = 0;
        for (int i = 0; i <= segsU; i++) {
            float t = -1f + 2f * i / segsU; // -1..1
            float x = t * halfWidth;
            float y = curveY * (1f - t * t);
            float z = curveZ * (1f - t * t);
            // Taper ends cleanly into rounded corners
            float endTaper = (float) Math.sqrt(Math.max(0.05f, 1f - 0.82f * t * t));
            float r = tubeR * endTaper;

            for (int j = 0; j <= segsV; j++) {
                double v = 2.0 * Math.PI * j / segsV;
                float cv = (float) Math.cos(v);
                float sv = (float) Math.sin(v);
                pos[p] = x;
                pos[p + 1] = y + r * cv;
                pos[p + 2] = z + r * sv;
                norm[p] = t * 0.25f;
                norm[p + 1] = cv;
                norm[p + 2] = sv;
                p += 3;
            }
        }

        int k = 0;
        for (int i = 0; i < segsU; i++) {
            for (int j = 0; j < segsV; j++) {
                int a = i * (segsV + 1) + j;
                int b = a + segsV + 1;
                idx[k++] = (short) a;
                idx[k++] = (short) b;
                idx[k++] = (short) (a + 1);
                idx[k++] = (short) (a + 1);
                idx[k++] = (short) b;
                idx[k++] = (short) (b + 1);
            }
        }
        return new Mesh(pos, norm, idx);
    }

    // =========================================================================
    // Dedicated EGL14 + GLES20 60fps Studio Render Thread
    // =========================================================================

    private final class RenderThread extends Thread {
        private final SurfaceTexture surfaceTexture;
        private final Object pauseLock = new Object();
        private volatile boolean running = true;
        private volatile boolean paused = false;
        private volatile int viewW;
        private volatile int viewH;
        private volatile boolean sizeDirty = true;

        private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
        private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
        private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;

        private int program;
        private int uMVP, uModel, uCamPos, uBaseColor, uRimColor, uEmissive;
        private int uShininess, uSpecStrength, uRimStrength, uRimPower, uAlpha;
        private int aPos, aNorm;

        // Procedural 3D meshes
        private Mesh helmetMesh;
        private Mesh visorMesh;
        private Mesh bezelMesh;
        private Mesh jawMesh;
        private Mesh jawTrimMesh;
        private Mesh earPodMesh;
        private Mesh earRingMesh;
        private Mesh finMesh;
        private Mesh torsoMesh;
        private Mesh collarMesh;
        private Mesh neckMesh;
        private Mesh eyeMesh;
        private Mesh lidMesh;
        private Mesh browMesh;
        private Mesh upperLipMesh;
        private Mesh lowerLipMesh;
        private Mesh mouthCoreMesh;
        private Mesh sphereMesh;
        private Mesh haloMesh;

        // Matrices
        private final float[] projMat = new float[16];
        private final float[] viewMat = new float[16];
        private final float[] vpMat = new float[16];
        private final float[] rootMat = new float[16];
        private final float[] headMat = new float[16];
        private final float[] jawMat = new float[16];
        private final float[] partMat = new float[16];
        private final float[] mvpMat = new float[16];

        // Smooth animation state (spring-filtered at 60 fps)
        private final Random rng = new Random(42);
        private float time = 0f;
        private float tiltX = 0f, tiltY = 0f;
        private float headYaw = 0f, headPitch = 0f, headRoll = 0f;
        private float finLag = 0f;
        private float gazeX = 0f, gazeY = 0f;
        private float targetGazeX = 0f, targetGazeY = 0f;
        private float nextGazeChange = 2.2f;

        private float blinkAmt = 0f;
        private float nextBlinkTime = 2.6f;
        private boolean doubleBlinkPending = false;

        private float happySquint = 0f;
        private float browLift = 0f;
        private float browAsym = 0f;
        private float mouthOpen = 0f;
        private float mouthWide = 0.52f;
        private float mouthSmile = 0.45f;
        private float speechEnergy = 0f;
        private float listenEnergy = 0f;
        private float thinkBlend = 0f;
        private float listenBlend = 0f;
        private float speakBlend = 0f;
        private float dizzyPulse = 0f;
        private float emoR = 0.95f, emoG = 0.68f, emoB = 0.24f;
        private float emoTintWeight = 0f;
        private float offlineBlend = 0f;
        private float happyPulse = 0f;
        private float flipTumble = 0f;
        private float chargeSurprise = 0f;
        private float nodPhase = 0f;
        private float nodAmp = 0f;

        RenderThread(SurfaceTexture st, int w, int h, boolean startPaused) {
            super("r1-edison-gl");
            this.surfaceTexture = st;
            this.viewW = Math.max(1, w);
            this.viewH = Math.max(1, h);
            this.paused = startPaused;
        }

        void resize(int w, int h) {
            this.viewW = Math.max(1, w);
            this.viewH = Math.max(1, h);
            this.sizeDirty = true;
        }

        void setPaused(boolean p) {
            synchronized (pauseLock) {
                this.paused = p;
                if (!p) pauseLock.notifyAll();
            }
            pacer.wake();
        }

        void requestStop() {
            synchronized (pauseLock) {
                this.running = false;
                this.paused = false;
                pauseLock.notifyAll();
            }
            pacer.wake();
        }

        @Override
        public void run() {
            if (!initEgl()) {
                Log.e(TAG, "EGL init failed");
                return;
            }
            try {
                initGlResources();
                long lastNs = System.nanoTime();

                while (running) {
                    if (paused) {
                        synchronized (pauseLock) {
                            while (running && paused) {
                                try { pauseLock.wait(); } catch (InterruptedException ignored) { }
                            }
                        }
                        if (!running) break;
                        lastNs = System.nanoTime();
                        continue;
                    }

                    long intervalMs = pacer.frameIntervalMs(!"idle".equals(state) || agentAttention);
                    if (intervalMs <= 0L) {
                        // Deep idle: hold the last frame, wake for a short blink burst.
                        if (pacer.park()) nextBlinkTime = time;
                        lastNs = System.nanoTime();
                        continue;
                    }
                    long nowNs = System.nanoTime();
                    float dt = (nowNs - lastNs) / 1_000_000_000f;
                    lastNs = nowNs;
                    if (dt < 0.001f) dt = 0.016f;
                    if (dt > 0.05f) dt = 0.05f;

                    if (sizeDirty) {
                        sizeDirty = false;
                        updateProjection(viewW, viewH);
                    }

                    stepAnimation(dt);
                    drawFrame();
                    EGL14.eglSwapBuffers(eglDisplay, eglSurface);

                    AvatarFramePacer.holdFrame(nowNs, intervalMs);
                }
            } catch (Exception e) {
                Log.e(TAG, "GL render error: " + e.getMessage(), e);
            } finally {
                releaseEgl();
            }
        }

        private boolean initEgl() {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false;
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) return false;

            // Prefer 4x MSAA for crisp anti-aliased 3D silhouettes; fall back gracefully if unsupported
            int[] attribsMsaa = {
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 16,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SAMPLE_BUFFERS, 1,
                    EGL14.EGL_SAMPLES, 4,
                    EGL14.EGL_NONE
            };
            int[] attribsPlain = {
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 16,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE
            };

            EGLConfig[] configs = new EGLConfig[1];
            int[] num = new int[1];
            boolean ok = EGL14.eglChooseConfig(eglDisplay, attribsMsaa, 0, configs, 0, 1, num, 0) && num[0] > 0;
            if (!ok) {
                ok = EGL14.eglChooseConfig(eglDisplay, attribsPlain, 0, configs, 0, 1, num, 0) && num[0] > 0;
            }
            if (!ok) return false;

            int[] ctxAttribs = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
            if (eglContext == EGL14.EGL_NO_CONTEXT) return false;

            int[] surfAttribs = { EGL14.EGL_NONE };
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], surfaceTexture, surfAttribs, 0);
            if (eglSurface == EGL14.EGL_NO_SURFACE) return false;

            return EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
        }

        private void releaseEgl() {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface);
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
                EGL14.eglTerminate(eglDisplay);
            }
            eglSurface = EGL14.EGL_NO_SURFACE;
            eglContext = EGL14.EGL_NO_CONTEXT;
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }

        private int compileShader(int type, String src) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            int[] st = new int[1];
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, st, 0);
            if (st[0] == 0) {
                Log.e(TAG, "Shader compile error: " + GLES20.glGetShaderInfoLog(s));
            }
            return s;
        }

        private void initGlResources() {
            int vs = compileShader(GLES20.GL_VERTEX_SHADER, VERT_SHADER);
            int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAG_SHADER);
            program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, vs);
            GLES20.glAttachShader(program, fs);
            GLES20.glLinkProgram(program);

            uMVP = GLES20.glGetUniformLocation(program, "uMVP");
            uModel = GLES20.glGetUniformLocation(program, "uModel");
            uCamPos = GLES20.glGetUniformLocation(program, "uCamPos");
            uBaseColor = GLES20.glGetUniformLocation(program, "uBaseColor");
            uRimColor = GLES20.glGetUniformLocation(program, "uRimColor");
            uEmissive = GLES20.glGetUniformLocation(program, "uEmissive");
            uShininess = GLES20.glGetUniformLocation(program, "uShininess");
            uSpecStrength = GLES20.glGetUniformLocation(program, "uSpecStrength");
            uRimStrength = GLES20.glGetUniformLocation(program, "uRimStrength");
            uRimPower = GLES20.glGetUniformLocation(program, "uRimPower");
            uAlpha = GLES20.glGetUniformLocation(program, "uAlpha");
            aPos = GLES20.glGetAttribLocation(program, "aPos");
            aNorm = GLES20.glGetAttribLocation(program, "aNorm");

            // Build all smooth 3D character meshes once on GL thread
            helmetMesh    = buildSuperEllipsoid(0.92f, 0.72f, 0.76f, 0.56f, 0.56f, 26, 34);
            visorMesh     = buildSuperEllipsoid(0.75f, 0.53f, 0.22f, 0.52f, 0.52f, 22, 28);
            bezelMesh     = buildTorusXY(0.76f, 0.54f, 0.040f, 0.54f, 44, 14);
            jawMesh       = buildSuperEllipsoid(0.46f, 0.115f, 0.34f, 0.62f, 0.58f, 16, 22);
            jawTrimMesh   = buildCapsuleX(0.20f, 0.018f, 10, 12);
            earPodMesh    = buildSuperEllipsoid(0.14f, 0.24f, 0.24f, 0.45f, 0.85f, 14, 18);
            earRingMesh   = buildTorusXY(0.20f, 0.20f, 0.026f, 0.95f, 26, 12);
            finMesh       = buildSuperEllipsoid(0.052f, 0.185f, 0.105f, 0.55f, 0.72f, 14, 16);
            torsoMesh     = buildSuperEllipsoid(0.62f, 0.36f, 0.44f, 0.68f, 0.78f, 18, 26);
            collarMesh    = buildTorusXY(0.36f, 0.36f, 0.032f, 0.95f, 32, 12);
            neckMesh      = buildSuperEllipsoid(0.16f, 0.20f, 0.16f, 0.40f, 0.95f, 12, 16);

            // Expressive face parts
            eyeMesh       = buildSuperEllipsoid(0.140f, 0.190f, 0.075f, 0.72f, 0.78f, 16, 20);
            lidMesh       = buildSuperEllipsoid(0.175f, 0.125f, 0.088f, 0.68f, 0.78f, 12, 16);
            browMesh      = buildCapsuleX(0.125f, 0.022f, 10, 12);
            // Both lips curve gently downward in the center -> warm natural smile corners!
            upperLipMesh  = buildLipArc(0.21f, 0.016f, -0.028f, 0.045f, 22, 10);
            lowerLipMesh  = buildLipArc(0.20f, 0.017f, -0.042f, 0.045f, 22, 10);
            mouthCoreMesh = buildSuperEllipsoid(0.17f, 0.085f, 0.04f, 0.75f, 0.80f, 12, 16);

            sphereMesh    = buildSuperEllipsoid(1f, 1f, 1f, 1f, 1f, 14, 18);
            haloMesh      = buildTorusXY(1.18f, 1.18f, 0.015f, 1f, 44, 10);

            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            GLES20.glDepthFunc(GLES20.GL_LEQUAL);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            // Match R1 obsidian BG #08080A exactly
            GLES20.glClearColor(8f / 255f, 8f / 255f, 10f / 255f, 1f);
        }

        private void updateProjection(int w, int h) {
            GLES20.glViewport(0, 0, w, h);
            float aspect = (float) w / (float) Math.max(1, h);
            // Frame Edison heroically whether tall (idle) or wide (speaking split view)
            float fov = aspect > 1.12f ? 32f : 35f;
            Matrix.perspectiveM(projMat, 0, fov, aspect, 0.5f, 25f);
            float camZ = aspect > 1.12f ? 4.35f : 4.75f;
            float camY = aspect > 1.12f ? 0.06f : -0.04f;
            Matrix.setLookAtM(viewMat, 0,
                    0f, camY, camZ,
                    0f, -0.10f, 0f,
                    0f, 1f, 0f);
            Matrix.multiplyMM(vpMat, 0, projMat, 0, viewMat, 0);
        }

        private float lerp(float a, float b, float t) {
            return a + (b - a) * Math.min(1f, Math.max(0f, t));
        }

        private void stepAnimation(float dt) {
            time += dt;

            String st = state;
            boolean isListening = "listening".equals(st);
            boolean isThinking  = "thinking".equals(st);
            boolean isSpeaking  = "speaking".equals(st);

            // Smooth state weights
            listenBlend  = lerp(listenBlend,  isListening ? 1f : 0f, dt * 7f);
            thinkBlend   = lerp(thinkBlend,   isThinking  ? 1f : 0f, dt * 6f);
            speakBlend   = lerp(speakBlend,   isSpeaking  ? 1f : 0f, dt * 8f);
            offlineBlend = lerp(offlineBlend, offline     ? 1f : 0f, dt * 4f);

            // Accelerometer tilt smoothing
            tiltX = lerp(tiltX, tiltTargetX, dt * 7f);
            tiltY = lerp(tiltY, tiltTargetY, dt * 7f);

            // Tap happy reaction decay & shake dizzy reaction decay
            if (happyPulseTrigger > 0.5f) {
                happyPulse = 1f;
                happyPulseTrigger = 0f;
            }
            happyPulse = Math.max(0f, happyPulse - dt * 1.35f);

            if (dizzyPulseTrigger > 0.5f) {
                dizzyPulse = 1f;
                dizzyPulseTrigger = 0f;
            }
            dizzyPulse = Math.max(0f, dizzyPulse - dt * 0.62f);

            if (flipTumbleTrigger > 0.5f) {
                flipTumble = 1f;
                flipTumbleTrigger = 0f;
            }
            flipTumble = Math.max(0f, flipTumble - dt * 1.15f);

            if (chargeSurpriseTrigger > 0.5f) {
                chargeSurprise = 1f;
                chargeSurpriseTrigger = 0f;
            }
            chargeSurprise = Math.max(0f, chargeSurprise - dt * 0.72f);

            // Auto-fade emotion gently back to neutral after 9s in idle
            String curEmo = emotion;
            if (!isSpeaking && !"neutral".equals(curEmo) && emotionSetAtMs > 0L
                    && (System.currentTimeMillis() - emotionSetAtMs) > 9000L) {
                curEmo = "neutral";
                emotion = "neutral";
            }

            // Listening mic energy
            listenEnergy = lerp(listenEnergy, micEnergyTarget, dt * 14f);
            micEnergyTarget *= (float) Math.pow(0.08, dt);

            // Speaking viseme smoothing (with graceful procedural fallback if a chunk hasn't ticked in >220ms)
            long sinceViseme = System.currentTimeMillis() - lastVisemeMs;
            float targetOpen = 0f;
            float targetWide = 0.52f;
            float targetRms  = 0f;

            if (isSpeaking) {
                if (sinceViseme < 260L) {
                    targetOpen = speechOpenTarget;
                    targetWide = speechWideTarget;
                    targetRms  = speechRmsTarget;
                } else {
                    // Subtle breathy micro-motion between TTS sentences
                    targetOpen = 0.04f;
                    targetWide = 0.50f;
                    targetRms  = 0.05f;
                }
                if (speechEmphasisTarget > 0.25f) {
                    nodAmp = Math.min(1f, Math.max(nodAmp, speechEmphasisTarget * 0.9f));
                    speechEmphasisTarget *= 0.6f;
                }
            } else {
                speechEmphasisTarget = 0f;
            }

            // Fast mouth attack (22/s), smooth organic release (13/s) for ultra-crisp lip-sync!
            float openRate = (targetOpen > mouthOpen) ? 26f : 14f;
            mouthOpen    = lerp(mouthOpen, targetOpen, dt * openRate);
            mouthWide    = lerp(mouthWide, targetWide, dt * 15f);
            speechEnergy = lerp(speechEnergy, targetRms, dt * 14f);

            // Conversational speaking nods
            nodPhase += dt * (4.5f + speechEnergy * 3.5f);
            nodAmp = Math.max(0f, nodAmp - dt * 1.9f);

            // Natural blinking (single + occasional double blink!)
            if (time >= nextBlinkTime) {
                blinkAmt = 1f;
                if (doubleBlinkPending) {
                    doubleBlinkPending = false;
                    nextBlinkTime = time + 2.4f + rng.nextFloat() * 3.2f;
                } else if (rng.nextFloat() < 0.22f) {
                    doubleBlinkPending = true;
                    nextBlinkTime = time + 0.21f;
                } else {
                    nextBlinkTime = time + 2.5f + rng.nextFloat() * 3.5f;
                }
            }
            if (blinkAmt > 0f) {
                blinkAmt = Math.max(0f, blinkAmt - dt * 7.5f);
            }

            // Natural idle curious glances
            if (time >= nextGazeChange) {
                nextGazeChange = time + 1.8f + rng.nextFloat() * 2.6f;
                if (rng.nextFloat() < 0.55f) {
                    targetGazeX = 0f;
                    targetGazeY = 0f;
                } else {
                    targetGazeX = (rng.nextFloat() - 0.5f) * 0.9f;
                    targetGazeY = (rng.nextFloat() - 0.5f) * 0.45f;
                }
            }

            // Desired gaze, head pose, eyebrows, and smile per state
            float wantYaw = tiltX * 16f;
            float wantPitch = -tiltY * 11f;
            float wantRoll = -tiltX * 5f;
            float wantGazeX = tiltX * 0.35f;
            float wantGazeY = -tiltY * 0.25f;
            float wantBrowLift = 0f;
            float wantBrowAsym = 0f;
            float wantHappy = happyPulse * 0.95f;
            float wantSmile = 0.45f + happyPulse * 0.55f;

            if (isListening) {
                // Lean forward slightly, lock eyes attentively onto user, curious slight tilt
                wantYaw   = tiltX * 10f + (float) Math.sin(time * 1.5f) * 3f;
                wantPitch = 4f + listenEnergy * 3.5f + tiltY * 6f;
                wantRoll  = 6.5f + (float) Math.sin(time * 1.2f) * 2.5f;
                wantGazeX = tiltX * 0.2f;
                wantGazeY = 0.08f;
                wantBrowLift = 0.55f + listenEnergy * 0.45f;
                wantSmile = 0.35f;
            } else if (isThinking) {
                // Classic pondering head tilt + look UP-and-right + asymmetric thoughtful brow!
                wantYaw   = 12f + (float) Math.sin(time * 0.9f) * 5f;
                wantPitch = -10.5f + (float) Math.cos(time * 1.1f) * 2.5f;
                wantRoll  = -12.5f + (float) Math.sin(time * 0.7f) * 2.5f;
                wantGazeX = 0.48f + (float) Math.sin(time * 1.3f) * 0.18f;
                wantGazeY = 0.44f + (float) Math.cos(time * 1.0f) * 0.10f;
                wantBrowLift = 0.25f;
                wantBrowAsym = 1.0f;
                wantSmile = -0.15f;
            } else if (isSpeaking) {
                // Expressive conversational head motion + emphasis nods + animated brows!
                float nod = (float) Math.sin(nodPhase) * (3.5f + nodAmp * 6.5f);
                wantYaw   = tiltX * 10f + (float) Math.sin(time * 1.35f) * (6.5f + speechEnergy * 4f);
                wantPitch = 2f + nod + tiltY * 6f;
                wantRoll  = (float) Math.cos(time * 1.05f) * (4.5f + speechEnergy * 3.5f);
                wantGazeX = tiltX * 0.25f + (float) Math.sin(time * 0.9f) * 0.14f;
                wantGazeY = 0.04f;
                wantBrowLift = 0.18f + speechEnergy * 0.65f + nodAmp * 0.35f;
                wantBrowAsym = (float) Math.sin(time * 1.4f) * 0.22f;
                wantHappy = Math.max(wantHappy, speechEnergy * 0.25f);
                wantSmile = 0.40f;
            } else if (offline) {
                // Drowsy lowered head
                wantPitch = 12f + (float) Math.sin(time * 0.8f) * 2f;
                wantRoll  = -5f;
                wantGazeY = -0.25f;
                wantSmile = 0.05f;
            } else {
                // Idle living presence: gentle curious micro-glances + happy poke bob
                float pokeBob = (float) Math.sin(happyPulse * Math.PI * 2.0) * 9f * happyPulse;
                wantYaw   += targetGazeX * 10f + (float) Math.sin(time * 0.55f) * 3.5f;
                wantPitch += -targetGazeY * 6f + (float) Math.sin(time * 0.85f) * 2.0f + pokeBob;
                wantRoll  += (float) Math.cos(time * 0.62f) * 2.2f + happyPulse * 7f;
                wantGazeX += targetGazeX * 0.55f;
                wantGazeY += targetGazeY * 0.40f;
                wantBrowLift = happyPulse * 0.65f;

                // Contextual micro-life when idle
                if (lowBattery) {
                    wantPitch += 8.5f;
                    wantGazeY -= 0.22f;
                    wantSmile = 0.12f;
                } else if (charging) {
                    wantHappy = Math.max(wantHappy, 0.28f + 0.08f * (float) Math.sin(time * 1.6f));
                    wantSmile = Math.max(wantSmile, 0.68f);
                }
                if (agentAttention && ((int) (time * 0.45f) % 3 == 0)) {
                    // Curious glance toward the right wheel dial when an Agent needs PIN approval
                    wantYaw += 11f;
                    wantGazeX = 0.68f;
                    wantBrowAsym = 0.55f;
                }
            }

            // Semantic LLM-driven emotion choreography overlay (active while speaking & post-reply)
            float wantEmoR = 0.95f, wantEmoG = 0.68f, wantEmoB = 0.24f, wantEmoW = 0f;
            if (!isListening && !isThinking && !offline) {
                if ("happy".equals(curEmo)) {
                    wantHappy = Math.max(wantHappy, 0.68f);
                    wantSmile = 0.95f;
                    wantBrowLift += 0.30f;
                    wantEmoR = 0.45f; wantEmoG = 0.88f; wantEmoB = 0.58f; wantEmoW = 0.55f;
                } else if ("amused".equals(curEmo)) {
                    wantHappy = Math.max(wantHappy, 0.52f);
                    wantSmile = 0.88f;
                    wantRoll += 8.5f;
                    wantBrowAsym = 0.65f;
                    wantEmoR = 1.00f; wantEmoG = 0.72f; wantEmoB = 0.32f; wantEmoW = 0.50f;
                } else if ("curious".equals(curEmo)) {
                    wantRoll -= 10.5f;
                    wantYaw += 6.5f;
                    wantBrowLift += 0.48f;
                    wantBrowAsym = 0.85f;
                    wantEmoR = 0.38f; wantEmoG = 0.82f; wantEmoB = 0.95f; wantEmoW = 0.55f;
                } else if ("surprised".equals(curEmo)) {
                    wantPitch -= 6.5f;
                    wantBrowLift += 0.92f;
                    wantSmile = 0.20f;
                    wantEmoR = 1.00f; wantEmoG = 0.92f; wantEmoB = 0.62f; wantEmoW = 0.65f;
                } else if ("empathetic".equals(curEmo)) {
                    wantPitch += 5.5f;
                    wantRoll += 6.0f;
                    wantBrowLift -= 0.12f;
                    wantSmile = 0.32f;
                    wantEmoR = 0.92f; wantEmoG = 0.58f; wantEmoB = 0.62f; wantEmoW = 0.55f;
                } else if ("focused".equals(curEmo)) {
                    wantBrowLift -= 0.24f;
                    wantSmile = 0.18f;
                    wantEmoR = 0.98f; wantEmoG = 0.76f; wantEmoB = 0.36f; wantEmoW = 0.40f;
                } else if ("warning".equals(curEmo)) {
                    wantBrowLift -= 0.36f;
                    wantSmile = -0.35f;
                    wantEmoR = 0.96f; wantEmoG = 0.34f; wantEmoB = 0.28f; wantEmoW = 0.82f;
                }
            }

            // Playful shake-to-dizzy head wobble override
            if (dizzyPulse > 0.02f) {
                float wobble = (float) Math.sin(dizzyPulse * 18.0f) * dizzyPulse;
                wantRoll += wobble * 24f;
                wantYaw += (float) Math.cos(dizzyPulse * 14.0f) * dizzyPulse * 18f;
                wantGazeX = wobble * 0.75f;
                wantGazeY = (float) Math.cos(dizzyPulse * 15.0f) * dizzyPulse * 0.45f;
                wantBrowAsym = wobble * 0.9f;
            }

            emoR = lerp(emoR, wantEmoR, dt * 4.5f);
            emoG = lerp(emoG, wantEmoG, dt * 4.5f);
            emoB = lerp(emoB, wantEmoB, dt * 4.5f);
            emoTintWeight = lerp(emoTintWeight, wantEmoW, dt * 4.5f);

            headYaw   = lerp(headYaw, wantYaw, dt * 6.5f);
            headPitch = lerp(headPitch, wantPitch, dt * 7.0f);
            headRoll  = lerp(headRoll, wantRoll, dt * 6.0f);
            finLag    = lerp(finLag, headPitch * 0.45f + headRoll * 0.35f, dt * 4.5f);

            gazeX       = lerp(gazeX, wantGazeX, dt * 11f);
            gazeY       = lerp(gazeY, wantGazeY, dt * 11f);
            browLift    = lerp(browLift, wantBrowLift, dt * 10f);
            browAsym    = lerp(browAsym, wantBrowAsym, dt * 8f);
            happySquint = lerp(happySquint, wantHappy, dt * 9f);
            mouthSmile  = lerp(mouthSmile, wantSmile, dt * 7f);
        }

        private void drawMesh(
                Mesh mesh,
                float[] modelMat,
                float br, float bg, float bb,
                float rr, float rg, float rb,
                float er, float eg, float eb,
                float shininess, float specStrength, float rimStrength, float rimPower, float alpha) {
            Matrix.multiplyMM(mvpMat, 0, vpMat, 0, modelMat, 0);
            GLES20.glUniformMatrix4fv(uMVP, 1, false, mvpMat, 0);
            GLES20.glUniformMatrix4fv(uModel, 1, false, modelMat, 0);
            GLES20.glUniform3f(uBaseColor, br, bg, bb);
            GLES20.glUniform3f(uRimColor, rr, rg, rb);
            GLES20.glUniform3f(uEmissive, er, eg, eb);
            GLES20.glUniform1f(uShininess, shininess);
            GLES20.glUniform1f(uSpecStrength, specStrength);
            GLES20.glUniform1f(uRimStrength, rimStrength);
            GLES20.glUniform1f(uRimPower, rimPower);
            GLES20.glUniform1f(uAlpha, alpha);

            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, mesh.posBuf);
            GLES20.glEnableVertexAttribArray(aNorm);
            GLES20.glVertexAttribPointer(aNorm, 3, GLES20.GL_FLOAT, false, 0, mesh.normBuf);

            GLES20.glDrawElements(GLES20.GL_TRIANGLES, mesh.indexCount, GLES20.GL_UNSIGNED_SHORT, mesh.idxBuf);
        }

        private void drawFrame() {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
            GLES20.glUseProgram(program);
            GLES20.glUniform3f(uCamPos, 0f, 0f, 4.6f);

            // Dynamic accent & Daily Outfit colorway blends smoothly by state:
            int outfitIdx = getActiveOutfitIndex();
            float[] shellCol = OUTFIT_SHELL[outfitIdx];
            float[] trimCol  = OUTFIT_TRIM[outfitIdx];
            float[] baseAcc  = OUTFIT_ACCENT[outfitIdx];

            float accR = baseAcc[0], accG = baseAcc[1], accB = baseAcc[2];
            accR = lerp(accR, 0.96f, listenBlend);
            accG = lerp(accG, 0.39f, listenBlend);
            accB = lerp(accB, 0.30f, listenBlend);

            accR = lerp(accR, 1.00f, speakBlend * 0.65f);
            accG = lerp(accG, 0.86f, speakBlend * 0.65f);
            accB = lerp(accB, 0.58f, speakBlend * 0.65f);

            if (chargeSurprise > 0.02f) {
                accR = lerp(accR, 0.38f, chargeSurprise * 0.85f);
                accG = lerp(accG, 0.96f, chargeSurprise * 0.85f);
                accB = lerp(accB, 0.62f, chargeSurprise * 0.85f);
            } else if (emoTintWeight > 0.01f) {
                accR = lerp(accR, emoR, emoTintWeight);
                accG = lerp(accG, emoG, emoTintWeight);
                accB = lerp(accB, emoB, emoTintWeight);
            } else if (charging && listenBlend < 0.1f && thinkBlend < 0.1f && !offline) {
                float chgPulse = 0.22f + 0.10f * (float) Math.sin(time * 2.2f);
                accR = lerp(accR, 0.42f, chgPulse);
                accG = lerp(accG, 0.88f, chgPulse);
                accB = lerp(accB, 0.52f, chgPulse);
            }

            accR = lerp(accR, 0.42f, offlineBlend * 0.75f);
            accG = lerp(accG, 0.46f, offlineBlend * 0.75f);
            accB = lerp(accB, 0.54f, offlineBlend * 0.75f);

            // Subtle breathing hover motion + lean forward slightly when listening + charge bounce
            float breathRate = lowBattery ? 1.25f : 2.0f;
            float surgeBounce = (float) Math.sin(chargeSurprise * Math.PI * 3.0) * 0.14f * chargeSurprise;
            float breathY = (float) Math.sin(time * breathRate) * 0.052f + happyPulse * 0.08f + surgeBounce;
            float leanZ = listenBlend * 0.16f + speakBlend * 0.06f + chargeSurprise * 0.12f;

            Matrix.setIdentityM(rootMat, 0);
            Matrix.translateM(rootMat, 0, tiltX * 0.09f, 0.04f + breathY, leanZ);

            // =================================================================
            // 1. FLOATING SCULPTED TORSO BUST + COLLAR + CHEST CORE + HOVER RING
            // =================================================================
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, 0f, -1.04f - breathY * 0.35f, -0.04f);
            Matrix.rotateM(partMat, 0, headYaw * 0.25f, 0f, 1f, 0f);
            Matrix.rotateM(partMat, 0, headRoll * 0.2f, 0f, 0f, 1f);
            // Satin ceramic shoulders tinted by daily outfit
            drawMesh(torsoMesh, partMat,
                    shellCol[0] * 0.84f, shellCol[1] * 0.84f, shellCol[2] * 0.86f,
                    accR, accG, accB,
                    0f, 0f, 0f,
                    36f, 0.42f, 0.72f, 2.5f, 1f);

            // Brushed metallic collar ring resting proudly atop the shoulders
            Matrix.translateM(partMat, 0, 0f, 0.33f, 0.02f);
            Matrix.rotateM(partMat, 0, 90f, 1f, 0f, 0f);
            drawMesh(collarMesh, partMat,
                    trimCol[0], trimCol[1], trimCol[2],
                    1.0f, 0.86f, 0.50f,
                    accR * (0.16f + chargeSurprise * 0.65f),
                    accG * (0.12f + chargeSurprise * 0.65f),
                    accB * (0.05f + chargeSurprise * 0.55f),
                    68f, 0.90f, 0.65f, 2.2f, 1f);

            // Luminous chest core indicator pill (pulses gently with speech/mic!)
            float coreGlow = 0.38f + 0.15f * (float) Math.sin(time * 2.8f) + speechEnergy * 0.80f + listenEnergy * 0.80f;
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, 0f, -1.00f - breathY * 0.35f, 0.40f);
            Matrix.scaleM(partMat, 0, 0.11f, 0.038f, 0.038f);
            drawMesh(sphereMesh, partMat,
                    0.2f, 0.15f, 0.1f,
                    accR, accG, accB,
                    accR * coreGlow, accG * coreGlow, accB * coreGlow,
                    24f, 0.3f, 0.4f, 2f, 1f);

            // Sleek glowing anti-grav hover ring floating beneath the torso bust
            float hoverPulse = 0.40f + 0.12f * (float) Math.sin(time * 2.0f) + speechEnergy * 0.35f + listenEnergy * 0.35f;
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, 0f, -1.48f - breathY * 0.65f, -0.02f);
            Matrix.rotateM(partMat, 0, 82f, 1f, 0f, 0f);
            Matrix.scaleM(partMat, 0, 0.42f, 0.42f, 0.42f);
            drawMesh(haloMesh, partMat,
                    0.75f, 0.55f, 0.20f,
                    accR, accG, accB,
                    accR * hoverPulse, accG * hoverPulse, accB * hoverPulse,
                    48f, 0.6f, 0.5f, 2f, 0.55f);

            // Articulated dark titanium neck cylinder (clean visual gap between head and torso)
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, 0f, -0.60f, -0.02f);
            drawMesh(neckMesh, partMat,
                    0.09f, 0.095f, 0.115f,
                    accR, accG, accB,
                    0f, 0f, 0f,
                    48f, 0.45f, 0.35f, 2.6f, 1f);

            // =================================================================
            // 2. ARTICULATED 3D HEAD GROUP
            // =================================================================
            // Smooth 360-degree flip-over tumble impulse (inspired by Muse Charm flip physics!)
            float tumbleDeg = 0f;
            if (flipTumble > 0.005f) {
                float p = 1f - flipTumble;
                float ease = 1f - (1f - p) * (1f - p);
                tumbleDeg = ease * 360f;
            }
            Matrix.setIdentityM(headMat, 0);
            Matrix.multiplyMM(headMat, 0, rootMat, 0, headMat, 0);
            Matrix.translateM(headMat, 0, 0f, 0.20f, 0f);
            Matrix.rotateM(headMat, 0, headYaw, 0f, 1f, 0f);
            Matrix.rotateM(headMat, 0, headPitch, 1f, 0f, 0f);
            Matrix.rotateM(headMat, 0, headRoll + tumbleDeg, 0f, 0f, 1f);

            // 2a. Main Satin Ceramic Helmet Shell (Daily Outfit Palette)
            drawMesh(helmetMesh, headMat,
                    shellCol[0], shellCol[1], shellCol[2],
                    accR, accG, accB,
                    0f, 0f, 0f,
                    38f, 0.48f, 0.88f, 2.4f, 1f);

            // 2b. Machined Metallic Visor Bezel Frame (Daily Outfit Trim)
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, headMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, 0f, 0.02f, 0.66f);
            drawMesh(bezelMesh, partMat,
                    trimCol[0], trimCol[1], trimCol[2],
                    1.0f, 0.86f, 0.52f,
                    accR * (0.14f + speechEnergy * 0.16f + listenEnergy * 0.20f + chargeSurprise * 0.55f),
                    accG * (0.12f + speechEnergy * 0.14f + listenEnergy * 0.15f + chargeSurprise * 0.55f),
                    accB * (0.06f + chargeSurprise * 0.45f),
                    72f, 0.95f, 0.70f, 2.0f, 1f);

            // 2c. Recessed Glossy Smoked-Sapphire Glass Faceplate Visor
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, headMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, 0f, 0.02f, 0.58f);
            drawMesh(visorMesh, partMat,
                    0.025f, 0.028f, 0.038f,
                    accR * 0.7f, accG * 0.7f, accB * 0.7f,
                    0f, 0f, 0f,
                    140f, 0.82f, 0.32f, 3.2f, 1f);

            // 2d. Sleek Articulated 3D Lower Chin / Jaw Plate (tucked sleekly when closed, drops open when talking!)
            float jawDropDeg = mouthOpen * 24f;
            float jawDropY   = mouthOpen * 0.085f;
            Matrix.setIdentityM(jawMat, 0);
            Matrix.multiplyMM(jawMat, 0, headMat, 0, jawMat, 0);
            Matrix.translateM(jawMat, 0, 0f, -0.56f, 0.14f);
            Matrix.rotateM(jawMat, 0, jawDropDeg, 1f, 0f, 0f);
            Matrix.translateM(jawMat, 0, 0f, -0.10f - jawDropY, 0.24f);
            drawMesh(jawMesh, jawMat,
                    0.135f, 0.14f, 0.165f,
                    accR, accG, accB,
                    0f, 0f, 0f,
                    40f, 0.50f, 0.82f, 2.3f, 1f);

            // Brushed gold acoustic chin trim accent bar on the articulated jaw
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, jawMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, 0f, -0.01f, 0.33f);
            drawMesh(jawTrimMesh, partMat,
                    0.74f, 0.54f, 0.22f,
                    1.0f, 0.88f, 0.55f,
                    accR * (0.18f + mouthOpen * 0.55f),
                    accG * (0.14f + mouthOpen * 0.42f),
                    accB * (0.06f + mouthOpen * 0.25f),
                    72f, 0.90f, 0.50f, 2.2f, 1f);

            // 2e. Left & Right Machined Acoustic Ear-Pods + Glowing Turbine Rings
            float earPulse = 0.28f + listenEnergy * 0.95f + speechEnergy * 0.70f + thinkBlend * 0.35f;
            for (int side = -1; side <= 1; side += 2) {
                Matrix.setIdentityM(partMat, 0);
                Matrix.multiplyMM(partMat, 0, headMat, 0, partMat, 0);
                Matrix.translateM(partMat, 0, side * 0.94f, -0.02f, -0.02f);
                drawMesh(earPodMesh, partMat,
                        0.13f, 0.135f, 0.16f,
                        accR, accG, accB,
                        0f, 0f, 0f,
                        44f, 0.55f, 0.65f, 2.4f, 1f);

                // Outer glowing turbine ring on ear-pod
                Matrix.translateM(partMat, 0, side * 0.12f, 0f, 0f);
                Matrix.rotateM(partMat, 0, 90f, 0f, 1f, 0f);
                drawMesh(earRingMesh, partMat,
                        0.72f, 0.52f, 0.20f,
                        accR, accG, accB,
                        accR * earPulse, accG * earPulse, accB * earPulse,
                        64f, 0.85f, 0.60f, 2.0f, 1f);

                // Sleek articulated crown ear-fin / antenna accent (perks on listen & bounces on nod!)
                float finSplay = 24f - listenBlend * 10f - happyPulse * 8f;
                float finPitch = -8f + listenBlend * 14f + (side == 1 ? thinkBlend * 10f : -thinkBlend * 5f)
                        - (headPitch - finLag) * 0.5f;
                Matrix.setIdentityM(partMat, 0);
                Matrix.multiplyMM(partMat, 0, headMat, 0, partMat, 0);
                Matrix.translateM(partMat, 0, side * 0.72f, 0.62f, -0.06f);
                Matrix.rotateM(partMat, 0, -side * finSplay, 0f, 0f, 1f);
                Matrix.rotateM(partMat, 0, finPitch, 1f, 0f, 0f);
                Matrix.translateM(partMat, 0, 0f, 0.16f, 0f);
                drawMesh(finMesh, partMat,
                        0.17f, 0.175f, 0.205f,
                        accR, accG, accB,
                        0f, 0f, 0f,
                        44f, 0.55f, 0.90f, 2.2f, 1f);

                // Warm gold micro-tip orb on each crown fin
                Matrix.translateM(partMat, 0, 0f, 0.175f, 0.008f);
                Matrix.scaleM(partMat, 0, 0.044f, 0.044f, 0.044f);
                drawMesh(sphereMesh, partMat,
                        0.80f, 0.60f, 0.24f,
                        accR, accG, accB,
                        accR * (0.45f + earPulse * 0.55f),
                        accG * (0.40f + earPulse * 0.45f),
                        accB * (0.20f + earPulse * 0.35f),
                        48f, 0.8f, 0.5f, 2.0f, 1f);
            }

            // =================================================================
            // 3. EXPRESSIVE 3D OLED EYES + EYELID SHUTTERS + FLOATING BROWS
            // =================================================================
            float eyeGlowR = lerp(1.00f, accR, 0.22f);
            float eyeGlowG = lerp(0.95f, accG, 0.22f);
            float eyeGlowB = lerp(0.84f, accB, 0.28f);
            float eyeScale = 1.0f + listenBlend * 0.10f + happyPulse * 0.06f - offlineBlend * 0.12f;
            float eyeDim   = 1.0f - offlineBlend * 0.58f;

            // Smooth bell-shaped blink curve (0..1)
            float blinkClose = (float) Math.sin(blinkAmt * Math.PI);

            for (int side = -1; side <= 1; side += 2) {
                float ex = side * 0.275f + gazeX * 0.095f;
                float ey = 0.125f + gazeY * 0.065f;
                // Follow curved visor surface Z smoothly
                float ez = 0.775f - (ex * ex) * 0.22f - (ey * ey) * 0.18f;

                // 3a. Luminous sculpted 3D OLED eye lens
                Matrix.setIdentityM(partMat, 0);
                Matrix.multiplyMM(partMat, 0, headMat, 0, partMat, 0);
                Matrix.translateM(partMat, 0, ex, ey, ez);
                Matrix.rotateM(partMat, 0, side * -12f, 0f, 1f, 0f);
                // Squash vertically cleanly during blink
                float sy = eyeScale * Math.max(0.08f, 1.0f - blinkClose * 0.90f);
                float sx = eyeScale * (1.0f + blinkClose * 0.12f);
                Matrix.scaleM(partMat, 0, sx, sy, 1f);
                drawMesh(eyeMesh, partMat,
                        0.25f, 0.20f, 0.14f,
                        accR, accG, accB,
                        eyeGlowR * eyeDim, eyeGlowG * eyeDim, eyeGlowB * eyeDim,
                        48f, 0.45f, 0.55f, 2.0f, 1f);

                // Glossy bright catchlight sparkle dot inside each eye (gives instant Pixar soul!)
                if (blinkClose < 0.55f && offlineBlend < 0.7f) {
                    Matrix.setIdentityM(partMat, 0);
                    Matrix.multiplyMM(partMat, 0, headMat, 0, partMat, 0);
                    Matrix.translateM(partMat, 0, ex + 0.048f, ey + 0.065f, ez + 0.072f);
                    Matrix.scaleM(partMat, 0, 0.036f, 0.036f, 0.022f);
                    drawMesh(sphereMesh, partMat,
                            1f, 1f, 1f,
                            1f, 1f, 1f,
                            1.0f, 0.99f, 0.96f,
                            16f, 0.2f, 0f, 2f, 0.92f);
                }

                // 3b. Upper 3D curved eyelid shutter (drowsy offline + thoughtful brow furrow)
                float upperDrop = offlineBlend * 0.115f + (side == -1 ? thinkBlend * 0.045f : 0f);
                if (upperDrop > 0.008f) {
                    Matrix.setIdentityM(partMat, 0);
                    Matrix.multiplyMM(partMat, 0, headMat, 0, partMat, 0);
                    Matrix.translateM(partMat, 0, ex, ey + 0.21f - upperDrop, ez + 0.014f);
                    Matrix.rotateM(partMat, 0, side * -12f, 0f, 1f, 0f);
                    if (side == -1 && thinkBlend > 0.1f) {
                        Matrix.rotateM(partMat, 0, -10f * thinkBlend, 0f, 0f, 1f);
                    }
                    drawMesh(lidMesh, partMat,
                            0.012f, 0.014f, 0.018f,
                            0f, 0f, 0f,
                            0f, 0f, 0f,
                            32f, 0f, 0f, 2f, 1f);
                }

                // 3c. Lower 3D curved happy-squint eyelid shutter (creates warm ^ ^ smiling eyes!)
                if (happySquint > 0.03f) {
                    Matrix.setIdentityM(partMat, 0);
                    Matrix.multiplyMM(partMat, 0, headMat, 0, partMat, 0);
                    Matrix.translateM(partMat, 0, ex, ey - 0.23f + happySquint * 0.135f, ez + 0.015f);
                    Matrix.rotateM(partMat, 0, side * -12f, 0f, 1f, 0f);
                    Matrix.scaleM(partMat, 0, 1.05f, 0.95f, 1f);
                    drawMesh(lidMesh, partMat,
                            0.012f, 0.014f, 0.018f,
                            0f, 0f, 0f,
                            0f, 0f, 0f,
                            32f, 0f, 0f, 2f, 1f);
                }

                // 3d. Expressive floating sculpted metallic eyebrow above each eye
                // Friendly relaxed arch in idle, expressive lift while speaking, asymmetric furrow when thinking!
                float bLift = browLift * 0.068f + (side == 1 ? browAsym * 0.055f : -browAsym * 0.030f);
                float bAngle = side * (5f + browLift * 5f - happyPulse * 4f)
                        + (side == 1 ? browAsym * 15f : browAsym * 11f);
                Matrix.setIdentityM(partMat, 0);
                Matrix.multiplyMM(partMat, 0, headMat, 0, partMat, 0);
                Matrix.translateM(partMat, 0, ex, ey + 0.245f + bLift, ez + 0.035f);
                Matrix.rotateM(partMat, 0, side * -11f, 0f, 1f, 0f);
                Matrix.rotateM(partMat, 0, bAngle, 0f, 0f, 1f);
                drawMesh(browMesh, partMat,
                        0.76f, 0.56f, 0.22f,
                        accR, accG, accB,
                        accR * 0.38f * eyeDim, accG * 0.30f * eyeDim, accB * 0.14f * eyeDim,
                        64f, 0.85f, 0.45f, 2.0f, 1f);
            }

            // =================================================================
            // 4. REAL-TIME MULTI-VISEME 3D TALKING MOUTH
            // =================================================================
            // Idle = sleek warm smile arc; Speaking = dynamic 3D open/round/wide lips + glowing vocal core!
            float mShiftX = thinkBlend * 0.055f;
            float mBaseY  = -0.215f - mouthOpen * 0.025f;
            float mBaseZ  = 0.778f;

            float widthScale = lerp(0.54f, 1.24f, mouthWide);
            if (speakBlend < 0.15f) {
                widthScale = lerp(0.92f, 1.12f, happyPulse) * (1f - thinkBlend * 0.28f);
            }
            float lipSep = mouthOpen * 0.125f + listenBlend * listenEnergy * 0.032f;
            float lipGlow = (0.76f + mouthOpen * 0.45f + listenEnergy * 0.35f) * eyeDim;

            // Upper 3D luminous sculpted lip (merges cleanly into smile arc when closed, lifts when talking!)
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, headMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, mShiftX, mBaseY + lipSep * 0.65f, mBaseZ);
            Matrix.scaleM(partMat, 0, widthScale, 1.0f + mouthOpen * 0.30f, 1f);
            drawMesh(upperLipMesh, partMat,
                    0.35f, 0.25f, 0.12f,
                    accR, accG, accB,
                    eyeGlowR * lipGlow, eyeGlowG * lipGlow, eyeGlowB * lipGlow,
                    48f, 0.5f, 0.4f, 2f, 1f);

            // Lower 3D luminous sculpted lip (drops smoothly with speech, forms warm smile when idle!)
            Matrix.setIdentityM(partMat, 0);
            Matrix.multiplyMM(partMat, 0, headMat, 0, partMat, 0);
            Matrix.translateM(partMat, 0, mShiftX, mBaseY - lipSep * 0.82f, mBaseZ);
            Matrix.scaleM(partMat, 0, widthScale * (0.95f + mouthOpen * 0.08f), 1.0f + mouthOpen * 0.55f, 1f);
            drawMesh(lowerLipMesh, partMat,
                    0.35f, 0.25f, 0.12f,
                    accR, accG, accB,
                    eyeGlowR * lipGlow, eyeGlowG * lipGlow, eyeGlowB * lipGlow,
                    48f, 0.5f, 0.4f, 2f, 1f);

            // Luminous inner 3D vocal cavity glow when talking (gives unmistakable real-time speech depth!)
            if (lipSep > 0.016f) {
                float coreAlpha = Math.min(0.96f, lipSep * 8.5f);
                Matrix.setIdentityM(partMat, 0);
                Matrix.multiplyMM(partMat, 0, headMat, 0, partMat, 0);
                Matrix.translateM(partMat, 0, mShiftX, mBaseY - lipSep * 0.18f - 0.02f, mBaseZ - 0.014f);
                Matrix.scaleM(partMat, 0, widthScale * 0.80f, Math.max(0.20f, lipSep * 9.8f), 0.75f);
                drawMesh(mouthCoreMesh, partMat,
                        0.45f, 0.28f, 0.10f,
                        accR, accG, accB,
                        accR * (0.68f + speechEnergy * 0.58f),
                        accG * (0.48f + speechEnergy * 0.45f),
                        accB * (0.20f + speechEnergy * 0.35f),
                        24f, 0.2f, 0.5f, 2f, coreAlpha);
            }

            // =================================================================
            // 5. ORBITING 3D GOLDEN THINKING HALO & SPARKS (THINKING STATE!)
            // =================================================================
            if (thinkBlend > 0.02f) {
                // Delicate tilted golden orbital ring hovering above Edison's crown
                Matrix.setIdentityM(partMat, 0);
                Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
                Matrix.translateM(partMat, 0, 0f, 0.84f, 0f);
                Matrix.rotateM(partMat, 0, 74f, 1f, 0f, 0f);
                Matrix.rotateM(partMat, 0, -14f, 0f, 1f, 0f);
                Matrix.rotateM(partMat, 0, time * 55f, 0f, 0f, 1f);
                float hs = 0.52f * thinkBlend;
                Matrix.scaleM(partMat, 0, hs, hs, hs);
                drawMesh(haloMesh, partMat,
                        0.80f, 0.60f, 0.22f,
                        1.0f, 0.85f, 0.45f,
                        0.95f * thinkBlend, 0.72f * thinkBlend, 0.26f * thinkBlend,
                        48f, 0.7f, 0.5f, 2f, 0.65f * thinkBlend);

                // 3 luminous 3D golden thought spheres orbiting gracefully in 3D depth around head
                for (int i = 0; i < 3; i++) {
                    float angle = time * (2.5f + i * 0.35f) + i * 2.094f;
                    float rad = 0.62f + 0.08f * (float) Math.sin(time * 2.2f + i);
                    float sx = (float) Math.cos(angle) * rad;
                    float sz = (float) Math.sin(angle) * rad * 0.75f;
                    float sy = 0.86f + (float) Math.sin(angle * 2f) * 0.07f;
                    float spR = (0.052f + 0.014f * (float) Math.sin(time * 4f + i)) * thinkBlend;

                    Matrix.setIdentityM(partMat, 0);
                    Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
                    Matrix.translateM(partMat, 0, sx, sy, sz);
                    Matrix.scaleM(partMat, 0, spR, spR, spR);
                    drawMesh(sphereMesh, partMat,
                            0.95f, 0.75f, 0.30f,
                            1.0f, 0.92f, 0.65f,
                            1.0f * thinkBlend, 0.82f * thinkBlend, 0.38f * thinkBlend,
                            32f, 0.6f, 0.6f, 2f, 0.95f * thinkBlend);
                }
            }
            // 6. USB-C PLUG-IN CELEBRATION ENERGY SURGE HALO
            if (chargeSurprise > 0.02f) {
                float expand = 0.65f + (1f - chargeSurprise) * 0.75f;
                Matrix.setIdentityM(partMat, 0);
                Matrix.multiplyMM(partMat, 0, rootMat, 0, partMat, 0);
                Matrix.translateM(partMat, 0, 0f, 0.18f, 0.10f);
                Matrix.rotateM(partMat, 0, time * 110f, 0f, 0f, 1f);
                Matrix.scaleM(partMat, 0, expand, expand, 1f);
                drawMesh(haloMesh, partMat,
                        0.45f, 0.95f, 0.65f,
                        0.60f, 1.00f, 0.78f,
                        0.45f * chargeSurprise, 1.00f * chargeSurprise, 0.68f * chargeSurprise,
                        48f, 0.7f, 0.6f, 2f, 0.85f * chargeSurprise);
            }
        }
    }
}
