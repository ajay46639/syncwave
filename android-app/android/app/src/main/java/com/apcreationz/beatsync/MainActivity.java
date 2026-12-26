package com.apcreationz.beatsync;

import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import androidx.activity.EdgeToEdge;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;
import com.yausername.ffmpeg.FFmpeg;
import com.yausername.youtubedl_android.YoutubeDL;
import java.util.concurrent.Executors;

public class MainActivity extends BridgeActivity {
    private static final String TAG = "SyncWaveMain";
    private static volatile boolean ytDlpInitialized = false;

    public static boolean isYtDlpReady() {
        return ytDlpInitialized;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        registerPlugin(BeatSyncHostPlugin.class);
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);

        // Initialize embedded yt-dlp and ffmpeg on a background thread so UI stays responsive.
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                YoutubeDL.getInstance().init(getApplicationContext());
                FFmpeg.getInstance().init(getApplicationContext());
                ytDlpInitialized = true;
                Log.i(TAG, "youtubedl-android and FFmpeg initialized successfully.");
            } catch (Exception e) {
                Log.e(TAG, "Failed to initialize youtubedl-android / FFmpeg", e);
                return;
            }
            try {
                YoutubeDL.UpdateStatus status = YoutubeDL.getInstance().updateYoutubeDL(
                        getApplicationContext(),
                        YoutubeDL.UpdateChannel._STABLE
                );
                Log.i(TAG, "yt-dlp update check finished: " + status);
            } catch (Exception e) {
                Log.w(TAG, "yt-dlp auto-update skipped (offline or unavailable): " + e.getMessage());
            }
        });

        getBridge().getWebView().setWebViewClient(new BridgeWebViewClient(getBridge()) {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (url == null) return false;
                String scheme = url.getScheme();
                String host = url.getHost();
                if (("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) && host != null) {
                    // Keep localhost, loopback, and all local LAN IPs strictly inside the app WebView
                    if (host.equals("127.0.0.1")
                        || host.equals("localhost")
                        || host.startsWith("192.168.")
                        || host.startsWith("10.")
                        || host.matches("^172\\.(1[6-9]|2[0-9]|3[0-1])\\..*")) {
                        return false; // Load inside this WebView, never open external browser
                    }
                }
                return super.shouldOverrideUrlLoading(view, request);
            }
        });
    }
}
