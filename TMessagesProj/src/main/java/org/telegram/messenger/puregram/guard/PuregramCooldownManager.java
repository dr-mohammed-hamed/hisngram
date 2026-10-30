package org.telegram.messenger.puregram.guard;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.puregram.util.PuregramLog;

import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * PuregramCooldownManager: manages local 24-hour re-scan cooldown per canonical dialog id.
 * Protects AI quota by preventing repeated scanning of channels/groups/bots.
 */
public final class PuregramCooldownManager {

    private static volatile PuregramCooldownManager instance;
    private static final String PREFS_NAME = "puregram_cooldown_prefs";
    private static final String KEY_PREFIX = "last_scan_";

    /** 24-hour cooldown in milliseconds */
    public static final long COOLDOWN_MS = 24L * 60L * 60L * 1000L;

    private volatile SharedPreferences preferences;
    private final ConcurrentHashMap<Long, Long> memoryCache = new ConcurrentHashMap<>();

    public static PuregramCooldownManager getInstance() {
        if (instance == null) {
            synchronized (PuregramCooldownManager.class) {
                if (instance == null) {
                    instance = new PuregramCooldownManager();
                }
            }
        }
        return instance;
    }

    private PuregramCooldownManager() {
        initPreferences();
    }

    private SharedPreferences getPreferences() {
        if (preferences == null) {
            synchronized (this) {
                if (preferences == null) {
                    initPreferences();
                }
            }
        }
        return preferences;
    }

    private void initPreferences() {
        Context context = ApplicationLoader.applicationContext;
        if (context != null) {
            preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        }
    }

    /**
     * Checks if re-scanning is permitted for the given canonical ID.
     * Returns true if 24 hours have elapsed since the last recorded scan, or if never scanned.
     */
    public boolean canRescan(long canonicalId) {
        if (canonicalId == 0) {
            return true;
        }
        long remaining = getRemainingCooldownMs(canonicalId);
        return remaining <= 0;
    }

    /**
     * Returns the remaining cooldown in milliseconds.
     * Returns 0 if no cooldown is active.
     */
    public long getRemainingCooldownMs(long canonicalId) {
        if (canonicalId == 0) {
            return 0;
        }
        Long cached = memoryCache.get(canonicalId);
        long lastScanMs = 0L;
        if (cached != null) {
            lastScanMs = cached;
        } else {
            SharedPreferences prefs = getPreferences();
            if (prefs != null) {
                lastScanMs = prefs.getLong(KEY_PREFIX + canonicalId, 0L);
                if (lastScanMs > 0) {
                    memoryCache.put(canonicalId, lastScanMs);
                }
            }
        }

        if (lastScanMs <= 0) {
            return 0;
        }

        long now = System.currentTimeMillis();
        long elapsed = now - lastScanMs;

        // Clock manipulation protection: if phone clock was set backwards
        if (elapsed < 0) {
            PuregramLog.w("COOLDOWN", "Detected negative elapsed time for canonicalId=" + canonicalId + ". Resetting cooldown.");
            return 0;
        }

        if (elapsed >= COOLDOWN_MS) {
            return 0;
        }

        return COOLDOWN_MS - elapsed;
    }

    /**
     * Formats the remaining cooldown time in friendly Arabic text.
     * Example: "23 ساعة و 45 دقيقة" or "40 دقيقة"
     */
    public String formatRemainingTime(long canonicalId) {
        long remainingMs = getRemainingCooldownMs(canonicalId);
        if (remainingMs <= 0) {
            return "متاح الآن";
        }

        long hours = TimeUnit.MILLISECONDS.toHours(remainingMs);
        long minutes = TimeUnit.MILLISECONDS.toMinutes(remainingMs) % 60;

        if (hours > 0) {
            if (minutes > 0) {
                return String.format(Locale.getDefault(), "%d ساعة و %d دقيقة", hours, minutes);
            } else {
                return String.format(Locale.getDefault(), "%d ساعة", hours);
            }
        } else {
            long displayMinutes = Math.max(1, minutes);
            return String.format(Locale.getDefault(), "%d دقيقة", displayMinutes);
        }
    }

    /**
     * Records a successful scan timestamp for the given canonical ID.
     * Should only be called after a successful verdict is received (not on network errors).
     */
    public void recordScan(long canonicalId) {
        if (canonicalId == 0) {
            return;
        }
        long now = System.currentTimeMillis();
        memoryCache.put(canonicalId, now);
        SharedPreferences prefs = getPreferences();
        if (prefs != null) {
            prefs.edit().putLong(KEY_PREFIX + canonicalId, now).apply();
        }
        PuregramLog.d("COOLDOWN", "Recorded scan cooldown for canonicalId=" + canonicalId + " at " + now);
    }
}
