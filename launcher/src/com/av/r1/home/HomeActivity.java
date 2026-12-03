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
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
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
    private static final int ACCENT = 0xFFE8A838;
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
    private Vibrator vibrator;
    private AudioManager audioManager;
    private PowerManager powerManager;
    private boolean musePaired = false;
    private boolean museConnected = false;
    private String musePairStatus = "";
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
    private VoicePickerOverlay voicePicker;
    private LinearLayout configSheet;
    private EditText configUrlIn;
    private EditText configTokIn;

    // Active dynamic views inside current hero
    private TextView heroClockTv;
    private TextView heroDateTv;
    private EdisonAvatarView activePresence;
    private InstrumentVisualizerView activeVis;
    private TapeReelView activeReel;
    private TextView memoTimerTv;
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
            float dt = (lastCaptionTickMs == 0L) ? 0.06f : Math.min(0.2f, Math.max(0.01f, (now - lastCaptionTickMs) / 1000f));
            lastCaptionTickMs = now;

            // Advance word cursor in sync with live voiced audio (pauses naturally when Edison pauses)
            float charsPerSec = speechVoiceActive ? 15.8f : 2.8f;
            float maxBeforeDone = Math.max(0f, captionFullText.length() - 1f);
            captionCharProgress = Math.min(maxBeforeDone, captionCharProgress + charsPerSec * dt);
            renderLiveCaptionSpan();
            ui.postDelayed(this, 60L);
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
                long tenths = (ms % 1000L) / 100L;
                memoTimerTv.setText(String.format(Locale.US, "%02d:%02d.%d", secs / 60L, secs % 60L, tenths));
                ui.postDelayed(this, 100L);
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
            boolean changed = (plugged != usbPlugged);
            usbPlugged = plugged;
            if (changed) applyDockAndBrightness();
            syncEdisonMicroLife();
            renderTopTelemetry();
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        applyImmersiveFullscreen();

        config = new ConfigStore(this);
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
        }));
        audio.setPlaybackVisemeCallback((rms, mouthOpen, mouthWide, emphasis) -> {
            speechVoiceActive = (rms > 0.055f || mouthOpen > 0.08f);
            EdisonAvatarView av = activePresence;
            if (av != null) av.pushSpeechViseme(rms, mouthOpen, mouthWide, emphasis);
        });
        audio.setPlaybackCompleteCallback(() -> ui.post(() -> {
            if (serverTurnDone && "speaking".equals(turnState)) {
                finishSpeakingUi();
            }
        }));
        sound = new SoundEngine();
        camera = new CameraCapture(this);
        museBle = new MuseBleServer(this, this);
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

    private boolean handleConfigIntent(Intent intent) {
        if (intent == null) return false;
        String url = intent.getStringExtra("gateway_url");
        String tok = intent.getStringExtra("token");
        if (url != null || tok != null) {
            config.save(url, tok);
            return true;
        }
        return false;
    }

    @Override protected void onResume() {
        super.onResume();
        applyImmersiveFullscreen();
        ui.removeCallbacks(sleepGatewayRunnable);
        if (gateway != null) gateway.resumeFromSleep();
        ui.post(clockTick);
        if (sensorManager != null && accelSensor != null) {
            sensorManager.registerListener(this, accelSensor, SensorManager.SENSOR_DELAY_UI);
        }
        if (activePresence != null) {
            activePresence.onHostResume();
            activePresence.triggerWakeRipple();
        }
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
        ui.removeCallbacks(recTimerTick);
        ui.removeCallbacks(captionTick);
        if (activePresence != null) activePresence.onHostPause();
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
        if (museBle != null) museBle.stop();
        audio.release();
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

        // Layer 4b: Dark ElevenLabs voice picker overlay
        voicePicker = new VoicePickerOverlay(this);
        voicePicker.setVisibility(View.GONE);
        rootFrame.addView(voicePicker, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 4b: Dark Gateway config sheet (replaces white AlertDialog)
        buildConfigSheet();
        rootFrame.addView(configSheet, new FrameLayout.LayoutParams(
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
            if (hw != null) hw.setMotor(cameraAngle);
            camera.start(seePreview);
            if (latestSeeCard != null) {
                seeAnswerTitle.setText(latestSeeCard.title.toUpperCase());
                seeAnswerBody.setText(latestSeeCard.body);
                seeAnswerSheet.setVisibility(View.VISIBLE);
            }
        } else {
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
        activeVis = null;
        activeReel = null;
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

            activePresence = new EdisonAvatarView(this);
            syncEdisonMicroLife();
            activePresence.setState("idle");
            activePresence.setOnClickListener(v -> {
                buzz(VibrationEffect.EFFECT_TICK);
                activePresence.triggerWakeRipple();
            });

            TextView modelTag = new TextView(this);
            boolean canSwitch = gwConnected && availableEngines.size() > 1;
            modelTag.setText(shortProviderLabel() + (canSwitch ? " ⇄" : ""));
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

            col.addView(activePresence, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            col.addView(modelTag);

            if (!askCards.isEmpty()) {
                TextView lastBtn = makeGlassPill("LAST REPLY (" + askCards.size() + ")");
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.topMargin = dp(6);
                lastBtn.setOnClickListener(v -> {
                    askCardIdx = askCards.size() - 1;
                    renderHero();
                });
                col.addView(lastBtn, lp);
            }

            updateClockTexts();
            return col;
        }

        // Active 3D avatar (listening/thinking full-screen OR speaking + accessible live captions card)
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(12), dp(2), dp(20), dp(6));

        if (busy && ("listening".equals(turnState) || "thinking".equals(turnState) || askCards.isEmpty() || askCardIdx < 0)) {
            // Full-screen 3D Edison listening attentively or thinking with orbiting golden sparks
            activePresence = new EdisonAvatarView(this);
            syncEdisonMicroLife();
            activePresence.setState(turnState);
            col.addView(activePresence, new LinearLayout.LayoutParams(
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

        // Split hero: Expressive talking 3D Edison on top + high-contrast Live Captions card below
        activePresence = new EdisonAvatarView(this);
        syncEdisonMicroLife();
        activePresence.setState(turnState);
        activePresence.setOnClickListener(v -> {
            buzz(VibrationEffect.EFFECT_TICK);
            if ("speaking".equals(turnState)) {
                activePresence.triggerWakeRipple();
            } else {
                askCardIdx = -1;
                renderHero();
            }
        });
        col.addView(activePresence, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.94f));

        if (!askCards.isEmpty() && askCardIdx >= 0 && askCardIdx < askCards.size()) {
            final CardStore.Card c = askCards.get(askCardIdx);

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

            TextView replayBtn = new TextView(this);
            replayBtn.setText("▶");
            replayBtn.setTextColor(gwConnected ? ACCENT : DIM);
            replayBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            replayBtn.setPadding(dp(8), dp(2), dp(8), dp(2));
            replayBtn.setOnClickListener(v -> replayCardAudio(c));
            hdr.addView(replayBtn);

            TextView newChatBtn = new TextView(this);
            newChatBtn.setText("↺");
            newChatBtn.setTextColor(gwConnected ? FG_SOFT : DIM);
            newChatBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            newChatBtn.setPadding(dp(6), dp(2), dp(6), dp(2));
            newChatBtn.setOnClickListener(v -> resetConversationSession());
            hdr.addView(newChatBtn);

            if (askCards.size() > 1) {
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

            // Populate caption text & sync live highlight state
            captionFullText = (c.body == null) ? "" : c.body;
            if (!"speaking".equals(turnState)) {
                captionActive = false;
                captionCharProgress = captionFullText.length();
            }
            updateCaptionBadge();
            renderLiveCaptionSpan();
        }

        return col;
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
            sb.setSpan(new ForegroundColorSpan(0xFFF5B841), wordStart, wordEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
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

    private View buildMemoHero() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(6), dp(24), dp(8));

        if ("listening".equals(turnState)) {
            col.setGravity(Gravity.CENTER);

            TextView badge = new TextView(this);
            badge.setText(gwConnected ? "● REC · VAULT LIVE" : "● REC · OFFLINE QUEUE");
            badge.setTextColor(REC_CORAL);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            badge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            badge.setLetterSpacing(0.16f);
            col.addView(badge);

            activeReel = new TapeReelView(this);
            activeReel.setRecording(true);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(dp(132), dp(132));
            rlp.topMargin = dp(10);
            rlp.bottomMargin = dp(8);
            col.addView(activeReel, rlp);

            memoTimerTv = new TextView(this);
            memoTimerTv.setText("00:00.0");
            memoTimerTv.setTextColor(FG);
            memoTimerTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 36f);
            memoTimerTv.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL);
            col.addView(memoTimerTv);

            ui.removeCallbacks(recTimerTick);
            ui.post(recTimerTick);
            return col;
        }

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
        title.setText(c.title.toUpperCase());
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
        bridgePill.setPadding(0, 0, 0, dp(8));
        col.addView(bridgePill);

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
        final JSONObject apr = job.optJSONObject("approval");
        boolean needsApproval = "awaiting_approval".equals(status) && apr != null;

        int railColor = DIM;
        if ("done".equals(status)) railColor = OK_GREEN;
        else if (needsApproval || "running".equals(status)) railColor = ACCENT;
        else if ("failed".equals(status) || "interrupted".equals(status)) railColor = REC_CORAL;

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.HORIZONTAL);
        outer.setBackground(rounded(SURFACE, needsApproval ? ACCENT : BORDER, 10));
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        olp.bottomMargin = dp(8);
        outer.setLayoutParams(olp);

        View rail = new View(this);
        rail.setBackgroundColor(railColor);
        outer.addView(rail, new LinearLayout.LayoutParams(dp(3), ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setPadding(dp(11), dp(10), dp(11), dp(10));

        TextView head = new TextView(this);
        head.setText(status.replace('_', ' ').toUpperCase());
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

        if (needsApproval) {
            final String approvalId = apr.optString("approval_id", "");
            final String action = apr.optString("action", "Approve action");

            LinearLayout btns = new LinearLayout(this);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.topMargin = dp(10);

            TextView approve = makeActionBtn("APPROVE · PIN", ACCENT, BG);
            approve.setOnClickListener(v -> pinPad.show(action, new PinPadOverlay.Callback() {
                @Override public void onPinComplete(String pin) {
                    buzz(VibrationEffect.EFFECT_CLICK);
                    gateway.sendAgentApproval(jobId, approvalId, true, pin);
                }
                @Override public void onCancel() { }
            }));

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
                "QUEUE " + offlineQueue.count() + " · #" + ConfigStore.APP_VERSION_CODE, ACCENT),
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

        // Voice picker + Speaker volume touch row
        LinearLayout audioRow = new LinearLayout(this);
        audioRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams arlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arlp.topMargin = dp(6);

        TextView voiceBtn = makeActionBtn("VOICE", SURFACE, ACCENT);
        voiceBtn.setOnClickListener(v -> openVoicePicker());

        TextView volDown = makeActionBtn("VOL −", SURFACE, FG);
        volDown.setOnClickListener(v -> adjustSpeakerVolume(-1));

        TextView volUp = makeActionBtn("VOL +", SURFACE, FG);
        volUp.setOnClickListener(v -> adjustSpeakerVolume(+1));

        audioRow.addView(voiceBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
        audioRow.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
        audioRow.addView(volDown, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        audioRow.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
        audioRow.addView(volUp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        col.addView(audioRow, arlp);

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

    private void openVoicePicker() {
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
            if (userBrt > 0f) {
                lp.screenBrightness = Math.max(0.08f, Math.min(1f, userBrt));
            } else if (dockActive) {
                lp.screenBrightness = 0.28f;
            } else {
                lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            }
            getWindow().setAttributes(lp);
        } catch (Exception ignored) { }
    }

    private void adjustBrightness(float delta) {
        float cur = config.getBrightness();
        if (cur < 0f) cur = 0.60f;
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
            String url = uri.getQueryParameter("url");
            String tok = uri.getQueryParameter("token");
            if (url != null && !url.isEmpty()) {
                config.save(url, tok);
                gateway.reconnect();
                buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
                if (sound != null) sound.playNotify();
                showToastHud("QR CONFIG APPLIED");
                return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    private void showToastHud(String label) {
        if (modeHudPill == null) return;
        ui.removeCallbacks(hideHudRunnable);
        modeHudPill.setText(label);
        modeHudPill.setVisibility(View.VISIBLE);
        modeHudPill.setAlpha(0f);
        modeHudPill.animate().alpha(1f).setDuration(90).start();
        ui.postDelayed(hideHudRunnable, 950L);
    }

    private boolean hasPendingAgentApproval() {
        for (int i = 0; i < agentJobs.length(); i++) {
            JSONObject j = agentJobs.optJSONObject(i);
            if (j != null && "awaiting_approval".equals(j.optString("status", ""))) return true;
        }
        return false;
    }

    private void syncEdisonMicroLife() {
        EdisonAvatarView av = activePresence;
        if (av == null) return;
        av.setOffline(!gwConnected);
        av.setCharging(usbPlugged);
        av.setLowBattery(batteryPct >= 0 && batteryPct <= 15 && !usbPlugged);
        av.setAgentAttention(hasPendingAgentApproval());
        av.setEmotion(currentEmotion);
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
                ? Collections.singletonList("edison")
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
        activeTurnId = "replay_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        serverTurnDone = false;
        turnState = "speaking";
        captionFullText = card.body;
        captionCharProgress = 0f;
        captionActive = "ask".equals(currentMode());
        lastCaptionTickMs = SystemClock.elapsedRealtime();
        if (activePresence != null) activePresence.setState("speaking");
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
        speechVoiceActive = false;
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
                if (activeVis != null) activeVis.pushMicLevel(rms);
                if (activeReel != null) activeReel.pushLevel(rms);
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

            if (pinPad.getVisibility() == View.VISIBLE
                    || configSheet.getVisibility() == View.VISIBLE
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
    }

    @Override public void onProactivePush(String source, String title, String body, String emotion) {
        if (body == null || body.trim().isEmpty()) return;
        currentEmotion = (emotion != null && !emotion.isEmpty()) ? emotion : "curious";
        CardStore.Card c = new CardStore.Card("ask", title, body, "");
        askCards.add(c);
        while (askCards.size() > CardStore.MAX_CARDS_PER_MODE) askCards.remove(0);
        askCardIdx = askCards.size() - 1;
        persistCards();
        buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
        if (sound != null) sound.playNotify();
        showToastHud(source.toUpperCase() + " · " + title.toUpperCase());
        syncEdisonMicroLife();
        if ("ask".equals(currentMode())) renderHero();
    }

    @Override public void onR1SkillInvoke(String skill, JSONObject params) {
        if ("r1.buzz".equals(skill)) {
            String pat = params != null ? params.optString("pattern", "double") : "double";
            int fx = VibrationEffect.EFFECT_DOUBLE_CLICK;
            if ("tick".equals(pat)) fx = VibrationEffect.EFFECT_TICK;
            else if ("click".equals(pat)) fx = VibrationEffect.EFFECT_CLICK;
            else if ("heavy".equals(pat)) fx = VibrationEffect.EFFECT_HEAVY_CLICK;
            buzz(fx);
            if (sound != null) sound.playNotify();
            if (activePresence != null) activePresence.triggerWakeRipple();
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

    @Override public void onTurnState(String turnId, String state, String transcript, String error) {
        if (transcript != null && !transcript.isEmpty()) liveTranscript = transcript;
        if ("thinking".equals(state)) {
            turnState = "thinking";
            captionActive = false;
            ui.removeCallbacks(captionTick);
            if (activePresence != null) activePresence.setState("thinking");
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
            if ("ask".equals(currentMode()) && liveCaptionTv == null && !askCards.isEmpty() && askCardIdx >= 0) {
                renderHero();
            }
            if (activePresence != null) activePresence.setState("speaking");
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

    @Override public void onCard(String mode, String title, String body, String vaultNote) {
        CardStore.Card c = new CardStore.Card(mode, title, body, vaultNote);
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
            askCards.add(c);
            while (askCards.size() > CardStore.MAX_CARDS_PER_MODE) askCards.remove(0);
            askCardIdx = askCards.size() - 1;
            persistCards();
            captionFullText = (c.body == null) ? "" : c.body;
            captionCharProgress = 0f;
            if ("thinking".equals(turnState) || "speaking".equals(turnState)) {
                turnState = "speaking";
                captionActive = true;
                lastCaptionTickMs = SystemClock.elapsedRealtime();
            } else {
                captionActive = false;
                captionCharProgress = captionFullText.length();
            }
            if ("ask".equals(currentMode())) {
                renderHero();
                if (captionActive) {
                    ui.removeCallbacks(captionTick);
                    ui.post(captionTick);
                }
            }
        }
    }

    @Override public void onTtsChunk(String turnId, byte[] pcm24k, int sampleRate, boolean isFinal) {
        if (activeTurnId != null && turnId != null && !turnId.isEmpty() && !activeTurnId.equals(turnId)) {
            return; // drop stale audio chunks from an interrupted turn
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
            double mag = Math.sqrt(gx * gx + gy * gy + gz * gz);
            if (mag > 22.5) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastShakeMs > 2400L) {
                    lastShakeMs = now;
                    activePresence.triggerDizzy();
                    buzz(VibrationEffect.EFFECT_TICK);
                    if (sound != null) sound.playWheelTick();
                }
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
