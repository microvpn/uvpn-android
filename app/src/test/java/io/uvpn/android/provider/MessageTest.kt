// SPDX-License-Identifier: MPL-2.0
package io.uvpn.android.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessageTest {

    @Test fun parseRequestWithBody() {
        val m = Message.parse("op=tunnel-up\nid=7\nunknown=x\n\nremote vpn.example.com\n")!!
        assertEquals("tunnel-up", m.op)
        assertEquals("7", m.id)
        assertEquals("x", m["unknown"])
        assertEquals("remote vpn.example.com\n", m.body)
    }

    @Test fun parseIgnoresJunkLines() {
        val m = Message.parse("ev=user\r\nno equals\n=empty\nBad=1\naction=sign-in\naction=again")!!
        assertEquals("user", m.ev)
        assertEquals("sign-in", m["action"]) // the first one counts
        assertNull(m["Bad"])
        assertNull(m.body)
    }

    @Test fun parseRefusals() {
        assertNull(Message.parse(""))
        assertNull(Message.parse("\n\nbody only"))
        assertNull(Message.parse("op=log\nid=1\ntext=" + "x".repeat(Message.MAX_HEAD)))
        assertNull(Message.parse("op=tunnel-up\nid=1\n\n" + "x".repeat(Message.MAX_BODY + 1)))
    }

    @Test fun formatRoundTrip() {
        val m = Message.request("account-set", "3", "state" to "signed-in", "user" to "ann",
            "organisation" to null)
        assertEquals("op=account-set\nid=3\nstate=signed-in\nuser=ann\n", m.format())
        val p = Message.request("tunnel-up", "4", body = "client\n")
        assertEquals("op=tunnel-up\nid=4\n\nclient\n", p.format())
        assertEquals("client\n", Message.parse(p.format())!!.body)
    }

    @Test fun formatKeepsValuesOnOneLine() {
        val m = Message.error("5", "EINVAL", "line one\nop=forged")
        assertEquals("id=5\nstatus=error\nerrno=EINVAL\nmessage=line one op=forged\n", m.format())
    }

    @Test fun summaryHidesTheBody() {
        val m = Message.request("tunnel-up", "1", body = "<key>secret</key>")
        assertEquals("op=tunnel-up id=1 (body: 17 bytes)", m.summary())
    }

    @Test fun clean() {
        assertEquals("a b c", Message.clean("a\tb\nc"))
        assertEquals("ab", Message.clean("a‮b\u0000"))
        // cut on a character: 3-byte characters, 256 bytes hold 85 of them
        assertEquals("€".repeat(85), Message.clean("€".repeat(100)))
    }
}
