// SPDX-License-Identifier: MPL-2.0
package net.uvpn.android

import java.io.File

/**
 * Merge several single-server profiles into one uvpn config so their servers
 * run in a single live session (uvpn's `<connection>` blocks + reload).
 *
 * Each profile becomes one self-contained `<connection>` block: its `remote`
 * plus its own credentials.  uvpn's `<connection>` parser accepts cert/key/ca
 * and tls-crypt as FILE paths (but not a nested `<tls-crypt>` block), so the
 * profile's inline PEM/key bodies are written to per-connection files and
 * referenced by path.  Only a strict whitelist of directives is emitted into
 * a block — any unknown directive there is a hard parse error that would fail
 * the whole reload.  auth-user-pass is global (one per session), which
 * constrains which profiles can be merged (see [checkMergeable]).
 */
object ConfigMerge {

    data class ActiveProfile(val name: String, val config: String)

    /** Merged config text plus the per-connection files written (for cleanup). */
    data class Result(val config: String, val credFiles: List<File>)

    /** A profile that cannot be merged; [message] is shown to the user. */
    class RejectException(message: String) : Exception(message)

    /** Body of an inline `<tag>...</tag>` block (without the tag lines), or null. */
    private fun inlineBlock(config: String, tag: String): String? {
        val lines = config.lines()
        val open = lines.indexOfFirst { it.trim() == "<$tag>" }
        if (open < 0) return null
        val close = lines.indexOfFirst { it.trim() == "</$tag>" }
        if (close <= open) return null
        return lines.subList(open + 1, close).joinToString("\n")
    }

    private fun hasDirective(config: String, name: String) =
        config.lineSequence().any {
            val t = it.trim(); t == name || t.startsWith("$name ")
        }

    /** True if @s can go into an `<auth-user-pass>` block verbatim: a CR,
     *  LF or NUL would end the line early and let the rest of the value be
     *  parsed as config directives (config injection). */
    fun credentialSafe(s: String) = s.none { it == '\n' || it == '\r' || it == '\u0000' }

    /** Directives the embedded engine must never take from profile text:
     *  `tun-fd N` would make it adopt an arbitrary fd of this process as its
     *  tun, `config PATH` would include another file. */
    private val UNSAFE_DIRECTIVES = setOf("tun-fd", "config")
    // uvpn's parser resumes parsing right after an inline block's closing
    // tag, so "</cert>config x" is a "config x" line: check that tail too.
    private val CLOSING_TAG = Regex("^(</[^>]*>)(.*)$")

    /**
     * @config with every top-level `tun-fd` / `config` directive removed
     * (mirroring uvpn's config-file tokenizer: trimmed line, first
     * space/tab-separated token, exact name); [onDrop] is told each dropped
     * directive.  Inside `<connection>` blocks uvpn rejects both as unknown
     * directives anyway.
     */
    fun dropUnsafeDirectives(config: String, onDrop: (String) -> Unit): String =
        config.split('\n').joinToString("\n") { line ->
            val m = CLOSING_TAG.find(line)
            val keep = m?.groupValues?.get(1) ?: ""
            val rest = m?.groupValues?.get(2) ?: line
            val opt = rest.trim().split(' ', '\t').first()
            if (opt in UNSAFE_DIRECTIVES) {
                onDrop(opt)
                keep
            } else {
                line
            }
        }

    /**
     * File-name tag for a profile's per-connection credential files.  A
     * readable slug alone is not unique ("a b" and "a_b" both map to "a_b",
     * so one profile's key would overwrite another's), so append a hash of
     * the exact name; the slug is length-capped to keep names within limits.
     */
    private fun fileTag(name: String): String {
        val slug = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(32)
        val hash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(name.toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it) }
        return "$slug-$hash"
    }

    /** host[:port] of a profile's single remote (for duplicate detection). */
    fun remoteLabel(config: String): String? = remotes(config).firstOrNull()

    /**
     * Verify a profile can join a merged session; throw [RejectException] with
     * a user-facing reason otherwise.  A mergeable profile is a single-server,
     * cert-based profile with its own tls-crypt and no interactive credentials.
     */
    fun checkMergeable(config: String) {
        if (hasDirective(config, "privkey") || config.contains("<peer>"))
            throw RejectException("raw-key profiles cannot be added to a session")
        if (config.contains("<connection>"))
            throw RejectException("multi-server profiles cannot be added")
        if (remotes(config).size != 1)
            throw RejectException("profile must have exactly one server")
        if (hasDirective(config, "auth-user-pass") && !config.contains("<auth-user-pass>"))
            throw RejectException("username/password profiles must be connected separately")

        val hasCert = inlineBlock(config, "cert") != null || hasDirective(config, "cert")
        val hasKey = inlineBlock(config, "key") != null || hasDirective(config, "key")
        val hasCa = inlineBlock(config, "ca") != null || hasDirective(config, "ca")
        val hasFp = hasDirective(config, "peer-fingerprint")
        val hasTc = inlineBlock(config, "tls-crypt") != null || hasDirective(config, "tls-crypt")
        if (!hasCert || !hasKey)
            throw RejectException("profile is missing its certificate/key")
        if (!hasCa && !hasFp)
            throw RejectException("profile is missing its CA / peer-fingerprint")
        if (!hasTc)
            throw RejectException("profile is missing its tls-crypt key")
    }

    /** Wrap one profile into a `<connection>` block, writing its cred files. */
    private fun wrap(p: ActiveProfile, dir: File, files: MutableList<File>): String {
        val s = fileTag(p.name)
        val sb = StringBuilder("<connection>\n")

        // remote (first line; uvpn ignores a trailing proto token, UDP-only)
        val remote = p.config.lineSequence().map { it.trim() }
            .first { it.startsWith("remote ") }
        sb.append(remote).append("\n")

        // Emit "<tag> <path>" from an inline block, or pass through a file
        // directive; returns true if the credential was present.
        fun cred(tag: String, suffix: String): Boolean {
            inlineBlock(p.config, tag)?.let { body ->
                val f = File(dir, "conn-$s-$suffix")
                f.writeText(body + "\n")
                files.add(f)
                sb.append("$tag ${f.absolutePath}\n")
                return true
            }
            p.config.lineSequence().map { it.trim() }
                .firstOrNull { it.startsWith("$tag ") }
                ?.let { sb.append(it).append("\n"); return true }
            return false
        }

        cred("cert", "cert.pem")
        cred("key", "key.pem")
        // CA variant, else pin by peer-fingerprint(s)
        if (!cred("ca", "ca.pem"))
            p.config.lineSequence().map { it.trim() }
                .filter { it.startsWith("peer-fingerprint ") }
                .forEach { sb.append(it).append("\n") }
        cred("tls-crypt", "tc.key")

        sb.append("</connection>\n")
        return sb.toString()
    }

    /**
     * Build the merged uvpn.conf for @active (all validated with
     * [checkMergeable]).  @sessionCreds, when set, is emitted as the single
     * global `<auth-user-pass>` block.
     */
    fun buildMergedConfig(
        active: List<ActiveProfile>,
        dir: File,
        sessionCreds: Pair<String, String>?,
        // Extra session-global directives (e.g. a redirect-gateway from the
        // active profiles' route-all options); the merged session shares one
        // tun, so route-all is global.  Empty by default.
        extraGlobal: String = "",
    ): Result {
        val files = mutableListOf<File>()
        val sb = StringBuilder("client\ndev tun0\nkeepalive 5 30\n")
        if (extraGlobal.isNotEmpty()) sb.append(extraGlobal)
        // Emit every profile's peer-fingerprint GLOBALLY as well: uvpn's
        // reload reconciles the GLOBAL trust set, so a kept session whose
        // server cert was pinned by fingerprint must stay globally trusted or
        // reload would revoke it.  Each <connection> still pins its own, so
        // the global set is only a union for trust reconciliation.
        active.flatMap { p ->
            p.config.lineSequence().map { it.trim() }
                .filter { it.startsWith("peer-fingerprint ") }.toList()
        }.distinct().forEach { sb.append(it).append("\n") }
        for (p in active)
            sb.append(wrap(p, dir, files))
        // (credentials with line breaks are refused at the prompt and by the
        // service; never emit them here either)
        sessionCreds?.takeIf { (u, pw) -> credentialSafe(u) && credentialSafe(pw) }?.let { (u, pw) ->
            sb.append("<auth-user-pass>\n").append(u).append("\n")
                .append(pw).append("\n</auth-user-pass>\n")
        }
        return Result(sb.toString(), files)
    }
}
