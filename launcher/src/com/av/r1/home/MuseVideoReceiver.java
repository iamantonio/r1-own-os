package com.av.r1.home;

import android.content.Context;
import android.media.MediaFormat;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Meta Muse Wi-Fi Video Mirror Receiver (`protocols/VIDEO.md`):
 * - Announces `_musevideo._tcp` on TCP port 7766 via Android `NsdManager` ONLY while the user
 *   explicitly opens the "Phone Mirror" view (strictly enforcing VIDEO.md's Trust rules).
 * - Implements control JSON framing (`0x4A` + uint16 LE length + JSON) and `0x56` H.264/VP8 video
 *   frames with credit accounting, latency echo (`last_frame`, `last_age_ms`), and automatic
 *   64 KB frame size cap + refusal backoff.
 */
public final class MuseVideoReceiver {
    private static final String TAG = "MuseVideoWifi";
    public static final int DEFAULT_PORT = 7766;
    private static final int RING_BYTES = 131072;
    private static final int MAX_FRAME_BYTES = 65536;

    public interface Listener {
        void onMirrorStatus(String status);
        void onMirrorStreamStarted(String codec, int width, int height);
        void onMirrorFrame(byte[] accessUnit, int frameNum, boolean keyframe);
        void onMirrorStreamStopped();
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final String instanceName;
    private final int port;

    private volatile boolean running = false;
    private volatile boolean streaming = false;
    private ServerSocket serverSocket;
    private Socket activeClient;
    private Thread acceptThread;
    private NsdManager nsdManager;
    private NsdManager.RegistrationListener nsdListener;

    public MuseVideoReceiver(Context ctx, String instanceName, int port, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.instanceName = (instanceName != null && !instanceName.isEmpty()) ? instanceName : "MuseGadget-R1";
        this.port = port > 0 ? port : DEFAULT_PORT;
        this.listener = listener;
    }

    public boolean isRunning() {
        return running;
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        acceptThread = new Thread(this::acceptLoop, "r1-muse-vid-wifi");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public synchronized void stop() {
        running = false;
        streaming = false;
        unregisterNsd();
        try { if (activeClient != null) activeClient.close(); } catch (Exception ignored) { }
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) { }
        activeClient = null;
        serverSocket = null;
    }

    private void registerNsd(int actualPort) {
        try {
            nsdManager = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
            if (nsdManager == null) return;
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName(instanceName);
            info.setServiceType("_musevideo._tcp.");
            info.setPort(actualPort);
            info.setAttribute("version", "1");
            info.setAttribute("width", "480");
            info.setAttribute("height", "640");
            info.setAttribute("round", "0");
            nsdListener = new NsdManager.RegistrationListener() {
                @Override public void onServiceRegistered(NsdServiceInfo si) {
                    postStatus("LISTENING · " + si.getServiceName() + ":" + actualPort);
                }
                @Override public void onRegistrationFailed(NsdServiceInfo si, int err) {
                    Log.w(TAG, "mDNS registration failed: " + err);
                }
                @Override public void onServiceUnregistered(NsdServiceInfo si) { }
                @Override public void onUnregistrationFailed(NsdServiceInfo si, int err) { }
            };
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, nsdListener);
        } catch (Exception e) {
            Log.w(TAG, "mDNS register skipped: " + e.getMessage());
        }
    }

    private void unregisterNsd() {
        try {
            if (nsdManager != null && nsdListener != null) {
                nsdManager.unregisterService(nsdListener);
            }
        } catch (Exception ignored) { }
        nsdListener = null;
    }

    private void acceptLoop() {
        try {
            serverSocket = new ServerSocket(port);
            int actualPort = serverSocket.getLocalPort();
            postStatus("WAITING FOR PHONE (:" + actualPort + ")");
            registerNsd(actualPort);

            while (running) {
                Socket client = serverSocket.accept();
                if (!running) {
                    try { client.close(); } catch (Exception ignored) { }
                    break;
                }
                handleClient(client);
            }
        } catch (IOException e) {
            if (running) postStatus("MIRROR ERR: " + e.getMessage());
        } finally {
            unregisterNsd();
        }
    }

    private void handleClient(Socket client) {
        activeClient = client;
        streaming = false;
        long receivedBytes = 0L;
        int shownFrames = 0;
        int droppedFrames = 0;
        int lastFrameNum = -1;
        long lastFrameShownMs = 0L;
        int consecutiveRefusals = 0;

        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(11_000);
            DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream(), 32768));
            OutputStream out = client.getOutputStream();

            postStatus("PHONE CONNECTED");
            sendControlJson(out, buildHelloJson());
            sendControlJson(out, new JSONObject().put("type", "want").put("on", true));

            while (running && !client.isClosed()) {
                int magic = in.read();
                if (magic == -1) break;

                if (magic == 0x4A) { // 'J' control JSON
                    int lo = in.readUnsignedByte();
                    int hi = in.readUnsignedByte();
                    int len = lo | (hi << 8);
                    if (len <= 0 || len > 16384) break;
                    byte[] jb = new byte[len];
                    in.readFully(jb);
                    JSONObject msg = new JSONObject(new String(jb, StandardCharsets.UTF_8));
                    String type = msg.optString("type", "");

                    if ("start".equals(type)) {
                        String codec = msg.optString("codec", "h264").toLowerCase();
                        int w = msg.optInt("width", 480);
                        int h = msg.optInt("height", 640);
                        if ((!"h264".equals(codec) && !"vp8".equals(codec)) || w <= 0 || h <= 0 || w > 1280 || h > 1280) {
                            consecutiveRefusals++;
                            sendControlJson(out, new JSONObject()
                                    .put("type", "error")
                                    .put("for", "start")
                                    .put("reason", (!"h264".equals(codec) && !"vp8".equals(codec)) ? "unsupported" : "invalid"));
                            if (consecutiveRefusals >= 3) {
                                try { Thread.sleep(1000L); } catch (InterruptedException ignored) { }
                            }
                            continue;
                        }
                        consecutiveRefusals = 0;
                        streaming = true;
                        receivedBytes = 0L;
                        shownFrames = 0;
                        droppedFrames = 0;
                        lastFrameNum = -1;
                        final String mime = "vp8".equals(codec) ? MediaFormat.MIMETYPE_VIDEO_VP8 : MediaFormat.MIMETYPE_VIDEO_AVC;
                        ui.post(() -> listener.onMirrorStreamStarted(mime, w, h));
                        postStatus("STREAMING " + codec.toUpperCase() + " " + w + "×" + h);
                        sendBufferUpdate(out, receivedBytes, shownFrames, droppedFrames, 4, lastFrameNum, lastFrameShownMs);
                    } else if ("stop".equals(type)) {
                        streaming = false;
                        ui.post(listener::onMirrorStreamStopped);
                        postStatus("PHONE CONNECTED · IDLE");
                    } else if ("status".equals(type)) {
                        sendBufferUpdate(out, receivedBytes, shownFrames, droppedFrames, 4, lastFrameNum, lastFrameShownMs);
                    }
                } else if (magic == 0x56) { // 'V' video frame
                    byte[] hdr = new byte[8];
                    hdr[0] = 0x56;
                    in.readFully(hdr, 1, 7);
                    MgProtocolCodec.VideoFrameHeader fh = MgProtocolCodec.parseVideoFrameHeader(hdr, 0);
                    if (fh == null || fh.length > MAX_FRAME_BYTES) {
                        break; // VIDEO.md Trust rule: frame > 64 KB closes connection
                    }
                    byte[] unit = new byte[fh.length];
                    in.readFully(unit);
                    receivedBytes = (receivedBytes + 8L + fh.length) & 0xFFFFFFFFL;

                    if (!streaming) {
                        droppedFrames++;
                        continue;
                    }
                    if (lastFrameNum >= 0 && ((lastFrameNum + 1) & 0xFFFF) != fh.frameNum && !fh.keyframe) {
                        droppedFrames++;
                        sendControlJson(out, new JSONObject().put("type", "keyframe"));
                        continue;
                    }
                    long t0 = SystemClock.elapsedRealtime();
                    listener.onMirrorFrame(unit, fh.frameNum, fh.keyframe);
                    int decodeMs = (int) Math.max(1L, SystemClock.elapsedRealtime() - t0);
                    shownFrames++;
                    lastFrameNum = fh.frameNum;
                    lastFrameShownMs = SystemClock.elapsedRealtime();
                    sendBufferUpdate(out, receivedBytes, shownFrames, droppedFrames, decodeMs, lastFrameNum, lastFrameShownMs);
                } else {
                    break;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "mirror client closed: " + e.getMessage());
        } finally {
            streaming = false;
            activeClient = null;
            try { client.close(); } catch (Exception ignored) { }
            ui.post(listener::onMirrorStreamStopped);
            if (running) postStatus("WAITING FOR PHONE (:" + port + ")");
        }
    }

    private JSONObject buildHelloJson() throws Exception {
        JSONObject j = new JSONObject();
        j.put("type", "hello");
        j.put("version", 1);
        j.put("name", instanceName);
        j.put("codecs", new JSONArray().put("h264").put("vp8"));
        j.put("display", new JSONObject().put("width", 480).put("height", 640).put("round", false));
        j.put("max", new JSONObject().put("width", 720).put("height", 960).put("fps", 30));
        j.put("suggested", new JSONObject().put("width", 480).put("height", 480).put("fps", 30).put("kbps", 900));
        j.put("buffer", RING_BYTES);
        j.put("max_playout_ms", 200);
        j.put("max_bands", 1);
        j.put("band_split_pct", 50);
        return j;
    }

    private void sendBufferUpdate(OutputStream out, long received, int shown, int dropped,
                                  int decodeMs, int lastFrame, long lastShownMs) throws Exception {
        JSONObject j = new JSONObject();
        j.put("type", "buffer");
        j.put("free", RING_BYTES);
        j.put("received", received);
        j.put("shown", shown);
        j.put("dropped", dropped);
        j.put("decode_ms", decodeMs);
        if (lastFrame >= 0) {
            j.put("last_frame", lastFrame);
            j.put("last_age_ms", Math.max(0L, SystemClock.elapsedRealtime() - lastShownMs));
        }
        sendControlJson(out, j);
    }

    private static void sendControlJson(OutputStream out, JSONObject obj) throws IOException {
        byte[] payload = obj.toString().getBytes(StandardCharsets.UTF_8);
        byte[] hdr = new byte[3];
        hdr[0] = 0x4A; // 'J'
        hdr[1] = (byte) (payload.length & 0xFF);
        hdr[2] = (byte) ((payload.length >> 8) & 0xFF);
        synchronized (out) {
            out.write(hdr);
            out.write(payload);
            out.flush();
        }
    }

    private void postStatus(String s) {
        ui.post(() -> listener.onMirrorStatus(s));
    }
}
