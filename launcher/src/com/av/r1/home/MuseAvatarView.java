package com.av.r1.home;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Personal synced Muse Avatar view (My Muse still WebP or Pixel-Art sprite mode)
 * with breathing, speech-level pulse, petting bounce, flip-over tumble physics,
 * USB-C charging celebration, and automatic corner backdrop color detection.
 */
public final class MuseAvatarView extends View {
    public interface BackdropListener {
        void onBackdropDetected(int argbColor);
    }

    private static volatile Bitmap cachedSourceBmp;
    private static volatile Bitmap cachedPixelBmp;
    private static volatile int cachedBackdrop = 0xFF0B0B0D;

    private final Paint imgPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint pixelPaint = new Paint(0);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clipCircle = new Path();
    private final RectF dst = new RectF();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private Bitmap sourceBmp = cachedSourceBmp;
    private Bitmap pixelBmp = cachedPixelBmp;
    private boolean pixelMode = false;
    private int detectedBackdrop = cachedBackdrop;
    private BackdropListener backdropListener;
    private boolean loading = false;

    private String state = "idle";
    private float audioLevel = 0f;
    private float tiltX = 0f, tiltY = 0f;
    private float bounceVel = 0f;
    private float tumbleAngle = 0f;
    private float chargeCelebration = 0f;
    private long startMs = System.currentTimeMillis();
    private boolean animRunning = false;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!animRunning) return;
            if (bounceVel > 0.005f) bounceVel *= 0.88f;
            else bounceVel = 0f;
            if (Math.abs(tumbleAngle) > 1.5f) tumbleAngle *= 0.89f;
            else tumbleAngle = 0f;
            if (chargeCelebration > 0.01f) chargeCelebration *= 0.94f;
            else chargeCelebration = 0f;
            invalidate();
            ui.postDelayed(this, 33L);
        }
    };

    public MuseAvatarView(Context ctx) {
        super(ctx);
        pixelPaint.setFilterBitmap(false);
        pixelPaint.setDither(false);
    }

    public void setBackdropListener(BackdropListener l) {
        this.backdropListener = l;
    }

    public void setPixelMode(boolean pixel) {
        this.pixelMode = pixel;
        invalidate();
    }

    public void setState(String s) {
        this.state = s != null ? s : "idle";
        invalidate();
    }

    public void setAudioLevel(float level) {
        this.audioLevel = Math.max(0f, Math.min(1f, level));
    }

    public void setTilt(float gx, float gy) {
        this.tiltX = Math.max(-1f, Math.min(1f, -gx / 7f));
        this.tiltY = Math.max(-1f, Math.min(1f, (gy - 4.5f) / 7f));
    }

    public void triggerPetBounce() {
        this.bounceVel = 1.0f;
        invalidate();
    }

    public void triggerFlipTumble() {
        this.tumbleAngle = 360f;
        this.bounceVel = 0.85f;
        invalidate();
    }

    public void triggerChargeSurprise() {
        this.chargeCelebration = 1.0f;
        this.bounceVel = 1.0f;
        invalidate();
    }

    public boolean hasAvatar() {
        return sourceBmp != null && !sourceBmp.isRecycled();
    }

    public void loadFromGateway(String url, String token) {
        loading = true;
        invalidate();
        Thread t = new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(12000);
                if (token != null && !token.isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + token);
                }
                if (conn.getResponseCode() == 200) {
                    try (InputStream is = conn.getInputStream()) {
                        Bitmap rawBmp = BitmapFactory.decodeStream(is);
                        if (rawBmp != null) {
                            int bg = sampleCornerBackdrop(rawBmp);
                            Bitmap bmp = matteBorderBackdrop(rawBmp, bg);
                            if (bmp != rawBmp) rawBmp.recycle();
                            Bitmap px = Bitmap.createScaledBitmap(bmp, 64, 64, false);
                            cachedSourceBmp = bmp;
                            cachedPixelBmp = px;
                            cachedBackdrop = bg;
                            ui.post(() -> {
                                loading = false;
                                sourceBmp = bmp;
                                pixelBmp = px;
                                detectedBackdrop = bg;
                                if (backdropListener != null) backdropListener.onBackdropDetected(bg);
                                invalidate();
                            });
                            return;
                        }
                    }
                }
                ui.post(() -> { loading = false; invalidate(); });
            } catch (Exception ignored) {
                ui.post(() -> { loading = false; invalidate(); });
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "r1-muse-avatar");
        t.setDaemon(true);
        t.start();
    }

    private static int sampleCornerBackdrop(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        if (w < 8 || h < 8) return 0xFF0B0B0D;
        int[] xs = {2, w - 3, 2, w - 3};
        int[] ys = {2, 2, h - 3, h - 3};
        int r = 0, g = 0, bl = 0;
        for (int i = 0; i < 4; i++) {
            int c = b.getPixel(xs[i], ys[i]);
            r += Color.red(c);
            g += Color.green(c);
            bl += Color.blue(c);
        }
        return Color.rgb(r / 4, g / 4, bl / 4);
    }

    /**
     * Border flood-fill chroma matte (modeled on Meta's avatar_pixel/matte.py):
     * dissolves uniform studio backdrop pixels connected to the image edges into pure transparency
     * with feathered anti-aliasing while preserving bright highlights inside the character.
     */
    private static Bitmap matteBorderBackdrop(Bitmap src, int bgRgb) {
        int w = src.getWidth(), h = src.getHeight();
        if (w < 16 || h < 16) return src;
        int[] px = new int[w * h];
        src.getPixels(px, 0, w, 0, 0, w, h);

        int bgR = Color.red(bgRgb), bgG = Color.green(bgRgb), bgB = Color.blue(bgRgb);
        // Only matte if corners actually share a uniform studio backdrop
        int[] corners = {px[0], px[w - 1], px[(h - 1) * w], px[h * w - 1]};
        for (int c : corners) {
            int dr = Color.red(c) - bgR, dg = Color.green(c) - bgG, db = Color.blue(c) - bgB;
            if (dr * dr + dg * dg + db * db > 45 * 45) {
                return src;
            }
        }

        boolean[] visited = new boolean[w * h];
        int[] queue = new int[w * h];
        int head = 0, tail = 0;

        // Seed all 4 borders
        for (int x = 0; x < w; x++) {
            int top = x;
            int bot = (h - 1) * w + x;
            visited[top] = true; queue[tail++] = top;
            if (!visited[bot]) { visited[bot] = true; queue[tail++] = bot; }
        }
        for (int y = 1; y < h - 1; y++) {
            int l = y * w;
            int r = y * w + (w - 1);
            visited[l] = true; queue[tail++] = l;
            if (!visited[r]) { visited[r] = true; queue[tail++] = r; }
        }

        final int hardSq = 28 * 28;
        final int softSq = 54 * 54;

        while (head < tail) {
            int idx = queue[head++];
            int c = px[idx];
            int dr = Color.red(c) - bgR;
            int dg = Color.green(c) - bgG;
            int db = Color.blue(c) - bgB;
            int d2 = dr * dr + dg * dg + db * db;

            if (d2 <= hardSq) {
                px[idx] = 0x00000000;
            } else if (d2 < softSq) {
                float t = (float) (Math.sqrt(d2) - 28.0) / (54.0f - 28.0f);
                int a = Math.max(0, Math.min(255, Math.round(Color.alpha(c) * t)));
                px[idx] = (a << 24) | (c & 0x00FFFFFF);
                continue; // feather edge, don't flood past boundary
            } else {
                continue;
            }

            int x = idx % w;
            int y = idx / w;
            if (x > 0 && !visited[idx - 1]) { visited[idx - 1] = true; queue[tail++] = idx - 1; }
            if (x + 1 < w && !visited[idx + 1]) { visited[idx + 1] = true; queue[tail++] = idx + 1; }
            if (y > 0 && !visited[idx - w]) { visited[idx - w] = true; queue[tail++] = idx - w; }
            if (y + 1 < h && !visited[idx + w]) { visited[idx + w] = true; queue[tail++] = idx + w; }
        }

        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(px, 0, w, 0, 0, w, h);
        return out;
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        animRunning = true;
        ui.post(tick);
    }

    @Override protected void onDetachedFromWindow() {
        animRunning = false;
        ui.removeCallbacks(tick);
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;

        float t = (System.currentTimeMillis() - startMs) / 1000f;
        float cx = w * 0.5f + tiltX * w * 0.03f;
        float cy = h * 0.5f + tiltY * h * 0.03f;

        // Subtle state / charging halo behind avatar
        int haloColor = 0x33E8A838;
        if ("listening".equals(state)) haloColor = 0x55FF5E57;
        else if ("thinking".equals(state) || "working".equals(state)) haloColor = 0x4466B8FF;
        else if ("speaking".equals(state)) haloColor = 0x445CE1A6;
        if (chargeCelebration > 0.05f) haloColor = 0x885CE1A6;

        float baseR = Math.min(w, h) * 0.43f;
        float breath = 1.0f + 0.025f * (float) Math.sin(t * 2.1f);
        float speakScale = "speaking".equals(state) ? (audioLevel * 0.08f) : 0f;
        float bounceScale = bounceVel * 0.12f * (float) Math.sin(t * 18f);
        float scale = breath + speakScale + bounceScale;

        glowPaint.setColor(haloColor);
        glowPaint.setStyle(Paint.Style.STROKE);
        glowPaint.setStrokeWidth(Math.max(3f, w * 0.014f * (1f + audioLevel + chargeCelebration)));
        canvas.drawCircle(cx, cy, baseR * scale, glowPaint);

        Bitmap drawBmp = pixelMode ? pixelBmp : sourceBmp;
        if (drawBmp != null && !drawBmp.isRecycled()) {
            canvas.save();
            canvas.translate(cx, cy);
            canvas.rotate(tumbleAngle + tiltX * 6f);
            float drawHalf = baseR * 0.94f * scale;
            clipCircle.reset();
            clipCircle.addCircle(0f, 0f, drawHalf, Path.Direction.CW);
            canvas.clipPath(clipCircle);
            dst.set(-drawHalf, -drawHalf, drawHalf, drawHalf);
            canvas.drawBitmap(drawBmp, null, dst, pixelMode ? pixelPaint : imgPaint);
            canvas.restore();
        } else {
            labelPaint.setColor(0xFF9C968B);
            labelPaint.setTextSize(Math.max(18f, w * 0.036f));
            labelPaint.setTypeface(Typeface.MONOSPACE);
            labelPaint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(loading ? "SYNCING AVATAR…" : "TAP SYNC FACE IN SYS", cx, cy + 6f, labelPaint);
        }
    }
}
