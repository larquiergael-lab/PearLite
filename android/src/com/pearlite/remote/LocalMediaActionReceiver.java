package com.pearlite.remote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** Delivers notification controls to the local playback foreground service. */
public final class LocalMediaActionReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Intent service = new Intent(context, LocalPlaybackService.class);
        service.setAction(LocalPlaybackService.ACTION_CONTROL);
        service.putExtra("command", intent.getStringExtra("command"));
        service.putExtra("argument", intent.getDoubleExtra("argument", 0));
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(service);
        else context.startService(service);
    }
}
