package com.av.r1.home;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Low-latency hardware MediaCodec video surface view supporting H.264 Annex-B (`video/avc`)
 * and VP8 (`video/x-vnd.on2.vp8`) streams for Muse Live Video Calls (Phase 3) and
 * Wi-Fi/BLE Video Mirror (Phase 4). Zero external dependencies.
 */
public final class MuseVideoView extends SurfaceView implements SurfaceHolder.Callback {
    private static final String TAG = "MuseVideoView";

    private final ArrayBlockingQueue<byte[]> frameQueue = new ArrayBlockingQueue<>(20);
    private volatile boolean surfaceReady = false;
    private volatile boolean running = false;
    private volatile String mimeType = MediaFormat.MIMETYPE_VIDEO_AVC;
    private volatile int initWidth = 480;
    private volatile int initHeight = 640;
    private volatile boolean awaitingKeyframe = true;
    private Thread decodeThread;

    public MuseVideoView(Context ctx) {
        super(ctx);
        getHolder().addCallback(this);
    }

    public void configure(String mime, int width, int height) {
        String nextMime = (mime != null && !mime.isEmpty()) ? mime : MediaFormat.MIMETYPE_VIDEO_AVC;
        boolean changed = !nextMime.equals(this.mimeType) || width != this.initWidth || height != this.initHeight;
        this.mimeType = nextMime;
        if (width > 0) this.initWidth = width;
        if (height > 0) this.initHeight = height;
        if (changed && running) {
            stopDecoder();
            if (surfaceReady) startDecoder();
        }
    }

    public void resetStream() {
        frameQueue.clear();
        awaitingKeyframe = true;
    }

    public boolean needsKeyframe() {
        return awaitingKeyframe;
    }

    /** Push one H.264 Annex-B access unit or VP8 frame (nonblocking; drops stale frames under load). */
    public void pushUnit(byte[] unit) {
        if (unit == null || unit.length == 0) return;
        if (MediaFormat.MIMETYPE_VIDEO_AVC.equals(mimeType) && awaitingKeyframe) {
            if (!isH264KeyframeOrConfig(unit)) return;
            awaitingKeyframe = false;
        } else if (MediaFormat.MIMETYPE_VIDEO_VP8.equals(mimeType) && awaitingKeyframe) {
            if ((unit[0] & 0x01) != 0) return; // VP8 bit 0 == 0 means keyframe
            awaitingKeyframe = false;
        }
        if (!frameQueue.offer(unit)) {
            frameQueue.poll();
            frameQueue.offer(unit);
        }
    }

    private static boolean isH264KeyframeOrConfig(byte[] data) {
        for (int i = 0; i < data.length - 4; i++) {
            if (data[i] == 0 && data[i + 1] == 0) {
                int nalIdx = -1;
                if (data[i + 2] == 1) nalIdx = i + 3;
                else if (data[i + 2] == 0 && data[i + 3] == 1 && i + 4 < data.length) nalIdx = i + 4;
                if (nalIdx >= 0 && nalIdx < data.length) {
                    int nalType = data[nalIdx] & 0x1F;
                    if (nalType == 5 || nalType == 7 || nalType == 8) return true;
                }
            }
        }
        return false;
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        startDecoder();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        stopDecoder();
    }

    public void startDecoder() {
        if (running || !surfaceReady) return;
        running = true;
        // Frames can be queued before the surface exists (the first keyframe
        // included). Only wait for a new keyframe if nothing is queued, or the
        // queued keyframe would be followed by dropped frames and a freeze.
        if (frameQueue.isEmpty()) awaitingKeyframe = true;
        decodeThread = new Thread(this::decodeLoop, "r1-video-dec");
        decodeThread.setDaemon(true);
        decodeThread.start();
    }

    public void stopDecoder() {
        running = false;
        frameQueue.clear();
        Thread t = decodeThread;
        decodeThread = null;
        if (t != null) {
            t.interrupt();
            try { t.join(400); } catch (InterruptedException ignored) { }
        }
    }

    private void decodeLoop() {
        MediaCodec codec = null;
        try {
            Surface surface = getHolder().getSurface();
            if (surface == null || !surface.isValid()) return;

            codec = MediaCodec.createDecoderByType(mimeType);
            MediaFormat fmt = MediaFormat.createVideoFormat(mimeType, initWidth, initHeight);
            try { fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1); } catch (Exception ignored) { }
            codec.configure(fmt, surface, null, 0);
            codec.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long ptsUs = 0L;

            while (running && surfaceReady) {
                byte[] unit = frameQueue.poll(30, TimeUnit.MILLISECONDS);
                if (unit != null) {
                    int inIdx = codec.dequeueInputBuffer(15_000L);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            inBuf.clear();
                            int len = Math.min(unit.length, inBuf.remaining());
                            inBuf.put(unit, 0, len);
                            codec.queueInputBuffer(inIdx, 0, len, ptsUs, 0);
                            ptsUs += 40_000L; // ~25 fps nominal presentation spacing
                        }
                    }
                }
                while (running) {
                    int outIdx = codec.dequeueOutputBuffer(info, 0L);
                    if (outIdx >= 0) {
                        codec.releaseOutputBuffer(outIdx, true);
                    } else {
                        break;
                    }
                }
            }
        } catch (InterruptedException ignored) {
        } catch (Exception e) {
            Log.w(TAG, "video decoder error (" + mimeType + "): " + e.getMessage());
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) { }
                try { codec.release(); } catch (Exception ignored) { }
            }
        }
    }
}
