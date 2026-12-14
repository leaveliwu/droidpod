package me.hyunseob.droidpod;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import java.util.List;
import java.util.Locale;

/**
 * "回到对话": jump from the floating card back to the connected
 * agent's own app. Several agents may be connected; the card lists
 * them (names from MCP initialize clientInfo, recorded in tsfunnel)
 * and the person picks.
 *
 * Product presets (name keywords + verified packages) live in
 * AgentPresets. Unrecognized clients fall back to matching the
 * client name against installed app labels; no match means we say
 * so instead of guessing a package.
 */
final class AgentApps {
    private AgentApps() {
    }

    /**
     * Opens the agent's app. Returns null on success, or a plain
     * reason it could not (unknown app / not installed / launch
     * refused) for the card to show.
     */
    static String open(Context ctx, String clientName) {
        PackageManager pm = ctx.getPackageManager();
        AgentPresets.Preset preset = AgentPresets.match(clientName);
        String label = preset != null ? preset.product : clientName;
        if (preset != null) {
            for (String pkg : preset.packages) {
                if (pm.getLaunchIntentForPackage(pkg) != null) {
                    return launch(ctx, pkg, label);
                }
            }
            if (preset.packages.length > 0) {
                return "「" + label + "」的 App 没装，打不开对话";
            }
        }
        String pkg = matchInstalled(ctx, clientName);
        if (pkg == null) return "不知道「" + clientName + "」的 App，没法跳过去";
        return launch(ctx, pkg, label);
    }

    private static String launch(Context ctx, String pkg, String label) {
        Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null) return "「" + label + "」的 App 没装或打不开（" + pkg + "）";
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            ctx.startActivity(launch);
            return null;
        } catch (RuntimeException e) {
            return "跳到「" + label + "」失败：" + e.getClass().getSimpleName();
        }
    }

    private static String matchInstalled(Context ctx, String clientName) {
        String n = clientName.trim().toLowerCase(Locale.ROOT);
        if (n.length() < 3) return null;
        PackageManager pm = ctx.getPackageManager();
        List<ApplicationInfo> apps = pm.getInstalledApplications(0);
        String best = null;
        for (ApplicationInfo info : apps) {
            if (pm.getLaunchIntentForPackage(info.packageName) == null) continue;
            String label = pm.getApplicationLabel(info).toString()
                    .trim().toLowerCase(Locale.ROOT);
            if (label.equals(n)) return info.packageName;
            if (label.contains(n) || n.contains(label)) {
                if (best == null) best = info.packageName;
            }
        }
        return best;
    }
}
