package com.fongmi.android.tv.player.nativeplayer;

import android.net.Uri;
import android.text.TextUtils;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** DNS + bare TCP warm for neighbour channels; no HTTP request. */
public final class NeighborWarm {

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(2);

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
        EXECUTOR.execute(() -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), 1_500);
            } catch (Exception ignored) {
            }
        });
    }
}
