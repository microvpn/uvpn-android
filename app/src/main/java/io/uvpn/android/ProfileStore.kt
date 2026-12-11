// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

import android.content.Context

/**
 * Per-profile behavioural options, kept as metadata alongside the raw config
 * text (which stays verbatim).  These are turned into uvpn config directives
 * at connect time (see [ProfileOptions.toDirectives]).
 */
data class ProfileOptions(
    /** route all IPv4 traffic through this profile (redirect-gateway) */
    val redirectV4: Boolean = false,
    /** route all IPv6 traffic through this profile (redirect-gateway ipv6) */
    val redirectV6: Boolean = false,
) {
    /** The uvpn config directive(s) that make these options effective, or ""
     *  when nothing is enabled.  Mirrors the OpenVPN-compatible redirect-gateway flag
     *  semantics (IPv4 by default; "ipv6" adds IPv6; "!ipv4" drops IPv4). */
    fun toDirectives(): String = when {
        redirectV4 && redirectV6 -> "redirect-gateway ipv6\n"
        redirectV4 -> "redirect-gateway\n"
        redirectV6 -> "redirect-gateway ipv6 !ipv4\n"
        else -> ""
    }
}

/** True if the config text already carries a redirect-gateway directive, so
 *  a profile-option one is not injected on top of it. */
fun hasRedirectGateway(config: String): Boolean =
    config.lineSequence().map { it.trim() }
        .any { it == "redirect-gateway" || it.startsWith("redirect-gateway ") ||
            it == "redirect-gateway-ipv6" || it.startsWith("redirect-gateway-ipv6 ") }

/**
 * Named OpenVPN-compatible profiles, persisted in SharedPreferences.  A profile is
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
        meta.edit().remove("$name/redirectV4").remove("$name/redirectV6").apply()
        if (lastUsed == name) lastUsed = null
    }

    fun rename(from: String, to: String) {
        get(from)?.let { put(to, it); }
        prefs.edit().remove(from).apply()
        setOptions(to, options(from))
        meta.edit().remove("$from/redirectV4").remove("$from/redirectV6").apply()
        if (lastUsed == from) lastUsed = to
    }

    /** Per-profile options (route-all toggles), kept in the meta prefs so the
     *  config text stays untouched. */
    fun options(name: String) = ProfileOptions(
        meta.getBoolean("$name/redirectV4", false),
        meta.getBoolean("$name/redirectV6", false),
    )

    fun setOptions(name: String, o: ProfileOptions) = meta.edit()
        .putBoolean("$name/redirectV4", o.redirectV4)
        .putBoolean("$name/redirectV6", o.redirectV6)
        .apply()

    /** The profile used for the most recent connect — also what an
     *  always-on / system start connects to. */
    var lastUsed: String?
        get() = meta.getString("last", null)
        set(v) = meta.edit().putString("last", v).apply()
}
