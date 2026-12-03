package com.av.r1.home;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;

/**
 * Tactile Scroll-Wheel Mini-Game (Neon Breaker / Pinball) — built for Rabbit R1's physical wheel!
 * Roll the wheel to glide the amber paddle, press side button or tap to launch / turbo-nudge.
 */
public final class WheelPinballOverlay extends View {
    public interface Listener {
        void onGameTickHaptic(boolean heavy);
        void onClose();
    }

    private static final int COLS = 6;
    private static final int ROWS = 4;

    private final Paint bgPaint = new Paint();
    private final Paint brickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint paddlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ballPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final boolean[] bricks = new boolean[COLS * ROWS];
    private final int[] rowColors = {0xFFFF5E57, 0xFFE8A838, 0xFF5CE1A6, 0xFF66B8FF};

    private Listener listener;
    private float paddleX = 0.5f;
    private float ballX = 0.5f, ballY = 0.72f;
    private float vx = 0.0085f, vy = -0.0115f;
    private boolean launched = false;
    private int score = 0;
    private int bestScore = 0;
    private int lives = 3;
    private boolean running = false;

    private final Runnable loop = new Runnable() {
        @Override public void run() {
            if (!running || getVisibility() != View.VISIBLE) return;
            stepPhysics();
            invalidate();
            ui.postDelayed(this, 16L);
        }
    };

    public WheelPinballOverlay(Context ctx) {
        super(ctx);
        bgPaint.setColor(0xFA07070A);
        paddlePaint.setColor(0xFFE8A838);
        ballPaint.setColor(0xFFF5F2EB);
        textPaint.setColor(0xFFF5F2EB);
        textPaint.setTypeface(Typeface.MONOSPACE);
        dimPaint.setColor(0xFF7D776E);
        dimPaint.setTypeface(Typeface.MONOSPACE);
        setClickable(true);
        setFocusable(true);
        setVisibility(View.GONE);
    }

    public void open(Listener l) {
        this.listener = l;
        resetGame();
        setVisibility(View.VISIBLE);
        running = true;
        ui.removeCallbacks(loop);
        ui.post(loop);
    }

    public void close() {
        running = false;
        ui.removeCallbacks(loop);
        setVisibility(View.GONE);
        if (listener != null) listener.onClose();
    }

    public void onWheelStep(int delta) {
        if (getVisibility() != View.VISIBLE) return;
        paddleX = Math.max(0.13f, Math.min(0.87f, paddleX + delta * 0.075f));
        if (!launched) ballX = paddleX;
        invalidate();
    }

    public void onActionButton() {
        if (getVisibility() != View.VISIBLE) return;
        if (lives <= 0) {
            resetGame();
            return;
        }
        if (!launched) {
            launched = true;
            vy = -0.012f;
            vx = (paddleX - 0.5f) * 0.015f + 0.006f;
            if (listener != null) listener.onGameTickHaptic(false);
        } else {
            // Subtle pinball nudge
            vx += (ballX < 0.5f ? 0.002f : -0.002f);
            if (listener != null) listener.onGameTickHaptic(false);
        }
    }

    @Override public boolean onTouchEvent(MotionEvent ev) {
        if (getVisibility() != View.VISIBLE) return false;
        int w = getWidth();
        int h = getHeight();
        if (ev.getAction() == MotionEvent.ACTION_DOWN) {
            // Top-right exit zone
            if (ev.getY() < h * 0.13f && ev.getX() > w * 0.68f) {
                close();
                return true;
            }
            if (!launched || lives <= 0) {
                onActionButton();
                return true;
            }
        }
        if (w > 0 && (ev.getAction() == MotionEvent.ACTION_DOWN || ev.getAction() == MotionEvent.ACTION_MOVE)) {
            paddleX = Math.max(0.13f, Math.min(0.87f, ev.getX() / w));
        }
        return true;
    }

    private void resetGame() {
        score = 0;
        lives = 3;
        resetBricks();
        resetBall();
    }

    private void resetBricks() {
        for (int i = 0; i < bricks.length; i++) bricks[i] = true;
    }

    private void resetBall() {
        launched = false;
        ballX = paddleX;
        ballY = 0.80f;
        vx = 0.008f;
        vy = -0.0115f;
    }

    private void stepPhysics() {
        if (!launched || lives <= 0) return;
        ballX += vx;
        ballY += vy;

        if (ballX < 0.03f) { ballX = 0.03f; vx = Math.abs(vx); tickHaptic(false); }
        if (ballX > 0.97f) { ballX = 0.97f; vx = -Math.abs(vx); tickHaptic(false); }
        if (ballY < 0.14f) { ballY = 0.14f; vy = Math.abs(vy); tickHaptic(false); }

        // Paddle collision
        float paddleHalf = 0.13f;
        if (vy > 0f && ballY >= 0.83f && ballY <= 0.87f && Math.abs(ballX - paddleX) <= paddleHalf) {
            ballY = 0.83f;
            float offset = (ballX - paddleX) / paddleHalf;
            vx = offset * 0.014f;
            vy = -Math.min(0.017f, Math.abs(vy) * 1.02f);
            tickHaptic(false);
        }

        // Brick collisions
        float topY = 0.18f, rowH = 0.055f, colW = 0.90f / COLS;
        boolean anyLeft = false;
        for (int r = 0; r < ROWS; r++) {
            for (int c = 0; c < COLS; c++) {
                int idx = r * COLS + c;
                if (!bricks[idx]) continue;
                anyLeft = true;
                float bx0 = 0.05f + c * colW;
                float bx1 = bx0 + colW - 0.012f;
                float by0 = topY + r * rowH;
                float by1 = by0 + rowH - 0.012f;
                if (ballX >= bx0 && ballX <= bx1 && ballY >= by0 && ballY <= by1) {
                    bricks[idx] = false;
                    vy = -vy;
                    score += (ROWS - r) * 10;
                    if (score > bestScore) bestScore = score;
                    tickHaptic(true);
                    break;
                }
            }
        }
        if (!anyLeft) {
            resetBricks();
            resetBall();
        }

        if (ballY > 0.96f) {
            lives--;
            tickHaptic(true);
            if (lives > 0) resetBall();
        }
    }

    private void tickHaptic(boolean heavy) {
        if (listener != null) listener.onGameTickHaptic(heavy);
    }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float d = getResources().getDisplayMetrics().density;
        c.drawRect(0, 0, w, h, bgPaint);

        textPaint.setTextSize(12f * d);
        dimPaint.setTextSize(10.5f * d);
        c.drawText("R1 BREAKER  " + score, 16f * d, 28f * d, textPaint);
        c.drawText("BEST " + bestScore + " · ❤" + lives, 16f * d, 46f * d, dimPaint);
        c.drawText("CLOSE", w - 58f * d, 28f * d, dimPaint);

        float topY = 0.18f * h, rowH = 0.055f * h, colW = (0.90f * w) / COLS;
        for (int r = 0; r < ROWS; r++) {
            brickPaint.setColor(rowColors[r % rowColors.length]);
            for (int col = 0; col < COLS; col++) {
                if (!bricks[r * COLS + col]) continue;
                float x0 = 0.05f * w + col * colW;
                float y0 = topY + r * rowH;
                rect.set(x0, y0, x0 + colW - 4f * d, y0 + rowH - 4f * d);
                c.drawRoundRect(rect, 5f * d, 5f * d, brickPaint);
            }
        }

        // Paddle
        float pw = 0.26f * w, ph = 10f * d;
        rect.set(paddleX * w - pw * 0.5f, 0.84f * h, paddleX * w + pw * 0.5f, 0.84f * h + ph);
        c.drawRoundRect(rect, 5f * d, 5f * d, paddlePaint);

        // Ball
        c.drawCircle(ballX * w, ballY * h, 6.5f * d, ballPaint);

        if (lives <= 0) {
            textPaint.setTextSize(16f * d);
            c.drawText("GAME OVER · SCORE " + score, 40f * d, h * 0.56f, textPaint);
            c.drawText("TAP OR PRESS SIDE BTN TO RETRY", 28f * d, h * 0.62f, dimPaint);
        } else if (!launched) {
            c.drawText("ROLL WHEEL · TAP OR SIDE BTN TO LAUNCH", 20f * d, h * 0.62f, dimPaint);
        }
    }
}
