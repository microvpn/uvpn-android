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
        fun onDnsAdd(addr: String)
        fun onRedirectGateway(ipv4: Boolean, ipv6: Boolean)
        fun onConfigured()
        fun onStats(rxBytes: Long, txBytes: Long, rxPkts: Long, txPkts: Long)
        fun onStopped()
    }

    @Volatile
    var listener: Listener? = null

    init {
        System.loadLibrary("uvpn")
    }

    external fun start(configPath: String): Int
    external fun stop()
    external fun attachTunFd(fd: Int): Int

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
    fun onStats(rxBytes: Long, txBytes: Long, rxPkts: Long, txPkts: Long) {
        listener?.onStats(rxBytes, txBytes, rxPkts, txPkts)
    }

    @JvmStatic
    fun onStopped() {
        listener?.onStopped()
    }
}
