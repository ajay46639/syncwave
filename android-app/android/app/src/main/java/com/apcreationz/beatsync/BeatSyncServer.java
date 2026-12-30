package com.apcreationz.beatsync;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.res.AssetManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.yausername.ffmpeg.FFmpeg;
import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import com.yausername.youtubedl_android.YoutubeDLResponse;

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
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoWSD;

public class BeatSyncServer extends NanoWSD {
    private static final String TAG = "BeatSyncServer";
    private static final double FUTURE_START_DELAY_MS = 2500.0;
    private static final long CLIENT_HEARTBEAT_TIMEOUT_MS = 20000L;
    private static final Set<String> ALLOWED_EXTS = new HashSet<>(Arrays.asList(
            ".mp3", ".wav", ".ogg", ".opus", ".m4a", ".flac", ".aac", ".webm"
    ));
    private static final List<String> STEM_NAMES = Arrays.asList("vocals", "drums", "bass", "other");
    private static final List<String> YT_DLP_FALLBACK_EXTS = Arrays.asList(
            ".m4a", ".mp3", ".webm", ".opus", ".ogg"
    );

    private static List<String> normalizeStems(JSONArray rawStems, String fallbackSingle) {
        Set<String> selected = new LinkedHashSet<>();
        boolean sawFull = false;
        if (rawStems != null) {
            for (int i = 0; i < rawStems.length(); i++) {
                String s = rawStems.optString(i, "").trim().toLowerCase(Locale.ROOT);
                if ("full".equals(s)) {
                    sawFull = true;
                    break;
                }
                if (STEM_NAMES.contains(s)) {
                    selected.add(s);
                }
            }
        } else if (fallbackSingle != null) {
            String s = fallbackSingle.trim().toLowerCase(Locale.ROOT);
            if ("full".equals(s)) {
                sawFull = true;
            } else if (STEM_NAMES.contains(s)) {
                selected.add(s);
            }
        }

        if (sawFull || selected.isEmpty() || selected.size() == STEM_NAMES.size()) {
            return Collections.singletonList("full");
        }
        List<String> ordered = new ArrayList<>();
        for (String name : STEM_NAMES) {
            if (selected.contains(name)) {
                ordered.add(name);
            }
        }
        return ordered;
    }

    private static JSONArray stemsToJsonArray(List<String> stems) {
        JSONArray arr = new JSONArray();
        List<String> safe = (stems == null || stems.isEmpty()) ? Collections.singletonList("full") : stems;
        for (String s : safe) {
            arr.put(s);
        }
        return arr;
    }

    private static class ClientInfo {
        final int id;
        volatile String label;
        volatile String readyFor = null;
        volatile Double bestRttMs = null;
        volatile Double clockOffsetMs = null;
        volatile int latencyOffsetMs = 0;
        volatile int volume = 100;
        volatile boolean muted = false;
        volatile List<String> stems = Collections.singletonList("full");
        volatile long lastSeenMs = System.currentTimeMillis();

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

    private static class DeviceTrack {
        final String id;
        final Uri uri;
        final String name;
        final String url;
        final long sizeBytes;
        final long modifiedMs;
        final double durationSec;
        final String mimeType;

        DeviceTrack(String id, Uri uri, String name, String url, long sizeBytes, long modifiedMs, double durationSec, String mimeType) {
            this.id = id;
            this.uri = uri;
            this.name = name;
            this.url = url;
            this.sizeBytes = sizeBytes;
            this.modifiedMs = modifiedMs;
            this.durationSec = durationSec;
            this.mimeType = mimeType;
        }
    }

    private final Context context;
    private final File musicDir;
    private final int boundPort;
    private static volatile int activeBoundPort = 8000;

    public static int getActiveBoundPort() {
        return activeBoundPort;
    }

    private final Object stateLock = new Object();
    private final ConcurrentHashMap<BeatSyncWebSocket, ClientInfo> clients = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, DeviceTrack> deviceTracks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Double> durationCache = new ConcurrentHashMap<>();
    private final List<QueueItem> queue = new ArrayList<>();
    private final ScheduledExecutorService heartbeatPruner = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean hostingEnabled = false;

    public void setHostingEnabled(boolean enabled) {
        this.hostingEnabled = enabled;
    }

    public boolean isHostingEnabled() {
        return hostingEnabled;
    }

    private static boolean isLoopbackClient(IHTTPSession session) {
        if (session == null) return false;
        String ip = session.getRemoteIpAddress();
        if (ip == null) return false;
        return "127.0.0.1".equals(ip)
                || "::1".equals(ip)
                || "0:0:0:0:0:0:0:1".equals(ip)
                || "localhost".equalsIgnoreCase(ip);
    }

    private String trackUrl = null;
    private String trackName = null;
    private boolean isPlaying = false;
    private boolean autoPlayPending = false;
    private double anchorServerMs = nowMs();
    private double anchorPositionSec = 0.0;
    private int nextQueueId = 1;
    private int nextClientId = 1;
    private boolean orbitEnabled = false;
    private double orbitPeriodSec = 8.0;
    private String orbitDirection = "cw";
    private double orbitStartServerMs = 0.0;
    private final List<String> orbitOrder = new ArrayList<>();

    public BeatSyncServer(Context context, int port) {
        super("0.0.0.0", port);
        this.context = context.getApplicationContext();
        this.boundPort = port;
        activeBoundPort = port;
        // Permanent internal storage directory (never auto-deleted on app close).
        this.musicDir = new File(this.context.getFilesDir(), "music");
        if (!this.musicDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            this.musicDir.mkdirs();
        }
        migrateLegacyMusicDir();
        // Pre-select the first existing local track if any
        List<File> existing = listAudioFiles();
        if (!existing.isEmpty()) {
            File first = existing.get(0);
            this.trackUrl = "/music/" + first.getName();
            this.trackName = first.getName();
        }
        startHeartbeatPruner();
    }

    private void startHeartbeatPruner() {
        heartbeatPruner.scheduleAtFixedRate(() -> {
            long now = System.currentTimeMillis();
            List<BeatSyncWebSocket> stale = new ArrayList<>();
            for (Map.Entry<BeatSyncWebSocket, ClientInfo> entry : clients.entrySet()) {
                if (now - entry.getValue().lastSeenMs > CLIENT_HEARTBEAT_TIMEOUT_MS) {
                    stale.add(entry.getKey());
                }
            }
            if (!stale.isEmpty()) {
                for (BeatSyncWebSocket socket : stale) {
                    clients.remove(socket);
                    try {
                        socket.close(WebSocketFrame.CloseCode.GoingAway, "heartbeat timeout", false);
                    } catch (Exception ignored) {
                    }
                }
                broadcastText(buildClientsPayload());
                broadcastText(buildSyncSummaryPayload());
                broadcastText(buildOrbitPayload());
                maybeTriggerAllReadyAutoplay();
            }
        }, 5, 5, TimeUnit.SECONDS);
    }

    @Override
    public void stop() {
        try {
            heartbeatPruner.shutdownNow();
        } catch (Exception ignored) {
        }
        super.stop();
    }

    private void migrateLegacyMusicDir() {
        File legacyDir = new File(this.context.getFilesDir(), "beatsync_music");
        if (!legacyDir.isDirectory()) {
            return;
        }
        File[] legacyFiles = legacyDir.listFiles();
        if (legacyFiles == null) {
            return;
        }
        for (File src : legacyFiles) {
            if (!src.isFile()) continue;
            File dst = new File(this.musicDir, src.getName());
            if (!dst.exists()) {
                //noinspection ResultOfMethodCallIgnored
                src.renameTo(dst);
            }
        }
    }

    public static final String PUBLIC_MUSIC_RELATIVE_PATH = Environment.DIRECTORY_MUSIC + "/SyncWave";

    public static class SavedTrackInfo {
        public final String name;
        public final String path;
        public final Uri uri;
        public final long sizeBytes;
        public final long modifiedMs;
        public final String mimeType;

        public SavedTrackInfo(String name, String path, Uri uri, long sizeBytes, long modifiedMs, String mimeType) {
            this.name = name;
            this.path = path;
            this.uri = uri;
            this.sizeBytes = sizeBytes;
            this.modifiedMs = modifiedMs;
            this.mimeType = mimeType;
        }
    }

    public static File getPermanentMusicDir(Context ctx) {
        File dir = new File(ctx.getApplicationContext().getFilesDir(), "music");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    public static File getPublicSyncWaveDirLegacy() {
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "SyncWave");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    public static File getTempDownloadDir(Context ctx) {
        File dir = new File(ctx.getApplicationContext().getCacheDir(), "syncwave_dl");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    public static void deleteRecursively(File target) {
        if (target == null || !target.exists()) return;
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        target.delete();
    }

    private static String sanitizePublicFilename(String rawName) {
        String name = new File(rawName != null ? rawName : "track.m4a").getName();
        name = name.replaceAll("[^A-Za-z0-9._ -]+", "_").trim();
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            name = "track_" + System.currentTimeMillis() + ".m4a";
        }
        return name;
    }

    public static SavedTrackInfo saveFileToPublicSyncWave(Context ctx, File sourceFile, String preferredName) throws IOException {
        if (sourceFile == null || !sourceFile.isFile()) {
            throw new IOException("Source audio file does not exist.");
        }
        Context appCtx = ctx.getApplicationContext();
        String safeName = sanitizePublicFilename(preferredName != null ? preferredName : sourceFile.getName());
        String mime = guessMimeType(safeName);
        if ("application/octet-stream".equals(mime)) {
            mime = "audio/mp4";
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = appCtx.getContentResolver();
            Uri collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);

            ContentValues values = new ContentValues();
            values.put(MediaStore.Audio.Media.DISPLAY_NAME, safeName);
            values.put(MediaStore.Audio.Media.MIME_TYPE, mime);
            values.put(MediaStore.Audio.Media.RELATIVE_PATH, PUBLIC_MUSIC_RELATIVE_PATH);
            values.put(MediaStore.Audio.Media.IS_PENDING, 1);

            Uri itemUri = resolver.insert(collection, values);
            if (itemUri == null) {
                throw new IOException("Failed to create MediaStore entry in Music/SyncWave.");
            }
            long written = 0L;
            try (InputStream in = new FileInputStream(sourceFile);
                 OutputStream out = resolver.openOutputStream(itemUri)) {
                if (out == null) {
                    throw new IOException("Failed to open output stream for Music/SyncWave.");
                }
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    written += n;
                }
                out.flush();
            } catch (IOException e) {
                try {
                    resolver.delete(itemUri, null, null);
                } catch (Exception ignored) {
                }
                throw e;
            }

            ContentValues doneValues = new ContentValues();
            doneValues.put(MediaStore.Audio.Media.IS_PENDING, 0);
            resolver.update(itemUri, doneValues, null, null);

            String actualName = safeName;
            try (Cursor c = resolver.query(itemUri, new String[]{MediaStore.Audio.Media.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String queried = c.getString(0);
                    if (queried != null && !queried.trim().isEmpty()) {
                        actualName = queried.trim();
                    }
                }
            } catch (Exception ignored) {
            }

            return new SavedTrackInfo(
                    actualName,
                    PUBLIC_MUSIC_RELATIVE_PATH + "/" + actualName,
                    itemUri,
                    written > 0 ? written : sourceFile.length(),
                    System.currentTimeMillis(),
                    mime
            );
        }

        // Android 9 (API 28) and below: save directly into public Music/SyncWave folder and notify MediaScanner.
        File publicDir = getPublicSyncWaveDirLegacy();
        File dest = new File(publicDir, safeName);
        if (dest.exists()) {
            int dot = safeName.lastIndexOf('.');
            String base = dot > 0 ? safeName.substring(0, dot) : safeName;
            String ext = dot > 0 ? safeName.substring(dot) : "";
            int idx = 1;
            while (dest.exists()) {
                dest = new File(publicDir, base + "_" + idx + ext);
                idx++;
            }
        }
        long written = 0L;
        try (InputStream in = new FileInputStream(sourceFile);
             FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                written += n;
            }
            out.flush();
        }
        MediaScannerConnection.scanFile(
                appCtx,
                new String[]{dest.getAbsolutePath()},
                new String[]{mime},
                null
        );
        return new SavedTrackInfo(
                dest.getName(),
                dest.getAbsolutePath(),
                Uri.fromFile(dest),
                written > 0 ? written : dest.length(),
                dest.lastModified(),
                mime
        );
    }

    public static SavedTrackInfo downloadAudioWithYtDlpToPublic(Context ctx, String url) throws Exception {
        File jobDir = new File(getTempDownloadDir(ctx), "job_" + System.currentTimeMillis());
        try {
            File tempFile = downloadAudioWithYtDlp(ctx, jobDir, url);
            return saveFileToPublicSyncWave(ctx, tempFile, tempFile.getName());
        } finally {
            deleteRecursively(jobDir);
        }
    }

    public static List<SavedTrackInfo> listPublicSyncWaveTracks(Context ctx) {
        List<SavedTrackInfo> found = new ArrayList<>();
        Set<String> seenNames = new HashSet<>();
        Context appCtx = ctx.getApplicationContext();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                ContentResolver resolver = appCtx.getContentResolver();
                Uri collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
                String[] projection = new String[]{
                        MediaStore.Audio.Media._ID,
                        MediaStore.Audio.Media.DISPLAY_NAME,
                        MediaStore.Audio.Media.SIZE,
                        MediaStore.Audio.Media.DATE_MODIFIED,
                        MediaStore.Audio.Media.MIME_TYPE,
                        MediaStore.Audio.Media.RELATIVE_PATH
                };
                String selection = MediaStore.Audio.Media.RELATIVE_PATH + " LIKE ? AND "
                        + MediaStore.Audio.Media.IS_PENDING + " = 0";
                String[] selectionArgs = new String[]{PUBLIC_MUSIC_RELATIVE_PATH + "%"};
                String sortOrder = MediaStore.Audio.Media.DATE_MODIFIED + " DESC";

                try (Cursor cursor = resolver.query(collection, projection, selection, selectionArgs, sortOrder)) {
                    if (cursor != null) {
                        int idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID);
                        int nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME);
                        int sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE);
                        int modCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED);
                        int mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE);

                        while (cursor.moveToNext()) {
                            long id = cursor.getLong(idCol);
                            String name = cursor.getString(nameCol);
                            if (name == null || name.trim().isEmpty()) continue;
                            name = name.trim();
                            String lower = name.toLowerCase(Locale.ROOT);
                            int dot = lower.lastIndexOf('.');
                            if (dot < 0 || !ALLOWED_EXTS.contains(lower.substring(dot))) continue;
                            if (!seenNames.add(name)) continue;

                            long size = Math.max(0L, cursor.getLong(sizeCol));
                            long modMs = Math.max(0L, cursor.getLong(modCol)) * 1000L;
                            String mime = cursor.getString(mimeCol);
                            if (mime == null || mime.isEmpty()) mime = guessMimeType(name);
                            Uri uri = ContentUris.withAppendedId(collection, id);
                            found.add(new SavedTrackInfo(name, PUBLIC_MUSIC_RELATIVE_PATH + "/" + name, uri, size, modMs, mime));
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed listing MediaStore Music/SyncWave", e);
            }
            return found;
        }

        File publicDir = getPublicSyncWaveDirLegacy();
        File[] raw = publicDir.listFiles();
        if (raw != null) {
            for (File f : raw) {
                if (!f.isFile()) continue;
                String lower = f.getName().toLowerCase(Locale.ROOT);
                int dot = lower.lastIndexOf('.');
                if (dot < 0 || !ALLOWED_EXTS.contains(lower.substring(dot))) continue;
                if (!seenNames.add(f.getName())) continue;
                found.add(new SavedTrackInfo(
                        f.getName(),
                        f.getAbsolutePath(),
                        Uri.fromFile(f),
                        f.length(),
                        f.lastModified(),
                        guessMimeType(f.getName())
                ));
            }
        }
        found.sort(Comparator.comparing(t -> t.name));
        return found;
    }

    public static SavedTrackInfo findPublicSyncWaveTrack(Context ctx, String safeName) {
        if (safeName == null || safeName.isEmpty()) return null;
        SavedTrackInfo ciMatch = null;
        for (SavedTrackInfo info : listPublicSyncWaveTracks(ctx)) {
            if (safeName.equals(info.name)) return info;
            if (ciMatch == null && safeName.equalsIgnoreCase(info.name)) ciMatch = info;
        }
        return ciMatch;
    }

    public static boolean deletePublicSyncWaveTrack(Context ctx, String safeName) {
        SavedTrackInfo info = findPublicSyncWaveTrack(ctx, safeName);
        if (info == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                return ctx.getApplicationContext().getContentResolver().delete(info.uri, null, null) > 0;
            } catch (Exception e) {
                Log.w(TAG, "Failed deleting from MediaStore Music/SyncWave: " + safeName, e);
                return false;
            }
        }
        File target = new File(info.path);
        boolean deleted = target.delete();
        if (deleted) {
            MediaScannerConnection.scanFile(
                    ctx.getApplicationContext(),
                    new String[]{target.getAbsolutePath()},
                    null,
                    null
            );
        }
        return deleted;
    }

    private static void ensureYtDlpInitialized(Context ctx) throws Exception {
        if (!MainActivity.isYtDlpReady()) {
            YoutubeDL.getInstance().init(ctx.getApplicationContext());
            FFmpeg.getInstance().init(ctx.getApplicationContext());
        }
    }

    private static final String YT_DLP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static String extractReadableYtDlpError(String err, String out, String fallback) {
        String combined = ((err != null ? err : "") + "\n" + (out != null ? out : "")).trim();
        if (combined.isEmpty()) {
            return fallback;
        }
        String[] lines = combined.split("\\r?\\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (line.startsWith("ERROR:") || line.contains("HTTP Error") || line.contains("403") || line.contains("Forbidden")) {
                return line.replaceFirst("^ERROR:\\s*", "");
            }
        }
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (!line.isEmpty()) {
                return line;
            }
        }
        return fallback;
    }

    private static boolean hasYtDlpAudioExt(File file) {
        if (file == null || !file.isFile()) return false;
        String lower = file.getName().toLowerCase(Locale.ROOT);
        for (String ext : YT_DLP_FALLBACK_EXTS) {
            if (lower.endsWith(ext)) return true;
        }
        return false;
    }

    private static boolean isFormatUnavailableError(String... parts) {
        for (String p : parts) {
            if (p != null && p.toLowerCase(Locale.ROOT).contains("requested format is not available")) {
                return true;
            }
        }
        return false;
    }

    private static YoutubeDLRequest buildYtDlpDownloadRequest(String url, String outputTemplate, boolean includeFormatFlag) {
        YoutubeDLRequest request = new YoutubeDLRequest(url);
        request.addOption("--no-check-certificates");
        request.addOption("--geo-bypass");
        request.addOption("--retries", "3");
        if (includeFormatFlag) {
            request.addOption("--extractor-args", "youtube:player_client=android,tv_embedded,web");
            request.addOption("--user-agent", YT_DLP_USER_AGENT);
            request.addOption("-f", "bestaudio/best");
        }
        request.addOption("-x");
        request.addOption("--audio-format", "m4a");
        request.addOption("--no-playlist");
        request.addOption("--restrict-filenames");
        request.addOption("--no-warnings");
        request.addOption("-o", outputTemplate);
        request.addOption("--print", "after_move:filepath");
        return request;
    }

    public static File downloadAudioWithYtDlp(Context ctx, File targetDir, String url) throws Exception {
        if (!targetDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            targetDir.mkdirs();
        }
        ensureYtDlpInitialized(ctx);

        String outputTemplate = new File(targetDir, "%(title).80B.%(ext)s").getAbsolutePath();
        long startedAt = System.currentTimeMillis() - 1000L;

        YoutubeDLResponse response;
        try {
            response = YoutubeDL.getInstance().execute(buildYtDlpDownloadRequest(url, outputTemplate, true));
        } catch (Exception e) {
            if (isFormatUnavailableError(e.getMessage())) {
                Log.w(TAG, "yt-dlp format unavailable on first attempt; retrying without -f for URL: " + url);
                try {
                    response = YoutubeDL.getInstance().execute(buildYtDlpDownloadRequest(url, outputTemplate, false));
                } catch (Exception retryErr) {
                    Log.e(TAG, "yt-dlp fallback retry failed for URL: " + url + " | detail=" + retryErr.getMessage(), retryErr);
                    throw new IOException(extractReadableYtDlpError(retryErr.getMessage(), null, "Download failed. Please try again."), retryErr);
                }
            } else {
                Log.e(TAG, "yt-dlp download threw exception for URL: " + url + " | detail=" + e.getMessage(), e);
                String msg = extractReadableYtDlpError(e.getMessage(), null, "Download failed. Please try again.");
                throw new IOException(msg, e);
            }
        }

        if (response.getExitCode() != 0 && isFormatUnavailableError(response.getErr(), response.getOut())) {
            Log.w(TAG, "yt-dlp exited " + response.getExitCode() + " with format unavailable; retrying without -f for URL: " + url);
            try {
                response = YoutubeDL.getInstance().execute(buildYtDlpDownloadRequest(url, outputTemplate, false));
            } catch (Exception retryErr) {
                Log.e(TAG, "yt-dlp fallback retry failed for URL: " + url + " | detail=" + retryErr.getMessage(), retryErr);
                throw new IOException(extractReadableYtDlpError(retryErr.getMessage(), null, "Download failed. Please try again."), retryErr);
            }
        }

        String out = response.getOut();
        String err = response.getErr();
        if (response.getExitCode() != 0) {
            Log.e(TAG, "yt-dlp download failed (exit " + response.getExitCode() + ") for URL: " + url
                    + "\nSTDOUT: " + out + "\nSTDERR: " + err);
            throw new IOException(extractReadableYtDlpError(
                    err,
                    out,
                    "yt-dlp download failed (exit code " + response.getExitCode() + ")."
            ));
        }

        if (out != null && !out.trim().isEmpty()) {
            String[] lines = out.trim().split("\\r?\\n");
            for (int i = lines.length - 1; i >= 0; i--) {
                String line = lines[i].trim();
                if (!line.isEmpty()) {
                    File candidate = new File(line);
                    if (hasYtDlpAudioExt(candidate)) {
                        return candidate;
                    }
                    // If yt-dlp printed a pre-conversion path, check sibling converted extensions (.m4a, .mp3, .webm, .opus, .ogg).
                    String name = candidate.getName();
                    int dot = name.lastIndexOf('.');
                    if (dot > 0 && candidate.getParentFile() != null) {
                        String base = name.substring(0, dot);
                        for (String ext : YT_DLP_FALLBACK_EXTS) {
                            File alt = new File(candidate.getParentFile(), base + ext);
                            if (alt.isFile()) {
                                return alt;
                            }
                        }
                    }
                    if (candidate.isFile()) {
                        return candidate;
                    }
                }
            }
        }

        // Fallback: pick the most recently modified audio file (.m4a/.mp3/.webm/.opus/.ogg) in targetDir.
        File[] files = targetDir.listFiles();
        File newest = null;
        if (files != null) {
            for (File f : files) {
                if (!hasYtDlpAudioExt(f)) continue;
                if (f.lastModified() >= startedAt && (newest == null || f.lastModified() > newest.lastModified())) {
                    newest = f;
                }
            }
        }
        if (newest != null) {
            return newest;
        }
        Log.e(TAG, "yt-dlp finished without locating file for URL: " + url + "\nSTDOUT: " + out + "\nSTDERR: " + err);
        throw new IOException(extractReadableYtDlpError(err, out, "Downloaded file could not be located in " + targetDir.getName()));
    }

    public static JSONArray searchWithYtDlp(Context ctx, String query) throws Exception {
        ensureYtDlpInitialized(ctx);
        YoutubeDLRequest request = new YoutubeDLRequest("ytsearch5:" + query);
        request.addOption("--no-check-certificates");
        request.addOption("--extractor-args", "youtube:player_client=android,tv_embedded,web");
        request.addOption("--user-agent", YT_DLP_USER_AGENT);
        request.addOption("--geo-bypass");
        request.addOption("--retries", "3");
        request.addOption("--flat-playlist");
        request.addOption("--dump-json");
        request.addOption("--no-warnings");
        request.addOption("--skip-download");

        YoutubeDLResponse response;
        try {
            response = YoutubeDL.getInstance().execute(request);
        } catch (Exception e) {
            Log.e(TAG, "yt-dlp search threw exception for query: " + query + " | detail=" + e.getMessage(), e);
            throw new IOException(extractReadableYtDlpError(e.getMessage(), null, "Online search failed."), e);
        }
        String out = response.getOut();
        String err = response.getErr();
        if (response.getExitCode() != 0) {
            Log.e(TAG, "yt-dlp search failed (exit " + response.getExitCode() + ") for query: " + query
                    + "\nSTDOUT: " + out + "\nSTDERR: " + err);
            throw new IOException(extractReadableYtDlpError(
                    err,
                    out,
                    "Search failed (exit code " + response.getExitCode() + ")."
            ));
        }
        JSONArray results = new JSONArray();
        if (out == null || out.trim().isEmpty()) {
            return results;
        }
        String[] lines = out.split("\\r?\\n");
        for (String rawLine : lines) {
            if (results.length() >= 5) break;
            String line = rawLine.trim();
            if (!line.startsWith("{")) continue;
            try {
                JSONObject entry = new JSONObject(line);
                String title = entry.optString("title", "Untitled");
                String entryUrl = entry.optString("webpage_url", entry.optString("url", ""));
                if (!entryUrl.isEmpty() && !entryUrl.startsWith("http://") && !entryUrl.startsWith("https://")) {
                    String videoId = entry.optString("id", entryUrl);
                    entryUrl = "https://www.youtube.com/watch?v=" + videoId;
                }
                if (entryUrl.isEmpty()) continue;
                JSONObject item = new JSONObject();
                item.put("title", title);
                item.put("url", entryUrl);
                if (entry.has("duration") && !entry.isNull("duration")) {
                    item.put("duration", entry.optDouble("duration"));
                } else {
                    item.put("duration", JSONObject.NULL);
                }
                results.put(item);
            } catch (JSONException ignored) {
            }
        }
        return results;
    }

    private Double probeDurationSec(File file) {
        String key = file.getName() + ":" + file.length() + ":" + file.lastModified();
        Double cached = durationCache.get(key);
        if (cached != null) {
            return cached >= 0 ? cached : null;
        }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            String durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (durStr != null && !durStr.isEmpty()) {
                double sec = Double.parseDouble(durStr) / 1000.0;
                double rounded = Math.round(sec * 100.0) / 100.0;
                durationCache.put(key, rounded);
                return rounded;
            }
        } catch (Exception ignored) {
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
        durationCache.put(key, -1.0);
        return null;
    }

    private JSONObject buildStoragePayload() {
        JSONArray arr = new JSONArray();
        Set<String> hostNames = new HashSet<>();
        long totalBytes = 0L;
        for (SavedTrackInfo info : listPublicSyncWaveTracks(context)) {
            hostNames.add(info.name.toLowerCase(Locale.ROOT));
            try {
                totalBytes += info.sizeBytes;
                JSONObject obj = new JSONObject();
                obj.put("name", info.name);
                obj.put("url", "/music/" + info.name);
                obj.put("size_bytes", info.sizeBytes);
                obj.put("duration_sec", JSONObject.NULL);
                obj.put("modified_ms", info.modifiedMs);
                obj.put("source", "host");
                obj.put("folder", "Music/SyncWave");
                arr.put(obj);
            } catch (JSONException ignored) {
            }
        }
        for (File f : listAudioFiles()) {
            if (!hostNames.add(f.getName().toLowerCase(Locale.ROOT))) continue;
            try {
                long size = f.length();
                totalBytes += size;
                Double dur = probeDurationSec(f);
                JSONObject obj = new JSONObject();
                obj.put("name", f.getName());
                obj.put("url", "/music/" + f.getName());
                obj.put("size_bytes", size);
                obj.put("duration_sec", dur != null ? dur : JSONObject.NULL);
                obj.put("modified_ms", f.lastModified());
                obj.put("source", "host");
                arr.put(obj);
            } catch (JSONException ignored) {
            }
        }
        for (DeviceTrack dt : scanDeviceMusic()) {
            if (hostNames.contains(dt.name.toLowerCase(Locale.ROOT))) continue;
            try {
                totalBytes += dt.sizeBytes;
                JSONObject obj = new JSONObject();
                obj.put("name", dt.name);
                obj.put("url", dt.url);
                obj.put("size_bytes", dt.sizeBytes);
                obj.put("duration_sec", dt.durationSec > 0 ? dt.durationSec : JSONObject.NULL);
                obj.put("modified_ms", dt.modifiedMs);
                obj.put("source", "device");
                arr.put(obj);
            } catch (JSONException ignored) {
            }
        }
        JSONObject resp = new JSONObject();
        try {
            resp.put("tracks", arr);
            resp.put("total_bytes", totalBytes);
            resp.put("count", arr.length());
            resp.put("folder", "Music/SyncWave");
        } catch (JSONException ignored) {
        }
        return resp;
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

    private List<DeviceTrack> scanDeviceMusic() {
        List<DeviceTrack> found = new ArrayList<>();
        deviceTracks.clear();
        try {
            ContentResolver resolver = context.getContentResolver();
            Uri collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
            String[] projection = new String[]{
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.DISPLAY_NAME,
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.SIZE,
                    MediaStore.Audio.Media.DATE_MODIFIED,
                    MediaStore.Audio.Media.DURATION,
                    MediaStore.Audio.Media.MIME_TYPE
            };
            String selection = MediaStore.Audio.Media.SIZE + " > ?";
            String[] selectionArgs = new String[]{"50000"};
            String sortOrder = MediaStore.Audio.Media.DATE_MODIFIED + " DESC";

            try (Cursor cursor = resolver.query(collection, projection, selection, selectionArgs, sortOrder)) {
                if (cursor == null) {
                    return found;
                }
                int idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID);
                int displayCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME);
                int titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE);
                int sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE);
                int modCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED);
                int durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION);
                int mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE);

                while (cursor.moveToNext()) {
                    long mediaId = cursor.getLong(idCol);
                    String idStr = String.valueOf(mediaId);
                    String displayName = cursor.getString(displayCol);
                    String title = cursor.getString(titleCol);
                    long sizeBytes = cursor.getLong(sizeCol);
                    long modSec = cursor.getLong(modCol);
                    long durMs = cursor.getLong(durCol);
                    String mime = cursor.getString(mimeCol);

                    String cleanName = (displayName != null && !displayName.trim().isEmpty())
                            ? displayName.trim()
                            : ((title != null && !title.trim().isEmpty()) ? title.trim() + ".mp3" : ("audio_" + idStr + ".mp3"));
                    String urlName = cleanName.replaceAll("[^A-Za-z0-9._-]+", "_");
                    if (urlName.isEmpty()) urlName = "audio_" + idStr + ".mp3";
                    String lower = urlName.toLowerCase(Locale.ROOT);
                    int dot = lower.lastIndexOf('.');
                    if (dot < 0 || !ALLOWED_EXTS.contains(lower.substring(dot))) {
                        continue;
                    }

                    Uri contentUri = ContentUris.withAppendedId(collection, mediaId);
                    String url = "/device-music/" + idStr + "/" + urlName;
                    String safeMime = (mime != null && !mime.isEmpty()) ? mime : guessMimeType(urlName);
                    DeviceTrack track = new DeviceTrack(
                            idStr,
                            contentUri,
                            cleanName,
                            url,
                            Math.max(0L, sizeBytes),
                            Math.max(0L, modSec) * 1000L,
                            durMs > 0 ? durMs / 1000.0 : 0.0,
                            safeMime
                    );
                    deviceTracks.put(idStr, track);
                    found.add(track);
                }
            }
        } catch (SecurityException se) {
            Log.i(TAG, "Audio permission not granted yet; skipping MediaStore scan.");
        } catch (Exception e) {
            Log.w(TAG, "MediaStore scan failed", e);
        }
        return found;
    }

    public void broadcastTracksUpdated() {
        broadcastText(buildTracksUpdatedPayload());
    }

    private JSONArray buildTracksArray() {
        JSONArray arr = new JSONArray();
        Set<String> hostNames = new HashSet<>();
        for (SavedTrackInfo info : listPublicSyncWaveTracks(context)) {
            hostNames.add(info.name.toLowerCase(Locale.ROOT));
            try {
                JSONObject obj = new JSONObject();
                obj.put("name", info.name);
                obj.put("url", "/music/" + info.name);
                obj.put("size_bytes", info.sizeBytes);
                obj.put("modified_ms", info.modifiedMs);
                obj.put("source", "host");
                obj.put("folder", "Music/SyncWave");
                arr.put(obj);
            } catch (JSONException ignored) {
            }
        }
        for (File f : listAudioFiles()) {
            if (!hostNames.add(f.getName().toLowerCase(Locale.ROOT))) continue;
            try {
                JSONObject obj = new JSONObject();
                obj.put("name", f.getName());
                obj.put("url", "/music/" + f.getName());
                obj.put("size_bytes", f.length());
                obj.put("modified_ms", f.lastModified());
                obj.put("source", "host");
                arr.put(obj);
            } catch (JSONException ignored) {
            }
        }
        for (DeviceTrack dt : scanDeviceMusic()) {
            if (hostNames.contains(dt.name.toLowerCase(Locale.ROOT))) continue;
            try {
                JSONObject obj = new JSONObject();
                obj.put("name", dt.name);
                obj.put("url", dt.url);
                obj.put("size_bytes", dt.sizeBytes);
                obj.put("modified_ms", dt.modifiedMs);
                if (dt.durationSec > 0) {
                    obj.put("duration", dt.durationSec);
                }
                obj.put("source", "device");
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

    private void syncOrbitOrderLocked() {
        List<String> connected = new ArrayList<>();
        Set<String> connectedSet = new HashSet<>();
        for (ClientInfo info : clients.values()) {
            String sid = String.valueOf(info.id);
            connected.add(sid);
            connectedSet.add(sid);
        }
        List<String> cleaned = new ArrayList<>();
        for (String sid : orbitOrder) {
            if (connectedSet.contains(sid) && !cleaned.contains(sid)) {
                cleaned.add(sid);
            }
        }
        for (String sid : connected) {
            if (!cleaned.contains(sid)) {
                cleaned.add(sid);
            }
        }
        orbitOrder.clear();
        orbitOrder.addAll(cleaned);
    }

    private JSONObject buildOrbitJsonLocked() {
        syncOrbitOrderLocked();
        JSONObject orbit = new JSONObject();
        JSONArray orderArr = new JSONArray();
        for (String sid : orbitOrder) {
            orderArr.put(sid);
        }
        try {
            orbit.put("enabled", orbitEnabled);
            orbit.put("period_sec", orbitPeriodSec);
            orbit.put("direction", "ccw".equals(orbitDirection) ? "ccw" : "cw");
            orbit.put("start_server_ms", orbitStartServerMs);
            orbit.put("order", orderArr);
        } catch (JSONException ignored) {
        }
        return orbit;
    }

    private String buildOrbitPayload() {
        synchronized (stateLock) {
            JSONObject obj = new JSONObject();
            try {
                obj.put("type", "orbit_updated");
                obj.put("orbit", buildOrbitJsonLocked());
            } catch (JSONException ignored) {
            }
            return obj.toString();
        }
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
                obj.put("auto_play_pending", autoPlayPending);
                obj.put("queue", buildQueueArrayLocked());
                obj.put("orbit", buildOrbitJsonLocked());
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
                    d.put("volume", info.volume);
                    d.put("muted", info.muted);
                    d.put("stems", stemsToJsonArray(info.stems));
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

    private Response withCors(Response res, IHTTPSession session) {
        if (res != null && isLoopbackClient(session)) {
            res.addHeader("Access-Control-Allow-Origin", "*");
            res.addHeader("Access-Control-Allow-Methods", "GET, POST, DELETE, HEAD, OPTIONS");
            res.addHeader("Access-Control-Allow-Headers", "Content-Type");
        }
        return res;
    }

    @Override
    protected Response serveHttp(IHTTPSession session) {
        if (Method.OPTIONS.equals(session.getMethod()) && isLoopbackClient(session)) {
            return withCors(newFixedLengthResponse(Response.Status.OK, "text/plain", ""), session);
        }
        if (!hostingEnabled && !isLoopbackClient(session)) {
            return jsonError(Response.Status.FORBIDDEN, "Host room is not active on this phone.");
        }
        return withCors(serveHttpInternal(session), session);
    }

    private Response serveHttpInternal(IHTTPSession session) {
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

        if (Method.GET.equals(method) && uri.startsWith("/device-music/")) {
            String rest = uri.substring("/device-music/".length());
            int slash = rest.indexOf('/');
            String idStr = slash >= 0 ? rest.substring(0, slash) : rest;
            DeviceTrack dt = deviceTracks.get(idStr);
            if (dt == null) {
                scanDeviceMusic();
                dt = deviceTracks.get(idStr);
            }
            if (dt == null) {
                return jsonError(Response.Status.NOT_FOUND, "Device track not found");
            }
            try {
                InputStream is = context.getContentResolver().openInputStream(dt.uri);
                if (is == null) {
                    return jsonError(Response.Status.NOT_FOUND, "Unable to open audio stream");
                }
                Response res = dt.sizeBytes > 0
                        ? newFixedLengthResponse(Response.Status.OK, dt.mimeType, is, dt.sizeBytes)
                        : newChunkedResponse(Response.Status.OK, dt.mimeType, is);
                res.addHeader("Accept-Ranges", "bytes");
                res.addHeader("Cache-Control", "no-store");
                return res;
            } catch (Exception e) {
                return jsonError(Response.Status.INTERNAL_ERROR, "Failed to stream device track: " + e.getMessage());
            }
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

            // Prefer visible public Music/SyncWave folder first
            SavedTrackInfo publicTrack = findPublicSyncWaveTrack(context, safeName);
            if (publicTrack != null) {
                try {
                    InputStream is;
                    long length = publicTrack.sizeBytes;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        is = context.getContentResolver().openInputStream(publicTrack.uri);
                    } else {
                        File f = new File(publicTrack.path);
                        if (!f.isFile()) {
                            return jsonError(Response.Status.NOT_FOUND, "Track not found");
                        }
                        length = f.length();
                        is = new FileInputStream(f);
                    }
                    if (is == null) {
                        return jsonError(Response.Status.NOT_FOUND, "Track not found");
                    }
                    Response res = newFixedLengthResponse(
                            Response.Status.OK,
                            publicTrack.mimeType != null && !publicTrack.mimeType.isEmpty()
                                    ? publicTrack.mimeType
                                    : guessMimeType(safeName),
                            is,
                            length
                    );
                    res.addHeader("Accept-Ranges", "bytes");
                    res.addHeader("Cache-Control", "no-store");
                    return res;
                } catch (IOException e) {
                    return jsonError(Response.Status.INTERNAL_ERROR, "Failed to read track");
                }
            }

            // Legacy fallback: private internal files/music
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

        if (Method.GET.equals(method) && "/api/storage".equals(uri)) {
            return newFixedLengthResponse(Response.Status.OK, "application/json", buildStoragePayload().toString());
        }

        if (Method.DELETE.equals(method) && uri.startsWith("/api/tracks/")) {
            return handleDeleteTrack(uri.substring("/api/tracks/".length()));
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

        if (Method.GET.equals(method) && "/api/host/status".equals(uri)) {
            JSONObject obj = new JSONObject();
            try {
                obj.put("hosting", hostingEnabled);
                obj.put("url", getLanUrl());
                obj.put("port", getPort());
            } catch (JSONException ignored) {
            }
            return newFixedLengthResponse(Response.Status.OK, "application/json", obj.toString());
        }

        if (Method.POST.equals(method) && "/api/host/start".equals(uri)) {
            if (!isLoopbackClient(session)) {
                return jsonError(Response.Status.FORBIDDEN, "Only the host phone can start hosting.");
            }
            hostingEnabled = true;
            SyncWavePlaybackService.startOrUpdate(context, "Hosting BeatSync Room", false, true);
            JSONObject obj = new JSONObject();
            try {
                obj.put("hosting", true);
                obj.put("url", getLanUrl());
                obj.put("port", getPort());
            } catch (JSONException ignored) {
            }
            return newFixedLengthResponse(Response.Status.OK, "application/json", obj.toString());
        }

        if (Method.POST.equals(method) && "/api/host/stop".equals(uri)) {
            if (!isLoopbackClient(session)) {
                return jsonError(Response.Status.FORBIDDEN, "Only the host phone can stop hosting.");
            }
            hostingEnabled = false;
            SyncWavePlaybackService.stop(context);
            JSONObject obj = new JSONObject();
            try {
                obj.put("hosting", false);
                obj.put("url", getLanUrl());
                obj.put("port", getPort());
            } catch (JSONException ignored) {
            }
            return newFixedLengthResponse(Response.Status.OK, "application/json", obj.toString());
        }

        if (Method.POST.equals(method) && "/api/upload".equals(uri)) {
            return handleUpload(session);
        }

        if (Method.POST.equals(method) && "/api/import-url".equals(uri)) {
            return handleImportUrl(session);
        }

        if (Method.GET.equals(method) && "/api/search".equals(uri)) {
            return handleSearch(session);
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

        SavedTrackInfo savedTrack;
        try {
            savedTrack = saveFileToPublicSyncWave(context, new File(tempPath), safeName);
        } catch (IOException e) {
            return jsonError(Response.Status.INTERNAL_ERROR, "Failed to save file to Music/SyncWave: " + e.getMessage());
        }

        safeName = savedTrack.name;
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

    private Response handleImportUrl(IHTTPSession session) {
        Map<String, String> body = new HashMap<>();
        try {
            session.parseBody(body);
        } catch (Exception e) {
            return jsonError(Response.Status.BAD_REQUEST, "Invalid request body: " + e.getMessage());
        }
        String rawJson = body.get("postData");
        String url = "";
        if (rawJson != null && !rawJson.isEmpty()) {
            try {
                JSONObject obj = new JSONObject(rawJson);
                url = obj.optString("url", "").trim();
            } catch (JSONException e) {
                return jsonError(Response.Status.BAD_REQUEST, "Invalid JSON payload.");
            }
        }
        if (url.isEmpty() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
            return jsonError(Response.Status.BAD_REQUEST, "Please provide a valid http:// or https:// URL.");
        }

        SavedTrackInfo saved;
        try {
            saved = downloadAudioWithYtDlpToPublic(context, url);
        } catch (Exception e) {
            Log.e(TAG, "Import URL failed", e);
            return jsonError(Response.Status.INTERNAL_ERROR, "Import failed: " + e.getMessage());
        }

        String filename = saved.name;
        String importedUrl = "/music/" + filename;
        boolean selectedImmediately = false;
        synchronized (stateLock) {
            if (!isPlaying && trackUrl == null) {
                trackUrl = importedUrl;
                trackName = filename;
                isPlaying = false;
                autoPlayPending = false;
                anchorPositionSec = 0.0;
                anchorServerMs = nowMs();
                resetReadinessLocked();
                selectedImmediately = true;
            }
        }

        broadcastText(buildTracksUpdatedPayload());
        if (selectedImmediately) {
            broadcastText(buildStatePayload(false));
        }

        JSONObject resp = new JSONObject();
        try {
            resp.put("status", "ok");
            resp.put("name", filename);
            resp.put("url", importedUrl);
        } catch (JSONException ignored) {
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", resp.toString());
    }

    private Response handleSearch(IHTTPSession session) {
        List<String> qList = session.getParameters().get("q");
        String query = (qList != null && !qList.isEmpty() && qList.get(0) != null) ? qList.get(0).trim() : "";
        if (query.isEmpty()) {
            return jsonError(Response.Status.BAD_REQUEST, "Search query cannot be empty.");
        }
        try {
            JSONArray results = searchWithYtDlp(context, query);
            JSONObject resp = new JSONObject();
            resp.put("results", results);
            return newFixedLengthResponse(Response.Status.OK, "application/json", resp.toString());
        } catch (Exception e) {
            Log.e(TAG, "Search failed", e);
            return jsonError(Response.Status.INTERNAL_ERROR, "Search failed: " + e.getMessage());
        }
    }

    private Response handleDeleteTrack(String rawName) {
        String decoded;
        try {
            decoded = URLDecoder.decode(rawName, "UTF-8");
        } catch (Exception e) {
            decoded = rawName;
        }
        String safeName = new File(decoded).getName();
        if (safeName.isEmpty() || ".".equals(safeName) || "..".equals(safeName)) {
            return jsonError(Response.Status.BAD_REQUEST, "Invalid filename.");
        }
        boolean deletedPublic = deletePublicSyncWaveTrack(context, safeName);
        File target = new File(musicDir, safeName);
        boolean deletedLegacy = target.isFile() && target.delete();
        if (!deletedPublic && !deletedLegacy) {
            return jsonError(Response.Status.NOT_FOUND, "Track not found.");
        }
        String targetUrl = "/music/" + safeName;
        boolean queueChanged;
        boolean stateChanged = false;
        synchronized (stateLock) {
            int before = queue.size();
            queue.removeIf(item -> targetUrl.equals(item.url));
            queueChanged = queue.size() != before;
            if (targetUrl.equals(trackUrl)) {
                trackUrl = null;
                trackName = null;
                isPlaying = false;
                autoPlayPending = false;
                anchorPositionSec = 0.0;
                anchorServerMs = nowMs();
                resetReadinessLocked();
                stateChanged = true;
            }
        }
        broadcastText(buildTracksUpdatedPayload());
        if (queueChanged) {
            broadcastText(buildQueuePayload());
        }
        if (stateChanged) {
            broadcastText(buildStatePayload(false));
        }
        JSONObject resp = new JSONObject();
        try {
            resp.put("status", "ok");
            resp.put("deleted", safeName);
        } catch (JSONException ignored) {
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", resp.toString());
    }

    private void maybeTriggerAllReadyAutoplay() {
        boolean shouldStart = false;
        synchronized (stateLock) {
            if (!autoPlayPending || trackUrl == null) {
                return;
            }
            int total = clients.size();
            int ready = 0;
            for (ClientInfo info : clients.values()) {
                if (trackUrl.equals(info.readyFor)) {
                    ready++;
                }
            }
            if (total > 0 && ready == total) {
                autoPlayPending = false;
                isPlaying = true;
                anchorPositionSec = 0.0;
                anchorServerMs = nowMs() + FUTURE_START_DELAY_MS;
                shouldStart = true;
            }
        }
        if (shouldStart) {
            broadcastText(buildStatePayload(false));
        }
    }

    private boolean advanceQueue(boolean autoPlay) {
        QueueItem chosen = null;
        synchronized (stateLock) {
            if (!queue.isEmpty()) {
                chosen = queue.remove(0);
                trackUrl = chosen.url;
                trackName = chosen.name;
                isPlaying = false;
                autoPlayPending = autoPlay;
                anchorPositionSec = 0.0;
                anchorServerMs = nowMs();
                resetReadinessLocked();
            }
        }
        if (chosen == null) {
            return false;
        }
        broadcastText(buildQueuePayload());
        JSONObject loadMsg = new JSONObject();
        try {
            loadMsg.put("type", "load_track");
            loadMsg.put("track_url", chosen.url);
            loadMsg.put("track_name", chosen.name);
            loadMsg.put("auto_play", autoPlay);
            loadMsg.put("auto_ready_after_sec", autoPlay ? 0 : 5);
        } catch (JSONException ignored) {
        }
        broadcastText(loadMsg.toString());
        broadcastText(buildStatePayload(false));
        return true;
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
        if (lower.endsWith(".opus")) return "audio/opus";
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
            broadcastText(buildOrbitPayload());
        }

        @Override
        protected void onClose(WebSocketFrame.CloseCode code, String reason, boolean initiatedByRemote) {
            clients.remove(this);
            broadcastText(buildClientsPayload());
            broadcastText(buildSyncSummaryPayload());
            broadcastText(buildOrbitPayload());
            maybeTriggerAllReadyAutoplay();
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
                ClientInfo sender = clients.get(this);
                if (sender != null) {
                    sender.lastSeenMs = System.currentTimeMillis();
                }

                if ("heartbeat".equals(type)) {
                    JSONObject ack = new JSONObject();
                    ack.put("type", "heartbeat_ack");
                    ack.put("server_now_ms", nowMs());
                    send(ack.toString());
                } else if ("ping".equals(type)) {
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
                    maybeTriggerAllReadyAutoplay();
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
                                c.latencyOffsetMs = Math.max(-500, Math.min(500, lat));
                            }
                        }
                    }
                    broadcastText(buildSyncSummaryPayload());
                } else if ("nudge_device".equals(type)) {
                    boolean resetNudge = msg.optBoolean("reset_nudge", false);
                    int rawDelta = (int) Math.round(msg.optDouble("delta_ms", 0));
                    ClientInfo target = null;
                    int nextLat = 0;
                    int appliedDelta = 0;
                    synchronized (stateLock) {
                        if (!msg.has("target_device_id") || msg.isNull("target_device_id")) {
                            target = clients.get(this);
                        } else {
                            int targetId = msg.optInt("target_device_id", -1);
                            for (ClientInfo c : clients.values()) {
                                if (c.id == targetId) {
                                    target = c;
                                    break;
                                }
                            }
                        }
                        if (target != null) {
                            int currentLat = target.latencyOffsetMs;
                            if (resetNudge) {
                                nextLat = 0;
                                appliedDelta = -currentLat;
                            } else {
                                nextLat = Math.max(-500, Math.min(500, currentLat + rawDelta));
                                appliedDelta = nextLat - currentLat;
                            }
                            target.latencyOffsetMs = nextLat;
                        }
                    }
                    if (target != null) {
                        JSONObject nudgeEvt = new JSONObject();
                        nudgeEvt.put("type", "device_nudge");
                        nudgeEvt.put("target_device_id", target.id);
                        nudgeEvt.put("delta_ms", appliedDelta);
                        nudgeEvt.put("latency_offset_ms", nextLat);
                        nudgeEvt.put("reset_nudge", resetNudge);
                        broadcastText(nudgeEvt.toString());
                        broadcastText(buildSyncSummaryPayload());
                    }
                } else if ("set_device_name".equals(type)) {
                    String rawName = msg.optString("name", "");
                    String cleanName = rawName.replaceAll("\\s+", " ").trim();
                    if (cleanName.length() > 24) {
                        cleanName = cleanName.substring(0, 24).trim();
                    }
                    ClientInfo target = null;
                    synchronized (stateLock) {
                        if (!msg.has("target_device_id") || msg.isNull("target_device_id")) {
                            target = clients.get(this);
                        } else {
                            int targetId = msg.optInt("target_device_id", -1);
                            for (ClientInfo c : clients.values()) {
                                if (c.id == targetId) {
                                    target = c;
                                    break;
                                }
                            }
                        }
                        if (target != null) {
                            target.label = cleanName.isEmpty() ? ("Device #" + target.id) : cleanName;
                        }
                    }
                    if (target != null) {
                        broadcastText(buildSyncSummaryPayload());
                    }
                } else if ("set_device_volume".equals(type)) {
                    if (msg.has("target_device_id") && !msg.isNull("target_device_id")) {
                        int targetId = msg.optInt("target_device_id", -1);
                        boolean updated = false;
                        synchronized (stateLock) {
                            for (ClientInfo c : clients.values()) {
                                if (c.id == targetId) {
                                    if (msg.has("volume") && !msg.isNull("volume")) {
                                        int vol = (int) Math.round(msg.optDouble("volume", 100));
                                        c.volume = Math.max(0, Math.min(100, vol));
                                    }
                                    if (msg.has("muted") && !msg.isNull("muted")) {
                                        c.muted = msg.optBoolean("muted", false);
                                    }
                                    updated = true;
                                    break;
                                }
                            }
                        }
                        if (updated) {
                            broadcastText(buildSyncSummaryPayload());
                        }
                    }
                } else if ("set_device_stem".equals(type)) {
                    JSONArray rawStems = msg.optJSONArray("stems");
                    String rawSingle = msg.has("stem") && !msg.isNull("stem") ? msg.optString("stem", null) : null;
                    if (rawStems == null && rawSingle == null) {
                        return;
                    }
                    List<String> normalized = normalizeStems(rawStems, rawSingle);
                    ClientInfo target = null;
                    synchronized (stateLock) {
                        if (!msg.has("target_device_id") || msg.isNull("target_device_id")) {
                            target = sender;
                        } else {
                            int targetId = msg.optInt("target_device_id", -1);
                            for (ClientInfo c : clients.values()) {
                                if (c.id == targetId) {
                                    target = c;
                                    break;
                                }
                            }
                        }
                        if (target != null) {
                            target.stems = normalized;
                        }
                    }
                    if (target != null) {
                        JSONObject evt = new JSONObject();
                        try {
                            evt.put("type", "device_stems_updated");
                            evt.put("device_id", target.id);
                            evt.put("stems", stemsToJsonArray(normalized));
                        } catch (JSONException ignored) {
                        }
                        broadcastText(evt.toString());
                        broadcastText(buildSyncSummaryPayload());
                    }
                } else if ("set_orbit".equals(type)) {
                    synchronized (stateLock) {
                        if (msg.has("enabled") && !msg.isNull("enabled")) {
                            boolean wasEnabled = orbitEnabled;
                            orbitEnabled = msg.optBoolean("enabled", false);
                            if (orbitEnabled && !wasEnabled) {
                                orbitStartServerMs = nowMs();
                            } else if (!orbitEnabled) {
                                orbitStartServerMs = 0.0;
                            }
                        }
                        if (msg.has("period_sec") && !msg.isNull("period_sec")) {
                            double p = msg.optDouble("period_sec", 8.0);
                            if (!Double.isNaN(p) && !Double.isInfinite(p)) {
                                orbitPeriodSec = Math.max(2.0, Math.min(30.0, p));
                            }
                        }
                        if (msg.has("direction") && !msg.isNull("direction")) {
                            String dir = msg.optString("direction", "cw").toLowerCase(Locale.ROOT);
                            orbitDirection = "ccw".equals(dir) ? "ccw" : "cw";
                        }
                        JSONArray orderArr = msg.optJSONArray("order");
                        if (orderArr != null) {
                            Set<String> connectedSet = new HashSet<>();
                            for (ClientInfo c : clients.values()) {
                                connectedSet.add(String.valueOf(c.id));
                            }
                            List<String> requested = new ArrayList<>();
                            for (int i = 0; i < orderArr.length(); i++) {
                                String sid = String.valueOf(orderArr.opt(i));
                                if (connectedSet.contains(sid) && !requested.contains(sid)) {
                                    requested.add(sid);
                                }
                            }
                            orbitOrder.clear();
                            orbitOrder.addAll(requested);
                        }
                        syncOrbitOrderLocked();
                        if (orbitEnabled && orbitStartServerMs <= 0.0) {
                            orbitStartServerMs = nowMs();
                        }
                    }
                    broadcastText(buildOrbitPayload());
                } else if ("select_track".equals(type)) {
                    String url = msg.optString("url", null);
                    String name = msg.optString("name", null);
                    if (url != null && !url.isEmpty()) {
                        String finalName;
                        synchronized (stateLock) {
                            trackUrl = url;
                            finalName = (name != null && !name.isEmpty()) ? name : new File(url).getName();
                            trackName = finalName;
                            isPlaying = false;
                            autoPlayPending = true;
                            anchorPositionSec = 0.0;
                            anchorServerMs = nowMs();
                            resetReadinessLocked();
                        }
                        JSONObject loadMsg = new JSONObject();
                        loadMsg.put("type", "load_track");
                        loadMsg.put("track_url", url);
                        loadMsg.put("track_name", finalName);
                        loadMsg.put("auto_play", false);
                        loadMsg.put("auto_ready_after_sec", 5);
                        broadcastText(loadMsg.toString());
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
                } else if ("reorder_queue".equals(type)) {
                    JSONArray order = msg.optJSONArray("queue");
                    if (order == null) {
                        order = msg.optJSONArray("order");
                    }
                    if (order != null) {
                        synchronized (stateLock) {
                            Map<Integer, QueueItem> byId = new HashMap<>();
                            for (QueueItem item : queue) {
                                byId.put(item.id, item);
                            }
                            List<QueueItem> reordered = new ArrayList<>();
                            Set<Integer> seen = new HashSet<>();
                            for (int i = 0; i < order.length(); i++) {
                                JSONObject objItem = order.optJSONObject(i);
                                int rawId = objItem != null ? objItem.optInt("id", -1) : order.optInt(i, -1);
                                QueueItem found = byId.get(rawId);
                                if (found != null && seen.add(rawId)) {
                                    reordered.add(found);
                                }
                            }
                            for (QueueItem item : queue) {
                                if (!seen.contains(item.id)) {
                                    reordered.add(item);
                                }
                            }
                            queue.clear();
                            queue.addAll(reordered);
                        }
                        broadcastText(buildQueuePayload());
                    }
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
                            autoPlayPending = true;
                            anchorPositionSec = 0.0;
                            anchorServerMs = nowMs();
                            resetReadinessLocked();
                        }
                    }
                    if (chosen != null) {
                        broadcastText(buildQueuePayload());
                        JSONObject loadMsg = new JSONObject();
                        loadMsg.put("type", "load_track");
                        loadMsg.put("track_url", chosen.url);
                        loadMsg.put("track_name", chosen.name);
                        loadMsg.put("auto_play", false);
                        loadMsg.put("auto_ready_after_sec", 5);
                        broadcastText(loadMsg.toString());
                        broadcastText(buildStatePayload(false));
                    }
                } else if ("play_next".equals(type)) {
                    advanceQueue(true);
                } else if ("track_ended".equals(type)) {
                    String endedUrl = msg.optString("track_url", "");
                    boolean matches;
                    synchronized (stateLock) {
                        matches = !endedUrl.isEmpty() && endedUrl.equals(trackUrl) && isPlaying;
                    }
                    if (matches && !advanceQueue(true)) {
                        synchronized (stateLock) {
                            isPlaying = false;
                            autoPlayPending = false;
                            anchorServerMs = nowMs();
                        }
                        broadcastText(buildStatePayload(false));
                    }
                } else if ("play".equals(type)) {
                    int readyCount = 0;
                    int totalCount = 0;
                    boolean blocked = false;
                    synchronized (stateLock) {
                        if (trackUrl == null) {
                            return;
                        }
                        totalCount = clients.size();
                        for (ClientInfo c : clients.values()) {
                            if (trackUrl.equals(c.readyFor)) {
                                readyCount++;
                            }
                        }
                        if (totalCount > 0 && readyCount < totalCount) {
                            blocked = true;
                        } else {
                            autoPlayPending = false;
                            double pos = msg.has("position_sec")
                                    ? msg.optDouble("position_sec", getCurrentPositionSecLocked(nowMs()))
                                    : getCurrentPositionSecLocked(nowMs());
                            isPlaying = true;
                            anchorPositionSec = Math.max(0.0, pos);
                            anchorServerMs = nowMs() + FUTURE_START_DELAY_MS;
                        }
                    }
                    if (blocked) {
                        JSONObject waitMsg = new JSONObject();
                        waitMsg.put("type", "waiting_ready");
                        waitMsg.put("ready_count", readyCount);
                        waitMsg.put("total_count", totalCount);
                        send(waitMsg.toString());
                    } else {
                        broadcastText(buildStatePayload(false));
                    }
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
            broadcastText(buildOrbitPayload());
            maybeTriggerAllReadyAutoplay();
        }
    }
}

