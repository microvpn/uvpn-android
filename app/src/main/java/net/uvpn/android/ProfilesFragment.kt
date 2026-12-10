// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.view.LayoutInflater
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.fragment.app.Fragment
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import net.uvpn.android.databinding.FragmentProfilesBinding
import net.uvpn.android.databinding.ItemProfileBinding
import net.uvpn.android.databinding.SheetProfileBinding

/** The profiles card of the main screen: tapping a row makes it the profile
 *  Connect uses; ⋮ or a long press opens its actions (connect, edit,
 *  options, home-screen shortcut, rename, delete); "Add a profile…" imports
 *  an .ovpn file or starts a new one. */
class ProfilesFragment : Fragment() {

    private var _b: FragmentProfilesBinding? = null
    private val b get() = _b!!
    private lateinit var store: ProfileStore
    private var shown: List<String>? = null
    private val rows = mutableListOf<ItemProfileBinding>()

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
        importPicker.launch(Intent.createChooser(pick, getString(R.string.select_profile_file)))
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, s: Bundle?
    ): View {
        _b = FragmentProfilesBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, s: Bundle?) {
        store = ProfileStore(requireContext())
        b.addProfile.setOnClickListener { showAddMenu(it) }
        UvpnState.selectedProfile.observe(viewLifecycleOwner) { refresh() }
    }

    override fun onResume() {
        super.onResume()
        refresh() // picks up edits made in the editor / elsewhere
    }

    private fun refresh() {
        if (_b == null) return
        val names = store.names()
        val selected = UvpnState.selectedProfile.value ?: names.firstOrNull()
        // same profiles: update in place, keeping focus on the tapped row
        if (names != shown) {
            shown = names
            rows.clear()
            b.profilesRows.removeAllViews()
            names.forEachIndexed { i, name ->
                if (i > 0) layoutInflater.inflate(R.layout.item_separator, b.profilesRows)
                val row = ItemProfileBinding.inflate(layoutInflater, b.profilesRows, true)
                row.profileName.text = name
                row.profileRow.setOnClickListener { UvpnState.selectedProfile.value = name }
                row.profileRow.setOnLongClickListener { showActions(name); true }
                row.profileMenu.contentDescription = getString(R.string.profile_actions_for, name)
                row.profileMenu.setOnClickListener { showActions(name) }
                rows.add(row)
            }
        }
        names.forEachIndexed { i, name ->
            val row = rows[i]
            val remote = remotesLabel(requireContext(), store.get(name) ?: "")
                ?: getString(R.string.no_server)
            row.profileRemote.text = remote
            row.profileMark.setRowSelected(name == selected)
            row.profileRow.isSelected = name == selected
            row.profileRow.contentDescription = "$name, $remote"
        }
    }

    fun showAddMenu(anchor: View) {
        PopupMenu(requireContext(), anchor).apply {
            menu.add(0, MENU_IMPORT, 0, R.string.import_ovpn)
            menu.add(0, MENU_NEW, 1, R.string.new_profile)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    MENU_IMPORT -> launchImport()
                    MENU_NEW -> (activity as? MainActivity)?.openEditor(null)
                }
                true
            }
            show()
        }
    }

    /** A profile's actions, in a bottom sheet. */
    private fun showActions(name: String) {
        val main = activity as? MainActivity ?: return
        val dialog = BottomSheetDialog(requireContext())
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        val sheet = SheetProfileBinding.inflate(layoutInflater)
        sheet.sheetName.text = name
        sheet.sheetRemote.text = remotesLabel(requireContext(), store.get(name) ?: "")
            ?: getString(R.string.no_server)
        sheet.sheetMark.setRowSelected(name == UvpnState.selectedProfile.value)

        fun act(v: TextView, f: () -> Unit) {
            v.setOnClickListener { dialog.dismiss(); f() }
            v.announceAsButton()
        }
        act(sheet.actConnect) { main.requestConnect(name) }
        act(sheet.actEdit) { main.openEditor(name) }
        act(sheet.actOptions) {
            startActivity(Intent(requireContext(), ProfileOptionsActivity::class.java)
                .putExtra(ProfileOptionsActivity.EXTRA_NAME, name))
        }
        act(sheet.actHome) { addToHome(name) }
        act(sheet.actRename) {
            promptName(name) { newName ->
                if (newName == name) return@promptName
                if (store.get(newName) != null) {
                    toast(getString(R.string.profile_exists, newName))
                    return@promptName
                }
                store.rename(name, newName)
                if (UvpnState.selectedProfile.value == name)
                    UvpnState.selectedProfile.value = newName
                refresh()
            }
        }
        act(sheet.actDelete) { confirmDelete(name) }
        dialog.setContentView(sheet.root)
        dialog.show()
    }

    /** Ask the launcher to pin a home-screen icon that connects directly to
     *  @name (taps the non-exported ShortcutActivity, which hands the name to
     *  MainActivity in-process). */
    private fun addToHome(name: String) {
        val ctx = requireContext()
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(ctx)) {
            toast(getString(R.string.shortcuts_unsupported))
            return
        }
        val intent = Intent(ctx, ShortcutActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(ShortcutActivity.EXTRA_PROFILE, name)
        }
        val shortcut = ShortcutInfoCompat.Builder(ctx, "connect-$name")
            .setShortLabel(name)
            .setLongLabel(getString(R.string.shortcut_long_label, name))
            .setIcon(IconCompat.createWithResource(ctx, R.drawable.ic_shortcut_vpn))
            .setIntent(intent)
            .build()
        // the launcher shows its own "add to home screen?" confirmation
        ShortcutManagerCompat.requestPinShortcut(ctx, shortcut, null)
    }

    private fun confirmDelete(name: String) {
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.delete_profile_title, name))
            .setPositiveButton(R.string.action_delete) { _, _ ->
                store.delete(name)
                if (UvpnState.selectedProfile.value == name)
                    UvpnState.selectedProfile.value = store.names().firstOrNull()
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun promptName(initial: String, done: (String) -> Unit) {
        val edit = EditText(requireContext()).apply { setText(initial) }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(requireContext()).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(edit)
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.profile_name)
            .setView(box)
            .setPositiveButton(R.string.ok) { _, _ ->
                edit.text.toString().trim().takeIf { it.isNotEmpty() }?.let(done)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun importUri(uri: Uri) {
        val text = requireContext().contentResolver.openInputStream(uri)
            ?.bufferedReader()?.readText()
        if (text.isNullOrBlank()) {
            toast(getString(R.string.file_unreadable)); return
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

    private companion object {
        const val MENU_IMPORT = 1
        const val MENU_NEW = 2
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
fun remotesLabel(ctx: Context, config: String): String? {
    val r = remotes(config)
    return when {
        r.isEmpty() -> null
        r.size == 1 -> r[0]
        else -> ctx.getString(R.string.remotes_more, r[0], r.size - 1)
    }
}
