package com.av.r1.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

/**
 * Muse Charm-style "Your screen, your style" visual Theme Picker overlay.
 *
 * Features:
 * - Centered live speech-bubble preview rendered in the active theme's soft tint & rich accent
 * - U-shaped curved ring of 10 vibrant color swatches hugging the R1 bezel
 * - Supports both direct touch tapping and Rabbit R1 hardware scroll-wheel cycling
 */
public final class ThemePickerOverlay extends View {
    public static final class Palette {
        public final String id;
        public final String name;
        public final int accent;
        public final int softBubble;
        public final int deepTint;

        Palette(String id, String name, int accent, int softBubble, int deepTint) {
            this.id = id;
            this.name = name;
            this.accent = accent;
            this.softBubble = softBubble;
            this.deepTint = deepTint;
        }
    }

    public static final Palette[] PALETTES = {
            new Palette("jarvis_cyan", "JARVIS ARC", 0xFF38BDF8, 0xFFCFEFFC, 0xFF0B2233),
            new Palette("amber",       "AMBER",      0xFFE8A838, 0xFFFCE9C5, 0xFF2B1F0B),
            new Palette("crimson",     "ROSE",       0xFFEE4B6A, 0xFFFCD5DD, 0xFF2D0E17),
            new Palette("tangerine",   "ORANGE",     0xFFF58229, 0xFFFDE2C8, 0xFF2E1708),
            new Palette("solar",       "SOLAR",      0xFFF7C52B, 0xFFFEF2C4, 0xFF2C2307),
            new Palette("lime",        "LIME",       0xFF8FD129, 0xFFE6F7C6, 0xFF1A2608),
            new Palette("emerald",     "EMERALD",    0xFF24C46B, 0xFFCFF5DF, 0xFF0A2616),
            new Palette("teal",        "TEAL",       0xFF18B8A8, 0xFFCBF3EE, 0xFF072421),
            new Palette("sky",         "SKY",        0xFF2A9DF4, 0xFFCFE8FD, 0xFF0A1F33),
            new Palette("indigo",      "INDIGO",     0xFF5B6EF5, 0xFFDBDFFE, 0xFF121633),
            new Palette("violet",      "VIOLET",     0xFFA259FF, 0xFFE8D6FF, 0xFF1F1033)
    };

    public static Palette findById(String id) {
        if (id != null) {
            for (Palette p : PALETTES) {
                if (p.id.equalsIgnoreCase(id)) return p;
            }
        }
        return PALETTES[0];
    }

    public interface Callback {
        void onThemePreview(Palette palette);
        void onThemeConfirmed(Palette palette);
        void onClose();
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float[] dotX = new float[PALETTES.length];
    private final float[] dotY = new float[PALETTES.length];
    private float dotR = 22f;
    private final RectF doneBtnRect = new RectF();

    private int selectedIdx = 0;
    private Callback callback;

    public ThemePickerOverlay(Context ctx) {
        super(ctx);
        setClickable(true);
        setFocusable(true);
    }

    public void show(String currentThemeId, Callback cb) {
        this.callback = cb;
        this.selectedIdx = 0;
        for (int i = 0; i < PALETTES.length; i++) {
            if (PALETTES[i].id.equalsIgnoreCase(currentThemeId)) {
                selectedIdx = i;
                break;
            }
        }
        setVisibility(View.VISIBLE);
        invalidate();
    }

    public void stepSelection(int delta) {
        if (getVisibility() != View.VISIBLE) return;
        selectedIdx = (selectedIdx + delta % PALETTES.length + PALETTES.length) % PALETTES.length;
        invalidate();
        if (callback != null) callback.onThemePreview(PALETTES[selectedIdx]);
    }

    public void confirmCurrent() {
        if (getVisibility() != View.VISIBLE) return;
        setVisibility(View.GONE);
        if (callback != null) callback.onThemeConfirmed(PALETTES[selectedIdx]);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        computeLayout(w, h);
    }

    private void computeLayout(int w, int h) {
        // Arrange the 10 swatches along a sleek U-arc hugging left, bottom, and right edges (Image 3 right!)
        float cx = w * 0.5f;
        float cy = h * 0.51f;
        float rx = w * 0.405f;
        float ry = h * 0.365f;
        dotR = Math.min(w, h) * 0.056f;

        // Sweep from upper-left (196°) counter-clockwise through bottom (90°) to upper-right (-16°)
        double startDeg = 198.0;
        double endDeg = -18.0;
        int n = PALETTES.length;
        for (int i = 0; i < n; i++) {
            double frac = (double) i / (n - 1);
            double deg = startDeg + (endDeg - startDeg) * frac;
            double rad = Math.toRadians(deg);
            dotX[i] = cx + (float) (Math.cos(rad) * rx);
            dotY[i] = cy + (float) (Math.sin(rad) * ry);
        }

        // Top-right green/accent checkmark circle button
        float btnR = Math.min(w, h) * 0.062f;
        float bx = w - btnR - w * 0.08f;
        float by = h * 0.115f;
        doneBtnRect.set(bx - btnR, by - btnR, bx + btnR, by + btnR);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        if (dotX[0] == 0f && dotY[0] == 0f) computeLayout(w, h);

        Palette cur = PALETTES[selectedIdx];

        // Pure solid obsidian backdrop matching Muse Charm aesthetic
        canvas.drawColor(0xFF060608);

        // Header "THEME" centered at top
        textPaint.setTypeface(Typeface.MONOSPACE);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setColor(0xFFF3EFE6);
        textPaint.setTextSize(w * 0.050f);
        textPaint.setLetterSpacing(0.22f);
        canvas.drawText("THEME", w * 0.5f, h * 0.132f, textPaint);

        // Active theme name subtle subtitle
        textPaint.setColor(cur.accent);
        textPaint.setTextSize(w * 0.030f);
        textPaint.setLetterSpacing(0.18f);
        canvas.drawText(cur.name, w * 0.5f, h * 0.182f, textPaint);

        // Top-right crisp checkmark confirm button (green/active circle with crisp white ✓)
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xFF24C46B);
        canvas.drawCircle(doneBtnRect.centerX(), doneBtnRect.centerY(), doneBtnRect.width() * 0.5f, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(3f, w * 0.010f));
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setColor(Color.WHITE);
        float dcx = doneBtnRect.centerX(), dcy = doneBtnRect.centerY(), dr = doneBtnRect.width() * 0.24f;
        canvas.drawLine(dcx - dr * 0.9f, dcy + dr * 0.05f, dcx - dr * 0.15f, dcy + dr * 0.8f, paint);
        canvas.drawLine(dcx - dr * 0.15f, dcy + dr * 0.8f, dcx + dr * 1.0f, dcy - dr * 0.65f, paint);

        // Center live two-bubble preview (soft light tint bubble on top + vibrant accent bubble below!)
        float bw = w * 0.50f;
        float bh = h * 0.135f;
        float bRadius = bh * 0.38f;
        float bx = (w - bw) * 0.5f;
        float b1y = h * 0.295f;
        float b2y = b1y + bh + h * 0.035f;

        // Top incoming bubble (soft tint)
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(cur.softBubble);
        rect.set(bx, b1y, bx + bw, b1y + bh);
        canvas.drawRoundRect(rect, bRadius, bRadius, paint);
        // Subtle skeleton text bars inside top bubble
        paint.setColor(0x38000000);
        rect.set(bx + bw * 0.12f, b1y + bh * 0.30f, bx + bw * 0.78f, b1y + bh * 0.44f);
        canvas.drawRoundRect(rect, 6f, 6f, paint);
        rect.set(bx + bw * 0.12f, b1y + bh * 0.56f, bx + bw * 0.54f, b1y + bh * 0.70f);
        canvas.drawRoundRect(rect, 6f, 6f, paint);

        // Bottom outgoing bubble (vibrant primary theme color!)
        paint.setColor(cur.accent);
        rect.set(bx, b2y, bx + bw, b2y + bh);
        canvas.drawRoundRect(rect, bRadius, bRadius, paint);
        paint.setColor(0x45000000);
        rect.set(bx + bw * 0.12f, b2y + bh * 0.30f, bx + bw * 0.82f, b2y + bh * 0.44f);
        canvas.drawRoundRect(rect, 6f, 6f, paint);
        rect.set(bx + bw * 0.12f, b2y + bh * 0.56f, bx + bw * 0.62f, b2y + bh * 0.70f);
        canvas.drawRoundRect(rect, 6f, 6f, paint);

        // Little cute circular Muse face badge beside the bottom bubble (echoing Image 3!)
        float badgeR = w * 0.044f;
        float badgeX = bx + bw + badgeR * 0.55f;
        float badgeY = b2y + bh + badgeR * 0.10f;
        paint.setColor(0xFF18171C);
        canvas.drawCircle(badgeX, badgeY, badgeR, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(2f, w * 0.006f));
        paint.setColor(cur.accent);
        canvas.drawCircle(badgeX, badgeY, badgeR, paint);
        // Tiny cream face dot + two eyes inside badge
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xFFF3E2CA);
        canvas.drawCircle(badgeX, badgeY, badgeR * 0.68f, paint);
        paint.setColor(0xFF151210);
        canvas.drawCircle(badgeX - badgeR * 0.24f, badgeY - badgeR * 0.04f, badgeR * 0.11f, paint);
        canvas.drawCircle(badgeX + badgeR * 0.24f, badgeY - badgeR * 0.04f, badgeR * 0.11f, paint);

        // Curved U-ring of 10 vibrant color swatches!
        for (int i = 0; i < PALETTES.length; i++) {
            boolean active = (i == selectedIdx);
            float r = active ? dotR * 1.12f : dotR * 0.94f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(PALETTES[i].accent);
            canvas.drawCircle(dotX[i], dotY[i], r, paint);
            if (active) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(4f, w * 0.011f));
                paint.setColor(Color.WHITE);
                canvas.drawCircle(dotX[i], dotY[i], r + paint.getStrokeWidth() * 0.6f, paint);
            }
        }

        // Bottom hint
        textPaint.setColor(0xFF6F6A62);
        textPaint.setTextSize(w * 0.025f);
        textPaint.setLetterSpacing(0.14f);
        canvas.drawText("TAP OR SCROLL · ✓ TO APPLY", w * 0.5f, h * 0.955f, textPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
            float x = ev.getX(), y = ev.getY();
            // Check confirm button
            float dDone = (float) Math.hypot(x - doneBtnRect.centerX(), y - doneBtnRect.centerY());
            if (dDone <= doneBtnRect.width() * 0.9f) {
                confirmCurrent();
                return true;
            }
            // Check color dots
            int hit = -1;
            float best = dotR * 1.85f;
            for (int i = 0; i < PALETTES.length; i++) {
                float d = (float) Math.hypot(x - dotX[i], y - dotY[i]);
                if (d < best) {
                    best = d;
                    hit = i;
                }
            }
            if (hit >= 0) {
                selectedIdx = hit;
                invalidate();
                if (callback != null) callback.onThemePreview(PALETTES[selectedIdx]);
                return true;
            }
            // Tap center bubbles confirms the chosen theme!
            if (y > getHeight() * 0.25f && y < getHeight() * 0.65f) {
                confirmCurrent();
                return true;
            }
        }
        return true;
    }
}
