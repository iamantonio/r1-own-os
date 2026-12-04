package com.av.r1.home;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.Inflater;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure Java 11 implementation of Meta's Muse Gadget BLE binary protocol (`protocols/mgcommands.h`):
 * - Token Proof v1 (HKDF-SHA256 + HMAC-SHA256 mutual challenge/response, command 0x22)
 * - Session Seal v1 (HKDF-SHA256 + HMAC-SHA256 CTR stream + 16-byte MAC + monotonic/hole counter, command 0x89)
 * - Live Call Subtitles (command 0x87: parse, capabilities, word-by-word timed reveal engine)
 * - Haptics engine (command 0x1e sub 0x0f/0x11: presets 1..4, timing lists, 10s/60s duty budgets)
 * - Framed Data demux (command 0x08 0x1e) & 0x56 video frame header parser + RGB565 zlib still patch decoder
 *
 * Zero Android dependencies so it can be directly conformance-tested on host JVM against
 * `muse-sdk/protocols/test-vectors/*.json`.
 */
public final class MgProtocolCodec {
    private static final byte[] PROOF_SALT = "mg token proof v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] PROOF_DEVICE_LABEL = "mg token proof v1 device".getBytes(StandardCharsets.UTF_8);
    private static final byte[] PROOF_CLIENT_LABEL = "mg token proof v1 client".getBytes(StandardCharsets.UTF_8);

    private static final byte[] SEAL_SALT = "mg session seal v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SEAL_STREAM_LABEL = "mg session seal v1 stream".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SEAL_TAG_LABEL = "mg session seal v1 tag".getBytes(StandardCharsets.UTF_8);

    // Command IDs from muse-sdk/protocols/mgcommands.h (mg_command_t); the
    // conformance test checks every one of these against the header.
    public static final int CMD_REQUEST_STATUS = 10;
    public static final int CMD_GESTURE = 11;
    public static final int CMD_SUPPORTED_FEATURES = 16;
    public static final int CMD_ASSISTANT_STATE = 0x83;
    public static final int GESTURE_BUTTON_DOWN = 0;
    public static final int GESTURE_BUTTON_UP = 1;
    public static final int CMD_CHANGE_DATA_TYPE = 0x08;
    public static final int CMD_ERROR = 0x19;
    public static final int CMD_STREAM_AUDIO = 0x1D;
    public static final int CMD_DEVICE_ACTION = 0x1E;
    public static final int CMD_TOKEN_PROOF = 0x22;
    public static final int CMD_STREAM_VIDEO = 0x84;
    public static final int CMD_UI_INPUT = 0x86;
    public static final int CMD_SUBTITLE = 0x87;
    public static final int CMD_SESSION = 0x89;

    public static final int DATA_TYPE_LC3 = 0x13;
    public static final int DATA_TYPE_VIDEO_H264 = 0x18;
    public static final int DATA_TYPE_VIDEO_VP8 = 0x19;
    public static final int DATA_TYPE_FRAMED = 0x1E;

    public static final long SUBTITLE_SHOW_NOW = 0xFFFFFFFFL;

    // =========================================================================
    // HKDF-SHA256 & HMAC-SHA256 primitives
    // =========================================================================

    public static byte[] hmacSha256(byte[] key, byte[]... parts) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            for (byte[] p : parts) {
                if (p != null && p.length > 0) mac.update(p);
            }
            return mac.doFinal();
        } catch (Exception e) {
            throw new RuntimeException("HMAC-SHA256 failed", e);
        }
    }

    public static byte[] hkdfSha256(byte[] salt, byte[] ikm, byte[] info, int outLen) {
        byte[] actualSalt = (salt != null && salt.length > 0) ? salt : new byte[32];
        byte[] prk = hmacSha256(actualSalt, ikm);
        byte[] out = new byte[outLen];
        byte[] t = new byte[0];
        int offset = 0;
        int counter = 1;
        while (offset < outLen) {
            byte[] cByte = new byte[]{(byte) counter};
            t = hmacSha256(prk, t, info, cByte);
            int take = Math.min(t.length, outLen - offset);
            System.arraycopy(t, 0, out, offset, take);
            offset += take;
            counter++;
        }
        return out;
    }

    // =========================================================================
    // Token Proof v1 (command 0x22)
    // =========================================================================

    public static byte[] deriveProofKey(String accessToken, String nodeId) {
        return hkdfSha256(
                PROOF_SALT,
                accessToken.getBytes(StandardCharsets.UTF_8),
                nodeId.getBytes(StandardCharsets.UTF_8),
                32);
    }

    public static byte[] computeDeviceProofMac(byte[] proofKeyK, byte[] clientNonce, byte[] deviceNonce) {
        return hmacSha256(proofKeyK, PROOF_DEVICE_LABEL, clientNonce, deviceNonce);
    }

    public static byte[] computeClientProofMac(byte[] proofKeyK, byte[] clientNonce, byte[] deviceNonce) {
        return hmacSha256(proofKeyK, PROOF_CLIENT_LABEL, clientNonce, deviceNonce);
    }

    public static byte[] encodeProofResponse(byte[] deviceNonce, byte[] deviceMac) {
        byte[] out = new byte[2 + deviceNonce.length + deviceMac.length];
        out[0] = (byte) CMD_TOKEN_PROOF;
        out[1] = 0x01;
        System.arraycopy(deviceNonce, 0, out, 2, deviceNonce.length);
        System.arraycopy(deviceMac, 0, out, 2 + deviceNonce.length, deviceMac.length);
        return out;
    }

    public static byte[] encodeProofResult(boolean matched) {
        return new byte[]{(byte) CMD_TOKEN_PROOF, 0x03, (byte) (matched ? 1 : 0)};
    }

    // =========================================================================
    // Session Seal v1 (command 0x89)
    // =========================================================================

    public static final class SealKeys {
        public final byte[] encKey;
        public final byte[] macKey;

        public SealKeys(byte[] encKey, byte[] macKey) {
            this.encKey = encKey;
            this.macKey = macKey;
        }
    }

    public static SealKeys deriveSealKeys(byte[] proofKeyK, byte[] clientNonce, byte[] deviceNonce, String nodeId) {
        byte[] nodeBytes = nodeId.getBytes(StandardCharsets.UTF_8);
        byte[] info = new byte[clientNonce.length + deviceNonce.length + nodeBytes.length];
        System.arraycopy(clientNonce, 0, info, 0, clientNonce.length);
        System.arraycopy(deviceNonce, 0, info, clientNonce.length, deviceNonce.length);
        System.arraycopy(nodeBytes, 0, info, clientNonce.length + deviceNonce.length, nodeBytes.length);
        byte[] okm = hkdfSha256(SEAL_SALT, proofKeyK, info, 64);
        return new SealKeys(Arrays.copyOfRange(okm, 0, 32), Arrays.copyOfRange(okm, 32, 64));
    }

    public static byte[] sealMessage(SealKeys keys, int direction, long counter, byte[] plaintext) {
        byte[] dirByte = new byte[]{(byte) (direction & 0xFF)};
        byte[] ctrBe = be32(counter);
        byte[] ct = xorKeystream(keys.encKey, dirByte, ctrBe, plaintext);
        byte[] lenBe = be32(ct.length);
        byte[] fullTag = hmacSha256(keys.macKey, SEAL_TAG_LABEL, dirByte, ctrBe, lenBe, ct);
        byte[] out = new byte[4 + ct.length + 16];
        System.arraycopy(ctrBe, 0, out, 0, 4);
        System.arraycopy(ct, 0, out, 4, ct.length);
        System.arraycopy(fullTag, 0, out, 4 + ct.length, 16);
        return out;
    }

    public static final class UnsealedResult {
        public final long counter;
        public final byte[] plaintext;

        public UnsealedResult(long counter, byte[] plaintext) {
            this.counter = counter;
            this.plaintext = plaintext;
        }
    }

    /** Verifies tag in constant time and decrypts a sealed v1 message; returns null if invalid. */
    public static UnsealedResult openMessage(SealKeys keys, int direction, byte[] sealed) {
        if (sealed == null || sealed.length <= 20) return null; // 4 counter + >=1 plaintext + 16 tag
        long counter = readBe32(sealed, 0);
        int ctLen = sealed.length - 20;
        byte[] ct = Arrays.copyOfRange(sealed, 4, 4 + ctLen);
        byte[] gotTag = Arrays.copyOfRange(sealed, 4 + ctLen, sealed.length);

        byte[] dirByte = new byte[]{(byte) (direction & 0xFF)};
        byte[] ctrBe = be32(counter);
        byte[] lenBe = be32(ctLen);
        byte[] expectedFull = hmacSha256(keys.macKey, SEAL_TAG_LABEL, dirByte, ctrBe, lenBe, ct);
        byte[] expectedTag = Arrays.copyOfRange(expectedFull, 0, 16);
        if (!MessageDigest.isEqual(gotTag, expectedTag)) {
            return null;
        }
        byte[] pt = xorKeystream(keys.encKey, dirByte, ctrBe, ct);
        return new UnsealedResult(counter, pt);
    }

    private static byte[] xorKeystream(byte[] encKey, byte[] dirByte, byte[] ctrBe, byte[] input) {
        byte[] out = new byte[input.length];
        int off = 0;
        long blockIdx = 0;
        while (off < input.length) {
            byte[] ks = hmacSha256(encKey, SEAL_STREAM_LABEL, dirByte, ctrBe, be32(blockIdx));
            int n = Math.min(ks.length, input.length - off);
            for (int i = 0; i < n; i++) {
                out[off + i] = (byte) (input[off + i] ^ ks[i]);
            }
            off += n;
            blockIdx++;
        }
        return out;
    }

    // =========================================================================
    // Live Call Subtitles (command 0x87)
    // =========================================================================

    public static final class SubtitleWord {
        public final long showAt;
        public final String text;
        public final int byteOffset;

        public SubtitleWord(long showAt, String text, int byteOffset) {
            this.showAt = showAt;
            this.text = text;
            this.byteOffset = byteOffset;
        }
    }

    public static final class SubtitleMessage {
        public final int subCmd;
        public int version;
        public int flags;
        public int lines;
        public int charsPerLine;
        public int maxWordsBytes;
        public boolean active;
        public int timing;
        public int replyId;
        public int offset;
        public long showAt;
        public int reason;
        public long playoutMs;
        public final List<SubtitleWord> words = new ArrayList<>();

        public SubtitleMessage(int subCmd) {
            this.subCmd = subCmd;
        }
    }

    public static byte[] encodeSubtitleCapabilities(int flags, int lines, int charsPerLine, int maxWordsBytes) {
        byte[] out = new byte[8];
        out[0] = (byte) CMD_SUBTITLE;
        out[1] = 0x01;
        out[2] = 0x01; // version 1
        out[3] = (byte) (flags & 0xFF);
        out[4] = (byte) (lines & 0xFF);
        out[5] = (byte) (charsPerLine & 0xFF);
        out[6] = (byte) (maxWordsBytes & 0xFF);
        out[7] = (byte) ((maxWordsBytes >> 8) & 0xFF);
        return out;
    }

    /** Parses a raw command 0x87 subtitle Control payload; returns null if malformed. */
    public static SubtitleMessage parseSubtitle(byte[] raw) {
        if (raw == null || raw.length < 2 || (raw[0] & 0xFF) != CMD_SUBTITLE) return null;
        int sub = raw[1] & 0xFF;
        SubtitleMessage m = new SubtitleMessage(sub);
        switch (sub) {
            case 0x00: // request_capabilities
                return raw.length == 2 ? m : null;
            case 0x01: // capabilities
                if (raw.length != 8) return null;
                m.version = raw[2] & 0xFF;
                if (m.version != 1) return null;
                m.flags = raw[3] & 0xFF;
                m.lines = raw[4] & 0xFF;
                m.charsPerLine = raw[5] & 0xFF;
                m.maxWordsBytes = readLe16(raw, 6);
                return m;
            case 0x02: // state
                if (raw.length != 4) return null;
                int act = raw[2] & 0xFF;
                int tim = raw[3] & 0xFF;
                if ((act != 0 && act != 1) || (tim != 0 && tim != 1)) return null;
                m.active = (act == 1);
                m.timing = tim;
                return m;
            case 0x03: // words
                if (raw.length < 8) return null;
                m.replyId = readLe16(raw, 2);
                m.flags = raw[4] & 0xFF;
                m.offset = readLe16(raw, 5);
                int count = raw[7] & 0xFF;
                if (count == 0) return null;
                int pos = 8;
                int byteOff = m.offset;
                for (int i = 0; i < count; i++) {
                    if (pos + 5 > raw.length) return null;
                    long showAt = readLe32(raw, pos);
                    int wLen = raw[pos + 4] & 0xFF;
                    pos += 5;
                    if (wLen == 0 || pos + wLen > raw.length) return null;
                    String txt = new String(raw, pos, wLen, StandardCharsets.UTF_8);
                    pos += wLen;
                    m.words.add(new SubtitleWord(showAt, txt, byteOff));
                    byteOff += wLen;
                }
                return pos == raw.length ? m : null;
            case 0x04: // reply_end
                if (raw.length != 8) return null;
                m.replyId = readLe16(raw, 2);
                m.showAt = readLe32(raw, 4);
                return m;
            case 0x05: // clear
                if (raw.length != 5) return null;
                m.replyId = readLe16(raw, 2);
                m.reason = raw[4] & 0xFF;
                return m.reason <= 3 ? m : null;
            case 0x06: // clock
                if (raw.length != 8) return null;
                m.replyId = readLe16(raw, 2);
                m.playoutMs = readLe32(raw, 4);
                return m;
            default:
                return null;
        }
    }

    /** Stateful word-by-word timed reveal engine matching `mg-subtitle-v1.json`. */
    public static final class SubtitleRevealEngine {
        private boolean active = false;
        private int timing = 0; // 0 = frame domain, 1 = ms domain
        private int currentReplyId = -1;
        private final List<SubtitleWord> words = new ArrayList<>();
        private long frameHigh = 0L;
        private int lastFrame16 = -1;
        private long shownFrame32 = 0L;
        private long lastKnownClockMs = 0L;
        private boolean hasShownFrame = false;

        public boolean onMessage(byte[] raw) {
            SubtitleMessage m = parseSubtitle(raw);
            if (m == null) return false;
            if (m.subCmd == 0x02) {
                active = m.active;
                timing = m.timing;
                if (!active) clearAll();
                return true;
            }
            if (!active) return true;
            if (m.subCmd == 0x03) {
                if (currentReplyId != m.replyId) {
                    words.clear();
                    currentReplyId = m.replyId;
                    lastKnownClockMs = 0L;
                }
                if ((m.flags & 0x02) != 0) { // REPLACE from m.offset
                    words.removeIf(w -> w.byteOffset >= m.offset);
                }
                words.addAll(m.words);
                return true;
            }
            if (m.subCmd == 0x05) { // clear
                if (m.replyId == 0 || m.replyId == currentReplyId) {
                    clearAll();
                }
                return true;
            }
            if (m.subCmd == 0x06) { // clock
                if (m.replyId == currentReplyId) {
                    lastKnownClockMs = m.playoutMs;
                }
                return true;
            }
            return true;
        }

        public long onFrameReceived(int frame16) {
            int f = frame16 & 0xFFFF;
            if (lastFrame16 >= 0 && ((f - lastFrame16) & 0xFFFF) > 0x8000) {
                // Out of order slightly behind; ignore wrap
            } else if (lastFrame16 >= 0 && f < lastFrame16) {
                frameHigh += 0x10000L;
            }
            lastFrame16 = f;
            return frameHigh + f;
        }

        public void onFrameShown(int frame16) {
            int f = frame16 & 0xFFFF;
            long candidate = frameHigh + f;
            if (lastFrame16 >= 0 && f > lastFrame16 && (f - lastFrame16) > 0x8000) {
                candidate = Math.max(0L, frameHigh - 0x10000L) + f;
            }
            shownFrame32 = candidate;
            hasShownFrame = true;
        }

        public String getRevealedText() {
            if (!active || words.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (SubtitleWord w : words) {
                if (w.showAt == SUBTITLE_SHOW_NOW) {
                    sb.append(w.text);
                } else if (timing == 0) {
                    if (hasShownFrame && shownFrame32 >= w.showAt) sb.append(w.text);
                } else {
                    if (lastKnownClockMs >= w.showAt) sb.append(w.text);
                }
            }
            return sb.toString();
        }

        private void clearAll() {
            words.clear();
            currentReplyId = -1;
            lastKnownClockMs = 0L;
        }
    }

    // =========================================================================
    // Haptics Parser & 10s / 60s Duty-Budget Tracker (command 0x1e)
    // =========================================================================

    public static final class HapticPlayRequest {
        public final int id;
        public final int flags;
        public final int strengthPct;
        public final int repeatCount;
        public final int[] stepsMs; // alternating on, off, on, ...

        public HapticPlayRequest(int id, int flags, int strengthPct, int repeatCount, int[] stepsMs) {
            this.id = id;
            this.flags = flags;
            this.strengthPct = strengthPct;
            this.repeatCount = repeatCount;
            this.stepsMs = stepsMs;
        }
    }

    /** Parses `mg_command_device_action` haptic_play (`1e 0f ...`). Returns null if invalid/out of bounds. */
    public static HapticPlayRequest parseHapticPlay(byte[] raw, int minOnMs, int maxOnMs) {
        if (raw == null || raw.length < 10 || (raw[0] & 0xFF) != CMD_DEVICE_ACTION || (raw[1] & 0xFF) != 0x0F) {
            return null;
        }
        int id = raw[4] & 0xFF;
        int flags = raw[5] & 0xFF;
        int strength = raw[6] & 0xFF;
        int repeat = raw[7] & 0xFF;
        if (repeat == 0) return null;
        int kind = raw[8] & 0xFF;
        int[] baseSteps;
        if (kind == 1) { // preset
            if (raw.length != 10) return null;
            int preset = raw[9] & 0xFF;
            switch (preset) {
                case 1: baseSteps = new int[]{Math.max(minOnMs, 50)}; break; // tap
                case 2: baseSteps = new int[]{Math.max(minOnMs, 50), 120, Math.max(minOnMs, 50)}; break; // double
                case 3: baseSteps = new int[]{Math.min(maxOnMs, 400)}; break; // long
                case 4: baseSteps = new int[]{Math.min(maxOnMs, 400), 200, Math.min(maxOnMs, 400)}; break; // ring
                default: return null;
            }
        } else if (kind == 2) { // explicit timing list (uint16 LE ms)
            int count = raw[9] & 0xFF;
            if (count == 0 || raw.length != 10 + count * 2) return null;
            baseSteps = new int[count];
            for (int i = 0; i < count; i++) {
                int ms = readLe16(raw, 10 + i * 2);
                if (i % 2 == 0) { // ON step
                    if (ms > maxOnMs) return null;
                    if (ms < minOnMs) ms = minOnMs;
                }
                baseSteps[i] = ms;
            }
        } else {
            return null;
        }
        return new HapticPlayRequest(id, flags, strength, repeat, baseSteps);
    }

    public static byte[] encodeHapticStatus(int id, int state, int reason) {
        return new byte[]{(byte) CMD_DEVICE_ACTION, 0x0F, (byte) (id & 0xFF), (byte) (state & 0xFF), (byte) (reason & 0xFF)};
    }

    // =========================================================================
    // Video Frame Header (`0x56`) & RGB565 Zlib Still Patch Decoder
    // =========================================================================

    public static final class VideoFrameHeader {
        public final boolean keyframe;
        public final int flags;
        public final int frameNum;
        public final int length;

        public VideoFrameHeader(int flags, int frameNum, int length) {
            this.flags = flags;
            this.keyframe = (flags & 0x01) != 0;
            this.frameNum = frameNum;
            this.length = length;
        }
    }

    public static VideoFrameHeader parseVideoFrameHeader(byte[] buf, int off) {
        if (buf == null || buf.length - off < 8 || (buf[off] & 0xFF) != 0x56) return null;
        int flags = buf[off + 1] & 0xFF;
        int frameNum = readLe16(buf, off + 2);
        long len = readLe32(buf, off + 4);
        if (len <= 0 || len > 256 * 1024) return null;
        return new VideoFrameHeader(flags, frameNum, (int) len);
    }

    /** Decompresses a zlib-compressed RGB565 still patch (`mg_video_frame_still`) into raw RGB565 bytes. */
    public static byte[] decompressZlibStill(byte[] compressed, int maxOutBytes) {
        if (compressed == null || compressed.length == 0) return null;
        Inflater inf = new Inflater();
        try {
            inf.setInput(compressed);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] tmp = new byte[4096];
            while (!inf.finished() && baos.size() < maxOutBytes) {
                int n = inf.inflate(tmp);
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break;
                } else {
                    baos.write(tmp, 0, Math.min(n, maxOutBytes - baos.size()));
                }
            }
            return baos.toByteArray();
        } catch (Exception e) {
            return null;
        } finally {
            inf.end();
        }
    }

    // =========================================================================
    // Hex & Byte Helpers
    // =========================================================================

    public static byte[] be32(long v) {
        return new byte[]{
                (byte) ((v >>> 24) & 0xFF),
                (byte) ((v >>> 16) & 0xFF),
                (byte) ((v >>> 8) & 0xFF),
                (byte) (v & 0xFF)
        };
    }

    public static long readBe32(byte[] b, int off) {
        return ((b[off] & 0xFFL) << 24)
                | ((b[off + 1] & 0xFFL) << 16)
                | ((b[off + 2] & 0xFFL) << 8)
                | (b[off + 3] & 0xFFL);
    }

    public static int readLe16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    public static long readLe32(byte[] b, int off) {
        return (b[off] & 0xFFL)
                | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16)
                | ((b[off + 3] & 0xFFL) << 24);
    }

    public static String toHex(byte[] b) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            int v = b[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    public static byte[] fromHex(String s) {
        if (s == null || s.isEmpty()) return new byte[0];
        int len = s.length() / 2;
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
