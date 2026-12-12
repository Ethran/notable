package com.ethran.notable.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectCredentialsTest {
    @Test
    fun newCredentials_meetAndroidsRules_andCanBeReadOffTheScreen() {
        repeat(100) {
            val credentials = ReceiverSecrets.newCredentials()
            // Android requires DIRECT-xy; the rest is ours.
            assertTrue(credentials.name, Regex("DIRECT-NT-[a-z2-9]{4}").matches(credentials.name))
            // WPA2 takes 8 to 63 characters.
            assertEquals(16, credentials.passphrase.length)
            assertTrue(credentials.passphrase.none { it in "01loiIO" })
        }
    }

    // Random: equal by chance once in 31^20 runs.
    @Test
    fun newCredentials_differEachTime() {
        assertNotEquals(ReceiverSecrets.newCredentials(), ReceiverSecrets.newCredentials())
    }
}
