package me.hyunseob.droidpod;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.WindowManager;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import org.json.JSONObject;

/**
 * The background display's start parameters, pushed to tsfunnel over
 * the sealed control link (op bg_params) so it can open the display
 * on its own: the extracted scrcpy jar path, the main display's size
 * and density, keep_active and the opening mode.
 *
 * Before fork.8 these only reached tsfunnel when the person tapped
 * the settings self-check, and only lived in its memory, so after any
 * process restart agent background operations failed with "tap the
 * test button once" even with Shizuku ready. Now the app pushes them
 * when BridgeService starts (retrying until tsfunnel's control API
 * answers), on every control sync, whenever the watchdog sees them
 * missing or stale, and on every settings change.
 */
final class BgParams {
    private static final String TAG = "DroidPod";
    private static final String JAR_ASSET = "scrcpy-server-v5.0.1.jar";
    /** Watchdog/settings self-heal pushes are throttled to this. */
    private static final long PUSH_THROTTLE_MS = 30_000L;
    private static volatile long lastPushAt;

    private BgParams() {
    }

    /** Extracts the bundled scrcpy jar to private storage if needed. */
    static String extractJar(Context ctx) throws Exception {
        File out = new File(ctx.getFilesDir(), JAR_ASSET);
        try (InputStream in = ctx.getAssets().open(JAR_ASSET)) {
            if (out.length() == in.available()) return out.getAbsolutePath();
        }
        try (InputStream in = ctx.getAssets().open(JAR_ASSET);
             FileOutputStream fos = new FileOutputStream(out)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
        }
        return out.getAbsolutePath();
    }

    /**
     * Pushes the parameters once, blocking. Returns null on success,
     * else a short reason. A jar extraction failure is still pushed
     * (as params_error) so tsfunnel reports the real cause to agents
     * instead of a generic "not set up".
     */
    static String push(Context ctx) {
        Context app = ctx.getApplicationContext();
        JSONObject body = new JSONObject();
        String failure = null;
        try {
            body.put("op", "bg_params");
            body.put("mode", Prefs.bgMode(app));
            SharedPreferences sp = app.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE);
            body.put("keep_active", sp.getBoolean(Prefs.KEY_BG_KEEP_ACTIVE, true));
            try {
                body.put("jar_path", extractJar(app));
                DisplayMetrics dm = realMetrics(app);
                body.put("width", dm.widthPixels)
                        .put("height", dm.heightPixels)
                        .put("dpi", dm.densityDpi);
            } catch (Exception e) {
                failure = "extract scrcpy jar failed: " + e;
                body.put("params_error", failure);
            }
        } catch (Exception e) {
            return "build bg_params failed: " + e;
        }
        lastPushAt = System.currentTimeMillis();
        try {
            JSONObject res = ControlClient.controlCall("POST", "/control/wadb", body, 8000);
            if (res.optInt("http_status", 0) != 200 || !res.optBoolean("ok", false)) {
                String error = res.optString("error", "");
                return error.isEmpty() ? "bg_params refused (" + res.optInt("http_status", 0) + ")" : error;
            }
        } catch (Exception e) {
            return "bg_params handoff failed: " + e.getClass().getSimpleName();
        }
        if (failure != null) Log.w(TAG, failure);
        return failure;
    }

    /**
     * Periodic-sync push, throttled: the settings UI polls control
     * every few seconds, and parameters do not change that fast.
     * Mode/keep_active changes push immediately on their own.
     */
    static void pushFromSync(Context ctx) {
        if (System.currentTimeMillis() - lastPushAt < 60_000L) return;
        push(ctx);
    }

    /** Self-heal push from a status poll, throttled like the watchdog's. */
    static void pushAsyncThrottled(Context ctx) {
        if (System.currentTimeMillis() - lastPushAt < PUSH_THROTTLE_MS) return;
        pushAsync(ctx);
    }

    /** Pushes on the control pool; failures are logged, never thrown. */
    static void pushAsync(Context ctx) {
        Context app = ctx.getApplicationContext();
        ControlClient.controlPool.execute(() -> {
            String error = push(app);
            if (error != null) Log.w(TAG, "bg_params push: " + error);
        });
    }

    /**
     * Startup push with retries: tsfunnel's control API may not be
     * listening yet when BridgeService starts. Runs on its own
     * thread (the single control pool must stay free for pause sync);
     * gives up after about a minute, by which time the periodic sync
     * and the watchdog self-heal cover it.
     */
    static void pushAtStartup(Context ctx) {
        Context app = ctx.getApplicationContext();
        Thread t = new Thread(() -> {
            for (int attempt = 0; attempt < 30; attempt++) {
                String error = push(app);
                if (error == null) {
                    Log.i(TAG, "bg_params pushed at startup (mode=" + Prefs.bgMode(app) + ")");
                    return;
                }
                if (!error.contains("handoff")) {
                    // The control API answered; retrying will not fix a
                    // jar or parameter problem. Sync/watchdog re-push.
                    Log.w(TAG, "bg_params startup push: " + error);
                    return;
                }
                try {
                    Thread.sleep(2000L);
                } catch (InterruptedException e) {
                    return;
                }
            }
            Log.w(TAG, "bg_params startup push gave up; sync/watchdog will retry");
        }, "bg-params-startup");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Self-heal from a /control/wadb status answer: when tsfunnel
     * restarted on its own it has no parameters (or a stale mode), so
     * push again, throttled. Blocking; call off the main thread.
     */
    static void pushIfNeeded(Context ctx, JSONObject bg) {
        if (bg == null) return;
        boolean ready = bg.optBoolean("params_ready", false);
        boolean modeMatches = Prefs.bgMode(ctx).equals(bg.optString("bg_mode", ""));
        if (ready && modeMatches) return;
        if (System.currentTimeMillis() - lastPushAt < PUSH_THROTTLE_MS) return;
        String error = push(ctx);
        if (error != null) Log.w(TAG, "bg_params self-heal push: " + error);
    }

    private static DisplayMetrics realMetrics(Context app) {
        DisplayMetrics dm = new DisplayMetrics();
        try {
            WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                wm.getDefaultDisplay().getRealMetrics(dm);
                if (dm.widthPixels > 0 && dm.heightPixels > 0) return dm;
            }
        } catch (Exception ignored) {
        }
        return app.getResources().getDisplayMetrics();
    }
}
