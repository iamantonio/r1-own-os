package com.av.r1.home;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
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
import android.view.ViewTreeObserver;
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
    private static HomeActivity activeInstance = null;
    private boolean superseded = false;

    private final InterpScreen interpScreen = new InterpScreen(this);
    private final AgentsScreen agentsScreen = new AgentsScreen(this);

    // Palette — Jarvis Obsidian + Glass Surface + Arc Cyan
    static final int BG = 0xFF07090D;
    static final int SURFACE = 0xFF11151C;
    static final int SURFACE_HI = 0xFF161C26;
    static final int BORDER = 0xFF1E2633;
    static final int FG = 0xFFF2F5F9;
    static final int FG_SOFT = 0xFF9AA6B8;
    static final int DIM = 0xFF6B778C;
    int ACCENT = 0xFF38BDF8;
    private int ACCENT_SOFT = 0xFFCFEFFC;
    int ACCENT_DEEP = 0xFF0B2233;
    static final int OK_GREEN = 0xFF34D399;
    static final int REC_CORAL = 0xFFFB7185;

    private static final String[] MODES = { "home", "life", "stream", "agents", "tools" };
    private static final String[] MODE_NUMS = { "01", "02", "03", "04", "05" };
    private static final String[] MODE_NAMES = { "JARVIS", "LIFE", "STREAM", "AGENTS", "TOOLS" };
    static final String[] INTERP_LANGS = {
            "Spanish", "French", "Japanese", "German", "Italian", "Chinese", "Portuguese", "Korean"
    };
    private static final String[] PERSONAS = { "jarvis", "crisp", "tutor", "brainstorm", "witty" };

    // Living HUD state & surface/overlay coordination
    HudStateModel hudState = HudStateModel.empty();
    int lifeTabIndex = 0; // 0=TODAY, 1=TASKS, 2=HABITS, 3=VAULT
    private boolean visionOverlayOpen = false;
    private boolean interpOverlayOpen = false;
    private boolean lockedMemoTurn = false;
    private LinearLayout interpOverlay;
    private FrameLayout interpOverlayBody;
    private TextView interpOverlayTitle;
    boolean transcribeOverlayOpen = false;
    TranscribeOverlay transcribeOverlay;
    HapticFlashHelper hapticFlash;

    ConfigStore config;
    private CardStore cardStore;
    TimerManager timerManager;
    OfflineQueue offlineQueue;
    HwDaemonClient hw;
    GatewayClient gateway;
    AudioEngine audio;
    SoundEngine sound;
    private CameraCapture camera;
    MuseBleServer museBle;
    MuseGadgetBleService directBle;
    private MuseVideoReceiver videoMirror;
    private LinearLayout mirrorOverlay;
    private MuseVideoView mirrorVideoView;
    private TextView mirrorStatusTv;
    private TextView mirrorSubtitleTv;
    static final int DESK_EYE_ANGLE = 28;
    static final int DESK_DOWN_ANGLE = 152;

    private Vibrator vibrator;
    private AudioManager audioManager;
    private PowerManager powerManager;
    private PowerManager.WakeLock pttWakeLock;
    private PowerManager.WakeLock screenOffWakeLock;
    private boolean listenServiceOn = false;
    private long lastWakePttMs = 0L;
    private long lastPickupPrewarmMs = 0L;
    private long lastStillAccelMs = 0L;
    private boolean isResumed = false;
    private float lastGz = 0f;
    boolean seeGimbalLocked = false;
    private long lastGimbalWheelMs = 0L;
    private boolean showAndTellAttached = false;
    private int thinkingHeartbeatCount = 0;
    private boolean thinkingHeartbeatActive = false;
    private String lastProactiveSource = "";
    private String lastProactiveTitle = "";
    private String lastProactiveBody = "";
    private String lastProactiveJobId = "";
    private long lastProactiveAtMs = 0L;
    private final List<String> missedWhileFaceDown = new ArrayList<>();
    private volatile boolean faceDownDnd = false; // also read on the WebSocket thread
    private long faceDownDndSinceMs = 0L;
    private long faceUpSinceMs = 0L;
    private String bufferedTurnGuardId = null;
    boolean musePaired = false;
    private boolean museConnected = false;
    private String museName = "Muse";
    String museVoiceMode = "elevenlabs";
    String museInputMode = "stt_text";
    String museSessionId = "";
    private String museAvatarEtag = "";
    String musePairStatus = "";
    private String pendingOptPromptId = "";
    private String pendingOptWidgetId = "";
    private String pendingOptMessageId = "";
    private String pendingOptQuestion = "";
    List<String> pendingOptChoices = new ArrayList<>();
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
    private int callCameraAngle = DESK_EYE_ANGLE;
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
    boolean handsFreeRecording = false;
    /**
     * A wake-word ASK turn ends by itself on trailing silence, and keeps an awake
     * follow-up window open for 3 minutes of idle so the owner can answer Edison
     * without pressing a button or saying "Hey Edison" again.
     */
    private boolean wakeTurn = false;
    private boolean wakeHeardVoice = false;
    private long wakeTurnStartMs = 0L;
    private long wakeLastVoiceMs = 0L;
    private boolean wakeSessionActive = false;
    private long wakeSessionUntilMs = 0L;
    private byte[] pendingWakePreRoll = null;
    /** This wake turn was opened by follow-up speech (no "Hey Edison"). */
    private boolean wakeTurnFollowUp = false;
    /** Running estimate of the room's mic level during a wake turn (AudioEngine scale). */
    private float wakeTurnFloor = -1f;
    /** Follow-up turns in a row that heard no live speech; two close the awake window. */
    private int wakeFollowUpMisfires = 0;
    private static final int WAKE_FOLLOW_UP_MAX_MISFIRES = 2;
    /** A follow-up turn with no live speech by now is noise: drop it rather than send it. */
    private static final long WAKE_FOLLOW_UP_NO_SPEECH_MS = 2_500L;
    private static final float WAKE_FLOOR_RATIO = 3f;
    private static final long WAKE_SESSION_IDLE_MS = 180_000L;
    private static final long WAKE_TURN_MAX_MS = 15_000L;
    private static final long WAKE_SILENCE_END_MS = 1_400L;
    private static final long WAKE_NO_SPEECH_MS = 5_000L;
    private static final float WAKE_VOICE_LEVEL = 0.012f;
    private long cueTouchDownMs = 0L;
    private boolean volumeGestureClaimed = false;
    private long lastVolumeStepMs = 0L;
    private boolean serverTurnDone = false;

    private int activeModeIdx = 0;
    private int cameraAngle = 180; // 180 rear, 0 front in SEE
    int currentMotorAngle = 90;
    boolean hwConnected = false;
    boolean gwConnected = false;
    boolean bridgeOnline = false;
    private String providerName = "CONNECTING";
    String activeEngine = "auto";
    String activePersona = "crisp";
    String currentEmotion = "neutral";
    private long lastShakeMs = 0L;
    final List<String> availableEngines = new ArrayList<>();
    String activeToolLabel = "";
    int batteryPct = -1;
    private boolean usbPlugged = false;
    private String seeSubMode = "ask"; // ask | doc | qr
    String interpLang = "Spanish";
    CardStore.Card latestInterpCard = null;
    private TimerManager.TimerItem ringingTimer = null;
    private int timerChimeCount = 0;
    ScrollView activeScrollView = null;
    TextView heroTimerPillTv = null;
    private TextView seeTorchPill = null;
    private TextView seeGimbalPill = null;
    private TextView seeSubModePill = null;
    private LinearLayout timerAlarmBanner = null;
    private TextView timerAlarmTitle = null;
    volatile String turnState = "idle"; // idle | listening | thinking | speaking (read on the WebSocket thread too)
    String liveTranscript = "";
    private volatile String activeTurnId = null;
    /**
     * Speech the gateway started by itself (a spoken brief, r1.speak) that this device took
     * while idle. Set on the WebSocket thread so the sentence and audio right behind the
     * "speaking" state are not dropped; the UI thread then makes it the active turn.
     */
    private volatile String gatewaySpeechTurnId = null;
    private int audioSeq = 0;
    private boolean turnSentLive = false;
    private boolean activeTurnWhisper = false;
    private long recStartElapsedMs = 0L;
    int otaPendingVersion = 0;
    String otaStatusMsg = "";

    final List<CardStore.Card> askCards = new ArrayList<>();
    final List<CardStore.Card> memoCards = new ArrayList<>();
    int askCardIdx = -1; // -1 = ambient clock face
    int memoCardIdx = -1;
    private CardStore.Card latestSeeCard = null;
    JSONArray agentJobs = new JSONArray();
    final List<JSONObject> vaultNotes = new ArrayList<>();
    String vaultFolderFilter = "all"; // all | memos | lists | vision | daily
    int vaultNoteIdx = 0;
    boolean vaultLoading = false;
    final List<ResolveInfo> installedApps = new ArrayList<>();

    // Views
    private FrameLayout rootFrame;
    private View topStrip;
    private AskMenuSheet askMenu;
    private float askSwipeDownX, askSwipeDownY;
    private boolean askSwipeTracking = false;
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
    InfoPageOverlay infoPage;
    private ScrollView museConfirmScroll;
    private VoicePickerOverlay voicePicker;
    private ThemePickerOverlay themePicker;
    private MuseOptionOverlay museOptionOverlay;
    private ImageViewerOverlay imageViewerOverlay;
    WheelPinballOverlay pinballOverlay;
    private LinearLayout museConfirmOverlay;
    private TextView museConfirmHead;
    private TextView museConfirmBody;
    private TextView museConfirmApproveBtn;
    private TextView museConfirmDenyBtn;
    private String activeConfirmId = "";
    private boolean activeConfirmRequirePin = false;
    private String activeConfirmSummary = "";
    LinearLayout configSheet;
    EditText configUrlIn;
    EditText configTokIn;
    private LinearLayout agentDetailSheet;
    private ScrollView agentDetailScroll;
    private TextView agentDetailHead;
    private TextView agentDetailTitle;
    private TextView agentDetailLabel;
    private TextView agentDetailBody;
    private LinearLayout agentDetailBtns;

    // Active dynamic views inside current hero
    TextView heroClockTv;
    TextView heroDateTv;
    EdisonAvatarView activePresence;
    MusePlush3DView activePlushAvatar;
    MuseAvatarView activeMuseAvatar;
    JarvisCoreView activeJarvisCore;
    InstrumentVisualizerView activeVis;
    TapeReelView activeReel;
    LiveWaveformView activeMemoWave;
    TextView memoTimerTv;
    String proactiveTag = "";
    String proactiveMessage = "";
    int proactiveProp = MusePlush3DView.PROP_NONE;
    private int proactiveDemoIdx = 0;
    TextView liveSubTv;
    LinearLayout liveCaptionCard;
    TextView liveCaptionBadgeTv;

    /** Closed captions: what Jarvis is saying, on whichever surface is in front. */
    CaptionController captions;
    /** The card that goes with what is being spoken now: the reply's card, or the one being replayed. */
    CardStore.Card speechCard = null;
    /** STREAM: the owner paged to another card mid-speech; the page shows history and the caption bar takes over. */
    boolean streamBrowsing = false;
    private volatile boolean speechVoiceActive = false;

    final Handler ui = new Handler(Looper.getMainLooper());
    private long lastWheelMs = 0L;

    private final Runnable clockTick = new Runnable() {
        @Override public void run() {
            updateClockTexts();
            ui.postDelayed(this, 10_000L);
        }
    };

    final Runnable recTimerTick = new Runnable() {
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

    private final Runnable thinkingHeartbeatRunnable = new Runnable() {
        @Override public void run() {
            if (!thinkingHeartbeatActive || !"thinking".equals(turnState)
                    || faceDownDnd || thinkingHeartbeatCount >= 12) {
                stopThinkingHeartbeat();
                return;
            }
            thinkingHeartbeatCount++;
            buzz(VibrationEffect.EFFECT_TICK);
            ui.postDelayed(this, 1150L);
        }
    };

    private final Runnable autoThinkingHeartbeatRunnable = () -> {
        if ("thinking".equals(turnState) && !faceDownDnd && !thinkingHeartbeatActive) {
            startThinkingHeartbeat();
        }
    };

    private final Runnable bufferedTurnGuardRunnable = () -> {
        String tid = bufferedTurnGuardId;
        bufferedTurnGuardId = null;
        if (tid == null || !tid.equals(activeTurnId) || !"thinking".equals(turnState)) return;
        if (gateway != null && gateway.isConnected()) return;
        if (gateway != null) gateway.discardBufferedTurn(tid);
        stopThinkingHeartbeat();
        setTurnState("idle");
        syncWakeWordState();
        askCards.add(new CardStore.Card("ask", "Offline",
                "Gateway unreachable. Roll to MEMO or SEE to queue captures offline, or check Tailscale in SYS.", ""));
        while (askCards.size() > CardStore.MAX_CARDS_PER_MODE) askCards.remove(0);
        askCardIdx = askCards.size() - 1;
        persistCards();
        renderCueBar();
        renderHero();
    };

    /** A request the owner cancelled, or that timed out or was lost: its late events are ignored. */
    private String abandonedTurnId = null;
    /** Waiting this long with no word from the gateway about the turn means it is gone. */
    private static final long TURN_WATCHDOG_MS = 150_000L;

    private final Runnable turnWatchdogRunnable = () -> {
        if (!"thinking".equals(turnState) || activeTurnId == null || activeTurnId.startsWith("abandoned_")) return;
        abandonTurn("Timed out", "No answer from Edison. Hold the side button to ask again.", true);
    };

    /** (Re)starts the watchdog: called whenever the gateway says anything about the waiting turn. */
    private void armTurnWatchdog() {
        ui.removeCallbacks(turnWatchdogRunnable);
        ui.postDelayed(turnWatchdogRunnable, TURN_WATCHDOG_MS);
    }

    /** Side press or cue-bar tap while waiting on Edison: stop waiting and drop the request. */
    private boolean cancelWaitingTurn() {
        if (!"thinking".equals(turnState) || activeTurnId == null || audio.isRecording()) return false;
        buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
        abandonTurn("Cancelled", "Stopped waiting for Edison. Hold the side button to ask again.", true);
        return true;
    }

    /**
     * Stops waiting on the current request: optionally tells the gateway to drop it, returns
     * the face to idle and leaves a card saying why. Late events for that turn are ignored.
     */
    private void abandonTurn(String title, String body, boolean tellGateway) {
        String tid = activeTurnId;
        ui.removeCallbacks(turnWatchdogRunnable);
        ui.removeCallbacks(bufferedTurnGuardRunnable);
        bufferedTurnGuardId = null;
        if (tid != null && !tid.startsWith("abandoned_")) {
            if (gateway != null) {
                gateway.discardBufferedTurn(tid);
                if (tellGateway) gateway.sendBargeIn(tid);
            }
            abandonedTurnId = tid;
            activeTurnId = "abandoned_" + tid; // stale audio, deltas and tool status no longer match
        }
        if (audio.isPlaying()) audio.stopPlayback();
        activeToolLabel = "";
        liveTranscript = "";
        if (tellGateway) clearWakeSession();
        captions.clear();
        finishSpeakingUi();
        if (title != null && isSeeMode()) {
            seeAnswerTitle.setText(title.toUpperCase());
            seeAnswerBody.setText(body);
            seeAnswerSheet.setVisibility(View.VISIBLE);
        } else if (title != null) {
            askCards.add(new CardStore.Card("ask", title, body, ""));
            while (askCards.size() > CardStore.MAX_CARDS_PER_MODE) askCards.remove(0);
            askCardIdx = askCards.size() - 1;
            persistCards();
        }
        renderHero();
    }

    @Override public String activeTurnForResume() {
        String tid = activeTurnId;
        if (tid == null || !tid.startsWith("turn_") || !"thinking".equals(turnState)) return null;
        // Still buffered: it goes out on this new connection, so the gateway will know it.
        if (gateway != null && gateway.hasBufferedTurn(tid)) return null;
        return tid;
    }

    private final BroadcastReceiver screenRx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (superseded || (activeInstance != null && activeInstance != HomeActivity.this)) return;
            String act = i != null ? i.getAction() : null;
            if (Intent.ACTION_SCREEN_OFF.equals(act)) {
                // Sleep is the display going off and nothing else: the gateway link stays up
                // and the processor stays awake (see holdAwakeWhileScreenOff).
                holdAwakeWhileScreenOff(true);
                ui.removeCallbacks(sleepGatewayRunnable);
                long now = SystemClock.elapsedRealtime();
                lastScreenOffMs = now;
                // Sleep pauses us before this broadcast arrives, so a pause for sleep still counts.
                boolean wasInFront = isResumed || now - pausedForSleepAtMs < 2000L;
                offFromAndroidSettings = androidSettingsOpen && !wasInFront;
                // No navigation bar: a side press (sleep) in another app is the way home. Done on
                // wake, because starting this activity turns the screen on (turnScreenOn).
                returnHomeOnWake = !wasInFront;
            } else if (Intent.ACTION_SCREEN_ON.equals(act)) {
                holdAwakeWhileScreenOff(false);
                ui.removeCallbacks(sleepGatewayRunnable);
                if (gateway != null) gateway.resumeFromSleep();
                // Side button double press = screen off and straight back on: toggles between
                // Edison and Android Settings.
                boolean doublePress = SystemClock.elapsedRealtime() - lastScreenOffMs < DOUBLE_PRESS_WINDOW_MS;
                lastScreenOffMs = 0L;
                if (doublePress && !offFromAndroidSettings) openAndroidSettings();
                else if (returnHomeOnWake || doublePress) returnHomeFromOtherApp();
                returnHomeOnWake = false;
                // A single sleep-and-wake lands on page 1 (ASK), plugged in or on battery.
                if (!doublePress) goToFirstPageIfFree();
            }
        }
    };

    private static final long DOUBLE_PRESS_WINDOW_MS = 600L;
    private long pausedForSleepAtMs = 0L;
    private boolean returnHomeOnWake = false;
    private long lastScreenOffMs = 0L;
    private boolean androidSettingsOpen = false;
    private boolean offFromAndroidSettings = false;

    private void openAndroidSettings() {
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            androidSettingsOpen = true;
        } catch (Exception e) {
            Log.w("R1Home", "open Android settings failed", e);
        }
    }

    private void returnHomeFromOtherApp() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .setPackage(getPackageName())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(home);
        } catch (Exception e) {
            Log.w("R1Home", "return home after sleep failed", e);
        }
    }

    private final Runnable timerAlarmChimeRunnable = new Runnable() {
        @Override public void run() {
            if (ringingTimer == null || timerChimeCount >= 60) return;
            timerChimeCount++;
            if (hapticFlash != null) hapticFlash.buzzTimerPulse(ACCENT);
            else buzz(VibrationEffect.EFFECT_HEAVY_CLICK);
            if (sound != null && !config.isSilentMode()) sound.playTimerAlarm();
            ui.postDelayed(this, 2200L);
        }
    };

    private final BroadcastReceiver batteryRx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (superseded || (activeInstance != null && activeInstance != HomeActivity.this)) return;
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
                if (activeJarvisCore != null) activeJarvisCore.triggerPulse();
                showToastHud("⚡ CHARGING · " + (batteryPct >= 0 ? (batteryPct + "%") : "POWER ON"));
            }
            if (batteryInitialized && prevPlugged && !plugged) {
                maybeTriggerMorningBrief();
            }
            batteryInitialized = true;
            if (changed) {
                applyDockAndBrightness();
                syncWakeWordState();
                restartIdleHome(); // the idle-to-page-1 delay differs on battery and plugged in
            }
            if (directBle != null && batteryPct >= 0) directBle.setBatteryPercent(batteryPct);
            syncEdisonMicroLife();
            renderTopTelemetry();
            if (changed) sendDeviceTelemetryNow();
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent launchIntent = getIntent();
        boolean hasHomeCategory = launchIntent != null && launchIntent.hasCategory(Intent.CATEGORY_HOME);
        if (!hasHomeCategory && isDefaultHomeApp()) {
            // Non-CATEGORY_HOME starts (e.g. `adb shell am start -n com.av.r1.home/.HomeActivity`)
            // land in Android's ACTIVITY_TYPE_STANDARD root task instead of ACTIVITY_TYPE_HOME,
            // even with launchMode="singleTask". That would create a second HomeActivity whose
            // GatewayClient fights the HOME task for the single gateway device socket.
            superseded = true;
            Intent home = new Intent(this, HomeActivity.class)
                    .setAction(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (launchIntent != null && launchIntent.getExtras() != null) {
                home.putExtras(launchIntent.getExtras());
            }
            try {
                startActivity(home);
            } catch (Exception e) {
                Log.w("R1Home", "redirect to CATEGORY_HOME task failed", e);
            }
            finishAndRemoveTask();
            return;
        }
        HomeActivity prev = activeInstance;
        activeInstance = this;
        if (prev != null && prev != this) {
            Log.w("R1Home", "Superseding duplicate HomeActivity instance");
            prev.shutdownSuperseded();
        }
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
        captions = new CaptionController(this, audio);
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
            JarvisCoreView jv = activeJarvisCore;
            if (jv != null) jv.pushSpeechViseme(rms, mouthOpen, mouthWide, emphasis);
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
        hapticFlash = new HapticFlashHelper(this, vibrator, config);
        applyHearingSettings();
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

    private boolean isDefaultHomeApp() {
        try {
            Intent probe = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = getPackageManager().resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY);
            return ri != null && ri.activityInfo != null
                    && getPackageName().equals(ri.activityInfo.packageName);
        } catch (Exception e) {
            return false;
        }
    }

    private void shutdownSuperseded() {
        if (superseded) return;
        superseded = true;
        ui.removeCallbacksAndMessages(null);
        releasePttWakeLock();
        holdAwakeWhileScreenOff(false);
        try { unregisterReceiver(batteryRx); } catch (Exception ignored) { }
        try { unregisterReceiver(screenRx); } catch (Exception ignored) { }
        if (gateway != null) gateway.stop();
        if (hw != null) hw.stop();
        finishAndRemoveTask();
    }

    @Override protected void onResume() {
        super.onResume();
        if (superseded) return;
        isResumed = true;
        androidSettingsOpen = false;
        applyImmersiveFullscreen();
        ui.removeCallbacks(sleepGatewayRunnable);
        if (gateway != null) gateway.resumeFromSleep();
        ui.post(clockTick);
        noteUserActivity();
        if (sensorManager != null && accelSensor != null) {
            sensorManager.unregisterListener(this);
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
        if (activeJarvisCore != null) {
            activeJarvisCore.onHostResume();
            activeJarvisCore.triggerPulse();
        }
        syncWakeWordState();
        if (hw != null) {
            hw.setSleepPtt(false);
            hw.setPttMode(true);
            setMotorAngle(isSeeMode() ? cameraAngle : 90);
        }
        if (isSeeMode() && seePreview != null) {
            camera.start(seePreview);
        }
        maybeTriggerMorningBrief();
    }

    @Override protected void onPause() {
        super.onPause();
        if (superseded) return;
        isResumed = false;
        stopThinkingHeartbeat();
        ui.removeCallbacks(clockTick);
        ui.removeCallbacks(idleDimRunnable);
        ui.removeCallbacks(idleHomeRunnable);
        ui.removeCallbacks(seeActivateRunnable);
        ui.removeCallbacks(seeIdleRunnable);
        seePreviewIdlePaused = false;
        idleDimmed = false;
        ui.removeCallbacks(recTimerTick);
        if (activePresence != null) activePresence.onHostPause();
        if (activePlushAvatar != null) activePlushAvatar.onHostPause();
        if (activeJarvisCore != null) activeJarvisCore.onHostPause();
        boolean screenOff = (powerManager != null && !powerManager.isInteractive());
        if (screenOff) clearWakeSession();
        // Behind another app the wake word gives up the mic; with only the screen off it keeps listening.
        if (wakeWord != null && !screenOff) wakeWord.stop();
        closePhoneMirror();
        if (sensorManager != null) {
            sensorManager.unregisterListener(this);
            if (usbPlugged && accelSensor != null) {
                sensorManager.registerListener(this, accelSensor, SensorManager.SENSOR_DELAY_NORMAL);
            }
        }
        if (audio.isRecording()) finishPttTurn(true);
        if (audio.isPlaying() || "speaking".equals(turnState)) {
            audio.stopPlayback();
            setTurnState("idle");
            syncWakeWordState(); // the wake word may listen again
            speechVoiceActive = false;
        } else {
            audio.stopPlayback();
        }
        captions.clear();
        camera.stop();
        if (screenOff) {
            pausedForSleepAtMs = SystemClock.elapsedRealtime();
            holdAwakeWhileScreenOff(true);
        }
        if (hw != null) {
            hw.setPttMode(false);
            if (screenOff) hw.setSleepPtt(true);
            setMotorAngle(90);
        }
        ui.removeCallbacks(sleepGatewayRunnable);
        // Another app in front: drop the gateway link after a grace period. Screen off: keep it.
        if (gateway != null && !screenOff) {
            ui.postDelayed(sleepGatewayRunnable, GATEWAY_BG_GRACE_MS);
        }
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (activeInstance == this) activeInstance = null;
        stopThinkingHeartbeat();
        ui.removeCallbacks(bufferedTurnGuardRunnable);
        ui.removeCallbacks(sleepGatewayRunnable);
        ui.removeCallbacks(timerAlarmChimeRunnable);
        ui.removeCallbacks(captionIdleClearRunnable);
        if (captions != null) captions.clear();
        if (sensorManager != null) sensorManager.unregisterListener(this);
        releasePttWakeLock();
        holdAwakeWhileScreenOff(false);
        if (listenServiceOn) ListenService.stop(this);
        if (timerManager != null) timerManager.stop();
        try { unregisterReceiver(batteryRx); } catch (IllegalArgumentException ignored) { }
        try { unregisterReceiver(screenRx); } catch (IllegalArgumentException ignored) { }
        if (camera != null) camera.stop();
        closePhoneMirror();
        if (wakeWord != null) wakeWord.release(); // stops it and frees the model
        if (inMuseCall) endMuseCallLocal(true);
        if (museBle != null) museBle.stop();
        if (directBle != null) directBle.stop();
        if (audio != null) audio.release();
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

    int dp(float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    GradientDrawable rounded(int fill, int stroke, float radiusDp) {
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

        // Zone 1: Persistent 28dp Top Telemetry Bar (hidden only in full-screen Vision overlay)
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(12), 0, dp(16), 0);
        topBar.setBackgroundColor(BG);

        LinearLayout modeChip = new LinearLayout(this);
        modeChip.setOrientation(LinearLayout.HORIZONTAL);
        modeChip.setGravity(Gravity.CENTER_VERTICAL);
        modeChip.setOnClickListener(v -> switchMode((activeModeIdx + 1) % MODES.length, true, true));

        topModeNum = new TextView(this);
        topModeNum.setTextColor(ACCENT);
        topModeNum.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        topModeNum.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        topModeNum.setLetterSpacing(0.08f);

        topModeName = new TextView(this);
        topModeName.setTextColor(FG);
        topModeName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        topModeName.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        topModeName.setLetterSpacing(0.12f);
        topModeName.setPadding(dp(5), 0, 0, 0);

        modeChip.addView(topModeNum);
        modeChip.addView(topModeName);

        topTelemetry = new TextView(this);
        topTelemetry.setTextColor(FG_SOFT);
        topTelemetry.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        topTelemetry.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        topTelemetry.setLetterSpacing(0.06f);
        topTelemetry.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

        topBar.addView(modeChip);
        topBar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        topBar.addView(topTelemetry);

        mainCol.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(28)));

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
            int act = ev.getAction();
            if (act == MotionEvent.ACTION_DOWN) {
                cueTouchDownMs = SystemClock.elapsedRealtime();
                if (handsFreeRecording && audio.isRecording()) {
                    // Tapping cue bar while locked finishes and sends immediately
                    handsFreeRecording = false;
                    finishPttTurn(false);
                    return true;
                }
                if (cancelWaitingTurn()) return true; // "… · TAP TO CANCEL" while waiting on Jarvis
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
        wheelDial.setCount(MODES.length);
        wheelDial.setAccentColor(ACCENT);
        FrameLayout.LayoutParams dialLp = new FrameLayout.LayoutParams(
                dp(12), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END);
        rootFrame.addView(wheelDial, dialLp);

        // Layer 2a: Modal Interpret overlay (launched on demand from HOME/TOOLS)
        buildInterpOverlay();
        rootFrame.addView(interpOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 2a+: Pocket Live Transcribe overlay for real-world conversations
        transcribeOverlay = new TranscribeOverlay(this);
        transcribeOverlay.setVisibility(View.GONE);
        rootFrame.addView(transcribeOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Layer 2b: ASK swipe-up menu (rises from the bottom edge of the idle face)
        askMenu = new AskMenuSheet(this);
        rootFrame.addView(askMenu, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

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

        // Topmost non-interactive visual flash & mic-live border overlay
        if (hapticFlash != null) {
            rootFrame.addView(hapticFlash.overlayView(), new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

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
            cameraAngle = (cameraAngle >= 90) ? preferredFrontAngle() : 180;
            setMotorAngle(cameraAngle);
            buzz(VibrationEffect.EFFECT_CLICK);
            seeFlipPill.setText(cameraAngle + "°");
        });

        seeTorchPill = makeGlassPill("TORCH");
        seeTorchPill.setOnClickListener(v -> {
            boolean on = camera != null && camera.toggleTorch();
            buzz(VibrationEffect.EFFECT_TICK);
            seeTorchPill.setTextColor(on ? BG : FG);
            seeTorchPill.setBackground(rounded(on ? ACCENT : 0xAA0D0D10, on ? 0 : 0x55F3EFE6, 16));
        });

        seeGimbalPill = makeGlassPill("GIMBAL");
        seeGimbalPill.setOnClickListener(v -> {
            seeGimbalLocked = !seeGimbalLocked;
            buzz(VibrationEffect.EFFECT_TICK);
            updateSeeGimbalPill();
            showToastHud(seeGimbalLocked ? "GIMBAL · WHEEL TILTS" : "GIMBAL OFF");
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

        TextView parkPill = makeGlassPill("✕");
        parkPill.setOnClickListener(v -> {
            buzz(VibrationEffect.EFFECT_TICK);
            closeVisionOverlay();
        });

        optRow.addView(seeFlipPill);
        optRow.addView(new View(this), new LinearLayout.LayoutParams(dp(4), 1));
        optRow.addView(seeTorchPill);
        optRow.addView(new View(this), new LinearLayout.LayoutParams(dp(4), 1));
        optRow.addView(seeGimbalPill);
        optRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        optRow.addView(seeSubModePill);
        optRow.addView(new View(this), new LinearLayout.LayoutParams(dp(4), 1));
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

    private static final int AGENT_DETAIL_TITLE_LINES = 3;

    private void buildAgentDetailSheet() {
        agentDetailSheet = new LinearLayout(this);
        agentDetailSheet.setOrientation(LinearLayout.VERTICAL);
        agentDetailSheet.setBackgroundColor(BG); // opaque: the page behind must not show through the text
        agentDetailSheet.setPadding(dp(16), dp(14), dp(16), dp(14));
        agentDetailSheet.setClickable(true);
        agentDetailSheet.setFocusable(true);
        agentDetailSheet.setVisibility(View.GONE);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        agentDetailHead = new TextView(this);
        agentDetailHead.setTextColor(ACCENT);
        agentDetailHead.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        agentDetailHead.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        agentDetailHead.setLetterSpacing(0.10f);
        agentDetailHead.setSingleLine(true);
        agentDetailHead.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(agentDetailHead, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView x = new TextView(this);
        x.setText("✕");
        x.setTextColor(FG);
        x.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        x.setGravity(Gravity.CENTER);
        x.setPadding(dp(14), dp(6), dp(4), dp(6));
        x.setOnClickListener(v -> agentDetailSheet.setVisibility(View.GONE));
        top.addView(x);
        agentDetailSheet.addView(top);

        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(true);
        agentDetailScroll = sv;
        LinearLayout detailCol = new LinearLayout(this);
        detailCol.setOrientation(LinearLayout.VERTICAL);
        detailCol.setPadding(0, dp(6), dp(4), dp(12));

        // What was asked: a few lines so the answer starts on the first screen; tap for the rest.
        agentDetailTitle = new TextView(this);
        agentDetailTitle.setTextColor(FG);
        agentDetailTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        agentDetailTitle.setTypeface(Typeface.DEFAULT_BOLD);
        agentDetailTitle.setLineSpacing(dp(2), 1f);
        agentDetailTitle.setEllipsize(TextUtils.TruncateAt.END);
        agentDetailTitle.setOnClickListener(v -> {
            boolean collapsed = agentDetailTitle.getMaxLines() <= AGENT_DETAIL_TITLE_LINES;
            agentDetailTitle.setMaxLines(collapsed ? Integer.MAX_VALUE : AGENT_DETAIL_TITLE_LINES);
        });
        detailCol.addView(agentDetailTitle);

        agentDetailLabel = new TextView(this);
        agentDetailLabel.setTextColor(FG_SOFT);
        agentDetailLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        agentDetailLabel.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        agentDetailLabel.setLetterSpacing(0.16f);
        agentDetailLabel.setPadding(0, dp(14), 0, dp(5));
        detailCol.addView(agentDetailLabel);

        agentDetailBody = new TextView(this);
        agentDetailBody.setTextColor(FG);
        agentDetailBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, AgentsScreen.DETAIL_BODY_SP);
        agentDetailBody.setLineSpacing(dp(4), 1f);
        detailCol.addView(agentDetailBody);
        sv.addView(detailCol);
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
            callCameraAngle = (callCameraAngle >= 90) ? preferredFrontAngle() : 180;
            setMotorAngle(callCameraAngle);
            buzz(VibrationEffect.EFFECT_TICK);
            showToastHud("EYE · " + callCameraAngle + "°");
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

    void startMuseCall(String mode) {
        if (!gwConnected) {
            showToastHud("GATEWAY OFFLINE");
            return;
        }
        if (wakeWord != null) wakeWord.stop();
        if (audio.isRecording()) finishPttTurn(true);
        audio.flushPlaybackImmediate();

        inMuseCall = true;
        updateScreenHold();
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
            callCameraAngle = preferredFrontAngle();
            setMotorAngle(callCameraAngle);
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
        updateScreenHold();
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
            setMotorAngle(90);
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

    void syncWakeWordState() {
        // The wake word keeps listening with the screen off, which needs ListenService to hold
        // the mic open. It can only be started while this activity is in front.
        boolean wantListenService = config != null && config.isWakeWordEnabled() && usbPlugged;
        try {
            if (wantListenService && !listenServiceOn && isResumed) {
                ListenService.start(this);
                listenServiceOn = true;
            } else if (!wantListenService && listenServiceOn) {
                ListenService.stop(this);
                listenServiceOn = false;
            }
        } catch (Exception e) {
            Log.w("R1Home", "wake word listen service", e);
        }
        boolean shouldRun = config != null
                && config.isWakeWordEnabled()
                && usbPlugged
                && gwConnected
                && !inMuseCall
                && !faceDownDnd
                && "idle".equals(turnState);
        if (shouldRun) {
            if (wakeWord == null) {
                wakeWord = new MuseWakeWord(this, new MuseWakeWord.Listener() {
                    @Override public void onWakeWordDetected(String engine) {
                        ui.post(() -> {
                            if (inMuseCall || !"idle".equals(turnState) || !gwConnected) return;
                            if (engine == null || !engine.startsWith("openwakeword")) return;
                            wakeScreen();
                            buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
                            if (sound != null) sound.playNotify();
                            showToastHud(MuseWakeWord.phrase(HomeActivity.this) + " DETECTED");
                            startWakeAskTurn(null);
                        });
                    }

                    @Override public void onFollowUpSpeech(byte[] preRollPcm16) {
                        ui.post(() -> {
                            boolean voiceSurface = "home".equals(currentMode()) || "stream".equals(currentMode());
                            if (!wakeSessionActive || inMuseCall || !"idle".equals(turnState)
                                    || !gwConnected || !voiceSurface) return;
                            wakeScreen();
                            startWakeAskTurn(preRollPcm16);
                        });
                    }

                    @Override public void onFollowUpExpired() {
                        ui.post(() -> {
                            wakeSessionActive = false;
                            wakeSessionUntilMs = 0L;
                            syncAwakeUiIndicators();
                            renderCueBar();
                        });
                    }
                });
            }
            boolean screenOff = (powerManager != null && !powerManager.isInteractive());
            boolean voiceSurface = "home".equals(currentMode()) || "stream".equals(currentMode());
            long rem = wakeSessionUntilMs - SystemClock.elapsedRealtime();
            if (wakeSessionActive && rem > 0L && voiceSurface && !screenOff) {
                wakeWord.setFollowUpWindow(rem);
            } else {
                if (wakeSessionActive && (rem <= 0L || !voiceSurface || screenOff)) {
                    wakeSessionActive = false;
                    wakeSessionUntilMs = 0L;
                }
                wakeWord.clearFollowUpWindow();
            }
            if (!wakeWord.isRunning()) wakeWord.start();
        } else {
            if (config == null || !config.isWakeWordEnabled() || !usbPlugged || inMuseCall || faceDownDnd) {
                clearWakeSession();
            }
            if (wakeWord != null && wakeWord.isRunning()) wakeWord.stop();
        }
        syncAwakeUiIndicators();
    }

    private void syncAwakeUiIndicators() {
        if (activeJarvisCore != null) activeJarvisCore.setAwake(wakeSessionActive);
        if (wheelDial != null) wheelDial.setAwake(wakeSessionActive);
        renderTopTelemetry();
    }

    private void clearWakeSession() {
        wakeSessionActive = false;
        wakeSessionUntilMs = 0L;
        wakeFollowUpMisfires = 0;
        if (wakeWord != null) wakeWord.clearFollowUpWindow();
        syncAwakeUiIndicators();
    }

    private void startWakeAskTurn(byte[] preRollPcm16) {
        if (!"home".equals(currentMode()) && !"stream".equals(currentMode())) {
            switchMode(0, false, false);
        }
        long now = SystemClock.elapsedRealtime();
        wakeSessionActive = true;
        wakeSessionUntilMs = now + WAKE_SESSION_IDLE_MS;
        syncAwakeUiIndicators();
        handsFreeRecording = true;
        wakeTurn = true;
        // A follow-up turn must hear live speech itself: the pre-roll that opened it may
        // have been noise, and sending that gets "nothing but muffle" back.
        wakeTurnFollowUp = preRollPcm16 != null && preRollPcm16.length > 0;
        if (!wakeTurnFollowUp) wakeFollowUpMisfires = 0;
        wakeHeardVoice = false;
        // Seed from the room level the wake listener measured: a follow-up turn starts
        // mid-sentence, so its first chunk is speech, not the room.
        float room = wakeWord != null ? wakeWord.roomFloorRms() : -1f;
        wakeTurnFloor = room >= 0f ? room / 14000f : -1f;
        wakeTurnStartMs = now;
        wakeLastVoiceMs = now;
        pendingWakePreRoll = preRollPcm16;
        startPttTurn();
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

    void openPhoneMirror() {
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
            if ("tools".equals(currentMode())) renderHero();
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
            if (activeJarvisCore != null) activeJarvisCore.setState(st);
        }
    };

    void showAgentJobDetail(final JSONObject job) {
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
        final String age = AgentJobModel.formatRelativeTime(job);
        final String source = AgentJobModel.shortSourceLabel(job);

        String badge = AgentsScreen.statusWord(status);
        if (!source.isEmpty()) badge += " · " + source;
        else if (!worker.isEmpty() && !"default".equals(worker)) badge += " · " + worker.toUpperCase();
        if (!age.isEmpty()) badge += " · " + age;
        final String finalBadge = badge;
        agentDetailHead.setText(finalBadge);
        agentDetailHead.setTextColor("failed".equals(status) ? REC_CORAL
                : ("done".equals(status) ? OK_GREEN : ACCENT));

        agentDetailTitle.setText(prompt.trim().isEmpty() ? "Untitled task" : prompt.trim());
        agentDetailTitle.setMaxLines(AGENT_DETAIL_TITLE_LINES);

        // The part worth reading, by state: the decision, the live log, or the result.
        final JSONObject apr = job.optJSONObject("approval");
        final JSONObject question = job.optJSONObject("question");
        String label;
        CharSequence body;
        boolean monoBody = false;
        if ("awaiting_approval".equals(status) && apr != null) {
            label = "WAITING FOR YOUR PIN";
            String detail = apr.optString("detail", "").trim();
            body = apr.optString("action", "").trim() + (detail.isEmpty() ? "" : "\n\n" + detail);
        } else if ("awaiting_answer".equals(status) && question != null) {
            label = "QUESTION";
            body = agentsScreen.renderMarkdown(question.optString("prompt", ""));
        } else if ("running".equals(status) || "queued".equals(status)) {
            label = "running".equals(status) ? "LIVE LOG" : "QUEUED";
            monoBody = !tail.trim().isEmpty();
            body = monoBody ? tail.trim()
                    : ("running".equals(status) ? "Working. No output yet." : "Waiting to start.");
        } else {
            label = "done".equals(status) ? "RESULT" : "OUTPUT";
            String output = !full.isEmpty() ? full : (!summary.isEmpty() ? summary : tail);
            body = output.trim().isEmpty() ? "No output." : agentsScreen.renderMarkdown(output);
        }
        if (!vaultNote.isEmpty()) {
            body = new SpannableStringBuilder(body).append("\n\nSaved to vault: ").append(vaultNote);
        }
        agentDetailLabel.setText(label);
        agentDetailBody.setText(body);
        agentDetailBody.setTypeface(monoBody ? Typeface.MONOSPACE : Typeface.DEFAULT);
        agentDetailBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, monoBody ? 12f : AgentsScreen.DETAIL_BODY_SP);
        // Spoken, not shown: prose only, so the voice does not read out markdown or code.
        final String spokenFull = AgentJobModel.plainPreview(full, 600);
        final String speakText = !spokenFull.isEmpty() ? spokenFull : AgentJobModel.plainPreview(summary, 600);
        if (agentDetailScroll != null) agentDetailScroll.scrollTo(0, 0);

        agentDetailBtns.removeAllViews();
        boolean needsApproval = "awaiting_approval".equals(status) && job.optJSONObject("approval") != null;
        if (needsApproval) {
            TextView approveBtn = agentDetailBtn("APPROVE", ACCENT, BG);
            approveBtn.setOnClickListener(v -> {
                agentDetailSheet.setVisibility(View.GONE);
                openAgentApproval(job);
            });
            agentDetailBtns.addView(approveBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f));
            agentDetailBtns.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
        }

        TextView readBtn = agentDetailBtn(needsApproval ? "▶ READ" : "▶ READ ALOUD", needsApproval ? SURFACE_HI : ACCENT, needsApproval ? FG : BG);
        readBtn.setOnClickListener(v -> {
            agentDetailSheet.setVisibility(View.GONE);
            replayCardAudio(new CardStore.Card("agents", finalBadge, speakText, vaultNote));
        });
        agentDetailBtns.addView(readBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, needsApproval ? 1f : 1.5f));

        boolean active = "queued".equals(status) || "running".equals(status)
                || "awaiting_approval".equals(status) || "awaiting_answer".equals(status);
        if (active) {
            agentDetailBtns.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
            TextView cancelBtn = agentDetailBtn("CANCEL", SURFACE_HI, REC_CORAL);
            cancelBtn.setOnClickListener(v -> {
                buzz(VibrationEffect.EFFECT_CLICK);
                gateway.sendAgentCancel(jobId);
                agentDetailSheet.setVisibility(View.GONE);
                showToastHud("JOB CANCELLED");
            });
            agentDetailBtns.addView(cancelBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        } else {
            agentDetailBtns.addView(new View(this), new LinearLayout.LayoutParams(dp(6), 1));
            TextView retryBtn = agentDetailBtn("RETRY", SURFACE_HI, FG);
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

    /** Detail-sheet button: the shared action button, sized for a thumb. */
    private TextView agentDetailBtn(String label, int fill, int textColor) {
        TextView b = makeActionBtn(label, fill, textColor);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        b.setSingleLine(true);
        b.setPadding(dp(8), dp(13), dp(8), dp(13));
        return b;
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

    TextView makeGlassPill(String text) {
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

    TextView makeActionBtn(String label, int fill, int textColor) {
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

    // ---- Mode switching, overlays & telemetry -------------------------------

    private void buildInterpOverlay() {
        interpOverlay = new LinearLayout(this);
        interpOverlay.setOrientation(LinearLayout.VERTICAL);
        interpOverlay.setBackgroundColor(BG);
        interpOverlay.setClickable(true);
        interpOverlay.setFocusable(true);
        interpOverlay.setVisibility(View.GONE);

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        hdr.setPadding(dp(12), dp(8), dp(12), dp(6));
        hdr.setBackgroundColor(SURFACE);

        interpOverlayTitle = new TextView(this);
        interpOverlayTitle.setTextColor(ACCENT);
        interpOverlayTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        interpOverlayTitle.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        interpOverlayTitle.setLetterSpacing(0.12f);
        interpOverlayTitle.setText("INTERPRET · EN ⇄ " + interpLang.toUpperCase());

        TextView closeBtn = new TextView(this);
        closeBtn.setText("✕ CLOSE");
        closeBtn.setTextColor(FG);
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        closeBtn.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        closeBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        closeBtn.setBackground(rounded(SURFACE_HI, BORDER, 10));
        closeBtn.setOnClickListener(v -> {
            buzz(VibrationEffect.EFFECT_TICK);
            closeInterpOverlay();
        });

        hdr.addView(interpOverlayTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hdr.addView(closeBtn);
        interpOverlay.addView(hdr, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        interpOverlayBody = new FrameLayout(this);
        interpOverlay.addView(interpOverlayBody, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    private void refreshInterpOverlayContent() {
        if (interpOverlayBody == null) return;
        if (interpOverlayTitle != null) {
            interpOverlayTitle.setText("INTERPRET · EN ⇄ " + interpLang.toUpperCase());
        }
        interpOverlayBody.removeAllViews();
        interpOverlayBody.addView(interpScreen.build(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // ---- Host helpers exposed to launcher-surfaces --------------------------

    int accent() { return ACCENT; }
    int accentLight() { return ACCENT_SOFT; }
    int accentDim() { return ACCENT_DEEP; }

    HudStateModel getHudState() {
        return hudState;
    }

    boolean isOnline() {
        return gwConnected;
    }

    boolean isAwakeSession() {
        return wakeSessionActive;
    }

    int pendingApprovalCount() {
        int local = 0;
        if (agentJobs != null) {
            for (int i = 0; i < agentJobs.length(); i++) {
                JSONObject j = agentJobs.optJSONObject(i);
                if (j != null && "awaiting_approval".equals(j.optString("status", ""))) local++;
            }
        }
        return Math.max(local, hudState != null ? hudState.pendingApprovals : 0);
    }

    void sendHudAction(String action, String targetId) {
        if (action == null || action.isEmpty()) return;
        buzz(VibrationEffect.EFFECT_TICK);
        if (sound != null) sound.playWheelTick();
        if (activeJarvisCore != null) activeJarvisCore.triggerPulse();
        if (gateway == null || !gateway.isConnected()) {
            showToastHud("OFFLINE");
            return;
        }
        gateway.sendHudAction(action, targetId);
    }

    void openVisionOverlay() {
        if (interpOverlayOpen) closeInterpOverlay();
        if (askMenu != null) askMenu.hide(false);
        visionOverlayOpen = true;
        buzz(VibrationEffect.EFFECT_CLICK);
        seeLayer.setVisibility(View.VISIBLE);
        seeFlipPill.setText(cameraAngle + "°");
        updateSeeGimbalPill();
        if (seeTorchPill != null) {
            seeTorchPill.setTextColor(FG);
            seeTorchPill.setBackground(rounded(0xAA0D0D10, 0x55F3EFE6, 16));
        }
        ui.removeCallbacks(seeActivateRunnable);
        ui.postDelayed(seeActivateRunnable, 120L);
        if (latestSeeCard != null) {
            seeAnswerTitle.setText(latestSeeCard.title.toUpperCase());
            seeAnswerBody.setText(latestSeeCard.body);
            seeAnswerSheet.setVisibility(View.VISIBLE);
        }
        applyAskChrome();
        renderCueBar();
        renderHero();
    }

    void closeVisionOverlay() {
        if (!visionOverlayOpen) return;
        visionOverlayOpen = false;
        ui.removeCallbacks(seeActivateRunnable);
        ui.removeCallbacks(seeIdleRunnable);
        seePreviewIdlePaused = false;
        seeGimbalLocked = false;
        updateSeeGimbalPill();
        camera.stop();
        seeLayer.setVisibility(View.GONE);
        setMotorAngle(90);
        applyAskChrome();
        renderCueBar();
        renderHero();
    }

    void openInterpOverlay() {
        if (visionOverlayOpen) closeVisionOverlay();
        if (askMenu != null) askMenu.hide(false);
        interpOverlayOpen = true;
        buzz(VibrationEffect.EFFECT_CLICK);
        refreshInterpOverlayContent();
        if (interpOverlay != null) interpOverlay.setVisibility(View.VISIBLE);
        renderCueBar();
    }

    void closeInterpOverlay() {
        if (!interpOverlayOpen) return;
        interpOverlayOpen = false;
        if (interpOverlay != null) interpOverlay.setVisibility(View.GONE);
        renderCueBar();
        renderHero();
    }

    void openTranscribeOverlay() {
        if (visionOverlayOpen) closeVisionOverlay();
        if (interpOverlayOpen) closeInterpOverlay();
        if (askMenu != null) askMenu.hide(false);
        transcribeOverlayOpen = true;
        if (transcribeOverlay != null) {
            transcribeOverlay.setVisibility(View.VISIBLE);
            transcribeOverlay.bringToFront();
            if (hapticFlash != null) hapticFlash.overlayView().bringToFront();
            transcribeOverlay.onOpen();
        }
        renderCueBar();
    }

    void closeTranscribeOverlay() {
        if (!transcribeOverlayOpen) return;
        transcribeOverlayOpen = false;
        if (transcribeOverlay != null) {
            transcribeOverlay.onClose();
            transcribeOverlay.setVisibility(View.GONE);
        }
        renderCueBar();
        renderHero();
    }

    /** Sends a text-only prompt (e.g., Live Transcribe Recap) straight to Ask without speaking. */
    void submitTextPromptToAsk(String prompt) {
        if (prompt == null || prompt.trim().isEmpty()) return;
        if (gateway == null || !gateway.isConnected()) {
            showToastHud("OFFLINE · CANNOT RECAP");
            return;
        }
        switchToSurface("home");
        String tid = "turn_" + System.currentTimeMillis();
        activeTurnId = tid;
        serverTurnDone = false;
        speechCard = null;
        captions.clear();
        audio.resetPlaybackClock();
        setTurnState("thinking");
        armTurnWatchdog();
        gateway.sendTurnStart(tid, "ask", AudioEngine.RECORD_RATE, false, null, null);
        gateway.sendTurnEnd(tid, prompt.trim());
        renderCueBar();
        renderHero();
    }

    void startLockedMemoRecording() {
        if (audio.isRecording() || !"idle".equals(turnState)) return;
        if (visionOverlayOpen) closeVisionOverlay();
        if (interpOverlayOpen) closeInterpOverlay();
        lockedMemoTurn = true;
        handsFreeRecording = true;
        startPttTurn();
        if (!audio.isRecording()) {
            lockedMemoTurn = false;
            handsFreeRecording = false;
            return;
        }
        buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
        renderCueBar();
    }

    void requestBriefingNow() {
        buzz(VibrationEffect.EFFECT_TICK);
        if (activeJarvisCore != null) activeJarvisCore.triggerPulse();
        if (gateway == null || !gateway.isConnected()) {
            showToastHud("OFFLINE · BRIEFING UNAVAILABLE");
            return;
        }
        gateway.sendRequestBrief("manual");
        gateway.sendRequestHud();
        showToastHud("BRIEFING REQUESTED");
    }

    void switchToSurface(String surface) {
        if (surface == null) return;
        if (visionOverlayOpen) closeVisionOverlay();
        if (interpOverlayOpen) closeInterpOverlay();
        for (int i = 0; i < MODES.length; i++) {
            if (MODES[i].equalsIgnoreCase(surface)) {
                switchMode(i, true, true);
                return;
            }
        }
    }

    void setLifeTab(int idx) {
        int clamped = Math.max(0, Math.min(idx, 3));
        if (lifeTabIndex != clamped) {
            lifeTabIndex = clamped;
            buzz(VibrationEffect.EFFECT_TICK);
            if (sound != null) sound.playWheelTick();
        }
        if (lifeTabIndex == 3 && gateway != null && gateway.isConnected()) {
            refreshVaultNotes();
        }
        if ("life".equals(currentMode())) {
            renderHero();
        }
    }

    private boolean isSeeMode() {
        return visionOverlayOpen;
    }

    String currentMode() {
        return MODES[activeModeIdx];
    }

    private static final long SEE_DWELL_MS = 600L; // > WHEEL_COOLDOWN_MS (340), so steady scrolling passes SEE without opening the camera
    private static final long SEE_IDLE_PAUSE_MS = 90_000L;
    private boolean seePreviewIdlePaused = false;

    private final Runnable seeActivateRunnable = new Runnable() {
        @Override public void run() {
            if (!isSeeMode() || isFinishing()) return;
            setMotorAngle(cameraAngle);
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
        if (askMenu != null) askMenu.hide(false);
        if (visionOverlayOpen) closeVisionOverlay();
        if (interpOverlayOpen) closeInterpOverlay();
        int clamped = Math.max(0, Math.min(idx, MODES.length - 1));
        boolean changed = clamped != activeModeIdx;
        activeModeIdx = clamped;
        boolean voiceSurface = "home".equals(currentMode()) || "stream".equals(currentMode());
        if (changed && !voiceSurface) clearWakeSession();
        if (changed) captions.dropLinger();

        if (haptic && changed) {
            buzz(VibrationEffect.EFFECT_TICK);
            if (sound != null) sound.playWheelTick();
        }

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

        if ("life".equals(currentMode()) && gateway != null && gateway.isConnected()) {
            if (lifeTabIndex == 3) refreshVaultNotes();
            gateway.sendRequestHud();
        }
        if ("agents".equals(currentMode())) {
            agentsScreen.onEnter(agentJobs);
            if (gateway != null && gateway.isConnected()) {
                gateway.requestAgentList();
            }
        }
        if ("tools".equals(currentMode())) {
            loadInstalledApps(); // Always fresh so newly installed apps (like Tailscale) appear immediately
        }

        renderTopTelemetry();
        renderCueBar();
        renderHero();
    }

    void renderTopTelemetry() {
        if (topModeNum != null) {
            if (wakeSessionActive && gwConnected) {
                topModeNum.setText("◉");
                topModeNum.setTextColor(OK_GREEN);
            } else if (gwConnected) {
                topModeNum.setText("●");
                topModeNum.setTextColor(ACCENT);
            } else {
                topModeNum.setText("○");
                topModeNum.setTextColor(REC_CORAL);
            }
        }
        if (topTelemetry == null) return;

        StringBuilder sb = new StringBuilder();
        int pins = pendingApprovalCount();
        long nowMs = System.currentTimeMillis();
        TimerManager.TimerItem soonest = timerManager != null ? timerManager.getSoonest() : null;
        if (pins > 0) {
            sb.append("! PIN").append(pins > 1 ? ("×" + pins) : "").append(" · ");
        } else if (hudState != null && hudState.isFocusActive(nowMs)) {
            long remSec = Math.max(0L, (hudState.focus.endsAtMs - nowMs) / 1000L);
            sb.append("◉ ").append(String.format(Locale.US, "%d:%02d", remSec / 60L, remSec % 60L)).append(" · ");
        } else if (soonest != null) {
            sb.append("⏱").append(soonest.formatRemaining()).append(" · ");
        } else if (offlineQueue != null && offlineQueue.count() > 0) {
            sb.append("Q").append(offlineQueue.count()).append(" · ");
        }

        sb.append(DateFormat.format("HH:mm", new Date()));
        String dockPart = (usbPlugged && config != null && config.isDockModeEnabled()) ? "⚡" : "";
        String bat = batteryPct >= 0 ? (dockPart + batteryPct + "%") : "--";
        sb.append(" · ").append(bat);

        topTelemetry.setText(sb.toString());
        if (pins > 0) topTelemetry.setTextColor(0xFFF59E0B);
        else if (!gwConnected) topTelemetry.setTextColor(REC_CORAL);
        else topTelemetry.setTextColor(FG_SOFT);
    }

    void renderCueBar() {
        String m = currentMode();
        applyAskChrome();
        boolean hideOnIdleHome = "home".equals(m) && !visionOverlayOpen && !interpOverlayOpen
                && "idle".equals(turnState) && !wakeSessionActive;
        if (hideOnIdleHome) {
            cueBar.setVisibility(View.GONE);
            return;
        }
        cueBar.setVisibility(View.VISIBLE);
        cueBar.setBackgroundColor(isSeeMode() ? 0xCC07090D : BG);

        if ("listening".equals(turnState)) {
            cueHairline.setBackgroundColor(REC_CORAL);
            cueText.setTextColor(REC_CORAL);
            cueText.setText(wakeTurn
                    ? "● LISTENING · SPEAK NOW"
                    : (handsFreeRecording
                            ? "● REC LOCKED · TAP HERE TO SEND"
                            : "● LISTENING · RELEASE TO SEND"));
        } else if ("thinking".equals(turnState)) {
            cueHairline.setBackgroundColor(ACCENT);
            cueText.setTextColor(ACCENT);
            cueText.setText((!activeToolLabel.isEmpty() ? activeToolLabel : "THINKING…") + " · TAP TO CANCEL");
        } else if ("speaking".equals(turnState)) {
            cueHairline.setBackgroundColor(FG);
            cueText.setTextColor(FG);
            cueText.setText("SPEAKING · SHORT PRESS TO STOP");
        } else {
            cueHairline.setBackgroundColor(BORDER);
            cueText.setTextColor(DIM);
            if (visionOverlayOpen) {
                if ("doc".equals(seeSubMode)) cueText.setText("HOLD SIDE · SCAN DOC / RECEIPT");
                else if ("qr".equals(seeSubMode)) cueText.setText("HOLD SIDE · SCAN QR / BARCODE");
                else cueText.setText("HOLD SIDE · SNAP & ASK");
            } else if (interpOverlayOpen) {
                cueText.setText("HOLD SIDE · SPEAK EN ⇄ " + interpLang.toUpperCase());
            } else if (wakeSessionActive) {
                cueHairline.setBackgroundColor(OK_GREEN);
                cueText.setTextColor(OK_GREEN);
                cueText.setText("● AWAKE · SPEAK TO REPLY");
            } else if ("agents".equals(m)) {
                if (hasPendingAgentApproval()) {
                    cueHairline.setBackgroundColor(0xFFF59E0B);
                    cueText.setTextColor(0xFFF59E0B);
                    cueText.setText("PRESS · PIN APPROVE  /  HOLD · TASK");
                } else {
                    cueText.setText("HOLD OR TAP · NEW AGENT TASK");
                }
            } else if ("life".equals(m) && lifeTabIndex == 3) {
                cueText.setText(gwConnected ? "HOLD OR TAP · VOICE MEMO" : "HOLD OR TAP · OFFLINE MEMO");
            } else {
                cueText.setText("HOLD SIDE TO TALK");
            }
        }
    }

    void updateClockTexts() {
        Date now = new Date();
        if (heroClockTv != null) heroClockTv.setText(DateFormat.format("HH:mm", now));
        if (heroDateTv != null) {
            heroDateTv.setText(DateFormat.format("EEE · dd MMM", now).toString().toUpperCase());
        }
        renderTopTelemetry();
    }

    // ---- Hero rendering per Surface -----------------------------------------

    void renderHero() {
        // Same-surface re-renders (a TOOLS toggle, CORE cycle, HUD push) keep the reader's scroll
        // position and skip the fade-from-black, so nothing jumps back to the top or flashes.
        String heroKey = visionOverlayOpen ? null : heroSurfaceKey();
        boolean sameSurface = heroKey != null && heroKey.equals(lastHeroSurfaceKey);
        int keepScrollY = 0;
        if (sameSurface && heroSlot.getChildCount() > 0 && !"agents".equals(heroKey)) { // AGENTS owns its scroll
            ScrollView prevSv = findFirstScrollView(heroSlot.getChildAt(0));
            if (prevSv != null) keepScrollY = prevSv.getScrollY();
        }
        lastHeroSurfaceKey = heroKey;

        heroSlot.removeAllViews();
        heroClockTv = null;
        heroDateTv = null;
        heroTimerPillTv = null;
        activeScrollView = null;
        activePresence = null;
        activePlushAvatar = null;
        activeMuseAvatar = null;
        activeJarvisCore = null;
        activeVis = null;
        activeReel = null;
        activeMemoWave = null;
        memoTimerTv = null;
        liveSubTv = null;
        liveCaptionCard = null;
        liveCaptionBadgeTv = null;
        captions.unbindInline();

        if (visionOverlayOpen) {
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
            captions.refresh();
            return;
        }

        int w = heroSlot.getWidth();
        if (w <= 0) w = getResources().getDisplayMetrics().widthPixels;

        String m = currentMode();
        View hero;
        if ("home".equals(m)) hero = HomeHudScreen.build(this, w);
        else if ("life".equals(m)) hero = LifeScreen.build(this, w);
        else if ("stream".equals(m)) hero = StreamScreen.build(this, w);
        else if ("agents".equals(m)) hero = agentsScreen.build();
        else hero = ToolsSysScreen.build(this, w);

        hero.setAlpha(sameSurface ? 1f : 0f);
        heroSlot.addView(hero, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (!sameSurface) hero.animate().alpha(1f).setDuration(140).start();
        if (keepScrollY > 0) restoreScrollY(findFirstScrollView(hero), keepScrollY);
        applyAskChrome();
        if (askMenu != null) askMenu.refresh();
        captions.refresh();
    }

    private String lastHeroSurfaceKey = null;

    /**
     * Identity of what the hero is showing. Scroll is preserved only while this is unchanged:
     * a new LIFE tab, vault note or STREAM card starts at the top as expected.
     */
    private String heroSurfaceKey() {
        String m = currentMode();
        if ("life".equals(m)) return m + ":" + lifeTabIndex + ":" + vaultNoteIdx;
        if ("stream".equals(m)) return m + ":" + askCardIdx + ":" + askCards.size() + ":" + turnState;
        return m;
    }

    private static ScrollView findFirstScrollView(View v) {
        if (v instanceof ScrollView) return (ScrollView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                ScrollView sv = findFirstScrollView(g.getChildAt(i));
                if (sv != null) return sv;
            }
        }
        return null;
    }

    /** Restores scroll before the first frame is drawn, so there is no visible jump. */
    private static void restoreScrollY(final ScrollView sv, final int y) {
        if (sv == null || y <= 0) return;
        sv.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                if (sv.getViewTreeObserver().isAlive()) sv.getViewTreeObserver().removeOnPreDrawListener(this);
                sv.scrollTo(0, y);
                return true;
            }
        });
    }

    /** The idle HOME face: no turn, no overlay. Enables swipe-up quick menu if desired. */
    boolean isAskIdleFace() {
        return "home".equals(currentMode())
                && !visionOverlayOpen
                && !interpOverlayOpen
                && "idle".equals(turnState)
                && !wakeSessionActive;
    }

    /** Persistent 28dp top telemetry bar & wheel rail stay visible on all 5 surfaces; hidden only in full-screen Vision overlay. */
    private void applyAskChrome() {
        boolean hideChrome = visionOverlayOpen;
        if (topStrip != null) topStrip.setVisibility(hideChrome ? View.GONE : View.VISIBLE);
        if (wheelDial != null) wheelDial.setVisibility(hideChrome ? View.INVISIBLE : View.VISIBLE);
        if (askMenu != null && askMenu.isShowing() && !isAskIdleFace()) askMenu.hide(false);
    }

    String batteryLabel() {
        if (batteryPct < 0) return "--";
        return (usbPlugged ? "⚡" : "") + batteryPct + "%";
    }

    /** LOCK TALK from the ASK menu: an open-ended turn that ends on tap of the cue bar or a side press. */
    void startLockedTalk() {
        if (audio.isRecording() || !"idle".equals(turnState)) return;
        handsFreeRecording = true;
        startPttTurn();
        if (!audio.isRecording()) {
            handsFreeRecording = false;
            return;
        }
        buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
        renderCueBar();
    }

    /** Swipe up from the lower part of the idle ASK face opens the menu. */
    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        if (askMenu != null && !askMenu.isShowing()) {
            int act = ev.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                askSwipeTracking = isAskIdleFace() && !anyBlockingOverlayVisible()
                        && ev.getY() > rootFrame.getHeight() * 0.55f;
                askSwipeDownX = ev.getX();
                askSwipeDownY = ev.getY();
            } else if (askSwipeTracking && act == MotionEvent.ACTION_MOVE) {
                float dy = askSwipeDownY - ev.getY();
                float dx = Math.abs(ev.getX() - askSwipeDownX);
                if (dy > dp(36) && dy > dx * 1.5f) {
                    askSwipeTracking = false;
                    MotionEvent cancel = MotionEvent.obtain(ev);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                    noteUserActivity();
                    askMenu.show();
                    return true;
                }
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                askSwipeTracking = false;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    private boolean anyBlockingOverlayVisible() {
        View[] layers = { pinPad, infoPage, voicePicker, themePicker, configSheet, agentDetailSheet,
                museOptionOverlay, imageViewerOverlay, pinballOverlay, museConfirmOverlay,
                callOverlay, mirrorOverlay, timerAlarmBanner, interpOverlay };
        for (View v : layers) {
            if (v != null && v.getVisibility() == View.VISIBLE) return true;
        }
        return false;
    }


    /**
     * The hero is rebuilt on most state changes. Reusing one avatar view keeps
     * its GL thread and EGL context alive instead of tearing them down and
     * rebuilding meshes each time (see MusePlush3DView surface retention).
     */
    private MusePlush3DView heroPlush;
    private EdisonAvatarView heroEdison;
    private JarvisCoreView heroJarvisCore;

    private JarvisCoreView obtainHeroJarvisCore() {
        JarvisCoreView jv = heroJarvisCore;
        if (jv == null) {
            jv = new JarvisCoreView(this);
            heroJarvisCore = jv;
        } else {
            detachFromParent(jv);
            jv.setOnClickListener(null);
        }
        return jv;
    }

    MusePlush3DView obtainHeroPlush() {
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

    View createActiveAvatarView(String state, Runnable onTap) {
        String src = config != null ? config.getAvatarSource() : "jarvis";
        boolean wantMuse = ("muse".equals(src) || "pixel".equals(src)) && musePaired;
        if (wantMuse) {
            activePresence = null;
            activePlushAvatar = null;
            activeJarvisCore = null;
            MuseAvatarView mv = new MuseAvatarView(this);
            mv.setPixelMode("pixel".equals(src));
            mv.setState(state);
            mv.loadFromGateway(config.getGatewayHttpUrl() + "/api/muse/avatar/still", config.getDeviceToken());
            if (onTap != null) mv.setOnClickListener(v -> onTap.run());
            activeMuseAvatar = mv;
            return mv;
        }
        if ("plush".equals(src)) {
            activePresence = null;
            activeMuseAvatar = null;
            activeJarvisCore = null;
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
        if ("edison".equals(src)) {
            activePlushAvatar = null;
            activeMuseAvatar = null;
            activeJarvisCore = null;
            EdisonAvatarView av = obtainHeroEdison();
            if (config != null) av.setOutfitIndex(config.getEdisonOutfit());
            activePresence = av;
            syncEdisonMicroLife();
            av.setState(state);
            if (onTap != null) av.setOnClickListener(v -> onTap.run());
            return av;
        }
        // Default: Living Jarvis Arc/Holo Core (60fps hardware-accelerated Canvas)
        activePresence = null;
        activePlushAvatar = null;
        activeMuseAvatar = null;
        JarvisCoreView jv = obtainHeroJarvisCore();
        jv.setAccentColor(ACCENT);
        jv.setOffline(!gwConnected);
        jv.setAwake(wakeSessionActive);
        jv.setState(state);
        jv.setOnClickListener(v -> {
            jv.triggerPulse();
            buzz(VibrationEffect.EFFECT_TICK);
            if (onTap != null) onTap.run();
        });
        activeJarvisCore = jv;
        return jv;
    }


    /** STREAM's status badge and reply-card border: accent while its captions are live. */
    void updateCaptionBadge() {
        boolean speaking = "speaking".equals(turnState) && !streamBrowsing;
        if (liveCaptionBadgeTv != null) {
            // Short enough to sit beside the ◀ n/n ▶ pager without being cut off.
            liveCaptionBadgeTv.setText(speaking ? "● CAPTIONS" : ("✓ " + captionEngineLabel()));
            liveCaptionBadgeTv.setTextColor(speaking ? ACCENT : OK_GREEN);
        }
        if (liveCaptionCard != null) {
            // Same obsidian-glass card language as StreamScreen (no warm legacy palette).
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(CAPTION_GLASS);
            bg.setCornerRadius(dp(12));
            bg.setStroke(dp(1), speaking ? ACCENT : CAPTION_BORDER);
            liveCaptionCard.setBackground(bg);
        }
    }

    private static final int CAPTION_GLASS = 0xFF11151C;
    private static final int CAPTION_BORDER = 0xFF1E2633;

    /** Engine that answered the visible card (falls back to the active engine), e.g. "EDISON". */
    private String captionEngineLabel() {
        String eng = null;
        if (askCardIdx >= 0 && askCardIdx < askCards.size()) {
            CardStore.Card c = askCards.get(askCardIdx);
            if (c != null && c.engine != null && !c.engine.trim().isEmpty()) eng = c.engine;
        }
        if (eng == null && activeEngine != null && !activeEngine.trim().isEmpty()) eng = activeEngine;
        if (eng == null || "auto".equalsIgnoreCase(eng)) return "JARVIS";
        return eng.toUpperCase(Locale.US);
    }

    // ---- Closed captions: where they may show (see CaptionController) ---------

    boolean isServerTurnDone() {
        return serverTurnDone;
    }

    boolean isSpeechVoiceActive() {
        return speechVoiceActive;
    }

    private boolean mirrorShowing() {
        return mirrorOverlay != null && mirrorOverlay.getVisibility() == View.VISIBLE;
    }

    /** Something is drawn over the hero, so a caption area inside it (HOME, STREAM) cannot be seen. */
    boolean heroCovered() {
        return visionOverlayOpen || interpOverlayOpen || topVisibleOverlay() != null || mirrorShowing()
                || (askMenu != null && askMenu.isShowing());
    }

    /** The camera sheet or the interpreter page is already showing the card for what is being said. */
    private boolean replyShownByOverlay() {
        if (speechCard == null || topVisibleOverlay() != null || mirrorShowing()) return false;
        if (visionOverlayOpen) {
            return speechCard == latestSeeCard && seeAnswerSheet.getVisibility() == View.VISIBLE;
        }
        return interpOverlayOpen && speechCard == latestInterpCard;
    }

    /**
     * Whether the floating caption bar is needed right now: never during a Muse call (it has its
     * own captions) and never where the same words are already on screen.
     */
    boolean captionBarAllowed(boolean inlineBound, boolean live) {
        if (inMuseCall || !isResumed) return false;
        if (!heroCovered()) {
            if (inlineBound) return false; // HOME's panel or STREAM's card is carrying the captions
            if ("stream".equals(currentMode()) && !live) return false; // the finished reply is the page
        }
        return !replyShownByOverlay();
    }

    /**
     * Bottom is where captions belong, but sheets and pickers keep their buttons there and the
     * camera keeps its controls there, so over those the bar docks at the top instead.
     */
    boolean captionBarDocksTop() {
        return visionOverlayOpen || topVisibleOverlay() != null || mirrorShowing()
                || (askMenu != null && askMenu.isShowing());
    }

    int captionBarInsetPx(boolean top) {
        if (!top) {
            if (interpOverlayOpen) return dp(10); // full-screen page: nothing of ours underneath
            return (cueBar.getVisibility() == View.VISIBLE ? cueBar.getHeight() : 0) + dp(6);
        }
        if (topVisibleOverlay() != null || mirrorShowing()) return dp(8);
        return visionOverlayOpen ? dp(48) : dp(34); // under the camera's level meter / the top strip
    }

    void placeCaptionBar(CaptionView bar, boolean top, int insetPx) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                top ? Gravity.TOP : Gravity.BOTTOM);
        lp.setMargins(dp(12), top ? insetPx : 0, dp(18), top ? 0 : insetPx); // the hero's card column
        if (bar.getParent() == null) rootFrame.addView(bar, lp);
        else bar.setLayoutParams(lp);
    }

    /** Sheets raise themselves with bringToFront(); the captions must stay above them. */
    void keepCaptionBarOnTop(CaptionView bar) {
        if (rootFrame.indexOfChild(bar) != rootFrame.getChildCount() - 1) bar.bringToFront();
    }

    void removeCaptionBar(CaptionView bar) {
        rootFrame.removeView(bar);
    }

    /** The reading pause after a reply ran out: HOME gets its glance strip back. */
    void onCaptionsFinished() {
        if ("home".equals(currentMode())) renderHero();
    }

    /** CAPTIONS in TOOLS: on (17sp), large (21sp), XL (25sp), off. */
    void cycleCaptionSetting() {
        boolean on = config.isCaptionsEnabled();
        int tier = config.getCaptionSizeTier();
        if (!on) {
            config.setCaptionsTier(true, 0);
        } else if (tier == 0) {
            config.setCaptionsTier(true, 1);
        } else if (tier == 1) {
            config.setCaptionsTier(true, 2);
        } else {
            config.setCaptionsTier(false, 0);
        }
        buzz(VibrationEffect.EFFECT_TICK);
        captions.onSettingsChanged();
        String label = !config.isCaptionsEnabled() ? "CAPTIONS OFF"
                : (config.getCaptionSizeTier() >= 2 ? "CAPTIONS · XL TEXT"
                : (config.getCaptionSizeTier() == 1 ? "CAPTIONS · LARGE" : "CAPTIONS ON"));
        showToastHud(label);
        renderHero();
    }

    void toggleStickyCaptions() {
        boolean next = !config.isCaptionsSticky();
        config.setCaptionsSticky(next);
        buzz(VibrationEffect.EFFECT_TICK);
        captions.onSettingsChanged();
        showToastHud(next ? "STICKY CAPTIONS ON" : "AUTO-HIDE CAPTIONS");
        renderHero();
    }

    void toggleHighContrastCaptions() {
        boolean next = !config.isCaptionsHighContrast();
        config.setCaptionsHighContrast(next);
        buzz(VibrationEffect.EFFECT_TICK);
        captions.onSettingsChanged();
        showToastHud(next ? "HIGH-CONTRAST CC ON" : "STANDARD CC CONTRAST");
        renderHero();
    }

    void toggleSilentMode() {
        boolean next = !config.isSilentMode();
        config.setSilentMode(next);
        if (next && audio.isPlaying()) audio.stopPlayback();
        buzz(VibrationEffect.EFFECT_TICK);
        showToastHud(next ? "VISUAL-ONLY MODE ON" : "SPEAKER VOICE ON");
        renderHero();
    }

    void cycleHearingProfile() {
        String cur = config.getHearingProfile();
        String next = "standard".equals(cur) ? "clarity" : ("clarity".equals(cur) ? "loud" : "standard");
        config.setHearingProfile(next);
        applyHearingSettings();
        buzz(VibrationEffect.EFFECT_TICK);
        String label = "clarity".equals(next) ? "EQ · HIGH-FREQ CLARITY"
                : ("loud".equals(next) ? "EQ · SPEECH LOUDNESS" : "EQ · STANDARD");
        showToastHud(label);
        renderHero();
    }

    void cycleSpeechRate() {
        float cur = config.getSpeechRate();
        float next = (cur > 0.95f) ? 0.90f : ((cur > 0.84f) ? 0.80f : 1.0f);
        config.setSpeechRate(next);
        applyHearingSettings();
        buzz(VibrationEffect.EFFECT_TICK);
        showToastHud(String.format(java.util.Locale.US, "VOICE SPEED · %.2f×", next));
        renderHero();
    }

    void toggleStrongHaptics() {
        boolean next = !config.isStrongHapticsEnabled();
        config.setStrongHapticsEnabled(next);
        if (next && hapticFlash != null) hapticFlash.buzzPttStart();
        else buzz(VibrationEffect.EFFECT_TICK);
        showToastHud(next ? "STRONG HAPTICS ON" : "STANDARD HAPTICS");
        renderHero();
    }

    void toggleFlashAlerts() {
        boolean next = !config.isFlashAlertsEnabled();
        config.setFlashAlertsEnabled(next);
        buzz(VibrationEffect.EFFECT_TICK);
        if (next && hapticFlash != null) hapticFlash.flashOnce(ACCENT);
        showToastHud(next ? "SCREEN FLASH ALERTS ON" : "SCREEN FLASH ALERTS OFF");
        renderHero();
    }

    private boolean isBluetoothAudioConnected() {
        if (audioManager == null) return false;
        try {
            android.media.AudioDeviceInfo[] outs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            for (android.media.AudioDeviceInfo d : outs) {
                int t = d.getType();
                if (t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        || t == android.media.AudioDeviceInfo.TYPE_HEARING_AID
                        || t == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET) {
                    return true;
                }
            }
        } catch (Exception ignored) { }
        return false;
    }

    void applyHearingSettings() {
        if (audio == null || config == null) return;
        SpeechDsp.Profile p = isBluetoothAudioConnected()
                ? SpeechDsp.Profile.BYPASS
                : SpeechDsp.Profile.fromKey(config.getHearingProfile());
        audio.setHearingProfile(p);
        audio.setSpeechRate(config.getSpeechRate());
    }

    /** Turn ids this device makes start with "turn_" or "replay_"; anything else the gateway started. */
    private static boolean isGatewayStarted(String turnId) {
        return turnId != null && !turnId.isEmpty()
                && !turnId.startsWith("turn_") && !turnId.startsWith("replay_");
    }

    /** Sentences and audio are taken for the active turn, or for gateway speech this device took. */
    private boolean acceptsSpeech(String turnId) {
        String active = activeTurnId;
        if (turnId == null || turnId.isEmpty() || turnId.equals(active)) return true;
        if (isGatewayStarted(turnId)) return turnId.equals(gatewaySpeechTurnId) && !audio.isRecording();
        return active == null;
    }

    View buildEditorialCardHeader(CardStore.Card c, int idx, int total, boolean isAsk) {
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

    TextView makeTinyNav(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(FG_SOFT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        t.setPadding(dp(7), dp(2), dp(7), dp(2));
        return t;
    }






    String shortProviderLabel() {
        if (!gwConnected) return "OFFLINE";
        String p = providerName.toUpperCase();
        if (p.contains("+11LABS")) p = p.substring(0, p.indexOf("+11LABS"));
        if (p.startsWith("GEMINI:")) return p.substring(7).replace("GEMINI-", "GEM ");
        if (p.startsWith("MOCK")) return "LOCAL MOCK";
        return p;
    }

    void openThemePicker() {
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
        if (activeJarvisCore != null) activeJarvisCore.setAccentColor(ACCENT);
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

    private void acquirePttWakeLock() {
        try {
            if (pttWakeLock == null && powerManager != null) {
                pttWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "r1:ptt");
                pttWakeLock.setReferenceCounted(false);
            }
            if (pttWakeLock != null) {
                pttWakeLock.acquire(12_000L);
            }
        } catch (Exception ignored) { }
    }

    /**
     * With the screen off Android would suspend the processor, which stalls the gateway
     * link, timers and the wake word. Holding this lock keeps them running; the cost is
     * about 79 mA with the screen off instead of about 20-30 mA suspended.
     */
    private void holdAwakeWhileScreenOff(boolean hold) {
        try {
            if (hold) {
                if (screenOffWakeLock == null && powerManager != null) {
                    screenOffWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "r1:screen-off");
                    screenOffWakeLock.setReferenceCounted(false);
                }
                if (screenOffWakeLock != null) screenOffWakeLock.acquire();
            } else if (screenOffWakeLock != null && screenOffWakeLock.isHeld()) {
                screenOffWakeLock.release();
            }
        } catch (Exception ignored) { }
    }

    /** Turns the display back on from inside the app, e.g. the wake word heard with the screen off. */
    private void wakeScreen() {
        try {
            if (powerManager == null || powerManager.isInteractive()) return;
            powerManager.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP, "r1:wake").acquire(3000L);
        } catch (Exception ignored) { }
    }

    private void releasePttWakeLock() {
        try {
            if (pttWakeLock != null && pttWakeLock.isHeld()) {
                pttWakeLock.release();
            }
        } catch (Exception ignored) { }
    }

    int preferredFrontAngle() {
        return (hw != null && hw.hasMotorGimbal() && (usbPlugged || Math.abs(lastGz) > 7.0f))
                ? DESK_EYE_ANGLE : 0;
    }

    private void setMotorAngle(int angle) {
        int clamped = Math.max(0, Math.min(180, angle));
        currentMotorAngle = clamped;
        if (hw != null) hw.setMotor(clamped);
    }

    private void updateSeeGimbalPill() {
        if (seeGimbalPill == null) return;
        seeGimbalPill.setTextColor(seeGimbalLocked ? BG : FG);
        seeGimbalPill.setBackground(rounded(seeGimbalLocked ? ACCENT : 0xAA0D0D10,
                seeGimbalLocked ? 0 : 0x55F3EFE6, 16));
    }

    private void startThinkingHeartbeat() {
        if (faceDownDnd || !"thinking".equals(turnState)) return;
        ui.removeCallbacks(autoThinkingHeartbeatRunnable);
        ui.removeCallbacks(thinkingHeartbeatRunnable);
        thinkingHeartbeatActive = true;
        thinkingHeartbeatCount = 0;
        ui.post(thinkingHeartbeatRunnable);
    }

    private void stopThinkingHeartbeat() {
        thinkingHeartbeatActive = false;
        thinkingHeartbeatCount = 0;
        ui.removeCallbacks(autoThinkingHeartbeatRunnable);
        ui.removeCallbacks(thinkingHeartbeatRunnable);
    }

    void requestLiveBrief(String reason) {
        if (gwConnected && gateway != null) {
            buzz(VibrationEffect.EFFECT_CLICK);
            gateway.sendRequestBrief(reason);
            showToastHud("ASKING EDISON…");
        } else {
            showDemoProactiveBrief();
        }
    }

    private void maybeTriggerMorningBrief() {
        if (!gwConnected || gateway == null || config == null) return;
        java.util.Calendar cal = java.util.Calendar.getInstance();
        int hour = cal.get(java.util.Calendar.HOUR_OF_DAY);
        if (hour < 5 || hour > 11) return;
        String today = String.format(Locale.US, "%04d-%02d-%02d",
                cal.get(java.util.Calendar.YEAR),
                cal.get(java.util.Calendar.MONTH) + 1,
                cal.get(java.util.Calendar.DAY_OF_MONTH));
        if (!today.equals(config.getLastMorningBriefDate())) {
            config.setLastMorningBriefDate(today);
            gateway.sendRequestBrief("morning");
        }
    }

    void showDemoProactiveBrief() {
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

    void openVoicePicker() {
        voicePicker.setAccentColor(ACCENT);
        voicePicker.showLoading(new VoicePickerOverlay.Callback() {
            @Override public void onVoicePicked(String voiceId, String voiceName) {
                otaStatusMsg = "SWITCHING VOICE TO " + voiceName.toUpperCase() + "…";
                renderHero();
                gateway.selectVoiceAsync(voiceId, (ok, err) -> {
                    otaStatusMsg = ok ? ("VOICE: " + voiceName.toUpperCase()) : ("VOICE ERR: " + err);
                    if (ok && sound != null) sound.playNotify();
                    buzz(ok ? VibrationEffect.EFFECT_DOUBLE_CLICK : VibrationEffect.EFFECT_HEAVY_CLICK);
                    if ("tools".equals(currentMode())) renderHero();
                });
            }
            @Override public void onClose() { }
        });
        gateway.fetchVoicesAsync((ok, currentId, voices, err) -> {
            if (!ok) voicePicker.showError(err);
            else voicePicker.showVoices(currentId, voices);
        });
    }

    void adjustSpeakerVolume(int delta) {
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

    String stripScheme(String url) {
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

    void setTurnState(String state) {
        turnState = state;
        updateScreenHold();
    }

    /**
     * Keeps the screen on in dock mode and while Edison is busy (a turn or a Muse call).
     * The side button is grabbed by hw-daemon during a turn, so Android never counts it as
     * user activity; without this the 60 s screen timeout ends turns mid-sentence. Clearing
     * the flag restarts the system timeout, so the screen still sleeps a full timeout after.
     */
    void updateScreenHold() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            ui.post(this::updateScreenHold);
            return;
        }
        try {
            boolean dockActive = usbPlugged && config != null && config.isDockModeEnabled();
            boolean busy = inMuseCall || !"idle".equals(turnState);
            // On battery the screen does not time out: idleHomeRunnable returns to page 1 instead
            // and the display stays on. A short press of the side button still sleeps the R1.
            if (dockActive || busy || !usbPlugged) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        } catch (Exception ignored) { }
    }

    void applyDockAndBrightness() {
        updateScreenHold();
        try {
            boolean dockActive = usbPlugged && config != null && config.isDockModeEnabled();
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

    /**
     * After idleHomeMs() with no input, go back to page 1 (ASK): on battery that is when the
     * screen would have timed out (it stays on instead), plugged in it is 3 minutes.
     * Waits while a turn, call or playback is running, and while an approval or picker is open.
     */
    private final Runnable idleHomeRunnable = new Runnable() {
        @Override public void run() {
            if (!isResumed) return; // restarted on resume
            if (!goToFirstPageIfFree()) ui.postDelayed(this, idleHomeMs());
        }
    };

    /** Page 1 (ASK), unless a turn, call or playback is running or something awaits a decision. */
    private boolean goToFirstPageIfFree() {
        boolean busy = inMuseCall || !"idle".equals(turnState)
                || audio.isPlaying() || audio.isRecording();
        if (busy) return false;
        // Things the owner was only reading close; anything waiting on a decision stays.
        if (agentDetailSheet != null) agentDetailSheet.setVisibility(View.GONE);
        if (infoPage != null && infoPage.isShowing()) infoPage.hide();
        if (imageViewerOverlay != null && imageViewerOverlay.getVisibility() == View.VISIBLE) {
            imageViewerOverlay.hide();
        }
        if (topVisibleOverlay() != null) return false;
        if (activeModeIdx != 0) switchMode(0, false, false);
        return true;
    }

    private static final long PLUGGED_IDLE_HOME_MS = 180_000L;

    private long idleHomeMs() {
        return usbPlugged ? PLUGGED_IDLE_HOME_MS : screenTimeoutMs();
    }

    /** The system screen timeout: how long with no input before the R1 used to sleep. */
    private long screenTimeoutMs() {
        try {
            return Math.max(15_000L, android.provider.Settings.System.getInt(
                    getContentResolver(), android.provider.Settings.System.SCREEN_OFF_TIMEOUT, 60_000));
        } catch (Exception e) {
            return 60_000L;
        }
    }

    private void restartIdleHome() {
        ui.removeCallbacks(idleHomeRunnable);
        if (isResumed) ui.postDelayed(idleHomeRunnable, idleHomeMs());
    }

    /** Edison's reply caption leaves the ASK face after this long with no wheel, touch, side button or new turn. */
    private static final long CAPTION_IDLE_CLEAR_MS = 180_000L;

    private final Runnable captionIdleClearRunnable = new Runnable() {
        @Override public void run() {
            if (!"idle".equals(turnState) || inMuseCall || audio.isPlaying() || audio.isRecording()) {
                ui.postDelayed(this, CAPTION_IDLE_CLEAR_MS);
                return;
            }
            // A proactive alert (Edison spoke first) stays until the user replies or dismisses it.
            if (!proactiveMessage.isEmpty()) return;
            if (askCardIdx < 0) return;
            askCardIdx = -1;
            if ("home".equals(currentMode()) || "stream".equals(currentMode())) renderHero();
        }
    };

    /** Restarts the caption idle countdown: any interaction or turn activity keeps the caption up. */
    private void restartCaptionIdleClear() {
        ui.removeCallbacks(captionIdleClearRunnable);
        ui.postDelayed(captionIdleClearRunnable, CAPTION_IDLE_CLEAR_MS);
    }

    /** Any touch, key, wheel step or side-button press restores brightness. */
    private void noteUserActivity() {
        ui.removeCallbacks(idleDimRunnable);
        ui.postDelayed(idleDimRunnable, IDLE_DIM_MS);
        restartIdleHome();
        restartCaptionIdleClear();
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

    void adjustBrightness(float delta) {
        float cur = config.getBrightness();
        if (cur < 0f) cur = usbPlugged ? 1.0f : DEFAULT_BATTERY_BRIGHTNESS;
        float next = Math.max(0.12f, Math.min(1.0f, cur + delta));
        config.setBrightness(next);
        applyDockAndBrightness();
        buzz(VibrationEffect.EFFECT_TICK);
        if (sound != null) sound.playWheelTick();
        showToastHud("BRIGHTNESS " + Math.round(next * 100f) + "%");
    }

    void openAndroidSettings(String action) {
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
        if (hapticFlash != null) hapticFlash.cancelVibration();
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
    static final boolean DIRECT_BLE_ALLOWED = false;

    void showToastHud(String label) {
        if (modeHudPill == null) return;
        ui.removeCallbacks(hideHudRunnable);
        modeHudPill.setText(label);
        modeHudPill.setVisibility(View.VISIBLE);
        modeHudPill.setAlpha(0f);
        modeHudPill.animate().alpha(1f).setDuration(90).start();
        ui.postDelayed(hideHudRunnable, 950L);
    }

    /** Bumped per page request; a late response for an older request (or a closed page) is dropped. */
    int infoPageRequest = 0;

    void openHistoryPage() {
        final int req = ++infoPageRequest;
        infoPage.show("HISTORY", "Loading…");
        gateway.fetchJsonAsync("/api/ledger?limit=40", (json, err) -> {
            if (req != infoPageRequest || !infoPage.isShowing()) return;
            if (json == null) { infoPage.update("HISTORY", "Couldn't load history: " + err); return; }
            infoPage.update(TrustPages.historyTitle(json), TrustPages.historyBody(json));
        });
    }

    void openPrivacyPage() {
        final int req = ++infoPageRequest;
        infoPage.show("PRIVACY · TODAY", "Loading…");
        gateway.fetchJsonAsync("/api/privacy/today", (json, err) -> {
            if (req != infoPageRequest || !infoPage.isShowing()) return;
            if (json == null) { infoPage.update("PRIVACY · TODAY", "Couldn't load: " + err); return; }
            infoPage.update(TrustPages.privacyTitle(json), TrustPages.privacyBody(json));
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
    void openAgentApproval(JSONObject job) {
        final String jobId = job.optString("job_id", "");
        JSONObject apr = job.optJSONObject("approval");
        if (apr == null) return;
        final String approvalId = apr.optString("approval_id", "");
        String action = apr.optString("action", "Approve action");
        String detail = apr.optString("detail", "").trim();
        if (detail.isEmpty()) detail = job.optString("prompt", ""); // the bridge sends detail even when blank
        pinPad.show(action, detail, new PinPadOverlay.Callback() {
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
                pinballOverlay, configSheet, agentDetailSheet, voicePicker, themePicker, transcribeOverlay };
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
        if (top == transcribeOverlay) {
            if (wheelDir != 0) {
                ScrollView sv = transcribeOverlay.scrollView();
                if (sv != null) sv.smoothScrollBy(0, wheelDir * dp(110));
            } else if (hold) {
                closeTranscribeOverlay();
            } else {
                transcribeOverlay.toggleListening();
            }
            return true;
        }
        if (top == pinPad) {
            if (wheelDir != 0) {
                pinPad.onWheel(wheelDir);
                buzz(VibrationEffect.EFFECT_TICK);
            } else if (hold) {
                pinPad.cancel();
                buzz(VibrationEffect.EFFECT_TICK);
            } else {
                // A press before the wheel picked a digit enters nothing; say so by feel.
                buzz(pinPad.onSelectPress() ? VibrationEffect.EFFECT_TICK : VibrationEffect.EFFECT_HEAVY_CLICK);
            }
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

    void cycleActivePersona() {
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

    void cycleActiveEngine() {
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

    void resetConversationSession() {
        if (gateway != null && gateway.isConnected()) {
            gateway.sendSessionReset();
        }
        buzz(VibrationEffect.EFFECT_TICK);
        if (sound != null) sound.playNotify();
        askCardIdx = -1;
        activeToolLabel = "";
        showToastHud("NEW CONVERSATION");
        if ("home".equals(currentMode()) || "stream".equals(currentMode())) renderHero();
    }

    void refreshVaultNotes() {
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
                if ("life".equals(currentMode())) renderHero();
            }
        });
    }



    private void persistCards() {
        if (cardStore != null) {
            cardStore.saveAsync(askCards, memoCards, latestSeeCard);
        }
    }

    void replayCardAudio(CardStore.Card card) {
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
        gatewaySpeechTurnId = null;
        serverTurnDone = false;
        setTurnState("speaking");
        speechCard = card;
        streamBrowsing = false;
        // The card text paces the captions until the gateway sends back the exact spoken text.
        captions.clear();
        captions.setReplyText(card.body);
        captions.beginSpeech();
        if ("home".equals(currentMode()) && !heroCovered()) renderHero(); // HOME shows its caption panel
        if (activePresence != null) activePresence.setState("speaking");
        if (activePlushAvatar != null) activePlushAvatar.setState("speaking");
        if (activeJarvisCore != null) activeJarvisCore.setState("speaking");
        if (activeVis != null) activeVis.setState("speaking");
        updateCaptionBadge();
        renderCueBar();
        gateway.sendTtsReplay(activeTurnId, card.body);
    }

    private void finishSpeakingUi() {
        stopThinkingHeartbeat();
        restartCaptionIdleClear();
        ui.removeCallbacks(bufferedTurnGuardRunnable);
        bufferedTurnGuardId = null;
        setTurnState("idle");
        boolean voiceSurface = "home".equals(currentMode()) || "stream".equals(currentMode());
        if (wakeSessionActive && voiceSurface) {
            wakeSessionUntilMs = SystemClock.elapsedRealtime() + WAKE_SESSION_IDLE_MS;
        }
        syncWakeWordState(); // the wake word (or 3m follow-up listener) may listen again
        serverTurnDone = false;
        speechVoiceActive = false;
        streamBrowsing = false;
        captions.endSpeech(); // the words stay up for a reading pause
        if (activePresence != null) activePresence.setState("idle");
        if (activePlushAvatar != null) activePlushAvatar.setState("idle");
        if (activeMuseAvatar != null) activeMuseAvatar.setState("idle");
        if (activeJarvisCore != null) activeJarvisCore.setState("idle");
        if (activeVis != null) activeVis.setState("idle");
        updateCaptionBadge();
        renderCueBar();
        // HOME keeps its caption panel through the reading pause; onCaptionsFinished() redraws it after.
        boolean homePanelStays = "home".equals(currentMode())
                && captions.homePanelBound() && captions.wantsHomePanel();
        if ("life".equals(currentMode()) || "stream".equals(currentMode())
                || ("home".equals(currentMode()) && !homePanelStays)) {
            renderHero();
        }
    }

    // ---- PTT turn lifecycle -------------------------------------------------

    void startPttTurn() {
        String m = currentMode();
        // Universal PTT works on ALL 5 surfaces + Vision/Interpret overlays!
        final String wireMode = visionOverlayOpen ? "see"
                : interpOverlayOpen ? "interp"
                : "agents".equals(m) ? "agents"
                : lockedMemoTurn ? "memo"
                : "ask";

        stopThinkingHeartbeat();
        ui.removeCallbacks(bufferedTurnGuardRunnable);
        bufferedTurnGuardId = null;
        showAndTellAttached = false;

        byte[] preRoll = pendingWakePreRoll;
        pendingWakePreRoll = null;

        if (hapticFlash != null) {
            hapticFlash.buzzPttStart();
            hapticFlash.setMicBorder(true, REC_CORAL);
        } else {
            buzz(VibrationEffect.EFFECT_CLICK);
        }
        applyHearingSettings();
        if (sound != null && preRoll == null && !config.isSilentMode()) {
            if (isSeeMode()) sound.playShutter();
            else sound.playPttOn();
        }
        if (audio.isPlaying() && activeTurnId != null) {
            audio.stopPlayback();
            gateway.sendBargeIn(activeTurnId);
        }

        // Subtle physical micro-nod when camera is already open in SEE
        if (isSeeMode() && hw != null && hw.hasMotorGimbal()) {
            final int baseAngle = currentMotorAngle;
            final int nodAngle = Math.max(0, baseAngle - 10);
            hw.setMotor(nodAngle);
            ui.postDelayed(() -> {
                if (isSeeMode() && !faceDownDnd && hw != null) {
                    setMotorAngle(baseAngle);
                }
            }, 240L);
        }

        // 60s One-Squeeze Contextual Reply
        JSONObject replyTo = null;
        if ("ask".equals(wireMode) && (!proactiveMessage.isEmpty()
                || (lastProactiveAtMs > 0L && (SystemClock.elapsedRealtime() - lastProactiveAtMs) <= 60_000L))) {
            try {
                replyTo = new JSONObject();
                replyTo.put("source", !lastProactiveSource.isEmpty() ? lastProactiveSource : "brief");
                replyTo.put("title", !lastProactiveTitle.isEmpty() ? lastProactiveTitle : proactiveTag);
                String snippet = !lastProactiveBody.isEmpty() ? lastProactiveBody : proactiveMessage;
                if (snippet.length() > 240) snippet = snippet.substring(0, 240);
                replyTo.put("snippet", snippet);
                if (!lastProactiveJobId.isEmpty()) replyTo.put("job_id", lastProactiveJobId);
            } catch (Exception ignored) { }
            proactiveMessage = "";
            proactiveTag = "";
            lastProactiveAtMs = 0L;
        }

        activeTurnId = "turn_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        audioSeq = 0;
        serverTurnDone = false;
        activeToolLabel = "";
        activeTurnWhisper = false;
        audio.setPlaybackGain(1.0f);
        turnSentLive = gateway.isConnected()
                || ("ask".equals(wireMode) && (SystemClock.elapsedRealtime() - lastWakePttMs) < 5000L);
        setTurnState("listening");
        syncWakeWordState(); // release the mic from the wake word for this turn
        gatewaySpeechTurnId = null;
        speechCard = null;
        streamBrowsing = false;
        captions.clear();
        speechVoiceActive = false;
        audio.resetPlaybackClock();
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
            gateway.sendTurnStart(activeTurnId, wireMode, AudioEngine.RECORD_RATE, isSeeMode(),
                    isSeeMode() ? seeSubMode : null,
                    "interp".equals(wireMode) ? interpLang : null,
                    false, replyTo);
            if (preRoll != null && preRoll.length > 0) {
                final int step = 3200; // 100 ms chunks, matching AudioEngine
                for (int off = 0; off < preRoll.length; off += step) {
                    int n = Math.min(step, preRoll.length - off);
                    byte[] slice = new byte[n];
                    System.arraycopy(preRoll, off, slice, 0, n);
                    gateway.sendAudioChunk(activeTurnId, audioSeq++, slice, n);
                }
            }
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
                if (wakeTurn) endWakeTurnWhenDone(rms);
                if (activePresence != null) activePresence.pushEnergy(rms);
                if (activePlushAvatar != null) activePlushAvatar.pushEnergy(rms);
                if (activeJarvisCore != null) activeJarvisCore.pushEnergy(rms);
                if (activeVis != null) activeVis.pushMicLevel(rms);
                if (activeReel != null) activeReel.pushLevel(rms);
                if (activeMemoWave != null) activeMemoWave.pushEnergy(rms);
            });
        });
    }

    void triggerMidTurnShowAndTell(int angle) {
        if (!("home".equals(currentMode()) || "stream".equals(currentMode())) || !audio.isRecording() || activeTurnId == null) return;
        buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
        setMotorAngle(angle);
        final String tid = activeTurnId;
        if (!showAndTellAttached) {
            showAndTellAttached = true;
            if (camera != null) camera.startHeadless();
        }
        if (liveSubTv != null) {
            liveSubTv.setText("👁 SHOWING EDISON (" + angle + "°)…");
            liveSubTv.setTextColor(ACCENT);
        }
        ui.postDelayed(() -> {
            if (camera == null || !tid.equals(activeTurnId)) return;
            camera.captureOnce(jpeg -> ui.post(() -> {
                if (jpeg != null && jpeg.length > 0 && tid.equals(activeTurnId)) {
                    gateway.sendImageFrame(tid, jpeg);
                    if (liveSubTv != null) {
                        liveSubTv.setText("👁 PHOTO ATTACHED · KEEP TALKING…");
                        liveSubTv.setTextColor(OK_GREEN);
                    }
                }
            }));
        }, 450L);
    }

    /** Ends a wake-word turn after trailing silence, no speech at all, or the time limit. */
    private void endWakeTurnWhenDone(float level) {
        long now = SystemClock.elapsedRealtime();
        // Speech must stand out from the room, not just clear a fixed level a TV can reach.
        if (wakeTurnFloor < 0f) wakeTurnFloor = level;
        float voiceLevel = Math.max(WAKE_VOICE_LEVEL, wakeTurnFloor * WAKE_FLOOR_RATIO);
        if (level > voiceLevel) {
            wakeHeardVoice = true;
            wakeLastVoiceMs = now;
        }
        // Falls fast, rises slowly, so it tracks the room between words.
        wakeTurnFloor = level < wakeTurnFloor
                ? wakeTurnFloor * 0.8f + level * 0.2f
                : wakeTurnFloor * 0.995f + level * 0.005f;
        long noSpeechMs = wakeTurnFollowUp ? WAKE_FOLLOW_UP_NO_SPEECH_MS : WAKE_NO_SPEECH_MS;
        boolean done = now - wakeTurnStartMs > WAKE_TURN_MAX_MS
                || (wakeHeardVoice && now - wakeLastVoiceMs > WAKE_SILENCE_END_MS)
                || (!wakeHeardVoice && now - wakeTurnStartMs > noSpeechMs);
        if (!done || !audio.isRecording()) return;
        boolean followUp = wakeTurnFollowUp;
        finishPttTurn(!wakeHeardVoice);
        if (!followUp) return;
        if (wakeHeardVoice) {
            wakeFollowUpMisfires = 0;
        } else if (++wakeFollowUpMisfires >= WAKE_FOLLOW_UP_MAX_MISFIRES) {
            Log.i("R1Home", "follow-up window closed after " + wakeFollowUpMisfires + " noise triggers");
            clearWakeSession();
            renderCueBar();
            renderHero();
        }
    }

    void finishPttTurn(boolean cancelled) {
        wakeTurn = false;
        wakeTurnFollowUp = false;
        handsFreeRecording = false;
        lockedMemoTurn = false;
        if (showAndTellAttached) {
            showAndTellAttached = false;
            if (camera != null) camera.stop();
            if (!isSeeMode()) setMotorAngle(90);
        }
        if (!audio.isRecording()) {
            releasePttWakeLock();
            return;
        }
        try {
            byte[] allPcm = audio.stopRecording();
            ui.removeCallbacks(recTimerTick);
            if (hapticFlash != null) {
                hapticFlash.buzzPttStop();
                hapticFlash.setMicBorder(false, 0);
            } else {
                buzz(VibrationEffect.EFFECT_TICK);
            }
            if (sound != null && !cancelled && !config.isSilentMode()) sound.playPttOff();
            if (hw != null) hw.setPttMode(true); // re-arm in case daemon released grab on safety_release

            wheelDial.setRecording(false);
            if (isSeeMode()) seeReticle.setCapturing(false);

            String m = currentMode();
            String tid = activeTurnId;
            if (cancelled || tid == null) {
                stopThinkingHeartbeat();
                setTurnState("idle");
                syncWakeWordState(); // the wake word may listen again
                renderCueBar();
                renderHero();
                if (tid != null && turnSentLive) gateway.sendBargeIn(tid);
                return;
            }

            if (turnSentLive && (gateway.isConnected() || gateway.hasBufferedTurn(tid))) {
                setTurnState("thinking");
                armTurnWatchdog();
                renderCueBar();
                renderHero();
                voiceReleaseAtMs = SystemClock.elapsedRealtime();
                voiceLatencyTurnId = tid;
                boolean whisper = activeTurnWhisper || ("ask".equals(m) && audio.wasLastRecordingWhisper());
                if (whisper) {
                    activeTurnWhisper = true;
                    audio.setPlaybackGain(0.24f);
                    showToastHud("WHISPER MODE");
                }
                gateway.sendTurnEnd(tid, null, whisper);
                ui.removeCallbacks(autoThinkingHeartbeatRunnable);
                if (!faceDownDnd) ui.postDelayed(autoThinkingHeartbeatRunnable, 950L);
                if (!gateway.isConnected() && gateway.hasBufferedTurn(tid)) {
                    bufferedTurnGuardId = tid;
                    ui.removeCallbacks(bufferedTurnGuardRunnable);
                    ui.postDelayed(bufferedTurnGuardRunnable, 5000L);
                }
            } else if ("memo".equals(m) || "see".equals(m)) {
                setTurnState("idle");
                syncWakeWordState(); // the wake word may listen again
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
                setTurnState("idle");
                syncWakeWordState(); // the wake word may listen again
                askCards.add(new CardStore.Card("ask", "Offline",
                        "Gateway unreachable. Roll to MEMO or SEE to queue captures offline, or check Tailscale in SYS.", ""));
                while (askCards.size() > CardStore.MAX_CARDS_PER_MODE) askCards.remove(0);
                askCardIdx = askCards.size() - 1;
                persistCards();
                renderCueBar();
                renderHero();
            }
        } finally {
            releasePttWakeLock();
        }
    }

    void buzz(int effectId) {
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

            // Hold side button + roll wheel -> Mid-sentence Show & Tell (>=650ms in ASK) or speaker volume (<650ms)!
            if (pttButtonHeld) {
                if (("home".equals(currentMode()) || "stream".equals(currentMode())) && audio.isRecording()
                        && !volumeGestureClaimed && (now - recStartElapsedMs) >= 650L) {
                    if (now - lastVolumeStepMs < 350L) return true;
                    lastVolumeStepMs = now;
                    triggerMidTurnShowAndTell(up ? 180 : preferredFrontAngle());
                    return true;
                }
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
            if (agentDetailSheet != null && agentDetailSheet.getVisibility() == View.VISIBLE) {
                if (now - lastWheelMs < 120L) return true;
                lastWheelMs = now;
                if (agentDetailScroll != null) {
                    agentDetailScroll.smoothScrollBy(0, (down ? 1 : -1) * dp(110));
                    buzz(VibrationEffect.EFFECT_TICK);
                }
                return true;
            }
            if (pinPad.getVisibility() == View.VISIBLE
                    || configSheet.getVisibility() == View.VISIBLE
                    || (museConfirmOverlay != null && museConfirmOverlay.getVisibility() == View.VISIBLE)
                    || (imageViewerOverlay != null && imageViewerOverlay.getVisibility() == View.VISIBLE)
                    || voicePicker.getVisibility() == View.VISIBLE) {
                return true;
            }

            if (audio.isPlaying() || "speaking".equals(turnState)) {
                if (now - lastWheelMs < 160L) return true;
                lastWheelMs = now;
                int[] res = audio.scrubSentence(up ? -1 : +1);
                buzz(VibrationEffect.EFFECT_TICK);
                if (res != null) {
                    if (res[2] == 1) {
                        finishSpeakingUi();
                        showToastHud("▶ SKIPPED");
                    } else {
                        showToastHud((up ? "◀ REWIND · " : "▶ SKIP · ") + res[0] + "/" + res[1]);
                    }
                }
                return true;
            }

            if (inMuseCall && "video".equals(callMode)) {
                if (now - lastGimbalWheelMs < 120L) return true;
                lastGimbalWheelMs = now;
                callCameraAngle = Math.max(0, Math.min(180, callCameraAngle + (up ? 12 : -12)));
                setMotorAngle(callCameraAngle);
                buzz(VibrationEffect.EFFECT_TICK);
                showToastHud("EYE · " + callCameraAngle + "°");
                return true;
            }

            if (isSeeMode() && seeGimbalLocked) {
                if (now - lastGimbalWheelMs < 120L) return true;
                lastGimbalWheelMs = now;
                cameraAngle = Math.max(0, Math.min(180, cameraAngle + (up ? 12 : -12)));
                setMotorAngle(cameraAngle);
                if (seeFlipPill != null) seeFlipPill.setText(cameraAngle + "°");
                buzz(VibrationEffect.EFFECT_TICK);
                showToastHud("EYE · " + cameraAngle + "°");
                return true;
            }

            // Contextual scroll wheel: smoothly scroll overflowing scrollable views before switching surface.
            // AGENTS intentionally leaves the wheel free so rolling past AGENTS never traps on old tasks.
            if (activeScrollView != null && ("tools".equals(currentMode()) || "life".equals(currentMode())
                    || "stream".equals(currentMode()) || interpOverlayOpen)) {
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
        if ("tools".equals(currentMode())) renderHero();
    }

    @Override public void onPttWakeDown() {
        acquirePttWakeLock();
        if (askMenu != null) askMenu.hide(false);
        lastWakePttMs = SystemClock.elapsedRealtime();
        if (gateway != null) gateway.prewarm();
        pttButtonHeld = true;
        volumeGestureClaimed = false;
        startPttTurn();
    }

    @Override public void onPttDown() {
        noteUserActivity();
        if (askMenu != null) askMenu.hide(false);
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
        if (agentDetailSheet != null && agentDetailSheet.getVisibility() == View.VISIBLE) {
            buzz(VibrationEffect.EFFECT_TICK);
            agentDetailSheet.setVisibility(View.GONE);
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
        if (seeGimbalLocked) {
            seeGimbalLocked = false;
            updateSeeGimbalPill();
        }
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
        if (agentDetailSheet != null && agentDetailSheet.getVisibility() == View.VISIBLE) {
            buzz(VibrationEffect.EFFECT_TICK);
            agentDetailSheet.setVisibility(View.GONE);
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
            captions.clear(); // stopped on purpose: no reading pause
            finishSpeakingUi();
            if (activeTurnId != null) gateway.sendBargeIn(activeTurnId);
        } else if (cancelWaitingTurn()) {
            // handled: a stuck or unwanted request is dropped instead of sleeping the R1
        } else if (visionOverlayOpen) {
            buzz(VibrationEffect.EFFECT_TICK);
            closeVisionOverlay();
        } else if (interpOverlayOpen) {
            buzz(VibrationEffect.EFFECT_TICK);
            closeInterpOverlay();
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
        if ("tools".equals(currentMode())) renderHero();
    }

    // ---- GatewayClient.Listener ---------------------------------------------

    @Override public void onConnectionChanged(boolean connected, String provider, boolean macOnline) {
        gwConnected = connected;
        if (provider != null && !provider.isEmpty()) providerName = provider;
        bridgeOnline = macOnline;
        if (activePresence != null) activePresence.setOffline(!connected);
        if (activePlushAvatar != null) activePlushAvatar.setOffline(!connected);
        if (activeJarvisCore != null) activeJarvisCore.setOffline(!connected);
        if (connected) {
            ui.removeCallbacks(bufferedTurnGuardRunnable);
            bufferedTurnGuardId = null;
            sendDeviceTelemetryNow();
            gateway.sendRequestHud();
            maybeTriggerMorningBrief();
        } else if (inMuseCall) endMuseCallLocal(false);
        syncWakeWordState();
        renderTopTelemetry();
        renderCueBar();
        if ("home".equals(currentMode()) || "tools".equals(currentMode()) || "agents".equals(currentMode())) {
            renderHero();
        } else if ("life".equals(currentMode())) {
            if (connected && lifeTabIndex == 3) refreshVaultNotes();
            renderHero();
        }
    }

    @Override public void onHudState(JSONObject state) {
        hudState = HudStateModel.fromJson(state);
        renderTopTelemetry();
        String m = currentMode();
        if ("home".equals(m) || "life".equals(m)) {
            renderHero();
        }
    }

    @Override public void onEngineState(String engine, List<String> available, String persona) {
        if (engine != null && !engine.isEmpty()) activeEngine = engine;
        if (persona != null && !persona.isEmpty()) activePersona = persona;
        availableEngines.clear();
        if (available != null) availableEngines.addAll(available);
        if ("tools".equals(currentMode()) || "home".equals(currentMode())) {
            renderHero();
        }
    }

    @Override public void onTurnEmotion(String turnId, String emotion) {
        if (emotion == null || emotion.isEmpty()) return;
        currentEmotion = emotion;
        if (activePresence != null) activePresence.setEmotion(emotion);
        if (activePlushAvatar != null) activePlushAvatar.setEmotion(emotion);
    }

    @Override public void onProactivePushMeta(String id, String source, String title, String body,
                                              String emotion, String prop, String jobId) {
        if (body == null || body.trim().isEmpty()) return;
        String cleanSource = source != null ? source : "brief";
        String cleanTitle = (title != null && !title.trim().isEmpty()) ? title.trim() : cleanSource;
        String cleanBody = body.trim();
        if (faceDownDnd) {
            if (missedWhileFaceDown.size() >= 8) missedWhileFaceDown.remove(0);
            missedWhileFaceDown.add(cleanTitle + ": " + cleanBody);
            return;
        }
        int mappedProp = -1;
        if (prop != null && !prop.isEmpty()) {
            if ("laptop".equalsIgnoreCase(prop)) mappedProp = MusePlush3DView.PROP_LAPTOP;
            else if ("umbrella".equalsIgnoreCase(prop)) mappedProp = MusePlush3DView.PROP_UMBRELLA;
            else if ("notetaker".equalsIgnoreCase(prop)) mappedProp = MusePlush3DView.PROP_NOTETAKER;
            else mappedProp = MusePlush3DView.PROP_NONE;
        }
        lastProactiveSource = cleanSource;
        lastProactiveTitle = cleanTitle;
        lastProactiveBody = cleanBody;
        lastProactiveJobId = jobId != null ? jobId : "";
        lastProactiveAtMs = SystemClock.elapsedRealtime();
        applyProactivePush(cleanSource, cleanTitle, cleanBody, emotion, mappedProp);
    }

    @Override public void onProactivePush(String source, String title, String body, String emotion) {
        applyProactivePush(source, title, body, emotion, -1);
    }

    private void applyProactivePush(String source, String title, String body, String emotion, int explicitProp) {
        if (body == null || body.trim().isEmpty()) return;
        currentEmotion = (emotion != null && !emotion.isEmpty()) ? emotion : "curious";
        proactiveTag = (title != null && !title.trim().isEmpty()) ? title.trim() : source;
        proactiveMessage = body.trim();
        proactiveProp = (explicitProp >= 0) ? explicitProp : detectPropForText(proactiveTag, proactiveMessage);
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
        if ("home".equals(currentMode()) || "stream".equals(currentMode())) renderHero();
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
        } else if ("r1.camera_gaze".equals(skill)) {
            int angle = params != null ? params.optInt("angle", 90) : 90;
            angle = Math.max(0, Math.min(180, angle));
            boolean visualActive = isSeeMode() || inMuseCall;
            if (angle == 90 || visualActive) {
                setMotorAngle(angle);
                if (isSeeMode()) {
                    cameraAngle = angle;
                    if (seeFlipPill != null) seeFlipPill.setText(cameraAngle + "°");
                } else if (inMuseCall) {
                    callCameraAngle = angle;
                }
                if (callId != null && !callId.isEmpty()) {
                    try {
                        JSONObject data = new JSONObject();
                        data.put("angle", angle);
                        gateway.sendR1SkillResult(callId, true, data, "");
                    } catch (Exception ignored) { }
                }
            } else if (callId != null && !callId.isEmpty()) {
                gateway.sendR1SkillResult(callId, false, null, "camera_inactive");
            }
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
        } else if ("r1.location".equals(skill)) {
            if (callId == null || callId.isEmpty()) return;
            if (locationTracker == null) locationTracker = new LocationTracker(this);
            long fixTimeoutMs = params != null ? params.optLong("fix_timeout_ms", 15_000L) : 15_000L;
            locationTracker.collect(fixTimeoutMs, report -> {
                String err = report.optString("error", "");
                if (!err.isEmpty()) gateway.sendR1SkillResult(callId, false, null, err);
                else gateway.sendR1SkillResult(callId, true, report, "");
            });
        }
    }

    /** Lazily created: answers the gateway's r1.location skill (GPS fix + Wi-Fi/cell hints). */
    private LocationTracker locationTracker;

    @Override public void onThinkingAck(String turnId, String label, boolean heartbeat) {
        if (turnId == null || !turnId.equals(activeTurnId) || !"thinking".equals(turnState)) return;
        armTurnWatchdog();
        if (label != null && !label.isEmpty()) {
            activeToolLabel = label;
            if (liveSubTv != null) {
                liveSubTv.setText(!liveTranscript.isEmpty()
                        ? ("YOU: \"" + liveTranscript + "\"\n● " + activeToolLabel)
                        : ("● " + activeToolLabel));
                liveSubTv.setTextColor(ACCENT);
            }
            renderCueBar();
        }
        if (heartbeat && !faceDownDnd) {
            startThinkingHeartbeat();
        }
    }

    @Override public void onToolStatus(String turnId, String tool, String label) {
        if (activeTurnId != null && turnId != null && !turnId.isEmpty() && !activeTurnId.equals(turnId)) {
            return;
        }
        activeToolLabel = (label != null && !label.isEmpty()) ? label : "WORKING…";
        if ("thinking".equals(turnState)) armTurnWatchdog();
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
            if ("home".equals(currentMode()) || "life".equals(currentMode())) renderHero();
        }
    }

    @Override public void onTimerCancel(String id) {
        if (timerManager != null) {
            timerManager.cancel(id);
            showToastHud("TIMER CANCELLED");
            renderTopTelemetry();
            if ("home".equals(currentMode()) || "life".equals(currentMode())) renderHero();
        }
    }

    @Override public void onTimersTick(List<TimerManager.TimerItem> active) {
        renderTopTelemetry();
        TimerManager.TimerItem soonest = timerManager != null ? timerManager.getSoonest() : null;
        if (heroTimerPillTv != null) {
            if (soonest != null) {
                heroTimerPillTv.setText("⏱ " + soonest.formatRemaining() + " · " + soonest.label.toUpperCase() + "  ✕");
            } else if ("home".equals(currentMode()) || "life".equals(currentMode())) {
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
        if ("home".equals(currentMode()) || "life".equals(currentMode())) renderHero();
    }

    @Override public void onTurnDelta(String turnId, String delta, String fullText) {
        if (activeTurnId != null && turnId != null && !turnId.isEmpty() && !activeTurnId.equals(turnId)) {
            return;
        }
        if ("thinking".equals(turnState)) armTurnWatchdog();
        if (fullText == null || fullText.trim().isEmpty()) return;
        String clean = fullText.trim();
        // Captions use this only for voices that send no sentences of their own (Muse voice, Gemini Live).
        captions.setReplyText(clean);
        if ("speaking".equals(turnState)) return; // the captions follow the voice from here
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
        if (turnId != null && turnId.startsWith("tr_")) {
            if ("done".equals(state) && transcribeOverlay != null) transcribeOverlay.onSegmentDone();
            return;
        }
        if (turnId != null && turnId.equals(abandonedTurnId)) return; // cancelled, timed out or lost
        if ("lost".equals(state)) {
            // The gateway no longer has the turn we're waiting on (it restarted mid-turn).
            if (turnId != null && turnId.equals(activeTurnId) && "thinking".equals(turnState)) {
                abandonTurn("Request lost",
                        error != null && !error.isEmpty() ? error : "That request was lost. Ask again.", false);
            }
            return;
        }
        if (isGatewayStarted(turnId) && !turnId.equals(activeTurnId)) {
            // Speech the gateway started by itself (a spoken brief, r1.speak). It becomes the
            // active turn only if onTurnStateWire took it; otherwise all of it is ignored.
            if (!"speaking".equals(state) || !turnId.equals(gatewaySpeechTurnId)) return;
            if (!"idle".equals(turnState) || audio.isRecording()) {
                gatewaySpeechTurnId = null; // a turn of the owner's started first
                return;
            }
            activeTurnId = turnId;
            serverTurnDone = false;
            activeToolLabel = "";
            liveTranscript = "";
            speechCard = null;
            streamBrowsing = false;
            captions.clear();
        }
        restartCaptionIdleClear();
        ui.removeCallbacks(bufferedTurnGuardRunnable);
        bufferedTurnGuardId = null;
        if (transcript != null && !transcript.isEmpty()) liveTranscript = transcript;
        if ("thinking".equals(state)) {
            setTurnState("thinking");
            if (activePresence != null) activePresence.setState("thinking");
            if (activePlushAvatar != null) activePlushAvatar.setState("thinking");
            if (activeMuseAvatar != null) activeMuseAvatar.setState("thinking");
            if (activeJarvisCore != null) activeJarvisCore.setState("thinking");
            if (activeVis != null) activeVis.setState("thinking");
            if (liveSubTv != null && !liveTranscript.isEmpty()) {
                liveSubTv.setText(!activeToolLabel.isEmpty()
                        ? ("YOU: \"" + liveTranscript + "\"\n● " + activeToolLabel)
                        : ("YOU: \"" + liveTranscript + "\"\nTHINKING…"));
                liveSubTv.setTextColor(0xFFF5F2EB);
            }
            renderCueBar();
            armTurnWatchdog();
            ui.removeCallbacks(autoThinkingHeartbeatRunnable);
            if (!faceDownDnd) ui.postDelayed(autoThinkingHeartbeatRunnable, 950L);
        } else if ("speaking".equals(state)) {
            stopThinkingHeartbeat();
            boolean wasSpeaking = "speaking".equals(turnState);
            setTurnState("speaking");
            activeToolLabel = "";
            captions.beginSpeech();
            // HOME swaps its glance strip for the caption panel, STREAM its thinking box for the reply card.
            if (!wasSpeaking && ("home".equals(currentMode()) || "stream".equals(currentMode()))) {
                renderHero();
            }
            if (activePresence != null) activePresence.setState("speaking");
            if (activePlushAvatar != null) activePlushAvatar.setState("speaking");
            if (activeMuseAvatar != null) activeMuseAvatar.setState("speaking");
            if (activeJarvisCore != null) activeJarvisCore.setState("speaking");
            if (activeVis != null) activeVis.setState("speaking");
            updateCaptionBadge();
            renderCueBar();
        } else if ("done".equals(state)) {
            stopThinkingHeartbeat();
            serverTurnDone = true;
            if (!audio.isPlaying()) {
                finishSpeakingUi();
            }
        } else if ("error".equals(state)) {
            stopThinkingHeartbeat();
            setTurnState("idle");
            syncWakeWordState(); // the wake word may listen again
            serverTurnDone = false;
            captions.clear();
            renderCueBar();
            CardStore.Card errCard = new CardStore.Card(currentMode(), "Gateway Error", error, "");
            if (isSeeMode()) {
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
        if ("transcribe".equals(mode)) {
            if (transcribeOverlay != null) transcribeOverlay.appendTranscript(body);
            return;
        }
        CardStore.Card c = new CardStore.Card(mode, title, body, vaultNote, null, engine);
        boolean inTurn = "thinking".equals(turnState) || "speaking".equals(turnState);
        if (inTurn) {
            speechCard = c;
            // Captions show the card only when the voice sends no sentences of its own.
            captions.setReplyText(c.body);
        }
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
            if (interpOverlayOpen) refreshInterpOverlayContent();
        } else if ("memo".equals(mode)) {
            memoCards.add(c);
            while (memoCards.size() > CardStore.MAX_CARDS_PER_MODE) memoCards.remove(0);
            memoCardIdx = memoCards.size() - 1;
            persistCards();
            if ("life".equals(currentMode())) {
                refreshVaultNotes();
                renderHero();
            }
        } else if ("agents".equals(mode)) {
            buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
            if ("agents".equals(currentMode())) renderHero();
        } else {
            restartCaptionIdleClear();
            boolean wasSpeaking = "speaking".equals(turnState);
            askCards.add(c);
            while (askCards.size() > CardStore.MAX_CARDS_PER_MODE) askCards.remove(0);
            askCardIdx = askCards.size() - 1;
            persistCards();
            if (inTurn && !wasSpeaking) {
                stopThinkingHeartbeat();
                if (config.isSilentMode()) {
                    setTurnState("idle");
                    captions.showSilentReply(c.body);
                    if (hapticFlash != null) hapticFlash.buzzNotify(ACCENT);
                } else {
                    setTurnState("speaking");
                    captions.beginSpeech();
                }
            }
            if ("home".equals(currentMode()) || "stream".equals(currentMode())) {
                // Mid-speech the captions are already up: leave the page alone, no flash, no restart.
                if (wasSpeaking) updateCaptionBadge();
                else renderHero();
            }
        }
    }

    // Release-to-first-audio latency: the number that decides whether voice feels instant.
    private volatile long voiceReleaseAtMs = 0L;
    private volatile String voiceLatencyTurnId = null;
    volatile int lastVoiceLatencyMs = -1;

    /**
     * WebSocket thread, before the UI thread hears of this turn_state: take speech the gateway
     * starts by itself (a spoken brief, r1.speak) while the R1 is idle, so the sentence and
     * audio right behind it are captioned and played instead of dropped as a stale turn.
     */
    @Override public void onTurnStateWire(String turnId, String state) {
        if (!"speaking".equals(state) || !isGatewayStarted(turnId)) return;
        if (turnId.equals(activeTurnId) || turnId.equals(gatewaySpeechTurnId)) return;
        if (!"idle".equals(turnState) || inMuseCall || faceDownDnd
                || audio.isRecording() || audio.isPlaying()) return;
        audio.resetPlaybackClock();
        gatewaySpeechTurnId = turnId;
    }

    /** WebSocket thread, in order with the audio: file the sentence, then caption it on the UI thread. */
    @Override public void onTtsSentence(final String turnId, int index, final String text) {
        if (text == null || text.isEmpty() || !acceptsSpeech(turnId)) return;
        final int clip = audio.markIncomingSentence(index, text);
        // A replay reads one card back as a single "sentence": the captions stay on the card's
        // own formatted text (set in replayCardAudio) instead of swapping to the plain copy.
        if (turnId != null && turnId.startsWith("replay_")) return;
        ui.post(() -> {
            if (acceptsSpeech(turnId)) captions.addSentence(clip, text);
        });
    }

    @Override public void onTtsChunk(String turnId, byte[] pcm24k, int sampleRate, boolean isFinal) {
        if (!acceptsSpeech(turnId)) {
            return; // drop stale audio chunks from an interrupted turn
        }
        if (config != null && config.isSilentMode()) {
            if (isFinal) {
                ui.post(() -> {
                    if ("speaking".equals(turnState)) finishSpeakingUi();
                });
            }
            return;
        }
        String measuring = voiceLatencyTurnId;
        if (measuring != null && measuring.equals(turnId) && pcm24k != null && pcm24k.length > 0) {
            voiceLatencyTurnId = null;
            lastVoiceLatencyMs = (int) (SystemClock.elapsedRealtime() - voiceReleaseAtMs);
            ui.post(() -> {
                Log.i("R1Voice", "release-to-first-audio " + lastVoiceLatencyMs + " ms");
                if ("tools".equals(currentMode())) renderHero();
            });
        }
        audio.playPcmChunk(pcm24k, sampleRate, isFinal);
    }

    @Override public void onAgentJobs(boolean macOnline, JSONArray jobs) {
        bridgeOnline = macOnline;
        agentJobs = jobs;
        boolean changed = agentsScreen.onJobsUpdated(jobs, macOnline);
        syncEdisonMicroLife();
        renderTopTelemetry();
        if ("agents".equals(currentMode())) {
            renderCueBar();
            // A live refresh keeps its place and skips the fade-in, so a running task's log
            // updating does not make the page blink or jump back to the top.
            if (changed) {
                renderHero();
                View hero = heroSlot.getChildAt(0);
                if (hero != null) {
                    hero.animate().cancel();
                    hero.setAlpha(1f);
                }
            }
        }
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
            if ("life".equals(currentMode())) refreshVaultNotes();
            if ("life".equals(currentMode()) || "tools".equals(currentMode())) renderHero();
        }
    }

    @Override public void onOtaAvailable(int versionCode, String versionName, String sha256, String notes) {
        otaPendingVersion = versionCode;
        otaStatusMsg = "UPDATE v" + versionName + " READY";
        if ("tools".equals(currentMode())) renderHero();
    }

    // ---- Muse BLE pairing callbacks ----------------------------------------

    @Override public void onMuseStatus(boolean paired, boolean connected) {
        musePaired = paired;
        museConnected = connected;
        if ("tools".equals(currentMode()) || "home".equals(currentMode())) renderHero();
    }

    @Override public void onMuseConfig(String name, String voiceMode, String inputMode) {
        if (name != null && !name.isEmpty()) museName = name;
        if (voiceMode != null && !voiceMode.isEmpty()) museVoiceMode = voiceMode;
        if (inputMode != null && !inputMode.isEmpty()) museInputMode = inputMode;
        if ("tools".equals(currentMode())) renderHero();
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

    void reopenPendingOptionOverlay() {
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
                        if ("home".equals(currentMode()) || "stream".equals(currentMode())) renderHero();
                    }
                    @Override public void onDismissed() {
                        if ("home".equals(currentMode()) || "stream".equals(currentMode())) renderHero();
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
        if ("home".equals(currentMode()) || "tools".equals(currentMode())) renderHero();
    }

    @Override public void onMuseSideChatChanged(String sessionId) {
        museSessionId = sessionId != null ? sessionId : "";
        if ("tools".equals(currentMode()) || "home".equals(currentMode())) renderHero();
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
        if ("tools".equals(currentMode())) renderHero();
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
            if ("tools".equals(currentMode())) renderHero();
        }, 1200L);
        if ("tools".equals(currentMode())) renderHero();
    }

    @Override public void onMuseBleError(String error) {
        musePairStatus = "MUSE ERR: " + error;
        if (museBle != null) museBle.stop();
        if ("tools".equals(currentMode())) renderHero();
    }

    @Override public void onBleStatus(String status) {
        musePairStatus = status;
        if ("tools".equals(currentMode())) renderHero();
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
        lastGz = gz;

        long nowSensor = SystemClock.elapsedRealtime();
        double mag = Math.sqrt(gx * gx + gy * gy + gz * gz);

        // Lift-to-Prewarm: detect pickup impulse after >=4s stillness, debounced 15s
        if (Math.abs(mag - 9.81) < 0.7) {
            if (lastStillAccelMs == 0L) lastStillAccelMs = nowSensor;
        } else {
            if (Math.abs(mag - 9.81) > 2.6
                    && lastStillAccelMs > 0L
                    && (nowSensor - lastStillAccelMs) >= 4000L
                    && (nowSensor - lastPickupPrewarmMs) >= 15_000L) {
                lastPickupPrewarmMs = nowSensor;
                if (gateway != null && !gateway.isConnected()) {
                    gateway.prewarm();
                }
            }
            lastStillAccelMs = 0L;
        }

        if (!isResumed) return;

        if (activePresence != null) {
            activePresence.setTilt(gx, gy);
        }
        if (activePlushAvatar != null) {
            activePlushAvatar.setTilt(gx, gy);
        }
        if (activeMuseAvatar != null) {
            activeMuseAvatar.setTilt(gx, gy);
        }
        if (activeJarvisCore != null) {
            activeJarvisCore.setTilt(gx / 9.8f, gy / 9.8f);
        }
        if (activePresence != null || activePlushAvatar != null) {
            if (mag > 22.5) {
                if (nowSensor - lastShakeMs > 2400L) {
                    lastShakeMs = nowSensor;
                    if (activePresence != null) activePresence.triggerDizzy();
                    if (activePlushAvatar != null) activePlushAvatar.triggerDizzy();
                    buzz(VibrationEffect.EFFECT_TICK);
                    if (sound != null) sound.playWheelTick();
                }
            }
        }
        // Flip-over tumble physics (inspired by Muse Charm upside-down tumble!)
        if (gy < -6.2f && (activePresence != null || activePlushAvatar != null || activeMuseAvatar != null)) {
            if (nowSensor - lastFlipTumbleMs > 2800L) {
                lastFlipTumbleMs = nowSensor;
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
            if (faceDownSinceMs == 0L) faceDownSinceMs = nowSensor;
            else if (nowSensor - faceDownSinceMs > 320L) {
                faceDownSinceMs = 0L;
                buzz(VibrationEffect.EFFECT_TICK);
                audio.stopPlayback();
                captions.clear();
                setTurnState("idle");
                syncWakeWordState(); // the wake word may listen again
                if (activePresence != null) activePresence.setState("idle");
                if (activePlushAvatar != null) activePlushAvatar.setState("idle");
                if (activeJarvisCore != null) activeJarvisCore.setState("idle");
                if (activeTurnId != null) gateway.sendBargeIn(activeTurnId);
                renderCueBar();
                renderHero();
            }
        } else {
            faceDownSinceMs = 0L;
        }

        // Face-Down DND (>=1000ms) + Flip-Up Catch-Up (>=400ms)
        if (gz < -8.0f) {
            faceUpSinceMs = 0L;
            if (!faceDownDnd) {
                if (faceDownDndSinceMs == 0L) faceDownDndSinceMs = nowSensor;
                else if (nowSensor - faceDownDndSinceMs >= 1000L) {
                    faceDownDnd = true;
                    faceDownDndSinceMs = 0L;
                    stopThinkingHeartbeat();
                    buzz(VibrationEffect.EFFECT_TICK);
                    setMotorAngle(90);
                    syncWakeWordState();
                    showToastHud("DND · FACE DOWN");
                }
            }
        } else {
            faceDownDndSinceMs = 0L;
            if (faceDownDnd && gz > 4.5f) {
                if (faceUpSinceMs == 0L) faceUpSinceMs = nowSensor;
                else if (nowSensor - faceUpSinceMs >= 400L) {
                    faceDownDnd = false;
                    faceUpSinceMs = 0L;
                    buzz(VibrationEffect.EFFECT_DOUBLE_CLICK);
                    syncWakeWordState();
                    if (!missedWhileFaceDown.isEmpty()) {
                        int count = missedWhileFaceDown.size();
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < count; i++) {
                            if (i > 0) sb.append("\n");
                            sb.append("• ").append(missedWhileFaceDown.get(i));
                        }
                        missedWhileFaceDown.clear();
                        proactiveTag = "WHILE YOU WERE FOCUSED (" + count + ")";
                        proactiveMessage = sb.toString();
                        proactiveProp = MusePlush3DView.PROP_NONE;
                        lastProactiveSource = "dnd_catchup";
                        lastProactiveTitle = proactiveTag;
                        lastProactiveBody = proactiveMessage;
                        lastProactiveJobId = "";
                        lastProactiveAtMs = nowSensor;
                        askCardIdx = -1;
                        if (!"home".equals(currentMode())) {
                            switchMode(0, false, false);
                        } else {
                            renderHero();
                        }
                    }
                }
            } else {
                faceUpSinceMs = 0L;
            }
        }
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }
}
