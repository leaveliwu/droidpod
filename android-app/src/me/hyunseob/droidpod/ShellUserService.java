package me.hyunseob.droidpod;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The Shizuku UserService: this class is loaded by Shizuku into a fresh
 * app_process running as shell (uid 2000, or root when Shizuku was started
 * with root), never in DroidPod's own process. It is the shell identity
 * the background display needs, without holding a wireless-debugging
 * connection open.
 *
 * The protocol is hand-written Binder transact instead of AIDL because
 * this build has no Gradle/AIDL step; ShizukuShell speaks the other end
 * and the codes below are the whole contract:
 *
 *   RUN          (String cmd)            -> (int exit, String output)
 *   OPEN_EXEC    (String cmd)            -> (int loopbackPort)
 *   OPEN_ABSTRACT(String name)           -> (int loopbackPort)
 *   COPY_FILE    (String src, String dst)-> (long bytes)
 *   DESTROY      16777115                -> System.exit(0)
 *
 * OPEN_* hand back a loopback TCP port instead of a stream because the
 * consumer is tsfunnel (Go), which dials 127.0.0.1 and then speaks the
 * scrcpy protocol over that socket exactly as it did over an adb stream.
 * The listener accepts one connection, pumps both ways, and tears the
 * child process / abstract socket down when the TCP side closes. A port
 * nobody dials within the accept timeout is closed again, so a failed
 * start cannot leak listeners in the shell process.
 *
 * This process is not a normal app process: no registerReceiver, no
 * ContentResolver, no SharedPreferences. Only plain Java, files, sockets
 * and child processes are used here.
 */
public class ShellUserService extends Binder {
    private static final String TAG = "DroidPodShellSvc";

    static final int TX_RUN = 1;
    static final int TX_OPEN_EXEC = 2;
    static final int TX_OPEN_ABSTRACT = 3;
    static final int TX_COPY_FILE = 4;
    /** Shizuku's destroy transaction (16777114 in AIDL, +1 on the wire). */
    static final int TX_DESTROY = 16777115;

    private static final int MAX_OUTPUT_BYTES = 64 * 1024;
    private static final int ACCEPT_TIMEOUT_MS = 30_000;
    private static final int RUN_TIMEOUT_MS = 25_000;

    // Shizuku v13 tries the Context constructor first; older servers use
    // the default one. The Context is not a working app context here and
    // is deliberately not kept.
    public ShellUserService() {
    }

    public ShellUserService(Context context) {
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        try {
            switch (code) {
                case TX_RUN: {
                    String cmd = data.readString();
                    RunResult r = run(cmd);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeInt(r.exit);
                        reply.writeString(r.output);
                    }
                    return true;
                }
                case TX_OPEN_EXEC: {
                    int port = openExec(data.readString());
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeInt(port);
                    }
                    return true;
                }
                case TX_OPEN_ABSTRACT: {
                    int port = openAbstract(data.readString());
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeInt(port);
                    }
                    return true;
                }
                case TX_COPY_FILE: {
                    String src = data.readString();
                    String dst = data.readString();
                    long bytes = copyFile(src, dst);
                    if (reply != null) {
                        reply.writeNoException();
                        reply.writeLong(bytes);
                    }
                    return true;
                }
                case TX_DESTROY: {
                    Log.i(TAG, "destroy requested, exiting");
                    System.exit(0);
                    return true;
                }
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        } catch (Exception e) {
            // Surface the failure to the caller as a RemoteException with
            // the message; ShizukuShell turns it into a structured error.
            Log.w(TAG, "transact " + code + " failed: " + e);
            throw new RemoteException(String.valueOf(e.getMessage()));
        }
    }

    private static final class RunResult {
        final int exit;
        final String output;

        RunResult(int exit, String output) {
            this.exit = exit;
            this.output = output;
        }
    }

    /** Runs one shell command, stdout+stderr merged, output capped. */
    private RunResult run(String cmd) throws Exception {
        if (cmd == null || cmd.isEmpty()) throw new IllegalArgumentException("cmd is required");
        Process p = new ProcessBuilder("/system/bin/sh", "-c", cmd)
                .redirectErrorStream(true)
                .start();
        // Drain on a thread: a command that fills the pipe buffer while
        // we wait would deadlock. Keep only the first MAX_OUTPUT_BYTES,
        // like the wadb shell path does.
        StringBuilder out = new StringBuilder();
        Thread drain = new Thread(() -> {
            byte[] buf = new byte[8192];
            int kept = 0;
            try (InputStream in = p.getInputStream()) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (kept < MAX_OUTPUT_BYTES) {
                        int take = Math.min(n, MAX_OUTPUT_BYTES - kept);
                        out.append(new String(buf, 0, take, StandardCharsets.UTF_8));
                        kept += take;
                    }
                }
            } catch (IOException ignored) {
            }
        }, "shell-run-drain");
        drain.setDaemon(true);
        drain.start();
        boolean done = p.waitFor(RUN_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        if (!done) {
            p.destroyForcibly();
            throw new IOException("shell command timed out after " + RUN_TIMEOUT_MS + "ms");
        }
        drain.join(2000);
        return new RunResult(p.exitValue(), out.toString());
    }

    /**
     * Starts cmd under sh and bridges its stdout/stdin to a one-shot
     * loopback listener. stderr is merged into stdout, matching adbd's
     * shell: service, which is what the scrcpy log reader expects.
     * Closing the TCP side kills the process.
     */
    private int openExec(String cmd) throws Exception {
        if (cmd == null || cmd.isEmpty()) throw new IllegalArgumentException("cmd is required");
        Process p = new ProcessBuilder("/system/bin/sh", "-c", cmd)
                .redirectErrorStream(true)
                .start();
        ServerSocket listener = listen();
        Thread bridge = new Thread(() -> {
            Socket tcp = acceptOne(listener);
            if (tcp == null) {
                p.destroyForcibly();
                return;
            }
            AtomicBoolean closed = new AtomicBoolean(false);
            Thread toProc = pump(tcp, p.getOutputStream(), () -> {
                // The TCP side closing is the stop signal: kill the
                // process, which also ends the output pump below.
                if (closed.compareAndSet(false, true)) {
                    try { p.getOutputStream().close(); } catch (IOException ignored) { }
                    p.destroyForcibly();
                }
            });
            toProc.start();
            // Process output -> TCP runs on this thread; when the process
            // exits (or the TCP side goes away and the write fails) the
            // session is over.
            pumpBlocking(p.getInputStream(), tcp);
            closeQuietly(tcp);
            p.destroyForcibly();
        }, "shell-exec-bridge");
        bridge.setDaemon(true);
        bridge.start();
        return listener.getLocalPort();
    }

    /**
     * Bridges a loopback TCP port to an abstract-namespace local socket
     * (the scrcpy server's video/control sockets). The abstract connect
     * happens when tsfunnel dials in, not before: the server may not be
     * listening yet when the port is handed out, and tsfunnel retries the
     * whole open until it is.
     */
    private int openAbstract(String name) throws Exception {
        if (name == null || name.isEmpty()) throw new IllegalArgumentException("name is required");
        ServerSocket listener = listen();
        Thread bridge = new Thread(() -> {
            Socket tcp = acceptOne(listener);
            if (tcp == null) return;
            LocalSocket local = new LocalSocket();
            try {
                local.connect(new LocalSocketAddress(
                        name, LocalSocketAddress.Namespace.ABSTRACT));
            } catch (IOException e) {
                // Not listening yet: close the TCP side so tsfunnel's
                // retry loop asks again instead of hanging on a dead port.
                Log.w(TAG, "abstract connect " + name + " failed: " + e.getMessage());
                closeQuietly(tcp);
                closeQuietly(local);
                return;
            }
            try {
                Thread toLocal = pump(tcp, local.getOutputStream(), () -> {
                    // TCP closed: drop the abstract socket too, so the
                    // server sees its video/control peer go away.
                    closeQuietly(local);
                });
                toLocal.start();
                pumpBlocking(local.getInputStream(), tcp);
            } catch (IOException e) {
                Log.w(TAG, "abstract bridge " + name + " failed: " + e.getMessage());
            }
            closeQuietly(tcp);
            closeQuietly(local);
        }, "shell-abstract-bridge");
        bridge.setDaemon(true);
        bridge.start();
        return listener.getLocalPort();
    }

    /**
     * Copies a file with shell identity (the scrcpy jar into
     * /data/local/tmp). Shell cannot read app-private storage, so the
     * app side stages the source somewhere shell-readable first when
     * the direct copy is refused — see ShizukuShell.copy.
     */
    private long copyFile(String src, String dst) throws Exception {
        if (src == null || dst == null) throw new IllegalArgumentException("src and dst are required");
        long total = 0;
        byte[] buf = new byte[64 * 1024];
        try (InputStream in = new FileInputStream(new File(src));
             OutputStream out = new FileOutputStream(new File(dst))) {
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
        }
        return total;
    }

    private static ServerSocket listen() throws IOException {
        ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        s.setSoTimeout(ACCEPT_TIMEOUT_MS);
        return s;
    }

    private static Socket acceptOne(ServerSocket listener) {
        try {
            Socket tcp = listener.accept();
            tcp.setTcpNoDelay(true);
            return tcp;
        } catch (IOException e) {
            Log.w(TAG, "bridge accept failed: " + e.getMessage());
            return null;
        } finally {
            try { listener.close(); } catch (IOException ignored) { }
        }
    }

    /** TCP -> stream pump on its own thread; onEof runs when TCP closes. */
    private static Thread pump(Socket tcp, OutputStream out, Runnable onEof) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[32 * 1024];
            try {
                InputStream in = tcp.getInputStream();
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            } catch (IOException ignored) {
            } finally {
                onEof.run();
            }
        }, "shell-bridge-in");
        t.setDaemon(true);
        return t;
    }

    /** Stream -> TCP pump on the calling thread until either side ends. */
    private static void pumpBlocking(InputStream in, Socket tcp) {
        byte[] buf = new byte[32 * 1024];
        try {
            OutputStream out = tcp.getOutputStream();
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(Socket s) {
        try { s.close(); } catch (IOException ignored) { }
    }

    private static void closeQuietly(LocalSocket s) {
        try { s.close(); } catch (IOException ignored) { }
    }
}
