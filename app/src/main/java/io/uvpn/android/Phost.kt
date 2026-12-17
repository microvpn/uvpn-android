// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

/**
 * uvpn's phost, the rules a provider's host holds it to (uvpn's
 * docs/PROVIDER.md), compiled into libuvpn (phost_jni.c).  It keeps the
 * one provider's account, its hold and why the tunnel last went down, and
 * writes the replies, the events and the GUI's status fields; the caller
 * carries out what it says.  Main thread only.  Times are monotonic
 * milliseconds; texts are the protocol's "key=value" lines.
 */
internal object Phost {
    init {
        System.loadLibrary("uvpn")
    }

    // the tunnel, as phost names it (phost.h: enum ph_state, ph_owner)
    const val DOWN = 0
    const val CONNECTING = 1
    const val UP = 2
    const val NOBODY = 0
    const val SELF = 1
    const val OTHER = 2

    // what to do after a request or a press (enum ph_action)
    const val NONE = 0
    const val START = 1
    const val STOP = 2
    // no PH_READ_DISK: the app reads nothing for its provider (ph_host.reads
    // stays 0), so phost answers op=disk-encryption ENOTSUP itself

    /** The tunnel as the host sees it: [starting] while one is being
     *  started for the provider */
    data class Tunnel(val state: Int, val owner: Int, val starting: Boolean)

    class Reply(text: ByteArray, event: ByteArray, val action: Int, profile: ByteArray?, log: ByteArray) {
        /** to the requester: the provider, or for a press the GUI */
        val text = String(text, Charsets.UTF_8)
        /** for a press, to the provider; "" for none */
        val event = String(event, Charsets.UTF_8)
        /** [START]'s profile */
        val profile = profile?.let { String(it, Charsets.UTF_8) }
        /** op=log: the provider's line, cleaned; "" for none */
        val log = String(log, Charsets.UTF_8)
    }

    fun request(msg: String, t: Tunnel, profileError: String?, now: Long): Reply =
        request(msg.toByteArray(), t.state, t.owner, t.starting, profileError?.toByteArray(), now)
            ?: throw OutOfMemoryError("phost")

    fun press(action: String, t: Tunnel, now: Long): Reply =
        press(action.toByteArray(), t.state, t.owner, t.starting, now) ?: throw OutOfMemoryError("phost")

    /** The event for the provider, with why for the GUI */
    fun tunnelFailed(t: Tunnel, why: String): String =
        text(tunnelFailed(t.state, t.owner, t.starting, why.toByteArray()))

    fun eventTunnel(t: Tunnel): String = text(eventTunnel(t.state, t.owner, t.starting))

    /** Now and then: a sign-in that timed out (the provider's cancel) and a
     *  read with no answer (its reply); the messages to send */
    fun tick(now: Long): List<String> =
        (tickTexts(now) ?: throw OutOfMemoryError("phost")).map { text(it) }.filter { it.isNotEmpty() }

    /** The GUI's fields (uvpn's GUI-CONTRACT.md section 1) but the tunnel's owner */
    fun status(now: Long): Map<String, String> =
        text(statusText(now)).lineSequence().filter { '=' in it }
            .associate { it.substringBefore('=') to it.substringAfter('=') }

    private fun text(b: ByteArray?) = b?.let { String(it, Charsets.UTF_8) } ?: ""

    /** The provider starts: the account is starting until it is heard.  It
     *  runs in the app's process, so it is never started again on its own */
    external fun init()
    /** The managed tunnel is up: why it last went down goes */
    external fun tunnelUp()
    private external fun request(msg: ByteArray, state: Int, owner: Int, starting: Boolean,
                                 profileError: ByteArray?, now: Long): Reply?
    private external fun press(action: ByteArray, state: Int, owner: Int, starting: Boolean, now: Long): Reply?
    private external fun tunnelFailed(state: Int, owner: Int, starting: Boolean, why: ByteArray): ByteArray?
    private external fun tickTexts(now: Long): Array<ByteArray>?
    private external fun eventTunnel(state: Int, owner: Int, starting: Boolean): ByteArray?
    private external fun statusText(now: Long): ByteArray?
}
