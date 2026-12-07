// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.view.LayoutInflater
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import net.uvpn.android.databinding.FragmentProfilesBinding

/** The Profiles tab: list, import (.ovpn), create/edit/rename/delete, and
 *  connect.  Tapping a profile selects it and jumps to the Connection tab. */
class ProfilesFragment : Fragment() {

    private var _b: FragmentProfilesBinding? = null
    private val b get() = _b!!
    private lateinit var store: ProfileStore
    private lateinit var adapter: ProfileAdapter

    // ACTION_GET_CONTENT (not OpenDocument/ACTION_OPEN_DOCUMENT) so the
    // chooser also offers third-party file managers (CX File Explorer,
    // etc.), not just SAF document providers.  Wrapped in createChooser so
    // the picker is shown even when one app claims the default.
    private val importPicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK)
            result.data?.data?.let { importUri(it) }
    }

    private fun launchImport() {
        val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*" // .ovpn / .conf have no registered MIME type
        }
        importPicker.launch(Intent.createChooser(pick, "Select a profile (.ovpn)"))
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, s: Bundle?
    ): View {
        _b = FragmentProfilesBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, s: Bundle?) {
        store = ProfileStore(requireContext())
        adapter = ProfileAdapter(
            onClick = { name ->
                UvpnState.selectedProfile.value = name
                (activity as? MainActivity)?.requestConnect(name)
            },
            onMenu = { name, anchor -> showMenu(name, anchor) },
        )
        b.profilesList.layoutManager = LinearLayoutManager(requireContext())
        b.profilesList.adapter = adapter
        b.fabAdd.setOnClickListener { showAddMenu(it) }
        UvpnState.selectedProfile.observe(viewLifecycleOwner) { refresh() }
    }

    override fun onResume() {
        super.onResume()
        refresh() // picks up edits made in the editor / elsewhere
    }

    private fun refresh() {
        if (_b == null) return
        val names = store.names()
        b.emptyLabel.visibility = if (names.isEmpty()) View.VISIBLE else View.GONE
        adapter.submit(
            names.map { it to remotesLabel(store.get(it) ?: "") },
            UvpnState.selectedProfile.value
        )
    }

    private fun showAddMenu(anchor: View) {
        PopupMenu(requireContext(), anchor).apply {
            menu.add("Import .ovpn file")
            menu.add("New profile")
            setOnMenuItemClickListener { item ->
                when (item.title) {
                    "Import .ovpn file" -> launchImport()
                    "New profile" -> (activity as? MainActivity)?.openEditor(null)
                }
                true
            }
            show()
        }
    }

    private fun showMenu(name: String, anchor: View) {
        // this profile is the active connection (so offer Disconnect) when
        // the engine is up and it's the selected one
        val active = UvpnState.state.value != UvpnVpnService.State.DISCONNECTED &&
            UvpnState.selectedProfile.value == name
        PopupMenu(requireContext(), anchor).apply {
            menu.add(if (active) "Disconnect" else "Connect")
            menu.add("Edit")
            menu.add("Options")
            menu.add("Add to home")
            menu.add("Rename")
            menu.add("Delete")
            setOnMenuItemClickListener { item ->
                when (item.title) {
                    "Connect" -> (activity as? MainActivity)?.requestConnect(name)
                    "Disconnect" -> (activity as? MainActivity)?.requestDisconnect()
                    "Edit" -> (activity as? MainActivity)?.openEditor(name)
                    "Options" -> startActivity(
                        Intent(requireContext(), ProfileOptionsActivity::class.java)
                            .putExtra(ProfileOptionsActivity.EXTRA_NAME, name))
                    "Add to home" -> addToHome(name)
                    "Rename" -> promptName(name) { newName ->
                        store.rename(name, newName)
                        if (UvpnState.selectedProfile.value == name)
                            UvpnState.selectedProfile.value = newName
                        refresh()
                    }
                    "Delete" -> confirmDelete(name)
                }
                true
            }
            show()
        }
    }

    /** Ask the launcher to pin a home-screen icon that connects directly to
     *  @name (taps the non-exported ShortcutActivity, which hands the name to
     *  MainActivity in-process). */
    private fun addToHome(name: String) {
        val ctx = requireContext()
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(ctx)) {
            toast("launcher does not support home-screen shortcuts")
            return
        }
        val intent = Intent(ctx, ShortcutActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(ShortcutActivity.EXTRA_PROFILE, name)
        }
        val shortcut = ShortcutInfoCompat.Builder(ctx, "connect-$name")
            .setShortLabel(name)
            .setLongLabel("Connect $name")
            .setIcon(IconCompat.createWithResource(ctx, R.drawable.ic_shortcut_vpn))
            .setIntent(intent)
            .build()
        // the launcher shows its own "add to home screen?" confirmation
        ShortcutManagerCompat.requestPinShortcut(ctx, shortcut, null)
    }

    private fun confirmDelete(name: String) {
        AlertDialog.Builder(requireContext())
            .setTitle("Delete \"$name\"?")
            .setPositiveButton("Delete") { _, _ ->
                store.delete(name)
                if (UvpnState.selectedProfile.value == name)
                    UvpnState.selectedProfile.value = store.names().firstOrNull()
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptName(initial: String, done: (String) -> Unit) {
        val edit = EditText(requireContext()).apply { setText(initial) }
        AlertDialog.Builder(requireContext())
            .setTitle("Profile name")
            .setView(edit)
            .setPositiveButton("OK") { _, _ ->
                edit.text.toString().trim().takeIf { it.isNotEmpty() }?.let(done)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun importUri(uri: Uri) {
        val text = requireContext().contentResolver.openInputStream(uri)
            ?.bufferedReader()?.readText()
        if (text.isNullOrBlank()) {
            toast("could not read file"); return
        }
        promptName(displayName(uri)) { name ->
            store.put(name, text)
            UvpnState.selectedProfile.value = name
            refresh()
        }
    }

    /** The file's display name (sans .ovpn/.conf) for the name placeholder.
     *  A content:// URI's last path segment is usually a provider document
     *  id, so query OpenableColumns.DISPLAY_NAME and fall back to it. */
    private fun displayName(uri: Uri): String {
        var name: String? = null
        try {
            requireContext().contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { c ->
                if (c.moveToFirst() && c.columnCount > 0) name = c.getString(0)
            }
        } catch (_: Exception) { /* fall through */ }
        if (name.isNullOrBlank())
            name = uri.lastPathSegment?.substringAfterLast('/')
        return (name ?: "imported")
            .removeSuffix(".ovpn").removeSuffix(".conf").ifBlank { "imported" }
    }

    private fun toast(msg: String) =
        Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }
}

/** Every `remote HOST [PORT]` of a config, as "host:port", in order, whether
 *  top level or inside `<connection>` blocks (uvpn's per-remote credentials),
 *  so multi-server profiles list all their servers. */
fun remotes(config: String): List<String> =
    config.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith("remote ") }
        .mapNotNull {
            val p = it.split(Regex("\\s+"))
            if (p.size >= 2) p[1] + (if (p.size >= 3) ":${p[2]}" else "") else null
        }
        .toList()

/** Compact server label for a profile: "host:port", or "host:port +N more"
 *  when several `<connection>` blocks are present. */
fun remotesLabel(config: String): String? {
    val r = remotes(config)
    return when {
        r.isEmpty() -> null
        r.size == 1 -> r[0]
        else -> "${r[0]} +${r.size - 1} more"
    }
}
