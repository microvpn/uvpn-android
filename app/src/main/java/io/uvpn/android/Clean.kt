// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

/**
 * Text from outside as it is shown (uvpn's docs/STATUS.md, "Cleaning";
 * cases: test/vectors/clean.json): nothing hidden or reordered by
 * invisible characters, nothing long enough to push the rest out of sight.
 */
internal object Clean {

    /** @bytes decoded as UTF-8 ([decode]), then cleaned */
    fun text(bytes: ByteArray, max: Int, lines: Boolean) = text(decode(bytes), max, lines)

    /** @b as UTF-8, with a U+FFFD for each maximal subpart of an ill-formed
     *  sequence (Unicode chapter 3), which Java's decoder does not give for
     *  a surrogate */
    fun decode(b: ByteArray): String {
        val s = StringBuilder()
        var i = 0
        while (i < b.size) {
            val c = b[i].toInt() and 0xff
            // the continuation bytes and the range of the first (Table 3-7)
            val (n, lo, hi) = when (c) {
                in 0x00..0x7f -> Triple(0, 0, 0)
                in 0xc2..0xdf -> Triple(1, 0x80, 0xbf)
                0xe0 -> Triple(2, 0xa0, 0xbf)
                0xed -> Triple(2, 0x80, 0x9f)
                in 0xe1..0xef -> Triple(2, 0x80, 0xbf)
                0xf0 -> Triple(3, 0x90, 0xbf)
                in 0xf1..0xf3 -> Triple(3, 0x80, 0xbf)
                0xf4 -> Triple(3, 0x80, 0x8f)
                else -> Triple(-1, 0, 0)
            }
            i++
            if (n < 0) {
                s.append('�')
                continue
            }
            var cp = c and (0x7f shr n)
            var k = 0
            while (k < n && i < b.size) {
                val d = b[i].toInt() and 0xff
                if (d !in (if (k == 0) lo else 0x80)..(if (k == 0) hi else 0xbf)) break
                cp = (cp shl 6) or (d and 0x3f)
                i++
                k++
            }
            if (k == n) s.appendCodePoint(cp) else s.append('�')
        }
        return s.toString()
    }

    /** @s with tabs as spaces, controls and the invisible and bidirectional
     *  marks dropped (a line break kept if @lines), cut at @max code points
     *  with "…" in place of the rest */
    fun text(s: String, max: Int, lines: Boolean): String {
        val b = StringBuilder()
        var n = 0
        var i = 0
        while (i < s.length) {
            var cp = s.codePointAt(i)
            i += Character.charCount(cp)
            if (cp == '\t'.code) cp = ' '.code
            if (dropped(cp, lines)) continue
            if (n == max) return b.append('…').toString()
            b.appendCodePoint(cp)
            n++
        }
        return b.toString()
    }

    private fun dropped(cp: Int, lines: Boolean) = when {
        cp == '\n'.code -> !lines
        cp < 0x20 || cp in 0x7f..0x9f -> true
        cp == 0x061c || cp in 0x200b..0x200f || cp in 0x202a..0x202e -> true
        cp in 0x2060..0x2069 || cp == 0xfeff -> true
        else -> false
    }
}
