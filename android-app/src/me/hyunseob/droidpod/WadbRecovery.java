package me.hyunseob.droidpod;

/**
 * Stage 4 recovery policy for wireless debugging dropping, kept free of
 * Android imports so it is unit-testable on a plain JVM. The watchdog
 * (WadbWatchdog) feeds it the observed state and performs the action.
 *
 * Mika's approach: after pairing, shell grants the app
 * WRITE_SECURE_SETTINGS, so when the system turns wireless debugging
 * off the app writes adb_wifi_enabled=1 itself and recovers without the
 * person. Pinky deliberately does not do this; this fork does, with the
 * authorization shown in settings and revocable there.
 */
final class WadbRecovery {
    private WadbRecovery() {
    }

    enum Action {
        NONE,
        /** Connected but WRITE_SECURE_SETTINGS not granted yet: ask shell to grant it. */
        GRANT,
        /** Wireless debugging is off and we may write the setting: turn it back on. */
        REENABLE,
        /** Auto-recovery cannot fix this: tell the person, with a deep link. */
        NOTIFY_MANUAL,
        /** Was dropped, now connected again: tell the person it recovered. */
        NOTIFY_RECOVERED
    }

    /** How long auto-reenable gets to bring the port back before asking the person. */
    static final long REENABLE_GRACE_MS = 90_000;
    /** Minimum spacing between reenable writes when wireless debugging stays off. */
    static final long REENABLE_RETRY_MS = 5 * 60_000;

    /**
     * @param on feature switch on
     * @param paired pairing done
     * @param connected shell connection up right now
     * @param granted WRITE_SECURE_SETTINGS held
     * @param optOut person revoked the authorization in settings
     * @param dropAgeMs ms since the connection was lost this episode, -1 if none
     * @param reenableAgeMs ms since the last reenable write, -1 if none this episode
     * @param notifiedManual manual notification already shown this episode
     */
    static Action decide(boolean on, boolean paired, boolean connected, boolean granted,
                         boolean optOut, long dropAgeMs, long reenableAgeMs,
                         boolean notifiedManual) {
        if (!on || !paired) return Action.NONE;
        if (connected) {
            if (dropAgeMs >= 0) return Action.NOTIFY_RECOVERED;
            if (!granted && !optOut) return Action.GRANT;
            return Action.NONE;
        }
        // Not connected: wireless debugging off, port not found yet, or
        // the connection is still coming up.
        if (!granted || optOut) {
            // Nothing automatic we may do. Only bother the person when a
            // live session actually dropped, not at every cold start.
            return dropAgeMs >= 0 && !notifiedManual ? Action.NOTIFY_MANUAL : Action.NONE;
        }
        if (reenableAgeMs < 0) return Action.REENABLE;
        if (dropAgeMs >= 0 && reenableAgeMs >= REENABLE_GRACE_MS && !notifiedManual) {
            return Action.NOTIFY_MANUAL;
        }
        if (reenableAgeMs >= REENABLE_RETRY_MS) return Action.REENABLE;
        return Action.NONE;
    }
}
