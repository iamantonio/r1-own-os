package com.av.r1.home;

import android.content.Context;
import android.util.Base64;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

/**
 * Local offline capture queue under getFilesDir()/offline_queue.
 * Items are deleted immediately after Gateway returns HTTP 200 with a matching SHA-256 receipt.
 */
public final class OfflineQueue {
    public static final class CaptureItem {
        public final File file;
        public final String captureId;
        public final String sha256;
        public final String jsonPayload;

        CaptureItem(File file, String captureId, String sha256, String jsonPayload) {
            this.file = file;
            this.captureId = captureId;
            this.sha256 = sha256;
            this.jsonPayload = jsonPayload;
        }
    }

    private final File dir;

    public OfflineQueue(Context ctx) {
        this.dir = new File(ctx.getFilesDir(), "offline_queue");
        if (!dir.exists()) dir.mkdirs();
    }

    public int count() {
        File[] files = dir.listFiles((d, name) -> name.endsWith(".json"));
        return files == null ? 0 : files.length;
    }

    public String enqueue(String mode, byte[] pcmAudio, int sampleRate, byte[] jpegImage) throws Exception {
        String captureId = "cap_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        byte[] hashTarget = (pcmAudio != null && pcmAudio.length > 0)
                ? pcmAudio
                : (jpegImage != null ? jpegImage : new byte[0]);
        String sha = sha256Hex(hashTarget);

        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));

        JSONObject obj = new JSONObject();
        obj.put("capture_id", captureId);
        obj.put("mode", "see".equals(mode) ? "see" : "memo");
        obj.put("recorded_at", iso.format(new Date()));
        obj.put("sample_rate", sampleRate);
        obj.put("sha256", sha);
        if (pcmAudio != null && pcmAudio.length > 0) {
            obj.put("audio_b64", Base64.encodeToString(pcmAudio, Base64.NO_WRAP));
        }
        if (jpegImage != null && jpegImage.length > 0) {
            obj.put("jpeg_b64", Base64.encodeToString(jpegImage, Base64.NO_WRAP));
        }

        File out = new File(dir, System.currentTimeMillis() + "_" + captureId + ".json");
        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(obj.toString().getBytes(StandardCharsets.UTF_8));
        }
        return captureId;
    }

    public List<CaptureItem> list() {
        List<CaptureItem> items = new ArrayList<>();
        File[] files = dir.listFiles((d, name) -> name.endsWith(".json"));
        if (files == null) return items;
        Arrays.sort(files);
        for (File f : files) {
            try {
                byte[] buf = readAll(f);
                String json = new String(buf, StandardCharsets.UTF_8);
                JSONObject o = new JSONObject(json);
                items.add(new CaptureItem(f, o.getString("capture_id"), o.getString("sha256"), json));
            } catch (Exception ignored) { }
        }
        return items;
    }

    public void deleteVerified(CaptureItem item) {
        if (item.file.exists()) {
            item.file.delete();
        }
    }

    public static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : d) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        return sb.toString();
    }

    private static byte[] readAll(File f) throws Exception {
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int n = fis.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            return buf;
        }
    }
}
