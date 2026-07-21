// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

/**
 * JNI surface of the uvpn core (libuvpn.so).
 *
 * Lifecycle: [start] spawns the native engine thread in managed-tun mode;
 * the engine reports its needs through the static callbacks below, which
 * fire ON THE NATIVE THREAD; [listener] (the running [UvpnVpnService])
 * reacts: protect() transport sockets, collect address/route, establish()
 * the VPN interface and hand the fd back via [attachTunFd].  [stop] asks
 * the engine to exit cleanly (peers get the OpenVPN EXIT notify).
 */
object UvpnNative {

    interface Listener {
        fun onLog(line: String)
        fun onSocketCreated(fd: Int)
        fun onAddrAdd(addr: String, prefixLen: Int)
        fun onRouteAdd(dst: String, prefixLen: Int)
        fun onAddrDel(addr: String, prefixLen: Int)
        fun onRouteDel(dst: String, prefixLen: Int)
        fun onDnsAdd(addr: String)
        fun onRedirectGateway(ipv4: Boolean, ipv6: Boolean)
        fun onConfigured()
        /** One server's pushed config (space-separated tokens), so the UI can
         *  show a section per connected server. */
        fun onServerInfo(server: String, addr: String, routes: String, dns: String)
        fun onStats(rxBytes: Long, txBytes: Long, rxPkts: Long, txPkts: Long)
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

    // --- called from native (uvpn thread) ---

    @JvmStatic
    fun onLog(line: String) {
        listener?.onLog(line)
    }

    @JvmStatic
    fun onSocketCreated(fd: Int) {
        listener?.onSocketCreated(fd)
    }

    @JvmStatic
    fun onAddrAdd(addr: String, prefixLen: Int) {
        listener?.onAddrAdd(addr, prefixLen)
    }

    @JvmStatic
    fun onRouteAdd(dst: String, prefixLen: Int) {
        listener?.onRouteAdd(dst, prefixLen)
    }

    @JvmStatic
    fun onAddrDel(addr: String, prefixLen: Int) {
        listener?.onAddrDel(addr, prefixLen)
    }

    @JvmStatic
    fun onRouteDel(dst: String, prefixLen: Int) {
        listener?.onRouteDel(dst, prefixLen)
    }

    @JvmStatic
    fun onDnsAdd(addr: String) {
        listener?.onDnsAdd(addr)
    }

    @JvmStatic
    fun onRedirectGateway(ipv4: Boolean, ipv6: Boolean) {
        listener?.onRedirectGateway(ipv4, ipv6)
    }

    @JvmStatic
    fun onConfigured() {
        listener?.onConfigured()
    }

    @JvmStatic
    fun onServerInfo(server: String, addr: String, routes: String, dns: String) {
        listener?.onServerInfo(server, addr, routes, dns)
    }

    @JvmStatic
    fun onStats(rxBytes: Long, txBytes: Long, rxPkts: Long, txPkts: Long) {
        listener?.onStats(rxBytes, txBytes, rxPkts, txPkts)
    }

    @JvmStatic
    fun onAuthPending(peer: String, extra: String, timeoutSecs: Int) {
        listener?.onAuthPending(peer, extra, timeoutSecs)
    }

    @JvmStatic
    fun onStopped() {
        listener?.onStopped()
    }
}
