// SPDX-License-Identifier: MPL-2.0
/*
 * Copyright (C) 2026 Clavenza Srl
 * Author: Antonio Quartulli <antonio@clavenza.it>
 */
package net.uvpn.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Target of the home-screen "connect to <profile>" shortcut.
 *
 * NOT exported: a pinned shortcut is launched with the publisher's identity,
 * so the launcher can start it, but no other app can.  It hands the profile
 * name to [MainActivity] in-process (a one-shot field in [UvpnState]) rather
 * than as an intent extra — MainActivity is exported and must not act on
 * extras anyone could send.  No UI of its own (Theme.NoDisplay): it finishes
 * immediately.
 */
class ShortcutActivity : Activity() {

    companion object {
        const val EXTRA_PROFILE = "profile"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent.getStringExtra(EXTRA_PROFILE)?.let { UvpnState.requestShortcutConnect(it) }
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        )
        finish()
    }
}
