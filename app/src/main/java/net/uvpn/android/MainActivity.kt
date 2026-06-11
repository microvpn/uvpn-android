// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Minimal M1 UI: paste/edit an OpenVPN-style profile (uvpn's lenient
 * parser takes stock .ovpn content unmodified, inline blocks included),
 * connect/disconnect, watch the live log.  Profile management and .ovpn
 * import land with M2.
 */
class MainActivity : Activity() {

    private lateinit var config: EditText
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView

    private val sample = """
        # paste your OpenVPN client profile here (uvpn ignores
        # unsupported options, so a stock .ovpn works as-is)
        client
        dev tun0
        remote 10.0.2.2 1194
        # <ca> ... </ca>
        # <cert> ... </cert>
        # <key> ... </key>
        # <tls-crypt> ... </tls-crypt>
        # or: peer-fingerprint SHA256:...
        keepalive 10 60
    """.trimIndent()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }

        config = EditText(this).apply {
            setText(sample)
            textSize = 12f
            setHorizontallyScrolling(true)
        }
        root.addView(config, LinearLayout.LayoutParams(MATCH_PARENT, 0, 2f))

        val buttons = LinearLayout(this)
        val connect = Button(this).apply {
            text = "Connect"
            setOnClickListener { prepareAndConnect() }
        }
        val disconnect = Button(this).apply {
            text = "Disconnect"
            setOnClickListener {
                startService(serviceIntent(UvpnVpnService.ACTION_DISCONNECT))
            }
        }
        buttons.addView(connect, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        buttons.addView(disconnect, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(buttons)

        logView = TextView(this).apply { textSize = 10f; typeface = android.graphics.Typeface.MONOSPACE }
        logScroll = ScrollView(this)
        logScroll.addView(logView)
        root.addView(logScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 3f))

        setContentView(root)

        UvpnVpnService.logSink = { line ->
            runOnUiThread {
                logView.append(line + "\n")
                logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }

        // Headless/CI hook: `adb shell am start ... --es config_b64 <blob>`
        // injects a profile and connects immediately (VPN consent must be
        // pre-granted, e.g. `appops set net.uvpn.android ACTIVATE_VPN allow`).
        intent.getStringExtra("config_b64")?.let { blob ->
            config.setText(String(android.util.Base64.decode(blob, android.util.Base64.DEFAULT)))
            prepareAndConnect()
        }
    }

    private fun prepareAndConnect() {
        val consent = VpnService.prepare(this)
        if (consent != null) {
            startActivityForResult(consent, 1)
        } else {
            onActivityResult(1, RESULT_OK, null)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK) {
            startForegroundService(
                serviceIntent(UvpnVpnService.ACTION_CONNECT)
                    .putExtra(UvpnVpnService.EXTRA_CONFIG, config.text.toString())
            )
        }
    }

    private fun serviceIntent(action: String) =
        Intent(this, UvpnVpnService::class.java).setAction(action)
}
