// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.viewpager2.adapter.FragmentStateAdapter
import com.google.android.material.tabs.TabLayoutMediator
import net.uvpn.android.databinding.ActivityMainBinding

/**
 * Hosts the three tabs (Connection / Profiles / Log) and owns everything
 * that needs an Activity: the VPN consent flow, the credentials prompt for
 * bare `auth-user-pass` profiles, and the headless/CI intent hooks.
 *
 * CI hooks (scripts/emulator-e2e-test.sh):
 *   --es config_b64 <blob> [--es profile <name>]   import + connect
 *   --es action disconnect                          disconnect
 */
class MainActivity : AppCompatActivity() {

    companion object {
        // home-screen shortcut: connect directly to this profile on launch
        const val EXTRA_CONNECT_PROFILE = "connect_profile"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: ProfileStore

    private data class Pending(val name: String, val user: String?, val pass: String?)
    private var pending: Pending? = null

    // set when launched from a home-screen shortcut: background on connect
    private var backgroundOnConnect = false

    private val consent = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) pending?.let { startConnect(it) }
        pending = null
    }

    // Android 13+: the foreground-service notification is suppressed
    // without this runtime grant, so the ongoing "connected" notification
    // would never appear.
    private val notifPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* result irrelevant; the FGS runs either way */ }

    private val titles by lazy {
        arrayOf(
            getString(R.string.tab_connection),
            getString(R.string.tab_profiles),
            getString(R.string.tab_log),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        store = ProfileStore(this)

        if (UvpnState.selectedProfile.value == null)
            UvpnState.selectedProfile.value = store.lastUsed ?: store.names().firstOrNull()

        // Clear a stale connection notification if we open while not
        // connected — e.g. the OS killed the service without a clean
        // teardown and left its foreground notification behind.
        if (UvpnState.state.value == UvpnVpnService.State.DISCONNECTED)
            getSystemService(NotificationManager::class.java).cancel(1)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        binding.pager.adapter = object : FragmentStateAdapter(this) {
            override fun getItemCount() = 3
            override fun createFragment(position: Int): Fragment = when (position) {
                0 -> ConnectionFragment()
                1 -> ProfilesFragment()
                else -> LogFragment()
            }
        }
        TabLayoutMediator(binding.tabs, binding.pager) { tab, pos ->
            tab.text = titles[pos]
        }.attach()

        // When launched from a home-screen shortcut, get out of the way
        // once connected — send the app to the background so the user
        // returns to where they were.  Only acts on a shortcut launch
        // (backgroundOnConnect), and only on CONNECTED.  We deliberately
        // do NOT clear the flag on DISCONNECTED: the observer becomes
        // active (and replays the current value) at onStart, which on a
        // cold launch is the stale DISCONNECTED from before the connect
        // even starts — clearing there would defeat the whole thing.  A
        // failed connect just leaves the app in the foreground.
        UvpnState.state.observe(this) { st ->
            if (backgroundOnConnect && st == UvpnVpnService.State.CONNECTED) {
                backgroundOnConnect = false
                moveTaskToBack(true)
            }
        }

        // Off-band auth: open the browser (WEB_AUTH/OPEN_URL) or prompt for a
        // code (CR_TEXT).  Cleared once handled so it does not re-fire.
        UvpnState.authPending.observe(this) { pending ->
            if (pending != null) handleAuthPending(pending)
        }

        // One-off messages (e.g. a rejected "add to session").
        UvpnState.transientMessage.observe(this) { msg ->
            if (msg != null) { toast(msg); UvpnState.transientMessage.value = null }
        }

        handleHeadlessExtras(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleHeadlessExtras(intent)
    }

    private fun handleHeadlessExtras(intent: Intent) {
        intent.getStringExtra("config_b64")?.let { blob ->
            val name = intent.getStringExtra("profile") ?: "imported"
            store.put(name, String(Base64.decode(blob, Base64.DEFAULT)))
            UvpnState.selectedProfile.value = name
            requestConnect(name)
        }
        // home-screen shortcut tap: connect to the named profile, then
        // drop the app to the background once the tunnel is up
        intent.getStringExtra(EXTRA_CONNECT_PROFILE)?.let { name ->
            UvpnState.selectedProfile.value = name
            backgroundOnConnect = true
            requestConnect(name)
        }
        if (intent.getStringExtra("action") == "disconnect")
            requestDisconnect()
    }

    // --- public API used by the fragments ---

    fun showConnection() { binding.pager.currentItem = 0 }

    fun requestConnect(name: String) {
        val config = store.get(name) ?: run {
            toast("profile not found"); return
        }
        // Already connected to other server(s)? Offer to add this profile to
        // the live session instead of replacing it.
        val connected = UvpnState.state.value != UvpnVpnService.State.DISCONNECTED &&
            UvpnState.state.value != null
        val inSession = UvpnState.activeProfiles.value?.contains(name) == true
        if (connected && inSession) {
            toast("\"$name\" is already in the session")
            return
        }
        if (connected && !inSession) {
            // A VPN session is already running.  Offer, in this order, to add
            // the server to it, disconnect and switch, or cancel.  A list (not
            // typed buttons) keeps the actions in exactly this order.
            val actions = arrayOf("Add to session", "Switch", "Cancel")
            AlertDialog.Builder(this)
                .setTitle(name)
                .setItems(actions) { d, which ->
                    when (which) {
                        0 -> requestAdd(name)
                        1 -> startConnectFlow(name, config)
                        else -> d.dismiss()
                    }
                }
                .show()
            return
        }
        startConnectFlow(name, config)
    }

    private fun startConnectFlow(name: String, config: String) {
        UvpnState.selectedProfile.value = name
        val needsCreds = config.lineSequence().any { it.trim() == "auth-user-pass" } &&
            !config.contains("<auth-user-pass>")
        if (needsCreds) promptCredentials(name) else launchConsent(Pending(name, null, null))
    }

    /** Add a profile's server to the running session (no consent needed). */
    private fun requestAdd(name: String) {
        startService(
            Intent(this, UvpnVpnService::class.java)
                .setAction(UvpnVpnService.ACTION_ADD)
                .putExtra(UvpnVpnService.EXTRA_PROFILE, name)
        )
        showConnection()
    }

    /** Remove one profile's server from the running session (keeps the rest). */
    fun requestRemove(name: String) {
        AlertDialog.Builder(this)
            .setTitle(name)
            .setMessage("Remove \"$name\" from the session? The other servers stay connected.")
            .setPositiveButton("Remove") { _, _ ->
                startService(
                    Intent(this, UvpnVpnService::class.java)
                        .setAction(UvpnVpnService.ACTION_REMOVE)
                        .putExtra(UvpnVpnService.EXTRA_PROFILE, name)
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun requestDisconnect() {
        startService(
            Intent(this, UvpnVpnService::class.java)
                .setAction(UvpnVpnService.ACTION_DISCONNECT)
        )
    }

    fun openEditor(name: String?) {
        startActivity(
            Intent(this, EditorActivity::class.java)
                .putExtra(EditorActivity.EXTRA_NAME, name)
        )
    }

    // --- connect plumbing ---

    private fun promptCredentials(name: String) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        val userEdit = EditText(this).apply { hint = "username" }
        val passEdit = EditText(this).apply {
            hint = "password"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(userEdit); box.addView(passEdit)
        AlertDialog.Builder(this)
            .setTitle("Credentials for $name")
            .setView(box)
            .setPositiveButton("Connect") { _, _ ->
                launchConsent(Pending(name, userEdit.text.toString(), passEdit.text.toString()))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Handle a server off-band auth request (the raw INFO_PRE payload).
     * WEB_AUTH/OPEN_URL open the URL in a browser; CR_TEXT prompts for a
     * code that is sent back via [UvpnNative.crResponse].  Cleared once
     * handled so the observer does not re-fire on rotation.
     */
    private fun handleAuthPending(pending: UvpnState.AuthPending) {
        UvpnState.authPending.value = null
        val extra = pending.extra
        val secs = pending.timeoutSecs
        when {
            // WEB_AUTH:<flags>:<url> - the URL is everything after "flags:"
            extra.startsWith("WEB_AUTH:") -> {
                openUrl(extra.removePrefix("WEB_AUTH:").substringAfter(':', ""))
                toast("Complete sign-in in your browser within ${secs}s")
            }
            extra.startsWith("OPEN_URL:") -> {
                openUrl(extra.removePrefix("OPEN_URL:"))
                toast("Complete sign-in in your browser within ${secs}s")
            }
            // CR_TEXT:<flags>:<challenge>
            extra.startsWith("CR_TEXT:") -> {
                val body = extra.removePrefix("CR_TEXT:")
                val flags = body.substringBefore(':', "")
                val challenge = body.substringAfter(':', "")
                promptCrText(flags.contains('E'), challenge, secs)
            }
        }
    }

    private fun openUrl(url: String) {
        if (url.isBlank()) return
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            toast("cannot open $url")
        }
    }

    private fun promptCrText(echo: Boolean, challenge: String, timeoutSecs: Int) {
        val edit = EditText(this).apply {
            inputType = if (echo) android.text.InputType.TYPE_CLASS_TEXT
                else android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
            addView(edit)
        }
        val prompt = challenge.ifBlank { "Enter your code" }
        AlertDialog.Builder(this)
            .setTitle("Authentication")
            .setMessage(if (timeoutSecs > 0) "$prompt\n(expires in ${timeoutSecs}s)" else prompt)
            .setView(box)
            .setPositiveButton("Submit") { _, _ ->
                UvpnNative.crResponse(edit.text.toString())
            }
            .setNegativeButton("Cancel") { _, _ -> requestDisconnect() }
            .show()
    }

    private fun launchConsent(p: Pending) {
        pending = p
        val intent = VpnService.prepare(this)
        if (intent != null) {
            consent.launch(intent)
        } else {
            startConnect(p); pending = null
        }
    }

    private fun startConnect(p: Pending) {
        val i = Intent(this, UvpnVpnService::class.java)
            .setAction(UvpnVpnService.ACTION_CONNECT)
            .putExtra(UvpnVpnService.EXTRA_PROFILE, p.name)
        if (p.user != null && p.pass != null) {
            i.putExtra(UvpnVpnService.EXTRA_USERNAME, p.user)
            i.putExtra(UvpnVpnService.EXTRA_PASSWORD, p.pass)
        }
        startForegroundService(i)
        showConnection()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
