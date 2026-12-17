// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android.provider

/**
 * A message of the provider protocol, the same on every platform: "key=value"
 * lines, and for a profile (op=tunnel-up) an empty line and the body.  A
 * request has op= and id=, its reply the id and status=ok or status=error
 * with errno= and message=; an event has ev=.  Both sides ignore keys they
 * do not know.
 */
class Message(val keys: Map<String, String>, val body: String? = null) {

    operator fun get(key: String): String? = keys[key]

    val op get() = keys["op"]
    val ev get() = keys["ev"]
    val id get() = keys["id"]

    /** The message's text: a value is cleaned to one line, a key that is
     *  not [KEY] is left out */
    fun format(): String {
        val b = StringBuilder()
        for ((k, v) in keys) {
            if (!KEY.matches(k)) continue
            b.append(k).append('=').append(clean(v, MAX_HEAD)).append('\n')
        }
        if (body != null) b.append('\n').append(body)
        return b.toString()
    }

    override fun toString() = summary()

    /** The message as one line for a log: its keys, and of a body (a
     *  profile, which holds keys) only its size */
    fun summary(): String {
        val s = keys.entries.joinToString(" ") { "${it.key}=${it.value}" }
        return if (body == null) s else "$s (body: ${body.toByteArray().size} bytes)"
    }

    companion object {
        /** The head (its key=value lines) and the body, at most */
        const val MAX_HEAD = 4096
        const val MAX_BODY = 1024 * 1024

        /** A shown text, at most, in bytes */
        const val TEXT = 256

        private val KEY = Regex("[a-z][a-z0-9-]{0,31}")

        /** A message from @text; null if it is too long or has no head */
        fun parse(text: String): Message? {
            val split = text.indexOf("\n\n")
            val head = if (split < 0) text else text.substring(0, split)
            val body = if (split < 0) null else text.substring(split + 2)
            if (head.toByteArray().size > MAX_HEAD) return null
            if (body != null && body.toByteArray().size > MAX_BODY) return null
            val keys = LinkedHashMap<String, String>()
            for (line in head.split('\n')) {
                val eq = line.indexOf('=')
                if (eq <= 0) continue
                val k = line.substring(0, eq)
                if (KEY.matches(k) && k !in keys) keys[k] = line.substring(eq + 1).removeSuffix("\r")
            }
            if (keys.isEmpty()) return null
            return Message(keys, body)
        }

        fun request(op: String, id: String, vararg keys: Pair<String, String?>, body: String? = null) =
            Message(linkedMapOf("op" to op, "id" to id).apply { putAll(present(keys)) }, body)

        fun event(ev: String, vararg keys: Pair<String, String?>) =
            Message(linkedMapOf("ev" to ev).apply { putAll(present(keys)) })

        fun ok(id: String) = Message(linkedMapOf("id" to id, "status" to "ok"))

        fun error(id: String, errno: String, message: String) =
            Message(linkedMapOf("id" to id, "status" to "error", "errno" to errno, "message" to message))

        private fun present(keys: Array<out Pair<String, String?>>) =
            keys.filter { it.second != null }.associate { it.first to it.second!! }

        // what a shown text drops: controls, and the marks that reorder or
        // hide text
        private val DROP = Regex("[\\u0000-\\u0008\\u000b-\\u001f\\u007f-\\u009f\\u061c" +
            "\\u200b-\\u200f\\u202a-\\u202e\\u2060-\\u2069\\ufeff]")

        /**
         * @s as one line: tabs and line breaks as spaces, control
         * characters and the marks that reorder or hide text dropped, cut at
         * @max bytes on a UTF-8 character.
         */
        fun clean(s: String, max: Int = TEXT): String {
            val one = DROP.replace(s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' '), "")
            if (one.toByteArray().size <= max) return one
            val b = StringBuilder()
            var n = 0
            var i = 0
            while (i < one.length) {
                val cp = one.codePointAt(i)
                val w = String(Character.toChars(cp)).toByteArray().size
                if (n + w > max) break
                b.appendCodePoint(cp)
                n += w
                i += Character.charCount(cp)
            }
            return b.toString()
        }
    }
}
