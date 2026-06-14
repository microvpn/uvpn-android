// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.LayoutInflater
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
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

    private val importPicker = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { importUri(it) } }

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
                    "Import .ovpn file" -> importPicker.launch(arrayOf("*/*"))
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
        val base = uri.lastPathSegment?.substringAfterLast('/')
            ?.removeSuffix(".ovpn")?.removeSuffix(".conf") ?: "imported"
        promptName(base) { name ->
            store.put(name, text)
            UvpnState.selectedProfile.value = name
            refresh()
        }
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
