package com.av.r1.home;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioManager;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Rabbit R1 Personal AI Pocket Instrument (`com.av.r1.home` v0.3.0).
 *
 * Full-bleed 480x640 edge-to-edge immersive hardware UI:
 * - Zero Android status/navigation chrome; 100% screen utilization.
 * - Right-edge hardware-synchronized WheelDialView replaces horizontal phone tab bars.
 * - Five single-intent hero Modes: 01 ASK, 02 SEE (full-bleed optical rangefinder),
 *   03 MEMO (pocket tape recorder + Rolodex), 04 AGENT (mission control + dark PIN pad),
 *   05 SYS (2x2 telemetry grid + OTA + dynamic apps).
 */
public class HomeActivity extends Activity implements
        HwDaemonClient.Listener,
        GatewayClient.Listener,
        MuseBleServer.Listener,
        TimerManager.Listener,
        SensorEventListener {

    // Palette — Obsidian + Warm Paper + Instrument Amber
    private static final int BG = 0xFF08080A;
    private static final int SURFACE = 0xFF131216;
    private static final int SURFACE_HI = 0xFF1C1B20;
    private static final int BORDER = 0xFF252320;
    private static final int FG = 0xFFF3EFE6;
    private static final int FG_SOFT = 0xFFB8B2A6;
    private static final int DIM = 0xFF6F6A62;
    private int ACCENT = 0xFFE8A838;
    private int ACCENT_SOFT = 0xFFFCE9C5;
    private int ACCENT_DEEP = 0xFF2B1F0B;
    private static final int OK_GREEN = 0xFF3E9B6C;
    private static final int REC_CORAL = 0xFFE05A47;

    private static final String[] MODES = { "ask", "see", "memo", "agents", "interp", "sys" };
    private static final String[] MODE_NUMS = { "01", "02", "03", "04", "05", "06" };
    private static final String[] MODE_NAMES = { "ASK", "SEE", "MEMO", "AGENT", "TRANS", "SYS" };
    private static final String[] INTERP_LANGS = {
            "Spanish", "French", "Japanese", "German", "Italian", "Chinese", "Portuguese", "Korean"
    };
    private static final String[] PERSONAS = { "crisp", "tutor", "brainstorm", "witty" };

    private ConfigStore config;
    private CardStore cardStore;
    private TimerManager timerManager;
    private OfflineQueue offlineQueue;
    private HwDaemonClient hw;
    private GatewayClient gateway;
    private AudioEngine audio;
    private SoundEngine sound;
    private CameraCapture camera;
    private MuseBleServer museBle;
    private MuseGadgetBleService directBle;
    private MuseVideoReceiver videoMirror;
    private LinearLayout mirrorOverlay;
    private MuseVideoView mirrorVideoView;
    private TextView mirrorStatusTv;
    private TextView mirrorSubtitleTv;
    private Vibrator vibrator;
    private AudioManager audioManager;
    private PowerManager powerManager;
    private boolean musePaired = false;
    private boolean museConnected = false;
    private String museName = "Muse";
    private String museVoiceMode = "elevenlabs";
    private String museInputMode = "stt_text";
    private String museSessionId = "";
    private String museAvatarEtag = "";
    private String musePairStatus = "";
    private String pendingOptPromptId = "";
    private String pendingOptWidgetId = "";
    private String pendingOptMessageId = "";
    private String pendingOptQuestion = "";
    private List<String> pendingOptChoices = new ArrayList<>();
    private int pendingOptStateVer = 0;
    private boolean batteryInitialized = false;
    private long lastFlipTumbleMs = 0L;
    private MuseWakeWord wakeWord;
    private LinearLayout callOverlay;
    private MusePlush3DView callPlushAvatar;
    private TextureView callCamPreview;
    private MuseVideoView callVideoView;
    private TextView callHeaderTv;
    private TextView callCaptionTv;
    private TextView callHoldBtn;
    private volatile boolean inMuseCall = false; // read on the WebSocket thread too
    private boolean callHeld = false;
    private String callMode = "voice";
    private int callCamAngle = 180;
    private final StringBuilder callCaptionBuf = new StringBuilder();
    private final Runnable callVideoFrameTick = new Runnable() {
        @Override public void run() {
            if (!inMuseCall || !"video".equals(callMode)) return;
            if (!callHeld && gateway != null && camera != null) {
                camera.captureOnce(jpeg -> {
                    if (inMuseCall && "video".equals(callMode) && jpeg != null && jpeg.length > 0) {
                        gateway.sendCallVideoFrame(jpeg);
                    }
                });
            }
            ui.postDelayed(this, 2400L);
        }
    };
    private SensorManager sensorManager;
    private Sensor accelSensor;
    private long faceDownSinceMs = 0L;
    private boolean pttButtonHeld = false;
    private boolean handsFreeRecording = false;
    private long cueTouchDownMs = 0L;
    private boolean volumeGestureClaimed = false;
    private long lastVolumeStepMs = 0L;
    private boolean serverTurnDone = false;

    private int activeModeIdx = 0;
    private int cameraAngle = 180; // 180 rear, 0 front in SEE
    private int currentMotorAngle = 90;
    private boolean hwConnected = false;
    private boolean gwConnected = false;
    private boolean bridgeOnline = false;
    private String providerName = "CONNECTING";
    private String activeEngine = "auto";
    private String activePersona = "crisp";
    private String currentEmotion = "neutral";
    private long lastShakeMs = 0L;
    private final List<String> availableEngines = new ArrayList<>();
    private String activeToolLabel = "";
    private int batteryPct = -1;
    private boolean usbPlugged = false;
    private String seeSubMode = "ask"; // ask | doc | qr
    private String interpLang = "Spanish";
    private CardStore.Card latestInterpCard = null;
    private TimerManager.TimerItem ringingTimer = null;
    private int timerChimeCount = 0;
    private ScrollView activeScrollView = null;
    private TextView heroTimerPillTv = null;
    private TextView seeTorchPill = null;
    private TextView seeSubModePill = null;
    private LinearLayout timerAlarmBanner = null;
    private TextView timerAlarmTitle = null;
    private String turnState = "idle"; // idle | listening | thinking | speaking
    private String liveTranscript = "";
    private String activeTurnId = null;
    private int audioSeq = 0;
    private boolean turnSentLive = false;
    private long recStartElapsedMs = 0L;
    private int otaPendingVersion = 0;
    private String otaStatusMsg = "";

    private final List<CardStore.Card> askCards = new ArrayList<>();
    private final List<CardStore.Card> memoCards = new ArrayList<>();
    private int askCardIdx = -1; // -1 = ambient clock face
    private int memoCardIdx = -1;
    private CardStore.Card latestSeeCard = null;
    private JSONArray agentJobs = new JSONArray();
    private final List<JSONObject> vaultNotes = new ArrayList<>();
    private String vaultFolderFilter = "all"; // all | memos | lists | vision | daily
    private int vaultNoteIdx = 0;
    private boolean vaultLoading = false;
    private final List<ResolveInfo> installedApps = new ArrayList<>();

    // Views
    private FrameLayout rootFrame;
    private View topStrip;
    private FrameLayout seeLayer;
    private TextureView seePreview;
    private ViewfinderReticleView seeReticle;
    private TextView seeFlipPill;
    private LinearLayout seeAnswerSheet;
    private TextView seeAnswerTitle;
    private TextView seeAnswerBody;

    private TextView topModeNum;
    private TextView topModeName;
    private TextView topTelemetry;
    private FrameLayout heroSlot;
    private View cueHairline;
    private TextView cueText;
    private LinearLayout cueBar;
    private WheelDialView wheelDial;
    private TextView modeHudPill;
    private VolumeHudView volumeHud;
    private PinPadOverlay pinPad;
    private InfoPageOverlay infoPage;
    private ScrollView museConfirmScroll;
    private VoicePickerOverlay voicePicker;
    private ThemePickerOverlay themePicker;
    private MuseOptionOverlay museOptionOverlay;
    private ImageViewerOverlay imageViewerOverlay;
    private WheelPinballOverlay pinballOverlay;
    private LinearLayout museConfirmOverlay;
    private TextView museConfirmHead;
    private TextView museConfirmBody;
    private TextView museConfirmApproveBtn;
    private TextView museConfirmDenyBtn;
    private String activeConfirmId = "";
    private boolean activeConfirmRequirePin = false;
    private String activeConfirmSummary = "";
    private LinearLayout configSheet;
    private EditText configUrlIn;
    private EditText configTokIn;
    private LinearLayout agentDetailSheet;
    private TextView agentDetailHead;
    private TextView agentDetailBody;
    private LinearLayout agentDetailBtns;

    // Active dynamic views inside current hero
    private TextView heroClockTv;
    private TextView heroDateTv;
    private EdisonAvatarView activePresence;
    private MusePlush3DView activePlushAvatar;
    private MuseAvatarView activeMuseAvatar;
    private InstrumentVisualizerView activeVis;
    private TapeReelView activeReel;
    private LiveWaveformView activeMemoWave;
    private TextView memoTimerTv;
    private String proactiveTag = "";
    private String proactiveMessage = "";
    private int proactiveProp = MusePlush3DView.PROP_NONE;
    private int proactiveDemoIdx = 0;
    private TextView liveSubTv;
    private LinearLayout liveCaptionCard;
    private TextView liveCaptionBadgeTv;
    private ScrollView liveCaptionScroll;
    private TextView liveCaptionTv;

    // Live synchronized caption state (accessible real-time captions while Edison talks)
    private String captionFullText = "";
    private float captionCharProgress = 0f;
    private boolean captionActive = false;
    private volatile boolean speechVoiceActive = false;
    private long lastCaptionTickMs = 0L;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private long lastWheelMs = 0L;

    private final Runnable captionTick = new Runnable() {
        @Override public void run() {
            if (!captionActive || !"speaking".equals(turnState) || captionFullText.isEmpty()) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            float dt = (lastCaptionTickMs == 0L) ? 0.05f : Math.min(0.2f, Math.max(0.01f, (now - lastCaptionTickMs) / 1000f));
            lastCaptionTickMs = now;

            int len = captionFullText.length();
            float maxBeforeDone = Math.max(0f, len - 1f);
            long playedMs = audio != null ? audio.getPlaybackPlayedMs() : 0L;
            long queuedMs = audio != null ? audio.getPlaybackQueuedMs() : 0L;

            if (serverTurnDone && queuedMs > 250L) {
                // Exact audio-clock sync: all TTS chunks have arrived, so lock cursor directly to played/total audio!
                float frac = Math.min(1f, Math.max(0f, (playedMs + 150f) / (float) queuedMs));
                float target = frac * len;
                captionCharProgress = Math.min(maxBeforeDone,
                        Math.max(captionCharProgress, captionCharProgress + (target - captionCharProgress) * 0.45f));
            } else {
                // Streaming phase: advance at natural ElevenLabs pace & anchor to actual played audio clock
                float charsPerSec = speechVoiceActive ? 20.5f : 7.5f;
                float next = captionCharProgress + charsPerSec * dt;
                if (playedMs > 80L) {
                    float clockFloor = ((playedMs + 120f) / 1000f) * 18.0f;
                    if (clockFloor > next) {
                        next = next + (clockFloor - next) * 0.55f;
                    }
                }
                captionCharProgress = Math.min(maxBeforeDone, next);
            }
            renderLiveCaptionSpan();
            ui.postDelayed(this, 50L);
        }
    };

    private final Runnable clockTick = new Runnable() {
        @Override public void run() {
            updateClockTexts();
            ui.postDelayed(this, 10_000L);
        }
    };

    private final Runnable recTimerTick = new Runnable() {
        @Override public void run() {
            if ("listening".equals(turnState) && memoTimerTv != null) {
                long ms = Math.max(0L, SystemClock.elapsedRealtime() - recStartElapsedMs);
                long secs = ms / 1000L;
                long mins = secs / 60L;
                long remSecs = secs % 60L;
                SpannableStringBuilder sb = new SpannableStringBuilder();
                String mNum = String.format(Locale.US, "%02d", mins);
                String sNum = String.format(Locale.US, "%02d", remSecs);
                int p0 = sb.length();
                sb.append(mNum);
                sb.setSpan(new android.text.style.RelativeSizeSpan(1.55f), p0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new StyleSpan(Typeface.BOLD), p0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                int p1 = sb.length();
                sb.append(" MIN  ");
                sb.setSpan(new android.text.style.RelativeSizeSpan(0.75f), p1, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new ForegroundColorSpan(0xFF7B5700), p1, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                int p2 = sb.length();
                sb.append(sNum);
                sb.setSpan(new android.text.style.RelativeSizeSpan(1.55f), p2, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new StyleSpan(Typeface.BOLD), p2, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                int p3 = sb.length();
                sb.append(" SEC");
                sb.setSpan(new android.text.style.RelativeSizeSpan(0.75f), p3, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sb.setSpan(new ForegroundColorSpan(0xFF7B5700), p3, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                memoTimerTv.setText(sb);
                ui.postDelayed(this, 200L);
            }
        }
    };

    private final Runnable hideHudRunnable = () -> {
        if (modeHudPill != null) {
            modeHudPill.animate().alpha(0f).setDuration(220).withEndAction(() ->
                    modeHudPill.setVisibility(View.GONE)).start();
        }
    };

    private final Runnable hideVolHudRunnable = () -> {
        if (volumeHud != null) {
            volumeHud.animate().alpha(0f).setDuration(200).withEndAction(() ->
                    volumeHud.setVisibility(View.GONE)).start();
        }
    };

    private static final long GATEWAY_BG_GRACE_MS = 30_000L;

    private final Runnable sleepGatewayRunnable = () -> {
        if (gateway != null && "idle".equals(turnState)) {
            gateway.pauseForSleep();
        }
    };

    private final BroadcastReceiver screenRx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String act = i != null ? i.getAction() : null;
            if (Intent.ACTION_SCREEN_OFF.equals(act)) {
                ui.removeCallbacks(sleepGatewayRunnable);
                if (gateway != null) gateway.pauseForSleep();
            } else if (Intent.ACTION_SCREEN_ON.equals(act)) {
                ui.removeCallbacks(sleepGatewayRunnable);
                if (gateway != null) gateway.resumeFromSleep();
            }
        }
    };

    private final Runnable timerAlarmChimeRunnable = new Runnable() {
        @Override public void run() {
            if (ringingTimer == null || timerChimeCount >= 5) return;
            timerChimeCount++;
            buzz(VibrationEffect.EFFECT_HEAVY_CLICK);
            if (sound != null) sound.playTimerAlarm();
            ui.postDelayed(this, 3200L);
        }
    };

    private final BroadcastReceiver batteryRx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            batteryPct = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            boolean plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
            boolean prevPlugged = usbPlugged;
            boolean changed = (plugged != usbPlugged);
            usbPlugged = plugged;
            if (batteryInitialized && !prevPlugged && plugged) {
                // USB-C plug-in celebration surprise (inspired by Muse Charm charging delight!)
                buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
                if (sound != null) sound.playNotify();
                if (activePresence != null) activePresence.triggerChargeSurprise();
                if (activePlushAvatar != null) activePlushAvatar.triggerChargeSurprise();
                if (activeMuseAvatar != null) activeMuseAvatar.triggerChargeSurprise();
                showToastHud("⚡ CHARGING · " + (batteryPct >= 0 ? (batteryPct + "%") : "POWER ON"));
            }
            batteryInitialized = true;
            if (changed) {
                applyDockAndBrightness();
                syncWakeWordState();
            }
            if (directBle != null && batteryPct >= 0) directBle.setBatteryPercent(batteryPct);
            syncEdisonMicroLife();
            renderTopTelemetry();
            if (changed) sendDeviceTelemetryNow();
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        applyImmersiveFullscreen();

        config = new ConfigStore(this);
        ThemePickerOverlay.Palette savedPal = ThemePickerOverlay.findById(config.getUiTheme());
        ACCENT = savedPal.accent;
        ACCENT_SOFT = savedPal.softBubble;
        ACCENT_DEEP = savedPal.deepTint;
        interpLang = config.getInterpLang();
        cardStore = new CardStore(this);
        timerManager = new TimerManager(this, this);
        CardStore.Snapshot snap = cardStore.load();
        askCards.addAll(snap.askCards);
        memoCards.addAll(snap.memoCards);
        latestSeeCard = snap.latestSeeCard;
        if (!memoCards.isEmpty()) memoCardIdx = memoCards.size() - 1;
        offlineQueue = new OfflineQueue(this);
        audio = new AudioEngine();
        audio.setPlaybackLevelCallback(rms -> ui.post(() -> {
            if (activeVis != null) activeVis.pushMicLevel(rms);
            if (activeMuseAvatar != null) activeMuseAvatar.setAudioLevel(rms);
        }));
        audio.setPlaybackVisemeCallback((rms, mouthOpen, mouthWide, emphasis) -> {
            speechVoiceActive = (rms > 0.055f || mouthOpen > 0.08f);
            EdisonAvatarView av = activePresence;
            if (av != null) av.pushSpeechViseme(rms, mouthOpen, mouthWide, emphasis);
            MusePlush3DView pv = activePlushAvatar;
            if (pv != null) pv.pushSpeechViseme(rms, mouthOpen, mouthWide, emphasis);
            MusePlush3DView cpv = callPlushAvatar;
            if (inMuseCall && cpv != null) {
                cpv.setState(rms > 0.03f ? "speaking" : "listening");
                cpv.pushSpeechViseme(rms, mouthOpen, mouthWide, emphasis);
            }
        });
        audio.setPlaybackCompleteCallback(() -> ui.post(() -> {
            if (serverTurnDone && "speaking".equals(turnState)) {
                finishSpeakingUi();
            }
        }));
        sound = new SoundEngine();
        camera = new CameraCapture(this);
        museBle = new MuseBleServer(this, this);
        directBle = new MuseGadgetBleService(this, directBleListener);
        vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
        sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        if (sensorManager != null) {
            accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        }

        handleConfigIntent(getIntent());
        buildRootUi();
        requestMissingPermissions();

        hw = new HwDaemonClient(this, this);
        gateway = new GatewayClient(this, config, offlineQueue, this);
        hw.start();
        gateway.start();

        registerReceiver(batteryRx, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        IntentFilter screenFilter = new IntentFilter();
        screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
        screenFilter.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(screenRx, screenFilter);
        applyDockAndBrightness();
        switchMode(0, false, false);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersiveFullscreen();
    }

    private void applyImmersiveFullscreen() {
        try {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController ctrl = getWindow().getInsetsController();
            if (ctrl != null) {
                ctrl.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                ctrl.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } catch (Exception ignored) { }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (handleConfigIntent(intent) && gateway != null) {
            gateway.reconnect();
            renderHero();
        }
    }

    /**
     * The home activity is exported (it is the launcher), so any app can send it
     * an intent. It no longer takes config from intent extras; only
     * {@link ConfigReceiver}, which requires a permission no third-party app
     * holds, writes config and then pings us here to reconnect.
     */
    private boolean handleConfigIntent(Intent intent) {
        return intent != null && intent.getBooleanExtra(ConfigReceiver.EXTRA_CONFIG_CHANGED, false);
    }

    @Override protected void onResume() {
        super.onResume();
        applyImmersiveFullscreen();
        ui.removeCallbacks(sleepGatewayRunnable);
        if (gateway != null) gateway.resumeFromSleep();
        ui.post(clockTick);
        noteUserActivity();
        if (sensorManager != null && accelSensor != null) {
            sensorManager.registerListener(this, accelSensor, SensorManager.SENSOR_DELAY_UI);
        }
        if (activePresence != null) {
            activePresence.onHostResume();
            activePresence.triggerWakeRipple();
        }
        if (activePlushAvatar != null) {
            activePlushAvatar.onHostResume();
            activePlushAvatar.triggerPoke();
        }
        syncWakeWordState();
        if (hw != null) {
            hw.setPttMode(true);
            hw.setMotor(isSeeMode() ? cameraAngle : 90);
        }
        if (isSeeMode() && seePreview != null) {
            camera.start(seePreview);
        }
    }

    @Override protected void onPause() {
        super.onPause();
        ui.removeCallbacks(clockTick);
        ui.removeCallbacks(idleDimRunnable);
        ui.removeCallbacks(seeActivateRunnable);
        ui.removeCallbacks(seeIdleRunnable);
        seePreviewIdlePaused = false;
        idleDimmed = false;
        ui.removeCallbacks(recTimerTick);
        ui.removeCallbacks(captionTick);
        if (activePresence != null) activePresence.onHostPause();
        if (activePlushAvatar != null) activePlushAvatar.onHostPause();
        if (wakeWord != null) wakeWord.stop();
        closePhoneMirror();
        if (sensorManager != null) sensorManager.unregisterListener(this);
        if (audio.isRecording()) finishPttTurn(true);
        if (audio.isPlaying() || "speaking".equals(turnState)) {
            audio.stopPlayback();
            turnState = "idle";
            captionActive = false;
            speechVoiceActive = false;
        } else {
            audio.stopPlayback();
        }
        camera.stop();
        if (hw != null) {
            hw.setPttMode(false);
            hw.setMotor(90);
        }
        ui.removeCallbacks(sleepGatewayRunnable);
        boolean screenOff = (powerManager != null && !powerManager.isInteractive());
        if (gateway != null) {
            if (screenOff) {
                gateway.pauseForSleep();
            } else {
                ui.postDelayed(sleepGatewayRunnable, GATEWAY_BG_GRACE_MS);
            }
        }
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacks(sleepGatewayRunnable);
        ui.removeCallbacks(timerAlarmChimeRunnable);
        if (timerManager != null) timerManager.stop();
        try { unregisterReceiver(batteryRx); } catch (IllegalArgumentException ignored) { }
        try { unregisterReceiver(screenRx); } catch (IllegalArgumentException ignored) { }
        camera.stop();
        closePhoneMirror();
        if (wakeWord != null) wakeWord.stop();
        if (inMuseCall) endMuseCallLocal(true);
        if (museBle != null) museBle.stop();
        if (directBle != null) directBle.stop();
        audio.release();
        if (heroPlush != null) heroPlush.release();
        if (heroEdison != null) heroEdison.release();
        if (gateway != null) gateway.stop();
        if (hw != null) hw.stop();
    }

    private void requestMissingPermissions() {
        List<String> need = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO);
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.CAMERA);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 101);
    }

    // ---- Styling helpers ----------------------------------------------------

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable rounded(int fill, int stroke, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private GradientDrawable vGradient(int topColor, int bottomColor) {
        return new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{ topColor, bottomColor });
    }

    // ---- Root layout construction -------------------------------------------

    private void buildRootUi() {
        rootFrame = new FrameLayout(this);
        rootFrame.setBackgroundColor(BG);

        // Layer 0: Full-bleed optical SEE rangefinder (hidden outside SEE Mode)
        buildSeeLayer();
        rootFrame.addView(seeLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 1: Primary 3-zone vertical instrument layout
        LinearLayout mainCol = new LinearLayout(this);
        mainCol.setOrientation(LinearLayout.VERTICAL);

        // Zone 1: Top Perimeter Micro-Strip
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(16), dp(10), dp(18), dp(6));

        LinearLayout modeChip = new LinearLayout(this);
        modeChip.setOrientation(LinearLayout.HORIZONTAL);
        modeChip.setGravity(Gravity.CENTER_VERTICAL);
        modeChip.setOnClickListener(v -> switchMode((activeModeIdx + 1) % MODES.length, true, true));

        topModeNum = new TextView(this);
        topModeNum.setTextColor(ACCENT);
        topModeNum.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        topModeNum.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        topModeNum.setLetterSpacing(0.10f);

        topModeName = new TextView(this);
        topModeName.setTextColor(FG);
        topModeName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        topModeName.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        topModeName.setLetterSpacing(0.14f);
        topModeName.setPadding(dp(6), 0, 0, 0);

        modeChip.addView(topModeNum);
        modeChip.addView(topModeName);

        topTelemetry = new TextView(this);
        topTelemetry.setTextColor(FG_SOFT);
        topTelemetry.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        topTelemetry.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
        topTelemetry.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

        topBar.addView(modeChip);
        topBar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        topBar.addView(topTelemetry);

        mainCol.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Zone 2: Center Hero Canvas (fills all available vertical space)
        heroSlot = new FrameLayout(this);
        mainCol.addView(heroSlot, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Zone 3: Sleek Edge-Hugging Bottom Context Cue (also touch-holdable PTT fallback)
        cueBar = new LinearLayout(this);
        cueBar.setOrientation(LinearLayout.VERTICAL);

        cueHairline = new View(this);
        cueHairline.setBackgroundColor(BORDER);
        cueBar.addView(cueHairline, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        cueText = new TextView(this);
        cueText.setGravity(Gravity.CENTER);
        cueText.setTextColor(DIM);
        cueText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        cueText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        cueText.setLetterSpacing(0.14f);
        cueText.setPadding(dp(12), dp(12), dp(12), dp(14));
        cueBar.addView(cueText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        cueBar.setOnTouchListener((v, ev) -> {
            if ("sys".equals(currentMode())) return false;
            int act = ev.getAction();
            if (act == MotionEvent.ACTION_DOWN) {
                cueTouchDownMs = SystemClock.elapsedRealtime();
                if (handsFreeRecording && audio.isRecording()) {
                    // Tapping cue bar while locked finishes and sends immediately
                    handsFreeRecording = false;
                    finishPttTurn(false);
                    return true;
                }
                if (!audio.isRecording()) {
                    startPttTurn();
                }
                return true;
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                if (audio.isRecording() && !handsFreeRecording) {
                    long heldMs = SystemClock.elapsedRealtime() - cueTouchDownMs;
                    if (act == MotionEvent.ACTION_UP && heldMs < 280L) {
                        // Quick tap locks into unlimited hands-free recording!
                        handsFreeRecording = true;
                        buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
                        renderCueBar();
                        return true;
                    }
                    finishPttTurn(false);
                }
                return true;
            }
            return false;
        });

        mainCol.addView(cueBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        rootFrame.addView(mainCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 2: Right-edge hardware scroll-wheel notch indicator
        wheelDial = new WheelDialView(this);
        FrameLayout.LayoutParams dialLp = new FrameLayout.LayoutParams(
                dp(12), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END);
        rootFrame.addView(wheelDial, dialLp);

        // Layer 3: Fleeting translucent Mode HUD pill on wheel turn
        modeHudPill = new TextView(this);
        modeHudPill.setTextColor(BG);
        modeHudPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        modeHudPill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        modeHudPill.setLetterSpacing(0.16f);
        modeHudPill.setPadding(dp(16), dp(8), dp(16), dp(8));
        modeHudPill.setBackground(rounded(ACCENT, 0, 20));
        modeHudPill.setVisibility(View.GONE);
        FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        rootFrame.addView(modeHudPill, hudLp);

        // Layer 3b: Centered hardware Volume HUD (Hold side button + roll wheel)
        volumeHud = new VolumeHudView(this);
        volumeHud.setVisibility(View.GONE);
        rootFrame.addView(volumeHud, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 4a: Dark tactile PIN pad overlay for Agent approvals
        pinPad = new PinPadOverlay(this);
        pinPad.setVisibility(View.GONE);
        rootFrame.addView(pinPad, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        infoPage = new InfoPageOverlay(this);
        rootFrame.addView(infoPage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 4b: Muse Charm waveform voice picker overlay
        voicePicker = new VoicePickerOverlay(this);
        voicePicker.setAccentColor(ACCENT);
        voicePicker.setVisibility(View.GONE);
        rootFrame.addView(voicePicker, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 4b2: Muse Charm U-arc visual theme picker overlay
        themePicker = new ThemePickerOverlay(this);
        themePicker.setVisibility(View.GONE);
        rootFrame.addView(themePicker, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        if (wheelDial != null) wheelDial.setAccentColor(ACCENT);

        // Layer 4b: Dark Gateway config sheet (replaces white AlertDialog)
        buildConfigSheet();
        rootFrame.addView(configSheet, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 4c: Dark Agent Job Detail sheet (Phase 6 Mission Control)
        buildAgentDetailSheet();
        rootFrame.addView(agentDetailSheet, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 4d: Muse Option Picker, Full-Screen Image Viewer, Command Confirm & Pinball Mini-Game
        museOptionOverlay = new MuseOptionOverlay(this);
        museOptionOverlay.setVisibility(View.GONE);
        rootFrame.addView(museOptionOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        imageViewerOverlay = new ImageViewerOverlay(this);
        imageViewerOverlay.setVisibility(View.GONE);
        rootFrame.addView(imageViewerOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        pinballOverlay = new WheelPinballOverlay(this);
        pinballOverlay.setVisibility(View.GONE);
        rootFrame.addView(pinballOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        buildMuseConfirmOverlay();
        rootFrame.addView(museConfirmOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        buildCallOverlay();
        rootFrame.addView(callOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        buildMirrorOverlay();
        rootFrame.addView(mirrorOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 5: Floating Timer Alarm Banner (appears when any on-device timer fires)
        timerAlarmBanner = new LinearLayout(this);
        timerAlarmBanner.setOrientation(LinearLayout.VERTICAL);
        timerAlarmBanner.setGravity(Gravity.CENTER);
        timerAlarmBanner.setBackground(rounded(0xF51A150E, ACCENT, 16));
        timerAlarmBanner.setPadding(dp(18), dp(18), dp(18), dp(16));
        timerAlarmBanner.setVisibility(View.GONE);
        timerAlarmBanner.setClickable(true);

        TextView alarmTag = new TextView(this);
        alarmTag.setText("⏱ TIMER COMPLETE");
        alarmTag.setTextColor(ACCENT);
        alarmTag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        alarmTag.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        alarmTag.setLetterSpacing(0.16f);

        timerAlarmTitle = new TextView(this);
        timerAlarmTitle.setTextColor(FG);
        timerAlarmTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        timerAlarmTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        timerAlarmTitle.setGravity(Gravity.CENTER);
        timerAlarmTitle.setPadding(0, dp(8), 0, dp(14));

        TextView dismissTimerBtn = makeActionBtn("DISMISS", ACCENT, BG);
        dismissTimerBtn.setOnClickListener(v -> dismissRingingTimer());

        timerAlarmBanner.addView(alarmTag);
        timerAlarmBanner.addView(timerAlarmTitle);
        timerAlarmBanner.addView(dismissTimerBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams talp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        talp.setMargins(dp(24), 0, dp(24), 0);
        rootFrame.addView(timerAlarmBanner, talp);

        setContentView(rootFrame);
        topStrip = topBar;
        renderTopTelemetry();
    }

    private void buildSeeLayer() {
        seeLayer = new FrameLayout(this);
        seeLayer.setVisibility(View.GONE);

        seePreview = new TextureView(this);
        seePreview.setOnClickListener(v -> {
            if (camera != null) {
                camera.triggerFocus();
                buzz(VibrationEffect.EFFECT_TICK);
            }
        });
        seeLayer.addView(seePreview, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top & bottom subtle gradient scrims for legibility over bright scenes
        View topScrim = new View(this);
        topScrim.setBackground(vGradient(0xCC08080A, 0x0008080A));
        seeLayer.addView(topScrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(72), Gravity.TOP));

        View botScrim = new View(this);
        botScrim.setBackground(vGradient(0x0008080A, 0xEE08080A));
        seeLayer.addView(botScrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(120), Gravity.BOTTOM));

        seeReticle = new ViewfinderReticleView(this);
        seeLayer.addView(seeReticle, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Floating optical controls just above the bottom edge cue
        LinearLayout optRow = new LinearLayout(this);
        optRow.setOrientation(LinearLayout.HORIZONTAL);
        optRow.setGravity(Gravity.CENTER_VERTICAL);
        optRow.setPadding(dp(16), 0, dp(22), dp(48));

        seeFlipPill = makeGlassPill("180°");
        seeFlipPill.setOnClickListener(v -> {
            cameraAngle = (cameraAngle == 180) ? 0 : 180;
            if (hw != null) hw.setMotor(cameraAngle);
            buzz(VibrationEffect.EFFECT_CLICK);
            seeFlipPill.setText(cameraAngle == 180 ? "180°" : "0°");
        });

        seeTorchPill = makeGlassPill("TORCH");
        seeTorchPill.setOnClickListener(v -> {
            boolean on = camera != null && camera.toggleTorch();
            buzz(VibrationEffect.EFFECT_TICK);
            seeTorchPill.setTextColor(on ? BG : FG);
            seeTorchPill.setBackground(rounded(on ? ACCENT : 0xAA0D0D10, on ? 0 : 0x55F3EFE6, 16));
        });

        seeSubModePill = makeGlassPill("MODE: ASK");
        seeSubModePill.setOnClickListener(v -> {
            if ("ask".equals(seeSubMode)) seeSubMode = "doc";
            else if ("doc".equals(seeSubMode)) seeSubMode = "qr";
            else seeSubMode = "ask";
            buzz(VibrationEffect.EFFECT_TICK);
            seeSubModePill.setText("MODE: " + seeSubMode.toUpperCase());
            seeSubModePill.setTextColor("ask".equals(seeSubMode) ? FG : BG);
            seeSubModePill.setBackground(rounded("ask".equals(seeSubMode) ? 0xAA0D0D10 : ACCENT,
                    "ask".equals(seeSubMode) ? 0x55F3EFE6 : 0, 16));
            renderCueBar();
        });

        TextView parkPill = makeGlassPill("90°");
        parkPill.setOnClickListener(v -> {
            buzz(VibrationEffect.EFFECT_TICK);
            switchMode(0, false, true);
        });

        optRow.addView(seeFlipPill);
        optRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
        optRow.addView(seeTorchPill);
        optRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        optRow.addView(seeSubModePill);
        optRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
        optRow.addView(parkPill);
        seeLayer.addView(optRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        // Frosted-obsidian vision answer sheet (slides over lower half of viewfinder)
        seeAnswerSheet = new LinearLayout(this);
        seeAnswerSheet.setOrientation(LinearLayout.VERTICAL);
        seeAnswerSheet.setBackground(rounded(0xEC0D0D10, BORDER, 14));
        seeAnswerSheet.setPadding(dp(14), dp(12), dp(14), dp(12));
        seeAnswerSheet.setVisibility(View.GONE);

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        seeAnswerTitle = new TextView(this);
        seeAnswerTitle.setTextColor(ACCENT);
        seeAnswerTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        seeAnswerTitle.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        seeAnswerTitle.setLetterSpacing(0.10f);

        TextView seeReplay = new TextView(this);
        seeReplay.setText("▶");
        seeReplay.setTextColor(ACCENT);
        seeReplay.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        seeReplay.setPadding(dp(8), dp(2), dp(8), dp(2));
        seeReplay.setOnClickListener(v -> {
            if (latestSeeCard != null) replayCardAudio(latestSeeCard);
        });

        TextView dismiss = new TextView(this);
        dismiss.setText("×");
        dismiss.setTextColor(FG_SOFT);
        dismiss.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        dismiss.setPadding(dp(10), 0, dp(2), 0);
        dismiss.setOnClickListener(v -> {
            latestSeeCard = null;
            seeAnswerSheet.setVisibility(View.GONE);
            persistCards();
        });

        hdr.addView(seeAnswerTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hdr.addView(seeReplay);
        hdr.addView(dismiss);
        seeAnswerSheet.addView(hdr);

        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        seeAnswerBody = new TextView(this);
        seeAnswerBody.setTextColor(0xFFF7F4EC);
        seeAnswerBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f);
        seeAnswerBody.setLineSpacing(dp(4), 1f);
        seeAnswerBody.setPadding(0, dp(6), 0, dp(4));
        sv.addView(seeAnswerBody);
        seeAnswerSheet.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(165)));

        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        slp.setMargins(dp(12), 0, dp(18), dp(84));
        seeLayer.addView(seeAnswerSheet, slp);
    }

    private void buildConfigSheet() {
        configSheet = new LinearLayout(this);
        configSheet.setOrientation(LinearLayout.VERTICAL);
        configSheet.setBackgroundColor(0xF608080A);
        configSheet.setPadding(dp(18), dp(28), dp(18), dp(18));
        configSheet.setClickable(true);
        configSheet.setFocusable(true);
        configSheet.setVisibility(View.GONE);

        TextView title = new TextView(this);
        title.setText("GATEWAY ENDPOINT");
        title.setTextColor(ACCENT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setLetterSpacing(0.16f);
        configSheet.addView(title);

        configUrlIn = makeDarkInput("http://100.x.y.z:8787");
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = dp(14);
        configSheet.addView(configUrlIn, ulp);

        configTokIn = makeDarkInput("Device bearer token");
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(10);
        configSheet.addView(configTokIn, tlp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(16);

        TextView save = makeActionBtn("SAVE", ACCENT, BG);
        save.setOnClickListener(v -> {
            config.save(configUrlIn.getText().toString(), configTokIn.getText().toString());
            configSheet.setVisibility(View.GONE);
            gateway.reconnect();
            renderHero();
        });

        TextView cancel = makeActionBtn("CANCEL", SURFACE_HI, FG_SOFT);
        cancel.setOnClickListener(v -> configSheet.setVisibility(View.GONE));

        row.addView(save, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(new View(this), new LinearLayout.LayoutParams(dp(8), 1));
        row.addView(cancel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        configSheet.addView(row, rlp);
    }

    private void buildAgentDetailSheet() {
        agentDetailSheet = new LinearLayout(this);
        agentDetailSheet.setOrientation(LinearLayout.VERTICAL);
        agentDetailSheet.setBackgroundColor(0xF608080A);
        agentDetailSheet.setPadding(dp(16), dp(20), dp(16), dp(16));
        agentDetailSheet.setClickable(true);
        agentDetailSheet.setFocusable(true);
        agentDetailSheet.setVisibility(View.GONE);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        agentDetailHead = new TextView(this);
        agentDetailHead.setTextColor(ACCENT);
        agentDetailHead.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        agentDetailHead.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        agentDetailHead.setLetterSpacing(0.12f);
        top.addView(agentDetailHead, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView x = new TextView(this);
        x.setText("✕");
        x.setTextColor(FG_SOFT);
        x.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        x.setPadding(dp(10), dp(2), dp(2), dp(2));
        x.setOnClickListener(v -> agentDetailSheet.setVisibility(View.GONE));
        top.addView(x);
        agentDetailSheet.addView(top);

        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(true);
        agentDetailBody = new TextView(this);
        agentDetailBody.setTextColor(FG);
        agentDetailBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        agentDetailBody.setLineSpacing(dp(4), 1f);
        agentDetailBody.setPadding(0, dp(10), 0, dp(12));
        sv.addView(agentDetailBody);
        agentDetailSheet.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        agentDetailBtns = new LinearLayout(this);
        agentDetailBtns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(10);
        agentDetailSheet.addView(agentDetailBtns, blp);
    }

    private void buildMuseConfirmOverlay() {
        museConfirmOverlay = new LinearLayout(this);
        museConfirmOverlay.setOrientation(LinearLayout.VERTICAL);
        museConfirmOverlay.setGravity(Gravity.CENTER);
        museConfirmOverlay.setBackgroundColor(0xF608080A);
        museConfirmOverlay.setPadding(dp(20), dp(24), dp(20), dp(24));
        museConfirmOverlay.setClickable(true);
        museConfirmOverlay.setFocusable(true);
        museConfirmOverlay.setVisibility(View.GONE);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(SURFACE, ACCENT, 14));
        card.setPadding(dp(16), dp(16), dp(16), dp(16));

        museConfirmHead = new TextView(this);
        museConfirmHead.setText("MUSE REQUESTS PERMISSION");
        museConfirmHead.setTextColor(ACCENT);
        museConfirmHead.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        museConfirmHead.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        museConfirmHead.setLetterSpacing(0.14f);
        card.addView(museConfirmHead);

        museConfirmBody = new TextView(this);
        museConfirmBody.setTextColor(FG);
        museConfirmBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        museConfirmBody.setLineSpacing(dp(4), 1f);
        museConfirmBody.setPadding(0, dp(10), 0, dp(16));
        // Long details (a full agent prompt) scroll with the wheel.
        // Wrap-content, capped: a weighted 0-height child would collapse inside
        // this wrap-content card (see docs/NOTES.md layout gotcha).
        final int maxBodyPx = dp(330);
        museConfirmScroll = new ScrollView(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                // Never take more than the parent offers, or ALLOW/DENY get pushed off-screen.
                int cap = maxBodyPx;
                if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) {
                    cap = Math.min(cap, MeasureSpec.getSize(heightSpec));
                }
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST));
            }
        };
        museConfirmScroll.setVerticalScrollBarEnabled(true);
        museConfirmScroll.addView(museConfirmBody);
        card.addView(museConfirmScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);

        museConfirmApproveBtn = makeActionBtn("ALLOW", ACCENT, BG);
        museConfirmApproveBtn.setOnClickListener(v -> {
            final String cid = activeConfirmId;
            final boolean needPin = activeConfirmRequirePin;
            final String sum = activeConfirmSummary;
            museConfirmOverlay.setVisibility(View.GONE);
            if (needPin) {
                pinPad.show(sum, new PinPadOverlay.Callback() {
                    @Override public void onPinComplete(String pin) {
                        buzz(VibrationEffect.EFFECT_CLICK);
                        gateway.sendMuseCmdConfirmDecision(cid, true, pin);
                    }
                    @Override public void onCancel() {
                        gateway.sendMuseCmdConfirmDecision(cid, false, "");
                    }
                });
            } else {
                buzz(VibrationEffect.EFFECT_CLICK);
                gateway.sendMuseCmdConfirmDecision(cid, true, "");
            }
        });

        museConfirmDenyBtn = makeActionBtn("DENY", SURFACE_HI, REC_CORAL);
        museConfirmDenyBtn.setOnClickListener(v -> {
            final String cid = activeConfirmId;
            museConfirmOverlay.setVisibility(View.GONE);
            buzz(VibrationEffect.EFFECT_HEAVY_CLICK);
            gateway.sendMuseCmdConfirmDecision(cid, false, "");
        });

        btns.addView(museConfirmApproveBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f));
        btns.addView(new View(this), new LinearLayout.LayoutParams(dp(8), 1));
        btns.addView(museConfirmDenyBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(btns, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        museConfirmOverlay.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void buildCallOverlay() {
        callOverlay = new LinearLayout(this);
        callOverlay.setOrientation(LinearLayout.VERTICAL);
        callOverlay.setBackgroundColor(0xFC07070A);
        callOverlay.setPadding(dp(14), dp(22), dp(14), dp(14));
        callOverlay.setClickable(true);
        callOverlay.setFocusable(true);
        callOverlay.setVisibility(View.GONE);

        callHeaderTv = new TextView(this);
        callHeaderTv.setText("● VOICE CALL · CONNECTING…");
        callHeaderTv.setTextColor(ACCENT);
        callHeaderTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        callHeaderTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        callHeaderTv.setLetterSpacing(0.14f);
        callHeaderTv.setGravity(Gravity.CENTER);
        callOverlay.addView(callHeaderTv);

        FrameLayout callMediaBox = new FrameLayout(this);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.35f);
        vlp.topMargin = dp(8);

        // Live 3D Plush Edison talking during Voice Calls (tap/spin interactive!)
        callPlushAvatar = new MusePlush3DView(this);
        callPlushAvatar.setInteractionListener(bigJump -> ui.post(() -> {
            buzz(bigJump ? VibrationEffect.EFFECT_DOUBLE_CLICK : VibrationEffect.EFFECT_CLICK);
            if (sound != null) {
                if (bigJump) sound.playNotify();
                else sound.playWheelTick();
            }
        }));
        callMediaBox.addView(callPlushAvatar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Live R1 Camera viewfinder during Video Calls (tap to flip camera rear/front!)
        callCamPreview = new TextureView(this);
        callCamPreview.setVisibility(View.GONE);
        callCamPreview.setOnClickListener(v -> {
            if (!inMuseCall || !"video".equals(callMode)) return;
            callCamAngle = (callCamAngle == 180) ? 0 : 180;
            if (hw != null) hw.setMotor(callCamAngle);
            buzz(VibrationEffect.EFFECT_TICK);
            showToastHud(callCamAngle == 180 ? "CAM · REAR" : "CAM · FRONT");
        });
        callMediaBox.addView(callCamPreview, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Optional Muse H.264 downstream video (auto-shown if native video frames arrive)
        callVideoView = new MuseVideoView(this);
        callVideoView.setVisibility(View.GONE);
        callMediaBox.addView(callVideoView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        callOverlay.addView(callMediaBox, vlp);

        ScrollView capScroll = new ScrollView(this);
        capScroll.setVerticalScrollBarEnabled(false);
        callCaptionTv = new TextView(this);
        callCaptionTv.setText("Speak naturally — press side button to barge in.");
        callCaptionTv.setTextColor(FG);
        callCaptionTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        callCaptionTv.setLineSpacing(dp(4), 1f);
        callCaptionTv.setGravity(Gravity.CENTER_HORIZONTAL);
        callCaptionTv.setPadding(dp(8), dp(14), dp(8), dp(14));
        capScroll.addView(callCaptionTv);
        callOverlay.addView(capScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(10);

        callHoldBtn = makeActionBtn("HOLD", SURFACE, FG);
        callHoldBtn.setOnClickListener(v -> {
            callHeld = !callHeld;
            buzz(VibrationEffect.EFFECT_TICK);
            gateway.sendCallHold(callHeld);
            callHoldBtn.setText(callHeld ? "RESUME" : "HOLD");
            callHoldBtn.setTextColor(callHeld ? ACCENT : FG);
        });

        TextView bargeBtn = makeActionBtn("BARGE IN", SURFACE, ACCENT);
        bargeBtn.setOnClickListener(v -> triggerCallBargeIn());

        TextView endBtn = makeActionBtn("END CALL", REC_CORAL, BG);
        endBtn.setOnClickListener(v -> endMuseCallLocal(true));

        btns.addView(callHoldBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        btns.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
        btns.addView(bargeBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f));
        btns.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
        btns.addView(endBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f));
        callOverlay.addView(btns, blp);
    }

    private void startMuseCall(String mode) {
        if (!gwConnected) {
            showToastHud("GATEWAY OFFLINE");
            return;
        }
        if (wakeWord != null) wakeWord.stop();
        if (audio.isRecording()) finishPttTurn(true);
        audio.flushPlaybackImmediate();

        inMuseCall = true;
        callHeld = false;
        callMode = "video".equals(mode) ? "video" : "voice";
        callCaptionBuf.setLength(0);
        callHeaderTv.setText(("● " + callMode.toUpperCase() + " CALL · CONNECTING…"));
        callHeaderTv.setTextColor(ACCENT);
        callCaptionTv.setText("Connecting live call…");
        callHoldBtn.setText("HOLD");
        callHoldBtn.setTextColor(FG);
        callVideoView.resetStream();
        callVideoView.setVisibility(View.GONE);
        if ("video".equals(callMode)) {
            callPlushAvatar.setVisibility(View.GONE);
            callPlushAvatar.onHostPause();
            callCamPreview.setVisibility(View.VISIBLE);
            callCamAngle = 180;
            if (hw != null) hw.setMotor(callCamAngle);
            if (camera != null) camera.start(callCamPreview);
            ui.removeCallbacks(callVideoFrameTick);
            ui.postDelayed(callVideoFrameTick, 900L);
        } else {
            callCamPreview.setVisibility(View.GONE);
            callPlushAvatar.setVisibility(View.VISIBLE);
            if (config != null) callPlushAvatar.setOutfitIndex(config.getEdisonOutfit());
            callPlushAvatar.setState("listening");
            callPlushAvatar.onHostResume();
        }
        callOverlay.setVisibility(View.VISIBLE);
        buzz(VibrationEffect.EFFECT_CLICK);
        if (sound != null) sound.playPttOn();

        gateway.sendCallStart(callMode, false, museSessionId);
        audio.startCallCapture(true, (pcm, len, rms) -> {
            if (inMuseCall && !callHeld) {
                gateway.sendCallAudioUp(pcm, len);
                MusePlush3DView cpv = callPlushAvatar;
                if (cpv != null && "voice".equals(callMode)) {
                    cpv.pushEnergy(rms);
                }
            }
        });
    }

    private void triggerCallBargeIn() {
        if (!inMuseCall) return;
        buzz(VibrationEffect.EFFECT_TICK);
        audio.flushPlaybackImmediate();
        gateway.sendCallBargeIn();
        callCaptionBuf.setLength(0);
    }

    private void endMuseCallLocal(boolean sendHangup) {
        if (!inMuseCall && (callOverlay == null || callOverlay.getVisibility() != View.VISIBLE)) return;
        inMuseCall = false;
        callHeld = false;
        ui.removeCallbacks(callVideoFrameTick);
        audio.stopCallCapture();
        audio.flushPlaybackImmediate();
        if (callPlushAvatar != null) {
            callPlushAvatar.onHostPause();
            callPlushAvatar.setVisibility(View.GONE);
        }
        if (callCamPreview != null) {
            callCamPreview.setVisibility(View.GONE);
        }
        if (!isSeeMode() && camera != null) {
            camera.stop();
        }
        if (!isSeeMode() && hw != null) {
            hw.setMotor(90);
        }
        if (callVideoView != null) {
            callVideoView.stopDecoder();
            callVideoView.setVisibility(View.GONE);
        }
        if (callOverlay != null) callOverlay.setVisibility(View.GONE);
        if (sendHangup && gateway != null) gateway.sendCallHangup();
        buzz(VibrationEffect.EFFECT_TICK);
        if (sound != null) sound.playPttOff();
        syncWakeWordState();
    }

    private void syncWakeWordState() {
        boolean shouldRun = config != null
                && config.isWakeWordEnabled()
                && usbPlugged
                && gwConnected
                && musePaired
                && !inMuseCall
                && "idle".equals(turnState);
        if (shouldRun) {
            if (wakeWord == null) {
                wakeWord = new MuseWakeWord("", engine -> ui.post(() -> {
                    if (!inMuseCall && "idle".equals(turnState) && gwConnected && musePaired) {
                        buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
                        if (sound != null) sound.playNotify();
                        showToastHud("HEY MUSE DETECTED!");
                        startMuseCall("voice");
                    }
                }));
            }
            if (!wakeWord.isRunning()) wakeWord.start();
        } else {
            if (wakeWord != null && wakeWord.isRunning()) wakeWord.stop();
        }
    }

    private void buildMirrorOverlay() {
        mirrorOverlay = new LinearLayout(this);
        mirrorOverlay.setOrientation(LinearLayout.VERTICAL);
        mirrorOverlay.setBackgroundColor(0xFC050507);
        mirrorOverlay.setPadding(dp(12), dp(12), dp(12), dp(12));
        mirrorOverlay.setClickable(true);
        mirrorOverlay.setFocusable(true);
        mirrorOverlay.setVisibility(View.GONE);

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        mirrorStatusTv = new TextView(this);
        mirrorStatusTv.setText("PHONE MIRROR · _musevideo._tcp");
        mirrorStatusTv.setTextColor(ACCENT);
        mirrorStatusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        mirrorStatusTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        mirrorStatusTv.setLetterSpacing(0.12f);

        TextView close = new TextView(this);
        close.setText("CLOSE");
        close.setTextColor(REC_CORAL);
        close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        close.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        close.setPadding(dp(10), dp(4), dp(4), dp(4));
        close.setOnClickListener(v -> closePhoneMirror());

        hdr.addView(mirrorStatusTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hdr.addView(close);
        mirrorOverlay.addView(hdr);

        mirrorVideoView = new MuseVideoView(this);
        mirrorVideoView.setOnTouchListener((v, ev) -> {
            if (directBle != null && directBle.isRunning()) {
                int act = ev.getActionMasked();
                int mgAct = (act == MotionEvent.ACTION_DOWN) ? 0 : (act == MotionEvent.ACTION_MOVE ? 1 : 2);
                int w = Math.max(1, v.getWidth());
                int h = Math.max(1, v.getHeight());
                int x = Math.round(ev.getX() * 480f / w);
                int y = Math.round(ev.getY() * 640f / h);
                // Edge-ring pan detection (`MG_TOUCH_ID_PAN` = 0xFE) near screen border
                boolean nearEdge = ev.getX() < w * 0.08f || ev.getX() > w * 0.92f
                        || ev.getY() < h * 0.08f || ev.getY() > h * 0.92f;
                int touchId = nearEdge ? 0xFE : 0;
                directBle.sendTouchInput(mgAct, touchId, x, y);
            }
            return true;
        });
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        vlp.topMargin = dp(8);
        mirrorOverlay.addView(mirrorVideoView, vlp);

        mirrorSubtitleTv = new TextView(this);
        mirrorSubtitleTv.setText("");
        mirrorSubtitleTv.setTextColor(FG);
        mirrorSubtitleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        mirrorSubtitleTv.setGravity(Gravity.CENTER);
        mirrorSubtitleTv.setPadding(dp(8), dp(6), dp(8), dp(4));
        mirrorOverlay.addView(mirrorSubtitleTv);
    }

    private void openPhoneMirror() {
        if (mirrorOverlay == null) return;
        mirrorSubtitleTv.setText("");
        mirrorStatusTv.setText("STARTING _musevideo._tcp:7766…");
        mirrorVideoView.resetStream();
        mirrorOverlay.setVisibility(View.VISIBLE);
        if (videoMirror == null) {
            videoMirror = new MuseVideoReceiver(this, "MuseGadget-R1", MuseVideoReceiver.DEFAULT_PORT,
                    new MuseVideoReceiver.Listener() {
                        @Override public void onMirrorStatus(String status) {
                            if (mirrorStatusTv != null) mirrorStatusTv.setText(status);
                        }
                        @Override public void onMirrorStreamStarted(String mime, int w, int h) {
                            if (mirrorVideoView != null) {
                                mirrorVideoView.configure(mime, w, h);
                                mirrorVideoView.startDecoder();
                            }
                        }
                        @Override public void onMirrorFrame(byte[] au, int frameNum, boolean kf) {
                            if (mirrorVideoView != null) mirrorVideoView.pushUnit(au);
                        }
                        @Override public void onMirrorStreamStopped() {
                            if (mirrorVideoView != null) mirrorVideoView.resetStream();
                        }
                    });
        }
        videoMirror.start();
    }

    private void closePhoneMirror() {
        if (videoMirror != null && videoMirror.isRunning()) {
            videoMirror.stop();
        }
        if (mirrorVideoView != null) {
            mirrorVideoView.stopDecoder();
        }
        if (mirrorOverlay != null && mirrorOverlay.getVisibility() == View.VISIBLE) {
            mirrorOverlay.setVisibility(View.GONE);
        }
    }

    private final MuseGadgetBleService.Listener directBleListener = new MuseGadgetBleService.Listener() {
        @Override public void onDirectBleStatus(String status) {
            musePairStatus = status;
            if ("sys".equals(currentMode())) renderHero();
        }
        @Override public void onDirectBleSubtitle(String revealedText) {
            if (mirrorSubtitleTv != null && mirrorOverlay != null && mirrorOverlay.getVisibility() == View.VISIBLE) {
                mirrorSubtitleTv.setText(revealedText);
            } else if (liveSubTv != null && revealedText != null && !revealedText.isEmpty()) {
                liveSubTv.setText(revealedText);
            }
        }
        @Override public void onDirectBleHaptic(MgProtocolCodec.HapticPlayRequest req) {
            if (vibrator == null || !vibrator.hasVibrator() || req == null || req.stepsMs.length == 0) return;
            try {
                long[] timings = new long[req.stepsMs.length + 1];
                timings[0] = 0L;
                for (int i = 0; i < req.stepsMs.length; i++) timings[i + 1] = req.stepsMs[i];
                vibrator.vibrate(VibrationEffect.createWaveform(timings, -1));
            } catch (Exception ignored) {
                buzz(VibrationEffect.EFFECT_CLICK);
            }
        }
        @Override public void onDirectBleAudioDown(byte[] pcmBytes, int dataType) {
            if (pcmBytes != null && pcmBytes.length > 0 && dataType != MgProtocolCodec.DATA_TYPE_LC3) {
                audio.playPcmChunk(pcmBytes, AudioEngine.CALL_RATE, false);
            }
        }
        @Override public void onDirectBleVideoStart(String mime, int w, int h) {
            if (mirrorOverlay != null && mirrorVideoView != null) {
                mirrorStatusTv.setText("BLE VIDEO " + w + "×" + h);
                mirrorOverlay.setVisibility(View.VISIBLE);
                mirrorVideoView.configure(mime, w, h);
                mirrorVideoView.startDecoder();
            }
        }
        @Override public void onDirectBleVideoFrame(byte[] au, int frameNum, boolean kf) {
            if (mirrorVideoView != null) mirrorVideoView.pushUnit(au);
        }
        @Override public void onDirectBleVideoStop() {
            if (mirrorVideoView != null) mirrorVideoView.resetStream();
        }
        @Override public void onDirectBleAssistantState(int stateCode) {
            String st = (stateCode == 1) ? "listening"
                    : (stateCode == 2) ? "thinking"
                    : (stateCode == 3) ? "speaking"
                    : "idle";
            if (activePresence != null) activePresence.setState(st);
            if (activePlushAvatar != null) activePlushAvatar.setState(st);
            if (activeMuseAvatar != null) activeMuseAvatar.setState(st);
        }
    };

    private void showAgentJobDetail(final JSONObject job) {
        if (job == null || agentDetailSheet == null) return;
        final String jobId = job.optString("job_id", "");
        final String status = job.optString("status", "queued");
        final String prompt = job.optString("prompt", "");
        final String worker = job.optString("worker", "default");
        final String wsName = job.optString("workspace", "");
        final String full = job.optString("result_full", "");
        final String tail = job.optString("log_tail", "");
        final String summary = job.optString("summary", "");
        final String vaultNote = job.optString("vault_note", "");

        final String badge = status.replace('_', ' ').toUpperCase() + " · " + worker.toUpperCase()
                + (!wsName.isEmpty() ? "@" + wsName.toUpperCase() : "");
        agentDetailHead.setText(badge);

        StringBuilder sb = new StringBuilder();
        sb.append("TASK\n").append(prompt).append("\n\n");
        String output = !full.isEmpty() ? full : (!tail.isEmpty() ? tail : summary);
        sb.append("OUTPUT\n").append(output);
        if (!vaultNote.isEmpty()) sb.append("\n\nVAULT: ").append(vaultNote);
        final String speakText = !full.isEmpty() ? full.substring(0, Math.min(full.length(), 600)) : summary;
        agentDetailBody.setText(sb.toString());

        agentDetailBtns.removeAllViews();
        TextView readBtn = makeActionBtn("▶ READ", ACCENT, BG);
        readBtn.setOnClickListener(v -> {
            agentDetailSheet.setVisibility(View.GONE);
            replayCardAudio(new CardStore.Card("agents", badge, speakText, vaultNote));
        });
        agentDetailBtns.addView(readBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        boolean active = "queued".equals(status) || "running".equals(status)
                || "awaiting_approval".equals(status) || "awaiting_answer".equals(status);
        if (active) {
            agentDetailBtns.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
            TextView cancelBtn = makeActionBtn("CANCEL", SURFACE_HI, REC_CORAL);
            cancelBtn.setOnClickListener(v -> {
                buzz(VibrationEffect.EFFECT_CLICK);
                gateway.sendAgentCancel(jobId);
                agentDetailSheet.setVisibility(View.GONE);
                showToastHud("JOB CANCELLED");
            });
            agentDetailBtns.addView(cancelBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        } else {
            agentDetailBtns.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
            TextView retryBtn = makeActionBtn("RETRY", SURFACE_HI, FG);
            retryBtn.setOnClickListener(v -> {
                buzz(VibrationEffect.EFFECT_CLICK);
                gateway.sendAgentRetry(jobId);
                agentDetailSheet.setVisibility(View.GONE);
                showToastHud("RETRY QUEUED");
            });
            agentDetailBtns.addView(retryBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }

        agentDetailSheet.setVisibility(View.VISIBLE);
    }

    private EditText makeDarkInput(String hint) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setTextColor(FG);
        et.setHintTextColor(DIM);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        et.setTypeface(Typeface.MONOSPACE);
        et.setSingleLine(true);
        et.setPadding(dp(12), dp(11), dp(12), dp(11));
        et.setBackground(rounded(SURFACE, BORDER, 8));
        return et;
    }

    private TextView makeGlassPill(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(FG);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setLetterSpacing(0.10f);
        tv.setPadding(dp(11), dp(6), dp(11), dp(6));
        tv.setBackground(rounded(0xAA0D0D10, 0x55F3EFE6, 16));
        return tv;
    }

    private TextView makeActionBtn(String label, int fill, int textColor) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setGravity(Gravity.CENTER);
        b.setTextColor(textColor);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        b.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        b.setLetterSpacing(0.11f);
        b.setPadding(dp(10), dp(10), dp(10), dp(10));
        b.setBackground(rounded(fill, fill == SURFACE ? BORDER : 0, 8));
        return b;
    }

    // ---- Mode switching & telemetry -----------------------------------------

    private boolean isSeeMode() {
        return "see".equals(MODES[activeModeIdx]);
    }

    private String currentMode() {
        return MODES[activeModeIdx];
    }

    private static final long SEE_DWELL_MS = 600L; // > WHEEL_COOLDOWN_MS (340), so steady scrolling passes SEE without opening the camera
    private static final long SEE_IDLE_PAUSE_MS = 90_000L;
    private boolean seePreviewIdlePaused = false;

    private final Runnable seeActivateRunnable = new Runnable() {
        @Override public void run() {
            if (!isSeeMode() || isFinishing()) return;
            if (hw != null) hw.setMotor(cameraAngle);
            camera.start(seePreview);
            dodgeCameraPrivacyBar();
            seePreviewIdlePaused = false;
            ui.removeCallbacks(seeIdleRunnable);
            ui.postDelayed(seeIdleRunnable, SEE_IDLE_PAUSE_MS);
        }
    };

    /** A live viewfinder nobody is touching is a camera sensor and ISP burning battery. */
    private final Runnable seeIdleRunnable = new Runnable() {
        @Override public void run() {
            if (!isSeeMode()) return;
            if (!"idle".equals(turnState) || audio.isRecording()) {
                ui.postDelayed(this, SEE_IDLE_PAUSE_MS);
                return;
            }
            camera.stop();
            seePreviewIdlePaused = true;
            showToastHud("PREVIEW PAUSED · TOUCH TO WAKE");
        }
    };

    /**
     * Opening the camera makes Android show the status bar (clock plus the
     * green camera privacy chip) over our fullscreen UI for a few seconds,
     * without any insets callback to the app. Slide the top strip below it for
     * that window so the mode name and battery stay readable.
     */
    private void dodgeCameraPrivacyBar() {
        if (topStrip == null) return;
        int barH = 0;
        try {
            WindowInsets wi = getWindow().getDecorView().getRootWindowInsets();
            if (wi != null) barH = wi.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top;
        } catch (Exception ignored) { }
        if (barH <= 0) return;
        topStrip.animate().translationY(barH).setDuration(160).start();
        ui.removeCallbacks(undodgePrivacyBar);
        ui.postDelayed(undodgePrivacyBar, 6000L); // measured: the bar hides within ~5 s
    }

    private final Runnable undodgePrivacyBar = () -> {
        if (topStrip != null) topStrip.animate().translationY(0).setDuration(200).start();
    };

    private void switchMode(int idx, boolean haptic, boolean showHud) {
        int clamped = Math.max(0, Math.min(idx, MODES.length - 1));
        boolean changed = clamped != activeModeIdx;
        activeModeIdx = clamped;

        if (haptic && changed) {
            buzz(VibrationEffect.EFFECT_TICK);
            if (sound != null) sound.playWheelTick();
        }

        topModeNum.setText(MODE_NUMS[activeModeIdx]);
        topModeName.setText(MODE_NAMES[activeModeIdx]);
        topModeName.setContentDescription("mode:" + MODES[activeModeIdx] + ":selected");
        wheelDial.setActiveIndex(activeModeIdx);

        if (showHud && changed) {
            ui.removeCallbacks(hideHudRunnable);
            modeHudPill.setText(MODE_NUMS[activeModeIdx] + " / " + MODE_NAMES[activeModeIdx]);
            modeHudPill.setVisibility(View.VISIBLE);
            modeHudPill.setAlpha(0f);
            modeHudPill.animate().alpha(1f).setDuration(90).start();
            ui.postDelayed(hideHudRunnable, 650L);
        }

        // Motorized camera privacy lifecycle
        if (isSeeMode()) {
            seeLayer.setVisibility(View.VISIBLE);
            seeFlipPill.setText(cameraAngle == 180 ? "180°" : "0°");
            if (seeTorchPill != null) {
                seeTorchPill.setTextColor(FG);
                seeTorchPill.setBackground(rounded(0xAA0D0D10, 0x55F3EFE6, 16));
            }
            // Start the motor and camera only once the wheel settles on SEE,
            // not while scrolling past it on the way to another mode.
            ui.removeCallbacks(seeActivateRunnable);
            ui.postDelayed(seeActivateRunnable, SEE_DWELL_MS);
            if (latestSeeCard != null) {
                seeAnswerTitle.setText(latestSeeCard.title.toUpperCase());
                seeAnswerBody.setText(latestSeeCard.body);
                seeAnswerSheet.setVisibility(View.VISIBLE);
            }
        } else {
            ui.removeCallbacks(seeActivateRunnable);
            ui.removeCallbacks(seeIdleRunnable);
            seePreviewIdlePaused = false;
            camera.stop();
            seeLayer.setVisibility(View.GONE);
            if (hw != null) hw.setMotor(90);
        }

        if ("memo".equals(currentMode()) && gateway != null && gateway.isConnected()) {
            refreshVaultNotes();
        }
        if ("agents".equals(currentMode()) && gateway != null && gateway.isConnected()) {
            gateway.requestAgentList();
        }
        if ("sys".equals(currentMode())) {
            loadInstalledApps(); // Always fresh so newly installed apps (like Tailscale) appear immediately
        }

        renderCueBar();
        renderHero();
    }

    private void renderTopTelemetry() {
        String gwDot = gwConnected ? "●" : "○";
        String macDot = bridgeOnline ? "◆" : "◇";
        int q = offlineQueue.count();
        String qPart = q > 0 ? (" Q" + q) : "";
        TimerManager.TimerItem soonest = timerManager != null ? timerManager.getSoonest() : null;
        String tPart = soonest != null ? (" ⏱" + soonest.formatRemaining()) : "";
        String dockPart = (usbPlugged && config != null && config.isDockModeEnabled()) ? "⚡" : "";
        String bat = batteryPct >= 0 ? (dockPart + batteryPct + "%") : "--";
        topTelemetry.setText(gwDot + " " + macDot + qPart + tPart + "  " + bat);
        topTelemetry.setTextColor(gwConnected ? FG_SOFT : REC_CORAL);
    }

    private void renderCueBar() {
        String m = currentMode();
        if ("sys".equals(m)) {
            cueBar.setVisibility(View.GONE);
            return;
        }
        cueBar.setVisibility(View.VISIBLE);
        cueBar.setBackgroundColor(isSeeMode() ? 0xCC08080A : BG);

        if ("listening".equals(turnState)) {
            cueHairline.setBackgroundColor(REC_CORAL);
            cueText.setTextColor(REC_CORAL);
            cueText.setText(handsFreeRecording
                    ? "● REC LOCKED · TAP HERE TO SEND"
                    : "● LISTENING · RELEASE TO SEND");
        } else if ("thinking".equals(turnState)) {
            cueHairline.setBackgroundColor(ACCENT);
            cueText.setTextColor(ACCENT);
            cueText.setText(!activeToolLabel.isEmpty() ? activeToolLabel : "THINKING…");
        } else if ("speaking".equals(turnState)) {
            cueHairline.setBackgroundColor(FG);
            cueText.setTextColor(FG);
            cueText.setText("SPEAKING · SHORT PRESS TO STOP");
        } else {
            cueHairline.setBackgroundColor(BORDER);
            cueText.setTextColor(DIM);
            if ("ask".equals(m)) cueText.setText("HOLD SIDE · OR TAP TO LOCK");
            else if ("see".equals(m)) {
                if ("doc".equals(seeSubMode)) cueText.setText("HOLD SIDE · SCAN DOC / RECEIPT");
                else if ("qr".equals(seeSubMode)) cueText.setText("HOLD SIDE · SCAN QR / BARCODE");
                else cueText.setText("HOLD SIDE · SNAP & ASK");
            }
            else if ("memo".equals(m)) cueText.setText(gwConnected ? "HOLD OR TAP · RECORD MEMO" : "HOLD OR TAP · OFFLINE MEMO");
            else if ("agents".equals(m)) cueText.setText("HOLD OR TAP · AGENT TASK");
            else if ("interp".equals(m)) cueText.setText("HOLD SIDE · SPEAK EN ⇄ " + interpLang.toUpperCase());
        }
    }

    private void updateClockTexts() {
        Date now = new Date();
        if (heroClockTv != null) heroClockTv.setText(DateFormat.format("HH:mm", now));
        if (heroDateTv != null) {
            heroDateTv.setText(DateFormat.format("EEE · dd MMM", now).toString().toUpperCase());
        }
    }

    // ---- Hero rendering per Mode --------------------------------------------

    private void renderHero() {
        heroSlot.removeAllViews();
        heroClockTv = null;
        heroDateTv = null;
        heroTimerPillTv = null;
        activeScrollView = null;
        activePresence = null;
        activePlushAvatar = null;
        activeMuseAvatar = null;
        activeVis = null;
        activeReel = null;
        activeMemoWave = null;
        memoTimerTv = null;
        liveSubTv = null;
        liveCaptionCard = null;
        liveCaptionBadgeTv = null;
        liveCaptionScroll = null;
        liveCaptionTv = null;

        String m = currentMode();
        if ("see".equals(m)) {
            // Transparent hero — full-bleed camera viewfinder owns the screen
            if (!"idle".equals(turnState)) {
                LinearLayout overlay = new LinearLayout(this);
                overlay.setOrientation(LinearLayout.VERTICAL);
                overlay.setGravity(Gravity.CENTER_HORIZONTAL);
                overlay.setPadding(dp(20), dp(10), dp(24), 0);
                activeVis = new InstrumentVisualizerView(this);
                activeVis.setState(turnState);
                overlay.addView(activeVis, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(32)));
                heroSlot.addView(overlay, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));
            }
            return;
        }

        View hero;
        if ("ask".equals(m)) hero = buildAskHero();
        else if ("memo".equals(m)) hero = buildMemoHero();
        else if ("agents".equals(m)) hero = buildAgentsHero();
        else if ("interp".equals(m)) hero = buildInterpHero();
        else hero = buildSysHero();

        hero.setAlpha(0f);
        heroSlot.addView(hero, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        hero.animate().alpha(1f).setDuration(140).start();
    }

    private View buildAskHero() {
        boolean busy = !"idle".equals(turnState);
        if (!busy && !proactiveMessage.isEmpty()) {
            return buildProactiveBriefingHero();
        }
        if (!busy && (askCards.isEmpty() || askCardIdx < 0)) {
            // 3D companion robot Edison taking center stage + compact editorial clock
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER_HORIZONTAL);
            col.setPadding(dp(12), dp(0), dp(18), dp(6));

            heroClockTv = new TextView(this);
            heroClockTv.setTextColor(FG);
            heroClockTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f);
            heroClockTv.setTypeface(Typeface.create("sans-serif-thin", Typeface.NORMAL));
            heroClockTv.setLetterSpacing(-0.01f);
            heroClockTv.setGravity(Gravity.CENTER);

            heroDateTv = new TextView(this);
            heroDateTv.setTextColor(DIM);
            heroDateTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
            heroDateTv.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
            heroDateTv.setLetterSpacing(0.18f);
            heroDateTv.setGravity(Gravity.CENTER);

            View avatarView = createActiveAvatarView("idle", () -> {
                buzz(VibrationEffect.EFFECT_TICK);
                if (activePresence != null) activePresence.triggerWakeRipple();
                if (activeMuseAvatar != null) activeMuseAvatar.triggerPetBounce();
            });

            TextView modelTag = new TextView(this);
            boolean canSwitch = gwConnected && availableEngines.size() > 1;
            String sideTag = !museSessionId.isEmpty() ? " · SIDE" : "";
            modelTag.setText(shortProviderLabel() + sideTag + (canSwitch ? " ⇄" : ""));
            modelTag.setTextColor(gwConnected ? (canSwitch ? ACCENT : DIM) : REC_CORAL);
            modelTag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            modelTag.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
            modelTag.setLetterSpacing(0.16f);
            modelTag.setGravity(Gravity.CENTER);
            modelTag.setPadding(dp(10), dp(4), dp(10), dp(4));
            if (canSwitch) {
                modelTag.setOnClickListener(v -> cycleActiveEngine());
            }

            col.addView(heroClockTv);
            col.addView(heroDateTv);

            TimerManager.TimerItem activeTmr = timerManager != null ? timerManager.getSoonest() : null;
            if (activeTmr != null) {
                heroTimerPillTv = makeGlassPill("⏱ " + activeTmr.formatRemaining() + " · " + activeTmr.label.toUpperCase() + "  ✕");
                heroTimerPillTv.setTextColor(ACCENT);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                tlp.topMargin = dp(4);
                final String tmrId = activeTmr.id;
                heroTimerPillTv.setOnClickListener(v -> {
                    buzz(VibrationEffect.EFFECT_TICK);
                    timerManager.cancel(tmrId);
                    showToastHud("TIMER CANCELLED");
                    renderHero();
                });
                col.addView(heroTimerPillTv, tlp);
            }

            col.addView(avatarView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            col.addView(modelTag);

            if (!pendingOptChoices.isEmpty() || !askCards.isEmpty() || (musePaired && gwConnected)) {
                LinearLayout pillRow = new LinearLayout(this);
                pillRow.setOrientation(LinearLayout.HORIZONTAL);
                pillRow.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                plp.topMargin = dp(6);

                if (musePaired && gwConnected) {
                    TextView callBtn = makeGlassPill("CALL");
                    callBtn.setTextColor(OK_GREEN);
                    callBtn.setOnClickListener(v -> startMuseCall("voice"));
                    pillRow.addView(callBtn);

                    pillRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
                    TextView vidBtn = makeGlassPill("VIDEO");
                    vidBtn.setTextColor(ACCENT);
                    vidBtn.setOnClickListener(v -> startMuseCall("video"));
                    pillRow.addView(vidBtn);
                }
                if (!pendingOptChoices.isEmpty()) {
                    if (pillRow.getChildCount() > 0) {
                        pillRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
                    }
                    TextView optBtn = makeGlassPill("OPT (" + pendingOptChoices.size() + ")");
                    optBtn.setTextColor(ACCENT);
                    optBtn.setOnClickListener(v -> reopenPendingOptionOverlay());
                    pillRow.addView(optBtn);
                }
                if (!askCards.isEmpty()) {
                    if (pillRow.getChildCount() > 0) {
                        pillRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
                    }
                    TextView lastBtn = makeGlassPill("LAST (" + askCards.size() + ")");
                    lastBtn.setOnClickListener(v -> {
                        askCardIdx = askCards.size() - 1;
                        renderHero();
                    });
                    pillRow.addView(lastBtn);
                }
                col.addView(pillRow, plp);
            }

            updateClockTexts();
            return col;
        }

        // Active 3D avatar (listening/thinking full-screen OR speaking + accessible live captions card)
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(12), dp(2), dp(20), dp(6));

        boolean hasLiveSpeakingCaption = "speaking".equals(turnState) && !captionFullText.isEmpty();
        if (busy && ("listening".equals(turnState) || "thinking".equals(turnState)
                || (!hasLiveSpeakingCaption && (askCards.isEmpty() || askCardIdx < 0)))) {
            View avatarView = createActiveAvatarView(turnState, null);
            col.addView(avatarView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            LinearLayout statusPill = new LinearLayout(this);
            statusPill.setOrientation(LinearLayout.VERTICAL);
            statusPill.setPadding(dp(12), dp(8), dp(12), dp(8));
            GradientDrawable pillBg = new GradientDrawable();
            pillBg.setColor(0xFF131217);
            pillBg.setCornerRadius(dp(12));
            pillBg.setStroke(dp(1), "listening".equals(turnState) ? 0xFF7A352C : 0xFF4A3A1E);
            statusPill.setBackground(pillBg);

            liveSubTv = new TextView(this);
            if ("listening".equals(turnState)) {
                liveSubTv.setText("● LISTENING…");
                liveSubTv.setTextColor(REC_CORAL);
            } else if (!activeToolLabel.isEmpty()) {
                liveSubTv.setText(!liveTranscript.isEmpty()
                        ? ("YOU: \"" + liveTranscript + "\"\n● " + activeToolLabel)
                        : ("● " + activeToolLabel));
                liveSubTv.setTextColor(ACCENT);
            } else if (!liveTranscript.isEmpty()) {
                liveSubTv.setText("YOU: \"" + liveTranscript + "\"\nTHINKING…");
                liveSubTv.setTextColor(0xFFF5F2EB);
            } else {
                liveSubTv.setText("● THINKING…");
                liveSubTv.setTextColor(ACCENT);
            }
            liveSubTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
            liveSubTv.setGravity(Gravity.CENTER);
            liveSubTv.setLineSpacing(dp(3), 1f);
            statusPill.addView(liveSubTv);
            col.addView(statusPill);
            return col;
        }

        // Split hero: Expressive talking avatar on top + high-contrast Live Captions card below
        View splitAvatar = createActiveAvatarView(turnState, () -> {
            buzz(VibrationEffect.EFFECT_TICK);
            if ("speaking".equals(turnState)) {
                if (activePresence != null) activePresence.triggerWakeRipple();
                if (activeMuseAvatar != null) activeMuseAvatar.triggerPetBounce();
            } else {
                askCardIdx = -1;
                renderHero();
            }
        });
        col.addView(splitAvatar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.94f));

        boolean hasCard = !askCards.isEmpty() && askCardIdx >= 0 && askCardIdx < askCards.size();
        if (hasCard || hasLiveSpeakingCaption) {
            final CardStore.Card c = hasCard ? askCards.get(askCardIdx) : null;

            liveCaptionCard = new LinearLayout(this);
            liveCaptionCard.setOrientation(LinearLayout.VERTICAL);
            liveCaptionCard.setPadding(dp(12), dp(8), dp(12), dp(10));
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.06f);
            cardLp.topMargin = dp(4);

            // Caption header bar: live ● SPEAKING / ✓ EDISON badge + replay + history arrows + close
            LinearLayout hdr = new LinearLayout(this);
            hdr.setOrientation(LinearLayout.HORIZONTAL);
            hdr.setGravity(Gravity.CENTER_VERTICAL);
            hdr.setPadding(0, 0, 0, dp(6));

            liveCaptionBadgeTv = new TextView(this);
            liveCaptionBadgeTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            liveCaptionBadgeTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            liveCaptionBadgeTv.setLetterSpacing(0.12f);
            hdr.addView(liveCaptionBadgeTv, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (c != null) {
                TextView replayBtn = new TextView(this);
                replayBtn.setText("▶");
                replayBtn.setTextColor(gwConnected ? ACCENT : DIM);
                replayBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                replayBtn.setPadding(dp(8), dp(2), dp(8), dp(2));
                replayBtn.setOnClickListener(v -> replayCardAudio(c));
                hdr.addView(replayBtn);
            }

            TextView newChatBtn = new TextView(this);
            newChatBtn.setText("↺");
            newChatBtn.setTextColor(gwConnected ? FG_SOFT : DIM);
            newChatBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            newChatBtn.setPadding(dp(6), dp(2), dp(6), dp(2));
            newChatBtn.setOnClickListener(v -> resetConversationSession());
            hdr.addView(newChatBtn);

            if (hasCard && askCards.size() > 1) {
                TextView prev = makePagerArrow("◀", askCardIdx > 0, () -> {
                    if (askCardIdx > 0) {
                        captionActive = false;
                        ui.removeCallbacks(captionTick);
                        askCardIdx--;
                        renderHero();
                    }
                });
                TextView cnt = new TextView(this);
                cnt.setText((askCardIdx + 1) + "/" + askCards.size());
                cnt.setTextColor(DIM);
                cnt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
                cnt.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
                cnt.setPadding(dp(4), 0, dp(4), 0);
                TextView next = makePagerArrow("▶", askCardIdx < askCards.size() - 1, () -> {
                    if (askCardIdx < askCards.size() - 1) {
                        captionActive = false;
                        ui.removeCallbacks(captionTick);
                        askCardIdx++;
                        renderHero();
                    }
                });
                hdr.addView(prev);
                hdr.addView(cnt);
                hdr.addView(next);
            }

            TextView closeBtn = new TextView(this);
            closeBtn.setText("✕");
            closeBtn.setTextColor(DIM);
            closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            closeBtn.setPadding(dp(10), dp(2), dp(2), dp(2));
            closeBtn.setOnClickListener(v -> {
                buzz(VibrationEffect.EFFECT_TICK);
                askCardIdx = -1;
                renderHero();
            });
            hdr.addView(closeBtn);
            liveCaptionCard.addView(hdr);

            // High-contrast scrollable live captions text
            liveCaptionScroll = new ScrollView(this);
            liveCaptionScroll.setVerticalScrollBarEnabled(true);
            liveCaptionTv = new TextView(this);
            liveCaptionTv.setTextColor(0xFFF7F4EC);
            liveCaptionTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
            liveCaptionTv.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            liveCaptionTv.setLineSpacing(dp(5), 1f);
            liveCaptionTv.setPadding(0, dp(2), 0, dp(10));
            liveCaptionScroll.addView(liveCaptionTv);
            liveCaptionCard.addView(liveCaptionScroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            col.addView(liveCaptionCard, cardLp);

            // Populate caption text & preserve live highlight progress while speaking!
            if (c != null && !"speaking".equals(turnState)) {
                captionFullText = (c.body == null) ? "" : c.body;
                captionActive = false;
                captionCharProgress = captionFullText.length();
            } else if (c != null && captionFullText.isEmpty()) {
                captionFullText = (c.body == null) ? "" : c.body;
            }
            updateCaptionBadge();
            renderLiveCaptionSpan();
        }

        return col;
    }

    /**
     * The hero is rebuilt on most state changes. Reusing one avatar view keeps
     * its GL thread and EGL context alive instead of tearing them down and
     * rebuilding meshes each time (see MusePlush3DView surface retention).
     */
    private MusePlush3DView heroPlush;
    private EdisonAvatarView heroEdison;

    private MusePlush3DView obtainHeroPlush() {
        MusePlush3DView pv = heroPlush;
        if (pv == null) {
            pv = new MusePlush3DView(this);
            heroPlush = pv;
        } else {
            detachFromParent(pv);
            pv.resetForReuse();
        }
        return pv;
    }

    private EdisonAvatarView obtainHeroEdison() {
        EdisonAvatarView av = heroEdison;
        if (av == null) {
            av = new EdisonAvatarView(this);
            heroEdison = av;
        } else {
            detachFromParent(av);
            av.setOnClickListener(null);
        }
        return av;
    }

    private static void detachFromParent(View v) {
        android.view.ViewParent parent = v.getParent();
        if (parent instanceof ViewGroup) ((ViewGroup) parent).removeView(v);
    }

    private View createActiveAvatarView(String state, Runnable onTap) {
        String src = config != null ? config.getAvatarSource() : "plush";
        boolean wantMuse = ("muse".equals(src) || "pixel".equals(src)) && musePaired;
        if (wantMuse) {
            activePresence = null;
            activePlushAvatar = null;
            MuseAvatarView mv = new MuseAvatarView(this);
            mv.setPixelMode("pixel".equals(src));
            mv.setState(state);
            mv.loadFromGateway(config.getGatewayHttpUrl() + "/api/muse/avatar/still", config.getDeviceToken());
            if (onTap != null) mv.setOnClickListener(v -> onTap.run());
            activeMuseAvatar = mv;
            return mv;
        }
        if ("plush".equals(src) || (!"edison".equals(src) && !wantMuse)) {
            activePresence = null;
            activeMuseAvatar = null;
            MusePlush3DView pv = obtainHeroPlush();
            if (config != null) pv.setOutfitIndex(config.getEdisonOutfit());
            pv.setThemeAccentColor(ACCENT);
            pv.setInteractionListener(bigJump -> ui.post(() -> {
                buzz(bigJump ? VibrationEffect.EFFECT_DOUBLE_CLICK : VibrationEffect.EFFECT_CLICK);
                if (sound != null) {
                    if (bigJump) sound.playNotify();
                    else sound.playWheelTick();
                }
            }));
            activePlushAvatar = pv;
            syncEdisonMicroLife();
            pv.setState(state);
            return pv;
        }
        activePlushAvatar = null;
        activeMuseAvatar = null;
        EdisonAvatarView av = obtainHeroEdison();
        if (config != null) av.setOutfitIndex(config.getEdisonOutfit());
        activePresence = av;
        syncEdisonMicroLife();
        av.setState(state);
        if (onTap != null) av.setOnClickListener(v -> onTap.run());
        return av;
    }

    private TextView makePagerArrow(String glyph, boolean enabled, Runnable onTap) {
        TextView tv = new TextView(this);
        tv.setText(glyph);
        tv.setTextColor(enabled ? FG : BORDER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setPadding(dp(8), dp(2), dp(8), dp(2));
        if (enabled && onTap != null) {
            tv.setOnClickListener(v -> {
                buzz(VibrationEffect.EFFECT_TICK);
                onTap.run();
            });
        }
        return tv;
    }

    private void updateCaptionBadge() {
        boolean speaking = "speaking".equals(turnState);
        if (liveCaptionBadgeTv != null) {
            liveCaptionBadgeTv.setText(speaking ? "● LIVE CAPTIONS" : "✓ EDISON");
            liveCaptionBadgeTv.setTextColor(speaking ? ACCENT : OK_GREEN);
        }
        if (liveCaptionCard != null) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF131217);
            bg.setCornerRadius(dp(14));
            bg.setStroke(dp(speaking ? 2 : 1), speaking ? 0xFF7A561E : 0xFF2B2926);
            liveCaptionCard.setBackground(bg);
        }
    }

    private void renderLiveCaptionSpan() {
        if (liveCaptionTv == null) return;
        String text = (captionFullText == null) ? "" : captionFullText;
        int len = text.length();
        if (len == 0) {
            liveCaptionTv.setText("");
            return;
        }
        if (!captionActive || !"speaking".equals(turnState)) {
            liveCaptionTv.setText(text);
            liveCaptionTv.setTextColor(0xFFF7F4EC);
            return;
        }

        int pos = Math.max(0, Math.min(len - 1, (int) captionCharProgress));
        // Snap cleanly to whole word boundaries so the active word pops in gold!
        int wordStart = pos;
        while (wordStart > 0 && !Character.isWhitespace(text.charAt(wordStart - 1))) {
            wordStart--;
        }
        int wordEnd = pos + 1;
        while (wordEnd < len && !Character.isWhitespace(text.charAt(wordEnd))) {
            wordEnd++;
        }

        SpannableStringBuilder sb = new SpannableStringBuilder(text);
        if (wordStart > 0) {
            sb.setSpan(new ForegroundColorSpan(0xFFF7F4EC), 0, wordStart, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (wordEnd > wordStart) {
            sb.setSpan(new ForegroundColorSpan(ACCENT), wordStart, wordEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new StyleSpan(Typeface.BOLD), wordStart, wordEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (wordEnd < len) {
            sb.setSpan(new ForegroundColorSpan(0xFF6F6A62), wordEnd, len, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        liveCaptionTv.setText(sb);

        // Smoothly auto-scroll to keep the currently spoken line centered in the caption box
        final int targetOffset = wordEnd;
        if (liveCaptionScroll != null) {
            liveCaptionTv.post(() -> {
                if (liveCaptionTv == null || liveCaptionScroll == null) return;
                Layout layout = liveCaptionTv.getLayout();
                if (layout == null) return;
                int line = layout.getLineForOffset(Math.min(targetOffset, liveCaptionTv.length()));
                int lineTop = layout.getLineTop(line);
                int scrollH = liveCaptionScroll.getHeight();
                if (scrollH > 0) {
                    int desiredY = Math.max(0, lineTop - (scrollH / 3));
                    liveCaptionScroll.smoothScrollTo(0, desiredY);
                }
            });
        }
    }

    /**
     * Muse Charm Proactive Briefing / Suggestion Card (Image 1!):
     * Tinted uppercase tag pill + crisp centered suggestion prompt + 3D Muse Charm with contextual prop
     * (e.g. 3D red umbrella + rain for weather, 3D headphones + laptop for work/tasks).
     */
    private View buildProactiveBriefingHero() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(16), dp(8), dp(22), dp(6));

        boolean isWeather = (proactiveProp == MusePlush3DView.PROP_UMBRELLA);
        int tagBg = isWeather ? 0xFF33111C : ACCENT_DEEP;
        int tagFg = isWeather ? 0xFFEA6E88 : ACCENT;

        TextView tagPill = new TextView(this);
        tagPill.setText(proactiveTag.isEmpty() ? "MUSE BRIEF" : proactiveTag.toUpperCase());
        tagPill.setTextColor(tagFg);
        tagPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tagPill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tagPill.setLetterSpacing(0.20f);
        tagPill.setGravity(Gravity.CENTER);
        tagPill.setPadding(dp(16), dp(6), dp(16), dp(6));
        tagPill.setBackground(rounded(tagBg, 0, 20));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.bottomMargin = dp(10);
        col.addView(tagPill, tlp);

        TextView msgTv = new TextView(this);
        msgTv.setText(proactiveMessage);
        msgTv.setTextColor(0xFFF8F6F2);
        msgTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        msgTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        msgTv.setGravity(Gravity.CENTER);
        msgTv.setLineSpacing(dp(3), 1f);
        msgTv.setMaxLines(4);
        msgTv.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(msgTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        MusePlush3DView pv = obtainHeroPlush();
        if (config != null) pv.setOutfitIndex(config.getEdisonOutfit());
        pv.setThemeAccentColor(ACCENT);
        pv.setActivityProp(proactiveProp);
        pv.setState("idle");
        pv.setEmotion(currentEmotion);
        pv.setInteractionListener(bigJump -> ui.post(() -> {
            buzz(bigJump ? VibrationEffect.EFFECT_DOUBLE_CLICK : VibrationEffect.EFFECT_CLICK);
            if (sound != null) {
                if (bigJump) sound.playNotify();
                else sound.playWheelTick();
            }
        }));
        activePlushAvatar = pv;
        col.addView(pv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);

        TextView replyBtn = makeGlassPill("● REPLY");
        replyBtn.setTextColor(ACCENT);
        replyBtn.setOnClickListener(v -> {
            buzz(VibrationEffect.EFFECT_CLICK);
            proactiveMessage = "";
            proactiveTag = "";
            handsFreeRecording = true;
            startPttTurn();
        });

        TextView dismissBtn = makeGlassPill("DISMISS");
        dismissBtn.setTextColor(DIM);
        dismissBtn.setOnClickListener(v -> {
            buzz(VibrationEffect.EFFECT_TICK);
            proactiveMessage = "";
            proactiveTag = "";
            proactiveProp = MusePlush3DView.PROP_NONE;
            renderHero();
        });

        btnRow.addView(replyBtn);
        btnRow.addView(new View(this), new LinearLayout.LayoutParams(dp(8), 1));
        btnRow.addView(dismissBtn);
        col.addView(btnRow);
        return col;
    }

    private View buildMemoHero() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), dp(6), dp(22), dp(8));

        if ("listening".equals(turnState)) {
            // Vibrant Solar Yellow LIVE Note-Taker Recorder Card (exact Image 2 design!)
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setBackground(rounded(0xFFFFCC00, 0, 26));
            card.setPadding(dp(14), dp(16), dp(14), dp(14));

            // Top Row: Left circular amber waveform badge + Right circular pitch-black Note-Taker Muse portrait!
            LinearLayout topRow = new LinearLayout(this);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER);

            activeMemoWave = new LiveWaveformView(this);
            activeMemoWave.setColors(0xFFF2AA00, 0xFF281800);
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(dp(98), dp(98));
            topRow.addView(activeMemoWave, wlp);

            topRow.addView(new View(this), new LinearLayout.LayoutParams(dp(12), 1));

            FrameLayout portraitFrame = new FrameLayout(this);
            GradientDrawable circBg = new GradientDrawable();
            circBg.setShape(GradientDrawable.OVAL);
            circBg.setColor(0xFF060608);
            portraitFrame.setBackground(circBg);
            portraitFrame.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(View v, android.graphics.Outline outline) {
                    outline.setOval(0, 0, v.getWidth(), v.getHeight());
                }
            });
            portraitFrame.setClipToOutline(true);

            MusePlush3DView noteMuse = obtainHeroPlush();
            if (config != null) noteMuse.setOutfitIndex(config.getEdisonOutfit());
            noteMuse.setBackgroundRgb(0.02f, 0.02f, 0.03f);
            noteMuse.setActivityProp(MusePlush3DView.PROP_NOTETAKER);
            noteMuse.setAutoThinkLaptop(false);
            noteMuse.setInteractiveEnabled(false);
            noteMuse.setState("listening");
            activePlushAvatar = noteMuse;
            portraitFrame.addView(noteMuse, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            topRow.addView(portraitFrame, new LinearLayout.LayoutParams(dp(98), dp(98)));
            card.addView(topRow, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // Middle Row: Vermilion-red LIVE badge + crisp tabular "00 MIN 00 SEC" counter
            LinearLayout timerRow = new LinearLayout(this);
            timerRow.setOrientation(LinearLayout.HORIZONTAL);
            timerRow.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            trlp.topMargin = dp(20);
            trlp.bottomMargin = dp(20);

            TextView liveBadge = new TextView(this);
            liveBadge.setText("LIVE");
            liveBadge.setTextColor(Color.WHITE);
            liveBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            liveBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            liveBadge.setLetterSpacing(0.12f);
            liveBadge.setPadding(dp(12), dp(5), dp(12), dp(5));
            liveBadge.setBackground(rounded(0xFFF03C18, 0, 8));
            timerRow.addView(liveBadge);

            timerRow.addView(new View(this), new LinearLayout.LayoutParams(dp(12), 1));

            memoTimerTv = new TextView(this);
            memoTimerTv.setText("00 MIN  00 SEC");
            memoTimerTv.setTextColor(0xFF1F1400);
            memoTimerTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
            memoTimerTv.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            timerRow.addView(memoTimerTv);
            card.addView(timerRow, trlp);

            // Spacer
            card.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1f));

            // Bottom Tactile Pause/Stop & Save Pill Button (exact Image 2 bold amber pill with dark || icon!)
            TextView pauseBtn = new TextView(this);
            pauseBtn.setText("❚❚");
            pauseBtn.setTextColor(0xFF281800);
            pauseBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f);
            pauseBtn.setTypeface(Typeface.DEFAULT_BOLD);
            pauseBtn.setGravity(Gravity.CENTER);
            pauseBtn.setBackground(rounded(0xFFF2AA00, 0, 32));
            pauseBtn.setOnClickListener(v -> {
                buzz(VibrationEffect.EFFECT_CLICK);
                finishPttTurn(false);
            });
            card.addView(pauseBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(64)));

            col.addView(card, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            ui.removeCallbacks(recTimerTick);
            ui.post(recTimerTick);
            return col;
        }

        // Quick-launch solar yellow LIVE NOTE strip right at top of 03 MEMO
        LinearLayout quickRec = new LinearLayout(this);
        quickRec.setOrientation(LinearLayout.HORIZONTAL);
        quickRec.setGravity(Gravity.CENTER_VERTICAL);
        quickRec.setBackground(rounded(0xFFFFCC00, 0, 12));
        quickRec.setPadding(dp(12), dp(8), dp(12), dp(8));
        quickRec.setOnClickListener(v -> {
            buzz(VibrationEffect.EFFECT_CLICK);
            handsFreeRecording = true;
            startPttTurn();
        });
        TextView qrDot = new TextView(this);
        qrDot.setText("LIVE");
        qrDot.setTextColor(Color.WHITE);
        qrDot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        qrDot.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        qrDot.setPadding(dp(7), dp(2), dp(7), dp(2));
        qrDot.setBackground(rounded(0xFFF03C18, 0, 6));
        quickRec.addView(qrDot);
        TextView qrTxt = new TextView(this);
        qrTxt.setText("  START LIVE NOTE-TAKER");
        qrTxt.setTextColor(0xFF221500);
        qrTxt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        qrTxt.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        qrTxt.setLetterSpacing(0.08f);
        quickRec.addView(qrTxt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView qrPlay = new TextView(this);
        qrPlay.setText("●");
        qrPlay.setTextColor(0xFFF03C18);
        qrPlay.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        quickRec.addView(qrPlay);
        LinearLayout.LayoutParams qrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qrlp.bottomMargin = dp(8);
        col.addView(quickRec, qrlp);

        // Vault 2.0 compact folder filter strip (ALL / MEMO / LIST / SEE / DAY)
        if (gwConnected) {
            LinearLayout filterRow = new LinearLayout(this);
            filterRow.setOrientation(LinearLayout.HORIZONTAL);
            filterRow.setGravity(Gravity.CENTER_VERTICAL);
            filterRow.setPadding(0, 0, 0, dp(8));

            final String[] fKeys = { "all", "memos", "lists", "vision", "daily" };
            final String[] fLabs = { "ALL", "MEMO", "LIST", "SEE", "DAY" };
            for (int i = 0; i < fKeys.length; i++) {
                final String fk = fKeys[i];
                boolean active = fk.equals(vaultFolderFilter);
                TextView pill = new TextView(this);
                pill.setText(fLabs[i]);
                pill.setGravity(Gravity.CENTER);
                pill.setTextColor(active ? BG : FG_SOFT);
                pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
                pill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                pill.setLetterSpacing(0.08f);
                pill.setPadding(dp(4), dp(5), dp(4), dp(5));
                pill.setBackground(rounded(active ? ACCENT : SURFACE, active ? 0 : BORDER, 6));
                pill.setOnClickListener(v -> {
                    if (!fk.equals(vaultFolderFilter)) {
                        buzz(VibrationEffect.EFFECT_TICK);
                        vaultFolderFilter = fk;
                        vaultNoteIdx = 0;
                        refreshVaultNotes();
                    } else {
                        refreshVaultNotes();
                    }
                });
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (i > 0) plp.setMarginStart(dp(4));
                filterRow.addView(pill, plp);
            }
            col.addView(filterRow);
        }

        // Prefer live VPS Vault notes when connected; fall back seamlessly to local memoCards offline
        if (gwConnected && !vaultNotes.isEmpty()) {
            int idx = Math.max(0, Math.min(vaultNoteIdx, vaultNotes.size() - 1));
            vaultNoteIdx = idx;
            final JSONObject note = vaultNotes.get(idx);
            final String noteId = note.optString("id", "");
            final String title = note.optString("title", "Note");
            final String bodyText = note.optString("body", "");
            final String relPath = note.optString("relPath", "");

            LinearLayout reelRow = new LinearLayout(this);
            reelRow.setOrientation(LinearLayout.HORIZONTAL);
            reelRow.setGravity(Gravity.CENTER_VERTICAL);
            reelRow.setPadding(0, 0, 0, dp(4));

            activeReel = new TapeReelView(this);
            activeReel.setRecording(false);
            activeReel.setOnClickListener(v -> {
                handsFreeRecording = true;
                startPttTurn();
            });
            reelRow.addView(activeReel, new LinearLayout.LayoutParams(dp(38), dp(38)));

            LinearLayout hdr = new LinearLayout(this);
            hdr.setOrientation(LinearLayout.HORIZONTAL);
            hdr.setGravity(Gravity.CENTER_VERTICAL);

            TextView titleTv = new TextView(this);
            titleTv.setText(title.toUpperCase());
            titleTv.setTextColor(ACCENT);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            titleTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            titleTv.setLetterSpacing(0.08f);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            hdr.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView playBtn = makeTinyNav("▶");
            playBtn.setTextColor(ACCENT);
            playBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            playBtn.setOnClickListener(v -> replayCardAudio(new CardStore.Card("memo", title, bodyText, relPath)));
            hdr.addView(playBtn);

            if (vaultNotes.size() > 1) {
                TextView prev = makeTinyNav("‹");
                prev.setOnClickListener(v -> {
                    vaultNoteIdx = (vaultNoteIdx - 1 + vaultNotes.size()) % vaultNotes.size();
                    buzz(VibrationEffect.EFFECT_TICK);
                    renderHero();
                });
                TextView count = new TextView(this);
                count.setText((idx + 1) + "/" + vaultNotes.size());
                count.setTextColor(DIM);
                count.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
                count.setTypeface(Typeface.MONOSPACE);
                TextView next = makeTinyNav("›");
                next.setOnClickListener(v -> {
                    vaultNoteIdx = (vaultNoteIdx + 1) % vaultNotes.size();
                    buzz(VibrationEffect.EFFECT_TICK);
                    renderHero();
                });
                hdr.addView(prev);
                hdr.addView(count);
                hdr.addView(next);
            }

            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            hlp.setMarginStart(dp(8));
            reelRow.addView(hdr, hlp);
            col.addView(reelRow);

            ScrollView sv = new ScrollView(this);
            sv.setVerticalScrollBarEnabled(false);
            LinearLayout inner = new LinearLayout(this);
            inner.setOrientation(LinearLayout.VERTICAL);

            renderMarkdownBodyWithChecklists(inner, noteId, bodyText);

            if (!relPath.isEmpty()) {
                TextView pathTv = new TextView(this);
                pathTv.setText(relPath);
                pathTv.setTextColor(DIM);
                pathTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
                pathTv.setTypeface(Typeface.MONOSPACE);
                pathTv.setPadding(0, dp(8), 0, dp(4));
                inner.addView(pathTv);
            }

            sv.addView(inner);
            col.addView(sv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            return col;
        }

        if (gwConnected && "daily".equals(vaultFolderFilter) && vaultNotes.isEmpty()) {
            col.setGravity(Gravity.CENTER);
            TextView msg = new TextView(this);
            msg.setText(vaultLoading ? "LOADING DAILY DIGESTS…" : "No Daily Digest for today yet.");
            msg.setTextColor(FG_SOFT);
            msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            msg.setGravity(Gravity.CENTER);
            col.addView(msg);

            TextView genBtn = makeActionBtn("GENERATE TODAY'S DIGEST", ACCENT, BG);
            LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            glp.topMargin = dp(14);
            genBtn.setOnClickListener(v -> {
                buzz(VibrationEffect.EFFECT_CLICK);
                vaultLoading = true;
                renderHero();
                gateway.generateDailyDigestAsync((ok, note, err) -> {
                    vaultLoading = false;
                    if (ok && note != null) {
                        vaultNotes.clear();
                        vaultNotes.add(note);
                        vaultNoteIdx = 0;
                        showToastHud("DIGEST READY");
                    } else {
                        showToastHud("DIGEST ERR");
                    }
                    if ("memo".equals(currentMode())) renderHero();
                });
            });
            col.addView(genBtn, glp);
            return col;
        }

        if (memoCards.isEmpty()) {
            col.setGravity(Gravity.CENTER);
            activeReel = new TapeReelView(this);
            activeReel.setRecording(false);
            activeReel.setOnClickListener(v -> {
                handsFreeRecording = true;
                startPttTurn();
            });
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(dp(120), dp(120));
            rlp.bottomMargin = dp(14);
            col.addView(activeReel, rlp);

            TextView big = new TextView(this);
            big.setText("SECOND BRAIN");
            big.setTextColor(FG);
            big.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            big.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            big.setLetterSpacing(0.16f);
            big.setGravity(Gravity.CENTER);

            TextView sub = new TextView(this);
            int q = offlineQueue.count();
            sub.setText(q > 0
                    ? q + " offline memo(s) queued.\nSyncs automatically on Tailnet."
                    : "Hold side button or tap reel to lock unlimited Markdown memo recording.");
            sub.setTextColor(DIM);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            sub.setLineSpacing(dp(3), 1f);
            sub.setGravity(Gravity.CENTER);
            sub.setPadding(dp(8), dp(6), dp(8), 0);

            col.addView(big);
            col.addView(sub);
            return col;
        }

        int idx = Math.max(0, Math.min(memoCardIdx, memoCards.size() - 1));
        CardStore.Card c = memoCards.get(idx);

        LinearLayout reelRow = new LinearLayout(this);
        reelRow.setOrientation(LinearLayout.HORIZONTAL);
        reelRow.setGravity(Gravity.CENTER_VERTICAL);
        reelRow.setPadding(0, 0, 0, dp(4));

        activeReel = new TapeReelView(this);
        activeReel.setRecording(false);
        activeReel.setOnClickListener(v -> {
            handsFreeRecording = true;
            startPttTurn();
        });
        reelRow.addView(activeReel, new LinearLayout.LayoutParams(dp(40), dp(40)));

        View hdr = buildEditorialCardHeader(c, idx, memoCards.size(), false);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        hlp.setMarginStart(dp(8));
        reelRow.addView(hdr, hlp);
        col.addView(reelRow);

        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);

        TextView body = new TextView(this);
        body.setText(c.body);
        body.setTextColor(FG);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        body.setLineSpacing(dp(4), 1f);
        body.setPadding(0, dp(6), 0, dp(10));
        inner.addView(body);

        if (c.notePath != null && !c.notePath.isEmpty()) {
            TextView pathTv = new TextView(this);
            pathTv.setText(c.notePath);
            pathTv.setTextColor(DIM);
            pathTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            pathTv.setTypeface(Typeface.MONOSPACE);
            inner.addView(pathTv);
        }

        sv.addView(inner);
        col.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return col;
    }

    private View buildEditorialCardHeader(CardStore.Card c, int idx, int total, boolean isAsk) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(2), 0, dp(6));

        TextView title = new TextView(this);
        // Engine badge: which AI answered (yours or Meta's).
        title.setText(c.title.toUpperCase() + (c.engine.isEmpty() ? "" : "  · " + c.engine.toUpperCase()));
        title.setTextColor(ACCENT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setLetterSpacing(0.10f);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (total > 1) {
            TextView prev = makeTinyNav("‹");
            prev.setOnClickListener(v -> {
                if (isAsk) askCardIdx = (askCardIdx - 1 + total) % total;
                else memoCardIdx = (memoCardIdx - 1 + total) % total;
                buzz(VibrationEffect.EFFECT_TICK);
                renderHero();
            });
            TextView count = new TextView(this);
            count.setText((idx + 1) + "/" + total);
            count.setTextColor(DIM);
            count.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            count.setTypeface(Typeface.MONOSPACE);
            count.setPadding(dp(4), 0, dp(4), 0);

            TextView next = makeTinyNav("›");
            next.setOnClickListener(v -> {
                if (isAsk) askCardIdx = (askCardIdx + 1) % total;
                else memoCardIdx = (memoCardIdx + 1) % total;
                buzz(VibrationEffect.EFFECT_TICK);
                renderHero();
            });
            row.addView(prev);
            row.addView(count);
            row.addView(next);
        }

        if (isAsk) {
            TextView clk = makeTinyNav("○");
            clk.setOnClickListener(v -> {
                askCardIdx = -1;
                buzz(VibrationEffect.EFFECT_TICK);
                renderHero();
            });
            row.addView(clk);
        }
        return row;
    }

    private TextView makeTinyNav(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(FG_SOFT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        t.setPadding(dp(7), dp(2), dp(7), dp(2));
        return t;
    }

    private View buildAgentsHero() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(4), dp(24), dp(6));

        TextView bridgePill = new TextView(this);
        bridgePill.setText(bridgeOnline ? "◆ MAC BRIDGE ONLINE" : "◇ MAC SLEEPING · VPS QUEUE");
        bridgePill.setTextColor(bridgeOnline ? OK_GREEN : ACCENT);
        bridgePill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        bridgePill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        bridgePill.setLetterSpacing(0.12f);
        bridgePill.setPadding(0, 0, 0, dp(6));
        col.addView(bridgePill);

        // Live 3D Working Muse Charm wearing over-ear headphones + typing on silver laptop (Image 4!)
        MusePlush3DView workMuse = obtainHeroPlush();
        if (config != null) workMuse.setOutfitIndex(config.getEdisonOutfit());
        workMuse.setThemeAccentColor(ACCENT);
        workMuse.setActivityProp(MusePlush3DView.PROP_LAPTOP);
        workMuse.setState("idle");
        workMuse.setInteractionListener(bigJump -> ui.post(() -> {
            buzz(bigJump ? VibrationEffect.EFFECT_DOUBLE_CLICK : VibrationEffect.EFFECT_CLICK);
            if (sound != null) sound.playWheelTick();
        }));
        activePlushAvatar = workMuse;
        LinearLayout.LayoutParams wmlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(156));
        wmlp.bottomMargin = dp(6);
        col.addView(workMuse, wmlp);

        if (!"idle".equals(turnState)) {
            activeVis = new InstrumentVisualizerView(this);
            activeVis.setState(turnState);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(34));
            vlp.bottomMargin = dp(8);
            col.addView(activeVis, vlp);
        }

        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        activeScrollView = sv;
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);

        if (agentJobs.length() == 0) {
            TextView empty = new TextView(this);
            empty.setText("No tasks in queue.\n\nHold the side button to voice a coding or research task. High-impact actions pause here for your 4-digit PIN.");
            empty.setTextColor(DIM);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            empty.setLineSpacing(dp(4), 1f);
            empty.setPadding(0, dp(20), 0, 0);
            list.addView(empty);
        } else {
            for (int i = 0; i < agentJobs.length(); i++) {
                JSONObject job = agentJobs.optJSONObject(i);
                if (job != null) list.addView(buildAgentMissionCard(job));
            }
        }

        sv.addView(list);
        col.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return col;
    }

    private View buildAgentMissionCard(final JSONObject job) {
        final String jobId = job.optString("job_id", "");
        String status = job.optString("status", "queued");
        String prompt = job.optString("prompt", "");
        String summary = job.optString("summary", "");
        String worker = job.optString("worker", "");
        String wsName = job.optString("workspace", "");
        final JSONObject apr = job.optJSONObject("approval");
        final JSONObject qObj = job.optJSONObject("question");
        boolean needsApproval = "awaiting_approval".equals(status) && apr != null;
        boolean needsAnswer = "awaiting_answer".equals(status) && qObj != null;

        int railColor = DIM;
        if ("done".equals(status)) railColor = OK_GREEN;
        else if (needsApproval || needsAnswer || "running".equals(status)) railColor = ACCENT;
        else if ("failed".equals(status) || "interrupted".equals(status)) railColor = REC_CORAL;

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.HORIZONTAL);
        outer.setBackground(rounded(SURFACE, (needsApproval || needsAnswer) ? ACCENT : BORDER, 10));
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        olp.bottomMargin = dp(8);
        outer.setLayoutParams(olp);
        outer.setOnClickListener(v -> {
            buzz(VibrationEffect.EFFECT_TICK);
            showAgentJobDetail(job);
        });

        View rail = new View(this);
        rail.setBackgroundColor(railColor);
        outer.addView(rail, new LinearLayout.LayoutParams(dp(3), ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setPadding(dp(11), dp(10), dp(11), dp(10));

        TextView head = new TextView(this);
        String headTxt = status.replace('_', ' ').toUpperCase();
        if (!wsName.isEmpty()) headTxt += " · " + wsName.toUpperCase();
        else if (!worker.isEmpty() && !"default".equals(worker)) headTxt += " · " + worker.toUpperCase();
        head.setText(headTxt);
        head.setTextColor(railColor);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        head.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        head.setLetterSpacing(0.12f);

        TextView title = new TextView(this);
        title.setText(prompt);
        title.setTextColor(FG);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        title.setLineSpacing(dp(2), 1f);
        title.setPadding(0, dp(3), 0, dp(3));

        TextView sub = new TextView(this);
        sub.setText(summary);
        sub.setTextColor(DIM);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        sub.setLineSpacing(dp(2), 1f);

        inner.addView(head);
        inner.addView(title);
        inner.addView(sub);

        if (needsAnswer) {
            final String qId = qObj.optString("question_id", "");
            JSONArray opts = qObj.optJSONArray("options");
            LinearLayout qBtns = new LinearLayout(this);
            qBtns.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            qlp.topMargin = dp(8);
            String[] choices;
            if (opts != null && opts.length() > 0) {
                int n = Math.min(opts.length(), 3);
                choices = new String[n];
                for (int k = 0; k < n; k++) choices[k] = opts.optString(k, "OK");
            } else {
                choices = new String[]{ "YES", "NO" };
            }
            for (int k = 0; k < choices.length; k++) {
                final String ans = choices[k];
                if (k > 0) qBtns.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
                TextView btn = makeActionBtn(ans.toUpperCase(), k == 0 ? ACCENT : SURFACE_HI, k == 0 ? BG : FG);
                btn.setOnClickListener(v -> {
                    buzz(VibrationEffect.EFFECT_CLICK);
                    gateway.sendAgentAnswer(jobId, qId, ans);
                });
                qBtns.addView(btn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
            inner.addView(qBtns, qlp);
        }

        if (needsApproval) {
            final String approvalId = apr.optString("approval_id", "");
            final String action = apr.optString("action", "Approve action");

            LinearLayout btns = new LinearLayout(this);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.topMargin = dp(10);

            TextView approve = makeActionBtn("APPROVE · PIN", ACCENT, BG);
            approve.setOnClickListener(v -> openAgentApproval(job));

            TextView reject = makeActionBtn("REJECT", SURFACE_HI, REC_CORAL);
            reject.setOnClickListener(v -> {
                buzz(VibrationEffect.EFFECT_CLICK);
                gateway.sendAgentApproval(jobId, approvalId, false, "");
            });

            btns.addView(approve, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f));
            btns.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
            btns.addView(reject, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            inner.addView(btns, blp);
        }

        outer.addView(inner, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return outer;
    }

    private View buildInterpHero() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(6), dp(24), dp(8));

        // Tappable two-way language pair selector
        TextView langPill = makeActionBtn("EN  ⇄  " + interpLang.toUpperCase() + "  ▾", SURFACE, ACCENT);
        langPill.setOnClickListener(v -> {
            int cur = 0;
            for (int i = 0; i < INTERP_LANGS.length; i++) {
                if (INTERP_LANGS[i].equalsIgnoreCase(interpLang)) { cur = i; break; }
            }
            interpLang = INTERP_LANGS[(cur + 1) % INTERP_LANGS.length];
            config.setInterpLang(interpLang);
            buzz(VibrationEffect.EFFECT_TICK);
            if (sound != null) sound.playWheelTick();
            showToastHud("EN ⇄ " + interpLang.toUpperCase());
            renderCueBar();
            renderHero();
        });
        col.addView(langPill, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (!"idle".equals(turnState)) {
            activeVis = new InstrumentVisualizerView(this);
            activeVis.setState(turnState);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(36));
            vlp.topMargin = dp(10);
            col.addView(activeVis, vlp);
        }

        if (latestInterpCard == null) {
            LinearLayout emptyBox = new LinearLayout(this);
            emptyBox.setOrientation(LinearLayout.VERTICAL);
            emptyBox.setGravity(Gravity.CENTER);

            TextView title = new TextView(this);
            title.setText("LIVE INTERPRETER");
            title.setTextColor(FG);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
            title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            title.setLetterSpacing(0.16f);

            TextView hint = new TextView(this);
            hint.setText("Speak in English or " + interpLang + ".\nEdison auto-detects direction, displays big readable text, and speaks the translation aloud.");
            hint.setTextColor(DIM);
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            hint.setLineSpacing(dp(4), 1f);
            hint.setGravity(Gravity.CENTER);
            hint.setPadding(dp(8), dp(10), dp(8), 0);

            emptyBox.addView(title);
            emptyBox.addView(hint);
            col.addView(emptyBox, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            return col;
        }

        final CardStore.Card card = latestInterpCard;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(rounded(SURFACE, BORDER, 14));
        box.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        blp.topMargin = dp(10);

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        TextView dirTv = new TextView(this);
        dirTv.setText(card.title.toUpperCase());
        dirTv.setTextColor(ACCENT);
        dirTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        dirTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        dirTv.setLetterSpacing(0.12f);
        hdr.addView(dirTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView playBtn = makeTinyNav("▶");
        playBtn.setTextColor(ACCENT);
        playBtn.setOnClickListener(v -> replayCardAudio(card));
        hdr.addView(playBtn);
        box.addView(hdr);

        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        activeScrollView = sv;
        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);

        TextView transTv = new TextView(this);
        transTv.setText(card.body);
        transTv.setTextColor(0xFFF7F4EC);
        transTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f);
        transTv.setLineSpacing(dp(5), 1f);
        transTv.setPadding(0, dp(10), 0, dp(10));
        inner.addView(transTv);

        if (!liveTranscript.isEmpty()) {
            TextView origTv = new TextView(this);
            origTv.setText("\"" + liveTranscript + "\"");
            origTv.setTextColor(DIM);
            origTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            origTv.setPadding(0, dp(4), 0, 0);
            inner.addView(origTv);
        }

        sv.addView(inner);
        box.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        col.addView(box, blp);
        return col;
    }

    private View buildSysHero() {
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        activeScrollView = sv;

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(4), dp(24), dp(18));

        // 2x2 Hardware Instrument Telemetry Grid
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        View tailnetTile = makeTelemetryTile("TAILNET", gwConnected ? "ONLINE" : "OFFLINE",
                gwConnected ? stripScheme(config.getGatewayHttpUrl()) : "TAP TO RECONNECT",
                gwConnected ? OK_GREEN : REC_CORAL);
        tailnetTile.setOnClickListener(v -> {
            buzz(VibrationEffect.EFFECT_TICK);
            otaStatusMsg = "NUDGING TAILSCALE & RECONNECTING…";
            renderHero();
            gateway.reconnect();
        });
        row1.addView(tailnetTile,
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row1.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
        row1.addView(makeTelemetryTile("ENGINE", shortProviderLabel(),
                bridgeOnline ? "MAC READY" : "MAC ASLEEP", FG),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r2lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r2lp.topMargin = dp(6);
        row2.addView(makeTelemetryTile("HARDWARE", hwConnected ? "DAEMON OK" : "OFFLINE",
                "CAM " + currentMotorAngle + "° · PTT", hwConnected ? OK_GREEN : REC_CORAL),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row2.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
        row2.addView(makeTelemetryTile("CLIENT", "v" + ConfigStore.APP_VERSION_NAME,
                "QUEUE " + offlineQueue.count() + " · #" + ConfigStore.APP_VERSION_CODE
                        + (lastVoiceLatencyMs >= 0 ? " · " + lastVoiceLatencyMs + "MS" : ""), ACCENT),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(row2, r2lp);

        // Action row
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.topMargin = dp(10);

        TextView otaBtn = makeActionBtn(
                otaPendingVersion > ConfigStore.APP_VERSION_CODE ? "UPDATE v" + otaPendingVersion : "OTA CHECK",
                otaPendingVersion > ConfigStore.APP_VERSION_CODE ? ACCENT : SURFACE,
                otaPendingVersion > ConfigStore.APP_VERSION_CODE ? BG : FG);
        otaBtn.setOnClickListener(v -> {
            otaStatusMsg = "CHECKING OTA…";
            renderHero();
            gateway.checkAndDownloadOtaAsync((found, msg, path, sha) -> {
                otaStatusMsg = msg.toUpperCase();
                renderHero();
                if (found && path != null && sha != null && hw != null) hw.installOta(path, sha);
            });
        });

        TextView gwBtn = makeActionBtn("GATEWAY", SURFACE, FG);
        gwBtn.setOnClickListener(v -> {
            configUrlIn.setText(config.getGatewayHttpUrl());
            configTokIn.setText(config.getDeviceToken());
            configSheet.setVisibility(View.VISIBLE);
        });

        TextView syncBtn = makeActionBtn("SYNC", SURFACE, FG);
        syncBtn.setOnClickListener(v -> {
            otaStatusMsg = "SYNCING OFFLINE QUEUE…";
            renderHero();
            gateway.drainOfflineQueueAsync();
        });

        actions.addView(otaBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
        actions.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
        actions.addView(gwBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        actions.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
        actions.addView(syncBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f));
        col.addView(actions, alp);

        // Style / Voice / Brief / Volume row ("Your screen, your style")
        LinearLayout audioRow = new LinearLayout(this);
        audioRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams arlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arlp.topMargin = dp(6);

        TextView themeBtn = makeActionBtn("THEME", SURFACE, ACCENT);
        themeBtn.setOnClickListener(v -> openThemePicker());

        TextView voiceBtn = makeActionBtn("VOICE", SURFACE, ACCENT);
        voiceBtn.setOnClickListener(v -> openVoicePicker());

        TextView briefBtn = makeActionBtn("BRIEF", SURFACE, FG);
        briefBtn.setOnClickListener(v -> showDemoProactiveBrief());

        audioRow.addView(themeBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        audioRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
        audioRow.addView(voiceBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        audioRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
        audioRow.addView(briefBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        col.addView(audioRow, arlp);

        // Trust row: what was approved, and what left the device today.
        LinearLayout trustRow = new LinearLayout(this);
        trustRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trlp.topMargin = dp(6);
        TextView historyBtn = makeActionBtn("HISTORY", SURFACE, FG);
        historyBtn.setOnClickListener(v -> { buzz(VibrationEffect.EFFECT_CLICK); openHistoryPage(); });
        TextView privacyBtn = makeActionBtn("PRIVACY", SURFACE, FG);
        privacyBtn.setOnClickListener(v -> { buzz(VibrationEffect.EFFECT_CLICK); openPrivacyPage(); });
        trustRow.addView(historyBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        trustRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
        trustRow.addView(privacyBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(trustRow, trlp);

        // Speaker volume row
        LinearLayout volRow = new LinearLayout(this);
        volRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams vrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vrlp.topMargin = dp(6);

        TextView volDown = makeActionBtn("VOL −", SURFACE, FG);
        volDown.setOnClickListener(v -> adjustSpeakerVolume(-1));

        TextView volUp = makeActionBtn("VOL +", SURFACE, FG);
        volUp.setOnClickListener(v -> adjustSpeakerVolume(+1));

        volRow.addView(volDown, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        volRow.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
        volRow.addView(volUp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(volRow, vrlp);

        // Engine switcher + New Chat row (Phase 2)
        LinearLayout brainRow = new LinearLayout(this);
        brainRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams brlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brlp.topMargin = dp(6);

        TextView engBtn = makeActionBtn("ENG: " + activeEngine.toUpperCase(), SURFACE,
                availableEngines.size() > 1 ? ACCENT : FG_SOFT);
        engBtn.setOnClickListener(v -> cycleActiveEngine());

        TextView persBtn = makeActionBtn("STYLE: " + activePersona.toUpperCase(), SURFACE, ACCENT);
        persBtn.setOnClickListener(v -> cycleActivePersona());

        TextView resetBtn = makeActionBtn("NEW", SURFACE, FG);
        resetBtn.setOnClickListener(v -> resetConversationSession());

        brainRow.addView(engBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f));
        brainRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
        brainRow.addView(persBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f));
        brainRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
        brainRow.addView(resetBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.65f));
        col.addView(brainRow, brlp);

        // Hardware ergonomics row: Brightness + Desk Dock Mode (Phase 4)
        LinearLayout hwRow = new LinearLayout(this);
        hwRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams hrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hrlp.topMargin = dp(6);

        TextView brtDown = makeActionBtn("BRT −", SURFACE, FG);
        brtDown.setOnClickListener(v -> adjustBrightness(-0.18f));

        TextView brtUp = makeActionBtn("BRT +", SURFACE, FG);
        brtUp.setOnClickListener(v -> adjustBrightness(+0.18f));

        boolean dockOn = config.isDockModeEnabled();
        TextView dockBtn = makeActionBtn(dockOn ? "DOCK: ON" : "DOCK: OFF",
                SURFACE, dockOn ? OK_GREEN : DIM);
        dockBtn.setOnClickListener(v -> {
            config.setDockModeEnabled(!config.isDockModeEnabled());
            buzz(VibrationEffect.EFFECT_TICK);
            applyDockAndBrightness();
            renderTopTelemetry();
            renderHero();
        });

        hwRow.addView(brtDown, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        hwRow.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
        hwRow.addView(brtUp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        hwRow.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
        hwRow.addView(dockBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
        col.addView(hwRow, hrlp);

        // Quick Radio shortcuts: Wi-Fi + Bluetooth Audio (Phase 4)
        LinearLayout radioRow = new LinearLayout(this);
        radioRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rrlp.topMargin = dp(6);

        TextView wifiBtn = makeActionBtn("WI-FI", SURFACE, FG);
        wifiBtn.setOnClickListener(v -> openAndroidSettings(Settings.ACTION_WIFI_SETTINGS));

        TextView btBtn = makeActionBtn("BT AUDIO", SURFACE, FG);
        btBtn.setOnClickListener(v -> openAndroidSettings(Settings.ACTION_BLUETOOTH_SETTINGS));

        TextView timerBtn = makeActionBtn("+5M TMR", SURFACE, ACCENT);
        timerBtn.setOnClickListener(v -> {
            buzz(VibrationEffect.EFFECT_CLICK);
            timerManager.addTimer("tmr_q_" + System.currentTimeMillis(), "Quick 5m",
                    System.currentTimeMillis() + 5 * 60_000L);
            showToastHud("5:00 TIMER SET");
            renderTopTelemetry();
        });

        radioRow.addView(wifiBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        radioRow.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
        radioRow.addView(btBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f));
        radioRow.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
        radioRow.addView(timerBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(radioRow, rrlp);

        // Meta Muse BLE Pairing control
        boolean bleActive = museBle != null && museBle.isRunning();
        String museBtnLabel = bleActive
                ? "STOP MUSE PAIRING"
                : (musePaired ? "META MUSE PAIRED · RE-PAIR" : "PAIR META MUSE (BLE)");
        int museFill = bleActive ? REC_CORAL : (musePaired ? SURFACE : ACCENT);
        int museFg = (bleActive || !musePaired) ? BG : OK_GREEN;
        TextView museBtn = makeActionBtn(museBtnLabel, museFill, museFg);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(8);
        museBtn.setOnClickListener(v -> {
            if (museBle.isRunning()) {
                museBle.stop();
                gateway.sendMuseBleStop();
                musePairStatus = "MUSE PAIRING STOPPED";
                renderHero();
                return;
            }
            if (!museBle.hasPermissions()) {
                requestPermissions(new String[]{
                        Manifest.permission.BLUETOOTH_ADVERTISE,
                        Manifest.permission.BLUETOOTH_CONNECT
                }, 102);
                musePairStatus = "ALLOW BLUETOOTH, THEN TAP AGAIN";
                renderHero();
                return;
            }
            musePairStatus = "STARTING MUSE PAIRING ON VPS…";
            renderHero();
            gateway.sendMuseBleStart();
        });
        col.addView(museBtn, mlp);

        if (musePaired) {
            LinearLayout museOptRow = new LinearLayout(this);
            museOptRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams molp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            molp.topMargin = dp(6);

            boolean nativeVoice = "muse_native".equals(museVoiceMode);
            TextView mvBtn = makeActionBtn(
                    nativeVoice ? "VOICE: MUSE" : "VOICE: 11LABS",
                    SURFACE,
                    nativeVoice ? OK_GREEN : ACCENT);
            mvBtn.setOnClickListener(v -> {
                buzz(VibrationEffect.EFFECT_TICK);
                museVoiceMode = nativeVoice ? "elevenlabs" : "muse_native";
                gateway.sendMuseConfig(museVoiceMode, null);
                showToastHud(nativeVoice ? "ELEVENLABS VOICE" : "MUSE NATIVE VOICE");
                renderHero();
            });

            boolean nativeIn = "native_voice".equals(museInputMode);
            TextView miBtn = makeActionBtn(
                    nativeIn ? "IN: VOICE NOTE" : "IN: STT TEXT",
                    SURFACE,
                    nativeIn ? OK_GREEN : FG);
            miBtn.setOnClickListener(v -> {
                buzz(VibrationEffect.EFFECT_TICK);
                museInputMode = nativeIn ? "stt_text" : "native_voice";
                gateway.sendMuseConfig(null, museInputMode);
                showToastHud(nativeIn ? "STT TEXT INPUT" : "MUSE VOICE NOTE INPUT");
                renderHero();
            });

            museOptRow.addView(mvBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            museOptRow.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
            museOptRow.addView(miBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            col.addView(museOptRow, molp);

            // Muse Side Chat + Sync History + Refresh Avatar row
            LinearLayout museToolsRow = new LinearLayout(this);
            museToolsRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams mtlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mtlp.topMargin = dp(6);

            boolean inSide = !museSessionId.isEmpty();
            TextView sideBtn = makeActionBtn(inSide ? "CHAT: SIDE" : "CHAT: MAIN",
                    SURFACE, inSide ? ACCENT : FG);
            sideBtn.setOnClickListener(v -> {
                buzz(VibrationEffect.EFFECT_TICK);
                gateway.sendMuseSideChat(!inSide, "recent");
                showToastHud(!inSide ? "OPENING SIDE CHAT…" : "RETURNING TO MAIN CHAT…");
            });

            TextView histBtn = makeActionBtn("SYNC HIST", SURFACE, FG);
            histBtn.setOnClickListener(v -> {
                buzz(VibrationEffect.EFFECT_TICK);
                gateway.sendMuseHistorySync(20);
                showToastHud("SYNCING MUSE HISTORY…");
            });

            TextView avSyncBtn = makeActionBtn("SYNC FACE", SURFACE, FG);
            avSyncBtn.setOnClickListener(v -> {
                buzz(VibrationEffect.EFFECT_TICK);
                gateway.sendMuseAvatarRefresh();
                showToastHud("SYNCING MUSE AVATAR…");
            });

            museToolsRow.addView(sideBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f));
            museToolsRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
            museToolsRow.addView(histBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            museToolsRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
            museToolsRow.addView(avSyncBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            col.addView(museToolsRow, mtlp);

            // Opt-in Dock / Desk Mode "Hey Muse" wake-word toggle (OFF by default) + Live Call shortcuts
            LinearLayout museCallRow = new LinearLayout(this);
            museCallRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams mclp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mclp.topMargin = dp(6);

            boolean wwOn = config.isWakeWordEnabled();
            TextView wwBtn = makeActionBtn(wwOn ? "HEY MUSE: DOCK" : "HEY MUSE: OFF",
                    SURFACE, wwOn ? OK_GREEN : DIM);
            wwBtn.setOnClickListener(v -> {
                boolean next = !config.isWakeWordEnabled();
                config.setWakeWordEnabled(next);
                buzz(VibrationEffect.EFFECT_TICK);
                syncWakeWordState();
                showToastHud(next ? "WAKE WORD ON WHEN DOCKED" : "WAKE WORD OFF");
                renderHero();
            });

            TextView liveVoiceBtn = makeActionBtn("VOICE CALL", SURFACE, OK_GREEN);
            liveVoiceBtn.setOnClickListener(v -> startMuseCall("voice"));

            TextView liveVidBtn = makeActionBtn("VIDEO CALL", SURFACE, ACCENT);
            liveVidBtn.setOnClickListener(v -> startMuseCall("video"));

            museCallRow.addView(wwBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f));
            museCallRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
            museCallRow.addView(liveVoiceBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
            museCallRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
            museCallRow.addView(liveVidBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
            col.addView(museCallRow, mclp);
        }

        // Companion Delight Row: Avatar Mode + Daily Outfit + Scroll-Wheel Breaker Mini-Game
        LinearLayout delightRow = new LinearLayout(this);
        delightRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(8);

        String avSrc = config.getAvatarSource();
        String avLab = "plush".equals(avSrc) ? "FACE: PLUSH"
                : ("muse".equals(avSrc) ? "FACE: MUSE"
                : ("pixel".equals(avSrc) ? "FACE: PIXEL" : "FACE: 3D"));
        TextView avBtn = makeActionBtn(avLab, SURFACE, ACCENT);
        avBtn.setOnClickListener(v -> {
            buzz(VibrationEffect.EFFECT_TICK);
            String cur = config.getAvatarSource();
            String next = "plush".equals(cur) ? "edison"
                    : ("edison".equals(cur) ? "muse"
                    : ("muse".equals(cur) ? "pixel" : "plush"));
            config.setAvatarSource(next);
            showToastHud("AVATAR · " + next.toUpperCase());
            renderHero();
        });

        int outIdx = config.getEdisonOutfit();
        String outLab = (outIdx < 0) ? "LOOK: DAILY" : ("LOOK: #" + (outIdx + 1));
        TextView outfitBtn = makeActionBtn(outLab, SURFACE, FG);
        outfitBtn.setOnClickListener(v -> {
            buzz(VibrationEffect.EFFECT_TICK);
            int cur = config.getEdisonOutfit();
            int next = (cur < 0) ? 0 : (cur + 1);
            String[] paletteNames = "plush".equals(config.getAvatarSource())
                    ? MusePlush3DView.FLEECE_NAMES
                    : EdisonAvatarView.OUTFIT_NAMES;
            if (next >= paletteNames.length) next = -1;
            config.setEdisonOutfit(next);
            String nm = (next < 0) ? "DAILY AUTO" : paletteNames[next];
            showToastHud("OUTFIT · " + nm);
            renderHero();
        });

        TextView gameBtn = makeActionBtn("PLAY GAME", SURFACE, OK_GREEN);
        gameBtn.setOnClickListener(v -> {
            buzz(VibrationEffect.EFFECT_CLICK);
            if (pinballOverlay != null) {
                pinballOverlay.open(new WheelPinballOverlay.Listener() {
                    @Override public void onGameTickHaptic(boolean heavy) {
                        buzz(heavy ? VibrationEffect.EFFECT_HEAVY_CLICK : VibrationEffect.EFFECT_TICK);
                        if (sound != null) {
                            if (heavy) sound.playNotify();
                            else sound.playWheelTick();
                        }
                    }
                    @Override public void onClose() { }
                });
            }
        });

        delightRow.addView(avBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f));
        delightRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
        delightRow.addView(outfitBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f));
        delightRow.addView(new View(this), new LinearLayout.LayoutParams(dp(5), 1));
        delightRow.addView(gameBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(delightRow, dlp);

        // Direct Off-Wi-Fi Muse BLE & Wi-Fi Phone Mirror row (Phase 4)
        LinearLayout mirrorRow = new LinearLayout(this);
        mirrorRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams mrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mrlp.topMargin = dp(6);

        TextView mirrorBtn = makeActionBtn("PHONE MIRROR", SURFACE, ACCENT);
        mirrorBtn.setOnClickListener(v -> {
            buzz(VibrationEffect.EFFECT_CLICK);
            openPhoneMirror();
        });

        boolean directOn = directBle != null && directBle.isRunning();
        TextView directBleBtn = makeActionBtn(directOn ? "DIRECT BLE: ON"
                        : (DIRECT_BLE_ALLOWED ? "DIRECT BLE: OFF" : "DIRECT BLE: LOCKED"),
                SURFACE, directOn ? OK_GREEN : (DIRECT_BLE_ALLOWED ? FG : DIM));
        directBleBtn.setOnClickListener(v -> {
            buzz(VibrationEffect.EFFECT_TICK);
            if (!directBle.isRunning() && !DIRECT_BLE_ALLOWED) {
                musePairStatus = "DIRECT BLE LOCKED: NO PHONE AUTH YET";
                renderHero();
                return;
            }
            if (directBle.isRunning()) {
                directBle.stop();
                musePairStatus = "DIRECT BLE STOPPED";
                renderHero();
                return;
            }
            if (!directBle.hasPermissions()) {
                requestPermissions(new String[]{
                        Manifest.permission.BLUETOOTH_ADVERTISE,
                        Manifest.permission.BLUETOOTH_CONNECT
                }, 103);
                musePairStatus = "ALLOW BLUETOOTH, THEN TAP AGAIN";
                renderHero();
                return;
            }
            directBle.setBatteryPercent(batteryPct >= 0 ? batteryPct : 100);
            directBle.start("MuseGadget-R1");
            renderHero();
        });

        mirrorRow.addView(mirrorBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mirrorRow.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
        mirrorRow.addView(directBleBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(mirrorRow, mrlp);

        if (!musePairStatus.isEmpty()) {
            TextView mpTv = new TextView(this);
            mpTv.setText(musePairStatus);
            mpTv.setTextColor(musePaired ? OK_GREEN : ACCENT);
            mpTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            mpTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            mpTv.setPadding(dp(2), dp(6), 0, 0);
            col.addView(mpTv);
        }

        if (!otaStatusMsg.isEmpty()) {
            TextView msgTv = new TextView(this);
            msgTv.setText(otaStatusMsg);
            msgTv.setTextColor(ACCENT);
            msgTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            msgTv.setTypeface(Typeface.MONOSPACE);
            msgTv.setPadding(dp(2), dp(8), 0, 0);
            col.addView(msgTv);
        }

        // Dynamic Apps section
        TextView hdr = new TextView(this);
        hdr.setText("APPS (" + installedApps.size() + ")");
        hdr.setTextColor(DIM);
        hdr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        hdr.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        hdr.setLetterSpacing(0.14f);
        hdr.setPadding(dp(2), dp(14), 0, dp(6));
        col.addView(hdr);

        PackageManager pm = getPackageManager();
        for (final ResolveInfo ri : installedApps) {
            TextView row = new TextView(this);
            row.setText(ri.loadLabel(pm));
            row.setTextColor(FG);
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            row.setBackground(rounded(SURFACE, BORDER, 8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(5);
            row.setOnClickListener(v -> {
                try {
                    startActivity(new Intent(Intent.ACTION_MAIN)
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
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setBackground(rounded(SURFACE, BORDER, 10));
        tile.setPadding(dp(10), dp(9), dp(10), dp(9));

        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(DIM);
        l.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        l.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        l.setLetterSpacing(0.14f);

        TextView v = new TextView(this);
        v.setText(value);
        v.setTextColor(valueColor);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        v.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        v.setSingleLine(true);
        v.setEllipsize(TextUtils.TruncateAt.END);
        v.setPadding(0, dp(4), 0, dp(2));

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(DIM);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        s.setTypeface(Typeface.MONOSPACE);
        s.setSingleLine(true);
        s.setEllipsize(TextUtils.TruncateAt.END);

        tile.addView(l);
        tile.addView(v);
        tile.addView(s);
        return tile;
    }

    private String shortProviderLabel() {
        if (!gwConnected) return "OFFLINE";
        String p = providerName.toUpperCase();
        if (p.contains("+11LABS")) p = p.substring(0, p.indexOf("+11LABS"));
        if (p.startsWith("GEMINI:")) return p.substring(7).replace("GEMINI-", "GEM ");
        if (p.startsWith("MOCK")) return "LOCAL MOCK";
        return p;
    }

    private void openThemePicker() {
        buzz(VibrationEffect.EFFECT_TICK);
        themePicker.show(config.getUiTheme(), new ThemePickerOverlay.Callback() {
            @Override public void onThemePreview(ThemePickerOverlay.Palette palette) {
                buzz(VibrationEffect.EFFECT_TICK);
                if (sound != null) sound.playWheelTick();
                applyUiTheme(palette, false);
            }
            @Override public void onThemeConfirmed(ThemePickerOverlay.Palette palette) {
                buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
                if (sound != null) sound.playNotify();
                applyUiTheme(palette, true);
                showToastHud("THEME · " + palette.name);
            }
            @Override public void onClose() { }
        });
    }

    private void applyUiTheme(ThemePickerOverlay.Palette p, boolean persist) {
        if (p == null) return;
        ACCENT = p.accent;
        ACCENT_SOFT = p.softBubble;
        ACCENT_DEEP = p.deepTint;
        if (persist && config != null) config.setUiTheme(p.id);
        if (topModeNum != null) topModeNum.setTextColor(ACCENT);
        if (modeHudPill != null) modeHudPill.setBackground(rounded(ACCENT, 0, 20));
        if (wheelDial != null) wheelDial.setAccentColor(ACCENT);
        if (voicePicker != null) voicePicker.setAccentColor(ACCENT);
        if (activePlushAvatar != null) activePlushAvatar.setThemeAccentColor(ACCENT);
        renderTopTelemetry();
        renderHero();
    }

    private int detectPropForText(String title, String body) {
        String s = ((title == null ? "" : title) + " " + (body == null ? "" : body)).toLowerCase(Locale.US);
        if (s.contains("rain") || s.contains("weather") || s.contains("forecast")
                || s.contains("storm") || s.contains("umbrella") || s.contains("indoor") || s.contains("snow")) {
            return MusePlush3DView.PROP_UMBRELLA;
        }
        if (s.contains("code") || s.contains("agent") || s.contains("build") || s.contains("laptop")
                || s.contains("work") || s.contains("email") || s.contains("meeting") || s.contains("deploy")) {
            return MusePlush3DView.PROP_LAPTOP;
        }
        if (s.contains("memo") || s.contains("note") || s.contains("record")) {
            return MusePlush3DView.PROP_NOTETAKER;
        }
        return MusePlush3DView.PROP_NONE;
    }

    private void showDemoProactiveBrief() {
        buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
        if (sound != null) sound.playNotify();
        int pick = (proactiveDemoIdx++) % 3;
        if (pick == 0) {
            proactiveTag = "THIS WEEKEND";
            proactiveMessage = "Rain's forecast.\nShall I find something\nfun indoors?";
            proactiveProp = MusePlush3DView.PROP_UMBRELLA;
        } else if (pick == 1) {
            proactiveTag = "WORK FOCUS";
            proactiveMessage = "Your build finished.\nReady to review the\nchanges together?";
            proactiveProp = MusePlush3DView.PROP_LAPTOP;
        } else {
            proactiveTag = "GOOD EVENING";
            proactiveMessage = "Quiet night ahead.\nWant a quick recap\nof today's notes?";
            proactiveProp = MusePlush3DView.PROP_NONE;
        }
        askCardIdx = -1;
        switchMode(0, false, false);
    }

    private void openVoicePicker() {
        voicePicker.setAccentColor(ACCENT);
        voicePicker.showLoading(new VoicePickerOverlay.Callback() {
            @Override public void onVoicePicked(String voiceId, String voiceName) {
                otaStatusMsg = "SWITCHING VOICE TO " + voiceName.toUpperCase() + "…";
                renderHero();
                gateway.selectVoiceAsync(voiceId, (ok, err) -> {
                    otaStatusMsg = ok ? ("VOICE: " + voiceName.toUpperCase()) : ("VOICE ERR: " + err);
                    if (ok && sound != null) sound.playNotify();
                    buzz(ok ? VibrationEffect.EFFECT_DOUBLE_CLICK : VibrationEffect.EFFECT_HEAVY_CLICK);
                    if ("sys".equals(currentMode())) renderHero();
                });
            }
            @Override public void onClose() { }
        });
        gateway.fetchVoicesAsync((ok, currentId, voices, err) -> {
            if (!ok) voicePicker.showError(err);
            else voicePicker.showVoices(currentId, voices);
        });
    }

    private void adjustSpeakerVolume(int delta) {
        if (audioManager == null) return;
        int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int next = Math.max(0, Math.min(max, cur + delta));
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0);
        buzz(VibrationEffect.EFFECT_TICK);
        if (sound != null) sound.playWheelTick();
        showVolumeHud(next, max);
    }

    private void showVolumeHud(int level, int max) {
        if (volumeHud == null) return;
        volumeHud.setVolume(level, max);
        ui.removeCallbacks(hideVolHudRunnable);
        volumeHud.animate().cancel();
        volumeHud.setAlpha(1f);
        volumeHud.setVisibility(View.VISIBLE);
        ui.postDelayed(hideVolHudRunnable, 1400L);
    }

    private String stripScheme(String url) {
        if (url == null) return "";
        return url.replace("https://", "").replace("http://", "");
    }

    private void loadInstalledApps() {
        Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        PackageManager pm = getPackageManager();
        List<ResolveInfo> found = pm.queryIntentActivities(q, 0);
        String self = getPackageName();
        installedApps.clear();
        for (ResolveInfo ri : found) {
            if (ri.activityInfo == null || self.equals(ri.activityInfo.packageName)) continue;
            installedApps.add(ri);
        }
        Collections.sort(installedApps, (a, b) ->
                a.loadLabel(pm).toString().compareToIgnoreCase(b.loadLabel(pm).toString()));
    }

    private void applyDockAndBrightness() {
        try {
            boolean dockActive = usbPlugged && config != null && config.isDockModeEnabled();
            if (dockActive) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            float userBrt = config != null ? config.getBrightness() : -1f;
            float brt;
            if (userBrt > 0f) {
                brt = Math.max(0.08f, Math.min(1f, userBrt));
            } else if (dockActive) {
                brt = 0.28f;
            } else if (!usbPlugged) {
                // No light sensor on the R1 and the system value ships at 100%;
                // the backlight is the biggest drain, so default lower on battery.
                brt = DEFAULT_BATTERY_BRIGHTNESS;
            } else {
                brt = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            }
            if (idleDimmed) {
                float base = brt < 0f ? 1f : brt;
                brt = Math.max(0.05f, base * IDLE_DIM_FACTOR);
            }
            lp.screenBrightness = brt;
            getWindow().setAttributes(lp);
        } catch (Exception ignored) { }
    }

    private static final float DEFAULT_BATTERY_BRIGHTNESS = 0.55f;
    private static final float IDLE_DIM_FACTOR = 0.35f;
    private static final long IDLE_DIM_MS = 30_000L;
    private boolean idleDimmed = false;

    /** On battery, dim the backlight after 30 s with nothing happening on screen. */
    private final Runnable idleDimRunnable = new Runnable() {
        @Override public void run() {
            boolean busy = usbPlugged || inMuseCall || !"idle".equals(turnState)
                    || audio.isPlaying() || audio.isRecording() || isSeeMode();
            if (busy) {
                ui.postDelayed(this, IDLE_DIM_MS);
                return;
            }
            idleDimmed = true;
            applyDockAndBrightness();
        }
    };

    /** Any touch, key, wheel step or side-button press restores brightness. */
    private void noteUserActivity() {
        ui.removeCallbacks(idleDimRunnable);
        ui.postDelayed(idleDimRunnable, IDLE_DIM_MS);
        if (isSeeMode() && seePreview != null) {
            if (seePreviewIdlePaused) {
                seePreviewIdlePaused = false;
                camera.start(seePreview);
            }
            ui.removeCallbacks(seeIdleRunnable);
            ui.postDelayed(seeIdleRunnable, SEE_IDLE_PAUSE_MS);
        }
        if (idleDimmed) {
            idleDimmed = false;
            applyDockAndBrightness();
        }
    }

    @Override public void onUserInteraction() {
        super.onUserInteraction();
        noteUserActivity();
    }

    private void adjustBrightness(float delta) {
        float cur = config.getBrightness();
        if (cur < 0f) cur = usbPlugged ? 1.0f : DEFAULT_BATTERY_BRIGHTNESS;
        float next = Math.max(0.12f, Math.min(1.0f, cur + delta));
        config.setBrightness(next);
        applyDockAndBrightness();
        buzz(VibrationEffect.EFFECT_TICK);
        if (sound != null) sound.playWheelTick();
        showToastHud("BRIGHTNESS " + Math.round(next * 100f) + "%");
    }

    private void openAndroidSettings(String action) {
        try {
            startActivity(new Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            showToastHud("UNAVAILABLE");
        }
    }

    private void dismissRingingTimer() {
        ringingTimer = null;
        timerChimeCount = 0;
        ui.removeCallbacks(timerAlarmChimeRunnable);
        if (timerAlarmBanner != null) timerAlarmBanner.setVisibility(View.GONE);
        buzz(VibrationEffect.EFFECT_TICK);
    }

    private boolean tryApplyQrConfig(String body) {
        if (body == null) return false;
        int idx = body.indexOf("r1cfg://");
        if (idx < 0) return false;
        int end = idx;
        while (end < body.length() && !Character.isWhitespace(body.charAt(end))) end++;
        try {
            Uri uri = Uri.parse(body.substring(idx, end));
            final String url = uri.getQueryParameter("url");
            final String tok = uri.getQueryParameter("token");
            if (url != null && !url.isEmpty()) {
                confirmQrConfig(url, tok);
                return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    /**
     * Any QR code in view could carry an r1cfg:// link, so show where it points
     * and apply it only on an explicit tap. (Applying silently used to send the
     * current device token to whatever host the code named.)
     */
    private void confirmQrConfig(final String url, final String tok) {
        String host = ConfigStore.hostOf(url);
        if (host == null || host.isEmpty()) {
            showToastHud("QR CONFIG: INVALID URL");
            return;
        }
        String current = config.getGatewayHttpUrl();
        String msg = "Point this R1 at\n\n" + url + "\n\n"
                + (tok != null && !tok.isEmpty() ? "with the device token from the code."
                        : "without a token (the current one is not sent to a new host).")
                + "\n\nCurrently: " + current;
        buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Change gateway?")
                .setMessage(msg)
                .setNegativeButton("Cancel", (d, w) -> showToastHud("QR CONFIG IGNORED"))
                .setPositiveButton("Apply", (d, w) -> {
                    config.save(url, tok);
                    gateway.reconnect();
                    if (sound != null) sound.playNotify();
                    showToastHud("QR CONFIG APPLIED");
                })
                .show();
    }

    /**
     * Direct BLE accepts streaming, haptic and clear commands from any phone in
     * range: the SDK token proof is never configured on the device. Locked
     * until that proof is wired up (see MuseGadgetBleService.configureProofCredentials).
     */
    private static final boolean DIRECT_BLE_ALLOWED = false;

    private void showToastHud(String label) {
        if (modeHudPill == null) return;
        ui.removeCallbacks(hideHudRunnable);
        modeHudPill.setText(label);
        modeHudPill.setVisibility(View.VISIBLE);
        modeHudPill.setAlpha(0f);
        modeHudPill.animate().alpha(1f).setDuration(90).start();
        ui.postDelayed(hideHudRunnable, 950L);
    }

    /** Bumped per page request; a late response for an older request (or a closed page) is dropped. */
    private int infoPageRequest = 0;

    private void openHistoryPage() {
        final int req = ++infoPageRequest;
        infoPage.show("HISTORY", "Loading…");
        gateway.fetchJsonAsync("/api/ledger?limit=40", (json, err) -> {
            if (req != infoPageRequest || !infoPage.isShowing()) return;
            if (json == null) { infoPage.show("HISTORY", "Couldn't load history: " + err); return; }
            infoPage.show(TrustPages.historyTitle(json), TrustPages.historyBody(json));
        });
    }

    private void openPrivacyPage() {
        final int req = ++infoPageRequest;
        infoPage.show("PRIVACY · TODAY", "Loading…");
        gateway.fetchJsonAsync("/api/privacy/today", (json, err) -> {
            if (req != infoPageRequest || !infoPage.isShowing()) return;
            if (json == null) { infoPage.show("PRIVACY · TODAY", "Couldn't load: " + err); return; }
            infoPage.show(TrustPages.privacyTitle(json), TrustPages.privacyBody(json));
        });
    }

    /** First agent job waiting for the owner's approval, or null. */
    private JSONObject firstPendingAgentApproval() {
        for (int i = 0; i < agentJobs.length(); i++) {
            JSONObject j = agentJobs.optJSONObject(i);
            if (j != null && "awaiting_approval".equals(j.optString("status", ""))
                    && j.optJSONObject("approval") != null) return j;
        }
        return null;
    }

    /** Opens the PIN pad for a job's pending approval (touch button or side button). */
    private void openAgentApproval(JSONObject job) {
        final String jobId = job.optString("job_id", "");
        JSONObject apr = job.optJSONObject("approval");
        if (apr == null) return;
        final String approvalId = apr.optString("approval_id", "");
        String action = apr.optString("action", "Approve action");
        pinPad.show(action, new PinPadOverlay.Callback() {
            @Override public void onPinComplete(String pin) {
                buzz(VibrationEffect.EFFECT_CLICK);
                gateway.sendAgentApproval(jobId, approvalId, true, pin);
            }
            @Override public void onCancel() { }
        });
    }

    /** When the current Muse confirm appeared; hardware approval waits until it has been readable. */
    private long museConfirmShownAtMs = 0L;
    private static final long CONFIRM_READ_MS = 1500L;

    /** The visible overlay drawn on top (last child of rootFrame wins), or null. */
    private View topVisibleOverlay() {
        View top = null;
        int topIdx = -1;
        View[] candidates = { infoPage, pinPad, museConfirmOverlay, museOptionOverlay, imageViewerOverlay,
                pinballOverlay, configSheet, agentDetailSheet, voicePicker, themePicker };
        for (View v : candidates) {
            if (v == null || v.getVisibility() != View.VISIBLE) continue;
            int idx = rootFrame.indexOfChild(v);
            if (idx > topIdx) { topIdx = idx; top = v; }
        }
        return top;
    }

    /**
     * Approvals work from the hardware alone, on whichever overlay is on top:
     * - PIN pad: wheel picks a digit, short press enters it, hold cancels.
     * - Muse confirm: wheel scrolls the details; a short press approves only
     *   once the request has been on screen for 1.5 s, and always through the
     *   PIN pad; a hold denies. (A press meant for talking or stopping audio
     *   must never approve something the user hasn't read.)
     * - History/Privacy page: wheel scrolls, any press closes.
     *
     * @param wheelDir +1/-1 for a wheel step, 0 for a button press
     * @param hold true for a press held past 250 ms (onPttDown), false for a short press
     * @return true if an overlay consumed the input
     */
    private boolean routeInputToApprovalUi(int wheelDir, boolean hold) {
        View top = topVisibleOverlay();
        if (top == null) return false;
        if (top == infoPage) {
            if (wheelDir != 0) infoPage.scrollStep(wheelDir); else infoPage.hide();
            return true;
        }
        if (top == pinPad) {
            if (wheelDir != 0) pinPad.onWheel(wheelDir);
            else if (hold) pinPad.cancel();
            else pinPad.onSelectPress();
            buzz(VibrationEffect.EFFECT_TICK);
            return true;
        }
        if (top == museConfirmOverlay) {
            if (wheelDir != 0) {
                if (museConfirmScroll != null) museConfirmScroll.smoothScrollBy(0, wheelDir * dp(90));
            } else if (hold) {
                museConfirmDenyBtn.performClick();
                showToastHud("DENIED");
            } else if (SystemClock.elapsedRealtime() - museConfirmShownAtMs < CONFIRM_READ_MS) {
                buzz(VibrationEffect.EFFECT_HEAVY_CLICK); // too soon: read it first
            } else {
                approveMuseConfirmWithPin();
            }
            return true;
        }
        return false; // another overlay is on top: let its own handling run
    }

    /** Hardware approval of a Muse confirm always goes through the PIN pad. */
    private void approveMuseConfirmWithPin() {
        final String cid = activeConfirmId;
        museConfirmOverlay.setVisibility(View.GONE);
        pinPad.show(activeConfirmSummary, new PinPadOverlay.Callback() {
            @Override public void onPinComplete(String pin) {
                buzz(VibrationEffect.EFFECT_CLICK);
                gateway.sendMuseCmdConfirmDecision(cid, true, pin);
            }
            @Override public void onCancel() {
                gateway.sendMuseCmdConfirmDecision(cid, false, "");
            }
        });
    }

    /** AGENT mode, nothing else to do with a short press: open a pending job's approval. */
    private boolean openPendingAgentApprovalFromButton() {
        if (!"agents".equals(currentMode()) || topVisibleOverlay() != null) return false;
        JSONObject job = firstPendingAgentApproval();
        if (job == null) return false;
        buzz(VibrationEffect.EFFECT_CLICK);
        openAgentApproval(job);
        return true;
    }

    private boolean hasPendingAgentApproval() {
        for (int i = 0; i < agentJobs.length(); i++) {
            JSONObject j = agentJobs.optJSONObject(i);
            if (j != null && "awaiting_approval".equals(j.optString("status", ""))) return true;
        }
        return false;
    }

    /** On battery and low, in OS battery saver, or warm: avatars cap at 30 fps and idle sooner. */
    private boolean avatarPowerSave() {
        boolean hot = false;
        boolean saver = false;
        if (powerManager != null) {
            try {
                hot = powerManager.getCurrentThermalStatus() >= PowerManager.THERMAL_STATUS_MODERATE;
                saver = powerManager.isPowerSaveMode();
            } catch (Exception ignored) { }
        }
        boolean lowOnBattery = !usbPlugged && batteryPct >= 0 && batteryPct <= 30;
        return hot || lowOnBattery || (saver && !usbPlugged);
    }

    private void syncEdisonMicroLife() {
        boolean isLow = batteryPct >= 0 && batteryPct <= 15 && !usbPlugged;
        boolean powerSave = avatarPowerSave();
        EdisonAvatarView av = activePresence;
        if (av != null) {
            av.setOffline(!gwConnected);
            av.setCharging(usbPlugged);
            av.setLowBattery(isLow);
            av.setPowerSave(powerSave);
            av.setAgentAttention(hasPendingAgentApproval());
            av.setEmotion(currentEmotion);
        }
        MusePlush3DView pv = activePlushAvatar;
        if (pv != null) {
            pv.setOffline(!gwConnected);
            pv.setCharging(usbPlugged);
            pv.setLowBattery(isLow);
            pv.setPowerSave(powerSave);
            pv.setEmotion(currentEmotion);
        }
    }

    private void cycleActivePersona() {
        if (gateway == null || !gateway.isConnected()) {
            buzz(VibrationEffect.EFFECT_HEAVY_CLICK);
            return;
        }
        int cur = 0;
        for (int i = 0; i < PERSONAS.length; i++) {
            if (PERSONAS[i].equalsIgnoreCase(activePersona)) { cur = i; break; }
        }
        String next = PERSONAS[(cur + 1) % PERSONAS.length];
        activePersona = next;
        buzz(VibrationEffect.EFFECT_TICK);
        if (sound != null) sound.playWheelTick();
        gateway.sendSetPersona(next);
        showToastHud("STYLE · " + next.toUpperCase());
        renderHero();
    }

    private void cycleActiveEngine() {
        if (gateway == null || !gateway.isConnected()) {
            buzz(VibrationEffect.EFFECT_HEAVY_CLICK);
            return;
        }
        List<String> opts = availableEngines.isEmpty()
                ? Collections.singletonList("gemini")
                : availableEngines;
        int curIdx = opts.indexOf(activeEngine);
        String next = opts.get((curIdx + 1) % opts.size());
        activeEngine = next;
        buzz(VibrationEffect.EFFECT_TICK);
        if (sound != null) sound.playWheelTick();
        gateway.sendSetEngine(next);
        showToastHud("ENGINE · " + next.toUpperCase());
        renderHero();
    }

    private void resetConversationSession() {
        if (gateway != null && gateway.isConnected()) {
            gateway.sendSessionReset();
        }
        buzz(VibrationEffect.EFFECT_TICK);
        if (sound != null) sound.playNotify();
        askCardIdx = -1;
        activeToolLabel = "";
        showToastHud("NEW CONVERSATION");
        if ("ask".equals(currentMode())) renderHero();
    }

    private void refreshVaultNotes() {
        if (gateway == null || !gateway.isConnected()) return;
        vaultLoading = true;
        final String reqFolder = vaultFolderFilter;
        gateway.fetchVaultNotesAsync(reqFolder, (ok, arr, err) -> {
            if (!reqFolder.equals(vaultFolderFilter)) return;
            vaultLoading = false;
            if (ok && arr != null) {
                vaultNotes.clear();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) vaultNotes.add(o);
                }
                if (vaultNoteIdx >= vaultNotes.size()) vaultNoteIdx = 0;
                if ("memo".equals(currentMode())) renderHero();
            }
        });
    }

    private void renderMarkdownBodyWithChecklists(LinearLayout parent, final String noteId, String bodyText) {
        if (bodyText == null || bodyText.trim().isEmpty()) return;
        String[] lines = bodyText.split("\\r?\\n");
        StringBuilder proseBuf = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            String trimmed = raw.trim();
            boolean isUnchecked = trimmed.startsWith("- [ ] ");
            boolean isChecked = trimmed.startsWith("- [x] ") || trimmed.startsWith("- [X] ");

            if (isUnchecked || isChecked) {
                if (proseBuf.length() > 0) {
                    addProseBlock(parent, proseBuf.toString().trim());
                    proseBuf.setLength(0);
                }
                final int lineIdx = i;
                final boolean checked = isChecked;
                final String itemText = trimmed.substring(6).trim();

                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackground(rounded(checked ? 0xFF101513 : SURFACE, checked ? 0xFF213C30 : BORDER, 8));
                row.setPadding(dp(10), dp(9), dp(10), dp(9));
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.topMargin = dp(5);

                TextView box = new TextView(this);
                box.setText(checked ? "☑" : "☐");
                box.setTextColor(checked ? OK_GREEN : ACCENT);
                box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
                box.setPadding(0, 0, dp(9), 0);

                TextView label = new TextView(this);
                label.setText(itemText);
                label.setTextColor(checked ? DIM : FG);
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
                label.setLineSpacing(dp(2), 1f);
                if (checked) {
                    label.setPaintFlags(label.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
                }

                row.addView(box);
                row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                row.setOnClickListener(v -> {
                    if (noteId == null || noteId.isEmpty() || gateway == null || !gateway.isConnected()) return;
                    buzz(VibrationEffect.EFFECT_CLICK);
                    if (sound != null) sound.playWheelTick();
                    gateway.toggleChecklistItemAsync(noteId, lineIdx, (ok, updatedNote, err) -> {
                        if (ok && updatedNote != null && vaultNoteIdx < vaultNotes.size()) {
                            vaultNotes.set(vaultNoteIdx, updatedNote);
                            if ("memo".equals(currentMode())) renderHero();
                        }
                    });
                });
                parent.addView(row, rlp);
            } else {
                if (proseBuf.length() > 0) proseBuf.append("\n");
                proseBuf.append(raw);
            }
        }
        if (proseBuf.length() > 0) {
            addProseBlock(parent, proseBuf.toString().trim());
        }
    }

    private void addProseBlock(LinearLayout parent, String text) {
        if (text.isEmpty()) return;
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(FG);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        tv.setLineSpacing(dp(4), 1f);
        tv.setPadding(0, dp(6), 0, dp(6));
        parent.addView(tv);
    }

    private void persistCards() {
        if (cardStore != null) {
            cardStore.saveAsync(askCards, memoCards, latestSeeCard);
        }
    }

    private void replayCardAudio(CardStore.Card card) {
        if (card == null || card.body == null || card.body.trim().isEmpty()) return;
        if (gateway == null || !gateway.isConnected()) {
            buzz(VibrationEffect.EFFECT_HEAVY_CLICK);
            return;
        }
        buzz(VibrationEffect.EFFECT_TICK);
        if (audio.isPlaying() && activeTurnId != null) {
            audio.stopPlayback();
            gateway.sendBargeIn(activeTurnId);
        }
        audio.resetPlaybackClock();
        activeTurnId = "replay_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        serverTurnDone = false;
        turnState = "speaking";
        captionFullText = card.body;
        captionCharProgress = 0f;
        captionActive = "ask".equals(currentMode());
        lastCaptionTickMs = SystemClock.elapsedRealtime();
        if (activePresence != null) activePresence.setState("speaking");
        if (activePlushAvatar != null) activePlushAvatar.setState("speaking");
        if (activeVis != null) activeVis.setState("speaking");
        updateCaptionBadge();
        renderCueBar();
        if (captionActive) {
            ui.removeCallbacks(captionTick);
            ui.post(captionTick);
        }
        gateway.sendTtsReplay(activeTurnId, card.body);
    }

    private void finishSpeakingUi() {
        turnState = "idle";
        serverTurnDone = false;
        captionActive = false;
        speechVoiceActive = false;
        ui.removeCallbacks(captionTick);
        if (activePresence != null) activePresence.setState("idle");
        if (activePlushAvatar != null) activePlushAvatar.setState("idle");
        if (activeMuseAvatar != null) activeMuseAvatar.setState("idle");
        if (activeVis != null) activeVis.setState("idle");
        updateCaptionBadge();
        renderLiveCaptionSpan();
        renderCueBar();
        if ("memo".equals(currentMode()) || ("ask".equals(currentMode()) && askCardIdx < 0)) {
            renderHero();
        }
    }

    // ---- PTT turn lifecycle -------------------------------------------------

    private void startPttTurn() {
        String m = currentMode();
        if ("sys".equals(m)) return;

        buzz(VibrationEffect.EFFECT_CLICK);
        if (sound != null) {
            if (isSeeMode()) sound.playShutter();
            else sound.playPttOn();
        }
        if (audio.isPlaying() && activeTurnId != null) {
            audio.stopPlayback();
            gateway.sendBargeIn(activeTurnId);
        }

        activeTurnId = "turn_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        audioSeq = 0;
        serverTurnDone = false;
        activeToolLabel = "";
        turnSentLive = gateway.isConnected();
        turnState = "listening";
        captionActive = false;
        captionFullText = "";
        captionCharProgress = 0f;
        speechVoiceActive = false;
        audio.resetPlaybackClock();
        ui.removeCallbacks(captionTick);
        liveTranscript = "";
        recStartElapsedMs = SystemClock.elapsedRealtime();

        wheelDial.setRecording(true);
        if (isSeeMode()) {
            seeReticle.setCapturing(true);
            seeReticle.triggerShutterFlash();
            seeAnswerSheet.setVisibility(View.GONE);
        }
        renderCueBar();
        renderHero();

        if (turnSentLive) {
            gateway.sendTurnStart(activeTurnId, m, AudioEngine.RECORD_RATE, isSeeMode(),
                    isSeeMode() ? seeSubMode : null,
                    "interp".equals(m) ? interpLang : null);
            if (isSeeMode()) {
                final String tid = activeTurnId;
                camera.captureOnce(jpeg -> {
                    if (jpeg != null && jpeg.length > 0 && tid.equals(activeTurnId)) {
                        gateway.sendImageFrame(tid, jpeg);
                    }
                });
            }
        } else if (isSeeMode()) {
            camera.captureOnce(null);
        }

        final String tid = activeTurnId;
        audio.startRecording((pcm, len, rms) -> {
            if (turnSentLive) gateway.sendAudioChunk(tid, audioSeq++, pcm, len);
            ui.post(() -> {
                if (activePresence != null) activePresence.pushEnergy(rms);
                if (activePlushAvatar != null) activePlushAvatar.pushEnergy(rms);
                if (activeVis != null) activeVis.pushMicLevel(rms);
                if (activeReel != null) activeReel.pushLevel(rms);
                if (activeMemoWave != null) activeMemoWave.pushEnergy(rms);
            });
        });
    }

    private void finishPttTurn(boolean cancelled) {
        handsFreeRecording = false;
        if (!audio.isRecording()) return;
        byte[] allPcm = audio.stopRecording();
        ui.removeCallbacks(recTimerTick);
        buzz(VibrationEffect.EFFECT_TICK);
        if (sound != null && !cancelled) sound.playPttOff();
        if (hw != null) hw.setPttMode(true); // re-arm in case daemon released grab on safety_release

        wheelDial.setRecording(false);
        if (isSeeMode()) seeReticle.setCapturing(false);

        String m = currentMode();
        String tid = activeTurnId;
        if (cancelled || tid == null) {
            turnState = "idle";
            renderCueBar();
            renderHero();
            if (tid != null && turnSentLive) gateway.sendBargeIn(tid);
            return;
        }

        if (turnSentLive && gateway.isConnected()) {
            turnState = "thinking";
            renderCueBar();
            renderHero();
            voiceReleaseAtMs = SystemClock.elapsedRealtime();
            voiceLatencyTurnId = tid;
            gateway.sendTurnEnd(tid, null);
        } else if ("memo".equals(m) || "see".equals(m)) {
            turnState = "idle";
            try {
                byte[] img = isSeeMode() ? camera.getLastJpeg() : null;
                String capId = offlineQueue.enqueue(m, allPcm, AudioEngine.RECORD_RATE, img);
                CardStore.Card c = new CardStore.Card(m, "Queued Offline",
                        "Captured " + (allPcm.length / 1024) + " KB locally. Will sync to your Markdown vault when Tailnet reconnects.",
                        capId);
                if ("memo".equals(m)) {
                    memoCards.add(c);
                    while (memoCards.size() > CardStore.MAX_CARDS_PER_MODE) memoCards.remove(0);
                    memoCardIdx = memoCards.size() - 1;
                } else {
                    latestSeeCard = c;
                    seeAnswerTitle.setText(c.title.toUpperCase());
                    seeAnswerBody.setText(c.body);
                    seeAnswerSheet.setVisibility(View.VISIBLE);
                }
                persistCards();
                renderTopTelemetry();
                renderCueBar();
                renderHero();
            } catch (Exception e) {
                otaStatusMsg = "OFFLINE SAVE FAILED: " + e.getMessage();
                renderCueBar();
                renderHero();
            }
        } else {
            turnState = "idle";
            askCards.add(new CardStore.Card("ask", "Offline",
                    "Gateway unreachable. Roll to MEMO or SEE to queue captures offline, or check Tailscale in SYS.", ""));
            while (askCards.size() > CardStore.MAX_CARDS_PER_MODE) askCards.remove(0);
            askCardIdx = askCards.size() - 1;
            persistCards();
            renderCueBar();
            renderHero();
        }
    }

    private void buzz(int effectId) {
        if (vibrator != null && vibrator.hasVibrator()) {
            try { vibrator.vibrate(VibrationEffect.createPredefined(effectId)); } catch (Exception ignored) { }
        }
    }

    // ---- Hardware scroll wheel input (Hall-effect burst debounce + clamped stops)

    private static final long WHEEL_COOLDOWN_MS = 340L;

    @Override public boolean onKeyDown(int code, KeyEvent ev) {
        boolean up = code == KeyEvent.KEYCODE_VOLUME_UP
                || code == KeyEvent.KEYCODE_DPAD_UP || code == 103;
        boolean down = code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_DPAD_DOWN || code == 108;
        if (up || down) {
            if (!ev.hasNoModifiers()) return super.onKeyDown(code, ev);
            if (ev.getRepeatCount() > 0) return true; // ignore key repeats
            long now = SystemClock.elapsedRealtime();

            // Hold side button + roll wheel -> hardware speaker volume control!
            if (pttButtonHeld) {
                if (now - lastVolumeStepMs < 95L) return true;
                lastVolumeStepMs = now;
                if (!volumeGestureClaimed) {
                    volumeGestureClaimed = true;
                    if (audio.isRecording()) finishPttTurn(true);
                }
                adjustSpeakerVolume(up ? +1 : -1);
                return true;
            }

            // Our approval/info overlays first, if one of them is the top layer.
            if (now - lastWheelMs >= 130L && routeInputToApprovalUi(down ? 1 : -1, false)) {
                lastWheelMs = now;
                return true;
            }
            if (pinballOverlay != null && pinballOverlay.getVisibility() == View.VISIBLE) {
                pinballOverlay.onWheelStep(down ? 1 : -1);
                return true;
            }
            if (themePicker != null && themePicker.getVisibility() == View.VISIBLE) {
                if (now - lastWheelMs < 130L) return true;
                lastWheelMs = now;
                themePicker.stepSelection(down ? 1 : -1);
                return true;
            }
            if (museOptionOverlay != null && museOptionOverlay.getVisibility() == View.VISIBLE) {
                if (now - lastWheelMs < 130L) return true;
                lastWheelMs = now;
                museOptionOverlay.moveSelection(down ? 1 : -1);
                buzz(VibrationEffect.EFFECT_TICK);
                if (sound != null) sound.playWheelTick();
                return true;
            }
            if (pinPad.getVisibility() == View.VISIBLE
                    || configSheet.getVisibility() == View.VISIBLE
                    || (agentDetailSheet != null && agentDetailSheet.getVisibility() == View.VISIBLE)
                    || (museConfirmOverlay != null && museConfirmOverlay.getVisibility() == View.VISIBLE)
                    || (imageViewerOverlay != null && imageViewerOverlay.getVisibility() == View.VISIBLE)
                    || voicePicker.getVisibility() == View.VISIBLE) {
                return true;
            }

            // Contextual scroll wheel: smoothly scroll overflowing SYS / AGENT / TRANS views before switching mode
            if (activeScrollView != null && ("sys".equals(currentMode()) || "agents".equals(currentMode()) || "interp".equals(currentMode()))) {
                int dir = down ? 1 : -1;
                if (activeScrollView.canScrollVertically(dir)) {
                    if (now - lastWheelMs < 130L) return true;
                    lastWheelMs = now;
                    activeScrollView.smoothScrollBy(0, dir * dp(150));
                    buzz(VibrationEffect.EFFECT_TICK);
                    if (sound != null) sound.playWheelTick();
                    return true;
                }
            }

            if (now - lastWheelMs < WHEEL_COOLDOWN_MS) return true; // absorb multi-pulse Hall-effect burst
            int next = down
                    ? Math.min(MODES.length - 1, activeModeIdx + 1)
                    : Math.max(0, activeModeIdx - 1);
            if (next != activeModeIdx) {
                lastWheelMs = now;
                switchMode(next, true, true);
            } else {
                lastWheelMs = now;
                buzz(VibrationEffect.EFFECT_HEAVY_CLICK); // tactile end-stop at 01 ASK / 05 SYS
            }
            return true;
        }
        return super.onKeyDown(code, ev);
    }

    @Override public boolean onKeyUp(int code, KeyEvent ev) {
        boolean wheel = code == KeyEvent.KEYCODE_VOLUME_UP
                || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_DPAD_UP
                || code == KeyEvent.KEYCODE_DPAD_DOWN
                || code == 103 || code == 108;
        if (wheel) return true;
        return super.onKeyUp(code, ev);
    }

    // ---- HwDaemonClient.Listener --------------------------------------------

    @Override public void onHwConnected(boolean connected, int motorAngle) {
        hwConnected = connected;
        currentMotorAngle = motorAngle;
        renderTopTelemetry();
        if ("sys".equals(currentMode())) renderHero();
    }

    @Override public void onPttDown() {
        noteUserActivity();
        if (inMuseCall) {
            triggerCallBargeIn();
            return;
        }
        if (routeInputToApprovalUi(0, true)) return;
        if (pinballOverlay != null && pinballOverlay.getVisibility() == View.VISIBLE) {
            pinballOverlay.onActionButton();
            return;
        }
        if (museOptionOverlay != null && museOptionOverlay.getVisibility() == View.VISIBLE) {
            museOptionOverlay.confirmSelected();
            return;
        }
        if (imageViewerOverlay != null && imageViewerOverlay.getVisibility() == View.VISIBLE) {
            imageViewerOverlay.hide();
            return;
        }
        pttButtonHeld = true;
        volumeGestureClaimed = false;
        if (handsFreeRecording && audio.isRecording()) {
            handsFreeRecording = false;
            finishPttTurn(false);
            return;
        }
        startPttTurn();
    }

    @Override public void onPttUp(long durationMs) {
        boolean wasVol = volumeGestureClaimed;
        pttButtonHeld = false;
        volumeGestureClaimed = false;
        if (!wasVol && !handsFreeRecording) finishPttTurn(false);
    }

    @Override public void onPttShort() {
        if (inMuseCall) {
            triggerCallBargeIn();
            return;
        }
        if (routeInputToApprovalUi(0, false)) return;
        if (pinballOverlay != null && pinballOverlay.getVisibility() == View.VISIBLE) {
            pinballOverlay.onActionButton();
            return;
        }
        if (museOptionOverlay != null && museOptionOverlay.getVisibility() == View.VISIBLE) {
            museOptionOverlay.confirmSelected();
            return;
        }
        if (imageViewerOverlay != null && imageViewerOverlay.getVisibility() == View.VISIBLE) {
            imageViewerOverlay.hide();
            return;
        }
        if (ringingTimer != null) {
            dismissRingingTimer();
        } else if (handsFreeRecording && audio.isRecording()) {
            handsFreeRecording = false;
            finishPttTurn(false);
        } else if (audio.isPlaying() || "speaking".equals(turnState)) {
            buzz(VibrationEffect.EFFECT_TICK);
            audio.stopPlayback();
            finishSpeakingUi();
            if (activeTurnId != null) gateway.sendBargeIn(activeTurnId);
        } else if (openPendingAgentApprovalFromButton()) {
            // handled: PIN pad opened for the waiting agent job
        } else if (hw != null) {
            hw.sleepDevice();
        }
    }

    @Override public void onPttCancel(String reason) {
        pttButtonHeld = false;
        if ("safety_release".equals(reason) && audio.isRecording()) {
            long elapsed = SystemClock.elapsedRealtime() - recStartElapsedMs;
            if (elapsed >= 1200L) {
                // Seamlessly transition into hands-free lock instead of discarding a >5s recording!
                handsFreeRecording = true;
                buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
                renderCueBar();
                return;
            }
        }
        finishPttTurn(true);
    }

    @Override public void onOtaInstallResult(boolean ok, String error) {
        otaStatusMsg = ok ? "OTA INSTALLED" : ("OTA FAILED: " + error);
        buzz(ok ? VibrationEffect.EFFECT_DOUBLE_CLICK : VibrationEffect.EFFECT_HEAVY_CLICK);
        if ("sys".equals(currentMode())) renderHero();
    }

    // ---- GatewayClient.Listener ---------------------------------------------

    @Override public void onConnectionChanged(boolean connected, String provider, boolean macOnline) {
        gwConnected = connected;
        if (provider != null && !provider.isEmpty()) providerName = provider;
        bridgeOnline = macOnline;
        if (activePresence != null) activePresence.setOffline(!connected);
        if (activePlushAvatar != null) activePlushAvatar.setOffline(!connected);
        if (connected) sendDeviceTelemetryNow();
        else if (inMuseCall) endMuseCallLocal(false);
        syncWakeWordState();
        renderTopTelemetry();
        renderCueBar();
        if ("ask".equals(currentMode()) && askCardIdx < 0) renderHero();
        else if ("memo".equals(currentMode()) && connected) refreshVaultNotes();
        else if ("sys".equals(currentMode()) || "agents".equals(currentMode())) renderHero();
    }

    @Override public void onEngineState(String engine, List<String> available, String persona) {
        if (engine != null && !engine.isEmpty()) activeEngine = engine;
        if (persona != null && !persona.isEmpty()) activePersona = persona;
        availableEngines.clear();
        if (available != null) availableEngines.addAll(available);
        if ("sys".equals(currentMode()) || ("ask".equals(currentMode()) && askCardIdx < 0)) {
            renderHero();
        }
    }

    @Override public void onTurnEmotion(String turnId, String emotion) {
        if (emotion == null || emotion.isEmpty()) return;
        currentEmotion = emotion;
        if (activePresence != null) activePresence.setEmotion(emotion);
        if (activePlushAvatar != null) activePlushAvatar.setEmotion(emotion);
    }

    @Override public void onProactivePush(String source, String title, String body, String emotion) {
        if (body == null || body.trim().isEmpty()) return;
        currentEmotion = (emotion != null && !emotion.isEmpty()) ? emotion : "curious";
        proactiveTag = (title != null && !title.trim().isEmpty()) ? title.trim() : source;
        proactiveMessage = body.trim();
        proactiveProp = detectPropForText(proactiveTag, proactiveMessage);
        noteUserActivity();
        CardStore.Card c = new CardStore.Card("ask", title, body, "");
        askCards.add(c);
        while (askCards.size() > CardStore.MAX_CARDS_PER_MODE) askCards.remove(0);
        askCardIdx = -1;
        persistCards();
        buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
        if (sound != null) sound.playNotify();
        showToastHud(source.toUpperCase() + " · " + proactiveTag.toUpperCase());
        syncEdisonMicroLife();
        if ("ask".equals(currentMode())) renderHero();
    }

    @Override public void onR1SkillInvoke(String callId, String skill, JSONObject params) {
        if ("r1.buzz".equals(skill)) {
            String pat = params != null ? params.optString("pattern", "double") : "double";
            int fx = VibrationEffect.EFFECT_DOUBLE_CLICK;
            if ("tick".equals(pat)) fx = VibrationEffect.EFFECT_TICK;
            else if ("click".equals(pat)) fx = VibrationEffect.EFFECT_CLICK;
            else if ("heavy".equals(pat)) fx = VibrationEffect.EFFECT_HEAVY_CLICK;
            buzz(fx);
            if (sound != null) sound.playNotify();
            if (activePresence != null) activePresence.triggerWakeRipple();
            if (activePlushAvatar != null) activePlushAvatar.triggerPoke();
            if (activeMuseAvatar != null) activeMuseAvatar.triggerPetBounce();
            if (callId != null && !callId.isEmpty()) {
                gateway.sendR1SkillResult(callId, true, null, "");
            }
        } else if ("r1.set_volume".equals(skill)) {
            int pct = params != null ? params.optInt("percent", 50) : 50;
            pct = Math.max(0, Math.min(100, pct));
            if (audioManager != null) {
                int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int target = Math.round(max * (pct / 100f));
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
                showVolumeHud(target, max);
                buzz(VibrationEffect.EFFECT_TICK);
                if (sound != null) sound.playWheelTick();
            }
            if (callId != null && !callId.isEmpty()) {
                try {
                    JSONObject data = new JSONObject();
                    data.put("percent", pct);
                    gateway.sendR1SkillResult(callId, true, data, "");
                } catch (Exception ignored) { }
            }
            sendDeviceTelemetryNow();
        } else if ("r1.camera_capture".equals(skill)) {
            String facing = params != null ? params.optString("facing", "rear") : "rear";
            int angle = "front".equalsIgnoreCase(facing) ? 0 : 180;
            final boolean wasSee = isSeeMode();
            showToastHud("CAPTURING PHOTO…");
            if (hw != null) hw.setMotor(angle);
            if (!wasSee) {
                seeLayer.setVisibility(View.VISIBLE);
                camera.start(seePreview);
            }
            ui.postDelayed(() -> camera.captureOnce(jpeg -> ui.post(() -> {
                if (!wasSee) {
                    camera.stop();
                    seeLayer.setVisibility(View.GONE);
                    if (hw != null) hw.setMotor(90);
                }
                if (jpeg != null && jpeg.length > 0) {
                    if (sound != null) sound.playShutter();
                    buzz(VibrationEffect.EFFECT_CLICK);
                    try {
                        JSONObject data = new JSONObject();
                        data.put("jpeg_b64", Base64.encodeToString(jpeg, Base64.NO_WRAP));
                        data.put("bytes", jpeg.length);
                        data.put("facing", facing);
                        gateway.sendR1SkillResult(callId, true, data, "");
                    } catch (Exception e) {
                        gateway.sendR1SkillResult(callId, false, null, e.getMessage());
                    }
                } else {
                    gateway.sendR1SkillResult(callId, false, null, "camera capture returned empty frame");
                }
            })), wasSee ? 180L : 800L);
        }
    }

    @Override public void onToolStatus(String turnId, String tool, String label) {
        if (activeTurnId != null && turnId != null && !turnId.isEmpty() && !activeTurnId.equals(turnId)) {
            return;
        }
        activeToolLabel = (label != null && !label.isEmpty()) ? label : "WORKING…";
        if (liveSubTv != null) {
            liveSubTv.setText(!liveTranscript.isEmpty()
                    ? ("YOU: \"" + liveTranscript + "\"\n● " + activeToolLabel)
                    : ("● " + activeToolLabel));
            liveSubTv.setTextColor(ACCENT);
        }
        renderCueBar();
    }

    @Override public void onTimerSet(String id, String label, int durationSec, long fireAtMs) {
        if (timerManager != null) {
            timerManager.addTimer(id, label, fireAtMs);
            showToastHud("⏱ " + label.toUpperCase());
            renderTopTelemetry();
            if ("ask".equals(currentMode()) && askCardIdx < 0) renderHero();
        }
    }

    @Override public void onTimerCancel(String id) {
        if (timerManager != null) {
            timerManager.cancel(id);
            showToastHud("TIMER CANCELLED");
            renderTopTelemetry();
            if ("ask".equals(currentMode()) && askCardIdx < 0) renderHero();
        }
    }

    @Override public void onTimersTick(List<TimerManager.TimerItem> active) {
        renderTopTelemetry();
        TimerManager.TimerItem soonest = timerManager != null ? timerManager.getSoonest() : null;
        if (heroTimerPillTv != null) {
            if (soonest != null) {
                heroTimerPillTv.setText("⏱ " + soonest.formatRemaining() + " · " + soonest.label.toUpperCase() + "  ✕");
            } else if ("ask".equals(currentMode()) && askCardIdx < 0) {
                renderHero();
            }
        }
    }

    @Override public void onTimerFired(TimerManager.TimerItem item) {
        ringingTimer = item;
        timerChimeCount = 0;
        if (timerAlarmTitle != null) timerAlarmTitle.setText(item.label);
        if (timerAlarmBanner != null) timerAlarmBanner.setVisibility(View.VISIBLE);
        ui.removeCallbacks(timerAlarmChimeRunnable);
        ui.post(timerAlarmChimeRunnable);
        renderTopTelemetry();
        if ("ask".equals(currentMode()) && askCardIdx < 0) renderHero();
    }

    @Override public void onTurnDelta(String turnId, String delta, String fullText) {
        if (activeTurnId != null && turnId != null && !turnId.isEmpty() && !activeTurnId.equals(turnId)) {
            return;
        }
        if (fullText == null || fullText.trim().isEmpty()) return;
        String clean = fullText.trim();
        captionFullText = clean;
        if ("ask".equals(currentMode()) && "speaking".equals(turnState)) {
            if (liveCaptionTv == null) {
                renderHero();
            } else {
                renderLiveCaptionSpan();
            }
            if (!captionActive) {
                captionActive = true;
                lastCaptionTickMs = SystemClock.elapsedRealtime();
                ui.removeCallbacks(captionTick);
                ui.post(captionTick);
            }
            return;
        }
        String preview = clean;
        if (preview.length() > 140) {
            preview = "…" + preview.substring(preview.length() - 138);
        }
        if (liveSubTv != null) {
            liveSubTv.setText(preview);
            liveSubTv.setTextColor(0xFFF5F2EB);
        }
    }

    @Override public void onTurnState(String turnId, String state, String transcript, String error) {
        if (transcript != null && !transcript.isEmpty()) liveTranscript = transcript;
        if ("thinking".equals(state)) {
            turnState = "thinking";
            captionActive = false;
            ui.removeCallbacks(captionTick);
            if (activePresence != null) activePresence.setState("thinking");
            if (activePlushAvatar != null) activePlushAvatar.setState("thinking");
            if (activeMuseAvatar != null) activeMuseAvatar.setState("thinking");
            if (activeVis != null) activeVis.setState("thinking");
            if (liveSubTv != null && !liveTranscript.isEmpty()) {
                liveSubTv.setText(!activeToolLabel.isEmpty()
                        ? ("YOU: \"" + liveTranscript + "\"\n● " + activeToolLabel)
                        : ("YOU: \"" + liveTranscript + "\"\nTHINKING…"));
                liveSubTv.setTextColor(0xFFF5F2EB);
            }
            renderCueBar();
        } else if ("speaking".equals(state)) {
            turnState = "speaking";
            activeToolLabel = "";
            if ("ask".equals(currentMode()) && liveCaptionTv == null
                    && (!captionFullText.isEmpty() || (!askCards.isEmpty() && askCardIdx >= 0))) {
                renderHero();
            }
            if (activePresence != null) activePresence.setState("speaking");
            if (activePlushAvatar != null) activePlushAvatar.setState("speaking");
            if (activeMuseAvatar != null) activeMuseAvatar.setState("speaking");
            if (activeVis != null) activeVis.setState("speaking");
            updateCaptionBadge();
            if (!captionFullText.isEmpty()) {
                captionActive = true;
                lastCaptionTickMs = SystemClock.elapsedRealtime();
                ui.removeCallbacks(captionTick);
                ui.post(captionTick);
            }
            renderCueBar();
        } else if ("done".equals(state)) {
            serverTurnDone = true;
            if (!audio.isPlaying()) {
                finishSpeakingUi();
            }
        } else if ("error".equals(state)) {
            turnState = "idle";
            serverTurnDone = false;
            captionActive = false;
            ui.removeCallbacks(captionTick);
            renderCueBar();
            CardStore.Card errCard = new CardStore.Card(currentMode(), "Gateway Error", error, "");
            if ("see".equals(currentMode())) {
                latestSeeCard = errCard;
                seeAnswerTitle.setText("ERROR");
                seeAnswerBody.setText(error);
                seeAnswerSheet.setVisibility(View.VISIBLE);
            } else {
                askCards.add(errCard);
                while (askCards.size() > CardStore.MAX_CARDS_PER_MODE) askCards.remove(0);
                askCardIdx = askCards.size() - 1;
                renderHero();
            }
            persistCards();
        }
    }

    @Override public void onCard(String mode, String title, String body, String vaultNote, String engine) {
        CardStore.Card c = new CardStore.Card(mode, title, body, vaultNote, null, engine);
        if ("see".equals(mode)) {
            latestSeeCard = c;
            seeAnswerTitle.setText(c.title.toUpperCase());
            seeAnswerBody.setText(c.body);
            if ("qr".equals(seeSubMode)) {
                tryApplyQrConfig(c.body);
            }
            if (isSeeMode()) seeAnswerSheet.setVisibility(View.VISIBLE);
            persistCards();
        } else if ("interp".equals(mode)) {
            latestInterpCard = c;
            if ("interp".equals(currentMode())) renderHero();
        } else if ("memo".equals(mode)) {
            memoCards.add(c);
            while (memoCards.size() > CardStore.MAX_CARDS_PER_MODE) memoCards.remove(0);
            memoCardIdx = memoCards.size() - 1;
            persistCards();
            if ("memo".equals(currentMode())) {
                refreshVaultNotes();
                renderHero();
            }
        } else if ("agents".equals(mode)) {
            buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
            if ("agents".equals(currentMode())) renderHero();
        } else {
            boolean alreadySpeaking = "speaking".equals(turnState) && audio != null && audio.getPlaybackPlayedMs() > 0L;
            askCards.add(c);
            while (askCards.size() > CardStore.MAX_CARDS_PER_MODE) askCards.remove(0);
            askCardIdx = askCards.size() - 1;
            persistCards();
            captionFullText = (c.body == null) ? "" : c.body;
            if (!alreadySpeaking) {
                captionCharProgress = 0f;
            }
            if ("thinking".equals(turnState) || "speaking".equals(turnState)) {
                turnState = "speaking";
                captionActive = true;
                lastCaptionTickMs = SystemClock.elapsedRealtime();
            } else {
                captionActive = false;
                captionCharProgress = captionFullText.length();
            }
            if ("ask".equals(currentMode())) {
                if (alreadySpeaking && liveCaptionTv != null) {
                    // Already showing streaming split-screen captions: update seamlessly without restarting from 0!
                    updateCaptionBadge();
                    renderLiveCaptionSpan();
                } else {
                    renderHero();
                }
                if (captionActive) {
                    ui.removeCallbacks(captionTick);
                    ui.post(captionTick);
                }
            }
        }
    }

    // Release-to-first-audio latency: the number that decides whether voice feels instant.
    private volatile long voiceReleaseAtMs = 0L;
    private volatile String voiceLatencyTurnId = null;
    private volatile int lastVoiceLatencyMs = -1;

    @Override public void onTtsChunk(String turnId, byte[] pcm24k, int sampleRate, boolean isFinal) {
        if (activeTurnId != null && turnId != null && !turnId.isEmpty() && !activeTurnId.equals(turnId)) {
            return; // drop stale audio chunks from an interrupted turn
        }
        String measuring = voiceLatencyTurnId;
        if (measuring != null && measuring.equals(turnId) && pcm24k != null && pcm24k.length > 0) {
            voiceLatencyTurnId = null;
            lastVoiceLatencyMs = (int) (SystemClock.elapsedRealtime() - voiceReleaseAtMs);
            ui.post(() -> {
                Log.i("R1Voice", "release-to-first-audio " + lastVoiceLatencyMs + " ms");
                if ("sys".equals(currentMode())) renderHero();
            });
        }
        audio.playPcmChunk(pcm24k, sampleRate, isFinal);
    }

    @Override public void onAgentJobs(boolean macOnline, JSONArray jobs) {
        bridgeOnline = macOnline;
        agentJobs = jobs;
        syncEdisonMicroLife();
        renderTopTelemetry();
        if ("agents".equals(currentMode())) renderHero();
    }

    @Override public void onApprovalResult(String approvalId, boolean ok, String error) {
        buzz(ok ? VibrationEffect.EFFECT_DOUBLE_CLICK : VibrationEffect.EFFECT_HEAVY_CLICK);
        if (!ok) {
            otaStatusMsg = "PIN ERROR: " + error;
            if (error != null && error.startsWith("pin_locked_")) {
                cueText.setText("PIN LOCKED · WAIT " + error.substring(11).toUpperCase());
            } else {
                cueText.setText("INVALID PIN · TRY AGAIN");
            }
            cueText.setTextColor(REC_CORAL);
        }
    }

    @Override public void onOfflineQueueChanged(int remaining, String lastSyncedTitle) {
        renderTopTelemetry();
        if (lastSyncedTitle != null && !lastSyncedTitle.isEmpty()) {
            memoCards.add(new CardStore.Card("memo", "Synced: " + lastSyncedTitle,
                    "Offline capture uploaded to your VPS Markdown vault and purged locally.", ""));
            while (memoCards.size() > CardStore.MAX_CARDS_PER_MODE) memoCards.remove(0);
            memoCardIdx = memoCards.size() - 1;
            persistCards();
            otaStatusMsg = "SYNCED: " + lastSyncedTitle.toUpperCase();
            if ("memo".equals(currentMode())) refreshVaultNotes();
            if ("memo".equals(currentMode()) || "sys".equals(currentMode())) renderHero();
        }
    }

    @Override public void onOtaAvailable(int versionCode, String versionName, String sha256, String notes) {
        otaPendingVersion = versionCode;
        otaStatusMsg = "UPDATE v" + versionName + " READY";
        if ("sys".equals(currentMode())) renderHero();
    }

    // ---- Muse BLE pairing callbacks ----------------------------------------

    @Override public void onMuseStatus(boolean paired, boolean connected) {
        musePaired = paired;
        museConnected = connected;
        if ("sys".equals(currentMode()) || "ask".equals(currentMode())) renderHero();
    }

    @Override public void onMuseConfig(String name, String voiceMode, String inputMode) {
        if (name != null && !name.isEmpty()) museName = name;
        if (voiceMode != null && !voiceMode.isEmpty()) museVoiceMode = voiceMode;
        if (inputMode != null && !inputMode.isEmpty()) museInputMode = inputMode;
        if ("sys".equals(currentMode())) renderHero();
    }

    @Override public void onMuseOptionPrompt(String promptId, String widgetId, String messageId,
                                             String question, List<String> options, int stateVersion) {
        if (options == null || options.isEmpty()) return;
        pendingOptPromptId = promptId != null ? promptId : "";
        pendingOptWidgetId = widgetId != null ? widgetId : "";
        pendingOptMessageId = messageId != null ? messageId : "";
        pendingOptQuestion = question != null ? question : "";
        pendingOptChoices = new ArrayList<>(options);
        pendingOptStateVer = stateVersion;
        buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
        if (sound != null) sound.playNotify();
        reopenPendingOptionOverlay();
    }

    private void reopenPendingOptionOverlay() {
        if (museOptionOverlay == null || pendingOptChoices.isEmpty()) return;
        museOptionOverlay.show(pendingOptPromptId, pendingOptWidgetId, pendingOptMessageId,
                pendingOptQuestion, pendingOptChoices, pendingOptStateVer,
                new MuseOptionOverlay.Callback() {
                    @Override public void onOptionChosen(String pid, String wid, String mid,
                                                         int idx, String text, int sv) {
                        pendingOptChoices.clear();
                        buzz(VibrationEffect.EFFECT_CLICK);
                        if (sound != null) sound.playPttOn();
                        gateway.sendMuseOptionSelect(pid, wid, mid, idx, text, sv);
                        showToastHud("PICKED: " + text.toUpperCase());
                        if ("ask".equals(currentMode())) renderHero();
                    }
                    @Override public void onDismissed() {
                        if ("ask".equals(currentMode())) renderHero();
                    }
                });
    }

    @Override public void onMuseCmdConfirm(String confirmId, String command, String summary,
                                           String risk, boolean requirePin, int timeoutMs) {
        if (museConfirmOverlay == null) return;
        activeConfirmId = confirmId != null ? confirmId : "";
        activeConfirmRequirePin = requirePin;
        activeConfirmSummary = summary != null && !summary.isEmpty() ? summary : command;
        museConfirmHead.setText(("MUSE · " + (command != null ? command : "ACTION")).toUpperCase());
        museConfirmBody.setText(activeConfirmSummary + (requirePin ? "\n\n(PIN required to confirm)" : ""));
        museConfirmApproveBtn.setText(requirePin ? "ALLOW · PIN" : "ALLOW");
        if (museConfirmScroll != null) museConfirmScroll.scrollTo(0, 0);
        museConfirmOverlay.setVisibility(View.VISIBLE);
        museConfirmOverlay.bringToFront();
        museConfirmShownAtMs = SystemClock.elapsedRealtime();
        buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
        if (sound != null) sound.playNotify();
    }

    @Override public void onMuseShowImage(String mediaId, String urlPath, String caption, int durationMs) {
        if (imageViewerOverlay == null || urlPath == null || urlPath.isEmpty()) return;
        String fullUrl = urlPath.startsWith("http")
                ? urlPath
                : (config.getGatewayHttpUrl() + (urlPath.startsWith("/") ? urlPath : ("/" + urlPath)));
        buzz(VibrationEffect.EFFECT_TICK);
        imageViewerOverlay.showFromUrl(fullUrl, config.getDeviceToken(), caption, durationMs);
    }

    @Override public void onMuseAvatarUpdated(String etag, String bgColor, boolean hasStill) {
        if (etag != null && !etag.isEmpty()) museAvatarEtag = etag;
        if (hasStill && activeMuseAvatar != null) {
            activeMuseAvatar.loadFromGateway(
                    config.getGatewayHttpUrl() + "/api/muse/avatar/still", config.getDeviceToken());
        }
    }

    @Override public void onMuseHistoryBatch(JSONArray messages, String sessionId) {
        if (sessionId != null) museSessionId = sessionId;
        if (messages == null || messages.length() == 0) {
            showToastHud("HISTORY UP TO DATE");
            return;
        }
        int added = 0;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.optJSONObject(i);
            if (m == null) continue;
            String role = m.optString("role", "");
            String text = m.optString("text", "").trim();
            if (text.isEmpty() || !"assistant".equalsIgnoreCase(role)) continue;
            boolean exists = false;
            for (CardStore.Card existing : askCards) {
                if (text.equals(existing.body)) { exists = true; break; }
            }
            if (!exists) {
                askCards.add(new CardStore.Card("ask", museName, text, ""));
                added++;
            }
        }
        while (askCards.size() > CardStore.MAX_CARDS_PER_MODE) askCards.remove(0);
        if (added > 0) {
            askCardIdx = askCards.size() - 1;
            persistCards();
            showToastHud("SYNCED " + added + " MUSE REPLIES");
        } else {
            showToastHud("HISTORY SYNCED");
        }
        if ("ask".equals(currentMode()) || "sys".equals(currentMode())) renderHero();
    }

    @Override public void onMuseSideChatChanged(String sessionId) {
        museSessionId = sessionId != null ? sessionId : "";
        if ("sys".equals(currentMode()) || "ask".equals(currentMode())) renderHero();
    }

    @Override public void onCallState(String state, String mode, String reason, String error) {
        if (!inMuseCall && !"connecting".equals(state) && !"active".equals(state)) return;
        String mLabel = "video".equals(mode) ? "VIDEO CALL" : "VOICE CALL";
        if ("connecting".equals(state)) {
            callHeaderTv.setText("● " + mLabel + " · CONNECTING…");
            callHeaderTv.setTextColor(ACCENT);
        } else if ("active".equals(state)) {
            callHeaderTv.setText("● " + mLabel + " · LIVE");
            callHeaderTv.setTextColor(OK_GREEN);
            if (callPlushAvatar != null && "voice".equals(mode)) {
                callPlushAvatar.setState("listening");
            }
        } else if ("working".equals(state)) {
            callHeaderTv.setText("● " + mLabel + " · THINKING…");
            callHeaderTv.setTextColor(ACCENT);
            if (callPlushAvatar != null && "voice".equals(mode)) {
                callPlushAvatar.setState("thinking");
            }
        } else if ("ended".equals(state) || "error".equals(state)) {
            String toast;
            if ("error".equals(state) && error != null && error.contains("404")) {
                toast = "MUSE VM REALTIME CALLS NOT ENABLED YET";
            } else if ("error".equals(state) && error != null && !error.isEmpty()) {
                toast = "CALL ERR: " + error.toUpperCase();
            } else {
                toast = "CALL ENDED" + (reason != null && !reason.isEmpty() ? (" · " + reason.toUpperCase()) : "");
            }
            endMuseCallLocal(false);
            showToastHud(toast);
        }
    }

    @Override public void onCallCaption(String responseId, String delta, String text, boolean isFinal) {
        if (!inMuseCall || callCaptionTv == null) return;
        if (text != null && !text.isEmpty()) {
            callCaptionBuf.setLength(0);
            callCaptionBuf.append(text);
        } else if (delta != null && !delta.isEmpty()) {
            callCaptionBuf.append(delta);
        }
        String cur = callCaptionBuf.toString().trim();
        if (!cur.isEmpty()) {
            callCaptionTv.setText(cur);
        }
        if (isFinal && !cur.isEmpty()) {
            askCards.add(new CardStore.Card("ask", museName + " (Call)", cur, ""));
            while (askCards.size() > CardStore.MAX_CARDS_PER_MODE) askCards.remove(0);
            persistCards();
        }
    }

    @Override public void onCallFlush() {
        audio.flushPlaybackImmediate();
    }

    @Override public void onCallAudioDown(byte[] pcm24k) {
        if (!inMuseCall || pcm24k == null || pcm24k.length == 0) return;
        audio.playPcmChunk(pcm24k, AudioEngine.CALL_RATE, false);
    }

    /** Set while a switch to the call video view is queued on the UI thread. */
    private final java.util.concurrent.atomic.AtomicBoolean callVideoShowPending =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    // Arrives on the WebSocket thread. Queuing the frame is thread-safe, but the
    // view switch must run on the UI thread: doing it here threw
    // CalledFromWrongThreadException, which closed the socket and ended the call.
    @Override public void onCallVideoDown(byte[] h264Unit) {
        final MuseVideoView view = callVideoView;
        if (!inMuseCall || view == null || h264Unit == null || h264Unit.length == 0) return;
        view.pushUnit(h264Unit);
        if (view.getVisibility() != View.VISIBLE && callVideoShowPending.compareAndSet(false, true)) {
            ui.post(() -> {
                callVideoShowPending.set(false);
                if (!inMuseCall || callVideoView != view) return;
                if (callCamPreview != null) callCamPreview.setVisibility(View.GONE);
                view.setVisibility(View.VISIBLE);
                view.startDecoder(); // no-op until its surface exists; the view starts it then
            });
        }
    }

    private void sendDeviceTelemetryNow() {
        if (gateway == null || !gateway.isConnected()) return;
        int rssi = -127;
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo wi = wm.getConnectionInfo();
                if (wi != null) rssi = wi.getRssi();
            }
        } catch (Exception ignored) { }
        int volPct = 50;
        try {
            if (audioManager != null) {
                int max = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                volPct = Math.round(100f * audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) / max);
            }
        } catch (Exception ignored) { }
        String thermal = "nominal";
        try {
            if (powerManager != null) {
                int ts = powerManager.getCurrentThermalStatus();
                if (ts >= PowerManager.THERMAL_STATUS_SEVERE) thermal = "severe";
                else if (ts >= PowerManager.THERMAL_STATUS_MODERATE) thermal = "moderate";
                else if (ts >= PowerManager.THERMAL_STATUS_LIGHT) thermal = "light";
            }
        } catch (Exception ignored) { }
        gateway.sendDeviceTelemetry(batteryPct, usbPlugged, rssi, volPct, currentMode(), thermal, lastVoiceLatencyMs);
    }

    @Override public void onMuseBleReady(String bleName) {
        if (museBle != null) museBle.start(bleName);
        if ("sys".equals(currentMode())) renderHero();
    }

    @Override public void onMuseBleTx(String hex) {
        if (museBle != null) museBle.sendTxHex(hex);
    }

    @Override public void onMuseBlePaired(String username, String bleName) {
        musePaired = true;
        musePairStatus = "MUSE PAIRED! (" + (username.isEmpty() ? bleName : username) + ")";
        buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
        if (sound != null) sound.playNotify();
        ui.postDelayed(() -> {
            if (museBle != null) museBle.stop();
            if ("sys".equals(currentMode())) renderHero();
        }, 1200L);
        if ("sys".equals(currentMode())) renderHero();
    }

    @Override public void onMuseBleError(String error) {
        musePairStatus = "MUSE ERR: " + error;
        if (museBle != null) museBle.stop();
        if ("sys".equals(currentMode())) renderHero();
    }

    @Override public void onBleStatus(String status) {
        musePairStatus = status;
        if ("sys".equals(currentMode())) renderHero();
    }

    @Override public void onBleRx(String hex) {
        gateway.sendMuseBleRx(hex);
    }

    @Override public void onBleMtu(int mtu) {
        gateway.sendMuseBleMtu(mtu);
    }

    @Override public void onBleDisconnect() {
        gateway.sendMuseBleDisconnect();
    }

    // ---- SensorEventListener (3D gravity parallax + horizon + face-down hush)

    @Override public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() != Sensor.TYPE_ACCELEROMETER) return;
        float gx = event.values[0];
        float gy = event.values[1];
        float gz = event.values[2];

        if (activePresence != null) {
            activePresence.setTilt(gx, gy);
        }
        if (activePlushAvatar != null) {
            activePlushAvatar.setTilt(gx, gy);
        }
        if (activeMuseAvatar != null) {
            activeMuseAvatar.setTilt(gx, gy);
        }
        if (activePresence != null || activePlushAvatar != null) {
            double mag = Math.sqrt(gx * gx + gy * gy + gz * gz);
            if (mag > 22.5) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastShakeMs > 2400L) {
                    lastShakeMs = now;
                    if (activePresence != null) activePresence.triggerDizzy();
                    if (activePlushAvatar != null) activePlushAvatar.triggerDizzy();
                    buzz(VibrationEffect.EFFECT_TICK);
                    if (sound != null) sound.playWheelTick();
                }
            }
        }
        // Flip-over tumble physics (inspired by Muse Charm upside-down tumble!)
        if (gy < -6.2f && (activePresence != null || activePlushAvatar != null || activeMuseAvatar != null)) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastFlipTumbleMs > 2800L) {
                lastFlipTumbleMs = now;
                if (activePresence != null) activePresence.triggerFlipTumble();
                if (activePlushAvatar != null) activePlushAvatar.triggerFlipTumble();
                if (activeMuseAvatar != null) activeMuseAvatar.triggerFlipTumble();
                buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
                if (sound != null) sound.playNotify();
            }
        }
        if (isSeeMode() && seeReticle != null) {
            float rollDeg = (float) Math.toDegrees(Math.atan2(gx, Math.max(1.5, Math.abs(gy))));
            seeReticle.setRollDegrees(rollDeg);
        }

        // Physical gesture: placing the R1 face-down hushes active TTS speech instantly
        if (gz < -8.0f && audio.isPlaying()) {
            long now = SystemClock.elapsedRealtime();
            if (faceDownSinceMs == 0L) faceDownSinceMs = now;
            else if (now - faceDownSinceMs > 320L) {
                faceDownSinceMs = 0L;
                buzz(VibrationEffect.EFFECT_TICK);
                audio.stopPlayback();
                turnState = "idle";
                if (activePresence != null) activePresence.setState("idle");
                if (activePlushAvatar != null) activePlushAvatar.setState("idle");
                if (activeTurnId != null) gateway.sendBargeIn(activeTurnId);
                renderCueBar();
                renderHero();
            }
        } else {
            faceDownSinceMs = 0L;
        }
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }
}
