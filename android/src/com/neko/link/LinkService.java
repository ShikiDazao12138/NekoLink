package com.neko.link;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

public class LinkService extends Service {
    private static final String CHANNEL = "nekolink";
    private static final int NOTIF_ID = 48621;
    private static volatile boolean running = false;
    private LinkHttpServer http;
    private DiscoveryResponder discovery;

    static boolean isRunning() {
        return running;
    }

    static void start(Context c) {
        Intent i = new Intent(c.getApplicationContext(), LinkService.class);
        if (Build.VERSION.SDK_INT >= 26) c.getApplicationContext().startForegroundService(i);
        else c.getApplicationContext().startService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        HotPolicy.load(this);
        running = true;
        createChannel();
        startForeground(NOTIF_ID, makeNotification());
        http = new LinkHttpServer(this);
        http.start();
        discovery = new DiscoveryResponder(this);
        discovery.start();
        new Thread(() -> {
            boolean g = RootManager.check(true);
            if (g) {
                tryEnableAccessibilityViaRoot();
            }
            logConfig();
        }, "neko-root-init").start();
        Log.i("NekoLink", "service started port=" + AppConfig.PORT);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        AwakeKeeper.release();
        if (http != null) http.close();
        if (discovery != null) discovery.close();
        Log.i("NekoLink", "service stopped");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL, "NekoLink 运行状态", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("保持局域网控制服务运行");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification makeNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("NekoLink 运行中")
                .setContentText("局域网控制已开启 · 端口 " + AppConfig.PORT)
                .setContentIntent(pi)
                .setOngoing(true)
                .setShowWhen(false);
        return b.build();
    }

    private void logConfig() {
        try {
            JSONObject o = new JSONObject();
            o.put("id", AppConfig.deviceId(this));
            o.put("model", Build.MANUFACTURER + " " + Build.MODEL);
            o.put("device", Build.DEVICE);
            o.put("android", Build.VERSION.RELEASE);
            o.put("port", AppConfig.PORT);
            o.put("ips", new JSONArray(AppConfig.localIpv4()));
            o.put("root", RootManager.granted);
            o.put("accessibility", NekoAccessibilityService.get() != null);
            Log.i("NekoLink", "CONFIG " + o);
        } catch (Throwable ignored) {
        }
    }

    private void tryEnableAccessibilityViaRoot() {
        try {
            String comp = getPackageName() + "/" + NekoAccessibilityService.class.getName();
            String result = RootManager.exec("settings get secure enabled_accessibility_services", true, 5000).output.trim();
            String cur = result.equals("null") ? "" : result;
            if (!cur.contains(comp)) {
                String next = cur.isEmpty() ? comp : cur + ":" + comp;
                RootManager.exec("settings put secure enabled_accessibility_services " + shellQuote(next), true, 5000);
            }
            RootManager.exec("settings put secure accessibility_enabled 1", true, 5000);
            Log.i("NekoLink", "root attempted to enable accessibility");
        } catch (Throwable e) {
            Log.w("NekoLink", "enable accessibility via root failed: " + e);
        }
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
