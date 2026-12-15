package me.hyunseob.droidpod;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import org.json.JSONObject;
import rikka.shizuku.Shizuku;

/**
 * App-process side of the Shizuku shell backend (fork.7). Shizuku is the
 * preferred way to hold shell identity for the background display: the
 * person installs Shizuku, activates it once through wireless debugging,
 * authorizes DroidPod, and after that wireless debugging can stay off —
 * no adb connection to keep alive, no system dialog when it drops. The
 * wireless-debugging backend (wadb in tsfunnel) remains as the fallback
 * whenever Shizuku is not ready.
 *
 * This class owns: state detection (ShizukuState), the permission
 * request, binding ShellUserService (which runs as shell in its own
 * process), and the hand-written Binder transact client for it. tsfunnel
 * reaches it through RpcDispatcher actions shizuku_*; the settings card
 * calls it directly.
 *
 * Binder death (Shizuku stopped, phone rebooted) drops the bound service;
 * the next call re-checks state and either rebinds or reports
 * shizuku_inactive so tsfunnel falls back instead of hammering.
 */
final class ShizukuShell {
    private static final String TAG = "DroidPodShizuku";
    static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";
    private static final int REQUEST_CODE = 0x5a17;
    private static final long BIND_TIMEOUT_MS = 10_000;
    /** SharedPreferences flag: Shizuku was ready at least once. */
    static final String KEY_ENGAGED = "shizuku_engaged";

    private static final Object LOCK = new Object();
    private static IBinder service;
    private static boolean binding;
    private static boolean listenersInstalled;
    private static volatile String lastPermissionResult = "";

    private ShizukuShell() {
    }

    // ---- State -----------------------------------------------------------

    static boolean installed(Context ctx) {
        try {
            ctx.getPackageManager().getPackageInfo(SHIZUKU_PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Current ShizukuState string; never throws. */
    static String state(Context ctx) {
        installListeners(ctx);
        boolean installed = installed(ctx);
        boolean alive = false;
        boolean preV11 = false;
        boolean authorized = false;
        if (installed) {
            try {
                alive = Shizuku.pingBinder();
            } catch (Throwable ignored) {
            }
            if (alive) {
                try {
                    preV11 = Shizuku.isPreV11();
                    authorized = !preV11 && Shizuku.checkSelfPermission()
                            == PackageManager.PERMISSION_GRANTED;
                } catch (Throwable ignored) {
                    // Binder died between ping and check: report inactive
                    // rather than a stale authorized.
                    alive = false;
                }
            }
        }
        String state = ShizukuState.decide(installed, alive, preV11, authorized);
        if (ShizukuState.isReady(state)) markEngaged(ctx);
        return state;
    }

    static boolean ready(Context ctx) {
        return ShizukuState.isReady(state(ctx));
    }

    /** True once Shizuku has been seen ready; gates watchdog recovery. */
    static boolean engaged(Context ctx) {
        return ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENGAGED, false);
    }

    private static void markEngaged(Context ctx) {
        if (!engaged(ctx)) {
            ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_ENGAGED, true).apply();
            Log.i(TAG, "Shizuku ready; marked engaged");
        }
    }

    /** Status object for tsfunnel (shizuku_status) and the settings card. */
    static JSONObject statusJson(Context ctx) throws Exception {
        String state = state(ctx);
        JSONObject out = new JSONObject();
        out.put("state", state);
        out.put("installed", !ShizukuState.NOT_INSTALLED.equals(state));
        out.put("running", ShizukuState.READY.equals(state)
                || ShizukuState.UNAUTHORIZED.equals(state));
        out.put("authorized", ShizukuState.READY.equals(state));
        out.put("ready", ShizukuState.READY.equals(state));
        out.put("engaged", engaged(ctx));
        synchronized (LOCK) {
            out.put("service_bound", service != null);
        }
        if (out.optBoolean("running")) {
            try {
                out.put("uid", Shizuku.getUid());
                out.put("version", Shizuku.getVersion());
            } catch (Throwable ignored) {
            }
        }
        if (!lastPermissionResult.isEmpty()) {
            out.put("last_permission_result", lastPermissionResult);
        }
        return out;
    }

    // ---- Permission --------------------------------------------------------

    /**
     * Asks Shizuku to show its authorization dialog for DroidPod. The
     * result arrives through the listener and is reflected by state();
     * the settings card polls, so nothing here blocks on the person.
     * Returns false when there is nothing to ask (not installed/inactive).
     */
    static boolean requestPermission(Context ctx) {
        installListeners(ctx);
        String state = state(ctx);
        if (ShizukuState.READY.equals(state)) return true;
        if (!ShizukuState.UNAUTHORIZED.equals(state)) return false;
        try {
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                lastPermissionResult = "denied_dont_ask_again";
                Log.w(TAG, "permission rationale: denied with don't-ask-again; "
                        + "the person must allow DroidPod inside Shizuku");
                return false;
            }
            Shizuku.requestPermission(REQUEST_CODE);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "requestPermission failed: " + t);
            return false;
        }
    }

    private static void installListeners(Context ctx) {
        synchronized (LOCK) {
            if (listenersInstalled) return;
            listenersInstalled = true;
        }
        Context app = ctx.getApplicationContext();
        try {
            Shizuku.addRequestPermissionResultListener((requestCode, grantResult) -> {
                boolean granted = grantResult == PackageManager.PERMISSION_GRANTED;
                lastPermissionResult = granted ? "granted" : "denied";
                Log.i(TAG, "permission result granted=" + granted);
                if (granted) markEngaged(app);
            });
            Shizuku.addBinderDeadListener(() -> {
                Log.w(TAG, "Shizuku binder died; dropping bound service");
                synchronized (LOCK) {
                    service = null;
                    binding = false;
                    LOCK.notifyAll();
                }
            });
            Shizuku.addBinderReceivedListener(() ->
                    Log.i(TAG, "Shizuku binder received"));
        } catch (Throwable t) {
            Log.w(TAG, "installing Shizuku listeners failed: " + t);
        }
    }

    // ---- UserService binding ----------------------------------------------

    private static Shizuku.UserServiceArgs userServiceArgs(Context ctx) {
        int version = 1;
        try {
            version = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).versionCode;
        } catch (Exception ignored) {
        }
        // processNameSuffix is mandatory (bindUserService NPEs without
        // it); tag is explicit so identity survives class renames;
        // version follows versionCode so an upgrade replaces the old
        // service process instead of talking to stale code. daemon=false:
        // the service dies with the app instead of outliving it.
        return new Shizuku.UserServiceArgs(
                new ComponentName(ctx.getPackageName(), ShellUserService.class.getName()))
                .processNameSuffix("shell")
                .tag("droidpod-shell")
                .version(version)
                .daemon(false);
    }

    private static final ServiceConnection CONNECTION = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            synchronized (LOCK) {
                service = binder;
                binding = false;
                LOCK.notifyAll();
            }
            Log.i(TAG, "ShellUserService connected");
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            synchronized (LOCK) {
                service = null;
                binding = false;
                LOCK.notifyAll();
            }
            Log.w(TAG, "ShellUserService disconnected");
        }
    };

    /**
     * Returns the bound ShellUserService binder, binding first when
     * needed. Throws BridgeException with a structured code when Shizuku
     * is not ready, so tsfunnel can fall back to wireless debugging.
     */
    static IBinder requireService(Context ctx) throws BridgeException {
        installListeners(ctx);
        String state = state(ctx);
        if (!ShizukuState.isReady(state)) {
            throw BridgeException.notSent("shizuku_" + state,
                    "Shizuku is " + state + "; activate it and authorize DroidPod, "
                            + "or use wireless debugging.");
        }
        long deadline = System.currentTimeMillis() + BIND_TIMEOUT_MS;
        synchronized (LOCK) {
            while (service == null) {
                if (!binding) {
                    binding = true;
                    try {
                        Shizuku.bindUserService(userServiceArgs(ctx), CONNECTION);
                    } catch (Throwable t) {
                        binding = false;
                        throw BridgeException.notSent("shizuku_bind_failed",
                                "bindUserService failed: " + t);
                    }
                }
                long wait = deadline - System.currentTimeMillis();
                if (wait <= 0) {
                    binding = false;
                    throw BridgeException.notSent("shizuku_bind_timeout",
                            "ShellUserService did not connect within "
                                    + BIND_TIMEOUT_MS + "ms");
                }
                try {
                    LOCK.wait(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw BridgeException.notSent("shizuku_bind_failed", "interrupted");
                }
                if (service == null && !Shizuku.pingBinder()) {
                    binding = false;
                    throw BridgeException.notSent("shizuku_inactive",
                            "Shizuku stopped while binding the shell service");
                }
            }
            return service;
        }
    }

    /** Unbinds and destroys the UserService (feature off / Revoke All). */
    static void stopService(Context ctx) {
        IBinder binder;
        synchronized (LOCK) {
            binder = service;
            service = null;
            binding = false;
            LOCK.notifyAll();
        }
        if (binder != null) {
            Parcel data = Parcel.obtain();
            try {
                binder.transact(ShellUserService.TX_DESTROY, data, null, IBinder.FLAG_ONEWAY);
            } catch (Throwable ignored) {
            } finally {
                data.recycle();
            }
        }
        try {
            if (Shizuku.pingBinder()) {
                Shizuku.unbindUserService(userServiceArgs(ctx), CONNECTION, true);
            }
        } catch (Throwable ignored) {
        }
    }

    // ---- Transact client ----------------------------------------------------

    private static Parcel transact(Context ctx, int code, Parcel data) throws BridgeException {
        IBinder binder;
        try {
            binder = requireService(ctx);
        } catch (BridgeException e) {
            data.recycle();
            throw e;
        }
        Parcel reply = Parcel.obtain();
        try {
            binder.transact(code, data, reply, 0);
            reply.readException();
            return reply;
        } catch (RemoteException e) {
            reply.recycle();
            // A dead service process must not stay cached: the next call
            // rebinds (or reports inactive and tsfunnel falls back).
            synchronized (LOCK) {
                if (service == binder) service = null;
            }
            throw BridgeException.notSent("shizuku_service_error",
                    "shell service call failed: " + e.getMessage());
        } finally {
            data.recycle();
        }
    }

    static final class RunResult {
        final int exit;
        final String output;

        RunResult(int exit, String output) {
            this.exit = exit;
            this.output = output;
        }
    }

    static RunResult run(Context ctx, String cmd) throws BridgeException {
        Parcel data = Parcel.obtain();
        data.writeString(cmd);
        Parcel reply = transact(ctx, ShellUserService.TX_RUN, data);
        try {
            return new RunResult(reply.readInt(), reply.readString());
        } finally {
            reply.recycle();
        }
    }

    /** Returns a loopback port bridged to the command's stdin/stdout. */
    static int openExec(Context ctx, String cmd) throws BridgeException {
        Parcel data = Parcel.obtain();
        data.writeString(cmd);
        Parcel reply = transact(ctx, ShellUserService.TX_OPEN_EXEC, data);
        try {
            return reply.readInt();
        } finally {
            reply.recycle();
        }
    }

    /** Returns a loopback port bridged to an abstract local socket. */
    static int openAbstract(Context ctx, String name) throws BridgeException {
        Parcel data = Parcel.obtain();
        data.writeString(name);
        Parcel reply = transact(ctx, ShellUserService.TX_OPEN_ABSTRACT, data);
        try {
            return reply.readInt();
        } finally {
            reply.recycle();
        }
    }

    /**
     * Copies src to dst with shell identity. Shell cannot read
     * app-private storage, so when the direct copy is refused the file
     * is staged through the app's external files dir (shell-readable, no
     * permission needed for our own dir) and copied from there; the
     * staged copy is removed afterwards either way.
     */
    static long copy(Context ctx, String src, String dst) throws BridgeException {
        try {
            return copyTransact(ctx, src, dst);
        } catch (BridgeException direct) {
            File staged = stageForShell(ctx, src);
            if (staged == null) throw direct;
            try {
                return copyTransact(ctx, staged.getAbsolutePath(), dst);
            } finally {
                //noinspection ResultOfMethodCallIgnored
                staged.delete();
            }
        }
    }

    private static long copyTransact(Context ctx, String src, String dst)
            throws BridgeException {
        Parcel data = Parcel.obtain();
        data.writeString(src);
        data.writeString(dst);
        Parcel reply = transact(ctx, ShellUserService.TX_COPY_FILE, data);
        try {
            return reply.readLong();
        } finally {
            reply.recycle();
        }
    }

    private static File stageForShell(Context ctx, String src) {
        File dir = ctx.getExternalFilesDir(null);
        if (dir == null) dir = ctx.getExternalCacheDir();
        if (dir == null) return null;
        File staged = new File(dir, "shizuku-stage-" + System.currentTimeMillis() + ".bin");
        byte[] buf = new byte[64 * 1024];
        try (InputStream in = new FileInputStream(new File(src));
             OutputStream out = new FileOutputStream(staged)) {
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return staged;
        } catch (Exception e) {
            Log.w(TAG, "staging " + src + " for shell copy failed: " + e);
            //noinspection ResultOfMethodCallIgnored
            staged.delete();
            return null;
        }
    }
}
