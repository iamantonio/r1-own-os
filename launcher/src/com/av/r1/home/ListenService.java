package com.av.r1.home;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;

/**
 * Keeps the microphone live for the docked wake word while the screen is off.
 *
 * Android silences a background app's microphone a moment after the screen goes off. A
 * foreground service of type "microphone", started while the app is on screen, keeps it open.
 * The service does nothing else: the wake word itself still runs in HomeActivity.
 */
public final class ListenService extends Service {
    private static final String CHANNEL = "listen";

    /** Call only while HomeActivity is in front: Android refuses mic access to a service started from the background. */
    static void start(Context c) {
        c.startForegroundService(new Intent(c, ListenService.class));
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, ListenService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Wake word", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Listening for " + MuseWakeWord.phrase(this))
                .setOngoing(true)
                .build();
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
