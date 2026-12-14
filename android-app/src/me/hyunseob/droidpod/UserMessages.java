package me.hyunseob.droidpod;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Messages the person typed in the floating capsule for the agent
 * (Mika's capsule input, addressed to Muse instead of an on-phone
 * model). Kept in a small persisted queue: phone_status reports the
 * unread ones and phone_ack_messages marks them read, so a message
 * survives process death and is never lost because the agent read
 * status at the wrong moment. The same text also goes out as a
 * bg_user_message webhook event when the agent event bridge is on;
 * that is the one agent event allowed to carry text, because the
 * person typed it for the agent on purpose.
 */
final class UserMessages {
    private static final String KEY = "user_messages";
    private static final int MAX_KEPT = 50;
    static final int MAX_TEXT = 2000;

    private UserMessages() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE);
    }

    private static synchronized JSONArray load(Context ctx) {
        try {
            return new JSONArray(prefs(ctx).getString(KEY, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static synchronized void save(Context ctx, JSONArray arr) {
        prefs(ctx).edit().putString(KEY, arr.toString()).apply();
    }

    /** Queues one message; returns its id, or -1 for blank text. */
    static synchronized long add(Context ctx, String text) {
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) return -1;
        if (trimmed.length() > MAX_TEXT) trimmed = trimmed.substring(0, MAX_TEXT);
        JSONArray arr = load(ctx);
        long id = System.currentTimeMillis();
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("ts", id);
            o.put("text", trimmed);
            o.put("read", false);
            arr.put(o);
            while (arr.length() > MAX_KEPT) arr.remove(0);
        } catch (Exception e) {
            return -1;
        }
        save(ctx, arr);
        return id;
    }

    /** Unread messages, oldest first: [{id, ts, text}]. Reading does not mark read. */
    static synchronized JSONArray unreadJson(Context ctx) {
        JSONArray out = new JSONArray();
        JSONArray arr = load(ctx);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || o.optBoolean("read", false)) continue;
            try {
                JSONObject m = new JSONObject();
                m.put("id", o.optLong("id"));
                m.put("ts", o.optLong("ts"));
                m.put("text", o.optString("text", ""));
                out.put(m);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    static synchronized int unreadCount(Context ctx) {
        return unreadJson(ctx).length();
    }

    /**
     * Marks messages read: the given ids, or all unread when ids is
     * null/empty. Returns how many were newly marked.
     */
    static synchronized int ack(Context ctx, JSONArray ids) {
        JSONArray arr = load(ctx);
        int marked = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || o.optBoolean("read", false)) continue;
            boolean match = ids == null || ids.length() == 0;
            for (int j = 0; !match && j < ids.length(); j++) {
                match = ids.optLong(j, -1) == o.optLong("id");
            }
            if (match) {
                try {
                    o.put("read", true);
                    marked++;
                } catch (Exception ignored) {
                }
            }
        }
        if (marked > 0) save(ctx, arr);
        return marked;
    }
}
