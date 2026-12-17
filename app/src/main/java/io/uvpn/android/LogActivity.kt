// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

import android.content.Intent
import android.os.Bundle
import android.widget.ScrollView
import androidx.appcompat.app.AppCompatActivity
import io.uvpn.android.databinding.ActivityLogBinding

/** The engine's live log, with share and clear. */
class LogActivity : AppCompatActivity() {

    private lateinit var b: ActivityLogBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityLogBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.root.padForSystemBars()

        UvpnState.log.observe(this) { text ->
            b.logText.text = text
            b.logScroll.post { b.logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
        b.logBack.setOnClickListener { finish() }
        b.logClear.setOnClickListener { UvpnState.clearLog() }
        b.logShare.setOnClickListener { shareLog() }
    }

    private fun shareLog() {
        val text = b.logText.text.toString()
        if (text.isBlank()) return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.log_share_subject, getString(R.string.app_name)))
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.share_log)))
    }
}
