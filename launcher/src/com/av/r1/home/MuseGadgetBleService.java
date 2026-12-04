package com.av.r1.home;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Direct off-Wi-Fi Meta Muse Gadget BLE peripheral (`protocols/mgcommands.h`):
 * - Service MG_SERVICE_UUID (`65E6635D-...`) with Control (`732CE4AB-...`) and Data (`5B84AFDF-...`)
 * - Standard Battery Service (`0x180F`), Device Information (`0x180A`), and Nordic UART (`6E400001-...`)
 * - Gadget Setup v2 manufacturer data (`0xFFFF`: [0x02] unpaired / [0x03] paired)
 * - Token Proof (`0x22`), Session Seal v1 (`0x89`), Framed Data (`0x08 0x1e`),
 *   Live Subtitles (`0x87`), Haptics (`0x1e`), BLE Video (`0x84`) + Touch-back (`0x86`),
 *   Stream Audio (`0x1d`), and Offline Clip Queue storage.
 */
public final class MuseGadgetBleService {
    private static final String TAG = "MuseGadgetBle";

    public static final UUID MG_SERVICE_UUID = UUID.fromString("65E6635D-174A-4AF0-805E-D1EDED7C2A63");
    public static final UUID MG_CONTROL_UUID = UUID.fromString("732CE4AB-9F36-4F11-9147-0BAC4FCE97C4");
    public static final UUID MG_DATA_UUID    = UUID.fromString("5B84AFDF-3B31-4FEF-89E6-514A4A97ABB3");

    public static final UUID BAS_SERVICE_UUID = UUID.fromString("0000180F-0000-1000-8000-00805F9B34FB");
    public static final UUID BAS_LEVEL_UUID   = UUID.fromString("00002A19-0000-1000-8000-00805F9B34FB");
    public static final UUID DIS_SERVICE_UUID = UUID.fromString("0000180A-0000-1000-8000-00805F9B34FB");
    public static final UUID DIS_MODEL_UUID   = UUID.fromString("00002A24-0000-1000-8000-00805F9B34FB");
    public static final UUID DIS_FW_UUID      = UUID.fromString("00002A26-0000-1000-8000-00805F9B34FB");
    public static final UUID DIS_MFG_UUID     = UUID.fromString("00002A29-0000-1000-8000-00805F9B34FB");

    public static final UUID NUS_SERVICE_UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E");
    public static final UUID NUS_RX_UUID      = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E");
    public static final UUID NUS_TX_UUID      = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E");
    private static final UUID CCCD_UUID       = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB");

    public interface Listener {
        void onDirectBleStatus(String status);
        void onDirectBleSubtitle(String revealedText);
        void onDirectBleHaptic(MgProtocolCodec.HapticPlayRequest req);
        void onDirectBleAudioDown(byte[] pcmBytes, int dataType);
        void onDirectBleVideoStart(String mime, int width, int height);
        void onDirectBleVideoFrame(byte[] accessUnit, int frameNum, boolean keyframe);
        void onDirectBleVideoStop();
        void onDirectBleAssistantState(int stateCode);
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SecureRandom rng = new SecureRandom();
    private final ConcurrentLinkedQueue<NotifyItem> txQueue = new ConcurrentLinkedQueue<>();
    private final MgProtocolCodec.SubtitleRevealEngine subtitles = new MgProtocolCodec.SubtitleRevealEngine();
    private final ByteArrayOutputStream videoFrameBuf = new ByteArrayOutputStream();
    private final File offlineClipsDir;

    private static final class NotifyItem {
        final BluetoothGattCharacteristic ch;
        final byte[] data;
        NotifyItem(BluetoothGattCharacteristic ch, byte[] data) {
            this.ch = ch;
            this.data = data;
        }
    }

    private BluetoothManager manager;
    private BluetoothGattServer server;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothGattCharacteristic controlChar;
    private BluetoothGattCharacteristic dataChar;
    private BluetoothGattCharacteristic basChar;
    private BluetoothDevice peer;

    private volatile boolean running = false;
    private volatile boolean notifying = false;
    private volatile boolean pairedFlag = true;
    private volatile int batteryPct = 100;
    private volatile boolean proofMatched = false;
    private volatile boolean framedDataMode = false;
    private volatile int activeDataType = MgProtocolCodec.DATA_TYPE_VIDEO_H264;
    private volatile boolean videoStreamOpen = false;
    private volatile int videoCodecType = MgProtocolCodec.DATA_TYPE_VIDEO_H264;
    private volatile long videoReceivedBytes = 0L;
    private volatile boolean audioStreamOpen = false;
    private volatile int audioCodecType = MgProtocolCodec.DATA_TYPE_LC3;
    private volatile long audioReceivedBytes = 0L;
    private volatile int expectedVideoLen = -1;
    private volatile int currentVideoFrameNum = 0;
    private volatile boolean currentVideoKeyframe = false;

    private byte[] proofKeyK;
    private String nodeId = "homelink-r1";
    private byte[] lastClientNonce;
    private byte[] lastDeviceNonce;
    private MgProtocolCodec.SealKeys activeSealKeys;
    private long sealTxCounter = 0L;

    public MuseGadgetBleService(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
        this.offlineClipsDir = new File(this.ctx.getFilesDir(), "ble_clips");
        this.offlineClipsDir.mkdirs();
    }

    public boolean isRunning() {
        return running;
    }

    public void setBatteryPercent(int pct) {
        this.batteryPct = Math.max(0, Math.min(100, pct));
        if (basChar != null) {
            basChar.setValue(new byte[]{(byte) this.batteryPct});
        }
    }

    public void configureProofCredentials(String accessToken, String nodeId, boolean isPaired) {
        this.pairedFlag = isPaired;
        if (nodeId != null && !nodeId.isEmpty()) this.nodeId = nodeId;
        if (accessToken != null && !accessToken.isEmpty()) {
            this.proofKeyK = MgProtocolCodec.deriveProofKey(accessToken, this.nodeId);
        }
    }

    public boolean hasPermissions() {
        return ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
                && ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    public synchronized boolean start(String advName) {
        stop();
        if (!hasPermissions()) {
            postStatus("BLE PERMISSIONS NEEDED");
            return false;
        }
        try {
            manager = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = manager != null ? manager.getAdapter() : null;
            if (adapter == null || !adapter.isEnabled()) {
                postStatus("BLUETOOTH OFF");
                return false;
            }
            advertiser = adapter.getBluetoothLeAdvertiser();
            if (advertiser == null) {
                postStatus("BLE ADV UNAVAILABLE");
                return false;
            }
            if (advName != null && !advName.isEmpty()) {
                try { adapter.setName(advName); } catch (Exception ignored) { }
            }

            server = manager.openGattServer(ctx, gattCallback);
            if (server == null) {
                postStatus("GATT OPEN FAILED");
                return false;
            }

            // 1. Primary Muse Gadget Service (`65E6635D-...`)
            BluetoothGattService mgSvc = new BluetoothGattService(
                    MG_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            controlChar = new BluetoothGattCharacteristic(
                    MG_CONTROL_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE
                            | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
                            | BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                    BluetoothGattCharacteristic.PERMISSION_WRITE);
            controlChar.addDescriptor(new BluetoothGattDescriptor(
                    CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));

            dataChar = new BluetoothGattCharacteristic(
                    MG_DATA_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
                            | BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                    BluetoothGattCharacteristic.PERMISSION_WRITE);
            dataChar.addDescriptor(new BluetoothGattDescriptor(
                    CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));

            mgSvc.addCharacteristic(controlChar);
            mgSvc.addCharacteristic(dataChar);

            // 2. Standard Battery Service (0x180F)
            BluetoothGattService basSvc = new BluetoothGattService(
                    BAS_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            basChar = new BluetoothGattCharacteristic(
                    BAS_LEVEL_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ | BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                    BluetoothGattCharacteristic.PERMISSION_READ);
            basChar.setValue(new byte[]{(byte) batteryPct});
            basChar.addDescriptor(new BluetoothGattDescriptor(
                    CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));
            basSvc.addCharacteristic(basChar);

            // 3. Standard Device Information Service (0x180A)
            BluetoothGattService disSvc = new BluetoothGattService(
                    DIS_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            BluetoothGattCharacteristic modelC = new BluetoothGattCharacteristic(
                    DIS_MODEL_UUID, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ);
            modelC.setValue("Rabbit R1".getBytes(StandardCharsets.UTF_8));
            BluetoothGattCharacteristic fwC = new BluetoothGattCharacteristic(
                    DIS_FW_UUID, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ);
            fwC.setValue(ConfigStore.APP_VERSION_NAME.getBytes(StandardCharsets.UTF_8));
            BluetoothGattCharacteristic mfgC = new BluetoothGattCharacteristic(
                    DIS_MFG_UUID, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ);
            mfgC.setValue("Open R1".getBytes(StandardCharsets.UTF_8));
            disSvc.addCharacteristic(modelC);
            disSvc.addCharacteristic(fwC);
            disSvc.addCharacteristic(mfgC);

            // 4. Nordic UART Service (6E400001-...) for Gadget Setup v2 compatibility
            BluetoothGattService nusSvc = new BluetoothGattService(
                    NUS_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            BluetoothGattCharacteristic nusRx = new BluetoothGattCharacteristic(
                    NUS_RX_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE);
            BluetoothGattCharacteristic nusTx = new BluetoothGattCharacteristic(
                    NUS_TX_UUID,
                    BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                    BluetoothGattCharacteristic.PERMISSION_READ);
            nusTx.addDescriptor(new BluetoothGattDescriptor(
                    CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));
            nusSvc.addCharacteristic(nusRx);
            nusSvc.addCharacteristic(nusTx);

            running = true;
            server.addService(mgSvc);
            ui.postDelayed(() -> { if (running && server != null) server.addService(basSvc); }, 120L);
            ui.postDelayed(() -> { if (running && server != null) server.addService(disSvc); }, 240L);
            ui.postDelayed(() -> { if (running && server != null) server.addService(nusSvc); }, 360L);
            ui.postDelayed(this::startAdvertising, 520L);

            postStatus("DIRECT BLE READY");
            return true;
        } catch (SecurityException se) {
            stop();
            postStatus("BLE PERMISSION DENIED");
            return false;
        } catch (Exception e) {
            stop();
            postStatus("DIRECT BLE ERR: " + e.getMessage());
            return false;
        }
    }

    private synchronized void startAdvertising() {
        if (!running || advertiser == null) return;
        try {
            AdvertiseSettings settings = new AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setConnectable(true)
                    .setTimeout(0)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                    .build();
            // Gadget Setup v2 manufacturer flags: 0x02 unpaired, 0x03 paired
            byte[] mfgFlags = new byte[]{(byte) (pairedFlag ? 0x03 : 0x02)};
            AdvertiseData adv = new AdvertiseData.Builder()
                    .addServiceUuid(new ParcelUuid(MG_SERVICE_UUID))
                    .addManufacturerData(0xFFFF, mfgFlags)
                    .setIncludeDeviceName(false)
                    .build();
            AdvertiseData scan = new AdvertiseData.Builder()
                    .setIncludeDeviceName(true)
                    .build();
            advertiser.startAdvertising(settings, adv, scan, advCallback);
        } catch (Exception e) {
            postStatus("DIRECT BLE ADV ERR: " + e.getMessage());
        }
    }

    public synchronized void stop() {
        running = false;
        notifying = false;
        proofMatched = false;
        framedDataMode = false;
        videoStreamOpen = false;
        audioStreamOpen = false;
        txQueue.clear();
        try { if (advertiser != null) advertiser.stopAdvertising(advCallback); } catch (Exception ignored) { }
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        advertiser = null;
        server = null;
        peer = null;
    }

    /** Send a touch-back event (`mg_command_ui_input`, 0x86) to the phone during Mirror / BLE Video. */
    public void sendTouchInput(int action, int touchId, int x, int y) {
        if (!running || peer == null || controlChar == null) return;
        byte[] pkt = new byte[8];
        pkt[0] = (byte) MgProtocolCodec.CMD_UI_INPUT;
        pkt[1] = (byte) (action & 0xFF);
        pkt[2] = (byte) (touchId & 0xFF);
        pkt[3] = (byte) (x & 0xFF);
        pkt[4] = (byte) ((x >> 8) & 0xFF);
        pkt[5] = (byte) (y & 0xFF);
        pkt[6] = (byte) ((y >> 8) & 0xFF);
        pkt[7] = 0x00;
        enqueueNotify(controlChar, pkt);
    }

    /** Notify a push-to-talk gesture ([gesture, button_down|button_up]) to the connected Muse phone. */
    public void sendGesture(boolean buttonDown) {
        if (!running || peer == null || controlChar == null) return;
        enqueueNotify(controlChar, new byte[]{(byte) MgProtocolCodec.CMD_GESTURE,
                (byte) (buttonDown ? MgProtocolCodec.GESTURE_BUTTON_DOWN : MgProtocolCodec.GESTURE_BUTTON_UP)});
    }

    /** Save an offline PCM voice clip for later phone drain via `mg_command_audio_queue`. */
    public void saveOfflineClip(byte[] pcm16) {
        if (pcm16 == null || pcm16.length == 0) return;
        try {
            File f = new File(offlineClipsDir, "clip_" + System.currentTimeMillis() + ".pcm");
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(pcm16);
            }
        } catch (Exception ignored) { }
    }

    public int countOfflineClips() {
        File[] files = offlineClipsDir.listFiles();
        return files != null ? files.length : 0;
    }

    private void handleControlWrite(byte[] val) {
        if (val == null || val.length == 0) return;
        int cmd = val[0] & 0xFF;

        switch (cmd) {
            case MgProtocolCodec.CMD_REQUEST_STATUS: { // -> change_data_type + supported_features
                enqueueNotify(controlChar, new byte[]{(byte) MgProtocolCodec.CMD_CHANGE_DATA_TYPE, (byte) activeDataType});
                enqueueNotify(controlChar, new byte[]{
                        (byte) MgProtocolCodec.CMD_SUPPORTED_FEATURES,
                        // gesture is notify-only, so it is not listed (mgcommands.h);
                        // assistant_state is, since this device has a display.
                        (byte) MgProtocolCodec.CMD_ASSISTANT_STATE,
                        0x08, // change_data_type
                        0x1D, // stream_audio
                        0x1E, // device_action (battery + haptics)
                        0x22, // token_proof
                        (byte) 0x84, // stream_video
                        (byte) 0x86, // ui_input
                        (byte) 0x87, // subtitle
                        (byte) 0x89  // session
                });
                break;
            }
            case MgProtocolCodec.CMD_CHANGE_DATA_TYPE: {
                if (val.length >= 2) {
                    int dt = val[1] & 0xFF;
                    if (dt == MgProtocolCodec.DATA_TYPE_FRAMED) {
                        framedDataMode = true;
                    } else {
                        framedDataMode = false;
                        activeDataType = dt;
                    }
                }
                break;
            }
            case MgProtocolCodec.CMD_TOKEN_PROOF: {
                handleTokenProof(val);
                break;
            }
            case MgProtocolCodec.CMD_SESSION: {
                handleSessionCommand(val);
                break;
            }
            case MgProtocolCodec.CMD_STREAM_VIDEO: {
                handleStreamVideoCommand(val);
                break;
            }
            case MgProtocolCodec.CMD_STREAM_AUDIO: {
                handleStreamAudioCommand(val);
                break;
            }
            case MgProtocolCodec.CMD_SUBTITLE: {
                if (val.length >= 2 && (val[1] & 0xFF) == 0x00) {
                    // request_capabilities -> 2 lines x 26 chars, 480 B max words
                    enqueueNotify(controlChar, MgProtocolCodec.encodeSubtitleCapabilities(0x1C, 2, 26, 480));
                } else if (subtitles.onMessage(val)) {
                    final String txt = subtitles.getRevealedText();
                    ui.post(() -> listener.onDirectBleSubtitle(txt));
                }
                break;
            }
            case MgProtocolCodec.CMD_DEVICE_ACTION: {
                if (val.length >= 2) {
                    int sub = val[1] & 0xFF;
                    if (sub == 0x01) { // report_battery_status
                        enqueueNotify(controlChar, new byte[]{0x1E, 0x01, (byte) batteryPct});
                    } else if (sub == 0x0F) { // haptic_play
                        MgProtocolCodec.HapticPlayRequest req = MgProtocolCodec.parseHapticPlay(val, 50, 500);
                        if (req != null) {
                            enqueueNotify(controlChar, MgProtocolCodec.encodeHapticStatus(req.id, 0, 0));
                            ui.post(() -> listener.onDirectBleHaptic(req));
                        } else {
                            enqueueNotify(controlChar, new byte[]{0x19, 0x1E, 0x0F, 0x03, 0x00});
                        }
                    } else if (sub == 0x11) { // haptic_stop
                        enqueueNotify(controlChar, MgProtocolCodec.encodeHapticStatus(0, 2, 0));
                    }
                }
                break;
            }
            case MgProtocolCodec.CMD_ASSISTANT_STATE: {
                if (val.length >= 2) {
                    final int st = val[1] & 0xFF;
                    ui.post(() -> listener.onDirectBleAssistantState(st));
                }
                break;
            }
            default:
                break;
        }
    }

    private void handleTokenProof(byte[] val) {
        if (val.length < 2) return;
        int sub = val[1] & 0xFF;
        if (sub == 0x00 && val.length == 18 && proofKeyK != null) { // challenge
            lastClientNonce = Arrays.copyOfRange(val, 2, 18);
            lastDeviceNonce = new byte[16];
            rng.nextBytes(lastDeviceNonce);
            byte[] devMac = MgProtocolCodec.computeDeviceProofMac(proofKeyK, lastClientNonce, lastDeviceNonce);
            enqueueNotify(controlChar, MgProtocolCodec.encodeProofResponse(lastDeviceNonce, devMac));
        } else if (sub == 0x02 && val.length == 34 && proofKeyK != null
                && lastClientNonce != null && lastDeviceNonce != null) { // confirm
            byte[] gotMac = Arrays.copyOfRange(val, 2, 34);
            byte[] wantMac = MgProtocolCodec.computeClientProofMac(proofKeyK, lastClientNonce, lastDeviceNonce);
            proofMatched = MessageDigest.isEqual(gotMac, wantMac);
            if (proofMatched) {
                activeSealKeys = MgProtocolCodec.deriveSealKeys(proofKeyK, lastClientNonce, lastDeviceNonce, nodeId);
                sealTxCounter = 0L;
            }
            enqueueNotify(controlChar, MgProtocolCodec.encodeProofResult(proofMatched));
        } else if (sub == 0x04) { // clear
            proofMatched = false;
            activeSealKeys = null;
        }
    }

    private void handleSessionCommand(byte[] val) {
        if (val.length < 2) return;
        int sub = val[1] & 0xFF;
        if (sub == 0x00) { // hello
            boolean wantSealed = val.length >= 12 && (val[11] & 0x01) != 0;
            if (!proofMatched || !wantSealed || activeSealKeys == null) {
                enqueueNotify(controlChar, new byte[]{0x19, (byte) 0x89, 0x01, 0x07, 0x00});
                return;
            }
            // Echo sealed hello acceptance
            enqueueNotify(controlChar, Arrays.copyOf(val, val.length));
        }
    }

    private void handleStreamVideoCommand(byte[] val) {
        if (val.length < 2) return;
        int sub = val[1] & 0xFF;
        if (sub == 0x02) { // start_streaming
            videoStreamOpen = true;
            videoReceivedBytes = 0L;
            videoFrameBuf.reset();
            expectedVideoLen = -1;
            int codec = (val.length >= 5) ? (val[4] & 0xFF) : MgProtocolCodec.DATA_TYPE_VIDEO_H264;
            videoCodecType = codec;
            String mime = (codec == MgProtocolCodec.DATA_TYPE_VIDEO_VP8)
                    ? MediaFormat.MIMETYPE_VIDEO_VP8
                    : MediaFormat.MIMETYPE_VIDEO_AVC;
            ui.post(() -> listener.onDirectBleVideoStart(mime, 480, 640));
            sendVideoBufferUpdate();
        } else if (sub == 0x03) { // stop_streaming
            videoStreamOpen = false;
            videoFrameBuf.reset();
            expectedVideoLen = -1;
            if (!audioStreamOpen) framedDataMode = false;
            ui.post(listener::onDirectBleVideoStop);
        } else if (sub == 0x04) { // request_buffer_update
            sendVideoBufferUpdate();
        }
    }

    private void handleStreamAudioCommand(byte[] val) {
        if (val.length < 2) return;
        int sub = val[1] & 0xFF;
        if (sub == 0x02) { // start_streaming
            audioStreamOpen = true;
            audioReceivedBytes = 0L;
            if (val.length >= 5) audioCodecType = val[4] & 0xFF;
            sendAudioBufferUpdate();
        } else if (sub == 0x03) { // stop_streaming
            audioStreamOpen = false;
            if (!videoStreamOpen) framedDataMode = false;
        } else if (sub == 0x04) { // request_buffer_update
            sendAudioBufferUpdate();
        }
    }

    private void sendVideoBufferUpdate() {
        byte[] pkt = new byte[10];
        pkt[0] = (byte) MgProtocolCodec.CMD_STREAM_VIDEO;
        pkt[1] = 0x05;
        int free = 16384;
        pkt[2] = (byte) (free & 0xFF);
        pkt[3] = (byte) ((free >> 8) & 0xFF);
        pkt[4] = (byte) ((free >> 16) & 0xFF);
        pkt[5] = (byte) ((free >> 24) & 0xFF);
        long rx = videoReceivedBytes;
        pkt[6] = (byte) (rx & 0xFF);
        pkt[7] = (byte) ((rx >> 8) & 0xFF);
        pkt[8] = (byte) ((rx >> 16) & 0xFF);
        pkt[9] = (byte) ((rx >> 24) & 0xFF);
        enqueueNotify(controlChar, pkt);
    }

    private void sendAudioBufferUpdate() {
        byte[] pkt = new byte[10];
        pkt[0] = (byte) MgProtocolCodec.CMD_STREAM_AUDIO;
        pkt[1] = 0x05;
        int free = 4096;
        pkt[2] = (byte) (free & 0xFF);
        pkt[3] = (byte) ((free >> 8) & 0xFF);
        pkt[4] = (byte) ((free >> 16) & 0xFF);
        pkt[5] = (byte) ((free >> 24) & 0xFF);
        long rx = audioReceivedBytes;
        pkt[6] = (byte) (rx & 0xFF);
        pkt[7] = (byte) ((rx >> 8) & 0xFF);
        pkt[8] = (byte) ((rx >> 16) & 0xFF);
        pkt[9] = (byte) ((rx >> 24) & 0xFF);
        enqueueNotify(controlChar, pkt);
    }

    private void handleDataWrite(byte[] val) {
        if (val == null || val.length == 0) return;
        int type = activeDataType;
        int off = 0;
        if (framedDataMode) {
            if (val.length < 2) return;
            type = val[0] & 0xFF;
            off = 1;
        }
        int len = val.length - off;
        if (videoStreamOpen && type == videoCodecType) {
            videoReceivedBytes += len;
            feedVideoBytes(val, off, len);
        } else if (audioStreamOpen && type == audioCodecType) {
            audioReceivedBytes += len;
            byte[] slice = Arrays.copyOfRange(val, off, val.length);
            listener.onDirectBleAudioDown(slice, type);
        }
    }

    private void feedVideoBytes(byte[] buf, int off, int len) {
        videoFrameBuf.write(buf, off, len);
        while (true) {
            byte[] acc = videoFrameBuf.toByteArray();
            if (expectedVideoLen < 0) {
                if (acc.length < 8) return;
                MgProtocolCodec.VideoFrameHeader hdr = MgProtocolCodec.parseVideoFrameHeader(acc, 0);
                if (hdr == null) {
                    videoFrameBuf.reset();
                    return;
                }
                expectedVideoLen = hdr.length;
                currentVideoFrameNum = hdr.frameNum;
                currentVideoKeyframe = hdr.keyframe;
                subtitles.onFrameReceived(hdr.frameNum);
            }
            if (acc.length < 8 + expectedVideoLen) return;
            byte[] unit = Arrays.copyOfRange(acc, 8, 8 + expectedVideoLen);
            int rem = acc.length - (8 + expectedVideoLen);
            videoFrameBuf.reset();
            if (rem > 0) videoFrameBuf.write(acc, 8 + expectedVideoLen, rem);
            int fnum = currentVideoFrameNum;
            boolean kf = currentVideoKeyframe;
            expectedVideoLen = -1;

            listener.onDirectBleVideoFrame(unit, fnum, kf);
            subtitles.onFrameShown(fnum);
            final String sub = subtitles.getRevealedText();
            if (!sub.isEmpty()) ui.post(() -> listener.onDirectBleSubtitle(sub));
        }
    }

    private synchronized void enqueueNotify(BluetoothGattCharacteristic ch, byte[] data) {
        if (!running || peer == null || server == null || ch == null || data == null) return;
        txQueue.offer(new NotifyItem(ch, data));
        drainTxLocked();
    }

    private synchronized void drainTxLocked() {
        if (notifying || !running || peer == null || server == null) return;
        NotifyItem next = txQueue.poll();
        if (next == null) return;
        notifying = true;
        try {
            next.ch.setValue(next.data);
            boolean ok = server.notifyCharacteristicChanged(peer, next.ch, false);
            if (!ok) notifying = false;
        } catch (Exception e) {
            notifying = false;
            Log.w(TAG, "notify error: " + e.getMessage());
        }
    }

    private final AdvertiseCallback advCallback = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            postStatus("DIRECT BLE ADVERTISING");
        }
        @Override public void onStartFailure(int errorCode) {
            postStatus("DIRECT BLE ADV ERR " + errorCode);
        }
    };

    private final BluetoothGattServerCallback gattCallback = new BluetoothGattServerCallback() {
        @Override public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            synchronized (MuseGadgetBleService.this) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    peer = device;
                    proofMatched = false;
                    framedDataMode = false;
                    postStatus("DIRECT BLE CONNECTED");
                } else if (device.equals(peer)) {
                    peer = null;
                    proofMatched = false;
                    framedDataMode = false;
                    videoStreamOpen = false;
                    audioStreamOpen = false;
                    txQueue.clear();
                    postStatus("DIRECT BLE ADVERTISING");
                    ui.post(listener::onDirectBleVideoStop);
                }
            }
        }

        @Override public void onCharacteristicReadRequest(
                BluetoothDevice device, int requestId, int offset, BluetoothGattCharacteristic ch) {
            if (server == null) return;
            byte[] val = ch.getValue();
            if (val == null) val = new byte[0];
            try { server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, val); } catch (Exception ignored) { }
        }

        @Override public void onCharacteristicWriteRequest(
                BluetoothDevice device, int requestId, BluetoothGattCharacteristic ch,
                boolean preparedWrite, boolean responseNeeded, int offset, byte[] value) {
            if (server != null && responseNeeded) {
                try { server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null); } catch (Exception ignored) { }
            }
            if (MG_CONTROL_UUID.equals(ch.getUuid())) {
                handleControlWrite(value);
            } else if (MG_DATA_UUID.equals(ch.getUuid())) {
                handleDataWrite(value);
            }
        }

        @Override public void onDescriptorWriteRequest(
                BluetoothDevice device, int requestId, BluetoothGattDescriptor desc,
                boolean preparedWrite, boolean responseNeeded, int offset, byte[] value) {
            if (server != null && responseNeeded) {
                try { server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null); } catch (Exception ignored) { }
            }
        }

        @Override public void onNotificationSent(BluetoothDevice device, int status) {
            synchronized (MuseGadgetBleService.this) {
                notifying = false;
                if (status == BluetoothGatt.GATT_SUCCESS) drainTxLocked();
            }
        }
    };

    private void postStatus(String s) {
        ui.post(() -> listener.onDirectBleStatus(s));
    }
}
