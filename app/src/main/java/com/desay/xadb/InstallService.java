package com.desay.xadb;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.os.IBinder;

/**
 * 常驻前台服务：承载扫码安装用的 HTTP 服务，保证应用退到后台后上传安装仍可用。
 */
public class InstallService extends Service {
    static final String ACTION_STOP = "com.desay.xadb.STOP_SERVICE";
    private static final String CHANNEL_ID = "desay_remote_install";
    private static final int NOTI_ID = 0x90ADB;

    private HttpInstallServer server;
    private BroadcastReceiver resultReceiver;

    @Override
    public void onCreate() {
        super.onCreate();
        resultReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                        PackageInstaller.STATUS_FAILURE);
                String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                if (status == PackageInstaller.STATUS_SUCCESS) {
                    HttpInstallServer.setLastResult("安装成功");
                } else {
                    HttpInstallServer.setLastResult("安装失败 (status=" + status + "): " + msg);
                }
            }
        };
        registerReceiver(resultReceiver, new IntentFilter(HttpInstallServer.ACTION_RESULT));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(NOTI_ID, buildNotification());
        if (server == null) {
            server = new HttpInstallServer(this);
            server.start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (server != null) {
            server.shutdown();
            server = null;
        }
        if (resultReceiver != null) {
            try {
                unregisterReceiver(resultReceiver);
            } catch (Exception ignored) {
            }
            resultReceiver = null;
        }
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "远程安装服务",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle(getString(R.string.app_name))
                .setContentText("无线 ADB 已开启 · 扫码安装端口 " + HttpInstallServer.PORT)
                .setSmallIcon(R.drawable.ic_launcher)
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
    }
}
