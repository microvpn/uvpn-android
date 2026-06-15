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
            names.map { it to firstRemote(store.get(it) ?: "") },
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
        PopupMenu(requireContext(), anchor).apply {
            menu.add("Connect")
            menu.add("Edit")
            menu.add("Rename")
            menu.add("Delete")
            setOnMenuItemClickListener { item ->
                when (item.title) {
                    "Connect" -> (activity as? MainActivity)?.requestConnect(name)
                    "Edit" -> (activity as? MainActivity)?.openEditor(name)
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

/** First `remote HOST [PORT]` of a config, for the list subtitle. */
fun firstRemote(config: String): String? {
    for (raw in config.lineSequence()) {
        val l = raw.trim()
        if (l.startsWith("remote ")) {
            val p = l.split(Regex("\\s+"))
            if (p.size >= 2) return p[1] + (if (p.size >= 3) ":${p[2]}" else "")
        }
    }
    return null
}
