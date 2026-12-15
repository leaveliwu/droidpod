package me.hyunseob.droidpod;

import static me.hyunseob.droidpod.ScreenTree.boundsJson;
import static me.hyunseob.droidpod.ScreenTree.clip;
import static me.hyunseob.droidpod.ScreenTree.isPasswordNode;
import static me.hyunseob.droidpod.ScreenTree.realText;
import static me.hyunseob.droidpod.ScreenTree.shortResId;
import static me.hyunseob.droidpod.ScreenTree.str;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.InputMethod;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Region;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.SurroundingText;
import java.io.ByteArrayOutputStream;
import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

public class PhoneAccessibilityService extends AccessibilityService {
    public static volatile PhoneAccessibilityService instance;
    /** Package of the last window-state event. Only a fallback; see {@link #foregroundPackage}. */
    public static volatile String lastPackage = "";

    private static final int SETTLE_QUIET_MS = 280;
    private static final int SETTLE_MAX_MS = 1400;
    private static final int LAYOUT_SAMPLE_NODES = 80;
    private static final int FINISH_TOTAL_BUDGET_MS = 2200;
    /** A performAction() that fails only after this long may still have been delivered. */
    private static final int SLOW_ACTION_MS = 2000;
    static final int MAX_VISIT = 2000;
    static final long CAPTURE_BUDGET_MS = 2500;
    /** Loops (wait, scroll-until) stop this long before the RPC deadline so a tree still fits. */
    private static final long TREE_RESERVE_MS = 1500;
    private static final long SCROLL_LOOP_BUDGET_MS = 12000;
    private static final long WAIT_MAX_MS = 10000;

    private static final int IDS_PER_GEN = 1000;
    private static final int GEN_MOD = 100000;
    private static final int GEN_BLOCK = 500;
    private static final String KEY_GEN_BASE = "tree_gen_base";

    private static final int UI_EVENT_MASK = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            | AccessibilityEvent.TYPE_WINDOWS_CHANGED
            | AccessibilityEvent.TYPE_VIEW_SCROLLED
            | AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
            | AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
            | AccessibilityEvent.TYPE_VIEW_FOCUSED
            | AccessibilityEvent.TYPE_VIEW_CLICKED
            | AccessibilityEvent.TYPE_VIEW_SELECTED;

    private volatile long lastUiEventAt;
    private volatile String lastAppPackage = "";
    private volatile AgentOverlay overlay;

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        overlay = new AgentOverlay(this);
        // Loads the pairing code so it is redacted from the first tree on.
        Prefs.getPairingCode(this);
        // The system rebinds this service after boot, app updates and process
        // death, which makes it the most dependable place to bring the bridge back.
        if (!BridgeState.get().serviceRunning) {
            BridgeService.ensureStarted(this);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        int type = event.getEventType();
        if ((type & UI_EVENT_MASK) != 0) lastUiEventAt = SystemClock.uptimeMillis();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && event.getPackageName() != null) {
            lastPackage = event.getPackageName().toString();
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (overlay != null) {
            overlay.destroy();
            overlay = null;
        }
        if (instance == this) instance = null;
    }

    // ---------------------------------------------------------------- overlay

    public void overlayActionStart(String callerName, String action) {
        AgentOverlay ov = overlay;
        if (ov != null && Prefs.showOverlayEnabled(this)) {
            ov.onActionStart(callerName, action);
        }
    }

    public void overlayActionEnd(long leaseTtlMs) {
        AgentOverlay ov = overlay;
        if (ov != null) {
            ov.onActionEnd(leaseTtlMs);
        }
    }

    public void hideOverlay() {
        AgentOverlay ov = overlay;
        if (ov != null) ov.hideNow();
    }

    public static void hideOverlayNow() {
        PhoneAccessibilityService ax = instance;
        if (ax != null) ax.hideOverlay();
    }

    /**
     * Glides the agent cursor to a point and waits for it to arrive, so the
     * input that follows lands as the pointer does. Adds at most
     * AgentOverlay.GLIDE_CAP_MS and nothing at all while the control indicator
     * is off or not showing. Called on the RPC thread with inputLock held; the
     * wait is a bounded sleep that takes no other lock.
     *
     * The screen had time to change during the wait, so the checks that
     * allowed this input are run again before it goes out.
     */
    private void aimCursor(int x, int y) throws BridgeException {
        AgentOverlay ov = overlay;
        if (ov == null || !Prefs.showOverlayEnabled(this)) return;
        if (ov.glideTo(x, y) > 0) recheckAfterGlide();
    }

    /** aimCursor for a whole node: its centre, or wherever in it the cursor already rests. */
    private void aimCursorAt(AccessibilityNodeInfo node, boolean keepIfInside) throws BridgeException {
        AgentOverlay ov = overlay;
        if (ov == null || node == null || !Prefs.showOverlayEnabled(this)) return;
        Rect r = visibleBounds(node);
        if (r == null) return;
        long waited = keepIfInside ? ov.glideInto(r) : ov.glideTo(r.centerX(), r.centerY());
        if (waited > 0) recheckAfterGlide();
    }

    private void recheckAfterGlide() throws BridgeException {
        if (Prefs.isPaused(this)) {
            throw BridgeException.guarded("paused", "DroidPod is paused on the phone.");
        }
        guardScreen(true);
    }

    /** The part of a node that is on screen, or null when there is too little to point at. */
    private Rect visibleBounds(AccessibilityNodeInfo node) {
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        int[] size = screenSize();
        if (!r.intersect(0, 0, size[0], size[1]) || r.width() < 4 || r.height() < 4) return null;
        return r;
    }

    /** The cursor presses at a point for as long as the real contact lasts. */
    private void cursorPress(int x, int y, long holdMs) {
        AgentOverlay ov = overlay;
        if (ov != null && Prefs.showOverlayEnabled(this)) ov.press(x, y, holdMs);
    }

    /** A click or long click delivered as a node action: press at the node's centre. */
    private void cursorPressNode(AccessibilityNodeInfo node, boolean longClick) {
        AgentOverlay ov = overlay;
        if (ov == null || node == null || !Prefs.showOverlayEnabled(this)) return;
        Rect r = visibleBounds(node);
        if (r != null) ov.press(r.centerX(), r.centerY(), longClick ? AgentOverlay.NODE_LONG_HOLD_MS : TAP_MS);
    }

    private void cursorDrag(int x1, int y1, int x2, int y2, long durationMs) {
        AgentOverlay ov = overlay;
        if (ov != null && Prefs.showOverlayEnabled(this)) ov.drag(x1, y1, x2, y2, durationMs);
    }

    /** A scroll delivered as a node action has no finger path; the cursor nudges the way it went. */
    private void cursorNudgeNode(AccessibilityNodeInfo node, String dir) {
        AgentOverlay ov = overlay;
        if (ov == null || node == null || !Prefs.showOverlayEnabled(this)) return;
        Rect r = visibleBounds(node);
        if (r == null) return;
        int dx = "left".equals(dir) ? -1 : "right".equals(dir) ? 1 : 0;
        int dy = "up".equals(dir) ? -1 : "down".equals(dir) ? 1 : 0;
        ov.nudge(r.centerX(), r.centerY(), dx, dy);
    }

    // ---------------------------------------------------------------- small helpers

    private static long now() {
        return SystemClock.uptimeMillis();
    }

    private static void sleep(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static Integer optInt(JSONObject p, String key) {
        if (!p.has(key) || p.isNull(key)) return null;
        try {
            return p.getInt(key);
        } catch (Exception e) {
            return null;
        }
    }

    private static String optStr(JSONObject p, String key) {
        if (!p.has(key) || p.isNull(key)) return null;
        String s = p.optString(key, "");
        return s.isEmpty() ? null : s;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /**
     * Stage 3: every screen path takes a display id. 0 is the main display
     * (all pre-existing behaviour); a non-zero id is the scrcpy background
     * display, resolved by tsfunnel from the MCP tools' display argument and
     * passed down as _display_id. _launch_grace marks the first read after
     * an app lands on the background display (see capture).
     */
    static int displayId(JSONObject p) {
        return p == null ? 0 : Math.max(0, p.optInt("_display_id", 0));
    }

    private static boolean isBg(int displayId) {
        return displayId != Display.DEFAULT_DISPLAY;
    }

    private void refreshCache() {
        // Without this the client-side node cache can still answer with the
        // pre-action state right after an input.
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                clearCache();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Waits for a quiet stretch of accessibility events after an input, bounded by maxMs. */
    private void settle(long actionAt, int quietMs, int maxMs) {
        long end = actionAt + maxMs;
        while (true) {
            long t = now();
            long last = Math.max(lastUiEventAt, actionAt);
            if (t - last >= quietMs || t >= end) return;
            sleep(Math.min(50, quietMs - (t - last)));
        }
    }

    /**
     * Window ids and bounds, or null while an active/focused window is still
     * sliding onto the screen: mid-transition it reports bounds partly off
     * screen, and every node under it inherits the offset.
     */
    private String windowsSignature(int displayId) {
        int[] size = screenSize(displayId);
        StringBuilder sb = new StringBuilder();
        Rect b = new Rect();
        for (AccessibilityWindowInfo w : windowsSafe(displayId)) {
            w.getBoundsInScreen(b);
            if ((w.isActive() || w.isFocused())
                    && (b.left < 0 || b.top < 0 || b.right > size[0] || b.bottom > size[1])) {
                return null;
            }
            sb.append(w.getId()).append(':').append(b.flattenToString()).append(';');
        }
        return sb.toString();
    }

    /**
     * Window bounds plus a BFS sample of visible node bounds in the active
     * window. Bottom sheets and modal dialogs often keep a full-screen Window
     * while animating an inner container's translationY; sampling the active
     * tree detects those slides even when no accessibility events fire during
     * the property animation.
     */
    private String layoutSignature(int displayId) {
        String winSig = windowsSignature(displayId);
        if (winSig == null) return null;
        StringBuilder sb = new StringBuilder(winSig);
        AccessibilityNodeInfo root = getActiveRoot(displayId);
        if (root != null) {
            Rect b = new Rect();
            int hash = 17;
            int visited = 0;
            ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
            q.add(root);
            while (!q.isEmpty() && visited < LAYOUT_SAMPLE_NODES) {
                AccessibilityNodeInfo n = q.poll();
                visited++;
                n.getBoundsInScreen(b);
                hash = 31 * hash + b.left;
                hash = 31 * hash + b.top;
                hash = 31 * hash + b.right;
                hash = 31 * hash + b.bottom;
                int cc = n.getChildCount();
                hash = 31 * hash + cc;
                for (int i = 0; i < cc && visited + q.size() < LAYOUT_SAMPLE_NODES; i++) {
                    AccessibilityNodeInfo c = n.getChild(i);
                    if (c != null && c.isVisibleToUser()) q.add(c);
                }
            }
            sb.append("r:").append(root.getWindowId()).append(':').append(visited).append(':').append(hash);
        }
        sb.append(":e").append(lastUiEventAt);
        return sb.toString();
    }

    /** Waits until two consecutive looks at windows and active layout agree, i.e. transitions have finished. */
    private void waitLayoutStable(long maxMs, int displayId) {
        long end = now() + maxMs;
        String prev = null;
        while (true) {
            refreshCache();
            String sig = layoutSignature(displayId);
            if (sig != null && sig.equals(prev)) return;
            if (now() >= end) return;
            prev = sig;
            sleep(100);
        }
    }

    public boolean isScreenOn() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isInteractive();
    }

    public boolean isLocked() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return km != null && km.isKeyguardLocked();
    }

    private int[] screenSize() {
        return screenSize(Display.DEFAULT_DISPLAY);
    }

    private int[] screenSize(int displayId) {
        DisplayMetrics dm = new DisplayMetrics();
        try {
            DisplayManager dmgr = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            Display d = dmgr == null ? null : dmgr.getDisplay(displayId);
            if (d != null) {
                d.getRealMetrics(dm);
                if (dm.widthPixels > 0 && dm.heightPixels > 0) return new int[] {dm.widthPixels, dm.heightPixels};
            }
        } catch (Exception ignored) {
        }
        dm = getResources().getDisplayMetrics();
        return new int[] {dm.widthPixels, dm.heightPixels};
    }

    /**
     * Rejects UI input that cannot land: screen off, or the keyguard is up.
     * A keyguard with no credential can still be swiped away, so coordinate
     * swipes pass allowInsecureKeyguard.
     */
    private void guardInput(boolean allowInsecureKeyguard, int displayId) throws BridgeException {
        // The background display stays active while the main screen is off
        // or locked (scrcpy keep_active); only main-screen input needs the
        // person-facing screen usable.
        if (isBg(displayId)) return;
        if (!isScreenOn()) {
            throw BridgeException.notSent("screen_off", "The screen is off.");
        }
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isKeyguardLocked()) {
            if (allowInsecureKeyguard && !km.isDeviceSecure()) return;
            throw BridgeException.notSent("device_locked", "The phone is locked.");
        }
    }

    /**
     * Main-screen interference guard (fork.10). Single-task apps (WeChat
     * is the observed case) have one task that Android moves between
     * displays: the user opening the app on the main screen pulls its
     * task off the background display, and starting it on the background
     * display pulls it out of the user's hands. Coordinate gestures stay
     * on their display, but node actions, focus and the shared clipboard
     * follow the task, so background work in an app the user is actively
     * using on the main screen can land in front of them. Refuse instead:
     * the agent waits or works on something else. Also refuses when the
     * background display or its windows are gone (idle close, drop), so a
     * stale display id never degrades into acting on whatever window the
     * task migrated to. allowEmpty is the launch grace, where the app may
     * not have landed yet.
     */
    public void guardBackgroundUse(int displayId, boolean allowEmpty) throws BridgeException {
        if (!isBg(displayId)) return;
        DisplayManager dmgr = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        if (dmgr == null || dmgr.getDisplay(displayId) == null) {
            throw BridgeException.guarded("background_display_gone",
                    "The background display is gone (closed or dropped); nothing was sent. "
                            + "Retry the background operation to reopen it, or check Background screen in DroidPod settings.");
        }
        List<AccessibilityWindowInfo> bgWindows = windowsSafe(displayId);
        if (bgWindows.isEmpty() && !allowEmpty) {
            throw BridgeException.guarded("background_display_gone",
                    "The background display has no windows (its app moved or it closed); nothing was sent. "
                            + "Retry the background operation to reopen it.");
        }
        if (!isScreenOn() || isLocked()) return;
        String mainPkg = activeAppPackage(Display.DEFAULT_DISPLAY);
        if (mainPkg == null || mainPkg.isEmpty()) return;
        String bgPkg = foregroundPackage(bgWindows, displayId);
        if (mainPkg.equals(bgPkg)) {
            throw BridgeException.guarded("app_in_use_on_main",
                    bgPkg + " is open on the main screen and the user is using it there; "
                            + "background operations in the same app are refused so the agent never "
                            + "fights the user for one task. Wait until the user leaves the app, or work on something else.")
                    .put("package", bgPkg);
        }
    }

    /** The active application window's package on a display, no fallbacks. */
    private String activeAppPackage(int displayId) {
        for (AccessibilityWindowInfo w : windowsSafe(displayId)) {
            if (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION && w.isActive()) {
                return windowPackage(w);
            }
        }
        return null;
    }

    /**
     * A node action follows the node's window wherever its task migrated;
     * only act when that window is still on the display the call named.
     */
    public void guardNodeOnDisplay(AccessibilityNodeInfo node, int displayId) throws BridgeException {
        if (!isBg(displayId) || node == null) return;
        int windowId = node.getWindowId();
        for (AccessibilityWindowInfo w : windowsSafe(displayId)) {
            if (w.getId() == windowId) return;
        }
        throw BridgeException.guarded("background_display_gone",
                "The target window is no longer on the background display (its task moved, "
                        + "possibly to the main screen); nothing was sent. Re-read the background screen before retrying.");
    }

    // ---------------------------------------------------------------- windows

    private static boolean isOwnOverlay(AccessibilityWindowInfo w) {
        if (w.getType() != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) return false;
        if (AgentOverlay.WINDOW_TITLE.equals(str(w.getTitle()))) return true;
        return BridgeService.PACKAGE.equals(windowPackage(w));
    }

    /**
     * Stage 2 probe: can accessibility see the background display?
     * Counts only — window count, node count, whether the expected
     * package is present. No node text is read, so the Sensitive App
     * Guard invariants are untouched.
     */
    public static String probeDisplay(int displayId, String expectedPackage) {
        PhoneAccessibilityService s = instance;
        if (s == null) return "无障碍服务未运行";
        try {
            android.util.SparseArray<List<AccessibilityWindowInfo>> all =
                    s.getWindowsOnAllDisplays();
            List<AccessibilityWindowInfo> ws = all == null ? null : all.get(displayId);
            if (ws == null || ws.isEmpty()) {
                StringBuilder known = new StringBuilder();
                if (all != null) {
                    for (int i = 0; i < all.size(); i++) {
                        if (known.length() > 0) known.append(", ");
                        known.append(all.keyAt(i));
                    }
                }
                return "无障碍还没跟踪到 display " + displayId
                        + "（已知 display：" + (known.length() == 0 ? "无" : known) + "）";
            }
            int nodes = 0;
            boolean found = false;
            for (AccessibilityWindowInfo w : ws) {
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) continue;
                if (expectedPackage != null && root.getPackageName() != null
                        && expectedPackage.contentEquals(root.getPackageName())) {
                    found = true;
                }
                nodes += countNodes(root, 0);
            }
            return "无障碍读到 display " + displayId + "：" + ws.size() + " 个窗口、约 "
                    + nodes + " 个节点，计算器" + (found ? "在该屏上" : "未出现");
        } catch (Exception e) {
            return "无障碍探针失败：" + e;
        }
    }

    private static int countNodes(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 40) return 0;
        int n = 1;
        for (int i = 0; i < node.getChildCount() && n < 5000; i++) {
            n += countNodes(node.getChild(i), depth + 1);
        }
        return n;
    }

    private List<AccessibilityWindowInfo> windowsSafe() {
        return windowsSafe(Display.DEFAULT_DISPLAY);
    }

    private List<AccessibilityWindowInfo> windowsSafe(int displayId) {
        try {
            List<AccessibilityWindowInfo> ws;
            if (isBg(displayId)) {
                if (Build.VERSION.SDK_INT < 30) return Collections.emptyList();
                android.util.SparseArray<List<AccessibilityWindowInfo>> all = getWindowsOnAllDisplays();
                ws = all == null ? null : all.get(displayId);
            } else {
                ws = getWindows();
            }
            if (ws == null || ws.isEmpty()) return Collections.emptyList();
            List<AccessibilityWindowInfo> filtered = new ArrayList<>(ws.size());
            for (AccessibilityWindowInfo w : ws) {
                if (!isOwnOverlay(w)) filtered.add(w);
            }
            return filtered;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private AccessibilityNodeInfo getActiveRoot() {
        return getActiveRoot(Display.DEFAULT_DISPLAY);
    }

    private AccessibilityNodeInfo getActiveRoot(int displayId) {
        if (!isBg(displayId)) {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) return root;
        }
        List<AccessibilityWindowInfo> windows = windowsSafe(displayId);
        // 0. Active window (the background display's foreground app)
        for (AccessibilityWindowInfo w : windows) {
            if (w.isActive()) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null) return r;
            }
        }
        // 1. Focused window (covers dialogs/popups)
        for (AccessibilityWindowInfo w : windows) {
            if (w.isFocused()) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null) return r;
            }
        }
        // 2. Application windows
        for (AccessibilityWindowInfo w : windows) {
            if (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null) return r;
            }
        }
        // 3. System / overlay windows fallback
        for (AccessibilityWindowInfo w : windows) {
            if (w.getType() == AccessibilityWindowInfo.TYPE_SYSTEM
                    || w.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null) return r;
            }
        }
        return null;
    }

    private static String windowPackage(AccessibilityWindowInfo w) {
        try {
            AccessibilityNodeInfo r = w.getRoot();
            if (r != null && r.getPackageName() != null) return r.getPackageName().toString();
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * The app the user is in: the active (else focused, else topmost) application
     * window. Raw event packages are useless for this, because system UI and the
     * keyboard emit events all the time.
     */
    private String foregroundPackage(List<AccessibilityWindowInfo> ws) {
        return foregroundPackage(ws, Display.DEFAULT_DISPLAY);
    }

    private String foregroundPackage(List<AccessibilityWindowInfo> ws, int displayId) {
        for (int pass = 0; pass < 3; pass++) {
            for (AccessibilityWindowInfo w : ws) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                if (pass == 0 && !w.isActive()) continue;
                if (pass == 1 && !w.isFocused()) continue;
                String pkg = windowPackage(w);
                if (pkg != null) {
                    if (!isBg(displayId)) lastAppPackage = pkg;
                    return pkg;
                }
            }
        }
        if (isBg(displayId)) return "";
        // The notification shade and the keyguard hide every app window; the
        // app underneath is still the one in the foreground.
        return !lastAppPackage.isEmpty() ? lastAppPackage : lastPackage;
    }

    public String foregroundPackage() {
        return foregroundPackage(windowsSafe());
    }

    public String foregroundPackage(int displayId) {
        return foregroundPackage(windowsSafe(displayId), displayId);
    }

    private static String windowTypeName(int type) {
        switch (type) {
            case AccessibilityWindowInfo.TYPE_APPLICATION:
                return "app";
            case AccessibilityWindowInfo.TYPE_INPUT_METHOD:
                return "ime";
            case AccessibilityWindowInfo.TYPE_SYSTEM:
                return "system";
            case AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY:
                return "overlay";
            case AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER:
                return "divider";
            default:
                return "other";
        }
    }

    /** @param guard leave out the title of a protected app's window, which the app chooses freely */
    private static JSONObject windowJson(AccessibilityWindowInfo w, boolean guard) throws Exception {
        JSONObject o = new JSONObject();
        o.put("type", windowTypeName(w.getType()));
        String pkg = windowPackage(w);
        if (pkg != null) o.put("package", pkg);
        String title = str(w.getTitle());
        if (!title.isEmpty() && !(guard && SensitiveApps.isSensitive(pkg))) o.put("title", clip(title, 60));
        Rect b = new Rect();
        w.getBoundsInScreen(b);
        o.put("bounds", boundsJson(b));
        if (w.isActive()) o.put("active", true);
        return o;
    }

    private JSONArray windowsJson(List<AccessibilityWindowInfo> ws, int max) {
        boolean guard = Prefs.sensitiveGuardEnabled(this);
        JSONArray arr = new JSONArray();
        for (AccessibilityWindowInfo w : ws) {
            if (arr.length() >= max) break;
            try {
                arr.put(windowJson(w, guard));
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    private static Rect imeBounds(List<AccessibilityWindowInfo> ws) {
        for (AccessibilityWindowInfo w : ws) {
            if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                Rect b = new Rect();
                w.getBoundsInScreen(b);
                if (!b.isEmpty()) return b;
            }
        }
        return null;
    }

    private static boolean windowContains(AccessibilityWindowInfo w, int x, int y) {
        if (Build.VERSION.SDK_INT >= 33) {
            Region region = new Region();
            w.getRegionInScreen(region);
            return region.contains(x, y);
        }
        Rect b = new Rect();
        w.getBoundsInScreen(b);
        return b.contains(x, y);
    }

    /**
     * Refuses a gesture whose point is covered by a window the caller did not
     * mean to touch: a heads-up notification, an overlay, the status or
     * navigation bar, and (unless the caller gave explicit coordinates) the
     * keyboard or another app window.
     *
     * @param nodeWindowId window the target node lives in, or -1 for raw coordinates
     * @param allowIme whether touching the keyboard is acceptable
     */
    private void rejectIfCovered(int x, int y, int nodeWindowId, boolean allowIme, int displayId) throws BridgeException {
        AccessibilityWindowInfo top = null;
        for (AccessibilityWindowInfo w : windowsSafe(displayId)) { // topmost first
            if (windowContains(w, x, y)) {
                top = w;
                break;
            }
        }
        if (top == null || top.isActive()) return;
        int type = top.getType();
        if (nodeWindowId >= 0) {
            if (top.getId() == nodeWindowId) return;
        } else {
            if (type == AccessibilityWindowInfo.TYPE_APPLICATION) return;
            if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && allowIme) return;
        }
        BridgeException e = BridgeException.notSent("obscured",
                "Point (" + x + "," + y + ") is covered by a " + windowTypeName(type) + " window.");
        try {
            e.put("covered_by", windowJson(top, Prefs.sensitiveGuardEnabled(this)));
        } catch (Exception ignored) {
        }
        throw e.withScreen();
    }

    // ---------------------------------------------------------------- protected screens

    /**
     * The app covered by Sensitive App Guard that is on screen, or null. A
     * protected app in any window counts, not only the foreground one: a
     * screenshot or a coordinate tap reaches split-screen and floating
     * windows just the same. Always null while the guard is switched off.
     */
    public String sensitiveOnScreen() {
        return sensitiveOnScreen(windowsSafe());
    }

    public String sensitiveOnScreen(int displayId) {
        return sensitiveOnScreen(windowsSafe(displayId), displayId);
    }

    private String sensitiveOnScreen(List<AccessibilityWindowInfo> ws) {
        return sensitiveOnScreen(ws, Display.DEFAULT_DISPLAY);
    }

    private String sensitiveOnScreen(List<AccessibilityWindowInfo> ws, int displayId) {
        boolean on = Prefs.sensitiveGuardEnabled(this);
        // Every path that reads the screen comes through here first, so this
        // is where the per-node checks below learn the current setting.
        guardOn = on;
        hiddenTexts = on ? NotificationBridgeService.protectedTexts() : Collections.<String>emptySet();
        if (!on) return null;
        String fg = foregroundPackage(ws, displayId);
        if (SensitiveApps.isSensitive(fg)) return fg;
        for (AccessibilityWindowInfo w : ws) {
            String pkg = windowPackage(w);
            if (SensitiveApps.isSensitive(pkg)) return pkg;
        }
        return null;
    }

    /**
     * Refuses to read or touch the screen while a protected app is on it.
     *
     * @param alsoOwnUi also refuse while DroidPod's own screen is showing. That
     *     screen holds the pairing code and the switches for these very
     *     protections, so a client may read its (redacted) tree but never
     *     capture its pixels or operate it.
     */
    public void guardScreen(boolean alsoOwnUi) throws BridgeException {
        guardScreen(alsoOwnUi, Display.DEFAULT_DISPLAY);
    }

    public void guardScreen(boolean alsoOwnUi, int displayId) throws BridgeException {
        List<AccessibilityWindowInfo> ws = windowsSafe(displayId);
        String blocked = sensitiveOnScreen(ws, displayId);
        if (blocked != null) throw BridgeException.blockedApp(blocked);
        if (!alsoOwnUi) return;
        for (AccessibilityWindowInfo w : ws) {
            if (BridgeService.PACKAGE.equals(windowPackage(w))) {
                throw BridgeException.guarded("protected_ui",
                        "DroidPod's own screen cannot be operated or captured remotely.");
            }
        }
    }

    /** Text read from DroidPod's own windows, with the pairing code and the webhook settings blanked out. */
    static String ownSafe(AccessibilityNodeInfo n, String s) {
        if (s.isEmpty()) return s;
        CharSequence pkg = n.getPackageName();
        if (pkg == null || !BridgeService.PACKAGE.contentEquals(pkg)) return s;
        return Prefs.redactOwnSecrets(s);
    }

    // A protected app's content also turns up outside its own windows, where
    // the window check above cannot see it: the system UI draws its
    // notifications (shade, lock screen, heads-up banner), a window of another
    // app can embed one of its views, and the recents screen shows a picture
    // of it. The three checks below cover those.

    private static final String SYSTEM_UI = "com.android.systemui";

    /** Sensitive App Guard as of the last {@link #sensitiveOnScreen}. */
    private static volatile boolean guardOn;
    /** What protected apps' notifications say, as of the last {@link #sensitiveOnScreen}; empty while the guard is off. */
    private static volatile Set<String> hiddenTexts = Collections.emptySet();

    /** A node a protected app put into somebody else's window. It is left out of every tree and search. */
    static boolean isProtectedNode(AccessibilityNodeInfo n) {
        if (!guardOn) return false;
        CharSequence pkg = n.getPackageName();
        return pkg != null && SensitiveApps.isSensitive(pkg.toString());
    }

    /** Whether s, shown by the system UI, is text of a protected app's notification. */
    static boolean isProtectedText(AccessibilityNodeInfo n, String s) {
        Set<String> hidden = hiddenTexts;
        if (hidden.isEmpty() || s.isEmpty()) return false;
        CharSequence pkg = n.getPackageName();
        return pkg != null && SYSTEM_UI.contentEquals(pkg) && GuardText.matches(s, hidden);
    }

    private static final long APP_NAMES_TTL_MS = 60_000;
    private volatile Map<String, String> protectedAppNames = Collections.emptyMap();
    private volatile long protectedAppNamesAt;

    /** Normalized display name -> package, for the installed apps the guard covers. */
    private Map<String, String> protectedAppNames() {
        long t = now();
        if (protectedAppNamesAt != 0 && t - protectedAppNamesAt < APP_NAMES_TTL_MS) return protectedAppNames;
        Map<String, String> names = new HashMap<>();
        try {
            PackageManager pm = getPackageManager();
            for (ApplicationInfo app : pm.getInstalledApplications(0)) {
                if (!SensitiveApps.isSensitive(app.packageName)) continue;
                putName(names, app.loadLabel(pm), app.packageName);
                // A task is named after its activity, which may carry a label of its own.
                Intent launch = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setPackage(app.packageName);
                for (ResolveInfo ri : pm.queryIntentActivities(launch, 0)) {
                    putName(names, ri.loadLabel(pm), app.packageName);
                }
            }
        } catch (Exception ignored) {
            // Without the list of apps there are no names to look for.
        }
        protectedAppNames = names;
        protectedAppNamesAt = t;
        return names;
    }

    private static void putName(Map<String, String> names, CharSequence label, String pkg) {
        String name = GuardText.normalize(label);
        if (name.length() >= 2) names.put(name, pkg);
    }

    /**
     * Refuses a screenshot that would show a protected app from outside its
     * own windows. The tree leaves such content out node by node; pixels
     * cannot be cut out of a picture as reliably, so the picture is not taken.
     */
    public void guardPixels() throws BridgeException {
        guardPixels(Display.DEFAULT_DISPLAY);
    }

    public void guardPixels(int displayId) throws BridgeException {
        List<AccessibilityWindowInfo> ws = windowsSafe(displayId);
        String blocked = sensitiveOnScreen(ws, displayId);
        if (blocked != null) throw BridgeException.blockedApp(blocked);
        if (!guardOn) return;
        final long screenArea = (long) screenSize(displayId)[0] * screenSize(displayId)[1];
        final Map<String, String> names = protectedAppNames();
        final boolean texts = !hiddenTexts.isEmpty();
        if (!texts && names.isEmpty()) return;
        final Rect r = new Rect();
        for (AccessibilityWindowInfo w : ws) {
            final boolean systemUi = SYSTEM_UI.equals(windowPackage(w));
            final boolean app = w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION;
            if (!(systemUi && texts) && !(app && !names.isEmpty())) continue;
            AccessibilityNodeInfo root;
            try {
                root = w.getRoot();
            } catch (Exception e) {
                continue;
            }
            final String[] found = new String[2];
            walk(root, n -> {
                String text = isPasswordNode(n) ? "" : str(n.getText());
                String desc = str(n.getContentDescription());
                if (systemUi && (isProtectedText(n, text) || isProtectedText(n, desc))) {
                    found[0] = "blocked_notification";
                    return false;
                }
                if (app) {
                    // A big element named after a protected app is a picture of
                    // it: its card on the recents screen, or one of its widgets.
                    String pkg = names.get(GuardText.normalize(desc));
                    if (pkg == null) pkg = names.get(GuardText.normalize(text));
                    if (pkg != null) {
                        n.getBoundsInScreen(r);
                        if (GuardText.isPreviewSized((long) r.width() * r.height(), screenArea)) {
                            found[0] = "blocked_app";
                            found[1] = pkg;
                            return false;
                        }
                    }
                }
                return true;
            });
            if ("blocked_notification".equals(found[0])) {
                throw BridgeException.guarded("blocked_notification",
                        "A notification from an app protected by Sensitive App Guard is on screen,"
                                + " so the screen is not captured.");
            }
            if (found[0] != null) throw BridgeException.blockedApp(found[1]);
        }
    }

    /** What the user is looking at, reduced to what tells two screens apart. */
    public static final class Snapshot {
        int displayId;
        String fgPkg;
        int windowId = -1;
        String title = "";
        String rootPkg = "";

        boolean sameWindow(Snapshot o) {
            return windowId == o.windowId && eq(title, o.title) && eq(rootPkg, o.rootPkg);
        }
    }

    public Snapshot snapshot() {
        return snapshot(Display.DEFAULT_DISPLAY);
    }

    public Snapshot snapshot(int displayId) {
        return snapshot(windowsSafe(displayId), getActiveRoot(displayId), displayId);
    }

    private Snapshot snapshot(List<AccessibilityWindowInfo> ws, AccessibilityNodeInfo root, int displayId) {
        Snapshot s = new Snapshot();
        s.displayId = displayId;
        s.fgPkg = foregroundPackage(ws, displayId);
        if (root != null) {
            s.windowId = root.getWindowId();
            s.rootPkg = str(root.getPackageName());
        }
        for (AccessibilityWindowInfo w : ws) {
            if (w.getId() == s.windowId) {
                s.title = str(w.getTitle());
                break;
            }
        }
        return s;
    }

    public void fillStatus(JSONObject out) throws Exception {
        List<AccessibilityWindowInfo> ws = windowsSafe();
        out.put("foreground_package", foregroundPackage(ws));
        out.put("ime_visible", imeBounds(ws) != null);
        int[] size = screenSize();
        out.put("screen_size", new JSONArray().put(size[0]).put(size[1]));
        out.put("windows", windowsJson(ws, 5));
        // What the system actually granted this service, as opposed to what the XML asks for.
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            if (Build.VERSION.SDK_INT >= 31) out.put("accessibility_tool", info.isAccessibilityTool());
            if (Build.VERSION.SDK_INT >= 33) {
                out.put("ime_editor", (info.flags & AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR) != 0
                        && getInputMethod() != null);
            }
        }
    }

    /** Polls until pkg is the foreground app on the given display. */
    public boolean waitForForeground(String pkg, long maxMs) {
        return waitForForeground(pkg, maxMs, Display.DEFAULT_DISPLAY);
    }

    public boolean waitForForeground(String pkg, long maxMs, int displayId) {
        long end = now() + maxMs;
        while (true) {
            if (pkg.equals(foregroundPackage(displayId))) return true;
            if (now() >= end) return false;
            sleep(120);
        }
    }

    /** Polls until the active window or foreground app differs from before. */
    public boolean waitForChange(Snapshot before, long maxMs) {
        long end = now() + maxMs;
        while (true) {
            Snapshot s = snapshot(before.displayId);
            if (!s.sameWindow(before) || !eq(s.fgPkg, before.fgPkg)) return true;
            if (now() >= end) return false;
            sleep(120);
        }
    }

    // ---------------------------------------------------------------- generations

    private static final class Entry {
        AccessibilityNodeInfo node;
        String cls;
        String resId;
        String text;
        String desc;
        boolean volatileText;
    }

    /**
     * One captured tree. node_id = gen * 1000 + index, so an id from an older
     * tree can never resolve against a newer one.
     */
    private static final class Generation {
        final int gen;
        final int windowId;
        final int displayId;
        final List<Entry> entries = new ArrayList<>();
        final Map<AccessibilityNodeInfo, Integer> index = new HashMap<>();

        Generation(int gen, int windowId) {
            this(gen, windowId, Display.DEFAULT_DISPLAY);
        }

        Generation(int gen, int windowId, int displayId) {
            this.gen = gen;
            this.windowId = windowId;
            this.displayId = displayId;
        }

        synchronized int idFor(ScreenTree.N n) {
            Integer known = index.get(n.node);
            if (known != null) return known;
            if (entries.size() >= IDS_PER_GEN - 1) return -1;
            Entry e = new Entry();
            e.node = n.node;
            e.cls = n.cls;
            e.resId = n.resId;
            e.text = n.text;
            e.desc = n.desc;
            // Field contents change as the agent types; that is not a recycled view.
            e.volatileText = n.editable || n.password;
            entries.add(e);
            int id = gen * IDS_PER_GEN + entries.size();
            index.put(n.node, id);
            return id;
        }

        synchronized Entry get(int id) {
            if (id / IDS_PER_GEN != gen) return null;
            int idx = id % IDS_PER_GEN;
            return idx >= 1 && idx <= entries.size() ? entries.get(idx - 1) : null;
        }
    }

    private volatile Generation current;
    private final Object genLock = new Object();
    private int genNext = -1;
    private int genLimit = -1;

    /** Generation numbers are reserved in persisted blocks so ids stay unique across restarts. */
    private int nextGen() {
        synchronized (genLock) {
            if (genNext < 0 || genNext >= genLimit) {
                SharedPreferences sp = getSharedPreferences(Prefs.PREFS, MODE_PRIVATE);
                int base = sp.getInt(KEY_GEN_BASE, 1);
                if (base < 1 || base >= GEN_MOD) base = 1;
                genNext = base;
                genLimit = base + GEN_BLOCK;
                sp.edit().putInt(KEY_GEN_BASE, genLimit >= GEN_MOD ? 1 : genLimit).apply();
            }
            return genNext++;
        }
    }

    private static BridgeException stale(int nodeId, String why) {
        return BridgeException.notSent("stale_node", "node_id " + nodeId + " is stale: " + why).withScreen();
    }

    /**
     * Turns a node_id back into a live node, or fails with stale_node when the
     * id is from an older tree, the node left the active window, or the view
     * was recycled for other content (RecyclerView / LazyColumn).
     */
    private AccessibilityNodeInfo resolveNode(int nodeId, int displayId) throws BridgeException {
        Generation g = current;
        Entry e = g == null ? null : g.get(nodeId);
        if (e == null) throw stale(nodeId, "it does not belong to the latest tree");
        if (g.displayId != displayId) {
            throw stale(nodeId, "it belongs to a tree from display " + g.displayId
                    + ", not display " + displayId);
        }
        AccessibilityNodeInfo n = e.node;
        if (!n.refresh()) throw stale(nodeId, "the node is gone");
        if (!n.isVisibleToUser()) throw stale(nodeId, "the node is no longer visible");
        AccessibilityNodeInfo root = getActiveRoot(displayId);
        if (root == null || root.getWindowId() != n.getWindowId()) {
            throw stale(nodeId, "its window is no longer the active window");
        }
        ScreenTree.N d = ScreenTree.describe(n);
        if (!d.cls.equals(e.cls) || !d.resId.equals(e.resId) || !d.desc.equals(e.desc)
                || (!e.volatileText && !d.text.equals(e.text))) {
            throw stale(nodeId, "the view now shows different content");
        }
        return n;
    }

    // ---------------------------------------------------------------- tree capture

    private static final class Capture {
        JSONObject screen;
        Snapshot snap;
    }

    public JSONObject captureScreen(JSONObject p) throws Exception {
        return capture(p).screen;
    }

    private Capture capture(JSONObject p) throws Exception {
        boolean compact = !"json".equals(p.optString("format", "compact"));
        boolean onlyInteractive = p.optBoolean("only_interactive", true);
        int limit = Math.max(10, Math.min(p.optInt("max_nodes", 120), 300));
        int displayId = displayId(p);

        List<AccessibilityWindowInfo> ws = windowsSafe(displayId);
        // Launch grace (Pinky's launchGrace): right after an app lands on
        // the background display, accessibility may not track the display
        // yet. The first read after a launch waits up to 10 s for windows
        // to appear instead of reporting an empty screen.
        if (isBg(displayId) && ws.isEmpty() && p.optBoolean("_launch_grace", false)) {
            long end = now() + 10000;
            while (ws.isEmpty() && now() < end) {
                sleep(250);
                refreshCache();
                ws = windowsSafe(displayId);
            }
        }
        AccessibilityNodeInfo root = getActiveRoot(displayId);
        Capture cap = new Capture();
        cap.snap = snapshot(ws, root, displayId);

        JSONObject screen = new JSONObject();
        cap.screen = screen;
        screen.put("display_id", displayId);
        screen.put("format", compact ? "compact" : "json");
        screen.put("package", cap.snap.fgPkg);
        if (root != null && !cap.snap.rootPkg.isEmpty() && !cap.snap.rootPkg.equals(cap.snap.fgPkg)) {
            screen.put("tree_package", cap.snap.rootPkg);
        }
        screen.put("screen_on", isScreenOn());
        screen.put("is_locked", isLocked());
        screen.put("ime_visible", imeBounds(ws) != null);
        screen.put("windows", windowsJson(ws, 5));

        // Every tree a client ever receives is built here, so this one check
        // also covers the screen an allowed input led into (a tap on a
        // launcher icon, a link, the back button).
        String blocked = sensitiveOnScreen(ws, displayId);
        if (blocked != null) {
            current = new Generation(nextGen(), -1, displayId);
            screen.put("truncated", false);
            screen.put("node_count", 0);
            screen.put("error", "blocked_app");
            screen.put("blocked_package", blocked);
            if (compact) screen.put("tree", "");
            else screen.put("nodes", new JSONArray());
            return cap;
        }

        if (root == null) {
            current = new Generation(nextGen(), -1, displayId);
            screen.put("truncated", false);
            screen.put("node_count", 0);
            screen.put("error", "no_active_window");
            if (compact) screen.put("tree", "");
            else screen.put("nodes", new JSONArray());
            return cap;
        }

        boolean[] truncated = {false};
        int[] hidden = {0};
        List<ScreenTree.N> kept = ScreenTree.lines(root, onlyInteractive, truncated, hidden);

        int omitted = 0;
        if (kept.size() > limit) {
            omitted = kept.size() - limit;
            kept = ScreenTree.trim(kept, limit, screenSize(displayId)[1]);
            truncated[0] = true;
        }

        Generation g = new Generation(nextGen(), root.getWindowId(), displayId);
        StringBuilder lines = new StringBuilder();
        JSONArray nodes = new JSONArray();
        int count = 0;
        for (ScreenTree.N n : kept) {
            int id = g.idFor(n);
            if (id < 0) {
                truncated[0] = true;
                break;
            }
            count++;
            if (compact) {
                if (lines.length() > 0) lines.append('\n');
                ScreenTree.appendLine(lines, id, n);
            } else {
                nodes.put(ScreenTree.nodeJson(id, n));
            }
        }
        current = g;

        screen.put("truncated", truncated[0]);
        screen.put("node_count", count);
        if (omitted > 0) screen.put("omitted", omitted);
        // Says only that something was left out, never what.
        if (hidden[0] > 0) screen.put("hidden_protected", hidden[0]);
        if (compact) screen.put("tree", lines.toString());
        else screen.put("nodes", nodes);
        return cap;
    }

    /** A selectable target, addressed by an id from the generation attached to the same result. */
    private JSONObject candidateJson(AccessibilityNodeInfo node, String matched) throws Exception {
        ScreenTree.N n = ScreenTree.describe(node);
        JSONObject o = new JSONObject();
        Generation g = current;
        int id = g == null ? -1 : g.idFor(n);
        if (id > 0) o.put("node_id", id);
        o.put("cls", n.cls);
        String text = !n.text.isEmpty() ? n.text : (matched != null ? matched : "");
        if (!text.isEmpty()) o.put("text", clip(text, 120));
        if (!n.desc.isEmpty()) o.put("desc", clip(n.desc, 120));
        if (!n.hint.isEmpty()) o.put("hint", clip(n.hint, 80));
        if (!n.resId.isEmpty()) o.put("res_id", n.resId);
        if (n.password) o.put("password", true);
        o.put("bounds", boundsJson(n.b));
        return o;
    }

    /** A text match, reported as the row it belongs to so its id is one the tree shows. */
    private JSONObject matchJson(AccessibilityNodeInfo match, String matched) throws Exception {
        Generation g0 = current;
        AccessibilityNodeInfo row = actionableAncestor(match, false, g0 == null ? 0 : g0.displayId);
        return candidateJson(row != null ? row : match, matched);
    }

    /**
     * For reads that no input preceded: if the screen is in the middle of a
     * transition, let it finish, since a tree taken halfway mixes two screens
     * and reports bounds that are still moving.
     */
    private void steadyScreen(int displayId) {
        long t = now();
        boolean busy = t - lastUiEventAt < 150;
        if (busy) settle(t, 150, 700);
        String sig = windowsSignature(displayId);
        if (busy || sig == null) {
            waitLayoutStable(900, displayId);
            refreshCache();
        }
    }

    public JSONObject getTree(JSONObject p) throws Exception {
        steadyScreen(displayId(p));
        return new JSONObject().put("screen", captureScreen(p));
    }

    /**
     * Settles after an input and attaches the resulting screen. window_changed
     * and app_changed are observations of what the input led to, not errors.
     */
    public void finishAction(JSONObject out, Snapshot before, long actionAt, JSONObject p) throws Exception {
        if (!p.optBoolean("return_tree", true)) return;
        settle(actionAt, SETTLE_QUIET_MS, SETTLE_MAX_MS);
        long stableBudget = Math.min(1200, Math.max(400, (actionAt + FINISH_TOTAL_BUDGET_MS) - now()));
        waitLayoutStable(stableBudget, displayId(p));
        refreshCache();
        Capture cap = capture(p);
        if (before != null) {
            out.put("window_changed", !before.sameWindow(cap.snap));
            out.put("app_changed", !eq(before.fgPkg, cap.snap.fgPkg));
        }
        out.put("screen", cap.screen);
    }

    /** The screen attached to a failed input, after whatever it set off has settled. */
    public JSONObject captureAfterFailure(JSONObject p) throws Exception {
        settle(now(), 150, 600);
        waitLayoutStable(800, displayId(p));
        refreshCache();
        return captureScreen(p);
    }

    // ---------------------------------------------------------------- traversal & selectors

    private interface Visitor {
        /** @return false to stop the walk */
        boolean visit(AccessibilityNodeInfo n);
    }

    /** Document-order walk over the visible nodes under root. */
    private static void walk(AccessibilityNodeInfo root, Visitor v) {
        if (root == null) return;
        ArrayDeque<AccessibilityNodeInfo> stack = new ArrayDeque<>();
        stack.push(root);
        int visited = 0;
        long deadline = now() + CAPTURE_BUDGET_MS;
        while (!stack.isEmpty() && visited < MAX_VISIT && now() < deadline) {
            AccessibilityNodeInfo n = stack.pop();
            visited++;
            if (!v.visit(n)) return;
            for (int i = n.getChildCount() - 1; i >= 0; i--) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null && c.isVisibleToUser() && !isProtectedNode(c)) stack.push(c);
            }
        }
    }

    /** Text and description a node shows, minus placeholders and passwords. */
    private static String[] shownText(AccessibilityNodeInfo n) {
        String t = isPasswordNode(n) ? "" : realText(n).trim();
        String d = str(n.getContentDescription());
        if (isProtectedText(n, t) || isProtectedText(n, d)) return new String[] {"", ""};
        return new String[] {ownSafe(n, t), ownSafe(n, d)};
    }

    /**
     * The node itself when it is clickable, else the nearest clickable ancestor
     * that is still "the same control": the climb stops at a scrolling container
     * or anything covering most of the screen (a clickable WebView or root), which
     * would turn a click on a label into a click on the page.
     */
    private AccessibilityNodeInfo actionableAncestor(AccessibilityNodeInfo n, boolean longClick, int displayId) {
        int[] size = screenSize(displayId);
        long half = (long) size[0] * size[1] / 2;
        Rect b = new Rect();
        AccessibilityNodeInfo cur = n;
        for (int up = 0; up < 7 && cur != null; up++) {
            if (up > 0) {
                if (cur.isScrollable()) return null;
                cur.getBoundsInScreen(b);
                if ((long) b.width() * b.height() > half) return null;
            }
            if (longClick ? cur.isLongClickable() : cur.isClickable()) return cur;
            cur = cur.getParent();
        }
        return null;
    }

    /**
     * Resolves text / res_id to the single target it names. An exact match wins
     * when it is unique; several distinct clickable targets are never guessed
     * between and come back as ambiguous_selector with candidates.
     */
    private AccessibilityNodeInfo resolveSelector(String text, String resId, boolean longClick, JSONObject p)
            throws Exception {
        int displayId = displayId(p);
        AccessibilityNodeInfo root = getActiveRoot(displayId);
        if (root == null && isBg(displayId) && p.optBoolean("_launch_grace", false)) {
            long end = now() + 10000;
            while (root == null && now() < end) {
                sleep(250);
                refreshCache();
                root = getActiveRoot(displayId);
            }
        }
        if (root == null) {
            throw BridgeException.notSent("no_active_window", "No active window to search.").withScreen();
        }
        final String q = text == null ? null : text.trim().toLowerCase(Locale.ROOT);
        final String rid = resId == null ? null : resId.trim();
        // target -> matched label, per match quality
        final Map<AccessibilityNodeInfo, String> exact = new LinkedHashMap<>();
        final Map<AccessibilityNodeInfo, String> partial = new LinkedHashMap<>();
        final Set<AccessibilityNodeInfo> clickableTargets = new HashSet<>();

        walk(root, n -> {
            if (rid != null) {
                String full = n.getViewIdResourceName();
                if (full == null || !(full.equals(rid) || shortResId(full).equals(rid))) return true;
            }
            boolean isExact = true;
            String matched = null;
            if (q != null) {
                String[] td = shownText(n);
                String t = td[0].toLowerCase(Locale.ROOT);
                String d = td[1].toLowerCase(Locale.ROOT);
                if (t.equals(q)) matched = td[0];
                else if (d.equals(q)) matched = td[1];
                else if (t.contains(q)) {
                    matched = td[0];
                    isExact = false;
                } else if (d.contains(q)) {
                    matched = td[1];
                    isExact = false;
                } else return true;
            }
            AccessibilityNodeInfo actionable = actionableAncestor(n, longClick, displayId);
            AccessibilityNodeInfo target = actionable != null ? actionable : n;
            if (actionable != null) clickableTargets.add(target);
            Map<AccessibilityNodeInfo, String> bucket = isExact ? exact : partial;
            if (!bucket.containsKey(target)) bucket.put(target, matched);
            return true;
        });

        Map<AccessibilityNodeInfo, String> pool = !exact.isEmpty() ? exact : partial;
        if (pool.isEmpty()) {
            throw BridgeException.notSent("no_match", "No visible node matches "
                    + (text != null ? "text \"" + text + "\"" : "")
                    + (text != null && resId != null ? " and " : "")
                    + (resId != null ? "res_id \"" + resId + "\"" : "") + ".").withScreen();
        }
        // A plain label that merely repeats the text is not a rival to a clickable target.
        List<AccessibilityNodeInfo> targets = new ArrayList<>();
        for (AccessibilityNodeInfo t : pool.keySet()) if (clickableTargets.contains(t)) targets.add(t);
        if (targets.isEmpty()) targets.addAll(pool.keySet());
        if (targets.size() == 1) return targets.get(0);

        JSONObject screen = captureScreen(p);
        JSONArray candidates = new JSONArray();
        for (AccessibilityNodeInfo t : targets) {
            if (candidates.length() >= 8) break;
            candidates.put(candidateJson(t, pool.get(t)));
        }
        throw BridgeException.notSent("ambiguous_selector",
                        targets.size() + " targets match; refusing to guess.")
                .put("candidates", candidates)
                .put("screen", screen);
    }

    // ---------------------------------------------------------------- gestures

    private enum Gesture { COMPLETED, CANCELLED, REJECTED, TIMEOUT }

    private Gesture runGesture(Path path, long durationMs, int displayId) {
        GestureDescription.Builder builder = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs));
        if (isBg(displayId)) {
            // GestureDescription.setDisplayId is API 30+; the background
            // display needs Android 13 anyway. Note MIUI may drop injected
            // input on background displays (Pinky issue #48), which is why
            // node performAction is always tried first.
            if (Build.VERSION.SDK_INT < 30) return Gesture.REJECTED;
            builder.setDisplayId(displayId);
        }
        GestureDescription gd = builder.build();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Gesture> result = new AtomicReference<>(Gesture.TIMEOUT);
        boolean dispatched = dispatchGesture(gd, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                result.set(Gesture.COMPLETED);
                latch.countDown();
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                result.set(Gesture.CANCELLED);
                latch.countDown();
            }
        }, null);
        if (!dispatched) return Gesture.REJECTED;
        try {
            latch.await(durationMs + 2000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return result.get();
    }

    /** A cancelled or unconfirmed gesture may have touched the screen partway. */
    private static void requireCompleted(Gesture g) throws BridgeException {
        switch (g) {
            case COMPLETED:
                return;
            case REJECTED:
                throw BridgeException.notSent("gesture_rejected", "The system refused to dispatch the gesture.");
            case CANCELLED:
                throw BridgeException.unknown("gesture_cancelled",
                        "The gesture was cancelled partway and may have partly landed.").withScreen();
            default:
                throw BridgeException.unknown("gesture_timeout",
                        "The gesture was dispatched but never confirmed.").withScreen();
        }
    }

    /** How long a dispatched tap and long press keep the finger down. */
    private static final long TAP_MS = 80;
    private static final long LONG_PRESS_MS = 700;

    private Gesture tap(int x, int y, boolean longPress, int displayId) {
        Path p = new Path();
        p.moveTo(x, y);
        // Fork humanize: press time varies like a finger (60-160ms standard).
        return runGesture(p, Humanize.tapDurationMs(longPress, Humanize.level(this)), displayId);
    }

    private Gesture swipe(int x1, int y1, int x2, int y2, long durationMs, int displayId) {
        int level = Humanize.level(this);
        // Fork humanize: curved, eased path with jittered endpoints/duration.
        int[] a = Humanize.jitter(x1, y1, level);
        int[] b = Humanize.jitter(x2, y2, level);
        return runGesture(Humanize.swipePath(a[0], a[1], b[0], b[1], level),
                Humanize.swipeDurationMs(durationMs, level), displayId);
    }

    // ---------------------------------------------------------------- screenshot

    private volatile int shotScreenW, shotScreenH, shotImageW, shotImageH, shotDisplayId;

    /** One screenshot is encoded at a time, off the main thread. */
    private static final Executor SHOT_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "droidpod-screenshot");
        t.setDaemon(true);
        return t;
    });

    public JSONObject takeScreenshotBase64(int maxWidth, int quality) throws Exception {
        return takeScreenshotBase64(maxWidth, quality, Display.DEFAULT_DISPLAY, "jpeg");
    }

    public JSONObject takeScreenshotBase64(int maxWidth, int quality, int displayId) throws Exception {
        return takeScreenshotBase64(maxWidth, quality, displayId, "jpeg");
    }

    public JSONObject takeScreenshotBase64(int maxWidth, int quality, int displayId, String format) throws Exception {
        if (Build.VERSION.SDK_INT < 30) {
            throw BridgeException.failed("unsupported", "takeScreenshot requires Android 11+ (API 30)");
        }
        int targetMaxW = Math.max(240, Math.min(maxWidth, 1080));
        int jpegQuality = Math.max(30, Math.min(quality, 95));

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<JSONObject> outRef = new AtomicReference<>();
        AtomicReference<String> errRef = new AtomicReference<>();

        AgentOverlay ov = isBg(displayId) ? null : overlay;
        if (ov != null) ov.suppressForScreenshot(true);
        try {
            // Copying, scaling and compressing a full-screen bitmap takes long
            // enough to stall the main thread, which also delivers this
            // service's accessibility events; the callback runs elsewhere.
            takeScreenshot(displayId, SHOT_EXECUTOR, new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult screenshot) {
                    HardwareBuffer hb = screenshot.getHardwareBuffer();
                    try {
                        ColorSpace cs = screenshot.getColorSpace();
                        Bitmap hw = Bitmap.wrapHardwareBuffer(hb, cs);
                        if (hw == null) {
                            errRef.set("Failed to wrap HardwareBuffer into Bitmap");
                            return;
                        }
                        Bitmap soft = hw.copy(Bitmap.Config.ARGB_8888, false);
                        hw.recycle();
                        if (soft == null) {
                            errRef.set("Failed to copy hardware bitmap");
                            return;
                        }
                        int origW = soft.getWidth();
                        int origH = soft.getHeight();
                        Bitmap finalBmp = soft;
                        if (origW > targetMaxW) {
                            int scaledH = Math.max(1, (int) Math.round((double) origH * targetMaxW / origW));
                            finalBmp = Bitmap.createScaledBitmap(soft, targetMaxW, scaledH, true);
                            soft.recycle();
                        }
                        int imgW = finalBmp.getWidth();
                        int imgH = finalBmp.getHeight();
                        boolean png = "png".equalsIgnoreCase(format);
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        finalBmp.compress(png ? Bitmap.CompressFormat.PNG
                                : Bitmap.CompressFormat.JPEG, jpegQuality, baos);
                        finalBmp.recycle();

                        byte[] bytes = baos.toByteArray();
                        String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
                        JSONObject obj = new JSONObject();
                        obj.put("mime_type", png ? "image/png" : "image/jpeg");
                        obj.put("byte_size", bytes.length);
                        obj.put("foreground_package", foregroundPackage(displayId));
                        obj.put("base64", b64);
                        obj.put("screen_width", origW);
                        obj.put("screen_height", origH);
                        obj.put("image_width", imgW);
                        obj.put("image_height", imgH);
                        obj.put("display_id", displayId);
                        shotDisplayId = displayId;
                        shotScreenW = origW;
                        shotScreenH = origH;
                        shotImageW = imgW;
                        shotImageH = imgH;
                        outRef.set(obj);
                    } catch (Exception e) {
                        errRef.set(e.getMessage() != null ? e.getMessage() : e.toString());
                    } finally {
                        hb.close();
                        latch.countDown();
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    errRef.set("takeScreenshot failed with errorCode=" + errorCode);
                    latch.countDown();
                }
            });

            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw BridgeException.failed("screenshot_timeout", "takeScreenshot timed out");
            }
        } finally {
            if (ov != null) ov.suppressForScreenshot(false);
        }
        if (errRef.get() != null) {
            throw BridgeException.failed("screenshot_failed", errRef.get());
        }
        return outRef.get();
    }

    // ---------------------------------------------------------------- click

    public JSONObject click(JSONObject p) throws Exception {
        boolean longClick = p.optBoolean("long_click", false);
        Integer nodeId = optInt(p, "node_id");
        String text = optStr(p, "text");
        String resId = optStr(p, "res_id");
        Integer x = optInt(p, "x");
        Integer y = optInt(p, "y");
        boolean byNode = nodeId != null || text != null || resId != null;
        if (!byNode && (x == null || y == null)) {
            throw BridgeException.notSent("invalid_args", "Provide node_id, text, res_id, or x and y.");
        }
        int displayId = displayId(p);
        guardInput(false, displayId);
        Humanize.pauseBeforeAction(this, foregroundPackage(displayId));

        Snapshot before = snapshot(displayId);
        JSONObject out = new JSONObject();

        if (!byNode) {
            int tx = x;
            int ty = y;
            if ("screenshot".equals(p.optString("coord_space", "screen"))) {
                if (shotImageW <= 0 || shotImageH <= 0 || shotDisplayId != displayId) {
                    throw BridgeException.notSent("no_screenshot",
                            "coord_space \"screenshot\" needs a phone_screenshot of this display taken first.");
                }
                tx = (int) Math.round((double) x * shotScreenW / shotImageW);
                ty = (int) Math.round((double) y * shotScreenH / shotImageH);
            }
            int[] size = screenSize(displayId);
            if (tx < 0 || ty < 0 || tx >= size[0] || ty >= size[1]) {
                throw BridgeException.notSent("out_of_bounds",
                        "(" + tx + "," + ty + ") is outside the " + size[0] + "x" + size[1] + " screen.");
            }
            int[] jp = Humanize.jitter(tx, ty, Humanize.level(this));
            tx = Math.max(0, Math.min(size[0] - 1, jp[0]));
            ty = Math.max(0, Math.min(size[1] - 1, jp[1]));
            if (!isBg(displayId)) aimCursor(tx, ty);
            rejectIfCovered(tx, ty, -1, true, displayId);
            if (!isBg(displayId)) cursorPress(tx, ty, longClick ? LONG_PRESS_MS : TAP_MS);
            long at = now();
            requireCompleted(tap(tx, ty, longClick, displayId));
            out.put("outcome", BridgeException.SENT);
            out.put("method", "gesture_xy");
            out.put("x", tx);
            out.put("y", ty);
            finishAction(out, before, at, p);
            return out;
        }

        AccessibilityNodeInfo target = nodeId != null
                ? resolveNode(nodeId, displayId)
                : resolveSelector(text, resId, longClick, p);
        if (!target.isEnabled()) {
            throw BridgeException.notSent("node_disabled", "The target is disabled.").withScreen();
        }

        // Promote to a clickable ancestor only when the target itself is not
        // clickable, and deliver exactly one action.
        // Web DOM nodes (Chrome Custom Tabs, Android WebView, GeckoView) often
        // report ACTION_CLICK=true while only moving focus instead of firing
        // touch/pointer handlers on SPA tabs and custom controls. Deliver a
        // single real touch gesture up front so the click is never sent twice.
        // Fork humanize: on the main display a real touch at a randomized
        // point looks like a finger; ACTION_CLICK has no touch at all. The
        // background display keeps performAction (MIUI drops bg gestures).
        boolean preferGesture = !isBg(displayId)
                && (isWebContentNode(target) || Humanize.level(this) != Humanize.OFF);
        AccessibilityNodeInfo actionable = actionableAncestor(target, longClick, displayId);
        guardNodeOnDisplay(actionable != null ? actionable : target, displayId);
        // Either way the input lands on the target's centre; bring the cursor there first.
        // The cursor lives on the main display, so background clicks skip it.
        if (!isBg(displayId)) aimCursorAt(target, false);
        long at = now();
        if (!preferGesture && actionable != null) {
            if (!isBg(displayId)) cursorPressNode(target, longClick);
            boolean ok = actionable.performAction(longClick
                    ? AccessibilityNodeInfo.ACTION_LONG_CLICK
                    : AccessibilityNodeInfo.ACTION_CLICK);
            long took = now() - at;
            if (ok) {
                out.put("outcome", BridgeException.SENT);
                out.put("method", "accessibility_action");
                if (!actionable.equals(target)) out.put("promoted_to_parent", true);
                finishAction(out, before, at, p);
                return out;
            }
            if (took > SLOW_ACTION_MS) {
                // A slow refusal is not proof that nothing happened; tapping as
                // well could click twice.
                throw BridgeException.unknown("action_timeout",
                        "The app took " + took + "ms to refuse the click; it may still have registered.")
                        .withScreen();
            }
        }

        Rect r = new Rect();
        target.getBoundsInScreen(r);
        int[] size = screenSize(displayId);
        boolean onScreen = r.intersect(0, 0, size[0], size[1]) && r.width() >= 4 && r.height() >= 4;
        if (onScreen) {
            int[] tp = Humanize.tapPoint(r, Humanize.level(this));
            int cx = tp[0];
            int cy = tp[1];
            rejectIfCovered(cx, cy, target.getWindowId(), false, displayId);
            if (!isBg(displayId)) cursorPress(cx, cy, longClick ? LONG_PRESS_MS : TAP_MS);
            at = now();
            requireCompleted(tap(cx, cy, longClick, displayId));
            out.put("outcome", BridgeException.SENT);
            out.put("method", preferGesture ? "gesture_web" : "gesture_bounds_fallback");
            out.put("x", cx);
            out.put("y", cy);
            finishAction(out, before, at, p);
            return out;
        }
        if (preferGesture && actionable != null) {
            if (!isBg(displayId)) cursorPressNode(target, longClick);
            at = now();
            boolean ok = actionable.performAction(longClick
                    ? AccessibilityNodeInfo.ACTION_LONG_CLICK
                    : AccessibilityNodeInfo.ACTION_CLICK);
            long took = now() - at;
            if (ok) {
                out.put("outcome", BridgeException.SENT);
                out.put("method", "accessibility_action");
                if (!actionable.equals(target)) out.put("promoted_to_parent", true);
                finishAction(out, before, at, p);
                return out;
            }
            if (took > SLOW_ACTION_MS) {
                throw BridgeException.unknown("action_timeout",
                        "The app took " + took + "ms to refuse the click; it may still have registered.")
                        .withScreen();
            }
        }
        throw BridgeException.notSent("not_visible", "The target is off screen.").withScreen();
    }

    /**
     * Whether node is a DOM node inside a WebView / Chrome Custom Tab / browser
     * engine (as opposed to the browser's own native toolbar or an Android view).
     */
    private static boolean isWebContentNode(AccessibilityNodeInfo node) {
        if (node == null) return false;
        try {
            Bundle extras = node.getExtras();
            if (extras != null && extras.containsKey("AccessibilityNodeInfo.chromeRole")) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        AccessibilityNodeInfo cur = node;
        for (int up = 0; up < 48 && cur != null; up++) {
            CharSequence cls = cur.getClassName();
            if (cls != null) {
                String c = cls.toString();
                if ("android.webkit.WebView".equals(c) || c.endsWith(".WebView") || c.endsWith(".GeckoView")) {
                    return up > 0;
                }
            }
            cur = cur.getParent();
        }
        return false;
    }

    // ---------------------------------------------------------------- type

    private static String normalize(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFC);
        return n.replace("\r\n", "\n").replace('\u00a0', ' ').trim();
    }

    private static final class ImeState {
        /** True when the editor's own IME options were readable for the target field. */
        boolean known;
        int action;
        boolean noEnter;
        InputMethod.AccessibilityInputConnection connection;
    }

    /** Reads the editor's IME options through the accessibility input method (API 33+). */
    private ImeState imeState(AccessibilityNodeInfo target, long waitMs, int displayId) {
        ImeState s = new ImeState();
        // The accessibility input method tracks the main display's editor;
        // on the background display (display_ime_policy=local) its state
        // says nothing about the target field, so report unknown and let
        // ACTION_SET_TEXT / ACTION_IME_ENTER carry the input.
        if (isBg(displayId) || Build.VERSION.SDK_INT < 33) return s;
        long end = now() + waitMs;
        while (true) {
            try {
                InputMethod im = getInputMethod();
                if (im != null && im.getCurrentInputStarted()) {
                    EditorInfo ei = im.getCurrentInputEditorInfo();
                    CharSequence pkg = target.getPackageName();
                    if (ei != null && (ei.packageName == null || pkg == null || ei.packageName.contentEquals(pkg))) {
                        s.known = true;
                        s.action = ei.imeOptions & EditorInfo.IME_MASK_ACTION;
                        s.noEnter = (ei.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0;
                        s.connection = im.getCurrentInputConnection();
                        return s;
                    }
                }
            } catch (Throwable ignored) {
            }
            if (now() >= end) return s;
            sleep(50);
        }
    }

    private static String imeActionName(int action) {
        switch (action) {
            case EditorInfo.IME_ACTION_GO:
                return "go";
            case EditorInfo.IME_ACTION_SEARCH:
                return "search";
            case EditorInfo.IME_ACTION_SEND:
                return "send";
            case EditorInfo.IME_ACTION_NEXT:
                return "next";
            case EditorInfo.IME_ACTION_DONE:
                return "done";
            case EditorInfo.IME_ACTION_PREVIOUS:
                return "previous";
            case EditorInfo.IME_ACTION_NONE:
                return "none";
            default:
                return "unspecified";
        }
    }

    private static boolean isRealImeAction(int action) {
        return action == EditorInfo.IME_ACTION_GO || action == EditorInfo.IME_ACTION_SEARCH
                || action == EditorInfo.IME_ACTION_SEND || action == EditorInfo.IME_ACTION_NEXT
                || action == EditorInfo.IME_ACTION_DONE || action == EditorInfo.IME_ACTION_PREVIOUS;
    }

    private static boolean hasAction(AccessibilityNodeInfo n, int actionId) {
        for (AccessibilityAction a : n.getActionList()) {
            if (a.getId() == actionId) return true;
        }
        return false;
    }

    /** Fallback for fields that reject ACTION_SET_TEXT: write through the input connection. */
    private boolean commitViaIme(AccessibilityNodeInfo target, String text, boolean append, int displayId) {
        ImeState ime = imeState(target, 400, displayId);
        if (!ime.known || ime.connection == null) return false;
        try {
            SurroundingText st = ime.connection.getSurroundingText(100000, 100000, 0);
            int len = st == null || st.getText() == null ? 0 : st.getOffset() + st.getText().length();
            if (append) ime.connection.setSelection(len, len);
            else ime.connection.setSelection(0, len);
            ime.connection.commitText(text, 1, null);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private AccessibilityNodeInfo focusedInput(int displayId) {
        AccessibilityNodeInfo f = null;
        if (!isBg(displayId)) {
            try {
                f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            } catch (Exception ignored) {
            }
        }
        if (f == null) {
            AccessibilityNodeInfo root = getActiveRoot(displayId);
            if (root != null) f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        }
        return f != null && f.isEditable() && f.isVisibleToUser() ? f : null;
    }

    private static boolean waitFocused(AccessibilityNodeInfo n, long maxMs) {
        long end = now() + maxMs;
        while (true) {
            if (n.refresh() && n.isFocused()) return true;
            if (now() >= end) return false;
            sleep(40);
        }
    }

    /**
     * Clipboard-paste fallback for background-display editors with no
     * accessibility node (WeChat and friends expose an empty tree):
     * tsfunnel asks the scrcpy server, running as shell, to set the
     * clipboard and inject Ctrl+V on the virtual display. Any Unicode
     * works, no IME is switched, and the main display's input method
     * is untouched. The field content cannot be read back on this
     * path, so value_matches is null rather than a guess.
     */
    private JSONObject pasteViaClipboard(String text, boolean append, boolean submit,
                                         int displayId, JSONObject p) throws Exception {
        JSONObject body = new JSONObject()
                .put("op", "bg_paste_text")
                .put("text", text == null ? "" : text)
                .put("append", append)
                .put("submit", submit);
        JSONObject res = ControlClient.controlCall("POST", "/control/wadb", body, 30000);
        if (res == null || !res.optBoolean("ok", false)) {
            throw BridgeException.notSent("paste_failed",
                    "Clipboard paste into the background display failed"
                            + (res == null ? "." : ": " + res.optString("error", "unknown")))
                    .withScreen();
        }
        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("method", "clipboard_paste");
        out.put("value_matches", JSONObject.NULL);
        if (submit) {
            out.put("submit_sent", true);
            out.put("submit_method", "enter_key");
            out.put("submit_note",
                    "Enter was injected; a multiline chat box may have taken it as a newline.");
        }
        finishAction(out, snapshot(displayId), now(), p);
        return out;
    }

    public JSONObject typeText(JSONObject p) throws Exception {
        String text = p.has("text") && !p.isNull("text") ? p.getString("text") : null;
        boolean submit = p.optBoolean("submit", false);
        boolean append = p.optBoolean("append", false);
        Integer nodeId = optInt(p, "node_id");
        if (text == null && !submit) {
            throw BridgeException.notSent("invalid_args", "text is required unless submit is true.");
        }
        int displayId = displayId(p);
        guardInput(false, displayId);
        Humanize.pauseBeforeAction(this, foregroundPackage(displayId));

        AccessibilityNodeInfo target;
        if (nodeId != null) {
            target = resolveNode(nodeId, displayId);
            if (!target.isEditable()) {
                throw BridgeException.notSent("not_editable", "node_id " + nodeId + " is not an input field.")
                        .withScreen();
            }
        } else {
            // Typing into whichever field happens to come first would put text
            // in the wrong place without anyone noticing.
            target = focusedInput(displayId);
            if (target == null && isBg(displayId) && (text != null || submit)) {
                // No node to write to (empty accessibility tree): paste
                // into whichever editor holds focus on the bg display.
                // The caller clicks the field first so focus is right.
                return pasteViaClipboard(text, append, submit, displayId, p);
            }
            if (target == null) {
                JSONObject screen = captureScreen(p);
                JSONArray candidates = new JSONArray();
                List<AccessibilityNodeInfo> editables = new ArrayList<>();
                walk(getActiveRoot(displayId), n -> {
                    if (n.isEditable()) editables.add(n);
                    return editables.size() < 8;
                });
                for (AccessibilityNodeInfo e : editables) candidates.put(candidateJson(e, null));
                throw BridgeException.notSent("no_focused_field", "No input field is focused.")
                        .put("candidates", candidates)
                        .put("screen", screen);
            }
        }
        if (!target.isEnabled()) {
            throw BridgeException.notSent("node_disabled", "The field is disabled.").withScreen();
        }

        // Typing has no touch point; the cursor only goes to the field it is about to fill.
        if (!isBg(displayId)) aimCursorAt(target, true);

        Snapshot before = snapshot(displayId);
        boolean imeBefore = imeBounds(windowsSafe(displayId)) != null;
        boolean password = isPasswordNode(target);
        String valueBefore = password ? "" : realText(target);
        JSONObject out = new JSONObject();
        long at = now();

        if (!target.isFocused()) {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            if (!waitFocused(target, 300)) {
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                waitFocused(target, 400);
            }
        }

        boolean matches = true;
        if (text != null) {
            if (append && password) {
                throw BridgeException.notSent("append_unsupported",
                        "append is not available on password fields, whose content cannot be read.");
            }
            String finalText = append ? valueBefore + text : text;
            at = now();
            boolean ok = setTextHumanized(target, finalText, password);
            long took = now() - at;
            String method = "set_text";
            if (!ok) {
                if (took > SLOW_ACTION_MS) {
                    throw BridgeException.unknown("action_timeout",
                            "The app took " + took + "ms to refuse the text; it may still have been set.")
                            .withScreen();
                }
                at = now();
                ok = commitViaIme(target, text, append, displayId);
                method = "ime_commit";
            }
            if (!ok && isBg(displayId)) {
                return pasteViaClipboard(text, append, submit, displayId, p);
            }
            if (!ok) {
                throw BridgeException.notSent("set_text_failed",
                        "The field accepted neither ACTION_SET_TEXT nor an input-connection commit.")
                        .withScreen();
            }
            out.put("method", method);

            // The field updates asynchronously; give it a moment before judging.
            String expected = normalize(finalText);
            String value = null;
            boolean gone = false;
            long end = now() + 500;
            while (true) {
                if (!target.refresh()) {
                    gone = true;
                    break;
                }
                value = realText(target);
                matches = password
                        ? value.codePointCount(0, value.length()) == finalText.codePointCount(0, finalText.length())
                        : normalize(value).equals(expected);
                if (matches || now() >= end) break;
                sleep(50);
            }
            if (gone) {
                matches = false;
                out.put("value_matches", JSONObject.NULL);
                out.put("field_gone", true);
            } else {
                if (password) out.put("value_masked", true);
                else out.put("value", clip(value, 500));
                out.put("value_matches", matches);
            }
            if (!password && !valueBefore.trim().isEmpty()) {
                out.put("value_before", clip(valueBefore, 2000));
            }
            out.put("outcome", BridgeException.SENT);
        }

        if (submit) {
            String reason = null;
            String method = null;
            ImeState ime = null;
            if (text != null && !matches) {
                reason = "value_mismatch";
            } else {
                target.refresh();
                ime = imeState(target, 500, displayId);
                boolean imeEnter = Build.VERSION.SDK_INT >= 30
                        && hasAction(target, AccessibilityAction.ACTION_IME_ENTER.getId());
                // A multiline field (a chat box) turns "enter" into a newline;
                // only a real editor action counts as submit.
                boolean real = ime.known
                        ? isRealImeAction(ime.action) && !ime.noEnter
                        : imeEnter && !target.isMultiLine();
                if (!real) reason = "no_ime_action";
                else if (imeEnter) method = "ime_enter";
                else if (ime.known && ime.connection != null) method = "editor_action";
                else reason = "no_ime_action";
            }
            if (ime != null && ime.known) {
                out.put("ime_action", imeActionName(ime.action));
                if (ime.noEnter) out.put("ime_no_enter_action", true);
            }

            if (method == null) {
                out.put("submit_sent", false);
                out.put("submit_reason", reason);
                if (text == null) {
                    throw BridgeException.notSent("no_ime_action",
                            "This field has no IME submit action.").withScreen();
                }
            } else {
                String valueAtSubmit = password ? "" : realText(target);
                at = now();
                boolean ok;
                if ("ime_enter".equals(method)) {
                    ok = target.performAction(AccessibilityAction.ACTION_IME_ENTER.getId());
                } else {
                    ime.connection.performEditorAction(ime.action);
                    ok = true;
                }
                long took = now() - at;
                if (!ok && took > SLOW_ACTION_MS) {
                    throw BridgeException.unknown("action_timeout",
                            "The app took " + took + "ms to refuse the submit; it may still have run.")
                            .withScreen();
                }
                out.put("submit_sent", ok);
                if (!ok) {
                    out.put("submit_reason", "ime_action_failed");
                    if (text == null) {
                        throw BridgeException.notSent("ime_action_failed",
                                "The field refused its IME action.").withScreen();
                    }
                } else {
                    out.put("submit_method", method);
                    out.put("outcome", BridgeException.SENT);
                    settle(at, SETTLE_QUIET_MS, SETTLE_MAX_MS);
                    refreshCache();
                    Snapshot after = snapshot(displayId);
                    String effect;
                    if (!eq(before.fgPkg, after.fgPkg)) effect = "app_changed";
                    else if (!before.sameWindow(after)) effect = "window_changed";
                    else if (!target.refresh() || !target.isVisibleToUser()) effect = "field_gone";
                    else if (!password && !valueAtSubmit.trim().isEmpty() && realText(target).trim().isEmpty()) {
                        effect = "field_cleared";
                    } else if (!target.isFocused()) effect = "focus_moved";
                    else if (imeBefore && imeBounds(windowsSafe(displayId)) == null) effect = "ime_hidden";
                    else effect = "none_observed";
                    out.put("submit_effect", effect);
                }
            }
        }

        finishAction(out, before, at, p);
        return out;
    }

    // ---------------------------------------------------------------- scroll

    private static int specificScrollAction(String dir) {
        switch (dir) {
            case "up":
                return android.R.id.accessibilityActionScrollUp;
            case "left":
                return android.R.id.accessibilityActionScrollLeft;
            case "right":
                return android.R.id.accessibilityActionScrollRight;
            default:
                return android.R.id.accessibilityActionScrollDown;
        }
    }

    private static int genericScrollAction(String dir) {
        return ("up".equals(dir) || "left".equals(dir))
                ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
    }

    private static boolean hasAnyScrollAction(AccessibilityNodeInfo n) {
        for (AccessibilityAction a : n.getActionList()) {
            int id = a.getId();
            if (id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    || id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    || id == android.R.id.accessibilityActionScrollUp
                    || id == android.R.id.accessibilityActionScrollDown
                    || id == android.R.id.accessibilityActionScrollLeft
                    || id == android.R.id.accessibilityActionScrollRight) {
                return true;
            }
        }
        return false;
    }

    /** TRUE vertical, FALSE horizontal, null when it scrolls both ways. */
    private static Boolean scrollsVertically(AccessibilityNodeInfo n) {
        boolean v = hasAction(n, android.R.id.accessibilityActionScrollDown)
                || hasAction(n, android.R.id.accessibilityActionScrollUp);
        boolean h = hasAction(n, android.R.id.accessibilityActionScrollLeft)
                || hasAction(n, android.R.id.accessibilityActionScrollRight);
        if (v && h) return null;
        if (v) return Boolean.TRUE;
        if (h) return Boolean.FALSE;
        // Lists only offer forward/backward, which a horizontal pager would
        // happily take for "down".
        AccessibilityNodeInfo.CollectionInfo ci = n.getCollectionInfo();
        if (ci != null && ci.getRowCount() <= 1 && ci.getColumnCount() > 1) return Boolean.FALSE;
        String cls = n.getClassName() == null ? "" : n.getClassName().toString();
        if (cls.contains("ViewPager") || cls.contains("HorizontalScrollView")) return Boolean.FALSE;
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        if (b.width() > b.height() * 2) return Boolean.FALSE;
        return Boolean.TRUE;
    }

    private static int scrollActionFor(AccessibilityNodeInfo n, String dir) {
        if (hasAction(n, specificScrollAction(dir))) return specificScrollAction(dir);
        if (hasAction(n, genericScrollAction(dir))) return genericScrollAction(dir);
        return 0;
    }

    /**
     * Picks what to scroll when the caller named no node: the largest container
     * that can still move in this direction. Nested scrolling is common (a
     * collapsing header around a list), and the outer container runs out long
     * before the list inside it does.
     */
    private static AccessibilityNodeInfo pickScrollable(AccessibilityNodeInfo root, final String dir) {
        final boolean vertical = dir.equals("down") || dir.equals("up");
        // [0] can scroll this way, [1] offers no scroll actions at all (gesture only), [2] exhausted
        final AccessibilityNodeInfo[] best = new AccessibilityNodeInfo[3];
        final long[] bestArea = new long[3];
        final Rect b = new Rect();
        walk(root, n -> {
            if (!n.isScrollable() || !n.isEnabled()) return true;
            Boolean v = scrollsVertically(n);
            if (v != null && v != vertical) return true;
            int slot = scrollActionFor(n, dir) != 0 ? 0 : hasAnyScrollAction(n) ? 2 : 1;
            n.getBoundsInScreen(b);
            long area = (long) b.width() * b.height();
            // On a tie the inner container wins: it is the one holding the content.
            if (area >= bestArea[slot]) {
                bestArea[slot] = area;
                best[slot] = n;
            }
            return true;
        });
        return best[0] != null ? best[0] : best[1] != null ? best[1] : best[2];
    }

    private static final class Scan {
        AccessibilityNodeInfo match;
        String matched;
        int fingerprint = 17;
    }

    /**
     * One pass that both looks for text and fingerprints what is visible.
     * Editable nodes never match: a search box holding the query is not a result.
     * When exact is false, an exact match still wins over an earlier substring match.
     */
    private static Scan scan(AccessibilityNodeInfo root, String needle, boolean exact) {
        final Scan s = new Scan();
        final String q = needle == null ? null : needle.trim().toLowerCase(Locale.ROOT);
        final Rect r = new Rect();
        final boolean[] exactHit = {false};
        walk(root, n -> {
            CharSequence t = n.getText();
            CharSequence d = n.getContentDescription();
            n.getBoundsInScreen(r);
            int h = s.fingerprint;
            h = 31 * h + (t == null ? 0 : t.toString().hashCode());
            h = 31 * h + (d == null ? 0 : d.toString().hashCode());
            h = 31 * h + r.left;
            h = 31 * h + r.top;
            h = 31 * h + r.right;
            h = 31 * h + r.bottom;
            s.fingerprint = h;
            if (q != null && !exactHit[0] && !n.isEditable()) {
                String[] td = shownText(n);
                String tl = td[0].toLowerCase(Locale.ROOT);
                String dl = td[1].toLowerCase(Locale.ROOT);
                if (tl.equals(q)) {
                    s.match = n;
                    s.matched = td[0];
                    exactHit[0] = true;
                } else if (dl.equals(q)) {
                    s.match = n;
                    s.matched = td[1];
                    exactHit[0] = true;
                } else if (!exact && s.match == null) {
                    if (tl.contains(q)) {
                        s.match = n;
                        s.matched = td[0];
                    } else if (dl.contains(q)) {
                        s.match = n;
                        s.matched = td[1];
                    }
                }
            }
            return true;
        });
        return s;
    }

    private static final class Step {
        /** False when the list had already run out in this direction and nothing was sent. */
        boolean delivered;
        /** Whether content moved; null when only a tree comparison can tell. */
        Boolean moved;
        String method;
    }

    private Step scrollStep(AccessibilityNodeInfo node, String dir, int displayId) throws BridgeException {
        Step step = new Step();
        if (node != null) {
            int action = scrollActionFor(node, dir);
            if (action != 0) {
                if (!isBg(displayId)) aimCursorAt(node, false);
                long at = now();
                boolean ok = node.performAction(action);
                long took = now() - at;
                if (ok && !isBg(displayId)) cursorNudgeNode(node, dir);
                if (!ok && took > SLOW_ACTION_MS) {
                    throw BridgeException.unknown("action_timeout",
                            "The app took " + took + "ms to refuse the scroll; it may still have moved.")
                            .withScreen();
                }
                step.delivered = true;
                step.moved = ok;
                step.method = "accessibility_scroll";
                return step;
            }
            if (hasAnyScrollAction(node)) {
                // The view drops the action for a direction it cannot scroll any further.
                step.delivered = false;
                step.moved = false;
                step.method = "accessibility_scroll";
                return step;
            }
        }

        // Gesture fallback, kept inside the scrolling area and off the keyboard:
        // a swipe across Gboard would glide-type.
        List<AccessibilityWindowInfo> ws = windowsSafe(displayId);
        int[] size = screenSize(displayId);
        Rect area = new Rect();
        int windowId = -1;
        if (node != null) {
            node.getBoundsInScreen(area);
            windowId = node.getWindowId();
        } else {
            AccessibilityNodeInfo root = getActiveRoot(displayId);
            if (root != null) {
                root.getBoundsInScreen(area);
                windowId = root.getWindowId();
            } else {
                area.set(0, 0, size[0], size[1]);
            }
        }
        if (!area.intersect(0, 0, size[0], size[1])) area.setEmpty();
        Rect ime = imeBounds(ws);
        if (ime != null && Rect.intersects(area, ime)) {
            if (ime.top > area.top) area.bottom = Math.min(area.bottom, ime.top);
            else area.setEmpty();
        }
        if (area.width() < 200 || area.height() < 240) {
            throw BridgeException.notSent("no_scroll_area",
                    "There is no room to swipe outside the keyboard.").withScreen();
        }
        int x1 = area.centerX(), x2 = area.centerX(), y1 = area.centerY(), y2 = area.centerY();
        int near = 28, far = 72;
        switch (dir) {
            case "up":
                y1 = area.top + area.height() * near / 100;
                y2 = area.top + area.height() * far / 100;
                break;
            case "left":
                x1 = area.left + area.width() * 20 / 100;
                x2 = area.left + area.width() * 80 / 100;
                break;
            case "right":
                x1 = area.left + area.width() * 80 / 100;
                x2 = area.left + area.width() * 20 / 100;
                break;
            default:
                y1 = area.top + area.height() * far / 100;
                y2 = area.top + area.height() * near / 100;
        }
        if (!isBg(displayId)) aimCursor(x1, y1);
        rejectIfCovered(x1, y1, windowId, false, displayId);
        rejectIfCovered(x2, y2, windowId, false, displayId);
        if (!isBg(displayId)) cursorDrag(x1, y1, x2, y2, 350);
        requireCompleted(swipe(x1, y1, x2, y2, 350, displayId));
        step.delivered = true;
        step.moved = null;
        step.method = "gesture_swipe";
        return step;
    }

    public JSONObject scroll(JSONObject p, long deadline) throws Exception {
        if (p.has("x1") || p.has("y1") || p.has("x2") || p.has("y2")) return coordinateSwipe(p);

        String dir = p.optString("direction", "down").toLowerCase(Locale.ROOT);
        if (!dir.equals("down") && !dir.equals("up") && !dir.equals("left") && !dir.equals("right")) {
            throw BridgeException.notSent("invalid_args", "direction must be down, up, left or right.");
        }
        String untilText = optStr(p, "until_text");
        boolean exact = p.optBoolean("exact", false);
        int maxScrolls = Math.max(1, Math.min(p.optInt("max_scrolls", 8), 25));
        Integer nodeId = optInt(p, "node_id");
        int displayId = displayId(p);
        guardInput(false, displayId);

        AccessibilityNodeInfo root = getActiveRoot(displayId);
        AccessibilityNodeInfo node;
        if (nodeId != null) {
            node = resolveNode(nodeId, displayId);
            if (!node.isScrollable()) {
                throw BridgeException.notSent("not_scrollable", "node_id " + nodeId + " is not scrollable.")
                        .withScreen();
            }
        } else {
            node = pickScrollable(root, dir);
        }

        Snapshot before = snapshot(displayId);
        JSONObject out = new JSONObject();
        long loopEnd = Math.min(now() + SCROLL_LOOP_BUDGET_MS, deadline - TREE_RESERVE_MS);
        long at = now();
        int scrolls = 0;
        boolean reachedEnd = false;
        boolean budgetExhausted = false;
        String method = null;
        String stoppedBy = null;

        Scan seen = scan(root, untilText, exact);
        boolean found = untilText != null && seen.match != null;
        int rounds = untilText != null ? maxScrolls : 1;

        while (!found && scrolls < rounds) {
            // One more round costs a glide, the swipe and the settle after it.
            if (scrolls > 0 && now() + 1500 > loopEnd) {
                budgetExhausted = true;
                break;
            }
            Step step;
            try {
                step = scrollStep(node, dir, displayId);
            } catch (BridgeException e) {
                // Earlier scrolls already moved the screen; report where it stopped.
                if (scrolls == 0) throw e;
                stoppedBy = e.code;
                break;
            }
            method = step.method;
            if (!step.delivered) {
                reachedEnd = true;
                break;
            }
            scrolls++;
            at = now();
            boolean last = untilText == null;
            if (last && !p.optBoolean("return_tree", true)) {
                if (Boolean.FALSE.equals(step.moved)) reachedEnd = true;
                break;
            }
            settle(at, 200, 900);
            if (untilText != null) {
                Humanize.pauseBeforeAction(this, foregroundPackage(displayId));
            }
            refreshCache();
            root = getActiveRoot(displayId);
            Scan after = scan(root, untilText, exact);
            if (untilText != null && after.match != null) {
                seen = after;
                found = true;
                break;
            }
            if (Boolean.FALSE.equals(step.moved) || after.fingerprint == seen.fingerprint) {
                reachedEnd = true;
                break;
            }
            seen = after;
            if (nodeId == null) node = pickScrollable(root, dir);
            else if (!node.refresh()) node = null;
        }

        if (scrolls == 0 && !found) {
            // Already at the end: no input went out, and saying "sent" would be a lie.
            throw BridgeException.notSent("reached_end",
                            "Nothing scrolled: the content is already at its " + dir + " end.")
                    .put("reached_end", true)
                    .put("scrolls", 0)
                    .withScreen();
        }
        out.put("outcome", BridgeException.SENT);
        out.put("scrolls", scrolls);
        if (method != null) out.put("method", method);
        if (reachedEnd) out.put("reached_end", true);
        if (budgetExhausted) out.put("budget_exhausted", true);
        if (stoppedBy != null) out.put("stopped_by", stoppedBy);
        if (untilText != null) {
            out.put("found", found);
            if (!found && !reachedEnd && !budgetExhausted && stoppedBy == null) {
                out.put("max_scrolls_reached", true);
            }
        }

        AccessibilityNodeInfo match = found ? seen.match : null;
        String matched = found ? seen.matched : null;
        if (p.optBoolean("return_tree", true)) {
            finishAction(out, before, at, p);
        } else if (match != null) {
            // The match needs an id from a live generation to be clickable.
            captureScreen(p);
        }
        if (match != null && match.refresh()) out.put("match", matchJson(match, matched));
        return out;
    }

    private JSONObject coordinateSwipe(JSONObject p) throws Exception {
        Integer x1 = optInt(p, "x1"), y1 = optInt(p, "y1"), x2 = optInt(p, "x2"), y2 = optInt(p, "y2");
        if (x1 == null || y1 == null || x2 == null || y2 == null) {
            throw BridgeException.notSent("invalid_args", "A coordinate swipe needs x1, y1, x2 and y2.");
        }
        int duration = Math.max(50, Math.min(p.optInt("duration_ms", 300), 3000));
        int displayId = displayId(p);
        guardInput(true, displayId);
        int[] size = screenSize(displayId);
        for (int[] pt : new int[][] {{x1, y1}, {x2, y2}}) {
            if (pt[0] < 0 || pt[1] < 0 || pt[0] >= size[0] || pt[1] >= size[1]) {
                throw BridgeException.notSent("out_of_bounds", "(" + pt[0] + "," + pt[1]
                        + ") is outside the " + size[0] + "x" + size[1] + " screen.");
            }
        }
        if (!isBg(displayId)) aimCursor(x1, y1);
        rejectIfCovered(x1, y1, -1, false, displayId);
        Snapshot before = snapshot(displayId);
        if (!isBg(displayId)) cursorDrag(x1, y1, x2, y2, duration);
        long at = now();
        requireCompleted(swipe(x1, y1, x2, y2, duration, displayId));
        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("method", "gesture_swipe_xy");
        out.put("duration_ms", duration);
        finishAction(out, before, now(), p);
        return out;
    }

    // ---------------------------------------------------------------- wait

    public JSONObject waitFor(JSONObject p, long deadline) throws Exception {
        String text = optStr(p, "text");
        String textGone = optStr(p, "text_gone");
        String pkg = optStr(p, "package");
        boolean exact = p.optBoolean("exact", false);
        if (text == null && textGone == null && pkg == null) {
            throw BridgeException.failed("invalid_args", "Provide text, text_gone or package.");
        }
        int displayId = displayId(p);
        long timeout = Math.max(0, Math.min(p.optLong("timeout_ms", 5000), WAIT_MAX_MS));
        long start = now();
        long end = Math.min(start + timeout, deadline - TREE_RESERVE_MS);

        boolean matched = false;
        Scan hit = null;
        while (true) {
            refreshCache();
            // A wait can outlast the app it started in; matching text inside a
            // protected app would leak its screen one guess at a time.
            guardScreen(false, displayId);
            AccessibilityNodeInfo root = getActiveRoot(displayId);
            boolean ok = true;
            Scan s = null;
            if (pkg != null && !pkg.equals(foregroundPackage(displayId))) ok = false;
            if (ok && text != null) {
                s = scan(root, text, exact);
                if (s.match == null) ok = false;
            }
            if (ok && textGone != null && scan(root, textGone, exact).match != null) ok = false;
            if (ok) {
                matched = true;
                hit = s;
                break;
            }
            if (now() >= end) break;
            sleep(Math.min(250, Math.max(1, end - now())));
        }

        JSONObject out = new JSONObject();
        out.put("matched", matched);
        if (!matched) out.put("budget_exhausted", true);
        out.put("waited_ms", now() - start);
        if (p.optBoolean("return_tree", true)) {
            steadyScreen(displayId);
            out.put("screen", captureScreen(p));
        } else if (hit != null) {
            captureScreen(p);
        }
        if (hit != null && hit.match != null && hit.match.refresh()) {
            out.put("match", matchJson(hit.match, hit.matched));
        }
        return out;
    }

    // ---------------------------------------------------------------- global actions

    public JSONObject performGlobal(JSONObject p) throws Exception {
        if (isBg(displayId(p))) {
            throw BridgeException.notSent("unsupported_display_action",
                    "Global actions apply to the main display only.");
        }
        String a = p.optString("action", "").toLowerCase(Locale.ROOT);
        JSONObject out = new JSONObject();
        if ("wake".equals(a)) {
            boolean wasOn = isScreenOn();
            boolean on = wasOn || wakeScreen(this);
            if (!on) {
                throw BridgeException.notSent("wake_failed",
                        "The screen stayed off: this device does not let a background service wake it.")
                        .put("screen_on", false);
            }
            out.put("outcome", BridgeException.SENT);
            out.put("screen_on", true);
            if (wasOn) out.put("already_on", true);
            out.put("is_locked", isLocked());
            return out;
        }
        if ("unlock".equals(a)) return unlockPhone();
        int code;
        if ("back".equals(a)) code = GLOBAL_ACTION_BACK;
        else if ("home".equals(a)) code = GLOBAL_ACTION_HOME;
        else if ("recents".equals(a)) code = GLOBAL_ACTION_RECENTS;
        else if ("notifications".equals(a)) code = GLOBAL_ACTION_NOTIFICATIONS;
        else throw BridgeException.notSent("invalid_args",
                "Unsupported global action: " + a + " (use back, home, recents, notifications, wake or unlock)");

        if (!isScreenOn()) throw BridgeException.notSent("screen_off", "The screen is off.");
        Snapshot before = snapshot();
        long at = now();
        if (!performGlobalAction(code)) {
            throw BridgeException.notSent("global_action_failed", "The system refused the " + a + " action.");
        }
        out.put("outcome", BridgeException.SENT);
        out.put("action", a);
        finishAction(out, before, at, p);
        return out;
    }

    /**
     * Fork humanize typing: fill progressively in small chunks with irregular
     * delays instead of one instant ACTION_SET_TEXT. Password fields and
     * humanize-off keep the single set. Returns false only if the first set
     * is refused, so the caller's IME fallback still runs.
     */
    private boolean setTextHumanized(AccessibilityNodeInfo target, String finalText, boolean password) {
        int level = Humanize.level(this);
        if (level == Humanize.OFF || password || finalText.length() <= 2) {
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText);
            return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        }
        int i = 0;
        while (i < finalText.length()) {
            int end = Math.min(finalText.length(), i + Humanize.typeChunkChars(level));
            if (end < finalText.length() && Character.isHighSurrogate(finalText.charAt(end - 1))) end++;
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    finalText.substring(0, end));
            if (!target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                if (i == 0) return false;
                Bundle all = new Bundle();
                all.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText);
                return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, all);
            }
            i = end;
            if (i < finalText.length()) sleep(Humanize.typeChunkDelayMs(level));
        }
        return true;
    }

    /**
     * Fork auto-unlock (opt-in, default off): wake, swipe up, then tap the
     * lock-screen keypad / fill the password field with the PIN the user
     * stored in settings (Keystore-encrypted, see UnlockStore). The PIN is
     * never logged or returned. Three failures wipe it and disable the
     * feature, so a wrong PIN cannot lock the phone out.
     */
    public JSONObject unlockPhone() throws Exception {
        JSONObject out = new JSONObject();
        if (!isLocked()) {
            out.put("outcome", BridgeException.SENT);
            out.put("is_locked", false);
            out.put("already_unlocked", true);
            return out;
        }
        if (!UnlockStore.enabled(this)) {
            throw BridgeException.notSent("auto_unlock_off",
                    "The phone is locked and auto-unlock is off. The user can enable it in "
                    + "DroidPod settings and store the lock PIN there; until then only the "
                    + "user can unlock the phone.");
        }
        String pin = UnlockStore.readPin(this);
        if (pin == null || pin.isEmpty()) {
            throw BridgeException.notSent("auto_unlock_off",
                    "Auto-unlock is on but no usable PIN is stored; the user must set it again in DroidPod settings.");
        }
        wakeScreen(this);
        sleep(600);
        int[] size = screenSize();
        swipe(size[0] / 2, (int) (size[1] * 0.82), size[0] / 2, (int) (size[1] * 0.35),
                320, Display.DEFAULT_DISPLAY);
        sleep(900);
        boolean entered = enterPinOnKeyguard(pin);
        long end = now() + 4000;
        while (isLocked() && now() < end) sleep(200);
        if (!isLocked()) {
            UnlockStore.noteSuccess(this);
            out.put("outcome", BridgeException.SENT);
            out.put("is_locked", false);
            out.put("unlocked", true);
            return out;
        }
        int failures = UnlockStore.noteFailure(this);
        boolean wiped = failures >= UnlockStore.MAX_FAILURES;
        if (wiped) notifyAutoUnlockDisabled();
        throw BridgeException.notSent("unlock_failed",
                "Auto-unlock did not unlock the phone (entered=" + entered + ", failures="
                + failures + (wiped ? "; stored PIN wiped, feature disabled" : "")
                + "). Do not retry in a loop; ask the user to unlock or check the PIN in settings.")
                .put("is_locked", true);
    }

    private void notifyAutoUnlockDisabled() {
        try {
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            android.app.Notification n = new android.app.Notification.Builder(this, BridgeService.ALERT_CHANNEL_ID)
                    .setContentTitle("自动解锁已停用")
                    .setContentText("连续解锁失败，保存的 PIN 已清除。请在 DroidPod 设置里重新开启自动解锁。")
                    .setSmallIcon(R.drawable.ic_stat_droidpod)
                    .setAutoCancel(true)
                    .setTimeoutAfter(6 * 60 * 60 * 1000L)
                    .build();
            nm.notify(4242, n);
        } catch (Exception ignored) {
        }
    }

    /** Taps keypad digits by their visible labels, or fills a password field. */
    private boolean enterPinOnKeyguard(String pin) {
        AccessibilityNodeInfo root = getActiveRoot(Display.DEFAULT_DISPLAY);
        if (root != null) {
            final AccessibilityNodeInfo[] field = new AccessibilityNodeInfo[1];
            walk(root, n -> {
                if (n.isEditable() && field[0] == null) field[0] = n;
                return field[0] == null;
            });
            if (field[0] != null) {
                field[0].performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                Bundle args = new Bundle();
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, pin);
                boolean ok = field[0].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
                if (ok) {
                    sleep(300);
                    if (Build.VERSION.SDK_INT >= 30) {
                        field[0].performAction(AccessibilityAction.ACTION_IME_ENTER.getId());
                    }
                    return true;
                }
            }
        }
        for (int i = 0; i < pin.length(); i++) {
            AccessibilityNodeInfo key = findKeyguardKey(pin.substring(i, i + 1));
            if (key == null) return false;
            Rect r = new Rect();
            key.getBoundsInScreen(r);
            if (r.width() < 4 || r.height() < 4) {
                if (!key.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return false;
            } else {
                tap(r.centerX(), r.centerY(), false, Display.DEFAULT_DISPLAY);
            }
            sleep(180 + (i % 3) * 70);
            if (!isLocked()) return true;
        }
        if (isLocked()) {
            for (String label : new String[] {"OK", "确认", "Enter", "完成"}) {
                AccessibilityNodeInfo ok = findKeyguardKey(label);
                if (ok != null) {
                    ok.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    break;
                }
            }
        }
        return true;
    }

    private AccessibilityNodeInfo findKeyguardKey(String label) {
        AccessibilityNodeInfo root = getActiveRoot(Display.DEFAULT_DISPLAY);
        if (root == null) return null;
        final AccessibilityNodeInfo[] found = new AccessibilityNodeInfo[1];
        walk(root, n -> {
            String[] td = shownText(n);
            if (label.equals(td[0].trim()) || label.equals(td[1].trim())) {
                found[0] = n;
                return false;
            }
            return true;
        });
        return found[0];
    }

    /**
     * Tries to turn the screen on and reports whether it actually came on.
     * ACQUIRE_CAUSES_WAKEUP is gated by the TURN_SCREEN_ON app-op since Android 13.
     */
    @SuppressWarnings("deprecation")
    public static boolean wakeScreen(Context ctx) {
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        if (pm == null) return false;
        if (pm.isInteractive()) return true;
        try {
            PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.FULL_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP
                            | PowerManager.ON_AFTER_RELEASE,
                    "DroidPod:WakeLock");
            wl.acquire(3000);
            long end = now() + 1500;
            while (!pm.isInteractive() && now() < end) sleep(50);
            try {
                wl.release();
            } catch (RuntimeException ignored) {
            }
        } catch (Exception ignored) {
        }
        return pm.isInteractive();
    }
}
