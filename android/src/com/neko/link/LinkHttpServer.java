package com.neko.link;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class LinkHttpServer implements Closeable {
    private static final int MAX_HEADER_BYTES = 32768;
    private static final int MAX_BODY_BYTES = 2 * 1024 * 1024;
    private static final int READ_HEADER_TIMEOUT_MS = 5000;
    private static final int READ_BODY_TIMEOUT_MS = 5000;
    private static final int MAX_WORKERS = 8;
    private static final int QUEUE_CAPACITY = 16;
    private final Context ctx;
    private volatile boolean running;
    private ServerSocket server;
    private ThreadPoolExecutor pool;
    private Thread acceptThread;
    private final Set<Socket> activeSockets = Collections.synchronizedSet(new HashSet<Socket>());

    /** Per-request absolute monotonic deadline, inherited by nested script steps. */
    private static final class Deadline {
        private static final ThreadLocal<Long> AT = new ThreadLocal<>();
        static void enter(long deadlineAt) { AT.set(deadlineAt); }
        static void clear() { AT.remove(); }
        static long remainingMs() {
            Long at = AT.get();
            return at == null ? Long.MAX_VALUE : Math.max(0L, at - SystemClock.elapsedRealtime());
        }
        static boolean expired() { return remainingMs() <= 0L; }
    }

    private static final class HttpError extends Exception {
        final int status;
        final String code;
        HttpError(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    LinkHttpServer(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    void start() {
        if (running) return;
        running = true;
        pool = new ThreadPoolExecutor(4, MAX_WORKERS, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(QUEUE_CAPACITY), r -> {
                    Thread t = new Thread(r, "neko-http-worker");
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy());
        acceptThread = new Thread(this::acceptLoop, "neko-http");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    @Override
    public void close() {
        running = false;
        try { if (server != null) server.close(); } catch (Throwable ignored) {}
        try {
            Socket[] copy;
            synchronized (activeSockets) { copy = activeSockets.toArray(new Socket[0]); }
            for (Socket s : copy) try { if (s != null) s.close(); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
        if (pool != null) pool.shutdownNow();
    }

    private void acceptLoop() {
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress("0.0.0.0", AppConfig.PORT), 32);
            while (running) {
                final Socket s = server.accept();
                activeSockets.add(s);
                try {
                    pool.execute(() -> handle(s));
                } catch (RejectedExecutionException busy) {
                    activeSockets.remove(s);
                    try { s.close(); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable e) {
            if (running) {
                android.util.Log.e("NekoLink", "HTTP server stopped: " + e.getClass().getSimpleName());
                running = false;
            }
        }
    }

    private static final class Req {
        String method;
        String path;
        Map<String, String> query = new HashMap<>();
        Map<String, String> headers = new HashMap<>();
        byte[] body = new byte[0];
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(15000);
            Req r = readRequest(s);
            if (r == null) {
                sendJson(s.getOutputStream(), 400, err("INVALID_PARAM", "bad request"));
                return;
            }
            if ("GET".equals(r.method) && "/v1/ping".equals(r.path)) {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("service", "nekolink");
                o.put("version", AppConfig.VERSION);
                o.put("id", AppConfig.deviceId(ctx));
                o.put("model", Build.MANUFACTURER + " " + Build.MODEL);
                o.put("sdk", Build.VERSION.SDK_INT);
                o.put("port", AppConfig.PORT);
                sendJson(s.getOutputStream(), 200, o);
                return;
            }
            String supplied = r.headers.get("x-neko-token");
            String expected = AppConfig.token(ctx);
            if (supplied == null || !MessageDigest.isEqual(
                    supplied.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8))) {
                sendJson(s.getOutputStream(), 401, err("UNAUTHORIZED", "令牌无效或缺失"));
                return;
            }
            if (("GET".equals(r.method) && ("/v1/tree".equals(r.path) || "/v1/screenshot".equals(r.path) || "/v1/apps".equals(r.path)))
                    || ("POST".equals(r.method) && "/v1/act".equals(r.path))) {
                AwakeKeeper.touch(ctx);
            }
            if ("GET".equals(r.method) && "/v1/status".equals(r.path)) {
                sendJson(s.getOutputStream(), 200, status());
            } else if ("GET".equals(r.method) && "/v1/tree".equals(r.path)) {
                tree(s.getOutputStream(), r);
            } else if ("POST".equals(r.method) && "/v1/act".equals(r.path)) {
                act(s.getOutputStream(), r);
            } else if ("GET".equals(r.method) && "/v1/screenshot".equals(r.path)) {
                screenshot(s.getOutputStream(), r);
            } else if ("GET".equals(r.method) && "/v1/apps".equals(r.path)) {
                apps(s.getOutputStream(), r);
            } else if ("POST".equals(r.method) && "/v1/hot/policy".equals(r.path)) {
                hotPolicy(s, r);
            } else {
                sendJson(s.getOutputStream(), 404, err("NOT_FOUND", "未知接口"));
            }
        } catch (SocketTimeoutException ste) {
            try { sendJson(s.getOutputStream(), 408, err("TIMEOUT", "请求读取超时")); } catch (Throwable ignored) {}
        } catch (HttpError he) {
            try { sendJson(s.getOutputStream(), he.status, err(he.code, he.getMessage())); } catch (Throwable ignored) {}
        } catch (IllegalArgumentException iae) {
            try { sendJson(s.getOutputStream(), 400, err("INVALID_PARAM", "请求参数格式不合法")); } catch (Throwable ignored) {}
        } catch (Throwable e) {
            try { sendJson(s.getOutputStream(), 500, err("INTERNAL_ERROR", "服务器内部错误")); } catch (Throwable ignored) {}
        } finally {
            activeSockets.remove(s);
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private static JSONObject err(String code, String message) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", code == null ? "INTERNAL_ERROR" : code);
            if (message != null) o.put("message", message);
        } catch (Throwable ignored) {}
        return o;
    }

    private static JSONObject fail(JSONObject o, String code, String message) {
        try {
            o.put("ok", false);
            o.put("error", code);
            if (message != null) o.put("message", message);
        } catch (Throwable ignored) {}
        return o;
    }

    /** Declarative phone-side hot policy, accepted only from loopback (wired adb forward). */
    private void hotPolicy(Socket socket, Req r) throws Exception {
        if (!socket.getInetAddress().isLoopbackAddress()) {
            sendJson(socket.getOutputStream(), 403, err("LOCAL_ONLY", "热策略仅允许通过数据线 ADB 转发到本机回环地址更新"));
            return;
        }
        JSONObject b;
        try {
            b = new JSONObject(new String(r.body, StandardCharsets.UTF_8));
        } catch (JSONException bad) {
            sendJson(socket.getOutputStream(), 400, err("INVALID_PARAM", "热策略不是合法 JSON 对象"));
            return;
        }
        try {
            JSONObject policy = HotPolicy.apply(ctx, b);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("policy", policy);
            sendJson(socket.getOutputStream(), 200, o);
        } catch (IllegalArgumentException badValue) {
            sendJson(socket.getOutputStream(), 400, err("INVALID_PARAM", "热策略参数非法：" + badValue.getMessage()));
        }
    }

    private Req readRequest(Socket socket) throws Exception {
        InputStream in = socket.getInputStream();
        byte[] hb = new byte[MAX_HEADER_BYTES];
        int hlen = 0;
        long headerDeadline = SystemClock.elapsedRealtime() + READ_HEADER_TIMEOUT_MS;
        while (true) {
            long remaining = headerDeadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) throw new HttpError(408, "TIMEOUT", "请求头读取超时");
            socket.setSoTimeout((int) Math.max(1L, Math.min(remaining, Integer.MAX_VALUE)));
            int b = in.read();
            if (b < 0) return null;
            if (hlen >= MAX_HEADER_BYTES) throw new HttpError(400, "INVALID_PARAM", "请求头过大");
            hb[hlen++] = (byte) b;
            if (hlen >= 4 && hb[hlen - 4] == '\r' && hb[hlen - 3] == '\n'
                    && hb[hlen - 2] == '\r' && hb[hlen - 1] == '\n') break;
        }
        String head = new String(hb, 0, hlen - 4, StandardCharsets.ISO_8859_1);
        String[] lines = head.split("\r\n");
        if (lines.length == 0) return null;
        String[] first = lines[0].split(" ");
        if (first.length < 2) return null;
        Req r = new Req();
        r.method = first[0].toUpperCase(Locale.US);
        String target = first[1];
        int q = target.indexOf('?');
        if (q >= 0) {
            r.path = target.substring(0, q);
            String qs = target.substring(q + 1);
            for (String kv : qs.split("&")) {
                if (kv.isEmpty()) continue;
                int e = kv.indexOf('=');
                String k = e >= 0 ? kv.substring(0, e) : kv;
                String v = e >= 0 ? kv.substring(e + 1) : "";
                try {
                    r.query.put(URLDecoder.decode(k, "UTF-8"), URLDecoder.decode(v, "UTF-8"));
                } catch (IllegalArgumentException bad) {
                    throw new HttpError(400, "INVALID_PARAM", "查询参数编码不合法");
                }
            }
        } else {
            r.path = target;
        }
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c > 0) r.headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.US), lines[i].substring(c + 1).trim());
        }
        int len = 0;
        String cl = r.headers.get("content-length");
        if (cl != null) {
            try {
                len = Integer.parseInt(cl.trim());
            } catch (Throwable bad) {
                throw new HttpError(400, "INVALID_PARAM", "Content-Length 不合法");
            }
            if (len < 0) throw new HttpError(400, "INVALID_PARAM", "Content-Length 不合法");
            if (len > MAX_BODY_BYTES) throw new HttpError(413, "INVALID_PARAM", "请求体过大（上限 2MB）");
        }
        byte[] body = new byte[len];
        int off = 0;
        long bodyDeadline = SystemClock.elapsedRealtime() + READ_BODY_TIMEOUT_MS;
        while (off < len) {
            long remaining = bodyDeadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) throw new HttpError(408, "TIMEOUT", "请求体读取超时");
            socket.setSoTimeout((int) Math.max(1L, Math.min(remaining, Integer.MAX_VALUE)));
            int n = in.read(body, off, len - off);
            if (n < 0) throw new HttpError(400, "INVALID_PARAM", "请求体不完整");
            off += n;
        }
        r.body = body;
        return r;
    }

    private void sendJson(OutputStream out, int code, JSONObject o) throws Exception {
        byte[] data = o.toString().getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "ERR") + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(data);
        out.flush();
    }

    private void sendBinary(OutputStream out, int code, String mime, byte[] data, Map<String, String> extra) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(" OK\r\n")
          .append("Content-Type: ").append(mime).append("\r\n")
          .append("Content-Length: ").append(data.length).append("\r\n")
          .append("Cache-Control: no-store\r\n");
        if (extra != null) {
            for (Map.Entry<String, String> e : extra.entrySet()) {
                sb.append("X-").append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(data);
        out.flush();
    }

    private static boolean isScreenOn(Context c) {
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Throwable e) {
            return false;
        }
    }

    private static boolean isLocked(Context c) {
        try {
            if (!isScreenOn(c)) return true;
            KeyguardManager km = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable e) {
            return false;
        }
    }

    private int[] realScreen() {
        int w = 0, h = 0;
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            DisplayMetrics dm = new DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            w = dm.widthPixels;
            h = dm.heightPixels;
        } catch (Throwable ignored) {
        }
        return new int[]{w, h};
    }

    private JSONObject status() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("service", "nekolink");
        o.put("version", AppConfig.VERSION);
        o.put("id", AppConfig.deviceId(ctx));
        o.put("manufacturer", Build.MANUFACTURER);
        o.put("model", Build.MODEL);
        o.put("device", Build.DEVICE);
        o.put("android", Build.VERSION.RELEASE);
        o.put("sdk", Build.VERSION.SDK_INT);
        o.put("port", AppConfig.PORT);
        boolean root = RootManager.check(false);
        boolean a11y = NekoAccessibilityService.get() != null;
        boolean overlay = false;
        try { overlay = Settings.canDrawOverlays(ctx); } catch (Throwable ignored) {}
        boolean backgroundStart = AppConfig.canBackgroundStart(ctx, root);
        boolean screenOn = isScreenOn(ctx);
        boolean locked = isLocked(ctx);
        o.put("overlay", overlay);
        o.put("screenOn", screenOn);
        o.put("locked", locked);
        JSONObject rootObj = new JSONObject();
        rootObj.put("checked", RootManager.checked);
        rootObj.put("granted", root);
        o.put("root", rootObj);
        JSONObject a11yObj = new JSONObject();
        a11yObj.put("connected", a11y);
        String enabled = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        boolean configured = enabled != null && enabled.contains(ctx.getPackageName() + "/" + NekoAccessibilityService.class.getName());
        a11yObj.put("enabled", configured || a11y);
        o.put("accessibility", a11yObj);
        int[] sz = realScreen();
        JSONObject screen = new JSONObject();
        screen.put("width", sz[0]);
        screen.put("height", sz[1]);
        o.put("screen", screen);
        o.put("ips", new JSONArray(AppConfig.localIpv4()));
        JSONObject caps = new JSONObject();
        caps.put("accessibility", a11y);
        caps.put("root", root);
        caps.put("rootShell", root);
        caps.put("shell", true);
        caps.put("screenshot", (a11y && Build.VERSION.SDK_INT >= 30) || root);
        caps.put("ime", a11y);
        caps.put("gestures", a11y);
        caps.put("scrollAction", a11y);
        caps.put("backgroundStart", backgroundStart);
        caps.put("screenOn", screenOn);
        caps.put("locked", locked);
        caps.put("keepAwake", true);
        JSONObject keys = new JSONObject();
        keys.put("noRoot", new JSONArray(new String[]{"back", "home", "recents", "notifications", "quick_settings", "enter", "delete"}));
        keys.put("rootOnly", new JSONArray(new String[]{"power", "sleep", "wakeup", "volume_up", "volume_down", "up", "down", "left", "right", "tab", "menu", "escape", "search"}));
        caps.put("keys", keys);
        o.put("capabilities", caps);
        JSONObject awake = new JSONObject();
        awake.put("auto", AwakeKeeper.isAuto(ctx));
        awake.put("held", AwakeKeeper.isHeld());
        awake.put("remainingMs", AwakeKeeper.remainingMs());
        awake.put("autoHoldMs", AwakeKeeper.AUTO_HOLD_MS);
        o.put("awake", awake);
        o.put("hotPolicy", HotPolicy.status());
        JSONObject bat = new JSONObject();
        try {
            Intent bi = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) {
                int level = bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int st = bi.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                bat.put("level", scale > 0 ? Math.round(level * 100f / scale) : level);
                bat.put("charging", st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL);
            }
        } catch (Throwable ignored) {}
        o.put("battery", bat);
        NekoAccessibilityService svc = NekoAccessibilityService.get();
        String[] fgInfo = svc != null ? svc.currentForeground() : null;
        if (fgInfo != null && fgInfo[0] != null && !fgInfo[0].isEmpty()) {
            JSONObject fg = new JSONObject();
            fg.put("package", fgInfo[0]);
            if (fgInfo[1] != null && !fgInfo[1].isEmpty()) fg.put("title", fgInfo[1]);
            o.put("foreground", fg);
        }
        o.put("uptimeMs", android.os.SystemClock.elapsedRealtime());
        return o;
    }

    private void tree(OutputStream out, Req r) throws Exception {
        NekoAccessibilityService svc = NekoAccessibilityService.get();
        if (svc == null) {
            sendJson(out, 503, err("ACCESSIBILITY_DISCONNECTED", "无障碍服务未连接，请到 NekoLink App 开启无障碍"));
            return;
        }
        int max = 120;
        try { max = Integer.parseInt(r.query.getOrDefault("max", "120")); } catch (Throwable ignored) {}
        max = Math.max(1, Math.min(max, 500));
        boolean all = truthy(r.query.get("all"));
        boolean onlyClickable = truthy(r.query.get("onlyClickable"));
        boolean onlyEditable = truthy(r.query.get("onlyEditable"));
        String contains = r.query.getOrDefault("contains", "");
        if (contains.length() > 200) contains = contains.substring(0, 200);
        NekoAccessibilityService.Snapshot s = svc.scan(max, all, onlyClickable, onlyEditable, contains, true);
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("ts", s.ts);
        o.put("pkg", s.pkg);
        if (s.title != null && !s.title.isEmpty()) o.put("title", s.title);
        o.put("width", s.width);
        o.put("height", s.height);
        o.put("truncated", s.truncated);
        JSONArray arr = new JSONArray();
        for (NekoAccessibilityService.SnapNode n : s.nodes) {
            JSONObject j = new JSONObject();
            j.put("i", n.idx);
            if (!n.text.isEmpty()) j.put("text", n.text);
            if (!n.desc.isEmpty()) j.put("desc", n.desc);
            if (!n.cls.isEmpty()) j.put("class", n.cls);
            if (!n.rid.isEmpty()) j.put("rid", n.rid);
            if (!n.pkg.isEmpty() && !n.pkg.equals(s.pkg)) j.put("pkg", n.pkg);
            j.put("b", new JSONArray(new int[]{n.rect.left, n.rect.top, n.rect.right, n.rect.bottom}));
            if (n.clickable) j.put("clickable", true);
            if (n.longClickable) j.put("longClickable", true);
            if (n.editable) j.put("editable", true);
            if (n.scrollable) j.put("scrollable", true);
            if (n.checkable) j.put("checkable", true);
            if (n.checked) j.put("checked", true);
            if (n.selected) j.put("selected", true);
            if (n.focused) j.put("focused", true);
            if (!n.enabled) j.put("disabled", true);
            arr.put(j);
        }
        o.put("nodes", arr);
        sendJson(out, 200, o);
    }

    private static boolean truthy(String v) {
        return "1".equals(v) || "true".equalsIgnoreCase(v) || "yes".equalsIgnoreCase(v);
    }

    private void apps(OutputStream out, Req r) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN, null);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
        String q = r.query.getOrDefault("q", "").trim().toLowerCase(Locale.ROOT);
        int limit = 20;
        try { limit = Integer.parseInt(r.query.getOrDefault("limit", "20")); } catch (Throwable ignored) {}
        limit = Math.max(1, Math.min(limit, 100));
        Set<String> seen = new HashSet<>();
        List<String[]> rows = new ArrayList<>();
        for (ResolveInfo ri : ris) {
            if (ri == null || ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg == null || !seen.add(pkg)) continue;
            CharSequence lc = ri.loadLabel(pm);
            String label = lc == null ? "" : lc.toString();
            if (!q.isEmpty() && !label.toLowerCase(Locale.ROOT).contains(q) && !pkg.toLowerCase(Locale.ROOT).contains(q)) continue;
            rows.add(new String[]{label, pkg});
        }
        Collections.sort(rows, (a, b) -> {
            int c = a[0].compareToIgnoreCase(b[0]);
            return c != 0 ? c : a[1].compareToIgnoreCase(b[1]);
        });
        JSONArray arr = new JSONArray();
        for (int i = 0; i < rows.size() && i < limit; i++) {
            JSONObject a = new JSONObject();
            a.put("label", rows.get(i)[0]);
            a.put("package", rows.get(i)[1]);
            arr.put(a);
        }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("query", q);
        o.put("total", rows.size());
        o.put("count", arr.length());
        o.put("apps", arr);
        sendJson(out, 200, o);
    }

    // ------------------------------------------------------------------ actions

    private void act(OutputStream out, Req r) throws Exception {
        JSONObject b;
        try {
            b = new JSONObject(new String(r.body, StandardCharsets.UTF_8));
        } catch (JSONException bad) {
            sendJson(out, 400, err("INVALID_PARAM", "请求体不是合法 JSON 对象"));
            return;
        }
        long budget = b.optLong("deadlineMs", 180000L);
        budget = Math.max(1000L, Math.min(budget, 180000L));
        Deadline.enter(SystemClock.elapsedRealtime() + budget);
        try {
            String action = b.optString("action", "");
            if ("script".equals(action)) {
                sendJson(out, 200, runScript(b));
                return;
            }
            boolean observe = b.optBoolean("observe", false) || "tree".equals(b.optString("observe", ""));
            NekoAccessibilityService svc = NekoAccessibilityService.get();
            NekoAccessibilityService.Snapshot before = null;
            String beforePkg = null;
            if (observe && svc != null) {
                before = svc.scan(150, false, false, false, null, false);
                beforePkg = svcPkg(svc);
            }
            JSONObject o = runAction(b);
            if (observe && svc != null && !Thread.currentThread().isInterrupted() && !Deadline.expired()) {
                try {
                    Thread.sleep(Math.min(180L, Deadline.remainingMs()));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                if (!Thread.currentThread().isInterrupted()) {
                    NekoAccessibilityService.Snapshot after = svc.scan(150, false, false, false, null, false);
                    o.put("observation", observation(svc, before, beforePkg, after));
                }
            }
            sendJson(out, 200, o);
        } finally {
            Deadline.clear();
        }
    }

    private static String svcPkg(NekoAccessibilityService svc) {
        if (svc == null) return "";
        String[] fg = svc.currentForeground();
        return fg != null && fg[0] != null ? fg[0] : "";
    }

    private static List<String> nodeLabels(NekoAccessibilityService.Snapshot s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        for (NekoAccessibilityService.SnapNode n : s.nodes) {
            String label = !n.text.isEmpty() ? n.text : (!n.desc.isEmpty() ? n.desc : (!n.rid.isEmpty() ? n.rid : ""));
            if (label.isEmpty()) continue;
            String key = n.cls + "|" + label;
            if (!out.contains(key)) out.add(key);
        }
        return out;
    }

    private JSONObject observation(NekoAccessibilityService svc, NekoAccessibilityService.Snapshot before,
                                   String beforePkg, NekoAccessibilityService.Snapshot after) throws Exception {
        JSONObject ob = new JSONObject();
        String[] fg = svc != null ? svc.currentForeground() : null;
        String afterPkg = fg != null && fg[0] != null ? fg[0] : "";
        if (!afterPkg.isEmpty()) {
            JSONObject fj = new JSONObject();
            fj.put("package", afterPkg);
            if (fg[1] != null && !fg[1].isEmpty()) fj.put("title", fg[1]);
            ob.put("foreground", fj);
        }
        if (beforePkg != null) {
            ob.put("previousPackage", beforePkg);
            ob.put("packageChanged", !beforePkg.equals(afterPkg));
        }
        List<String> lb = nodeLabels(before);
        List<String> la = nodeLabels(after);
        JSONArray appeared = new JSONArray();
        JSONArray disappeared = new JSONArray();
        for (String s : la) if (!lb.contains(s) && appeared.length() < 8) appeared.put(s);
        for (String s : lb) if (!la.contains(s) && disappeared.length() < 8) disappeared.put(s);
        ob.put("nodesBefore", lb.size());
        ob.put("nodesAfter", la.size());
        ob.put("appeared", appeared);
        ob.put("disappeared", disappeared);
        ob.put("sameTree", appeared.length() == 0 && disappeared.length() == 0);
        return ob;
    }

    private JSONObject currentState() throws Exception {
        JSONObject cur = new JSONObject();
        NekoAccessibilityService svc = NekoAccessibilityService.get();
        String[] fg = svc != null ? svc.currentForeground() : null;
        if (fg != null && fg[0] != null && !fg[0].isEmpty()) {
            JSONObject fj = new JSONObject();
            fj.put("package", fg[0]);
            if (fg[1] != null && !fg[1].isEmpty()) fj.put("title", fg[1]);
            cur.put("foreground", fj);
        }
        int[] sz = realScreen();
        JSONObject screen = new JSONObject();
        screen.put("width", sz[0]);
        screen.put("height", sz[1]);
        cur.put("screen", screen);
        cur.put("screenOn", isScreenOn(ctx));
        cur.put("locked", isLocked(ctx));
        cur.put("accessibility", svc != null);
        cur.put("root", RootManager.granted);
        return cur;
    }

    private JSONObject runAction(JSONObject b) throws Exception {
        String action = b.optString("action", "");
        NekoAccessibilityService svc = NekoAccessibilityService.get();
        JSONObject o = new JSONObject();
        o.put("ok", false);
        o.put("action", action);
        if (Thread.currentThread().isInterrupted()) {
            return fail(o, "CANCELLED", "请求已取消（服务正在停止或超时）");
        }
        if (Deadline.expired()) {
            return fail(o, "TIMEOUT", "整批截止时间已到，后续动作未执行");
        }

        boolean mutating = "tap".equals(action) || "click".equals(action) || "longpress".equals(action)
                || "swipe".equals(action) || "scroll".equals(action) || "type".equals(action)
                || "key".equals(action) || "launch".equals(action);
        String keyArg = "key".equals(action) ? b.optString("key", "").toLowerCase(Locale.US) : "";
        boolean wakeKey = "key".equals(action)
                && ("wakeup".equals(keyArg) || "wake".equals(keyArg) || "power".equals(keyArg));
        if (mutating && !wakeKey && isLocked(ctx)) {
            return fail(o, "SCREEN_LOCKED", "屏幕未点亮或处于锁屏状态，请先解锁");
        }

        if ("tap".equals(action) || "click".equals(action) || "longpress".equals(action)) {
            if (svc == null) return fail(o, "ACCESSIBILITY_DISCONNECTED", "无障碍服务未连接");
            NekoAccessibilityService.SnapNode target = null;
            if (b.has("index")) {
                target = svc.nodeAt(b.optInt("index", -1));
            } else if (b.has("text") && !b.optString("text", "").isEmpty()) {
                svc.scan(300, false, false, false, null, true);
                target = svc.findInLast(b.optString("text"));
            }
            float x, y;
            if (target != null) {
                x = target.rect.exactCenterX();
                y = target.rect.exactCenterY();
                JSONObject t = new JSONObject();
                t.put("index", target.idx);
                t.put("text", target.text);
                if (!target.desc.isEmpty()) t.put("desc", target.desc);
                t.put("bounds", new JSONArray(new int[]{target.rect.left, target.rect.top, target.rect.right, target.rect.bottom}));
                o.put("target", t);
            } else if (b.has("x") && b.has("y")) {
                double dx = b.optDouble("x");
                double dy = b.optDouble("y");
                if (!Double.isFinite(dx) || !Double.isFinite(dy)) {
                    return fail(o, "INVALID_PARAM", "x/y 必须是有限数字");
                }
                x = (float) dx;
                y = (float) dy;
            } else {
                return fail(o, (b.has("index") || b.has("text")) ? "TARGET_NOT_FOUND" : "INVALID_PARAM",
                        (b.has("index") || b.has("text")) ? "找不到对应控件，请重新 phone_tree" : "需要 index、text 或 x/y 坐标");
            }
            long dur = b.optLong("durationMs", "longpress".equals(action) ? 700 : 60);
            dur = Math.max(30, Math.min(dur, 3000));
            String g = svc.dispatchTap(x, y, dur);
            boolean ok = "completed".equals(g);
            o.put("ok", ok);
            o.put("gesture", g);
            o.put("x", Math.round(x));
            o.put("y", Math.round(y));
            if (!ok) {
                if ("timeout".equals(g)) fail(o, "TIMEOUT", "手势执行超时");
                else fail(o, "GESTURE_FAILED", "系统没有完成手势（gesture=" + g + "）");
            }
            return o;
        }

        if ("swipe".equals(action)) {
            if (svc == null) return fail(o, "ACCESSIBILITY_DISCONNECTED", "无障碍服务未连接");
            if (!b.has("x1") || !b.has("y1") || !b.has("x2") || !b.has("y2")) {
                return fail(o, "INVALID_PARAM", "swipe 需要 x1,y1,x2,y2");
            }
            double dx1 = b.optDouble("x1"), dy1 = b.optDouble("y1");
            double dx2 = b.optDouble("x2"), dy2 = b.optDouble("y2");
            if (!Double.isFinite(dx1) || !Double.isFinite(dy1) || !Double.isFinite(dx2) || !Double.isFinite(dy2)) {
                return fail(o, "INVALID_PARAM", "swipe 坐标必须是有限数字");
            }
            float x1 = (float) dx1, y1 = (float) dy1;
            float x2 = (float) dx2, y2 = (float) dy2;
            long dur = Math.max(60, Math.min(b.optLong("durationMs", 320), 5000));
            String g = svc.dispatchSwipe(x1, y1, x2, y2, dur);
            boolean ok = "completed".equals(g);
            String via = "gesture";
            // Only a gesture the system rejected outright may fall back.
            // After a timeout/cancel the gesture may still be running; firing
            // a second scroll here would double-scroll.
            boolean rejected = "rejected".equals(g) || g.startsWith("error");
            if (!ok && rejected && Math.abs(y2 - y1) >= Math.abs(x2 - x1)) {
                boolean forward = y2 < y1;
                if (svc.scrollByAction(-1, x1, y1, forward, false)) {
                    ok = true;
                    via = "scroll_action";
                }
            }
            o.put("ok", ok);
            o.put("gesture", g);
            o.put("via", via);
            if (!ok) fail(o, "TIMEOUT".equals(g) ? "TIMEOUT" : "GESTURE_FAILED",
                    "滑动手势未完成（gesture=" + g + "），控件滚动兜底也未成功");
            return o;
        }

        if ("scroll".equals(action)) {
            if (svc == null) return fail(o, "ACCESSIBILITY_DISCONNECTED", "无障碍服务未连接");
            String dir = b.optString("direction", "down").toLowerCase(Locale.US);
            boolean forward = "down".equals(dir) || "forward".equals(dir) || "next".equals(dir);
            boolean backward = "up".equals(dir) || "backward".equals(dir) || "prev".equals(dir) || "previous".equals(dir);
            if (!forward && !backward) return fail(o, "INVALID_PARAM", "direction 只支持 down/up/forward/backward");
            boolean hasIndex = b.has("index") && !b.isNull("index");
            boolean hasPoint = b.has("x") && b.has("y") && !b.isNull("x") && !b.isNull("y");
            int scrollIndex = -1;
            if (hasIndex) {
                double di = b.optDouble("index");
                if (!Double.isFinite(di) || di != Math.rint(di) || di < 0 || di > Integer.MAX_VALUE) {
                    return fail(o, "INVALID_PARAM", "scroll index 必须是非负整数");
                }
                scrollIndex = (int) di;
            }
            float sx = -1f, sy = -1f;
            if (hasPoint) {
                double dx = b.optDouble("x"), dy = b.optDouble("y");
                if (!Double.isFinite(dx) || !Double.isFinite(dy)) {
                    return fail(o, "INVALID_PARAM", "scroll 坐标必须是有限数字");
                }
                sx = (float) dx;
                sy = (float) dy;
            }
            if (hasIndex && hasPoint) return fail(o, "INVALID_PARAM", "scroll 的 index 与 x/y 只能二选一");
            boolean ok = svc.scrollByAction(scrollIndex, sx, sy, forward, !hasIndex && !hasPoint);
            o.put("ok", ok);
            o.put("via", "scroll_action");
            if (!ok) fail(o, "SCROLL_FAILED", (hasIndex || hasPoint)
                    ? "指定的控件/坐标处没有可滚动容器，或滚动被拒绝；请重新 phone_tree"
                    : "当前界面没有可滚动控件，或滚动被拒绝");
            return o;
        }

        if ("type".equals(action)) {
            if (svc == null) return fail(o, "ACCESSIBILITY_DISCONNECTED", "无障碍服务未连接");
            if (!b.has("text")) return fail(o, "INVALID_PARAM", "type 需要 text");
            String res = svc.inputText(b.optString("text", ""), b.optBoolean("replace", true),
                    b.optBoolean("enter", false), b.optBoolean("clipboardFallback", false),
                    Math.min((long) HotPolicy.current().typeWaitMs, Deadline.remainingMs()));
            o.put("detail", res);
            if (res.startsWith("OK:")) {
                String[] parts = res.split(":");
                o.put("ok", true);
                o.put("method", parts.length > 2 ? parts[2] : "set_text");
                if (parts.length > 3) {
                    boolean enterOk = "enter_ok".equals(parts[3]);
                    o.put("enterTriggered", enterOk);
                    if (!enterOk) o.put("warning", "文字已写入，但输入法未确认回车");
                }
                return o;
            }
            String code = res.startsWith("ERR:") ? res.substring(4) : "SET_TEXT_FAILED";
            String msg;
            if ("NO_FOCUS_INPUT".equals(code)) msg = "没有找到可编辑的焦点输入框，请先点一下输入框";
            else if ("SET_TEXT_FAILED".equals(code)) msg = "系统拒绝向该输入框写入文字（ACTION_SET_TEXT 被拒）";
            else if ("PASTE_FAILED".equals(code)) msg = "剪贴板回退粘贴失败";
            else msg = "输入失败";
            return fail(o, code, msg);
        }

        if ("key".equals(action)) {
            String key = b.optString("key", "").toLowerCase(Locale.US);
            boolean ok = false;
            String errCode = null;
            String errMsg = null;
            if ("back".equals(key) || "home".equals(key) || "recents".equals(key)
                    || "notifications".equals(key) || "quick_settings".equals(key)) {
                if (svc == null) { errCode = "ACCESSIBILITY_DISCONNECTED"; errMsg = "无障碍服务未连接"; }
                else ok = svc.global(key);
            } else if ("enter".equals(key)) {
                ok = svc != null && svc.imeEnter();
                if (!ok && RootManager.granted) {
                    ok = RootManager.exec("input keyevent 66", true, (int) Math.max(1L, Math.min(5000L, Deadline.remainingMs()))).ok;
                }
                if (!ok) { errCode = svc == null ? "ACCESSIBILITY_DISCONNECTED" : "NO_FOCUS_INPUT"; errMsg = "没有可接收回车的输入框"; }
            } else if ("delete".equals(key) || "del".equals(key) || "backspace".equals(key)) {
                ok = svc != null && svc.deleteBack();
                if (!ok && RootManager.granted) {
                    ok = RootManager.exec("input keyevent 67", true, (int) Math.max(1L, Math.min(5000L, Deadline.remainingMs()))).ok;
                }
                if (!ok) { errCode = "NO_FOCUS_INPUT"; errMsg = "没有可删除文字的输入框"; }
            } else {
                int code = -1;
                switch (key) {
                    case "power": code = 26; break;
                    case "sleep": code = 223; break;
                    case "wakeup": case "wake": code = 224; break;
                    case "volume_up": code = 24; break;
                    case "volume_down": code = 25; break;
                    case "menu": code = 82; break;
                    case "tab": code = 61; break;
                    case "search": code = 84; break;
                    case "escape": code = 111; break;
                    case "up": code = 19; break;
                    case "down": code = 20; break;
                    case "left": code = 21; break;
                    case "right": code = 22; break;
                    default: break;
                }
                if (code > 0) {
                    if (RootManager.granted) {
                        ok = RootManager.exec("input keyevent " + code, true, (int) Math.max(1L, Math.min(5000L, Deadline.remainingMs()))).ok;
                    } else {
                        errCode = "ROOT_UNAVAILABLE";
                        errMsg = "按键 " + key + " 需要 Root；无 Root 可用 back/home/recents/notifications/quick_settings/enter/delete";
                    }
                } else {
                    errCode = "INVALID_PARAM";
                    errMsg = "未知按键 " + key;
                }
            }
            o.put("ok", ok);
            if (!ok) fail(o, errCode == null ? "ACTION_FAILED" : errCode, errMsg == null ? "按键失败" : errMsg);
            return o;
        }

        if ("launch".equals(action)) {
            String pkg = b.optString("package", "");
            if (pkg.isEmpty()) return fail(o, "INVALID_PARAM", "launch 需要 package");
            if (!pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) {
                return fail(o, "INVALID_PARAM", "package 格式不合法（需要类似 com.example.app 的包名）");
            }
            String errMsg = null;
            boolean ok = false;
            boolean rootUsed = false;
            try {
                Intent li = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
                if (li != null) {
                    li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                    String beforePkg = svc != null ? svcPkg(svc) : "";
                    ctx.startActivity(li);
                    if (svc != null) {
                        for (int i = 0; i < 8 && !ok; i++) {
                            if (Deadline.expired()) break;
                            Thread.sleep(150);
                            String nowPkg = svcPkg(svc);
                            // Launching a package may resume its task on another
                            // activity/package (e.g. a Settings sub-page). A
                            // foreground change is success even when it differs
                            // from the requested package.
                            if (pkg.equals(nowPkg) || (!beforePkg.isEmpty() && !nowPkg.isEmpty() && !beforePkg.equals(nowPkg))) {
                                ok = true;
                            }
                        }
                        if (!ok) {
                            errMsg = "后台启动被系统拦截：请开启悬浮窗权限；小米/红米还需在应用信息→其他权限允许「后台弹出界面」，或使用 Root";
                        } else {
                            // HyperOS still animates the task after the active
                            // window changes. Acting immediately (e.g. a tap in
                            // the next script step) can land on the wrong item;
                            // let the launch transition settle, within budget.
                            try {
                                Thread.sleep(Math.min((long) HotPolicy.current().launchSettleMs, Deadline.remainingMs()));
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                return fail(o, "CANCELLED", "启动后的稳定等待被取消");
                            }
                        }
                    } else {
                        ok = true;
                    }
                } else {
                    errMsg = "找不到可启动的应用，包名可能不对（可用 phone_apps 查询）";
                }
            } catch (Throwable e) {
                errMsg = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            if (!ok && RootManager.granted) {
                RootManager.Result rr = RootManager.exec("monkey -p " + pkg + " -c android.intent.category.LAUNCHER 1", true,
                        (int) Math.max(1L, Math.min(6000L, Deadline.remainingMs())));
                ok = rr.ok && !rr.output.contains("No activities found");
                rootUsed = ok;
                if (ok) errMsg = null;
            }
            o.put("ok", ok);
            if (rootUsed) o.put("via", "root");
            if (!ok) fail(o, errMsg != null && errMsg.startsWith("找不到") ? "APP_NOT_FOUND" : "BACKGROUND_START_BLOCKED", errMsg);
            return o;
        }

        if ("shell".equals(action)) {
            String cmd = b.optString("cmd", "");
            if (cmd.isEmpty()) return fail(o, "INVALID_PARAM", "shell 需要 cmd");
            long remaining = Deadline.remainingMs();
            if (remaining <= 0) return fail(o, "TIMEOUT", "整批截止时间已到，命令未执行");
            RootManager.Result rr = RootManager.execShell(cmd, (int) Math.min(20000L, remaining));
            o.put("exit", rr.exit);
            o.put("usedRoot", rr.usedRoot);
            if (rr.fallbackFromRoot) o.put("fellBackFromRoot", true);
            if (rr.interrupted || Thread.currentThread().isInterrupted()) {
                o.put("ok", false);
                return fail(o, "CANCELLED", "命令被取消");
            }
            String txt = rr.output;
            if (txt.length() > 60000) txt = txt.substring(0, 60000) + "\n…(truncated)";
            o.put("output", txt);
            if (rr.timedOut) {
                o.put("ok", false);
                return fail(o, "TIMEOUT", "命令执行超时");
            }
            o.put("ok", rr.ok);
            if (!rr.ok) fail(o, "COMMAND_FAILED", "命令退出码 " + rr.exit);
            return o;
        }

        if ("wait".equals(action)) {
            long ms = Math.max(0, Math.min(b.optLong("ms", 300), 10000));
            long remaining = Deadline.remainingMs();
            if (remaining <= 0) return fail(o, "TIMEOUT", "整批截止时间已到，未等待");
            if (ms > remaining) {
                o.put("requestedMs", ms);
                o.put("remainingMs", remaining);
                return fail(o, "TIMEOUT", "整批截止时间不足（剩余 " + remaining + "ms，需要 " + ms + "ms），已停止");
            }
            try {
                Thread.sleep(ms);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return fail(o, "CANCELLED", "等待被取消（服务正在停止或请求超时）");
            }
            o.put("ok", true);
            o.put("ms", ms);
            return o;
        }

        if ("wait_for".equals(action)) {
            return waitFor(b);
        }

        if ("root_check".equals(action)) {
            if (Deadline.remainingMs() < 100L) return fail(o, "TIMEOUT", "整批截止时间已到，未检查 Root");
            boolean g = RootManager.check(true);
            o.put("granted", g);
            o.put("ok", g);
            if (!g) fail(o, "ROOT_UNAVAILABLE", "Root 未授权，继续使用无障碍模式");
            return o;
        }

        if ("keep_awake".equals(action)) {
            boolean enabled = !b.has("enabled") || b.optBoolean("enabled", true);
            if (!enabled) {
                AwakeKeeper.release();
                o.put("ok", true);
                o.put("awake", false);
                o.put("held", false);
                return o;
            }
            long ms = Math.max(1000L, Math.min(b.optLong("timeoutMs", 120000L), 1800000L));
            boolean ok = AwakeKeeper.hold(ctx, ms);
            o.put("ok", ok);
            o.put("awake", ok);
            o.put("held", AwakeKeeper.isHeld());
            o.put("remainingMs", AwakeKeeper.remainingMs());
            if (!ok) return fail(o, "SCREEN_LOCKED", "屏幕未点亮或处于锁屏状态，无法保持亮屏");
            return o;
        }

        return fail(o, "UNKNOWN_ACTION", "未知 action: " + action);
    }

    private JSONObject waitFor(JSONObject b) throws Exception {
        JSONObject o = new JSONObject();
        o.put("action", "wait_for");
        o.put("ok", false);
        NekoAccessibilityService svc = NekoAccessibilityService.get();
        if (svc == null) return fail(o, "ACCESSIBILITY_DISCONNECTED", "无障碍服务未连接");
        String text = b.optString("text", "");
        String rid = b.optString("rid", "");
        String pkg = b.optString("package", "");
        String notPkg = b.optString("notPackage", "");
        boolean disappear = b.optBoolean("disappear", false);
        if (text.isEmpty() && rid.isEmpty() && pkg.isEmpty() && notPkg.isEmpty()) {
            return fail(o, "INVALID_PARAM", "wait_for 需要 text/rid/package/notPackage 至少一个条件");
        }
        long hardRemaining = Deadline.remainingMs();
        if (hardRemaining <= 0) return fail(o, "TIMEOUT", "整批截止时间已到，未开始等待");
        int timeout = Math.max(100, Math.min(b.optInt("timeoutMs", 5000), 30000));
        timeout = (int) Math.min(timeout, hardRemaining);
        int interval = Math.max(80, Math.min(b.optInt("intervalMs", 250), 5000));
        String textL = text.toLowerCase(Locale.ROOT);
        String ridL = rid.toLowerCase(Locale.ROOT);
        long start = System.currentTimeMillis();
        int attempts = 0;
        boolean matched = false;
        boolean cancelled = false;
        String lastPkg = "";
        String lastTitle = "";
        while (true) {
            if (Thread.currentThread().isInterrupted() || !running) {
                cancelled = true;
                break;
            }
            attempts++;
            boolean ok = true;
            String fgNow = "";
            String titleNow = "";
            if (!pkg.isEmpty() || !notPkg.isEmpty()) {
                String[] fg = svc.currentForeground();
                if (fg != null) {
                    fgNow = fg[0] == null ? "" : fg[0];
                    titleNow = fg[1] == null ? "" : fg[1];
                }
                lastPkg = fgNow;
                lastTitle = titleNow;
                if (!pkg.isEmpty()) {
                    boolean eq = pkg.equals(fgNow);
                    ok &= disappear ? !eq : eq;
                }
                if (!notPkg.isEmpty()) {
                    boolean changed = !notPkg.equals(fgNow);
                    ok &= disappear ? !changed : changed;
                }
            }
            if ((!text.isEmpty() || !rid.isEmpty()) && ok) {
                NekoAccessibilityService.Snapshot s = svc.scan(500, false, false, false, null, false);
                boolean found = false;
                for (NekoAccessibilityService.SnapNode n : s.nodes) {
                    if (!textL.isEmpty()) {
                        if (n.text.toLowerCase(Locale.ROOT).contains(textL) || n.desc.toLowerCase(Locale.ROOT).contains(textL)) {
                            found = true;
                        }
                    }
                    if (!found && !ridL.isEmpty()) {
                        String r = n.rid.toLowerCase(Locale.ROOT);
                        if (r.equals(ridL) || r.endsWith("/" + ridL) || r.contains(ridL)) found = true;
                    }
                    if (found) break;
                }
                if (!textL.isEmpty() || !ridL.isEmpty()) ok &= disappear ? !found : found;
            }
            if (ok) {
                matched = true;
                break;
            }
            long elapsed = System.currentTimeMillis() - start;
            if (elapsed >= timeout) break;
            try {
                Thread.sleep(Math.min(interval, Math.max(10, timeout - elapsed)));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                cancelled = true;
                break;
            }
        }
        long elapsed = System.currentTimeMillis() - start;
        o.put("matched", matched);
        o.put("elapsedMs", elapsed);
        o.put("attempts", attempts);
        if (cancelled) return fail(o, "CANCELLED", "等待被取消（服务正在停止或请求超时）");
        if (!lastPkg.isEmpty() || !pkg.isEmpty() || !notPkg.isEmpty()) {
            String[] fg = svc.currentForeground();
            if (fg != null && fg[0] != null && !fg[0].isEmpty()) {
                JSONObject fj = new JSONObject();
                fj.put("package", fg[0]);
                if (fg[1] != null && !fg[1].isEmpty()) fj.put("title", fg[1]);
                o.put("foreground", fj);
            }
        }
        if (matched) {
            o.put("ok", true);
            return o;
        }
        return fail(o, "TIMEOUT", "等待超时（" + timeout + "ms，" + attempts + " 次检查）");
    }

    private JSONObject runScript(JSONObject b) throws Exception {
        JSONObject res = new JSONObject();
        res.put("action", "script");
        res.put("ok", false);
        JSONArray steps = b.optJSONArray("steps");
        if (steps == null || steps.length() < 1) return fail(res, "INVALID_PARAM", "script 需要非空 steps 数组");
        if (steps.length() > 50) return fail(res, "INVALID_PARAM", "steps 最多 50 步");
        JSONArray results = new JSONArray();
        boolean allOk = true;
        int executed = 0;
        int failedAt = -1;
        for (int i = 0; i < steps.length(); i++) {
            JSONObject step = steps.optJSONObject(i);
            JSONObject sum = new JSONObject();
            sum.put("i", i);
            if (step == null) {
                sum.put("ok", false);
                sum.put("error", "INVALID_PARAM");
                sum.put("message", "第 " + i + " 步不是对象");
                results.put(sum);
                allOk = false;
                failedAt = i;
                break;
            }
            String act = step.optString("action", "");
            sum.put("action", act);
            if ("script".equals(act)) {
                sum.put("ok", false);
                sum.put("error", "INVALID_PARAM");
                sum.put("message", "script 不能嵌套 script");
                results.put(sum);
                allOk = false;
                failedAt = i;
                break;
            }
            if (Deadline.expired() || Thread.currentThread().isInterrupted()) {
                boolean cancelled = Thread.currentThread().isInterrupted();
                sum.put("ok", false);
                sum.put("error", cancelled ? "CANCELLED" : "TIMEOUT");
                sum.put("message", cancelled ? "请求已取消，后续步骤未执行" : "整批截止时间已到，后续步骤未执行");
                results.put(sum);
                allOk = false;
                failedAt = i;
                break;
            }
            JSONObject r = runAction(step);
            sum.put("ok", r.optBoolean("ok"));
            for (String k : new String[]{"error", "message", "detail", "gesture", "via", "elapsedMs", "attempts",
                    "matched", "x", "y", "key", "usedRoot", "fellBackFromRoot", "exit", "method", "package",
                    "enterTriggered", "warning"}) {
                if (r.has(k)) sum.put(k, r.get(k));
            }
            if (r.has("target")) sum.put("target", r.get("target"));
            if (r.has("output")) {
                String out = r.optString("output", "");
                sum.put("output", out.length() > 1200 ? out.substring(0, 1200) + "…" : out);
            }
            results.put(sum);
            executed++;
            if (!r.optBoolean("ok")) {
                allOk = false;
                failedAt = i;
                break;
            }
        }
        res.put("ok", allOk && executed == steps.length());
        res.put("executed", executed);
        res.put("total", steps.length());
        if (failedAt >= 0) res.put("failedAt", failedAt);
        res.put("steps", results);
        if (allOk && executed > 0) {
            JSONObject last = results.optJSONObject(results.length() - 1);
            String lastAct = last == null ? "" : last.optString("action", "");
            if ("key".equals(lastAct) || "tap".equals(lastAct) || "click".equals(lastAct)
                    || "longpress".equals(lastAct) || "launch".equals(lastAct)) {
                // HyperOS can report the old active window for ~100ms after a
                // window transition. Give the foreground a brief settle window
                // so "current" is not stale when the script returns.
                try {
                    Thread.sleep(Math.min((long) HotPolicy.current().scriptEndSettleMs, Deadline.remainingMs()));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        res.put("current", currentState());
        return res;
    }

    private void screenshot(OutputStream out, Req r) throws Exception {
        NekoAccessibilityService svc = NekoAccessibilityService.get();
        Bitmap bmp = null;
        if (svc != null) bmp = svc.takeScreenshotBitmap();
        if (bmp == null) {
            sendJson(out, 503, err("SCREENSHOT_UNAVAILABLE", "截图不可用：需要无障碍已连接（Android 11+）或已授权 Root"));
            return;
        }
        int[] real = realScreen();
        int rawW = bmp.getWidth();
        int rawH = bmp.getHeight();
        int screenW = real[0] > 0 ? real[0] : rawW;
        int screenH = real[1] > 0 ? real[1] : rawH;
        double scale = rawW > 0 ? (double) rawW / (double) screenW : 1.0;
        int offX = 0, offY = 0;
        String crop = r.query.get("crop");
        if (crop != null && !crop.trim().isEmpty()) {
            String[] parts = crop.trim().split("[, ]+");
            if (parts.length != 4) {
                bmp.recycle();
                sendJson(out, 400, err("INVALID_PARAM", "crop 需要 x,y,width,height 四个整数"));
                return;
            }
            try {
                int cx = Integer.parseInt(parts[0]);
                int cy = Integer.parseInt(parts[1]);
                int cw = Integer.parseInt(parts[2]);
                int ch = Integer.parseInt(parts[3]);
                if (cx < 0 || cy < 0 || cw <= 0 || ch <= 0
                        || (long) cx + cw > rawW || (long) cy + ch > rawH) {
                    throw new IllegalArgumentException("crop out of bounds");
                }
                Bitmap sub = Bitmap.createBitmap(bmp, cx, cy, cw, ch);
                if (sub != bmp) bmp.recycle();
                bmp = sub;
                offX = cx;
                offY = cy;
            } catch (Throwable e) {
                try { bmp.recycle(); } catch (Throwable ignored) {}
                sendJson(out, 400, err("INVALID_PARAM", "crop 超出截图范围或格式不对"));
                return;
            }
        }
        String fmt = r.query.getOrDefault("format", "png").toLowerCase(Locale.US);
        boolean jpeg = "jpeg".equals(fmt) || "jpg".equals(fmt);
        if (!jpeg && !"png".equals(fmt)) {
            try { bmp.recycle(); } catch (Throwable ignored) {}
            sendJson(out, 400, err("INVALID_PARAM", "format 只支持 png/jpeg"));
            return;
        }
        int quality = 80;
        try { quality = Integer.parseInt(r.query.getOrDefault("quality", "80")); } catch (Throwable ignored) {}
        quality = Math.max(1, Math.min(quality, 100));
        ByteArrayOutputStream bout = new ByteArrayOutputStream();
        bmp.compress(jpeg ? Bitmap.CompressFormat.JPEG : Bitmap.CompressFormat.PNG, quality, bout);
        Map<String, String> headers = new HashMap<>();
        headers.put("Screen-Width", String.valueOf(screenW));
        headers.put("Screen-Height", String.valueOf(screenH));
        headers.put("Image-Width", String.valueOf(bmp.getWidth()));
        headers.put("Image-Height", String.valueOf(bmp.getHeight()));
        headers.put("Offset-X", String.valueOf(offX));
        headers.put("Offset-Y", String.valueOf(offY));
        headers.put("Scale", String.format(Locale.US, "%.4f", scale));
        int iw = bmp.getWidth();
        int ih = bmp.getHeight();
        try { bmp.recycle(); } catch (Throwable ignored) {}
        JSONObject meta = new JSONObject();
        meta.put("screenWidth", screenW);
        meta.put("screenHeight", screenH);
        meta.put("imageWidth", iw);
        meta.put("imageHeight", ih);
        meta.put("offsetX", offX);
        meta.put("offsetY", offY);
        meta.put("scale", scale);
        headers.put("Meta", meta.toString());
        sendBinary(out, 200, jpeg ? "image/jpeg" : "image/png", bout.toByteArray(), headers);
    }
}
