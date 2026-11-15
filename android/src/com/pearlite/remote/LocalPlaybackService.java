package com.pearlite.remote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.PowerManager;
import android.graphics.Bitmap;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.IBinder;

/** Foreground media session keeps phone playback and system transport controls alive. */
public final class LocalPlaybackService extends Service {
    private static final String CHANNEL_ID = "pear_lite_local_playback";
    private static final int NOTIFICATION_ID = 4107;
    public static final String ACTION_CONTROL = "com.pearlite.remote.LOCAL_CONTROL";
    public static final String ACTION_STOP = "com.pearlite.remote.LOCAL_STOP";
    private static LocalPlaybackService instance;
    private MediaSession session;
    private String title = "YouTube Music";
    private String artist = "Pear Lite on this phone";
    private Bitmap artwork;
    private boolean playing;
    private long positionMs;
    private long durationMs;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    /** Headphones unplugged / Bluetooth dropped: pause instead of blasting the speaker. */
    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (playing) LocalPlayerActivity.dispatchCommand("pause", 0);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        createChannel();
        session = new MediaSession(this, "PearLiteLocalPlayback");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { LocalPlayerActivity.dispatchCommand("play", 0); }
            @Override public void onPause() { LocalPlayerActivity.dispatchCommand("pause", 0); }
            @Override public void onSkipToNext() { LocalPlayerActivity.dispatchCommand("next", 0); }
            @Override public void onSkipToPrevious() { LocalPlayerActivity.dispatchCommand("prev", 0); }
            @Override public void onSeekTo(long pos) { LocalPlayerActivity.dispatchCommand("seek", Math.max(0, pos) / 1000.0); }
            @Override public void onStop() { LocalPlayerActivity.dispatchCommand("pause", 0); }
        });
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setActive(true);
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power != null) {
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PearLite:playback");
            wakeLock.setReferenceCounted(false);
        }
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wifi != null) {
            wifiLock = wifi.createWifiLock(Build.VERSION.SDK_INT >= 29
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PearLite:playback");
            wifiLock.setReferenceCounted(false);
        }
        IntentFilter noisy = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisyReceiver, noisy, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(noisyReceiver, noisy);
        publish();
    }

    /** Keep the CPU and Wi-Fi awake only while music is actually playing. */
    private void updateLocks() {
        try {
            if (playing) {
                if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire(6 * 60 * 60 * 1000L);
                if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
            } else {
                if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
                if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
            }
        } catch (RuntimeException ignored) { }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            LocalPlayerActivity.dispatchCommand("pause", 0);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_CONTROL.equals(intent.getAction())) {
            String command = intent.getStringExtra("command");
            if (command != null) LocalPlayerActivity.dispatchCommand(command, intent.getDoubleExtra("argument", 0));
        }
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else startForeground(NOTIFICATION_ID, notification);
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        try { unregisterReceiver(noisyReceiver); } catch (RuntimeException ignored) { }
        playing = false;
        updateLocks();
        if (session != null) { session.setActive(false); session.release(); session = null; }
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE); else stopForeground(true);
        if (instance == this) instance = null;
        super.onDestroy();
    }

    static void updateFromPage(String title, String artist, String album, double position,
                               double duration, boolean isPlaying) {
        LocalPlaybackService service = instance;
        if (service != null) service.updatePlayback(title, artist, position, duration, isPlaying);
    }

    static void updateArtworkFromPage(Bitmap bitmap) {
        LocalPlaybackService service = instance;
        if (service != null) service.updateArtwork(bitmap);
    }

    public void updatePlayback(String newTitle, String newArtist, double position, double duration, boolean isPlaying) {
        title = clean(newTitle, "YouTube Music");
        artist = clean(newArtist, "Pear Lite on this phone");
        playing = isPlaying;
        positionMs = secondsToMs(position);
        durationMs = secondsToMs(duration);
        updateLocks();
        publish();
    }

    public void updateArtwork(Bitmap bitmap) { artwork = bitmap; publish(); }

    private static String clean(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }

    private static long secondsToMs(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value) || value < 0) return 0;
        return Math.min(86_400_000L, (long) (value * 1000));
    }

    private void publish() {
        if (session == null) return;
        android.media.MediaMetadata.Builder metadata = new android.media.MediaMetadata.Builder()
                .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putLong(android.media.MediaMetadata.METADATA_KEY_DURATION, durationMs);
        if (artwork != null) metadata.putBitmap(android.media.MediaMetadata.METADATA_KEY_ART, artwork);
        session.setMetadata(metadata.build());
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO;
        session.setPlaybackState(new PlaybackState.Builder().setActions(actions)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        positionMs, playing ? 1f : 0f).build());
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) manager.notify(NOTIFICATION_ID, buildNotification());
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, LocalPlayerActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 1, open, pendingFlags());
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        builder.setSmallIcon(android.R.drawable.ic_media_play).setContentTitle(title).setContentText(artist)
                .setContentIntent(content).setOngoing(playing).setVisibility(Notification.VISIBILITY_PUBLIC);
        if (artwork != null) builder.setLargeIcon(artwork);
        builder.addAction(action(android.R.drawable.ic_media_previous, "Previous", "prev", 2));
        builder.addAction(action(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                playing ? "Pause" : "Play", playing ? "pause" : "play", 3));
        builder.addAction(action(android.R.drawable.ic_media_next, "Next", "next", 4));
        if (Build.VERSION.SDK_INT >= 26) builder.setStyle(new Notification.MediaStyle()
                .setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0, 1, 2));
        return builder.build();
    }

    private Notification.Action action(int icon, String label, String command, int request) {
        Intent intent = new Intent(this, LocalMediaActionReceiver.class);
        intent.setAction(ACTION_CONTROL);
        intent.putExtra("command", command);
        PendingIntent pending = PendingIntent.getBroadcast(this, request, intent, pendingFlags());
        return new Notification.Action.Builder(icon, label, pending).build();
    }

    private int pendingFlags() {
        return PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                "Pear Lite phone playback", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Playback controls for music on this phone");
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) manager.createNotificationChannel(channel);
    }
}
