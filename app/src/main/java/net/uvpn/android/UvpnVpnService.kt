// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File

/**
 * The VpnService side of the embedding contract (see uvpn's platform.h):
 *
 *  1. onStartCommand writes the profile to a file and starts the native
 *     engine (managed-tun mode, no tun fd yet)
 *  2. the engine handshakes; every transport socket is reported through
 *     onSocketCreated and MUST be protect()ed here
 *  3. the pushed/static interface config arrives as onAddrAdd/onRouteAdd;
 *     on the first route we have everything a Builder needs: establish()
 *     and hand the detached fd to the engine, which attaches it to the
 *     running userspace data plane
 *  4. stop = ask the engine to exit cleanly (peers get the EXIT notify),
 *     then close the interface
 */
class UvpnVpnService : VpnService(), UvpnNative.Listener {

    companion object {
        const val ACTION_CONNECT = "net.uvpn.android.CONNECT"
        const val ACTION_DISCONNECT = "net.uvpn.android.DISCONNECT"
        const val EXTRA_CONFIG = "config"
        private const val TAG = "UvpnService"
        private const val CHANNEL = "uvpn"
        private const val MTU = 1416 // mirrors the native data plane

        @Volatile
        var logSink: ((String) -> Unit)? = null
    }

    private var tunInterface: ParcelFileDescriptor? = null
    private var addr: Pair<String, Int>? = null
    private var established = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                UvpnNative.stop()
                return START_NOT_STICKY
            }
            ACTION_CONNECT -> {
                val config = intent.getStringExtra(EXTRA_CONFIG) ?: return START_NOT_STICKY
                startForeground(1, buildNotification())
                connect(config)
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun connect(config: String) {
        addr = null
        established = false
        UvpnNative.listener = this

        val confFile = File(filesDir, "uvpn.conf")
        confFile.writeText(config)
        val rc = UvpnNative.start(confFile.absolutePath)
        if (rc != 0) {
            log("uvpn: native start failed: $rc")
            stopSelf()
        }
    }

    // --- UvpnNative.Listener (native engine thread) ---

    override fun onLog(line: String) = log(line.trimEnd())

    override fun onSocketCreated(fd: Int) {
        if (!protect(fd))
            log("uvpn: WARNING: protect($fd) failed")
    }

    override fun onAddrAdd(addr: String, prefixLen: Int) {
        this.addr = addr to prefixLen
    }

    override fun onRouteAdd(dst: String, prefixLen: Int) {
        // First route + an address = everything establish() needs.
        // (Subsequent sessions/routes on the live interface would need a
        // re-establish; single-server pull only has the gateway route.)
        if (established) return
        val (a, plen) = addr ?: run {
            log("uvpn: route before address, ignoring")
            return
        }
        val builder = Builder()
            .setSession("uvpn")
            .setMtu(MTU)
            .addAddress(a, plen)
            .addRoute(dst, prefixLen)
        try {
            val pfd = builder.establish() ?: run {
                log("uvpn: establish() returned null (revoked?)")
                return
            }
            tunInterface = pfd
            val rc = UvpnNative.attachTunFd(pfd.detachFd())
            if (rc == 0) {
                established = true
                log("uvpn: tun established and attached ($a/$plen, route $dst/$prefixLen)")
            } else {
                log("uvpn: attachTunFd failed: $rc")
            }
        } catch (e: Exception) {
            log("uvpn: establish failed: $e")
        }
    }

    override fun onStopped() {
        log("uvpn: engine stopped")
        tunInterface?.close()
        tunInterface = null
        UvpnNative.listener = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        // another VPN app took over, or the user disabled us
        UvpnNative.stop()
    }

    override fun onDestroy() {
        UvpnNative.stop()
        super.onDestroy()
    }

    // --- plumbing ---

    private fun log(line: String) {
        Log.i(TAG, line)
        logSink?.invoke(line)
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "uvpn", NotificationManager.IMPORTANCE_LOW)
        )
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("uvpn")
            .setContentText("VPN tunnel active")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}
