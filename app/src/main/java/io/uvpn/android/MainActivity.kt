// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import io.uvpn.android.databinding.ActivityMainBinding

/**
 * The one screen: the logo as status orb, the profile and its status, the
 * one action that fits the state, then the profiles (disconnected) or the
 * session.  Owns everything that needs an Activity: the VPN consent flow
 * and the credentials prompt for bare `auth-user-pass` profiles.
 *
 * This activity is exported (launcher entry), so it trusts NO intent
 * extras: any app can start it.  Shell/CI control (import, connect,
 * disconnect) goes through the DUMP-guarded [ControlReceiver].
 */
class MainActivity : AppCompatActivity() {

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

    private val managedConsent = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result -> ProviderHost.consented(result.resultCode == RESULT_OK) }

    // Android 13+: the foreground-service notification is suppressed
    // without this runtime grant, so the ongoing "connected" notification
    // would never appear.
    private val notifPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* result irrelevant; the FGS runs either way */ }

    // a sign-in prompt is out: shown in the status until the session settles
    private var signInPending = false

    // the status last announced to accessibility services
    private var lastPhase: Phase? = null
    private var lastSignIn = false

    // drives the uptime and the "…" of busy states
    private val ticker = Handler(Looper.getMainLooper())
    private var managedScreen: ManagedScreen? = null
    private var dots = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.content.padForSystemBars()
        store = ProfileStore(this)
        signInPending = savedInstanceState?.getBoolean(KEY_SIGN_IN) ?: false
        ProviderHost.start(this)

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

        binding.primaryButton.setOnClickListener { onPrimary() }
        if (ProviderHost.managed) {
            binding.signOut.text = FlavourTexts["sign_out"]
            binding.removeDevice.text = FlavourTexts["remove_device"]
            binding.signOut.setOnClickListener { ProviderHost.press("sign-out") }
            binding.removeDevice.setOnClickListener { confirmRemoveDevice() }
            binding.signOut.announceAsButton()
            binding.removeDevice.announceAsButton()
            ProviderHost.status.observe(this) { render() }
            // the provider's profile waits for the user's VPN consent
            ProviderHost.consentNeeded.observe(this) { needed ->
                if (!needed) return@observe
                val intent = VpnService.prepare(this)
                if (intent == null) ProviderHost.consented(true) else managedConsent.launch(intent)
            }
        }
        binding.showLog.setOnClickListener {
            startActivity(Intent(this, LogActivity::class.java))
        }
        binding.showLog.announceAsButton()
        UvpnState.state.observe(this) {
            if (it != UvpnVpnService.State.CONNECTING) signInPending = false
            render()
        }
        UvpnState.stateDetail.observe(this) { render() }
        UvpnState.selectedProfile.observe(this) { render() }
        UvpnState.activeProfiles.observe(this) { render() }
        UvpnState.info.observe(this) { render() }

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

        handleShortcutConnect()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShortcutConnect()
    }

    /**
     * Home-screen shortcut tap: connect to the named profile, then drop the
     * app to the background once the tunnel is up.  The name comes from the
     * non-exported [ShortcutActivity] through [UvpnState], never from this
     * (exported) activity's intent extras.
     */
    private fun handleShortcutConnect() {
        UvpnState.takeShortcutConnect()?.let { name ->
            UvpnState.selectedProfile.value = name
            backgroundOnConnect = true
            requestConnect(name)
        }
    }

    override fun onStart() {
        super.onStart()
        render() // profiles may have changed in the editor
    }

    override fun onStop() {
        ticker.removeCallbacksAndMessages(null)
        super.onStop()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putBoolean(KEY_SIGN_IN, signInPending)
    }

    // --- the status and the one action ---

    private enum class Phase { NO_PROFILES, IDLE, CONNECTING, CONNECTED, DISCONNECTING }

    private fun phase(): Phase {
        val state = UvpnState.state.value ?: UvpnVpnService.State.DISCONNECTED
        return when (state) {
            UvpnVpnService.State.CONNECTED -> Phase.CONNECTED
            UvpnVpnService.State.CONNECTING,
            UvpnVpnService.State.RECONNECTING -> Phase.CONNECTING
            UvpnVpnService.State.DISCONNECTED -> when {
                UvpnState.stateDetail.value == "disconnecting" -> Phase.DISCONNECTING
                !ProviderHost.managed && store.names().isEmpty() -> Phase.NO_PROFILES
                else -> Phase.IDLE
            }
        }
    }

    /** The profile the screen is about: the session's while one runs, else
     *  the one Connect would use. */
    private fun profile(): String? =
        UvpnState.activeProfiles.value?.firstOrNull()
            ?: UvpnState.selectedProfile.value
            ?: store.names().firstOrNull()

    private fun render() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (ProviderHost.managed) return renderManaged()
        val phase = phase()
        binding.orb.mode = when (phase) {
            Phase.CONNECTED -> DiamondLogoView.Mode.CONNECTED
            Phase.CONNECTING, Phase.DISCONNECTING -> DiamondLogoView.Mode.CONNECTING
            else -> DiamondLogoView.Mode.IDLE
        }
        binding.title.text = if (phase == Phase.NO_PROFILES) getString(R.string.no_profiles) else profile()

        when (phase) {
            Phase.NO_PROFILES -> setPrimary(getString(R.string.add_profile), accent = true)
            Phase.IDLE -> setPrimary(getString(R.string.connect), accent = true)
            Phase.CONNECTING -> setPrimary(getString(R.string.cancel), accent = false)
            Phase.CONNECTED -> setPrimary(getString(R.string.disconnect), accent = false)
            Phase.DISCONNECTING -> setPrimary(getString(R.string.disconnecting_ellipsis), accent = false,
                enabled = false)
        }

        val idle = phase == Phase.IDLE || phase == Phase.NO_PROFILES
        binding.profilesSection.visibility = if (phase == Phase.IDLE) View.VISIBLE else View.GONE
        binding.sessionSection.visibility = if (idle) View.GONE else View.VISIBLE

        ticker.removeCallbacksAndMessages(null)
        tick()
        // say the status once per change, not at each tick
        if (phase != lastPhase || signInPending != lastSignIn) {
            if (lastPhase != null)
                binding.subtitle.announceForAccessibility(
                    binding.subtitle.contentDescription ?: binding.subtitle.text)
            lastPhase = phase
            lastSignIn = signInPending
        }
    }

    /** The status line; re-run every 400 ms for the dots of a busy state
     *  and every second for the uptime. */
    private fun tick() {
        val sub = binding.subtitle
        sub.setTextColor(getColor(R.color.text_dim))
        sub.contentDescription = null
        val state = UvpnState.state.value
        when (phase()) {
            Phase.NO_PROFILES -> sub.text = getString(R.string.status_add_profile)
            Phase.IDLE -> sub.text = UvpnState.stateDetail.value
                ?.takeIf { it.isNotEmpty() }
                ?.let { getString(R.string.status_not_connected_detail, it) }
                ?: getString(R.string.status_not_connected)
            Phase.DISCONNECTING -> busy(getString(R.string.status_disconnecting))
            Phase.CONNECTING -> when {
                signInPending -> {
                    sub.text = getString(R.string.status_sign_in_needed)
                    sub.setTextColor(getColor(R.color.warn))
                }
                state == UvpnVpnService.State.RECONNECTING -> busy(getString(R.string.status_reconnecting))
                else -> busy(getString(R.string.status_connecting))
            }
            Phase.CONNECTED -> {
                val since = UvpnState.info.value?.connectedSinceMs
                val uptime = since?.let { formatDuration((System.currentTimeMillis() - it) / 1000) }
                // a mesh is up as soon as its tun is: say how many peers are
                val up = if (sessionHasMesh()) UvpnState.peers.value.orEmpty()
                    .count { it.status.state == PeerStatus.State.UP } else null
                sub.text = when {
                    up != null && uptime != null ->
                        getString(R.string.status_connected_peers_since, up, uptime)
                    up != null -> getString(R.string.status_connected_peers, up)
                    uptime != null -> getString(R.string.status_connected_since, uptime)
                    else -> getString(R.string.status_connected)
                }
                ticker.postDelayed({ tick() }, 1000)
            }
        }
    }

    /** "base" plus 1-3 cycling dots; the missing dots are drawn but
     *  transparent, so the centred text does not shift as they cycle. */
    private fun busy(base: String) {
        dots = dots % 3 + 1
        val s = SpannableString("$base...")
        s.setSpan(ForegroundColorSpan(Color.TRANSPARENT), base.length + dots, s.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        binding.subtitle.text = s
        binding.subtitle.contentDescription = "$base…"
        ticker.postDelayed({ tick() }, 400)
    }

    private fun setPrimary(label: String, accent: Boolean, enabled: Boolean = true) {
        val btn = binding.primaryButton
        btn.text = label
        btn.isEnabled = enabled
        if (accent) {
            btn.backgroundTintList = ColorStateList.valueOf(getColor(R.color.accent))
            btn.setTextColor(getColor(R.color.on_accent))
            btn.strokeWidth = 0
        } else {
            btn.backgroundTintList = ColorStateList.valueOf(getColor(R.color.neutral_fill))
            btn.setTextColor(getColor(R.color.text))
            btn.strokeColor = ColorStateList.valueOf(getColor(R.color.neutral_border))
            btn.strokeWidth = resources.displayMetrics.density.toInt()
        }
        btn.alpha = if (enabled) 1f else 0.45f
    }

    // --- managed mode: the account, then its tunnel ---

    /** The screen in managed mode: a function of the provider's status
     *  (ManagedScreen), its texts the flavour's */
    private fun renderManaged() {
        val status = ProviderHost.status.value.orEmpty()
        val screen = ManagedScreen.of(status, FlavourTexts.all)
        managedScreen = screen
        binding.orb.mode = when (screen.screen) {
            "connected" -> DiamondLogoView.Mode.CONNECTED
            "connecting", "disconnecting" -> DiamondLogoView.Mode.CONNECTING
            else -> DiamondLogoView.Mode.IDLE
        }
        binding.title.text = status["account-org"]?.let { Clean.text(it, 64, lines = false) }
            ?.ifEmpty { null } ?: getString(R.string.app_name)
        binding.profilesSection.visibility = View.GONE
        binding.sessionSection.visibility =
            if (screen.screen == "connected" || screen.screen == "connecting") View.VISIBLE else View.GONE

        // the first button is the primary one; the account's go under it
        val primary = screen.buttons.firstOrNull { it != "sign_out" && it != "remove_device" }
        binding.primaryButton.visibility = if (primary == null) View.INVISIBLE else View.VISIBLE
        if (primary != null) setPrimary(FlavourTexts[primary], accent = primary == "sign_in" || primary == "connect")
        binding.signOut.visibility = if ("sign_out" in screen.buttons) View.VISIBLE else View.GONE
        binding.removeDevice.visibility = if ("remove_device" in screen.buttons) View.VISIBLE else View.GONE
        binding.accountActions.visibility =
            if (binding.signOut.visibility == View.VISIBLE || binding.removeDevice.visibility == View.VISIBLE)
                View.VISIBLE else View.GONE

        ticker.removeCallbacksAndMessages(null)
        val sub = binding.subtitle
        sub.contentDescription = null
        sub.setTextColor(getColor(if (screen.warning) R.color.warn else R.color.text_dim))
        if (screen.line != null) sub.text = FlavourTexts[screen.line]
        else if (screen.screen == "connected") tick() // the uptime
        else sub.text = ""

        // under: the provider's text, else who is signed in
        val user = status["account-user"]?.let { Clean.text(it, 64, lines = false) }
            .takeIf { screen.screen == "ready" || screen.screen == "connected" }
        binding.accountLine.text = screen.under ?: user.orEmpty()
        binding.accountLine.visibility = if (binding.accountLine.text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    /** The primary button's press: its text key as the provider's action */
    private fun onPrimaryManaged() {
        val primary = managedScreen?.buttons?.firstOrNull { it != "sign_out" && it != "remove_device" } ?: return
        ProviderHost.press(primary.replace('_', '-'))
    }

    private fun confirmRemoveDevice() {
        AlertDialog.Builder(this)
            .setMessage(FlavourTexts["remove_confirm"])
            .setPositiveButton(FlavourTexts["remove_confirm_ok"]) { _, _ -> ProviderHost.press("remove-device") }
            .setNegativeButton(FlavourTexts["cancel"], null)
            .show()
    }

    private fun onPrimary() {
        if (ProviderHost.managed) return onPrimaryManaged()
        when (phase()) {
            Phase.NO_PROFILES -> profiles()?.showAddMenu(binding.primaryButton)
            Phase.IDLE -> profile()?.let { requestConnect(it) }
            Phase.CONNECTING, Phase.CONNECTED -> requestDisconnect()
            Phase.DISCONNECTING -> {}
        }
    }

    private fun profiles() =
        supportFragmentManager.findFragmentById(R.id.profiles_section) as? ProfilesFragment

    // --- public API used by the fragments ---

    fun showConnection() { binding.scroll.smoothScrollTo(0, 0) }

    fun requestConnect(name: String) {
        val config = store.get(name) ?: run {
            toast(getString(R.string.profile_not_found)); return
        }
        // Already connected to other server(s)? Offer to add this profile to
        // the live session instead of replacing it.
        val connected = UvpnState.state.value != UvpnVpnService.State.DISCONNECTED &&
            UvpnState.state.value != null
        val inSession = UvpnState.activeProfiles.value?.contains(name) == true
        if (connected && inSession) {
            toast(getString(R.string.already_in_session, name))
            return
        }
        if (connected && !inSession) {
            // A VPN session is already running.  Offer, in this order, to add
            // the server to it, disconnect and switch, or cancel.  A list (not
            // typed buttons) keeps the actions in exactly this order.
            val actions = arrayOf(getString(R.string.add_to_session),
                getString(R.string.switch_profile), getString(R.string.cancel))
            AlertDialog.Builder(this)
                .setTitle(name)
                .setItems(actions) { d, which ->
                    when (which) {
                        0 -> addToSession(name)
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

    private fun isMesh(name: String) = store.get(name)?.let { ConfigMerge.isMesh(it) } == true

    private fun sessionHasMesh() = UvpnState.activeProfiles.value.orEmpty().any { isMesh(it) }

    /** The session's base profile, used as written (see ConfigMerge.base):
     *  removing it restarts the session.  Every profile in a session that
     *  prompts for credentials has them. */
    private fun sessionBase(): String? {
        val act = UvpnState.activeProfiles.value.orEmpty()
            .mapNotNull { n -> store.get(n)?.let { ConfigMerge.ActiveProfile(n, it) } }
        return ConfigMerge.base(act, act.associate { it.name to ("" to "") })?.name
    }

    /** Add a profile to the running session (no consent needed).  A mesh
     *  profile restarts the session: say so first. */
    fun addToSession(name: String) {
        val add = {
            startService(
                Intent(this, UvpnVpnService::class.java)
                    .setAction(UvpnVpnService.ACTION_ADD)
                    .putExtra(UvpnVpnService.EXTRA_PROFILE, name)
            )
            showConnection()
        }
        if (!isMesh(name)) {
            add()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(name)
            .setMessage(getString(R.string.add_mesh_restart, name))
            .setPositiveButton(R.string.add) { _, _ -> add() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Remove one profile from the running session.  The others stay up,
     *  unless it is the session's base, whose removal restarts it. */
    fun requestRemove(name: String) {
        val msg = if (name == sessionBase()) R.string.remove_from_session_restart
            else R.string.remove_from_session_confirm
        AlertDialog.Builder(this)
            .setTitle(name)
            .setMessage(getString(msg, name))
            .setPositiveButton(R.string.remove) { _, _ ->
                startService(
                    Intent(this, UvpnVpnService::class.java)
                        .setAction(UvpnVpnService.ACTION_REMOVE)
                        .putExtra(UvpnVpnService.EXTRA_PROFILE, name)
                )
            }
            .setNegativeButton(R.string.cancel, null)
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
        val userEdit = EditText(this).apply { hint = getString(R.string.username_hint) }
        val passEdit = EditText(this).apply {
            hint = getString(R.string.password_hint)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(userEdit); box.addView(passEdit)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.credentials_title, name))
            .setView(box)
            .setPositiveButton(R.string.connect) { _, _ ->
                val user = userEdit.text.toString()
                val pass = passEdit.text.toString()
                if (!ConfigMerge.credentialSafe(user) || !ConfigMerge.credentialSafe(pass)) {
                    toast(getString(R.string.credentials_no_line_breaks))
                    return@setPositiveButton
                }
                launchConsent(Pending(name, user, pass))
            }
            .setNegativeButton(R.string.cancel, null)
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
        signInPending = true
        render()
        val extra = pending.extra
        val secs = pending.timeoutSecs
        when {
            // WEB_AUTH:<flags>:<url> - the URL is everything after "flags:"
            extra.startsWith("WEB_AUTH:") -> {
                openUrl(extra.removePrefix("WEB_AUTH:").substringAfter(':', ""))
                toast(getString(R.string.sign_in_in_browser, secs))
            }
            extra.startsWith("OPEN_URL:") -> {
                openUrl(extra.removePrefix("OPEN_URL:"))
                toast(getString(R.string.sign_in_in_browser, secs))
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

    /** Open a server-supplied sign-in URL.  Only http(s): any other scheme
     *  (intent:, file:, content:, a custom app scheme, ...) could make the
     *  server drive arbitrary activities on the device. */
    private fun openUrl(url: String) {
        if (url.isBlank()) return
        val uri = Uri.parse(url.trim())
        val scheme = uri.scheme?.lowercase(java.util.Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            Log.w("UvpnMain", "refusing to open auth URL with scheme '$scheme'")
            toast(getString(R.string.sign_in_link_refused))
            return
        }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, uri)
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            toast(getString(R.string.sign_in_link_failed))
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
        val prompt = challenge.ifBlank { getString(R.string.auth_enter_code) }
        AlertDialog.Builder(this)
            .setTitle(R.string.auth_title)
            .setMessage(if (timeoutSecs > 0)
                getString(R.string.auth_prompt_expires, prompt, timeoutSecs) else prompt)
            .setView(box)
            .setPositiveButton(R.string.auth_submit) { _, _ ->
                UvpnNative.crResponse(edit.text.toString())
                signInPending = false
                render()
            }
            .setNegativeButton(R.string.cancel) { _, _ -> requestDisconnect() }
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

    private companion object {
        const val KEY_SIGN_IN = "sign_in_pending"
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
