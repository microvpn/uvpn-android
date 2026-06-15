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
import java.util.Locale
import java.util.concurrent.TimeUnit

/** The Connection tab: status, the connect/disconnect action, an info card
 *  (remote, assigned IP, routes, DNS, uptime) and a live statistics card. */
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
        UvpnState.info.observe(viewLifecycleOwner) { renderInfo(it) }
        UvpnState.stats.observe(viewLifecycleOwner) { renderStats(it) }
        render()
        renderInfo(UvpnState.info.value)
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

        b.profileLabel.text =
            UvpnState.selectedProfile.value?.let { "Profile: $it" } ?: "No profile selected"

        val connected = state != UvpnVpnService.State.DISCONNECTED
        b.connectButton.text = if (connected)
            getString(R.string.disconnect) else getString(R.string.connect)
        b.connectButton.isEnabled =
            connected || UvpnState.selectedProfile.value != null
    }

    private fun renderInfo(info: UvpnState.ConnInfo?) {
        ticker.removeCallbacksAndMessages(null)
        if (info == null) {
            b.infoText.text = "Not connected."
            return
        }
        // refresh the uptime line every second until info changes / view dies
        ticker.post(object : Runnable {
            override fun run() {
                if (_b == null || UvpnState.info.value !== info) return
                updateInfoText(info)
                ticker.postDelayed(this, 1000)
            }
        })
    }

    private fun updateInfoText(info: UvpnState.ConnInfo) {
        val up = TimeUnit.MILLISECONDS.toSeconds(
            System.currentTimeMillis() - info.connectedSinceMs
        ).coerceAtLeast(0)
        val upStr = String.format(Locale.US, "%02d:%02d:%02d",
            up / 3600, (up % 3600) / 60, up % 60)
        val sb = StringBuilder()
        info.remote?.let { sb.append("Server   : ").append(it).append('\n') }
        sb.append("VPN IP   : ").append(info.addresses.joinToString(", ")).append('\n')
        sb.append("Routes   : ").append(
            if (info.routes.isEmpty()) "—" else info.routes.joinToString(", ")
        ).append('\n')
        sb.append("DNS      : ").append(
            if (info.dns.isEmpty()) "—" else info.dns.joinToString(", ")
        ).append('\n')
        sb.append("Uptime   : ").append(upStr)
        b.infoText.text = sb.toString()
    }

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
