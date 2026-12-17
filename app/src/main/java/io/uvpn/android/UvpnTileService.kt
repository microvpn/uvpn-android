// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.lifecycle.Observer

/**
 * The Quick Settings tile: on while a session runs, showing its profile.
 * A tap disconnects, or connects the last used profile.  When connecting
 * needs the user (VPN consent, a password), it opens the app, which
 * connects as it does for a home-screen shortcut.
 */
class UvpnTileService : TileService() {

    private val observer = Observer<Any?> { update() }

    // a connect was just asked for: ignore taps until it shows
    private var connectAskedAt = 0L

    override fun onStartListening() {
        super.onStartListening()
        UvpnState.state.observeForever(observer)
        UvpnState.activeProfiles.observeForever(observer)
        update()
    }

    override fun onStopListening() {
        stopObserving()
        super.onStopListening()
    }

    override fun onDestroy() {
        stopObserving()
        super.onDestroy()
    }

    private fun stopObserving() {
        UvpnState.state.removeObserver(observer)
        UvpnState.activeProfiles.removeObserver(observer)
    }

    /** The profile a tap connects: the last used, else the first. */
    private fun profileToConnect(store: ProfileStore): String? =
        store.lastUsed?.takeIf { store.get(it) != null } ?: store.names().firstOrNull()

    private fun update() {
        val tile = qsTile ?: return
        val state = UvpnState.state.value ?: UvpnVpnService.State.DISCONNECTED
        val profile = if (ProviderHost.managed) null
            else UvpnState.activeProfiles.value?.firstOrNull() ?: profileToConnect(ProfileStore(this))
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_uvpn)
        tile.label = getString(R.string.app_name)
        tile.state = if (state == UvpnVpnService.State.DISCONNECTED)
            Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when (state) {
                UvpnVpnService.State.CONNECTED -> profile
                UvpnVpnService.State.CONNECTING,
                UvpnVpnService.State.RECONNECTING -> getString(R.string.connecting_ellipsis)
                UvpnVpnService.State.DISCONNECTED -> when {
                    ProviderHost.managed -> null
                    else -> profile ?: getString(R.string.tile_no_profile)
                }
            }
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        // on a locked phone, only its owner may change the VPN
        if (isLocked) unlockAndRun { toggle() } else toggle()
    }

    private fun toggle() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - connectAskedAt < CONNECT_GRACE_MS &&
            UvpnState.state.value == UvpnVpnService.State.DISCONNECTED) return
        if (UvpnState.state.value != UvpnVpnService.State.DISCONNECTED) {
            startService(Intent(this, UvpnVpnService::class.java)
                .setAction(UvpnVpnService.ACTION_DISCONNECT))
            return
        }
        if (ProviderHost.managed) {
            // the provider's tunnel: ask it, signed in and consented to
            ProviderHost.start(this)
            if (ProviderHost.status.value?.get("account") != "signed-in" ||
                VpnService.prepare(this) != null) {
                openApp(null)
                return
            }
            ProviderHost.press("connect")
            connectAskedAt = now
            return
        }
        val store = ProfileStore(this)
        val name = profileToConnect(store)
        val config = name?.let { store.get(it) }
        if (name == null || config == null) {
            openApp(null)
            return
        }
        val needsCreds = config.lineSequence().any { it.trim() == "auth-user-pass" } &&
            !config.contains("<auth-user-pass>")
        if (needsCreds || VpnService.prepare(this) != null) {
            openApp(name)
            return
        }
        try {
            startForegroundService(Intent(this, UvpnVpnService::class.java)
                .setAction(UvpnVpnService.ACTION_CONNECT)
                .putExtra(UvpnVpnService.EXTRA_PROFILE, name))
            connectAskedAt = now
        } catch (e: IllegalStateException) {
            // not allowed to start from here: let the app do it
            openApp(name)
        }
    }

    /** Open the app, connecting @profile once it is up (if not null). */
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp(profile: String?) {
        profile?.let { UvpnState.requestShortcutConnect(it) }
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(
                this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private companion object {
        const val CONNECT_GRACE_MS = 5_000L
    }
}
