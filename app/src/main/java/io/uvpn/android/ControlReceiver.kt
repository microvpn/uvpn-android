// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.net.VpnService
import android.util.Log

/**
 * Shell/CI control channel, independent of any activity lifecycle (a
 * headless emulator's MainActivity may be stopped with the display off,
 * where activity intents are deferred or dropped).  Exported, but guarded
 * by android.permission.DUMP — held by the adb shell, signature-level for
 * everyone else:
 *
 *   adb shell am broadcast -n io.uvpn.android/.ControlReceiver \
 *       -a io.uvpn.android.IMPORT --es config_b64 <blob> [--es profile <name>] \
 *       [--ez allow_non_pqc true|false]
 *   adb shell am broadcast -n io.uvpn.android/.ControlReceiver \
 *       -a io.uvpn.android.CONNECT --es profile <name>
 *   adb shell am broadcast -n io.uvpn.android/.ControlReceiver \
 *       -a io.uvpn.android.ADD --es profile <name>
 *   adb shell am broadcast -n io.uvpn.android/.ControlReceiver \
 *       -a io.uvpn.android.REMOVE --es profile <name>
 *   adb shell am broadcast -n io.uvpn.android/.ControlReceiver \
 *       -a io.uvpn.android.DISCONNECT
 *   adb shell am broadcast -n <package>/io.uvpn.android.ControlReceiver \
 *       -a io.uvpn.android.USER --es action sign-in|cancel|connect|disconnect|sign-out|remove-device
 *
 * USER (managed mode) presses one of the account's buttons, as the screen
 * does: the press goes to the provider.  A branded build has its own
 * package, so the component is named in full.
 *
 * IMPORT only stores the profile (base64 config text, default name
 * "imported"); connect it with CONNECT.  CONNECT requires the VPN consent
 * to exist already (e.g. `appops set io.uvpn.android ACTIVATE_VPN allow`,
 * or a prior user-approved connect) — a receiver cannot show the consent
 * dialog.
 */
class ControlReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_IMPORT = "io.uvpn.android.IMPORT"
        /** IMPORT: set the profile's "Allow non-PQC handshake" option */
        const val EXTRA_ALLOW_NON_PQC = "allow_non_pqc"
        const val EXTRA_CONFIG_B64 = "config_b64"
        /** Managed mode: press a button of the account's, as the screen does */
        const val ACTION_USER = "io.uvpn.android.USER"
        const val EXTRA_ACTION = "action"
        private const val TAG = "UvpnControl"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val svc = Intent(context, UvpnVpnService::class.java)
        when (intent.action) {
            ACTION_IMPORT -> importProfile(context, intent)
            UvpnVpnService.ACTION_CONNECT -> {
                // prepare() is what makes this app the system's current VPN
                // package; without it establish() returns null even when the
                // consent (appop) is granted.  A non-null result means the
                // user still has to consent, which only an activity can ask.
                if (VpnService.prepare(context) != null) {
                    Log.w(TAG, "connect: VPN consent missing, open the app once")
                    return
                }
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
            ACTION_USER -> {
                if (!ProviderHost.managed) {
                    Log.w(TAG, "user: not a managed build")
                    return
                }
                ProviderHost.start(context)
                ProviderHost.press(intent.getStringExtra(EXTRA_ACTION) ?: return)
            }
        }
    }

    /** Store a base64-encoded profile under the given (or default) name. */
    private fun importProfile(context: Context, intent: Intent) {
        val blob = intent.getStringExtra(EXTRA_CONFIG_B64)
        if (blob.isNullOrEmpty()) {
            Log.w(TAG, "import: missing $EXTRA_CONFIG_B64")
            return
        }
        val text = try {
            String(Base64.decode(blob, Base64.DEFAULT), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "import: $EXTRA_CONFIG_B64 is not valid base64")
            return
        }
        if (text.isBlank()) {
            Log.w(TAG, "import: empty profile")
            return
        }
        val name = intent.getStringExtra(UvpnVpnService.EXTRA_PROFILE)
            ?.trim()?.takeIf { it.isNotEmpty() } ?: "imported"
        val check = ProfileCheck.check(context, text)
        ProfileCheck.errors(check).forEach { Log.w(TAG, "import: $name: $it") }
        val store = ProfileStore(context)
        store.put(name, text)
        if (intent.hasExtra(EXTRA_ALLOW_NON_PQC))
            store.setOptions(name, store.options(name).copy(
                allowNonPqc = intent.getBooleanExtra(EXTRA_ALLOW_NON_PQC, false)))
        UvpnState.selectedProfile.postValue(name)
        Log.i(TAG, "import: stored profile \"$name\"" + if (check.ok) "" else " (invalid)")
    }
}
