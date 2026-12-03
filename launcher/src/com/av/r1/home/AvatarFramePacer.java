package com.av.r1.home;

import android.os.SystemClock;

import java.util.Random;

/**
 * Decides how often a GL avatar render thread draws, so an idle avatar stops
 * burning a CPU core on a ~1000 mAh device.
 *
 * Three tiers:
 *   ACTIVE  - non-idle state or a recent kick (input, reaction, speech): 30 fps
 *             (20 fps in power-save). The R1's GPU needs ~23 ms for a plush
 *             frame, so asking for 60 only pinned it at 100%.
 *   AWAKE   - idle but recently active: same rate, so breathing/blinks stay smooth.
 *   DEEP    - idle for a while: the thread parks on a frozen frame and wakes
 *             for a short burst every few seconds (blink + glance), or at once
 *             on a kick.
 *
 * Physics in the avatars is dt-based, so lower frame rates only change
 * smoothness, not animation speed. One pacer belongs to one view and outlives
 * its render threads.
 */
final class AvatarFramePacer {
    private static final long FRAME_MS = 33L;
    private static final long POWER_SAVE_FRAME_MS = 50L;
    /** How long a kick keeps the avatar at full rate (covers pulse/spring decay). */
    private static final long KICK_HOLD_MS = 3000L;
    private static final long DEEP_AFTER_MS = 20_000L;
    private static final long DEEP_AFTER_POWER_SAVE_MS = 6_000L;
    private static final long BURST_MS = 700L;
    private static final long PARK_MIN_MS = 3500L;
    private static final long PARK_JITTER_MS = 3500L;

    private final Object lock = new Object();
    private final Random rng = new Random();
    private volatile long kickAtMs = SystemClock.uptimeMillis();
    private volatile int kickSeq = 0;
    private volatile boolean powerSave = false;
    // Render-thread only.
    private long lastBusyMs = SystemClock.uptimeMillis();
    private long burstEndMs = 0L;

    /** Something visible changed: render at full rate for a moment. Any thread. */
    void kick() {
        kickAtMs = SystemClock.uptimeMillis();
        kickSeq++;
        wake();
    }

    /** Wake a parked thread without counting as activity (pause/stop/resize). */
    void wake() {
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    void setPowerSave(boolean on) {
        powerSave = on;
    }

    /**
     * Called by the render thread before each frame.
     *
     * @return the frame interval in ms to hold, or 0 when the thread should
     *         {@link #park()} instead of drawing.
     */
    long frameIntervalMs(boolean busyState) {
        long now = SystemClock.uptimeMillis();
        boolean active = busyState || now - kickAtMs < KICK_HOLD_MS;
        long frame = powerSave ? POWER_SAVE_FRAME_MS : FRAME_MS;
        if (active) {
            lastBusyMs = now;
            return frame;
        }
        long deepAfter = powerSave ? DEEP_AFTER_POWER_SAVE_MS : DEEP_AFTER_MS;
        if (now - lastBusyMs < deepAfter) return frame;
        if (now < burstEndMs) return frame;
        return 0L;
    }

    /**
     * Parks the render thread on its last frame until the next idle "life
     * burst" or a kick/wake. The caller must re-check running/paused after.
     *
     * @return true if a life burst should start (caller may trigger a blink).
     */
    boolean park() {
        long waitMs = PARK_MIN_MS + (long) (rng.nextFloat() * PARK_JITTER_MS);
        int seqBefore = kickSeq;
        synchronized (lock) {
            if (kickSeq == seqBefore) {
                try { lock.wait(waitMs); } catch (InterruptedException ignored) { }
            }
        }
        boolean kicked = kickSeq != seqBefore;
        if (!kicked) burstEndMs = SystemClock.uptimeMillis() + BURST_MS;
        return !kicked;
    }

    /** Sleeps out the rest of a frame. */
    static void holdFrame(long frameStartNs, long intervalMs) {
        long spentMs = (System.nanoTime() - frameStartNs) / 1_000_000L;
        long rest = intervalMs - 1L - spentMs;
        if (rest > 0) {
            try { Thread.sleep(rest); } catch (InterruptedException ignored) { }
        }
    }
}
