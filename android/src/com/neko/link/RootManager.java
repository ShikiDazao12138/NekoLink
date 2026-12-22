package com.neko.link;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

final class RootManager {
    static volatile boolean checked = false;
    static volatile boolean granted = false;
    private static volatile long checkedAt = 0L;
    /** Root permission is re-probed at most this often by status/UI readers. */
    private static final long CACHE_TTL_MS = 10000L;
    private static final int MAX_OUTPUT = 64 * 1024;

    private RootManager() {}

    static final class Result {
        boolean ok;
        int exit;
        String output = "";
        boolean usedRoot;
        boolean timedOut;
        boolean interrupted;
        boolean fallbackFromRoot;
        boolean rootLost;
    }

    static synchronized boolean check(boolean force) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (checked && !force && now - checkedAt < CACHE_TTL_MS) return granted;
        return probe(force ? 20000 : 4000);
    }

    private static boolean probe(int timeoutMs) {
        Result r = execRaw("id", true, timeoutMs);
        granted = r.ok && !r.timedOut && !r.interrupted && r.output.contains("uid=0");
        checked = true;
        checkedAt = android.os.SystemClock.elapsedRealtime();
        return granted;
    }

    static synchronized void refresh() {
        checked = false;
        check(true);
    }

    /**
     * Runs with root when preferRoot and a grant is cached. If a root command
     * fails, immediately re-probe su so a revoked grant is never kept stale.
     */
    static Result exec(String command, boolean preferRoot, int timeoutMs) {
        boolean useRoot = preferRoot && granted;
        Result r = execRaw(command, useRoot, timeoutMs);
        if (useRoot && !r.ok && !r.timedOut && !r.interrupted) {
            synchronized (RootManager.class) {
                if (!probe(3500)) r.rootLost = true;
            }
        }
        return r;
    }

    /** Shell action: try root if granted, then fall back to the app uid on root loss. */
    static Result execShell(String command, int timeoutMs) {
        boolean useRoot = granted;
        Result r = exec(command, useRoot, timeoutMs);
        if (r.usedRoot && !r.ok && !r.timedOut && !r.interrupted && !granted) {
            Result fallback = execRaw(command, false, timeoutMs);
            fallback.fallbackFromRoot = true;
            return fallback;
        }
        return r;
    }

    private static Result execRaw(String command, boolean useRoot, int timeoutMs) {
        Result r = new Result();
        r.usedRoot = useRoot;
        String[] argv;
        if (useRoot) {
            argv = new String[]{"su", "-c", command};
        } else {
            argv = new String[]{"/system/bin/sh", "-c", command};
        }
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.redirectErrorStream(true);
            p = pb.start();
            p.getOutputStream().close();
            final InputStream in = p.getInputStream();
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            final Process fp = p;
            Thread reader = new Thread(() -> {
                try {
                    byte[] chunk = new byte[4096];
                    int n;
                    while ((n = in.read(chunk)) > 0) {
                        int room = MAX_OUTPUT - buf.size();
                        if (room <= 0) {
                            try { fp.destroy(); } catch (Throwable ignored) {}
                            break;
                        }
                        buf.write(chunk, 0, Math.min(n, room));
                    }
                } catch (Throwable ignored) {
                }
            });
            reader.setDaemon(true);
            reader.start();
            boolean finished;
            try {
                finished = p.waitFor(Math.max(1, timeoutMs), TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                r.interrupted = true;
                Thread.currentThread().interrupt();
                finished = false;
            }
            if (!finished && !r.interrupted) r.timedOut = true;
            reader.join(500);
            r.exit = finished && !r.interrupted ? p.exitValue() : -1;
            r.output = new String(buf.toByteArray(), StandardCharsets.UTF_8);
            r.ok = finished && !r.timedOut && !r.interrupted && r.exit == 0;
            if (r.timedOut) r.output = (r.output.isEmpty() ? "" : r.output + "\n") + "error: command timed out after " + timeoutMs + "ms";
        } catch (Throwable e) {
            r.output = "error: " + e.getClass().getSimpleName() + ": " + e.getMessage();
            r.exit = -1;
        } finally {
            if (p != null) {
                try {
                    if (p.isAlive()) p.destroy();
                    if (p.isAlive()) p.destroyForcibly();
                } catch (Throwable ignored) {
                }
            }
        }
        return r;
    }
}
