package com.av.r1.home;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Lightweight Camera2 viewfinder + high-res (1280x960–1920x1440) JPEG snapshotter for SEE Mode.
 * Supports torch/flashlight toggle and tap-to-focus; always closes and disables torch when leaving SEE.
 */
public final class CameraCapture {
    private static final String TAG = "R1Camera";

    public interface SnapCallback {
        void onJpeg(byte[] jpeg);
    }

    private final Context ctx;
    private HandlerThread bgThread;
    private Handler bgHandler;
    private CameraDevice device;
    private CameraCaptureSession session;
    private Surface previewSurface;
    private SurfaceTexture headlessSurfaceTexture;
    private ImageReader jpegReader;
    private TextureView previewView;
    private volatile SnapCallback pendingSnap;
    private volatile byte[] lastJpeg;
    private volatile boolean torchEnabled = false;
    private volatile boolean flashAvailable = false;

    public CameraCapture(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public byte[] getLastJpeg() {
        return lastJpeg;
    }

    public boolean isTorchEnabled() {
        return torchEnabled;
    }

    public boolean isFlashAvailable() {
        return flashAvailable;
    }

    public boolean toggleTorch() {
        setTorch(!torchEnabled);
        return torchEnabled;
    }

    public void setTorch(boolean on) {
        torchEnabled = on;
        if (bgHandler != null) {
            bgHandler.post(this::applyPreviewRequest);
        }
    }

    public void triggerFocus() {
        if (device == null || session == null || previewSurface == null || bgHandler == null) return;
        bgHandler.post(() -> {
            try {
                CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                b.addTarget(previewSurface);
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                if (torchEnabled && flashAvailable) {
                    b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
                }
                session.capture(b.build(), null, bgHandler);
                bgHandler.postDelayed(this::applyPreviewRequest, 600L);
            } catch (Exception e) {
                Log.w(TAG, "triggerFocus failed: " + e.getMessage());
            }
        });
    }

    public void start(TextureView view) {
        this.previewView = view;
        if (bgThread == null) {
            bgThread = new HandlerThread("r1-cam");
            bgThread.start();
            bgHandler = new Handler(bgThread.getLooper());
        }
        if (view.isAvailable()) {
            openCamera(view.getSurfaceTexture());
        } else {
            view.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                    openCamera(st);
                }
                @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { }
                @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                    stop();
                    return true;
                }
                @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
            });
        }
    }

    public void startHeadless() {
        this.previewView = null;
        if (bgThread == null) {
            bgThread = new HandlerThread("r1-cam");
            bgThread.start();
            bgHandler = new Handler(bgThread.getLooper());
        }
        bgHandler.post(() -> {
            if (device != null) return;
            if (headlessSurfaceTexture == null) {
                headlessSurfaceTexture = new SurfaceTexture(10);
            }
            openCamera(headlessSurfaceTexture);
        });
    }

    public void captureOnce(SnapCallback cb) {
        pendingSnap = cb;
        if (device == null || session == null || jpegReader == null || bgHandler == null) {
            if (cb != null) cb.onJpeg(lastJpeg);
            return;
        }
        bgHandler.post(() -> {
            try {
                CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                b.addTarget(jpegReader.getSurface());
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                b.set(CaptureRequest.JPEG_QUALITY, (byte) 86);
                if (torchEnabled && flashAvailable) {
                    b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
                }
                session.capture(b.build(), null, bgHandler);
            } catch (Exception e) {
                Log.w(TAG, "captureOnce failed: " + e.getMessage());
                SnapCallback c = pendingSnap;
                pendingSnap = null;
                if (c != null) c.onJpeg(lastJpeg);
            }
        });
    }

    public void stop() {
        pendingSnap = null;
        torchEnabled = false;
        if (session != null) {
            try { session.close(); } catch (Exception ignored) { }
            session = null;
        }
        if (device != null) {
            try { device.close(); } catch (Exception ignored) { }
            device = null;
        }
        if (jpegReader != null) {
            try { jpegReader.close(); } catch (Exception ignored) { }
            jpegReader = null;
        }
        if (previewSurface != null) {
            try { previewSurface.release(); } catch (Exception ignored) { }
            previewSurface = null;
        }
        if (headlessSurfaceTexture != null) {
            try { headlessSurfaceTexture.release(); } catch (Exception ignored) { }
            headlessSurfaceTexture = null;
        }
        if (bgThread != null) {
            bgThread.quitSafely();
            bgThread = null;
            bgHandler = null;
        }
    }

    private void applyPreviewRequest() {
        if (device == null || session == null || previewSurface == null) return;
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(previewSurface);
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            b.set(CaptureRequest.FLASH_MODE,
                    (torchEnabled && flashAvailable)
                            ? CaptureRequest.FLASH_MODE_TORCH
                            : CaptureRequest.FLASH_MODE_OFF);
            session.setRepeatingRequest(b.build(), null, bgHandler);
        } catch (Exception e) {
            Log.w(TAG, "applyPreviewRequest error: " + e.getMessage());
        }
    }

    private static Size pickStillSize(CameraCharacteristics chars) {
        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return new Size(1280, 960);
        Size[] sizes = map.getOutputSizes(ImageFormat.JPEG);
        if (sizes == null || sizes.length == 0) return new Size(1280, 960);

        // Prefer crisp OCR-friendly 4:3 still between 1280x960 and 1920x1440 (~1.2–2.8 MP)
        Size best = null;
        int bestScore = Integer.MAX_VALUE;
        int targetPixels = 1600 * 1200;
        for (Size s : sizes) {
            int w = s.getWidth();
            int h = s.getHeight();
            if (w < 640 || h < 480 || w > 2048 || h > 1600) continue;
            int px = w * h;
            int score = Math.abs(px - targetPixels);
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best != null ? best : new Size(1280, 960);
    }

    private void openCamera(SurfaceTexture st) {
        if (device != null || bgHandler == null) return;
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            String[] ids = cm.getCameraIdList();
            if (ids.length == 0) return;
            String camId = ids[0];
            for (String id : ids) {
                Integer facing = cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    camId = id;
                    break;
                }
            }

            CameraCharacteristics chars = cm.getCameraCharacteristics(camId);
            Boolean hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            flashAvailable = Boolean.TRUE.equals(hasFlash);
            Size stillSize = pickStillSize(chars);
            Log.i(TAG, "Opening camera " + camId + " still=" + stillSize.getWidth() + "x" + stillSize.getHeight()
                    + " flash=" + flashAvailable);

            jpegReader = ImageReader.newInstance(stillSize.getWidth(), stillSize.getHeight(), ImageFormat.JPEG, 2);
            jpegReader.setOnImageAvailableListener(reader -> {
                try (Image img = reader.acquireLatestImage()) {
                    if (img == null) return;
                    ByteBuffer buf = img.getPlanes()[0].getBuffer();
                    byte[] bytes = new byte[buf.remaining()];
                    buf.get(bytes);
                    lastJpeg = bytes;
                    SnapCallback cb = pendingSnap;
                    pendingSnap = null;
                    if (cb != null) cb.onJpeg(bytes);
                } catch (Exception e) {
                    Log.w(TAG, "image read error: " + e.getMessage());
                }
            }, bgHandler);

            st.setDefaultBufferSize(640, 480);
            previewSurface = new Surface(st);

            cm.openCamera(camId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice cam) {
                    device = cam;
                    try {
                        cam.createCaptureSession(
                                Arrays.asList(previewSurface, jpegReader.getSurface()),
                                new CameraCaptureSession.StateCallback() {
                                    @Override public void onConfigured(CameraCaptureSession s) {
                                        session = s;
                                        applyPreviewRequest();
                                    }
                                    @Override public void onConfigureFailed(CameraCaptureSession s) { }
                                },
                                bgHandler);
                    } catch (Exception e) {
                        Log.w(TAG, "createCaptureSession failed: " + e.getMessage());
                    }
                }
                @Override public void onDisconnected(CameraDevice cam) { cam.close(); device = null; }
                @Override public void onError(CameraDevice cam, int err) { cam.close(); device = null; }
            }, bgHandler);
        } catch (SecurityException se) {
            Log.e(TAG, "CAMERA permission missing");
        } catch (Exception e) {
            Log.e(TAG, "openCamera error: " + e.getMessage());
        }
    }
}
