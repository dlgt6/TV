package com.fongmi.android.tv.player.nativeplayer;

import android.net.Uri;
import android.text.TextUtils;

import com.fongmi.android.tv.player.media.PlaySpec;

import java.util.Locale;

/**
 * Which live specs try the system player (firmware private decode)
 * before Exo. TS-like live only: HLS/DASH/DRM/VOD/external-subtitle
 * paths are untouched. MStar AVS2 never opens MediaCodec (the HAL
 * crashes mediaserver); that guard already lives in AvsHardware and
 * this route keeps such channels off Exo entirely while native
 * succeeds.
 */
public final class NativeLiveRoute {

    private NativeLiveRoute() {
    }

    public static boolean eligible(PlaySpec spec) {
        if (spec == null || !spec.isLive()) return false;
        if (spec.getDrm() != null || spec.getSabr() != null) return false;
        if (spec.getSubs() != null && !spec.getSubs().isEmpty()) return false;
        String url = spec.getUrl();
        if (TextUtils.isEmpty(url)) return false;
        String format = spec.getFormat() == null ? "" : spec.getFormat().toLowerCase(Locale.ROOT);
        if (format.contains("dash") || format.contains("hls") || format.contains("mpd") || format.contains("m3u8")) return false;
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (scheme.equals("rtp") || scheme.equals("udp") || scheme.equals("rtsp")) return true;
        if (!scheme.equals("http") && !scheme.equals("https")) return false;
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        if (path.endsWith(".mpd") || path.endsWith(".m3u8") || path.endsWith(".flv")) return false;
        // .ts and extensionless IPTV endpoints (AVS2 channels).
        return path.endsWith(".ts") || !path.substring(path.lastIndexOf('/') + 1).contains(".");
    }
}
