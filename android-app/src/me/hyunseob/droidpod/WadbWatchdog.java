package me.hyunseob.droidpod;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import org.json.JSONObject;

/**
 * Stage 4 hardening watchdog, run by BridgeService for the life of the
 * process (the settings card only polls while it is on screen).
 *
 * Every few seconds it reads /control/wadb status and applies
 * WadbRecovery's policy:
 * - connected but WRITE_SECURE_SETTINGS missing: ask tsfunnel to grant
 *   it through shell (Mika's approach), unless the person revoked it;
 * - wireless debugging dropped: write adb_wifi_enabled=1 back (verified
 *   by reading it back; MIUI may refuse, which is reported, not hidden),
 *   wait for the port to reappear, and let tsfunnel reconnect and reopen
 *   the background display;
 * - auto-recovery impossible or too slow: one notification with a deep
 *   link straight to the wireless-debugging toggle;
 * - recovered: one notification, and the manual one is cancelled.
 *
 * It also keeps NSD discovery running whenever the feature is on, even
 * if the settings screen was never opened after a process restart.
 *
 * Shizuku (fork.7) changes the deal: once Shizuku has been ready
 * ("engaged"), the person may keep wireless debugging off on purpose,
 * so this watchdog never writes adb_wifi_enabled and never pops the
 * system dialog to recover. While Shizuku is ready there is nothing to
 * recover; when it dies (reboot, stopped) the watchdog sends one
 * notification asking for re-activation and otherwise stays quiet.
 * Only a phone that never engaged Shizuku gets the wireless-debugging
 * recovery above.
 */
final class WadbWatchdog {
    private static final String TAG = "WadbWatchdog";
    static final String SECURE_SETTINGS_PERMISSION =
            "android.permission.WRITE_SECURE_SETTINGS";
    private static final int NOTIF_ID = 3;
    private static final long POLL_MS = 10_000;

    private static volatile boolean started;
    /** Latest human-readable recovery event, shown on the settings card. */
    static volatile String lastEvent = "";
    // Diagnostics persisted so a process kill (MIUI) does not erase the
    // evidence: when the watchdog last polled, whether the shell was
    // connected then, and what its last recovery action did.
    static final String KEY_DIAG = "wadb_diag";
    static final String KEY_DIAG_AT = "wadb_diag_at";
    static final String KEY_WAS_CONNECTED = "wadb_was_connected";
    static final String KEY_DIAG_HISTORY = "wadb_diag_history";

    static void diag(Context app, String what) {
        lastEvent = what;
        SharedPreferences sp = app.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE);
        String stamp = new java.text.SimpleDateFormat("MM-dd HH:mm:ss",
                java.util.Locale.CHINA).format(new java.util.Date());
        String history = sp.getString(KEY_DIAG_HISTORY, "");
        history = (history.isEmpty() ? "" : history + "\n") + stamp + " " + what;
        String[] lines = history.split("\n");
        if (lines.length > 20) {
            history = String.join("\n",
                    java.util.Arrays.copyOfRange(lines, lines.length - 20, lines.length));
        }
        sp.edit().putString(KEY_DIAG, what)
                .putLong(KEY_DIAG_AT, System.currentTimeMillis())
                .putString(KEY_DIAG_HISTORY, history).apply();
        Log.i(TAG, "diag: " + what);
    }

    /** Last watchdog actions with times, oldest first, one per line. */
    static String diagHistory(Context app) {
        return app.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE)
                .getString(KEY_DIAG_HISTORY, "");
    }

    static String diagSummary(Context app) {
        SharedPreferences sp = app.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE);
        long at = sp.getLong(KEY_DIAG_AT, 0);
        String what = sp.getString(KEY_DIAG, "");
        if (at == 0 || what.isEmpty()) return "看门狗诊断：暂无记录（新版装好后开始记录）。";
        return "看门狗诊断 " + new java.text.SimpleDateFormat("MM-dd HH:mm:ss",
                java.util.Locale.CHINA).format(new java.util.Date(at)) + "：" + what;
    }

    private WadbWatchdog() {
    }

    static boolean secureSettingsGranted(Context ctx) {
        return ctx.checkSelfPermission(SECURE_SETTINGS_PERMISSION)
                == PackageManager.PERMISSION_GRANTED;
    }

    static boolean secureSettingsOptOut(Context ctx) {
        return ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE)
                .getBoolean(Prefs.KEY_SECURE_SETTINGS_OPT_OUT, false);
    }

    static void setSecureSettingsOptOut(Context ctx, boolean optOut) {
        ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(Prefs.KEY_SECURE_SETTINGS_OPT_OUT, optOut).apply();
    }

    /** Deep link to the wireless-debugging toggle inside Developer options. */
    static Intent wirelessDebuggingIntent() {
        Intent i = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        i.putExtra(":settings:fragment_args_key", "toggle_adb_wireless");
        Bundle args = new Bundle();
        args.putString(":settings:fragment_args_key", "toggle_adb_wireless");
        i.putExtra(":settings:show_fragment_args", args);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    static synchronized void start(Context ctx) {
        if (started) return;
        started = true;
        Context app = ctx.getApplicationContext();
        Thread t = new Thread(() -> loop(app), "wadb-watchdog");
        t.setDaemon(true);
        t.start();
    }

    private static void loop(Context app) {
        boolean wasConnected = false;
        long dropAt = -1;
        long reenableAt = -1;
        boolean notifiedManual = false;
        boolean grantTriedThisEpisode = false;
        long lastIdleClosedSeq = -1;
        boolean notifiedShizukuInactive = false;
        int reenableAttempts = 0;
        long lastGrantTryAt = 0;
        boolean firstPoll = true;
        while (true) {
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                return;
            }
            JSONObject res;
            try {
                res = ControlClient.controlCall("POST", "/control/wadb",
                        new JSONObject().put("op", "status"), 4000);
            } catch (Exception e) {
                continue; // tsfunnel restarting; next poll retries
            }
            if (res == null || res.optInt("http_status", 0) != 200) continue;
            boolean on = res.optBoolean("on", false);
            boolean paired = res.optBoolean("paired", false);
            String status = res.optString("status", "");
            JSONObject shizuku = res.optJSONObject("shizuku");
            String shizukuState = shizuku == null ? "" : shizuku.optString("state", "");
            boolean shizukuReady = ShizukuState.READY.equals(shizukuState);
            boolean shizukuEngaged = (shizuku != null && shizuku.optBoolean("engaged", false))
                    || ShizukuShell.engaged(app);
            // Shell is up if either backend serves it; a wireless-
            // debugging drop while Shizuku is ready is not a drop.
            boolean connected = "connected".equals(status) || shizukuReady;
            JSONObject bg = res.optJSONObject("bg");
            int bgDisplay = bg == null ? 0 : bg.optInt("display_id", 0);
            String bgPkg = bg == null ? "" : bg.optString("package", "");
            if (bg != null) {
                OverlayBubble.update(app, bg.optBoolean("running", false),
                        bg.optBoolean("recovering", false), bgPkg,
                        bg.optString("started_at", ""));
                maybeScanTakeover(app, bg);
                // tsfunnel restarted on its own: it lost the start
                // parameters, so hand them over again (fork.8).
                BgParams.pushIfNeeded(app, bg);
                // Ondemand idle close: one bg_task_status event per
                // close, through the usual event gate, no notification.
                long idleSeq = bg.optLong("idle_closed_seq", 0L);
                if (lastIdleClosedSeq >= 0 && idleSeq > lastIdleClosedSeq) {
                    Webhooks.dispatchAgentEvent(app, "bg_task_status", 0,
                            bg.optString("idle_closed_package", bgPkg),
                            "idle_timeout: background display closed after 2 minutes "
                                    + "without background operations; it reopens "
                                    + "automatically on the next background operation");
                }
                lastIdleClosedSeq = idleSeq;
            }
            long now = System.currentTimeMillis();

            // Discovery only feeds the fallback backend; while Shizuku
            // serves shell there is no port to track.
            if (on && !shizukuReady && !WadbDiscovery.isRunning()) WadbDiscovery.start(app);
            if (shizukuReady && WadbDiscovery.isRunning()) WadbDiscovery.stop();
            if (!on) {
                wasConnected = false;
                dropAt = -1;
                reenableAt = -1;
                notifiedManual = false;
                notifiedShizukuInactive = false;
                grantTriedThisEpisode = false;
                reenableAttempts = 0;
                cancelNotification(app);
                continue;
            }
            boolean persistedConnected = app.getSharedPreferences(
                    Prefs.PREFS, Context.MODE_PRIVATE).getBoolean(KEY_WAS_CONNECTED, false);
            if (connected != persistedConnected) {
                app.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE).edit()
                        .putBoolean(KEY_WAS_CONNECTED, connected).apply();
            }
            if (firstPoll) {
                firstPoll = false;
                diag(app, "看门狗启动，shell=" + status + "，修改系统设置权限="
                        + (secureSettingsGranted(app) ? "已授予" : "未授予")
                        + "，adb_wifi_enabled=" + wirelessDebuggingSetting(app));
                if (!connected && persistedConnected && on && paired) {
                    // Process was killed while connected and wireless
                    // debugging is now off: the live transition was
                    // missed, so synthesize the drop instead of staying
                    // silent (2026-12-15 field failure).
                    wasConnected = true;
                }
            }
            if (connected && !wasConnected && dropAt >= 0) {
                // Recovered: handled by decide() below via dropAge.
            } else if (!connected && wasConnected) {
                dropAt = now;
                reenableAt = -1;
                reenableAttempts = 0;
                notifiedManual = false;
                Log.w(TAG, "shell connection lost, status=" + status
                        + " shizuku=" + shizukuState);
                diag(app, shizukuEngaged
                        ? "检测到 shell 掉线（Shizuku=" + shizukuState + "，无线调试=" + status
                                + "），不重开无线调试，等 Shizuku 重新激活。"
                        : "检测到无线调试掉线（shell=" + status + "，权限="
                                + (secureSettingsGranted(app) ? "已授予" : "未授予")
                                + "，adb_wifi_enabled=" + wirelessDebuggingSetting(app) + "）");
                Webhooks.dispatchAgentEvent(app, "bg_display_dropped", bgDisplay, bgPkg,
                        shizukuEngaged
                                ? "shell dropped (Shizuku " + shizukuState
                                        + "); waiting for Shizuku re-activation"
                                : "wireless debugging dropped; auto-reenable in progress");
            }
            wasConnected = connected;

            if (shizukuReady) {
                // Shizuku serves shell: no adb_wifi_enabled writes, no
                // recovery dialogs, no grant chasing. End any drop
                // episode quietly; tsfunnel reopens the display itself.
                if (dropAt >= 0) {
                    diag(app, "Shizuku 就绪，后台屏幕走 Shizuku，不再重开无线调试。");
                    Webhooks.dispatchAgentEvent(app, "bg_display_recovered",
                            bgDisplay, bgPkg, "Shizuku ready; reopening");
                }
                dropAt = -1;
                reenableAt = -1;
                reenableAttempts = 0;
                notifiedManual = false;
                notifiedShizukuInactive = false;
                grantTriedThisEpisode = false;
                continue;
            }
            if (ShizukuState.suppressWadbRecovery(shizukuEngaged, shizukuState)) {
                // Engaged but not ready (reboot, Shizuku stopped, or
                // authorization revoked): never write adb_wifi_enabled
                // or cycle the system dialog. One notification per drop
                // episode asking for re-activation, then silence.
                boolean bgRecovering = bg != null && bg.optBoolean("recovering", false);
                if ((dropAt >= 0 || bgRecovering) && !notifiedShizukuInactive) {
                    notifiedShizukuInactive = true;
                    diag(app, "Shizuku 未就绪（" + shizukuState
                            + "），已通知重新激活；不自动重开无线调试。");
                    notifyShizukuInactive(app);
                    Webhooks.dispatchAgentEvent(app, "bg_display_recovery_failed",
                            bgDisplay, bgPkg,
                            "Shizuku is " + shizukuState
                                    + "; ask the user to re-activate Shizuku");
                }
                continue;
            }

            boolean granted = secureSettingsGranted(app);
            WadbRecovery.Action action = WadbRecovery.decide(
                    on, paired, connected, granted, secureSettingsOptOut(app),
                    dropAt < 0 ? -1 : now - dropAt,
                    reenableAt < 0 ? -1 : now - reenableAt,
                    notifiedManual, reenableAttempts);
            if (connected && dropAt >= 0
                    && action != WadbRecovery.Action.NOTIFY_RECOVERED) {
                // Short flap healed itself: end the episode silently,
                // no notification, no dialog (fork.5 anti-popup).
                diag(app, "无线调试短暂闪断后自行恢复（"
                        + ((now - dropAt) / 1000) + " 秒），未弹窗未通知。");
                dropAt = -1;
                reenableAt = -1;
                reenableAttempts = 0;
                notifiedManual = false;
            }
            switch (action) {
                case GRANT:
                    // Retry with spacing: one failed pm grant must not
                    // disable auto-recovery for the life of the process.
                    if (now - lastGrantTryAt >= 10 * 60_000) {
                        lastGrantTryAt = now;
                        grantTriedThisEpisode = true;
                        requestGrant(app, true);
                    }
                    break;
                case REENABLE:
                    reenableAt = now;
                    reenableAttempts++;
                    // Plain write first; the 0->1 cycle (which forces a
                    // system dialog) only on the 3rd attempt, when the
                    // port has been missing for ~20 minutes.
                    if (reenableWirelessDebugging(app, reenableAttempts >= 3)) {
                        diag(app, "第 " + reenableAttempts + " 次写入 adb_wifi_enabled=1"
                                + (reenableAttempts >= 3 ? "（含 0→1 循环）" : "")
                                + " 并读回确认，等待端口恢复；失败将退避重试、最多 "
                                + WadbRecovery.MAX_REENABLE_ATTEMPTS + " 次后静默等待。");
                    } else {
                        diag(app, "自动重开失败：写入 adb_wifi_enabled 被拒或读回不是 1"
                                + "（权限=" + (secureSettingsGranted(app) ? "已授予" : "未授予")
                                + "，读回=" + wirelessDebuggingSetting(app)
                                + "），请手动打开无线调试。");
                        if (dropAt >= 0 && !notifiedManual) {
                            notifiedManual = true;
                            notifyManual(app);
                            Webhooks.dispatchAgentEvent(app,
                                    "bg_display_recovery_failed", bgDisplay, bgPkg,
                                    "auto-reenable refused by system; manual action needed");
                        }
                    }
                    break;
                case NOTIFY_MANUAL:
                    notifiedManual = true;
                    diag(app, "自动恢复超时（shell=" + status + "，adb_wifi_enabled="
                            + wirelessDebuggingSetting(app) + "），已通知手动打开。");
                    notifyManual(app);
                    Webhooks.dispatchAgentEvent(app, "bg_display_recovery_failed",
                            bgDisplay, bgPkg, "auto-recovery timed out; manual action needed");
                    break;
                case NOTIFY_RECOVERED:
                    dropAt = -1;
                    reenableAt = -1;
                    reenableAttempts = 0;
                    notifiedManual = false;
                    grantTriedThisEpisode = false;
                    diag(app, "无线调试已恢复连接，后台屏幕自动重开中。");
                    notifyRecovered(app);
                    Webhooks.dispatchAgentEvent(app, "bg_display_recovered",
                            bgDisplay, bgPkg, "wireless debugging reconnected; reopening");
                    break;
                default:
                    break;
            }
            if (connected) grantTriedThisEpisode = grantTriedThisEpisode && !granted;
        }
    }

    /** Asks tsfunnel to pm grant/revoke WRITE_SECURE_SETTINGS via shell. */
    static boolean requestGrant(Context app, boolean grant) {
        try {
            JSONObject res = ControlClient.controlCall("POST", "/control/wadb",
                    new JSONObject().put("op", grant
                            ? "grant_secure_settings" : "revoke_secure_settings"), 15000);
            boolean ok = res != null && res.optInt("http_status", 0) == 200
                    && res.optBoolean("ok", false);
            boolean held = secureSettingsGranted(app);
            if (grant) {
                diag(app, ok && held
                        ? "已通过 shell 授予「修改系统设置」权限，无线调试被关时可自动重开。"
                        : "授予「修改系统设置」权限失败："
                                + (res == null ? "本机服务未响应" : res.optString("error", "未知错误"))
                                + "。无线调试被关时需要手动重开。");
            } else {
                diag(app, ok && !held
                        ? "已撤销「修改系统设置」权限，无线调试被关时需手动重开。"
                        : "撤销权限失败："
                                + (res == null ? "本机服务未响应" : res.optString("error", "未知错误")));
            }
            Log.i(TAG, "secure settings grant=" + grant + " ok=" + ok + " held=" + held);
            return ok && held == grant;
        } catch (Exception e) {
            diag(app, (grant ? "授予" : "撤销") + "「修改系统设置」权限失败：连不上本机服务。");
            return false;
        }
    }

    /**
     * Writes adb_wifi_enabled=1 and reads it back. Returns false when the
     * write is refused (no permission, or MIUI intercepting it) so the
     * caller can tell the person instead of pretending recovery.
     */
    static boolean reenableWirelessDebugging(Context app, boolean cycle) {
        try {
            if (cycle && wirelessDebuggingSetting(app) == 1) {
                // Setting says on but no port: cycle it so the system
                // observer re-triggers adbd wifi instead of no-op.
                Settings.Global.putInt(app.getContentResolver(), "adb_wifi_enabled", 0);
                try { Thread.sleep(1500); } catch (InterruptedException ignored) { }
            }
            boolean wrote = Settings.Global.putInt(
                    app.getContentResolver(), "adb_wifi_enabled", 1);
            int readBack = Settings.Global.getInt(
                    app.getContentResolver(), "adb_wifi_enabled", 0);
            Log.i(TAG, "adb_wifi_enabled write=" + wrote + " readback=" + readBack);
            return wrote && readBack == 1;
        } catch (SecurityException e) {
            Log.w(TAG, "adb_wifi_enabled write refused: " + e.getMessage());
            return false;
        }
    }

    static int wirelessDebuggingSetting(Context app) {
        try {
            return Settings.Global.getInt(app.getContentResolver(), "adb_wifi_enabled", 0);
        } catch (Exception e) {
            return -1;
        }
    }

    // Take-over detection (stage 6): every ~30 s while the background
    // display runs, scan its accessibility texts for login / captcha /
    // payment keywords and emit one agent event per app+category per
    // 10 minutes. Only the category leaves the phone, never the text.
    private static long lastTakeoverScanAt;
    private static String lastTakeoverKey = "";
    private static long lastTakeoverEventAt;
    private static final String[][] TAKEOVER_KEYWORDS = {
        {"login", "登录", "登陆", "sign in", "log in"},
        {"captcha", "验证码", "滑块", "captcha", "人机验证"},
        {"payment", "支付", "付款", "pay now", "checkout"},
        {"password", "密码", "password"},
    };

    private static void maybeScanTakeover(Context app, JSONObject bg) {
        if (!bg.optBoolean("running", false)) return;
        if (!Webhooks.agentEventsEnabled(app)) return;
        long now = System.currentTimeMillis();
        if (now - lastTakeoverScanAt < 30_000) return;
        lastTakeoverScanAt = now;
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (ax == null) return;
        try {
            JSONObject tree = ax.getTree(new JSONObject()
                    .put("display_id", bg.optInt("display_id", 0)));
            StringBuilder texts = new StringBuilder();
            collectTexts(tree.optJSONObject("screen"), texts);
            String hay = texts.toString().toLowerCase();
            for (String[] group : TAKEOVER_KEYWORDS) {
                for (int i = 1; i < group.length; i++) {
                    if (hay.contains(group[i])) {
                        String pkg = bg.optString("package", "");
                        String key = pkg + "|" + group[0];
                        if (!key.equals(lastTakeoverKey)
                                || now - lastTakeoverEventAt > 10 * 60_000) {
                            lastTakeoverKey = key;
                            lastTakeoverEventAt = now;
                            Webhooks.dispatchAgentEvent(app, "bg_takeover_needed",
                                    bg.optInt("display_id", 0), pkg,
                                    "background app shows a " + group[0]
                                            + " screen; human take-over may be needed");
                        }
                        return;
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "takeover scan: " + e.getClass().getSimpleName());
        }
    }

    private static void collectTexts(JSONObject node, StringBuilder out) {
        if (node == null || out.length() > 20000) return;
        String text = node.optString("text", "");
        if (!text.isEmpty()) out.append(text).append('\n');
        String desc = node.optString("desc", "");
        if (!desc.isEmpty()) out.append(desc).append('\n');
        org.json.JSONArray children = node.optJSONArray("children");
        if (children != null) {
            for (int i = 0; i < children.length(); i++) {
                collectTexts(children.optJSONObject(i), out);
            }
        }
        org.json.JSONArray nodes = node.optJSONArray("nodes");
        if (nodes != null) {
            for (int i = 0; i < nodes.length(); i++) {
                collectTexts(nodes.optJSONObject(i), out);
            }
        }
    }

    /** One-shot: Shizuku needs re-activation (after a reboot, say). */
    private static void notifyShizukuInactive(Context app) {
        Intent launch = app.getPackageManager()
                .getLaunchIntentForPackage(ShizukuShell.SHIZUKU_PACKAGE);
        if (launch == null) {
            launch = new Intent(app, MainActivity.class);
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent open = PendingIntent.getActivity(app, 33, launch,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        notify(app, "后台屏幕已断开", 4 * 60 * 60 * 1000L,
                "Shizuku 未激活。点这里打开 Shizuku，用无线调试重新激活一次，"
                        + "后台屏幕会自己恢复，授权不用重给。", open);
    }

    private static void notifyManual(Context app) {
        PendingIntent open = PendingIntent.getActivity(app, 31,
                wirelessDebuggingIntent(),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        notify(app, "后台屏幕已断开", 4 * 60 * 60 * 1000L,
                "无线调试已关闭，自动恢复未成功。点这里打开无线调试，"
                        + "后台屏幕会自己恢复，不用重新配对。", open);
    }

    private static void notifyRecovered(Context app) {
        Intent main = new Intent(app, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent open = PendingIntent.getActivity(app, 32, main,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        notify(app, "后台屏幕已恢复", 15 * 60 * 1000L,
                "无线调试已重新连接，后台屏幕自动重开。", open);
    }

    private static void notify(Context app, String title, long timeoutMs, String body, PendingIntent open) {
        try {
            NotificationManager nm = (NotificationManager)
                    app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(app, BridgeService.ALERT_CHANNEL_ID)
                    : new Notification.Builder(app);
            Notification n = b.setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    // Same id for drop/recover: they replace, never stack;
                    // recovered expires in 15 min, manual-action in 4 h.
                    .setTimeoutAfter(timeoutMs)
                    .build();
            nm.notify(NOTIF_ID, n);
        } catch (RuntimeException e) {
            Log.w(TAG, "notify failed: " + e.getClass().getSimpleName());
        }
    }

    private static void cancelNotification(Context app) {
        try {
            NotificationManager nm = (NotificationManager)
                    app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (RuntimeException ignored) {
        }
    }
}
