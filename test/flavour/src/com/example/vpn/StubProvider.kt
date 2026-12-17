// SPDX-License-Identifier: MPL-2.0
package com.example.vpn

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.uvpn.android.ProfileStore
import io.uvpn.android.provider.Message
import io.uvpn.android.provider.Provider

/**
 * The example flavour's provider: a demo of managed mode, for trying the
 * screens and for the e2e test, not a model of a real provider (uvpn's
 * provider documentation says what one does).
 *
 * It talks to no controller.  Sign in succeeds a moment later, and
 * connects: signed in is connected.  Connect after the user's Disconnect
 * sends the profile again; nothing else does: a tunnel that went down stays
 * down.  Its pretend controller hands out the profile imported into the
 * app last (adb's IMPORT broadcast), so the tests can point it at their
 * server.  The session (signed in, enrolled) survives a restart of the app;
 * a real provider keeps its tokens in the Android Keystore.
 */
class StubProvider : Provider {

    private lateinit var context: Context
    private lateinit var link: Provider.Link
    private val handler = Handler(Looper.myLooper() ?: Looper.getMainLooper())
    private var nextId = 1
    private var signingIn: Runnable? = null

    private val prefs by lazy { context.getSharedPreferences("stub-provider", Context.MODE_PRIVATE) }
    private var signedIn
        get() = prefs.getBoolean("signed-in", false)
        set(v) = prefs.edit().putBoolean("signed-in", v).apply()
    private var enrolled
        get() = prefs.getBoolean("enrolled", false)
        set(v) = prefs.edit().putBoolean("enrolled", v).apply()

    override fun start(context: Context, link: Provider.Link) {
        this.context = context
        this.link = link
        log("native code: ${openssl()}")
        if (signedIn) account("signed-in") else account("signed-out")
    }

    override fun receive(msg: Message) {
        when {
            msg["status"] == "error" -> log("the host refused request ${msg.id}: ${msg["message"]}")
            msg.ev == "user" -> user(msg["action"])
            msg.ev == "tunnel" -> Log.i(TAG, "tunnel ${msg["state"]} (${msg["owner"]})" +
                (msg["error"]?.let { ": $it" } ?: ""))
        }
    }

    private fun user(action: String?) {
        when (action) {
            "sign-in" -> {
                account("signing-in", message = "Pretending to sign in…")
                val r = Runnable {
                    signingIn = null
                    signedIn = true
                    enrolled = true
                    log("signed in")
                    account("signed-in")
                    tunnelUp()
                }
                signingIn = r
                handler.postDelayed(r, SIGN_IN_MS)
            }
            "cancel" -> {
                signingIn?.let { handler.removeCallbacks(it) }
                signingIn = null
                account("signed-out", error = "cancelled")
            }
            "connect" -> tunnelUp()
            "sign-out" -> {
                signedIn = false
                account("signed-out")
            }
            "remove-device" -> {
                signedIn = false
                account("removing")
                handler.postDelayed({
                    enrolled = false
                    log("device removed")
                    account("signed-out")
                }, SIGN_IN_MS)
            }
            // disconnect: the host stopped the tunnel; it stays down
        }
    }

    private fun tunnelUp() {
        val store = ProfileStore(context)
        val name = store.names().firstOrNull()
        val profile = name?.let { store.get(it) }
        if (profile == null) {
            log("the pretend controller has no profile yet")
            return
        }
        link.send(Message.request("tunnel-up", id(), body = profile))
    }

    private fun account(state: String, message: String? = null, error: String? = null) {
        link.send(Message.request("account-set", id(),
            "state" to state,
            "enrolled" to if (enrolled) "1" else "0",
            "user" to if (state == "signed-in") USER else null,
            "organisation" to ORGANISATION,
            "message" to message,
            "error" to error))
    }

    private fun log(text: String) = link.send(Message.request("log", id(), "text" to text))

    private fun id() = (nextId++).toString()

    private companion object {
        init {
            System.loadLibrary("uvpn")
        }

        /** From the flavour's native code (native/stub.c) */
        @JvmStatic external fun openssl(): String

        const val TAG = "StubProvider"
        const val SIGN_IN_MS = 1000L
        const val USER = "demo@example.com"
        const val ORGANISATION = "Example"
    }
}
