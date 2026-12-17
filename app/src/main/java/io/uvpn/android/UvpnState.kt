// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import java.util.Locale

/**
 * Process-wide, observable connection state.  The service writes it (from
 * any thread, via postValue); the UI fragments observe it lifecycle-aware.
 * Decouples the UI from the service's lifetime — the data survives a tab
 * switch or a brief activity teardown.
 */
object UvpnState {

    /** The session's traffic: every peer's counters and rates, summed. */
    data class Stats(
        val rxBytes: Long,
        val txBytes: Long,
        val rxRate: Long, // bytes/s since the previous sample
        val txRate: Long,
    )

    data class ConnInfo(
        val addresses: List<String>,
        val routes: List<String>,
        val dns: List<String>,
        val servers: List<String>, // every server remote of the session's profiles
        val connectedSinceMs: Long,
    )

    /**
     * An outstanding off-band auth request: the raw INFO_PRE payload
     * ("WEB_AUTH:...", "OPEN_URL:...", "CR_TEXT:...") and the window (seconds)
     * the user has to complete it before the session is reaped.
     */
    data class AuthPending(
        val extra: String,
        val timeoutSecs: Int,
    )

    /** One peer's addresses and what its server pushed: shown in its peer
     *  row's details. */
    data class ServerInfo(
        val server: String,
        val profile: String, // profile the server came from (falls back to server)
        val addresses: List<String>,
        val routes: List<String>,
        val dns: List<String>,
    )

    /** One traffic sample: when it was taken and the rates then. */
    data class RateSample(val atMs: Long, val rxRate: Long, val txRate: Long)

    /** One peer of the session as the UI shows it: the engine's report,
     *  the profile it belongs to, its rates, and what it pushed if any. */
    data class Peer(
        val key: String, // stable while the session lasts
        val status: PeerStatus,
        val profile: String,
        val rxRate: Long,
        val txRate: Long,
        val info: ServerInfo?,
    )

    val state = MutableLiveData(UvpnVpnService.State.DISCONNECTED)
    val stateDetail = MutableLiveData("")
    /** The session was stopped by the user's Disconnect (the screen, the
     *  notification, the tile), not by a failure; set before the state */
    @Volatile var userStopped = false
    val stats = MutableLiveData<Stats?>(null)
    val info = MutableLiveData<ConnInfo?>(null)
    // Every peer, refreshed with each stats poll (empty when disconnected).
    val peers = MutableLiveData<List<Peer>>(emptyList())
    val selectedProfile = MutableLiveData<String?>(null)

    // Off-band auth request (payload + timeout), or null when none is
    // outstanding.  MainActivity reacts (open a browser / prompt for a code).
    val authPending = MutableLiveData<AuthPending?>(null)

    // Profiles whose servers are joined in the current session (empty when
    // disconnected); a one-off user-facing message (rejected add, etc.).
    val activeProfiles = MutableLiveData<List<String>>(emptyList())
    val transientMessage = MutableLiveData<String?>(null)

    // Home-screen shortcut: the profile ShortcutActivity (non-exported) asked
    // MainActivity to connect, consumed once.  In-process only, so other apps
    // cannot trigger a connect through the exported MainActivity.
    // It expires: a request whose activity never started must not fire later.
    private var shortcutConnect: String? = null
    private var shortcutConnectAt = 0L
    private const val SHORTCUT_TTL_MS = 10_000L

    @Synchronized
    fun requestShortcutConnect(profile: String) {
        shortcutConnect = profile
        shortcutConnectAt = android.os.SystemClock.elapsedRealtime()
    }

    @Synchronized
    fun takeShortcutConnect(): String? {
        val fresh = android.os.SystemClock.elapsedRealtime() - shortcutConnectAt < SHORTCUT_TTL_MS
        return shortcutConnect.takeIf { fresh }.also { shortcutConnect = null }
    }

    // Log: a bounded buffer exposed as one growing string so a freshly
    // opened Log tab shows recent history, not just lines since it opened.
    private const val LOG_CAP = 64 * 1024
    private val logBuf = StringBuilder()
    private val _log = MutableLiveData("")
    val log: LiveData<String> get() = _log

    fun appendLog(line: String) {
        synchronized(logBuf) {
            logBuf.append(line)
            if (!line.endsWith("\n")) logBuf.append('\n')
            if (logBuf.length > LOG_CAP)
                logBuf.delete(0, logBuf.length - LOG_CAP)
            _log.postValue(logBuf.toString())
        }
    }

    fun clearLog() {
        synchronized(logBuf) {
            logBuf.setLength(0)
            _log.postValue("")
        }
    }

    // The rates of the last minute, oldest first, for the traffic graph.
    const val HISTORY_MS = 60_000L
    private val history = ArrayDeque<RateSample>()

    /** A new peer status poll: publish it and keep its rates for the graph. */
    fun pushStats(st: Stats, nowMs: Long) {
        synchronized(history) {
            history.addLast(RateSample(nowMs, st.rxRate, st.txRate))
            while (history.first().atMs < nowMs - HISTORY_MS - 5_000) history.removeFirst()
        }
        stats.postValue(st)
    }

    fun rateHistory(): List<RateSample> = synchronized(history) { history.toList() }

    /** A new engine run: its counters start over, so drop the old ones. */
    fun resetTraffic() {
        synchronized(history) { history.clear() }
        stats.postValue(null)
        peers.postValue(emptyList())
    }

    fun setState(s: UvpnVpnService.State, detail: String) {
        state.postValue(s)
        stateDetail.postValue(detail)
        if (s == UvpnVpnService.State.DISCONNECTED) {
            resetTraffic()
            info.postValue(null)
            authPending.postValue(null)
            activeProfiles.postValue(emptyList())
        }
    }
}

/** @v in the largest unit that keeps it under 1000 (steps of 1024), with
 *  one decimal below @decimalsBelow. */
private fun scaled(v: Long, units: Array<String>, decimalsBelow: Int): String {
    var x = v.coerceAtLeast(0).toDouble()
    var i = 0
    while (x >= 1000 && i < units.size - 1) { x /= 1024; i++ }
    // compare after rounding, so 10239 B/s reads "10 KB/s", not "10.0 KB/s"
    return if (i > 0 && Math.round(x * 10) < decimalsBelow * 10)
        String.format(Locale.US, "%.1f %s", x, units[i])
    else String.format(Locale.US, "%d %s", Math.round(x), units[i])
}

/** A byte count, e.g. "12.4 MB" or "512 KB". */
fun formatBytes(b: Long): String = scaled(b, arrayOf("B", "KB", "MB", "GB", "TB"), 100)

/** A rate, e.g. "1.5 MB/s" or "840 KB/s". */
fun formatRate(bytesPerSec: Long): String =
    scaled(bytesPerSec, arrayOf("B/s", "KB/s", "MB/s", "GB/s"), 10)

/** Elapsed time as M:SS, or H:MM:SS from one hour on. */
fun formatDuration(seconds: Long): String {
    val s = seconds.coerceAtLeast(0)
    return if (s < 3600) String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    else String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
}
