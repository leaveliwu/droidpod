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
    /**
     * Spacing before reenable attempt 2, 3, 4. Every adb_wifi_enabled
     * write can surface a system wireless-debugging dialog on the main
     * screen, so retries back off hard and then stop: after
     * MAX_REENABLE_ATTEMPTS writes in one drop episode the watchdog goes
     * silent and just waits (discovery still reconnects on its own if
     * the port reappears). Fork.4 retried every 5 minutes forever with a
     * 0->1 cycle each time, which popped a dialog on the main screen
     * every few minutes (2026-12-15 field report).
     */
    static final long[] REENABLE_RETRY_MS = {5 * 60_000, 15 * 60_000, 30 * 60_000};
    static final int MAX_REENABLE_ATTEMPTS = 4;
    /** A drop must last this long before the first write: brief flaps
     *  (Wi-Fi roam, port re-announce) heal themselves without a dialog. */
    static final long DROP_CONFIRM_MS = 20_000;
    /** Recoveries quicker than this are silent: no notification. */
    static final long RECOVERED_NOTIFY_MIN_MS = 2 * 60_000;

    /**
     * @param on feature switch on
     * @param paired pairing done
     * @param connected shell connection up right now
     * @param granted WRITE_SECURE_SETTINGS held
     * @param optOut person revoked the authorization in settings
     * @param dropAgeMs ms since the connection was lost this episode, -1 if none
     * @param reenableAgeMs ms since the last reenable write, -1 if none this episode
     * @param notifiedManual manual notification already shown this episode
     * @param reenableAttempts reenable writes already done this episode
     */
    static Action decide(boolean on, boolean paired, boolean connected, boolean granted,
                         boolean optOut, long dropAgeMs, long reenableAgeMs,
                         boolean notifiedManual, int reenableAttempts) {
        if (!on || !paired) return Action.NONE;
        if (connected) {
            // Connected: never write settings, never reconnect. Only a
            // long drop earns a recovered notification; short flaps end
            // silently (the watchdog clears the episode either way).
            if (dropAgeMs >= RECOVERED_NOTIFY_MIN_MS) return Action.NOTIFY_RECOVERED;
            if (dropAgeMs >= 0) return Action.NONE;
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
        if (reenableAttempts >= MAX_REENABLE_ATTEMPTS) return Action.NONE;
        if (reenableAgeMs < 0) {
            // First write of the episode: only for a confirmed drop
            // (or a cold start, dropAgeMs < 0, where there is no flap
            // to wait out).
            return dropAgeMs < 0 || dropAgeMs >= DROP_CONFIRM_MS
                    ? Action.REENABLE : Action.NONE;
        }
        if (dropAgeMs >= 0 && reenableAgeMs >= REENABLE_GRACE_MS && !notifiedManual) {
            return Action.NOTIFY_MANUAL;
        }
        int spacing = Math.min(reenableAttempts - 1, REENABLE_RETRY_MS.length - 1);
        if (spacing >= 0 && reenableAgeMs >= REENABLE_RETRY_MS[spacing]) {
            return Action.REENABLE;
        }
        return Action.NONE;
    }
}
