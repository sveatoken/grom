// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The public-URL banner parser (D137).
 *
 * Every case here is a line an edge can actually print, and every assertion is
 * about what Grom reports — never about what it "should" be able to guess. The
 * point of the class under test is that no rule needs a socket to prove.
 */
class PublicUrlTest {

    @Test
    fun `the https address wins over the plain one`() {
        val found = PublicUrl.read(
            listOf(
                "You can access local server via following URL(s):",
                "http://abc123.a.pinggy.link",
                "https://abc123.a.pinggy.link"
            )
        )
        assertEquals("https://abc123.a.pinggy.link", found.preferred)
        assertEquals(
            listOf("https://abc123.a.pinggy.link", "http://abc123.a.pinggy.link"),
            found.urls
        )
    }

    @Test
    fun `a plain address alone is never reported as the url`() {
        val found = PublicUrl.read(listOf("http://abc123.a.pinggy.link"))
        // The address is known, but it is not the URL Grom hands to an app: an
        // http address would be a downgrade presented as convenience.
        assertNull(found.preferred)
        assertEquals(listOf("http://abc123.a.pinggy.link"), found.urls)
    }

    @Test
    fun `the edge's own pages are not the tunnel`() {
        val found = PublicUrl.read(
            listOf(
                "Visit https://pinggy.io for plans",
                "Dashboard: https://dashboard.pinggy.io",
                "Docs: https://docs.pinggy.io/http_tunnels/",
                "Blog: https://blog.pinggy.io/post",
                "localhost is http://localhost:8080",
                "https://real123.a.pinggy.link"
            )
        )
        assertEquals(listOf("https://real123.a.pinggy.link"), found.urls)
        assertEquals("https://real123.a.pinggy.link", found.preferred)
    }

    @Test
    fun `trailing prose punctuation is not part of the address`() {
        val found = PublicUrl.read(listOf("(see https://abc123.a.pinggy.link)."))
        assertEquals("https://abc123.a.pinggy.link", found.preferred)
    }

    @Test
    fun `a domain Grom has never heard of is still accepted`() {
        // The parser matches by scheme on purpose: an edge that moves to a new
        // domain must keep working without a code change.
        val found = PublicUrl.read(listOf("https://abc123.some-new-edge.example"))
        assertEquals("https://abc123.some-new-edge.example", found.preferred)
    }

    @Test
    fun `a host with a path and a port keeps them`() {
        val found = PublicUrl.read(listOf("https://abc123.a.pinggy.link:8443/grom"))
        assertEquals("https://abc123.a.pinggy.link:8443/grom", found.preferred)
        assertEquals("abc123.a.pinggy.link", PublicUrl.hostOf(found.preferred!!))
    }

    @Test
    fun `duplicates collapse and order is kept within a scheme`() {
        val found = PublicUrl.read(
            listOf(
                "https://one.a.pinggy.link https://two.a.pinggy.link",
                "https://one.a.pinggy.link"
            )
        )
        assertEquals(
            listOf("https://one.a.pinggy.link", "https://two.a.pinggy.link"),
            found.urls
        )
    }

    @Test
    fun `nothing to find is an empty answer, not an error`() {
        val found = PublicUrl.read(listOf("Welcome to the edge", "Your tunnel is ready"))
        assertTrue(found.isEmpty)
        assertNull(found.preferred)
        assertNull(found.lifetimeMs)
    }

    @Test
    fun `a stated lifetime is read in every unit the edge uses`() {
        assertEquals(60L * 60_000, PublicUrl.lifetimeMs(listOf("Your tunnel will expire in 60 minutes")))
        assertEquals(3_600_000L, PublicUrl.lifetimeMs(listOf("session expires in 1 hour")))
        assertEquals(90_000L, PublicUrl.lifetimeMs(listOf("expired in 90 seconds")))
        assertEquals(86_400_000L, PublicUrl.lifetimeMs(listOf("Your tunnel will expire in 1 day")))
    }

    @Test
    fun `no stated lifetime is null, never a default`() {
        assertNull(PublicUrl.lifetimeMs(listOf("Your tunnel is ready")))
        assertNull(PublicUrl.lifetimeMs(listOf("expire in 0 minutes")))
        assertNull(PublicUrl.lifetimeMs(listOf("expire in a while")))
    }

    @Test
    fun `an absurd lifetime is ignored rather than believed`() {
        assertNull(PublicUrl.lifetimeMs(listOf("expire in 4000 days")))
    }

    @Test
    fun `a lifetime that would overflow is refused, never returned negative`() {
        // `value * factor` wraps to a negative number for these, and a negative
        // product slips past a plain `> MAX` check. The answer has to be null:
        // a lifetime the parser cannot represent must never be reported as one
        // the edge "stated".
        assertNull(PublicUrl.lifetimeMs(listOf("expire in 9223372036854775807 minutes")))
        assertNull(PublicUrl.lifetimeMs(listOf("expire in 9223372036854775807 days")))
        assertNull(PublicUrl.lifetimeMs(listOf("expire in 100000000000000000 hours")))
    }

    @Test
    fun `a scheme without a host is not an address`() {
        assertEquals(emptyList<String>(), PublicUrl.extract("https://"))
        assertEquals(emptyList<String>(), PublicUrl.extract("https:///path"))
        assertEquals(emptyList<String>(), PublicUrl.extract("not a url at all"))
    }

    @Test
    fun `isSecure only accepts https`() {
        assertTrue(PublicUrl.isSecure("https://a.example"))
        assertFalse(PublicUrl.isSecure("http://a.example"))
        assertFalse(PublicUrl.isSecure(null))
    }

    @Test
    fun `the scheme is matched regardless of case`() {
        // The URL pattern is case-insensitive, so a banner that prints the
        // scheme in capitals must still rank as HTTPS and not be demoted to
        // "anything else" (which would leave it out of `preferred`).
        val found = PublicUrl.read(listOf("HTTP://a.example", "HTTPS://b.example"))
        assertEquals("HTTPS://b.example", found.preferred)
        assertEquals(listOf("HTTPS://b.example", "HTTP://a.example"), found.urls)
        assertTrue(PublicUrl.isSecure("HTTPS://a.example"))
    }

    @Test
    fun `a hostile banner cannot cost unbounded work`() {
        // 300 lines of noise: the reader keeps a bounded number of them. The
        // address that matters is on the first line, which is where a real edge
        // prints it, so bounding the input cannot lose it.
        val noisy = listOf("https://target.a.example") +
            (1..300).map { "line $it https://h$it.a.example" }
        val found = PublicUrl.read(noisy)
        assertTrue(found.urls.size <= 200)
        assertEquals("https://target.a.example", found.preferred)
    }
}
