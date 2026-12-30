package com.apcreationz.beatsync;

import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanner;
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;
import com.yausername.ffmpeg.FFmpeg;
import com.yausername.youtubedl_android.YoutubeDL;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.Executors;
import org.json.JSONObject;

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

        // Keep WebView safely inside system bars and camera notch / display cutout on all Android versions.
        WindowCompat.setDecorFitsSystemWindows(getWindow(), true);
        WindowInsetsControllerCompat insetsController =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        insetsController.setAppearanceLightStatusBars(true);
        insetsController.setAppearanceLightNavigationBars(true);

        View contentRoot = findViewById(android.R.id.content);
        if (contentRoot != null) {
            ViewCompat.setOnApplyWindowInsetsListener(contentRoot, (v, windowInsets) -> {
                Insets bars = windowInsets.getInsets(
                        WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout()
                );
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return WindowInsetsCompat.CONSUMED;
            });
            ViewCompat.requestApplyInsets(contentRoot);
        }

        // Tag WebView User-Agent so any page loaded in the APK (127.0.0.1 or guest LAN URL) knows it is native.
        WebView webView = getBridge().getWebView();
        WebSettings webSettings = webView.getSettings();
        String ua = webSettings.getUserAgentString();
        if (ua != null && !ua.contains("SyncWaveApp")) {
            webSettings.setUserAgentString(ua + " SyncWaveApp");
        }

        // Always-available native JS bridge (works on http://127.0.0.1:8000 AND guest LAN URLs).
        webView.addJavascriptInterface(new SyncWaveNativeBridge(), "SyncWaveNative");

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

    private final class SyncWaveNativeBridge {
        @JavascriptInterface
        public void scanQr() {
            runOnUiThread(() -> {
                try {
                    GmsBarcodeScannerOptions options = new GmsBarcodeScannerOptions.Builder()
                            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                            .enableAutoZoom()
                            .build();
                    GmsBarcodeScanner scanner = GmsBarcodeScanning.getClient(MainActivity.this, options);
                    scanner.startScan()
                            .addOnSuccessListener(barcode -> {
                                String raw = barcode != null ? barcode.getRawValue() : null;
                                if (raw == null || raw.trim().isEmpty()) {
                                    notifyQrError("No QR code data detected.");
                                    return;
                                }
                                String clean = raw.trim().replaceAll("/+$", "");
                                if (clean.startsWith("http://") || clean.startsWith("https://")) {
                                    saveLastHostUrl(clean);
                                    WebView wv = getBridge().getWebView();
                                    if (wv != null) {
                                        wv.loadUrl(clean);
                                    }
                                } else {
                                    notifyQrError("Scanned QR is not a valid room URL: " + clean);
                                }
                            })
                            .addOnCanceledListener(() -> {
                                // User closed scanner manually; do nothing.
                            })
                            .addOnFailureListener(e -> {
                                Log.w(TAG, "GMS QR scanner failed", e);
                                String msg = e.getMessage() != null ? e.getMessage() : "Camera scanner unavailable.";
                                notifyQrError(msg);
                            });
                } catch (Exception e) {
                    Log.e(TAG, "Unable to launch QR scanner", e);
                    notifyQrError(e.getMessage() != null ? e.getMessage() : "Unable to open camera scanner.");
                }
            });
        }

        @JavascriptInterface
        public void saveLastHostUrl(String url) {
            if (url == null) return;
            SharedPreferences prefs = getSharedPreferences("syncwave_prefs", MODE_PRIVATE);
            prefs.edit().putString("last_host_url", url.trim().replaceAll("/+$", "")).apply();
        }

        @JavascriptInterface
        public String getLastHostUrl() {
            SharedPreferences prefs = getSharedPreferences("syncwave_prefs", MODE_PRIVATE);
            return prefs.getString("last_host_url", "");
        }

        @JavascriptInterface
        public String getLocalBaseUrl() {
            return "http://127.0.0.1:" + BeatSyncServer.getActiveBoundPort();
        }

        @JavascriptInterface
        public void downloadToPhoneAsync(String url, String uploadToHostUrl) {
            final String targetUrl = url != null ? url.trim() : "";
            final String hostUrl = uploadToHostUrl != null ? uploadToHostUrl.trim().replaceAll("/+$", "") : "";
            if (targetUrl.isEmpty()) {
                notifyJs("window.__onPhoneDownloadError", "Missing song URL.");
                return;
            }
            Executors.newSingleThreadExecutor().execute(() -> {
                File jobDir = new File(BeatSyncServer.getTempDownloadDir(getApplicationContext()), "job_" + System.currentTimeMillis());
                try {
                    File tempFile = BeatSyncServer.downloadAudioWithYtDlp(getApplicationContext(), jobDir, targetUrl);
                    BeatSyncServer.SavedTrackInfo saved = BeatSyncServer.saveFileToPublicSyncWave(
                            getApplicationContext(),
                            tempFile,
                            tempFile.getName()
                    );
                    boolean uploaded = false;
                    String uploadedHostTrackUrl = "/music/" + saved.name;

                    if (!hostUrl.isEmpty() && (hostUrl.startsWith("http://") || hostUrl.startsWith("https://"))
                            && !hostUrl.contains("127.0.0.1") && !hostUrl.contains("localhost")) {
                        try {
                            String resJson = uploadBytesToHost(hostUrl + "/api/upload", saved.name, java.nio.file.Files.readAllBytes(tempFile.toPath()));
                            uploaded = resJson != null;
                            if (resJson != null) {
                                JSONObject obj = new JSONObject(resJson);
                                if (obj.has("url")) uploadedHostTrackUrl = obj.optString("url", uploadedHostTrackUrl);
                            }
                        } catch (Exception uploadErr) {
                            Log.w(TAG, "Auto-upload downloaded track to remote host failed", uploadErr);
                        }
                    }

                    JSONObject payload = new JSONObject();
                    payload.put("name", saved.name);
                    payload.put("localUrl", "/music/" + saved.name);
                    payload.put("hostUrl", uploadedHostTrackUrl);
                    payload.put("folder", "Music/SyncWave");
                    payload.put("uploaded", uploaded);
                    notifyJsJson("window.__onPhoneDownloadDone", payload.toString());
                } catch (Exception e) {
                    Log.e(TAG, "downloadToPhoneAsync failed", e);
                    notifyJs("window.__onPhoneDownloadError", e.getMessage() != null ? e.getMessage() : "Download failed.");
                } finally {
                    BeatSyncServer.deleteRecursively(jobDir);
                }
            });
        }

        @JavascriptInterface
        public void uploadLocalTrackToHost(String localTrackUrl, String trackName, String hostBaseUrl, String action) {
            final String path = localTrackUrl != null ? localTrackUrl.trim() : "";
            final String name = (trackName != null && !trackName.trim().isEmpty()) ? trackName.trim() : "track.mp3";
            final String hostUrl = hostBaseUrl != null ? hostBaseUrl.trim().replaceAll("/+$", "") : "";
            final String act = action != null ? action : "queue";
            if (path.isEmpty() || hostUrl.isEmpty()) {
                notifyJs("window.__onPhoneUploadError", "Missing track or host URL.");
                return;
            }
            Executors.newSingleThreadExecutor().execute(() -> {
                try {
                    String fullLocalUrl = path.startsWith("http") ? path : (getLocalBaseUrl() + path);
                    byte[] audioBytes = fetchUrlBytes(fullLocalUrl);
                    String resJson = uploadBytesToHost(hostUrl + "/api/upload", name, audioBytes);
                    JSONObject obj = new JSONObject(resJson != null ? resJson : "{}");
                    obj.put("action", act);
                    obj.put("localUrl", path);
                    if (!obj.has("name")) obj.put("name", name);
                    if (!obj.has("url")) obj.put("url", "/music/" + name);
                    notifyJsJson("window.__onPhoneUploadDone", obj.toString());
                } catch (Exception e) {
                    Log.e(TAG, "uploadLocalTrackToHost failed", e);
                    notifyJs("window.__onPhoneUploadError", e.getMessage() != null ? e.getMessage() : "Upload to room failed.");
                }
            });
        }

        private byte[] fetchUrlBytes(String urlStr) throws Exception {
            HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(30000);
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    baos.write(buf, 0, n);
                }
                return baos.toByteArray();
            } finally {
                conn.disconnect();
            }
        }

        private String uploadBytesToHost(String endpointUrl, String filename, byte[] data) throws Exception {
            String boundary = "----SyncWaveBoundary" + System.currentTimeMillis();
            HttpURLConnection conn = (HttpURLConnection) new URL(endpointUrl).openConnection();
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            try (DataOutputStream out = new DataOutputStream(conn.getOutputStream())) {
                out.writeBytes("--" + boundary + "\r\n");
                out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"" + filename.replace("\"", "_") + "\"\r\n");
                out.writeBytes("Content-Type: application/octet-stream\r\n\r\n");
                out.write(data);
                out.writeBytes("\r\n--" + boundary + "--\r\n");
                out.flush();
            }
            int code = conn.getResponseCode();
            InputStream respStream = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            String body = "";
            if (respStream != null) {
                try (InputStream in = respStream; ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
                    body = baos.toString("UTF-8");
                }
            }
            conn.disconnect();
            if (code < 200 || code >= 300) {
                throw new Exception("Host upload failed (HTTP " + code + ")");
            }
            return body;
        }

        private void notifyJs(String fnName, String message) {
            runOnUiThread(() -> {
                WebView wv = getBridge().getWebView();
                if (wv != null) {
                    String safeMsg = JSONObject.quote(message != null ? message : "");
                    wv.evaluateJavascript(fnName + " && " + fnName + "(" + safeMsg + ");", null);
                }
            });
        }

        private void notifyJsJson(String fnName, String jsonStr) {
            runOnUiThread(() -> {
                WebView wv = getBridge().getWebView();
                if (wv != null) {
                    wv.evaluateJavascript(fnName + " && " + fnName + "(" + jsonStr + ");", null);
                }
            });
        }

        private void notifyQrError(String message) {
            notifyJs("window.__onNativeQrError", message);
        }
    }
}
