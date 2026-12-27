package today.honkai.oronix.distro;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.List;

/**
 * Pure-JVM helpers that pin the Alpine apk bootstrap mirror to IPv4 inside the guest.
 *
 * <p>musl returns DNS addresses in response order and libfetch connects without
 * Happy-Eyeballs fallback, so AAAA-first mirrors (USTC/TUNA/NJU CDNs) stall or fail on networks
 * whose IPv6 egress is blackholed (upstream: apk-tools#10862, docker-alpine#307). Pinning the
 * mirror host into the guest {@code /etc/hosts} (which musl prefers over DNS) keeps IPv6 out of
 * the picture entirely for the bootstrap stage.
 */
public final class HostsPinLogic {
    /** apk/libfetch network-layer failure marker; HTTP-level denials report different text. */
    public static final String APK_NETWORK_FAILURE_MARKER = "temporary error";

    private HostsPinLogic() {}

    /** True when apk output shows a network-layer failure worth an IPv4-pinned retry. */
    public static boolean isNetworkLevelFailure(String output) {
        return output != null && output.contains(APK_NETWORK_FAILURE_MARKER);
    }

    /** Hostname of a base URL, or {@code null} for IP literals and unparsable input. */
    public static String hostOf(String baseUrl) {
        if (baseUrl == null || baseUrl.isEmpty()) return null;
        String host = baseUrl;
        int scheme = host.indexOf("://");
        if (scheme >= 0) host = host.substring(scheme + 3);
        int slash = host.indexOf('/');
        if (slash >= 0) host = host.substring(0, slash);
        int colon = host.indexOf(':');
        if (colon >= 0) host = host.substring(0, colon);
        if (host.isEmpty() || host.indexOf(':') >= 0 || host.charAt(0) == '[' || isIPv4Literal(host)) return null;
        return host;
    }

    /** {@code /etc/hosts} content pinning {@code hostname} to its first IPv4 address, or {@code null} when nothing can be pinned. */
    public static String hostsPinContent(String hostname, List<InetAddress> resolved) {
        if (hostname == null || hostname.isEmpty() || resolved == null || resolved.isEmpty()) return null;
        String ipv4 = null;
        for (InetAddress addr : resolved) {
            if (addr instanceof Inet4Address) {
                ipv4 = addr.getHostAddress();
                break;
            }
        }
        if (ipv4 == null) return null;
        return "127.0.0.1\tlocalhost\n::1\tlocalhost\n" + ipv4 + "\t" + hostname + "\n";
    }

    private static boolean isIPv4Literal(String host) {
        boolean digitsOnly = true;
        boolean hasDot = false;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c >= '0' && c <= '9') continue;
            if (c == '.') {
                hasDot = true;
                continue;
            }
            digitsOnly = false;
            break;
        }
        return digitsOnly && hasDot;
    }
}