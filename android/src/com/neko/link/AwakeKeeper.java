package com.neko.link;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

/**
 * Keeps the screen on while the phone is being controlled.
 * Auto mode and explicit holds have independent deadlines. The wake lock is held
 * until the later of the two; changing auto mode never cancels an explicit hold.
 */
final class AwakeKeeper {
    static final String PREF_AUTO = "keep_awake_auto";
    static final long AUTO_HOLD_MS = 60000L;
    private static PowerManager.WakeLock lock;
    private static long autoUntil = 0L;
    private static long explicitUntil = 0L;
    private static long releaseAt = 0L;
    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static final Runnable releaseRunnable = AwakeKeeper::onDeadline;

    private AwakeKeeper() {}

    private static void ensureLock(Context c) {
        if (lock != null) return;
        PowerManager pm = (PowerManager) c.getApplicationContext().getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;
        lock = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "NekoLink:keepAwake");
        lock.setReferenceCounted(false);
    }

    static synchronized boolean isAuto(Context c) {
        return AppConfig.prefs(c).getBoolean(PREF_AUTO, true);
    }

    static synchronized void setAuto(Context c, boolean on) {
        AppConfig.prefs(c).edit().putBoolean(PREF_AUTO, on).apply();
        if (!on) autoUntil = 0L;
        applyLock();
    }

    /** Called on control requests. Never wakes a sleeping screen. */
    static synchronized void touch(Context c) {
        if (!isAuto(c)) return;
        try {
            PowerManager pm = (PowerManager) c.getApplicationContext().getSystemService(Context.POWER_SERVICE);
            if (pm == null || !pm.isInteractive()) return;
            ensureLock(c);
            if (lock == null) return;
            autoUntil = SystemClock.elapsedRealtime() + AUTO_HOLD_MS;
            applyLock();
        } catch (Throwable ignored) {
        }
    }

    /** Explicit action=keep_awake hold. Returns false when the screen is off. */
    static synchronized boolean hold(Context c, long ms) {
        try {
            PowerManager pm = (PowerManager) c.getApplicationContext().getSystemService(Context.POWER_SERVICE);
            if (pm == null || !pm.isInteractive()) return false;
            ensureLock(c);
            if (lock == null) return false;
            explicitUntil = SystemClock.elapsedRealtime() + ms;
            applyLock();
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    static synchronized void release() {
        autoUntil = 0L;
        explicitUntil = 0L;
        applyLock();
    }

    /** Re-arm the single wake lock for the later of the auto/explicit deadlines. */
    private static void applyLock() {
        try {
            handler.removeCallbacks(releaseRunnable);
            long now = SystemClock.elapsedRealtime();
            long until = Math.max(autoUntil, explicitUntil);
            if (lock != null && lock.isHeld()) lock.release();
            releaseAt = 0L;
            if (until <= now || lock == null) return;
            long remaining = until - now;
            // Small hardware margin; onDeadline performs the logical release.
            lock.acquire(remaining + 1000L);
            releaseAt = until;
            handler.postDelayed(releaseRunnable, remaining);
        } catch (Throwable ignored) {
            releaseAt = 0L;
        }
    }

    private static synchronized void onDeadline() {
        long now = SystemClock.elapsedRealtime();
        if (autoUntil <= now) autoUntil = 0L;
        if (explicitUntil <= now) explicitUntil = 0L;
        applyLock();
    }

    static synchronized boolean isHeld() {
        try {
            return lock != null && lock.isHeld() && releaseAt > SystemClock.elapsedRealtime();
        } catch (Throwable e) {
            return false;
        }
    }

    static synchronized long remainingMs() {
        try {
            if (lock == null || !lock.isHeld()) return 0L;
            return Math.max(0L, releaseAt - SystemClock.elapsedRealtime());
        } catch (Throwable e) {
            return 0L;
        }
    }
}
