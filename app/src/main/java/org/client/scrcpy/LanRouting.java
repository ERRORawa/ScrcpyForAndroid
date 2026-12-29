package org.client.scrcpy;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

/**
 * Selects a direct media route only when the ADB target is on an active local
 * Wi-Fi or Ethernet subnet.  The result is immutable so the same decision can
 * be passed to both the server arguments and the local service.
 */
public final class LanRouting {
    private static final Selection NONE = new Selection(false, null);

    private LanRouting() {
    }

    public static Selection none() {
        return NONE;
    }

    /**
     * Resolve and compare a target against the prefixes of active Wi-Fi and
     * Ethernet networks.  All potentially blocking work is performed by the
     * caller's worker thread.
     */
    public static Selection select(Context context, String serverAddress) {
        String host = extractHost(serverAddress);
        if (context == null || host == null || host.length() == 0) {
            return NONE;
        }

        try {
            Context appContext = context.getApplicationContext();
            if (appContext == null) {
                appContext = context;
            }
            ConnectivityManager connectivity = (ConnectivityManager) appContext
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (connectivity == null) {
                return NONE;
            }

            List<Network> networks = orderedNetworks(connectivity);
            for (Network network : networks) {
                NetworkCapabilities capabilities = connectivity.getNetworkCapabilities(network);
                if (!isEligibleNetwork(capabilities)) {
                    continue;
                }
                LinkProperties linkProperties = connectivity.getLinkProperties(network);
                if (linkProperties == null) {
                    continue;
                }

                InetAddress[] remotes = resolveOnNetwork(network, host);
                if (remotes == null || remotes.length == 0) {
                    continue;
                }
                for (LinkAddress localLink : linkProperties.getLinkAddresses()) {
                    InetAddress local = localLink.getAddress();
                    int prefixLength = localLink.getPrefixLength();
                    if (!isUsableAddress(local) || prefixLength <= 0) {
                        continue;
                    }
                    for (InetAddress remote : remotes) {
                        if (isUsableAddress(remote)
                                && !local.equals(remote)
                                && isSameSubnet(local, prefixLength, remote)) {
                            return new Selection(true, remote.getHostAddress());
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // A transient network change must preserve the established ADB path.
        }
        return NONE;
    }

    private static List<Network> orderedNetworks(ConnectivityManager connectivity) {
        ArrayList<Network> result = new ArrayList<>();
        Network active = connectivity.getActiveNetwork();
        if (active != null) {
            result.add(active);
        }
        Network[] all = connectivity.getAllNetworks();
        if (all != null) {
            for (Network network : all) {
                if (network != null && !result.contains(network)) {
                    result.add(network);
                }
            }
        }
        return result;
    }

    private static boolean isEligibleNetwork(NetworkCapabilities capabilities) {
        if (capabilities == null
                || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
            return false;
        }
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
    }

    private static InetAddress[] resolveOnNetwork(Network network, String host) {
        try {
            return network.getAllByName(host);
        } catch (UnknownHostException ignored) {
            return new InetAddress[0];
        } catch (RuntimeException ignored) {
            return new InetAddress[0];
        }
    }

    /**
     * Parse an ADB target without changing the original target used by ADB.
     * Both host:port and [IPv6]:port forms are accepted; a raw IPv6 literal is
     * kept intact.
     */
    static String extractHost(String serverAddress) {
        if (serverAddress == null) {
            return null;
        }
        String value = serverAddress.trim();
        if (value.length() == 0) {
            return null;
        }
        if (value.charAt(0) == '[') {
            int closing = value.indexOf(']');
            if (closing > 1) {
                return value.substring(1, closing);
            }
        }
        int firstColon = value.indexOf(':');
        int lastColon = value.lastIndexOf(':');
        if (firstColon == lastColon && firstColon > 0 && lastColon + 1 < value.length()
                && isDecimal(value.substring(lastColon + 1))) {
            return value.substring(0, lastColon);
        }
        return value;
    }

    private static boolean isDecimal(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) < '0' || value.charAt(i) > '9') {
                return false;
            }
        }
        return value.length() > 0;
    }

    static boolean isUsableAddress(InetAddress address) {
        return address != null
                && !address.isAnyLocalAddress()
                && !address.isLoopbackAddress()
                && !address.isMulticastAddress()
                && !address.isLinkLocalAddress();
    }

    /**
     * Compare two addresses using the supplied interface prefix length.
     * Address families must match and a zero prefix is rejected because it
     * cannot establish a useful direct-local route.
     */
    public static boolean isSameSubnet(InetAddress local, int prefixLength, InetAddress remote) {
        if (!isUsableAddress(local) || !isUsableAddress(remote)
                || local.equals(remote)
                || local.getClass() != remote.getClass()) {
            return false;
        }
        byte[] localBytes = local.getAddress();
        byte[] remoteBytes = remote.getAddress();
        if (localBytes.length != remoteBytes.length) {
            return false;
        }
        int maxPrefix = localBytes.length * 8;
        if (prefixLength <= 0 || prefixLength > maxPrefix) {
            return false;
        }
        int fullBytes = prefixLength / 8;
        int remainingBits = prefixLength % 8;
        for (int i = 0; i < fullBytes; i++) {
            if (localBytes[i] != remoteBytes[i]) {
                return false;
            }
        }
        if (remainingBits == 0) {
            return true;
        }
        int mask = 0xff << (8 - remainingBits);
        return (localBytes[fullBytes] & mask) == (remoteBytes[fullBytes] & mask);
    }

    public static final class Selection {
        private final boolean direct;
        private final String lanHost;

        private Selection(boolean direct, String lanHost) {
            this.direct = direct;
            this.lanHost = lanHost;
        }

        public boolean isDirect() {
            return direct;
        }

        public String getLanHost() {
            return lanHost;
        }
    }
}
