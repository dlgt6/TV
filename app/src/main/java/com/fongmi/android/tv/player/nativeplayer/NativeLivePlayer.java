package com.fongmi.android.tv.player.nativeplayer;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;

import androidx.annotation.Nullable;
import androidx.media3.ui.PlayerView;

import java.util.Map;

/**
 * System MediaPlayer route for live TS/AVS2 (ported from Xivimate):
 * firmware private decode (e.g. TCL/MStar) that third-party
 * MediaCodec cannot safely open. Instance is reused across zaps
 * (reset, not release), the surface is kept attached (park), stale
 * attempts are cancelled by session, and success is judged only by
 * rendering-start; no picture in time falls back to Exo.
 */
public final class NativeLivePlayer {

    private static final String TAG = "NativeLive";
    private static final long RENDER_TIMEOUT_MS = 3_000;
    private static final long PREPARE_TIMEOUT_MS = 8_000;

    public interface Callback {
        void onRenderingStart();

        void onFailure(boolean serverDied);
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    @Nullable private MediaPlayer player;
    @Nullable private SurfaceHolder holder;
    @Nullable private Callback callback;
    private int session;
    private boolean rendering;

    public boolean isRendering() {
        return rendering;
    }

    /** Attach to the PlayerView surface; keep it across zaps. */
    public boolean attach(PlayerView playerView) {
        View surface = playerView == null ? null : playerView.getVideoSurfaceView();
        if (!(surface instanceof SurfaceView surfaceView)) return false;
        SurfaceHolder next = surfaceView.getHolder();
        if (next == null) return false;
        if (next != holder) {
            holder = next;
            holder.setSizeFromLayout();
            if (player != null) {
                try {
                    player.setDisplay(holder);
                } catch (Exception ignored) {
                }
            }
        }
        View shutter = playerView.findViewById(androidx.media3.ui.R.id.exo_shutter);
        if (shutter != null) shutter.setVisibility(View.GONE);
        return true;
    }

    public void start(Context context, String url, @Nullable Map<String, String> headers, Callback callback) {
        int current = ++session;
        rendering = false;
        this.callback = callback;
        cancelTimeouts();
        MediaPlayer mp = ensurePlayer();
        try {
            mp.reset();
        } catch (Exception e) {
            releasePlayer();
            mp = ensurePlayer();
        }
        try {
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build());
            if (holder != null) {
                holder.setSizeFromLayout();
                mp.setDisplay(holder);
            }
            mp.setOnPreparedListener(p -> {
                if (current != session) return;
                try {
                    p.start();
                } catch (Exception e) {
                    fail(current, false);
                    return;
                }
                if (holder != null) {
                    try {
                        p.setDisplay(holder);
                    } catch (Exception ignored) {
                    }
                }
                handler.postDelayed(() -> {
                    if (current == session && !rendering) fail(current, false);
                }, RENDER_TIMEOUT_MS);
            });
            mp.setOnInfoListener((p, what, extra) -> {
                if (current != session) return false;
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    rendering = true;
                    cancelTimeouts();
                    Log.i(TAG, "system native player is showing the picture");
                    Callback cb = this.callback;
                    if (cb != null) cb.onRenderingStart();
                }
                return false;
            });
            mp.setOnErrorListener((p, what, extra) -> {
                if (current == session) fail(current, what == MediaPlayer.MEDIA_ERROR_SERVER_DIED);
                return true;
            });
            mp.setOnVideoSizeChangedListener((p, w, h) -> {
                if (current == session && holder != null && w > 0 && h > 0) {
                    try {
                        p.setDisplay(holder);
                    } catch (Exception ignored) {
                    }
                }
            });
            if (headers == null || headers.isEmpty()) mp.setDataSource(context, Uri.parse(url));
            else mp.setDataSource(context, Uri.parse(url), headers);
            mp.prepareAsync();
            handler.postDelayed(() -> {
                if (current == session && !rendering) fail(current, false);
            }, PREPARE_TIMEOUT_MS);
        } catch (Exception e) {
            Log.w(TAG, "native start failed: " + e.getMessage());
            fail(current, false);
        }
    }

    private void fail(int current, boolean serverDied) {
        if (current != session) return;
        session++;
        rendering = false;
        cancelTimeouts();
        // Failure path releases: the next attempt is a fresh instance.
        releasePlayer();
        Callback cb = callback;
        callback = null;
        if (cb != null) cb.onFailure(serverDied);
    }

    /** Zap: cancel the old attempt, keep instance + surface parked. */
    public void park() {
        session++;
        rendering = false;
        callback = null;
        cancelTimeouts();
        if (player != null) {
            try {
                player.reset();
            } catch (Exception e) {
                releasePlayer();
            }
        }
    }

    public void pause() {
        if (player != null && rendering) {
            try {
                player.pause();
            } catch (Exception ignored) {
            }
        }
    }

    public void play() {
        if (player != null && rendering) {
            try {
                player.start();
            } catch (Exception ignored) {
            }
        }
    }

    public void release() {
        session++;
        rendering = false;
        callback = null;
        cancelTimeouts();
        releasePlayer();
        holder = null;
    }

    private MediaPlayer ensurePlayer() {
        if (player == null) player = new MediaPlayer();
        return player;
    }

    private void releasePlayer() {
        if (player == null) return;
        try {
            player.setDisplay(null);
        } catch (Exception ignored) {
        }
        try {
            player.reset();
        } catch (Exception ignored) {
        }
        player.release();
        player = null;
    }

    private void cancelTimeouts() {
        handler.removeCallbacksAndMessages(null);
    }
}
