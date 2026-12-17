// SPDX-License-Identifier: MPL-2.0
import groovy.json.JsonSlurper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class FlavourTest {

    private fun parse(json: String) = Flavour.check(JsonSlurper().parseText(json))

    private fun refused(json: String, key: String) {
        try {
            parse(json)
            fail("accepted: $json")
        } catch (e: FlavourRefused) {
            assertEquals(json, key, e.key)
        }
    }

    private val managed = """"format": 1, "id": "example", "product": "Example VPN", "mode": "managed",
        "assets": {"logo": "logo.png", "icon": "icon.png"},
        "android": {"package": "com.example.vpn", "provider": "com.example.vpn.ExampleProvider", "sources": "src"}"""

    @Test fun vanilla() {
        val f = parse("""{"format": 1, "id": "uvpn", "product": "uvpn", "mode": "vanilla"}""")
        assertFalse(f.managed)
        assertEquals(Flavour.UVPN_PACKAGE, f.packageName)
        assertEquals("Sign in", f.texts["sign_in"])
        assertEquals(null, f.logo)
    }

    @Test fun managedWithTexts() {
        val f = parse("""{$managed, "colours": {"accent": "#2F6FEB"},
            "texts": {"sign_in": "Log in", "error": {"network": "Offline.", "quota": "Over quota."},
                      "later_key": 5},
            "support": "https://support.example.com/vpn"}""")
        assertTrue(f.managed)
        assertEquals("com.example.vpn", f.packageName)
        assertEquals("Log in", f.texts["sign_in"])
        assertEquals("Offline.", f.texts["error.network"])
        assertEquals("Over quota.", f.texts["error.quota"])
        assertFalse(f.texts.containsKey("later_key"))
        assertEquals(mapOf("accent" to "#2F6FEB"), f.colours)
    }

    @Test fun refusals() {
        refused("""[]""", "format")
        refused("""{"format": true, "id": "a", "product": "A"}""", "format")
        refused("""{"format": 2, "id": "a", "product": "A"}""", "format")
        refused("""{"format": 1, "id": "Bad", "product": "A"}""", "id")
        refused("""{"format": 1, "id": "uvpn", "product": ""}""", "product")
        refused("""{"format": 1, "id": "uvpn", "product": "${"x".repeat(33)}"}""", "product")
        refused("""{"format": 1, "id": "uvpn", "product": "a\nb"}""", "product")
        refused("""{"format": 1, "id": "uvpn", "product": "A", "mode": "kiosk"}""", "mode")
        refused("""{"format": 1, "id": "e", "product": "E", "mode": "managed",
            "android": {"package": "com.e"}}""", "assets.logo")
        refused("""{"format": 1, "id": "uvpn", "product": "A", "assets": {"logo": "../x.png"}}""", "assets.logo")
        refused("""{"format": 1, "id": "uvpn", "product": "A", "colours": {"accent": "red"}}""", "colours.accent")
        refused("""{$managed, "texts": {"sign_in": "Hi {user}"}}""", "texts.sign_in")
        refused("""{$managed, "texts": {"error": "x"}}""", "texts.error")
        refused("""{$managed, "support": "http://example.com"}""", "support")
        refused("""{$managed, "support": "https://"}""", "support")
    }

    @Test fun androidPackage() {
        refused("""{"format": 1, "id": "example", "product": "E"}""", "android.package")
        refused("""{"format": 1, "id": "example", "product": "E", "android": {"package": "io.uvpn.android"}}""",
            "android.package")
        refused("""{"format": 1, "id": "example", "product": "E", "android": {"package": "io.uvpn.android.x"}}""",
            "android.package")
        refused("""{"format": 1, "id": "example", "product": "E", "android": {"package": "nodots"}}""",
            "android.package")
    }

    @Test fun provider() {
        val f = parse("{$managed}")
        assertEquals("com.example.vpn.ExampleProvider", f.provider)
        assertEquals("src", f.sources)
        val assets = """"assets": {"logo": "l.png", "icon": "i.png"}"""
        refused("""{"format": 1, "id": "e", "product": "E", "mode": "managed", $assets,
            "android": {"package": "com.e"}}""", "android.provider")
        refused("""{"format": 1, "id": "e", "product": "E", "android": {"package": "com.e", "provider": "com.e.P"}}""",
            "android.provider")
        refused("""{"format": 1, "id": "e", "product": "E", "mode": "managed", $assets,
            "android": {"package": "com.e", "provider": "P; evil()"}}""", "android.provider")
        refused("""{"format": 1, "id": "e", "product": "E", "mode": "managed", $assets,
            "android": {"package": "com.e", "provider": "com.e.P", "sources": "../app"}}""", "android.sources")
    }

    @Test fun native() {
        assertEquals(null, parse("{$managed}").native)
        val assets = """"assets": {"logo": "l.png", "icon": "i.png"}"""
        val f = parse("""{"format": 1, "id": "e", "product": "E", "mode": "managed", $assets,
            "android": {"package": "com.e", "provider": "com.e.P", "native": "jni"}}""")
        assertEquals("jni", f.native)
        for (bad in listOf("\"../jni\"", "\"/tmp\"", "1"))
            refused("""{"format": 1, "id": "e", "product": "E", "mode": "managed", $assets,
                "android": {"package": "com.e", "provider": "com.e.P", "native": $bad}}""", "android.native")
    }

    @Test fun hiddenCharactersDoNotCount() {
        // 32 characters and a right-to-left override: still 32
        parse("""{"format": 1, "id": "uvpn", "product": "${"x".repeat(32)}‮"}""")
    }

    /** uvpn's vectors for every GUI's flavour check (GUI-CONTRACT.md section 6) */
    @Test fun contractVectors() {
        val file = File("../external/uvpn/test/vectors/flavour.json")
        val cases = (JsonSlurper().parse(file, "UTF-8") as Map<*, *>)["cases"] as List<*>
        assertTrue(cases.isNotEmpty())
        for (c in cases.map { it as Map<*, *> }) {
            val name = c["name"]
            val got = try {
                Flavour.check(c["json"], android = false)
            } catch (e: FlavourRefused) {
                assertEquals("$name", c["refused"], e.key)
                continue
            }
            val ok = c["ok"] as? Map<*, *> ?: throw AssertionError("$name: accepted")
            val values = mapOf(
                "id" to got.id, "product" to got.product,
                "mode" to if (got.managed) "managed" else "vanilla",
                "logo" to got.logo, "icon" to got.icon, "colours" to got.colours, "support" to got.support,
            )
            for ((k, want) in ok) {
                if (k == "texts") {
                    for ((t, text) in want as Map<*, *>) assertEquals("$name: $t", text, got.texts[t])
                } else {
                    assertEquals("$name: $k", want, values[k])
                }
            }
        }
    }

    @Test fun onAccent() {
        assertEquals("#0B1A13", FlavourResTask.onAccent("#00FF9C"))
        assertEquals("#FFFFFF", FlavourResTask.onAccent("#1A3A8A"))
    }

    @Test fun escapes() {
        assertEquals("\\@home", FlavourResTask.esc("@home"))
        assertEquals("It\\'s &lt;b&gt; \\\"q\\\" &amp; \\\\", FlavourResTask.esc("It's <b> \"q\" & \\"))
    }
}
