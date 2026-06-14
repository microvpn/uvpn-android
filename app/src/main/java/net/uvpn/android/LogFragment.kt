// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import androidx.fragment.app.Fragment
import net.uvpn.android.databinding.FragmentLogBinding

/** The Log tab: the engine's live log with clear and share. */
class LogFragment : Fragment() {

    private var _b: FragmentLogBinding? = null
    private val b get() = _b!!

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, s: Bundle?
    ): View {
        _b = FragmentLogBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, s: Bundle?) {
        UvpnState.log.observe(viewLifecycleOwner) { text ->
            b.logText.text = text
            b.logScroll.post { b.logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
        b.logClear.setOnClickListener { UvpnState.clearLog() }
        b.logShare.setOnClickListener { shareLog() }
    }

    private fun shareLog() {
        val text = b.logText.text.toString()
        if (text.isBlank()) return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "uvpn log")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "Share log"))
    }

    override fun onDestroyView() {
        _b = null
        super.onDestroyView()
    }
}
