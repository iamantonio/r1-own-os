package com.av.r1.home;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.TextureView;

/**
 * The GL pipeline shared by the 3D avatars (Edison and the Muse plush): the
 * inputs the host feeds in, the TextureView lifecycle with surface retention,
 * and a paced render thread that owns EGL. A subclass supplies only its look:
 * meshes, shaders, animation and drawing, in its {@link AvatarRenderThread}.
 */
abstract class GlAvatarView extends TextureView implements TextureView.SurfaceTextureListener {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    // Inputs written from UI / audio / sensor threads, read by the GL thread.
    protected volatile String state = "idle";
    protected volatile String emotion = "neutral";
    protected volatile long emotionSetAtMs = 0L;
    protected volatile boolean offline = false;
    protected volatile boolean charging = false;
    protected volatile boolean lowBattery = false;
    protected volatile float tiltTargetX = 0f;
    protected volatile float tiltTargetY = 0f;
    protected volatile float micEnergyTarget = 0f;
    // Live 40 Hz speech visemes from AudioEngine.
    protected volatile float speechRmsTarget = 0f;
    protected volatile float speechOpenTarget = 0f;
    protected volatile float speechWideTarget = 0.5f;
    protected volatile float speechEmphasisTarget = 0f;
    protected volatile long lastVisemeMs = 0L;
    /** -1 = the avatar's automatic outfit. */
    protected volatile int outfitOverride = -1;

    protected final AvatarFramePacer pacer = new AvatarFramePacer();

    private final String tag;
    private final float tiltRange;
    private final float energyGain;
    private volatile boolean hostPaused = false;
    private AvatarRenderThread renderThread;
    /** SurfaceTexture kept across a detach so a re-attached view resumes its GL thread. */
    private SurfaceTexture retainedSurface;
    /** A detached view that is not re-attached soon gives its GL thread back. */
    private final Runnable releaseIfOrphaned = () -> {
        if (!isAttachedToWindow()) release();
    };

    /**
     * @param tiltRange  accelerometer m/s^2 that maps to a full head tilt
     * @param energyGain mic level multiplier for the listening pulse
     */
    protected GlAvatarView(Context ctx, String tag, float tiltRange, float energyGain) {
        super(ctx);
        this.tag = tag;
        this.tiltRange = tiltRange;
        this.energyGain = energyGain;
        setOpaque(true);
        setSurfaceTextureListener(this);
    }

    protected abstract AvatarRenderThread createRenderThread(SurfaceTexture st, int w, int h, boolean startPaused);

    // ---- Inputs -------------------------------------------------------------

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

    public void setTilt(float gx, float gy) {
        float tx = Math.max(-1f, Math.min(1f, -gx / tiltRange));
        float ty = Math.max(-1f, Math.min(1f, (gy - 4.5f) / tiltRange));
        // Only a real tilt counts as activity, not accelerometer noise on a desk.
        if (Math.abs(tx - tiltTargetX) > 0.04f || Math.abs(ty - tiltTargetY) > 0.04f) pacer.kick();
        tiltTargetX = tx;
        tiltTargetY = ty;
    }

    public void pushEnergy(float rmsNorm) {
        micEnergyTarget = Math.max(micEnergyTarget * 0.65f, Math.min(1f, rmsNorm * energyGain));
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

    // ---- Lifecycle ----------------------------------------------------------

    public void onHostPause() {
        hostPaused = true;
        AvatarRenderThread rt = renderThread;
        if (rt != null) rt.setPaused(true);
    }

    public void onHostResume() {
        hostPaused = false;
        AvatarRenderThread rt = renderThread;
        if (rt != null && isAttachedToWindow()) rt.setPaused(false);
        pacer.kick();
    }

    /**
     * Ends the GL thread and frees the retained surface. Safe to call any
     * time; if the view is attached again later it starts a fresh GL thread.
     */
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
        // Hand the kept SurfaceTexture back before the first draw, so the
        // existing GL thread and its EGL context keep working (no rebuild).
        MAIN.removeCallbacks(releaseIfOrphaned);
        if (retainedSurface != null) {
            setSurfaceTexture(retainedSurface);
            retainedSurface = null;
            AvatarRenderThread rt = renderThread;
            if (rt != null && !hostPaused) rt.setPaused(false);
            pacer.kick();
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        AvatarRenderThread rt = renderThread;
        if (rt != null && w > 0 && h > 0) {
            rt.resize(w, h);
            pacer.kick();
        }
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
        stopRenderThread();
        renderThread = createRenderThread(surface, width, height, hostPaused);
        renderThread.start();
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
        AvatarRenderThread rt = renderThread;
        if (rt != null) rt.resize(width, height);
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
        AvatarRenderThread rt = renderThread;
        if (rt != null && rt.isAlive()) {
            // Detached (e.g. the hero was rebuilt): park the GL thread and keep
            // the surface so re-attaching costs nothing.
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
    public void onSurfaceTextureUpdated(SurfaceTexture surface) { }

    private void stopRenderThread() {
        AvatarRenderThread rt = renderThread;
        renderThread = null;
        if (rt != null) {
            rt.requestStop();
            try { rt.join(600); } catch (InterruptedException ignored) { }
        }
    }

    // ---- Render thread ------------------------------------------------------

    /**
     * Owns the EGL context and runs the paced frame loop. Subclasses build
     * their GL resources in {@link #initGl()} and draw in {@link #drawFrame()}.
     */
    protected abstract class AvatarRenderThread extends Thread {
        private final SurfaceTexture surfaceTexture;
        private final boolean preferMsaa;
        private final Object pauseLock = new Object();
        private volatile boolean running = true;
        private volatile boolean paused;
        private volatile int viewW, viewH;
        private volatile boolean sizeDirty = true;

        private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
        private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
        private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;

        /** @param preferMsaa ask for 4x MSAA, falling back to none if unsupported */
        protected AvatarRenderThread(String name, SurfaceTexture st, int w, int h, boolean startPaused, boolean preferMsaa) {
            super(name);
            this.surfaceTexture = st;
            this.preferMsaa = preferMsaa;
            this.viewW = Math.max(1, w);
            this.viewH = Math.max(1, h);
            this.paused = startPaused;
        }

        /** Compiles shaders, builds meshes and sets GL state, on the GL thread. */
        protected abstract void initGl();

        /** Sets the viewport and camera for a new surface size. */
        protected abstract void updateProjection(int w, int h);

        /** Advances the animation by {@code dt} seconds. */
        protected abstract void stepFrame(float dt);

        protected abstract void drawFrame();

        /** True while the avatar should render at the active frame rate. */
        protected abstract boolean isActive();

        /** Called when a deep-idle park ends for a blink burst. */
        protected abstract void onIdleBlinkWake();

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

        // adb shell setprop log.tag.R1Avatar DEBUG, then restart the app: logs GPU frame time.
        private final boolean timingLog = Log.isLoggable("R1Avatar", Log.DEBUG);
        private long timingSumNs = 0L;
        private int timingFrames = 0;

        private void logFrameTime(long frameStartNs) {
            GLES20.glFinish();
            timingSumNs += System.nanoTime() - frameStartNs;
            if (++timingFrames >= 60) {
                Log.d("R1Avatar", tag + " " + viewW + "x" + viewH + " avg frame "
                        + (timingSumNs / timingFrames / 100_000L) / 10f + " ms");
                timingSumNs = 0L;
                timingFrames = 0;
            }
        }

        @Override
        public final void run() {
            if (!initEgl()) {
                Log.e(tag, "EGL init failed");
                return;
            }
            try {
                initGl();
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
                    long intervalMs = pacer.frameIntervalMs(isActive());
                    if (intervalMs <= 0L) {
                        // Deep idle: hold the last frame, wake for a short blink burst.
                        if (pacer.park()) onIdleBlinkWake();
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
                    stepFrame(dt);
                    drawFrame();
                    if (timingLog) logFrameTime(nowNs);
                    EGL14.eglSwapBuffers(eglDisplay, eglSurface);

                    AvatarFramePacer.holdFrame(nowNs, intervalMs);
                }
            } catch (Exception e) {
                Log.e(tag, "GL render error: " + e.getMessage(), e);
            } finally {
                releaseEgl();
            }
        }

        private boolean initEgl() {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false;
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) return false;

            int[] attribsMsaa = {
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 16, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SAMPLE_BUFFERS, 1, EGL14.EGL_SAMPLES, 4, EGL14.EGL_NONE
            };
            int[] attribsPlain = {
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 16, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] num = new int[1];
            boolean ok = preferMsaa
                    && EGL14.eglChooseConfig(eglDisplay, attribsMsaa, 0, configs, 0, 1, num, 0) && num[0] > 0;
            if (!ok) {
                ok = EGL14.eglChooseConfig(eglDisplay, attribsPlain, 0, configs, 0, 1, num, 0) && num[0] > 0;
            }
            if (!ok) return false;

            int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
            if (eglContext == EGL14.EGL_NO_CONTEXT) return false;

            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], surfaceTexture, new int[]{EGL14.EGL_NONE}, 0);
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

        protected int compileShader(int type, String src) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            int[] ok = new int[1];
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) {
                Log.e(tag, "Shader compile error: " + GLES20.glGetShaderInfoLog(s));
            }
            return s;
        }
    }
}
