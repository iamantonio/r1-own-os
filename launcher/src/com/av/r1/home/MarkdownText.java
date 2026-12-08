package com.av.r1.home;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Zero-dependency, pure-Java "Markdown-lite" parser for LLM replies on the R1's 480x640 screen.
 *
 * Strips Markdown syntax (so no raw {@code **} or backticks ever reach the display) and returns
 * the clean display text plus a list of typed style ranges and a raw-to-display offset map.
 * Android styling lives in {@link MarkdownSpan}; keeping this class free of android.* lets the
 * host-JVM unit test (tests/MarkdownTextTest.java) exercise it during ./build.sh.
 *
 * Supported: **bold** / __bold__, *italic* / _italic_, `code`, ```fenced``` blocks, # headings,
 * - / * / + bullets (nested by indent), 1. ordered lists, - [ ] / - [x] checklists, > quotes,
 * [link](url), --- rules, and backslash escapes. Unmatched {@code **} markers are dropped.
 */
final class MarkdownText {
    static final int BOLD = 1;
    static final int ITALIC = 2;
    static final int CODE = 3;
    static final int HEADING = 4;      // level = 1..6
    static final int LIST_ITEM = 5;    // whole item line; level = nesting depth (0-based)
    static final int MARKER = 6;       // bullet glyph, ordered number, or checkbox glyph
    static final int QUOTE = 7;
    static final int LINK = 8;
    static final int CHECKED = 9;      // completed checklist item text
    static final int RULE = 10;

    static final String BULLET = "\u2022 ";      // "• "
    static final String BOX_OPEN = "\u2610 ";    // "☐ "
    static final String BOX_DONE = "\u2611 ";    // "☑ "
    static final String RULE_TEXT = "\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500";

    static final class Span {
        final int type;
        final int start;
        final int end;
        final int level;

        Span(int type, int start, int end, int level) {
            this.type = type;
            this.start = start;
            this.end = end;
            this.level = level;
        }
    }

    static final class Doc {
        /** Clean display text with every Markdown marker removed. */
        final String text;
        /** rawToOut[i] = display offset of raw char i (size raw.length() + 1). */
        final int[] rawToOut;
        final List<Span> spans;

        Doc(String text, int[] rawToOut, List<Span> spans) {
            this.text = text;
            this.rawToOut = rawToOut;
            this.spans = Collections.unmodifiableList(spans);
        }

        /** Maps a raw-text offset (e.g. a TTS caption cursor) to the matching display offset. */
        int map(int rawIdx) {
            if (rawToOut.length == 0) return 0;
            int i = Math.max(0, Math.min(rawToOut.length - 1, rawIdx));
            return Math.max(0, Math.min(text.length(), rawToOut[i]));
        }

        boolean has(int type) {
            for (Span s : spans) if (s.type == type) return true;
            return false;
        }
    }

    private MarkdownText() { }

    /** Display text only (markers removed) for single-line pills, toasts and previews. */
    static String plain(String raw) {
        return parse(raw).text;
    }

    static Doc parse(String raw) {
        return new Parser(raw == null ? "" : raw).run();
    }

    private static final class Parser {
        private final String raw;
        private final int n;
        private final StringBuilder out;
        private final int[] map;
        private final List<Span> spans = new ArrayList<>();
        private boolean inFence = false;

        Parser(String raw) {
            this.raw = raw;
            this.n = raw.length();
            this.out = new StringBuilder(n);
            this.map = new int[n + 1];
        }

        Doc run() {
            int ls = 0;
            while (ls <= n) {
                int nl = raw.indexOf('\n', ls);
                int le = nl < 0 ? n : nl;
                int contentEnd = (le > ls && raw.charAt(le - 1) == '\r') ? le - 1 : le;
                boolean emitted = line(ls, contentEnd);
                for (int k = contentEnd; k < le; k++) map[k] = out.length(); // swallow '\r'
                if (nl < 0) break;
                map[nl] = out.length();
                if (emitted) out.append('\n');
                ls = nl + 1;
            }
            // Trim trailing newlines left by skipped fence lines / trailing blank lines.
            int end = out.length();
            while (end > 0 && out.charAt(end - 1) == '\n') end--;
            if (end < out.length()) out.setLength(end);
            map[n] = out.length();
            for (int i = 0; i <= n; i++) if (map[i] > out.length()) map[i] = out.length();
            List<Span> clean = new ArrayList<>(spans.size());
            for (Span s : spans) {
                int e = Math.min(s.end, out.length());
                if (e > s.start) clean.add(new Span(s.type, s.start, e, s.level));
            }
            return new Doc(out.toString(), map, clean);
        }

        private void skip(int from, int to) {
            for (int k = from; k < to; k++) map[k] = out.length();
        }

        private void literal(int from, int to) {
            for (int k = from; k < to; k++) {
                map[k] = out.length();
                out.append(raw.charAt(k));
            }
        }

        /** Returns false when the whole line was consumed without output (fence markers). */
        private boolean line(int s, int e) {
            int p = s;
            int indent = 0;
            while (p < e && (raw.charAt(p) == ' ' || raw.charAt(p) == '\t')) {
                indent += raw.charAt(p) == '\t' ? 4 : 1;
                p++;
            }

            if (startsWith(p, e, "```") || startsWith(p, e, "~~~")) {
                inFence = !inFence;
                skip(s, e);
                return false;
            }
            if (inFence) {
                int start = out.length();
                literal(s, e);
                if (out.length() > start) spans.add(new Span(CODE, start, out.length(), 0));
                return true;
            }

            // # Heading
            int hashes = 0;
            while (p + hashes < e && raw.charAt(p + hashes) == '#' && hashes < 7) hashes++;
            if (hashes >= 1 && hashes <= 6 && p + hashes < e && raw.charAt(p + hashes) == ' ') {
                skip(s, p + hashes + 1);
                int start = out.length();
                inline(p + hashes + 1, trimTrailingHashes(p + hashes + 1, e));
                skip(trimTrailingHashes(p + hashes + 1, e), e);
                if (out.length() > start) spans.add(new Span(HEADING, start, out.length(), hashes));
                return true;
            }

            // --- / *** / ___ horizontal rule
            if (isRule(p, e)) {
                skip(s, e);
                int start = out.length();
                out.append(RULE_TEXT);
                spans.add(new Span(RULE, start, out.length(), 0));
                return true;
            }

            int level = Math.min(3, indent / 2);

            // - [ ] / - [x] checklist
            if (p + 5 <= e && isBulletChar(p, e) && raw.charAt(p + 1) == ' ' && raw.charAt(p + 2) == '['
                    && (raw.charAt(p + 3) == ' ' || raw.charAt(p + 3) == 'x' || raw.charAt(p + 3) == 'X')
                    && raw.charAt(p + 4) == ']' && (p + 5 == e || raw.charAt(p + 5) == ' ')) {
                boolean done = raw.charAt(p + 3) != ' ';
                int itemStart = out.length();
                int textFrom = Math.min(e, p + 6);
                skip(s, textFrom);
                out.append(done ? BOX_DONE : BOX_OPEN);
                spans.add(new Span(MARKER, itemStart, itemStart + 1, done ? 1 : 0));
                int textStart = out.length();
                inline(textFrom, e);
                if (done && out.length() > textStart) spans.add(new Span(CHECKED, textStart, out.length(), 0));
                spans.add(new Span(LIST_ITEM, itemStart, out.length(), level));
                return true;
            }

            // - / * / + bullet
            if (isBulletChar(p, e) && p + 1 < e && raw.charAt(p + 1) == ' ') {
                int itemStart = out.length();
                skip(s, p + 2);
                out.append(BULLET);
                spans.add(new Span(MARKER, itemStart, itemStart + 1, 0));
                inline(p + 2, e);
                spans.add(new Span(LIST_ITEM, itemStart, out.length(), level));
                return true;
            }

            // 1. / 1) ordered item
            int d = p;
            while (d < e && d - p < 3 && Character.isDigit(raw.charAt(d))) d++;
            if (d > p && d + 1 < e && (raw.charAt(d) == '.' || raw.charAt(d) == ')') && raw.charAt(d + 1) == ' ') {
                int itemStart = out.length();
                skip(s, p);
                literal(p, d + 1);
                spans.add(new Span(MARKER, itemStart, out.length(), 0));
                literal(d + 1, d + 2);
                inline(d + 2, e);
                spans.add(new Span(LIST_ITEM, itemStart, out.length(), level));
                return true;
            }

            // > quote
            if (p < e && raw.charAt(p) == '>') {
                int from = p + 1;
                if (from < e && raw.charAt(from) == ' ') from++;
                skip(s, from);
                int start = out.length();
                inline(from, e);
                if (out.length() > start) spans.add(new Span(QUOTE, start, out.length(), 0));
                return true;
            }

            literal(s, p); // keep prose indentation as written
            inline(p, e);
            return true;
        }

        private void inline(int s, int e) {
            int i = s;
            while (i < e) {
                char c = raw.charAt(i);

                if (c == '\\' && i + 1 < e && "*_`[]#\\~>-+.!".indexOf(raw.charAt(i + 1)) >= 0) {
                    skip(i, i + 1);
                    literal(i + 1, i + 2);
                    i += 2;
                    continue;
                }

                if ((c == '*' || c == '_') && i + 1 < e && raw.charAt(i + 1) == c) {
                    String tok = c == '*' ? "**" : "__";
                    boolean opensOk = c == '*' || !isWordChar(i - 1);
                    int j = opensOk ? findClose(tok, i + 2, e) : -1;
                    if (j > i + 2 && !Character.isWhitespace(raw.charAt(i + 2))
                            && (c == '*' || !isWordChar(j + 2))) {
                        skip(i, i + 2);
                        int start = out.length();
                        inline(i + 2, j);
                        if (out.length() > start) spans.add(new Span(BOLD, start, out.length(), 0));
                        skip(j, j + 2);
                        i = j + 2;
                        continue;
                    }
                    if (c == '*') { // dangling ** (e.g. mid-stream or a model typo): drop it
                        int to = i + 2;
                        boolean afterSpace = out.length() == 0
                                || Character.isWhitespace(out.charAt(out.length() - 1));
                        if (afterSpace && to < e && raw.charAt(to) == ' ') to++; // no double gap
                        skip(i, to);
                        i = to;
                        continue;
                    }
                    literal(i, i + 2);
                    i += 2;
                    continue;
                }

                if (c == '`') {
                    int j = raw.indexOf('`', i + 1);
                    if (j > i + 1 && j < e) {
                        skip(i, i + 1);
                        int start = out.length();
                        literal(i + 1, j);
                        spans.add(new Span(CODE, start, out.length(), 0));
                        skip(j, j + 1);
                        i = j + 1;
                        continue;
                    }
                    literal(i, i + 1);
                    i++;
                    continue;
                }

                if ((c == '*' || c == '_') && i + 1 < e && !Character.isWhitespace(raw.charAt(i + 1))
                        && (c == '*' || !isWordChar(i - 1))) {
                    int j = findItalicClose(c, i + 1, e);
                    if (j > i + 1) {
                        skip(i, i + 1);
                        int start = out.length();
                        inline(i + 1, j);
                        if (out.length() > start) spans.add(new Span(ITALIC, start, out.length(), 0));
                        skip(j, j + 1);
                        i = j + 1;
                        continue;
                    }
                }

                if (c == '[') {
                    int close = raw.indexOf("](", i + 1);
                    int paren = (close > i + 1 && close < e) ? raw.indexOf(')', close + 2) : -1;
                    if (paren > close && paren < e) {
                        skip(i, i + 1);
                        int start = out.length();
                        inline(i + 1, close);
                        if (out.length() > start) spans.add(new Span(LINK, start, out.length(), 0));
                        skip(close, paren + 1);
                        i = paren + 1;
                        continue;
                    }
                }

                literal(i, i + 1);
                i++;
            }
        }

        private int findClose(String tok, int from, int e) {
            int j = raw.indexOf(tok, from);
            while (j >= 0 && j + tok.length() <= e) {
                if (j > from && !Character.isWhitespace(raw.charAt(j - 1))) return j;
                j = raw.indexOf(tok, j + 1);
            }
            return -1;
        }

        private int findItalicClose(char c, int from, int e) {
            for (int j = from + 1; j < e; j++) {
                if (raw.charAt(j) != c) continue;
                if (j + 1 < e && raw.charAt(j + 1) == c) { j++; continue; } // part of ** / __
                if (Character.isWhitespace(raw.charAt(j - 1))) continue;
                if (c == '_' && isWordChar(j + 1)) continue;
                return j;
            }
            return -1;
        }

        private boolean isWordChar(int k) {
            return k >= 0 && k < n && Character.isLetterOrDigit(raw.charAt(k));
        }

        private boolean isBulletChar(int p, int e) {
            if (p >= e) return false;
            char c = raw.charAt(p);
            return c == '-' || c == '*' || c == '+';
        }

        private boolean startsWith(int p, int e, String tok) {
            return e - p >= tok.length() && raw.startsWith(tok, p);
        }

        private boolean isRule(int p, int e) {
            if (p >= e) return false;
            char c = raw.charAt(p);
            if (c != '-' && c != '*' && c != '_') return false;
            int count = 0;
            for (int k = p; k < e; k++) {
                char ch = raw.charAt(k);
                if (ch == c) count++;
                else if (ch != ' ') return false;
            }
            return count >= 3;
        }

        private int trimTrailingHashes(int from, int e) {
            int k = e;
            while (k > from && raw.charAt(k - 1) == ' ') k--;
            int h = k;
            while (h > from && raw.charAt(h - 1) == '#') h--;
            if (h < k && h > from && raw.charAt(h - 1) == ' ') {
                k = h - 1;
                while (k > from && raw.charAt(k - 1) == ' ') k--;
            }
            return k;
        }
    }
}
