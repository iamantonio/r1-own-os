package com.av.r1.home;

import java.util.ArrayList;

/**
 * Closed-caption model for one utterance: what the agent is saying, and how far the voice has got.
 *
 * Two sources, best first:
 * <ul>
 * <li><b>Spoken sentences.</b> The gateway sends each sentence's exact spoken text (tts_sentence)
 *     just before that sentence's audio, and {@link AudioEngine} files the audio in a clip. One
 *     segment per clip, so the cursor comes from the audio clock: "clip N, x ms played of y".</li>
 * <li><b>Reply text.</b> Engines that speak in their own voice (Muse native voice, Gemini Live)
 *     send no sentence markers, only the reply text as it grows. The cursor is then paced by the
 *     audio clock and locks to played/total once all the audio has arrived.</li>
 * </ul>
 * The cursor is a character offset into {@link #text()}: the character being spoken right now.
 *
 * Pure Java (no android.*) so tests/CaptionTrackTest.java runs on the host JVM during ./build.sh.
 */
final class CaptionTrack {
    /** Typical TTS pace, used only while a sentence's audio is still arriving (its length unknown). */
    static final float SPEECH_CHARS_PER_SEC = 15f;
    /** A drop in the clip clock larger than this means the sentence was restarted (wheel rewind). */
    private static final long REWIND_SLACK_MS = 200L;

    private static final class Segment {
        int start;
        int end;
    }

    private final ArrayList<Segment> segments = new ArrayList<>();
    private final StringBuilder spoken = new StringBuilder();
    private String spokenText = "";
    private String replyText = "";

    private int lastClip = -1;
    private long lastClipPlayedMs = 0L;
    private int lastPos = 0;
    private float replyPos = 0f;

    void reset() {
        segments.clear();
        spoken.setLength(0);
        spokenText = "";
        replyText = "";
        lastClip = -1;
        lastClipPlayedMs = 0L;
        lastPos = 0;
        replyPos = 0f;
    }

    /** True once the gateway has sent at least one spoken sentence for this utterance. */
    boolean hasSentences() {
        return spoken.length() > 0;
    }

    boolean isEmpty() {
        return spoken.length() == 0 && replyText.isEmpty();
    }

    /** The caption text: the spoken sentences so far, else the reply text. */
    String text() {
        return spoken.length() > 0 ? spokenText : replyText;
    }

    /**
     * A sentence the voice is about to say, filed under the audio clip its sound goes into
     * (the value {@link AudioEngine#markIncomingSentence} returned). Sentences arrive in order;
     * several can share one clip once the clip cache is full.
     */
    void addSentence(int clip, String text) {
        String clean = text == null ? "" : text.trim();
        if (clean.isEmpty()) return;
        int at = Math.max(0, clip);
        while (segments.size() <= at) {
            Segment s = new Segment();
            s.start = s.end = spoken.length();
            segments.add(s);
        }
        Segment last = segments.get(segments.size() - 1);
        if (spoken.length() > 0) spoken.append(' ');
        if (last.end == last.start) last.start = spoken.length();
        spoken.append(clean);
        last.end = spoken.length();
        spokenText = spoken.toString();
    }

    /** The reply as text (streamed deltas or the finished card). Shown only while no sentence has arrived. */
    void setReplyText(String text) {
        replyText = text == null ? "" : text.trim();
        replyPos = Math.min(replyPos, Math.max(0, replyText.length() - 1));
    }

    /**
     * Cursor from the audio clock when sentences are known.
     *
     * @param clip          clip being played (-1 before any audio)
     * @param clipPlayedMs  audio played out of that clip
     * @param clipTotalMs   the clip's full length, or -1 while its audio is still arriving
     */
    int cursorForClip(int clip, long clipPlayedMs, long clipTotalMs) {
        if (spoken.length() == 0 || clip < 0) return 0;
        if (clip >= segments.size()) return lastPos; // audio ahead of its text: hold
        Segment s = segments.get(clip);
        int len = s.end - s.start;
        int pos;
        if (len <= 0) {
            pos = Math.min(s.start, spoken.length() - 1);
        } else {
            float frac = clipTotalMs > 0L
                    ? clipPlayedMs / (float) clipTotalMs
                    : clipPlayedMs * SPEECH_CHARS_PER_SEC / 1000f / len;
            frac = Math.max(0f, Math.min(1f, frac));
            pos = s.start + Math.min(len - 1, (int) (frac * len));
        }
        // Within one run of a sentence the cursor never steps back (estimate -> exact handover).
        boolean sameRun = clip == lastClip && clipPlayedMs + REWIND_SLACK_MS >= lastClipPlayedMs;
        if (sameRun && pos < lastPos) pos = lastPos;
        lastClip = clip;
        lastClipPlayedMs = clipPlayedMs;
        lastPos = pos;
        return pos;
    }

    /**
     * Cursor for reply text with no sentence markers, advanced once per tick.
     *
     * @param dtSec           seconds since the previous call
     * @param playedMs        audio played so far in this utterance
     * @param queuedMs        audio received so far
     * @param allAudioQueued  the gateway has sent everything (queuedMs is the full length)
     * @param voiceActive     the voice is audibly speaking right now (not a pause)
     */
    int cursorForReply(float dtSec, long playedMs, long queuedMs, boolean allAudioQueued, boolean voiceActive) {
        int len = replyText.length();
        if (len == 0) return 0;
        float max = len - 1f;
        if (allAudioQueued && queuedMs > 250L) {
            float frac = Math.max(0f, Math.min(1f, (playedMs + 150f) / (float) queuedMs));
            float target = frac * len;
            replyPos = Math.min(max, Math.max(replyPos, replyPos + (target - replyPos) * 0.45f));
        } else {
            float next = replyPos + (voiceActive ? 20.5f : 7.5f) * Math.max(0f, dtSec);
            if (playedMs > 80L) {
                float clockFloor = ((playedMs + 120f) / 1000f) * 18f;
                if (clockFloor > next) next += (clockFloor - next) * 0.55f;
            }
            replyPos = Math.min(max, next);
        }
        return (int) replyPos;
    }

    /** How long a finished caption stays up so a reader can finish it. */
    static long lingerMs(int chars) {
        return Math.max(3500L, Math.min(9000L, 2500L + 30L * Math.max(0, chars)));
    }
}
