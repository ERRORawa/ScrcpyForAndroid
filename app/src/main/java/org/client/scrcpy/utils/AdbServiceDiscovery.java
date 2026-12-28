package org.client.scrcpy.utils;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Resolves one exact DNS-SD instance. The caller interrupts the worker on timeout. */
final class AdbServiceDiscovery implements NsdManager.DiscoveryListener {
    private final Context context;
    private final NsdManager nsd;
    private final String name;
    private final String type;
    private final ArrayBlockingQueue<String> result = new ArrayBlockingQueue<>(1);
    private volatile NsdServiceInfo pending;
    private volatile boolean resolving;
    private volatile boolean closed;

    // NsdManager keys all in-flight operations by listener identity. The discovery
    // listener cannot also be used to resolve a service while the browse is active.
    private final NsdManager.ResolveListener resolver = new NsdManager.ResolveListener() {
        @Override public void onServiceResolved(NsdServiceInfo service) {
            acceptResolved(service);
            resolving = false;
        }

        @Override public void onResolveFailed(NsdServiceInfo service, int errorCode) {
            resolving = false;
        }
    };

    AdbServiceDiscovery(Context context, String name, String type) {
        this.context = context;
        this.nsd = context.getSystemService(NsdManager.class);
        this.name = name;
        this.type = type;
    }

    String awaitEndpoint() throws InterruptedException {
        // ADB 34 defaults to a separate Bonjour daemon, often unavailable to Android apps.
        // Use Android's DNS-SD implementation and also accept the bundled adb's results.
        boolean started = false;
        WifiManager.MulticastLock multicast = null;
        try {
            WifiManager wifi = context.getApplicationContext().getSystemService(WifiManager.class);
            if (wifi != null) {
                try {
                    multicast = wifi.createMulticastLock("scrcpy:adb-discovery");
                    multicast.acquire();
                } catch (SecurityException ignored) {
                    // System DNS-SD may still be available if the lock is denied.
                }
            }
            if (nsd != null) {
                try {
                    nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, this);
                    started = true;
                    // The pairing response already identifies the connect instance. Query
                    // its SRV record even if the network never delivers the browse result.
                    if (AdbPairingProtocol.CONNECT.equals(type)) {
                        NsdServiceInfo known = new NsdServiceInfo();
                        known.setServiceName(name);
                        known.setServiceType(type);
                        pending = known;
                        resolvePending();
                    }
                } catch (IllegalArgumentException | IllegalStateException | SecurityException ignored) {
                    // Fall back to adb mdns services.
                }
            }
            while (!Thread.currentThread().isInterrupted()) {
                String endpoint = result.poll(1, TimeUnit.SECONDS);
                if (endpoint != null) return endpoint;
                resolvePending();
                String services = AdbHelper.adbCmd(context, "mdns", "services");
                endpoint = AdbPairingProtocol.findEndpoint(services, name, type);
                if (endpoint != null) return endpoint;
            }
            throw new InterruptedException();
        } finally {
            closed = true;
            if (multicast != null && multicast.isHeld()) multicast.release();
            if (Build.VERSION.SDK_INT >= 34 && resolving) {
                try {
                    nsd.stopServiceResolution(resolver);
                } catch (IllegalArgumentException | IllegalStateException | SecurityException ignored) {
                    // The callback may have completed while the worker was stopping.
                }
            }
            if (started) {
                try {
                    nsd.stopServiceDiscovery(this);
                } catch (IllegalArgumentException | IllegalStateException | SecurityException ignored) {
                    // Android already removed the listener after a discovery error.
                }
            }
        }
    }

    @Override
    public void onServiceFound(NsdServiceInfo service) {
        if (!closed && name.equals(service.getServiceName())) {
            pending = service;
            resolvePending();
        }
    }

    @SuppressWarnings("deprecation") // Also supports API 24–33.
    private synchronized void resolvePending() {
        NsdServiceInfo service = pending;
        if (closed || resolving || service == null) return;
        resolving = true;
        try {
            nsd.resolveService(service, resolver);
        } catch (IllegalArgumentException | IllegalStateException | SecurityException ignored) {
            resolving = false;
        }
    }

    @SuppressWarnings("deprecation")
    private void acceptResolved(NsdServiceInfo service) {
        if (closed || !name.equals(service.getServiceName())) return;
        InetAddress host = service.getHost();
        if (Build.VERSION.SDK_INT >= 34) {
            // Prefer IPv4 when the service also advertises a link-local IPv6 address.
            for (InetAddress address : service.getHostAddresses()) {
                if (address instanceof Inet4Address) {
                    host = address;
                    break;
                }
            }
        }
        int port = service.getPort();
        if (host != null && port > 0 && port <= 65535) {
            String ip = host.getHostAddress();
            result.offer((host instanceof Inet4Address ? ip : "[" + ip + "]") + ":" + port);
        }
    }

    @Override public void onServiceLost(NsdServiceInfo service) {
        if (name.equals(service.getServiceName())) pending = null;
    }

    @Override public void onDiscoveryStarted(String type) {}
    @Override public void onDiscoveryStopped(String type) {}
    @Override public void onStartDiscoveryFailed(String type, int errorCode) {}
    @Override public void onStopDiscoveryFailed(String type, int errorCode) {}
}
