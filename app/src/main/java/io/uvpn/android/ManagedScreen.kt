// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

/**
 * The screen in managed mode, a function of the status alone (uvpn's
 * docs/GUI-CONTRACT.md section 3; cases: test/vectors/managed.json).
 */
internal data class ManagedScreen(
    /** unreachable, not-set-up, other-user, disconnecting, connected,
     *  connecting, starting, removing, signing-in, ready or signed-out */
    val screen: String,
    /** the line's text key (sign_in, error.CODE, reason.CODE...); null for none */
    val line: String? = null,
    /** the provider's text under the line, cleaned; null for none */
    val under: String? = null,
    /** the buttons' text keys, in order */
    val buttons: List<String> = emptyList(),
) {
    /** The line is a warning: an error's or a reason's */
    val warning get() = line != null && (line.startsWith("error.") || line.startsWith("reason."))

    companion object {
        /** A provider's text as shown: multi-line, at most this many code points */
        const val TEXT_MAX = 512

        /** The screen of @status (null: the host cannot be reached), with
         *  the flavour's @texts */
        fun of(status: Map<String, String>?, texts: Map<String, String>): ManagedScreen {
            if (status == null) return ManagedScreen("unreachable")
            val managed = status["managed"]
            if (managed != "1" && managed != "other") return ManagedScreen("not-set-up", "not_set_up")
            if (managed == "other" || status["tunnel-owner"] == "other") return ManagedScreen("other-user", "in_use")
            when (status["state"]) {
                "disconnecting" -> return ManagedScreen("disconnecting", "disconnecting")
                "connected" -> return ManagedScreen("connected", buttons = listOf("disconnect"))
                "connecting" -> return ManagedScreen("connecting", "connecting", buttons = listOf("disconnect"))
            }
            return when (status["account"]) {
                "starting" -> ManagedScreen("starting", "starting")
                "removing" -> ManagedScreen("removing", "removing")
                "signing-in" ->
                    ManagedScreen("signing-in", "signing_in", under(status["account-text"]), listOf("cancel"))
                "signed-in" -> {
                    val line = coded("reason", status["tunnel-reason"], texts)
                    ManagedScreen("ready", line, line?.let { under(status["tunnel-text"]) },
                        listOf("connect", "sign_out", "remove_device"))
                }
                else -> {
                    val enrolled = status["account-enrolled"] == "1"
                    val error = coded("error", status["account-error"], texts)
                    ManagedScreen("signed-out", error ?: if (enrolled) "signed_out" else "set_up",
                        error?.let { under(status["account-text"]) },
                        if (enrolled) listOf("sign_in", "remove_device") else listOf("sign_in"))
                }
            }
        }

        /** reason(code), error(code): the flavour's key for @code, else
         *  error.generic; none for no code, or a key whose text is empty */
        private fun coded(kind: String, code: String?, texts: Map<String, String>): String? {
            if (code.isNullOrEmpty()) return null
            val key = "$kind.$code".takeIf { it in texts } ?: "error.generic"
            return key.takeIf { !texts[key].isNullOrEmpty() }
        }

        private fun under(text: String?) =
            text?.let { Clean.text(it, TEXT_MAX, lines = true) }?.takeIf { it.isNotEmpty() }
    }
}
