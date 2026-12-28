package io.github.sspeaker.hyperlinkfork;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.security.GeneralSecurityException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Automatic setup through Wireless debugging. It runs exactly one command, once: it approves the links in the manifest of
 * HyperLinkFork. Settings of other apps are not touched, and uninstalling HyperLinkFork takes the approval away.
 */
final class Setup {
    private Setup() {}

    /** The service was not announced: Wireless debugging is off, or no code is on the screen. */
    static final class NotFound extends IOException { NotFound(String service) { super(service + " not found"); } }

    private interface Work { void run(int port) throws IOException, GeneralSecurityException; }

    static boolean available() { return Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA; }

    static boolean paired(Context c) { return c.getSharedPreferences("setup", Context.MODE_PRIVATE).getBoolean("paired", false); }

    private static void setPaired(Context c, boolean on) { c.getSharedPreferences("setup", Context.MODE_PRIVATE).edit().putBoolean("paired", on).apply(); }

    static void pair(Context c, String code) throws IOException, GeneralSecurityException, InterruptedException {
        onPort(c, "_adb-tls-pairing._tcp", port -> Adb.pair(port, code));
        setPaired(c, true);
    }

    static void approve(Context c) throws IOException, GeneralSecurityException, InterruptedException {
        String output;
        try { output = shell(c, "pm set-app-links --package " + c.getPackageName() + " 2 all"); }
        catch (javax.net.ssl.SSLException e) { setPaired(c, false); throw e; } // the phone no longer knows our key
        if (!Rules.approved(c)) throw new IOException(output.isEmpty() ? "Android did not accept the approval" : output);
    }

    static String shell(Context c, String command) throws IOException, GeneralSecurityException, InterruptedException {
        String[] output = {""};
        onPort(c, "_adb-tls-connect._tcp", port -> output[0] = Adb.shell(port, command));
        return output[0];
    }

    /** Diagnostic builds only: classic adb on port 5555 until the next restart. Each computer still needs "Allow" on the phone. */
    static void openToComputer(Context c) throws IOException, GeneralSecurityException, InterruptedException {
        onPort(c, "_adb-tls-connect._tcp", port -> {
            // adbd restarts at once and may cut the connection before it answers.
            try { Adb.service(port, "tcpip:5555"); } catch (java.io.EOFException | java.net.SocketException ignored) {}
        });
    }

    /** Finds the port of this phone's own service; other devices in the same network announce theirs too. */
    private static void onPort(Context c, String service, Work work) throws IOException, GeneralSecurityException, InterruptedException {
        NsdManager nsd = c.getSystemService(NsdManager.class);
        BlockingQueue<Integer> ports = new LinkedBlockingQueue<>();
        NsdManager.DiscoveryListener found = new NsdManager.DiscoveryListener() {
            @Override public void onServiceFound(NsdServiceInfo info) {
                nsd.resolveService(info, Runnable::run, new NsdManager.ResolveListener() {
                    @Override public void onServiceResolved(NsdServiceInfo s) {
                        try { if (s.getHostAddresses().stream().anyMatch(Setup::isOurs)) ports.add(s.getPort()); }
                        catch (RuntimeException ignored) {}
                    }
                    @Override public void onResolveFailed(NsdServiceInfo s, int error) {}
                });
            }
            @Override public void onServiceLost(NsdServiceInfo info) {}
            @Override public void onDiscoveryStarted(String type) {}
            @Override public void onDiscoveryStopped(String type) {}
            @Override public void onStartDiscoveryFailed(String type, int error) {}
            @Override public void onStopDiscoveryFailed(String type, int error) {}
        };
        nsd.discoverServices(service, NsdManager.PROTOCOL_DNS_SD, found);
        try {
            Set<Integer> tried = new HashSet<>();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (true) {
                Integer port = ports.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (port == null) throw new NotFound(service);
                if (!tried.add(port)) continue;
                try { work.run(port); return; } catch (ConnectException ignored) {} // an announcement that is out of date
            }
        } finally { nsd.stopServiceDiscovery(found); }
    }

    private static boolean isOurs(java.net.InetAddress address) {
        try { return NetworkInterface.getByInetAddress(address) != null; } catch (SocketException e) { return false; }
    }
}
