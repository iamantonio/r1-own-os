package com.av.r1.home;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Typeface;
import android.os.VibrationEffect;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Surface 5 (TOOLS): 2x2 Quick-Deploy Dock + grouped obsidian/glass System & Settings cards.
 * Preserves every setting and diagnostic action from SysScreen with scannable >=11sp labels.
 */
final class ToolsSysScreen {
    private static final int OBSIDIAN = 0xFF07090D;
    private static final int GLASS = 0xFF11151C;
    private static final int GLASS_HI = 0xFF161C26;
    private static final int BORDER = 0xFF1E2633;
    private static final int IVORY = 0xFFF2F5F9;
    private static final int SLATE = 0xFF8B96A8;
    private static final int EMERALD = 0xFF34D399;
    private static final int CORAL = 0xFFFB7185;

    private ToolsSysScreen() { }

    static View build(final HomeActivity h, int w) {
        ScrollView sv = new ScrollView(h);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        sv.setVerticalFadingEdgeEnabled(true);
        sv.setFadingEdgeLength(h.dp(16));

        LinearLayout col = new LinearLayout(h);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(h.dp(12), h.dp(2), h.dp(18), h.dp(18));

        // ---- 1. 2x2 Quick-Deploy Dock ----
        col.addView(sectionHeader(h, "QUICK DEPLOY"));
        LinearLayout qRow1 = new LinearLayout(h);
        qRow1.setOrientation(LinearLayout.HORIZONTAL);
        qRow1.addView(makeDeployTile(h, "👁", "VISION", "Camera AI", h.ACCENT, () -> h.openVisionOverlay()),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        qRow1.addView(gap(h, 6));
        qRow1.addView(makeDeployTile(h, "⇄", "INTERPRET", "Live translate", IVORY, () -> h.openInterpOverlay()),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(qRow1);

        LinearLayout qRow2 = new LinearLayout(h);
        qRow2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams q2lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        q2lp.topMargin = h.dp(6);
        q2lp.bottomMargin = h.dp(10);
        qRow2.addView(makeDeployTile(h, "●", "LIVE MEMO", "Voice note", CORAL, () -> h.startLockedMemoRecording()),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        qRow2.addView(gap(h, 6));
        qRow2.addView(makeDeployTile(h, "✦", "BRIEFING", "Spoken brief", EMERALD, () -> h.requestBriefingNow()),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(qRow2, q2lp);

        // Full-width Live Transcribe Quick Deploy tile for real-world conversations
        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trLp.bottomMargin = h.dp(10);
        col.addView(makeDeployTile(h, "CC", "LIVE TRANSCRIBE", "Real-world live captions + recap",
                0xFFFFD60A, () -> h.openTranscribeOverlay()), trLp);

        // ---- 2. Connectivity & Telemetry Card ----
        col.addView(sectionHeader(h, "SYSTEM & LINK"));
        LinearLayout sysCard = groupCard(h);

        final int telSlot = (cardInnerPx(h, w) - h.dp(COL_GAP_DP)) / 2 - h.dp(18);
        LinearLayout tRow1 = new LinearLayout(h);
        tRow1.setOrientation(LinearLayout.HORIZONTAL);
        View tailnetTile = makeTelemetryTile(h, "TAILNET",
                h.gwConnected ? "ONLINE" : "OFFLINE",
                h.gwConnected ? h.stripScheme(h.config.getGatewayHttpUrl()) : "TAP TO RECONNECT",
                h.gwConnected ? EMERALD : CORAL, telSlot);
        tailnetTile.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_TICK);
            h.otaStatusMsg = "NUDGING TAILSCALE & RECONNECTING…";
            h.renderHero();
            h.gateway.reconnect();
        });
        tRow1.addView(tailnetTile, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tRow1.addView(gap(h, 6));
        tRow1.addView(makeTelemetryTile(h, "ENGINE", h.shortProviderLabel(),
                h.bridgeOnline ? "MAC READY" : "MAC ASLEEP", IVORY, telSlot),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sysCard.addView(tRow1);

        LinearLayout tRow2 = new LinearLayout(h);
        tRow2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams t2lp = rowLp(h, 6);
        tRow2.addView(makeTelemetryTile(h, "HARDWARE",
                h.hwConnected ? "DAEMON OK" : "OFFLINE",
                "CAM " + h.currentMotorAngle + "° · PTT",
                h.hwConnected ? EMERALD : CORAL, telSlot),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tRow2.addView(gap(h, 6));
        tRow2.addView(makeTelemetryTile(h, "CLIENT", "v" + ConfigStore.APP_VERSION_NAME,
                "Q:" + h.offlineQueue.count()
                        + (h.lastVoiceLatencyMs >= 0 ? " · " + h.lastVoiceLatencyMs + "MS" : ""),
                h.ACCENT, telSlot),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sysCard.addView(tRow2, t2lp);

        // OTA / Gateway, Sync / Timer, Wi-Fi / BT: clean 2-column rows, zero truncation
        final int lw = cardInnerPx(h, w);
        boolean hasOta = h.otaPendingVersion > ConfigStore.APP_VERSION_CODE;
        TextView otaBtn = btn(h,
                hasOta ? ("UPDATE v" + h.otaPendingVersion) : "OTA UPDATE",
                hasOta ? h.ACCENT : GLASS_HI,
                hasOta ? OBSIDIAN : IVORY);
        otaBtn.setOnClickListener(v -> {
            h.otaStatusMsg = "CHECKING OTA…";
            h.renderHero();
            h.gateway.checkAndDownloadOtaAsync((found, msg, path, sha) -> {
                h.otaStatusMsg = msg.toUpperCase();
                h.renderHero();
                if (found && path != null && sha != null && h.hw != null) h.hw.installOta(path, sha);
            });
        });

        TextView gwBtn = btn(h, "GATEWAY", GLASS_HI, IVORY);
        gwBtn.setOnClickListener(v -> {
            h.configUrlIn.setText(h.config.getGatewayHttpUrl());
            h.configTokIn.setText(h.config.getDeviceToken());
            h.configSheet.setVisibility(View.VISIBLE);
        });
        sysCard.addView(pair(h, lw, otaBtn, gwBtn), rowLp(h, 8));

        TextView syncBtn = btn(h, "SYNC QUEUE", GLASS_HI, IVORY);
        syncBtn.setOnClickListener(v -> {
            h.otaStatusMsg = "SYNCING OFFLINE QUEUE…";
            h.renderHero();
            h.gateway.drainOfflineQueueAsync();
        });

        TextView timerBtn = btn(h, "+5 MIN TIMER", GLASS_HI, h.ACCENT);
        timerBtn.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_CLICK);
            h.timerManager.addTimer("tmr_q_" + System.currentTimeMillis(), "Quick 5m",
                    System.currentTimeMillis() + 5 * 60_000L);
            h.showToastHud("5:00 TIMER SET");
            h.renderTopTelemetry();
        });
        sysCard.addView(pair(h, lw, syncBtn, timerBtn), rowLp(h, 6));

        TextView wifiBtn = btn(h, "WI-FI", GLASS_HI, IVORY);
        wifiBtn.setOnClickListener(v -> h.openAndroidSettings(Settings.ACTION_WIFI_SETTINGS));

        TextView btBtn = btn(h, "BT AUDIO", GLASS_HI, IVORY);
        btBtn.setOnClickListener(v -> h.openAndroidSettings(Settings.ACTION_BLUETOOTH_SETTINGS));
        sysCard.addView(pair(h, lw, wifiBtn, btBtn), rowLp(h, 6));

        if (!isEmpty(h.otaStatusMsg)) {
            TextView msgTv = mono(h, h.otaStatusMsg, 10f, h.ACCENT, false);
            msgTv.setPadding(h.dp(2), h.dp(8), 0, 0);
            sysCard.addView(msgTv);
        }
        col.addView(sysCard);

        // ---- 3. Jarvis Core, Voice & Intelligence Card ----
        col.addView(sectionHeader(h, "JARVIS & INTELLIGENCE"));
        LinearLayout aiCard = groupCard(h);

        TextView themeBtn = btn(h, "THEME", GLASS_HI, h.ACCENT);
        themeBtn.setOnClickListener(v -> h.openThemePicker());

        TextView voiceBtn = btn(h, "VOICE", GLASS_HI, h.ACCENT);
        voiceBtn.setOnClickListener(v -> h.openVoicePicker());
        aiCard.addView(pair(h, lw, themeBtn, voiceBtn));

        // Avatar core & outfit. Cycling swaps the avatar in place (renderHero keeps scroll Y).
        TextView avBtn = btn(h, coreLabel(h.config.getAvatarSource()), GLASS_HI, h.ACCENT);
        avBtn.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_TICK);
            String next = nextCore(h.config.getAvatarSource(), h.musePaired);
            h.config.setAvatarSource(next);
            h.showToastHud("CORE · " + next.toUpperCase());
            h.renderHero();
        });

        int outIdx = h.config.getEdisonOutfit();
        String outLab = (outIdx < 0) ? "LOOK: DAILY" : ("LOOK: #" + (outIdx + 1));
        TextView outfitBtn = btn(h, outLab, GLASS_HI, IVORY);
        outfitBtn.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_TICK);
            int cur = h.config.getEdisonOutfit();
            int next = (cur < 0) ? 0 : (cur + 1);
            String[] paletteNames = "plush".equals(h.config.getAvatarSource())
                    ? MusePlush3DView.FLEECE_NAMES
                    : EdisonAvatarView.OUTFIT_NAMES;
            if (next >= paletteNames.length) next = -1;
            h.config.setEdisonOutfit(next);
            String nm = (next < 0) ? "DAILY AUTO" : paletteNames[next];
            h.showToastHud("OUTFIT · " + nm);
            h.renderHero();
        });
        aiCard.addView(pair(h, lw, avBtn, outfitBtn), rowLp(h, 6));

        // Engine (full width: engine names vary in length) / Persona + New Chat
        String engName = isEmpty(h.activeEngine) || "auto".equalsIgnoreCase(h.activeEngine)
                ? "AUTO" : h.activeEngine.toUpperCase();
        TextView engBtn = btn(h, "ENGINE: " + engName, GLASS_HI,
                h.availableEngines.size() > 1 ? h.ACCENT : IVORY);
        engBtn.setOnClickListener(v -> h.cycleActiveEngine());
        aiCard.addView(full(h, lw, engBtn), rowLp(h, 6));

        TextView persBtn = btn(h, "STYLE: " + h.activePersona.toUpperCase(), GLASS_HI, h.ACCENT);
        persBtn.setOnClickListener(v -> h.cycleActivePersona());

        TextView resetBtn = btn(h, "NEW CHAT", GLASS_HI, IVORY);
        resetBtn.setOnClickListener(v -> h.resetConversationSession());
        aiCard.addView(pair(h, lw, persBtn, resetBtn), rowLp(h, 6));

        // Wake word toggle
        aiCard.addView(full(h, lw, wakeWordButton(h)), rowLp(h, 6));
        col.addView(aiCard);

        // ---- 4. Device, Hardware & Trust Card ----
        col.addView(sectionHeader(h, "DEVICE & PRIVACY"));
        LinearLayout hwCard = groupCard(h);

        TextView volDown = btn(h, "VOL −", GLASS_HI, IVORY);
        volDown.setOnClickListener(v -> h.adjustSpeakerVolume(-1));
        TextView volUp = btn(h, "VOL +", GLASS_HI, IVORY);
        volUp.setOnClickListener(v -> h.adjustSpeakerVolume(+1));
        hwCard.addView(pair(h, lw, volDown, volUp));

        TextView brtDown = btn(h, "BRIGHT −", GLASS_HI, IVORY);
        brtDown.setOnClickListener(v -> h.adjustBrightness(-0.18f));
        TextView brtUp = btn(h, "BRIGHT +", GLASS_HI, IVORY);
        brtUp.setOnClickListener(v -> h.adjustBrightness(+0.18f));
        hwCard.addView(pair(h, lw, brtDown, brtUp), rowLp(h, 6));

        boolean dockOn = h.config.isDockModeEnabled();
        TextView dockBtn = btn(h, dockOn ? "DOCK MODE: ON" : "DOCK MODE: OFF", GLASS_HI, dockOn ? EMERALD : SLATE);
        dockBtn.setOnClickListener(v -> {
            h.config.setDockModeEnabled(!h.config.isDockModeEnabled());
            h.buzz(VibrationEffect.EFFECT_TICK);
            h.applyDockAndBrightness();
            h.renderTopTelemetry();
            h.renderHero();
        });
        hwCard.addView(full(h, lw, dockBtn), rowLp(h, 6));

        TextView historyBtn = btn(h, "HISTORY", GLASS_HI, IVORY);
        historyBtn.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_CLICK);
            h.openHistoryPage();
        });
        TextView privacyBtn = btn(h, "PRIVACY", GLASS_HI, IVORY);
        privacyBtn.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_CLICK);
            h.openPrivacyPage();
        });
        hwCard.addView(pair(h, lw, historyBtn, privacyBtn), rowLp(h, 6));
        col.addView(hwCard);

        // ---- 4b. Hearing & Accessibility Card ----
        col.addView(sectionHeader(h, "HEARING & ACCESSIBILITY"));
        LinearLayout a11yCard = groupCard(h);

        boolean ccOn = h.config.isCaptionsEnabled();
        int ccTier = h.config.getCaptionSizeTier();
        String ccLabel = !ccOn ? "CAPTIONS: OFF"
                : (ccTier >= 2 ? "CAPTIONS: XL (25SP)"
                : (ccTier == 1 ? "CAPTIONS: LARGE (21SP)" : "CAPTIONS: ON (17SP)"));
        TextView ccBtn = btn(h, ccLabel, GLASS_HI, ccOn ? EMERALD : SLATE);
        ccBtn.setOnClickListener(v -> h.cycleCaptionSetting());
        a11yCard.addView(full(h, lw, ccBtn));

        boolean stickyOn = h.config.isCaptionsSticky();
        TextView stickyBtn = btn(h, stickyOn ? "STICKY CC: ON" : "STICKY CC: AUTO", GLASS_HI, stickyOn ? EMERALD : SLATE);
        stickyBtn.setOnClickListener(v -> h.toggleStickyCaptions());

        boolean hcOn = h.config.isCaptionsHighContrast();
        TextView hcBtn = btn(h, hcOn ? "CONTRAST: HIGH" : "CONTRAST: STD", GLASS_HI, hcOn ? 0xFFFFD60A : SLATE);
        hcBtn.setOnClickListener(v -> h.toggleHighContrastCaptions());
        a11yCard.addView(pair(h, lw, stickyBtn, hcBtn), rowLp(h, 6));

        String eqProf = h.config.getHearingProfile();
        String eqLabel = "clarity".equals(eqProf) ? "EQ: CLARITY"
                : ("loud".equals(eqProf) ? "EQ: LOUD" : "EQ: STD");
        TextView eqBtn = btn(h, eqLabel, GLASS_HI, "standard".equals(eqProf) ? IVORY : h.ACCENT);
        eqBtn.setOnClickListener(v -> h.cycleHearingProfile());

        float rate = h.config.getSpeechRate();
        String rateLabel = String.format(java.util.Locale.US, "SPEED: %.2f×", rate);
        TextView rateBtn = btn(h, rateLabel, GLASS_HI, Math.abs(rate - 1.0f) > 0.01f ? h.ACCENT : IVORY);
        rateBtn.setOnClickListener(v -> h.cycleSpeechRate());
        a11yCard.addView(pair(h, lw, eqBtn, rateBtn), rowLp(h, 6));

        boolean silentOn = h.config.isSilentMode();
        TextView silentBtn = btn(h, silentOn ? "AUDIO: VISUAL ONLY (MUTED)" : "AUDIO: SPEAKER VOICE",
                GLASS_HI, silentOn ? 0xFFFFD60A : IVORY);
        silentBtn.setOnClickListener(v -> h.toggleSilentMode());
        a11yCard.addView(full(h, lw, silentBtn), rowLp(h, 6));

        boolean strongHap = h.config.isStrongHapticsEnabled();
        TextView hapBtn = btn(h, strongHap ? "HAPTICS: STRONG" : "HAPTICS: STD", GLASS_HI, strongHap ? EMERALD : SLATE);
        hapBtn.setOnClickListener(v -> h.toggleStrongHaptics());

        boolean flashOn = h.config.isFlashAlertsEnabled();
        TextView flashBtn = btn(h, flashOn ? "FLASH: ON" : "FLASH: OFF", GLASS_HI, flashOn ? EMERALD : SLATE);
        flashBtn.setOnClickListener(v -> h.toggleFlashAlerts());
        a11yCard.addView(pair(h, lw, hapBtn, flashBtn), rowLp(h, 6));
        col.addView(a11yCard);

        // ---- 5. Muse Companion, Mirror & Extras Card ----
        col.addView(sectionHeader(h, "COMPANION & EXTRAS"));
        LinearLayout museCard = groupCard(h);

        boolean bleActive = h.museBle != null && h.museBle.isRunning();
        String museBtnLabel = bleActive
                ? "STOP MUSE PAIRING"
                : (h.musePaired ? "MUSE PAIRED · RE-PAIR" : "PAIR META MUSE (BLE)");
        int museFill = bleActive ? CORAL : (h.musePaired ? GLASS_HI : h.ACCENT);
        int museFg = (bleActive || !h.musePaired) ? OBSIDIAN : EMERALD;
        TextView museBtn = btn(h, museBtnLabel, museFill, museFg);
        museBtn.setOnClickListener(v -> {
            if (h.museBle.isRunning()) {
                h.museBle.stop();
                h.gateway.sendMuseBleStop();
                h.musePairStatus = "MUSE PAIRING STOPPED";
                h.renderHero();
                return;
            }
            if (!h.museBle.hasPermissions()) {
                h.requestPermissions(new String[]{
                        Manifest.permission.BLUETOOTH_ADVERTISE,
                        Manifest.permission.BLUETOOTH_CONNECT
                }, 102);
                h.musePairStatus = "ALLOW BLUETOOTH, THEN TAP AGAIN";
                h.renderHero();
                return;
            }
            h.musePairStatus = "STARTING MUSE PAIRING ON VPS…";
            h.renderHero();
            h.gateway.sendMuseBleStart();
        });
        museCard.addView(full(h, lw, museBtn));

        if (h.musePaired) {
            boolean nativeVoice = "muse_native".equals(h.museVoiceMode);
            TextView mvBtn = btn(h, nativeVoice ? "VOICE: MUSE" : "VOICE: 11LABS",
                    GLASS_HI, nativeVoice ? EMERALD : h.ACCENT);
            mvBtn.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_TICK);
                h.museVoiceMode = nativeVoice ? "elevenlabs" : "muse_native";
                h.gateway.sendMuseConfig(h.museVoiceMode, null);
                h.showToastHud(nativeVoice ? "ELEVENLABS VOICE" : "MUSE NATIVE VOICE");
                h.renderHero();
            });
            boolean nativeIn = "native_voice".equals(h.museInputMode);
            TextView miBtn = btn(h, nativeIn ? "INPUT: VOICE" : "INPUT: STT",
                    GLASS_HI, nativeIn ? EMERALD : IVORY);
            miBtn.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_TICK);
                h.museInputMode = nativeIn ? "stt_text" : "native_voice";
                h.gateway.sendMuseConfig(null, h.museInputMode);
                h.showToastHud(nativeIn ? "STT TEXT INPUT" : "MUSE VOICE NOTE INPUT");
                h.renderHero();
            });
            museCard.addView(pair(h, lw, mvBtn, miBtn), rowLp(h, 6));

            boolean inSide = !isEmpty(h.museSessionId);
            TextView sideBtn = btn(h, inSide ? "CHANNEL: SIDE CHAT" : "CHANNEL: MAIN CHAT",
                    GLASS_HI, inSide ? h.ACCENT : IVORY);
            sideBtn.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_TICK);
                h.gateway.sendMuseSideChat(!inSide, "recent");
                h.showToastHud(!inSide ? "OPENING SIDE CHAT…" : "RETURNING TO MAIN CHAT…");
            });
            museCard.addView(full(h, lw, sideBtn), rowLp(h, 6));

            TextView histBtn = btn(h, "SYNC HISTORY", GLASS_HI, IVORY);
            histBtn.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_TICK);
                h.gateway.sendMuseHistorySync(20);
                h.showToastHud("SYNCING MUSE HISTORY…");
            });
            TextView avSyncBtn = btn(h, "SYNC FACE", GLASS_HI, IVORY);
            avSyncBtn.setOnClickListener(v -> {
                h.buzz(VibrationEffect.EFFECT_TICK);
                h.gateway.sendMuseAvatarRefresh();
                h.showToastHud("SYNCING MUSE AVATAR…");
            });
            museCard.addView(pair(h, lw, histBtn, avSyncBtn), rowLp(h, 6));

            TextView voiceCall = btn(h, "VOICE CALL", GLASS_HI, EMERALD);
            voiceCall.setOnClickListener(v -> h.startMuseCall("voice"));
            TextView videoCall = btn(h, "VIDEO CALL", GLASS_HI, h.ACCENT);
            videoCall.setOnClickListener(v -> h.startMuseCall("video"));
            museCard.addView(pair(h, lw, voiceCall, videoCall), rowLp(h, 6));
        }

        // Phone Mirror + Pinball Game, then Direct BLE (full width so its state never truncates)
        TextView mirrorBtn = btn(h, "MIRROR", GLASS_HI, h.ACCENT);
        mirrorBtn.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_CLICK);
            h.openPhoneMirror();
        });

        TextView gameBtn = btn(h, "GAME", GLASS_HI, EMERALD);
        gameBtn.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_CLICK);
            if (h.pinballOverlay != null) {
                h.pinballOverlay.open(new WheelPinballOverlay.Listener() {
                    @Override public void onGameTickHaptic(boolean heavy) {
                        h.buzz(heavy ? VibrationEffect.EFFECT_HEAVY_CLICK : VibrationEffect.EFFECT_TICK);
                        if (h.sound != null) {
                            if (heavy) h.sound.playNotify();
                            else h.sound.playWheelTick();
                        }
                    }
                    @Override public void onClose() { }
                });
            }
        });
        museCard.addView(pair(h, lw, mirrorBtn, gameBtn), rowLp(h, 6));

        boolean directOn = h.directBle != null && h.directBle.isRunning();
        TextView directBleBtn = btn(h,
                directOn ? "DIRECT BLE: ON"
                        : (HomeActivity.DIRECT_BLE_ALLOWED ? "DIRECT BLE: OFF" : "DIRECT BLE: LOCKED"),
                GLASS_HI,
                directOn ? EMERALD : (HomeActivity.DIRECT_BLE_ALLOWED ? IVORY : SLATE));
        directBleBtn.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_TICK);
            if (!h.directBle.isRunning() && !HomeActivity.DIRECT_BLE_ALLOWED) {
                h.musePairStatus = "DIRECT BLE LOCKED: NO PHONE AUTH YET";
                h.renderHero();
                return;
            }
            if (h.directBle.isRunning()) {
                h.directBle.stop();
                h.musePairStatus = "DIRECT BLE STOPPED";
                h.renderHero();
                return;
            }
            if (!h.directBle.hasPermissions()) {
                h.requestPermissions(new String[]{
                        Manifest.permission.BLUETOOTH_ADVERTISE,
                        Manifest.permission.BLUETOOTH_CONNECT
                }, 103);
                h.musePairStatus = "ALLOW BLUETOOTH, THEN TAP AGAIN";
                h.renderHero();
                return;
            }
            h.directBle.setBatteryPercent(h.batteryPct >= 0 ? h.batteryPct : 100);
            h.directBle.start("MuseGadget-R1");
            h.renderHero();
        });
        museCard.addView(full(h, lw, directBleBtn), rowLp(h, 6));

        if (!isEmpty(h.musePairStatus)) {
            TextView mpTv = mono(h, h.musePairStatus, 10f, h.musePaired ? EMERALD : h.ACCENT, true);
            mpTv.setPadding(h.dp(2), h.dp(8), 0, 0);
            museCard.addView(mpTv);
        }
        col.addView(museCard);

        // ---- 6. Installed Apps ----
        col.addView(sectionHeader(h, "INSTALLED APPS (" + h.installedApps.size() + ")"));
        PackageManager pm = h.getPackageManager();
        for (final ResolveInfo ri : h.installedApps) {
            TextView row = new TextView(h);
            row.setText(ri.loadLabel(pm));
            row.setTextColor(IVORY);
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            row.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            row.setMinimumHeight(h.dp(40));
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(h.dp(12), h.dp(9), h.dp(12), h.dp(9));
            row.setBackground(h.rounded(GLASS, BORDER, 10));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = h.dp(5);
            row.setOnClickListener(v -> {
                try {
                    h.startActivity(new Intent(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_LAUNCHER)
                            .setComponent(new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (ActivityNotFoundException ignored) { }
            });
            col.addView(row, lp);
        }

        sv.addView(col);
        return sv;
    }

    private static TextView wakeWordButton(final HomeActivity h) {
        boolean wwOn = h.config.isWakeWordEnabled();
        String phrase = MuseWakeWord.phrase(h);
        TextView wwBtn = btn(h, phrase + (wwOn ? " · WHEN DOCKED" : " · OFF"),
                GLASS_HI, wwOn ? EMERALD : SLATE);
        wwBtn.setOnClickListener(v -> {
            boolean next = !h.config.isWakeWordEnabled();
            h.config.setWakeWordEnabled(next);
            h.buzz(VibrationEffect.EFFECT_TICK);
            h.syncWakeWordState();
            h.showToastHud(next ? "WAKE WORD ON WHEN DOCKED" : "WAKE WORD OFF");
            h.renderHero();
        });
        return wwBtn;
    }

    private static View makeDeployTile(
            final HomeActivity h, String icon, String title, String sub, int accent, final Runnable onTap) {
        LinearLayout tile = new LinearLayout(h);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setBackground(h.rounded(GLASS_HI, BORDER, 12));
        tile.setPadding(h.dp(11), h.dp(10), h.dp(11), h.dp(10));
        tile.setMinimumHeight(h.dp(60));

        TextView head = mono(h, icon + "  " + title, 11f, accent, true);
        head.setSingleLine(true);
        tile.addView(head);

        TextView subTv = new TextView(h);
        subTv.setText(sub);
        subTv.setTextColor(SLATE);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        subTv.setSingleLine(true);
        subTv.setEllipsize(TextUtils.TruncateAt.END);
        subTv.setPadding(0, h.dp(4), 0, 0);
        tile.addView(subTv);

        tile.setOnClickListener(v -> {
            h.buzz(VibrationEffect.EFFECT_CLICK);
            if (onTap != null) onTap.run();
        });
        return tile;
    }

    private static View makeTelemetryTile(
            HomeActivity h, String label, String value, String sub, int valueColor, int slotPx) {
        LinearLayout tile = new LinearLayout(h);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setBackground(h.rounded(GLASS_HI, BORDER, 10));
        tile.setPadding(h.dp(9), h.dp(8), h.dp(9), h.dp(8));

        tile.addView(mono(h, label, 9.5f, SLATE, true));

        TextView v = mono(h, value, 12f, valueColor, true);
        v.setSingleLine(true);
        v.setEllipsize(TextUtils.TruncateAt.END);
        v.setPadding(0, h.dp(3), 0, h.dp(2));
        fitLabel(h, v, slotPx);
        tile.addView(v);

        TextView s = mono(h, sub, 9.5f, SLATE, false);
        s.setSingleLine(true);
        s.setEllipsize(TextUtils.TruncateAt.END); // only long gateway URLs can still need this
        fitLabel(h, s, slotPx);
        tile.addView(s);
        return tile;
    }

    private static LinearLayout groupCard(HomeActivity h) {
        LinearLayout card = new LinearLayout(h);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(h.rounded(GLASS, BORDER, 12));
        card.setPadding(h.dp(9), h.dp(9), h.dp(9), h.dp(9));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = h.dp(10);
        card.setLayoutParams(lp);
        return card;
    }

    private static TextView sectionHeader(HomeActivity h, String text) {
        TextView tv = mono(h, text, 10f, SLATE, true);
        tv.setLetterSpacing(0.14f);
        tv.setPadding(h.dp(2), h.dp(4), 0, h.dp(6));
        return tv;
    }

    private static TextView btn(HomeActivity h, String label, int fill, int fg) {
        TextView tv = mono(h, label, 11f, fg, true);
        tv.setLetterSpacing(0.05f);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setEllipsize(null); // labels are fitted to their slot instead of being cut with "…"
        tv.setMinimumHeight(h.dp(38));
        tv.setPadding(h.dp(BTN_PAD_DP), h.dp(9), h.dp(BTN_PAD_DP), h.dp(9));
        tv.setBackground(h.rounded(fill, fill == GLASS_HI ? BORDER : 0, 10));
        return tv;
    }

    private static final int BTN_PAD_DP = 7;
    private static final int COL_GAP_DP = 6;
    private static final float MIN_LABEL_SP = 8.5f;

    /** Inner content width of a group card: hero width minus column and card padding. */
    private static int cardInnerPx(HomeActivity h, int w) {
        int hero = w > 0 ? w : h.getResources().getDisplayMetrics().widthPixels;
        return hero - h.dp(12 + 18) - h.dp(9 + 9);
    }

    /** Two equal columns; each label is fitted to its half so nothing truncates at 280dpi. */
    private static LinearLayout pair(HomeActivity h, int innerPx, TextView a, TextView b) {
        int slot = (innerPx - h.dp(COL_GAP_DP)) / 2 - h.dp(BTN_PAD_DP * 2);
        fitLabel(h, a, slot);
        fitLabel(h, b, slot);
        LinearLayout row = new LinearLayout(h);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(a, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(gap(h, COL_GAP_DP));
        row.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    /** Full-width button for labels whose value varies (engine, channel, BLE state). */
    private static TextView full(HomeActivity h, int innerPx, TextView a) {
        fitLabel(h, a, innerPx - h.dp(BTN_PAD_DP * 2));
        return a;
    }

    /**
     * Shrinks a single-line label just enough to fit {@code availPx} (never below 8.5sp, then
     * tightens tracking). Deterministic at build time: no re-layout loops, no ellipsis.
     */
    static void fitLabel(HomeActivity h, TextView tv, int slotPx) {
        CharSequence t = tv.getText();
        int availPx = slotPx - 2; // dp rounding + glyph overhang safety
        if (availPx <= 0 || t == null || t.length() == 0) return;
        String s = t.toString();
        float width = tv.getPaint().measureText(s);
        if (width <= availPx) return;
        float minPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, MIN_LABEL_SP,
                h.getResources().getDisplayMetrics());
        float target = Math.max(minPx, (float) Math.floor(tv.getTextSize() * availPx / width * 0.97f));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, target);
        if (tv.getPaint().measureText(s) > availPx) tv.setLetterSpacing(0f);
    }

    private static String coreLabel(String src) {
        if ("plush".equals(src)) return "CORE: PLUSH";
        if ("edison".equals(src)) return "CORE: EDISON";
        if ("muse".equals(src)) return "CORE: MUSE";
        if ("pixel".equals(src)) return "CORE: PIXEL";
        return "CORE: JARVIS";
    }

    /** jarvis → plush → edison → (muse → pixel, only once a Muse is paired) → jarvis. */
    static String nextCore(String cur, boolean musePaired) {
        if ("jarvis".equals(cur)) return "plush";
        if ("plush".equals(cur)) return "edison";
        if ("edison".equals(cur)) return musePaired ? "muse" : "jarvis";
        if ("muse".equals(cur)) return musePaired ? "pixel" : "jarvis";
        return "jarvis";
    }

    private static LinearLayout.LayoutParams rowLp(HomeActivity h, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = h.dp(topDp);
        return lp;
    }

    private static View gap(HomeActivity h, int dp) {
        return new View(h) {{
            setLayoutParams(new LinearLayout.LayoutParams(h.dp(dp), 1));
        }};
    }

    private static TextView mono(HomeActivity h, String text, float sp, int color, boolean bold) {
        TextView tv = new TextView(h);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTypeface(Typeface.MONOSPACE, bold ? Typeface.BOLD : Typeface.NORMAL);
        tv.setLetterSpacing(0.08f);
        return tv;
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }
}
