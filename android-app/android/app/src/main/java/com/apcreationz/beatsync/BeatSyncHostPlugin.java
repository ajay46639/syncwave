package com.apcreationz.beatsync;

import android.Manifest;
import android.os.Build;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@CapacitorPlugin(
    name = "BeatSyncHost",
    permissions = {
        @Permission(alias = "audioMedia", strings = { Manifest.permission.READ_MEDIA_AUDIO }),
        @Permission(alias = "audioLegacy", strings = { Manifest.permission.READ_EXTERNAL_STORAGE }),
        @Permission(alias = "notifications", strings = { Manifest.permission.POST_NOTIFICATIONS })
    }
)
public class BeatSyncHostPlugin extends Plugin {
    private static BeatSyncServer serverInstance = null;
    private static volatile boolean hostingModeActive = false;
    private static BeatSyncHostPlugin activeInstance = null;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @Override
    public void load() {
        super.load();
        activeInstance = this;
    }

    public static void dispatchMediaAction(String action) {
        if (activeInstance != null) {
            JSObject data = new JSObject();
            data.put("action", action);
            activeInstance.notifyListeners("mediaAction", data);
        }
    }

    @PluginMethod
    public void requestNotificationPermission(PluginCall call) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || getPermissionState("notifications") == PermissionState.GRANTED) {
            JSObject ret = new JSObject();
            ret.put("granted", true);
            call.resolve(ret);
            return;
        }
        requestPermissionForAlias("notifications", call, "notificationPermissionCallbackResult");
    }

    @PermissionCallback
    private void notificationPermissionCallbackResult(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("granted", getPermissionState("notifications") == PermissionState.GRANTED);
        call.resolve(ret);
    }

    @PluginMethod
    public void updatePlaybackNotification(PluginCall call) {
        String title = call.getString("title", "SyncWave");
        boolean isPlaying = Boolean.TRUE.equals(call.getBoolean("isPlaying", false));
        boolean isHosting = hostingModeActive || Boolean.TRUE.equals(call.getBoolean("isHosting", false));

        if (isPlaying || isHosting) {
            SyncWavePlaybackService.startOrUpdate(getContext(), title, isPlaying, isHosting);
        } else {
            SyncWavePlaybackService.stop(getContext());
        }
        JSObject ret = new JSObject();
        ret.put("active", isPlaying || isHosting);
        call.resolve(ret);
    }

    private String getAudioAlias() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ? "audioMedia" : "audioLegacy";
    }

    @PluginMethod
    public void requestAudioPermission(PluginCall call) {
        String alias = getAudioAlias();
        if (getPermissionState(alias) == PermissionState.GRANTED) {
            if (serverInstance != null) {
                serverInstance.broadcastTracksUpdated();
            }
            JSObject ret = new JSObject();
            ret.put("granted", true);
            call.resolve(ret);
            return;
        }
        requestPermissionForAlias(alias, call, "audioPermissionCallback");
    }

    @PermissionCallback
    private void audioPermissionCallback(PluginCall call) {
        boolean granted = getPermissionState(getAudioAlias()) == PermissionState.GRANTED;
        if (granted && serverInstance != null) {
            serverInstance.broadcastTracksUpdated();
        }
        JSObject ret = new JSObject();
        ret.put("granted", granted);
        call.resolve(ret);
    }

    @PluginMethod
    public void importUrlLocal(PluginCall call) {
        String url = call.getString("url", "");
        String uploadToHostUrl = call.getString("uploadToHostUrl", "");
        if (url == null || url.trim().isEmpty()) {
            call.reject("Missing 'url' parameter.");
            return;
        }
        final String targetUrl = url.trim();
        final String hostUrl = uploadToHostUrl != null ? uploadToHostUrl.trim().replaceAll("/+$", "") : "";

        executor.execute(() -> {
            File jobDir = new File(BeatSyncServer.getTempDownloadDir(getContext()), "job_" + System.currentTimeMillis());
            try {
                File tempFile = BeatSyncServer.downloadAudioWithYtDlp(getContext(), jobDir, targetUrl);
                BeatSyncServer.SavedTrackInfo saved = BeatSyncServer.saveFileToPublicSyncWave(
                        getContext(),
                        tempFile,
                        tempFile.getName()
                );
                boolean uploaded = false;

                if (!hostUrl.isEmpty() && (hostUrl.startsWith("http://") || hostUrl.startsWith("https://"))) {
                    if (serverInstance == null || !hostUrl.equals(serverInstance.getLanUrl())) {
                        uploaded = uploadFileToHost(hostUrl + "/api/upload", tempFile);
                    }
                }

                if (serverInstance != null) {
                    serverInstance.broadcastTracksUpdated();
                }

                JSObject ret = new JSObject();
                ret.put("status", "ok");
                ret.put("name", saved.name);
                ret.put("path", saved.path);
                ret.put("uri", saved.uri != null ? saved.uri.toString() : "");
                ret.put("folder", "Music/SyncWave");
                ret.put("uploaded", uploaded);
                call.resolve(ret);
            } catch (Exception e) {
                call.reject("Local import failed: " + e.getMessage(), e);
            } finally {
                BeatSyncServer.deleteRecursively(jobDir);
            }
        });
    }

    private boolean uploadFileToHost(String endpointUrl, File file) throws IOException {
        String boundary = "----SyncWaveBoundary" + System.currentTimeMillis();
        HttpURLConnection conn = (HttpURLConnection) new URL(endpointUrl).openConnection();
        conn.setDoOutput(true);
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

        try (DataOutputStream out = new DataOutputStream(conn.getOutputStream());
             FileInputStream in = new FileInputStream(file)) {
            out.writeBytes("--" + boundary + "\r\n");
            out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"" + file.getName() + "\"\r\n");
            out.writeBytes("Content-Type: audio/mpeg\r\n\r\n");
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.writeBytes("\r\n--" + boundary + "--\r\n");
            out.flush();
        }
        int code = conn.getResponseCode();
        conn.disconnect();
        return code >= 200 && code < 300;
    }

    private static int choosePort(int preferred) {
        try (ServerSocket socket = new ServerSocket(preferred)) {
            socket.setReuseAddress(true);
            return preferred;
        } catch (IOException busy) {
            try (ServerSocket fallback = new ServerSocket(0)) {
                fallback.setReuseAddress(true);
                return fallback.getLocalPort();
            } catch (IOException e) {
                return preferred;
            }
        }
    }

    @PluginMethod
    public void startServer(PluginCall call) {
        boolean silent = Boolean.TRUE.equals(call.getBoolean("silent", false));
        if (serverInstance != null) {
            if (!silent) {
                hostingModeActive = true;
                serverInstance.setHostingEnabled(true);
                SyncWavePlaybackService.startOrUpdate(getContext(), "Hosting BeatSync Room", false, true);
            }
            call.resolve(buildStatusObject(true));
            return;
        }
        int port = choosePort(8000);
        try {
            BeatSyncServer server = new BeatSyncServer(getContext(), port);
            server.setHostingEnabled(!silent);
            // 0 timeout prevents NanoWSD from dropping idle WebSocket clients
            server.start(0, false);
            serverInstance = server;
            if (!silent) {
                hostingModeActive = true;
                SyncWavePlaybackService.startOrUpdate(getContext(), "Hosting BeatSync Room", false, true);
            }
            call.resolve(buildStatusObject(true));
        } catch (IOException e) {
            try {
                int fallbackPort = choosePort(0);
                BeatSyncServer server = new BeatSyncServer(getContext(), fallbackPort);
                server.setHostingEnabled(!silent);
                server.start(0, false);
                serverInstance = server;
                if (!silent) {
                    hostingModeActive = true;
                    SyncWavePlaybackService.startOrUpdate(getContext(), "Hosting BeatSync Room", false, true);
                }
                call.resolve(buildStatusObject(true));
            } catch (IOException retryErr) {
                call.reject("Failed to start embedded host server: " + retryErr.getMessage(), retryErr);
            }
        }
    }

    @PluginMethod
    public void stopHosting(PluginCall call) {
        hostingModeActive = false;
        if (serverInstance != null) {
            serverInstance.setHostingEnabled(false);
        }
        SyncWavePlaybackService.stop(getContext());
        call.resolve(buildStatusObject(serverInstance != null));
    }

    @PluginMethod
    public void stopServer(PluginCall call) {
        hostingModeActive = false;
        if (serverInstance != null) {
            serverInstance.setHostingEnabled(false);
            try {
                serverInstance.stop();
            } catch (Exception ignored) {
            }
            serverInstance = null;
        }
        SyncWavePlaybackService.stop(getContext());
        JSObject ret = new JSObject();
        ret.put("running", false);
        call.resolve(ret);
    }

    @PluginMethod
    public void getStatus(PluginCall call) {
        call.resolve(buildStatusObject(serverInstance != null));
    }

    private JSObject buildStatusObject(boolean running) {
        boolean isHostingNow = serverInstance != null && (hostingModeActive || serverInstance.isHostingEnabled());
        JSObject ret = new JSObject();
        ret.put("running", running);
        ret.put("hosting", isHostingNow);
        if (running && serverInstance != null) {
            int port = serverInstance.getPort();
            ret.put("ip", BeatSyncServer.getLocalIpAddress());
            ret.put("port", port);
            ret.put("url", serverInstance.getLanUrl());
            ret.put("localUrl", "http://127.0.0.1:" + port);
        }
        return ret;
    }
}
