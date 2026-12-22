package com.neko.link;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Phone-side hot policy: declarative timing parameters only, never executable code.
 * Updates are accepted only over the token-protected, loopback-only HTTP endpoint
 * (normally reached through a wired adb forward) and persisted in app prefs.
 * Invalid values fall back to baked-in defaults without touching the APK.
 */
final class HotPolicy {
    static final int VERSION = 1;
    static final String KEY_POLICY = "hot_policy_json";
    static final String KEY_HASH = "hot_policy_sha256";

    static final class Values {
        int launchSettleMs = 350;
        int typeWaitMs = 800;
        int typeRetryIntervalMs = 80;
        int scriptEndSettleMs = 250;
    }

    private static volatile Values current = new Values();
    private static volatile boolean active = false;
    private static volatile String activeHash = "";

    private HotPolicy() {}

    static Values current() {
        return current;
    }

    private static int range(JSONObject raw, String key, int fallback, int min, int max) {
        if (!raw.has(key)) return fallback;
        int v = raw.optInt(key, fallback);
        if (v < min || v > max) {
            throw new IllegalArgumentException(key + " must be " + min + ".." + max);
        }
        return v;
    }

    private static Values parse(JSONObject raw) {
        if (raw == null) throw new IllegalArgumentException("policy must be an object");
        if (raw.optInt("version", -1) != VERSION) throw new IllegalArgumentException("version must be 1");
        Values d = new Values();
        Values v = new Values();
        v.launchSettleMs = range(raw, "launchSettleMs", d.launchSettleMs, 0, 3000);
        v.typeWaitMs = range(raw, "typeWaitMs", d.typeWaitMs, 0, 5000);
        v.typeRetryIntervalMs = range(raw, "typeRetryIntervalMs", d.typeRetryIntervalMs, 20, 500);
        v.scriptEndSettleMs = range(raw, "scriptEndSettleMs", d.scriptEndSettleMs, 0, 2000);
        return v;
    }

    private static JSONObject toJson(Values v) {
        JSONObject o = new JSONObject();
        try {
            o.put("version", VERSION);
            o.put("launchSettleMs", v.launchSettleMs);
            o.put("typeWaitMs", v.typeWaitMs);
            o.put("typeRetryIntervalMs", v.typeRetryIntervalMs);
            o.put("scriptEndSettleMs", v.scriptEndSettleMs);
        } catch (Throwable ignored) {
        }
        return o;
    }

    static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Throwable e) {
            return "";
        }
    }

    /** Loads persisted policy at process start; missing/invalid content uses defaults. */
    static synchronized boolean load(Context context) {
        try {
            SharedPreferences p = AppConfig.prefs(context);
            String raw = p.getString(KEY_POLICY, null);
            if (raw == null || raw.isEmpty()) {
                current = new Values();
                active = false;
                activeHash = "";
                return false;
            }
            Values v = parse(new JSONObject(raw));
            current = v;
            active = true;
            activeHash = p.getString(KEY_HASH, sha256Hex(raw));
            return true;
        } catch (Throwable e) {
            current = new Values();
            active = false;
            activeHash = "";
            return false;
        }
    }

    /** Validates, persists and activates a new declarative policy immediately. */
    static synchronized JSONObject apply(Context context, JSONObject raw) throws Exception {
        Values v = parse(raw);
        JSONObject normalized = toJson(v);
        String stored = normalized.toString();
        String hash = sha256Hex(stored);
        AppConfig.prefs(context).edit()
                .putString(KEY_POLICY, stored)
                .putString(KEY_HASH, hash)
                .apply();
        current = v;
        active = true;
        activeHash = hash;
        JSONObject res = toJson(v);
        res.put("active", true);
        res.put("sha256", hash);
        return res;
    }

    static JSONObject status() {
        JSONObject res = toJson(current);
        try {
            res.put("active", active);
            if (active) res.put("sha256", activeHash);
            else res.put("source", "default");
        } catch (Throwable ignored) {
        }
        return res;
    }
}
