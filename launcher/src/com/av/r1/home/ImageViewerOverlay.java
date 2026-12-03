package com.av.r1.home;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Full-screen image display overlay for Muse's `display.show_image` command (fetched from VM /fs/raw).
 */
public final class ImageViewerOverlay extends FrameLayout {
    private final ImageView imageView;
    private final TextView captionTv;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable autoHide = this::hide;
    private Bitmap currentBmp;

    public ImageViewerOverlay(Context ctx) {
        super(ctx);
        setBackgroundColor(0xF8050507);
        setClickable(true);
        setFocusable(true);

        imageView = new ImageView(ctx);
        imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        addView(imageView, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        captionTv = new TextView(ctx);
        captionTv.setTextColor(0xFFF5F2EB);
        captionTv.setBackgroundColor(0xAA08080A);
        captionTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        captionTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        captionTv.setGravity(Gravity.CENTER);
        int pad = Math.round(10 * ctx.getResources().getDisplayMetrics().density);
        captionTv.setPadding(pad, pad / 2, pad, pad / 2);
        LayoutParams clp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.BOTTOM;
        addView(captionTv, clp);

        setOnClickListener(v -> hide());
        setVisibility(View.GONE);
    }

    public void showFromUrl(String fullUrl, String bearerToken, String caption, int durationMs) {
        ui.removeCallbacks(autoHide);
        captionTv.setText(caption != null && !caption.isEmpty() ? caption : "LOADING IMAGE…");
        captionTv.setVisibility(View.VISIBLE);
        setVisibility(View.VISIBLE);

        Thread t = new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(fullUrl).openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(12000);
                if (bearerToken != null && !bearerToken.isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
                }
                if (conn.getResponseCode() == 200) {
                    try (InputStream is = conn.getInputStream()) {
                        Bitmap bmp = BitmapFactory.decodeStream(is);
                        if (bmp != null) {
                            ui.post(() -> {
                                if (currentBmp != null && !currentBmp.isRecycled()) {
                                    currentBmp.recycle();
                                }
                                currentBmp = bmp;
                                imageView.setImageBitmap(bmp);
                                if (caption != null && !caption.isEmpty()) {
                                    captionTv.setText(caption);
                                    captionTv.setVisibility(View.VISIBLE);
                                } else {
                                    captionTv.setVisibility(View.GONE);
                                }
                                int hold = Math.max(2000, Math.min(60_000, durationMs));
                                ui.removeCallbacks(autoHide);
                                ui.postDelayed(autoHide, hold);
                            });
                            return;
                        }
                    }
                }
                ui.post(this::hide);
            } catch (Exception ignored) {
                ui.post(this::hide);
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "r1-img-viewer");
        t.setDaemon(true);
        t.start();
    }

    public void hide() {
        ui.removeCallbacks(autoHide);
        setVisibility(View.GONE);
    }
}
