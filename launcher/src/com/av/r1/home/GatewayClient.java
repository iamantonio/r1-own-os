package com.av.r1.home;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Manages the persistent WebSocket link to the VPS Gateway plus REST offline queue sync and OTA fetches.
 */
public final class GatewayClient {
    private static final String TAG = "R1Gateway";

    public interface Listener {
        void onConnectionChanged(boolean connected, String provider, boolean macBridgeOnline);
        void onEngineState(String activeEngine, List<String> availableEngines, String activePersona);
        void onTurnState(String turnId, String state, String transcript, String error);
        /**
         * The same turn_state, first and on the socket thread, before any audio that follows it.
         * Lets the app take speech the gateway starts by itself (a spoken brief, r1.speak) in
         * time for that speech's first sentence and sound.
         */
        default void onTurnStateWire(String turnId, String state) { }
        /**
         * The turn this device sent and is still waiting on, or null. Sent in hello so a
         * gateway that no longer has it (it restarted) answers turn_state "lost".
         * Called on the socket thread.
         */
        default String activeTurnForResume() { return null; }
        void onTurnDelta(String turnId, String delta, String fullText);
        void onTurnEmotion(String turnId, String emotion);
        void onToolStatus(String turnId, String tool, String label);
        void onTimerSet(String id, String label, int durationSec, long fireAtMs);
        void onTimerCancel(String id);
        void onProactivePush(String source, String title, String body, String emotion);
        void onR1SkillInvoke(String callId, String skill, JSONObject params);
        void onCard(String mode, String title, String body, String vaultNote, String engine);
        void onTtsChunk(String turnId, byte[] pcm24k, int sampleRate, boolean isFinal);
        void onAgentJobs(boolean macBridgeOnline, JSONArray jobs);
        void onApprovalResult(String approvalId, boolean ok, String error);
        void onOfflineQueueChanged(int remaining, String lastSyncedTitle);
        void onOtaAvailable(int versionCode, String versionName, String sha256, String notes);
        void onMuseStatus(boolean paired, boolean connected);
        void onMuseConfig(String museName, String voiceMode, String inputMode);
        void onMuseOptionPrompt(String promptId, String widgetId, String messageId,
                                String question, List<String> options, int stateVersion);
        void onMuseCmdConfirm(String confirmId, String command, String summary,
                              String risk, boolean requirePin, int timeoutMs);
        void onMuseShowImage(String mediaId, String urlPath, String caption, int durationMs);
        void onMuseAvatarUpdated(String etag, String bgColor, boolean hasStill);
        void onMuseHistoryBatch(JSONArray messages, String sessionId);
        void onMuseSideChatChanged(String sessionId);
        void onCallState(String state, String mode, String reason, String error);
        void onCallCaption(String responseId, String delta, String text, boolean isFinal);
        void onCallFlush();
        void onCallAudioDown(byte[] pcm24k);
        void onCallVideoDown(byte[] h264Unit);
        void onMuseBleReady(String bleName);
        void onMuseBleTx(String hex);
        void onMuseBlePaired(String username, String bleName);
        void onMuseBleError(String error);
        default void onThinkingAck(String turnId, String label, boolean heartbeat) { }
        /**
         * The exact text of the sentence whose audio follows. Called on the socket thread, in
         * order with onTtsChunk, so the sentence is filed before its sound arrives.
         */
        default void onTtsSentence(String turnId, int index, String text) { }
        default void onProactivePushMeta(String id, String source, String title, String body,
                                         String emotion, String prop, String jobId) {
            onProactivePush(source, title, body, emotion);
        }
        default void onHudState(JSONObject state) { }
    }

    private final Context ctx;
    /** OtaVerifier.selfTest result, computed once: "ok" or the reason. */
    private volatile String otaSigSelfTest;
    private final ConfigStore config;
    private final OfflineQueue offlineQueue;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private volatile boolean running = false;
    private volatile boolean sleeping = false;
    private volatile boolean connected = false;
    private volatile String providerName = "";
    private volatile boolean macBridgeOnline = false;
    /** Gateway announced caps:["bin_audio"] in welcome: send turn audio as binary frames. */
    private volatile boolean serverBinAudio = false;

    // Binary turn-audio frames (no base64: a third fewer bytes, no encode/decode):
    //   up   0x55 'U': [0x55][idLen u8][turn_id utf8][pcm16 16 kHz]
    //   down 0x54 'T': [0x54][idLen u8][turn_id utf8][seq u32 BE][rate u32 BE][pcm16]
    // The final TTS marker stays a JSON tts_chunk with final=true.
    static final byte FRAME_TURN_AUDIO_UP = 0x55;
    static final byte FRAME_TTS_DOWN = 0x54;
    private SimpleWebSocket ws;
    private long backoffMs = 1500L;
    private volatile long connectedAtMs = 0L;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private long lastTailscaleNudgeMs = 0L;
    private long lastPrewarmMs = 0L;

    private static final int MAX_BUFFERED_AUDIO_CHUNKS = 150;
    private static final long MAX_BUFFERED_TURN_AGE_MS = 6000L;

    private static final class PendingTurnBuffer {
        final String turnId;
        final long createdAtMs;
        final JSONObject turnStartJson;
        final List<byte[]> audioChunks = new ArrayList<>();
        byte[] pendingImageJpeg;
        boolean hasTurnEnd;
        String turnEndTextOverride;
        boolean turnEndWhisper;

        PendingTurnBuffer(String turnId, JSONObject turnStartJson) {
            this.turnId = turnId;
            this.createdAtMs = SystemClock.elapsedRealtime();
            this.turnStartJson = turnStartJson;
        }
    }

    private final Object pendingTurnLock = new Object();
    private PendingTurnBuffer pendingTurn;

    private final Runnable heartbeatRunnable = new Runnable() {
        @Override public void run() {
            if (!running || sleeping) return;
            if (isConnected()) {
                ws.sendText("{\"type\":\"ping\"}");
            }
            ui.postDelayed(this, 15_000L);
        }
    };

    private final Runnable reconnectRunnable = () -> {
        if (running && !sleeping && !connected) connectNow();
    };

    public GatewayClient(Context ctx, ConfigStore config, OfflineQueue queue, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.config = config;
        this.offlineQueue = queue;
        this.listener = listener;
    }

    public boolean isConnected() {
        return connected && ws != null && ws.isOpen();
    }

    public void start() {
        if (running) return;
        running = true;
        sleeping = false;
        registerNetworkWatcher();
        nudgeTailscaleIfNeeded();
        connectNow();
        armHeartbeat();
    }

    public void pauseForSleep() {
        if (sleeping) return;
        sleeping = true;
        ui.removeCallbacks(heartbeatRunnable);
        ui.removeCallbacks(reconnectRunnable);
        connected = false;
        SimpleWebSocket cur = ws;
        ws = null;
        if (cur != null) cur.close();
    }

    public void resumeFromSleep() {
        if (!sleeping) return;
        sleeping = false;
        backoffMs = 1500L;
        if (running) {
            nudgeTailscaleIfNeeded();
            if (!isConnected()) connectNow();
            armHeartbeat();
        }
    }

    public void reconnect() {
        ui.removeCallbacks(reconnectRunnable);
        SimpleWebSocket cur = ws;
        ws = null;
        connected = false;
        if (cur != null) cur.close();
        backoffMs = 1000L;
        if (running && !sleeping) {
            nudgeTailscaleIfNeeded();
            connectNow();
            armHeartbeat();
        }
    }

    public void prewarm() {
        if (!running) return;
        if (!sleeping && isConnected()) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastPrewarmMs < 1500L) return;
        lastPrewarmMs = now;
        if (sleeping) {
            resumeFromSleep();
        } else {
            reconnect();
        }
    }

    public void stop() {
        running = false;
        sleeping = false;
        connected = false;
        unregisterNetworkWatcher();
        ui.removeCallbacks(heartbeatRunnable);
        ui.removeCallbacks(reconnectRunnable);
        SimpleWebSocket cur = ws;
        ws = null;
        if (cur != null) cur.close();
    }

    /**
     * Nudges the Tailscale Android client to bring up tun0 whenever Wi-Fi or cellular is active
     * without a VPN transport and the configured Gateway URL uses a Tailscale 100.x address.
     */
    public void nudgeTailscaleIfNeeded() {
        try {
            String url = config.getGatewayHttpUrl();
            if (url == null || !(url.contains("100.") || url.contains(".ts.net"))) return;
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            boolean hasUplink = false;
            boolean hasVpn = false;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps == null) continue;
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        || caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    hasUplink = true;
                }
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) hasVpn = true;
            }
            if (hasUplink && !hasVpn) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastTailscaleNudgeMs >= 12_000L) {
                    lastTailscaleNudgeMs = now;
                    Log.i(TAG, "Uplink active without VPN; nudging Tailscale CONNECT_VPN");
                    Intent i = new Intent("com.tailscale.ipn.CONNECT_VPN");
                    i.setComponent(new ComponentName("com.tailscale.ipn", "com.tailscale.ipn.IPNReceiver"));
                    ctx.sendBroadcast(i);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Tailscale nudge failed: " + e.getMessage());
        }
    }

    private void registerNetworkWatcher() {
        try {
            connectivityManager = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (connectivityManager == null || networkCallback != null) return;
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    onNetworkChanged();
                }
                @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        onNetworkChanged();
                    }
                }
            };
            connectivityManager.registerNetworkCallback(req, networkCallback);
        } catch (Exception e) {
            Log.w(TAG, "registerNetworkWatcher failed: " + e.getMessage());
        }
    }

    private void unregisterNetworkWatcher() {
        try {
            if (connectivityManager != null && networkCallback != null) {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            }
        } catch (Exception ignored) { }
        networkCallback = null;
    }

    private void onNetworkChanged() {
        ui.post(() -> {
            if (!running || sleeping) return;
            nudgeTailscaleIfNeeded();
            if (!isConnected()) {
                backoffMs = 1000L;
                ui.removeCallbacks(reconnectRunnable);
                ui.postDelayed(reconnectRunnable, 350L);
            }
        });
    }

    private void connectNow() {
        if (!running || sleeping) return;
        ui.removeCallbacks(reconnectRunnable);
        String url = config.getGatewayWsUrl();
        Map<String, String> headers = new HashMap<>();
        headers.put("Authorization", "Bearer " + config.getDeviceToken());

        final SimpleWebSocket[] holder = new SimpleWebSocket[1];
        SimpleWebSocket next = new SimpleWebSocket(url, headers, new SimpleWebSocket.Listener() {
            @Override public void onOpen() {
                if (ws != holder[0] || !running || sleeping) {
                    holder[0].close();
                    return;
                }
                connectedAtMs = SystemClock.elapsedRealtime();
                connected = true;
                sendHello();
                drainOfflineQueueAsync();
            }

            @Override public void onMessage(String text) {
                if (ws != holder[0]) return;
                handleServerMessage(text);
            }

            @Override public void onBinaryMessage(byte[] data) {
                if (ws != holder[0] || data == null || data.length <= 1) return;
                byte magic = data[0];
                byte[] payload = new byte[data.length - 1];
                System.arraycopy(data, 1, payload, 0, payload.length);
                if (magic == FRAME_TTS_DOWN) {
                    handleBinaryTts(payload);
                } else if (magic == 0x41) {
                    listener.onCallAudioDown(payload);
                } else if (magic == 0x56) {
                    listener.onCallVideoDown(payload);
                }
            }

            @Override public void onClosed(String reason) {
                if (ws != holder[0]) return;
                Log.i("R1Gateway", "socket closed: " + reason);
                serverBinAudio = false; // re-learned from the next welcome
                boolean was = connected;
                connected = false;
                if (was && (SystemClock.elapsedRealtime() - connectedAtMs) >= 10_000L) {
                    backoffMs = 1500L;
                }
                if (was && !sleeping) {
                    ui.post(() -> listener.onConnectionChanged(false, providerName, false));
                }
                if (running && !sleeping) {
                    long delay = (reason != null && reason.contains(":4001:")) ? 30_000L : backoffMs;
                    backoffMs = Math.min(backoffMs * 2, 15_000L);
                    ui.removeCallbacks(reconnectRunnable);
                    ui.postDelayed(reconnectRunnable, delay);
                }
            }
        });
        holder[0] = next;
        SimpleWebSocket prev = ws;
        ws = next;
        if (prev != null) prev.close();
        next.connect();
    }

    private void armHeartbeat() {
        ui.removeCallbacks(heartbeatRunnable);
        if (running && !sleeping) {
            ui.postDelayed(heartbeatRunnable, 15_000L);
        }
    }

    private void sendHello() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "hello");
            obj.put("device_id", Build.SERIAL != null ? Build.SERIAL : "r1");
            obj.put("app_version", ConfigStore.APP_VERSION_CODE);
            JSONArray modes = new JSONArray();
            modes.put("ask").put("see").put("memo").put("agents").put("interp");
            obj.put("modes", modes);
            // push_ack: we confirm each proactive_push, so the gateway can
            // re-queue briefings that were sent into a dead connection.
            JSONArray caps = new JSONArray().put("push_ack").put("bin_tts");
            // location: answers the r1.location skill (LocationTracker).
            caps.put("location");
            // hud_v1: subscribes to Living Ambient HUD state snapshots & actions.
            caps.put("hud_v1");
            // captions: closed captions follow the voice, so the gateway may stream the
            // Gemini Live voice's transcript as turn_delta while it speaks.
            caps.put("captions");
            // ota_sig_ok: this device can verify update signatures (OtaVerifier).
            if (otaSigSelfTest == null) {
                String why = OtaVerifier.selfTest(ctx);
                otaSigSelfTest = why == null ? "ok" : why;
                if (why != null) Log.w(TAG, "OTA signature self-test: " + why);
            }
            caps.put("ok".equals(otaSigSelfTest) ? "ota_sig_ok" : "ota_sig_unverified");
            obj.put("caps", caps);
            String waitingOn = listener.activeTurnForResume();
            if (waitingOn != null && !waitingOn.isEmpty()) obj.put("active_turn", waitingOn);
            sendRaw(obj.toString());
        } catch (Exception ignored) { }
    }

    public boolean sendRequestHud() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "request_hud");
            return sendRaw(obj.toString());
        } catch (Exception e) {
            return false;
        }
    }

    public boolean sendHudAction(String action, String targetId) {
        if (action == null || action.isEmpty()) return false;
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "hud_action");
            obj.put("action", action);
            if (targetId != null && !targetId.isEmpty()) {
                obj.put("target_id", targetId);
            }
            return sendRaw(obj.toString());
        } catch (Exception e) {
            return false;
        }
    }

    public boolean sendTurnStart(String turnId, String mode, int sampleRate, boolean hasImage,
                                 String seeSubMode, String targetLang) {
        return sendTurnStart(turnId, mode, sampleRate, hasImage, seeSubMode, targetLang, false, null);
    }

    public boolean sendTurnStart(String turnId, String mode, int sampleRate, boolean hasImage,
                                 String seeSubMode, String targetLang, boolean whisper,
                                 JSONObject replyTo) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "turn_start");
            obj.put("turn_id", turnId);
            obj.put("mode", mode);
            obj.put("sample_rate", sampleRate);
            obj.put("has_image", hasImage);
            if (seeSubMode != null && !seeSubMode.isEmpty()) obj.put("see_submode", seeSubMode);
            if (targetLang != null && !targetLang.isEmpty()) obj.put("target_lang", targetLang);
            if (whisper) obj.put("whisper", true);
            if (replyTo != null) obj.put("reply_to", replyTo);
            if (!isConnected()) {
                synchronized (pendingTurnLock) {
                    pendingTurn = new PendingTurnBuffer(turnId, obj);
                }
                prewarm();
                return true;
            }
            synchronized (pendingTurnLock) {
                pendingTurn = null;
            }
            return sendRaw(obj.toString());
        } catch (Exception e) {
            return false;
        }
    }

    public boolean sendAudioChunk(String turnId, int seq, byte[] pcm, int len) {
        synchronized (pendingTurnLock) {
            if (pendingTurn != null && turnId != null && turnId.equals(pendingTurn.turnId)) {
                if (pcm != null && len > 0 && pendingTurn.audioChunks.size() < MAX_BUFFERED_AUDIO_CHUNKS) {
                    byte[] copy = new byte[len];
                    System.arraycopy(pcm, 0, copy, 0, len);
                    pendingTurn.audioChunks.add(copy);
                }
                return true;
            }
            if (!isConnected()) return false;
        }
        return sendAudioChunkLive(turnId, seq, pcm, len);
    }

    private boolean sendAudioChunkLive(String turnId, int seq, byte[] pcm, int len) {
        SimpleWebSocket s = ws;
        if (serverBinAudio && s != null && s.isOpen() && turnId != null && len > 0) {
            byte[] id = turnId.getBytes(StandardCharsets.UTF_8);
            if (id.length <= 255) {
                byte[] frame = new byte[2 + id.length + len];
                frame[0] = FRAME_TURN_AUDIO_UP;
                frame[1] = (byte) id.length;
                System.arraycopy(id, 0, frame, 2, id.length);
                System.arraycopy(pcm, 0, frame, 2 + id.length, len);
                return s.sendBinary(frame);
            }
        }
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "audio_chunk");
            obj.put("turn_id", turnId);
            obj.put("seq", seq);
            obj.put("pcm_b64", Base64.encodeToString(pcm, 0, len, Base64.NO_WRAP));
            return sendRaw(obj.toString());
        } catch (Exception e) {
            return false;
        }
    }

    public boolean sendImageFrame(String turnId, byte[] jpeg) {
        synchronized (pendingTurnLock) {
            if (pendingTurn != null && turnId != null && turnId.equals(pendingTurn.turnId)) {
                pendingTurn.pendingImageJpeg = jpeg;
                return true;
            }
            if (!isConnected()) return false;
        }
        return sendImageFrameLive(turnId, jpeg);
    }

    private boolean sendImageFrameLive(String turnId, byte[] jpeg) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "image_frame");
            obj.put("turn_id", turnId);
            obj.put("mime", "image/jpeg");
            obj.put("jpeg_b64", Base64.encodeToString(jpeg, Base64.NO_WRAP));
            return sendRaw(obj.toString());
        } catch (Exception e) {
            return false;
        }
    }

    public boolean sendTurnEnd(String turnId, String textOverride) {
        return sendTurnEnd(turnId, textOverride, false);
    }

    public boolean sendTurnEnd(String turnId, String textOverride, boolean whisper) {
        synchronized (pendingTurnLock) {
            if (pendingTurn != null && turnId != null && turnId.equals(pendingTurn.turnId)) {
                pendingTurn.hasTurnEnd = true;
                pendingTurn.turnEndTextOverride = textOverride;
                pendingTurn.turnEndWhisper = whisper;
                return true;
            }
            if (!isConnected()) return false;
        }
        return sendTurnEndLive(turnId, textOverride, whisper);
    }

    private boolean sendTurnEndLive(String turnId, String textOverride, boolean whisper) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "turn_end");
            obj.put("turn_id", turnId);
            if (textOverride != null && !textOverride.isEmpty()) {
                obj.put("text_override", textOverride);
            }
            if (whisper) obj.put("whisper", true);
            return sendRaw(obj.toString());
        } catch (Exception e) {
            return false;
        }
    }

    public void discardBufferedTurn(String turnId) {
        synchronized (pendingTurnLock) {
            if (pendingTurn != null && (turnId == null || turnId.equals(pendingTurn.turnId))) {
                pendingTurn = null;
            }
        }
    }

    public boolean hasBufferedTurn(String turnId) {
        synchronized (pendingTurnLock) {
            return pendingTurn != null && turnId != null && turnId.equals(pendingTurn.turnId);
        }
    }

    private void flushPendingTurnIfValid() {
        synchronized (pendingTurnLock) {
            PendingTurnBuffer buf = pendingTurn;
            pendingTurn = null;
            if (buf == null) return;
            if (SystemClock.elapsedRealtime() - buf.createdAtMs > MAX_BUFFERED_TURN_AGE_MS) {
                return;
            }
            sendRaw(buf.turnStartJson.toString());
            if (buf.pendingImageJpeg != null && buf.pendingImageJpeg.length > 0) {
                sendImageFrameLive(buf.turnId, buf.pendingImageJpeg);
            }
            for (int i = 0; i < buf.audioChunks.size(); i++) {
                byte[] chunk = buf.audioChunks.get(i);
                sendAudioChunkLive(buf.turnId, i, chunk, chunk.length);
            }
            if (buf.hasTurnEnd) {
                sendTurnEndLive(buf.turnId, buf.turnEndTextOverride, buf.turnEndWhisper);
            }
        }
    }

    public void sendBargeIn(String turnId) {
        discardBufferedTurn(turnId);
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "barge_in");
            obj.put("turn_id", turnId);
            sendRaw(obj.toString());
        } catch (Exception ignored) { }
    }

    public void sendRequestBrief(String reason) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "request_brief");
            if (reason != null && !reason.isEmpty()) obj.put("reason", reason);
            sendRaw(obj.toString());
        } catch (Exception ignored) { }
    }

    public boolean sendTtsReplay(String turnId, String text) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "tts_replay");
            obj.put("turn_id", turnId);
            obj.put("text", text);
            return sendRaw(obj.toString());
        } catch (Exception e) {
            return false;
        }
    }

    public void sendSessionReset() {
        sendRaw("{\"type\":\"session_reset\"}");
    }

    public void sendSetEngine(String engine) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "set_engine");
            obj.put("engine", engine);
            sendRaw(obj.toString());
        } catch (Exception ignored) { }
    }

    public void sendSetPersona(String persona) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "set_persona");
            obj.put("persona", persona);
            sendRaw(obj.toString());
        } catch (Exception ignored) { }
    }

    public void sendAgentApproval(String jobId, String approvalId, boolean approved, String pin) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "agent_approve");
            obj.put("job_id", jobId);
            obj.put("approval_id", approvalId);
            obj.put("approved", approved);
            obj.put("pin", pin != null ? pin : "");
            sendRaw(obj.toString());
        } catch (Exception ignored) { }
    }

    public void sendAgentCancel(String jobId) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "agent_cancel");
            obj.put("job_id", jobId);
            sendRaw(obj.toString());
        } catch (Exception ignored) { }
    }

    public void sendAgentRetry(String jobId) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "agent_retry");
            obj.put("job_id", jobId);
            sendRaw(obj.toString());
        } catch (Exception ignored) { }
    }

    public void sendAgentAnswer(String jobId, String questionId, String answer) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("type", "agent_answer");
            obj.put("job_id", jobId);
            obj.put("question_id", questionId);
            obj.put("answer", answer != null ? answer : "");
            sendRaw(obj.toString());
        } catch (Exception ignored) { }
    }

    public void requestAgentList() {
        sendRaw("{\"type\":\"agent_list\"}");
    }

    public void sendMuseBleStart() { sendRaw("{\"type\":\"muse_ble_start\"}"); }
    public void sendMuseBleStop() { sendRaw("{\"type\":\"muse_ble_stop\"}"); }
    public void sendMuseBleDisconnect() { sendRaw("{\"type\":\"muse_ble_disconnect\"}"); }

    public void sendMuseBleRx(String hex) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "muse_ble_rx");
            o.put("hex", hex);
            sendRaw(o.toString());
        } catch (Exception ignored) { }
    }

    public void sendMuseBleMtu(int mtu) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "muse_ble_mtu");
            o.put("mtu", mtu);
            sendRaw(o.toString());
        } catch (Exception ignored) { }
    }

    public void sendMuseConfig(String voiceMode, String inputMode) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "set_muse_config");
            if (voiceMode != null && !voiceMode.isEmpty()) o.put("voice_mode", voiceMode);
            if (inputMode != null && !inputMode.isEmpty()) o.put("input_mode", inputMode);
            sendRaw(o.toString());
        } catch (Exception ignored) { }
    }

    public void sendDeviceTelemetry(int batteryPct, boolean charging, int wifiRssi,
                                    int volumePct, String activeMode, String thermalState,
                                    int voiceLatencyMs) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "device_telemetry");
            o.put("battery_pct", batteryPct);
            o.put("charging", charging);
            o.put("wifi_rssi", wifiRssi);
            o.put("volume_pct", volumePct);
            o.put("active_mode", activeMode != null ? activeMode : "ask");
            if (thermalState != null && !thermalState.isEmpty()) o.put("thermal_state", thermalState);
            if (voiceLatencyMs >= 0) o.put("voice_latency_ms", voiceLatencyMs);
            o.put("updated_at_ms", System.currentTimeMillis());
            sendRaw(o.toString());
        } catch (Exception ignored) { }
    }

    public void sendR1SkillResult(String callId, boolean ok, JSONObject data, String error) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "r1_skill_result");
            o.put("call_id", callId != null ? callId : "");
            o.put("ok", ok);
            if (data != null) o.put("data", data);
            if (error != null && !error.isEmpty()) o.put("error", error);
            sendRaw(o.toString());
        } catch (Exception ignored) { }
    }

    public void sendMuseCmdConfirmDecision(String confirmId, boolean approved, String pin) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "muse_cmd_confirm_decision");
            o.put("confirm_id", confirmId != null ? confirmId : "");
            o.put("approved", approved);
            if (pin != null && !pin.isEmpty()) o.put("pin", pin);
            sendRaw(o.toString());
        } catch (Exception ignored) { }
    }

    public void sendMuseOptionSelect(String promptId, String widgetId, String messageId,
                                     int optionIndex, String optionText, int stateVersion) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "muse_option_select");
            o.put("prompt_id", promptId != null ? promptId : "");
            o.put("widget_id", widgetId != null ? widgetId : "");
            o.put("message_id", messageId != null ? messageId : "");
            o.put("option_index", optionIndex);
            o.put("option_text", optionText != null ? optionText : "");
            o.put("state_version", stateVersion);
            sendRaw(o.toString());
        } catch (Exception ignored) { }
    }

    public void sendMuseSideChat(boolean enabled, String replayScope) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "muse_side_chat");
            o.put("enabled", enabled);
            if (replayScope != null && !replayScope.isEmpty()) o.put("replay_scope", replayScope);
            sendRaw(o.toString());
        } catch (Exception ignored) { }
    }

    public void sendMuseHistorySync(int limit) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "muse_history_sync");
            o.put("limit", limit);
            sendRaw(o.toString());
        } catch (Exception ignored) { }
    }

    public void sendMuseAvatarRefresh() {
        sendRaw("{\"type\":\"muse_avatar_refresh\"}");
    }

    public void sendCallStart(String mode, boolean fullDuplex, String threadId) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "call_start");
            o.put("mode", "video".equals(mode) ? "video" : "voice");
            o.put("full_duplex", fullDuplex);
            if (threadId != null && !threadId.isEmpty()) o.put("thread_id", threadId);
            sendRaw(o.toString());
        } catch (Exception ignored) { }
    }

    public void sendCallBargeIn() {
        sendRaw("{\"type\":\"call_barge_in\"}");
    }

    public void sendCallHold(boolean held) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "call_hold");
            o.put("held", held);
            sendRaw(o.toString());
        } catch (Exception ignored) { }
    }

    public void sendCallHangup() {
        sendRaw("{\"type\":\"call_hangup\"}");
    }

    public void sendCallVideoFrame(byte[] jpeg) {
        if (jpeg == null || jpeg.length == 0) return;
        try {
            JSONObject o = new JSONObject();
            o.put("type", "call_video_frame");
            o.put("jpeg_b64", Base64.encodeToString(jpeg, Base64.NO_WRAP));
            sendRaw(o.toString());
        } catch (Exception ignored) { }
    }

    public void sendWakeWordTriggered() {
        sendRaw("{\"type\":\"wake_word_triggered\"}");
    }

    public boolean sendCallAudioUp(byte[] pcm24k, int len) {
        SimpleWebSocket s = ws;
        if (s == null || !s.isOpen() || pcm24k == null || len <= 0) return false;
        byte[] frame = new byte[len + 1];
        frame[0] = 0x41;
        System.arraycopy(pcm24k, 0, frame, 1, len);
        return s.sendBinary(frame);
    }

    private final java.util.LinkedHashSet<String> recentPushIds = new java.util.LinkedHashSet<>();

    /** @return false if this push id was already delivered recently. */
    private synchronized boolean rememberPush(String id) {
        if (recentPushIds.contains(id)) return false;
        recentPushIds.add(id);
        while (recentPushIds.size() > 64) {
            recentPushIds.remove(recentPushIds.iterator().next());
        }
        return true;
    }

    private void handleBinaryTts(byte[] p) {
        if (p.length < 1) return;
        int idLen = p[0] & 0xFF;
        int off = 1 + idLen;
        if (p.length < off + 8) return;
        String tid = new String(p, 1, idLen, StandardCharsets.UTF_8);
        int rate = ((p[off + 4] & 0xFF) << 24) | ((p[off + 5] & 0xFF) << 16)
                | ((p[off + 6] & 0xFF) << 8) | (p[off + 7] & 0xFF);
        byte[] pcm = new byte[p.length - off - 8];
        System.arraycopy(p, off + 8, pcm, 0, pcm.length);
        listener.onTtsChunk(tid, pcm, rate > 0 ? rate : 24000, false);
    }

    private boolean sendRaw(String text) {
        SimpleWebSocket s = ws;
        return s != null && s.isOpen() && s.sendText(text);
    }

    private void handleServerMessage(String text) {
        try {
            JSONObject obj = new JSONObject(text);
            String type = obj.optString("type", "");
            switch (type) {
                case "welcome": {
                    JSONArray serverCaps = obj.optJSONArray("caps");
                    boolean bin = false;
                    if (serverCaps != null) {
                        for (int i = 0; i < serverCaps.length(); i++) {
                            if ("bin_audio".equals(serverCaps.optString(i))) bin = true;
                        }
                    }
                    serverBinAudio = bin;
                    flushPendingTurnIfValid();
                    providerName = obj.optString("provider", "");
                    macBridgeOnline = obj.optBoolean("mac_bridge_online", false);
                    final boolean mPaired = obj.optBoolean("muse_paired", false);
                    final boolean mConn = obj.optBoolean("muse_connected", false);
                    final String mName = obj.optString("muse_name", "Muse");
                    final String mVoice = obj.optString("muse_voice_mode", "elevenlabs");
                    final String mInput = obj.optString("muse_input_mode", "stt_text");
                    final String mSessionId = obj.isNull("muse_session_id") ? "" : obj.optString("muse_session_id", "");
                    final String mAvatarEtag = obj.isNull("muse_avatar_etag") ? "" : obj.optString("muse_avatar_etag", "");
                    final String mAvatarBg = obj.isNull("muse_avatar_bg") ? "" : obj.optString("muse_avatar_bg", "");
                    final String activeEng = obj.optString("active_engine", "auto");
                    final String activePers = obj.optString("active_persona", "crisp");
                    final List<String> availEng = new ArrayList<>();
                    JSONArray engArr = obj.optJSONArray("available_engines");
                    if (engArr != null) {
                        for (int i = 0; i < engArr.length(); i++) {
                            String e = engArr.optString(i, "");
                            if (!e.isEmpty()) availEng.add(e);
                        }
                    }
                    if (availEng.isEmpty()) availEng.add("gemini");
                    ui.post(() -> {
                        listener.onConnectionChanged(true, providerName, macBridgeOnline);
                        listener.onEngineState(activeEng, availEng, activePers);
                        listener.onMuseStatus(mPaired, mConn);
                        listener.onMuseConfig(mName, mVoice, mInput);
                        listener.onMuseSideChatChanged(mSessionId);
                        if (!mAvatarEtag.isEmpty()) {
                            listener.onMuseAvatarUpdated(mAvatarEtag, mAvatarBg, true);
                        }
                    });
                    JSONObject ota = obj.optJSONObject("latest_ota");
                    if (ota != null) {
                        int vc = ota.optInt("versionCode", 0);
                        if (vc > ConfigStore.APP_VERSION_CODE) {
                            String vn = ota.optString("versionName", String.valueOf(vc));
                            String sha = ota.optString("sha256", "");
                            String notes = ota.optString("notes", "");
                            ui.post(() -> listener.onOtaAvailable(vc, vn, sha, notes));
                        }
                    }
                    break;
                }
                case "hud_state": {
                    ui.post(() -> listener.onHudState(obj));
                    break;
                }
                case "turn_state": {
                    String tid = obj.optString("turn_id", "");
                    String st = obj.optString("state", "");
                    String tr = obj.optString("transcript", "");
                    String er = obj.optString("error", "");
                    listener.onTurnStateWire(tid, st);
                    ui.post(() -> listener.onTurnState(tid, st, tr, er));
                    break;
                }
                case "turn_delta": {
                    String tid = obj.optString("turn_id", "");
                    String d = obj.optString("delta", "");
                    String ft = obj.optString("full_text", "");
                    ui.post(() -> listener.onTurnDelta(tid, d, ft));
                    break;
                }
                case "tool_status": {
                    String tid = obj.optString("turn_id", "");
                    String tool = obj.optString("tool", "");
                    String label = obj.optString("label", "WORKING…");
                    ui.post(() -> listener.onToolStatus(tid, tool, label));
                    break;
                }
                case "turn_emotion": {
                    String tid = obj.optString("turn_id", "");
                    String emo = obj.optString("emotion", "neutral");
                    ui.post(() -> listener.onTurnEmotion(tid, emo));
                    break;
                }
                case "thinking_ack": {
                    String tid = obj.optString("turn_id", "");
                    String label = obj.optString("label", "");
                    boolean heartbeat = obj.optBoolean("heartbeat", false);
                    ui.post(() -> listener.onThinkingAck(tid, label, heartbeat));
                    break;
                }
                case "tts_sentence": {
                    String tid = obj.optString("turn_id", "");
                    int idx = obj.optInt("index", 0);
                    String txt = obj.optString("text", "");
                    listener.onTtsSentence(tid, idx, txt);
                    break;
                }
                case "proactive_push": {
                    String pushId = obj.optString("id", "");
                    if (!pushId.isEmpty()) {
                        try {
                            JSONObject ack = new JSONObject();
                            ack.put("type", "push_ack");
                            ack.put("id", pushId);
                            sendRaw(ack.toString());
                        } catch (Exception ignored) { }
                        // The gateway re-sends a push whose ack was lost with a dropped
                        // connection; acknowledge it again but show it only once.
                        if (!rememberPush(pushId)) break;
                    }
                    String src = obj.optString("source", "Muse");
                    String title = obj.optString("title", src);
                    String body = obj.optString("body", "");
                    String emo = obj.optString("emotion", "curious");
                    String prop = obj.optString("prop", "");
                    String jobId = obj.optString("job_id", "");
                    ui.post(() -> listener.onProactivePushMeta(pushId, src, title, body, emo, prop, jobId));
                    break;
                }
                case "r1_skill_invoke": {
                    String callId = obj.optString("call_id", "");
                    String skill = obj.optString("skill", "");
                    JSONObject params = obj.optJSONObject("params");
                    if (params == null) params = new JSONObject();
                    final JSONObject fParams = params;
                    ui.post(() -> listener.onR1SkillInvoke(callId, skill, fParams));
                    break;
                }
                case "muse_option_prompt": {
                    JSONObject p = obj.optJSONObject("prompt");
                    if (p == null) p = obj;
                    final String pid = p.optString("prompt_id", p.optString("widget_id", ""));
                    final String wid = p.optString("widget_id", "");
                    final String mid = p.optString("message_id", "");
                    final String q = p.optString("question", "");
                    final int sv = p.optInt("state_version", 0);
                    final List<String> opts = new ArrayList<>();
                    JSONArray arr = p.optJSONArray("options");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            String s = arr.optString(i, "");
                            if (!s.isEmpty()) opts.add(s);
                        }
                    }
                    ui.post(() -> listener.onMuseOptionPrompt(pid, wid, mid, q, opts, sv));
                    break;
                }
                case "muse_cmd_confirm": {
                    JSONObject p = obj.optJSONObject("prompt");
                    if (p == null) p = obj;
                    final String cid = p.optString("confirm_id", "");
                    final String cmd = p.optString("command", "");
                    final String summary = p.optString("summary", "");
                    final String detail = p.optString("detail", "");
                    // Show what is being approved, not only the policy label.
                    final String sum = detail.isEmpty() || detail.equals(summary)
                            ? summary : summary + "\n\n" + detail;
                    final String risk = p.optString("risk", "confirm");
                    final boolean reqPin = p.optBoolean("require_pin", false);
                    final int timeout = p.optInt("timeout_ms", 25_000);
                    ui.post(() -> listener.onMuseCmdConfirm(cid, cmd, sum, risk, reqPin, timeout));
                    break;
                }
                case "muse_show_image": {
                    final String mediaId = obj.optString("id", obj.optString("media_id", ""));
                    final String urlPath = obj.optString("url", "");
                    final String cap = obj.optString("caption", "");
                    final int durMs = obj.optInt("duration_ms", 12_000);
                    ui.post(() -> listener.onMuseShowImage(mediaId, urlPath, cap, durMs));
                    break;
                }
                case "muse_avatar_updated": {
                    final String etag = obj.optString("etag", "");
                    final String bg = obj.optString("bg_hex", obj.optString("bg_color", ""));
                    final boolean hasStill = obj.optBoolean("has_still", !etag.isEmpty());
                    ui.post(() -> listener.onMuseAvatarUpdated(etag, bg, hasStill));
                    break;
                }
                case "muse_history_batch": {
                    JSONArray msgs = obj.optJSONArray("messages");
                    if (msgs == null) msgs = new JSONArray();
                    final JSONArray fMsgs = msgs;
                    final String sid = obj.optString("session_id", "");
                    ui.post(() -> listener.onMuseHistoryBatch(fMsgs, sid));
                    break;
                }
                case "muse_side_chat_changed": {
                    final String sid = obj.optString("session_id", "");
                    ui.post(() -> listener.onMuseSideChatChanged(sid));
                    break;
                }
                case "call_state": {
                    final String st = obj.optString("state", "ended");
                    final String m = obj.optString("mode", "voice");
                    final String reason = obj.optString("reason", "");
                    final String err = obj.optString("error", "");
                    ui.post(() -> listener.onCallState(st, m, reason, err));
                    break;
                }
                case "call_caption": {
                    final String rid = obj.optString("response_id", "");
                    final String d = obj.optString("delta", "");
                    final String txt = obj.optString("text", "");
                    final boolean fin = obj.optBoolean("final", false);
                    ui.post(() -> listener.onCallCaption(rid, d, txt, fin));
                    break;
                }
                case "call_flush": {
                    ui.post(listener::onCallFlush);
                    break;
                }
                case "timer_set": {
                    String id = obj.optString("id", "");
                    String label = obj.optString("label", "Timer");
                    int dur = obj.optInt("duration_sec", 0);
                    long fireAt = obj.optLong("fire_at_ms", System.currentTimeMillis() + dur * 1000L);
                    ui.post(() -> listener.onTimerSet(id, label, dur, fireAt));
                    break;
                }
                case "timer_cancel": {
                    String id = obj.optString("id", "");
                    ui.post(() -> listener.onTimerCancel(id));
                    break;
                }
                case "card": {
                    String mode = obj.optString("mode", "ask");
                    String title = obj.optString("title", "");
                    String body = obj.optString("body", "");
                    JSONObject meta = obj.optJSONObject("meta");
                    String note = meta != null ? meta.optString("vault_note", "") : "";
                    String engine = meta != null ? meta.optString("engine", "") : "";
                    ui.post(() -> listener.onCard(mode, title, body, note, engine));
                    break;
                }
                case "tts_chunk": {
                    String tid = obj.optString("turn_id", "");
                    String b64 = obj.optString("pcm_b64", "");
                    int sr = obj.optInt("sample_rate", 24000);
                    boolean fin = obj.optBoolean("final", false);
                    byte[] pcm = b64.isEmpty() ? new byte[0] : Base64.decode(b64, Base64.DEFAULT);
                    // Deliver audio directly on background thread or AudioTrack queue
                    listener.onTtsChunk(tid, pcm, sr, fin);
                    break;
                }
                case "agent_update": {
                    macBridgeOnline = obj.optBoolean("mac_bridge_online", false);
                    JSONArray jobs = obj.optJSONArray("jobs");
                    if (jobs == null) jobs = new JSONArray();
                    final JSONArray finalJobs = jobs;
                    final boolean br = macBridgeOnline;
                    ui.post(() -> listener.onAgentJobs(br, finalJobs));
                    break;
                }
                case "approval_result": {
                    String aid = obj.optString("approval_id", "");
                    boolean ok = obj.optBoolean("ok", false);
                    String err = obj.optString("error", "");
                    ui.post(() -> listener.onApprovalResult(aid, ok, err));
                    break;
                }
                case "muse_ble_ready": {
                    String bn = obj.optString("ble_name", "");
                    ui.post(() -> listener.onMuseBleReady(bn));
                    break;
                }
                case "muse_ble_tx": {
                    String hx = obj.optString("hex", "");
                    ui.post(() -> listener.onMuseBleTx(hx));
                    break;
                }
                case "muse_ble_paired": {
                    String u = obj.optString("username", "");
                    String bn = obj.optString("ble_name", "");
                    ui.post(() -> listener.onMuseBlePaired(u, bn));
                    break;
                }
                case "muse_ble_error": {
                    String er = obj.optString("error", "error");
                    ui.post(() -> listener.onMuseBleError(er));
                    break;
                }
                default:
                    break;
            }
        } catch (Exception e) {
            Log.w(TAG, "parse error: " + e.getMessage());
        }
    }

    // ---- Offline Queue REST Sync -------------------------------------------

    public void drainOfflineQueueAsync() {
        Thread t = new Thread(() -> {
            List<OfflineQueue.CaptureItem> items = offlineQueue.list();
            if (items.isEmpty()) return;
            String lastTitle = "";
            for (OfflineQueue.CaptureItem item : items) {
                try {
                    HttpURLConnection conn = (HttpURLConnection) new URL(
                            config.getGatewayHttpUrl() + "/api/offline/capture").openConnection();
                    conn.setRequestMethod("POST");
                    conn.setConnectTimeout(5000);
                    conn.setReadTimeout(20000);
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Authorization", "Bearer " + config.getDeviceToken());
                    conn.setRequestProperty("Content-Type", "application/json");
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(item.jsonPayload.getBytes(StandardCharsets.UTF_8));
                    }
                    int code = conn.getResponseCode();
                    if (code == 200) {
                        String resp = readStream(conn.getInputStream());
                        JSONObject j = new JSONObject(resp);
                        if (j.optBoolean("ok", false)
                                && item.sha256.equalsIgnoreCase(j.optString("sha256", ""))) {
                            offlineQueue.deleteVerified(item);
                            lastTitle = j.optString("title", "Synced capture");
                        }
                    }
                    conn.disconnect();
                } catch (Exception e) {
                    Log.w(TAG, "offline sync paused: " + e.getMessage());
                    break;
                }
            }
            final int left = offlineQueue.count();
            final String lt = lastTitle;
            ui.post(() -> listener.onOfflineQueueChanged(left, lt));
        }, "r1-offline-sync");
        t.setDaemon(true);
        t.start();
    }

    public interface JsonCallback {
        void onResult(JSONObject json, String error);
    }

    /** GET a gateway JSON endpoint with the device token; the callback runs on the UI thread. */
    public void fetchJsonAsync(String path, JsonCallback cb) {
        Thread t = new Thread(() -> {
            JSONObject out = null;
            String err = null;
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(config.getGatewayHttpUrl() + path).openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("Authorization", "Bearer " + config.getDeviceToken());
                int code = conn.getResponseCode();
                InputStream in = code < 400 ? conn.getInputStream() : conn.getErrorStream();
                StringBuilder sb = new StringBuilder();
                if (in != null) {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) sb.append(line);
                    }
                }
                conn.disconnect();
                if (code >= 400) err = "HTTP " + code;
                else out = new JSONObject(sb.toString());
            } catch (Exception e) {
                err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            }
            final JSONObject fo = out;
            final String fe = err;
            ui.post(() -> cb.onResult(fo, fe));
        }, "r1-fetch-json");
        t.setDaemon(true);
        t.start();
    }

    public interface VoicesCallback {
        void onVoices(boolean ok, String currentId, JSONArray voices, String error);
    }

    public interface VoiceSelectCallback {
        void onSelected(boolean ok, String error);
    }

    public void fetchVoicesAsync(VoicesCallback cb) {
        Thread t = new Thread(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(
                        config.getGatewayHttpUrl() + "/api/voices").openConnection();
                conn.setRequestProperty("Authorization", "Bearer " + config.getDeviceToken());
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(12000);
                int code = conn.getResponseCode();
                if (code != 200) {
                    ui.post(() -> cb.onVoices(false, "", null, "HTTP " + code));
                    return;
                }
                JSONObject j = new JSONObject(readStream(conn.getInputStream()));
                conn.disconnect();
                String cur = j.optString("current_id", "");
                JSONArray arr = j.optJSONArray("voices");
                ui.post(() -> cb.onVoices(true, cur, arr != null ? arr : new JSONArray(), ""));
            } catch (Exception e) {
                ui.post(() -> cb.onVoices(false, "", null, e.getMessage()));
            }
        }, "r1-voices");
        t.setDaemon(true);
        t.start();
    }

    public void selectVoiceAsync(String voiceId, VoiceSelectCallback cb) {
        Thread t = new Thread(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(
                        config.getGatewayHttpUrl() + "/api/voices/select").openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(10000);
                conn.setRequestProperty("Authorization", "Bearer " + config.getDeviceToken());
                conn.setRequestProperty("Content-Type", "application/json");
                JSONObject body = new JSONObject();
                body.put("voice_id", voiceId);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
                int code = conn.getResponseCode();
                conn.disconnect();
                ui.post(() -> cb.onSelected(code == 200, code == 200 ? "" : "HTTP " + code));
            } catch (Exception e) {
                ui.post(() -> cb.onSelected(false, e.getMessage()));
            }
        }, "r1-voice-set");
        t.setDaemon(true);
        t.start();
    }

    public interface VaultNotesCallback {
        void onNotes(boolean ok, JSONArray notes, String error);
    }

    public interface VaultNoteCallback {
        void onNote(boolean ok, JSONObject note, String error);
    }

    public void fetchVaultNotesAsync(String folder, VaultNotesCallback cb) {
        Thread t = new Thread(() -> {
            try {
                String f = (folder == null || folder.isEmpty() || "all".equals(folder)) ? "" : ("?folder=" + folder + "&limit=20");
                if (f.isEmpty()) f = "?limit=20";
                HttpURLConnection conn = (HttpURLConnection) new URL(
                        config.getGatewayHttpUrl() + "/api/vault/recent" + f).openConnection();
                conn.setRequestProperty("Authorization", "Bearer " + config.getDeviceToken());
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(12000);
                int code = conn.getResponseCode();
                if (code != 200) {
                    conn.disconnect();
                    ui.post(() -> cb.onNotes(false, null, "HTTP " + code));
                    return;
                }
                JSONObject j = new JSONObject(readStream(conn.getInputStream()));
                conn.disconnect();
                JSONArray arr = j.optJSONArray("notes");
                ui.post(() -> cb.onNotes(true, arr != null ? arr : new JSONArray(), ""));
            } catch (Exception e) {
                ui.post(() -> cb.onNotes(false, null, e.getMessage()));
            }
        }, "r1-vault-list");
        t.setDaemon(true);
        t.start();
    }

    public void toggleChecklistItemAsync(String noteId, int lineIndex, VaultNoteCallback cb) {
        Thread t = new Thread(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(
                        config.getGatewayHttpUrl() + "/api/vault/checklist/toggle").openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(10000);
                conn.setRequestProperty("Authorization", "Bearer " + config.getDeviceToken());
                conn.setRequestProperty("Content-Type", "application/json");
                JSONObject body = new JSONObject();
                body.put("note_id", noteId);
                body.put("line_index", lineIndex);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
                int code = conn.getResponseCode();
                if (code != 200) {
                    conn.disconnect();
                    ui.post(() -> cb.onNote(false, null, "HTTP " + code));
                    return;
                }
                JSONObject j = new JSONObject(readStream(conn.getInputStream()));
                conn.disconnect();
                ui.post(() -> cb.onNote(true, j.optJSONObject("note"), ""));
            } catch (Exception e) {
                ui.post(() -> cb.onNote(false, null, e.getMessage()));
            }
        }, "r1-vault-toggle");
        t.setDaemon(true);
        t.start();
    }

    public void generateDailyDigestAsync(VaultNoteCallback cb) {
        Thread t = new Thread(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(
                        config.getGatewayHttpUrl() + "/api/vault/digest").openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(25000);
                conn.setRequestProperty("Authorization", "Bearer " + config.getDeviceToken());
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write("{}".getBytes(StandardCharsets.UTF_8));
                }
                int code = conn.getResponseCode();
                if (code != 200) {
                    conn.disconnect();
                    ui.post(() -> cb.onNote(false, null, "HTTP " + code));
                    return;
                }
                JSONObject j = new JSONObject(readStream(conn.getInputStream()));
                conn.disconnect();
                ui.post(() -> cb.onNote(true, j.optJSONObject("note"), ""));
            } catch (Exception e) {
                ui.post(() -> cb.onNote(false, null, e.getMessage()));
            }
        }, "r1-vault-digest");
        t.setDaemon(true);
        t.start();
    }

    // ---- OTA Check + Download ----------------------------------------------

    public interface OtaCallback {
        void onResult(boolean updateFound, String message, String localApkPath, String sha256);
    }

    public void checkAndDownloadOtaAsync(OtaCallback cb) {
        Thread t = new Thread(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(
                        config.getGatewayHttpUrl() + "/api/ota/latest.json").openConnection();
                conn.setRequestProperty("Authorization", "Bearer " + config.getDeviceToken());
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(10000);
                int code = conn.getResponseCode();
                if (code == 404) {
                    ui.post(() -> cb.onResult(false, "No OTA published on Gateway yet.", null, null));
                    return;
                }
                if (code != 200) {
                    ui.post(() -> cb.onResult(false, "OTA check HTTP " + code, null, null));
                    return;
                }
                JSONObject m = new JSONObject(readStream(conn.getInputStream()));
                conn.disconnect();
                int remoteVer = m.optInt("versionCode", 0);
                String remoteName = m.optString("versionName", "?");
                String sha = m.optString("sha256", "");
                if (remoteVer <= ConfigStore.APP_VERSION_CODE) {
                    ui.post(() -> cb.onResult(false, "Up to date (v" + ConfigStore.APP_VERSION_NAME + ")", null, null));
                    return;
                }

                // Download APK into private cache dir for r1-hw-daemon verification & install
                File apkFile = new File(ctx.getCacheDir(), "update_" + remoteVer + ".apk");
                HttpURLConnection dl = (HttpURLConnection) new URL(
                        config.getGatewayHttpUrl() + "/api/ota/home.apk").openConnection();
                dl.setRequestProperty("Authorization", "Bearer " + config.getDeviceToken());
                dl.setConnectTimeout(5000);
                dl.setReadTimeout(30000);
                int dlCode = dl.getResponseCode();
                if (dlCode != 200) {
                    ui.post(() -> cb.onResult(false, "APK download failed: HTTP " + dlCode, null, null));
                    return;
                }
                try (InputStream is = dl.getInputStream(); FileOutputStream fos = new FileOutputStream(apkFile)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) > 0) fos.write(buf, 0, n);
                }
                dl.disconnect();
                // Same package, advertised version, same signing key: a compromised
                // gateway can't get a foreign APK installed by the root daemon.
                String rejected = OtaVerifier.check(ctx, apkFile, sha, remoteVer);
                if (rejected != null) {
                    apkFile.delete();
                    Log.w(TAG, "OTA rejected: " + rejected);
                    ui.post(() -> cb.onResult(false, "Update rejected: " + rejected, null, null));
                    return;
                }
                ui.post(() -> cb.onResult(true, "Downloaded v" + remoteName + "; installing…",
                        apkFile.getAbsolutePath(), sha));
            } catch (Exception e) {
                ui.post(() -> cb.onResult(false, "OTA error: " + e.getMessage(), null, null));
            }
        }, "r1-ota");
        t.setDaemon(true);
        t.start();
    }

    private static String readStream(InputStream is) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }
}
