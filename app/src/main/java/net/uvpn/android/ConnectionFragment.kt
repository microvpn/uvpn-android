// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import net.uvpn.android.databinding.FragmentConnectionBinding
import net.uvpn.android.databinding.ItemPeerBinding

/** The session part of the main screen: download and upload now and in
 *  total, the last minute of traffic, and the session's peers. */
class ConnectionFragment : Fragment() {

    private var _b: FragmentConnectionBinding? = null
    private val b get() = _b!!

    // scrolls the graph each second, also while no stats arrive
    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            renderStats(UvpnState.stats.value)
            ticker.postDelayed(this, 1000)
        }
    }

    // peer rows by key, in the order shown; the keys of the open ones
    private var shownKeys: List<String>? = null
    private val rows = mutableListOf<ItemPeerBinding>()
    private val expanded = mutableSetOf<String>()
    private val seen = mutableSetOf<String>()

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, s: Bundle?
    ): View {
        _b = FragmentConnectionBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, s: Bundle?) {
        s?.getStringArrayList(KEY_EXPANDED)?.let { expanded.addAll(it) }
        s?.getStringArrayList(KEY_SEEN)?.let { seen.addAll(it) }
        UvpnState.stats.observe(viewLifecycleOwner) { renderStats(it) }
        UvpnState.peers.observe(viewLifecycleOwner) { renderPeers() }
        UvpnState.activeProfiles.observe(viewLifecycleOwner) { renderPeers() }
        b.addServer.setOnClickListener { chooseServerToAdd() }
        b.addServer.announceAsButton()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putStringArrayList(KEY_EXPANDED, ArrayList(expanded))
        out.putStringArrayList(KEY_SEEN, ArrayList(seen))
    }

    override fun onStart() {
        super.onStart()
        ticker.post(tick)
    }

    override fun onStop() {
        ticker.removeCallbacks(tick)
        super.onStop()
    }

    // --- traffic ---

    private fun renderStats(st: UvpnState.Stats?) {
        val now = SystemClock.elapsedRealtime()
        val history = UvpnState.rateHistory()
        // no poll for a while (reconnecting): nothing is flowing now
        val fresh = history.lastOrNull()?.let { now - it.atMs < STALE_MS } == true
        val rx = if (fresh) st?.rxRate ?: 0 else 0
        val tx = if (fresh) st?.txRate ?: 0 else 0
        b.rxRate.text = formatRate(rx)
        b.txRate.text = formatRate(tx)
        b.rxTotal.text = formatBytes(st?.rxBytes ?: 0)
        b.txTotal.text = formatBytes(st?.txBytes ?: 0)
        b.rxTile.contentDescription =
            "Download ${b.rxRate.text}, ${b.rxTotal.text} this session"
        b.txTile.contentDescription =
            "Upload ${b.txRate.text}, ${b.txTotal.text} this session"

        b.graph.setSamples(history, now)
        b.graphPeak.text = "peak ${formatRate(b.graph.peak)}"
    }

    // --- peers ---

    /** Full tunnel first, then servers that are up, mesh peers that are
     *  up, those connecting, the rest. */
    private fun rank(p: UvpnState.Peer): Int {
        val s = p.status
        return when {
            s.state == PeerStatus.State.UP && (s.redirect4 || s.redirect6) -> 0
            s.state == PeerStatus.State.UP && s.server -> 1
            s.state == PeerStatus.State.UP -> 2
            s.state == PeerStatus.State.CONNECTING -> 3
            else -> 4
        }
    }

    private fun renderPeers() {
        val peers = UvpnState.peers.value.orEmpty().sortedBy { rank(it) }
        val up = peers.count { it.status.state == PeerStatus.State.UP }
        // nothing reported yet right after connecting
        b.peersLabel.text = if (peers.isEmpty()) "PEERS" else "PEERS   $up / ${peers.size} UP"
        b.peersLabel.contentDescription =
            if (peers.isEmpty()) "Peers" else "Peers, $up of ${peers.size} up"

        // with many peers only one opens at a time; with few all start open
        val keys = peers.map { it.key }
        val accordion = peers.size > 3
        if (keys.isNotEmpty()) {
            seen.retainAll(keys.toSet())
            expanded.retainAll(keys.toSet())
        }
        for (k in keys) if (seen.add(k) && !accordion) expanded.add(k)
        if (accordion && expanded.size > 1) expanded.retainAll(setOf(expanded.first()))

        if (keys != shownKeys) {
            shownKeys = keys
            rows.clear()
            b.peersRows.removeAllViews()
            keys.forEachIndexed { i, key ->
                if (i > 0) layoutInflater.inflate(R.layout.item_separator, b.peersRows)
                val row = ItemPeerBinding.inflate(layoutInflater, b.peersRows, true)
                row.peerRow.setOnClickListener { toggle(key, accordion) }
                row.peerRow.announceAsButton()
                row.peerRemove.announceAsButton()
                rows.add(row)
            }
        }
        // more than one profile joined: each can leave on its own
        val removable = UvpnState.activeProfiles.value.orEmpty().size > 1
        val names = peers.groupingBy { it.profile }.eachCount()
        peers.forEachIndexed { i, p -> bindPeer(rows[i], p, names[p.profile]!! > 1, removable) }
    }

    private fun toggle(key: String, accordion: Boolean) {
        if (!expanded.remove(key)) {
            if (accordion) expanded.clear()
            expanded.add(key)
        }
        renderPeers()
    }

    private fun bindPeer(row: ItemPeerBinding, p: UvpnState.Peer, shared: Boolean, removable: Boolean) {
        val s = p.status
        val ctx = requireContext()
        // a profile reaching several servers: tell them apart
        val name = if (shared) "${p.profile} · ${s.name}" else p.profile
        row.peerName.text = name

        val fullTunnel = s.redirect4 || s.redirect6
        val (tag, tagColor, tagAlpha) = when {
            !s.server -> Triple("MESH", R.color.text_dim, 1f)
            fullTunnel -> Triple("FULL TUNNEL", R.color.accent, 1f)
            else -> Triple("SPLIT TUNNEL", R.color.text_dim, 0.6f)
        }
        row.peerTag.text = tag
        row.peerTag.setTextColor(ctx.getColor(tagColor))
        row.peerTag.alpha = tagAlpha
        row.peerBar.visibility = if (fullTunnel && s.state == PeerStatus.State.UP)
            View.VISIBLE else View.INVISIBLE

        val (dot, stateText) = when (s.state) {
            PeerStatus.State.UP -> R.color.accent to null
            PeerStatus.State.CONNECTING -> R.color.warn to "connecting…"
            PeerStatus.State.DOWN -> R.color.idle to
                (if (s.retrySecs > 0) "retry in ${s.retrySecs} s" else "waiting")
        }
        row.peerDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ctx.getColor(dot))
        }
        row.peerRates.visibility = if (stateText == null) View.VISIBLE else View.GONE
        row.peerState.visibility = if (stateText == null) View.GONE else View.VISIBLE
        row.peerState.text = stateText
        row.peerRx.text = "↓ ${formatRate(p.rxRate)}"
        row.peerTx.text = "↑ ${formatRate(p.txRate)}"

        val open = p.key in expanded
        row.peerDetails.visibility = if (open) View.VISIBLE else View.GONE
        row.peerDetailText.text = details(p)
        row.peerRemove.visibility =
            if (removable && s.server) View.VISIBLE else View.GONE
        row.peerRemove.setOnClickListener {
            (activity as? MainActivity)?.requestRemove(p.profile)
        }

        val what = stateText ?: "up, download ${formatRate(p.rxRate)}, upload ${formatRate(p.txRate)}"
        row.peerRow.contentDescription = "$name, ${tag.lowercase()}, $what"
        row.peerRow.stateDescriptionCompat(if (open) "expanded" else "collapsed")
    }

    /** remote / proto and uptime; VPN addresses; routes; DNS. */
    private fun details(p: UvpnState.Peer): String {
        val s = p.status
        val lines = mutableListOf<String>()
        var first = "${s.remote.ifEmpty { s.name }} / ${s.proto}"
        if (s.state == PeerStatus.State.UP) first += "   up ${formatDuration(s.uptimeSecs)}"
        lines.add(first)
        val info = p.info ?: return lines.joinToString("\n")
        if (info.addresses.isNotEmpty()) lines.add(info.addresses.joinToString("   "))
        val routes = info.routes.filter { it != "0.0.0.0/0" && it != "::/0" }
        if (routes.isNotEmpty()) lines.add("routes ${routes.joinToString(", ")}")
        if (info.dns.isNotEmpty()) lines.add("DNS ${info.dns.joinToString(", ")} for all names")
        return lines.joinToString("\n")
    }

    /** Offer the profiles not in the session; the chosen one joins it. */
    private fun chooseServerToAdd() {
        val inSession = UvpnState.activeProfiles.value.orEmpty().toSet()
        val others = ProfileStore(requireContext()).names().filter { it !in inSession }
        if (others.isEmpty()) {
            Toast.makeText(requireContext(), "Every profile is already in the session",
                Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(requireContext())
            .setTitle("Add a server to this session")
            .setItems(others.toTypedArray()) { _, which ->
                (activity as? MainActivity)?.addToSession(others[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private companion object {
        const val STALE_MS = 5_000L
        const val KEY_EXPANDED = "expanded_peers"
        const val KEY_SEEN = "seen_peers"
    }

    override fun onDestroyView() {
        _b = null
        shownKeys = null
        rows.clear()
        super.onDestroyView()
    }
}
