package com.apcreationz.beatsync;

import android.net.Uri;
import android.os.Bundle;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import androidx.activity.EdgeToEdge;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;

public class MainActivity extends BridgeActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        registerPlugin(BeatSyncHostPlugin.class);
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);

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
