package com.neko.link;

import android.app.AppOpsManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Process;
import android.provider.Settings;

import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

final class AppConfig {
    static final int PORT = 48621;
    static final String VERSION = "1.0.8";
    private static final String PREFS = "nekolink";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_DEVICE_ID = "device_id";

    private AppConfig() {}

    static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String token(Context c) {
        SharedPreferences p = prefs(c);
        String v = p.getString(KEY_TOKEN, null);
        if (v == null || v.length() < 16) {
            v = randomHex(16);
            p.edit().putString(KEY_TOKEN, v).apply();
        }
        return v;
    }

    static String deviceId(Context c) {
        SharedPreferences p = prefs(c);
        String v = p.getString(KEY_DEVICE_ID, null);
        if (v == null || v.length() < 8) {
            v = randomHex(6);
            p.edit().putString(KEY_DEVICE_ID, v).apply();
        }
        return v;
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    static List<String> localIpv4() {
        List<String> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            for (NetworkInterface ni : Collections.list(nis)) {
                if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                String nn = ni.getName() == null ? "" : ni.getName();
                if (nn.startsWith("rmnet") || nn.startsWith("tun") || nn.startsWith("dummy")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        String ip = a.getHostAddress();
                        if (ip != null && !ip.isEmpty()) out.add(ip);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /**
     * Whether launching another app from the background is expected to pass.
     * MIUI/HyperOS additionally gates background popups with its own app-op
     * 10021 ("后台弹出界面"), independent of the standard overlay permission.
     * If the hidden op cannot be read, keep the standard overlay answer rather
     * than falsely warning on unrelated Xiaomi builds.
     */
    static boolean canBackgroundStart(Context c, boolean root) {
        if (root) return true;
        boolean overlay = false;
        try { overlay = Settings.canDrawOverlays(c); } catch (Throwable ignored) {}
        if (!overlay) return false;
        String m = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.toLowerCase(java.util.Locale.ROOT);
        if (!m.contains("xiaomi") && !m.contains("redmi")) return true;
        try {
            AppOpsManager ops = (AppOpsManager) c.getApplicationContext().getSystemService(Context.APP_OPS_SERVICE);
            if (ops == null) return true;
            Method check = AppOpsManager.class.getMethod("checkOpNoThrow", int.class, int.class, String.class);
            Object mode = check.invoke(ops, 10021, Process.myUid(), c.getPackageName());
            return mode instanceof Integer && ((Integer) mode) == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable ignored) {
            return true;
        }
    }
}
