package org.client.scrcpy.utils;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class AdbPairingProtocolTest {
    private static final String NAME = "scrcpy-0123abcd";
    private static final String GUID = "adb-test-ABC123";
    private static final String TARGET = "192.0.2.1:31000";

    @Test
    public void resolvesOnlyRequestedInstanceAndServiceType() {
        String services = "List of discovered mdns services\r\n"
                + NAME + "2\t_adb-tls-pairing._tcp.\t192.0.2.3:32000\r\n"
                + NAME + "\t_adb-tls-pairing._tcp.fake\t192.0.2.3:32000\r\n"
                + NAME + "\t_adb-tls-connect._tcp.\t192.0.2.3:32000\r\n"
                + NAME + "\t_adb-tls-pairing._tcp.\t" + TARGET + "\r\n"
                + GUID + "   _adb-tls-connect._tcp   192.0.2.1:34000\n";
        assertEquals(TARGET, AdbPairingProtocol.findEndpoint(services, NAME, AdbPairingProtocol.PAIRING));
        assertEquals("192.0.2.1:34000", AdbPairingProtocol.findEndpoint(services, GUID, AdbPairingProtocol.CONNECT));
        assertNull(AdbPairingProtocol.findEndpoint(services, GUID, AdbPairingProtocol.PAIRING));
    }

    @Test
    public void ignoresMalformedEndpoints() {
        for (String endpoint : new String[]{"", "hostname", "192.0.2.1:0", "192.0.2.1:65536", "300.0.0.1:1234"}) {
            String services = NAME + " _adb-tls-pairing._tcp " + endpoint;
            assertNull(AdbPairingProtocol.findEndpoint(services, NAME, AdbPairingProtocol.PAIRING));
        }
    }

    @Test
    public void acceptsSuccessfulInteractiveAndNonInteractivePairing() {
        String success = "Successfully paired to " + TARGET + " [guid=" + GUID + "]\r\n";
        assertEquals(GUID, AdbPairingProtocol.pairedGuid("Enter pairing code: " + success, TARGET));
        assertEquals(GUID, AdbPairingProtocol.pairedGuid(success, TARGET));
        assertNull(AdbPairingProtocol.pairedGuid(success, "192.0.2.2:31000"));
    }

    @Test
    public void rejectsAdbFailureThatAlsoMentionsSuccessfulPairing() {
        assertNull(AdbPairingProtocol.pairedGuid("Failed: Successfully paired but server returned unknown response=1", TARGET));
        assertNull(AdbPairingProtocol.pairedGuid("Successfully paired to " + TARGET + " [guid=]", TARGET));
        assertNull(AdbPairingProtocol.pairedGuid(null, TARGET));
    }

    @Test
    public void recognizesBothIpAndMdnsSerialsForPairedDevice() {
        String header = "List of devices attached\n";
        for (String serial : new String[]{TARGET, GUID + "._adb-tls-connect._tcp", GUID + "._adb-tls-connect._tcp."}) {
            assertTrue(AdbPairingProtocol.isPairedDeviceOnline(header + serial + "\tdevice product:test\n", TARGET, GUID));
        }
    }

    @Test
    public void ignoresOtherDevicesAndNonOnlineStates() {
        String devices = "192.0.2.2:31000 device\n" + TARGET + " offline\n"
                + GUID + "._adb-tls-connect._tcp unauthorized\n" + GUID + "2._adb-tls-connect._tcp device\n";
        assertFalse(AdbPairingProtocol.isPairedDeviceOnline(devices, TARGET, GUID));
    }

    @Test
    public void manualConnectionKeepsPairedAddressAndReplacesOnlyThePort() {        assertEquals("192.0.2.1:41000", AdbPairingProtocol.withConnectPort(TARGET, "41000"));
        assertEquals("[2001:db8::1]:65535", AdbPairingProtocol.withConnectPort("[2001:db8::1]:30000", "65535"));
        for (String port : new String[]{"", "0", "-1", "65536", "999999", "192.0.2.2:1"}) {
            assertNull(AdbPairingProtocol.withConnectPort(TARGET, port));
        }
        assertFalse(AdbPairingProtocol.isPairedDeviceOnline(GUID + "._adb-tls-connect._tcp device", TARGET, null));
    }

    @Test
    public void reusesOnlyAnUnambiguousOnlinePortOnThePairedHost() {
        String other = "192.0.2.10:41000 device\n" + TARGET + " device\nemulator-5554 device\n"
                + "192.0.2.1:5555 offline\n192.0.2.1:51000 unauthorized\n";
        assertNull(AdbPairingProtocol.onlineEndpointForPairedHost(other, TARGET));
        String online = other + "192.0.2.1:41000\tdevice\n";
        assertEquals("192.0.2.1:41000", AdbPairingProtocol.onlineEndpointForPairedHost(online, TARGET));
        assertNull(AdbPairingProtocol.onlineEndpointForPairedHost(online + "192.0.2.1:42000 device\n", TARGET));
        assertEquals("[2001:db8::1]:41000", AdbPairingProtocol.onlineEndpointForPairedHost(
                "[2001:db8::1]:41000 device", "[2001:db8::1]:31000"));
    }

    @Test
    public void tcpipEndpointAlwaysUsesThePermanentPort() {
        assertEquals("192.0.2.1:5555", AdbPairingProtocol.tcpipEndpoint(TARGET));
        assertEquals("[2001:db8::1]:5555", AdbPairingProtocol.tcpipEndpoint("[2001:db8::1]:30111"));
        assertNull(AdbPairingProtocol.tcpipEndpoint("no-port"));
        assertNull(AdbPairingProtocol.tcpipEndpoint(null));
    }

    @Test
    public void extractsDeviceIpv4AndIgnoresLoopbackAndInvalidOctets() {
        String output = "2: wlan0: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500\n"
                + "    inet 127.0.0.1/8 scope host lo\n"
                + "    inet 192.0.2.25/24 brd 192.0.2.255 scope global wlan0\n"
                + "    inet6 fe80::1/64 scope link\n";
        assertEquals("192.0.2.25", AdbPairingProtocol.firstIpv4(output));
        assertNull(AdbPairingProtocol.firstIpv4("    inet 300.0.0.1/24 scope global\n"));
        assertNull(AdbPairingProtocol.firstIpv4("    inet6 fe80::1/64\n"));
        assertNull(AdbPairingProtocol.firstIpv4(null));
    }

    @Test
    public void ipv4FallbackKeepsTheTemporaryPort() {
        assertEquals("192.0.2.25:37000", AdbPairingProtocol.replaceHost("[fe80::1]:37000", "192.0.2.25"));
        assertEquals(TARGET, AdbPairingProtocol.replaceHost(TARGET, null));
        assertNull(AdbPairingProtocol.replaceHost(null, "192.0.2.25"));
        assertEquals("192.0.2.25", AdbPairingProtocol.ipv4Source(
                "8.8.8.8 via 192.0.2.1 dev wlan0 src 192.0.2.25 uid 2000\n"));
        assertNull(AdbPairingProtocol.ipv4Source("8.8.8.8 unreachable\n"));
    }
}
