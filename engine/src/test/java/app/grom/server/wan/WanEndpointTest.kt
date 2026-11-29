// SPDX-License-Identifier: Apache-2.0
package app.grom.server.wan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Endpoint parsing (D117).
 *
 * The point of these cases is that a *rejected* string stays rejected: the
 * rendezvous layer must never accept `http://user:pass@host` as `host`, because
 * the signed record would then describe something the operator did not type.
 */
class WanEndpointTest {

    @Test
    fun `an ipv4 literal with a port is accepted`() {
        val endpoint = WanEndpoint.parse("203.0.113.7:47002")
        assertEquals(WanEndpoint.Kind.IPV4, endpoint?.kind)
        assertEquals(47002, endpoint?.port)
        assertEquals("203.0.113.7:47002", endpoint?.authority())
    }

    @Test
    fun `a bracketed ipv6 literal is accepted and keeps its brackets`() {
        val endpoint = WanEndpoint.parse("[2001:db8::1]:47002")
        assertEquals(WanEndpoint.Kind.IPV6, endpoint?.kind)
        assertEquals("2001:db8::1", endpoint?.host)
        assertEquals("[2001:db8::1]:47002", endpoint?.authority())
        // An unbracketed v6 is ambiguous with `host:port` and is refused.
        assertNull(WanEndpoint.parse("2001:db8::1:47002"))
    }

    @Test
    fun `a hostname is lowered and a single label is legal`() {
        assertEquals("vps.example.com", WanEndpoint.parse("VPS.Example.COM:22")?.host)
        assertEquals(WanEndpoint.Kind.HOSTNAME, WanEndpoint.parse("nas:47002")?.kind)
    }

    @Test
    fun `a scheme, a path, a query, a fragment or credentials are all refused`() {
        listOf(
            "http://host:47002",
            "https://host:47002",
            "host:47002/path",
            "host:47002?x=1",
            "host:47002#frag",
            "user:pass@host:47002",
            "host with space:47002"
        ).forEach { assertNull("accepted '$it'", WanEndpoint.parse(it)) }
    }

    @Test
    fun `out of range ports and bad octets are refused`() {
        listOf("host:0", "host:65536", "host:-1", "host:abc", "host:", "256.1.1.1:1").forEach {
            assertNull("accepted '$it'", WanEndpoint.parse(it))
        }
    }

    @Test
    fun `surrounding whitespace is trimmed but an inner control character is refused`() {
        // A pasted address often arrives with a trailing newline; trimming it is
        // friendly and cannot change which host was meant.
        assertEquals("example.net:443", WanEndpoint.parse("example.net:443\n")?.authority())
        assertNull(WanEndpoint.parse("host\t:47002"))
        assertNull(WanEndpoint.parse("ho\nst:47002"))
    }

    @Test
    fun `parse and authority round trip`() {
        val endpoint = WanEndpoint.parse("example.net:443")!!
        assertEquals(endpoint, WanEndpoint.parse(endpoint.authority()))
        assertTrue(endpoint.toJson().containsKey("kind"))
    }
}
