// SPDX-License-Identifier: MPL-2.0
/*
 * Copyright (C) 2026 Clavenza Srl
 * Author: Antonio Quartulli <antonio@clavenza.it>
 */
package io.uvpn.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetSetTest {

    private fun set(text: String): NetSet {
        val s = NetSet.parse(text.trimIndent())
        assertNotNull(text, s)
        return s!!
    }
    private fun routes(c: TunConfig) = c.routes.map { it.toString() }

    // the set of run-managed-tun-test.sh
    private val pulled = """
        addr=192.0.0.8/32
        route=10.97.0.0/24
        route=10.97.0.1/32
        route=172.16.99.0/24 via 10.97.0.1
        dns=10.97.0.54 corp.example vpn.example
        dns=10.97.0.53
    """.trimIndent()

    @Test fun parsesEveryRecord() {
        val s = set("""
            addr=192.0.0.8/32
            addr=fd00:6e:706e::1/128
            route=172.16.99.0/24 via 10.97.0.1 src 10.97.0.2
            redirect=4 via 10.97.0.1
            redirect=6
            bypass=203.0.113.7
            dns=10.97.0.54,fd00::53 corp.example vpn.example
            dns-block=1
        """)
        assertEquals(listOf("192.0.0.8/32", "fd00:6e:706e:0:0:0:0:1/128"), s.addrs.map { it.toString() })
        assertEquals(listOf("172.16.99.0/24"), s.routes.map { it.toString() })
        assertTrue(s.redirect4 && s.redirect6 && s.dnsBlock)
        assertEquals(1, s.bypass.size)
        assertEquals(2, s.dns[0].servers.size)
        assertEquals(listOf("corp.example", "vpn.example"), s.dns[0].domains)
    }

    @Test fun emptySetIsEmpty() {
        val c = set("").tunConfig()
        assertTrue(c.addrs.isEmpty() && c.routes.isEmpty() && c.dns.isEmpty())
    }

    @Test fun refusesMalformedOrUnknown() {
        for (bad in listOf(
            "addr=192.0.0.8", "addr=192.0.0.8/33", "addr=host.example/32",
            "route=10.0.0.0/8 via", "route=10.0.0.0/8 via nohost", "route=10.0.0.0/8 dev tun0",
            "redirect=5", "dns=", "dns=10.0.0.1  corp", "dns-block=yes",
            "future=1", "noequals",
        )) assertNull(bad, NetSet.parse(bad))
    }

    @Test fun pulledSetApplied() {
        val c = set(pulled).tunConfig()
        assertEquals(listOf("192.0.0.8/32"), c.addrs.map { it.toString() })
        assertEquals(listOf("10.97.0.0/24", "10.97.0.1/32", "172.16.99.0/24"), routes(c))
        assertEquals(listOf("10.97.0.53"), c.dns.map { it.hostAddress })
        assertTrue(c.notes.any { it.startsWith("ignoring DNS server 10.97.0.54 for corp.example") })
        assertTrue("IPv4 split tunnel: IPv6 outside", c.allowV6)
    }

    @Test fun ipv4FullTunnelKeepsIpv6Blocked() {
        val c = set("$pulled\nredirect=4 via 10.97.0.1").tunConfig()
        assertTrue("0.0.0.0/0" in routes(c))
        assertFalse(c.allowV6)
    }

    @Test fun def1RoutesCountAsFullTunnel() {
        val c = set("$pulled\nroute=0.0.0.0/1 via 10.97.0.1\nroute=128.0.0.0/1 via 10.97.0.1").tunConfig()
        assertFalse(c.allowV6)
    }

    @Test fun familyWithoutAddressSkipped() {
        // an IPv6 route or resolver must not lift the IPv6 block
        val c = set("$pulled\nroute=2001:db8::/32\nredirect=6\ndns=2001:db8::53").tunConfig()
        assertFalse(routes(c).any { it.contains(':') })
        assertFalse(c.dns.any { it.address.size == 16 })
        assertTrue(c.notes.any { it.startsWith("skipping route 2001:db8") })
    }

    @Test fun dualStack() {
        val c = set("""
            addr=192.0.0.8/32
            addr=fd00:6e:706e::1/128
            route=10.97.0.0/24
            route=fd00:97::/64
            redirect=6
        """).tunConfig()
        assertEquals(2, c.addrs.size)
        assertTrue("::/0" in routes(c).map { it.replace("0:0:0:0:0:0:0:0", "::") })
        assertFalse(c.allowV6)
    }

    @Test fun meshAddressAloneEstablishes() {
        // a static mesh address is committed at startup, before any peer
        val c = set("addr=10.89.0.1/32").tunConfig()
        assertEquals(listOf("10.89.0.1/32"), c.addrs.map { it.toString() })
        assertTrue(c.routes.isEmpty())
    }

    @Test fun duplicatesAndHostBits() {
        val c = set("addr=10.0.0.1/32\nroute=10.1.0.0/16\nroute=10.1.0.0/16 via 10.0.0.9\ndns=10.0.0.53\ndns=10.0.0.53").tunConfig()
        assertEquals(listOf("10.1.0.0/16"), routes(c))
        assertEquals(1, c.dns.size)
    }
}
