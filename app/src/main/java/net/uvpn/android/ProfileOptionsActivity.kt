// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import net.uvpn.android.databinding.ActivityProfileOptionsBinding

/**
 * Per-profile options window (opened from the profile menu's "Options" item).
 * Currently two toggles that route all IPv4 / IPv6 traffic through the
 * profile: they are persisted as profile metadata ([ProfileStore.setOptions])
 * and turned into a `redirect-gateway` directive when the profile connects
 * ([ProfileOptions.toDirectives]).  Options apply on the next connect.
 */
class ProfileOptionsActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_NAME = "name"
    }

    private lateinit var binding: ActivityProfileOptionsBinding
    private lateinit var store: ProfileStore
    private lateinit var name: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityProfileOptionsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.padForSystemBars()
        store = ProfileStore(this)

        val n = intent.getStringExtra(EXTRA_NAME)
        if (n == null) { finish(); return }
        name = n
        binding.optionsToolbar.title = "${getString(R.string.options_title)}: $name"
        binding.optionsToolbar.setNavigationOnClickListener { finish() }

        val o = store.options(name)
        binding.optionsRedirectV4.isChecked = o.redirectV4
        binding.optionsRedirectV6.isChecked = o.redirectV6

        binding.optionsSave.setOnClickListener { save() }
    }

    private fun save() {
        store.setOptions(name, ProfileOptions(
            binding.optionsRedirectV4.isChecked,
            binding.optionsRedirectV6.isChecked,
        ))
        // Options take effect on the next connect; hint if this profile is the
        // live one.
        val live = UvpnState.state.value != UvpnVpnService.State.DISCONNECTED &&
            UvpnState.selectedProfile.value == name
        val msg = if (live) getString(R.string.options_reconnect_note)
            else getString(R.string.saved)
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        finish()
    }
}
