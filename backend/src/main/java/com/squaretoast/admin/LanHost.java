package com.squaretoast.admin;

import java.util.Locale;

/**
 * K11c: kitchen printers live on the store's LAN, so only a literal private address is accepted (no DNS names, which
 * could later resolve anywhere): IPv4 10/8, 172.16/12, 192.168/16, 169.254/16; IPv6 fc00::/7, fe80::/10. The hub
 * checks the same rule before it connects (android-pos {@code LanAddress}).
 */
final class LanHost {

    private LanHost() {}

    static boolean isLocal(String host) {
        return host.indexOf(':') >= 0 ? ipv6(host.toLowerCase(Locale.ROOT)) : ipv4(host);
    }

    private static boolean ipv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        int[] b = new int[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3 || !p.chars().allMatch(c -> c >= '0' && c <= '9')) {
                return false;
            }
            b[i] = Integer.parseInt(p);
            if (b[i] > 255) {
                return false;
            }
        }
        return b[0] == 10 || (b[0] == 172 && b[1] >= 16 && b[1] <= 31) || (b[0] == 192 && b[1] == 168)
                || (b[0] == 169 && b[1] == 254);
    }

    private static boolean ipv6(String host) {
        if (!host.chars().allMatch(c -> c == ':' || (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
            return false;
        }
        String first = host.substring(0, host.indexOf(':'));
        if (first.isEmpty() || first.length() > 4) {
            return false;
        }
        int v = Integer.parseInt(first, 16);
        return (v & 0xfe00) == 0xfc00 || (v & 0xffc0) == 0xfe80;
    }
}
