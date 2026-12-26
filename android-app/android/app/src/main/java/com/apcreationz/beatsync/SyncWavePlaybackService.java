package com.apcreationz.beatsync;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

public class SyncWavePlaybackService extends Service {
    private static final String TAG = "SyncWaveService";
    private static final String CHANNEL_ID = "syncwave_playback";
    private static final int NOTIFICATION_ID = 2201;

    public static final String ACTION_START_OR_UPDATE = "com.apcreationz.beatsync.ACTION_START_OR_UPDATE";
    public static final String ACTION_PLAY = "com.apcreationz.beatsync.ACTION_PLAY";
    public static final String ACTION_PAUSE = "com.apcreationz.beatsync.ACTION_PAUSE";
    public static final String ACTION_STOP = "com.apcreationz.beatsync.ACTION_STOP";

    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_IS_PLAYING = "is_playing";
    public static final String EXTRA_IS_HOSTING = "is_hosting";

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    private String currentTitle = "SyncWave";
    private boolean currentIsPlaying = false;
    private boolean currentIsHosting = false;

    public static void startOrUpdate(Context context, String title, boolean isPlaying, boolean isHosting) {
        try {
            Intent intent = new Intent(context, SyncWavePlaybackService.class);
            intent.setAction(ACTION_START_OR_UPDATE);
            intent.putExtra(EXTRA_TITLE, (title != null && !title.trim().isEmpty()) ? title.trim() : "SyncWave");
            intent.putExtra(EXTRA_IS_PLAYING, isPlaying);
            intent.putExtra(EXTRA_IS_HOSTING, isHosting);
            ContextCompat.startForegroundService(context, intent);
        } catch (Exception e) {
            Log.w(TAG, "Unable to start/update playback foreground service", e);
        }
    }

    public static void stop(Context context) {
        try {
            Intent intent = new Intent(context, SyncWavePlaybackService.class);
            context.stopService(intent);
        } catch (Exception e) {
            Log.w(TAG, "Unable to stop playback foreground service", e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureNotificationChannel();
        acquireLocks();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            promoteForeground();
            return START_STICKY;
        }

        String action = intent.getAction();
        if (ACTION_PLAY.equals(action)) {
            currentIsPlaying = true;
            acquireLocks();
            promoteForeground();
            BeatSyncHostPlugin.dispatchMediaAction("play");
            return START_STICKY;
        }
        if (ACTION_PAUSE.equals(action)) {
            currentIsPlaying = false;
            BeatSyncHostPlugin.dispatchMediaAction("pause");
            if (currentIsHosting) {
                promoteForeground();
            } else {
                releaseLocks();
                stopForegroundCompat();
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            currentIsPlaying = false;
            BeatSyncHostPlugin.dispatchMediaAction("stop");
            if (currentIsHosting) {
                promoteForeground();
            } else {
                releaseLocks();
                stopForegroundCompat();
                stopSelf();
            }
            return START_NOT_STICKY;
        }

        // ACTION_START_OR_UPDATE
        String title = intent.getStringExtra(EXTRA_TITLE);
        if (title != null && !title.isEmpty()) {
            currentTitle = title;
        }
        currentIsPlaying = intent.getBooleanExtra(EXTRA_IS_PLAYING, currentIsPlaying);
        currentIsHosting = intent.getBooleanExtra(EXTRA_IS_HOSTING, currentIsHosting);

        if (currentIsPlaying || currentIsHosting) {
            acquireLocks();
            promoteForeground();
            return START_STICKY;
        } else {
            releaseLocks();
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }
    }

    private void promoteForeground() {
        Notification notification = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                );
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Exception e) {
            Log.w(TAG, "startForeground failed", e);
        }
    }

    private void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                //noinspection deprecation
                stopForeground(true);
            }
        } catch (Exception ignored) {
        }
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "SyncWave Playback & Host",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Keeps SyncWave audio and local host server active in the background.");
            channel.setShowBadge(false);
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification() {
        int immutableFlag = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0;
        int updateFlag = PendingIntent.FLAG_UPDATE_CURRENT | immutableFlag;

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPending = PendingIntent.getActivity(this, 0, openIntent, updateFlag);

        Intent playPauseIntent = new Intent(this, SyncWavePlaybackService.class);
        playPauseIntent.setAction(currentIsPlaying ? ACTION_PAUSE : ACTION_PLAY);
        PendingIntent playPausePending = PendingIntent.getService(this, 1, playPauseIntent, updateFlag);

        Intent stopIntent = new Intent(this, SyncWavePlaybackService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(this, 2, stopIntent, updateFlag);

        String statusText;
        if (currentIsHosting && currentIsPlaying) {
            statusText = "Playing · Hosting BeatSync Room";
        } else if (currentIsHosting) {
            statusText = "Hosting BeatSync Room";
        } else if (currentIsPlaying) {
            statusText = "Playing in background";
        } else {
            statusText = "Paused";
        }

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(currentTitle)
                .setContentText(statusText)
                .setContentIntent(contentPending)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .addAction(
                        currentIsPlaying ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        currentIsPlaying ? "Pause" : "Play",
                        playPausePending
                )
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)
                .build();
    }

    private void acquireLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SyncWave::PlaybackWakeLock");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "Unable to acquire WakeLock", e);
        }

        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(mode, "SyncWave::HostWifiLock");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "Unable to acquire WifiLock", e);
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onDestroy() {
        releaseLocks();
        stopForegroundCompat();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
