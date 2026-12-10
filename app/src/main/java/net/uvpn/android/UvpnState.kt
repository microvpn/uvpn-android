// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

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

    data class Stats(
        val rxBytes: Long,
        val txBytes: Long,
        val rxPkts: Long,
        val txPkts: Long,
        val rxRate: Long, // bytes/s since the previous sample
        val txRate: Long,
    )

    data class ConnInfo(
        val addresses: List<String>,
        val routes: List<String>,
        val dns: List<String>,
        val servers: List<String>, // every joined server (all <connection>s)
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

    /** What one connected server pushed (its own section in the UI). */
    data class ServerInfo(
        val server: String,
        val profile: String, // profile the server came from (falls back to server)
        val addresses: List<String>,
        val routes: List<String>,
        val dns: List<String>,
    )

    val state = MutableLiveData(UvpnVpnService.State.DISCONNECTED)
    val stateDetail = MutableLiveData("")
    val stats = MutableLiveData<Stats?>(null)
    val info = MutableLiveData<ConnInfo?>(null)
    // One entry per connected server, in join order (empty when disconnected).
    val serverInfos = MutableLiveData<List<ServerInfo>>(emptyList())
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
    private var shortcutConnect: String? = null

    @Synchronized
    fun requestShortcutConnect(profile: String) { shortcutConnect = profile }

    @Synchronized
    fun takeShortcutConnect(): String? = shortcutConnect.also { shortcutConnect = null }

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

    fun setState(s: UvpnVpnService.State, detail: String) {
        state.postValue(s)
        stateDetail.postValue(detail)
        if (s == UvpnVpnService.State.DISCONNECTED) {
            stats.postValue(null)
            info.postValue(null)
            serverInfos.postValue(emptyList())
            authPending.postValue(null)
            activeProfiles.postValue(emptyList())
        }
    }
}

/** Human-readable byte count, e.g. 1.5 MB. */
fun formatBytes(b: Long): String {
    if (b < 1024) return "$b B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var v = b.toDouble() / 1024
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return String.format(Locale.US, "%.1f %s", v, units[i])
}

fun formatRate(bytesPerSec: Long): String = "${formatBytes(bytesPerSec)}/s"

/** Elapsed time as M:SS, or H:MM:SS from one hour on. */
fun formatDuration(seconds: Long): String {
    val s = seconds.coerceAtLeast(0)
    return if (s < 3600) String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    else String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
}
