package com.av.r1.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * Teenage Engineering / Braun hardware volume overlay for Hold-Side + Roll-Wheel volume control.
 * Renders a crisp dark frosted card with vector speaker waves and 15 precision volume pips.
 */
public final class VolumeHudView extends View {
    private static final int BG = 0xEE0D0D10;
    private static final int BORDER = 0xFF2B2925;
    private static final int ACCENT = 0xFFE8A838;
    private static final int IVORY = 0xFFF3EFE6;
    private static final int DIM = 0xFF282623;
    private static final int MUTE_CORAL = 0xFFE05A47;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF card = new RectF();
    private final RectF pip = new RectF();
    private final Path speaker = new Path();

    private int level = 12;
    private int maxLevel = 15;

    public VolumeHudView(Context ctx) {
        super(ctx);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
    }

    public void setVolume(int level, int max) {
        this.maxLevel = Math.max(1, max);
        this.level = Math.max(0, Math.min(level, this.maxLevel));
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float cw = w * 0.84f;
        float ch = Math.min(h * 0.24f, cw * 0.42f);
        float left = (w - cw) / 2f;
        float top = (h - ch) / 2f;
        card.set(left, top, left + cw, top + ch);

        fill.setColor(BG);
        canvas.drawRoundRect(card, 24f, 24f, fill);
        stroke.setColor(BORDER);
        stroke.setStrokeWidth(2f);
        canvas.drawRoundRect(card, 24f, 24f, stroke);

        // Speaker icon at top-center of card
        float scx = w * 0.5f - 10f;
        float scy = top + ch * 0.34f;
        float sz = ch * 0.14f;
        speaker.reset();
        speaker.moveTo(scx - sz * 1.1f, scy - sz * 0.55f);
        speaker.lineTo(scx - sz * 0.4f, scy - sz * 0.55f);
        speaker.lineTo(scx + sz * 0.35f, scy - sz * 1.15f);
        speaker.lineTo(scx + sz * 0.35f, scy + sz * 1.15f);
        speaker.lineTo(scx - sz * 0.4f, scy + sz * 0.55f);
        speaker.lineTo(scx - sz * 1.1f, scy + sz * 0.55f);
        speaker.close();

        fill.setColor(level == 0 ? MUTE_CORAL : IVORY);
        canvas.drawPath(speaker, fill);

        if (level == 0) {
            stroke.setColor(MUTE_CORAL);
            stroke.setStrokeWidth(3.5f);
            float x0 = scx + sz * 0.95f;
            float x1 = x0 + sz * 1.1f;
            canvas.drawLine(x0, scy - sz * 0.55f, x1, scy + sz * 0.55f, stroke);
            canvas.drawLine(x0, scy + sz * 0.55f, x1, scy - sz * 0.55f, stroke);
        } else {
            float ratio = (float) level / maxLevel;
            int waves = ratio > 0.66f ? 3 : (ratio > 0.33f ? 2 : 1);
            stroke.setColor(ACCENT);
            stroke.setStrokeWidth(3.0f);
            for (int i = 1; i <= waves; i++) {
                float r = sz * (0.75f + i * 0.55f);
                RectF arc = new RectF(scx + sz * 0.3f - r, scy - r, scx + sz * 0.3f + r, scy + r);
                canvas.drawArc(arc, -42f, 84f, false, stroke);
            }
        }

        // Precision segmented pip bar along lower half of card
        float padX = cw * 0.08f;
        float barW = cw - padX * 2f;
        float gap = 5f;
        float pipW = (barW - gap * (maxLevel - 1)) / maxLevel;
        float pipH = ch * 0.22f;
        float py = top + ch * 0.62f;

        for (int i = 0; i < maxLevel; i++) {
            float px = left + padX + i * (pipW + gap);
            pip.set(px, py, px + pipW, py + pipH);
            fill.setColor(i < level ? (i >= maxLevel - 3 ? IVORY : ACCENT) : DIM);
            canvas.drawRoundRect(pip, 3f, 3f, fill);
        }
    }
}
