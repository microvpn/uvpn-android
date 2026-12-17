// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.MutableLiveData
import io.uvpn.android.provider.Message
import io.uvpn.android.provider.Provider

/**
 * Managed mode: the host of the flavour's provider (uvpn's
 * docs/PROVIDER.md).  The rules are uvpn's phost ([Phost]), the same in
 * every client: what the provider may do, the account, the user's hold.
 * Here is what they leave to the platform: the provider's thread, the
 * managed tunnel through [UvpnVpnService], the VPN consent, a profile's
 * check (as an imported one's, and it must carry its credentials), and
 * the GUI's status.
 *
 * Its state is the main thread's; the provider runs on a thread of its own.
 */
object ProviderHost {

    /** The GUI's status (uvpn's GUI-CONTRACT.md section 1): phost's
     *  fields, with the session's state and the tunnel's owner */
    val status = MutableLiveData<Map<String, String>>(emptyMap())

    /** A profile waiting for the user's VPN consent: the screen asks for it,
     *  then calls [consented] */
    val consentNeeded = MutableLiveData(false)

    private const val TAG = "UvpnProvider"
    private const val TICK_MS = 1000L

    private lateinit var app: Context
    private var provider: Provider? = null
    private val main = Handler(Looper.getMainLooper())
    private lateinit var thread: Handler

    private var mine = false // the tunnel is the provider's managed one
    private var starting = false // one is being started for it
    private var stopping = false // the host stopped it: down is not a failure
    private var waitingProfile: String? = null // for the consent
    private var lastTunnel = ""

    val managed get() = BuildConfig.FLAVOUR_MANAGED

    /** Start the flavour's provider, once per process; nothing in vanilla mode */
    fun start(context: Context) {
        if (!managed || provider != null) return
        app = context.applicationContext
        val p = FlavourProvider.create() ?: return
        provider = p
        Phost.init()
        thread = Handler(HandlerThread("provider").apply { start() }.looper)
        thread.post { p.start(app, Provider.Link { msg -> main.post { request(msg) } }) }
        // after the start: it is told where the tunnel stands at once.  The
        // service posts the state, then its detail: read both a turn later
        UvpnState.state.observeForever { main.post { tunnelChanged() } }
        main.post(tick)
        publish()
    }

    // --- the provider's requests ---

    private fun request(msg: Message) {
        log("provider: ${msg.summary()}")
        var profileError: String? = null
        val profile = msg.body
        if (msg.op == "tunnel-up" && !profile.isNullOrEmpty()) profileError = check(profile)
        val r = Phost.request(msg.format(), tunnel(), profileError, now())
        if (r.log.isNotEmpty()) log("provider says: ${r.log}")
        Message.parse(r.text)?.let { send(it) }
        act(r)
        publish()
    }

    /** Why the provider's @profile cannot run, or null */
    private fun check(profile: String): String? {
        if (ConfigMerge.promptsForCredentials(profile)) return "the profile must carry its credentials"
        val check = ProfileCheck.check(app, profile)
        return if (check.ok) null else ProfileCheck.reason(check)
    }

    private fun act(r: Phost.Reply) {
        when (r.action) {
            Phost.START -> r.profile?.let { start(it) }
            Phost.STOP -> stopTunnel()
        }
    }

    // --- the user's presses ---

    /** The user pressed @action: sign-in, cancel, connect, disconnect,
     *  sign-out or remove-device */
    fun press(action: String) = press(action, tunnel())

    /** For disconnect, @t is the tunnel stopped for the user */
    private fun press(action: String, t: Phost.Tunnel) {
        if (provider == null) return
        val r = Phost.press(action, t, now())
        val reply = Message.parse(r.text)
        if (reply?.get("status") == "error") {
            log("provider: the user's $action refused: ${reply["message"]}")
        } else {
            log("provider: the user pressed $action")
        }
        act(r)
        Message.parse(r.event)?.let { send(it) }
        publish()
    }

    /** The user gave the VPN consent the provider's profile waited for */
    fun consented(granted: Boolean) {
        consentNeeded.value = false
        val p = waitingProfile ?: return
        waitingProfile = null
        if (granted) {
            connect(p)
        } else {
            starting = false
            send(Phost.tunnelFailed(tunnel(), "the VPN permission was refused"))
            publish()
        }
    }

    // --- the tunnel ---

    /** The tunnel as phost sees it */
    private fun tunnel(): Phost.Tunnel {
        val st = UvpnState.state.value ?: UvpnVpnService.State.DISCONNECTED
        val state = when (st) {
            UvpnVpnService.State.DISCONNECTED -> Phost.DOWN
            UvpnVpnService.State.CONNECTED -> Phost.UP
            else -> Phost.CONNECTING
        }
        val owner = when {
            st == UvpnVpnService.State.DISCONNECTED -> Phost.NOBODY
            mine -> Phost.SELF
            else -> Phost.OTHER
        }
        return Phost.Tunnel(state, owner, starting)
    }

    /** Start the managed tunnel with @profile, or replace it: until uvpn
     *  can reload a running tunnel, the service's connect stops it first */
    private fun start(profile: String) {
        starting = true
        if (VpnService.prepare(app) != null) {
            waitingProfile = profile
            consentNeeded.value = true
        } else {
            connect(profile)
        }
    }

    private fun connect(profile: String) {
        stopping = false
        app.startForegroundService(
            Intent(app, UvpnVpnService::class.java)
                .setAction(UvpnVpnService.ACTION_CONNECT)
                .putExtra(UvpnVpnService.EXTRA_CONFIG, profile)
                .putExtra(UvpnVpnService.EXTRA_MANAGED, true))
    }

    private fun stopTunnel() {
        starting = false
        waitingProfile = null
        consentNeeded.value = false
        if (UvpnState.state.value == UvpnVpnService.State.DISCONNECTED) return
        stopping = true
        app.startService(Intent(app, UvpnVpnService::class.java)
            .setAction(UvpnVpnService.ACTION_DISCONNECT))
    }

    private fun tunnelChanged() {
        val st = UvpnState.state.value ?: return
        if (st == UvpnVpnService.State.DISCONNECTED) {
            val was = Phost.Tunnel(Phost.DOWN, Phost.SELF, false)
            val detail = UvpnState.stateDetail.value.orEmpty()
            if (mine && !stopping) {
                mine = false
                if (UvpnState.userStopped) {
                    // the user's Disconnect from elsewhere (the notification,
                    // the tile): it holds the provider back as the screen's does
                    press("disconnect", was)
                } else {
                    send(Phost.tunnelFailed(tunnel(), detail.ifEmpty { "the connection stopped" }))
                    lastTunnel = Phost.eventTunnel(tunnel())
                }
            }
            mine = false
            stopping = false
        } else if (starting) {
            // the start became the provider's tunnel
            starting = false
            mine = true
        }
        if (st == UvpnVpnService.State.CONNECTED && mine) Phost.tunnelUp()
        val ev = Phost.eventTunnel(tunnel())
        if (ev != lastTunnel) {
            lastTunnel = ev
            send(ev)
        }
        publish()
    }

    // --- plumbing ---

    private val tick = object : Runnable {
        override fun run() {
            Phost.tick(now()).forEach { send(it) }
            publish()
            main.postDelayed(this, TICK_MS)
        }
    }

    /** The GUI's fields, kept as the session's (GUI-CONTRACT.md section 1) */
    private fun publish() {
        val s = LinkedHashMap(Phost.status(now()))
        val st = UvpnState.state.value ?: UvpnVpnService.State.DISCONNECTED
        s["state"] = when {
            stopping && st != UvpnVpnService.State.DISCONNECTED -> "disconnecting"
            st == UvpnVpnService.State.CONNECTED -> "connected"
            st == UvpnVpnService.State.DISCONNECTED && !starting -> "disconnected"
            else -> "connecting"
        }
        s["tunnel-owner"] = when (tunnel().owner) {
            Phost.SELF -> "self"
            Phost.OTHER -> "other"
            else -> if (starting) "self" else "none"
        }
        if (s != status.value) status.value = s
    }

    private fun now() = SystemClock.elapsedRealtime().coerceAtLeast(1)

    private fun send(text: String) {
        if (text.isNotEmpty()) Message.parse(text)?.let { send(it) }
    }

    private fun send(msg: Message) {
        val p = provider ?: return
        if (msg.ev != null) log("provider: to it: ${msg.summary()}")
        thread.post { p.receive(msg) }
    }

    private fun log(line: String) {
        Log.i(TAG, line)
        UvpnState.appendLog(line)
    }
}
