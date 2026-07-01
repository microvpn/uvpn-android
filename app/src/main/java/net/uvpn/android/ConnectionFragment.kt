// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import net.uvpn.android.databinding.FragmentConnectionBinding
import net.uvpn.android.databinding.ItemServerInfoBinding
import java.util.Locale
import java.util.concurrent.TimeUnit

/** The Connection tab: status, the connect/disconnect action, an info card
 *  (one section per connected server: its pushed IP, routes, DNS; plus
 *  session uptime) and a live statistics card. */
class ConnectionFragment : Fragment() {

    private var _b: FragmentConnectionBinding? = null
    private val b get() = _b!!
    private val ticker = Handler(Looper.getMainLooper())

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, s: Bundle?
    ): View {
        _b = FragmentConnectionBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, s: Bundle?) {
        b.connectButton.setOnClickListener {
            val act = activity as? MainActivity ?: return@setOnClickListener
            when (UvpnState.state.value) {
                UvpnVpnService.State.DISCONNECTED, null -> {
                    val name = UvpnState.selectedProfile.value
                    if (name != null) act.requestConnect(name)
                }
                else -> act.requestDisconnect()
            }
        }

        UvpnState.state.observe(viewLifecycleOwner) { render() }
        UvpnState.stateDetail.observe(viewLifecycleOwner) { render() }
        UvpnState.selectedProfile.observe(viewLifecycleOwner) { render() }
        UvpnState.activeProfiles.observe(viewLifecycleOwner) { render() }
        UvpnState.info.observe(viewLifecycleOwner) { renderInfo() }
        UvpnState.serverInfos.observe(viewLifecycleOwner) { renderInfo() }
        UvpnState.stats.observe(viewLifecycleOwner) { renderStats(it) }
        render()
        renderInfo()
        renderStats(UvpnState.stats.value)
    }

    private fun render() {
        val state = UvpnState.state.value ?: UvpnVpnService.State.DISCONNECTED
        val detail = UvpnState.stateDetail.value.orEmpty()
        val (label, color) = when (state) {
            UvpnVpnService.State.CONNECTED ->
                "Connected" to resColor(R.color.state_connected)
            UvpnVpnService.State.CONNECTING ->
                "Connecting" to resColor(R.color.state_connecting)
            UvpnVpnService.State.RECONNECTING ->
                "Reconnecting" to resColor(R.color.state_connecting)
            UvpnVpnService.State.DISCONNECTED ->
                "Disconnected" to resColor(R.color.state_disconnected)
        }
        b.stateText.text = if (detail.isNotEmpty() && state != UvpnVpnService.State.CONNECTED)
            "$label — $detail" else label
        b.stateDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL; setColor(color)
        }

        // While a session is up, list every joined profile (a multi-profile
        // session has more than one); otherwise show the selected profile.
        val active = UvpnState.activeProfiles.value.orEmpty()
        val connected = state != UvpnVpnService.State.DISCONNECTED
        b.profileLabel.text = when {
            connected && active.size > 1 -> "Profiles: ${active.joinToString(", ")}"
            connected && active.size == 1 -> "Profile: ${active[0]}"
            else -> UvpnState.selectedProfile.value?.let { "Profile: $it" }
                ?: "No profile selected"
        }

        b.connectButton.text = if (connected)
            getString(R.string.disconnect) else getString(R.string.connect)
        b.connectButton.isEnabled =
            connected || UvpnState.selectedProfile.value != null
    }

    private fun renderInfo() {
        ticker.removeCallbacksAndMessages(null)
        val servers = UvpnState.serverInfos.value.orEmpty()
        val info = UvpnState.info.value
        if (servers.isEmpty()) {
            b.infoEmpty.visibility = View.VISIBLE
            b.infoSections.visibility = View.GONE
            b.infoUptimeTable.visibility = View.GONE
            b.infoSections.removeAllViews()
            return
        }
        b.infoEmpty.visibility = View.GONE
        b.infoSections.visibility = View.VISIBLE

        // one section per connected server, showing what it pushed
        b.infoSections.removeAllViews()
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

        // session uptime, ticking every second until the info changes / view dies
        if (info == null) {
            b.infoUptimeTable.visibility = View.GONE
            return
        }
        b.infoUptimeTable.visibility = View.VISIBLE
        ticker.post(object : Runnable {
            override fun run() {
                if (_b == null || UvpnState.info.value !== info) return
                val up = TimeUnit.MILLISECONDS.toSeconds(
                    System.currentTimeMillis() - info.connectedSinceMs
                ).coerceAtLeast(0)
                b.infoUptime.text = String.format(Locale.US, "%02d:%02d:%02d",
                    up / 3600, (up % 3600) / 60, up % 60)
                ticker.postDelayed(this, 1000)
            }
        })
    }

    private fun List<String>.joinIfAny() = if (isEmpty()) "—" else joinToString(", ")

    private fun renderStats(st: UvpnState.Stats?) {
        if (st == null) {
            b.rxRate.text = "0 B/s"; b.txRate.text = "0 B/s"
            b.rxTotal.text = "0 B total"; b.txTotal.text = "0 B total"
            b.packetsText.text = ""
            return
        }
        b.rxRate.text = formatRate(st.rxRate)
        b.txRate.text = formatRate(st.txRate)
        b.rxTotal.text = "${formatBytes(st.rxBytes)} total"
        b.txTotal.text = "${formatBytes(st.txBytes)} total"
        b.packetsText.text = "packets  ▼ ${st.rxPkts}   ▲ ${st.txPkts}"
    }

    private fun resColor(id: Int) =
        try { resources.getColor(id, null) } catch (e: Exception) { Color.GRAY }

    override fun onDestroyView() {
        ticker.removeCallbacksAndMessages(null)
        _b = null
        super.onDestroyView()
    }
}
