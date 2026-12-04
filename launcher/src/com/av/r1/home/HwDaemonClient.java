package com.av.r1.home;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Persistent authenticated loopback client for root r1-hw-daemon (127.0.0.1:17771).
 */
public final class HwDaemonClient {
    private static final String TAG = "R1HwClient";
    private static final int PORT = 17771;

    public interface Listener {
        void onHwConnected(boolean connected, int motorAngle);
        void onPttDown();
        void onPttUp(long durationMs);
        void onPttShort();
        void onPttCancel(String reason);
        void onOtaInstallResult(boolean ok, String error);
        default void onPttWakeDown() { onPttDown(); }
        default void onPttWakeShort() { }
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Object writeLock = new Object();
    /**
     * One sender thread, so commands reach the daemon in the order they were
     * issued. A thread per message let onPause's ptt_mode:false and onResume's
     * ptt_mode:true swap, leaving the power button grabbed with the screen off.
     */
    private final java.util.concurrent.ExecutorService tx =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "r1-hw-tx");
                t.setDaemon(true);
                return t;
            });

    private volatile boolean running = false;
    private volatile boolean connected = false;
    private volatile boolean desiredPttMode = false;
    private volatile boolean desiredSleepPtt = false;
    private volatile int desiredMotorAngle = 90;
    /** The daemon takes OTA APKs streamed over the socket (newer daemons; it never reads our files). */
    private volatile boolean daemonStreamsOta = false;
    private volatile boolean capMotorGimbal = false;
    private volatile boolean capSleepPtt = false;
    private Socket socket;
    private OutputStream out;

    public HwDaemonClient(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    public boolean isConnected() {
        return connected;
    }

    public boolean hasMotorGimbal() {
        return capMotorGimbal;
    }

    public boolean hasSleepPtt() {
        return capSleepPtt;
    }

    public void start() {
        if (running) return;
        running = true;
        Thread t = new Thread(this::loop, "r1-hw-client");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        desiredPttMode = false;
        sendJson("{\"cmd\":\"ptt_mode\",\"enabled\":false}");
        sendJson("{\"cmd\":\"motor\",\"angle\":90}");
        tx.execute(this::closeSocket); // after the two commands above are written
        tx.shutdown(); // queued work still runs; the sender thread then exits
    }

    public void setPttMode(boolean enabled) {
        desiredPttMode = enabled;
        sendJson("{\"cmd\":\"ptt_mode\",\"enabled\":" + (enabled ? "true" : "false") + "}");
    }

    public void setMotor(int angle) {
        angle = Math.max(0, Math.min(180, angle));
        desiredMotorAngle = angle;
        int wireAngle = capMotorGimbal ? angle : (angle < 45 ? 0 : (angle >= 135 ? 180 : 90));
        sendJson("{\"cmd\":\"motor\",\"angle\":" + wireAngle + "}");
    }

    public void setSleepPtt(boolean enabled) {
        desiredSleepPtt = enabled;
        if (capSleepPtt) {
            sendJson("{\"cmd\":\"sleep_ptt\",\"enabled\":" + (enabled ? "true" : "false") + "}");
        }
    }

    public void sleepDevice() {
        sleepDevice(true);
    }

    public void sleepDevice(boolean keepSleepPtt) {
        desiredPttMode = false;
        desiredSleepPtt = keepSleepPtt;
        desiredMotorAngle = 90;
        if (capSleepPtt && keepSleepPtt) {
            sendJson("{\"cmd\":\"sleep\",\"sleep_ptt\":true}");
        } else {
            sendJson("{\"cmd\":\"sleep\"}");
        }
    }

    public void installOta(String apkPath, String sha256) {
        if (daemonStreamsOta) {
            installOtaStream(apkPath, sha256);
            return;
        }
        if (!connected) { // would be dropped silently and the screen would wait forever
            ui.post(() -> listener.onOtaInstallResult(false, "hw_daemon_disconnected"));
            return;
        }
        try { // older daemon: it reads the file itself
            JSONObject obj = new JSONObject();
            obj.put("cmd", "ota_install");
            obj.put("path", apkPath);
            obj.put("sha256", sha256);
            sendJson(obj.toString());
        } catch (Exception ignored) { }
    }

    /** Header line, then the APK's bytes, on the sender thread so nothing interleaves. */
    private void installOtaStream(final String apkPath, final String sha256) {
        if (tx.isShutdown()) return;
        tx.execute(() -> {
            File f = new File(apkPath);
            synchronized (writeLock) {
                if (out == null) {
                    ui.post(() -> listener.onOtaInstallResult(false, "hw_daemon_disconnected"));
                    return;
                }
                try (FileInputStream in = new FileInputStream(f)) {
                    JSONObject obj = new JSONObject();
                    obj.put("cmd", "ota_install_stream");
                    obj.put("sha256", sha256);
                    obj.put("size", f.length());
                    out.write((obj.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    out.flush();
                } catch (Exception e) {
                    Log.w(TAG, "OTA stream failed: " + e.getMessage());
                    closeSocket();
                    ui.post(() -> listener.onOtaInstallResult(false, "stream_failed"));
                }
            }
        });
    }

    private void sendJson(final String jsonLine) {
        if (tx.isShutdown()) return; // stopped: nothing listens anymore
        tx.execute(() -> {
            synchronized (writeLock) {
                if (out == null) return;
                try {
                    out.write((jsonLine + "\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (Exception e) {
                    closeSocket();
                }
            }
        });
    }

    private void closeSocket() {
        synchronized (writeLock) {
            connected = false;
            try { if (socket != null) socket.close(); } catch (Exception ignored) { }
            socket = null;
            out = null;
        }
    }

    private String readToken() {
        File f = new File(ctx.getFilesDir(), "hw_token");
        if (!f.exists()) return null;
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] b = new byte[128];
            int n = fis.read(b);
            if (n <= 0) return null;
            return new String(b, 0, n, StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return null;
        }
    }

    private void loop() {
        while (running) {
            try {
                // Newer daemons identify us by who owns the socket; older ones
                // still want the token they wrote, so send it when we have one.
                String tok = readToken();
                Socket s = new Socket();
                s.connect(new InetSocketAddress("127.0.0.1", PORT), 2000);
                s.setTcpNoDelay(true);
                JSONObject auth = new JSONObject();
                auth.put("cmd", "auth");
                if (tok != null && !tok.isEmpty()) auth.put("token", tok);
                synchronized (writeLock) {
                    socket = s;
                    out = s.getOutputStream();
                    out.write((auth.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }

                BufferedReader br = new BufferedReader(
                        new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String first = br.readLine();
                if (first == null) throw new Exception("EOF during auth");
                JSONObject firstObj = new JSONObject(first);
                if (!firstObj.optBoolean("ok", false)) {
                    throw new Exception("auth failed: " + first);
                }

                connected = true;
                org.json.JSONArray caps = firstObj.optJSONArray("caps");
                boolean streams = false;
                boolean gimbal = false;
                boolean sleepPtt = false;
                for (int i = 0; caps != null && i < caps.length(); i++) {
                    String c = caps.optString(i);
                    if ("ota_stream".equals(c)) streams = true;
                    else if ("motor_gimbal".equals(c)) gimbal = true;
                    else if ("sleep_ptt".equals(c)) sleepPtt = true;
                }
                daemonStreamsOta = streams;
                capMotorGimbal = gimbal;
                capSleepPtt = sleepPtt;
                final int motor = firstObj.optInt("motor", 90);
                ui.post(() -> listener.onHwConnected(true, motor));

                // Re-apply desired mode immediately after connect
                setPttMode(desiredPttMode);
                if (!desiredPttMode && desiredSleepPtt && capSleepPtt) {
                    setSleepPtt(true);
                }
                setMotor(desiredMotorAngle);

                String line;
                while (running && (line = br.readLine()) != null) {
                    handleLine(line);
                }
            } catch (Exception e) {
                Log.w(TAG, "hw-daemon reconnect: " + e.getMessage());
            } finally {
                boolean was = connected;
                closeSocket();
                if (was) ui.post(() -> listener.onHwConnected(false, 90));
            }
            try { Thread.sleep(2000); } catch (InterruptedException ignored) { }
        }
    }

    private void handleLine(String line) {
        try {
            JSONObject obj = new JSONObject(line);
            String ev = obj.optString("event", "");
            if ("ptt_down".equals(ev)) {
                ui.post(listener::onPttDown);
            } else if ("ptt_wake_down".equals(ev)) {
                ui.post(listener::onPttWakeDown);
            } else if ("ptt_wake_short".equals(ev)) {
                ui.post(listener::onPttWakeShort);
            } else if ("ptt_up".equals(ev)) {
                final long dur = obj.optLong("duration_ms", 0);
                ui.post(() -> listener.onPttUp(dur));
            } else if ("ptt_short".equals(ev)) {
                ui.post(listener::onPttShort);
            } else if ("ptt_cancel".equals(ev)) {
                final String r = obj.optString("reason", "cancelled");
                ui.post(() -> listener.onPttCancel(r));
            } else if ("ota_install".equals(obj.optString("cmd", ""))) {
                final boolean ok = obj.optBoolean("ok", false);
                final String err = obj.optString("error", "");
                ui.post(() -> listener.onOtaInstallResult(ok, err));
            }
        } catch (Exception ignored) { }
    }
}
