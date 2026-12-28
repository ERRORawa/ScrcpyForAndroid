package org.client.scrcpy.utils;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The text formats used by platform-tools 34 for wireless debugging. */
final class AdbPairingProtocol {
    static final String PAIRING = "_adb-tls-pairing._tcp";
    static final String CONNECT = "_adb-tls-connect._tcp";

    private static final Pattern SUCCESS = Pattern.compile(
            "(?:Enter pairing code: )?Successfully paired to (\\S+) \\[guid=([^\\]\\s]+)\\]");
    private static final Pattern IPV4_ENDPOINT = Pattern.compile(
            "([0-9]{1,3}(?:\\.[0-9]{1,3}){3}):([0-9]{1,5})");

    private AdbPairingProtocol() {}

    static String pairedGuid(String output, String target) {
        if (output == null) return null;
        for (String line : output.split("\\r?\\n")) {
            Matcher result = SUCCESS.matcher(line.trim());
            if (result.matches() && result.group(1).equals(target)) {
                return result.group(2);
            }
        }
        return null;
    }

    /** Both the Bonjour and OpenScreen backends print instance, type and IPv4:port. */
    static String findEndpoint(String output, String name, String type) {
        if (output == null) return null;
        for (String line : output.split("\\r?\\n")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length != 3 || !fields[0].equals(name)
                    || !(fields[1].equals(type) || fields[1].equals(type + "."))) {
                continue;
            }
            Matcher endpoint = IPV4_ENDPOINT.matcher(fields[2]);
            if (!endpoint.matches()) continue;
            int port = Integer.parseInt(endpoint.group(2));
            if (port == 0 || port > 65535) continue;
            boolean valid = true;
            for (String octet : endpoint.group(1).split("\\.")) {
                if (Integer.parseInt(octet) > 255) valid = false;
            }
            if (valid) return fields[2];
        }
        return null;
    }

    static boolean isOnline(String output, String target) {
        if (output == null) return false;
        for (String line : output.split("\\r?\\n")) {
            String[] fields = line.trim().split("\\s+", 3);
            if (fields.length >= 2 && fields[0].equals(target) && "device".equals(fields[1])) {
                return true;
            }
        }
        return false;
    }

    static boolean isPairedDeviceOnline(String output, String target, String guid) {
        if (guid == null) return isOnline(output, target);
        String serial = guid + "." + CONNECT;
        return isOnline(output, target) || isOnline(output, serial) || isOnline(output, serial + ".");
    }

    /** Reuse an existing IP transport only when exactly one online port matches the paired host. */
    static String onlineEndpointForPairedHost(String output, String pairedEndpoint) {
        if (output == null || pairedEndpoint == null) return null;
        int separator = pairedEndpoint.lastIndexOf(':');
        if (separator <= 0) return null;
        String prefix = pairedEndpoint.substring(0, separator + 1);
        String match = null;
        for (String line : output.split("\\r?\\n")) {
            String[] fields = line.trim().split("\\s+", 3);
            String serial = fields[0];
            if (fields.length < 2 || !"device".equals(fields[1]) || !serial.startsWith(prefix)
                    || serial.equals(pairedEndpoint)) continue;
            String port = serial.substring(prefix.length());
            if (!serial.equals(withConnectPort(pairedEndpoint, port))) continue;
            if (match != null && !match.equals(serial)) return null;
            match = serial;
        }
        return match;
    }

    static String withConnectPort(String pairedEndpoint, String portText) {
        if (pairedEndpoint == null || portText == null || !portText.matches("[0-9]{1,5}")) return null;
        int port = Integer.parseInt(portText);
        int separator = pairedEndpoint.lastIndexOf(':');
        if (separator <= 0 || port < 1 || port > 65535) return null;
        return pairedEndpoint.substring(0, separator + 1) + port;
    }

    /** The permanent tcpip endpoint derived from a connected wireless debugging endpoint. */
    static String tcpipEndpoint(String connectedEndpoint) {
        return withConnectPort(connectedEndpoint, "5555");
    }

    /** Extracts the first IPv4 address from `ip addr show <interface>` output. */
    static String firstIpv4(String interfaceOutput) {
        if (interfaceOutput == null) return null;
        Matcher inet = Pattern.compile("\\binet ((?:[0-9]{1,3}\\.){3}[0-9]{1,3})/[0-9]{1,2}\\b")
                .matcher(interfaceOutput);
        while (inet.find()) {
            String[] octets = inet.group(1).split("\\.");
            boolean valid = true;
            for (String octet : octets) {
                if (Integer.parseInt(octet) > 255) valid = false;
            }
            boolean loopback = "127".equals(octets[0]);
            if (valid && !loopback) return inet.group(1);
        }
        return null;
    }

    /** Keeps the endpoint's port but replaces its (possibly IPv6) host when an IPv4 exists. */
    static String replaceHost(String endpoint, String host) {
        if (endpoint == null || host == null) return endpoint;
        int separator = endpoint.lastIndexOf(':');
        if (separator <= 0) return endpoint;
        String port = endpoint.substring(separator + 1);
        if (!port.matches("[0-9]{1,5}") || port.equals("0")) return endpoint;
        return host + ":" + port;
    }

    /** Reads the source address from `ip -4 route get <destination>` output. */
    static String ipv4Source(String routeOutput) {
        if (routeOutput == null) return null;
        Matcher source = Pattern.compile("\\bsrc ((?:[0-9]{1,3}\\.){3}[0-9]{1,3})\\b")
                .matcher(routeOutput);
        return source.find() ? source.group(1) : null;
    }
}
