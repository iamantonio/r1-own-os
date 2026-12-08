package com.av.r1.home;

import android.os.SystemClock;
import android.os.VibrationEffect;
import android.view.View;

/**
 * Runs closed captions: keeps the {@link CaptionTrack} in step with the voice and puts the text
 * on whichever surface is in front, every time Jarvis speaks.
 *
 * <ul>
 * <li>HOME and STREAM have a caption area of their own and bind its painter here
 *     ({@link #bindInline}); the captions are drawn there.</li>
 * <li>Everywhere else (LIFE, AGENTS, TOOLS, the camera, any sheet or picker on top) a floating
 *     {@link CaptionView#bar} carries them, docked where it hides the least.</li>
 * </ul>
 * When the voice finishes, the caption stays up for a reading pause ({@link CaptionTrack#lingerMs})
 * and then leaves. All calls are on the UI thread.
 */
final class CaptionController {
    private static final long LIVE_TICK_MS = 50L;
    private static final long LINGER_TICK_MS = 200L;
    private static final String WAITING = "▶ Speaking…";

    private final HomeActivity h;
    private final AudioEngine audio;
    private final CaptionTrack track = new CaptionTrack();
    private final AudioEngine.CaptionClock clock = new AudioEngine.CaptionClock();

    private boolean live = false;
    private long lingerUntilMs = 0L;
    private boolean stickyHeld = false;
    private boolean barDismissed = false;
    private int cursor = 0;
    private long lastTickMs = 0L;

    private CaptionView bar;
    private boolean barShown = false;
    private boolean barTop = false;
    private int barInsetPx = -1;

    private CaptionView.Painter inline;
    private String inlineStatic;
    private CaptionView inlinePanel;

    CaptionController(HomeActivity h, AudioEngine audio) {
        this.h = h;
        this.audio = audio;
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!live && !lingering()) {
                boolean lingerRanOut = lingerUntilMs != 0L;
                lingerUntilMs = 0L;
                update();
                if (lingerRanOut) h.onCaptionsFinished();
                return;
            }
            if (live) advanceCursor();
            update();
            h.ui.postDelayed(this, live ? LIVE_TICK_MS : LINGER_TICK_MS);
        }
    };

    // ---- State ---------------------------------------------------------------

    boolean enabled() {
        return h.config != null && h.config.isCaptionsEnabled();
    }

    boolean isLive() {
        return live;
    }

    /** The caption text so far (spoken sentences, else the reply text). */
    String text() {
        return track.text();
    }

    private boolean lingering() {
        return stickyHeld || lingerUntilMs > SystemClock.elapsedRealtime();
    }

    private boolean isSticky() {
        return h.config != null && h.config.isCaptionsSticky();
    }

    /** HOME gives its lower half to the captions while Jarvis speaks and for the reading pause after. */
    boolean wantsHomePanel() {
        return enabled() && (live || (lingering() && !track.isEmpty()));
    }

    boolean homePanelBound() {
        return inlinePanel != null;
    }

    // ---- Speech lifecycle ----------------------------------------------------

    /** New turn, explicit stop or pause: nothing is being said and nothing stays on screen. */
    void clear() {
        live = false;
        lingerUntilMs = 0L;
        stickyHeld = false;
        barDismissed = false;
        cursor = 0;
        lastTickMs = 0L;
        track.reset();
        h.ui.removeCallbacks(tick);
        update();
    }

    /** The voice started (or is about to): captions go live and follow the audio clock. */
    void beginSpeech() {
        if (live) return;
        live = true;
        lingerUntilMs = 0L;
        stickyHeld = false;
        barDismissed = false;
        lastTickMs = 0L;
        h.ui.removeCallbacks(tick);
        h.ui.post(tick);
    }

    /** Visual-only / silent reply: show the full text right away without waiting for TTS audio. */
    void showSilentReply(String text) {
        if (!enabled() || text == null || text.trim().isEmpty()) return;
        live = false;
        barDismissed = false;
        track.setReplyText(text);
        if (isSticky()) {
            stickyHeld = true;
            lingerUntilMs = 0L;
            h.ui.removeCallbacks(tick);
        } else {
            stickyHeld = false;
            lingerUntilMs = SystemClock.elapsedRealtime() + CaptionTrack.lingerMs(track.text().length());
            h.ui.removeCallbacks(tick);
            h.ui.postDelayed(tick, LINGER_TICK_MS);
        }
        update();
    }

    /** The exact sentence the voice says next, filed under its audio clip. */
    void addSentence(int clip, String text) {
        track.addSentence(clip, text);
    }

    /** The reply as text, for voices that send no sentences of their own. */
    void setReplyText(String text) {
        track.setReplyText(text);
    }

    /** The voice finished: stop following, leave the text up (sticky or timed reading pause). */
    void endSpeech() {
        if (!live) return;
        live = false;
        int chars = track.text().length();
        h.ui.removeCallbacks(tick);
        if (enabled() && chars > 0) {
            if (isSticky()) {
                stickyHeld = true;
                lingerUntilMs = 0L;
            } else {
                stickyHeld = false;
                lingerUntilMs = SystemClock.elapsedRealtime() + CaptionTrack.lingerMs(chars);
                h.ui.postDelayed(tick, LINGER_TICK_MS);
            }
        } else {
            stickyHeld = false;
            lingerUntilMs = 0L;
        }
        update();
    }

    /** The owner moved to another page or dismissed a held caption. */
    void dropLinger() {
        if (live || (!stickyHeld && lingerUntilMs == 0L)) return;
        stickyHeld = false;
        lingerUntilMs = 0L;
        h.ui.removeCallbacks(tick);
        update();
        h.onCaptionsFinished();
    }

    // ---- Surfaces ------------------------------------------------------------

    /**
     * A surface's own caption area. While Jarvis speaks the captions are drawn there.
     *
     * @param staticRaw what the area shows when nothing is being said (STREAM's reply card), or
     *                  null if the area exists only for captions (HOME's panel)
     * @param panel     the HOME panel, so its border and badge track live/finished; else null
     */
    void bindInline(CaptionView.Painter painter, String staticRaw, CaptionView panel) {
        inline = painter;
        inlineStatic = staticRaw;
        inlinePanel = panel;
        update();
        if (!live && inlineStatic == null && lingering()) painter.jumpToEnd();
    }

    void unbindInline() {
        inline = null;
        inlineStatic = null;
        inlinePanel = null;
    }

    /** Surface or overlay changed: move the captions to where they can be seen. */
    void refresh() {
        update();
    }

    /** Caption size or on/off changed in TOOLS: the bar is rebuilt on next use. */
    void onSettingsChanged() {
        if (bar != null) {
            bar.animate().cancel();
            h.removeCaptionBar(bar);
            bar = null;
        }
        barShown = false;
        barInsetPx = -1;
        if (!enabled()) {
            lingerUntilMs = 0L;
            stickyHeld = false;
        } else if (stickyHeld && !isSticky()) {
            stickyHeld = false;
            lingerUntilMs = SystemClock.elapsedRealtime() + 3500L;
            h.ui.removeCallbacks(tick);
            h.ui.postDelayed(tick, LINGER_TICK_MS);
        }
        update();
    }

    private void advanceCursor() {
        long now = SystemClock.elapsedRealtime();
        float dt = lastTickMs == 0L ? 0.05f : Math.min(0.2f, Math.max(0.01f, (now - lastTickMs) / 1000f));
        lastTickMs = now;
        audio.readCaptionClock(clock);
        cursor = track.hasSentences()
                ? track.cursorForClip(clock.clip, clock.clipPlayedMs, clock.clipTotalMs)
                : track.cursorForReply(dt, clock.playedMs, clock.queuedMs,
                        h.isServerTurnDone(), h.isSpeechVoiceActive());
    }

    private void update() {
        boolean active = live || lingering();
        String raw = track.text();
        int cur = live ? cursor : -1;

        if (inline != null) {
            inline.setHighContrast(h.config != null && h.config.isCaptionsHighContrast());
            if (active && (live || inlineStatic == null)) {
                if (raw.isEmpty()) inline.placeholder(WAITING);
                else inline.paint(raw, cur, h.ACCENT);
            } else if (inlineStatic != null) {
                inline.paint(inlineStatic, -1, h.ACCENT);
            }
            if (inlinePanel != null) inlinePanel.setLive(live);
        }

        boolean wantBar = enabled() && active && !raw.isEmpty() && !barDismissed
                && h.captionBarAllowed(inline != null, live);
        if (wantBar) showBar(raw, cur);
        else hideBar();
    }

    private void showBar(String raw, int cur) {
        if (bar == null) {
            bar = CaptionView.bar(h);
            bar.setOnTap(this::onBarTapped);
            bar.setVisibility(View.GONE);
            barInsetPx = -1;
        }
        boolean top = h.captionBarDocksTop();
        int inset = h.captionBarInsetPx(top);
        if (top != barTop || inset != barInsetPx || bar.getParent() == null) {
            barTop = top;
            barInsetPx = inset;
            h.placeCaptionBar(bar, top, inset);
        }
        bar.setLive(live);
        bar.painter().paint(raw, cur, h.ACCENT);
        if (!barShown) {
            barShown = true;
            bar.animate().cancel();
            bar.setAlpha(0f);
            bar.setVisibility(View.VISIBLE);
            bar.animate().alpha(1f).setDuration(120L).start();
        }
        h.keepCaptionBarOnTop(bar);
    }

    private void hideBar() {
        if (!barShown || bar == null) return;
        barShown = false;
        final CaptionView v = bar;
        v.animate().cancel();
        v.animate().alpha(0f).setDuration(160L).withEndAction(() -> {
            if (!barShown) v.setVisibility(View.GONE);
        }).start();
    }

    /** Tap the bar: open the full reply in STREAM, or just get it out of the way of a sheet. */
    private void onBarTapped() {
        h.buzz(VibrationEffect.EFFECT_TICK);
        if (h.heroCovered()) {
            barDismissed = true;
            update();
        } else {
            h.switchToSurface("stream");
        }
    }
}
