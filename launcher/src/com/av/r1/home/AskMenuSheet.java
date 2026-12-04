package com.av.r1.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.VibrationEffect;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The ASK menu that rises from the bottom edge when the idle face is swiped up: lock talk,
 * last answers, new chat, call, video and the model switch, plus whatever is pending
 * (timer, options). The idle face itself shows only the avatar.
 */
final class AskMenuSheet extends FrameLayout {
    private static final int SCRIM = 0xA608080A;
    private static final int SHEET_BG = 0xFF131216;
    private static final int TILE_BG = 0xFF1D1C21;
    private static final int CALL_GREEN = 0xFF5FC495;

    private final HomeActivity host;
    private final View scrim;
    private final LinearLayout sheet;
    private boolean showing = false;
    private float dragStartY;

    AskMenuSheet(HomeActivity host) {
        super(host);
        this.host = host;
        setVisibility(GONE);

        scrim = new View(host);
        scrim.setBackgroundColor(SCRIM);
        scrim.setOnClickListener(v -> hide(true));
        addView(scrim, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        sheet = new LinearLayout(host);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setClickable(true);
        sheet.setPadding(host.dp(11), host.dp(8), host.dp(11), host.dp(11));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(SHEET_BG);
        float r = host.dp(17);
        bg.setCornerRadii(new float[]{ r, r, r, r, 0, 0, 0, 0 });
        sheet.setBackground(bg);
        sheet.setOnTouchListener(this::onSheetTouch);
        addView(sheet, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
    }

    boolean isShowing() {
        return showing;
    }

    void show() {
        if (showing) return;
        showing = true;
        rebuild();
        setVisibility(VISIBLE);
        host.buzz(VibrationEffect.EFFECT_TICK);
        scrim.setAlpha(0f);
        scrim.animate().alpha(1f).setDuration(180).start();
        sheet.post(() -> {
            sheet.setTranslationY(sheet.getHeight());
            sheet.animate().translationY(0f).setDuration(200).start();
        });
    }

    void hide(boolean animate) {
        if (!showing) return;
        showing = false;
        if (!animate) {
            sheet.animate().cancel();
            scrim.animate().cancel();
            setVisibility(GONE);
            return;
        }
        scrim.animate().alpha(0f).setDuration(160).start();
        sheet.animate().translationY(sheet.getHeight()).setDuration(170)
                .withEndAction(() -> { if (!showing) setVisibility(GONE); }).start();
    }

    /** Refreshes labels in place (engine switched, connection changed) while open. */
    void refresh() {
        if (showing) rebuild();
    }

    private boolean onSheetTouch(View v, MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragStartY = ev.getRawY();
                return true;
            case MotionEvent.ACTION_MOVE:
                sheet.setTranslationY(Math.max(0f, ev.getRawY() - dragStartY));
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (ev.getRawY() - dragStartY > host.dp(40)) hide(true);
                else sheet.animate().translationY(0f).setDuration(120).start();
                return true;
        }
        return false;
    }

    private void rebuild() {
        sheet.removeAllViews();

        View grabber = new View(host);
        grabber.setBackground(host.rounded(0xFF4A4740, 0, 2));
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(host.dp(25), host.dp(3));
        glp.gravity = Gravity.CENTER_HORIZONTAL;
        glp.bottomMargin = host.dp(7);
        sheet.addView(grabber, glp);

        sheet.addView(buildStatusRow());

        LinearLayout pending = buildPendingRow();
        if (pending != null) {
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            plp.topMargin = host.dp(6);
            sheet.addView(pending, plp);
        }

        boolean online = host.gwConnected;
        boolean canCall = host.musePaired && online;
        boolean canSwitch = online && host.availableEngines.size() > 1;
        int n = host.askCards.size();

        LinearLayout row1 = tileRow();
        row1.addView(tile(MenuIcon.LOCK, "LOCK TALK", true, true, () -> {
            hide(false);
            host.startLockedTalk();
        }), tileLp(false));
        row1.addView(tile(MenuIcon.HISTORY, n > 0 ? "LAST " + n : "NO ANSWERS", false, n > 0, () -> {
            hide(false);
            host.askCardIdx = host.askCards.size() - 1;
            host.renderHero();
        }), tileLp(true));
        row1.addView(tile(MenuIcon.PLUS, "NEW CHAT", false, true, () -> {
            hide(true);
            host.resetConversationSession();
        }), tileLp(true));

        LinearLayout row2 = tileRow();
        row2.addView(tile(MenuIcon.PHONE, "CALL", false, canCall, () -> {
            hide(false);
            host.startMuseCall("voice");
        }), tileLp(false));
        row2.addView(tile(MenuIcon.VIDEO, "VIDEO", false, canCall, () -> {
            hide(false);
            host.startMuseCall("video");
        }), tileLp(true));
        String model = host.shortProviderLabel();
        if (model.length() > 10) model = model.substring(0, 10);
        row2.addView(tile(MenuIcon.SWAP, model, false, canSwitch, () -> {
            host.cycleActiveEngine();
            refresh();
        }), tileLp(true));

        LinearLayout.LayoutParams r1 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, host.dp(70));
        r1.topMargin = host.dp(8);
        sheet.addView(row1, r1);
        LinearLayout.LayoutParams r2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, host.dp(70));
        r2.topMargin = host.dp(6);
        sheet.addView(row2, r2);
    }

    private View buildStatusRow() {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(host.dp(4), 0, host.dp(4), 0);

        TextView link = monoText(host.gwConnected ? "● ONLINE" : "● OFFLINE", 8.5f);
        link.setTextColor(host.gwConnected ? HomeActivity.OK_GREEN : HomeActivity.REC_CORAL);
        row.addView(link);
        row.addView(new View(host), new LinearLayout.LayoutParams(0, 1, 1f));
        TextView bat = monoText(host.batteryLabel(), 8.5f);
        bat.setTextColor(HomeActivity.FG_SOFT);
        row.addView(bat);
        return row;
    }

    private LinearLayout buildPendingRow() {
        TimerManager.TimerItem tmr = host.timerManager != null ? host.timerManager.getSoonest() : null;
        boolean hasOpt = !host.pendingOptChoices.isEmpty();
        if (tmr == null && !hasOpt) return null;

        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        if (tmr != null) {
            TextView t = host.makeGlassPill("⏱ " + tmr.formatRemaining() + " · " + tmr.label.toUpperCase() + "  ✕");
            t.setTextColor(host.ACCENT);
            t.setSingleLine(true);
            final String id = tmr.id;
            t.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_TICK);
                host.timerManager.cancel(id);
                host.showToastHud("TIMER CANCELLED");
                refresh();
            });
            row.addView(t);
        }
        if (hasOpt) {
            if (row.getChildCount() > 0) row.addView(new View(host), new LinearLayout.LayoutParams(host.dp(5), 1));
            TextView o = host.makeGlassPill("OPT (" + host.pendingOptChoices.size() + ")");
            o.setTextColor(host.ACCENT);
            o.setOnClickListener(v -> {
                hide(false);
                host.reopenPendingOptionOverlay();
            });
            row.addView(o);
        }
        return row;
    }

    private LinearLayout tileRow() {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        return row;
    }

    private LinearLayout.LayoutParams tileLp(boolean gapBefore) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        if (gapBefore) lp.leftMargin = host.dp(6);
        return lp;
    }

    private View tile(int icon, String label, boolean primary, boolean enabled, Runnable action) {
        LinearLayout t = new LinearLayout(host);
        t.setOrientation(LinearLayout.VERTICAL);
        t.setGravity(Gravity.CENTER);
        t.setBackground(host.rounded(primary ? host.ACCENT : TILE_BG, 0, 11));

        int fg = primary ? HomeActivity.BG : HomeActivity.FG;
        int iconColor = fg;
        if (icon == MenuIcon.PHONE) iconColor = CALL_GREEN;
        if (icon == MenuIcon.SWAP) iconColor = host.ACCENT;

        MenuIcon iv = new MenuIcon(host, icon, iconColor, primary ? 2.2f : 1.8f);
        t.addView(iv, new LinearLayout.LayoutParams(host.dp(18), host.dp(18)));

        TextView tv = monoText(label, 8.5f);
        tv.setTextColor(fg);
        tv.setTypeface(Typeface.MONOSPACE, primary ? Typeface.BOLD : Typeface.NORMAL);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = host.dp(6);
        t.addView(tv, llp);

        t.setContentDescription("menu:" + label.toLowerCase());
        if (enabled) {
            t.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_TICK);
                action.run();
            });
        } else {
            t.setAlpha(0.35f);
        }
        return t;
    }

    private TextView monoText(String s, float sp) {
        TextView tv = new TextView(host);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        tv.setLetterSpacing(0.12f);
        return tv;
    }

    /** Stroke icons drawn on a 24-unit grid, matching the redesign's line icons. */
    static final class MenuIcon extends View {
        static final int LOCK = 0, HISTORY = 1, PLUS = 2, PHONE = 3, VIDEO = 4, SWAP = 5;

        private final int kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();

        MenuIcon(Context ctx, int kind, int color, float strokeUnits) {
            super(ctx);
            this.kind = kind;
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(color);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(strokeUnits);
        }

        @Override protected void onDraw(Canvas c) {
            float s = Math.min(getWidth(), getHeight()) / 24f;
            c.save();
            c.scale(s, s);
            path.reset();
            switch (kind) {
                case LOCK:
                    rect.set(5, 11, 19, 21);
                    c.drawRoundRect(rect, 2, 2, paint);
                    path.moveTo(8, 11);
                    path.lineTo(8, 7);
                    rect.set(8, 3, 16, 11);
                    path.arcTo(rect, 180, 180);
                    path.lineTo(16, 11);
                    break;
                case HISTORY:
                    rect.set(3, 3, 21, 21);
                    path.addArc(rect, 200, 310);
                    path.moveTo(3, 4);
                    path.lineTo(3, 9);
                    path.lineTo(8, 9);
                    path.moveTo(12, 7);
                    path.lineTo(12, 12);
                    path.lineTo(15, 14);
                    break;
                case PLUS:
                    path.moveTo(12, 5);
                    path.lineTo(12, 19);
                    path.moveTo(5, 12);
                    path.lineTo(19, 12);
                    break;
                case PHONE:
                    path.moveTo(6.5f, 3);
                    path.lineTo(9.5f, 3);
                    path.lineTo(11, 7.5f);
                    path.lineTo(8.8f, 9);
                    path.quadTo(10.5f, 13.5f, 15, 15.2f);
                    path.lineTo(16.5f, 13);
                    path.lineTo(21, 14.5f);
                    path.lineTo(21, 17.5f);
                    path.quadTo(21, 20.5f, 18, 20.5f);
                    path.quadTo(4, 19.5f, 3.5f, 6);
                    path.quadTo(3.5f, 3, 6.5f, 3);
                    path.close();
                    break;
                case VIDEO:
                    rect.set(2, 6, 16, 18);
                    c.drawRoundRect(rect, 2, 2, paint);
                    path.moveTo(16, 10);
                    path.lineTo(22, 7);
                    path.lineTo(22, 17);
                    path.lineTo(16, 14);
                    break;
                case SWAP:
                    path.moveTo(7, 4);
                    path.lineTo(3, 8);
                    path.lineTo(7, 12);
                    path.moveTo(3, 8);
                    path.lineTo(17, 8);
                    path.moveTo(17, 20);
                    path.lineTo(21, 16);
                    path.lineTo(17, 12);
                    path.moveTo(21, 16);
                    path.lineTo(7, 16);
                    break;
            }
            c.drawPath(path, paint);
            c.restore();
        }
    }
}
