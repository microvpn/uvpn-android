// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import io.uvpn.android.databinding.ActivityProfileOptionsBinding

/**
 * Per-profile options window (opened from the profile menu's "Options" item):
 * two toggles that route all IPv4 / IPv6 traffic through the profile (a
 * `redirect-gateway` directive, [ProfileOptions.toDirectives]), and, for a
 * server profile, one that lets its server use a classical key exchange
 * (`tls-groups`, see [ConfigMerge.buildConfig]).  They are persisted as
 * profile metadata ([ProfileStore.setOptions]) and apply on the next connect.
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
        binding.optionsNonPqc.isChecked = o.allowNonPqc
        // a mesh profile's tls-groups would cover its peers too
        if (store.get(name)?.let { ConfigMerge.isMesh(it) } == true) {
            binding.optionsNonPqc.visibility = View.GONE
            binding.optionsNonPqcHint.visibility = View.GONE
        }

        binding.optionsSave.setOnClickListener { save() }
    }

    private fun save() {
        store.setOptions(name, ProfileOptions(
            binding.optionsRedirectV4.isChecked,
            binding.optionsRedirectV6.isChecked,
            binding.optionsNonPqc.isChecked,
        ))
        // Options take effect on the next connect; hint if this profile is the
        // live one.
        val live = UvpnState.state.value != UvpnVpnService.State.DISCONNECTED &&
            name in UvpnState.activeProfiles.value.orEmpty()
        val msg = if (live) getString(R.string.options_reconnect_note)
            else getString(R.string.saved)
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        finish()
    }
}
