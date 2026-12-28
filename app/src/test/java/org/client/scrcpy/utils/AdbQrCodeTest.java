package org.client.scrcpy.utils;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class AdbQrCodeTest {
    @Test
    public void buildsAndroidWirelessDebuggingQrCode() {
        AdbQrCode qrCode = AdbQrCode.create("scrcpy-12345678", "123456");

        assertEquals("scrcpy-12345678", qrCode.getServiceName());
        assertEquals("123456", qrCode.getPairingCode());
        assertEquals("WIFI:T:ADB;S:scrcpy-12345678;P:123456;;", qrCode.toQrContent());
    }

    @Test
    public void escapesWifiFieldSeparators() {
        assertEquals("adb\\:service\\;code\\,with\\\\slash",
                AdbQrCode.escapeField("adb:service;code,with\\slash"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsInvalidServiceName() {
        AdbQrCode.create("adb-12345._adb-tls-pairing._tcp", "123456");
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsInvalidPairingCode() {
        AdbQrCode.create("scrcpy-pairing", "password");
    }
}
