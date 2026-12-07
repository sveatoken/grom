// SPDX-License-Identifier: Apache-2.0
package app.grom.server.superserver.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rule for the address an operator publishes (D150).
 *
 * The value is typed by hand on a phone, so every refusal below is a way an
 * operator can get it wrong: plain `http` would put an app key on the wire, a
 * path would make the base URL unusable, and a loopback address is a typo that
 * points clients at their own device.
 */
class OperatorPublicUrlTest {

    @Test
    fun `an ordinary https host is accepted and normalised`() {
        assertEquals("https://grom.example.com", OperatorPublicUrl.normalize("https://grom.example.com"))
        assertEquals("https://grom.example.com", OperatorPublicUrl.normalize("  https://GROM.Example.COM/  "))
        assertEquals("https://grom.example.com:8443", OperatorPublicUrl.normalize("https://grom.example.com:8443"))
        assertEquals("https://203.0.113.10", OperatorPublicUrl.normalize("https://203.0.113.10"))
        assertNull(OperatorPublicUrl.problem("https://grom.example.com"))
    }

    @Test
    fun `a blank value means no published address, and is not a problem`() {
        assertNull(OperatorPublicUrl.normalize(null))
        assertNull(OperatorPublicUrl.normalize(""))
        assertNull(OperatorPublicUrl.normalize("   "))
        assertNull(OperatorPublicUrl.problem(null))
        assertNull(OperatorPublicUrl.problem("  "))
    }

    @Test
    fun `plain http is refused because it would expose an app key`() {
        val problem = OperatorPublicUrl.problem("http://grom.example.com")
        assertTrue(problem!!.contains("https://"))
        assertNull(OperatorPublicUrl.normalize("http://grom.example.com"))
    }

    @Test
    fun `anything that is not an https url is refused`() {
        for (raw in listOf("grom.example.com", "//grom.example.com", "ftp://grom.example.com")) {
            assertTrue("expected refusal for $raw", OperatorPublicUrl.problem(raw) != null)
            assertNull(OperatorPublicUrl.normalize(raw))
        }
    }

    @Test
    fun `a base url has no path, query, fragment or credentials`() {
        for (raw in listOf(
            "https://grom.example.com/v1",
            "https://grom.example.com/v1/",
            "https://grom.example.com?x=1",
            "https://grom.example.com#top",
            "https://user:pass@grom.example.com"
        )) {
            assertTrue("expected refusal for $raw", OperatorPublicUrl.problem(raw) != null)
            assertNull(OperatorPublicUrl.normalize(raw))
        }
        // One trailing slash is just the base URL spelled politely.
        assertEquals("https://grom.example.com", OperatorPublicUrl.normalize("https://grom.example.com/"))
    }

    @Test
    fun `this phone cannot be its own published address`() {
        for (raw in listOf(
            "https://localhost",
            "https://app.localhost",
            "https://127.0.0.1",
            "https://127.1.2.3:8443",
            "https://0.0.0.0"
        )) {
            val problem = OperatorPublicUrl.problem(raw)
            assertTrue("expected refusal for $raw", problem != null)
            assertTrue(problem!!.contains("this phone"))
            assertNull(OperatorPublicUrl.normalize(raw))
        }
    }

    @Test
    fun `a port must be a number a listener could use`() {
        assertNull(OperatorPublicUrl.problem("https://grom.example.com:443"))
        assertNull(OperatorPublicUrl.problem("https://grom.example.com:65535"))
        for (raw in listOf(
            "https://grom.example.com:0",
            "https://grom.example.com:65536",
            "https://grom.example.com:",
            "https://grom.example.com:https"
        )) {
            assertTrue("expected refusal for $raw", OperatorPublicUrl.problem(raw) != null)
        }
    }

    @Test
    fun `a host that is not a name is refused`() {
        for (raw in listOf(
            "https://",
            "https://-grom.example.com",
            "https://grom..example.com",
            "https://grom.example.com.",
            "https://gro m.example.com",
            "https://gro\u0001m.example.com"
        )) {
            assertTrue("expected refusal for $raw", OperatorPublicUrl.problem(raw) != null)
        }
    }

    @Test
    fun `an ipv4 address must be a real one`() {
        assertTrue(OperatorPublicUrl.problem("https://999.1.1.1") != null)
        assertNull(OperatorPublicUrl.problem("https://8.8.8.8"))
    }

    @Test
    fun `an ipv6 literal is refused rather than half-parsed`() {
        assertTrue(OperatorPublicUrl.problem("https://[::1]:443") != null)
        assertTrue(OperatorPublicUrl.problem("https://::1") != null)
    }

    @Test
    fun `an address longer than the cap is refused`() {
        val host = "a".repeat(OperatorPublicUrl.MAX_LENGTH)
        assertTrue(OperatorPublicUrl.problem("https://$host") != null)
        assertNull(OperatorPublicUrl.normalize("https://$host"))
    }
}
