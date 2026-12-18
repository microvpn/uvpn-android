// SPDX-License-Identifier: MPL-2.0
/*
 * Copyright (C) 2026 Clavenza Srl
 * Author: Antonio Quartulli <antonio@clavenza.it>
 */
package io.uvpn.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigMergeTest {

    private fun drop(text: String): Pair<String, List<String>> {
        val dropped = mutableListOf<String>()
        return ConfigMerge.dropUnsafeDirectives(text) { dropped.add(it) } to dropped
    }

    @Test fun dropsUnsafeDirectives() {
        val (safe, dropped) = drop("client\n  tun-fd 3\nconfig /etc/x.conf\n# tun-fd 4\n<ca>\ntun-fd 5\n</ca>\n")
        assertEquals("client\n\n\n# tun-fd 4\n<ca>\ntun-fd 5\n</ca>\n", safe)
        assertEquals(listOf("tun-fd", "config"), dropped)
    }

    @Test fun crInsideDirective() {
        assertEquals("\n" to listOf("tun-fd"), drop("tun\r-fd 3\r\n"))
        assertEquals("\n" to listOf("config"), drop("con\rfig /etc/x.conf\r\n"))
    }

    @Test fun crInsideTag() {
        assertEquals("<x>\na\n</x>\n\n" to listOf("tun-fd"), drop("<x\r>\na\n</x>\ntun-fd 3\n"))
    }

    @Test fun crlfProfileKeepsItsContent() {
        val (safe, dropped) = drop("client\r\nremote a 1\r\n<ca>\r\nAAA\r\n</ca>\r\n")
        assertEquals("client\nremote a 1\n<ca>\nAAA\n</ca>\n", safe)
        assertTrue(dropped.isEmpty())
    }

    @Test fun checksReadCrsAsTheEngine() {
        assertTrue(ConfigMerge.promptsForCredentials("auth-user\r-pass\r\n"))
        assertFalse(ConfigMerge.promptsForCredentials("auth-user-pass\n<auth-user\r-pass>\nu\np\n</auth-user-pass>\n"))
        assertTrue(ConfigMerge.isMesh("<pe\rer>\nname x\n</peer>\n"))
        assertTrue(ConfigMerge.isMesh("if\rconfig 10.0.0.1 255.255.255.0\n"))
        assertEquals(listOf("a:1"), ConfigMerge.serverLabels("re\rmote a 1\r\n"))
    }
}
