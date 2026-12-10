// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import net.uvpn.android.databinding.ActivityEditorBinding

/**
 * Full-screen config editor: create a new profile or edit an existing one.
 * The body is raw OpenVPN-style config text — uvpn's lenient parser takes
 * stock .ovpn content (inline <ca>/<cert>/<key>/<tls-crypt> blocks
 * included) unmodified.
 */
class EditorActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_NAME = "name" // null = new profile
    }

    private lateinit var binding: ActivityEditorBinding
    private lateinit var store: ProfileStore
    private var originalName: String? = null

    private val sample = """
        # OpenVPN-compatible client config — a stock .ovpn works as-is
        # (unknown options are ignored).
        client
        dev tun0
        remote vpn.example.com 1194
        # peer-fingerprint SHA256:...   (or <ca>...</ca>)
        # <cert> ... </cert>
        # <key> ... </key>
        # <tls-crypt> ... </tls-crypt>
        # auth-user-pass               (prompts for credentials)
        keepalive 10 60

        # Several servers at once?  Give each its own <connection> block
        # (replaces the bare 'remote' above).  The global <cert>/<key> apply
        # to all; each block pins its server and may use its own tls-crypt:
        # <connection>
        # remote vpn1.example.com 1194
        # peer-fingerprint SHA256:...
        # tls-crypt <base64-key>        (optional; else the global one)
        # </connection>
        # <connection>
        # remote vpn2.example.com 1194
        # peer-fingerprint SHA256:...
        # </connection>
    """.trimIndent()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.padForSystemBars()
        store = ProfileStore(this)

        val name = intent.getStringExtra(EXTRA_NAME)
        originalName = name
        binding.editorToolbar.title =
            getString(if (name != null) R.string.edit_profile else R.string.new_profile)
        binding.editorToolbar.setNavigationOnClickListener { finish() }

        if (name != null) {
            binding.editorName.setText(name)
            binding.editorBody.setText(store.get(name) ?: "")
        } else {
            binding.editorBody.setText(sample)
        }

        binding.editorSave.setOnClickListener { save() }
    }

    private fun save() {
        val name = binding.editorName.text.toString().trim()
        val body = binding.editorBody.text.toString()
        if (name.isEmpty()) {
            Toast.makeText(this, R.string.name_required, Toast.LENGTH_SHORT).show()
            return
        }
        val prev = originalName
        if (prev != null && prev != name) store.delete(prev)
        store.put(name, body)
        UvpnState.selectedProfile.postValue(name)
        Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show()
        finish()
    }
}
