// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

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
import android.system.OsConstants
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
        const val ACTION_CONNECT = "io.uvpn.android.CONNECT"
        const val ACTION_ADD = "io.uvpn.android.ADD" // add a server to the live session
        const val ACTION_REMOVE = "io.uvpn.android.REMOVE" // drop one server from it
        const val ACTION_DISCONNECT = "io.uvpn.android.DISCONNECT"
        const val EXTRA_CONFIG = "config"        // raw profile text
        const val EXTRA_PROFILE = "profile"      // name in the ProfileStore
        const val EXTRA_USERNAME = "username"    // auth-user-pass (bare directive)
        const val EXTRA_PASSWORD = "password"
        private const val TAG = "UvpnService"
        private const val CHANNEL = "uvpn"
        private const val MTU = 1416 // mirrors the native data plane
        private const val MAX_SERVERS = 16 // uvpn MAX_REMOTES
    }

    private val handler = Handler(Looper.getMainLooper())
    private var tunInterface: ParcelFileDescriptor? = null
    // The tun's single address per family, as the engine reports it at
    // startup: the profile's static (mesh) address, else a placeholder.  The
    // native data plane source-NATs each server's traffic from it to that
    // server's own address, so servers stay independent of each other and of
    // the mesh, and any one can be removed live.
    @Volatile private var tunAddr4: String? = null
    @Volatile private var tunAddr6: String? = null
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
    private var connectedSinceMs = 0L
    private var trafficSeen = false
    private var currentConfig: String? = null // config the running engine uses
    private var pendingConfig: String? = null  // config to (re)start on next stop

    // Multi-server: the profiles joined into the live session, the global
    // credentials it uses (if any), the per-connection cred files written for
    // the merged config, and the last tun config we established (to avoid
    // re-establishing on every per-session onConfigured re-fire).
    private val active = mutableListOf<ConfigMerge.ActiveProfile>()
    private var sessionCreds: Pair<String, String>? = null
    private var credFiles: List<File> = emptyList()
    private var lastEstablishedKey: String? = null
    // What each connected server pushed, keyed by its label, in join order.
    private val serverInfo = LinkedHashMap<String, UvpnState.ServerInfo>()

    // per peer: the counters and time of its previous report, for its rates
    private data class PeerSample(val rx: Long, val tx: Long, val atMs: Long)
    private val peerPrev = HashMap<String, PeerSample>()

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
        // A previous process may have been killed mid-session, leaving the
        // engine config (typed credentials) and per-connection key files
        // behind.  Sweep them unless an engine from an earlier service
        // instance in this process is still running (it re-reads them on
        // reload/reconnect; its own onStopped cleans up).
        if (UvpnNative.listener == null) deleteEngineFiles()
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
                if ((user != null && !ConfigMerge.credentialSafe(user)) ||
                    (pass != null && !ConfigMerge.credentialSafe(pass))) {
                    log("uvpn: refusing credentials containing line breaks")
                    if (!engineRunning) {
                        // started via startForegroundService: go foreground
                        // before stopping, or the system faults the app
                        startForeground(1, buildNotification(getString(R.string.notif_disconnected)))
                        finishService()
                    }
                    return START_NOT_STICKY
                }
                pendingCredentials =
                    if (user != null && pass != null) user to pass else null
                // Fresh session: this profile is the sole active server (added
                // servers append to this list); its creds become the session's.
                active.clear()
                active.add(ConfigMerge.ActiveProfile(profileName ?: "profile", config))
                sessionCreds = pendingCredentials
                startForeground(1, buildNotification(getString(R.string.connecting_ellipsis)))
                connect(config)
                return START_STICKY
            }
            ACTION_ADD -> {
                val name = intent.getStringExtra(EXTRA_PROFILE)
                if (name != null) addProfile(name)
                return START_STICKY
            }
            ACTION_REMOVE -> {
                val name = intent.getStringExtra(EXTRA_PROFILE)
                if (name != null) removeProfile(name)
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
                active.clear()
                active.add(ConfigMerge.ActiveProfile(profileName ?: "profile", config))
                sessionCreds = null
                startForeground(1, buildNotification(getString(R.string.notif_connecting_always_on)))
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

    private fun startEngine(config: String) {
        currentConfig = config
        addrs.clear(); routes.clear(); dnsServers.clear()
        redirectGw4 = false; redirectGw6 = false
        established = false
        lastEstablishedKey = null
        serverInfo.clear()
        connectedSinceMs = 0L
        trafficSeen = false
        lastRxBytes = 0; lastTxBytes = 0; lastStatsAt = 0
        peerPrev.clear()
        UvpnState.resetTraffic()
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
            if (!ConfigMerge.credentialSafe(user) || !ConfigMerge.credentialSafe(pass))
                log("uvpn: not injecting credentials containing line breaks")
            else if (text.lineSequence().any { it.trim() == "auth-user-pass" })
                text += "\n<auth-user-pass>\n$user\n$pass\n</auth-user-pass>\n"
        }
        // Per-profile options (route-all-traffic) -> redirect-gateway directive,
        // unless the profile text already carries one.
        profileName?.let { name ->
            val dirs = ProfileStore(this).options(name).toDirectives()
            if (dirs.isNotEmpty() && !hasRedirectGateway(text))
                text += "\n$dirs"
        }
        writeEngineConfig(text)

        val rc = UvpnNative.start(confFile.absolutePath)
        if (rc != 0) {
            log("uvpn: native start failed: $rc")
            setState(State.DISCONNECTED, "start failed")
            stopSelf()
            return
        }
        engineRunning = true
        postActive()
    }

    private fun postActive() {
        UvpnState.activeProfiles.postValue(active.map { it.name })
    }

    /**
     * Add a profile's server to the RUNNING session without disconnecting:
     * validate it can be merged, append it, rewrite uvpn.conf as a merged
     * multi-`<connection>` config, and reload.  The running servers keep
     * their sessions (apply_reload matches them by host:port); the new one
     * connects.  Rejected (with a user message) when it cannot be merged.
     */
    private fun addProfile(name: String) {
        val cfg = ProfileStore(this).get(name) ?: run {
            UvpnState.transientMessage.postValue(getString(R.string.profile_not_found)); return
        }
        if (!engineRunning) { // nothing running: a plain connect
            active.clear()
            active.add(ConfigMerge.ActiveProfile(name, cfg))
            sessionCreds = null
            profileName = name
            startForeground(1, buildNotification(getString(R.string.connecting_ellipsis)))
            connect(cfg)
            return
        }
        val label = ConfigMerge.remoteLabel(cfg)
        if (active.any { ConfigMerge.remoteLabel(it.config) == label }) {
            UvpnState.transientMessage.postValue(getString(R.string.server_already_connected, label))
            return
        }
        if (active.size >= MAX_SERVERS) {
            UvpnState.transientMessage.postValue(getString(R.string.too_many_servers))
            return
        }
        try {
            active.forEach { ConfigMerge.checkMergeable(it.config) }
            ConfigMerge.checkMergeable(cfg)
        } catch (e: ConfigMerge.RejectException) {
            UvpnState.transientMessage.postValue(
                getString(R.string.cannot_add_profile, name, getString(e.reason)))
            return
        }

        active.add(ConfigMerge.ActiveProfile(name, cfg))
        val merged = ConfigMerge.buildMergedConfig(
            active, filesDir, sessionCreds, mergedRedirectDirectives())
        credFiles = merged.credFiles
        currentConfig = writeEngineConfig(merged.config)
        log("uvpn: adding server $label to the session")
        UvpnNative.reload()
        postActive()
    }

    /** Session-global redirect-gateway for a merged session: OR the active
     *  profiles' route-all options (the tun is shared).  Suppressed if any
     *  active profile config already carries a redirect-gateway of its own. */
    private fun mergedRedirectDirectives(): String {
        if (active.any { hasRedirectGateway(it.config) }) return ""
        val store = ProfileStore(this)
        var v4 = false
        var v6 = false
        active.forEach {
            val o = store.options(it.name)
            v4 = v4 || o.redirectV4
            v6 = v6 || o.redirectV6
        }
        return ProfileOptions(v4, v6).toDirectives()
    }

    /**
     * Write @text as the engine's uvpn.conf, minus the directives that are
     * unsafe in the embedded engine (`tun-fd`, `config`; each dropped one is
     * logged).  Returns the text actually written.
     */
    private fun writeEngineConfig(text: String): String {
        val safe = ConfigMerge.dropUnsafeDirectives(text) {
            log("uvpn: ignoring '$it' directive from the profile (not allowed in the app)")
        }
        File(filesDir, "uvpn.conf").writeText(safe)
        return safe
    }

    /**
     * Delete the engine's on-disk inputs: uvpn.conf (may hold the typed
     * auth-user-pass credentials) and every per-connection credential file
     * (conn-*).  The engine re-reads them on reload and reconnect, so only
     * call this when no engine is running.
     */
    private fun deleteEngineFiles() {
        runCatching { File(filesDir, "uvpn.conf").delete() }
        filesDir.listFiles { f -> f.name.startsWith("conn-") }
            ?.forEach { runCatching { it.delete() } }
        credFiles = emptyList()
    }

    /**
     * Drop one profile's server from the running session without disturbing the
     * others: rewrite uvpn.conf without it and reload (the engine tears that
     * remote down, re-fires configured, and the tun re-establishes shrunk).
     * Removing the last server ends the whole session.
     */
    private fun removeProfile(name: String) {
        if (!engineRunning) return
        val idx = active.indexOfFirst { it.name == name }
        if (idx < 0) {
            UvpnState.transientMessage.postValue(getString(R.string.not_in_session, name))
            return
        }
        if (active.size <= 1) { // the last server: tear the whole thing down
            disconnect()
            return
        }
        val gone = active.removeAt(idx)
        val label = ConfigMerge.remoteLabel(gone.config)
        // Forget the gone server's reported info + DNS (no native dns_del).  Its
        // serverInfo is keyed by the native "host:port" label, which may carry a
        // port the profile omitted, so find it by profile name.  postActive()
        // below republishes the shrunk active set.
        val goneKey = serverInfo.entries.firstOrNull { it.value.profile == name }?.key
        val goneDns = goneKey?.let { serverInfo[it]?.dns }.orEmpty()
        synchronized(dnsServers) { dnsServers.removeAll(goneDns.toSet()) }
        goneKey?.let { serverInfo.remove(it) }

        val merged = ConfigMerge.buildMergedConfig(
            active, filesDir, sessionCreds, mergedRedirectDirectives())
        val stale = credFiles - merged.credFiles.toSet()
        stale.forEach { runCatching { it.delete() } }
        credFiles = merged.credFiles
        currentConfig = writeEngineConfig(merged.config)
        log("uvpn: removing server $label from the session")
        UvpnNative.reload()
        postActive()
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
        // Full stop: the session is gone; drop its config (credentials) and
        // per-connection cred files.
        deleteEngineFiles()
        active.clear()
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

    override fun onTunAddress(v4: String, v6: String) {
        tunAddr4 = v4
        tunAddr6 = v6
    }

    override fun onAddrAdd(addr: String, prefixLen: Int) {
        synchronized(addrs) { addrs.add(addr to prefixLen) }
    }

    override fun onRouteAdd(dst: String, prefixLen: Int) {
        synchronized(routes) { routes.add(dst to prefixLen) }
    }

    // Removal (a server dropped via reload): the engine tears the gone
    // session down and emits del callbacks; shrink the union so the following
    // re-established tun no longer carries the removed server.
    override fun onAddrDel(addr: String, prefixLen: Int) {
        synchronized(addrs) { addrs.remove(addr to prefixLen) }
    }

    override fun onRouteDel(dst: String, prefixLen: Int) {
        synchronized(routes) { routes.remove(dst to prefixLen) }
    }

    override fun onDnsAdd(addr: String) {
        synchronized(dnsServers) { dnsServers.add(addr) }
    }

    override fun onRedirectGateway(ipv4: Boolean, ipv6: Boolean) {
        redirectGw4 = ipv4
        redirectGw6 = ipv6
    }

    override fun onAuthPending(peer: String, extra: String, timeoutSecs: Int) {
        // Surface the off-band auth request to the UI, which opens a browser
        // (WEB_AUTH/OPEN_URL) or prompts for a code (CR_TEXT -> crResponse).
        // Log only the kind: the payload is a one-time sign-in URL / challenge.
        val kind = extra.substringBefore(':').takeIf {
            it == "WEB_AUTH" || it == "OPEN_URL" || it == "CR_TEXT"
        } ?: "unknown"
        log("uvpn: off-band authentication required ($kind, ${timeoutSecs}s)")
        UvpnState.authPending.postValue(UvpnState.AuthPending(extra, timeoutSecs))
    }

    override fun onServerInfo(server: String, addr: String, routes: String, dns: String) {
        fun toks(s: String) = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        // Keyed by the server label, as the peer reports are.
        serverInfo[server] = UvpnState.ServerInfo(
            server, profileForServer(server), toks(addr), toks(routes), toks(dns))
    }

    /** The active profile whose remote is @server, or @server itself when none
     *  matches.  The native label is always "host:port" (IPv6 bracketed), while
     *  a profile's remoteLabel may omit the port ("remote host" -> "host"), so
     *  match on host first and only require the port when both carry one. */
    private fun profileForServer(server: String): String {
        val (sh, sp) = splitHostPort(server)
        val labels = active.map { it to splitHostPort(ConfigMerge.remoteLabel(it.config) ?: "") }
            .filter { (_, l) -> l.first.isNotEmpty() && l.first.equals(sh, ignoreCase = true) }
        // an exact host:port first, so "host" and "host 443" stay apart
        return (labels.firstOrNull { (_, l) -> l.second == sp }
            ?: labels.firstOrNull { (_, l) -> l.second == null || sp == null })
            ?.first?.name ?: server
    }

    /** Split "host", "host:port" or "[v6]:port" into (host, port?). */
    private fun splitHostPort(s: String): Pair<String, String?> = when {
        s.startsWith("[") ->
            s.substringAfter("[").substringBefore("]") to
                s.substringAfter("]:", "").ifEmpty { null }
        s.count { it == ':' } == 1 ->
            s.substringBefore(":") to s.substringAfter(":").ifEmpty { null }
        else -> s to null // bare host or bare IPv6 literal (no port)
    }

    override fun onConfigured() {
        // Fired once PER SESSION by the engine.  With several servers joined,
        // it fires again as each new server reports its address/routes, so we
        // (re-)establish the tun with the UNION whenever that set GROWS.
        //
        // IMPORTANT: this runs on the uvpn poll thread — the SAME thread that
        // reads/writes the tun fd and runs apply_reload — so the fd swap below
        // cannot race tun I/O.  It MUST stay on this thread.
        val addrSnap = synchronized(addrs) { addrs.toList() }
        val routeSnap = synchronized(routes) { routes.toList() }
        val dnsSnap = synchronized(dnsServers) { dnsServers.toList() }
        if (addrSnap.isEmpty()) {
            log("uvpn: configured without an address, ignoring")
            return
        }
        // Re-establish only when the tun config actually changed (a new
        // server grew the union); ignore per-session re-fires (renegotiation).
        val key = (addrSnap.map { "a${it.first}/${it.second}" }.sorted() +
                   routeSnap.map { "r${it.first}/${it.second}" }.sorted() +
                   dnsSnap.map { "d$it" }.sorted() +
                   listOf("g4=$redirectGw4", "g6=$redirectGw6")).joinToString("|")
        if (key == lastEstablishedKey) return

        // Everything below comes from the server(s): validate each entry
        // (IP literal only, prefix within the family's range, host bits
        // masked) and skip-and-log a bad one rather than letting the Builder
        // throw and fail the whole establish.
        fun valid(kind: String, a: String, plen: Int): java.net.InetAddress? {
            val ip = IpLiteral.parse(a)
            if (ip == null || plen < 0 || plen > IpLiteral.maxPrefix(ip)) {
                log("uvpn: ignoring invalid pushed $kind '$a/$plen'")
                return null
            }
            return ip
        }
        val addrIps = addrSnap.mapNotNull { (a, plen) ->
            valid("address", a, plen)?.let { it to plen }
        }
        val dnsIps = dnsSnap.mapNotNull { d ->
            IpLiteral.parse(d) ?: run { log("uvpn: ignoring invalid pushed DNS server '$d'"); null }
        }
        if (addrIps.isEmpty()) {
            log("uvpn: configured without a valid address, ignoring")
            return
        }

        val builder = Builder().setSession("uvpn").setMtu(MTU)
        val routeLabels = mutableListOf<String>()
        // Add a route (host bits masked) unless already present; a route the
        // Builder still rejects is logged and skipped.
        fun route(kind: String, ip: java.net.InetAddress, plen: Int) {
            val net = IpLiteral.masked(ip, plen)
            val label = "${net.hostAddress}/$plen"
            if (label in routeLabels) return
            try {
                builder.addRoute(net, plen)
                routeLabels.add(label)
            } catch (e: Exception) {
                log("uvpn: could not add $kind route $label: $e")
            }
        }
        val haveV4 = addrIps.any { it.first.address.size == 4 }
        val haveV6 = addrIps.any { it.first.address.size == 16 }
        // The VpnService device cannot set a per-route source, so it carries
        // ONE address per family, the engine's (the static mesh address, else
        // a placeholder), and every other reported address is routed into it:
        // the data plane source-NATs a server's traffic from the tun's address
        // to that server's own (dco_peer_set_snat).  The tun's address itself
        // is never routed.
        val tun4 = tunAddr4?.let { IpLiteral.parse(it) }
        val tun6 = tunAddr6?.let { IpLiteral.parse(it) }
        if (haveV4 && tun4 == null || haveV6 && tun6 == null) {
            log("uvpn: configured before the tun address was reported, ignoring")
            return
        }
        if (haveV4) builder.addAddress(tun4!!, 32)
        if (haveV6) builder.addAddress(tun6!!, 128)
        addrIps.filter { (ip, plen) -> !(plen == IpLiteral.maxPrefix(ip) && (ip == tun4 || ip == tun6)) }
            .forEach { (ip, plen) -> route("server subnet", ip, plen) }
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
        // Android blocks IPv6 when the tun has no IPv6 address.  On an IPv4
        // split tunnel let IPv6 use the underlying network instead; when any
        // server asked for a default route (redirect-gateway in either family,
        // even one it gave no address for, or the default as plain routes)
        // keep it blocked, so it cannot leak around the tunnel.  Routes and
        // resolvers of a family without an address are unusable and would
        // lift the block, so they are skipped.
        val fullTunnel = redirectGw4 || redirectGw6 || serverInfo.values.any {
            "0.0.0.0/0" in it.routes || "::/0" in it.routes ||
                ("0.0.0.0/1" in it.routes && "128.0.0.0/1" in it.routes)
        }
        val bypassV6 = haveV4 && !haveV6 && !fullTunnel
        if (bypassV6) builder.allowFamily(OsConstants.AF_INET6)
        fun usable(kind: String, ip: java.net.InetAddress): Boolean {
            val have = if (ip.address.size == 16) haveV6 else haveV4
            if (!have) log("uvpn: skipping $kind ${ip.hostAddress}: no address in its family")
            return have
        }
        routeSnap.forEach { (d, plen) ->
            valid("route", d, plen)?.takeIf { usable("route", it) }
                ?.let { route("pushed", it, plen) }
        }
        val dnsAdded = mutableListOf<String>()
        dnsIps.filter { usable("DNS server", it) }.forEach {
            try {
                builder.addDnsServer(it)
                dnsAdded.add(it.hostAddress!!)
            } catch (e: Exception) {
                log("uvpn: could not add DNS server ${it.hostAddress}: $e")
            }
        }
        // Android only uses a VPN DNS server reachable THROUGH the VPN, so
        // route each pushed resolver into the tunnel (a host route) —
        // unless that family's default is already redirected.  Only for a
        // family we have an address in, skipping duplicates.
        dnsIps.forEach { dns ->
            val v6 = dns.address.size == 16
            if ((v6 && (!haveV6 || redirect6)) || (!v6 && (!haveV4 || redirect4)))
                return@forEach
            route("DNS", dns, IpLiteral.maxPrefix(dns))
        }
        underlyingNetwork?.let { builder.setUnderlyingNetworks(arrayOf(it)) }
        try {
            // Re-establishing supersedes the previous tun with the union.  Do
            // establish() -> attachTunFd back-to-back (nothing between) so the
            // window where udco still holds the old fd is minimal; udco closes
            // the old fd inside attachTunFd, and the peers (keyed by
            // socket+peer-id, not the tun fd) survive the swap.
            val pfd = builder.establish() ?: run {
                log("uvpn: establish() returned null (revoked?)")
                return
            }
            val rc = UvpnNative.attachTunFd(pfd.detachFd())
            if (rc != 0) {
                log("uvpn: attachTunFd failed: $rc")
                pfd.close() // not handed to udco; keep the old interface
                return
            }
            val old = tunInterface
            tunInterface = pfd // already detached; its close() is a no-op
            lastEstablishedKey = key
            old?.close()
            val firstTime = !established
            established = true
            if (connectedSinceMs == 0L) connectedSinceMs = System.currentTimeMillis()
            val al = addrIps.map { "${it.first.hostAddress}/${it.second}" }
            log("uvpn: tun ${if (firstTime) "established" else "re-established"} and attached (" +
                "${al.joinToString(" ")}, routes ${routeLabels.joinToString(" ")}" +
                (if (dnsAdded.isNotEmpty()) ", dns ${dnsAdded.joinToString(" ")}" else "") +
                (if (bypassV6) ", IPv6 outside the VPN" else "") + ")")
            UvpnState.info.postValue(
                UvpnState.ConnInfo(al, routeLabels, dnsAdded,
                                   remotes(currentConfig.orEmpty()), connectedSinceMs)
            )
            setState(State.CONNECTED, al.joinToString(" "))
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
        UvpnState.pushStats(
            UvpnState.Stats(rxBytes, txBytes, rxPkts, txPkts,
                            rxRate.coerceAtLeast(0), txRate.coerceAtLeast(0)),
            nowMs
        )
        if (!trafficSeen && (rxBytes > 0 || txBytes > 0)) {
            trafficSeen = true
            log("uvpn: traffic flowing rx=$rxBytes tx=$txBytes")
        }
    }

    override fun onPeerStatus(peers: List<PeerStatus>) {
        val nowMs = SystemClock.elapsedRealtime()
        val out = peers.map { p ->
            // the name may change once up (raw-key peers); the remote does not
            val key = p.remote.ifEmpty { p.name }
            var rxRate = 0L
            var txRate = 0L
            val prev = peerPrev[key]
            // counters restart on a reconnect: no rate across that
            if (p.state == PeerStatus.State.UP && prev != null && nowMs > prev.atMs &&
                p.rxBytes >= prev.rx && p.txBytes >= prev.tx) {
                rxRate = (p.rxBytes - prev.rx) * 1000 / (nowMs - prev.atMs)
                txRate = (p.txBytes - prev.tx) * 1000 / (nowMs - prev.atMs)
            }
            if (p.state == PeerStatus.State.UP) peerPrev[key] = PeerSample(p.rxBytes, p.txBytes, nowMs)
            else peerPrev.remove(key)
            // what it pushed, while up: a reconnect may push something else
            val info = if (p.state == PeerStatus.State.UP)
                serverInfo[p.name] ?: serverInfo[p.remote] else null
            UvpnState.Peer(key, p, profileForServer(key), rxRate, txRate, info)
        }
        UvpnState.peers.postValue(out)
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
                if (detail.isNotEmpty()) getString(R.string.notif_connected_detail, detail)
                else getString(R.string.status_connected)
            State.RECONNECTING -> getString(R.string.notif_reconnecting, detail)
            else -> getString(R.string.connecting_ellipsis)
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
            NotificationChannel(CHANNEL, getString(R.string.app_name),
                NotificationManager.IMPORTANCE_LOW)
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
            .setContentTitle(profileName ?: getString(R.string.app_name))
            .setColor(getColor(R.color.accent))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_uvpn)
            .setContentIntent(openApp)
            .addAction(Notification.Action.Builder(
                null, getString(R.string.disconnect), disconnect).build())
            .setOngoing(true)
            .build()
    }
}
