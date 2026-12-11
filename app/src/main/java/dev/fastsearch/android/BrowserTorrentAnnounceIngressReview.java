package dev.fastsearch.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.SystemClock;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Inert ingress review for a potential finite tracker announce. No sockets, ports, listeners,
 * permissions, router actions or process-wide network selection. Android's public
 * Network.bindSocket(FileDescriptor) promises the network for sent traffic; the AOSP
 * FwmarkServer implements selection with SO_MARK. Binding an address does not by itself prove
 * ingress-interface confinement. SO_BINDTODEVICE's constant is public, but the documented
 * Android setters do not offer its interface-name payload for this SDK-only app.
 *
 * https://developer.android.com/reference/android/net/Network
 * https://developer.android.com/reference/android/system/Os
 * https://android.googlesource.com/platform/system/netd/+/master/server/FwmarkServer.cpp
 * https://www.kernel.org/doc/html/latest/networking/ip-sysctl.html
 */
final class BrowserTorrentAnnounceIngressReview {
    static final long REVIEW_MILLIS = 30_000L;
    // Proposed upper limits, not a live listener policy or a capability to announce.
    static final long PROPOSED_MAX_LISTEN_MILLIS = 12_000L;
    static final int PROPOSED_MAX_ACCEPTS = 8, PROPOSED_BACKLOG = 2;

    private BrowserTorrentAnnounceIngressReview() {}

    enum Status {
        BLOCKED_NO_VERIFIED_INGRESS_INTERFACE_BINDING,
        DISABLED_OR_PRIVATE,
        EXPIRED,
        REVOKED,
        NETWORK_OR_ADDRESS_CHANGED
    }

    /**
     * Inspect only one explicitly entered numeric address on the active direct validated
     * Android network. No enumeration, wildcard bind, hostname, mapped or scoped address.
     */
    static Review inspect(Context context, byte[] explicitLocalNumeric, boolean explicitlyEnabled,
            boolean privateWindow) throws IOException {
        if (context == null || !explicitlyEnabled || privateWindow)
            throw denied("Listener review is off or the window is private.");
        byte[] selected = validateNumeric(explicitLocalNumeric);
        try {
            ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
            Network network = manager == null ? null : manager.getActiveNetwork();
            LinkProperties link = validatedDirectLink(manager, network);
            if (link == null) throw denied("A validated direct Android network is required.");
            int prefix = exactDirectPrefix(link, selected);
            String networkInterface = link.getInterfaceName();
            if (prefix < 0 || !interfaceLabelValid(networkInterface))
                throw denied("The exact local address is not assigned to the reviewed primary link.");
            return new Review(manager, network, selected, networkInterface, prefix);
        } catch (SecurityException unavailable) {
            throw denied("Android did not grant network state access.");
        }
    }

    static final class Review {
        final String localNumericAddress;
        final String interfaceLabel;
        final int prefixLength;
        final String disclosure;
        final Status implementationBlocker = Status.BLOCKED_NO_VERIFIED_INGRESS_INTERFACE_BINDING;
        private final ConnectivityManager manager;
        private final Network exactNetwork;
        private final byte[] localBytes;
        private final long expires = SystemClock.elapsedRealtime() + REVIEW_MILLIS;
        private final AtomicBoolean revoked = new AtomicBoolean();

        private Review(ConnectivityManager manager, Network network, byte[] local,
                String iface, int prefixLength) throws IOException {
            this.manager = manager;
            exactNetwork = network;
            localBytes = local;
            interfaceLabel = iface;
            this.prefixLength = prefixLength;
            localNumericAddress = numeric(local).getHostAddress();
            disclosure = "A standard announce needs a real listening port. A future finite lease"
                    + " would accept and immediately close inbound connections without reading or"
                    + " writing application data. The tracker could advertise that port at your"
                    + " observed public address, and the device might not be reachable without"
                    + " existing routing. No port is reserved and no traffic is authorized here.";
        }

        /** Exact, short-lived view only; even unchanged review can never become a listen permit. */
        Status status(boolean stillEnabled, boolean privateWindow) {
            if (revoked.get()) return Status.REVOKED;
            if (!stillEnabled || privateWindow) return Status.DISABLED_OR_PRIVATE;
            if (SystemClock.elapsedRealtime() >= expires) return Status.EXPIRED;
            try {
                LinkProperties current = validatedDirectLink(manager, exactNetwork);
                if (current == null || !interfaceLabel.equals(current.getInterfaceName())
                        || exactDirectPrefix(current, localBytes) != prefixLength)
                    return Status.NETWORK_OR_ADDRESS_CHANGED;
                if (revoked.get()) return Status.REVOKED;
                if (SystemClock.elapsedRealtime() >= expires) return Status.EXPIRED;
                return implementationBlocker;
            } catch (SecurityException unavailable) {
                return Status.NETWORK_OR_ADDRESS_CHANGED;
            }
        }

        void revoke() { revoked.set(true); }
    }

    private static LinkProperties validatedDirectLink(ConnectivityManager manager, Network exact) {
        if (manager == null || exact == null || !exact.equals(manager.getActiveNetwork()))
            return null;
        NetworkCapabilities caps = manager.getNetworkCapabilities(exact);
        LinkProperties links = manager.getLinkProperties(exact);
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                || links == null || links.getHttpProxy() != null
                || !exact.equals(manager.getActiveNetwork()))
            return null;
        return links;
    }

    private static int exactDirectPrefix(LinkProperties props, byte[] chosen) {
        // Only the primary link's own list; never select a stacked CLAT or fallback interface.
        int matchedPrefix = -1;
        for (LinkAddress address : props.getLinkAddresses()) {
            if (!Arrays.equals(chosen, address.getAddress().getAddress())) continue;
            int prefix = address.getPrefixLength();
            if (matchedPrefix >= 0 || prefix < 1 || prefix > chosen.length * 8) return -1;
            matchedPrefix = prefix;
        }
        return matchedPrefix;
    }

    private static boolean interfaceLabelValid(String label) {
        return label != null && label.matches("[A-Za-z0-9._-]{1,15}");
    }

    private static byte[] validateNumeric(byte[] input) throws IOException {
        if (input == null || (input.length != 4 && input.length != 16))
            throw denied("Use one explicit IPv4 or IPv6 binary address.");
        byte[] stable = input.clone();
        InetAddress ip = numeric(stable);
        if (ip.isAnyLocalAddress() || ip.isLoopbackAddress() || ip.isLinkLocalAddress()
                || ip.isMulticastAddress())
            throw denied("Wildcard, loopback, multicast and link-local addresses are not allowed.");
        int first = stable[0] & 255;
        if (stable.length == 4
                ? first < 1 || first >= 224
                : (first & 224) != 32) {
            throw denied("Use assigned unicast IPv4 or global-unicast-shaped IPv6.");
        }
        // Private IPv4 may be assigned locally; this says nothing about public reachability or NAT.
        return stable;
    }

    private static InetAddress numeric(byte[] binary) throws IOException {
        return binary.length == 16 ? Inet6Address.getByAddress(null, binary, -1)
                : InetAddress.getByAddress(binary);
    }

    private static IOException denied(String detail) { return new IOException(detail); }
}
