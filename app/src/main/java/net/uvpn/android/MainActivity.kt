// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.util.Base64
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * M2 UI: named profiles (import a stock .ovpn — used verbatim, uvpn's
 * parser skips what it doesn't implement — or write one in place),
 * connect/disconnect with a live state header, and the engine log.
 *
 * Headless/CI hooks (used by scripts/emulator-e2e-test.sh):
 *   --es config_b64 <blob> [--es profile <name>]  import + connect
 *   --es action disconnect                        disconnect
 */
class MainActivity : Activity() {

    private lateinit var store: ProfileStore
    private lateinit var listView: ListView
    private lateinit var adapter: ArrayAdapter<String>
    private lateinit var stateView: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private var selected: String? = null
    private var pendingConnect: String? = null // profile name awaiting consent

    private val sample = """
        # New profile: paste/edit OpenVPN client options here.
        # A stock .ovpn works as-is (unknown options are ignored).
        client
        dev tun0
        remote vpn.example.com 1194
        # <ca> ... </ca>  /  peer-fingerprint SHA256:...
        # <cert> ... </cert>
        # <key> ... </key>
        # <tls-crypt> ... </tls-crypt>
        keepalive 10 60
    """.trimIndent()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ProfileStore(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }

        stateView = TextView(this).apply {
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            text = "disconnected"
        }
        root.addView(stateView)

        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_activated_1)
        listView = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_SINGLE
            adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> selected = this@MainActivity.adapter.getItem(pos) }
            setOnItemLongClickListener { _, _, pos, _ ->
                profileMenu(this@MainActivity.adapter.getItem(pos)!!); true
            }
        }
        root.addView(listView, LinearLayout.LayoutParams(MATCH_PARENT, 0, 2f))

        val row1 = LinearLayout(this)
        row1.addView(button("Import") { pickFile() }, weight())
        row1.addView(button("New") { editProfile(null) }, weight())
        root.addView(row1)
        val row2 = LinearLayout(this)
        row2.addView(button("Connect") { connectSelected() }, weight())
        row2.addView(button("Disconnect") {
            startService(serviceIntent(UvpnVpnService.ACTION_DISCONNECT))
        }, weight())
        root.addView(row2)

        logView = TextView(this).apply { textSize = 10f; typeface = Typeface.MONOSPACE }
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
        UvpnVpnService.stateSink = { state, detail ->
            runOnUiThread {
                stateView.text = state.name.lowercase() +
                    if (detail.isNotEmpty()) " — $detail" else ""
            }
        }

        refreshList()
        handleHeadlessExtras(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleHeadlessExtras(intent)
    }

    private fun handleHeadlessExtras(intent: Intent) {
        intent.getStringExtra("config_b64")?.let { blob ->
            val name = intent.getStringExtra("profile") ?: "imported"
            store.put(name, String(Base64.decode(blob, Base64.DEFAULT)))
            refreshList()
            selected = name
            connectSelected()
        }
        if (intent.getStringExtra("action") == "disconnect")
            startService(serviceIntent(UvpnVpnService.ACTION_DISCONNECT))
    }

    // --- profile management ---

    private fun refreshList() {
        adapter.clear()
        adapter.addAll(store.names())
        if (selected == null) selected = store.lastUsed ?: store.names().firstOrNull()
        val pos = store.names().indexOf(selected)
        if (pos >= 0) listView.setItemChecked(pos, true)
    }

    private fun profileMenu(name: String) {
        AlertDialog.Builder(this)
            .setTitle(name)
            .setItems(arrayOf("Edit", "Rename", "Delete")) { _, which ->
                when (which) {
                    0 -> editProfile(name)
                    1 -> promptName(name) { new -> store.rename(name, new); refreshList() }
                    2 -> { store.delete(name); selected = null; refreshList() }
                }
            }
            .show()
    }

    private fun editProfile(name: String?) {
        val edit = EditText(this).apply {
            setText(name?.let { store.get(it) } ?: sample)
            textSize = 12f
            setHorizontallyScrolling(true)
        }
        AlertDialog.Builder(this)
            .setTitle(name ?: "New profile")
            .setView(edit)
            .setPositiveButton("Save") { _, _ ->
                val text = edit.text.toString()
                if (name != null) {
                    store.put(name, text); refreshList()
                } else {
                    promptName("profile") { new -> store.put(new, text); selected = new; refreshList() }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptName(initial: String, done: (String) -> Unit) {
        val edit = EditText(this).apply { setText(initial) }
        AlertDialog.Builder(this)
            .setTitle("Profile name")
            .setView(edit)
            .setPositiveButton("OK") { _, _ ->
                edit.text.toString().trim().takeIf { it.isNotEmpty() }?.let(done)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*" // .ovpn has no registered MIME type
        }
        startActivityForResult(i, REQ_IMPORT)
    }

    private fun importUri(uri: Uri) {
        val text = contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
        if (text.isNullOrBlank()) {
            Toast.makeText(this, "could not read file", Toast.LENGTH_SHORT).show()
            return
        }
        val base = uri.lastPathSegment?.substringAfterLast('/')
            ?.removeSuffix(".ovpn")?.removeSuffix(".conf") ?: "imported"
        promptName(base) { name -> store.put(name, text); selected = name; refreshList() }
    }

    // --- connect flow ---

    private fun connectSelected() {
        val name = selected ?: run {
            Toast.makeText(this, "no profile selected", Toast.LENGTH_SHORT).show()
            return
        }
        pendingConnect = name
        val consent = VpnService.prepare(this)
        if (consent != null) startActivityForResult(consent, REQ_CONSENT)
        else onActivityResult(REQ_CONSENT, RESULT_OK, null)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_CONSENT -> if (resultCode == RESULT_OK) {
                pendingConnect?.let { name -> connectWithCredentials(name) }
                pendingConnect = null
            }
            REQ_IMPORT -> if (resultCode == RESULT_OK)
                data?.data?.let { importUri(it) }
        }
    }

    /** A profile with a bare `auth-user-pass` directive needs credentials
     *  from the user (not persisted; the server's auth-token covers
     *  rekeys/reconnects within the session). */
    private fun connectWithCredentials(name: String) {
        val config = store.get(name) ?: return
        // prompt only when the bare directive has no inline credentials
        val needsCreds = config.lineSequence().any { it.trim() == "auth-user-pass" } &&
            !config.contains("<auth-user-pass>")
        if (!needsCreds) {
            startConnectService(name, null, null)
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 16, 32, 0)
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
                startConnectService(name, userEdit.text.toString(),
                                    passEdit.text.toString())
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startConnectService(name: String, user: String?, pass: String?) {
        val i = serviceIntent(UvpnVpnService.ACTION_CONNECT)
            .putExtra(UvpnVpnService.EXTRA_PROFILE, name)
        if (user != null && pass != null) {
            i.putExtra(UvpnVpnService.EXTRA_USERNAME, user)
            i.putExtra(UvpnVpnService.EXTRA_PASSWORD, pass)
        }
        startForegroundService(i)
    }

    // --- helpers ---

    private fun button(label: String, onClick: (View) -> Unit) =
        Button(this).apply { text = label; setOnClickListener(onClick) }

    private fun weight() = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)

    private fun serviceIntent(action: String) =
        Intent(this, UvpnVpnService::class.java).setAction(action)

    companion object {
        private const val REQ_CONSENT = 1
        private const val REQ_IMPORT = 2
    }
}
