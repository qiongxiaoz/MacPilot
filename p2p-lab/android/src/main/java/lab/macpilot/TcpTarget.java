package lab.macpilot;

import java.net.Inet4Address;
import java.net.InetAddress;

/** Check the scope of the numeric address in the authenticated USB offer. */
final class TcpTarget {
    private TcpTarget() {}

    static boolean allowed(InetAddress ip, boolean global) {
        if (!global) return ip instanceof Inet4Address && ip.isSiteLocalAddress();
        if (ip.isAnyLocalAddress() || ip.isLoopbackAddress() || ip.isSiteLocalAddress()
                || ip.isLinkLocalAddress() || ip.isMulticastAddress()) return false;
        byte[] bytes = ip.getAddress();
        int a = bytes[0] & 255, b = bytes[1] & 255, c = bytes[2] & 255, d = bytes[3] & 255;
        if (ip instanceof Inet4Address) {
            return a != 0 && a < 224 && !(a == 100 && b >= 64 && b <= 127)
                    && !(a == 192 && b == 0 && (c == 0 || c == 2))
                    && !(a == 198 && (b == 18 || b == 19 || (b == 51 && c == 100)))
                    && !(a == 203 && b == 0 && c == 113);
        }
        // Global unicast only. Exclude documentation and 6to4 prefixes.
        return (a & 0xe0) == 0x20 && !(a == 0x20 && b == 1 && c == 0x0d && d == 0xb8)
                && !(a == 0x20 && b == 2) && !(a == 0x3f && b == 0xff && c < 16);
    }
}
