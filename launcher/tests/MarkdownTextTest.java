package com.av.r1.home;

/**
 * Host-JVM unit tests for the Markdown-lite parser behind STREAM / LIFE rich text.
 * Run by ./build.sh; exits non-zero on the first failure.
 */
public final class MarkdownTextTest {
    private static int passed = 0;

    public static void main(String[] args) {
        boldIsStrippedAndSpanned();
        hardwareScoreRegression();
        danglingBoldMarkersNeverRender();
        inlineCodeAndItalic();
        bulletsBecomeDots();
        nestedBulletsCarryLevel();
        checklistGlyphs();
        orderedListKeepsNumber();
        headingsAndRules();
        fencedCodeBlock();
        quotesAndLinks();
        snakeCaseAndMathAreLiteral();
        escapes();
        rawToOutMapIsMonotonicAndBounded();
        emptyAndNullSafe();
        System.out.println("MarkdownTextTest: ALL PASS (" + passed + " checks)");
    }

    private static void boldIsStrippedAndSpanned() {
        MarkdownText.Doc d = MarkdownText.parse("Final **verdict** here");
        eq("Final verdict here", d.text, "bold text stripped");
        MarkdownText.Span s = only(d, MarkdownText.BOLD);
        eq("verdict", d.text.substring(s.start, s.end), "bold span covers word");
    }

    private static void hardwareScoreRegression() {
        // Seen on hardware (03_stream.png): literal asterisks around the score.
        MarkdownText.Doc d = MarkdownText.parse("Your essay scored — **F, 0/10**. Try again.");
        eq("Your essay scored — F, 0/10. Try again.", d.text, "score asterisks stripped");
        check(d.text.indexOf('*') < 0, "no asterisk survives");
        MarkdownText.Span s = only(d, MarkdownText.BOLD);
        eq("F, 0/10", d.text.substring(s.start, s.end), "score is bold");
    }

    private static void danglingBoldMarkersNeverRender() {
        eq("Streaming partial", MarkdownText.plain("Streaming **partial"), "dangling ** dropped");
        eq("a b", MarkdownText.plain("a ** b"), "lone ** dropped");
    }

    private static void inlineCodeAndItalic() {
        MarkdownText.Doc d = MarkdownText.parse("Run `npm test` then *relax* and _breathe_.");
        eq("Run npm test then relax and breathe.", d.text, "code/italic markers stripped");
        MarkdownText.Span c = only(d, MarkdownText.CODE);
        eq("npm test", d.text.substring(c.start, c.end), "code span");
        int italics = count(d, MarkdownText.ITALIC);
        eq(2, italics, "two italic spans");
        MarkdownText.Doc nested = MarkdownText.parse("**bold `code` inside**");
        eq("bold code inside", nested.text, "nested code inside bold");
        eq(1, count(nested, MarkdownText.CODE), "nested code span present");
    }

    private static void bulletsBecomeDots() {
        MarkdownText.Doc d = MarkdownText.parse("Plan:\n- one\n* two\n+ **three**");
        eq("Plan:\n\u2022 one\n\u2022 two\n\u2022 three", d.text, "bullets rendered as dots");
        eq(3, count(d, MarkdownText.LIST_ITEM), "three list items");
        eq(3, count(d, MarkdownText.MARKER), "three markers");
        eq(1, count(d, MarkdownText.BOLD), "bold inside bullet");
    }

    private static void nestedBulletsCarryLevel() {
        MarkdownText.Doc d = MarkdownText.parse("- top\n  - child\n    - grandchild");
        eq("\u2022 top\n\u2022 child\n\u2022 grandchild", d.text, "nested indentation stripped");
        int[] levels = new int[3];
        int k = 0;
        for (MarkdownText.Span s : d.spans) if (s.type == MarkdownText.LIST_ITEM) levels[k++] = s.level;
        eq(0, levels[0], "level 0");
        eq(1, levels[1], "level 1");
        eq(2, levels[2], "level 2");
    }

    private static void checklistGlyphs() {
        MarkdownText.Doc d = MarkdownText.parse("- [ ] buy milk\n- [x] ship it");
        eq("\u2610 buy milk\n\u2611 ship it", d.text, "checkbox glyphs");
        MarkdownText.Span done = only(d, MarkdownText.CHECKED);
        eq("ship it", d.text.substring(done.start, done.end), "checked item spanned");
    }

    private static void orderedListKeepsNumber() {
        MarkdownText.Doc d = MarkdownText.parse("1. first\n2) second");
        eq("1. first\n2) second", d.text, "ordered numbers kept");
        eq(2, count(d, MarkdownText.MARKER), "ordered markers spanned");
    }

    private static void headingsAndRules() {
        MarkdownText.Doc d = MarkdownText.parse("## Weather ##\nSunny\n---\nDone");
        eq("Weather\nSunny\n" + MarkdownText.RULE_TEXT + "\nDone", d.text, "heading + rule");
        MarkdownText.Span hd = only(d, MarkdownText.HEADING);
        eq(2, hd.level, "heading level");
        eq("Weather", d.text.substring(hd.start, hd.end), "heading span");
        eq("#hashtag stays", MarkdownText.plain("#hashtag stays"), "hashtag literal");
    }

    private static void fencedCodeBlock() {
        MarkdownText.Doc d = MarkdownText.parse("Try:\n```js\nlet a = **b**;\n```\nok");
        eq("Try:\nlet a = **b**;\nok", d.text, "fence lines removed, body literal");
        MarkdownText.Span c = only(d, MarkdownText.CODE);
        eq("let a = **b**;", d.text.substring(c.start, c.end), "fence body is code");
    }

    private static void quotesAndLinks() {
        MarkdownText.Doc d = MarkdownText.parse("> Stay hungry\nSee [docs](https://x.y/z) now");
        eq("Stay hungry\nSee docs now", d.text, "quote marker + link url removed");
        eq(1, count(d, MarkdownText.QUOTE), "quote span");
        MarkdownText.Span l = only(d, MarkdownText.LINK);
        eq("docs", d.text.substring(l.start, l.end), "link text span");
    }

    private static void snakeCaseAndMathAreLiteral() {
        eq("call my_var_name now", MarkdownText.plain("call my_var_name now"), "snake_case literal");
        eq("5 * 3 = 15", MarkdownText.plain("5 * 3 = 15"), "math asterisk literal");
        eq("-5 degrees", MarkdownText.plain("-5 degrees"), "negative number not a bullet");
        eq("a `b", MarkdownText.plain("a `b"), "lone backtick literal");
    }

    private static void escapes() {
        eq("*not italic*", MarkdownText.plain("\\*not italic\\*"), "escaped asterisks");
    }

    private static void rawToOutMapIsMonotonicAndBounded() {
        String raw = "Hi **there** - `x`\n- item *one*\n```\ncode\n```\nend";
        MarkdownText.Doc d = MarkdownText.parse(raw);
        eq(raw.length() + 1, d.rawToOut.length, "map size");
        int prev = 0;
        for (int i = 0; i < d.rawToOut.length; i++) {
            int v = d.rawToOut[i];
            check(v >= prev, "map monotonic at " + i);
            check(v <= d.text.length(), "map bounded at " + i);
            prev = v;
        }
        eq(d.text.length(), d.map(raw.length()), "map end");
        int rawT = raw.indexOf("there");
        eq('t', d.text.charAt(d.map(rawT)), "map lands on same char");
        eq(0, d.map(-5), "map clamps low");
    }

    private static void emptyAndNullSafe() {
        eq("", MarkdownText.plain(null), "null safe");
        eq("", MarkdownText.plain(""), "empty safe");
        eq("", MarkdownText.plain("**"), "only markers");
        MarkdownText.Doc d = MarkdownText.parse("");
        eq(0, d.map(3), "empty map");
    }

    // ---- tiny assertion helpers ----

    private static MarkdownText.Span only(MarkdownText.Doc d, int type) {
        MarkdownText.Span found = null;
        for (MarkdownText.Span s : d.spans) {
            if (s.type == type) {
                check(found == null, "exactly one span of type " + type);
                found = s;
            }
        }
        check(found != null, "span of type " + type + " present");
        return found;
    }

    private static int count(MarkdownText.Doc d, int type) {
        int c = 0;
        for (MarkdownText.Span s : d.spans) if (s.type == type) c++;
        return c;
    }

    private static void eq(Object want, Object got, String what) {
        if (want == null ? got != null : !want.equals(got)) {
            fail(what + ": want <" + want + "> got <" + got + ">");
        }
        passed++;
    }

    private static void check(boolean ok, String what) {
        if (!ok) fail(what);
        passed++;
    }

    private static void fail(String msg) {
        System.err.println("MarkdownTextTest FAIL: " + msg);
        System.exit(1);
    }
}
