package me.hyunseob.droidpod;

import android.Manifest;
import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import org.json.JSONArray;
import org.json.JSONObject;

/** Runs the actions tsfunnel asks for over the local RPC link, one input at a time. */
final class RpcDispatcher {
    private static final String TAG = "DroidPod";
    private final Context ctx;

    RpcDispatcher(Context ctx) {
        this.ctx = ctx;
    }

    /** Where the RPC handler puts the calling client's id among an action's parameters. */
    static final String PARAM_CALLER_ID = "_caller_id";
    private static final Set<String> MUTATING = new HashSet<>(Arrays.asList(
            "click", "type", "scroll", "global_action", "open_app", "open_url", "reply_notification"));
    private static final Set<String> OVERLAY_ACTIONS = new HashSet<>(Arrays.asList(
            "get_tree", "screenshot", "wait", "click", "type", "scroll", "global_action", "open_app", "open_url"));

    /** Actions that capture or touch whatever is on screen right now. */
    private static final Set<String> SCREEN_INPUTS = new HashSet<>(Arrays.asList(
            "screenshot", "click", "type", "scroll"));
    private static final Set<String> BLOCKED_SCHEMES = new HashSet<>(Arrays.asList(
            "intent", "android-app", "file", "content", "javascript", "data", "about", "blob"));
    private static final int JOURNAL_SIZE = 20;

    /**
     * One input at a time. A second caller is turned away at once instead of
     * queueing, because two agents driving the same screen would each act on a
     * tree the other has already changed.
     */
    private static final ReentrantLock inputLock = new ReentrantLock();
    private static volatile String busyWith = "";

    private static final class JournalEntry {
        String tool;
        long ts;
        String outcome = "in_flight";
        String summary;
        String errorCode;
        long tookMs = -1;
    }

    /** The last few inputs, so a client that got "unknown" can see what really happened. */
    private static final ArrayDeque<JournalEntry> journal = new ArrayDeque<>();

    /**
     * Runs one RPC and always answers with a result object: failures are
     * structured (outcome / error_code) rather than thrown, so the MCP client
     * can tell "nothing happened" from "something may have happened".
     */
    JSONObject dispatch(String action, JSONObject p, long deadline, String callerName, long leaseTtlMs) {
        // tsfunnel already refuses everything while paused; this holds even if
        // the two ever disagree. Only the consent page's code lookup passes,
        // and tsfunnel does not approve anything while paused either.
        // shizuku_status is read-only state and shizuku_stop only tears
        // shell down; both stay available while paused so the settings
        // card and Revoke All keep working. Running shell commands,
        // streams and copies are refused while paused, like every input.
        if (Prefs.isPaused(ctx) && !"pairing_code".equals(action)
                && !"shizuku_status".equals(action) && !"shizuku_stop".equals(action)) {
            return BridgeException.guarded("paused", "DroidPod is paused on the phone.").toJson(true);
        }
        // The control indicator and cursor live on the main display;
        // background-display actions do not show or move them.
        boolean showOverlay = OVERLAY_ACTIONS.contains(action)
                && PhoneAccessibilityService.displayId(p) == 0;
        PhoneAccessibilityService ax = showOverlay ? PhoneAccessibilityService.instance : null;
        if (!MUTATING.contains(action)) {
            boolean overlayStarted = startOverlay(ax, callerName, action);
            JSONObject result;
            try {
                result = dispatchInner(action, p, deadline);
            } catch (BridgeException e) {
                result = failure(e, p, false);
            } catch (Throwable t) {
                Log.e(TAG, "RPC " + action + " failed", t);
                result = BridgeException.failed("internal_error", String.valueOf(t)).toJson(false);
            }
            if (overlayStarted) finishOverlay(ax, result, leaseTtlMs);
            return result;
        }

        if (!inputLock.tryLock()) {
            return BridgeException.notSent("busy",
                    "Another input (phone_" + busyWith + ") is still running on the phone.").toJson(true);
        }
        JournalEntry entry = journalBegin(action, p);
        JSONObject result;
        boolean overlayStarted = false;
        try {
            busyWith = action;
            overlayStarted = startOverlay(ax, callerName, action);
            try {
                result = dispatchInner(action, p, deadline);
            } catch (BridgeException e) {
                result = failure(e, p, true);
            } catch (Throwable t) {
                // An unexpected failure mid-action says nothing about delivery.
                Log.e(TAG, "RPC " + action + " failed", t);
                result = BridgeException.unknown("internal_error", String.valueOf(t)).toJson(true);
            }
        } finally {
            busyWith = "";
            inputLock.unlock();
        }
        if (overlayStarted) finishOverlay(ax, result, leaseTtlMs);
        journalEnd(entry, result);
        return result;
    }

    /**
     * Shows the control indicator for an action, unless a protected app is on
     * screen. In that case an indicator still up from an earlier action comes
     * down at once rather than lingering over the protected app until its
     * lease runs out.
     */
    private static boolean startOverlay(PhoneAccessibilityService ax, String callerName, String action) {
        if (ax == null) return false;
        if (ax.sensitiveOnScreen() != null) {
            ax.hideOverlay();
            return false;
        }
        ax.overlayActionStart(callerName, action);
        return true;
    }

    private void finishOverlay(PhoneAccessibilityService ax, JSONObject result, long leaseTtlMs) {
        String code = result != null ? result.optString("error_code", "") : "";
        if ("blocked_app".equals(code) || "paused".equals(code) || ax.sensitiveOnScreen() != null) {
            ax.hideOverlay();
            return;
        }
        ax.overlayActionEnd(leaseTtlMs);
    }

    private JSONObject failure(BridgeException e, JSONObject p, boolean mutating) {
        JSONObject out = e.toJson(mutating);
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (!p.optBoolean("return_tree", true)) {
            out.remove("screen");
        } else if (e.attachScreen && ax != null && !out.has("screen")) {
            try {
                out.put("screen", ax.captureAfterFailure(p));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static JournalEntry journalBegin(String action, JSONObject p) {
        JournalEntry e = new JournalEntry();
        e.tool = "phone_" + action;
        e.ts = System.currentTimeMillis();
        e.summary = summarize(action, p);
        synchronized (journal) {
            journal.addLast(e);
            while (journal.size() > JOURNAL_SIZE) journal.removeFirst();
        }
        return e;
    }

    private static void journalEnd(JournalEntry e, JSONObject result) {
        synchronized (journal) {
            e.outcome = result.optString("outcome", BridgeException.UNKNOWN);
            e.errorCode = result.has("error_code") ? result.optString("error_code") : null;
            e.tookMs = System.currentTimeMillis() - e.ts;
            String pkg = result.optString("package", "");
            if (!pkg.isEmpty() && !e.summary.contains(pkg)) e.summary += " -> " + pkg;
        }
    }

    private static JSONArray journalJson() throws Exception {
        JSONArray arr = new JSONArray();
        synchronized (journal) {
            for (JournalEntry e : journal) {
                JSONObject o = new JSONObject();
                o.put("tool", e.tool);
                o.put("ts", e.ts);
                o.put("outcome", e.outcome);
                o.put("summary", e.summary);
                if (e.errorCode != null) o.put("error_code", e.errorCode);
                if (e.tookMs >= 0) o.put("took_ms", e.tookMs);
                arr.put(o);
            }
        }
        return arr;
    }

    /** Clear the step journal (user terminated the task from the capsule). */
    static void clearJournal() {
        synchronized (journal) {
            journal.clear();
        }
    }

    /** Latest journal entry as one short line, for the floating capsule; "" when none. */
    static String lastActionLine() {
        synchronized (journal) {
            JournalEntry e = journal.peekLast();
            if (e == null) return "";
            String line = e.tool.replace("phone_", "") + " " + e.summary;
            if (!"sent".equals(e.outcome) && !"in_flight".equals(e.outcome)) {
                line += " (" + e.outcome + ")";
            }
            return line;
        }
    }

    /** Journal as step lines for the floating card, oldest first, latest last. */
    static java.util.List<String> stepLines() {
        java.util.List<String> out = new java.util.ArrayList<>();
        synchronized (journal) {
            for (JournalEntry e : journal) {
                String time = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                        .format(new java.util.Date(e.ts));
                String mark = "in_flight".equals(e.outcome) ? "…"
                        : "sent".equals(e.outcome) ? "✓" : "✗ " + e.outcome;
                out.add(time + " " + e.tool.replace("phone_", "") + " " + e.summary + " " + mark);
            }
        }
        return out;
    }

    private static String shorten(String s) {
        return s.length() > 40 ? s.substring(0, 40) + "…" : s;
    }

    /** What the input was, without its payload: typed text and reply bodies stay out of the journal. */
    private static String summarize(String action, JSONObject p) {
        switch (action) {
            case "click": {
                String how;
                if (p.has("node_id")) how = "node_id=" + p.optInt("node_id");
                else if (p.has("text")) how = "text=\"" + shorten(p.optString("text")) + "\"";
                else if (p.has("res_id")) how = "res_id=" + p.optString("res_id");
                else how = "(" + p.optInt("x") + "," + p.optInt("y") + ")";
                if (p.has("text") && p.has("res_id")) how += " res_id=" + p.optString("res_id");
                return (p.optBoolean("long_click") ? "long-click " : "click ") + how;
            }
            case "type": {
                String s = p.has("text") && !p.isNull("text")
                        ? (p.optBoolean("append") ? "append " : "set ") + p.optString("text").length() + " chars"
                        : "no text";
                if (p.has("node_id")) s += " node_id=" + p.optInt("node_id");
                if (p.optBoolean("submit")) s += " +submit";
                return s;
            }
            case "scroll":
                if (p.has("x1")) {
                    return "swipe (" + p.optInt("x1") + "," + p.optInt("y1") + ")->("
                            + p.optInt("x2") + "," + p.optInt("y2") + ")";
                }
                return p.optString("direction", "down")
                        + (p.has("until_text") ? " until \"" + shorten(p.optString("until_text")) + "\"" : "");
            case "global_action":
                return p.optString("action");
            case "open_app":
                return p.optString("app");
            case "open_url": {
                Uri u = Uri.parse(p.optString("url"));
                return String.valueOf(u.getScheme()) + "://" + (u.getHost() == null ? "" : u.getHost());
            }
            case "reply_notification":
                return p.optString("message").length() + " chars"
                        + (p.has("operation_id") ? " op=" + shorten(p.optString("operation_id")) : "");
            default:
                return action;
        }
    }

    private JSONObject dispatchInner(String action, JSONObject p, long deadline) throws Exception {
        // Only tsfunnel's consent handler asks for this; it is not an MCP tool.
        if ("pairing_code".equals(action)) {
            return new JSONObject().put("code", Prefs.getPairingCode(ctx));
        }

        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;

        if ("status".equals(action)) {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
            BridgeService.refreshPowerAndDataState(ctx);
            boolean accessibilityEnabled = ax != null;
            boolean notifListenerEnabled = NotificationBridgeService.instance != null;
            boolean batteryOptIgnored = pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
            boolean postNotifsGranted = postNotificationsGranted();

            BridgeState st = BridgeState.get();
            JSONObject out = new JSONObject();
            out.put("standalone_on_phone", true);
            out.put("funnel_ready", st.funnelReady);
            out.put("tailscale_online", st.tsOnline);
            out.put("tailscale_key_expired", st.tsKeyExpired);
            if (st.tsKeyExpiryAt > 0L) out.put("tailscale_key_expiry_at", st.tsKeyExpiryAt);
            if (st.tsKeyExpiringSoon) out.put("tailscale_key_expiring_soon", true);
            out.put("network_mode", Prefs.networkMode(ctx));
            out.put("mcp_url", st.mcpUrl);
            out.put("accessibility_enabled", accessibilityEnabled);
            out.put("notification_listener_enabled", notifListenerEnabled);
            out.put("battery_optimization_ignored", batteryOptIgnored);
            out.put("power_save_mode", st.powerSaveMode);
            out.put("background_data_restricted", st.backgroundDataRestricted);
            out.put("post_notifications_granted", postNotifsGranted);
            out.put("screen_on", pm != null && pm.isInteractive());
            out.put("is_locked", km != null && km.isKeyguardLocked());
            // Fork: humanize level + auto-unlock state (never the PIN).
            out.put("humanize_level", Humanize.levelName(Humanize.level(ctx)));
            JSONObject autoUnlock = new JSONObject();
            autoUnlock.put("enabled", UnlockStore.enabled(ctx));
            autoUnlock.put("failures", UnlockStore.failures(ctx));
            out.put("auto_unlock", autoUnlock);
            // Fork: wireless-debugging recovery diagnostics, so the agent
            // can see grant state and the watchdog's last action instead
            // of guessing why auto-recovery did or did not fire.
            JSONObject wadbDiag = new JSONObject();
            wadbDiag.put("secure_settings_granted", WadbWatchdog.secureSettingsGranted(ctx));
            wadbDiag.put("adb_wifi_enabled", WadbWatchdog.wirelessDebuggingSetting(ctx));
            wadbDiag.put("last_watchdog_event", WadbWatchdog.diagSummary(ctx));
            wadbDiag.put("watchdog_history", WadbWatchdog.diagHistory(ctx));
            out.put("wadb_recovery", wadbDiag);
            String fg = ax != null ? ax.foregroundPackage() : PhoneAccessibilityService.lastPackage;
            int rate = Humanize.actionsLastMinute(fg);
            if (rate > Humanize.RATE_SOFT_LIMIT) {
                out.put("rate_guard", "slowing actions in " + fg + " (" + rate
                        + " actions in the last minute); input is being paced to look human");
            }
            if (ax != null) {
                ax.fillStatus(out);
            } else {
                out.put("foreground_package", PhoneAccessibilityService.lastPackage);
            }
            boolean guard = Prefs.sensitiveGuardEnabled(ctx);
            out.put("sensitive_guard", guard);
            // Says only that a protected app is up, never what it shows.
            out.put("sensitive_app_active", ax != null
                    ? ax.sensitiveOnScreen() != null
                    : guard && SensitiveApps.isSensitive(PhoneAccessibilityService.lastPackage));
            if (inputLock.isLocked()) out.put("busy_with", "phone_" + busyWith);

            JSONArray issues = collectStatusIssues(
                    accessibilityEnabled, notifListenerEnabled, batteryOptIgnored, postNotifsGranted);
            if (issues.length() > 0) out.put("issues", issues);

            out.put("last_actions", journalJson());
            // Messages typed in the floating capsule for the agent.
            // Reading status does not mark them read; the agent acks
            // with phone_ack_messages once it has acted on them.
            out.put("user_messages", UserMessages.unreadJson(ctx));
            out.put("model", Build.MODEL);
            out.put("android", Build.VERSION.RELEASE);
            out.put("sdk", Build.VERSION.SDK_INT);
            return out;
        }

        if ("ack_messages".equals(action)) {
            JSONArray ids = p.optJSONArray("ids");
            int acked = UserMessages.ack(ctx, ids);
            return new JSONObject().put("acked", acked)
                    .put("user_messages", UserMessages.unreadJson(ctx));
        }

        if ("list_apps".equals(action)) {
            return listApps(p.optString("query", ""));
        }

        if ("open_app".equals(action)) {
            return openApp(p);
        }

        // Internal: tsfunnel resolves the package, then starts it on the
        // background display through scrcpy. Not an MCP tool.
        if ("resolve_app".equals(action)) {
            String appQuery = p.optString("app", "");
            if (appQuery.trim().isEmpty()) {
                throw BridgeException.notSent("invalid_args", "app is required.");
            }
            boolean guard = Prefs.sensitiveGuardEnabled(ctx);
            if (guard && SensitiveApps.isSensitive(appQuery.trim())) {
                throw BridgeException.blockedApp(appQuery.trim());
            }
            String targetPkg = resolveApp(appQuery);
            if (guard && SensitiveApps.isSensitive(targetPkg)) {
                throw BridgeException.blockedApp(targetPkg);
            }
            return new JSONObject().put("package", targetPkg);
        }

        // Spike only (virtual-display-spike branch); not an MCP tool yet.
        // The Go side does not forward this action, so today it is reachable
        // only from the settings screen button.
        if ("vd_spike".equals(action)) {
            return VirtualDisplaySpike.run(ctx);
        }

        // Shizuku shell backend (fork.7), internal: tsfunnel's shell
        // backend selection calls these; they are not MCP tools. When
        // Shizuku is not ready they fail with shizuku_<state> so tsfunnel
        // falls back to wireless debugging.
        if ("shizuku_status".equals(action)) {
            return ShizukuShell.statusJson(ctx);
        }
        if ("shizuku_shell".equals(action)) {
            String cmd = p.optString("cmd", "");
            if (cmd.isEmpty()) {
                throw BridgeException.notSent("invalid_args", "cmd is required.");
            }
            ShizukuShell.RunResult r = ShizukuShell.run(ctx, cmd);
            return new JSONObject().put("exit", r.exit).put("output", r.output);
        }
        if ("shizuku_stream".equals(action)) {
            String kind = p.optString("kind", "");
            String arg = p.optString("arg", "");
            if (arg.isEmpty()) {
                throw BridgeException.notSent("invalid_args", "arg is required.");
            }
            int port;
            if ("exec".equals(kind)) {
                port = ShizukuShell.openExec(ctx, arg);
            } else if ("abstract".equals(kind)) {
                port = ShizukuShell.openAbstract(ctx, arg);
            } else {
                throw BridgeException.notSent("invalid_args",
                        "kind must be \"exec\" or \"abstract\".");
            }
            return new JSONObject().put("port", port);
        }
        if ("shizuku_copy".equals(action)) {
            String src = p.optString("src", "");
            String dst = p.optString("dst", "");
            if (src.isEmpty() || dst.isEmpty()) {
                throw BridgeException.notSent("invalid_args", "src and dst are required.");
            }
            long bytes = ShizukuShell.copy(ctx, src, dst);
            return new JSONObject().put("bytes", bytes);
        }
        if ("shizuku_stop".equals(action)) {
            ShizukuShell.stopService(ctx);
            return new JSONObject().put("stopped", true);
        }

        if ("open_url".equals(action)) {
            return openUrl(p);
        }

        if ("get_notifications".equals(action) || "reply_notification".equals(action)) {
            boolean reply = "reply_notification".equals(action);
            NotificationBridgeService ns = NotificationBridgeService.instance;
            if (ns == null) {
                String msg = "Notification access is not enabled for DroidPod on the phone.";
                throw reply ? BridgeException.notSent("notification_listener_disabled", msg)
                        : BridgeException.failed("notification_listener_disabled", msg);
            }
            if (reply) return ns.reply(p, p.optString(PARAM_CALLER_ID, ""));
            return ns.getNotifications(
                    p.optString("package_filter", ""),
                    p.optInt("limit", 30),
                    p.optBoolean("only_replyable", false));
        }

        if (ax == null) {
            throw BridgeException.notSent("accessibility_disabled",
                    "The DroidPod accessibility service is not enabled on the phone.");
        }

        // Reading the tree of DroidPod's own screen is allowed (the pairing code
        // is redacted); capturing its pixels or operating it is not.
        boolean readsTree = "get_tree".equals(action) || "wait".equals(action);
        int displayId = PhoneAccessibilityService.displayId(p);
        if (readsTree || SCREEN_INPUTS.contains(action)) {
            ax.guardScreen(!readsTree, displayId);
        }
        // Fork.10 main-screen interference guard: every background screen
        // action re-validates display ownership and refuses to fight the
        // user for an app open on the main screen. Launch grace may see
        // an empty display while the app lands.
        if (displayId != 0 && (readsTree || SCREEN_INPUTS.contains(action)
                || "screenshot".equals(action))) {
            ax.guardBackgroundUse(displayId, p.optBoolean("_launch_grace", false));
        }

        if ("get_tree".equals(action)) {
            return ax.getTree(p);
        }
        if ("screenshot".equals(action)) {
            ax.guardPixels(displayId);
            return ax.takeScreenshotBase64(p.optInt("max_width", 720), p.optInt("quality", 70), displayId,
                    p.optString("format", "jpeg"));
        }
        if ("wait".equals(action)) {
            return ax.waitFor(p, deadline);
        }
        if ("click".equals(action)) {
            return ax.click(p);
        }
        if ("type".equals(action)) {
            return ax.typeText(p);
        }
        if ("scroll".equals(action)) {
            return ax.scroll(p, deadline);
        }
        if ("global_action".equals(action)) {
            return ax.performGlobal(p);
        }

        throw BridgeException.notSent("unknown_action", "Unknown action: " + action);
    }

    // Launchable-app list cache (stage 4): queryIntentActivities plus a
    // loadLabel per app took ~5 s per phone_list_apps call on MIUI.
    // Labels change only on install/uninstall/locale change; a 10-minute
    // TTL bounds staleness, and a resolve miss forces one refresh.
    private static final long APP_CACHE_TTL_MS = 10 * 60_000;
    private static volatile List<String[]> appCache; // [label, package]
    private static volatile long appCacheAt;

    private List<String[]> launchableApps(boolean forceRefresh) {
        List<String[]> cached = appCache;
        if (!forceRefresh && cached != null
                && SystemClock.elapsedRealtime() - appCacheAt < APP_CACHE_TTL_MS) {
            return cached;
        }
        PackageManager pm = ctx.getPackageManager();
        Intent mainIntent = new Intent(Intent.ACTION_MAIN, null);
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        Map<String, String> byPkg = new LinkedHashMap<>();
        for (ResolveInfo ri : pm.queryIntentActivities(mainIntent, 0)) {
            byPkg.put(ri.activityInfo.packageName, ri.loadLabel(pm).toString());
        }
        List<String[]> out = new java.util.ArrayList<>();
        for (Map.Entry<String, String> e : byPkg.entrySet()) {
            out.add(new String[] {e.getValue(), e.getKey()});
        }
        appCache = out;
        appCacheAt = SystemClock.elapsedRealtime();
        return out;
    }

    // Common name aliases (stage 4): what people/agents call an app vs
    // the label MIUI actually shows. Alias -> label to match exactly.
    private static final Map<String, String> APP_ALIASES = new LinkedHashMap<>();
    static {
        APP_ALIASES.put("备忘录", "笔记");
        APP_ALIASES.put("记事本", "笔记");
        APP_ALIASES.put("notes", "笔记");
        APP_ALIASES.put("图库", "相册");
        APP_ALIASES.put("照片", "相册");
        APP_ALIASES.put("gallery", "相册");
        APP_ALIASES.put("文件", "文件管理");
        APP_ALIASES.put("files", "文件管理");
        APP_ALIASES.put("闹钟", "时钟");
        APP_ALIASES.put("clock", "时钟");
        APP_ALIASES.put("calculator", "计算器");
        APP_ALIASES.put("settings", "设置");
        APP_ALIASES.put("camera", "相机");
        APP_ALIASES.put("浏览器", "浏览器");
        APP_ALIASES.put("browser", "浏览器");
    }

    private JSONObject listApps(String query) throws Exception {
        String q = query == null ? "" : query.trim().toLowerCase();
        String alias = APP_ALIASES.get(q);
        JSONArray arr = new JSONArray();
        for (String[] app : launchableApps(false)) {
            String label = app[0];
            String pkg = app[1];
            if (!q.isEmpty() && !label.toLowerCase().contains(q)
                    && !pkg.toLowerCase().contains(q)
                    && (alias == null || !label.equals(alias))) {
                continue;
            }
            JSONObject item = new JSONObject();
            item.put("name", label);
            item.put("package", pkg);
            arr.put(item);
        }
        JSONObject out = new JSONObject();
        out.put("count", arr.length());
        out.put("apps", arr);
        return out;
    }

    /** Launching into a dark or locked screen does nothing an agent could use. */
    private void requireUsableScreen() throws BridgeException {
        if (!PhoneAccessibilityService.wakeScreen(ctx)) {
            throw BridgeException.notSent("wake_failed",
                    "The screen is off and this device does not let a background service wake it.");
        }
        KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isKeyguardLocked()) {
            throw BridgeException.notSent("device_locked", "The phone is locked.");
        }
    }

    /** Resolves a package name or display name to one launchable package, never guessing between several. */
    private String resolveApp(String appQuery) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        String query = appQuery.trim();
        if (pm.getLaunchIntentForPackage(query) != null) return query;

        String q = query.toLowerCase();
        String alias = APP_ALIASES.get(q);
        for (int attempt = 0; attempt < 2; attempt++) {
            Map<String, String> exact = new LinkedHashMap<>();
            Map<String, String> partial = new LinkedHashMap<>();
            for (String[] app : launchableApps(attempt == 1)) {
                String label = app[0];
                String pkg = app[1];
                String l = label.toLowerCase();
                String k = pkg.toLowerCase();
                if (l.equals(q) || k.equals(q) || (alias != null && label.equals(alias))) {
                    exact.put(pkg, label);
                } else if (l.contains(q) || k.contains(q)) {
                    partial.put(pkg, label);
                }
            }
            Map<String, String> pool = !exact.isEmpty() ? exact : partial;
            if (pool.size() == 1) return pool.keySet().iterator().next();
            if (pool.size() > 1) {
                JSONArray candidates = new JSONArray();
                for (Map.Entry<String, String> e : pool.entrySet()) {
                    if (candidates.length() >= 8) break;
                    candidates.put(new JSONObject().put("name", e.getValue()).put("package", e.getKey()));
                }
                throw BridgeException.notSent("ambiguous_app", pool.size() + " apps match \"" + appQuery + "\".")
                        .put("candidates", candidates);
            }
            // Miss: the cache may predate an install; refresh once.
        }
        // Nothing matched: return the closest labels as candidates so the
        // caller can retry with a real name instead of guessing blind.
        JSONArray candidates = new JSONArray();
        for (String[] app : launchableApps(false)) {
            if (candidates.length() >= 8) break;
            String label = app[0];
            if (label.contains(query) || query.contains(label)
                    || (!query.isEmpty() && label.contains(query.substring(0, 1)))) {
                candidates.put(new JSONObject().put("name", label).put("package", app[1]));
            }
        }
        BridgeException e = BridgeException.notSent("app_not_found",
                "No launchable app matches \"" + appQuery + "\".");
        if (candidates.length() > 0) e.put("candidates", candidates);
        throw e;
    }

    private JSONObject openApp(JSONObject p) throws Exception {
        if (PhoneAccessibilityService.displayId(p) != 0) {
            throw BridgeException.notSent("unsupported_display_action",
                    "Background-display launches go through tsfunnel, not the app RPC.");
        }
        String appQuery = p.optString("app", "");
        if (appQuery.trim().isEmpty()) throw BridgeException.notSent("invalid_args", "app is required.");
        boolean guard = Prefs.sensitiveGuardEnabled(ctx);
        // Checked on the request as well, so a protected package is refused
        // the same way whether or not it is installed.
        if (guard && SensitiveApps.isSensitive(appQuery.trim())) {
            throw BridgeException.blockedApp(appQuery.trim());
        }
        String targetPkg = resolveApp(appQuery);
        if (guard && SensitiveApps.isSensitive(targetPkg)) {
            throw BridgeException.blockedApp(targetPkg);
        }
        Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(targetPkg);
        if (launch == null) {
            throw BridgeException.notSent("app_not_found", "No launchable app matches \"" + appQuery + "\".");
        }
        requireUsableScreen();

        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        PhoneAccessibilityService.Snapshot before = ax != null ? ax.snapshot() : null;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            ctx.startActivity(launch);
        } catch (RuntimeException e) {
            throw BridgeException.notSent("launch_failed", String.valueOf(e.getMessage()));
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("package", targetPkg);
        if (ax != null) {
            // startActivity only queues the launch; say whether the app really came up.
            boolean launched = ax.waitForForeground(targetPkg, 4000);
            out.put("launched", launched);
            if (!launched && isPermissionInterceptor(PhoneAccessibilityService.lastPackage)) {
                out.put("error_code", "permission_intercepted");
                out.put("error", "MIUI Security Center intercepted the launch of " + targetPkg
                        + " (permission prompt). Open it once on the main screen and grant"
                        + " the permission, then retry.");
            }
            ax.finishAction(out, before, SystemClock.uptimeMillis(), p);
        }
        return out;
    }

    private JSONObject openUrl(JSONObject p) throws Exception {
        String url = p.optString("url", "").trim();
        if (url.isEmpty()) throw BridgeException.notSent("invalid_args", "url is required.");
        // Uri.parse, never Intent.parseUri: an intent: URL could name any
        // component and carry arbitrary extras.
        Uri uri = Uri.parse(url).normalizeScheme();
        String scheme = uri.getScheme();
        if (scheme == null || scheme.isEmpty()) {
            throw BridgeException.notSent("invalid_url", "The URL needs a scheme, such as https://.");
        }
        if (BLOCKED_SCHEMES.contains(scheme)) {
            throw BridgeException.notSent("blocked_scheme", "The " + scheme + ": scheme is never opened.");
        }
        boolean web = "http".equals(scheme) || "https".equals(scheme);
        if (web && (uri.getHost() == null || uri.getHost().isEmpty())) {
            throw BridgeException.notSent("invalid_url", "The URL has no host.");
        }
        if (!web && !p.optBoolean("allow_deep_link", false)) {
            throw BridgeException.notSent("deep_link_not_allowed",
                    "Only http and https open by default; " + scheme + ": needs allow_deep_link.");
        }
        Intent view = new Intent(Intent.ACTION_VIEW, uri);
        view.addCategory(Intent.CATEGORY_BROWSABLE);
        view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Prefs.sensitiveGuardEnabled(ctx)) {
            // A link can be a side door into a protected app.
            ResolveInfo handler = ctx.getPackageManager().resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY);
            if (handler != null && handler.activityInfo != null
                    && SensitiveApps.isSensitive(handler.activityInfo.packageName)) {
                throw BridgeException.blockedApp(handler.activityInfo.packageName);
            }
        }
        requireUsableScreen();

        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        PhoneAccessibilityService.Snapshot before = ax != null ? ax.snapshot() : null;
        try {
            ctx.startActivity(view);
        } catch (ActivityNotFoundException e) {
            throw BridgeException.notSent("no_handler", "No app on the phone opens " + scheme + ": links.");
        } catch (RuntimeException e) {
            throw BridgeException.notSent("launch_failed", String.valueOf(e.getMessage()));
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        if (ax != null) {
            ax.waitForChange(before, 2500);
            ax.finishAction(out, before, SystemClock.uptimeMillis(), p);
        }
        return out;
    }

    private boolean postNotificationsGranted() {
        if (Build.VERSION.SDK_INT >= 33
                && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        return nm == null || nm.areNotificationsEnabled();
    }

    private static JSONArray collectStatusIssues(
            boolean accessibilityEnabled,
            boolean notifListenerEnabled,
            boolean batteryOptIgnored,
            boolean postNotifsGranted) throws Exception {
        JSONArray issues = new JSONArray();
        for (StatusIssues.Issue issue : StatusIssues.collect(BridgeState.get(), accessibilityEnabled,
                notifListenerEnabled, batteryOptIgnored, postNotifsGranted, System.currentTimeMillis() / 1000L)) {
            issues.put(new JSONObject().put("code", issue.code).put("user_action", issue.userAction));
        }
        return issues;
    }

    // MIUI permission prompts land in Security Center instead of the
    // target app (seen with Gallery on the background display).
    static boolean isPermissionInterceptor(String pkg) {
        return "com.miui.securitycenter".equals(pkg)
                || "com.lbe.security.miui".equals(pkg);
    }
}
