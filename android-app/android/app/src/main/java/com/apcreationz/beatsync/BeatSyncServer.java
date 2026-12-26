package com.apcreationz.beatsync;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Build;
import android.util.Log;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoWSD;

public class BeatSyncServer extends NanoWSD {
    private static final String TAG = "BeatSyncServer";
    private static final double FUTURE_START_DELAY_MS = 2500.0;
    private static final Set<String> ALLOWED_EXTS = new HashSet<>(Arrays.asList(
            ".mp3", ".wav", ".ogg", ".m4a", ".flac", ".aac", ".webm"
    ));

    private static class ClientInfo {
        final int id;
        final String label;
        volatile String readyFor = null;
        volatile Double bestRttMs = null;
        volatile Double clockOffsetMs = null;
        volatile int latencyOffsetMs = 0;

        ClientInfo(int id, String label) {
            this.id = id;
            this.label = label;
        }
    }

    private static class QueueItem {
        final int id;
        final String url;
        final String name;

        QueueItem(int id, String url, String name) {
            this.id = id;
            this.url = url;
            this.name = name;
        }
    }

    private final Context context;
    private final File musicDir;
    private final int boundPort;

    private final Object stateLock = new Object();
    private final ConcurrentHashMap<BeatSyncWebSocket, ClientInfo> clients = new ConcurrentHashMap<>();
    private final List<QueueItem> queue = new ArrayList<>();

    private String trackUrl = null;
    private String trackName = null;
    private boolean isPlaying = false;
    private double anchorServerMs = nowMs();
    private double anchorPositionSec = 0.0;
    private int nextQueueId = 1;
    private int nextClientId = 1;

    public BeatSyncServer(Context context, int port) {
        super("0.0.0.0", port);
        this.context = context.getApplicationContext();
        this.boundPort = port;
        this.musicDir = new File(this.context.getFilesDir(), "beatsync_music");
        if (!this.musicDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            this.musicDir.mkdirs();
        }
        // Pre-select the first existing local track if any
        List<File> existing = listAudioFiles();
        if (!existing.isEmpty()) {
            File first = existing.get(0);
            this.trackUrl = "/music/" + first.getName();
            this.trackName = first.getName();
        }
    }

    public int getPort() {
        int listening = getListeningPort();
        return listening > 0 ? listening : boundPort;
    }

    public String getLanUrl() {
        return "http://" + getLocalIpAddress() + ":" + getPort();
    }

    public static String getLocalIpAddress() {
        String fallback = null;
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr.isLoopbackAddress() || !(addr instanceof Inet4Address)) {
                        continue;
                    }
                    String ip = addr.getHostAddress();
                    if (ip == null) {
                        continue;
                    }
                    if (ip.startsWith("192.168.") || ip.startsWith("10.")) {
                        return ip;
                    }
                    if (fallback == null) {
                        fallback = ip;
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Unable to enumerate network interfaces", e);
        }
        return fallback != null ? fallback : "127.0.0.1";
    }

    private static double nowMs() {
        return (double) System.currentTimeMillis();
    }

    private double getCurrentPositionSecLocked(double atServerMs) {
        if (!isPlaying) {
            return anchorPositionSec;
        }
        double elapsedSec = Math.max(0.0, (atServerMs - anchorServerMs) / 1000.0);
        return anchorPositionSec + elapsedSec;
    }

    private List<File> listAudioFiles() {
        File[] raw = musicDir.listFiles();
        List<File> files = new ArrayList<>();
        if (raw == null) {
            return files;
        }
        for (File f : raw) {
            if (!f.isFile()) {
                continue;
            }
            String lower = f.getName().toLowerCase(Locale.ROOT);
            int dot = lower.lastIndexOf('.');
            if (dot >= 0 && ALLOWED_EXTS.contains(lower.substring(dot))) {
                files.add(f);
            }
        }
        files.sort(Comparator.comparing(File::getName));
        return files;
    }

    private JSONArray buildTracksArray() {
        JSONArray arr = new JSONArray();
        for (File f : listAudioFiles()) {
            try {
                JSONObject obj = new JSONObject();
                obj.put("name", f.getName());
                obj.put("url", "/music/" + f.getName());
                arr.put(obj);
            } catch (JSONException ignored) {
            }
        }
        return arr;
    }

    private JSONArray buildQueueArrayLocked() {
        JSONArray arr = new JSONArray();
        for (QueueItem item : queue) {
            try {
                JSONObject obj = new JSONObject();
                obj.put("id", item.id);
                obj.put("url", item.url);
                obj.put("name", item.name);
                arr.put(obj);
            } catch (JSONException ignored) {
            }
        }
        return arr;
    }

    private String buildStatePayload(boolean forceSync) {
        synchronized (stateLock) {
            int total = clients.size();
            int ready = 0;
            if (trackUrl != null) {
                for (ClientInfo info : clients.values()) {
                    if (trackUrl.equals(info.readyFor)) {
                        ready++;
                    }
                }
            }
            JSONObject obj = new JSONObject();
            try {
                obj.put("type", "state");
                obj.put("track_url", trackUrl != null ? trackUrl : JSONObject.NULL);
                obj.put("track_name", trackName != null ? trackName : JSONObject.NULL);
                obj.put("is_playing", isPlaying);
                obj.put("anchor_server_ms", anchorServerMs);
                obj.put("anchor_position_sec", anchorPositionSec);
                obj.put("server_now_ms", nowMs());
                obj.put("client_count", total);
                obj.put("ready_count", ready);
                obj.put("total_count", total);
                obj.put("force_sync", forceSync);
                obj.put("queue", buildQueueArrayLocked());
            } catch (JSONException ignored) {
            }
            return obj.toString();
        }
    }

    private String buildClientsPayload() {
        synchronized (stateLock) {
            int total = clients.size();
            int ready = 0;
            if (trackUrl != null) {
                for (ClientInfo info : clients.values()) {
                    if (trackUrl.equals(info.readyFor)) {
                        ready++;
                    }
                }
            }
            JSONObject obj = new JSONObject();
            try {
                obj.put("type", "clients");
                obj.put("client_count", total);
                obj.put("ready_count", ready);
                obj.put("total_count", total);
            } catch (JSONException ignored) {
            }
            return obj.toString();
        }
    }

    private String buildQueuePayload() {
        synchronized (stateLock) {
            JSONObject obj = new JSONObject();
            try {
                obj.put("type", "queue_updated");
                obj.put("queue", buildQueueArrayLocked());
            } catch (JSONException ignored) {
            }
            return obj.toString();
        }
    }

    private String buildTracksUpdatedPayload() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("type", "tracks_updated");
            obj.put("tracks", buildTracksArray());
        } catch (JSONException ignored) {
        }
        return obj.toString();
    }

    private String buildSyncSummaryPayload() {
        synchronized (stateLock) {
            JSONArray devices = new JSONArray();
            for (ClientInfo info : clients.values()) {
                try {
                    JSONObject d = new JSONObject();
                    d.put("id", info.id);
                    d.put("label", info.label);
                    d.put("best_rtt_ms", info.bestRttMs != null ? info.bestRttMs : JSONObject.NULL);
                    d.put("clock_offset_ms", info.clockOffsetMs != null ? info.clockOffsetMs : JSONObject.NULL);
                    d.put("latency_offset_ms", info.latencyOffsetMs);
                    d.put("ready", trackUrl != null && trackUrl.equals(info.readyFor));
                    devices.put(d);
                } catch (JSONException ignored) {
                }
            }
            JSONObject obj = new JSONObject();
            try {
                obj.put("type", "sync_summary");
                obj.put("devices", devices);
            } catch (JSONException ignored) {
            }
            return obj.toString();
        }
    }

    private void resetReadinessLocked() {
        for (ClientInfo info : clients.values()) {
            info.readyFor = null;
        }
    }

    private void broadcastText(String text) {
        List<BeatSyncWebSocket> dead = new ArrayList<>();
        for (BeatSyncWebSocket ws : clients.keySet()) {
            try {
                if (ws.isOpen()) {
                    ws.send(text);
                } else {
                    dead.add(ws);
                }
            } catch (IOException e) {
                dead.add(ws);
            }
        }
        for (BeatSyncWebSocket ws : dead) {
            clients.remove(ws);
        }
    }

    @Override
    protected WebSocket openWebSocket(IHTTPSession handshake) {
        return new BeatSyncWebSocket(handshake);
    }

    @Override
    protected Response serveHttp(IHTTPSession session) {
        String uri = session.getUri();
        Method method = session.getMethod();
        if (uri == null) {
            uri = "/";
        }

        if (Method.GET.equals(method) && ("/".equals(uri) || "/index.html".equals(uri))) {
            return serveAsset("beatsync/index.html", "text/html; charset=utf-8");
        }

        if (Method.GET.equals(method) && uri.startsWith("/static/")) {
            String rel = uri.substring("/static/".length());
            if (rel.contains("..")) {
                return jsonError(Response.Status.FORBIDDEN, "Forbidden");
            }
            return serveAsset("beatsync/" + rel, guessMimeType(rel));
        }

        if (Method.GET.equals(method) && uri.startsWith("/music/")) {
            String rawName = uri.substring("/music/".length());
            String decodedName;
            try {
                decodedName = URLDecoder.decode(rawName, "UTF-8");
            } catch (Exception e) {
                decodedName = rawName;
            }
            String safeName = new File(decodedName).getName();
            File target = new File(musicDir, safeName);
            if (!target.isFile()) {
                return jsonError(Response.Status.NOT_FOUND, "Track not found");
            }
            try {
                FileInputStream fis = new FileInputStream(target);
                Response res = newFixedLengthResponse(
                        Response.Status.OK,
                        guessMimeType(safeName),
                        fis,
                        target.length()
                );
                res.addHeader("Accept-Ranges", "bytes");
                res.addHeader("Cache-Control", "no-store");
                return res;
            } catch (IOException e) {
                return jsonError(Response.Status.INTERNAL_ERROR, "Failed to read track");
            }
        }

        if (Method.GET.equals(method) && "/api/tracks".equals(uri)) {
            JSONObject obj = new JSONObject();
            try {
                obj.put("tracks", buildTracksArray());
            } catch (JSONException ignored) {
            }
            return newFixedLengthResponse(Response.Status.OK, "application/json", obj.toString());
        }

        if (Method.GET.equals(method) && "/api/info".equals(uri)) {
            JSONObject obj = new JSONObject();
            try {
                obj.put("name", Build.MODEL + " (Android Host)");
                obj.put("url", getLanUrl());
                obj.put("port", getPort());
            } catch (JSONException ignored) {
            }
            return newFixedLengthResponse(Response.Status.OK, "application/json", obj.toString());
        }

        if (Method.GET.equals(method) && "/api/qr".equals(uri)) {
            return serveQrCodePng(getLanUrl());
        }

        if (Method.POST.equals(method) && "/api/upload".equals(uri)) {
            return handleUpload(session);
        }

        if ("/api/import-url".equals(uri) || "/api/search".equals(uri)) {
            return jsonError(
                    Response.Status.NOT_IMPLEMENTED,
                    "yt-dlp URL import/search is only available on PC/Termux hosts. Use + Upload Audio on Android Host."
            );
        }

        return jsonError(Response.Status.NOT_FOUND, "Not Found");
    }

    private Response serveAsset(String assetPath, String mimeType) {
        AssetManager assets = context.getAssets();
        try (InputStream is = assets.open(assetPath)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            byte[] data = baos.toByteArray();
            return newFixedLengthResponse(
                    Response.Status.OK,
                    mimeType,
                    new ByteArrayInputStream(data),
                    data.length
            );
        } catch (IOException e) {
            return jsonError(Response.Status.NOT_FOUND, "Asset not found: " + assetPath);
        }
    }

    private Response serveQrCodePng(String url) {
        try {
            int size = 320;
            Map<EncodeHintType, Object> hints = new HashMap<>();
            hints.put(EncodeHintType.MARGIN, 2);
            BitMatrix matrix = new QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, size, size, hints);
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            for (int x = 0; x < size; x++) {
                for (int y = 0; y < size; y++) {
                    bmp.setPixel(x, y, matrix.get(x, y) ? Color.BLACK : Color.WHITE);
                }
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 100, baos);
            bmp.recycle();
            byte[] bytes = baos.toByteArray();
            Response res = newFixedLengthResponse(
                    Response.Status.OK,
                    "image/png",
                    new ByteArrayInputStream(bytes),
                    bytes.length
            );
            res.addHeader("Cache-Control", "no-store");
            return res;
        } catch (Exception e) {
            return jsonError(Response.Status.INTERNAL_ERROR, "QR generation failed: " + e.getMessage());
        }
    }

    private Response handleUpload(IHTTPSession session) {
        Map<String, String> files = new HashMap<>();
        try {
            session.parseBody(files);
        } catch (Exception e) {
            return jsonError(Response.Status.BAD_REQUEST, "Upload parse error: " + e.getMessage());
        }

        String tempPath = files.get("file");
        if (tempPath == null) {
            return jsonError(Response.Status.BAD_REQUEST, "Missing uploaded file field 'file'.");
        }

        String originalName = "track.mp3";
        List<String> nameParams = session.getParameters().get("file");
        if (nameParams != null && !nameParams.isEmpty() && nameParams.get(0) != null && !nameParams.get(0).trim().isEmpty()) {
            originalName = nameParams.get(0).trim();
        }
        String safeName = new File(originalName).getName().replaceAll("[^A-Za-z0-9._ -]+", "_");
        if (safeName.isEmpty()) {
            safeName = "track.mp3";
        }

        File dest = new File(musicDir, safeName);
        try (InputStream in = new FileInputStream(tempPath);
             FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            return jsonError(Response.Status.INTERNAL_ERROR, "Failed to save file: " + e.getMessage());
        }

        String uploadedUrl = "/music/" + safeName;
        boolean selectedImmediately = false;
        boolean queued = false;

        synchronized (stateLock) {
            if (trackUrl == null) {
                trackUrl = uploadedUrl;
                trackName = safeName;
                isPlaying = false;
                anchorPositionSec = 0.0;
                anchorServerMs = nowMs();
                resetReadinessLocked();
                selectedImmediately = true;
            } else {
                queue.add(new QueueItem(nextQueueId++, uploadedUrl, safeName));
                queued = true;
            }
        }

        broadcastText(buildTracksUpdatedPayload());
        if (queued) {
            broadcastText(buildQueuePayload());
        }
        if (selectedImmediately) {
            broadcastText(buildStatePayload(false));
        }

        JSONObject resp = new JSONObject();
        try {
            resp.put("status", "ok");
            resp.put("name", safeName);
            resp.put("url", uploadedUrl);
            resp.put("selected", selectedImmediately);
            resp.put("queued", queued);
        } catch (JSONException ignored) {
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", resp.toString());
    }

    private Response jsonError(Response.Status status, String detail) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("detail", detail);
        } catch (JSONException ignored) {
        }
        return newFixedLengthResponse(status, "application/json", obj.toString());
    }

    private static String guessMimeType(String filename) {
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html")) return "text/html; charset=utf-8";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".ogg")) return "audio/ogg";
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".flac")) return "audio/flac";
        if (lower.endsWith(".aac")) return "audio/aac";
        if (lower.endsWith(".webm")) return "audio/webm";
        return "application/octet-stream";
    }

    private class BeatSyncWebSocket extends WebSocket {
        private ClientInfo info;

        BeatSyncWebSocket(IHTTPSession handshakeRequest) {
            super(handshakeRequest);
        }

        @Override
        protected void onOpen() {
            synchronized (stateLock) {
                int id = nextClientId++;
                String label = "Device #" + id;
                info = new ClientInfo(id, label);
                clients.put(this, info);
            }
            try {
                JSONObject welcome = new JSONObject();
                welcome.put("type", "welcome");
                welcome.put("client_id", info.id);
                welcome.put("client_label", info.label);
                send(welcome.toString());
                send(buildStatePayload(false));
            } catch (Exception e) {
                Log.w(TAG, "Error sending welcome/state", e);
            }
            broadcastText(buildClientsPayload());
            broadcastText(buildSyncSummaryPayload());
        }

        @Override
        protected void onClose(WebSocketFrame.CloseCode code, String reason, boolean initiatedByRemote) {
            clients.remove(this);
            broadcastText(buildClientsPayload());
            broadcastText(buildSyncSummaryPayload());
        }

        @Override
        protected void onMessage(WebSocketFrame message) {
            String payload = message.getTextPayload();
            if (payload == null || payload.isEmpty()) {
                return;
            }
            try {
                JSONObject msg = new JSONObject(payload);
                String type = msg.optString("type", "");

                if ("ping".equals(type)) {
                    double recvMs = nowMs();
                    JSONObject pong = new JSONObject();
                    pong.put("type", "pong");
                    pong.put("client_send_ms", msg.optDouble("client_send_ms", recvMs));
                    pong.put("server_recv_ms", recvMs);
                    pong.put("server_send_ms", nowMs());
                    send(pong.toString());
                } else if ("client_ready".equals(type)) {
                    String readyUrl = msg.isNull("track_url") ? null : msg.optString("track_url", null);
                    boolean isReady = msg.optBoolean("ready", false);
                    synchronized (stateLock) {
                        ClientInfo c = clients.get(this);
                        if (c != null) {
                            if (isReady && readyUrl != null && readyUrl.equals(trackUrl)) {
                                c.readyFor = readyUrl;
                            } else if (!isReady && (readyUrl == null || readyUrl.equals(c.readyFor))) {
                                c.readyFor = null;
                            }
                        }
                    }
                    broadcastText(buildClientsPayload());
                    broadcastText(buildSyncSummaryPayload());
                } else if ("sync_report".equals(type)) {
                    synchronized (stateLock) {
                        ClientInfo c = clients.get(this);
                        if (c != null) {
                            if (msg.has("best_rtt_ms") && !msg.isNull("best_rtt_ms")) {
                                double rtt = msg.optDouble("best_rtt_ms", Double.NaN);
                                if (!Double.isNaN(rtt) && !Double.isInfinite(rtt) && rtt >= 0 && rtt < 60000) {
                                    c.bestRttMs = Math.round(rtt * 100.0) / 100.0;
                                }
                            }
                            if (msg.has("clock_offset_ms") && !msg.isNull("clock_offset_ms")) {
                                double offset = msg.optDouble("clock_offset_ms", Double.NaN);
                                if (!Double.isNaN(offset) && !Double.isInfinite(offset) && Math.abs(offset) < 86400000) {
                                    c.clockOffsetMs = Math.round(offset * 100.0) / 100.0;
                                }
                            }
                            if (msg.has("latency_offset_ms") && !msg.isNull("latency_offset_ms")) {
                                int lat = (int) Math.round(msg.optDouble("latency_offset_ms", 0));
                                c.latencyOffsetMs = Math.max(-100, Math.min(100, lat));
                            }
                        }
                    }
                    broadcastText(buildSyncSummaryPayload());
                } else if ("select_track".equals(type)) {
                    String url = msg.optString("url", null);
                    String name = msg.optString("name", null);
                    if (url != null && !url.isEmpty()) {
                        synchronized (stateLock) {
                            trackUrl = url;
                            trackName = (name != null && !name.isEmpty()) ? name : new File(url).getName();
                            isPlaying = false;
                            anchorPositionSec = 0.0;
                            anchorServerMs = nowMs();
                            resetReadinessLocked();
                        }
                        broadcastText(buildStatePayload(false));
                    }
                } else if ("queue_add".equals(type)) {
                    String url = msg.optString("url", null);
                    String name = msg.optString("name", null);
                    if (url != null && !url.isEmpty()) {
                        synchronized (stateLock) {
                            String finalName = (name != null && !name.isEmpty()) ? name : new File(url).getName();
                            queue.add(new QueueItem(nextQueueId++, url, finalName));
                        }
                        broadcastText(buildQueuePayload());
                    }
                } else if ("queue_remove".equals(type)) {
                    if (msg.has("id") && !msg.isNull("id")) {
                        int targetId = msg.optInt("id", -1);
                        synchronized (stateLock) {
                            queue.removeIf(item -> item.id == targetId);
                        }
                        broadcastText(buildQueuePayload());
                    }
                } else if ("queue_clear".equals(type)) {
                    synchronized (stateLock) {
                        queue.clear();
                    }
                    broadcastText(buildQueuePayload());
                } else if ("queue_play_item".equals(type)) {
                    int targetId = msg.optInt("id", -1);
                    QueueItem chosen = null;
                    synchronized (stateLock) {
                        for (int i = 0; i < queue.size(); i++) {
                            if (queue.get(i).id == targetId) {
                                chosen = queue.remove(i);
                                break;
                            }
                        }
                        if (chosen != null) {
                            trackUrl = chosen.url;
                            trackName = chosen.name;
                            isPlaying = false;
                            anchorPositionSec = 0.0;
                            anchorServerMs = nowMs();
                            resetReadinessLocked();
                        }
                    }
                    if (chosen != null) {
                        broadcastText(buildQueuePayload());
                        broadcastText(buildStatePayload(false));
                    }
                } else if ("play_next".equals(type)) {
                    QueueItem chosen = null;
                    synchronized (stateLock) {
                        if (!queue.isEmpty()) {
                            chosen = queue.remove(0);
                            trackUrl = chosen.url;
                            trackName = chosen.name;
                            isPlaying = false;
                            anchorPositionSec = 0.0;
                            anchorServerMs = nowMs();
                            resetReadinessLocked();
                        }
                    }
                    if (chosen != null) {
                        broadcastText(buildQueuePayload());
                        broadcastText(buildStatePayload(false));
                    }
                } else if ("play".equals(type)) {
                    synchronized (stateLock) {
                        if (trackUrl == null) {
                            return;
                        }
                        double pos = msg.has("position_sec")
                                ? msg.optDouble("position_sec", getCurrentPositionSecLocked(nowMs()))
                                : getCurrentPositionSecLocked(nowMs());
                        isPlaying = true;
                        anchorPositionSec = Math.max(0.0, pos);
                        anchorServerMs = nowMs() + FUTURE_START_DELAY_MS;
                    }
                    broadcastText(buildStatePayload(false));
                } else if ("pause".equals(type)) {
                    synchronized (stateLock) {
                        double pos = msg.has("position_sec")
                                ? msg.optDouble("position_sec", getCurrentPositionSecLocked(nowMs()))
                                : getCurrentPositionSecLocked(nowMs());
                        isPlaying = false;
                        anchorPositionSec = Math.max(0.0, pos);
                        anchorServerMs = nowMs();
                    }
                    broadcastText(buildStatePayload(false));
                } else if ("seek".equals(type)) {
                    double pos = Math.max(0.0, msg.optDouble("position_sec", 0.0));
                    synchronized (stateLock) {
                        anchorPositionSec = pos;
                        anchorServerMs = isPlaying ? nowMs() + FUTURE_START_DELAY_MS : nowMs();
                    }
                    broadcastText(buildStatePayload(false));
                } else if ("sync_now".equals(type)) {
                    JSONObject recal = new JSONObject();
                    recal.put("type", "recalibrate");
                    broadcastText(recal.toString());
                    synchronized (stateLock) {
                        if (trackUrl != null && isPlaying) {
                            double targetMs = nowMs() + FUTURE_START_DELAY_MS;
                            anchorPositionSec = Math.max(0.0, getCurrentPositionSecLocked(targetMs));
                            anchorServerMs = targetMs;
                        } else {
                            anchorServerMs = nowMs();
                        }
                    }
                    broadcastText(buildStatePayload(true));
                }
            } catch (Exception e) {
                Log.w(TAG, "WS message error", e);
            }
        }

        @Override
        protected void onPong(WebSocketFrame pong) {
            // No-op
        }

        @Override
        protected void onException(IOException exception) {
            clients.remove(this);
            broadcastText(buildClientsPayload());
            broadcastText(buildSyncSummaryPayload());
        }
    }
}

