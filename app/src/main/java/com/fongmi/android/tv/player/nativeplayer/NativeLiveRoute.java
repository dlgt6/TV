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

    // Failure-round cap + cooldown for every native entry (see
    // NativeRouteGate): the demotion below never covered the
    // rtp/udp/rtsp gate, so a failing system player was re-entered
    // on every refresh/zap, mediaserver deaths included.
    private static final NativeRouteGate NATIVE_GATE = new NativeRouteGate();

    private static boolean nativeGateAllows(PlaySpec spec) {
        return spec == null || TextUtils.isEmpty(spec.getUrl())
                || NATIVE_GATE.allows(hash(spec.getUrl()), System.currentTimeMillis());
    }

    /** rtp/udp/rtsp: Exo cannot identify the codec, native first. */
    public static boolean nativeFirstWithoutProbe(PlaySpec spec) {
        if (!eligible(spec)) return false;
        // Cooling down after repeated native failures: no native
        // entry this tune -- Exo / next line / error path decides.
        if (!nativeGateAllows(spec)) return false;
        String scheme = Uri.parse(spec.getUrl()).getScheme();
        scheme = scheme == null ? "" : scheme.toLowerCase(Locale.ROOT);
        return scheme.equals("rtp") || scheme.equals("udp") || scheme.equals("rtsp");
    }

    private static final String LEARNED_KEY = "native_avs23_channels";
    private static final int LEARNED_CAP = 512;

    // In-memory copy of the three learning tables. Every zap used
    // to re-read and re-split up to 512 lines per table on the main
    // thread (isLearnedAvs alone scanned all three, skipDemotedLines
    // once per line), and learnAvs rebuilt two tables synchronously
    // before the native switch could even start -- pure delay on
    // the AVS2 first-identification path. This class is the only
    // writer of these keys, so the cache is updated on every write
    // and never needs invalidation; Prefers.apply() already made
    // the in-memory SharedPreferences value visible immediately.
    private static final java.util.Map<String, String> TABLE_CACHE = new java.util.HashMap<>();

    private static synchronized String table(String key) {
        String cached = TABLE_CACHE.get(key);
        if (cached != null) return cached;
        String value = Prefers.getString(key);
        TABLE_CACHE.put(key, value);
        return value;
    }

    private static synchronized void putTable(String key, String value) {
        TABLE_CACHE.put(key, value);
        Prefers.put(key, value);
    }

    // Verified-route table (v1): newest first, one line per URL
    // hash as hash|form|engine|rendered, e.g.
    // ab12..|http-ts|native|1 or ..|http-hls|exo|1. Only the URL
    // hash is stored, never the URL itself (tokens stay out). The
    // legacy AVS set above is still written/read for compatibility
    // with already-learned channels; a v1 entry for the same hash
    // wins over it, so a channel whose stream changed (stale AVS
    // learning, native now fails and Exo renders a non-AVS track)
    // stops paying the native-first failure on every zap, and vice
    // versa when AVS2/AVS3 is identified again.
    private static final String ROUTE_KEY = "live_route_verified_v1";
    public static final String ENGINE_NATIVE = "native";
    public static final String ENGINE_EXO = "exo";

    /** Line form for the route table; mpd/drm are never learned. */
    public static String formOf(PlaySpec spec) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return "unknown";
        Uri uri = Uri.parse(spec.getUrl());
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (scheme.equals("rtp") || scheme.equals("udp") || scheme.equals("rtsp")) return scheme;
        String format = spec.getFormat() == null ? "" : spec.getFormat().toLowerCase(Locale.ROOT);
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        if (format.contains("mpegurl") || format.contains("hls") || format.contains("m3u8")
                || path.endsWith(".m3u8") || path.endsWith(".m3u")) return "http-hls";
        if (format.contains("dash") || format.contains("mpd") || path.endsWith(".mpd")) return "http-mpd";
        if (format.contains("flv") || path.endsWith(".flv")) return "http-flv";
        if (path.endsWith(".ts")) return "http-ts";
        return scheme.equals("http") || scheme.equals("https") ? "http-other" : "unknown";
    }

    /**
     * Engine verified for this URL, or null when unlearned.
     * ENGINE_NATIVE means go native directly, ENGINE_EXO means the
     * Exo path rendered a non-AVS picture here (never native-first;
     * an AVS2/AVS3 track identified later still switches, see
     * PlayerManager.maybeSwitchToNativeForAvs).
     */
    public static String verifiedEngine(PlaySpec spec) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return null;
        String hash = hash(spec.getUrl());
        for (String entry : table(ROUTE_KEY).split("\n")) {
            String[] parts = entry.split("\\|");
            if (parts.length == 4 && parts[0].equals(hash)) return parts[2];
        }
        return null;
    }

    /** Record a combination that actually showed a picture. */
    public static void learnRendered(PlaySpec spec, String engine) {
        // Pictured: the channel's native failure rounds are forgotten.
        if (spec != null && !TextUtils.isEmpty(spec.getUrl())) NATIVE_GATE.clear(hash(spec.getUrl()));
        clearFailure(spec, engine);
        learnRoute(spec, engine, true);
    }

    // Failure learning (the other direction): hash|engine|count|
    // lastFailureWallMs, newest first. Two failures of the same
    // engine on the same URL within 6h demote that combination --
    // a demoted native route no longer goes native-first (Exo
    // demuxes first and still switches if AVS2/AVS3 is identified,
    // so a genuinely AVS channel is delayed, not black), and a
    // demoted Exo line is skipped for the next line on channel
    // select. One success clears the count; entries expire after
    // 6h so a recovered line is not avoided forever. MPD/DRM are
    // never recorded.
    private static final String FAILURE_KEY = "live_route_failures_v1";
    private static final int FAILURE_DEMOTE_COUNT = 2;
    private static final long FAILURE_EXPIRY_MS = 6 * 60 * 60 * 1000L;

    public static void learnFailure(PlaySpec spec, String engine) {
        if (spec == null || !spec.isLive() || TextUtils.isEmpty(spec.getUrl())) return;
        if (spec.getDrm() != null || spec.getSabr() != null) return;
        if (formOf(spec).equals("http-mpd")) return;
        String hash = hash(spec.getUrl());
        long now = System.currentTimeMillis();
        // Native failure rounds feed the cooldown gate (every native
        // entry, rtp/udp/rtsp included); Exo failures do not.
        if (ENGINE_NATIVE.equals(engine)) NATIVE_GATE.recordFailure(hash, now);
        int failures = 1;
        StringBuilder kept = new StringBuilder();
        int count = 0;
        for (String entry : table(FAILURE_KEY).split("\n")) {
            String[] parts = entry.split("\\|");
            if (parts.length != 4) continue;
            long last;
            int prior;
            try {
                prior = Integer.parseInt(parts[2]);
                last = Long.parseLong(parts[3]);
            } catch (NumberFormatException e) {
                continue;
            }
            if (now - last > FAILURE_EXPIRY_MS) continue;
            if (parts[0].equals(hash) && parts[1].equals(engine)) {
                failures = prior + 1;
                continue;
            }
            if (count >= LEARNED_CAP - 1) continue;
            if (kept.length() > 0) kept.append("\n");
            kept.append(entry);
            count++;
        }
        String line = hash + "|" + engine + "|" + failures + "|" + now;
        putTable(FAILURE_KEY, kept.length() == 0 ? line : line + "\n" + kept);
    }

    private static void clearFailure(PlaySpec spec, String engine) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return;
        String existing = table(FAILURE_KEY);
        if (existing.isEmpty()) return;
        String hash = hash(spec.getUrl());
        StringBuilder kept = new StringBuilder();
        for (String entry : existing.split("\n")) {
            String[] parts = entry.split("\\|");
            if (parts.length == 4 && parts[0].equals(hash) && parts[1].equals(engine)) continue;
            if (entry.isEmpty()) continue;
            if (kept.length() > 0) kept.append("\n");
            kept.append(entry);
        }
        if (!kept.toString().equals(existing)) putTable(FAILURE_KEY, kept.toString());
    }

    /** True when this URL+engine failed repeatedly and recently. */
    public static boolean isDemoted(String url, String engine) {
        if (TextUtils.isEmpty(url)) return false;
        String hash = hash(url);
        long now = System.currentTimeMillis();
        for (String entry : table(FAILURE_KEY).split("\n")) {
            String[] parts = entry.split("\\|");
            if (parts.length != 4 || !parts[0].equals(hash) || !parts[1].equals(engine)) continue;
            try {
                return Integer.parseInt(parts[2]) >= FAILURE_DEMOTE_COUNT
                        && now - Long.parseLong(parts[3]) <= FAILURE_EXPIRY_MS;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return false;
    }

    private static void learnRoute(PlaySpec spec, String engine, boolean rendered) {
        if (spec == null || !spec.isLive() || TextUtils.isEmpty(spec.getUrl())) return;
        if (spec.getDrm() != null || spec.getSabr() != null) return;
        String form = formOf(spec);
        // MPD/DASH path must not change at all, not even a prefs
        // write on its READY; it is never native-eligible anyway.
        if (form.equals("http-mpd")) return;
        String hash = hash(spec.getUrl());
        String line = hash + "|" + form + "|" + engine + "|" + (rendered ? "1" : "0");
        String existing = table(ROUTE_KEY);
        if (existing.equals(line) || existing.startsWith(line + "\n")) return;
        StringBuilder kept = new StringBuilder(line);
        int count = 1;
        if (!existing.isEmpty()) {
            for (String entry : existing.split("\n")) {
                if (count >= LEARNED_CAP) break;
                if (entry.startsWith(hash + "|") || entry.isEmpty()) continue;
                kept.append("\n").append(entry);
                count++;
            }
        }
        if (!kept.toString().equals(existing)) putTable(ROUTE_KEY, kept.toString());
    }

    public static boolean isLearnedAvs(PlaySpec spec) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return false;
        // Repeated native failures demote native-first even for a
        // learned AVS channel; Exo demuxes first and the AVS
        // identification switch still applies. rtp/udp/rtsp keep
        // native-first regardless (Exo cannot demux them), that
        // gate is nativeFirstWithoutProbe, not this one.
        if (isDemoted(spec.getUrl(), ENGINE_NATIVE)) return false;
        // Cooling down after repeated native failures: Exo demuxes
        // first; the AVS identification switch re-checks this gate
        // through startNativeLive, so it cannot bounce straight back.
        if (!nativeGateAllows(spec)) return false;
        String verified = verifiedEngine(spec);
        if (ENGINE_NATIVE.equals(verified)) return true;
        if (ENGINE_EXO.equals(verified)) return false;
        String hash = hash(spec.getUrl());
        for (String entry : table(LEARNED_KEY).split("\n")) {
            if (entry.equals(hash)) return true;
        }
        return false;
    }

    public static void learnAvs(PlaySpec spec) {
        if (spec == null || TextUtils.isEmpty(spec.getUrl())) return;
        // Identified AVS2/AVS3, not yet rendered on native: record
        // the route (rendered=0) so it overrides a stale exo entry,
        // and keep the legacy set updated for compatibility.
        learnRoute(spec, ENGINE_NATIVE, false);
        String hash = hash(spec.getUrl());
        for (String entry : table(LEARNED_KEY).split("\n")) {
            if (entry.equals(hash)) return;
        }
        String existing = table(LEARNED_KEY);
        String[] entries = existing.isEmpty() ? new String[0] : existing.split("\n");
        StringBuilder kept = new StringBuilder(hash(spec.getUrl()));
        int count = 1;
        for (String entry : entries) {
            if (count >= LEARNED_CAP) break;
            if (entry.isEmpty()) continue;
            kept.append("\n").append(entry);
            count++;
        }
        putTable(LEARNED_KEY, kept.toString());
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
