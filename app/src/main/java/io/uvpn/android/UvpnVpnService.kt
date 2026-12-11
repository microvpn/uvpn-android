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
 *  - the tun address, address(es), routes and DNS arrive as callbacks;
 *    onConfigured signals everything is known (again on each change):
 *    Builder -> establish() -> the detached fd is attached to the RUNNING
 *    engine
 *  - disconnect = ask the engine to exit cleanly (the peer gets the
 *    OpenVPN-compatible EXIT notify)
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
        const val ACTION_ADD = "io.uvpn.android.ADD" // add a profile to the live session
        const val ACTION_REMOVE = "io.uvpn.android.REMOVE" // drop one profile from it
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
    /** Pushed DNS servers for some domains only: not used, as a VpnService
     *  has no per-domain resolvers; kept out of the servers' details. */
    private val scopedDns = mutableSetOf<String>()
    private var redirectGw4 = false
    private var redirectGw6 = false
    private var established = false
    private var engineRunning = false
    private var userStopped = false
    private var restartPending = false
    private var startScheduled = false // stopped for a restart, starting in a moment

    private var currentState = State.DISCONNECTED
    private var profileName: String? = null // for the notification title
    private var connectedSinceMs = 0L
    private var trafficSeen = false
    private var currentConfig: String? = null // config the running engine uses

    // The profiles joined into the live session (in join order; see
    // ConfigMerge.base for the one used as written), the credentials
    // prompted for them, the
    // per-profile cred files written for the session config, and the last
    // tun config we established (to avoid re-establishing on every
    // per-session onConfigured re-fire).
    private val active = mutableListOf<ConfigMerge.ActiveProfile>()
    // [active] as of its last change, for the engine thread's lookups
    @Volatile private var activeSnap: List<ConfigMerge.ActiveProfile> = emptyList()
    private val creds = HashMap<String, Pair<String, String>>()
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
        // engine config (typed credentials) and per-profile key files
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
                val typed = if (user != null && pass != null) user to pass else null
                // Fresh session: this profile is its sole member (added ones
                // append to this list).
                val name = profileName ?: "profile"
                active.clear()
                active.add(sessionMember(name, config))
                creds.clear()
                typed?.let { creds[name] = it }
                startForeground(1, buildNotification(getString(R.string.connecting_ellipsis)))
                connect()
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
                active.add(sessionMember(profileName ?: "profile", config))
                creds.clear()
                startForeground(1, buildNotification(getString(R.string.notif_connecting_always_on)))
                connect()
                return START_STICKY
            }
        }
    }

    override fun onRevoke() {
        log("uvpn: VPN permission revoked")
        disconnect()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        unregisterNetworkCallback()
        if (engineRunning) UvpnNative.stop()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Engine lifecycle
    // ------------------------------------------------------------------

    /**
     * (Re)start the engine on the session config of [active].  While one runs
     * (a re-tap, switching profiles, a mesh joining), restart it cleanly
     * instead of starting a second one — a second UvpnNative.start() would
     * fail (EBUSY) and tear the working tunnel down.  During a restart
     * already under way, nothing to do: its start builds from [active].
     */
    private fun connect() {
        userStopped = false
        when {
            engineRunning -> {
                if (restartPending) return
                restartPending = true
                setState(State.RECONNECTING, "switching profile")
                UvpnNative.stop()
            }
            startScheduled -> {}
            else -> startEngine(sessionConfig())
        }
    }

    /** Start the engine on @config, a session config from [sessionConfig]. */
    private fun startEngine(config: String) {
        addrs.clear(); routes.clear(); dnsServers.clear()
        synchronized(scopedDns) { scopedDns.clear() }
        tunAddr4 = null; tunAddr6 = null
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
        currentConfig = writeEngineConfig(config)
        // a config the core rejects would only stop the engine at once: say
        // why instead
        val check = UvpnNative.checkConfigFile(confFile)
        if (!check.ok) {
            val why = ProfileCheck.reason(check)
            ProfileCheck.errors(check).forEach { log("uvpn: $it") }
            UvpnState.transientMessage.postValue(getString(R.string.cannot_start, why))
            endSession()
            setState(State.DISCONNECTED, why)
            handler.post { finishService() }
            return
        }

        val rc = UvpnNative.start(confFile.absolutePath)
        if (rc != 0) {
            log("uvpn: native start failed: $rc")
            endSession()
            setState(State.DISCONNECTED, "start failed")
            stopSelf()
            return
        }
        engineRunning = true
        postActive()
    }

    /** An engine restart under way: stopping, or about to start again. */
    private fun restarting() = restartPending || startScheduled

    /** Publish [active] to the UI and to the engine thread's lookups. */
    private fun postActive() {
        activeSnap = active.toList()
        UvpnState.activeProfiles.postValue(activeSnap.map { it.name })
    }

    /** Forget the session (no engine running): its profiles, credentials
     *  and on-disk config. */
    private fun endSession() {
        startScheduled = false
        currentConfig = null
        deleteEngineFiles()
        active.clear()
        creds.clear()
        postActive()
        UvpnNative.listener = null
    }

    /**
     * The engine config of the current session (see [ConfigMerge.buildConfig]),
     * writing its per-profile cred files and deleting those no longer used.
     */
    private fun sessionConfig(): String {
        val r = ConfigMerge.buildConfig(active, filesDir, creds, mergedRedirectDirectives())
        (credFiles - r.credFiles.toSet()).forEach { runCatching { it.delete() } }
        credFiles = r.credFiles
        return r.config
    }

    /**
     * Apply a change just made to [active]: check the new session config
     * with the core and reload the engine on it (live: every unchanged link
     * stays up), or restart it when the session's base changed (@restart),
     * as a static address and key cannot change live.  A config the core
     * rejects undoes the change (@undo) and tells the user why.  During a
     * restart, the next start picks the change up.  Returns false if undone.
     */
    private fun applyChange(restart: Boolean, what: String, undo: () -> Unit): Boolean {
        val text = sessionConfig()
        val check = UvpnNative.checkConfig(ConfigMerge.dropUnsafeDirectives(text) {}, filesDir)
        if (!check.ok) {
            undo()
            sessionConfig()
            ProfileCheck.errors(check).forEach { log("uvpn: $it") }
            UvpnState.transientMessage.postValue(
                getString(R.string.cannot_change_session, ProfileCheck.reason(check)))
            return false
        }
        log(what)
        when {
            restart || restarting() -> connect()
            else -> {
                currentConfig = writeEngineConfig(text)
                UvpnNative.reload()
            }
        }
        postActive()
        return true
    }

    /**
     * Add a profile to the running session: a server as a `<pull>` block,
     * live; a mesh as the session's base, by a restart.  Rejected (with a
     * user message) when it cannot join.
     */
    private fun addProfile(name: String) {
        val cfg = ProfileStore(this).get(name) ?: run {
            UvpnState.transientMessage.postValue(getString(R.string.profile_not_found)); return
        }
        if (!engineRunning && !restarting()) { // nothing running: a plain connect
            active.clear()
            active.add(sessionMember(name, cfg))
            creds.clear()
            profileName = name
            startForeground(1, buildNotification(getString(R.string.connecting_ellipsis)))
            connect()
            return
        }
        fun reject(reason: Int) = UvpnState.transientMessage.postValue(
            getString(R.string.cannot_add_profile, name, getString(reason)))
        if (active.any { it.name == name }) {
            UvpnState.transientMessage.postValue(getString(R.string.already_in_session, name))
            return
        }
        val label = ConfigMerge.serverLabels(cfg).firstOrNull()
        if (label != null && active.any { label in ConfigMerge.serverLabels(it.config) }) {
            UvpnState.transientMessage.postValue(getString(R.string.server_already_connected, label))
            return
        }
        if (active.size >= MAX_SERVERS) {
            UvpnState.transientMessage.postValue(getString(R.string.too_many_servers))
            return
        }
        val mesh = ConfigMerge.isMesh(cfg)
        try {
            if (mesh) {
                if (active.any { ConfigMerge.isMesh(it.config) })
                    throw ConfigMerge.RejectException(R.string.merge_second_mesh)
                if (ConfigMerge.promptsForCredentials(cfg))
                    throw ConfigMerge.RejectException(R.string.merge_user_pass)
                // the servers, a base one included, become <pull> blocks
                active.forEach { ConfigMerge.checkJoinable(it.config, it.name in creds) }
            } else {
                ConfigMerge.checkJoinable(cfg)
            }
        } catch (e: ConfigMerge.RejectException) {
            reject(e.reason)
            return
        }

        val before = ConfigMerge.base(active, creds)?.name
        val p = sessionMember(name, cfg)
        active.add(p)
        val restart = ConfigMerge.base(active, creds)?.name != before
        applyChange(restart, if (restart) "uvpn: adding $name to the session, which restarts"
                             else "uvpn: adding server ${label ?: name} to the session") {
            active.remove(p)
        }
    }

    /**
     * Session-global redirect-gateway: OR the profiles' route-all options
     * and the redirect-gateway in the text of each joined server (a block
     * cannot carry one).  The base's own redirect-gateway, if any, rules.
     */
    /** @name as a session member, with its options as they are now. */
    private fun sessionMember(name: String, config: String) = ConfigMerge.ActiveProfile(
        name, config, ProfileStore(this).options(name).allowNonPqc)

    private fun mergedRedirectDirectives(): String {
        val base = ConfigMerge.base(active, creds)
        if (base != null && hasRedirectGateway(base.config)) return ""
        val store = ProfileStore(this)
        var v4 = false
        var v6 = false
        active.forEach {
            val o = store.options(it.name)
            v4 = v4 || o.redirectV4
            v6 = v6 || o.redirectV6
            if (it !== base && hasRedirectGateway(it.config)) {
                val flags = it.config.lineSequence().map { l -> l.trim() }
                    .filter { l -> l.startsWith("redirect-gateway") }.joinToString(" ")
                v4 = v4 || !flags.contains("!ipv4")
                v6 = v6 || flags.contains("ipv6") && !flags.contains("!ipv6")
            }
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
     * auth-user-pass credentials) and every per-profile credential or check
     * file (conn-*).  The engine re-reads them on reload and reconnect, so
     * only call this when no engine is running.
     */
    private fun deleteEngineFiles() {
        runCatching { File(filesDir, "uvpn.conf").delete() }
        filesDir.listFiles { f -> f.name.startsWith("conn-") }
            ?.forEach { runCatching { it.delete() } }
        credFiles = emptyList()
    }

    /**
     * Drop one profile from the running session: live for a server (the
     * engine tears that link down, re-fires configured, and the tun
     * re-establishes shrunk), by a restart when the session's base changes
     * (the mesh leaving).  Removing the last one ends the whole session.
     */
    private fun removeProfile(name: String) {
        if (!engineRunning && !restarting()) return
        val idx = active.indexOfFirst { it.name == name }
        if (idx < 0) {
            UvpnState.transientMessage.postValue(getString(R.string.not_in_session, name))
            return
        }
        if (active.size <= 1) { // the last one: tear the whole thing down
            disconnect()
            return
        }
        val before = ConfigMerge.base(active, creds)?.name
        val gone = active.removeAt(idx)
        val goneCreds = creds.remove(name)
        val restart = ConfigMerge.base(active, creds)?.name != before
        val label = ConfigMerge.serverLabels(gone.config).firstOrNull() ?: name
        val ok = applyChange(restart, if (restart) "uvpn: removing $label from the session, which restarts"
                                      else "uvpn: removing server $label from the session") {
            active.add(idx, gone)
            goneCreds?.let { creds[name] = it }
        }
        if (!ok) return
        // Forget the gone server's reported info + DNS (no native dns_del).
        val goneKey = serverInfo.entries.firstOrNull { it.value.profile == name }?.key
        val goneDns = goneKey?.let { serverInfo[it]?.dns }.orEmpty()
        synchronized(dnsServers) { dnsServers.removeAll(goneDns.toSet()) }
        goneKey?.let { serverInfo.remove(it) }
    }

    private fun disconnect() {
        userStopped = true
        restartPending = false
        if (engineRunning) {
            setState(State.DISCONNECTED, "disconnecting")
            UvpnNative.stop()
        } else {
            endSession()
            finishService()
        }
    }

    /** Bounce the engine (network change): clean stop (peer gets EXIT),
     *  then a fresh start on the new network. */
    private fun restartEngine(reason: String) {
        if (!engineRunning || restartPending) return
        log("uvpn: $reason — reconnecting")
        restartPending = true
        setState(State.RECONNECTING, reason)
        UvpnNative.stop()
    }

    override fun onStopped() {
        log("uvpn: engine stopped")
        // the session state is the main thread's
        handler.post { engineStopped() }
    }

    private fun engineStopped() {
        engineRunning = false
        tunInterface?.close()
        tunInterface = null
        established = false

        if (restartPending && !userStopped && active.isNotEmpty()) {
            restartPending = false
            startScheduled = true
            handler.postDelayed({
                startScheduled = false
                if (!userStopped && !engineRunning && active.isNotEmpty())
                    startEngine(sessionConfig())
            }, 1000)
            return
        }
        restartPending = false
        // Full stop: the session is gone; drop its config (credentials) and
        // per-profile cred files.
        endSession()
        finishService()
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

    override fun onDnsAdd(addr: String, domains: String) {
        if (domains.isNotBlank()) {
            synchronized(scopedDns) { scopedDns.add(addr) }
            log("uvpn: ignoring DNS server $addr for $domains: domain-scoped DNS is not supported")
            return
        }
        synchronized(scopedDns) { scopedDns.remove(addr) }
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
        val usedDns = synchronized(scopedDns) { toks(dns).filter { it !in scopedDns } }
        serverInfo[server] = UvpnState.ServerInfo(
            server, profileForServer(server) ?: server, toks(addr), toks(routes), usedDns)
    }

    /** The active profile one of whose remotes is @server, or null.  The
     *  engine names a server "host:port" (IPv6 bracketed), while a profile's
     *  remote may omit the port ("remote host" -> "host"), so match on host
     *  first and only require the port when both carry one.  Runs on the
     *  engine thread: reads [activeSnap]. */
    private fun profileForServer(server: String): String? {
        val (sh, sp) = splitHostPort(server)
        val labels = activeSnap.flatMap { p ->
            ConfigMerge.serverLabels(p.config).map { p to splitHostPort(it) }
        }
            .filter { (_, l) -> l.first.isNotEmpty() && l.first.equals(sh, ignoreCase = true) }
        // an exact host:port first, so "host" and "host 443" stay apart
        return (labels.firstOrNull { (_, l) -> l.second == sp }
            ?: labels.firstOrNull { (_, l) -> l.second == null || sp == null })
            ?.first?.name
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
                                   ConfigMerge.serverLabels(currentConfig.orEmpty()), connectedSinceMs)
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
        val mesh = activeSnap.firstOrNull { ConfigMerge.isMesh(it.config) }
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
            // mesh peers belong to the mesh profile; a server reports under
            // its first remote, then its current address
            val profile = if (!p.server) mesh?.name ?: key
                else profileForServer(p.name) ?: profileForServer(key) ?: key
            UvpnState.Peer(key, p, profile, rxRate, txRate, info)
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
