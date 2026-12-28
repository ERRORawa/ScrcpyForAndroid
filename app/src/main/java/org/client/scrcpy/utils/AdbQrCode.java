package org.client.scrcpy.utils;

/**
 * Builder for the QR payload accepted by Android Wireless debugging's QR scanner.
 *
 * <p>The payload uses the ZXing Wi-Fi format used by AOSP:</p>
 * <pre>WIFI:T:ADB;S:service-name;P:pairing-code;;</pre>
 */
public final class AdbQrCode {
    private final String serviceName;
    private final String pairingCode;

    private AdbQrCode(String serviceName, String pairingCode) {
        this.serviceName = serviceName;
        this.pairingCode = pairingCode;
    }

    public static AdbQrCode create(String serviceName, String pairingCode) {
        if (serviceName == null || serviceName.isEmpty()) {
            throw new IllegalArgumentException("Pairing service name is empty");
        }
        if (serviceName.length() > 15
                || !serviceName.matches("[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?")) {
            throw new IllegalArgumentException("Invalid pairing service name");
        }
        if (serviceName.contains("--")) {
            throw new IllegalArgumentException("Pairing service name contains consecutive hyphens");
        }
        if (pairingCode == null || pairingCode.isEmpty() || !pairingCode.matches("[0-9]{6}")) {
            throw new IllegalArgumentException("Pairing code must contain six digits");
        }
        return new AdbQrCode(serviceName, pairingCode);
    }

    public String getServiceName() {
        return serviceName;
    }

    public String getPairingCode() {
        return pairingCode;
    }

    /** Returns the exact value displayed in the QR code. */
    public String toQrContent() {
        return "WIFI:T:ADB;S:" + escapeField(serviceName)
                + ";P:" + escapeField(pairingCode) + ";;";
    }

    /**
     * Escapes the characters with special meaning in a ZXing Wi-Fi field.
     * Service names and numeric pairing codes currently need no escaping, but
     * keeping this operation explicit prevents malformed payloads if the
     * protocol model is reused later.
     */
    public static String escapeField(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder escaped = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character == '\\' || character == ';' || character == ',' || character == ':') {
                escaped.append('\\');
            }
            escaped.append(character);
        }
        return escaped.toString();
    }
}
