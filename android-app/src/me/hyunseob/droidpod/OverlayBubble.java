package me.hyunseob.droidpod;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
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
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.nio.ByteBuffer;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Stage 5 floating capsule (sized after Mika's capsule: 40dp pill,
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
        String last = RpcDispatcher.lastActionLine();
        if (!last.isEmpty()) sb.append("最近动作：").append(last);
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
     */
    private static WindowManager.LayoutParams expandedParams() {
        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT, type,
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

    private static void excludeFromAccessibility(View v) {
        v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        v.setContentDescription("DroidPod 后台屏幕悬浮窗");
    }

    private static void showCapsule() {
        try {
            if (wm == null) wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            if (capsule == null) {
                capsuleText = new TextView(app);
                capsuleText.setTextColor(Color.WHITE);
                capsuleText.setTextSize(12);
                capsuleText.setSingleLine(true);
                capsuleText.setEllipsize(android.text.TextUtils.TruncateAt.END);
                capsuleText.setMaxWidth(dp(150));
                capsuleText.setGravity(Gravity.CENTER_VERTICAL);
                capsuleText.setPadding(dp(10), dp(6), dp(12), dp(6));
                capsuleText.setBackground(rounded(0xD91F7A31, 18));
                capsuleText.setAlpha(0.92f);
                excludeFromAccessibility(capsuleText);
                capsule = capsuleText;
                WindowManager.LayoutParams p = params(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT);
                p.x = dp(8);
                p.y = dp(96);
                capsule.setTag(p);
                capsule.setOnTouchListener(new DragTap(p, () -> {
                    hideCapsule();
                    showExpanded();
                }));
                wm.addView(capsule, p);
            }
            int unread = UserMessages.unreadCount(app);
            capsuleText.setText("● " + statusLine() + (unread > 0 ? " ✉" + unread : ""));
        } catch (RuntimeException e) {
            Log.w(TAG, "capsule failed: " + e.getClass().getSimpleName());
        }
    }

    private static void hideCapsule() {
        if (capsule != null && wm != null) {
            try {
                wm.removeView(capsule);
            } catch (RuntimeException ignored) {
            }
            capsule = null;
            capsuleText = null;
        }
    }

    private static void showExpanded() {
        try {
            if (wm == null) wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            LinearLayout box = new LinearLayout(app);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setBackground(rounded(0xF2141619, 18));
            box.setPadding(dp(8), dp(8), dp(8), dp(8));
            excludeFromAccessibility(box);

            expandedStatus = new TextView(app);
            expandedStatus.setTextColor(Color.WHITE);
            expandedStatus.setTextSize(12);
            expandedStatus.setSingleLine(true);
            expandedStatus.setEllipsize(android.text.TextUtils.TruncateAt.END);
            expandedStatus.setPadding(dp(2), 0, dp(2), dp(2));
            box.addView(expandedStatus);

            expandedDetail = new TextView(app);
            expandedDetail.setTextColor(0xFFC7D0DA);
            expandedDetail.setTextSize(11);
            expandedDetail.setPadding(dp(2), 0, dp(2), dp(6));
            box.addView(expandedDetail);

            surface = new SurfaceView(app);
            // Mika's in-card mini screen is 104dp wide and its zoomed
            // view caps at 72% of screen width; a take-over preview
            // needs more than the mini but far less than the zoom:
            // ~184dp, never over 52% of screen width or 50% of height.
            android.util.DisplayMetrics dm = app.getResources().getDisplayMetrics();
            int w = Math.min(dp(184), (int) (dm.widthPixels * 0.52f));
            int h = videoW > 0 && videoH > 0 ? w * videoH / videoW : w * 2;
            int maxH = (int) (dm.heightPixels * 0.50f);
            if (h > maxH && videoH > 0) {
                h = maxH;
                w = h * videoW / videoH;
            }
            box.addView(surface, new LinearLayout.LayoutParams(w, h));
            surface.setOnTouchListener((v, ev) -> {
                sendTouch(ev, v.getWidth(), v.getHeight());
                return true;
            });

            TextView hint = new TextView(app);
            hint.setText("点画面接管（MIUI 可能丢弃注入）");
            hint.setTextColor(0xFF9AA4B0);
            hint.setTextSize(10);
            hint.setPadding(dp(2), dp(4), dp(2), dp(4));
            box.addView(hint);

            LinearLayout row = new LinearLayout(app);
            row.setOrientation(LinearLayout.HORIZONTAL);
            Button collapse = new Button(app);
            collapse.setText("收起");
            collapse.setTextSize(12);
            collapse.setMinHeight(dp(36));
            collapse.setPadding(dp(8), 0, dp(8), 0);
            collapse.setOnClickListener(v -> {
                hideExpanded();
                showCapsule();
            });
            Button close = new Button(app);
            close.setText("关闭后台屏");
            close.setTextSize(12);
            close.setMinHeight(dp(36));
            close.setPadding(dp(8), 0, dp(8), 0);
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
            row.addView(collapse, new LinearLayout.LayoutParams(0, dp(36), 1f));
            LinearLayout.LayoutParams closeLp =
                    new LinearLayout.LayoutParams(0, dp(36), 1.4f);
            closeLp.leftMargin = dp(6);
            row.addView(close, closeLp);
            box.addView(row);

            // Message to the agent (Mika's capsule input row): queued on
            // the phone for phone_status, and pushed as a
            // bg_user_message webhook event when the bridge is on.
            LinearLayout inputRow = new LinearLayout(app);
            inputRow.setOrientation(LinearLayout.HORIZONTAL);
            inputRow.setPadding(0, dp(6), 0, 0);
            messageInput = new EditText(app);
            messageInput.setHint("给 agent 发消息…");
            messageInput.setHintTextColor(0xFF7A8594);
            messageInput.setTextColor(Color.WHITE);
            messageInput.setTextSize(13);
            messageInput.setSingleLine(true);
            messageInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
            messageInput.setBackground(rounded(0xFF23282F, 12));
            messageInput.setPadding(dp(10), dp(8), dp(10), dp(8));
            if (!draft.isEmpty()) {
                messageInput.setText(draft);
                messageInput.setSelection(draft.length());
            }
            Button send = new Button(app);
            send.setText("发送");
            send.setTextSize(12);
            send.setMinHeight(dp(36));
            send.setPadding(dp(8), 0, dp(8), 0);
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
                    new LinearLayout.LayoutParams(dp(56), dp(40));
            sendLp.leftMargin = dp(6);
            inputRow.addView(send, sendLp);
            box.addView(inputRow);

            sentHint = new TextView(app);
            sentHint.setTextColor(0xFF7FD08A);
            sentHint.setTextSize(11);
            sentHint.setPadding(dp(2), dp(4), dp(2), 0);
            sentHint.setVisibility(View.GONE);
            box.addView(sentHint);

            WindowManager.LayoutParams p = expandedParams();
            p.x = dp(8);
            p.y = dp(64);
            expanded = box;
            expandedShown = true;
            setStatus();
            wm.addView(expanded, p);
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

    /** Slide the capsule to the nearer edge, Mika-style (220ms). */
    private static void snapToEdge(View v) {
        if (!(v.getTag() instanceof WindowManager.LayoutParams)) return;
        WindowManager.LayoutParams p = (WindowManager.LayoutParams) v.getTag();
        int screenW = app.getResources().getDisplayMetrics().widthPixels;
        int target = p.x + v.getWidth() / 2 < screenW / 2
                ? dp(8) : screenW - v.getWidth() - dp(8);
        android.animation.ValueAnimator anim =
                android.animation.ValueAnimator.ofInt(p.x, target);
        anim.setDuration(220);
        anim.addUpdateListener(a -> {
            p.x = (Integer) a.getAnimatedValue();
            try {
                wm.updateViewLayout(v, p);
            } catch (RuntimeException ignored) {
            }
        });
        anim.start();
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
                    downX = ev.getRawX();
                    downY = ev.getRawY();
                    startX = params.x;
                    startY = params.y;
                    return true;
                case MotionEvent.ACTION_MOVE:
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
