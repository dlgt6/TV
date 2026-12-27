package com.fongmi.android.tv.player.nativeplayer;

import android.net.Uri;
import android.text.TextUtils;

import com.github.catvod.net.OkHttp;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Neighbour-channel connection warm-up: pooled DNS+TCP+TLS for
 * the neighbour's origin and for the CDN edge the player last
 * landed on after redirects. No stream URL is ever requested.
 */
public final class NeighborWarm {

    // One warm per origin per window: zapping back and forth
    // between two channels must not HEAD the same roots on every
    // selection. Pooled connections live ~5 minutes by default;
    // 30s keeps the warm fresh without chatter.
    private static final long WARM_WINDOW_MS = 30_000;
    private static final Map<String, Long> WARMED_AT = new ConcurrentHashMap<>();

    private NeighborWarm() {
    }

    public static void warm(String url) {
        if (TextUtils.isEmpty(url)) return;
        Uri uri = Uri.parse(url.split("\\$")[0]);
        String scheme = uri.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) return;
        String host = uri.getHost();
        if (host == null) return;
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equals(scheme) ? 443 : 80);
        warmOrigin(scheme, host, port);
        // IPTV links commonly 302 once or twice to a CDN edge, so
        // warming only the playlist's raw host misses the server
        // the zap actually connects to. Also warm the final
        // origin the player client last landed on after redirects
        // (same provider, usually same edge).
        String cdnScheme = OkHttp.lastPlayerScheme();
        String cdnHost = OkHttp.lastPlayerHost();
        int cdnPort = OkHttp.lastPlayerPort();
        if (cdnScheme != null && cdnHost != null && cdnPort > 0) {
            warmOrigin(cdnScheme, cdnHost, cdnPort);
        }
    }

    private static void warmOrigin(String scheme, String host, int port) {
        String key = scheme + "://" + host + ":" + port;
        long now = android.os.SystemClock.elapsedRealtime();
        Long warmedAt = WARMED_AT.get(key);
        if (warmedAt != null && now - warmedAt < WARM_WINDOW_MS) return;
        if (WARMED_AT.size() > 64) WARMED_AT.clear();
        WARMED_AT.put(key, now);
        OkHttp.warmPlayerConnection(scheme, host, port);
    }
}
