package com.av.r1.home;

import android.content.res.Resources;
import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.QuoteSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.text.style.UnderlineSpan;
import android.widget.TextView;

/**
 * Turns {@link MarkdownText} output into a styled {@link SpannableStringBuilder} for the R1:
 * bold in the theme accent, tinted monospace code chips, accent bullets with hanging indents,
 * quote stripes and dimmed completed checklist items. Zero raw Markdown reaches the screen.
 */
final class MarkdownSpan {
    private static final int SLATE = 0xFF8B96A8;
    private static final int QUOTE_FG = 0xFFB7C1D0;
    private static final int RULE_FG = 0xFF2A3445;

    private MarkdownSpan() { }

    /** Styled text with no hanging indent (for short bodies and previews). */
    static CharSequence format(String text, int accentColor) {
        return build(MarkdownText.parse(text), accentColor, 0f);
    }

    /** Sets {@code text} on {@code tv} as styled Markdown, measuring bullet indents from its paint. */
    static void apply(TextView tv, String text, int accentColor) {
        MarkdownText.Doc doc = MarkdownText.parse(text);
        tv.setText(build(doc, accentColor, bulletIndentPx(tv)));
    }

    static float bulletIndentPx(TextView tv) {
        return tv.getPaint().measureText(MarkdownText.BULLET);
    }

    static SpannableStringBuilder build(MarkdownText.Doc doc, int accentColor, float bulletIndentPx) {
        SpannableStringBuilder sb = new SpannableStringBuilder(doc.text);
        int accent = 0xFF000000 | (accentColor & 0x00FFFFFF);
        int codeFg = blend(accent, 0xFFFFFFFF, 0.45f);
        int codeBg = (0x2E << 24) | (accent & 0x00FFFFFF);
        float density = Resources.getSystem().getDisplayMetrics().density;
        int indent = Math.round(bulletIndentPx);

        for (MarkdownText.Span s : doc.spans) {
            int a = s.start;
            int b = s.end;
            switch (s.type) {
                case MarkdownText.BOLD:
                    set(sb, new StyleSpan(Typeface.BOLD), a, b);
                    set(sb, new ForegroundColorSpan(accent), a, b);
                    break;
                case MarkdownText.ITALIC:
                    set(sb, new StyleSpan(Typeface.ITALIC), a, b);
                    break;
                case MarkdownText.CODE:
                    set(sb, new TypefaceSpan("monospace"), a, b);
                    set(sb, new RelativeSizeSpan(0.9f), a, b);
                    set(sb, new ForegroundColorSpan(codeFg), a, b);
                    set(sb, new BackgroundColorSpan(codeBg), a, b);
                    break;
                case MarkdownText.HEADING:
                    set(sb, new StyleSpan(Typeface.BOLD), a, b);
                    set(sb, new ForegroundColorSpan(accent), a, b);
                    if (s.level <= 2) set(sb, new RelativeSizeSpan(s.level == 1 ? 1.14f : 1.07f), a, b);
                    break;
                case MarkdownText.MARKER:
                    set(sb, new ForegroundColorSpan(s.level == 1 ? 0xFF34D399 : accent), a, b);
                    set(sb, new StyleSpan(Typeface.BOLD), a, b);
                    break;
                case MarkdownText.LIST_ITEM:
                    if (indent > 0) {
                        int first = s.level * indent;
                        set(sb, new LeadingMarginSpan.Standard(first, first + indent), a, b);
                    }
                    break;
                case MarkdownText.QUOTE:
                    set(sb, new QuoteSpan(accent, Math.max(2, Math.round(2f * density)),
                            Math.round(8f * density)), a, b);
                    set(sb, new ForegroundColorSpan(QUOTE_FG), a, b);
                    set(sb, new StyleSpan(Typeface.ITALIC), a, b);
                    break;
                case MarkdownText.LINK:
                    set(sb, new UnderlineSpan(), a, b);
                    set(sb, new ForegroundColorSpan(accent), a, b);
                    break;
                case MarkdownText.CHECKED:
                    set(sb, new StrikethroughSpan(), a, b);
                    set(sb, new ForegroundColorSpan(SLATE), a, b);
                    break;
                case MarkdownText.RULE:
                    set(sb, new ForegroundColorSpan(RULE_FG), a, b);
                    break;
                default:
                    break;
            }
        }
        return sb;
    }

    private static void set(SpannableStringBuilder sb, Object span, int a, int b) {
        if (a < 0 || b > sb.length() || b <= a) return;
        sb.setSpan(span, a, b, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private static int blend(int c1, int c2, float t) {
        int r = (int) (((c1 >> 16) & 0xFF) + ((((c2 >> 16) & 0xFF) - ((c1 >> 16) & 0xFF)) * t));
        int g = (int) (((c1 >> 8) & 0xFF) + ((((c2 >> 8) & 0xFF) - ((c1 >> 8) & 0xFF)) * t));
        int bl = (int) ((c1 & 0xFF) + (((c2 & 0xFF) - (c1 & 0xFF)) * t));
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }
}
