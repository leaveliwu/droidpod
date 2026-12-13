package me.hyunseob.droidpod;

import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Display;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.File;
import java.io.FileWriter;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Spike only (branch virtual-display-spike): can this ordinary app create a
 * virtual display and launch a third-party app onto it?
 *
 * <p>Research so far says probably not: a virtual display created without
 * system privilege is untrusted, and the activity-start check refuses to put
 * activities on it (see SPIKE.md). This class exists to get the answer from
 * the actual phone instead of from documentation. It tries three flag
 * combinations, records every outcome and exception, and never touches the
 * default display: the only launch it attempts is targeted at the virtual
 * display it just created, so a refusal leaves the user's screen alone and a
 * success puts the calculator somewhere invisible.
 */
final class VirtualDisplaySpike {
    private static final String TAG = "DroidPodVdSpike";
    private static final String TARGET_PACKAGE = "com.miui.calculator";
    private static final int WIDTH = 1080;
    private static final int HEIGHT = 2340;
    private static final int DENSITY_DPI = 440;

    private VirtualDisplaySpike() {}

    /** Runs the whole probe synchronously; call off the main thread. */
    static JSONObject run(Context ctx) {
        JSONObject out = new JSONObject();
        try {
            out.put("sdk", Build.VERSION.SDK_INT);
            out.put("model", Build.MODEL);
            out.put("target_package", TARGET_PACKAGE);
            JSONArray attempts = new JSONArray();
            attempts.put(attempt(ctx, "public_presentation_own_content",
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                            | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                            | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY));
            attempts.put(attempt(ctx, "private_presentation_own_content",
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                            | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY));
            attempts.put(attempt(ctx, "public_presentation",
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                            | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION));
            out.put("attempts", attempts);
            out.put("verdict", verdict(attempts));
        } catch (Exception e) {
            try {
                out.put("fatal", describe(e));
            } catch (Exception ignored) {
                // The log line below still carries it.
            }
            Log.e(TAG, "spike failed", e);
        }
        Log.i(TAG, "result " + out);
        persist(ctx, out);
        return out;
    }

    private static JSONObject attempt(Context ctx, String name, int flags) throws Exception {
        JSONObject a = new JSONObject();
        a.put("name", name);
        a.put("flags", flags);
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        HandlerThread thread = new HandlerThread("vd-spike");
        thread.start();
        ImageReader reader = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 2);
        reader.setOnImageAvailableListener(r -> {
            Image image = r.acquireLatestImage();
            if (image != null) image.close();
        }, new Handler(thread.getLooper()));
        VirtualDisplay vd = null;
        try {
            vd = dm.createVirtualDisplay("droidpod-spike-" + name, WIDTH, HEIGHT, DENSITY_DPI,
                    reader.getSurface(), flags);
            if (vd == null) {
                a.put("created", false);
                a.put("create_error", "createVirtualDisplay returned null");
                return a;
            }
            Display display = vd.getDisplay();
            int displayId = display.getDisplayId();
            a.put("created", true);
            a.put("display_id", displayId);
            a.put("display_flags", display.getFlags());
            a.put("display_state", display.getState());

            Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(TARGET_PACKAGE);
            a.put("target_launch_intent_found", launch != null);
            if (launch == null) return a;
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

            if (Build.VERSION.SDK_INT >= 29) {
                ActivityManager am =
                        (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
                a.put("start_allowed_on_display",
                        am.isActivityStartAllowedOnDisplay(ctx, displayId, launch));
                Intent own = new Intent(ctx, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                a.put("own_start_allowed_on_display",
                        am.isActivityStartAllowedOnDisplay(ctx, displayId, own));
            }

            ActivityOptions options = ActivityOptions.makeBasic();
            options.setLaunchDisplayId(displayId);
            try {
                ctx.startActivity(launch, options.toBundle());
                a.put("launch_outcome", "sent");
            } catch (RuntimeException e) {
                a.put("launch_outcome", "refused");
                a.put("launch_error", describe(e));
                return a;
            }

            // Give the activity a moment to come up, then ask the
            // accessibility service what it can see on that display.
            Thread.sleep(2000);
            a.put("accessibility_windows", windowsOnDisplay(displayId));
            a.put("target_visible_on_virtual_display",
                    targetOnDisplay(displayId));
            return a;
        } catch (RuntimeException e) {
            a.put("created", false);
            a.put("create_error", describe(e));
            return a;
        } finally {
            if (vd != null) {
                try {
                    vd.release();
                } catch (RuntimeException e) {
                    Log.w(TAG, "release failed", e);
                }
            }
            reader.close();
            thread.quitSafely();
        }
    }

    private static JSONArray windowsOnDisplay(int displayId) throws Exception {
        JSONArray arr = new JSONArray();
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (ax == null || Build.VERSION.SDK_INT < 30) {
            return arr.put(ax == null ? "accessibility_service_not_running" : "sdk_below_30");
        }
        List<AccessibilityWindowInfo> windows = ax.getWindowsOnAllDisplays().get(displayId);
        if (windows == null) return arr.put("no_windows_reported");
        for (AccessibilityWindowInfo w : windows) {
            JSONObject o = new JSONObject();
            o.put("type", w.getType());
            if (w.getRoot() != null) {
                String pkg = String.valueOf(w.getRoot().getPackageName());
                // Same rule as every other screen path: protected apps are
                // named as protected, never described.
                if (SensitiveApps.isSensitive(pkg)) {
                    o.put("package", "protected");
                } else {
                    o.put("package", pkg);
                    o.put("title", String.valueOf(w.getTitle()));
                }
            }
            arr.put(o);
        }
        return arr;
    }

    private static boolean targetOnDisplay(int displayId) {
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (ax == null || Build.VERSION.SDK_INT < 30) return false;
        List<AccessibilityWindowInfo> windows = ax.getWindowsOnAllDisplays().get(displayId);
        if (windows == null) return false;
        for (AccessibilityWindowInfo w : windows) {
            if (w.getRoot() != null
                    && TARGET_PACKAGE.equals(String.valueOf(w.getRoot().getPackageName()))) {
                return true;
            }
        }
        return false;
    }

    private static String verdict(JSONArray attempts) {
        boolean anyCreated = false;
        boolean anyLaunched = false;
        boolean anyVisible = false;
        for (int i = 0; i < attempts.length(); i++) {
            JSONObject a = attempts.optJSONObject(i);
            if (a == null) continue;
            anyCreated |= a.optBoolean("created");
            anyLaunched |= "sent".equals(a.optString("launch_outcome"));
            anyVisible |= a.optBoolean("target_visible_on_virtual_display");
        }
        if (anyVisible) return "works: third-party app ran on our virtual display";
        if (anyLaunched) return "launch sent but target not seen on the virtual display";
        if (anyCreated) return "display created but activity launch refused (expected)";
        return "could not create a virtual display at all";
    }

    private static String describe(Throwable e) {
        return e.getClass().getName() + ": " + String.valueOf(e.getMessage());
    }

    private static void persist(Context ctx, JSONObject out) {
        try {
            File file = new File(ctx.getFilesDir(), "vd-spike-result.json");
            try (FileWriter w = new FileWriter(file)) {
                w.write(out.toString(2));
            }
        } catch (Exception e) {
            Log.w(TAG, "could not persist spike result", e);
        }
    }

    /** One-line-per-attempt summary for the settings screen. */
    static String summarize(JSONObject out) {
        StringBuilder sb = new StringBuilder();
        sb.append(out.optString("verdict", "no verdict"));
        JSONArray attempts = out.optJSONArray("attempts");
        if (attempts != null) {
            for (int i = 0; i < attempts.length(); i++) {
                JSONObject a = attempts.optJSONObject(i);
                if (a == null) continue;
                sb.append("\n").append(a.optString("name")).append(": ");
                if (!a.optBoolean("created")) {
                    sb.append("create failed — ").append(a.optString("create_error"));
                } else {
                    sb.append("display ").append(a.optInt("display_id"))
                            .append(", start_allowed=")
                            .append(a.optBoolean("start_allowed_on_display"))
                            .append(", launch=").append(a.optString("launch_outcome"));
                    if (a.has("launch_error")) {
                        sb.append(" — ").append(a.optString("launch_error"));
                    }
                }
            }
        }
        if (out.has("fatal")) sb.append("\nfatal: ").append(out.optString("fatal"));
        return sb.toString();
    }
}
