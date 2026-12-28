package org.client.scrcpy.utils;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class AdbServiceDiscoveryTest {
    @Test
    public void resolvesLocalDnsSdServiceAndStopsOnCancel() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        NsdManager nsd = context.getSystemService(NsdManager.class);
        assertNotNull(nsd);
        // Use a private test type so that no ADB client tries to connect to this service.
        String type = "_scrcpy-test._tcp";
        String name = "test-" + UUID.randomUUID().toString().substring(0, 8);
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(name);
        info.setServiceType(type);
        info.setPort(43210);
        ArrayBlockingQueue<String> registered = new ArrayBlockingQueue<>(1);
        NsdManager.RegistrationListener registration = new NsdManager.RegistrationListener() {
            @Override public void onServiceRegistered(NsdServiceInfo service) {
                registered.offer(service.getServiceName());
            }
            @Override public void onRegistrationFailed(NsdServiceInfo service, int code) {}
            @Override public void onServiceUnregistered(NsdServiceInfo service) {}
            @Override public void onUnregistrationFailed(NsdServiceInfo service, int code) {}
        };
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration);
        String instance = registered.poll(10, TimeUnit.SECONDS);
        assertNotNull("DNS-SD registration failed", instance);
        try {
            FutureTask<String> lookup = new FutureTask<>(
                    new AdbServiceDiscovery(context, instance, type)::awaitEndpoint);
            Thread worker = new Thread(lookup);
            worker.start();
            try {
                assertTrue(lookup.get(15, TimeUnit.SECONDS).endsWith(":43210"));
            } finally {
                lookup.cancel(true);
                worker.join(3000);
            }
            CountDownLatch started = new CountDownLatch(1);
            FutureTask<String> missing = new FutureTask<>(() -> {
                AdbServiceDiscovery discovery = new AdbServiceDiscovery(context, instance + "-other", type);
                started.countDown();
                return discovery.awaitEndpoint();
            });
            Thread waiting = new Thread(missing);
            waiting.start();
            assertTrue(started.await(3, TimeUnit.SECONDS));
            waiting.join(300);
            assertTrue("An unrelated instance was selected", waiting.isAlive());
            missing.cancel(true);
            waiting.join(3000);
            assertFalse(waiting.isAlive());
        } finally {
            nsd.unregisterService(registration);
        }
    }
}
