package com.fongmi.android.tv.player.nativeplayer;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-channel cap on native-route failure rounds, with a cooldown once the
 * cap is spent. The verified-route demotion in {@link NativeLiveRoute}
 * (two failures demote native-first for 6 h) never covered the rtp/udp/rtsp
 * native-first gate -- Exo cannot demux those, so they bypassed demotion
 * and every refresh/zap re-entered a system player that had just failed,
 * including after mediaserver died. This gate covers every native entry:
 * at most {@link #MAX_FAILURE_ROUNDS} consecutive native failures per
 * channel (keyed by URL hash, never the URL), then
 * {@link #COOLDOWN_MS} with no native entry at all -- the Exo path, the
 * next line, or the error path decides instead of another silent native
 * round. A pictured frame clears the channel; a served cooldown restores
 * a fresh allowance, never a permanent ban. In-memory only: an app restart
 * is a fresh start, as with the demotion table's own expiry.
 */
public final class NativeRouteGate {

    /** Consecutive native failures before the cooldown (aligns with the demotion count). */
    public static final int MAX_FAILURE_ROUNDS = 2;
    /** No native entry for a channel that spent its rounds: one minute. */
    public static final long COOLDOWN_MS = 60_000L;
    private static final int MAX_KEYS = 512;

    private static final class Entry {
        int rounds;
        long cooldownUntilMs;
    }

    // Insertion-ordered so the eldest channel is pruned first past the cap.
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    /** True when [key] may enter the native route at [nowMs] (not cooling down). */
    public synchronized boolean allows(String key, long nowMs) {
        Entry entry = entries.get(key);
        if (entry == null) return true;
        if (entry.cooldownUntilMs > nowMs) return false;
        if (entry.cooldownUntilMs != 0L) {
            // Cooldown served: a fresh allowance, not a permanent ban.
            entry.cooldownUntilMs = 0L;
            entry.rounds = 0;
        }
        return true;
    }

    /** One native failure round for [key]; reaching the cap starts the cooldown. */
    public synchronized void recordFailure(String key, long nowMs) {
        Entry entry = entries.get(key);
        if (entry == null) {
            entry = new Entry();
            entries.put(key, entry);
        } else if (entry.cooldownUntilMs != 0L && entry.cooldownUntilMs <= nowMs) {
            entry.cooldownUntilMs = 0L;
            entry.rounds = 0;
        }
        entry.rounds++;
        if (entry.rounds >= MAX_FAILURE_ROUNDS) entry.cooldownUntilMs = nowMs + COOLDOWN_MS;
        prune();
    }

    public synchronized boolean coolingDown(String key, long nowMs) {
        Entry entry = entries.get(key);
        return entry != null && entry.cooldownUntilMs > nowMs;
    }

    public synchronized long remainingCooldownMs(String key, long nowMs) {
        Entry entry = entries.get(key);
        if (entry == null) return 0L;
        return Math.max(0L, entry.cooldownUntilMs - nowMs);
    }

    /** Pictured on this channel: forget its failure rounds. */
    public synchronized void clear(String key) {
        entries.remove(key);
    }

    private void prune() {
        while (entries.size() > MAX_KEYS) {
            String eldest = entries.keySet().iterator().next();
            entries.remove(eldest);
        }
    }
}
