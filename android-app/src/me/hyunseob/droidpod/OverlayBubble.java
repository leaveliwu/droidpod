package me.hyunseob.droidpod;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.nio.ByteBuffer;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Stage 5 floating ball + card (Mika capsule metrics: 40dp ball,
 * 12dp edge margin, card at most 58% of screen height, mini preview
 * ~104dp; ours is a preview-only window so it stays smaller than
 * Mika's 322dp card): while the background
 * display works, a small capsule floats over the main screen saying so;
 * tapping it expands a Mika-style task card: title row (app + state),
 * mini live preview decoding the scrcpy H.264 stream (polled in
 * packets over the sealed control link) beside the step list, and a
 * one-line message input at the bottom. The preview is view-only;
 * there is no take-over (removed 2026-12-14, the person found it
 * useless and mis-tap prone).
 *
 * The overlay is excluded from accessibility (importantForAccessibility
 * = NO_HIDE_DESCENDANTS) so agents never read or tap it, and it only
 * appears when the person enabled it and granted SYSTEM_ALERT_WINDOW.
 */
final class OverlayBubble {
    private static final String TAG = "OverlayBubble";
    private static final Handler UI = new Handler(Looper.getMainLooper());

    private static Context app;
    private static WindowManager wm;
    private static View capsule;
    private static TextView capsuleText;
    private static TextView capsuleBadge;
    private static boolean capsuleTucked;
    private static boolean capsuleLeft = true;
    private static String lastStateKey = "";
    private static TextView stepsText;
    private static ScrollView stepsScroll;
    private static String lastSteps = "";
    private static View expanded;
    private static FrameLayout expandedRoot;
    private static LinearLayout expandedBox;
    private static View agentChooser;
    private static TextView expandedStatus;
    private static TextView expandedDetail;
    private static EditText messageInput;
    private static TextView sentHint;
    private static SurfaceView surface;
    private static volatile boolean expandedShown;
    private static volatile boolean decoderRunning;
    private static volatile int videoW, videoH;
    private static String currentPkg = "";
    private static boolean recovering;
    private static boolean running;
    private static long runningSinceMs;
    private static String draft = "";
    // Remembered expanded-card position (window x/y); -1 = not placed yet.
    private static int expandedX = -1;
    private static int expandedY = -1;
    private static View stopButton;

    private OverlayBubble() {
    }

    static boolean enabled(Context ctx) {
        return ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE)
                .getBoolean(Prefs.KEY_OVERLAY_BUBBLE, true);
    }

    static void setEnabled(Context ctx, boolean on) {
        ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(Prefs.KEY_OVERLAY_BUBBLE, on).apply();
        if (!on) UI.post(OverlayBubble::hideAll);
    }

    /** Called by the watchdog poll with the background display state. */
    static void update(Context ctx, boolean runningNow, boolean recoveringNow,
                       String pkg, String startedAtRfc3339) {
        app = ctx.getApplicationContext();
        recovering = recoveringNow;
        running = runningNow;
        if (pkg != null && !pkg.isEmpty()) currentPkg = pkg;
        long started = parseRfc3339(startedAtRfc3339);
        if (runningNow && started > 0) runningSinceMs = started;
        if (!runningNow && !recoveringNow) runningSinceMs = 0;
        boolean show = (runningNow || recoveringNow) && enabled(app)
                && Settings.canDrawOverlays(app);
        UI.post(() -> {
            if (!show) {
                hideAll();
                return;
            }
            if (expandedShown) {
                setStatus();
            } else {
                showCapsule();
            }
        });
    }

    private static String statusLine() {
        String name = currentPkg.isEmpty() ? "后台屏幕" : appLabel(currentPkg);
        return recovering ? "恢复中 · " + name : "后台 · " + name;
    }

    private static String expandedLine() {
        String name = currentPkg.isEmpty() ? "后台屏幕" : appLabel(currentPkg);
        if (recovering) return "后台恢复中 · " + name;
        return running ? "后台工作中 · " + name : "后台已断开 · " + name;
    }

    /** Mika-style status detail: what it is doing, last agent action, run time. */
    private static String detailLine() {
        StringBuilder sb = new StringBuilder();
        if (runningSinceMs > 0) {
            long sec = Math.max(0, (System.currentTimeMillis() - runningSinceMs) / 1000);
            sb.append("已运行 ").append(sec >= 3600
                    ? (sec / 3600) + " 小时 " + (sec % 3600 / 60) + " 分"
                    : sec >= 60 ? (sec / 60) + " 分 " + (sec % 60) + " 秒"
                    : sec + " 秒");
        }
        int unread = app == null ? 0 : UserMessages.unreadCount(app);
        if (unread > 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(unread).append(" 条待读");
        }
        return sb.toString();
    }

    private static long parseRfc3339(String s) {
        if (s == null || s.isEmpty()) return 0;
        try {
            return java.time.Instant.parse(s).toEpochMilli();
        } catch (Exception e) {
            return 0;
        }
    }

    private static String appLabel(String pkg) {
        try {
            return app.getPackageManager()
                    .getApplicationLabel(app.getPackageManager().getApplicationInfo(pkg, 0))
                    .toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    private static WindowManager.LayoutParams params(int w, int h) {
        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                w, h, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.START;
        return p;
    }

    /**
     * Expanded window params: an independent card-sized window, NOT a
     * full-screen modal layer. FLAG_NOT_TOUCH_MODAL lets every touch
     * outside the card fall through to the app underneath, so the main
     * screen stays fully usable while the card is expanded; only the
     * card itself eats touches. Focusable so the message input can
     * take the keyboard (hidden until tapped); ADJUST_PAN slides the
     * card up when the keyboard opens instead of resizing it.
     */
    private static WindowManager.LayoutParams expandedParams(int w, int h, int x, int y) {
        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                w, h, type,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.START;
        p.x = x;
        p.y = y;
        p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN;
        return p;
    }

    /** Clamp a card position inside the current screen (any rotation). */
    private static int[] clampCard(int x, int y, int cardW, int cardH) {
        android.util.DisplayMetrics dm = app.getResources().getDisplayMetrics();
        int maxX = Math.max(0, dm.widthPixels - cardW);
        int maxY = Math.max(0, dm.heightPixels - cardH);
        return new int[]{Math.max(0, Math.min(x, maxX)), Math.max(0, Math.min(y, maxY))};
    }

    /**
     * Mika-style icon button, vector-drawn, no text: SHRINK is two
     * diagonal arrows pointing into the centre (collapse to the ball);
     * STOP is a filled square (terminate the background task).
     */
    private static final class IconButton extends View {
        static final int SHRINK = 0;
        static final int STOP = 1;
        private final int kind;
        private final android.graphics.Paint paint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

        IconButton(Context ctx, int kind) {
            super(ctx);
            this.kind = kind;
            setClickable(true);
            setBackground(chip(FILL, GLASS_EDGE, 16));
        }

        @Override
        protected void onDraw(android.graphics.Canvas c) {
            super.onDraw(c);
            float w = getWidth(), h = getHeight();
            paint.setColor(isEnabled() ? INK : INK3);
            if (kind == STOP) {
                float side = Math.min(w, h) * 0.34f;
                paint.setStyle(android.graphics.Paint.Style.FILL);
                c.drawRoundRect((w - side) / 2, (h - side) / 2,
                        (w + side) / 2, (h + side) / 2, dp(2), dp(2), paint);
                return;
            }
            // Shrink: arrows from top-right and bottom-left corners
            // pointing diagonally inward, Mika expand/shrink glyph.
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            float m = Math.min(w, h) * 0.30f;      // corner inset
            float tip = Math.min(w, h) * 0.16f;    // arrowhead length
            // Top-right arrow: shaft from corner toward centre.
            c.drawLine(w - m, m, w / 2 + tip * 0.4f, h / 2 - tip * 0.4f, paint);
            c.drawLine(w / 2 + tip * 0.4f, h / 2 - tip * 0.4f,
                    w / 2 + tip * 0.4f + tip, h / 2 - tip * 0.4f, paint);
            c.drawLine(w / 2 + tip * 0.4f, h / 2 - tip * 0.4f,
                    w / 2 + tip * 0.4f, h / 2 - tip * 0.4f - tip, paint);
            // Bottom-left arrow, mirrored.
            c.drawLine(m, h - m, w / 2 - tip * 0.4f, h / 2 + tip * 0.4f, paint);
            c.drawLine(w / 2 - tip * 0.4f, h / 2 + tip * 0.4f,
                    w / 2 - tip * 0.4f - tip, h / 2 + tip * 0.4f, paint);
            c.drawLine(w / 2 - tip * 0.4f, h / 2 + tip * 0.4f,
                    w / 2 - tip * 0.4f, h / 2 + tip * 0.4f + tip, paint);
        }
    }

    /** Terminate the background task: stop the display, clear steps,
     *  tell the agent, back to idle. */
    private static void stopTask() {
        String pkg = currentPkg;
        RpcDispatcher.clearJournal();
        lastSteps = "";
        Webhooks.dispatchAgentEvent(app, "bg_task_status", 0, pkg,
                "stopped_by_user");
        hideAll();
        new Thread(() -> {
            try {
                ControlClient.controlCall("POST", "/control/wadb",
                        new JSONObject().put("op", "bg_stop"), 8000);
            } catch (Exception ignored) {
            }
        }, "overlay-stop-task").start();
    }

    private static int dp(int v) {
        return (int) (v * app.getResources().getDisplayMetrics().density + 0.5f);
    }

    private static GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    // Mika dark glass palette (Colors.kt DarkColors + CapsuleContent.glass):
    // surface at 95% alpha, 0.5dp glassEdge hairline, 8dp float shadow.
    // No backdrop blur over other apps, so glass = near-opaque surface +
    // hairline + soft shadow.
    private static final int SURFACE = 0xF21A1A1D;
    private static final int GLASS_EDGE = 0x14FFFFFF;
    private static final int INK = 0xFFF2F2F4;
    private static final int INK2 = 0xFFA4A5AD;
    private static final int INK3 = 0xFF6C6D75;
    private static final int INK_SOFT = 0xFFC6C6CD;
    private static final int FILL = 0x14FFFFFF;
    private static final int ACCENT = 0xFF3D97FF;
    private static final int OK = 0xFF3CCF7A;
    private static final int WARN = 0xFFFFB340;

    private static GradientDrawable glass(int radiusDp) {
        GradientDrawable g = rounded(SURFACE, radiusDp);
        g.setStroke(Math.max(1, dp(1) / 2), GLASS_EDGE);
        return g;
    }

    private static GradientDrawable chip(int color, int strokeColor, int radiusDp) {
        GradientDrawable g = rounded(color, radiusDp);
        if (strokeColor != 0) g.setStroke(Math.max(1, dp(1) / 2), strokeColor);
        return g;
    }

    /** Rounded outline so elevation casts a Mika-like soft shadow and clips. */
    private static void roundOutline(View v, int radiusDp, float elevationDp) {
        final int r = dp(radiusDp);
        v.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
            }
        });
        v.setClipToOutline(true);
        v.setElevation(dp((int) elevationDp));
    }

    private static void excludeFromAccessibility(View v) {
        v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        v.setContentDescription("DroidPod 后台屏幕悬浮窗");
    }

    // Mika capsule metrics: 40dp ball in a 56dp window (shadow room),
    // 12dp edge margin, tucked sliver 20dp, idle fade to 40% after 3s
    // (CapsuleFade), snap 220ms. State change or touch wakes it.
    private static final long IDLE_FADE_MS = 3000L;
    private static final Runnable idleTask = () -> {
        if (capsule == null || expandedShown) return;
        capsule.animate().alpha(0.4f).setDuration(300).start();
        tuckCapsule();
    };

    private static void wakeCapsule() {
        UI.removeCallbacks(idleTask);
        if (capsule != null) capsule.animate().alpha(1f).setDuration(150).start();
        UI.postDelayed(idleTask, IDLE_FADE_MS);
    }

    private static void tuckCapsule() {
        if (capsule == null || capsuleTucked) return;
        if (!(capsule.getTag() instanceof WindowManager.LayoutParams)) return;
        WindowManager.LayoutParams p = (WindowManager.LayoutParams) capsule.getTag();
        int screenW = app.getResources().getDisplayMetrics().widthPixels;
        // Ball sits 8dp inside the 56dp window; leave a 20dp sliver.
        int target = capsuleLeft ? -dp(28) : screenW - dp(28);
        capsuleTucked = true;
        animateCapsuleX(p, target);
    }

    private static void untuckCapsule() {
        if (capsule == null || !capsuleTucked) return;
        if (!(capsule.getTag() instanceof WindowManager.LayoutParams)) return;
        WindowManager.LayoutParams p = (WindowManager.LayoutParams) capsule.getTag();
        int screenW = app.getResources().getDisplayMetrics().widthPixels;
        int target = capsuleLeft ? dp(4) : screenW - dp(60);
        capsuleTucked = false;
        animateCapsuleX(p, target);
    }

    private static void animateCapsuleX(WindowManager.LayoutParams p, int target) {
        android.animation.ValueAnimator anim =
                android.animation.ValueAnimator.ofInt(p.x, target);
        anim.setDuration(220);
        anim.addUpdateListener(a -> {
            p.x = (Integer) a.getAnimatedValue();
            if (capsule != null) {
                try {
                    wm.updateViewLayout(capsule, p);
                } catch (RuntimeException ignored) {
                }
            }
        });
        anim.start();
    }

    private static void showCapsule() {
        try {
            if (wm == null) wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            if (capsule == null) {
                FrameLayout ball = new FrameLayout(app);
                capsuleText = new TextView(app);
                capsuleText.setText("●");
                capsuleText.setTextColor(recovering ? WARN : OK);
                capsuleText.setTextSize(11);
                capsuleText.setGravity(Gravity.CENTER);
                GradientDrawable circle = new GradientDrawable();
                circle.setShape(GradientDrawable.OVAL);
                circle.setColor(SURFACE);
                circle.setStroke(Math.max(1, dp(1) / 2), GLASS_EDGE);
                capsuleText.setBackground(circle);
                roundOutline(capsuleText, 20, 8);
                FrameLayout.LayoutParams ballLp =
                        new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER);
                ball.addView(capsuleText, ballLp);
                // Mika badge: small accent pill with a surface ring, not a
                // big red dot (CapsuleContent.Badge: min 15dp, accent fill).
                capsuleBadge = new TextView(app);
                capsuleBadge.setTextColor(Color.WHITE);
                capsuleBadge.setTextSize(9);
                capsuleBadge.setGravity(Gravity.CENTER);
                GradientDrawable badgeBg = new GradientDrawable();
                badgeBg.setShape(GradientDrawable.OVAL);
                badgeBg.setColor(ACCENT);
                badgeBg.setStroke(dp(2), 0xFF1A1A1D);
                capsuleBadge.setBackground(badgeBg);
                capsuleBadge.setVisibility(View.GONE);
                FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
                        dp(16), dp(16), Gravity.TOP | Gravity.END);
                badgeLp.topMargin = dp(3);
                badgeLp.rightMargin = dp(3);
                ball.addView(capsuleBadge, badgeLp);
                excludeFromAccessibility(ball);
                capsule = ball;
                WindowManager.LayoutParams p = params(dp(56), dp(56));
                int screenW = app.getResources().getDisplayMetrics().widthPixels;
                p.x = capsuleLeft ? dp(4) : screenW - dp(60);
                p.y = dp(160);
                capsule.setTag(p);
                capsule.setOnTouchListener(new DragTap(p, () -> {
                    if (capsuleTucked) {
                        untuckCapsule();
                        wakeCapsule();
                        return;
                    }
                    hideCapsule();
                    showExpanded();
                }));
                wm.addView(capsule, p);
                wakeCapsule();
            }
            capsuleText.setTextColor(recovering ? WARN : OK);
            int unread = UserMessages.unreadCount(app);
            if (unread > 0) {
                capsuleBadge.setText(String.valueOf(unread));
                capsuleBadge.setVisibility(View.VISIBLE);
            } else {
                capsuleBadge.setVisibility(View.GONE);
            }
            String key = statusLine() + "|" + unread + "|" + RpcDispatcher.lastActionLine();
            if (!key.equals(lastStateKey)) {
                lastStateKey = key;
                untuckCapsule();
                wakeCapsule();
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "capsule failed: " + e.getClass().getSimpleName());
        }
    }

    private static void hideCapsule() {
        UI.removeCallbacks(idleTask);
        capsuleTucked = false;
        if (capsule != null && wm != null) {
            try {
                wm.removeView(capsule);
            } catch (RuntimeException ignored) {
            }
            capsule = null;
            capsuleText = null;
            capsuleBadge = null;
        }
    }

    /** Mika small button: 32dp, radius 16, semibold caption; secondary =
     *  fill + hairline, primary = accent pill. */
    private static Button smallButton(String text) {
        return styledButton(text, false);
    }

    private static Button styledButton(String text, boolean primary) {
        Button b = new Button(app);
        b.setText(text);
        b.setTextSize(12);
        b.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.NORMAL));
        b.setTextColor(primary ? Color.WHITE : INK);
        b.setAllCaps(false);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(10), 0, dp(10), 0);
        b.setElevation(0);
        b.setStateListAnimator(null);
        StateListDrawable bg = new StateListDrawable();
        if (primary) {
            bg.addState(new int[]{android.R.attr.state_pressed},
                    chip(0xFF2F7FE0, 0, 20));
            bg.addState(new int[]{}, chip(ACCENT, 0, 20));
        } else {
            bg.addState(new int[]{android.R.attr.state_pressed},
                    chip(0x24FFFFFF, GLASS_EDGE, 16));
            bg.addState(new int[]{}, chip(FILL, GLASS_EDGE, 16));
        }
        b.setBackground(bg);
        return b;
    }

    /**
     * Mika task-card layout: card 322dp wide (at most screen-24dp),
     * height at most 58% of screen, radius 22dp, padding 12dp.
     * Sections top to bottom, Mika order: title row (state dot +
     * app/state title 14.5sp semibold, run-time sub 12sp), then mini
     * preview (~104dp, view-only, "后台屏" label chip bottom-left like
     * Mika MiniScreen) beside the step list, then the one-line input
     * row (42dp, radius 14, circular send key), then collapse /
     * close-background-display buttons.
     */
    private static void showExpanded() {
        try {
            if (wm == null) wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            android.util.DisplayMetrics dm = app.getResources().getDisplayMetrics();
            // Adapt to the current screen (rotation/resolution): never
            // wider than the screen minus margins, height capped at
            // 58% in portrait and 86% in landscape where height is
            // scarce, with a floor so the card stays usable.
            boolean landscape = dm.widthPixels > dm.heightPixels;
            int cardW = Math.min(dp(322), dm.widthPixels - dp(24));
            int cardH = Math.min(dp(380),
                    (int) (dm.heightPixels * (landscape ? 0.86f : 0.58f)));
            cardH = Math.max(Math.min(dp(300), dm.heightPixels - dp(24)), cardH);

            LinearLayout box = new LinearLayout(app);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setBackground(glass(22));
            roundOutline(box, 22, 8);
            box.setPadding(dp(12), dp(12), dp(12), dp(12));
            box.setClickable(true); // inside taps never reach the scrim
            excludeFromAccessibility(box);

            // Title row: state dot + title, run time on the right.
            LinearLayout titleRow = new LinearLayout(app);
            titleRow.setOrientation(LinearLayout.HORIZONTAL);
            titleRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView dot = new TextView(app);
            dot.setText("●");
            dot.setTextSize(9);
            dot.setTextColor(recovering ? WARN : OK);
            titleRow.addView(dot);
            expandedStatus = new TextView(app);
            expandedStatus.setTextColor(INK);
            expandedStatus.setTextSize(14.5f);
            expandedStatus.setTypeface(android.graphics.Typeface.create(
                    "sans-serif-medium", android.graphics.Typeface.NORMAL));
            expandedStatus.setSingleLine(true);
            expandedStatus.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            titleLp.leftMargin = dp(6);
            titleRow.addView(expandedStatus, titleLp);
            expandedDetail = new TextView(app);
            expandedDetail.setTextColor(INK3);
            expandedDetail.setTextSize(12);
            expandedDetail.setGravity(Gravity.END);
            titleRow.addView(expandedDetail);
            // Right-top shrink icon (no text): collapse back to the ball.
            // There is no tap-outside-to-collapse any more; touches
            // outside the card belong to the app underneath.
            IconButton shrink = new IconButton(app, IconButton.SHRINK);
            shrink.setContentDescription("收起");
            shrink.setOnClickListener(v -> {
                hideExpanded();
                showCapsule();
            });
            LinearLayout.LayoutParams shrinkLp =
                    new LinearLayout.LayoutParams(dp(32), dp(32));
            shrinkLp.leftMargin = dp(8);
            titleRow.addView(shrink, shrinkLp);
            box.addView(titleRow);

            // Middle: preview beside steps.
            LinearLayout middle = new LinearLayout(app);
            middle.setOrientation(LinearLayout.HORIZONTAL);
            middle.setPadding(0, dp(10), 0, 0);

            surface = new SurfaceView(app);
            int pw = dp(104);
            int ph = videoW > 0 && videoH > 0 ? pw * videoH / videoW : pw * 2;
            ph = Math.min(ph, cardH - dp(168));
            FrameLayout previewFrame = new FrameLayout(app);
            previewFrame.setBackground(chip(Color.BLACK, GLASS_EDGE, 14));
            roundOutline(previewFrame, 14, 0);
            previewFrame.addView(surface, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
            // Mika MiniScreen label chip, bottom-left over the picture.
            TextView screenLabel = new TextView(app);
            screenLabel.setText("后台屏");
            screenLabel.setTextColor(Color.WHITE);
            screenLabel.setTextSize(10);
            screenLabel.setBackground(chip(0x8C000000, 0, 6));
            screenLabel.setPadding(dp(6), dp(1), dp(6), dp(1));
            FrameLayout.LayoutParams labelLp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.START);
            labelLp.leftMargin = dp(6);
            labelLp.bottomMargin = dp(6);
            previewFrame.addView(screenLabel, labelLp);
            middle.addView(previewFrame, new LinearLayout.LayoutParams(pw, ph));

            // Steps: no box (Mika steps sit on the card), latest at the
            // bottom, current step ink + medium, done steps ink2.
            stepsScroll = new ScrollView(app);
            stepsScroll.setVerticalScrollBarEnabled(false);
            stepsText = new TextView(app);
            stepsText.setTextSize(13);
            stepsText.setLineSpacing(0, 1.38f);
            stepsScroll.addView(stepsText);
            LinearLayout.LayoutParams stepsLp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
            stepsLp.leftMargin = dp(12);
            middle.addView(stepsScroll, stepsLp);
            lastSteps = "";
            box.addView(middle, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

            // Input row, full width under preview+steps: Mika one-line
            // hint field (42dp, radius 14, ink 5% fill, accent border
            // when focused) with a circular send key inside the right.
            LinearLayout inputRow = new LinearLayout(app);
            inputRow.setOrientation(LinearLayout.HORIZONTAL);
            inputRow.setGravity(Gravity.CENTER_VERTICAL);
            inputRow.setBackground(chip(0x0DF2F2F4, 0, 14));
            roundOutline(inputRow, 14, 0);
            LinearLayout.LayoutParams inputRowLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(42));
            inputRowLp.topMargin = dp(10);
            // Stop key beside the input, Mika-style: terminate the
            // background task. Disabled (dimmed) when nothing runs.
            stopButton = new IconButton(app, IconButton.STOP);
            stopButton.setContentDescription("终止任务");
            stopButton.setEnabled(running || recovering);
            stopButton.setAlpha(running || recovering ? 1f : 0.35f);
            stopButton.setOnClickListener(v -> stopTask());
            LinearLayout.LayoutParams stopLp =
                    new LinearLayout.LayoutParams(dp(34), dp(34));
            stopLp.leftMargin = dp(4);
            inputRow.addView(stopButton, stopLp);
            messageInput = new EditText(app);
            messageInput.setHint("给 agent 发消息…");
            messageInput.setHintTextColor(INK3);
            messageInput.setTextColor(INK);
            messageInput.setTextSize(13.5f);
            messageInput.setSingleLine(true);
            messageInput.setBackground(null);
            messageInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
            messageInput.setOnFocusChangeListener((v, hasFocus) ->
                    inputRow.setBackground(hasFocus
                            ? chip(0x0DF2F2F4, 0x803D97FF, 14)
                            : chip(0x0DF2F2F4, 0, 14)));
            messageInput.setPadding(dp(12), 0, dp(4), 0);
            if (!draft.isEmpty()) {
                messageInput.setText(draft);
                messageInput.setSelection(draft.length());
            }
            messageInput.setOnEditorActionListener((v, actionId, ev) -> {
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    sendMessage();
                    return true;
                }
                return false;
            });
            inputRow.addView(messageInput, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
            // Mika SendKey: 34dp accent circle, white up arrow.
            Button send = new Button(app);
            send.setText("↑");
            send.setTextColor(Color.WHITE);
            send.setTextSize(17);
            send.setAllCaps(false);
            send.setMinHeight(0);
            send.setMinimumHeight(0);
            send.setMinWidth(0);
            send.setMinimumWidth(0);
            send.setPadding(0, 0, 0, 0);
            send.setElevation(0);
            send.setStateListAnimator(null);
            GradientDrawable sendBg = new GradientDrawable();
            sendBg.setShape(GradientDrawable.OVAL);
            sendBg.setColor(ACCENT);
            send.setBackground(sendBg);
            send.setOnClickListener(v -> sendMessage());
            LinearLayout.LayoutParams sendLp =
                    new LinearLayout.LayoutParams(dp(34), dp(34));
            sendLp.rightMargin = dp(4);
            inputRow.addView(send, sendLp);
            box.addView(inputRow, inputRowLp);

            sentHint = new TextView(app);
            sentHint.setTextColor(OK);
            sentHint.setTextSize(11);
            sentHint.setPadding(dp(2), dp(4), 0, 0);
            sentHint.setVisibility(View.GONE);
            box.addView(sentHint);

            LinearLayout row = new LinearLayout(app);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, dp(8), 0, 0);
            Button back = smallButton("回到对话");
            back.setOnClickListener(v -> backToConversation());
            row.addView(back, new LinearLayout.LayoutParams(0, dp(32), 1f));
            box.addView(row);

            // Independent card-sized window: touches outside fall
            // through to the app underneath (FLAG_NOT_TOUCH_MODAL),
            // so expanding never blocks the main screen. Drag the
            // title row to move the card; position is remembered,
            // clamped to the screen, and snaps to a near edge.
            FrameLayout root = new FrameLayout(app);
            excludeFromAccessibility(root);
            root.addView(box, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
            expandedRoot = root;
            expandedBox = box;
            int startX = expandedX >= 0 ? expandedX
                    : (capsuleLeft ? dp(12) : dm.widthPixels - cardW - dp(12));
            int startY = expandedY >= 0 ? expandedY : dp(64);
            int[] clamped = clampCard(startX, startY, cardW, cardH);
            WindowManager.LayoutParams p =
                    expandedParams(cardW, cardH, clamped[0], clamped[1]);
            expanded = root;
            expandedShown = true;
            titleRow.setOnTouchListener(new CardDrag(p, cardW, cardH));
            setStatus();
            wm.addView(expanded, p);
            // Gentle Mika-like entrance: fade + slight grow.
            box.setAlpha(0f);
            box.setScaleX(0.96f);
            box.setScaleY(0.96f);
            box.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start();
            startDecoder();
            startStatusTicker();
        } catch (RuntimeException e) {
            Log.w(TAG, "expanded failed: " + e.getClass().getSimpleName());
            expandedShown = false;
        }
    }

    /**
     * Mika's back-to-conversation, multi-agent: list the MCP clients
     * tsfunnel recorded at initialize, jump to the picked agent's app.
     * One agent jumps straight; none says so; several show a chooser
     * sheet over the card. Launch failures are reported, not hidden.
     */
    private static void backToConversation() {
        new Thread(() -> {
            java.util.List<String> names = new java.util.ArrayList<>();
            try {
                JSONObject res = ControlClient.controlCall("POST", "/control/wadb",
                        new JSONObject().put("op", "clients"), 6000);
                JSONArray arr = res == null ? null : res.optJSONArray("clients");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        String n = arr.getJSONObject(i).optString("name", "");
                        if (!n.isEmpty() && !names.contains(n)) names.add(n);
                    }
                }
            } catch (Exception ignored) {
            }
            UI.post(() -> {
                if (!expandedShown) return;
                if (names.isEmpty()) {
                    showSentHint("还没有 agent 连过，不知道回哪个对话", false);
                } else if (names.size() == 1) {
                    jumpToAgent(names.get(0));
                } else {
                    showAgentChooser(names);
                }
            });
        }, "overlay-clients").start();
    }

    private static void jumpToAgent(String name) {
        String error = AgentApps.open(app, name);
        if (error == null) {
            hideExpanded();
            showCapsule();
        } else {
            showSentHint(error, false);
        }
    }

    private static void showAgentChooser(java.util.List<String> names) {
        if (expandedRoot == null || expandedBox == null) return;
        if (agentChooser != null) expandedRoot.removeView(agentChooser);
        LinearLayout sheet = new LinearLayout(app);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(glass(22));
        roundOutline(sheet, 22, 8);
        sheet.setPadding(dp(12), dp(12), dp(12), dp(12));
        sheet.setClickable(true);
        TextView title = new TextView(app);
        title.setText("回到哪个 agent 的对话？");
        title.setTextColor(INK);
        title.setTextSize(14.5f);
        title.setTypeface(android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL));
        sheet.addView(title);
        for (String name : names) {
            Button b = smallButton(AgentPresets.displayName(name));
            b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            b.setOnClickListener(v -> {
                if (expandedRoot != null && agentChooser != null) {
                    expandedRoot.removeView(agentChooser);
                    agentChooser = null;
                }
                jumpToAgent(name);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(40));
            lp.topMargin = dp(8);
            sheet.addView(b, lp);
        }
        Button cancel = smallButton("取消");
        cancel.setOnClickListener(v -> {
            if (expandedRoot != null && agentChooser != null) {
                expandedRoot.removeView(agentChooser);
                agentChooser = null;
            }
        });
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(32));
        cancelLp.topMargin = dp(8);
        sheet.addView(cancel, cancelLp);
        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        agentChooser = sheet;
        expandedRoot.addView(sheet, sheetLp);
    }

    private static void showSentHint(String text, boolean ok) {
        if (sentHint == null) return;
        sentHint.setText(text);
        sentHint.setTextColor(ok ? OK : WARN);
        sentHint.setVisibility(View.VISIBLE);
        UI.postDelayed(() -> {
            if (sentHint != null) sentHint.setVisibility(View.GONE);
        }, 4000);
    }

    private static void setStatus() {
        if (stopButton != null) {
            boolean active = running || recovering;
            stopButton.setEnabled(active);
            stopButton.setAlpha(active ? 1f : 0.35f);
        }
        if (expandedStatus != null) expandedStatus.setText(expandedLine());
        if (expandedDetail != null) {
            String detail = detailLine();
            expandedDetail.setText(detail);
            expandedDetail.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (stepsText != null) {
            java.util.List<String> lines = RpcDispatcher.stepLines();
            String joined = lines.isEmpty() ? "暂无操作步骤"
                    : String.join("\n", lines);
            if (!joined.equals(lastSteps)) {
                lastSteps = joined;
                stepsText.setText(styledSteps(lines));
                if (stepsScroll != null) {
                    stepsScroll.post(() -> stepsScroll.fullScroll(View.FOCUS_DOWN));
                }
            }
        }
    }

    /**
     * Mika step hierarchy: done steps ink2 with their check, the
     * latest (current) step ink + medium weight. Plain text joined
     * with spans; the journal lines already carry time and mark.
     */
    private static CharSequence styledSteps(java.util.List<String> lines) {
        if (lines.isEmpty()) {
            android.text.SpannableString empty =
                    new android.text.SpannableString("暂无操作步骤");
            empty.setSpan(new android.text.style.ForegroundColorSpan(INK3),
                    0, empty.length(), 0);
            return empty;
        }
        android.text.SpannableStringBuilder sb =
                new android.text.SpannableStringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            boolean current = i == lines.size() - 1;
            int from = sb.length();
            sb.append(lines.get(i));
            sb.setSpan(new android.text.style.ForegroundColorSpan(
                    current ? INK : INK2), from, sb.length(), 0);
            if (current) {
                sb.setSpan(new android.text.style.StyleSpan(
                        android.graphics.Typeface.BOLD), from, sb.length(), 0);
            }
            if (i < lines.size() - 1) sb.append("\n");
        }
        return sb;
    }

    /** While expanded, refresh the status detail every second (run time, last action). */
    private static final Runnable statusTicker = new Runnable() {
        @Override
        public void run() {
            if (!expandedShown) return;
            setStatus();
            UI.postDelayed(this, 1000);
        }
    };

    private static void startStatusTicker() {
        UI.removeCallbacks(statusTicker);
        UI.postDelayed(statusTicker, 1000);
    }

    private static void sendMessage() {
        if (messageInput == null) return;
        String text = messageInput.getText().toString().trim();
        if (text.isEmpty()) return;
        long id = UserMessages.add(app, text);
        if (id < 0) return;
        Webhooks.dispatchUserMessage(app, text, currentPkg);
        draft = "";
        messageInput.setText("");
        hideKeyboard();
        showSentHint("已发送，agent 读取后会确认", true);
        setStatus();
    }

    private static void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager)
                    app.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && messageInput != null) {
                imm.hideSoftInputFromWindow(messageInput.getWindowToken(), 0);
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static void hideExpanded() {
        expandedShown = false;
        decoderRunning = false;
        UI.removeCallbacks(statusTicker);
        // Keep an unsent draft for the next expand, Mika-style.
        if (messageInput != null) draft = messageInput.getText().toString();
        hideKeyboard();
        if (expanded != null && wm != null) {
            try {
                wm.removeView(expanded);
            } catch (RuntimeException ignored) {
            }
            expanded = null;
            expandedRoot = null;
            expandedBox = null;
            agentChooser = null;
            surface = null;
            expandedStatus = null;
            expandedDetail = null;
            messageInput = null;
            sentHint = null;
            stepsText = null;
            stepsScroll = null;
            stopButton = null;
        }
    }

    private static void hideAll() {
        hideCapsule();
        hideExpanded();
    }

    // ---- H.264 preview decoder ---------------------------------------------
    // Polls packets over the sealed control link (~8/s) and feeds
    // MediaCodec. Config packet (SPS/PPS) becomes csd-0; a session
    // marker (re)configures the codec at the new size.

    private static void startDecoder() {
        if (decoderRunning) return;
        decoderRunning = true;
        Thread t = new Thread(OverlayBubble::decoderLoop, "overlay-decoder");
        t.setDaemon(true);
        t.start();
    }

    private static void decoderLoop() {
        MediaCodec codec = null;
        long sinceSeq = 0;
        byte[] config = null;
        try {
            ControlClient.controlCall("POST", "/control/wadb",
                    new JSONObject().put("op", "bg_reset_video"), 4000);
        } catch (Exception ignored) {
        }
        while (decoderRunning && expandedShown) {
            try {
                JSONObject res = ControlClient.controlCall("POST", "/control/wadb",
                        new JSONObject().put("op", "bg_video")
                                .put("since_seq", sinceSeq), 6000);
                JSONObject video = res == null ? null : res.optJSONObject("video");
                if (video == null || !video.optBoolean("running", false)) {
                    Thread.sleep(500);
                    continue;
                }
                JSONArray packets = video.optJSONArray("packets");
                if (packets == null || packets.length() == 0) {
                    Thread.sleep(120);
                    continue;
                }
                for (int i = 0; i < packets.length() && decoderRunning; i++) {
                    JSONObject p = packets.getJSONObject(i);
                    sinceSeq = Math.max(sinceSeq, p.optLong("seq", sinceSeq));
                    if (p.optBoolean("session", false)) {
                        int w = p.optInt("width", 0);
                        int h = p.optInt("height", 0);
                        if (w > 0 && h > 0 && (w != videoW || h != videoH)) {
                            videoW = w;
                            videoH = h;
                            if (codec != null) {
                                codec.stop();
                                codec.release();
                                codec = null;
                            }
                        }
                        continue;
                    }
                    String b64 = p.optString("data_b64", "");
                    if (b64.isEmpty()) continue;
                    byte[] data = Base64.decode(b64, Base64.DEFAULT);
                    if (p.optBoolean("config", false)) {
                        config = data;
                        if (codec == null) codec = configureCodec(config);
                        continue;
                    }
                    if (codec == null) {
                        if (config == null) continue;
                        codec = configureCodec(config);
                        if (codec == null) continue;
                    }
                    feed(codec, data, p.optLong("pts_us", 0));
                    drain(codec);
                }
            } catch (Exception e) {
                Log.w(TAG, "decoder: " + e.getClass().getSimpleName());
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }
        if (codec != null) {
            try {
                codec.stop();
                codec.release();
            } catch (RuntimeException ignored) {
            }
        }
        decoderRunning = false;
    }

    private static MediaCodec configureCodec(byte[] config) {
        SurfaceHolder holder = surface == null ? null : surface.getHolder();
        if (holder == null || holder.getSurface() == null
                || !holder.getSurface().isValid() || videoW <= 0) {
            return null;
        }
        try {
            MediaFormat format = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, videoW, videoH);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(config));
            MediaCodec codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            codec.configure(format, holder.getSurface(), null, 0);
            codec.start();
            return codec;
        } catch (Exception e) {
            Log.w(TAG, "codec configure failed: " + e.getClass().getSimpleName());
            return null;
        }
    }

    private static void feed(MediaCodec codec, byte[] data, long ptsUs) {
        int idx = codec.dequeueInputBuffer(50_000);
        if (idx < 0) return;
        ByteBuffer in = codec.getInputBuffer(idx);
        if (in == null) return;
        in.clear();
        in.put(data, 0, Math.min(data.length, in.capacity()));
        codec.queueInputBuffer(idx, 0, Math.min(data.length, in.capacity()), ptsUs, 0);
    }

    private static void drain(MediaCodec codec) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        for (;;) {
            int idx = codec.dequeueOutputBuffer(info, 0);
            if (idx < 0) return;
            codec.releaseOutputBuffer(idx, true);
        }
    }

    /** Slide the ball to the nearer edge, Mika-style (220ms, 12dp margin). */
    private static void snapToEdge(View v) {
        if (!(v.getTag() instanceof WindowManager.LayoutParams)) return;
        WindowManager.LayoutParams p = (WindowManager.LayoutParams) v.getTag();
        int screenW = app.getResources().getDisplayMetrics().widthPixels;
        capsuleLeft = p.x + v.getWidth() / 2 < screenW / 2;
        int target = capsuleLeft ? dp(4) : screenW - dp(60);
        capsuleTucked = false;
        animateCapsuleX(p, target);
        wakeCapsule();
    }

    /** Drag the expanded card by its title row; remembers position,
     *  clamps to screen, snaps to a near edge on release. */
    private static final class CardDrag implements View.OnTouchListener {
        private final WindowManager.LayoutParams params;
        private final int cardW, cardH;
        private float downX, downY;
        private int startX, startY;

        CardDrag(WindowManager.LayoutParams params, int cardW, int cardH) {
            this.params = params;
            this.cardW = cardW;
            this.cardH = cardH;
        }

        @Override
        public boolean onTouch(View v, MotionEvent ev) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = ev.getRawX();
                    downY = ev.getRawY();
                    startX = params.x;
                    startY = params.y;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    int[] c = clampCard(startX + (int) (ev.getRawX() - downX),
                            startY + (int) (ev.getRawY() - downY), cardW, cardH);
                    params.x = c[0];
                    params.y = c[1];
                    apply();
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    // Snap to a near edge (within 24dp) with a 12dp margin.
                    int screenW = app.getResources().getDisplayMetrics().widthPixels;
                    if (params.x < dp(24)) params.x = dp(12);
                    else if (screenW - (params.x + cardW) < dp(24)) {
                        params.x = screenW - cardW - dp(12);
                    }
                    int[] c = clampCard(params.x, params.y, cardW, cardH);
                    params.x = c[0];
                    params.y = c[1];
                    expandedX = params.x;
                    expandedY = params.y;
                    apply();
                    return true;
                }
                default:
                    return false;
            }
        }

        private void apply() {
            if (expanded == null) return;
            try {
                wm.updateViewLayout(expanded, params);
            } catch (RuntimeException ignored) {
            }
        }
    }

    /** Drag to move (snaps to the nearer edge), tap to expand. */
    private static final class DragTap implements View.OnTouchListener {
        private final WindowManager.LayoutParams params;
        private final Runnable tap;
        private float downX, downY;
        private int startX, startY;

        DragTap(WindowManager.LayoutParams params, Runnable tap) {
            this.params = params;
            this.tap = tap;
        }

        @Override
        public boolean onTouch(View v, MotionEvent ev) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    wakeCapsule();
                    downX = ev.getRawX();
                    downY = ev.getRawY();
                    startX = params.x;
                    startY = params.y;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    capsuleTucked = false;
                    params.x = startX + (int) (ev.getRawX() - downX);
                    params.y = startY + (int) (ev.getRawY() - downY);
                    try {
                        wm.updateViewLayout(v, params);
                    } catch (RuntimeException ignored) {
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (Math.abs(ev.getRawX() - downX) < dp(10)
                            && Math.abs(ev.getRawY() - downY) < dp(10)) {
                        tap.run();
                    } else {
                        snapToEdge(v);
                    }
                    return true;
                default:
                    return false;
            }
        }
    }
}
