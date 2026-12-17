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
 * The VpnService side of uvpn's embedding contract (see external/uvpn's
 * src/platform.h):
 *
 *  - the native engine starts in managed-tun mode without a tun fd
 *  - every transport socket it binds is protect()ed (onSocketCreated)
 *  - the network settings arrive whole, as a set, on each change
 *    (onCommit): Builder -> establish() -> the detached fd is attached to
 *    the RUNNING engine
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
        const val EXTRA_MANAGED = "managed"      // the provider's profile (EXTRA_CONFIG)
        private const val TAG = "UvpnService"
        private const val CHANNEL = "uvpn"
        private const val MTU = 1416 // mirrors the native data plane
        private const val MAX_SERVERS = 16 // uvpn MAX_REMOTES
    }

    private val handler = Handler(Looper.getMainLooper())
    private var tunInterface: ParcelFileDescriptor? = null
    // The set the device was last established for, its addresses (one per
    // family carried: the profile's static mesh address, else a
    // placeholder the data plane source-NATs each server's traffic from)
    // and the resolvers it uses.  Engine thread.
    private var lastSet: String? = null
    @Volatile private var tunAddrs: List<String> = emptyList()
    @Volatile private var appliedDns: Set<java.net.InetAddress> = emptySet()
    private var statusDetail = ""
    @Volatile private var established = false
    private var engineRunning = false
    private var userStopped: Boolean // shared: the provider's host reads it
        get() = UvpnState.userStopped
        set(v) { UvpnState.userStopped = v }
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
    // per-profile cred files written for the session config.
    private val active = mutableListOf<ConfigMerge.ActiveProfile>()
    // [active] as of its last change, for the engine thread's lookups
    @Volatile private var activeSnap: List<ConfigMerge.ActiveProfile> = emptyList()
    private val creds = HashMap<String, Pair<String, String>>()
    private var credFiles: List<File> = emptyList()

    // per peer: the counters and time of its previous report, for its rates
    private data class PeerSample(val rx: Long, val tx: Long, val atMs: Long)
    private val peerPrev = HashMap<String, PeerSample>()
    // per peer: the addresses last logged for it
    private val peerAddrs = HashMap<String, List<String>>()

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
        // managed mode: the provider runs while the app does, whichever starts it
        ProviderHost.start(this)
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
                profileName = if (intent.getBooleanExtra(EXTRA_MANAGED, false)) getString(R.string.app_name)
                    else profile ?: UvpnState.selectedProfile.value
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
        lastSet = null
        tunAddrs = emptyList()
        appliedDns = emptySet()
        statusDetail = ""
        established = false
        connectedSinceMs = 0L
        trafficSeen = false
        peerPrev.clear()
        peerAddrs.clear()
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
        // the engine commits the settings without the gone server
        applyChange(restart, if (restart) "uvpn: removing $label from the session, which restarts"
                             else "uvpn: removing server $label from the session") {
            active.add(idx, gone)
            goneCreds?.let { creds[name] = it }
        }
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

    override fun onCommit(set: String): Int {
        // IMPORTANT: this runs on the uvpn poll thread, the SAME thread that
        // reads/writes the tun fd, so the fd swap below cannot race tun I/O.
        // It MUST stay on this thread.
        if (established && set == lastSet) return 0
        val ns = NetSet.parse(set) ?: run {
            log("uvpn: refusing network settings not understood")
            return -1
        }
        val c = ns.tunConfig()
        c.notes.forEach { log("uvpn: $it") }
        if (c.addrs.isEmpty()) {
            // Nothing carried, yet or any more (every server down): keep the
            // device there is, so nothing leaks while the servers reconnect.
            lastSet = set
            return 0
        }

        val builder = Builder().setSession(getString(R.string.app_name)).setMtu(MTU)
        try {
            c.addrs.forEach { builder.addAddress(it.ip, it.prefix) }
            // a route left out would let its traffic outside the tunnel:
            // refuse the whole set instead, keeping the old device
            c.routes.forEach { builder.addRoute(it.ip, it.prefix) }
        } catch (e: Exception) {
            log("uvpn: cannot apply the network settings: $e")
            return -1
        }
        val dnsAdded = mutableListOf<java.net.InetAddress>()
        c.dns.forEach {
            try {
                builder.addDnsServer(it)
                dnsAdded += it
            } catch (e: Exception) {
                log("uvpn: could not add DNS server ${it.hostAddress}: $e")
            }
        }
        if (c.allowV6) builder.allowFamily(OsConstants.AF_INET6)
        underlyingNetwork?.let { builder.setUnderlyingNetworks(arrayOf(it)) }
        try {
            // Re-establishing supersedes the previous tun.  Do establish() ->
            // attachTunFd back-to-back (nothing between) so the window where
            // udco still holds the old fd is minimal; udco closes the old fd
            // inside attachTunFd, and the peers (keyed by socket+peer-id, not
            // the tun fd) survive the swap.
            val pfd = builder.establish() ?: run {
                log("uvpn: establish() returned null (revoked?)")
                return -1
            }
            val rc = UvpnNative.attachTunFd(pfd.detachFd())
            if (rc != 0) {
                log("uvpn: attachTunFd failed: $rc")
                pfd.close() // not handed to udco; keep the old interface
                return -1
            }
            val old = tunInterface
            tunInterface = pfd // already detached; its close() is a no-op
            old?.close()
            lastSet = set
            tunAddrs = c.addrs.map { it.toString() }
            appliedDns = dnsAdded.toSet()
            val firstTime = !established
            established = true
            if (connectedSinceMs == 0L) connectedSinceMs = System.currentTimeMillis()
            val routeLabels = c.routes.map { it.toString() }
            val dnsLabels = dnsAdded.map { it.hostAddress!! }
            log("uvpn: tun ${if (firstTime) "established" else "re-established"} and attached (" +
                "${tunAddrs.joinToString(" ")}, routes ${routeLabels.joinToString(" ")}" +
                (if (dnsLabels.isNotEmpty()) ", dns ${dnsLabels.joinToString(" ")}" else "") +
                (if (c.allowV6) ", IPv6 outside the VPN" else "") + ")")
            UvpnState.info.postValue(
                UvpnState.ConnInfo(tunAddrs, routeLabels, dnsLabels,
                                   ConfigMerge.serverLabels(currentConfig.orEmpty()), connectedSinceMs)
            )
            setState(State.CONNECTED, statusDetail)
            return 0
        } catch (e: Exception) {
            log("uvpn: establish failed: $e")
            return -1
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
            val addrs = if (p.state == PeerStatus.State.UP) p.addrs else emptyList()
            if (addrs.isNotEmpty() && addrs != peerAddrs[key])
                log("uvpn: ${if (p.server) "server" else "peer"} ${p.name} at ${addrs.joinToString(" ")}")
            if (addrs.isEmpty()) peerAddrs.remove(key) else peerAddrs[key] = addrs
            // mesh peers belong to the mesh profile; a server reports under
            // its first remote, then its current address
            val profile = if (!p.server) mesh?.name ?: key
                else profileForServer(p.name) ?: profileForServer(key) ?: key
            // its addresses and what it pushed, while up (a reconnect may
            // push something else); of its resolvers, those the device uses
            val info = if (p.state == PeerStatus.State.UP &&
                (p.addrs.isNotEmpty() || p.routes.isNotEmpty() || p.dns.isNotEmpty()))
                UvpnState.ServerInfo(p.name, profile, p.addrs, p.routes,
                    p.dns.filter { IpLiteral.parse(it) in appliedDns })
            else null
            UvpnState.Peer(key, p, profile, rxRate, txRate, info)
        }
        UvpnState.peers.postValue(out)

        // the session's traffic: every peer's, summed
        val rx = out.sumOf { it.status.rxBytes }
        val tx = out.sumOf { it.status.txBytes }
        UvpnState.pushStats(
            UvpnState.Stats(rx, tx, out.sumOf { it.rxRate }, out.sumOf { it.txRate }), nowMs)
        if (!trafficSeen && (rx > 0 || tx > 0)) {
            trafficSeen = true
            log("uvpn: traffic flowing rx=$rx tx=$tx")
        }

        // for the notification: our own mesh address, the servers' pushed ones
        val detail = ((if (mesh != null) tunAddrs else emptyList()) +
            peers.filter { it.server && it.state == PeerStatus.State.UP }.flatMap { it.addrs })
            .distinct().joinToString(" ")
        if (detail != statusDetail) {
            statusDetail = detail
            if (established && currentState == State.CONNECTED) setState(State.CONNECTED, detail)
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
