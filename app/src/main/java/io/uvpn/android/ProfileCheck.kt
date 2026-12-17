// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

import android.app.Activity
import android.content.Context
import androidx.appcompat.app.AlertDialog

/**
 * Check a profile with the uvpn core's own parser (see
 * [UvpnNative.checkConfig]), as the engine would load it on its own: unsafe
 * directives dropped, a device name defaulted in, and placeholder
 * credentials for a bare `auth-user-pass` (prompted for at connect).
 */
object ProfileCheck {

    fun check(context: Context, profile: String): UvpnNative.Check {
        // additions go last, so the core's line numbers match the profile's
        var text = ConfigMerge.dropUnsafeDirectives(profile) {}
        if (!text.endsWith("\n")) text += "\n"
        if (ConfigMerge.promptsForCredentials(text))
            text += "<auth-user-pass>\nuser\npassword\n</auth-user-pass>\n"
        if (!ConfigMerge.hasDirective(text, "dev"))
            text += "dev tun0\n"
        return UvpnNative.checkConfig(text, context.filesDir)
    }

    // "/data/.../conn-check-123.conf:4: ", "config: ", "uvpn: "
    private val PREFIX = Regex("^(\\S+\\.conf:\\d+: |config: |uvpn: )+")

    private fun clean(m: String) = m.replace(PREFIX, "")

    /** Warnings about options the core ignores (stock client options). */
    private fun ignorable(m: String) = clean(m).startsWith("ignoring ")

    /** The core's errors and warnings, its prefixes dropped, without the
     *  ignored-option ones (which echo profile text, keys included). */
    fun errors(c: UvpnNative.Check): List<String> =
        c.messages.filterNot { ignorable(it) }.map { clean(it) }

    /** The core's messages for a user: its prefixes dropped, and the
     *  ignored-option warnings too unless there is nothing else. */
    fun describe(c: UvpnNative.Check): String {
        val all = c.messages.map { clean(it) }
        return all.filterNot { it.startsWith("ignoring ") }.ifEmpty { all }.joinToString("\n")
    }

    /** The one line saying why the core rejects a config: its last error. */
    fun reason(c: UvpnNative.Check): String =
        c.messages.lastOrNull { !ignorable(it) }?.let { clean(it) }
            ?: c.messages.lastOrNull()?.let { clean(it) }.orEmpty()

    /**
     * Check @profile; run @proceed right away if valid, else show the
     * core's messages and let the user fix it or go on anyway
     * (@anywayLabel).
     */
    fun checkThen(activity: Activity, profile: String, anywayLabel: Int, proceed: () -> Unit) {
        val c = check(activity, profile)
        if (c.ok) {
            proceed()
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.profile_has_errors)
            .setMessage(describe(c).ifEmpty { activity.getString(R.string.profile_invalid, activity.getString(R.string.app_name)) })
            .setPositiveButton(anywayLabel) { _, _ -> proceed() }
            .setNegativeButton(R.string.fix_it, null)
            .show()
    }
}
