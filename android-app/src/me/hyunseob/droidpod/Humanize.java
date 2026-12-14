package me.hyunseob.droidpod;

import android.content.Context;
import android.graphics.Path;
import android.graphics.Rect;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Human-like input shaping (fork): randomized tap points and press times,
 * curved swipes, irregular pauses between actions, progressive typing and a
 * per-app rate guard. This lowers how mechanical agent input looks to apps;
 * it cannot hide that an accessibility service is running or that the
 * background display is virtual — see docs/tools.md "Known limits".
 *
 * Levels: off (exact, fastest), light, standard (default).
 */
final class Humanize {
    static final int OFF = 0, LIGHT = 1, STANDARD = 2;
    private static final Random RNG = new Random();

    // Per-package action timestamps for the rate guard (last 60s).
    private static final Map<String, Deque<Long>> ACTIONS = new HashMap<>();
    static final int RATE_SOFT_LIMIT = 40;   // actions/min in one app: start slowing
    static final int RATE_HARD_LIMIT = 80;   // actions/min: slow a lot

    private Humanize() {}

    static int level(Context ctx) {
        int l = ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE)
                .getInt(Prefs.KEY_HUMANIZE_LEVEL, STANDARD);
        return (l < OFF || l > STANDARD) ? STANDARD : l;
    }

    static void setLevel(Context ctx, int level) {
        ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE).edit()
                .putInt(Prefs.KEY_HUMANIZE_LEVEL, level).apply();
    }

    static String levelName(int level) {
        return level == OFF ? "off" : level == LIGHT ? "light" : "standard";
    }

    private static int rand(int lo, int hi) { // inclusive
        return lo + RNG.nextInt(Math.max(1, hi - lo + 1));
    }

    /** Tap point inside the element, biased to the middle, never on the edge. */
    static int[] tapPoint(Rect r, int level) {
        int cx = r.centerX(), cy = r.centerY();
        if (level == OFF) return new int[] {cx, cy};
        double spread = level == LIGHT ? 0.18 : 0.30; // fraction of half-size
        int dx = (int) Math.round((RNG.nextGaussian() * 0.5) * spread * r.width());
        int dy = (int) Math.round((RNG.nextGaussian() * 0.5) * spread * r.height());
        int marginX = Math.max(2, r.width() / 8), marginY = Math.max(2, r.height() / 8);
        int x = clamp(cx + dx, r.left + marginX, r.right - marginX);
        int y = clamp(cy + dy, r.top + marginY, r.bottom - marginY);
        return new int[] {x, y};
    }

    /** Small jitter for coordinate taps the caller picked. */
    static int[] jitter(int x, int y, int level) {
        if (level == OFF) return new int[] {x, y};
        int amp = level == LIGHT ? 3 : 6;
        return new int[] {x + rand(-amp, amp), y + rand(-amp, amp)};
    }

    static long tapDurationMs(boolean longPress, int level) {
        if (longPress) return level == OFF ? 700 : rand(620, 860);
        if (level == OFF) return 80;
        return level == LIGHT ? rand(70, 120) : rand(60, 160);
    }

    /** Curved swipe: quadratic Bezier with a sideways bow and eased sampling. */
    static Path swipePath(int x1, int y1, int x2, int y2, int level) {
        Path p = new Path();
        p.moveTo(x1, y1);
        if (level == OFF) {
            p.lineTo(x2, y2);
            return p;
        }
        double dx = x2 - x1, dy = y2 - y1;
        double len = Math.hypot(dx, dy);
        if (len < 40) {
            p.lineTo(x2, y2);
            return p;
        }
        double bow = (level == LIGHT ? 0.03 : 0.06) * len * (RNG.nextBoolean() ? 1 : -1)
                * (0.5 + RNG.nextDouble());
        double mx = (x1 + x2) / 2.0 + (-dy / len) * bow;
        double my = (y1 + y2) / 2.0 + (dx / len) * bow;
        // Sample the curve with ease-in-out spacing so speed varies like a finger.
        int steps = 24;
        for (int i = 1; i <= steps; i++) {
            double t = (double) i / steps;
            double e = t * t * (3 - 2 * t); // smoothstep
            double a = (1 - e) * (1 - e), b = 2 * (1 - e) * e, c = e * e;
            p.lineTo((float) (a * x1 + b * mx + c * x2),
                    (float) (a * y1 + b * my + c * y2));
        }
        return p;
    }

    static long swipeDurationMs(long base, int level) {
        if (level == OFF) return base;
        double f = level == LIGHT ? 0.85 + RNG.nextDouble() * 0.4
                : 0.75 + RNG.nextDouble() * 0.7;
        return Math.max(120, Math.round(base * f));
    }

    /**
     * Pause before an action. Returns the ms actually slept (for reporting).
     * Includes the per-app rate guard: past the soft limit actions slow down.
     */
    static long pauseBeforeAction(Context ctx, String pkg) {
        int level = level(ctx);
        int rate = noteAction(pkg);
        long ms = 0;
        if (level == LIGHT) ms = rand(120, 450);
        else if (level == STANDARD) {
            ms = rand(300, 1200);
            if (RNG.nextInt(12) == 0) ms += rand(1500, 4000); // occasional think-pause
        }
        if (rate > RATE_HARD_LIMIT) ms += rand(2500, 5000);
        else if (rate > RATE_SOFT_LIMIT) ms += rand(800, 2000);
        if (ms > 0) sleep(ms);
        return ms;
    }

    /** Records an action; returns actions in this app over the last minute. */
    static synchronized int noteAction(String pkg) {
        if (pkg == null || pkg.isEmpty()) pkg = "?";
        long now = System.currentTimeMillis();
        Deque<Long> q = ACTIONS.computeIfAbsent(pkg, k -> new ArrayDeque<>());
        q.addLast(now);
        while (!q.isEmpty() && now - q.peekFirst() > 60_000) q.pollFirst();
        return q.size();
    }

    static synchronized int actionsLastMinute(String pkg) {
        Deque<Long> q = ACTIONS.get(pkg == null ? "?" : pkg);
        if (q == null) return 0;
        long now = System.currentTimeMillis();
        while (!q.isEmpty() && now - q.peekFirst() > 60_000) q.pollFirst();
        return q.size();
    }

    /** Typing chunk size (chars) and per-chunk delay for progressive input. */
    static int typeChunkChars(int level) {
        return level == LIGHT ? rand(3, 8) : rand(1, 4);
    }

    static long typeChunkDelayMs(int level) {
        return level == LIGHT ? rand(30, 90) : rand(50, 220);
    }

    private static int clamp(int v, int lo, int hi) {
        return hi < lo ? (lo + hi) / 2 : Math.max(lo, Math.min(hi, v));
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
