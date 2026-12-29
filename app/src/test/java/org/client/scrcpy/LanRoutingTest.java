package org.client.scrcpy;

import org.junit.Test;

import java.net.InetAddress;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class LanRoutingTest {
    @Test
    public void ipv4UsesInterfacePrefixBoundary() throws Exception {
        InetAddress local = InetAddress.getByName("192.168.10.14");
        assertTrue(LanRouting.isSameSubnet(local, 23,
                InetAddress.getByName("192.168.11.240")));
        assertFalse(LanRouting.isSameSubnet(local, 23,
                InetAddress.getByName("192.168.12.1")));

        InetAddress edge = InetAddress.getByName("10.0.0.30");
        assertTrue(LanRouting.isSameSubnet(edge, 27,
                InetAddress.getByName("10.0.0.31")));
        assertFalse(LanRouting.isSameSubnet(edge, 27,
                InetAddress.getByName("10.0.0.32")));
    }

    @Test
    public void ipv6UsesPrefixBoundary() throws Exception {
        InetAddress local = InetAddress.getByName("2001:db8:12:3400::10");
        assertTrue(LanRouting.isSameSubnet(local, 56,
                InetAddress.getByName("2001:db8:12:34ff::1")));
        assertFalse(LanRouting.isSameSubnet(local, 56,
                InetAddress.getByName("2001:db8:12:3500::1")));
    }

    @Test
    public void rejectsInvalidAndSelfAddresses() throws Exception {
        InetAddress local = InetAddress.getByName("10.1.2.3");
        assertFalse(LanRouting.isSameSubnet(local, 24, local));
        assertFalse(LanRouting.isSameSubnet(local, 0,
                InetAddress.getByName("10.1.2.4")));
        assertFalse(LanRouting.isSameSubnet(local, 24,
                InetAddress.getByName("127.0.0.1")));
        assertFalse(LanRouting.isSameSubnet(local, 24,
                InetAddress.getByName("ff02::1")));
        assertFalse(LanRouting.isSameSubnet(local, 24,
                InetAddress.getByName("2001:db8::1")));
    }

    @Test
    public void parsesHostFormsWithoutChangingRawIpv6() {
        assertEquals("192.168.1.20", LanRouting.extractHost("192.168.1.20:5555"));
        assertEquals("tablet.example", LanRouting.extractHost("tablet.example:5555"));
        assertEquals("2001:db8::20", LanRouting.extractHost("[2001:db8::20]:5555"));
        assertEquals("2001:db8::20", LanRouting.extractHost("2001:db8::20"));
        assertNull(LanRouting.extractHost("  "));
    }
}
