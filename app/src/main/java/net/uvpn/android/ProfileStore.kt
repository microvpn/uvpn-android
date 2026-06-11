// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import android.content.Context

/**
 * Named OpenVPN profiles, persisted in SharedPreferences.  A profile is
 * the raw .ovpn/config text — uvpn's lenient stock-config parser accepts
 * stock files unmodified (unknown options are skipped, inline blocks
 * supported), so no transformation happens on import.
 */
class ProfileStore(context: Context) {

    private val prefs = context.getSharedPreferences("profiles", Context.MODE_PRIVATE)
    private val meta = context.getSharedPreferences("profiles-meta", Context.MODE_PRIVATE)

    fun names(): List<String> = prefs.all.keys.sorted()

    fun get(name: String): String? = prefs.getString(name, null)

    fun put(name: String, config: String) =
        prefs.edit().putString(name, config).apply()

    fun delete(name: String) {
        prefs.edit().remove(name).apply()
        if (lastUsed == name) lastUsed = null
    }

    fun rename(from: String, to: String) {
        get(from)?.let { put(to, it); }
        prefs.edit().remove(from).apply()
        if (lastUsed == from) lastUsed = to
    }

    /** The profile used for the most recent connect — also what an
     *  always-on / system start connects to. */
    var lastUsed: String?
        get() = meta.getString("last", null)
        set(v) = meta.edit().putString("last", v).apply()
}
