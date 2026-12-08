package com.av.r1.home;

import android.content.Context;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Closed captions for the 480x640 screen: large high-contrast text that follows the voice.
 * Words already spoken are bright, the word being spoken is in the theme accent, and what is
 * still to come is dimmer but readable, so a reader can run ahead of the voice.
 *
 * Two shapes:
 * <ul>
 * <li>{@link #bar}: a floating roll-up bar, as tall as its text up to {@link #BAR_LINES} lines,
 *     for surfaces that have no caption area of their own.</li>
 * <li>{@link #panel}: fills the space it is given (the lower half of HOME) under a one-line header.</li>
 * </ul>
 * {@link Painter} does the drawing and is also used directly by STREAM's reply card.
 */
final class CaptionView extends LinearLayout {
    static final int BAR_LINES = 3;
    static final int BAR_LINES_LARGE = 4;
    /** Opaque: page text showing through a caption makes both harder to read. */
    private static final int BAR_FILL = 0xFF0B0F15;
    private static final int PANEL_FILL = 0xFF11151C;
    private static final int HC_FILL = 0xFF000000;
    private static final int BORDER = 0xFF1E2633;
    private static final int HC_BORDER = 0xFF4B5563;
    private static final int HC_ACCENT = 0xFFFFD60A;
    private static final int IVORY = 0xFFF2F5F9;
    private static final int PURE_WHITE = 0xFFFFFFFF;
    private static final int SLATE = 0xFF8B96A8;
    private static final int EMERALD = 0xFF34D399;
    /** Not yet spoken: dimmer than spoken text, still an easy read on the dark fill (about 6:1). */
    static final int UPCOMING = 0xFF8B96A8;
    /** High-contrast upcoming text: nearly full brightness so a reader can read ahead effortlessly. */
    static final int HC_UPCOMING = 0xFFE5E7EB;

    private final HomeActivity h;
    private final boolean isBar;
    private final TextView textTv;
    private final ScrollView scroll;
    private final Painter painter;
    private TextView badgeTv;
    private boolean liveStyle = false;
    private boolean styled = false;
    private int styledAccent = 0;

    static CaptionView bar(HomeActivity h) {
        return new CaptionView(h, true);
    }

    static CaptionView panel(HomeActivity h) {
        return new CaptionView(h, false);
    }

    private CaptionView(HomeActivity h, boolean isBar) {
        super(h);
        this.h = h;
        this.isBar = isBar;
        setOrientation(VERTICAL);
        setClickable(true);

        boolean hc = h.config != null && h.config.isCaptionsHighContrast();
        int maxBarLines = (h.config != null && (h.config.isCaptionsLarge() || hc)) ? BAR_LINES_LARGE : BAR_LINES;
        textTv = makeText(h, h.config.getCaptionTextSp());
        scroll = new WholeLineScroll(h, textTv.getLineHeight(), h.dp(LINE_GAP_DP), isBar ? maxBarLines : 0);
        if (isBar) {
            setPadding(h.dp(12), h.dp(8), h.dp(12), h.dp(9));
        } else {
            setPadding(h.dp(12), h.dp(9), h.dp(12), h.dp(8));
            LinearLayout header = new LinearLayout(h);
            header.setOrientation(HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setPadding(0, 0, 0, h.dp(5));
            badgeTv = mono(h, "", 9.5f, h.ACCENT);
            badgeTv.setSingleLine(true);
            badgeTv.setEllipsize(TextUtils.TruncateAt.END);
            header.addView(badgeTv, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            header.addView(mono(h, "STREAM ›", 9.5f, SLATE));
            addView(header, new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.addView(textTv, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addView(scroll, isBar
                ? new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                : new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        painter = new Painter(textTv, scroll);
        painter.setHighContrast(hc);
        setLive(false);
    }

    Painter painter() {
        return painter;
    }

    /** One tap target: the text sits in a ScrollView, which would otherwise swallow the tap. */
    void setOnTap(final Runnable onTap) {
        View.OnClickListener l = v -> {
            if (onTap != null) onTap.run();
        };
        setOnClickListener(l);
        textTv.setOnClickListener(l);
    }

    /** Accent border and "live" badge while the voice is speaking; quiet once it has finished. */
    void setLive(boolean live) {
        boolean hc = h.config != null && h.config.isCaptionsHighContrast();
        int effAccent = hc ? HC_ACCENT : h.ACCENT;
        if (styled && live == liveStyle && styledAccent == effAccent) return;
        styled = true;
        liveStyle = live;
        styledAccent = effAccent;
        painter.setHighContrast(hc);
        int fill = hc ? HC_FILL : (isBar ? BAR_FILL : PANEL_FILL);
        int idleBorder = hc ? HC_BORDER : BORDER;
        setBackground(h.rounded(fill, live ? effAccent : idleBorder, 12));
        if (badgeTv != null) {
            boolean sticky = h.config != null && h.config.isCaptionsSticky();
            badgeTv.setText(live ? "● LIVE CAPTIONS" : (sticky ? "✓ CAPTIONS · HELD" : "✓ CAPTIONS"));
            badgeTv.setTextColor(live ? effAccent : (hc ? PURE_WHITE : EMERALD));
        }
    }

    private static final int LINE_GAP_DP = 4;

    static TextView makeText(HomeActivity h, float sp) {
        TextView tv = new TextView(h);
        tv.setTextColor(IVORY);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setLineSpacing(h.dp(LINE_GAP_DP), 1f);
        tv.setIncludeFontPadding(false);
        return tv;
    }

    private static TextView mono(Context ctx, String text, float sp, int color) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setLetterSpacing(0.08f);
        return tv;
    }

    /**
     * A ScrollView whose window is always a whole number of text lines, so no line is ever cut
     * in half at its top or bottom edge: as tall as its text, up to the space it is given
     * (and up to {@code maxLines}, if set). The last line carries no trailing line spacing.
     */
    private static final class WholeLineScroll extends ScrollView {
        private final int lineHeightPx;
        private final int lineGapPx;
        private final int maxLines;

        WholeLineScroll(Context ctx, int lineHeightPx, int lineGapPx, int maxLines) {
            super(ctx);
            this.lineHeightPx = Math.max(1, lineHeightPx);
            this.lineGapPx = lineGapPx;
            this.maxLines = maxLines;
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int lines = MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED
                    ? (maxLines > 0 ? maxLines : 4)
                    : Math.max(1, (MeasureSpec.getSize(heightSpec) + lineGapPx) / lineHeightPx);
            if (maxLines > 0) lines = Math.min(lines, maxLines);
            int cap = lines * lineHeightPx - lineGapPx;
            super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST));
        }
    }

    /**
     * Draws caption text into a TextView and keeps the spoken line in view.
     * Called on every caption tick; it only touches the TextView when the highlighted word or
     * the text changed, so a 20 Hz tick costs a few redraws per second, not twenty.
     */
    static final class Painter {
        private final TextView tv;
        private final ScrollView scroll;
        private String raw = null;
        private MarkdownText.Doc doc = null;
        private int wordStart = -2;
        private int wordEnd = -2;
        private int accent = 0;
        private int shownLine = -1;
        private boolean highContrast = false;

        Painter(TextView tv, ScrollView scroll) {
            this.tv = tv;
            this.scroll = scroll;
        }

        void setHighContrast(boolean hc) {
            if (this.highContrast != hc) {
                this.highContrast = hc;
                this.accent = 0; // force repaint on next paint()
            }
        }

        /**
         * @param rawText   caption text (Markdown markers, if any, are styled and never shown)
         * @param rawCursor offset of the character being spoken, or -1 to show it all as spoken
         */
        void paint(String rawText, int rawCursor, int accentColor) {
            String text = rawText == null ? "" : rawText;
            boolean textChanged = raw == null || !raw.equals(text);
            if (textChanged) {
                raw = text;
                doc = MarkdownText.parse(text);
            }
            String shown = doc.text;
            int len = shown.length();
            int ws = -1;
            int we = -1;
            if (rawCursor >= 0 && len > 0) {
                int pos = Math.max(0, Math.min(len - 1, doc.map(Math.min(rawCursor, Math.max(0, raw.length() - 1)))));
                ws = pos;
                while (ws > 0 && !Character.isWhitespace(shown.charAt(ws - 1))) ws--;
                we = pos + 1;
                while (we < len && !Character.isWhitespace(shown.charAt(we))) we++;
            }
            int effAccent = highContrast ? HC_ACCENT : accentColor;
            int effFg = highContrast ? PURE_WHITE : IVORY;
            int effUpcoming = highContrast ? HC_UPCOMING : UPCOMING;
            if (!textChanged && ws == wordStart && we == wordEnd && effAccent == accent) return;
            wordStart = ws;
            wordEnd = we;
            accent = effAccent;

            SpannableStringBuilder sb = MarkdownSpan.build(doc, effAccent, MarkdownSpan.bulletIndentPx(tv));
            if (ws >= 0) {
                // Colour only: a bold current word would change its width and re-wrap the line.
                sb.setSpan(new ForegroundColorSpan(effAccent), ws, we, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (we < len) {
                    sb.setSpan(new ForegroundColorSpan(effUpcoming), we, len, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
            tv.setTextColor(effFg);
            tv.setText(sb);
            if (ws >= 0) follow(ws);
            else if (textChanged) shownLine = -1;
        }

        /** A dim one-liner while the voice has started but its words have not arrived yet. */
        void placeholder(String text) {
            if (text.equals(raw) && wordStart == -3) return;
            raw = text;
            doc = MarkdownText.parse("");
            wordStart = -3;
            wordEnd = -3;
            shownLine = -1;
            tv.setTextColor(UPCOMING);
            tv.setText(text);
        }

        /** Shows the last lines: a finished caption that is redrawn keeps the reader's place. */
        void jumpToEnd() {
            if (scroll == null) return;
            tv.post(() -> scroll.scrollTo(0, Math.max(0, contentHeight() - scroll.getHeight())));
        }

        /** Rolls the text up a whole line at a time so the spoken line stays near the top third. */
        private void follow(final int offset) {
            if (scroll == null) return;
            tv.post(() -> {
                Layout layout = tv.getLayout();
                int viewH = scroll.getHeight();
                if (layout == null || viewH <= 0 || layout.getLineCount() == 0) return;
                int line = layout.getLineForOffset(Math.min(offset, tv.length()));
                if (line == shownLine) return;
                shownLine = line;
                int lineH = Math.max(1, tv.getLineHeight());
                int lead = Math.max(1, (viewH / lineH) / 3);
                int first = Math.max(0, line - lead);
                // Line 0 scrolls to the very top so any heading above the text stays in view.
                int y = first == 0 ? 0 : textTop() + tv.getPaddingTop() + layout.getLineTop(first);
                int maxY = Math.max(0, contentHeight() - viewH);
                scroll.smoothScrollTo(0, Math.min(y, maxY));
            });
        }

        private int contentHeight() {
            View content = scroll.getChildAt(0);
            return content != null ? content.getHeight() : tv.getHeight();
        }

        /** Top of the text inside the scrolled content (0 when the text is the content). */
        private int textTop() {
            return scroll.getChildAt(0) == tv ? 0 : tv.getTop();
        }
    }
}
