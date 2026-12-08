package com.av.r1.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Pocket Live Transcribe overlay for real-world conversations:
 * - Hands-free continuous listening with automatic pause-based segmentation (~950 ms silence
 *   or 7.5 s max chunk) streaming straight to the gateway's STT-only "transcribe" mode.
 * - Pure-black, large-print high-contrast scrolling transcript with wheel scroll-back.
 * - Live visual audio meter so you can see when someone is speaking.
 * - One-tap RECAP button to ask Edison for a 2-3 bullet summary of what was just said.
 */
final class TranscribeOverlay extends LinearLayout {
    private static final int PURE_BLACK = 0xFF000000;
    private static final int CARD_BG = 0xFF0D1117;
    private static final int BORDER = 0xFF263040;
    private static final int PURE_WHITE = 0xFFFFFFFF;
    private static final int SLATE = 0xFF94A3B8;
    private static final int EMERALD = 0xFF34D399;
    private static final int CORAL = 0xFFFB7185;
    private static final int YELLOW = 0xFFFFD60A;

    private static final float SPEECH_RMS_THRESHOLD = 0.042f;
    private static final long SILENCE_FLUSH_MS = 950L;
    private static final long MAX_CHUNK_MS = 7500L;
    private static final int MIN_SPEECH_BYTES = (AudioEngine.RECORD_RATE * 2) / 3; // ~0.33s @ 16kHz mono
    private static final int PREROLL_MAX_BYTES = (AudioEngine.RECORD_RATE * 2) / 3; // ~0.33s pre-roll

    private final HomeActivity h;
    private final TextView statusBadge;
    private final MeterBar meterBar;
    private final ScrollView scroll;
    private final TextView transcriptTv;
    private final TextView listenBtn;
    private final TextView recapBtn;
    private final StringBuilder fullTranscript = new StringBuilder();
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm", Locale.US);

    private volatile boolean listening = false;
    private final Object segLock = new Object();
    private final ByteArrayOutputStream preroll = new ByteArrayOutputStream();
    private final ByteArrayOutputStream segPcm = new ByteArrayOutputStream();
    private boolean segHasSpeech = false;
    private long segStartMs = 0L;
    private long lastVoiceMs = 0L;
    private int pendingChunks = 0;

    TranscribeOverlay(HomeActivity h) {
        super(h);
        this.h = h;
        setOrientation(VERTICAL);
        setBackgroundColor(PURE_BLACK);
        setClickable(true);
        setFocusable(true);
        setPadding(h.dp(14), h.dp(10), h.dp(14), h.dp(12));

        // Header
        LinearLayout hdr = new LinearLayout(h);
        hdr.setOrientation(HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        statusBadge = mono(h, "● LIVE TRANSCRIBE", 11f, YELLOW);
        hdr.addView(statusBadge, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView closeBtn = mono(h, "CLOSE ✕", 11f, SLATE);
        closeBtn.setPadding(h.dp(10), h.dp(6), h.dp(4), h.dp(6));
        closeBtn.setOnClickListener(v -> h.closeTranscribeOverlay());
        hdr.addView(closeBtn);
        addView(hdr, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Visual sound level meter
        meterBar = new MeterBar(h);
        LayoutParams mlp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h.dp(6));
        mlp.topMargin = h.dp(6);
        mlp.bottomMargin = h.dp(8);
        addView(meterBar, mlp);

        // Large high-contrast transcript area
        scroll = new ScrollView(h);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setBackground(h.rounded(CARD_BG, BORDER, 12));
        scroll.setPadding(h.dp(12), h.dp(10), h.dp(12), h.dp(10));

        transcriptTv = new TextView(h);
        transcriptTv.setTextColor(PURE_WHITE);
        transcriptTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        transcriptTv.setLineSpacing(h.dp(6), 1f);
        transcriptTv.setIncludeFontPadding(false);
        scroll.addView(transcriptTv, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LayoutParams slp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        slp.bottomMargin = h.dp(10);
        addView(scroll, slp);

        // Action bar: LISTEN/STOP, RECAP, CLEAR
        LinearLayout actions = new LinearLayout(h);
        actions.setOrientation(HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);

        listenBtn = actionBtn(h, "● LISTEN", EMERALD, PURE_BLACK);
        listenBtn.setOnClickListener(v -> toggleListening());
        actions.addView(listenBtn, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f));

        View g1 = new View(h);
        actions.addView(g1, new LayoutParams(h.dp(6), 1));

        recapBtn = actionBtn(h, "RECAP", CARD_BG, YELLOW);
        recapBtn.setOnClickListener(v -> triggerRecap());
        actions.addView(recapBtn, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View g2 = new View(h);
        actions.addView(g2, new LayoutParams(h.dp(6), 1));

        TextView clearBtn = actionBtn(h, "CLEAR", CARD_BG, SLATE);
        clearBtn.setOnClickListener(v -> clearTranscript());
        actions.addView(clearBtn, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f));

        addView(actions, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        refreshTextStyle();
        renderTranscript();
    }

    ScrollView scrollView() {
        return scroll;
    }

    boolean isListening() {
        return listening;
    }

    void onOpen() {
        refreshTextStyle();
        renderTranscript();
        if (!listening) startListening();
    }

    void onClose() {
        stopListening(true);
    }

    void toggleListening() {
        if (listening) {
            stopListening(true);
        } else {
            startListening();
        }
    }

    private void refreshTextStyle() {
        float sp = (h.config != null && h.config.getCaptionSizeTier() >= 2) ? 26f : 23f;
        transcriptTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
    }

    void startListening() {
        if (listening) return;
        if (h.audio.isRecording()) h.audio.stopRecording();
        synchronized (segLock) {
            preroll.reset();
            segPcm.reset();
            segHasSpeech = false;
            segStartMs = 0L;
            lastVoiceMs = 0L;
        }
        listening = true;
        updateControls();
        h.hapticFlash.buzzPttStart();
        h.hapticFlash.setMicBorder(true, EMERALD);
        h.audio.startRecording(this::onMicChunk);
    }

    void stopListening(boolean flushRemaining) {
        if (!listening) return;
        listening = false;
        h.audio.stopRecording();
        h.hapticFlash.buzzPttStop();
        h.hapticFlash.setMicBorder(false, 0);
        meterBar.setLevel(0f);
        if (flushRemaining) {
            byte[] tail = takeSegmentForFlush(true);
            if (tail != null) sendTranscribeSegment(tail);
        } else {
            synchronized (segLock) {
                preroll.reset();
                segPcm.reset();
                segHasSpeech = false;
            }
        }
        updateControls();
    }

    private void onMicChunk(byte[] pcm, int len, float rmsNorm) {
        if (!listening || pcm == null || len <= 0) return;
        h.ui.post(() -> meterBar.setLevel(rmsNorm));

        long now = SystemClock.elapsedRealtime();
        byte[] readyToSend = null;
        synchronized (segLock) {
            if (rmsNorm >= SPEECH_RMS_THRESHOLD) {
                if (!segHasSpeech) {
                    segHasSpeech = true;
                    segStartMs = now;
                    // Prepend rolling pre-roll so the first syllable is preserved
                    byte[] pre = preroll.toByteArray();
                    if (pre.length > 0) segPcm.write(pre, 0, pre.length);
                    preroll.reset();
                }
                lastVoiceMs = now;
                segPcm.write(pcm, 0, len);
            } else if (segHasSpeech) {
                segPcm.write(pcm, 0, len);
                if (now - lastVoiceMs >= SILENCE_FLUSH_MS) {
                    readyToSend = takeSegmentLocked(false);
                }
            } else {
                // Keep a short pre-roll ring buffer while waiting for speech
                if (preroll.size() > PREROLL_MAX_BYTES) {
                    byte[] prev = preroll.toByteArray();
                    preroll.reset();
                    int keep = Math.min(prev.length, PREROLL_MAX_BYTES / 2);
                    preroll.write(prev, prev.length - keep, keep);
                }
                preroll.write(pcm, 0, len);
            }

            if (readyToSend == null && segHasSpeech && (now - segStartMs >= MAX_CHUNK_MS)) {
                readyToSend = takeSegmentLocked(false);
            }
        }

        if (readyToSend != null) {
            sendTranscribeSegment(readyToSend);
        }
    }

    private byte[] takeSegmentForFlush(boolean allowShort) {
        synchronized (segLock) {
            return takeSegmentLocked(allowShort);
        }
    }

    private byte[] takeSegmentLocked(boolean allowShort) {
        if (!segHasSpeech && !allowShort) return null;
        byte[] data = segPcm.toByteArray();
        segPcm.reset();
        segHasSpeech = false;
        segStartMs = 0L;
        lastVoiceMs = 0L;
        if (data.length < MIN_SPEECH_BYTES) return null;
        return data;
    }

    private void sendTranscribeSegment(byte[] pcm) {
        if (h.gateway == null || !h.gateway.isConnected()) {
            h.ui.post(() -> statusBadge.setText("● OFFLINE · WAITING FOR GATEWAY"));
            return;
        }
        String tid = "tr_" + System.currentTimeMillis() + "_" + (int) (Math.random() * 1000);
        h.ui.post(() -> {
            pendingChunks++;
            updateControls();
        });
        h.gateway.sendTurnStart(tid, "transcribe", AudioEngine.RECORD_RATE, false, null, null);
        // Send in 8 KB chunks to keep WS frames small and responsive
        int seq = 0;
        for (int off = 0; off < pcm.length; off += 8192) {
            int n = Math.min(8192, pcm.length - off);
            byte[] slice = new byte[n];
            System.arraycopy(pcm, off, slice, 0, n);
            h.gateway.sendAudioChunk(tid, seq++, slice, n);
        }
        h.gateway.sendTurnEnd(tid, null);
    }

    void appendTranscript(String text) {
        if (pendingChunks > 0) pendingChunks--;
        String clean = text == null ? "" : text.trim();
        if (!clean.isEmpty()) {
            if (fullTranscript.length() > 0) fullTranscript.append("\n\n");
            fullTranscript.append("[").append(timeFmt.format(new Date())).append("] ").append(clean);
            // Keep rolling transcript bounded to ~12k chars
            if (fullTranscript.length() > 12000) {
                fullTranscript.delete(0, fullTranscript.length() - 10000);
            }
            h.hapticFlash.flashOnce(EMERALD);
            renderTranscript();
        }
        updateControls();
    }

    void onSegmentDone() {
        if (pendingChunks > 0) pendingChunks--;
        updateControls();
    }

    private void clearTranscript() {
        fullTranscript.setLength(0);
        h.hapticFlash.buzzPttStop();
        renderTranscript();
    }

    private void triggerRecap() {
        String text = fullTranscript.toString().trim();
        if (text.isEmpty()) {
            h.showToastHud("NOTHING TO RECAP YET");
            return;
        }
        if (text.length() > 1800) {
            text = text.substring(text.length() - 1800);
        }
        stopListening(false);
        h.closeTranscribeOverlay();
        h.submitTextPromptToAsk("Summarize what was just said in 2–3 short, clear bullet points:\n\n" + text);
    }

    private void renderTranscript() {
        if (fullTranscript.length() == 0) {
            transcriptTv.setTextColor(SLATE);
            transcriptTv.setText("Point the R1 toward whoever is speaking.\n\nWords will appear here automatically in large high-contrast text.");
        } else {
            transcriptTv.setTextColor(PURE_WHITE);
            transcriptTv.setText(fullTranscript.toString());
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void updateControls() {
        if (listening) {
            statusBadge.setText(pendingChunks > 0 ? "● LISTENING · TRANSCRIBING…" : "● LISTENING LIVE");
            statusBadge.setTextColor(EMERALD);
            listenBtn.setText("■ STOP");
            listenBtn.setBackground(h.rounded(CORAL, CORAL, 10));
            listenBtn.setTextColor(PURE_BLACK);
        } else {
            statusBadge.setText(pendingChunks > 0 ? "● FINISHING TRANSCRIPT…" : "● PAUSED");
            statusBadge.setTextColor(YELLOW);
            listenBtn.setText("● LISTEN");
            listenBtn.setBackground(h.rounded(EMERALD, EMERALD, 10));
            listenBtn.setTextColor(PURE_BLACK);
        }
    }

    private static TextView mono(Context ctx, String text, float sp, int color) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setLetterSpacing(0.08f);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        return tv;
    }

    private TextView actionBtn(HomeActivity h, String label, int bg, int fg) {
        TextView tv = new TextView(h);
        tv.setText(label);
        tv.setTextColor(fg);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(h.dp(8), h.dp(11), h.dp(8), h.dp(11));
        tv.setBackground(h.rounded(bg, bg == CARD_BG ? BORDER : bg, 10));
        return tv;
    }

    /** Crisp live audio meter bar showing ambient speech activity visually. */
    private static final class MeterBar extends View {
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private float level = 0f;

        MeterBar(Context ctx) {
            super(ctx);
            trackPaint.setColor(0xFF1A2230);
            fillPaint.setColor(EMERALD);
        }

        void setLevel(float rmsNorm) {
            float clamped = Math.max(0f, Math.min(1f, rmsNorm * 2.6f));
            level = level * 0.45f + clamped * 0.55f;
            fillPaint.setColor(rmsNorm >= SPEECH_RMS_THRESHOLD ? EMERALD : 0xFF475569);
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float rad = h * 0.5f;
            r.set(0, 0, w, h);
            c.drawRoundRect(r, rad, rad, trackPaint);
            if (level > 0.01f) {
                r.set(0, 0, Math.max(h, w * level), h);
                c.drawRoundRect(r, rad, rad, fillPaint);
            }
        }
    }
}
