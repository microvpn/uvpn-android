// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

import androidx.annotation.StringRes
import java.io.File

/**
 * Join profiles into one uvpn config, so several servers and at most one
 * mesh run in a single live session (uvpn's `<pull>` blocks + reload).
 *
 * Every server profile becomes a `<pull>` block with its own remotes and
 * credentials: inline cert/key/ca and auth-user-pass, and the tls-crypt key
 * (which a `<pull>` cannot take as a nested block) written to a per-profile
 * file.  The blocks sit under the session's base: the mesh profile when
 * there is one, used as written (its static address, private key and
 * `<peer>`s are session-global), else a bare header.  A server profile that
 * cannot be a block (see [checkJoinable]) can still run alone, as the base.
 * Only a strict whitelist of directives goes into a block: any other is a
 * hard parse error.  Every session config goes through [buildConfig], so an
 * unchanged block or base stays byte-identical across reloads and the
 * engine keeps its link up while others come and go.
 *
 * Profile text is read with a port of the core's config tokenizer
 * ([parse]), so what is checked or dropped here is exactly what the engine
 * would apply.
 */
object ConfigMerge {

    /** A session member: its config text and its "Allow non-PQC handshake"
     *  option, both as they were when it joined. */
    data class ActiveProfile(val name: String, val config: String,
                             val nonPqc: Boolean = false)

    /** Config text plus the per-profile files written (for cleanup). */
    data class Result(val config: String, val credFiles: List<File>)

    /** A profile that cannot join; [reason] is shown to the user. */
    class RejectException(@StringRes val reason: Int) : Exception()

    // ------------------------------------------------------------------
    // The core's tokenizer
    // ------------------------------------------------------------------

    private sealed class Item {
        /** A directive line, trimmed; [start, end) is its raw text, CRs dropped. */
        class Line(val text: String, val start: Int, val end: Int) : Item()

        /** An inline `<tag>` block and its raw content. */
        class Block(val tag: String, val content: String) : Item()
    }

    /** C isspace() */
    private fun coreSpace(c: Char) =
        c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\u000C' || c == '\r'

    /** The core drops every CR before it parses: "tun\r-fd" is tun-fd. */
    private fun withoutCr(config: String) = config.replace("\r", "")

    /**
     * @raw as the core reads it: CRs dropped, lines split at LF, trimmed,
     * comments skipped; a trimmed `<tag>` line opens a block whose content
     * runs to the first `</tag>` at the start of a raw line, and the rest
     * of that line is read as a new line.  Stops where the core would fail
     * (an unterminated block or an overlong tag), which keeps the engine
     * from starting anyway.
     */
    private fun parse(raw: String): List<Item> {
        val config = withoutCr(raw)
        val out = mutableListOf<Item>()
        val n = config.length
        var p = 0
        while (p < n) {
            val nl = config.indexOf('\n', p)
            val start = p
            val end = if (nl >= 0) nl else n
            p = if (nl >= 0) nl + 1 else n
            val line = config.substring(start, end).trim(::coreSpace)
            if (line.isEmpty() || line[0] == '#' || line[0] == ';') continue
            if (line.length >= 2 && line[0] == '<' && line[1] != '/' && line.last() == '>') {
                val tag = line.substring(1, line.length - 1)
                if (tag.length >= 32) break
                val closing = "</$tag>"
                var q = p
                var close = -1
                while (true) {
                    val f = config.indexOf(closing, q)
                    if (f < 0) break
                    if (f == p || config[f - 1] == '\n') { close = f; break }
                    q = f + 1
                }
                if (close < 0) break
                out.add(Item.Block(tag, config.substring(p, close)))
                p = close + closing.length
                if (p < n && config[p] == '\n') p++
                continue
            }
            out.add(Item.Line(line, start, end))
        }
        return out
    }

    private fun tokens(line: String) = line.split(' ', '\t').filter { it.isNotEmpty() }

    /** Body of the first inline `<tag>` block (no trailing newline), or null. */
    private fun inlineBlock(config: String, tag: String): String? =
        parse(config).firstNotNullOfOrNull { (it as? Item.Block)?.takeIf { b -> b.tag == tag } }
            ?.content?.removeSuffix("\n")

    /** The top-level directive lines of @config with option @name. */
    private fun directives(config: String, name: String) =
        parse(config).mapNotNull { (it as? Item.Line)?.text }.filter { tokens(it).firstOrNull() == name }

    fun hasDirective(config: String, name: String) = directives(config, name).isNotEmpty()

    // ------------------------------------------------------------------
    // Safety
    // ------------------------------------------------------------------

    /** True if @s can go into an `<auth-user-pass>` block verbatim: a CR,
     *  LF or NUL would end the line early, and a value starting with "</"
     *  could end the block, either letting the rest be parsed as config
     *  directives (config injection). */
    fun credentialSafe(s: String) =
        s.none { it == '\n' || it == '\r' || it == '\u0000' } && !s.startsWith("</")

    /** Directives the embedded engine must never take from profile text:
     *  `tun-fd N` would make it adopt an arbitrary fd of this process as its
     *  tun, `config PATH` would include another file. */
    private val UNSAFE_DIRECTIVES = setOf("tun-fd", "config")

    /**
     * @config without its CRs and with every `tun-fd` / `config` directive
     * the core would apply blanked out (its line kept, empty, so line
     * numbers stay); [onDrop] is told each dropped directive.  The content
     * of an inline block is data (e.g. a username) and is left alone.
     * Hand the core the text returned, the one checked.
     */
    fun dropUnsafeDirectives(config: String, onDrop: (String) -> Unit): String {
        var text = withoutCr(config)
        // blanking a line cannot change how the text before it parses;
        // re-parse until nothing is left to drop, all the same
        while (true) {
            val bad = parse(text).filterIsInstance<Item.Line>()
                .filter { tokens(it.text).firstOrNull() in UNSAFE_DIRECTIVES }
            if (bad.isEmpty()) return text
            bad.forEach { onDrop(tokens(it.text).first()) }
            val sb = StringBuilder(text)
            for (l in bad.asReversed()) sb.delete(l.start, l.end)
            text = sb.toString()
        }
    }

    /**
     * File-name tag for a profile's per-profile credential files.  A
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

    // ------------------------------------------------------------------
    // Profiles
    // ------------------------------------------------------------------

    /** A mesh profile: a static address, a raw private key or mesh peers.
     *  At most one can be in a session (the tun has one address per family). */
    fun isMesh(config: String) =
        hasDirective(config, "ifconfig") || hasDirective(config, "ifconfig-ipv6") ||
            hasDirective(config, "privkey") ||
            parse(config).any { it is Item.Block && it.tag == "peer" }

    /** Does @config prompt for its username/password at connect? */
    fun promptsForCredentials(config: String) =
        directives(config, "auth-user-pass").any { it == "auth-user-pass" } &&
            inlineBlock(config, "auth-user-pass") == null

    private fun isPort(s: String) = s.isNotEmpty() && s.all { it.isDigit() }

    /** The profile's global port (`port`, else `rport`) and protocol. */
    private fun portProto(config: String): Pair<String, String> {
        val port = directives(config, "port").lastOrNull()?.let { tokens(it).getOrNull(1) }
            ?: directives(config, "rport").lastOrNull()?.let { tokens(it).getOrNull(1) }
            ?: "1194"
        val proto = directives(config, "proto").lastOrNull()?.let { tokens(it).getOrNull(1) } ?: "udp"
        return port to proto
    }

    /** host, port, proto of a `remote HOST [PORT] [PROTO]` line; a missing
     *  port or proto is the profile's global one (@port, @proto). */
    private fun remoteOf(line: String, port: String, proto: String): Triple<String, String, String> {
        val t = tokens(line)
        val third = t.getOrNull(2)
        return when {
            third == null -> Triple(t.getOrElse(1) { "" }, port, proto)
            isPort(third) -> Triple(t[1], third, t.getOrNull(3) ?: proto)
            else -> Triple(t[1], port, third) // "remote host proto"
        }
    }

    /** The engine's "host:port" label of a remote (IPv6 bracketed). */
    private fun label(host: String, port: String) =
        if (host.contains(':')) "[$host]:$port" else "$host:$port"

    /**
     * Every server remote of a profile as the engine labels it,
     * "host:port", in order: top level (failover addresses of its server)
     * and in `<connection>` / `<pull>` blocks.  A mesh `<peer>`'s remotes
     * are not servers and are left out.
     */
    fun serverLabels(config: String): List<String> {
        val (port, proto) = portProto(config)
        val out = mutableListOf<String>()
        for (it in parse(config)) {
            val lines = when {
                it is Item.Line -> listOf(it.text)
                it is Item.Block && (it.tag == "connection" || it.tag == "pull") ->
                    it.content.lines().map { l -> l.trim(::coreSpace) }
                else -> emptyList()
            }
            lines.filter { l -> tokens(l).firstOrNull() == "remote" && tokens(l).size >= 2 }
                .forEach { l -> remoteOf(l, port, proto).let { (h, p, _) -> out.add(label(h, p)) } }
        }
        return out
    }

    /**
     * Verify a server profile can be a `<pull>` block; throw
     * [RejectException] with a user-facing reason otherwise: one server
     * (failover remotes allowed) with its own client certificate and key,
     * trust and tls-crypt key (a block would else take the base's), inline
     * blocks that hold data only, and its username/password, if any,
     * inline or prompted (@hasCreds).
     */
    fun checkJoinable(config: String, hasCreds: Boolean = false) {
        if (isMesh(config))
            throw RejectException(R.string.merge_mesh)
        val blocks = parse(config).filterIsInstance<Item.Block>()
        if (blocks.any { it.tag == "connection" || it.tag == "pull" })
            throw RejectException(R.string.merge_multi_server)
        if (directives(config, "remote").none { tokens(it).size >= 2 })
            throw RejectException(R.string.merge_one_server)
        if (promptsForCredentials(config) && !hasCreds)
            throw RejectException(R.string.merge_user_pass)
        // a block body is copied into the session config: a line starting
        // a tag (e.g. "</pull>") would end the block and inject directives
        if (blocks.any { b -> b.content.lineSequence().any { it.trim(::coreSpace).startsWith("<") } })
            throw RejectException(R.string.merge_bad_block)

        fun has(tag: String) = inlineBlock(config, tag) != null || hasDirective(config, tag)
        if (!has("cert") || !has("key"))
            throw RejectException(R.string.merge_no_cert_key)
        if (!has("ca") && !has("peer-fingerprint"))
            throw RejectException(R.string.merge_no_ca)
        if (!has("tls-crypt"))
            throw RejectException(R.string.merge_no_tls_crypt)
    }

    private fun joinable(p: ActiveProfile, creds: Map<String, Pair<String, String>>) =
        runCatching { checkJoinable(p.config, p.name in creds) }.isSuccess

    /**
     * The profile used as written as the session's base: the mesh one, else
     * the first when it cannot be a `<pull>` block; null for a bare header.
     */
    fun base(active: List<ActiveProfile>, creds: Map<String, Pair<String, String>>): ActiveProfile? =
        active.firstOrNull { isMesh(it.config) }
            ?: active.firstOrNull()?.takeUnless { joinable(it, creds) }

    /** One profile as a `<pull>` block; its tls-crypt key goes to a file. */
    private fun pullBlock(p: ActiveProfile, creds: Pair<String, String>?, dir: File,
                          files: MutableList<File>): String {
        val sb = StringBuilder("<pull>\n")
        // port and protocol spelled out: a block would else take the base's
        val (port, proto) = portProto(p.config)
        directives(p.config, "remote").filter { tokens(it).size >= 2 }.forEach {
            val (h, po, pr) = remoteOf(it, port, proto)
            sb.append("remote $h $po $pr\n")
        }
        if (directives(p.config, "remote-cert-tls").any { tokens(it).getOrNull(1) == "server" })
            sb.append("remote-cert-tls server\n")
        if (hasDirective(p.config, "remote-random")) sb.append("remote-random\n")
        // always its own groups, as a block would else take a base's
        val groups = directives(p.config, "tls-groups").lastOrNull()
            ?.let { tokens(it).getOrNull(1) }
            ?: if (p.nonPqc) NON_PQC_TLS_GROUPS else PQ_TLS_GROUPS
        sb.append("tls-groups $groups\n")

        for (tag in listOf("cert", "key", "ca")) {
            val body = inlineBlock(p.config, tag)
            if (body != null)
                sb.append("<$tag>\n").append(body).append("\n</$tag>\n")
            else
                directives(p.config, tag).lastOrNull()?.let { sb.append(it).append("\n") }
        }
        directives(p.config, "peer-fingerprint").forEach { sb.append(it).append("\n") }
        inlineBlock(p.config, "peer-fingerprint")?.lineSequence()
            ?.map { it.trim(::coreSpace) }?.filter { it.isNotEmpty() && !it.startsWith("#") }
            ?.forEach { sb.append("peer-fingerprint ").append(it).append("\n") }

        val tc = inlineBlock(p.config, "tls-crypt")
        if (tc != null) {
            val f = File(dir, "conn-${fileTag(p.name)}-tc.key")
            f.writeText(tc + "\n")
            files.add(f)
            sb.append("tls-crypt ${f.absolutePath}\n")
        } else {
            directives(p.config, "tls-crypt").lastOrNull()?.let { sb.append(it).append("\n") }
        }

        val auth = inlineBlock(p.config, "auth-user-pass")
            ?: creds?.takeIf { (u, pw) -> credentialSafe(u) && credentialSafe(pw) }
                ?.let { (u, pw) -> "$u\n$pw" }
        if (auth != null)
            sb.append("<auth-user-pass>\n").append(auth).append("\n</auth-user-pass>\n")
        else
            directives(p.config, "auth-user-pass").lastOrNull { it != "auth-user-pass" }
                ?.let { sb.append(it).append("\n") }
        sb.append("</pull>\n")
        return sb.toString()
    }

    /** Session-wide options a server profile may set (no block can carry
     *  them): with a bare header, taken from the first profile. */
    private val SESSION_OPTIONS = listOf("keepalive", "reneg-sec")

    /**
     * The engine config for the session of @active: the [base] as written
     * (given a device name if it has none, and its prompted credentials for
     * a bare `auth-user-pass`), else a bare header with the first profile's
     * session-wide options; then @extraGlobal (session-wide directives, e.g.
     * the route-all options); then a `<pull>` block per other profile.
     * @creds holds the prompted credentials by profile name.  A profile's
     * [ActiveProfile.nonPqc] lets its server use a classical key exchange: in
     * its block, or at the top for a base that is no mesh (a global
     * tls-groups would weaken the mesh peers too).
     */
    fun buildConfig(
        active: List<ActiveProfile>,
        dir: File,
        creds: Map<String, Pair<String, String>>,
        extraGlobal: String = "",
    ): Result {
        val files = mutableListOf<File>()
        if (active.isEmpty()) return Result("", files)
        val base = base(active, creds)
        val sb = StringBuilder()
        if (base == null || !hasDirective(base.config, "dev"))
            sb.append("dev tun0\n")
        if (base != null) {
            sb.append(base.config)
            if (!base.config.endsWith("\n")) sb.append("\n")
            creds[base.name]?.let { (u, pw) ->
                // (credentials with line breaks are refused at the prompt and
                // by the service; never emit them here either)
                if (credentialSafe(u) && credentialSafe(pw) && promptsForCredentials(base.config))
                    sb.append("<auth-user-pass>\n$u\n$pw\n</auth-user-pass>\n")
            }
            if (base.nonPqc && !isMesh(base.config) &&
                !hasDirective(base.config, "tls-groups"))
                sb.append("tls-groups $NON_PQC_TLS_GROUPS\n")
        } else {
            for (o in SESSION_OPTIONS)
                directives(active.first().config, o).lastOrNull()?.let { sb.append(it).append("\n") }
        }
        sb.append(extraGlobal)
        for (p in active)
            if (p !== base) sb.append(pullBlock(p, creds[p.name], dir, files))
        return Result(sb.toString(), files)
    }
}
