package com.neko.link;

import android.content.Context;
import android.os.Build;

import org.json.JSONObject;

import java.io.Closeable;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class DiscoveryResponder implements Closeable {
    private final Context ctx;
    private volatile boolean running;
    private DatagramSocket socket;
    private Thread thread;

    DiscoveryResponder(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "neko-discovery");
        thread.setDaemon(true);
        thread.start();
    }

    private void loop() {
        try {
            socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(AppConfig.PORT));
            byte[] buf = new byte[512];
            while (running) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                socket.receive(p);
                String msg = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8).trim();
                if (!msg.startsWith("NEKOLINK_DISCOVER")) continue;
                // "NEKOLINK_DISCOVER <pluginVersion> <nonce>" — replies to a
                // nonce-bearing probe carry an HMAC keyed by the device token.
                String[] parts = msg.split("\\s+");
                String nonce = parts.length >= 3 ? parts[2] : "";
                boolean hasNonce = nonce.matches("[0-9a-fA-F]{16,128}");
                String id = AppConfig.deviceId(ctx);
                JSONObject o = new JSONObject();
                o.put("service", "nekolink");
                o.put("version", AppConfig.VERSION);
                o.put("id", id);
                o.put("model", Build.MANUFACTURER + " " + Build.MODEL);
                o.put("device", Build.DEVICE);
                o.put("sdk", Build.VERSION.SDK_INT);
                o.put("port", AppConfig.PORT);
                if (hasNonce) {
                    o.put("nonce", nonce);
                    o.put("auth", authenticate(AppConfig.token(ctx), nonce, id));
                }
                byte[] reply = ("NEKOLINK_REPLY " + o).getBytes(StandardCharsets.UTF_8);
                socket.send(new DatagramPacket(reply, reply.length, p.getAddress(), p.getPort()));
            }
        } catch (Throwable e) {
            if (running) android.util.Log.w("NekoLink", "discovery stopped: " + e);
        }
    }

    private static String authenticate(String token, String nonce, String id) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal((nonce + "|" + id).getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }

    @Override
    public void close() {
        running = false;
        try { if (socket != null) socket.close(); } catch (Throwable ignored) {}
    }
}
