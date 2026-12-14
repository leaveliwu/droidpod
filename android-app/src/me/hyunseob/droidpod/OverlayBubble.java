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
import android.widget.Toast;
import java.nio.ByteBuffer;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Stage 5 floating ball + card (Mika capsule metrics: 40dp ball,
 * 12dp edge margin, card at most 58% of screen height, mini preview
 * ~104dp; ours is a preview-only window so it stays smaller than
 * Mika's 322dp card): while the background
 * display works, a small capsule floats over the main screen saying so;
 * tapping it expands a live preview window decoding the scrcpy H.264
 * stream (polled in packets over the sealed control link), with
 * collapse, close-background-display, and tap-to-take-over touch
 * injection. MIUI may drop injected input on background displays; the
 * window says so instead of pretending.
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
    private static boolean takeover;
    private static Button takeoverButton;
    private static TextView takeoverHint;
    private static View expanded;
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
    private static boolean touchWarned;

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
            if (sb.length() > 0) sb.append("\n");
            sb.append("已运行 ").append(sec >= 3600
                    ? (sec / 3600) + " 小时 " + (sec % 3600 / 60) + " 分"
                    : sec >= 60 ? (sec / 60) + " 分 " + (sec % 60) + " 秒"
                    : sec + " 秒");
        }
        int unread = app == null ? 0 : UserMessages.unreadCount(app);
        if (unread > 0) {
            if (sb.length() > 0) sb.append("\n");
            sb.append("有 ").append(unread).append(" 条消息等 agent 读取");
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
     * Expanded window params: focusable so the message input can take
     * the keyboard (Mika only makes the overlay keyboard-capable once
     * the input is tapped; ours is focusable while expanded but the
     * keyboard stays hidden until the field is tapped). The capsule
     * keeps FLAG_NOT_FOCUSABLE and never steals input.
     *
     * The window is full-screen with a transparent root around the card:
     * a tap outside the card collapses it and is consumed there, so it
     * never falls through as a mis-tap on the app underneath (the
     * FLAG_NOT_TOUCH_MODAL + ACTION_OUTSIDE route would let that first
     * tap through). Only while expanded; collapse restores the app.
     */
    private static WindowManager.LayoutParams expandedParams() {
        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT, type,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.START;
        p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN;
        return p;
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
    private static final int WARN_SOLID = 0xFFFF9F0A;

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
     * Left column: mini preview (~104dp, view-only until take-over).
     * Right column: status, step list (latest at bottom), input row.
     */
    private static void showExpanded() {
        try {
            if (wm == null) wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            takeover = false;
            android.util.DisplayMetrics dm = app.getResources().getDisplayMetrics();
            int cardW = Math.min(dp(322), dm.widthPixels - dp(24));
            int cardH = Math.min(dp(360), (int) (dm.heightPixels * 0.58f));

            LinearLayout box = new LinearLayout(app);
            box.setOrientation(LinearLayout.HORIZONTAL);
            box.setBackground(glass(22));
            roundOutline(box, 22, 8);
            box.setPadding(dp(12), dp(12), dp(12), dp(12));
            box.setClickable(true); // inside taps never reach the scrim
            excludeFromAccessibility(box);

            // Left: preview, view-only by default. Mika ScreenShape:
            // radius 14, 1dp glassEdge border, black behind the picture.
            LinearLayout left = new LinearLayout(app);
            left.setOrientation(LinearLayout.VERTICAL);
            surface = new SurfaceView(app);
            int pw = dp(104);
            int ph = videoW > 0 && videoH > 0 ? pw * videoH / videoW : pw * 2;
            ph = Math.min(ph, cardH - dp(96));
            surface.setOnTouchListener((v, ev) -> {
                if (takeover) sendTouch(ev, v.getWidth(), v.getHeight());
                return true;
            });
            FrameLayout previewFrame = new FrameLayout(app);
            previewFrame.setBackground(chip(Color.BLACK, GLASS_EDGE, 14));
            roundOutline(previewFrame, 14, 0);
            previewFrame.addView(surface, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
            left.addView(previewFrame, new LinearLayout.LayoutParams(pw, ph));
            takeoverHint = new TextView(app);
            takeoverHint.setText("仅查看");
            takeoverHint.setTextColor(INK3);
            takeoverHint.setTextSize(10);
            takeoverHint.setGravity(Gravity.CENTER);
            takeoverHint.setPadding(0, dp(4), 0, dp(4));
            left.addView(takeoverHint);
            takeoverButton = smallButton("接管");
            takeoverButton.setOnClickListener(v -> {
                takeover = !takeover;
                takeoverButton.setText(takeover ? "交还" : "接管");
                takeoverButton.setTextColor(takeover ? WARN : INK);
                takeoverButton.setBackground(takeover
                        ? chip(0x29FF9F0A, 0x80FF9F0A, 16)
                        : chip(FILL, GLASS_EDGE, 16));
                takeoverHint.setText(takeover
                        ? "接管中，点画面操作\n（MIUI 可能丢弃注入）" : "仅查看");
                takeoverHint.setTextColor(takeover ? WARN : INK3);
            });
            left.addView(takeoverButton,
                    new LinearLayout.LayoutParams(pw, dp(32)));
            box.addView(left, new LinearLayout.LayoutParams(pw,
                    LinearLayout.LayoutParams.MATCH_PARENT));

            // Right: status + steps + input, side by side with preview.
            LinearLayout right = new LinearLayout(app);
            right.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
            rightLp.leftMargin = dp(12);

            expandedStatus = new TextView(app);
            expandedStatus.setTextColor(INK);
            expandedStatus.setTextSize(13);
            expandedStatus.setTypeface(android.graphics.Typeface.create(
                    "sans-serif-medium", android.graphics.Typeface.NORMAL));
            expandedStatus.setSingleLine(true);
            expandedStatus.setEllipsize(android.text.TextUtils.TruncateAt.END);
            right.addView(expandedStatus);

            expandedDetail = new TextView(app);
            expandedDetail.setTextColor(INK2);
            expandedDetail.setTextSize(11);
            expandedDetail.setPadding(0, dp(2), 0, dp(6));
            right.addView(expandedDetail);

            stepsScroll = new ScrollView(app);
            stepsScroll.setBackground(chip(FILL, GLASS_EDGE, 12));
            roundOutline(stepsScroll, 12, 0);
            stepsScroll.setPadding(dp(8), dp(6), dp(8), dp(6));
            stepsScroll.setVerticalScrollBarEnabled(false);
            stepsText = new TextView(app);
            stepsText.setTextColor(INK_SOFT);
            stepsText.setTextSize(11);
            stepsText.setLineSpacing(0, 1.35f);
            stepsScroll.addView(stepsText);
            right.addView(stepsScroll, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
            lastSteps = "";

            LinearLayout inputRow = new LinearLayout(app);
            inputRow.setOrientation(LinearLayout.HORIZONTAL);
            inputRow.setPadding(0, dp(8), 0, 0);
            messageInput = new EditText(app);
            messageInput.setHint("给 agent 发消息…");
            messageInput.setHintTextColor(INK3);
            messageInput.setTextColor(INK);
            messageInput.setTextSize(13);
            messageInput.setSingleLine(true);
            messageInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
            // Mika input: radius 14, ink 5% fill; focused adds accent border.
            messageInput.setBackground(chip(0x0DF2F2F4, 0, 14));
            messageInput.setOnFocusChangeListener((v, hasFocus) ->
                    messageInput.setBackground(hasFocus
                            ? chip(0x0DF2F2F4, 0x803D97FF, 14)
                            : chip(0x0DF2F2F4, 0, 14)));
            messageInput.setPadding(dp(12), dp(8), dp(12), dp(8));
            if (!draft.isEmpty()) {
                messageInput.setText(draft);
                messageInput.setSelection(draft.length());
            }
            Button send = styledButton("发送", true);
            send.setOnClickListener(v -> sendMessage());
            messageInput.setOnEditorActionListener((v, actionId, ev) -> {
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    sendMessage();
                    return true;
                }
                return false;
            });
            inputRow.addView(messageInput,
                    new LinearLayout.LayoutParams(0, dp(40), 1f));
            LinearLayout.LayoutParams sendLp =
                    new LinearLayout.LayoutParams(dp(52), dp(40));
            sendLp.leftMargin = dp(6);
            inputRow.addView(send, sendLp);
            right.addView(inputRow);

            sentHint = new TextView(app);
            sentHint.setTextColor(OK);
            sentHint.setTextSize(11);
            sentHint.setPadding(0, dp(4), 0, 0);
            sentHint.setVisibility(View.GONE);
            right.addView(sentHint);

            LinearLayout row = new LinearLayout(app);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, dp(8), 0, 0);
            Button collapse = smallButton("收起");
            collapse.setOnClickListener(v -> {
                hideExpanded();
                showCapsule();
            });
            Button close = smallButton("关闭后台屏");
            close.setOnClickListener(v -> {
                hideAll();
                new Thread(() -> {
                    try {
                        ControlClient.controlCall("POST", "/control/wadb",
                                new JSONObject().put("op", "bg_stop"), 8000);
                    } catch (Exception ignored) {
                    }
                }, "overlay-bg-stop").start();
            });
            row.addView(collapse, new LinearLayout.LayoutParams(0, dp(32), 1f));
            LinearLayout.LayoutParams closeLp =
                    new LinearLayout.LayoutParams(0, dp(32), 1.4f);
            closeLp.leftMargin = dp(6);
            row.addView(close, closeLp);
            right.addView(row);

            box.addView(right, rightLp);

            // Transparent full-screen root: tap anywhere outside the card
            // collapses to the ball (draft kept, keyboard hidden by
            // hideExpanded) and the tap is consumed, never mis-tapping
            // the app underneath.
            FrameLayout root = new FrameLayout(app);
            excludeFromAccessibility(root);
            FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(cardW, cardH,
                    Gravity.TOP | (capsuleLeft ? Gravity.START : Gravity.END));
            cardLp.leftMargin = dp(12);
            cardLp.rightMargin = dp(12);
            cardLp.topMargin = dp(64);
            root.addView(box, cardLp);
            root.setOnTouchListener((v, ev) -> {
                if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    hideExpanded();
                    showCapsule();
                }
                return true;
            });

            WindowManager.LayoutParams p = expandedParams();
            expanded = root;
            expandedShown = true;
            setStatus();
            wm.addView(expanded, p);
            // Gentle Mika-like entrance: fade + slight grow from the ball side.
            box.setAlpha(0f);
            box.setScaleX(0.96f);
            box.setScaleY(0.96f);
            box.setPivotX(capsuleLeft ? 0f : cardW);
            box.setPivotY(0f);
            box.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start();
            startDecoder();
            startStatusTicker();
        } catch (RuntimeException e) {
            Log.w(TAG, "expanded failed: " + e.getClass().getSimpleName());
            expandedShown = false;
        }
    }

    private static void setStatus() {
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
                stepsText.setText(joined);
                if (stepsScroll != null) {
                    stepsScroll.post(() -> stepsScroll.fullScroll(View.FOCUS_DOWN));
                }
            }
        }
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
        if (sentHint != null) {
            sentHint.setText("已发送，agent 读取后会确认");
            sentHint.setVisibility(View.VISIBLE);
            UI.postDelayed(() -> {
                if (sentHint != null) sentHint.setVisibility(View.GONE);
            }, 3000);
        }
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
            surface = null;
            expandedStatus = null;
            expandedDetail = null;
            messageInput = null;
            sentHint = null;
            stepsText = null;
            stepsScroll = null;
            takeoverButton = null;
            takeoverHint = null;
            takeover = false;
        }
    }

    private static void hideAll() {
        hideCapsule();
        hideExpanded();
    }

    // ---- Touch take-over ---------------------------------------------------

    private static long lastMoveAt;

    private static void sendTouch(MotionEvent ev, int viewW, int viewH) {
        if (videoW <= 0 || videoH <= 0 || viewW <= 0 || viewH <= 0) return;
        int action;
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: action = 0; break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: action = 1; break;
            case MotionEvent.ACTION_MOVE:
                long now = System.currentTimeMillis();
                if (now - lastMoveAt < 50) return;
                lastMoveAt = now;
                action = 2;
                break;
            default: return;
        }
        if (!touchWarned) {
            touchWarned = true;
            Toast.makeText(app, "接管注入已发送；MIUI 可能丢弃后台屏注入，没反应请用 agent 操作。",
                    Toast.LENGTH_LONG).show();
        }
        int x = (int) (ev.getX() / viewW * videoW);
        int y = (int) (ev.getY() / viewH * videoH);
        new Thread(() -> {
            try {
                ControlClient.controlCall("POST", "/control/wadb",
                        new JSONObject().put("op", "bg_touch")
                                .put("action", action).put("x", x).put("y", y), 4000);
            } catch (Exception ignored) {
            }
        }, "overlay-touch").start();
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
