package com.ethran.notable.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The commands the settings show, copied to a computer's shell as they are. */
class LaptopCommandsTest {
    @Test
    fun usb_forwardsThePort_andPushesWithTheToken() {
        assertEquals(
            """
            adb forward tcp:8765 tcp:8765 && \
            curl -q --noproxy '*' -T paper.pdf -H "Expect:" \
              -H "Authorization: Bearer tok" \
              "http://localhost:8765/pdf?name=paper.pdf"
            """.trimIndent(),
            usbPushCommands("tok"),
        )
    }

    @Test
    fun direct_checksTheInterfaceFirst_andPushesOverIt() {
        val commands = directPushCommands(DirectCredentials("DIRECT-NT-abcd", "secret"), "tok", "192.168.49.1")
        val lines = commands.lines()
        // Stops with a message, before nmcli runs, when IFACE isn't set or isn't an interface.
        assertTrue(lines.first(), lines.first().startsWith(": \"\${IFACE:?set IFACE="))
        assertTrue(lines.first(), "ip link show \"\$IFACE\" >/dev/null && \\" in lines.first())
        assertTrue("802-11-wireless.ssid DIRECT-NT-abcd" in commands)
        assertTrue("wifi-sec.psk secret" in commands)
        // Bound to the second interface, so the computer's other network keeps its routes.
        assertTrue("--interface \"if!\$IFACE\"" in commands)
        assertTrue(lines.last(), lines.last().endsWith("\"http://192.168.49.1:8765/pdf?name=paper.pdf\""))
        // One command: every line but the last continues it.
        assertTrue(lines.dropLast(1).all { it.endsWith("\\") })
    }

    @Test
    fun direct_withoutCredentials_isNotRunnable() {
        assertEquals("…", directPushCommands(null, "tok", DEFAULT_DIRECT_ADDRESS))
    }
}
