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
 * reacts: protect() transport sockets, establish() the VPN interface for
 * each set of network settings and hand the fd back via [attachTunFd].  [stop] asks
 * the engine to exit cleanly (peers get the OpenVPN-compatible EXIT notify).
 */
object UvpnNative {

    interface Listener {
        fun onLog(line: String)
        fun onSocketCreated(fd: Int)
        /**
         * The network settings now, whole, in [NetSet]'s text form: apply
         * them (establish() and [attachTunFd], on this thread) and return 0,
         * or -1 having kept the device as it was.
         */
        fun onCommit(set: String): Int
        /** Every peer's state, every few seconds. */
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
    fun onCommit(set: String): Int {
        var ret = -1
        guard("onCommit") { ret = listener?.onCommit(set) ?: -1 }
        return ret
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
 *  peer.  Its counters restart from 0 when it reconnects.  While up: its
 *  addresses ("addr/prefix", a server's pushed ones, a mesh peer's VPN
 *  ones) and what a server pushed. */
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
    val addrs: List<String> = emptyList(),
    val dns: List<String> = emptyList(),
    val domains: List<String> = emptyList(),
    val routes: List<String> = emptyList(),
) {
    enum class State { DOWN, CONNECTING, UP }

    companion object {
        /** One tab-separated line of the engine's report, or null. */
        fun parse(line: String): PeerStatus? {
            val f = line.split('\t')
            if (f.size < 11) return null
            fun list(i: Int) = f.getOrNull(i)?.split(',')?.filter { it.isNotEmpty() }.orEmpty()
            return PeerStatus(
                name = f[0], remote = f[1], proto = f[2],
                state = State.entries.getOrNull(f[3].toIntOrNull() ?: -1) ?: return null,
                server = f[4] == "1", redirect4 = f[5] == "1", redirect6 = f[6] == "1",
                uptimeSecs = f[7].toLongOrNull() ?: 0, retrySecs = f[8].toLongOrNull() ?: 0,
                rxBytes = f[9].toLongOrNull() ?: 0, txBytes = f[10].toLongOrNull() ?: 0,
                addrs = list(11), dns = list(12), domains = list(13), routes = list(14),
            )
        }
    }
}
