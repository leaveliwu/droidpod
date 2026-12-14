package me.hyunseob.droidpod;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.util.Log;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * Finds this phone's own wireless-debugging (adbd) endpoints over mDNS and
 * reports the connect port to tsfunnel, which does the actual ADB-over-TLS
 * connection. The pairing port is kept here for the pairing UI.
 *
 * <p>Anyone on the LAN can advertise {@code _adb-tls-connect._tcp}, so a
 * record is only accepted when its host is one of this device's own
 * interface addresses. A connect record must additionally answer a TCP
 * probe on {@code 127.0.0.1:port} before the port is reported: the port
 * tsfunnel dials is always loopback, never the advertised host.
 *
 * <p>Multicast lock: NsdManager discovery is run by the system mDNS
 * daemon, so on stock Android no lock is needed. Some MIUI builds are
 * known to drop multicast delivery to apps without one, and holding a
 * lock while discovery runs is harmless (normal-protection permission,
 * no user prompt), so we hold one for the duration. Whether MIUI
 * actually needs it here is unverified on device.
 */
final class WadbDiscovery {
    private static final String TAG = "WadbDiscovery";
    private static final String CONNECT_TYPE = "_adb-tls-connect._tcp";
    private static final String PAIRING_TYPE = "_adb-tls-pairing._tcp";

    private static final Object LOCK = new Object();
    private static boolean running;
    private static int generation;
    private static NsdManager nsd;
    private static NsdManager.DiscoveryListener connectListener;
    private static NsdManager.DiscoveryListener pairingListener;
    private static WifiManager.MulticastLock multicastLock;

    /** Service names currently seen, per type; guards stale resolve results. */
    private static final Set<String> foundConnect = new HashSet<>();
    private static final Set<String> foundPairing = new HashSet<>();
    /** The accepted service whose port is in effect, per type. */
    private static String connectServiceName;
    private static String pairingServiceName;

    private static volatile int pairingPort;
    private static volatile int connectPort;

    /** Serializes resolves: concurrent resolveService calls fail on older Android. */
    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wadb-discovery");
        t.setDaemon(true);
        return t;
    });
    private static final ExecutorService reporter = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wadb-report");
        t.setDaemon(true);
        return t;
    });

    private WadbDiscovery() {
    }

    static boolean isRunning() {
        synchronized (LOCK) {
            return running;
        }
    }

    /** The pairing port from the latest accepted pairing record, or 0. */
    static int pairingPort() {
        return pairingPort;
    }

    /** The connect port last reported to tsfunnel, or 0. */
    static int connectPort() {
        return connectPort;
    }

    /** Starts discovery. Idempotent; safe to call from any thread. */
    static void start(Context ctx) {
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            if (running) return;
            running = true;
            generation++;
            final int gen = generation;
            nsd = (NsdManager) app.getSystemService(Context.NSD_SERVICE);
            if (nsd == null) {
                running = false;
                Log.w(TAG, "no NsdManager on this device");
                return;
            }
            acquireMulticastLock(app);
            connectListener = listener(CONNECT_TYPE, gen);
            pairingListener = listener(PAIRING_TYPE, gen);
            boolean any = discover(CONNECT_TYPE, connectListener);
            any |= discover(PAIRING_TYPE, pairingListener);
            if (!any) {
                running = false;
                releaseMulticastLock();
            }
        }
    }

    /**
     * Stops discovery and forgets both ports locally. Does not report
     * port 0: the caller turning the feature off sends op=off, which
     * supersedes the port. Idempotent.
     */
    static void stop() {
        synchronized (LOCK) {
            if (!running) return;
            running = false;
            generation++;
            stopDiscovery(connectListener);
            stopDiscovery(pairingListener);
            connectListener = null;
            pairingListener = null;
            foundConnect.clear();
            foundPairing.clear();
            connectServiceName = null;
            pairingServiceName = null;
            pairingPort = 0;
            connectPort = 0;
            releaseMulticastLock();
        }
    }

    private static boolean discover(String type, NsdManager.DiscoveryListener listener) {
        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "discover " + type + " failed: " + e.getClass().getSimpleName());
            return false;
        }
    }

    private static void stopDiscovery(NsdManager.DiscoveryListener listener) {
        if (nsd == null || listener == null) return;
        try {
            nsd.stopServiceDiscovery(listener);
        } catch (RuntimeException ignored) {
            // Already stopped (e.g. discovery failed to start).
        }
    }

    private static void acquireMulticastLock(Context app) {
        try {
            WifiManager wifi = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
            if (wifi == null) return;
            multicastLock = wifi.createMulticastLock("droidpod-wadb");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();
        } catch (RuntimeException e) {
            multicastLock = null;
            Log.w(TAG, "multicast lock failed: " + e.getClass().getSimpleName());
        }
    }

    private static void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (RuntimeException ignored) {
        }
        multicastLock = null;
    }

    private static NsdManager.DiscoveryListener listener(String type, int gen) {
        boolean pairing = PAIRING_TYPE.equals(type);
        return new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String serviceType) {
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
            }

            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                Log.w(TAG, "discovery start failed for " + serviceType + ": " + errorCode);
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
            }

            @Override
            public void onServiceFound(NsdServiceInfo info) {
                String name = info.getServiceName();
                synchronized (LOCK) {
                    if (!running || gen != generation) return;
                    (pairing ? foundPairing : foundConnect).add(name);
                }
                worker.execute(() -> resolve(info, pairing, gen));
            }

            @Override
            public void onServiceLost(NsdServiceInfo info) {
                String name = info.getServiceName();
                synchronized (LOCK) {
                    if (!running || gen != generation) return;
                    (pairing ? foundPairing : foundConnect).remove(name);
                    if (pairing) {
                        if (name.equals(pairingServiceName)) {
                            pairingServiceName = null;
                            pairingPort = 0;
                        }
                    } else if (name.equals(connectServiceName)) {
                        connectServiceName = null;
                        reportConnectPort(0, gen);
                    }
                }
            }
        };
    }

    /** Runs on the worker thread; resolves one record and applies the safety checks. */
    private static void resolve(NsdServiceInfo found, boolean pairing, int gen) {
        NsdServiceInfo[] resolved = new NsdServiceInfo[1];
        CountDownLatch done = new CountDownLatch(1);
        NsdManager mgr;
        synchronized (LOCK) {
            if (!running || gen != generation) return;
            mgr = nsd;
        }
        try {
            mgr.resolveService(found, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo info, int errorCode) {
                    done.countDown();
                }

                @Override
                public void onServiceResolved(NsdServiceInfo info) {
                    resolved[0] = info;
                    done.countDown();
                }
            });
        } catch (RuntimeException e) {
            return;
        }
        try {
            if (!done.await(5, TimeUnit.SECONDS)) return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        NsdServiceInfo info = resolved[0];
        if (info == null) return;
        int port = info.getPort();
        if (port <= 0 || port > 65535) return;
        if (!isLocalHost(info)) {
            // Another device's adbd on the same LAN, or a spoofed record.
            return;
        }
        String name = info.getServiceName();
        if (pairing) {
            synchronized (LOCK) {
                if (!running || gen != generation || !foundPairing.contains(name)) return;
                pairingServiceName = name;
                pairingPort = port;
            }
            Log.i(TAG, "pairing port " + port);
            return;
        }
        // Connect record: only report once adbd actually answers on
        // loopback. It may take a moment to start listening, so retry.
        for (int attempt = 0; attempt < 5; attempt++) {
            synchronized (LOCK) {
                if (!running || gen != generation || !foundConnect.contains(name)) return;
            }
            if (probeLoopback(port)) {
                synchronized (LOCK) {
                    if (!running || gen != generation || !foundConnect.contains(name)) return;
                    connectServiceName = name;
                    reportConnectPort(port, gen);
                }
                Log.i(TAG, "connect port " + port);
                return;
            }
            try {
                Thread.sleep(1000L << attempt);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        Log.w(TAG, "connect record on port " + port + " never answered on loopback");
    }

    private static boolean probeLoopback(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 800);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** True when any advertised host address is one of this device's interface addresses. */
    private static boolean isLocalHost(NsdServiceInfo info) {
        List<InetAddress> hosts = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 34) {
            hosts.addAll(info.getHostAddresses());
        } else if (info.getHost() != null) {
            hosts.add(info.getHost());
        }
        if (hosts.isEmpty()) return false;
        List<byte[]> local = localAddresses();
        for (InetAddress host : hosts) {
            if (host.isLoopbackAddress()) return true;
            byte[] addr = host.getAddress();
            for (byte[] mine : local) {
                if (Arrays.equals(addr, mine)) return true;
            }
        }
        return false;
    }

    private static List<byte[]> localAddresses() {
        List<byte[]> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                Enumeration<InetAddress> addrs = ifaces.nextElement().getInetAddresses();
                while (addrs.hasMoreElements()) {
                    out.add(addrs.nextElement().getAddress());
                }
            }
        } catch (Exception ignored) {
            // No interface list: only loopback records pass, which is safe.
        }
        return out;
    }

    /** Caller holds LOCK. Reports on the reporter thread, retrying while tsfunnel restarts. */
    private static void reportConnectPort(int port, int gen) {
        if (port == connectPort) return;
        connectPort = port;
        reporter.execute(() -> {
            long backoffMs = 1000;
            for (int attempt = 0; attempt < 8; attempt++) {
                synchronized (LOCK) {
                    // Superseded by a newer port, or discovery stopped
                    // (op=off follows); either way this report is moot.
                    if (gen != generation || connectPort != port) return;
                }
                try {
                    JSONObject res = ControlClient.controlCall("POST", "/control/wadb",
                            new JSONObject().put("op", "port").put("port", port), 4000);
                    if (res.optInt("http_status", 0) == 200) return;
                } catch (Exception ignored) {
                    // tsfunnel is starting or restarting; retry below.
                }
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                backoffMs = Math.min(backoffMs * 2, 15000);
            }
            Log.w(TAG, "could not report connect port " + port);
        });
    }
}
