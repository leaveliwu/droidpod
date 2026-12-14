package me.hyunseob.droidpod;

import java.util.Locale;

/**
 * Preset table of personal-agent products that may connect over MCP,
 * for the floating card's "回到对话" entry. Each row: product display
 * name, clientInfo name keywords (fuzzy: case-insensitive contains),
 * Android packages to try in order.
 *
 * Sources (checked 2026-12-14, do not add a package without one):
 * - Muse (Meta): com.facebook.aura, observed as the foreground
 *   package on the person's Mi 10S via phone_status.
 * - 小豆 (ByteDance, Doubao's standalone personal-assistant app,
 *   invite beta 2026-11-24): com.larus.doubaom, listed consistently
 *   across Xiaomi store mirrors / APK indexes, developer
 *   北京春田知韵科技有限公司.
 * - Cue (Manus standalone personal-agent app, launched 2026-09-28):
 *   ai.manus.agents, Google Play listing by Butterfly Effect Pte. Ltd.
 * - Today AI (todayai.cn / today.ai personal assistant): domestic
 *   ai.today.android.app.cn, international ai.today.android.app,
 *   per APK index listings.
 * - OpenAI dots live inside the ChatGPT app: com.openai.chatgpt.
 * - Grok Bot (xAI) lives in the Grok app: ai.x.grok, Google Play
 *   listing by xAI.
 *
 * A product whose package could not be verified gets an empty
 * package list and falls back to matching installed app labels
 * (AgentApps). Never invent a package name here.
 */
final class AgentPresets {
    private AgentPresets() {
    }

    static final class Preset {
        final String product;
        final String[] keywords;
        final String[] packages;

        Preset(String product, String[] keywords, String[] packages) {
            this.product = product;
            this.keywords = keywords;
            this.packages = packages;
        }
    }

    static final Preset[] PRESETS = {
            new Preset("Muse",
                    new String[]{"muse"},
                    new String[]{"com.facebook.aura"}),
            new Preset("小豆",
                    new String[]{"小豆", "xiaodou", "doubao", "豆包"},
                    new String[]{"com.larus.doubaom"}),
            new Preset("Cue",
                    new String[]{"cue", "manus"},
                    new String[]{"ai.manus.agents"}),
            new Preset("Today AI",
                    new String[]{"today"},
                    new String[]{"ai.today.android.app.cn", "ai.today.android.app"}),
            new Preset("OpenAI dots",
                    new String[]{"dot", "chatgpt", "openai"},
                    new String[]{"com.openai.chatgpt"}),
            new Preset("Grok Bot",
                    new String[]{"grok"},
                    new String[]{"ai.x.grok"}),
    };

    /** Recognizes a clientInfo name, or null when no preset matches. */
    static Preset match(String clientName) {
        if (clientName == null) return null;
        String n = clientName.toLowerCase(Locale.ROOT);
        for (Preset p : PRESETS) {
            for (String kw : p.keywords) {
                if (n.contains(kw)) return p;
            }
        }
        return null;
    }

    /** Display label for the chooser: product name when recognized,
     *  otherwise the raw client name. */
    static String displayName(String clientName) {
        Preset p = match(clientName);
        return p != null ? p.product : clientName;
    }
}
