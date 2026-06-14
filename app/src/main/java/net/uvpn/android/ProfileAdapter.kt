// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import net.uvpn.android.databinding.ItemProfileBinding

/** RecyclerView adapter for the profile list. */
class ProfileAdapter(
    private val onClick: (String) -> Unit,
    private val onMenu: (String, View) -> Unit,
) : RecyclerView.Adapter<ProfileAdapter.VH>() {

    private var items: List<Pair<String, String?>> = emptyList() // name -> remote
    private var selected: String? = null

    fun submit(items: List<Pair<String, String?>>, selected: String?) {
        this.items = items
        this.selected = selected
        notifyDataSetChanged()
    }

    inner class VH(val b: ItemProfileBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemProfileBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(b)
    }

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val (name, remote) = items[position]
        h.b.profileName.text = name
        h.b.profileRemote.text = remote ?: "no remote"
        h.b.selectedMarker.visibility =
            if (name == selected) View.VISIBLE else View.INVISIBLE
        h.b.root.setOnClickListener { onClick(name) }
        h.b.profileMenu.setOnClickListener { onMenu(name, it) }
    }
}
