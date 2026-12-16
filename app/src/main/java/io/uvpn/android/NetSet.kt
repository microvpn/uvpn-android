// SPDX-License-Identifier: MPL-2.0
/*
 * Copyright (C) 2026 Clavenza Srl
 * Author: Antonio Quartulli <antonio@clavenza.it>
 */
package io.uvpn.android

import java.net.InetAddress

/**
 * The network settings the engine commits: the complete set in effect,
 * from its wire form, one `key=value` line per record (uvpn's netset):
 *
 *     addr=192.0.0.8/32               the tun's address of a family the
 *                                     tunnel carries
 *     route=10.97.0.0/24[ via G][ src S]
 *     redirect=4|6[ via G]            a family's default route
 *     bypass=203.0.113.7              a peer's transport address
 *     dns=10.97.0.54,10.97.0.53 corp.example   servers [domains]
 *     dns-block=1
 *
 * [parse] refuses the whole set on any line it does not understand, so a
 * set is applied either as the engine meant it or not at all.
 */
data class NetSet(
    val addrs: List<Cidr>,
    val routes: List<Cidr>,
    val redirect4: Boolean,
    val redirect6: Boolean,
    val dns: List<Dns>,
    val dnsBlock: Boolean,
    val bypass: List<InetAddress>,
) {
    data class Cidr(val ip: InetAddress, val prefix: Int) {
        val v6 get() = ip.address.size == 16
        override fun toString() = "${ip.hostAddress}/$prefix"
    }

    /** DNS [servers] for [domains], or for all names when empty. */
    data class Dns(val servers: List<InetAddress>, val domains: List<String>)

    companion object {
        /** The set in @text, or null when a line is malformed or unknown. */
        fun parse(text: String): NetSet? {
            val addrs = mutableListOf<Cidr>()
            val routes = mutableListOf<Cidr>()
            val dns = mutableListOf<Dns>()
            val bypass = mutableListOf<InetAddress>()
            var r4 = false
            var r6 = false
            var block = false
            for (line in text.lineSequence()) {
                if (line.isEmpty()) continue
                val key = line.substringBefore('=', "")
                val value = line.substringAfter('=', "")
                val tok = value.split(' ')
                when (key) {
                    "addr" -> addrs += cidr(value) ?: return null
                    "route" -> {
                        if (!hops(tok.drop(1))) return null
                        routes += cidr(tok[0]) ?: return null
                    }
                    "redirect" -> {
                        if (!hops(tok.drop(1))) return null
                        when (tok[0]) {
                            "4" -> r4 = true
                            "6" -> r6 = true
                            else -> return null
                        }
                    }
                    "bypass" -> bypass += IpLiteral.parse(value) ?: return null
                    "dns" -> {
                        val servers = tok[0].split(',').map { IpLiteral.parse(it) ?: return null }
                        val domains = tok.drop(1)
                        if (domains.any { it.isEmpty() }) return null
                        dns += Dns(servers, domains)
                    }
                    "dns-block" -> block = when (value) {
                        "1" -> true
                        else -> return null
                    }
                    else -> return null
                }
            }
            return NetSet(addrs, routes, r4, r6, dns, block, bypass)
        }

        /** "ADDR/PREFIX", or null. */
        private fun cidr(s: String): Cidr? {
            val ip = IpLiteral.parse(s.substringBefore('/')) ?: return null
            val prefix = s.substringAfter('/', "").toIntOrNull() ?: return null
            if (prefix < 0 || prefix > IpLiteral.maxPrefix(ip)) return null
            return Cidr(ip, prefix)
        }

        /** The optional " via G" and " src S" of a route or redirect. */
        private fun hops(t: List<String>): Boolean {
            var i = 0
            for (word in listOf("via", "src")) {
                if (i < t.size && t[i] == word) {
                    if (i + 1 >= t.size || IpLiteral.parse(t[i + 1]) == null) return false
                    i += 2
                }
            }
            return i == t.size
        }
    }
}

/**
 * What a VpnService device gets for a [NetSet]: its addresses, routes and
 * resolvers, and whether IPv6 may use the underlying network.  [notes]
 * explain what was left out, for the log.  Nothing to establish when
 * [addrs] is empty.
 */
data class TunConfig(
    val addrs: List<NetSet.Cidr>,
    val routes: List<NetSet.Cidr>,
    val dns: List<InetAddress>,
    val allowV6: Boolean,
    val notes: List<String>,
)

/**
 * The device for this set.  It carries an address of each family the
 * tunnel carries, which is what makes Android route that family into it
 * (or block it); a route or resolver of a family without one is skipped, so
 * it cannot lift that block.  Next hops and sources are not the device's
 * business: the data plane picks the peer and source-NATs.  On an IPv4 split
 * tunnel IPv6 may use the underlying network; under any default route it
 * stays blocked, so it cannot leak around the tunnel.
 */
fun NetSet.tunConfig(): TunConfig {
    val have4 = addrs.any { !it.v6 }
    val have6 = addrs.any { it.v6 }
    val notes = mutableListOf<String>()
    val routes = LinkedHashMap<String, NetSet.Cidr>()

    fun has(v6: Boolean) = if (v6) have6 else have4
    fun add(c: NetSet.Cidr) {
        val m = NetSet.Cidr(IpLiteral.masked(c.ip, c.prefix), c.prefix)
        routes.putIfAbsent(m.toString(), m)
    }

    for (r in this.routes) {
        if (has(r.v6)) add(r)
        else notes += "skipping route $r: no address in its family"
    }
    if (redirect4 && have4) add(NetSet.Cidr(IpLiteral.parse("0.0.0.0")!!, 0))
    if (redirect6 && have6) add(NetSet.Cidr(IpLiteral.parse("::")!!, 0))

    val dns = mutableListOf<InetAddress>()
    for (d in this.dns) {
        val names = d.servers.joinToString(",") { it.hostAddress!! }
        if (d.domains.isNotEmpty()) {
            notes += "ignoring DNS server $names for ${d.domains.joinToString(" ")}: " +
                "domain-scoped DNS is not supported"
            continue
        }
        for (s in d.servers) {
            if (has(s.address.size == 16)) { if (s !in dns) dns += s }
            else notes += "skipping DNS server ${s.hostAddress}: no address in its family"
        }
    }
    if (dnsBlock) notes += "DNS outside the tunnel cannot be blocked here"

    val keys = routes.keys
    val fullTunnel = redirect4 || redirect6 || "0.0.0.0/0" in keys || "::/0" in keys ||
        ("0.0.0.0/1" in keys && "128.0.0.0/1" in keys) || ("::/1" in keys && "8000::/1" in keys)
    val allowV6 = have4 && !have6 && !fullTunnel
    return TunConfig(addrs, routes.values.toList(), dns, allowV6, notes)
}
