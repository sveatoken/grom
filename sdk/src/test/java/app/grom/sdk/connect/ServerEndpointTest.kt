// SPDX-License-Identifier: Apache-2.0
package app.grom.sdk.connect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Endpoint-agnostic configuration (D122).
 *
 * The same client talks to a loopback server or a remote one; only the
 * configuration value changes. A bare `host:port` is refused because guessing a
 * scheme would silently choose a security level.
 */
class ServerEndpointTest {

    @Test
    fun `the local form points at loopback`() {
        val endpoint = ServerEndpoint.local()
        assertEquals(ServerEndpoint.Kind.LOCAL, endpoint.kind)
        assertEquals("http://127.0.0.1:47002", endpoint.baseUrl)
        assertTrue(endpoint.isLocal())
    }

    @Test
    fun `a remote form keeps its scheme`() {
        assertEquals("https://vps.example.com:443", ServerEndpoint.remote("https://vps.example.com:443").baseUrl)
        assertEquals(ServerEndpoint.Kind.REMOTE, ServerEndpoint.remote("https://vps.example.com:443").kind)
    }

    @Test
    fun `fromConfig reads both documented forms`() {
        assertEquals(ServerEndpoint.local(47003), ServerEndpoint.fromConfig("local:47003"))
        assertEquals(
            "https://example.net:8443",
            ServerEndpoint.fromConfig("https://example.net:8443")?.baseUrl
        )
        assertTrue(ServerEndpoint.isLocalConfig("LOCAL:47002"))
        assertFalse(ServerEndpoint.isLocalConfig("https://example.net:443"))
    }

    @Test
    fun `an empty or bare value is refused, never defaulted`() {
        assertNull(ServerEndpoint.fromConfig(null))
        assertNull(ServerEndpoint.fromConfig(""))
        // No scheme: the caller has to say http or https.
        assertNull(ServerEndpoint.fromConfig("example.net:443"))
    }

    @Test
    fun `a path, query, fragment or credentials are refused`() {
        listOf(
            "https://example.net:443/api",
            "https://example.net:443?x=1",
            "https://example.net:443#f",
            "https://user:pass@example.net:443"
        ).forEach { assertNull("accepted '$it'", ServerEndpoint.fromConfig(it)) }
    }

    @Test
    fun `an out of range local port is refused`() {
        assertNull(ServerEndpoint.fromConfig("local:0"))
        assertNull(ServerEndpoint.fromConfig("local:70000"))
        assertNull(ServerEndpoint.fromConfig("local:abc"))
    }

    @Test
    fun `the endpoint builds a client with that base url`() {
        val endpoint = ServerEndpoint.fromConfig("local:47004")!!
        assertEquals("http://127.0.0.1:47004", endpoint.client().baseUrl)
    }
}
