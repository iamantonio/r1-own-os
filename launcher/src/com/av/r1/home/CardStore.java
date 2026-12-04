package com.av.r1.home;

import android.content.Context;
import android.text.format.DateFormat;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Atomic JSON persistence for recent ASK, MEMO, and SEE cards under getFilesDir()/cards.json
 * so visible history survives app restarts and reboots.
 */
public final class CardStore {
    private static final String TAG = "R1CardStore";
    public static final int MAX_CARDS_PER_MODE = 30;

    public static final class Card {
        public final String mode;
        public final String title;
        public final String body;
        public final String notePath;
        public final String time;
        /** Which AI produced the answer ("Gemini", "Muse · Edison"), or "". */
        public final String engine;

        public Card(String mode, String title, String body, String notePath) {
            this(mode, title, body, notePath, DateFormat.format("HH:mm", new Date()).toString(), "");
        }

        public Card(String mode, String title, String body, String notePath, String time) {
            this(mode, title, body, notePath, time, "");
        }

        public Card(String mode, String title, String body, String notePath, String time, String engine) {
            this.engine = engine != null ? engine : "";
            this.mode = mode != null ? mode : "ask";
            this.title = title != null ? title : "";
            this.body = body != null ? body : "";
            this.notePath = notePath != null ? notePath : "";
            this.time = (time != null && !time.isEmpty()) ? time : DateFormat.format("HH:mm", new Date()).toString();
        }

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("mode", mode);
            o.put("title", title);
            o.put("body", body);
            o.put("notePath", notePath);
            o.put("time", time);
            o.put("engine", engine);
            return o;
        }

        static Card fromJson(JSONObject o) {
            if (o == null) return null;
            return new Card(
                    o.optString("mode", "ask"),
                    o.optString("title", ""),
                    o.optString("body", ""),
                    o.optString("notePath", ""),
                    o.optString("time", ""),
                    o.optString("engine", "")
            );
        }
    }

    public static final class Snapshot {
        public final List<Card> askCards = new ArrayList<>();
        public final List<Card> memoCards = new ArrayList<>();
        public Card latestSeeCard = null;
    }

    private final File file;
    private final File tmpFile;
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "r1-card-io");
        t.setDaemon(true);
        return t;
    });

    public CardStore(Context ctx) {
        File dir = ctx.getFilesDir();
        this.file = new File(dir, "cards.json");
        this.tmpFile = new File(dir, "cards.json.tmp");
    }

    public Snapshot load() {
        Snapshot snap = new Snapshot();
        if (!file.exists()) return snap;
        try {
            byte[] buf = readAll(file);
            JSONObject root = new JSONObject(new String(buf, StandardCharsets.UTF_8));
            readArray(root.optJSONArray("ask"), snap.askCards);
            readArray(root.optJSONArray("memo"), snap.memoCards);
            snap.latestSeeCard = Card.fromJson(root.optJSONObject("see"));
        } catch (Exception e) {
            Log.w(TAG, "load failed: " + e.getMessage());
        }
        return snap;
    }

    public void saveAsync(List<Card> askCards, List<Card> memoCards, Card latestSeeCard) {
        final List<Card> askCopy = new ArrayList<>(askCards);
        final List<Card> memoCopy = new ArrayList<>(memoCards);
        final Card seeCopy = latestSeeCard;
        io.execute(() -> {
            try {
                JSONObject root = new JSONObject();
                root.put("ask", toArray(askCopy));
                root.put("memo", toArray(memoCopy));
                if (seeCopy != null) root.put("see", seeCopy.toJson());
                byte[] bytes = root.toString().getBytes(StandardCharsets.UTF_8);
                try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
                    fos.write(bytes);
                    fos.getFD().sync();
                }
                if (!tmpFile.renameTo(file)) {
                    try (FileOutputStream fos = new FileOutputStream(file)) {
                        fos.write(bytes);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "save failed: " + e.getMessage());
            }
        });
    }

    private static void readArray(JSONArray arr, List<Card> out) {
        if (arr == null) return;
        int start = Math.max(0, arr.length() - MAX_CARDS_PER_MODE);
        for (int i = start; i < arr.length(); i++) {
            Card c = Card.fromJson(arr.optJSONObject(i));
            if (c != null) out.add(c);
        }
    }

    private static JSONArray toArray(List<Card> list) throws Exception {
        JSONArray arr = new JSONArray();
        int start = Math.max(0, list.size() - MAX_CARDS_PER_MODE);
        for (int i = start; i < list.size(); i++) {
            arr.put(list.get(i).toJson());
        }
        return arr;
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
