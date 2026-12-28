package org.client.scrcpy.utils;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Pair;

import org.client.scrcpy.R;

import java.security.SecureRandom;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** The app displays the QR; the scanning Android system publishes the pairing service. */
public final class AdbPairingSession {
    private static final long PAIRING_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(2);
    private static final long CONNECT_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(15);
    private static final long TCPIP_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(20);

    public interface Listener {
        boolean onQrReady(String qrContent);
        void onPairingSucceeded();
        void onConnectionNeeded(String host);
        void onDeviceFound(String serial);
        /** tcpip is true when the selected target uses the permanent port 5555. */
        void onTargetReady(String target, boolean tcpip);
        void onFailed(int messageId);
    }

    private interface Operation<T> {
        T run() throws InterruptedException;
    }

    private final Context context;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    // Owned by the main thread. Each phase has its own worker and timeout.
    private Thread worker;
    private String pairedEndpoint;

    public AdbPairingSession(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public void start() {
        stop();
        String name = "scrcpy-" + UUID.randomUUID().toString().substring(0, 8);
        String code = String.format(Locale.ROOT, "%06d", new SecureRandom().nextInt(1_000_000));
        if (!listener.onQrReady(AdbQrCode.create(name, code).toQrContent())) return;

        runPhase(PAIRING_TIMEOUT_MS, () -> listener.onFailed(R.string.qr_pairing_timeout), () -> {
            String target = new AdbServiceDiscovery(context, name, AdbPairingProtocol.PAIRING)
                    .awaitEndpoint();
            String guid = AdbPairingProtocol.pairedGuid(AdbHelper.pair(context, target, code), target);
            return Pair.create(target, guid);
        }, result -> {
            if (result.second == null) {
                listener.onFailed(R.string.qr_pairing_failed);
                return;
            }
            pairedEndpoint = result.first;
            listener.onPairingSucceeded();
            startConnection(result.second, null);
        });
    }

    public boolean connectPort(String port) {
        if (worker != null) return false;
        String target = AdbPairingProtocol.withConnectPort(pairedEndpoint, port);
        if (target == null) return false;
        startConnection(null, target);
        return true;
    }

    private void startConnection(String guid, String manualTarget) {
        String endpoint = pairedEndpoint;
        String host = endpoint.substring(0, endpoint.lastIndexOf(':'));
        runPhase(CONNECT_TIMEOUT_MS, () -> listener.onConnectionNeeded(host), () -> {
            String serial;
            if (manualTarget != null) {
                serial = connect(manualTarget, null);
            } else {
                String online = AdbPairingProtocol.onlineEndpointForPairedHost(
                        AdbHelper.adbCmd(context, "devices"), endpoint);
                serial = online != null ? online
                        : connect(new AdbServiceDiscovery(context, guid, AdbPairingProtocol.CONNECT)
                                .awaitEndpoint(), guid);
            }
            // mDNS may hand back IPv6 first; read the device's own IPv4 for the 5555 switch.
            String ipv4 = AdbPairingProtocol.firstIpv4(AdbHelper.adbCmd(context, "-s", serial,
                    "shell", "ip", "-4", "addr", "show", "wlan0"));
            if (ipv4 == null) {
                ipv4 = AdbPairingProtocol.ipv4Source(AdbHelper.adbCmd(context, "-s", serial,
                        "shell", "ip", "-4", "route", "get", "8.8.8.8"));
            }
            return Pair.create(serial, ipv4);
        }, result -> {
            String serial = result.first;
            String ipv4 = result.second;
            listener.onDeviceFound(serial);
            String fallback = AdbPairingProtocol.replaceHost(serial, ipv4);
            // Switch from the temporary wireless-debugging port to tcpip 5555 so the
            // target stays reachable after Wireless debugging is turned off.
            runPhase(TCPIP_TIMEOUT_MS, () -> listener.onTargetReady(fallback, false),
                    () -> enableTcpip(serial, ipv4), target -> listener.onTargetReady(target, true));
        });
    }

    private String enableTcpip(String connectedEndpoint, String ipv4) throws InterruptedException {
        String target = ipv4 != null ? ipv4 + ":5555"
                : AdbPairingProtocol.tcpipEndpoint(connectedEndpoint);
        if (target == null) return connectedEndpoint;
        // The command restarts adbd; the output is not logged because it names the port.
        AdbHelper.adbCmd(context, "-s", connectedEndpoint, "tcpip", "5555");
        for (int attempt = 0; ; attempt++) {
            if (Thread.interrupted()) throw new InterruptedException();
            if (AdbPairingProtocol.isOnline(AdbHelper.adbCmd(context, "devices"), target)) {
                return target;
            }
            if (attempt % 4 == 0) AdbHelper.adbCmd(context, "connect", target);
            Thread.sleep(500);
        }
    }

    private String connect(String target, String guid) throws InterruptedException {
        // scrcpy uses -s IP:port. Never pick an unrelated device that happened to come online.
        for (int attempt = 0; ; attempt++) {
            if (Thread.interrupted()) throw new InterruptedException();
            String devices = AdbHelper.adbCmd(context, "devices");
            if (AdbPairingProtocol.isPairedDeviceOnline(devices, target, guid)) {
                return target;
            }
            if (attempt % 4 == 0) AdbHelper.adbCmd(context, "connect", target);
            Thread.sleep(500);
        }
    }

    private <T> void runPhase(long timeoutMs, Runnable timedOut, Operation<T> operation,
                              Consumer<T> completed) {
        worker = new Thread(() -> {
            Thread current = Thread.currentThread();
            try {
                T result = operation.run();
                mainHandler.post(() -> {
                    if (worker != current) return;
                    stopWorker();
                    completed.accept(result);
                });
            } catch (InterruptedException ignored) {
                // The dialog closed or this phase expired.
            }
        }, "adb-qr-pairing");
        mainHandler.postDelayed(() -> {
            stopWorker();
            timedOut.run();
        }, timeoutMs);
        worker.start();
    }

    public void stop() {
        pairedEndpoint = null;
        stopWorker();
    }

    private void stopWorker() {
        mainHandler.removeCallbacksAndMessages(null);
        if (worker != null) {
            worker.interrupt();
            worker = null;
        }
    }
}
