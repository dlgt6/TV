package com.fongmi.android.tv.player.nativeplayer;

import android.net.Uri;
import android.text.TextUtils;

import com.fongmi.android.tv.player.media.PlaySpec;
import com.github.catvod.utils.Prefers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import java.util.Locale;

/**
 * Codec-first native route: unknown live channels start on Exo
 * (public library) immediately -- no native probe, so ordinary
 * H.264/HEVC TS/m3u8/mpd channels show a picture fast. Only when
 * the demuxer identifies AVS2/AVS3 does playback switch to the
 * system player (firmware private decode); the channel is then
 * learned (URL hash only) so the next zap goes native directly.
 * rtp/udp/rtsp cannot be demuxed by Exo to identify the codec, so
 * those keep native-first. HLS/DASH/DRM/VOD/external-subtitle paths
 * are untouched. MStar AVS2 never opens MediaCodec (the HAL
 * crashes mediaserver); that guard already lives in AvsHardware.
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
        // PlaySpec normalises HLS to application/x-mpegURL, which
        // contains none of dash/hls/mpd/m3u8: without the mpegurl
        // check an extension-less HLS channel stayed eligible and,
        // once an AVS2 track was identified in its segments, was
        // switched to (and learned for) the system player instead of
        // staying on the Exo HLS path.
        if (format.contains("dash") || format.contains("hls") || format.contains("mpd")
                || format.contains("m3u8") || format.contains("mpegurl")
                || format.contains("flv")) return false;
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (scheme.equals("rtp") || scheme.equals("udp") || scheme.equals("rtsp")) return true;
        if (!scheme.equals("http") && !scheme.equals("https")) return false;
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        if (path.endsWith(".mpd") || path.endsWith(".m3u8") || path.endsWith(".m3u")
                || path.endsWith(".flv")) return false;
        if (uri.isHierarchical()) {
            // Extension-less gateways that declare their type in the
            // query (format=hls / manifest_type=dash / format=flv)
            // are not raw TS either.
            for (String parameter : new String[]{"manifest_type", "format"}) {
                String marker = uri.getQueryParameter(parameter);
                if (marker == null) continue;
                switch (marker.trim().toLowerCase(Locale.ROOT)) {
                    case "hls", "m3u8", "dash", "mpd", "flv" -> {
                        return false;
                    }
                    default -> {
                        // not a format marker; keep looking
                    }
                }
            }
        }
        // .ts and extensionless IPTV endpoints (AVS2 channels).
        return path.endsWith(".ts") || !path.substring(path.lastIndexOf('/') + 1).contains(".");
    }

    /** True only for an identified AVS2/AVS3 video format. */
    public static boolean isAvs2Or3(String label, String mimeType, String codecs) {
        String name = label == null ? "" : label.trim().toUpperCase(Locale.ROOT);
        if (name.startsWith("AVS2") || name.startsWith("AVS3")) return true;
        String mime = mimeType == null ? "" : mimeType.toLowerCase(Locale.ROOT);
        if (mime.contains("avs2") || mime.contains("avs3")) return true;
        String codec = codecs == null ? "" : codecs.toLowerCase(Locale.ROOT);
        return codec.contains("avs2") || codec.contains("avs3");
    }

    /** rtp/udp/rtsp: Exo cannot identify the codec, native first. */
    public static boolean nativeFirstWithoutProbe(PlaySpec spec) {
        if (!eligible(spec)) return false;
        String scheme = Uri.parse(spec.getUrl()).getScheme();
        scheme = scheme == null ? "" : scheme.toLowerCase(Locale.ROOT);
        return scheme.equals("rtp") || scheme.equals("udp") || scheme.equals("rtsp");
    }

    private static final String LEARNED_KEY = "native_avs23_channels";
    private static final int LEARNED_CAP = 512;

    public static boolean isLearnedAvs(PlaySpec spec) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return false;
        String hash = hash(spec.getUrl());
        for (String entry : Prefers.getString(LEARNED_KEY).split("\n")) {
            if (entry.equals(hash)) return true;
        }
        return false;
    }

    public static void learnAvs(PlaySpec spec) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl()) || isLearnedAvs(spec)) return;
        String existing = Prefers.getString(LEARNED_KEY);
        String[] entries = existing.isEmpty() ? new String[0] : existing.split("\n");
        StringBuilder kept = new StringBuilder(hash(spec.getUrl()));
        int count = 1;
        for (String entry : entries) {
            if (count >= LEARNED_CAP) break;
            kept.append("\n").append(entry);
            count++;
        }
        Prefers.put(LEARNED_KEY, kept.toString());
    }

    private static String hash(String url) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format(Locale.ROOT, "%02x", b));
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(url.hashCode());
        }
    }
}
