package me.hyunseob.droidpod;

/**
 * Shizuku setup state, kept free of Android imports so it is unit-testable
 * on a plain JVM (like WadbRecovery). ShizukuShell feeds it what it can
 * observe; the settings card and tsfunnel both read the resulting state
 * string, so the names here are a wire contract with the Go side:
 * not_installed / inactive / unauthorized / ready.
 *
 * "Ready" is the only state the shell backend may use: the Shizuku app is
 * installed, its server is running (started once through wireless
 * debugging, or root), and the person authorized DroidPod in Shizuku.
 * Anything else falls back to the wireless-debugging backend.
 */
final class ShizukuState {
    private ShizukuState() {
    }

    static final String NOT_INSTALLED = "not_installed";
    static final String INACTIVE = "inactive";
    static final String UNAUTHORIZED = "unauthorized";
    static final String READY = "ready";

    /**
     * @param installed the Shizuku app (moe.shizuku.privileged.api) is present
     * @param binderAlive Shizuku.pingBinder(): the server process is running
     * @param preV11 server too old for the permission API (unsupported)
     * @param authorized checkSelfPermission() == PERMISSION_GRANTED; only
     *                   meaningful when the binder is alive
     */
    static String decide(boolean installed, boolean binderAlive,
                         boolean preV11, boolean authorized) {
        if (!installed) return NOT_INSTALLED;
        if (!binderAlive) return INACTIVE;
        if (preV11) return UNAUTHORIZED;
        return authorized ? READY : UNAUTHORIZED;
    }

    static boolean isReady(String state) {
        return READY.equals(state);
    }

    /** Settings-card label, Chinese like the rest of the card. */
    static String label(String state) {
        if (state == null) return "未知";
        switch (state) {
            case NOT_INSTALLED: return "未安装";
            case INACTIVE: return "未激活";
            case UNAUTHORIZED: return "未授权";
            case READY: return "就绪";
            default: return state;
        }
    }

    /**
     * Whether the wireless-debugging watchdog must keep its hands off:
     * once Shizuku has been seen ready ("engaged"), the person is relying
     * on it and may have turned wireless debugging off on purpose, so the
     * watchdog never writes adb_wifi_enabled or pops the system dialog to
     * recover — it only asks for Shizuku to be re-activated, once. Before
     * Shizuku was ever ready the old wireless-debugging recovery applies.
     */
    static boolean suppressWadbRecovery(boolean engaged, String state) {
        return engaged || isReady(state);
    }
}
