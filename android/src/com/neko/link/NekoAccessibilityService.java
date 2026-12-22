package com.neko.link;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorSpace;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class NekoAccessibilityService extends AccessibilityService {
    private static volatile NekoAccessibilityService instance;
    static volatile Snapshot last;

    static final class SnapNode {
        int idx;
        String text = "";
        String desc = "";
        String cls = "";
        String rid = "";
        String pkg = "";
        Rect rect = new Rect();
        boolean clickable;
        boolean longClickable;
        boolean editable;
        boolean scrollable;
        boolean checkable;
        boolean checked;
        boolean selected;
        boolean enabled;
        boolean focused;
    }

    static final class Snapshot {
        long ts;
        String pkg = "";
        String title = "";
        int width;
        int height;
        int visited;
        boolean truncated;
        final List<SnapNode> nodes = new ArrayList<>();
    }

    static NekoAccessibilityService get() {
        return instance;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }

    synchronized Snapshot scan(int maxNodes, boolean includeAll) {
        return scan(maxNodes, includeAll, false, false, null, true);
    }

    synchronized Snapshot scan(int maxNodes, boolean includeAll, boolean onlyClickable,
                               boolean onlyEditable, String contains, boolean saveLast) {
        Snapshot s = new Snapshot();
        s.ts = System.currentTimeMillis();
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            DisplayMetrics dm = new DisplayMetrics();
            Display display = wm.getDefaultDisplay();
            display.getRealMetrics(dm);
            s.width = dm.widthPixels;
            s.height = dm.heightPixels;
        } catch (Throwable ignored) {
        }
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
        } catch (Throwable ignored) {
        }
        if (root == null) {
            if (saveLast) last = s;
            return s;
        }
        CharSequence pn = root.getPackageName();
        if (pn != null) s.pkg = pn.toString();
        try {
            AccessibilityWindowInfo win = root.getWindow();
            if (win != null) {
                CharSequence t = win.getTitle();
                if (t != null) s.title = t.toString();
            }
        } catch (Throwable ignored) {
        }

        ArrayDeque<Object[]> stack = new ArrayDeque<>();
        stack.push(new Object[]{root, 0});
        while (!stack.isEmpty()) {
            Object[] item = stack.pop();
            AccessibilityNodeInfo n = (AccessibilityNodeInfo) item[0];
            int depth = (Integer) item[1];
            if (n == null) continue;
            if (s.visited++ > 4000) {
                s.truncated = true;
                recycleQuietly(n);
                recycleStack(stack);
                break;
            }
            try {
                if (includeAll || isInteresting(n)) {
                    SnapNode sn = extract(n, s.nodes.size());
                    if (sn != null && passFilters(sn, onlyClickable, onlyEditable, contains)) {
                        sn.idx = s.nodes.size();
                        s.nodes.add(sn);
                        if (s.nodes.size() >= maxNodes) {
                            if (hasMoreChildren(n) || !stack.isEmpty()) s.truncated = true;
                            recycleQuietly(n);
                            recycleStack(stack);
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            int count = 0;
            try { count = n.getChildCount(); } catch (Throwable ignored) {}
            if (count > 0 && depth >= 60) {
                s.truncated = true;
            } else if (count > 0) {
                for (int i = count - 1; i >= 0; i--) {
                    AccessibilityNodeInfo c = null;
                    try { c = n.getChild(i); } catch (Throwable ignored) {}
                    if (c != null) stack.push(new Object[]{c, depth + 1});
                }
            }
            recycleQuietly(n);
        }
        if (saveLast) last = s;
        return s;
    }

    private static boolean passFilters(SnapNode n, boolean onlyClickable, boolean onlyEditable, String contains) {
        if (onlyClickable && !(n.clickable || n.longClickable || n.checkable)) return false;
        if (onlyEditable && !n.editable) return false;
        if (contains != null && !contains.isEmpty()) {
            String q = contains.toLowerCase(java.util.Locale.ROOT);
            String hay = (n.text + "\n" + n.desc + "\n" + n.rid + "\n" + n.cls).toLowerCase(java.util.Locale.ROOT);
            if (!hay.contains(q)) return false;
        }
        return true;
    }

    private static boolean hasMoreChildren(AccessibilityNodeInfo n) {
        try { return n.getChildCount() > 0; } catch (Throwable ignored) { return false; }
    }

    private static void recycleQuietly(AccessibilityNodeInfo n) {
        try { if (n != null) n.recycle(); } catch (Throwable ignored) {}
    }

    private static void recycleStack(ArrayDeque<Object[]> stack) {
        while (!stack.isEmpty()) {
            Object[] item = stack.pop();
            if (item != null && item[0] instanceof AccessibilityNodeInfo) {
                recycleQuietly((AccessibilityNodeInfo) item[0]);
            }
        }
    }

    private static boolean isInteresting(AccessibilityNodeInfo n) {
        try {
            if (!n.isVisibleToUser()) return false;
            CharSequence t = n.getText();
            CharSequence d = n.getContentDescription();
            boolean hasText = (t != null && t.length() > 0) || (d != null && d.length() > 0);
            return hasText || n.isEditable() || n.isClickable() || n.isLongClickable()
                    || n.isScrollable() || n.isCheckable();
        } catch (Throwable e) {
            return false;
        }
    }

    private static SnapNode extract(AccessibilityNodeInfo n, int idx) {
        SnapNode s = new SnapNode();
        s.idx = idx;
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        if (r.width() <= 0 || r.height() <= 0) return null;
        s.rect = r;
        CharSequence t = n.getText();
        if (t != null) s.text = trim(t.toString(), 300);
        CharSequence d = n.getContentDescription();
        if (d != null) s.desc = trim(d.toString(), 200);
        CharSequence c = n.getClassName();
        if (c != null) {
            String full = c.toString();
            int p = full.lastIndexOf('.');
            s.cls = p >= 0 ? full.substring(p + 1) : full;
        }
        String rid = null;
        try { rid = n.getViewIdResourceName(); } catch (Throwable ignored) {}
        if (rid != null) {
            int p = rid.indexOf(':');
            int sl = rid.indexOf('/');
            s.rid = (sl > 0 && sl + 1 < rid.length()) ? rid.substring(sl + 1) : (p >= 0 ? rid.substring(p + 1) : rid);
        }
        CharSequence p = n.getPackageName();
        if (p != null) s.pkg = p.toString();
        s.clickable = n.isClickable();
        s.longClickable = n.isLongClickable();
        s.editable = n.isEditable();
        s.scrollable = n.isScrollable();
        s.checkable = n.isCheckable();
        s.checked = n.isChecked();
        s.selected = n.isSelected();
        s.enabled = n.isEnabled();
        s.focused = n.isFocused();
        return s;
    }

    private static String trim(String s, int max) {
        if (s == null) return "";
        String v = s.replace('\n', ' ').replace('\r', ' ').trim();
        return v.length() > max ? v.substring(0, max) + "…" : v;
    }

    synchronized SnapNode nodeAt(int idx) {
        if (last == null || idx < 0 || idx >= last.nodes.size()) return null;
        return last.nodes.get(idx);
    }

    String[] currentForeground() {
        try {
            java.util.List<AccessibilityWindowInfo> ws = getWindows();
            if (ws == null) return null;
            for (AccessibilityWindowInfo w : ws) {
                if (w != null && w.isActive()) {
                    AccessibilityNodeInfo r = null;
                    try {
                        r = w.getRoot();
                        String pkg = r != null && r.getPackageName() != null ? r.getPackageName().toString() : "";
                        CharSequence t = w.getTitle();
                        String title = t == null ? "" : t.toString();
                        return new String[]{pkg, title};
                    } finally {
                        try { if (r != null) r.recycle(); } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    synchronized SnapNode findInLast(String query) {
        if (last == null || query == null || query.isEmpty()) return null;
        SnapNode contains = null;
        for (SnapNode n : last.nodes) {
            if (query.equals(n.text) || query.equals(n.desc)) return n;
            if (contains == null && (n.text.contains(query) || n.desc.contains(query))) contains = n;
        }
        return contains;
    }

    String dispatchTap(float x, float y, long durationMs) {
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, Math.max(30L, durationMs));
        GestureDescription gd = new GestureDescription.Builder().addStroke(stroke).build();
        String res = dispatchAndWait(gd, durationMs);
        android.util.Log.i("NekoLink", "tap gesture " + res + " @" + x + "," + y + " dur=" + durationMs);
        return res;
    }

    String dispatchSwipe(float x1, float y1, float x2, float y2, long durationMs) {
        Path path = new Path();
        path.moveTo(x1, y1);
        for (int i = 1; i <= 12; i++) {
            float t = i / 12f;
            path.lineTo(x1 + (x2 - x1) * t, y1 + (y2 - y1) * t);
        }
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, Math.max(30L, durationMs));
        GestureDescription gd = new GestureDescription.Builder().addStroke(stroke).build();
        String res = dispatchAndWait(gd, durationMs);
        android.util.Log.i("NekoLink", "swipe gesture " + res + " (" + x1 + "," + y1 + ")->(" + x2 + "," + y2 + ") dur=" + durationMs);
        return res;
    }

    private String dispatchAndWait(GestureDescription gd, long durationMs) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>("timeout");
        boolean accepted;
        try {
            accepted = dispatchGesture(gd, new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription g) { result.set("completed"); latch.countDown(); }
                @Override public void onCancelled(GestureDescription g) { result.set("cancelled"); latch.countDown(); }
            }, new Handler(Looper.getMainLooper()));
        } catch (Throwable e) {
            return "error:" + e.getClass().getSimpleName();
        }
        if (!accepted) return "rejected";
        try {
            latch.await(Math.max(30L, durationMs) + 2000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return "interrupted";
        }
        return result.get();
    }

    private AccessibilityNodeInfo findNodeFor(AccessibilityNodeInfo root, SnapNode target) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        int visited = 0;
        while (!q.isEmpty() && visited++ < 3000) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            try {
                if (!n.isVisibleToUser()) continue;
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                if (r.equals(target.rect)) {
                    SnapNode cur = extract(n, 0);
                    if (cur != null && cur.text.equals(target.text) && cur.desc.equals(target.desc)
                            && cur.rid.equals(target.rid) && cur.cls.equals(target.cls)) {
                        return n;
                    }
                }
                int count = n.getChildCount();
                for (int i = 0; i < count; i++) {
                    AccessibilityNodeInfo c = n.getChild(i);
                    if (c != null) q.add(c);
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    boolean scrollByAction(int index, float x, float y, boolean forward, boolean allowLargest) {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return false;
            int action = forward ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
            if (index >= 0) {
                // An explicit index may only scroll that node or one of its
                // scrollable ancestors - never an unrelated large container.
                SnapNode snap = nodeAt(index);
                if (snap == null) return false;
                AccessibilityNodeInfo node = findNodeFor(root, snap);
                if (node == null) return false;
                int steps = 0;
                while (node != null && steps++ < 20) {
                    try {
                        if (node.isVisibleToUser() && node.isEnabled() && node.isScrollable()
                                && node.performAction(action)) {
                            android.util.Log.i("NekoLink", "scroll action by index=" + index + " ok=true");
                            return true;
                        }
                    } catch (Throwable ignored) {
                    }
                    try { node = node.getParent(); } catch (Throwable e) { break; }
                }
                return false;
            }
            boolean explicitPoint = x >= 0 && y >= 0;
            if (!explicitPoint && !allowLargest) return false;
            AccessibilityNodeInfo best = null;
            int bestArea = Integer.MAX_VALUE;
            int largestArea = -1;
            AccessibilityNodeInfo largest = null;
            ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
            q.add(root);
            int visited = 0;
            while (!q.isEmpty() && visited++ < 3000) {
                AccessibilityNodeInfo n = q.poll();
                if (n == null) continue;
                try {
                    if (n.isVisibleToUser()) {
                        if (n.isScrollable() && n.isEnabled()) {
                            Rect r = new Rect();
                            n.getBoundsInScreen(r);
                            int area = Math.max(1, r.width() * r.height());
                            if (explicitPoint) {
                                if (r.contains((int) x, (int) y) && area < bestArea) {
                                    bestArea = area;
                                    best = n;
                                }
                            } else if (area > largestArea) {
                                largestArea = area;
                                largest = n;
                            }
                        }
                        for (int i = 0; i < n.getChildCount(); i++) {
                            AccessibilityNodeInfo c = n.getChild(i);
                            if (c != null) q.add(c);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            AccessibilityNodeInfo node = explicitPoint ? best : largest;
            if (node == null) return false;
            boolean ok = node.performAction(action);
            AccessibilityNodeInfo p = null;
            int tries = 0;
            while (!ok && tries++ < 4) {
                try {
                    p = node.getParent();
                    if (p == null) break;
                    if (p.isScrollable()) ok = p.performAction(action);
                    node = p;
                } catch (Throwable e) {
                    break;
                }
            }
            android.util.Log.i("NekoLink", "scroll action forward=" + forward + " ok=" + ok + " explicitPoint=" + explicitPoint);
            return ok;
        } catch (Throwable e) {
            android.util.Log.w("NekoLink", "scroll action error " + e);
            return false;
        }
    }

    boolean deleteBack() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            AccessibilityNodeInfo f = findEditable(root);
            if (f == null) return false;
            CharSequence cs = f.getText();
            String s = cs == null ? "" : cs.toString();
            if (s.isEmpty()) return true;
            int end = s.length();
            if (end >= 2 && Character.isLowSurrogate(s.charAt(end - 1)) && Character.isHighSurrogate(s.charAt(end - 2))) end -= 2;
            else end -= 1;
            Bundle b = new Bundle();
            b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s.substring(0, end));
            return f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
        } catch (Throwable e) {
            return false;
        }
    }

    boolean global(String name) {
        int code;
        switch (name == null ? "" : name) {
            case "back": code = GLOBAL_ACTION_BACK; break;
            case "home": code = GLOBAL_ACTION_HOME; break;
            case "recents": code = GLOBAL_ACTION_RECENTS; break;
            case "notifications": code = GLOBAL_ACTION_NOTIFICATIONS; break;
            case "quick_settings": code = GLOBAL_ACTION_QUICK_SETTINGS; break;
            default: return false;
        }
        try {
            return performGlobalAction(code);
        } catch (Throwable e) {
            return false;
        }
    }

    private AccessibilityNodeInfo findEditable(AccessibilityNodeInfo root) {
        if (root == null) return null;
        try {
            AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (f != null && f.isEditable()) return f;
            AccessibilityNodeInfo in = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
            if (in != null && in.isEditable()) return in;
        } catch (Throwable ignored) {
        }
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        int steps = 0;
        while (!q.isEmpty() && steps++ < 2000) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            try {
                if (n.isEditable() && n.isVisibleToUser() && n.isEnabled()) return n;
                for (int i = 0; i < n.getChildCount(); i++) {
                    AccessibilityNodeInfo c = n.getChild(i);
                    if (c != null) q.add(c);
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    String inputText(String text, boolean replace, boolean enter, boolean clipboardFallback, long waitMs) {
        try {
            AccessibilityNodeInfo root = null;
            AccessibilityNodeInfo f = null;
            long waitUntil = System.currentTimeMillis() + Math.max(0L, waitMs);
            while (true) {
                try { root = getRootInActiveWindow(); } catch (Throwable ignored) { root = null; }
                if (root != null) f = findEditable(root);
                if (f != null) break;
                if (System.currentTimeMillis() >= waitUntil) return "ERR:NO_FOCUS_INPUT";
                try {
                    long interval = Math.max(20L, Math.min(500L, (long) HotPolicy.current().typeRetryIntervalMs));
                    Thread.sleep(interval);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return "ERR:NO_FOCUS_INPUT";
                }
            }
            CharSequence oldCs = f.getText();
            String old = oldCs == null ? "" : oldCs.toString();
            String value = replace ? text : old + text;
            try { f.performAction(AccessibilityNodeInfo.ACTION_FOCUS); } catch (Throwable ignored) {}
            Bundle b = new Bundle();
            b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
            boolean ok = f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
            String method = "set_text";
            if (!ok) {
                if (!clipboardFallback) return "ERR:SET_TEXT_FAILED";
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("NekoLink", value));
                    boolean pasted = f.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                    if (!pasted) return "ERR:PASTE_FAILED";
                    method = "paste";
                } catch (Throwable e) {
                    return "ERR:PASTE_FAILED";
                }
            }
            boolean enterOk = true;
            if (enter) {
                try {
                    enterOk = f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
                } catch (Throwable ignored) {
                    enterOk = false;
                }
            }
            String suffix = enter ? (enterOk ? ":enter_ok" : ":enter_failed") : "";
            return "OK:" + value.length() + ":" + method + suffix;
        } catch (Throwable e) {
            return "ERR:SET_TEXT_FAILED";
        }
    }

    boolean imeEnter() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            AccessibilityNodeInfo f = findEditable(root);
            if (f == null) return false;
            return f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
        } catch (Throwable e) {
            return false;
        }
    }

    Bitmap takeScreenshotBitmap() {
        Bitmap b = takeScreenshotAccessibility();
        if (b != null) return b;
        byte[] data = takeScreenshotRoot();
        if (data != null) {
            try {
                return BitmapFactory.decodeByteArray(data, 0, data.length);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private Bitmap takeScreenshotAccessibility() {
        if (Build.VERSION.SDK_INT < 30) return null;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Bitmap> ref = new AtomicReference<>();
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult result) {
                    HardwareBuffer hb = null;
                    try {
                        hb = result.getHardwareBuffer();
                        ColorSpace cs = result.getColorSpace();
                        Bitmap hw = Bitmap.wrapHardwareBuffer(hb, cs);
                        if (hw != null) ref.set(hw.copy(Bitmap.Config.ARGB_8888, false));
                    } catch (Throwable ignored) {
                    } finally {
                        try { if (hb != null) hb.close(); } catch (Throwable ignored) {}
                        latch.countDown();
                    }
                }
                @Override
                public void onFailure(int errorCode) {
                    latch.countDown();
                }
            });
            latch.await(6, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
        }
        return ref.get();
    }

    private byte[] takeScreenshotRoot() {
        if (!RootManager.granted) return null;
        String tmp = getCacheDir().getAbsolutePath() + "/neko_shot.png";
        try {
            RootManager.Result r = RootManager.exec("screencap -p " + tmp + " && chmod 644 " + tmp, true, 8000);
            if (!r.ok) return null;
            File f = new File(tmp);
            if (!f.exists() || f.length() <= 0) return null;
            byte[] data = new byte[(int) f.length()];
            try (FileInputStream in = new FileInputStream(f)) {
                int off = 0, n;
                while (off < data.length && (n = in.read(data, off, data.length - off)) > 0) off += n;
            }
            RootManager.exec("rm -f " + tmp, true, 3000);
            return data;
        } catch (Throwable e) {
            return null;
        }
    }
}
