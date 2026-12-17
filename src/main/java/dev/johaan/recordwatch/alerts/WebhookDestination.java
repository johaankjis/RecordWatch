package dev.johaan.recordwatch.alerts;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.util.Locale;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.core5.net.InetAddressUtils;

final class WebhookDestination {
    private static final String INVALID_URL = "Webhook URL must use HTTPS on port 443 without credentials or a fragment";
    private static final String FORBIDDEN_HOST = "Webhook destination must resolve only to public IP addresses";

    private WebhookDestination() {
    }

    static URI parse(String value) {
        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException(INVALID_URL);
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || uri.getRawAuthority().endsWith(":") || (uri.getPort() != -1 && uri.getPort() != 443)) {
            throw new IllegalArgumentException(INVALID_URL);
        }

        String host = uri.getHost();
        String name = normalize(host);
        if (name.equals("localhost") || name.endsWith(".localhost") || host.contains("%")) {
            throw new IllegalArgumentException(FORBIDDEN_HOST);
        }

        // Check IP literals at creation. Hostnames are resolved by the sender.
        String unbracketed = host.startsWith("[") ? host.substring(1, host.length() - 1) : host;
        if (host.startsWith("[") || name.matches("[0-9.]+")) {
            if (!host.startsWith("[") && !InetAddressUtils.isIPv4(host)) {
                throw new IllegalArgumentException(FORBIDDEN_HOST);
            }
            try {
                InetAddress literal = InetAddress.getByName(unbracketed);
                if (!isPublic(literal) || (host.startsWith("[") && literal.getAddress().length != 16)) {
                    throw new IllegalArgumentException(FORBIDDEN_HOST);
                }
            } catch (UnknownHostException ex) {
                throw new IllegalArgumentException(FORBIDDEN_HOST);
            }
        }
        return uri;
    }

    static DnsResolver pin(String host, Lookup lookup) throws IOException {
        InetAddress[] addresses = lookup.resolve(host);
        if (addresses.length == 0) {
            throw new UnknownHostException("Webhook hostname has no addresses");
        }
        for (InetAddress address : addresses) {
            if (!isPublic(address) || NetworkInterface.getByInetAddress(address) != null) {
                throw new Rejected(FORBIDDEN_HOST);
            }
        }

        InetAddress selected = addresses[0];
        return new DnsResolver() {
            @Override
            public InetAddress[] resolve(String requestedHost) throws UnknownHostException {
                resolveCanonicalHostname(requestedHost);
                return new InetAddress[] {selected};
            }

            @Override
            public String resolveCanonicalHostname(String requestedHost) throws UnknownHostException {
                if (!normalize(host).equals(normalize(requestedHost))) {
                    throw new UnknownHostException("Webhook connection requested an unverified host");
                }
                return host;
            }
        };
    }

    private static String normalize(String host) {
        String lower = host.toLowerCase(Locale.ROOT);
        if (lower.startsWith("[") && lower.endsWith("]")) {
            return lower.substring(1, lower.length() - 1);
        }
        return lower.endsWith(".") ? lower.substring(0, lower.length() - 1) : lower;
    }

    private static boolean isPublic(InetAddress address) {
        byte[] bytes = address.getAddress();
        int prefix = ByteBuffer.wrap(bytes).getInt();
        if (bytes.length == 4) {
            return !in(prefix, 0x00000000, 8)      // This network
                    && !in(prefix, 0x0a000000, 8)  // Private use
                    && !in(prefix, 0x64400000, 10) // Shared carrier space
                    && !in(prefix, 0x7f000000, 8)  // Loopback
                    && !in(prefix, 0xa9fe0000, 16) // Link-local and cloud metadata
                    && !in(prefix, 0xac100000, 12) // Private use
                    && !in(prefix, 0xc0000000, 24) // IETF protocol assignments
                    && !in(prefix, 0xc0000200, 24) // Documentation
                    && !in(prefix, 0xc0586300, 24) // Deprecated 6to4 relay anycast
                    && !in(prefix, 0xc0a80000, 16) // Private use
                    && !in(prefix, 0xc6120000, 15) // Benchmarking
                    && !in(prefix, 0xc6336400, 24) // Documentation
                    && !in(prefix, 0xcb007100, 24) // Documentation
                    && !in(prefix, 0xe0000000, 3)  // Multicast and reserved space
                    && prefix != 0xa83f8110;      // Azure platform virtual IP
        }

        return in(prefix, 0x20000000, 3)       // Global unicast
                && !in(prefix, 0x20010000, 23) // IETF protocol assignments, including Teredo
                && !in(prefix, 0x20010db8, 32) // Documentation
                && !in(prefix, 0x20020000, 16) // 6to4
                && !in(prefix, 0x3ffe0000, 16) // Retired 6bone network
                && !in(prefix, 0x3fff0000, 20); // Documentation
    }

    private static boolean in(int address, int network, int prefixLength) {
        return (address & (-1 << (32 - prefixLength))) == network;
    }

    @FunctionalInterface
    interface Lookup {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    static final class Rejected extends IOException {
        Rejected(String message) {
            super(message);
        }
    }
}
