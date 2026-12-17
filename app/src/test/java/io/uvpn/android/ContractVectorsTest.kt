// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** uvpn's vectors for every GUI (docs/GUI-CONTRACT.md section 6, STATUS.md) */
class ContractVectorsTest {

    private fun cases(name: String): List<JSONObject> {
        val json = JSONObject(File("../external/uvpn/test/vectors/$name").readText())
        val cases = json.getJSONArray("cases")
        assertTrue(cases.length() > 0)
        return (0 until cases.length()).map { cases.getJSONObject(it) }
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test fun clean() {
        for (c in cases("clean.json")) {
            val out = Clean.text(hex(c.getString("in_hex")), c.getInt("max"), c.getBoolean("lines"))
            assertEquals(c.getString("name"), c.getString("out"), out)
        }
    }

    @Test fun managedScreens() {
        for (c in cases("managed.json")) {
            val steps = c.getJSONArray("steps")
            for (i in 0 until steps.length()) {
                val step = steps.getJSONObject(i)
                val status = step.optJSONObject("status")?.let { s ->
                    s.keys().asSequence().associateWith { s.getString(it) }
                }
                val want = step.getJSONObject("expect")
                val got = ManagedScreen.of(status, FlavourTexts.all)
                val what = "${c.getString("name")}, step ${i + 1}"
                assertEquals(what, want.getString("screen"), got.screen)
                assertEquals(what, want.optString("line").ifEmpty { null }, got.line)
                assertEquals(what, want.optString("under").ifEmpty { null }, got.under)
                val buttons = want.optJSONArray("buttons") ?: JSONArray()
                assertEquals(what, (0 until buttons.length()).map { buttons.getString(it) }, got.buttons)
            }
        }
    }
}
