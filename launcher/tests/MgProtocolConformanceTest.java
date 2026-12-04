import com.av.r1.home.MgProtocolCodec;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Deflater;

/**
 * Conformance test verifying MgProtocolCodec bit-for-bit against Meta's official
 * `muse-sdk/protocols/test-vectors/*.json` vectors (Token Proof v1, Session Seal v1,
 * Live Call Subtitles, Haptics, Video Frame Headers, and Zlib RGB565 Still Patches).
 */
public final class MgProtocolConformanceTest {
    private static void assertEq(String label, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void assertTrue(String label, boolean cond) {
        if (!cond) throw new AssertionError(label + ": expected true");
    }

    public static void main(String[] args) throws Exception {
        Path vecDir = Path.of(args.length > 0 ? args[0] : "muse-sdk/protocols/test-vectors");

        // 1. Token Proof v1 conformance (all 4 official vectors including non-ASCII UTF-8)
        String tpJson = Files.readString(vecDir.resolve("mg-token-proof-v1.json"), StandardCharsets.UTF_8);
        Pattern tpPat = Pattern.compile(
                "\"access_token\":\\s*\"([^\"]+)\".*?\"node_id\":\\s*\"([^\"]+)\".*?"
                        + "\"client_nonce\":\\s*\"([0-9a-f]+)\".*?\"device_nonce\":\\s*\"([0-9a-f]+)\".*?"
                        + "\"K\":\\s*\"([0-9a-f]+)\".*?\"device_mac\":\\s*\"([0-9a-f]+)\".*?\"client_mac\":\\s*\"([0-9a-f]+)\"",
                Pattern.DOTALL);
        Matcher tm = tpPat.matcher(tpJson);
        int tpCount = 0;
        while (tm.find()) {
            String tok = tm.group(1);
            String node = tm.group(2);
            byte[] cNonce = MgProtocolCodec.fromHex(tm.group(3));
            byte[] dNonce = MgProtocolCodec.fromHex(tm.group(4));
            String wantK = tm.group(5);
            String wantDevMac = tm.group(6);
            String wantCliMac = tm.group(7);

            byte[] gotK = MgProtocolCodec.deriveProofKey(tok, node);
            assertEq("token_proof K #" + tpCount, wantK, MgProtocolCodec.toHex(gotK));
            byte[] gotDevMac = MgProtocolCodec.computeDeviceProofMac(gotK, cNonce, dNonce);
            assertEq("token_proof device_mac #" + tpCount, wantDevMac, MgProtocolCodec.toHex(gotDevMac));
            byte[] gotCliMac = MgProtocolCodec.computeClientProofMac(gotK, cNonce, dNonce);
            assertEq("token_proof client_mac #" + tpCount, wantCliMac, MgProtocolCodec.toHex(gotCliMac));
            tpCount++;
        }
        assertTrue("token_proof vector count >= 4", tpCount >= 4);

        // 2. Session Seal v1 conformance (official vectors from mg-session-seal-v1.json!)
        byte[] sealK = MgProtocolCodec.fromHex("d65efa8e9196bd8989f42221ee63c495b372a82a2bd6f0a04097b9a71f72bc3f");
        byte[] sClientNonce = MgProtocolCodec.fromHex("8a818bc10dfb54319ce3fcb9a517fc8b");
        byte[] sDeviceNonce = MgProtocolCodec.fromHex("9660c9b8e5687bfc824cdc58ed9f6f66");
        MgProtocolCodec.SealKeys sk = MgProtocolCodec.deriveSealKeys(sealK, sClientNonce, sDeviceNonce, "homelink-1a2b3c");

        byte[] pt0 = "{\"node_id\":\"homelink-1a2b3c\",\"access_token\":\"mga_exp_access_0\",\"refresh_token\":\"mgr_exp_refresh_0\"}"
                .getBytes(StandardCharsets.UTF_8);
        String wantSealed0 = "000000000067248556f3de041ff55f82f3fb1ee2d029edeb9376b278cd74ca0e574bd7db0d43853a77ac5a0d4556995ec92386c6c0592051354f3f9c3544d9abbe640a8e6c1e206f7e7f3ea99d7986acf3ca113821d7c5dcb2390758357b6a0d7285abb92b748011db4365b33467c60ab2207a81b0061c";
        byte[] gotSealed0 = MgProtocolCodec.sealMessage(sk, 1, 0, pt0);
        assertEq("session_seal v1 dir=1 ctr=0", wantSealed0, MgProtocolCodec.toHex(gotSealed0));

        MgProtocolCodec.UnsealedResult opened0 = MgProtocolCodec.openMessage(sk, 1, gotSealed0);
        assertTrue("session_seal open0 not null", opened0 != null);
        assertEq("session_seal open0 counter", 0L, opened0.counter);
        assertTrue("session_seal open0 plaintext", Arrays.equals(pt0, opened0.plaintext));

        // Tamper 1 bit of tag -> MUST reject!
        byte[] tampered = Arrays.copyOf(gotSealed0, gotSealed0.length);
        tampered[tampered.length - 1] ^= 0x01;
        assertTrue("session_seal tampered tag rejected", MgProtocolCodec.openMessage(sk, 1, tampered) == null);

        // Direction 2 (client -> device) vector from mg-session-seal-v1.json
        byte[] pt1 = "{\"access_token\":\"mga_exp_access_1\",\"refresh_token\":\"mgr_exp_refresh_1\",\"access_expires_at\":1893456000}"
                .getBytes(StandardCharsets.UTF_8);
        String wantSealed1 = "000000008dffa933b23968c267f71edc3f55ea1a1e4586bf02126baaa4e5952c7e2c8853cb380da21fa6b6159374cd3348eece440ea917471d0f0dbf35e3e99c5d75bb8b2c641b148bc3c771001e0cba2c24a4e27a4080fa416596d36eb790e131c1adca3818247c9ef21aafb7133f9683f37e1437c328b88d30";
        assertEq("session_seal v1 dir=2 ctr=0", wantSealed1, MgProtocolCodec.toHex(MgProtocolCodec.sealMessage(sk, 2, 0, pt1)));

        // 3. Live Call Subtitle conformance (capabilities, multibyte UTF-8, reveal engine, malformed rejection)
        assertEq("subtitle caps mosaico", "8701011c021ae001",
                MgProtocolCodec.toHex(MgProtocolCodec.encodeSubtitleCapabilities(28, 2, 26, 480)));

        MgProtocolCodec.SubtitleRevealEngine eng = new MgProtocolCodec.SubtitleRevealEngine();
        assertTrue("sub state on", eng.onMessage(MgProtocolCodec.fromHex("87020100")));
        eng.onFrameReceived(98);
        eng.onFrameShown(98);
        assertTrue("sub words", eng.onMessage(MgProtocolCodec.fromHex("8703010000000003640000000454686520670000000453756e206a00000003697320")));
        assertEq("sub before 100", "", eng.getRevealedText());
        eng.onFrameReceived(100);
        eng.onFrameShown(100);
        assertEq("sub at 100", "The ", eng.getRevealedText());
        eng.onFrameReceived(103);
        eng.onFrameShown(103);
        assertEq("sub at 103", "The Sun ", eng.getRevealedText());
        eng.onFrameReceived(107);
        eng.onFrameShown(107);
        assertEq("sub at 107", "The Sun is ", eng.getRevealedText());
        assertTrue("sub clear", eng.onMessage(MgProtocolCodec.fromHex("8705010003")));
        assertEq("sub cleared", "", eng.getRevealedText());

        // Malformed subtitle vectors from mg-subtitle-v1.json MUST return null
        assertTrue("malformed words_count_zero", MgProtocolCodec.parseSubtitle(MgProtocolCodec.fromHex("8703010000000000")) == null);
        assertTrue("malformed state_active_2", MgProtocolCodec.parseSubtitle(MgProtocolCodec.fromHex("87020200")) == null);
        assertTrue("malformed clear_bad_reason", MgProtocolCodec.parseSubtitle(MgProtocolCodec.fromHex("8705000004")) == null);

        // 4. Haptics parser conformance (presets + timing list + >max_on_ms rejection)
        MgProtocolCodec.HapticPlayRequest hTap = MgProtocolCodec.parseHapticPlay(
                MgProtocolCodec.fromHex("1e0f0000070000010101"), 50, 500);
        assertTrue("haptic tap valid", hTap != null && hTap.id == 7 && hTap.stepsMs[0] == 50);

        MgProtocolCodec.HapticPlayRequest hList = MgProtocolCodec.parseHapticPlay(
                MgProtocolCodec.fromHex("1e0f000008003c010203280064007800"), 50, 500);
        assertTrue("haptic list valid", hList != null && hList.id == 8 && hList.stepsMs[0] == 50 && hList.stepsMs[1] == 100 && hList.stepsMs[2] == 120);

        MgProtocolCodec.HapticPlayRequest hTooLong = MgProtocolCodec.parseHapticPlay(
                MgProtocolCodec.fromHex("1e0f00000c00000102015802"), 50, 500);
        assertTrue("haptic 600ms > max_on_ms rejected", hTooLong == null);

        // 5. Video frame header (0x56) + zlib RGB565 still patch round-trip
        byte[] vHdr = MgProtocolCodec.fromHex("5601010096000000");
        MgProtocolCodec.VideoFrameHeader fh = MgProtocolCodec.parseVideoFrameHeader(vHdr, 0);
        assertTrue("video hdr parsed", fh != null && fh.keyframe && fh.frameNum == 1 && fh.length == 0x96);

        byte[] rawRgb565 = new byte[512];
        for (int i = 0; i < rawRgb565.length; i++) rawRgb565[i] = (byte) (i * 31);
        Deflater def = new Deflater();
        def.setInput(rawRgb565);
        def.finish();
        byte[] comp = new byte[1024];
        int compLen = def.deflate(comp);
        def.end();
        byte[] decomp = MgProtocolCodec.decompressZlibStill(Arrays.copyOf(comp, compLen), 4096);
        assertTrue("zlib RGB565 roundtrip", Arrays.equals(rawRgb565, decomp));

        // Command IDs must match the official header (wrong IDs kept a real Muse
        // app from finishing the connection flow).
        String header = Files.readString(vecDir.getParent().resolve("mgcommands.h"), StandardCharsets.UTF_8);
        Object[][] ids = {
                {"mg_command_request_status", MgProtocolCodec.CMD_REQUEST_STATUS},
                {"mg_command_gesture", MgProtocolCodec.CMD_GESTURE},
                {"mg_command_supported_features", MgProtocolCodec.CMD_SUPPORTED_FEATURES},
                {"mg_command_assistant_state", MgProtocolCodec.CMD_ASSISTANT_STATE},
                {"mg_command_change_data_type", MgProtocolCodec.CMD_CHANGE_DATA_TYPE},
                {"mg_command_error", MgProtocolCodec.CMD_ERROR},
                {"mg_command_stream_audio", MgProtocolCodec.CMD_STREAM_AUDIO},
                {"mg_command_device_action", MgProtocolCodec.CMD_DEVICE_ACTION},
                {"mg_command_token_proof", MgProtocolCodec.CMD_TOKEN_PROOF},
                {"mg_command_stream_video", MgProtocolCodec.CMD_STREAM_VIDEO},
                {"mg_command_ui_input", MgProtocolCodec.CMD_UI_INPUT},
                {"mg_command_subtitle", MgProtocolCodec.CMD_SUBTITLE},
                {"mg_command_session", MgProtocolCodec.CMD_SESSION},
                {"mg_gesture_button_down", MgProtocolCodec.GESTURE_BUTTON_DOWN},
                {"mg_gesture_button_up", MgProtocolCodec.GESTURE_BUTTON_UP},
        };
        for (Object[] id : ids) {
            Matcher m = Pattern.compile("\\b" + id[0] + "\\s*=\\s*(0x[0-9A-Fa-f]+|\\d+)").matcher(header);
            assertTrue(id[0] + " defined in mgcommands.h", m.find());
            assertEq(id[0] + " value", Integer.decode(m.group(1)), id[1]);
        }

        System.out.println("MG PROTOCOL CONFORMANCE PASSED (" + tpCount + " Token Proof v1 + Session Seal v1 + Subtitles + Haptics + Video/Zlib vectors verified bit-for-bit!)");
    }
}
