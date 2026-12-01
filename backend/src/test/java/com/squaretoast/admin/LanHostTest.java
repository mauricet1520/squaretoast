package com.squaretoast.admin;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** K11c: printer hosts are literal private addresses, with the same rules as the hub's {@code LanAddress}. */
class LanHostTest {

    @Test
    void privateAddressesAreLocal() {
        for (String host : new String[] {"10.0.0.5", "10.0.0.0", "172.16.0.1", "172.31.255.255", "192.168.1.50", "169.254.1.1",
                "fe80::1", "FD00::5", "fd12:3456::1", "fd00:0:0:0:0:0:0:1"}) {
            assertThat(LanHost.isLocal(host)).as(host).isTrue();
        }
    }

    @Test
    void everythingElseIsNot() {
        for (String host : new String[] {"172.32.0.1", "172.15.0.1", "8.8.8.8", "127.0.0.1", "10.0.0.256", "10.0.0", "0.0.0.0",
                "2001:db8::1", "printer.local", "", "192.168.1.50:9100", "１０.0.0.1", "010.0.0.1", "10.00.0.1",
                "fc00:::", "fd00::1::2", "fd00:0:0:0:0:0:1", "::1"}) {
            assertThat(LanHost.isLocal(host)).as(host).isFalse();
        }
    }
}
