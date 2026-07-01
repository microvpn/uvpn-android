// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Shell/CI control channel, independent of any activity lifecycle (a
 * headless emulator's MainActivity may be stopped with the display off,
 * where activity intents are deferred or dropped).  Exported, but guarded
 * by android.permission.DUMP — held by the adb shell, signature-level for
 * everyone else:
 *
 *   adb shell am broadcast -n net.uvpn.android/.ControlReceiver \
 *       -a net.uvpn.android.CONNECT --es profile <name>
 *   adb shell am broadcast -n net.uvpn.android/.ControlReceiver \
 *       -a net.uvpn.android.DISCONNECT
 *
 * CONNECT requires the VPN consent to exist already (e.g.
 * `appops set net.uvpn.android ACTIVATE_VPN allow`, or a prior
 * user-approved connect) — a receiver cannot show the consent dialog.
 */
class ControlReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val svc = Intent(context, UvpnVpnService::class.java)
        when (intent.action) {
            UvpnVpnService.ACTION_CONNECT -> {
                svc.action = UvpnVpnService.ACTION_CONNECT
                intent.getStringExtra(UvpnVpnService.EXTRA_PROFILE)
                    ?.let { svc.putExtra(UvpnVpnService.EXTRA_PROFILE, it) }
                context.startForegroundService(svc)
            }
            UvpnVpnService.ACTION_ADD -> {
                svc.action = UvpnVpnService.ACTION_ADD
                intent.getStringExtra(UvpnVpnService.EXTRA_PROFILE)
                    ?.let { svc.putExtra(UvpnVpnService.EXTRA_PROFILE, it) }
                context.startForegroundService(svc)
            }
            UvpnVpnService.ACTION_REMOVE -> {
                svc.action = UvpnVpnService.ACTION_REMOVE
                intent.getStringExtra(UvpnVpnService.EXTRA_PROFILE)
                    ?.let { svc.putExtra(UvpnVpnService.EXTRA_PROFILE, it) }
                context.startForegroundService(svc)
            }
            UvpnVpnService.ACTION_DISCONNECT -> {
                svc.action = UvpnVpnService.ACTION_DISCONNECT
                context.startService(svc)
            }
        }
    }
}
