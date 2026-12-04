package com.av.r1.home;

import java.io.DataInputStream;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Paths;

/** Desktop check: feeds 16 kHz mono WAVs through OwwDetector and prints the peak score. */
public class OwwHarness {
    public static void main(String[] a) throws Exception {
        String dir = a[0];
        OwwDetector d = new OwwDetector(
                Files.readAllBytes(Paths.get(dir, "melspectrogram.onnx")),
                Files.readAllBytes(Paths.get(dir, "embedding_model.onnx")),
                Files.readAllBytes(Paths.get(dir, "hey_jarvis_v0.1.onnx")));
        // 3 s of silence first, like a listener that has been running a while.
        short[] silence = new short[OwwDetector.CHUNK];
        for (int i = 0; i < 38; i++) d.feed(silence);
        for (int f = 1; f < a.length; f++) {
            short[] pcm = readWav(a[f]);
            float peak = 0f;
            short[] chunk = new short[OwwDetector.CHUNK];
            int total = pcm.length + 16000; // plus 1 s of silence after
            for (int off = 0; off + OwwDetector.CHUNK <= total; off += OwwDetector.CHUNK) {
                for (int i = 0; i < OwwDetector.CHUNK; i++) chunk[i] = off + i < pcm.length ? pcm[off + i] : 0;
                peak = Math.max(peak, d.feed(chunk));
            }
            for (int i = 0; i < 25; i++) d.feed(silence); // reset between clips
            System.out.printf("%-40s peak=%.3f %s%n", Paths.get(a[f]).getFileName(), peak, peak >= 0.5f ? "TRIGGER" : "-");
        }
        d.close();
    }

    static short[] readWav(String path) throws Exception {
        byte[] all = Files.readAllBytes(Paths.get(path));
        ByteBuffer b = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        int pos = 12, dataOff = -1, dataLen = 0;
        while (pos + 8 <= all.length) {
            String id = new String(all, pos, 4, "US-ASCII");
            int len = b.getInt(pos + 4);
            if (id.equals("data")) { dataOff = pos + 8; dataLen = Math.min(len, all.length - dataOff); break; }
            pos += 8 + len + (len & 1);
        }
        if (dataOff < 0) throw new IllegalArgumentException("no data chunk: " + path);
        short[] s = new short[dataLen / 2];
        for (int i = 0; i < s.length; i++) s[i] = b.getShort(dataOff + 2 * i);
        return s;
    }
}
