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
import android.os.SystemClock
import android.util.Log
import java.io.File

/**
 * The VpnService side of uvpn's embedding contract (see ../uvpn's
 * platform.h):
 *
 *  - the native engine starts in managed-tun mode without a tun fd
 *  - every transport socket it binds is protect()ed (onSocketCreated)
 *  - address(es), routes and DNS arrive as callbacks; the one-shot
 *    onConfigured signals everything is known: Builder -> establish() ->
 *    the detached fd is attached to the RUNNING engine
 *  - disconnect = ask the engine to exit cleanly (the peer gets the
 *    OpenVPN EXIT notify)
 *
 * All UI-facing state (connection state, traffic counters, connection
 * info, log) is published through [UvpnState]; the service holds only the
 * authoritative copy it needs for its own logic.  Also: reconnect on
 * network change, and always-on VPN (a system start connects the last
 * profile).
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
    }

    private val handler = Handler(Looper.getMainLooper())
    private var tunInterface: ParcelFileDescriptor? = null
    private val addrs = mutableListOf<Pair<String, Int>>()
    private val routes = mutableListOf<Pair<String, Int>>()
    private val dnsServers = mutableListOf<String>()
    private var redirectGw4 = false
    private var redirectGw6 = false
    private var established = false
    private var engineRunning = false
    private var userStopped = false
    private var restartPending = false

    private var currentState = State.DISCONNECTED
    private var profileName: String? = null // for the notification title
    private var remote: String? = null
    private var connectedSinceMs = 0L
    private var trafficSeen = false
    private var currentConfig: String? = null // config the running engine uses
    private var pendingConfig: String? = null  // config to (re)start on next stop

    // stats: convert the engine's cumulative counters into rates
    private var lastRxBytes = 0L
    private var lastTxBytes = 0L
    private var lastStatsAt = 0L

    private var pendingCredentials: Pair<String, String>? = null
    private var connectivity: ConnectivityManager? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var underlyingNetwork: Network? = null

    // ------------------------------------------------------------------
    // Entry points
    // ------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        // Registered once, while no engine runs: a synchronous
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
                profile?.let {
                    store.lastUsed = it
                    UvpnState.selectedProfile.postValue(it)
                }
                profileName = profile ?: UvpnState.selectedProfile.value
                val user = intent.getStringExtra(EXTRA_USERNAME)
                val pass = intent.getStringExtra(EXTRA_PASSWORD)
                pendingCredentials =
                    if (user != null && pass != null) user to pass else null
                startForeground(1, buildNotification("Connecting…"))
                connect(config)
                return START_STICKY
            }
            else -> {
                // System start: always-on VPN (or service restart).
                val store = ProfileStore(this)
                val config = store.lastUsed?.let { store.get(it) }
                if (config == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                profileName = store.lastUsed
                startForeground(1, buildNotification("Connecting… (always-on)"))
                connect(config)
                return START_STICKY
            }
        }
    }

    override fun onRevoke() {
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
        if (engineRunning) {
            // Already connected (e.g. a re-tap, or switching profiles):
            // restart cleanly instead of starting a second engine — a
            // second UvpnNative.start() would fail (EBUSY) and tear the
            // working tunnel down.
            pendingConfig = config
            restartPending = true
            setState(State.RECONNECTING, "switching profile")
            UvpnNative.stop()
        } else {
            startEngine(config)
        }
    }

    /** First `remote HOST [PORT]` directive, for the info card. */
    private fun parseRemote(config: String): String? {
        for (raw in config.lineSequence()) {
            val l = raw.trim()
            if (l.startsWith("remote ")) {
                val parts = l.split(Regex("\\s+"))
                if (parts.size >= 2)
                    return parts[1] + (if (parts.size >= 3) ":${parts[2]}" else "")
            }
        }
        return null
    }

    private fun startEngine(config: String) {
        currentConfig = config
        remote = parseRemote(config)
        addrs.clear(); routes.clear(); dnsServers.clear()
        redirectGw4 = false; redirectGw6 = false
        established = false
        trafficSeen = false
        lastRxBytes = 0; lastTxBytes = 0; lastStatsAt = 0
        UvpnNative.listener = this
        setState(State.CONNECTING, "handshaking")

        val confFile = File(filesDir, "uvpn.conf")
        // the engine needs a device name even though the actual device is
        // ours (VpnService) — default one in if the profile has none
        val hasDev = config.lineSequence()
            .any { it.trim().let { l -> l == "dev" || l.startsWith("dev ") } }
        var text = if (hasDev) config else "dev tun0\n$config"
        // bare auth-user-pass + credentials from the UI -> inline block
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

    /** Bounce the engine (network change): clean stop (peer gets EXIT),
     *  then a fresh start on the new network. */
    private fun restartEngine(reason: String) {
        if (!engineRunning || restartPending) return
        log("uvpn: $reason — reconnecting")
        pendingConfig = currentConfig // same profile, fresh handshake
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
            val cfg = pendingConfig ?: currentConfig
            pendingConfig = null
            handler.postDelayed({
                if (!userStopped && cfg != null) startEngine(cfg)
            }, 1000)
            return
        }
        UvpnNative.listener = null
        handler.post { finishService() }
    }

    private fun finishService() {
        setState(State.DISCONNECTED, "")
        stopForeground(STOP_FOREGROUND_REMOVE)
        // the notification was last updated via NotificationManager.notify
        // (to refresh state), which stopForeground does not always clear on
        // every OEM — cancel it explicitly
        getSystemService(NotificationManager::class.java).cancel(1)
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

    override fun onRedirectGateway(ipv4: Boolean, ipv6: Boolean) {
        redirectGw4 = ipv4
        redirectGw6 = ipv6
    }

    override fun onConfigured() {
        // One-shot from the engine: everything a Builder needs is known.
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
        val haveV4 = addrSnap.any { !it.first.contains(":") }
        val haveV6 = addrSnap.any { it.first.contains(":") }
        val routeLabels = mutableListOf<String>()
        // redirect-gateway: default route per requested family (server may
        // push e.g. "!ipv4 ipv6"), gated on having that family's address
        val redirect4 = redirectGw4 && haveV4
        val redirect6 = redirectGw6 && haveV6
        if (redirect4) {
            builder.addRoute("0.0.0.0", 0); routeLabels.add("0.0.0.0/0")
        }
        if (redirect6) {
            builder.addRoute("::", 0); routeLabels.add("::/0")
        }
        routeSnap.forEach { (d, plen) ->
            builder.addRoute(d, plen); routeLabels.add("$d/$plen")
        }
        dnsSnap.forEach { builder.addDnsServer(it) }
        // Android only uses a VPN DNS server reachable THROUGH the VPN, so
        // route each pushed resolver into the tunnel (a host route) —
        // unless that family's default is already redirected.  Only for a
        // family we have an address in, skipping duplicates.
        dnsSnap.forEach { dns ->
            val v6 = dns.contains(":")
            if ((v6 && (!haveV6 || redirect6)) || (!v6 && (!haveV4 || redirect4)))
                return@forEach
            val label = "$dns/${if (v6) 128 else 32}"
            if (label !in routeLabels) {
                try {
                    builder.addRoute(dns, if (v6) 128 else 32)
                    routeLabels.add(label)
                } catch (e: Exception) {
                    log("uvpn: could not route DNS $dns: $e")
                }
            }
        }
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
                connectedSinceMs = System.currentTimeMillis()
                val al = addrSnap.map { "${it.first}/${it.second}" }
                log("uvpn: tun established and attached (${al.joinToString(" ")}" +
                    ", routes ${routeLabels.joinToString(" ")}" +
                    (if (dnsSnap.isNotEmpty()) ", dns ${dnsSnap.joinToString(" ")}" else "") + ")")
                UvpnState.info.postValue(
                    UvpnState.ConnInfo(al, routeLabels, dnsSnap, remote, connectedSinceMs)
                )
                setState(State.CONNECTED, al.joinToString(" "))
            } else {
                log("uvpn: attachTunFd failed: $rc")
            }
        } catch (e: Exception) {
            log("uvpn: establish failed: $e")
        }
    }

    override fun onStats(rxBytes: Long, txBytes: Long, rxPkts: Long, txPkts: Long) {
        val nowMs = SystemClock.elapsedRealtime()
        var rxRate = 0L
        var txRate = 0L
        if (lastStatsAt != 0L) {
            val dtMs = nowMs - lastStatsAt
            if (dtMs > 0) {
                rxRate = (rxBytes - lastRxBytes) * 1000 / dtMs
                txRate = (txBytes - lastTxBytes) * 1000 / dtMs
            }
        }
        lastRxBytes = rxBytes; lastTxBytes = txBytes; lastStatsAt = nowMs
        UvpnState.stats.postValue(
            UvpnState.Stats(rxBytes, txBytes, rxPkts, txPkts,
                            rxRate.coerceAtLeast(0), txRate.coerceAtLeast(0))
        )
        if (!trafficSeen && (rxBytes > 0 || txBytes > 0)) {
            trafficSeen = true
            log("uvpn: traffic flowing rx=$rxBytes tx=$txBytes")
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
                if (currentState == State.CONNECTED && prev != null) {
                    handler.post { restartEngine("network changed") }
                } else if (currentState == State.CONNECTING && prev == null) {
                    // The sockets may have been created before any usable
                    // network existed (bound to nothing).  But this also
                    // fires for the initial sticky report after a normal
                    // start, so only restart if still not connected.
                    handler.postDelayed({
                        if (currentState == State.CONNECTING && engineRunning)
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
        currentState = s
        UvpnState.setState(s, detail)
        if (s == State.DISCONNECTED) return
        val text = when (s) {
            State.CONNECTED ->
                if (detail.isNotEmpty()) "Connected · $detail" else "Connected"
            State.RECONNECTING -> "Reconnecting ($detail)"
            else -> "Connecting…"
        }
        // Update the foreground-service notification by re-calling
        // startForeground (the documented way) rather than
        // NotificationManager.notify — mixing the two leaves a stray copy
        // that stopForeground can't clear.  Marshal to the main thread:
        // CONNECTED arrives on the native engine thread.
        handler.post {
            if (currentState != State.DISCONNECTED)
                startForeground(1, buildNotification(text))
        }
    }

    private fun log(line: String) {
        Log.i(TAG, line)
        UvpnState.appendLog(line)
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "uvpn", NotificationManager.IMPORTANCE_LOW)
        )
        // tap the notification -> bring MainActivity (the existing task,
        // singleTask) to the foreground
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE
        )
        val disconnect = PendingIntent.getService(
            this, 1,
            Intent(this, UvpnVpnService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(profileName ?: "uvpn")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(openApp)
            .addAction(Notification.Action.Builder(null, "Disconnect", disconnect).build())
            .setOngoing(true)
            .build()
    }
}
