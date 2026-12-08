package com.av.r1.home;

/**
 * Unit tests for the closed-caption model: sentence filing, the audio-clock cursor, the
 * reply-text fallback and the linger time. Runs on the host JVM from ./build.sh.
 */
public final class CaptionTrackTest {
    private static void assertEq(String label, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void assertTrue(String label, boolean cond) {
        if (!cond) throw new AssertionError(label + ": expected true");
    }

    public static void main(String[] args) {
        // 1. Empty track
        CaptionTrack t = new CaptionTrack();
        assertTrue("empty.isEmpty", t.isEmpty());
        assertEq("empty.text", "", t.text());
        assertEq("empty.cursor", 0, t.cursorForClip(0, 500L, 1000L));
        assertEq("empty.replyCursor", 0, t.cursorForReply(0.05f, 500L, 1000L, true, true));

        // 2. Sentences join with one space; each owns the clip it was filed under
        t.addSentence(0, "Hello there.");            // 0..12
        t.addSentence(1, "  How are you today?  ");  // 13..31
        t.addSentence(2, "");                        // ignored
        assertEq("joined", "Hello there. How are you today?", t.text());
        assertTrue("hasSentences", t.hasSentences());

        // 3. Closed clip: the cursor is the played fraction of that sentence
        assertEq("before audio", 0, t.cursorForClip(-1, 0L, -1L));
        assertEq("clip0 start", 0, t.cursorForClip(0, 0L, 1000L));
        assertEq("clip0 half", 6, t.cursorForClip(0, 500L, 1000L));
        assertEq("clip0 end stays on its last char", 11, t.cursorForClip(0, 1000L, 1000L));
        assertEq("clip1 start", 13, t.cursorForClip(1, 0L, 2000L));
        assertEq("clip1 half", 22, t.cursorForClip(1, 1000L, 2000L));
        assertEq("clip1 end", 30, t.cursorForClip(1, 2500L, 2000L));

        // 4. Audio ahead of its text (clip with no sentence filed yet) holds the cursor
        assertEq("unknown clip holds", 30, t.cursorForClip(5, 100L, -1L));

        // 5. Rewind to an earlier sentence, or a restart of the same one, moves the cursor back
        assertEq("rewind to clip0", 0, t.cursorForClip(0, 0L, 1000L));
        assertEq("advance", 6, t.cursorForClip(0, 500L, 1000L));
        assertEq("restart same clip", 1, t.cursorForClip(0, 100L, 1000L));

        // 6. Open clip (audio still arriving): paced at speech rate, never past the sentence,
        //    and never stepping back when the exact length arrives
        CaptionTrack open = new CaptionTrack();
        open.addSentence(0, "abcdefghijklmnopqrstuvwxyzabcd"); // 30 chars
        assertEq("open 1s = 15 chars", 15, open.cursorForClip(0, 1000L, -1L));
        assertEq("open clamps to last char", 29, open.cursorForClip(0, 60_000L, -1L));
        CaptionTrack hand = new CaptionTrack();
        hand.addSentence(0, "abcdefghijklmnopqrstuvwxyzabcd");
        assertEq("estimate", 15, hand.cursorForClip(0, 1000L, -1L));
        assertEq("exact is behind: hold", 15, hand.cursorForClip(0, 1050L, 4000L));
        assertEq("exact catches up", 22, hand.cursorForClip(0, 3000L, 4000L));

        // 7. Sentences past the clip cache share the last clip and stay in the text
        CaptionTrack merged = new CaptionTrack();
        merged.addSentence(0, "One.");
        merged.addSentence(1, "Two.");
        merged.addSentence(1, "Three.");
        assertEq("merged text", "One. Two. Three.", merged.text());
        assertEq("merged clip spans both", 15, merged.cursorForClip(1, 1000L, 1000L));
        assertEq("merged clip start", 5, merged.cursorForClip(1, 0L, 1000L));

        // 8. Audio that arrived before the first marker leaves an empty clip 0
        CaptionTrack late = new CaptionTrack();
        late.addSentence(1, "Late marker.");
        assertEq("late text", "Late marker.", late.text());
        assertEq("empty clip", 0, late.cursorForClip(0, 300L, -1L));
        assertEq("marked clip", 6, late.cursorForClip(1, 500L, 1000L));

        // 9. Reply text is the fallback, and sentences replace it once they exist
        CaptionTrack r = new CaptionTrack();
        r.setReplyText("  The quick brown fox jumps over the lazy dog.  ");
        assertEq("reply text", "The quick brown fox jumps over the lazy dog.", r.text());
        assertTrue("reply not sentences", !r.hasSentences());
        int len = r.text().length();
        int c1 = r.cursorForReply(0.05f, 0L, 0L, false, true);
        int c2 = r.cursorForReply(1.0f, 1000L, 3000L, false, true);
        assertTrue("reply advances", c2 > c1);
        int prev = c2;
        for (int i = 0; i < 400; i++) {
            int c = r.cursorForReply(0.05f, 1000L + i * 50L, 3000L, false, true);
            assertTrue("reply monotonic", c >= prev);
            assertTrue("reply in range", c <= len - 1);
            prev = c;
        }
        assertEq("reply stops on last char", len - 1, prev);
        CaptionTrack locked = new CaptionTrack();
        locked.setReplyText("0123456789012345678901234567890123456789"); // 40 chars
        int lc = 0;
        for (int i = 0; i < 200; i++) lc = locked.cursorForReply(0.05f, 2000L, 4000L, true, true);
        assertTrue("all audio queued: locks near played/total (got " + lc + ")", lc >= 20 && lc <= 22);
        r.addSentence(0, "Spoken words win.");
        assertEq("sentences replace reply", "Spoken words win.", r.text());
        r.setReplyText("A longer card body that is not what was said.");
        assertEq("card never replaces sentences", "Spoken words win.", r.text());

        // 10. A shorter replacement reply keeps the cursor inside it
        CaptionTrack shrink = new CaptionTrack();
        shrink.setReplyText("A fairly long streamed reply text");
        for (int i = 0; i < 100; i++) shrink.cursorForReply(0.05f, i * 50L, 0L, false, true);
        shrink.setReplyText("Short");
        assertTrue("cursor clamped", shrink.cursorForReply(0f, 0L, 0L, false, false) <= 4);

        // 11. Reset
        t.reset();
        assertTrue("reset.isEmpty", t.isEmpty());
        assertEq("reset.cursor", 0, t.cursorForClip(0, 500L, 1000L));

        // 12. Linger: long enough to finish reading, bounded
        assertEq("linger short", 3500L, CaptionTrack.lingerMs(10));
        assertEq("linger mid", 2500L + 30L * 100, CaptionTrack.lingerMs(100));
        assertEq("linger cap", 9000L, CaptionTrack.lingerMs(5000));

        System.out.println("CaptionTrackTest: ALL PASS");
    }
}
