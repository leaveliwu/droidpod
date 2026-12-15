package me.hyunseob.droidpod;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import org.json.JSONObject;

/**
 * Notification-reply pairing for wireless debugging. The pairing dialog
 * in Settings can vanish when the user switches back to DroidPod to type
 * the code, so the code can instead be replied to a notification while
 * the dialog stays on screen. The code is used once, in memory only:
 * never logged, never persisted.
 *
 * <p>Registered exported=false; the only sender is the PendingIntent in
 * our own notification.
 */
public class WadbPairReceiver extends BroadcastReceiver {
    static final String ACTION_PAIR_REPLY = "me.hyunseob.droidpod.WADB_PAIR_REPLY";
    private static final String CHANNEL_ID = "wadb_pairing";
    private static final String KEY_CODE = "wadb_pair_code";
    private static final int NOTIFICATION_ID = 4201;

    /** Posts (or replaces) the reply prompt. Call before opening wireless debugging settings. */
    static void postPairPrompt(Context ctx) {
        NotificationManager nm = manager(ctx);
        if (nm == null) return;
        ensureChannel(nm);
        RemoteInput input = new RemoteInput.Builder(KEY_CODE)
                .setLabel("6 位配对码")
                .build();
        Intent reply = new Intent(ctx, WadbPairReceiver.class).setAction(ACTION_PAIR_REPLY);
        // MUTABLE: the system fills the typed code into this intent.
        PendingIntent replyIntent = PendingIntent.getBroadcast(ctx, NOTIFICATION_ID, reply,
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        @SuppressWarnings("deprecation")
        Notification.Action action = new Notification.Action.Builder(
                R.drawable.ic_stat_droidpod, "输入配对码", replyIntent)
                .addRemoteInput(input)
                .build();
        String body = "在无线调试里点「使用配对码配对设备」，把弹窗里的 6 位码回复到这条通知。";
        nm.notify(NOTIFICATION_ID, builder(ctx)
                .setContentTitle("无线调试配对")
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .addAction(action)
                .build());
    }

    private static void postResult(Context ctx, boolean ok, String message) {
        NotificationManager nm = manager(ctx);
        if (nm == null) return;
        ensureChannel(nm);
        nm.notify(NOTIFICATION_ID, builder(ctx)
                .setContentTitle(ok ? "配对成功" : "配对失败")
                .setContentText(message)
                .setStyle(new Notification.BigTextStyle().bigText(message))
                .setAutoCancel(true)
                .setTimeoutAfter(30 * 60 * 1000L)
                .build());
    }

    private static Notification.Builder builder(Context ctx) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(ctx, CHANNEL_ID)
                : new Notification.Builder(ctx);
        Intent open = new Intent(ctx, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return b.setSmallIcon(R.drawable.ic_stat_droidpod)
                .setContentIntent(PendingIntent.getActivity(ctx, NOTIFICATION_ID, open,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .setVisibility(Notification.VISIBILITY_PRIVATE);
    }

    private static NotificationManager manager(Context ctx) {
        return (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
    }

    private static void ensureChannel(NotificationManager nm) {
        if (Build.VERSION.SDK_INT < 26) return;
        // Own low-importance channel: the prompt is user-initiated and
        // waits in the shade; it should not heads-up over the pairing
        // dialog the user is reading the code from.
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "无线调试配对", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("无线调试配对码输入与结果");
        nm.createNotificationChannel(ch);
    }

    @Override
    public void onReceive(Context ctx, Intent intent) {
        Bundle results = RemoteInput.getResultsFromIntent(intent);
        CharSequence typed = results == null ? null : results.getCharSequence(KEY_CODE);
        String code = typed == null ? "" : typed.toString().trim();
        if (!code.matches("\\d{6}")) {
            postResult(ctx, false, "配对码应为 6 位数字。回到 DroidPod 设置页，点「在通知里输入配对码」重试。");
            return;
        }
        Context app = ctx.getApplicationContext();
        PendingResult pending = goAsync();
        new Thread(() -> {
            // The pairing record can take a few seconds to resolve after
            // the dialog opens; wait for it instead of wasting the code.
            int port = WadbDiscovery.pairingPort();
            for (int i = 0; port <= 0 && i < 30; i++) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                port = WadbDiscovery.pairingPort();
            }
            if (port <= 0) {
                postResult(app, false, "还没发现配对端口：先在无线调试里点「使用配对码配对设备」，"
                        + "等弹窗出现后再回复配对码。");
                pending.finish();
                return;
            }
            boolean ok = false;
            String message;
            try {
                JSONObject res = ControlClient.controlCall("POST", "/control/wadb",
                        new JSONObject().put("op", "pair").put("port", port).put("code", code),
                        15000);
                ok = res.optInt("http_status", 0) == 200 && res.optBoolean("ok", false);
                message = ok
                        ? "已配对。回到 DroidPod 设置页看后台屏幕状态。"
                        : "配对被拒：" + res.optString("error", "未知错误")
                                + "。确认弹窗还在、配对码没输错，再重试。";
            } catch (Exception e) {
                message = "连不上本机服务，配对没有完成。稍后再试。";
            }
            postResult(app, ok, message);
            pending.finish();
        }, "wadb-pair-reply").start();
    }
}
