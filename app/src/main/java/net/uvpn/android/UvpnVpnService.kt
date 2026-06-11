// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File

/**
 * The VpnService side of uvpn's embedding contract (see ../uvpn's
 * platform.h):
 *
 *  - the native engine starts in managed-tun mode without a tun fd
 *  - every transport socket it binds is protect()ed (onSocketCreated)
 *  - the interface configuration arrives as onAddrAdd (possibly both an
 *    IPv4 and an IPv6 address) followed by onRouteAdd; the first route
 *    completes the picture: Builder -> establish() -> the detached fd is
 *    attached to the RUNNING engine (the data plane starts then)
 *  - disconnect = ask the engine to exit cleanly; the peer receives the
 *    OpenVPN EXIT notify
 *
 * On top of that, the M2 service behaviour:
 *
 *  - connection state surfaced via [stateSink] (and the notification)
 *  - reconnect on network change: a NOT_VPN default-network callback
 *    bounces the engine when the underlying network changes — sessions
 *    resume via a fresh handshake instead of waiting out the keepalive
 *  - always-on VPN: a system start (null intent / SERVICE_INTERFACE)
 *    connects the last-used profile
 */
class UvpnVpnService : VpnService(), UvpnNative.Listener {

    enum class State { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }

    companion object {
        const val ACTION_CONNECT = "net.uvpn.android.CONNECT"
        const val ACTION_DISCONNECT = "net.uvpn.android.DISCONNECT"
        const val EXTRA_CONFIG = "config"        // raw profile text
        const val EXTRA_PROFILE = "profile"      // name in the ProfileStore
        const val EXTRA_USERNAME = "username"    // auth-user-pass (bare directive)
        const val EXTRA_PASSWORD = "password"
        private const val TAG = "UvpnService"
        private const val CHANNEL = "uvpn"
        private const val MTU = 1416 // mirrors the native data plane

        @Volatile var logSink: ((String) -> Unit)? = null
        @Volatile var stateSink: ((State, String) -> Unit)? = null
        @Volatile var state = State.DISCONNECTED
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private var tunInterface: ParcelFileDescriptor? = null
    private val addrs = mutableListOf<Pair<String, Int>>()
    private val routes = mutableListOf<Pair<String, Int>>()
    private val dnsServers = mutableListOf<String>()
    private var redirectGateway = false
    private var established = false
    private var engineRunning = false
    private var userStopped = false
    private var restartPending = false

    private var pendingCredentials: Pair<String, String>? = null
    private var connectivity: ConnectivityManager? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var underlyingNetwork: Network? = null

    // ------------------------------------------------------------------
    // Entry points
    // ------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        // Registered exactly once, while no engine runs: a synchronous
        // ConnectivityManager call made WHILE the engine thread is inside
        // protect()/establish() can deadlock against the system's VPN
        // bring-up (main thread stuck in binder, observed as ANR).
        registerNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                disconnect()
                return START_NOT_STICKY
            }
            ACTION_CONNECT -> {
                val store = ProfileStore(this)
                val profile = intent.getStringExtra(EXTRA_PROFILE)
                val config = intent.getStringExtra(EXTRA_CONFIG)
                    ?: profile?.let { store.get(it) }
                if (config == null) {
                    log("uvpn: no profile/config to connect")
                    stopSelf()
                    return START_NOT_STICKY
                }
                profile?.let { store.lastUsed = it }
                val user = intent.getStringExtra(EXTRA_USERNAME)
                val pass = intent.getStringExtra(EXTRA_PASSWORD)
                pendingCredentials =
                    if (user != null && pass != null) user to pass else null
                startForeground(1, buildNotification("connecting"))
                connect(config)
                return START_STICKY
            }
            else -> {
                // System start: always-on VPN (or service restart).  Use
                // the last profile; nothing to do without one.
                val store = ProfileStore(this)
                val config = store.lastUsed?.let { store.get(it) }
                if (config == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForeground(1, buildNotification("connecting (always-on)"))
                connect(config)
                return START_STICKY
            }
        }
    }

    override fun onRevoke() {
        // another VPN took over, or the user disabled us in settings
        log("uvpn: VPN permission revoked")
        disconnect()
    }

    override fun onDestroy() {
        unregisterNetworkCallback()
        if (engineRunning) UvpnNative.stop()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Engine lifecycle
    // ------------------------------------------------------------------

    private fun connect(config: String) {
        userStopped = false
        restartPending = false
        startEngine(config)
    }

    private fun startEngine(config: String) {
        addrs.clear()
        routes.clear()
        dnsServers.clear()
        redirectGateway = false
        established = false
        UvpnNative.listener = this
        setState(State.CONNECTING, "handshaking")

        val confFile = File(filesDir, "uvpn.conf")
        // the engine needs a device name for its bookkeeping even though
        // the actual device is ours (VpnService) — default one in if the
        // profile has no dev directive
        val hasDev = config.lineSequence()
            .any { it.trim().let { l -> l == "dev" || l.startsWith("dev ") } }
        var text = if (hasDev) config else "dev tun0\n$config"
        // a bare auth-user-pass directive + credentials from the UI: turn
        // them into the inline block the engine understands
        pendingCredentials?.let { (user, pass) ->
            if (text.lineSequence().any { it.trim() == "auth-user-pass" })
                text += "\n<auth-user-pass>\n$user\n$pass\n</auth-user-pass>\n"
        }
        confFile.writeText(text)

        val rc = UvpnNative.start(confFile.absolutePath)
        if (rc != 0) {
            log("uvpn: native start failed: $rc")
            setState(State.DISCONNECTED, "start failed")
            stopSelf()
            return
        }
        engineRunning = true
    }

    private fun disconnect() {
        userStopped = true
        restartPending = false
        if (engineRunning) {
            setState(State.DISCONNECTED, "disconnecting")
            UvpnNative.stop()
        } else {
            finishService()
        }
    }

    /** Bounce the engine (network change): full clean stop — the peer
     *  gets the EXIT notify — then a fresh start on the new network. */
    private fun restartEngine(reason: String) {
        if (!engineRunning || restartPending) return
        log("uvpn: $reason — reconnecting")
        restartPending = true
        setState(State.RECONNECTING, reason)
        UvpnNative.stop()
    }

    override fun onStopped() {
        log("uvpn: engine stopped")
        engineRunning = false
        tunInterface?.close()
        tunInterface = null
        established = false

        if (restartPending && !userStopped) {
            restartPending = false
            handler.postDelayed({
                if (!userStopped)
                    startEngine(File(filesDir, "uvpn.conf").readText())
            }, 1000)
            return
        }
        UvpnNative.listener = null
        handler.post { finishService() }
    }

    private fun finishService() {
        setState(State.DISCONNECTED, "")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ------------------------------------------------------------------
    // UvpnNative.Listener (native engine thread)
    // ------------------------------------------------------------------

    override fun onLog(line: String) = log(line.trimEnd())

    override fun onSocketCreated(fd: Int) {
        if (!protect(fd))
            log("uvpn: WARNING: protect($fd) failed")
    }

    override fun onAddrAdd(addr: String, prefixLen: Int) {
        synchronized(addrs) { addrs.add(addr to prefixLen) }
    }

    override fun onRouteAdd(dst: String, prefixLen: Int) {
        synchronized(routes) { routes.add(dst to prefixLen) }
    }

    override fun onDnsAdd(addr: String) {
        synchronized(dnsServers) { dnsServers.add(addr) }
    }

    override fun onRedirectGateway() {
        redirectGateway = true
    }

    override fun onConfigured() {
        // One-shot from the engine: address(es), routes, DNS are all
        // reported — everything a Builder needs is known.
        if (established) return
        val addrSnap = synchronized(addrs) { addrs.toList() }
        val routeSnap = synchronized(routes) { routes.toList() }
        val dnsSnap = synchronized(dnsServers) { dnsServers.toList() }
        if (addrSnap.isEmpty()) {
            log("uvpn: configured without an address, ignoring")
            return
        }
        val builder = Builder().setSession("uvpn").setMtu(MTU)
        addrSnap.forEach { (a, plen) -> builder.addAddress(a, plen) }
        if (redirectGateway) {
            builder.addRoute("0.0.0.0", 0)
            if (addrSnap.any { it.first.contains(":") })
                builder.addRoute("::", 0)
        }
        routeSnap.forEach { (d, plen) -> builder.addRoute(d, plen) }
        dnsSnap.forEach { builder.addDnsServer(it) }
        underlyingNetwork?.let { builder.setUnderlyingNetworks(arrayOf(it)) }
        try {
            val pfd = builder.establish() ?: run {
                log("uvpn: establish() returned null (revoked?)")
                return
            }
            tunInterface = pfd
            val rc = UvpnNative.attachTunFd(pfd.detachFd())
            if (rc == 0) {
                established = true
                val al = addrSnap.joinToString(" ") { "${it.first}/${it.second}" }
                val rl = (if (redirectGateway) listOf("default") else emptyList()) +
                    routeSnap.map { "${it.first}/${it.second}" }
                log("uvpn: tun established and attached ($al, routes ${rl.joinToString(" ")}" +
                    (if (dnsSnap.isNotEmpty()) ", dns ${dnsSnap.joinToString(" ")}" else "") + ")")
                setState(State.CONNECTED, al)
            } else {
                log("uvpn: attachTunFd failed: $rc")
            }
        } catch (e: Exception) {
            log("uvpn: establish failed: $e")
        }
    }

    // ------------------------------------------------------------------
    // Network change -> engine bounce
    // ------------------------------------------------------------------

    private fun registerNetworkCallback() {
        if (netCallback != null) return
        connectivity = getSystemService(ConnectivityManager::class.java)
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val prev = underlyingNetwork
                underlyingNetwork = network
                if (!engineRunning || network == prev) return
                if (state == State.CONNECTED && prev != null) {
                    handler.post { restartEngine("network changed") }
                } else if (state == State.CONNECTING && prev == null) {
                    // Possibly the engine's sockets were created (and
                    // protected) before any usable network existed — then
                    // they are bound to nothing and every send fails.  But
                    // this branch also fires for the callback's initial
                    // (sticky) report moments after a normal start, so
                    // give the in-flight handshake a moment: restart only
                    // if still not connected.
                    handler.postDelayed({
                        if (state == State.CONNECTING && engineRunning)
                            restartEngine("network became available")
                    }, 3000)
                }
            }

            override fun onLost(network: Network) {
                if (network == underlyingNetwork) underlyingNetwork = null
            }
        }
        connectivity?.registerNetworkCallback(req, cb)
        netCallback = cb
    }

    private fun unregisterNetworkCallback() {
        netCallback?.let { connectivity?.unregisterNetworkCallback(it) }
        netCallback = null
    }

    // ------------------------------------------------------------------
    // Plumbing
    // ------------------------------------------------------------------

    private fun setState(s: State, detail: String) {
        state = s
        stateSink?.invoke(s, detail)
        if (s != State.DISCONNECTED) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(1, buildNotification(
                when (s) {
                    State.CONNECTED -> "connected: $detail"
                    State.RECONNECTING -> "reconnecting ($detail)"
                    else -> "connecting"
                }))
        }
    }

    private fun log(line: String) {
        Log.i(TAG, line)
        logSink?.invoke(line)
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "uvpn", NotificationManager.IMPORTANCE_LOW)
        )
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val disconnect = PendingIntent.getService(
            this, 1,
            Intent(this, UvpnVpnService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("uvpn")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(openApp)
            .addAction(Notification.Action.Builder(null, "Disconnect", disconnect).build())
            .setOngoing(true)
            .build()
    }
}
