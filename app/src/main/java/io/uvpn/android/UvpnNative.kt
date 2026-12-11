// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

import android.util.Log
import java.io.File

/**
 * JNI surface of the uvpn core (libuvpn.so).
 *
 * Lifecycle: [start] spawns the native engine thread in managed-tun mode;
 * the engine reports its needs through the static callbacks below, which
 * fire ON THE NATIVE THREAD; [listener] (the running [UvpnVpnService])
 * reacts: protect() transport sockets, collect address/route, establish()
 * the VPN interface and hand the fd back via [attachTunFd].  [stop] asks
 * the engine to exit cleanly (peers get the OpenVPN-compatible EXIT notify).
 */
object UvpnNative {

    interface Listener {
        fun onLog(line: String)
        fun onSocketCreated(fd: Int)
        /** The tun's own address of each family, once at startup: the
         *  profile's static (mesh) address, else a placeholder.  Every
         *  address [onAddrAdd] reports besides these is routed, not added. */
        fun onTunAddress(v4: String, v6: String)
        fun onAddrAdd(addr: String, prefixLen: Int)
        fun onRouteAdd(dst: String, prefixLen: Int)
        fun onAddrDel(addr: String, prefixLen: Int)
        fun onRouteDel(dst: String, prefixLen: Int)
        /** A pushed DNS server, for the space-separated [domains], or for
         *  all names when [domains] is empty. */
        fun onDnsAdd(addr: String, domains: String)
        fun onRedirectGateway(ipv4: Boolean, ipv6: Boolean)
        fun onConfigured()
        /** One server's pushed config (space-separated tokens), so the UI can
         *  show a section per connected server. */
        fun onServerInfo(server: String, addr: String, routes: String, dns: String)
        fun onStats(rxBytes: Long, txBytes: Long, rxPkts: Long, txPkts: Long)
        /** Every peer's state, with each stats poll. */
        fun onPeerStatus(peers: List<PeerStatus>)
        /**
         * Server requested off-band auth.  [extra] is the raw INFO_PRE
         * payload: "WEB_AUTH:<flags>:<url>" / "OPEN_URL:<url>" (open a
         * browser) or "CR_TEXT:<flags>:<challenge>" (prompt for a code,
         * then call [crResponse]).  [timeoutSecs] is how long the user has
         * to complete it before the session is reaped (for a countdown).
         */
        fun onAuthPending(peer: String, extra: String, timeoutSecs: Int)
        fun onStopped()
    }

    @Volatile
    var listener: Listener? = null

    init {
        System.loadLibrary("uvpn")
    }

    external fun start(configPath: String): Int
    external fun stop()

    /** Re-read the config file and reconcile the server set (add/remove
     *  remotes) without dropping unchanged sessions. */
    external fun reload()
    external fun attachTunFd(fd: Int): Int

    /** Answer a pending crtext challenge: the plaintext code the user typed. */
    external fun crResponse(text: String)

    private external fun nativeCheckConfig(configPath: String): String?

    /** The core's verdict on a config: [ok], and its errors and warnings. */
    data class Check(val ok: Boolean, val messages: List<String>)

    /** Check the config file @f as the engine would load it, without
     *  starting anything (safe while the engine runs). */
    fun checkConfigFile(f: File): Check {
        val r = nativeCheckConfig(f.absolutePath)
            ?: return Check(false, listOf("uvpn: config check failed"))
        val msgs = r.substringAfter('\n').lines()
            .map { it.trimEnd() }.filter { it.isNotEmpty() }
        return Check(r.startsWith("0"), msgs)
    }

    /**
     * Check config @text (see [checkConfigFile]).  It may hold keys and
     * credentials: the file the core reads is private to the app (@dir, the
     * files dir), named like the engine's per-profile files so a sweep after
     * a process kill removes it, and deleted before returning.
     */
    fun checkConfig(text: String, dir: File): Check {
        val f = File.createTempFile("conn-check-", ".conf", dir)
        try {
            f.writeText(text)
            return checkConfigFile(f)
        } finally {
            f.delete()
        }
    }

    // --- called from native (uvpn thread) ---
    //
    // Every callback runs [guard]ed: a Throwable escaping into native code
    // would leave a pending exception on the engine thread (and the next JNI
    // call would abort the whole process), and several of these carry
    // server-controlled data.  Log it and carry on instead.

    private inline fun guard(what: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.e("UvpnNative", "$what callback failed", t)
        }
    }

    @JvmStatic
    fun onLog(line: String) = guard("onLog") {
        listener?.onLog(line)
    }

    @JvmStatic
    fun onSocketCreated(fd: Int) = guard("onSocketCreated") {
        listener?.onSocketCreated(fd)
    }

    @JvmStatic
    fun onTunAddress(v4: String, v6: String) = guard("onTunAddress") {
        listener?.onTunAddress(v4, v6)
    }

    @JvmStatic
    fun onAddrAdd(addr: String, prefixLen: Int) = guard("onAddrAdd") {
        listener?.onAddrAdd(addr, prefixLen)
    }

    @JvmStatic
    fun onRouteAdd(dst: String, prefixLen: Int) = guard("onRouteAdd") {
        listener?.onRouteAdd(dst, prefixLen)
    }

    @JvmStatic
    fun onAddrDel(addr: String, prefixLen: Int) = guard("onAddrDel") {
        listener?.onAddrDel(addr, prefixLen)
    }

    @JvmStatic
    fun onRouteDel(dst: String, prefixLen: Int) = guard("onRouteDel") {
        listener?.onRouteDel(dst, prefixLen)
    }

    @JvmStatic
    fun onDnsAdd(addr: String, domains: String) = guard("onDnsAdd") {
        listener?.onDnsAdd(addr, domains)
    }

    @JvmStatic
    fun onRedirectGateway(ipv4: Boolean, ipv6: Boolean) = guard("onRedirectGateway") {
        listener?.onRedirectGateway(ipv4, ipv6)
    }

    @JvmStatic
    fun onConfigured() = guard("onConfigured") {
        listener?.onConfigured()
    }

    @JvmStatic
    fun onServerInfo(server: String, addr: String, routes: String, dns: String) = guard("onServerInfo") {
        listener?.onServerInfo(server, addr, routes, dns)
    }

    @JvmStatic
    fun onStats(rxBytes: Long, txBytes: Long, rxPkts: Long, txPkts: Long) = guard("onStats") {
        listener?.onStats(rxBytes, txBytes, rxPkts, txPkts)
    }

    @JvmStatic
    fun onPeerStatus(lines: String) = guard("onPeerStatus") {
        listener?.onPeerStatus(lines.lineSequence().mapNotNull { PeerStatus.parse(it) }.toList())
    }

    @JvmStatic
    fun onAuthPending(peer: String, extra: String, timeoutSecs: Int) = guard("onAuthPending") {
        listener?.onAuthPending(peer, extra, timeoutSecs)
    }

    @JvmStatic
    fun onStopped() = guard("onStopped") {
        listener?.onStopped()
    }
}

/** One peer as the engine reports it: a server we pull from or a mesh
 *  peer.  Its counters restart from 0 when it reconnects. */
data class PeerStatus(
    val name: String,
    val remote: String,
    val proto: String,
    val state: State,
    val server: Boolean,
    val redirect4: Boolean,
    val redirect6: Boolean,
    val uptimeSecs: Long,
    val retrySecs: Long,
    val rxBytes: Long,
    val txBytes: Long,
) {
    enum class State { DOWN, CONNECTING, UP }

    companion object {
        /** One tab-separated line of the engine's report, or null. */
        fun parse(line: String): PeerStatus? {
            val f = line.split('\t')
            if (f.size < 11) return null
            return PeerStatus(
                name = f[0], remote = f[1], proto = f[2],
                state = State.entries.getOrNull(f[3].toIntOrNull() ?: -1) ?: return null,
                server = f[4] == "1", redirect4 = f[5] == "1", redirect6 = f[6] == "1",
                uptimeSecs = f[7].toLongOrNull() ?: 0, retrySecs = f[8].toLongOrNull() ?: 0,
                rxBytes = f[9].toLongOrNull() ?: 0, txBytes = f[10].toLongOrNull() ?: 0,
            )
        }
    }
}
