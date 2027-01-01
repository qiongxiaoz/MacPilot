package lab.macpilot;

import java.net.InetAddress;

// Only parse literal addresses. No network connections.
public final class TcpTargetTest {
    public static void main(String[] args) throws Exception {
        for (String value : new String[]{"0.0.0.0", "127.0.0.1", "100.64.0.1",
                "169.254.1.2", "192.0.2.10", "198.18.1.1", "203.0.113.1", "224.0.0.1",
                "::", "::1", "fe80::1", "fd7a:115c:a1e0::1", "2001:db8::1", "ff02::1"}) {
            check(value, false, false);
        }
        check("192.168.1.2", true, false);
        check("1.1.1.1", false, true);
        check("2606:4700:4700::1111", false, true);
    }

    private static void check(String value, boolean local, boolean global) throws Exception {
        InetAddress ip = InetAddress.getByName(value);
        if (TcpTarget.allowed(ip, false) != local || TcpTarget.allowed(ip, true) != global)
            throw new AssertionError(value);
    }
}
