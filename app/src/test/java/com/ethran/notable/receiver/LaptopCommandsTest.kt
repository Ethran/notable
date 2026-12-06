package com.ethran.notable.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun joiningDirect_makesTheProfileOnTheSecondInterface() {
        val commands = directJoinCommands(DirectCredentials("DIRECT-NT-abcd", "secret"))
        val lines = commands.lines().filterNot { it.startsWith('#') }
        assertTrue("sudo iw dev <wifi> interface add notable0 type managed" in commands)
        // Stops before nmcli when the interface doesn't exist.
        assertEquals("ip link show notable0 >/dev/null && \\", lines.first())
        assertTrue("ifname notable0 con-name notable-direct ssid DIRECT-NT-abcd" in commands)
        assertTrue("wifi-sec.psk secret" in commands)
        // Never the default route, and the tablet can't connect to the computer.
        assertTrue("ipv4.never-default yes" in commands)
        assertTrue("connection.zone block" in commands)
        assertEquals("nmcli --wait 15 con up notable-direct", lines.last())
        // One command: every line but the last continues it, so a failed check stops the rest.
        assertTrue(lines.dropLast(1).all { it.endsWith("\\") })
        assertFalse("curl" in commands)
    }

    @Test
    fun pushingDirect_isTheUsbPushOverTheSecondInterface() {
        assertEquals(
            """
            curl -q --noproxy '*' --interface 'if!notable0' -T paper.pdf -H "Expect:" \
              -H "Authorization: Bearer tok" \
              "http://192.168.49.1:8765/pdf?name=paper.pdf"
            """.trimIndent(),
            directPushCommands("tok", "192.168.49.1"),
        )
    }

    @Test
    fun direct_noBangInDoubleQuotes() {
        // An interactive Bash expands "!..." from its history, so the pasted command would change.
        for (commands in listOf(
            directJoinCommands(DirectCredentials("DIRECT-NT-abcd", "secret")),
            directPushCommands("tok", "192.168.49.1"),
        )) {
            val doubleQuoted = commands.split('"').filterIndexed { i, _ -> i % 2 == 1 }
            assertTrue(commands, doubleQuoted.none { '!' in it })
        }
    }

    @Test
    fun direct_commandsWaitForTheInputsTheyNeed() {
        assertEquals("…", directJoinCommands(null))
        assertEquals("…", directPushCommands(null, "192.168.49.1"))
        assertEquals("…", directPushCommands("tok", null))
    }
}
