// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

package com.iceteagroup.dbproxy.server;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** trustedProxies entries may be networks (containers whose reverse proxy has no fixed address). */
class TrustedProxyNetworkTest {
    @Test
    void addressesInsideAndOutsideNetworks() {
        assertTrue(DbProxyService.inNetwork("172.18.0.3", "172.16.0.0", 12));
        assertTrue(DbProxyService.inNetwork("172.31.255.254", "172.16.0.0", 12));
        assertFalse(DbProxyService.inNetwork("172.32.0.1", "172.16.0.0", 12));
        assertTrue(DbProxyService.inNetwork("::ffff:10.1.2.3", "10.0.0.0", 8));
        assertTrue(DbProxyService.inNetwork("fd00::17", "fd00::", 8));
        assertFalse(DbProxyService.inNetwork("fe80::1", "fd00::", 8));
        assertFalse(DbProxyService.inNetwork("10.1.2.3", "fd00::", 8));
        assertTrue(DbProxyService.inNetwork("10.1.2.3", "0.0.0.0", 0));
    }

    @Test
    void namesAreNeverLookedUp() {
        assertFalse(DbProxyService.inNetwork("proxy.example", "10.0.0.0", 8));
        assertFalse(DbProxyService.inNetwork("10.0.0.1", "proxy.example", 8));
    }
}
