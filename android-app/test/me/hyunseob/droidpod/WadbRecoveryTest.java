package me.hyunseob.droidpod;

final class WadbRecoveryTest {
    private static WadbRecovery.Action d(boolean on, boolean paired, boolean connected,
            boolean granted, boolean optOut, long dropAge, long reenableAge,
            boolean notified, int attempts) {
        return WadbRecovery.decide(on, paired, connected, granted, optOut,
                dropAge, reenableAge, notified, attempts);
    }

    static void run() {
        // Off or unpaired: never act.
        Check.eq(WadbRecovery.Action.NONE, d(false, true, false, true, false, 1000, -1, false, 0), "off");
        Check.eq(WadbRecovery.Action.NONE, d(true, false, false, true, false, 1000, -1, false, 0), "unpaired");
        // Connected, not granted: grant via shell (unless opted out).
        Check.eq(WadbRecovery.Action.GRANT, d(true, true, true, false, false, -1, -1, false, 0), "grant");
        Check.eq(WadbRecovery.Action.NONE, d(true, true, true, false, true, -1, -1, false, 0), "opted out");
        // Connected steady: never write, never reconnect (fork.5 anti-popup).
        Check.eq(WadbRecovery.Action.NONE, d(true, true, true, true, false, -1, -1, false, 0), "steady");
        // Short flap recovered: silent, no notification.
        Check.eq(WadbRecovery.Action.NONE, d(true, true, true, true, false, 30_000, 10_000, false, 1), "short flap silent");
        // Long drop recovered: one notification, wins over grant.
        Check.eq(WadbRecovery.Action.NOTIFY_RECOVERED,
                d(true, true, true, false, false, 180_000, 170_000, false, 1), "recovered");
        // Drop must confirm 20 s before the first write (flap damping).
        Check.eq(WadbRecovery.Action.NONE, d(true, true, false, true, false, 5_000, -1, false, 0), "unconfirmed drop");
        Check.eq(WadbRecovery.Action.REENABLE, d(true, true, false, true, false, 25_000, -1, false, 0), "reenable");
        // Grace, then manual once.
        Check.eq(WadbRecovery.Action.NONE, d(true, true, false, true, false, 55_000, 30_000, false, 1), "grace");
        Check.eq(WadbRecovery.Action.NOTIFY_MANUAL,
                d(true, true, false, true, false, 120_000, 95_000, false, 1), "manual");
        Check.eq(WadbRecovery.Action.NONE, d(true, true, false, true, false, 140_000, 110_000, true, 1), "notified");
        // Retries back off 5m / 15m / 30m, then stop for the episode.
        Check.eq(WadbRecovery.Action.NONE, d(true, true, false, true, false, 200_000, 180_000, true, 1), "retry too soon");
        Check.eq(WadbRecovery.Action.REENABLE, d(true, true, false, true, false, 400_000, 300_000, true, 1), "retry 2");
        Check.eq(WadbRecovery.Action.NONE, d(true, true, false, true, false, 900_000, 600_000, true, 2), "retry 3 too soon");
        Check.eq(WadbRecovery.Action.REENABLE, d(true, true, false, true, false, 1_300_000, 900_000, true, 2), "retry 3");
        Check.eq(WadbRecovery.Action.REENABLE, d(true, true, false, true, false, 3_200_000, 1_800_000, true, 3), "retry 4");
        Check.eq(WadbRecovery.Action.NONE, d(true, true, false, true, false, 9_999_000, 9_999_000, true, 4), "attempts exhausted silent");
        // Cold start, wireless debugging off, granted: reenable without bothering.
        Check.eq(WadbRecovery.Action.REENABLE, d(true, true, false, true, false, -1, -1, false, 0), "cold reenable");
        // Dropped without the grant: manual notice once.
        Check.eq(WadbRecovery.Action.NOTIFY_MANUAL, d(true, true, false, false, false, 1000, -1, false, 0), "no grant manual");
        Check.eq(WadbRecovery.Action.NONE, d(true, true, false, false, false, -1, -1, false, 0), "cold no grant quiet");
    }
}
