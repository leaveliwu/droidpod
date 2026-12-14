package me.hyunseob.droidpod;

final class WadbRecoveryTest {
    static void run() {
        // Off or unpaired: never act.
        Check.eq(WadbRecovery.Action.NONE,
                WadbRecovery.decide(false, true, false, true, false, 1000, -1, false), "off");
        Check.eq(WadbRecovery.Action.NONE,
                WadbRecovery.decide(true, false, false, true, false, 1000, -1, false), "unpaired");
        // Connected, not granted: grant via shell (unless opted out).
        Check.eq(WadbRecovery.Action.GRANT,
                WadbRecovery.decide(true, true, true, false, false, -1, -1, false), "grant");
        Check.eq(WadbRecovery.Action.NONE,
                WadbRecovery.decide(true, true, true, false, true, -1, -1, false), "opted out");
        Check.eq(WadbRecovery.Action.NONE,
                WadbRecovery.decide(true, true, true, true, false, -1, -1, false), "steady");
        // Dropped and back: recovered notice wins over grant.
        Check.eq(WadbRecovery.Action.NOTIFY_RECOVERED,
                WadbRecovery.decide(true, true, true, false, false, 5000, 4000, false), "recovered");
        // Dropped, granted: reenable at once, then grace, then manual, then retry.
        Check.eq(WadbRecovery.Action.REENABLE,
                WadbRecovery.decide(true, true, false, true, false, 0, -1, false), "reenable");
        Check.eq(WadbRecovery.Action.NONE,
                WadbRecovery.decide(true, true, false, true, false, 30_000, 30_000, false), "grace");
        Check.eq(WadbRecovery.Action.NOTIFY_MANUAL,
                WadbRecovery.decide(true, true, false, true, false, 100_000, 95_000, false), "manual");
        Check.eq(WadbRecovery.Action.NONE,
                WadbRecovery.decide(true, true, false, true, false, 120_000, 110_000, true), "notified");
        Check.eq(WadbRecovery.Action.REENABLE,
                WadbRecovery.decide(true, true, false, true, false, 400_000, 300_000, true), "retry");
        // Cold start, wireless debugging off, granted: reenable without bothering.
        Check.eq(WadbRecovery.Action.REENABLE,
                WadbRecovery.decide(true, true, false, true, false, -1, -1, false), "cold reenable");
        // Dropped without the grant: manual notice once.
        Check.eq(WadbRecovery.Action.NOTIFY_MANUAL,
                WadbRecovery.decide(true, true, false, false, false, 1000, -1, false), "no grant manual");
        Check.eq(WadbRecovery.Action.NONE,
                WadbRecovery.decide(true, true, false, false, false, -1, -1, false), "cold no grant quiet");
    }
}
