package com.jkess.server;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import androidx.core.app.NotificationCompat;

public class BmsService extends Service {
    private PowerManager.WakeLock wakeLock;

    @Override
    public void onCreate() {
        super.onCreate();
        String chId = "jk_bms_channel";
        
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    chId, 
                    "JK BMS Server Service", 
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription("Utrzymuje połączenie Bluetooth i serwer HTTP w tle");
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }

        // Kliknięcie w powiadomienie otworzy MainActivity
        Intent notifIntent = new Intent(this, MainActivity.class);
        int flags = (Build.VERSION.SDK_INT >= 23) ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent pendingIntent = PendingIntent.getActivity(this, 0, notifIntent, flags);

        Notification n = new NotificationCompat.Builder(this, chId)
                .setContentTitle("JK BMS ESS Server")
                .setContentText("Serwer HTTP aktywny na porcie 8080")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .build();

        try {
            if (Build.VERSION.SDK_INT >= 34) {
                // Dla Androida 14
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else if (Build.VERSION.SDK_INT >= 29) {
                // Dla Androida 10-13
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(1, n);
            }
        } catch (Exception e) {
            // Zabezpieczenie awaryjne, jeśli system odmówi typu CONNECTED_DEVICE
            startForeground(1, n);
        }

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JKESS::ServerLock");
            wakeLock.acquire();
        }

        BleBankManager.getInstance(this).init();
        LocalHttpServer.startServer(this, 8080);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { 
        return null; 
    }
}
