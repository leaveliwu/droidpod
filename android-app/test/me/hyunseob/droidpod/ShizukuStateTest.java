package me.hyunseob.droidpod;

final class ShizukuStateTest {
    static void run() {
        // decide(installed, binderAlive, preV11, authorized)
        Check.eq(ShizukuState.NOT_INSTALLED,
                ShizukuState.decide(false, false, false, false), "not installed");
        Check.eq(ShizukuState.NOT_INSTALLED,
                ShizukuState.decide(false, true, false, true), "not installed wins");
        Check.eq(ShizukuState.INACTIVE,
                ShizukuState.decide(true, false, false, false), "installed, server dead");
        Check.eq(ShizukuState.INACTIVE,
                ShizukuState.decide(true, false, false, true), "stale authorized ignored");
        Check.eq(ShizukuState.UNAUTHORIZED,
                ShizukuState.decide(true, true, false, false), "running, not authorized");
        Check.eq(ShizukuState.UNAUTHORIZED,
                ShizukuState.decide(true, true, true, true), "pre-v11 unsupported");
        Check.eq(ShizukuState.READY,
                ShizukuState.decide(true, true, false, true), "ready");

        Check.that(ShizukuState.isReady(ShizukuState.READY), "isReady ready");
        Check.that(!ShizukuState.isReady(ShizukuState.INACTIVE), "isReady inactive");
        Check.that(!ShizukuState.isReady(null), "isReady null");

        Check.eq("未安装", ShizukuState.label(ShizukuState.NOT_INSTALLED), "label not installed");
        Check.eq("未激活", ShizukuState.label(ShizukuState.INACTIVE), "label inactive");
        Check.eq("未授权", ShizukuState.label(ShizukuState.UNAUTHORIZED), "label unauthorized");
        Check.eq("就绪", ShizukuState.label(ShizukuState.READY), "label ready");
        Check.eq("未知", ShizukuState.label(null), "label null");

        // Watchdog gate: engaged (was ready once) suppresses wireless-
        // debugging recovery in every later state; never-engaged phones
        // keep the old recovery until Shizuku first becomes ready.
        Check.that(ShizukuState.suppressWadbRecovery(true, ShizukuState.INACTIVE),
                "engaged inactive suppresses");
        Check.that(ShizukuState.suppressWadbRecovery(true, ShizukuState.UNAUTHORIZED),
                "engaged unauthorized suppresses");
        Check.that(ShizukuState.suppressWadbRecovery(false, ShizukuState.READY),
                "ready suppresses");
        Check.that(!ShizukuState.suppressWadbRecovery(false, ShizukuState.INACTIVE),
                "never engaged inactive recovers via wadb");
        Check.that(!ShizukuState.suppressWadbRecovery(false, ShizukuState.NOT_INSTALLED),
                "not installed recovers via wadb");
    }
}
