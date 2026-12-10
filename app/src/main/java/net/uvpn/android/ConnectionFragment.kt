// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import net.uvpn.android.databinding.FragmentConnectionBinding
import net.uvpn.android.databinding.ItemServerInfoBinding

/** The session part of the main screen: download and upload now and in
 *  total, the last minute of traffic, and one section per server. */
class ConnectionFragment : Fragment() {

    private var _b: FragmentConnectionBinding? = null
    private val b get() = _b!!

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, s: Bundle?
    ): View {
        _b = FragmentConnectionBinding.inflate(inflater, container, false)
        return b.root
    }

    // scrolls the graph each second, also while no stats arrive
    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            renderStats(UvpnState.stats.value)
            ticker.postDelayed(this, 1000)
        }
    }

    override fun onViewCreated(view: View, s: Bundle?) {
        UvpnState.serverInfos.observe(viewLifecycleOwner) { renderInfo() }
        UvpnState.stats.observe(viewLifecycleOwner) { renderStats(it) }
    }

    override fun onStart() {
        super.onStart()
        ticker.post(tick)
    }

    override fun onStop() {
        ticker.removeCallbacks(tick)
        super.onStop()
    }

    private fun renderInfo() {
        val servers = UvpnState.serverInfos.value.orEmpty()
        b.infoSections.removeAllViews()
        b.infoSections.visibility = if (servers.isEmpty()) View.GONE else View.VISIBLE
        val inflater = LayoutInflater.from(requireContext())
        for (s in servers) {
            val row = ItemServerInfoBinding.inflate(inflater, b.infoSections, false)
            // "profile: assigned VPN IP(s)", or "profile — connecting…" until
            // the server has reported its pushed address.
            row.siServer.text = if (s.addresses.isEmpty()) "${s.profile} — connecting…"
                else "${s.profile}: ${s.addresses.joinToString(", ")}"
            row.siRoutes.text = s.routes.joinIfAny()
            row.siDns.text = s.dns.joinIfAny()
            // Per-server disconnect, only when more than one server is joined
            // (removing the last one is the whole-session Disconnect button).
            row.siRemove.visibility = if (servers.size > 1) View.VISIBLE else View.GONE
            row.siRemove.setOnClickListener {
                (activity as? MainActivity)?.requestRemove(s.profile)
            }
            b.infoSections.addView(row.root)
        }
    }

    private fun List<String>.joinIfAny() = if (isEmpty()) "—" else joinToString(", ")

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

    private companion object {
        const val STALE_MS = 5_000L
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }
}
