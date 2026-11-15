package com.pearlite.remote;

import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.content.ComponentName;
import android.content.Intent;
import android.provider.Settings;
import android.text.TextUtils;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;

import java.util.List;

/** Reads the phone's active music session, including the YouTube Music app. */
public final class PhoneMediaListenerService extends NotificationListenerService {
    private static PhoneMediaListenerService instance;
    private MediaController selected;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final MediaController.Callback callback = new MediaController.Callback() {
        @Override public void onMetadataChanged(MediaMetadata metadata) { publishSelected(); }
        @Override public void onPlaybackStateChanged(PlaybackState state) { publishSelected(); }
        @Override public void onSessionDestroyed() { selectSession(); }
    };
    private final MediaSessionManagerListener sessionsListener = new MediaSessionManagerListener();

    private final class MediaSessionManagerListener implements android.media.session.MediaSessionManager.OnActiveSessionsChangedListener {
        @Override public void onActiveSessionsChanged(List<MediaController> controllers) {
            selectSession(controllers);
        }
    }

    @Override public void onListenerConnected() {
        super.onListenerConnected();
        instance = this;
        try {
            android.media.session.MediaSessionManager manager =
                    (android.media.session.MediaSessionManager) getSystemService(MEDIA_SESSION_SERVICE);
            manager.addOnActiveSessionsChangedListener(sessionsListener,
                    new ComponentName(this, PhoneMediaListenerService.class), main);
            selectSession(manager.getActiveSessions(new ComponentName(this, PhoneMediaListenerService.class)));
        } catch (SecurityException ignored) {
            publishEmpty();
        }
    }

    @Override public void onListenerDisconnected() {
        clearSelection();
        instance = null;
        super.onListenerDisconnected();
    }

    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn != null && sbn.getPackageName().contains("youtube")) selectSession();
    }

    @Override public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn != null && sbn.getPackageName().contains("youtube")) main.postDelayed(this::selectSession, 300);
    }

    static boolean hasAccess(android.content.Context context) {
        String enabled = Settings.Secure.getString(context.getContentResolver(), "enabled_notification_listeners");
        return enabled != null && enabled.contains(context.getPackageName() + "/" +
                PhoneMediaListenerService.class.getName());
    }

    static boolean hasActiveSession() {
        PhoneMediaListenerService service = instance;
        return service != null && service.selected != null;
    }

    static boolean dispatch(String command, double argument) {
        PhoneMediaListenerService service = instance;
        if (service == null || service.selected == null) return false;
        MediaController.TransportControls controls = service.selected.getTransportControls();
        switch (command) {
            case "play": controls.play(); break;
            case "pause": controls.pause(); break;
            case "toggle":
                PlaybackState state = service.selected.getPlaybackState();
                if (state != null && state.getState() == PlaybackState.STATE_PLAYING) controls.pause();
                else controls.play();
                break;
            case "next": controls.skipToNext(); break;
            case "prev": controls.skipToPrevious(); break;
            case "seek": controls.seekTo((long) (Math.max(0, argument) * 1000)); break;
            default: return false;
        }
        return true;
    }

    private void selectSession() {
        try {
            android.media.session.MediaSessionManager manager =
                    (android.media.session.MediaSessionManager) getSystemService(MEDIA_SESSION_SERVICE);
            selectSession(manager.getActiveSessions(new ComponentName(this, PhoneMediaListenerService.class)));
        } catch (Exception ignored) { publishEmpty(); }
    }

    private void selectSession(List<MediaController> controllers) {
        MediaController candidate = null;
        if (controllers != null) {
            // Prefer YouTube Music. Otherwise mirror the most recent non-Pear media session.
            for (MediaController controller : controllers) {
                String pkg = controller.getPackageName();
                if (pkg == null || pkg.equals(getPackageName())) continue;
                if (candidate == null) candidate = controller;
                if (pkg.equals("com.google.android.apps.youtube.music")) {
                    candidate = controller;
                    break;
                }
            }
        }
        if (candidate == selected) { publishSelected(); return; }
        clearSelection();
        selected = candidate;
        if (selected != null) {
            selected.registerCallback(callback, main);
            publishSelected();
        } else publishEmpty();
    }

    private void clearSelection() {
        if (selected != null) {
            try { selected.unregisterCallback(callback); } catch (Exception ignored) { }
            selected = null;
        }
    }

    private void publishSelected() {
        MediaController controller = selected;
        if (controller == null) { publishEmpty(); return; }
        MediaMetadata md = controller.getMetadata();
        PlaybackState state = controller.getPlaybackState();
        if (md == null) { publishEmpty(); return; }
        String title = md.getString(MediaMetadata.METADATA_KEY_TITLE);
        String artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
        String videoId = md.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        String mediaUri = md.getString(MediaMetadata.METADATA_KEY_MEDIA_URI);
        if (mediaUri != null && mediaUri.contains("youtube.com")) {
            try {
                android.net.Uri uri = android.net.Uri.parse(mediaUri);
                String fromUri = uri.getQueryParameter("v");
                if (fromUri != null) videoId = fromUri;
            } catch (Exception ignored) { }
        }
        if (videoId != null && videoId.startsWith("https://")) {
            try {
                String fromUri = android.net.Uri.parse(videoId).getQueryParameter("v");
                if (fromUri != null) videoId = fromUri;
            } catch (Exception ignored) { }
        }
        String album = md.getString(MediaMetadata.METADATA_KEY_ALBUM);
        long pos = state == null ? 0 : Math.max(0, state.getPosition());
        boolean playing = state != null && state.getState() == PlaybackState.STATE_PLAYING;
        Bitmap art = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
        if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
        LocalPlayerActivity.onPhoneMedia(title, artist, album, pos / 1000.0,
                md.getLong(MediaMetadata.METADATA_KEY_DURATION) / 1000.0, playing, art,
                controller.getPackageName(), videoId);
    }

    private void publishEmpty() {
        LocalPlayerActivity.onPhoneMedia("", "", "", 0, 0, false, null, "", "");
    }
}
