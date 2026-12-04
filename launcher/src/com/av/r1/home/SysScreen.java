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
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * The SYS mode screen: status tiles, settings, Muse and device controls.
 * Built fresh on each render; reads and writes the activity's state through {@code host}.
 */
final class SysScreen {
    private final HomeActivity host;

    SysScreen(HomeActivity host) {
        this.host = host;
    }

    /** Dock wake-word toggle (off by default); the label names the active phrase. */
    private TextView wakeWordButton() {
        boolean wwOn = host.config.isWakeWordEnabled();
        String phrase = MuseWakeWord.phrase(host);
        TextView wwBtn = host.makeActionBtn(phrase + (wwOn ? ": DOCK" : ": OFF"),
                HomeActivity.SURFACE, wwOn ? HomeActivity.OK_GREEN : HomeActivity.DIM);
        wwBtn.setOnClickListener(v -> {
            boolean next = !host.config.isWakeWordEnabled();
            host.config.setWakeWordEnabled(next);
            host.buzz(VibrationEffect.EFFECT_TICK);
            host.syncWakeWordState();
            host.showToastHud(next ? "WAKE WORD ON WHEN DOCKED" : "WAKE WORD OFF");
            host.renderHero();
        });
        return wwBtn;
    }

    View build() {
        ScrollView sv = new ScrollView(host);
        sv.setVerticalScrollBarEnabled(false);
        host.activeScrollView = sv;

        LinearLayout col = new LinearLayout(host);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(host.dp(16), host.dp(4), host.dp(24), host.dp(18));

        // 2x2 Hardware Instrument Telemetry Grid
        LinearLayout row1 = new LinearLayout(host);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        View tailnetTile = makeTelemetryTile("TAILNET", host.gwConnected ? "ONLINE" : "OFFLINE",
                host.gwConnected ? host.stripScheme(host.config.getGatewayHttpUrl()) : "TAP TO RECONNECT",
                host.gwConnected ? HomeActivity.OK_GREEN : HomeActivity.REC_CORAL);
        tailnetTile.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_TICK);
            host.otaStatusMsg = "NUDGING TAILSCALE & RECONNECTING…";
            host.renderHero();
            host.gateway.reconnect();
        });
        row1.addView(tailnetTile,
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row1.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
        row1.addView(makeTelemetryTile("ENGINE", host.shortProviderLabel(),
                host.bridgeOnline ? "MAC READY" : "MAC ASLEEP", HomeActivity.FG),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(row1);

        LinearLayout row2 = new LinearLayout(host);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r2lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r2lp.topMargin = host.dp(6);
        row2.addView(makeTelemetryTile("HARDWARE", host.hwConnected ? "DAEMON OK" : "OFFLINE",
                "CAM " + host.currentMotorAngle + "° · PTT", host.hwConnected ? HomeActivity.OK_GREEN : HomeActivity.REC_CORAL),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row2.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
        row2.addView(makeTelemetryTile("CLIENT", "v" + ConfigStore.APP_VERSION_NAME,
                "QUEUE " + host.offlineQueue.count() + " · #" + ConfigStore.APP_VERSION_CODE
                        + (host.lastVoiceLatencyMs >= 0 ? " · " + host.lastVoiceLatencyMs + "MS" : ""), host.ACCENT),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(row2, r2lp);

        // Action row
        LinearLayout actions = new LinearLayout(host);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.topMargin = host.dp(10);

        TextView otaBtn = host.makeActionBtn(
                host.otaPendingVersion > ConfigStore.APP_VERSION_CODE ? "UPDATE v" + host.otaPendingVersion : "OTA CHECK",
                host.otaPendingVersion > ConfigStore.APP_VERSION_CODE ? host.ACCENT : HomeActivity.SURFACE,
                host.otaPendingVersion > ConfigStore.APP_VERSION_CODE ? HomeActivity.BG : HomeActivity.FG);
        otaBtn.setOnClickListener(v -> {
            host.otaStatusMsg = "CHECKING OTA…";
            host.renderHero();
            host.gateway.checkAndDownloadOtaAsync((found, msg, path, sha) -> {
                host.otaStatusMsg = msg.toUpperCase();
                host.renderHero();
                if (found && path != null && sha != null && host.hw != null) host.hw.installOta(path, sha);
            });
        });

        TextView gwBtn = host.makeActionBtn("GATEWAY", HomeActivity.SURFACE, HomeActivity.FG);
        gwBtn.setOnClickListener(v -> {
            host.configUrlIn.setText(host.config.getGatewayHttpUrl());
            host.configTokIn.setText(host.config.getDeviceToken());
            host.configSheet.setVisibility(View.VISIBLE);
        });

        TextView syncBtn = host.makeActionBtn("SYNC", HomeActivity.SURFACE, HomeActivity.FG);
        syncBtn.setOnClickListener(v -> {
            host.otaStatusMsg = "SYNCING OFFLINE QUEUE…";
            host.renderHero();
            host.gateway.drainOfflineQueueAsync();
        });

        actions.addView(otaBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
        actions.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
        actions.addView(gwBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        actions.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
        actions.addView(syncBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f));
        col.addView(actions, alp);

        // Style / Voice / Brief / Volume row ("Your screen, your style")
        LinearLayout audioRow = new LinearLayout(host);
        audioRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams arlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arlp.topMargin = host.dp(6);

        TextView themeBtn = host.makeActionBtn("THEME", HomeActivity.SURFACE, host.ACCENT);
        themeBtn.setOnClickListener(v -> host.openThemePicker());

        TextView voiceBtn = host.makeActionBtn("VOICE", HomeActivity.SURFACE, host.ACCENT);
        voiceBtn.setOnClickListener(v -> host.openVoicePicker());

        TextView briefBtn = host.makeActionBtn("BRIEF", HomeActivity.SURFACE, HomeActivity.FG);
        briefBtn.setOnClickListener(v -> host.requestLiveBrief("manual"));

        audioRow.addView(themeBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        audioRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(5), 1));
        audioRow.addView(voiceBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        audioRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(5), 1));
        audioRow.addView(briefBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        col.addView(audioRow, arlp);

        // Trust row: what was approved, and what left the device today.
        LinearLayout trustRow = new LinearLayout(host);
        trustRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trlp.topMargin = host.dp(6);
        TextView historyBtn = host.makeActionBtn("HISTORY", HomeActivity.SURFACE, HomeActivity.FG);
        historyBtn.setOnClickListener(v -> { host.buzz(VibrationEffect.EFFECT_CLICK); host.openHistoryPage(); });
        TextView privacyBtn = host.makeActionBtn("PRIVACY", HomeActivity.SURFACE, HomeActivity.FG);
        privacyBtn.setOnClickListener(v -> { host.buzz(VibrationEffect.EFFECT_CLICK); host.openPrivacyPage(); });
        trustRow.addView(historyBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        trustRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(5), 1));
        trustRow.addView(privacyBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(trustRow, trlp);

        // Speaker volume row
        LinearLayout volRow = new LinearLayout(host);
        volRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams vrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vrlp.topMargin = host.dp(6);

        TextView volDown = host.makeActionBtn("VOL −", HomeActivity.SURFACE, HomeActivity.FG);
        volDown.setOnClickListener(v -> host.adjustSpeakerVolume(-1));

        TextView volUp = host.makeActionBtn("VOL +", HomeActivity.SURFACE, HomeActivity.FG);
        volUp.setOnClickListener(v -> host.adjustSpeakerVolume(+1));

        volRow.addView(volDown, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        volRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
        volRow.addView(volUp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(volRow, vrlp);

        // Engine switcher + New Chat row (Phase 2)
        LinearLayout brainRow = new LinearLayout(host);
        brainRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams brlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brlp.topMargin = host.dp(6);

        TextView engBtn = host.makeActionBtn("ENG: " + host.activeEngine.toUpperCase(), HomeActivity.SURFACE,
                host.availableEngines.size() > 1 ? host.ACCENT : HomeActivity.FG_SOFT);
        engBtn.setOnClickListener(v -> host.cycleActiveEngine());

        TextView persBtn = host.makeActionBtn("STYLE: " + host.activePersona.toUpperCase(), HomeActivity.SURFACE, host.ACCENT);
        persBtn.setOnClickListener(v -> host.cycleActivePersona());

        TextView resetBtn = host.makeActionBtn("NEW", HomeActivity.SURFACE, HomeActivity.FG);
        resetBtn.setOnClickListener(v -> host.resetConversationSession());

        brainRow.addView(engBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f));
        brainRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(5), 1));
        brainRow.addView(persBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f));
        brainRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(5), 1));
        brainRow.addView(resetBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.65f));
        col.addView(brainRow, brlp);

        // Hardware ergonomics row: Brightness + Desk Dock Mode (Phase 4)
        LinearLayout hwRow = new LinearLayout(host);
        hwRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams hrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hrlp.topMargin = host.dp(6);

        TextView brtDown = host.makeActionBtn("BRT −", HomeActivity.SURFACE, HomeActivity.FG);
        brtDown.setOnClickListener(v -> host.adjustBrightness(-0.18f));

        TextView brtUp = host.makeActionBtn("BRT +", HomeActivity.SURFACE, HomeActivity.FG);
        brtUp.setOnClickListener(v -> host.adjustBrightness(+0.18f));

        boolean dockOn = host.config.isDockModeEnabled();
        TextView dockBtn = host.makeActionBtn(dockOn ? "DOCK: ON" : "DOCK: OFF",
                HomeActivity.SURFACE, dockOn ? HomeActivity.OK_GREEN : HomeActivity.DIM);
        dockBtn.setOnClickListener(v -> {
            host.config.setDockModeEnabled(!host.config.isDockModeEnabled());
            host.buzz(VibrationEffect.EFFECT_TICK);
            host.applyDockAndBrightness();
            host.renderTopTelemetry();
            host.renderHero();
        });

        hwRow.addView(brtDown, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        hwRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
        hwRow.addView(brtUp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        hwRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
        hwRow.addView(dockBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
        col.addView(hwRow, hrlp);

        // Quick Radio shortcuts: Wi-Fi + Bluetooth Audio (Phase 4)
        LinearLayout radioRow = new LinearLayout(host);
        radioRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rrlp.topMargin = host.dp(6);

        TextView wifiBtn = host.makeActionBtn("WI-FI", HomeActivity.SURFACE, HomeActivity.FG);
        wifiBtn.setOnClickListener(v -> host.openAndroidSettings(Settings.ACTION_WIFI_SETTINGS));

        TextView btBtn = host.makeActionBtn("BT AUDIO", HomeActivity.SURFACE, HomeActivity.FG);
        btBtn.setOnClickListener(v -> host.openAndroidSettings(Settings.ACTION_BLUETOOTH_SETTINGS));

        TextView timerBtn = host.makeActionBtn("+5M TMR", HomeActivity.SURFACE, host.ACCENT);
        timerBtn.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_CLICK);
            host.timerManager.addTimer("tmr_q_" + System.currentTimeMillis(), "Quick 5m",
                    System.currentTimeMillis() + 5 * 60_000L);
            host.showToastHud("5:00 TIMER SET");
            host.renderTopTelemetry();
        });

        radioRow.addView(wifiBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        radioRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
        radioRow.addView(btBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f));
        radioRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
        radioRow.addView(timerBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(radioRow, rrlp);

        // Meta Muse BLE Pairing control
        boolean bleActive = host.museBle != null && host.museBle.isRunning();
        String museBtnLabel = bleActive
                ? "STOP MUSE PAIRING"
                : (host.musePaired ? "META MUSE PAIRED · RE-PAIR" : "PAIR META MUSE (BLE)");
        int museFill = bleActive ? HomeActivity.REC_CORAL : (host.musePaired ? HomeActivity.SURFACE : host.ACCENT);
        int museFg = (bleActive || !host.musePaired) ? HomeActivity.BG : HomeActivity.OK_GREEN;
        TextView museBtn = host.makeActionBtn(museBtnLabel, museFill, museFg);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = host.dp(8);
        museBtn.setOnClickListener(v -> {
            if (host.museBle.isRunning()) {
                host.museBle.stop();
                host.gateway.sendMuseBleStop();
                host.musePairStatus = "MUSE PAIRING STOPPED";
                host.renderHero();
                return;
            }
            if (!host.museBle.hasPermissions()) {
                host.requestPermissions(new String[]{
                        Manifest.permission.BLUETOOTH_ADVERTISE,
                        Manifest.permission.BLUETOOTH_CONNECT
                }, 102);
                host.musePairStatus = "ALLOW BLUETOOTH, THEN TAP AGAIN";
                host.renderHero();
                return;
            }
            host.musePairStatus = "STARTING MUSE PAIRING ON VPS…";
            host.renderHero();
            host.gateway.sendMuseBleStart();
        });
        col.addView(museBtn, mlp);

        if (host.musePaired) {
            LinearLayout museOptRow = new LinearLayout(host);
            museOptRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams molp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            molp.topMargin = host.dp(6);

            boolean nativeVoice = "muse_native".equals(host.museVoiceMode);
            TextView mvBtn = host.makeActionBtn(
                    nativeVoice ? "VOICE: MUSE" : "VOICE: 11LABS",
                    HomeActivity.SURFACE,
                    nativeVoice ? HomeActivity.OK_GREEN : host.ACCENT);
            mvBtn.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_TICK);
                host.museVoiceMode = nativeVoice ? "elevenlabs" : "muse_native";
                host.gateway.sendMuseConfig(host.museVoiceMode, null);
                host.showToastHud(nativeVoice ? "ELEVENLABS VOICE" : "MUSE NATIVE VOICE");
                host.renderHero();
            });

            boolean nativeIn = "native_voice".equals(host.museInputMode);
            TextView miBtn = host.makeActionBtn(
                    nativeIn ? "IN: VOICE NOTE" : "IN: STT TEXT",
                    HomeActivity.SURFACE,
                    nativeIn ? HomeActivity.OK_GREEN : HomeActivity.FG);
            miBtn.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_TICK);
                host.museInputMode = nativeIn ? "stt_text" : "native_voice";
                host.gateway.sendMuseConfig(null, host.museInputMode);
                host.showToastHud(nativeIn ? "STT TEXT INPUT" : "MUSE VOICE NOTE INPUT");
                host.renderHero();
            });

            museOptRow.addView(mvBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            museOptRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
            museOptRow.addView(miBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            col.addView(museOptRow, molp);

            // Muse Side Chat + Sync History + Refresh Avatar row
            LinearLayout museToolsRow = new LinearLayout(host);
            museToolsRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams mtlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mtlp.topMargin = host.dp(6);

            boolean inSide = !host.museSessionId.isEmpty();
            TextView sideBtn = host.makeActionBtn(inSide ? "CHAT: SIDE" : "CHAT: MAIN",
                    HomeActivity.SURFACE, inSide ? host.ACCENT : HomeActivity.FG);
            sideBtn.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_TICK);
                host.gateway.sendMuseSideChat(!inSide, "recent");
                host.showToastHud(!inSide ? "OPENING SIDE CHAT…" : "RETURNING TO MAIN CHAT…");
            });

            TextView histBtn = host.makeActionBtn("SYNC HIST", HomeActivity.SURFACE, HomeActivity.FG);
            histBtn.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_TICK);
                host.gateway.sendMuseHistorySync(20);
                host.showToastHud("SYNCING MUSE HISTORY…");
            });

            TextView avSyncBtn = host.makeActionBtn("SYNC FACE", HomeActivity.SURFACE, HomeActivity.FG);
            avSyncBtn.setOnClickListener(v -> {
                host.buzz(VibrationEffect.EFFECT_TICK);
                host.gateway.sendMuseAvatarRefresh();
                host.showToastHud("SYNCING MUSE AVATAR…");
            });

            museToolsRow.addView(sideBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f));
            museToolsRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(5), 1));
            museToolsRow.addView(histBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            museToolsRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(5), 1));
            museToolsRow.addView(avSyncBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            col.addView(museToolsRow, mtlp);

            // Opt-in Dock / Desk Mode wake-word toggle (OFF by default) + Live Call shortcuts
            LinearLayout museCallRow = new LinearLayout(host);
            museCallRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams mclp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mclp.topMargin = host.dp(6);

            TextView wwBtn = wakeWordButton();

            TextView liveVoiceBtn = host.makeActionBtn("VOICE CALL", HomeActivity.SURFACE, HomeActivity.OK_GREEN);
            liveVoiceBtn.setOnClickListener(v -> host.startMuseCall("voice"));

            TextView liveVidBtn = host.makeActionBtn("VIDEO CALL", HomeActivity.SURFACE, host.ACCENT);
            liveVidBtn.setOnClickListener(v -> host.startMuseCall("video"));

            museCallRow.addView(wwBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f));
            museCallRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(5), 1));
            museCallRow.addView(liveVoiceBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
            museCallRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(5), 1));
            museCallRow.addView(liveVidBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
            col.addView(museCallRow, mclp);
        } else {
            // Without a Muse the wake word starts an ordinary ASK turn.
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            wlp.topMargin = host.dp(6);
            col.addView(wakeWordButton(), wlp);
        }

        // Companion Delight Row: Avatar Mode + Daily Outfit + Scroll-Wheel Breaker Mini-Game
        LinearLayout delightRow = new LinearLayout(host);
        delightRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = host.dp(8);

        String avSrc = host.config.getAvatarSource();
        String avLab = "plush".equals(avSrc) ? "FACE: PLUSH"
                : ("muse".equals(avSrc) ? "FACE: MUSE"
                : ("pixel".equals(avSrc) ? "FACE: PIXEL" : "FACE: 3D"));
        TextView avBtn = host.makeActionBtn(avLab, HomeActivity.SURFACE, host.ACCENT);
        avBtn.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_TICK);
            String cur = host.config.getAvatarSource();
            String next = "plush".equals(cur) ? "edison"
                    : ("edison".equals(cur) ? "muse"
                    : ("muse".equals(cur) ? "pixel" : "plush"));
            host.config.setAvatarSource(next);
            host.showToastHud("AVATAR · " + next.toUpperCase());
            host.renderHero();
        });

        int outIdx = host.config.getEdisonOutfit();
        String outLab = (outIdx < 0) ? "LOOK: DAILY" : ("LOOK: #" + (outIdx + 1));
        TextView outfitBtn = host.makeActionBtn(outLab, HomeActivity.SURFACE, HomeActivity.FG);
        outfitBtn.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_TICK);
            int cur = host.config.getEdisonOutfit();
            int next = (cur < 0) ? 0 : (cur + 1);
            String[] paletteNames = "plush".equals(host.config.getAvatarSource())
                    ? MusePlush3DView.FLEECE_NAMES
                    : EdisonAvatarView.OUTFIT_NAMES;
            if (next >= paletteNames.length) next = -1;
            host.config.setEdisonOutfit(next);
            String nm = (next < 0) ? "DAILY AUTO" : paletteNames[next];
            host.showToastHud("OUTFIT · " + nm);
            host.renderHero();
        });

        TextView gameBtn = host.makeActionBtn("PLAY GAME", HomeActivity.SURFACE, HomeActivity.OK_GREEN);
        gameBtn.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_CLICK);
            if (host.pinballOverlay != null) {
                host.pinballOverlay.open(new WheelPinballOverlay.Listener() {
                    @Override public void onGameTickHaptic(boolean heavy) {
                        host.buzz(heavy ? VibrationEffect.EFFECT_HEAVY_CLICK : VibrationEffect.EFFECT_TICK);
                        if (host.sound != null) {
                            if (heavy) host.sound.playNotify();
                            else host.sound.playWheelTick();
                        }
                    }
                    @Override public void onClose() { }
                });
            }
        });

        delightRow.addView(avBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f));
        delightRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(5), 1));
        delightRow.addView(outfitBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f));
        delightRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(5), 1));
        delightRow.addView(gameBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(delightRow, dlp);

        // Direct Off-Wi-Fi Muse BLE & Wi-Fi Phone Mirror row (Phase 4)
        LinearLayout mirrorRow = new LinearLayout(host);
        mirrorRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams mrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mrlp.topMargin = host.dp(6);

        TextView mirrorBtn = host.makeActionBtn("PHONE MIRROR", HomeActivity.SURFACE, host.ACCENT);
        mirrorBtn.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_CLICK);
            host.openPhoneMirror();
        });

        boolean directOn = host.directBle != null && host.directBle.isRunning();
        TextView directBleBtn = host.makeActionBtn(directOn ? "DIRECT BLE: ON"
                        : (HomeActivity.DIRECT_BLE_ALLOWED ? "DIRECT BLE: OFF" : "DIRECT BLE: LOCKED"),
                HomeActivity.SURFACE, directOn ? HomeActivity.OK_GREEN : (HomeActivity.DIRECT_BLE_ALLOWED ? HomeActivity.FG : HomeActivity.DIM));
        directBleBtn.setOnClickListener(v -> {
            host.buzz(VibrationEffect.EFFECT_TICK);
            if (!host.directBle.isRunning() && !HomeActivity.DIRECT_BLE_ALLOWED) {
                host.musePairStatus = "DIRECT BLE LOCKED: NO PHONE AUTH YET";
                host.renderHero();
                return;
            }
            if (host.directBle.isRunning()) {
                host.directBle.stop();
                host.musePairStatus = "DIRECT BLE STOPPED";
                host.renderHero();
                return;
            }
            if (!host.directBle.hasPermissions()) {
                host.requestPermissions(new String[]{
                        Manifest.permission.BLUETOOTH_ADVERTISE,
                        Manifest.permission.BLUETOOTH_CONNECT
                }, 103);
                host.musePairStatus = "ALLOW BLUETOOTH, THEN TAP AGAIN";
                host.renderHero();
                return;
            }
            host.directBle.setBatteryPercent(host.batteryPct >= 0 ? host.batteryPct : 100);
            host.directBle.start("MuseGadget-R1");
            host.renderHero();
        });

        mirrorRow.addView(mirrorBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mirrorRow.addView(new View(host), new LinearLayout.LayoutParams(host.dp(6), 1));
        mirrorRow.addView(directBleBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(mirrorRow, mrlp);

        if (!host.musePairStatus.isEmpty()) {
            TextView mpTv = new TextView(host);
            mpTv.setText(host.musePairStatus);
            mpTv.setTextColor(host.musePaired ? HomeActivity.OK_GREEN : host.ACCENT);
            mpTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            mpTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            mpTv.setPadding(host.dp(2), host.dp(6), 0, 0);
            col.addView(mpTv);
        }

        if (!host.otaStatusMsg.isEmpty()) {
            TextView msgTv = new TextView(host);
            msgTv.setText(host.otaStatusMsg);
            msgTv.setTextColor(host.ACCENT);
            msgTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            msgTv.setTypeface(Typeface.MONOSPACE);
            msgTv.setPadding(host.dp(2), host.dp(8), 0, 0);
            col.addView(msgTv);
        }

        // Dynamic Apps section
        TextView hdr = new TextView(host);
        hdr.setText("APPS (" + host.installedApps.size() + ")");
        hdr.setTextColor(HomeActivity.DIM);
        hdr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        hdr.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        hdr.setLetterSpacing(0.14f);
        hdr.setPadding(host.dp(2), host.dp(14), 0, host.dp(6));
        col.addView(hdr);

        PackageManager pm = host.getPackageManager();
        for (final ResolveInfo ri : host.installedApps) {
            TextView row = new TextView(host);
            row.setText(ri.loadLabel(pm));
            row.setTextColor(HomeActivity.FG);
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            row.setPadding(host.dp(12), host.dp(10), host.dp(12), host.dp(10));
            row.setBackground(host.rounded(HomeActivity.SURFACE, HomeActivity.BORDER, 8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = host.dp(5);
            row.setOnClickListener(v -> {
                try {
                    host.startActivity(new Intent(Intent.ACTION_MAIN)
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

    private View makeTelemetryTile(String label, String value, String sub, int valueColor) {
        LinearLayout tile = new LinearLayout(host);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setBackground(host.rounded(HomeActivity.SURFACE, HomeActivity.BORDER, 10));
        tile.setPadding(host.dp(10), host.dp(9), host.dp(10), host.dp(9));

        TextView l = new TextView(host);
        l.setText(label);
        l.setTextColor(HomeActivity.DIM);
        l.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        l.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        l.setLetterSpacing(0.14f);

        TextView v = new TextView(host);
        v.setText(value);
        v.setTextColor(valueColor);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        v.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        v.setSingleLine(true);
        v.setEllipsize(TextUtils.TruncateAt.END);
        v.setPadding(0, host.dp(4), 0, host.dp(2));

        TextView s = new TextView(host);
        s.setText(sub);
        s.setTextColor(HomeActivity.DIM);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        s.setTypeface(Typeface.MONOSPACE);
        s.setSingleLine(true);
        s.setEllipsize(TextUtils.TruncateAt.END);

        tile.addView(l);
        tile.addView(v);
        tile.addView(s);
        return tile;
    }
}
