// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The "how a client connects" card (D142).
 *
 * These tests exist because the card's whole value is *not* lying: an address
 * shown over a stopped plane, a lost interface or a half-open tunnel is worse
 * than no address, and every one of those cases is a pure function of the
 * status document.
 */
class ConnectModelTest {

    private fun superBlock(
        enabled: Boolean = true,
        running: Boolean = true,
        bind: String = "LOOPBACK",
        address: String = "127.0.0.1:47002",
        stale: Boolean = false,
        error: String? = null,
        port: Int = 47002
    ): Map<String, Any?> = mapOf(
        "enabled" to enabled,
        "running" to running,
        "bind" to bind,
        "address" to address,
        "stale" to stale,
        "error" to error,
        "port" to port
    )

    private val grantable = listOf(
        "status.read", "config.read", "services.read", "services.call",
        "ai.read", "ai.chat", "apps.read", "apps.call"
    )

    @Test
    fun `an app on the same phone is given the loopback URL`() {
        val card = ConnectModel.build(superBlock(), publicUrl = null, appKeyScopes = emptyList())
        assertEquals(ConnectState.LOOPBACK, card.state)
        assertEquals("http://127.0.0.1:47002", card.url)
        // Without a key the probe asks the one route that needs no credential.
        assertEquals("curl -sS 'http://127.0.0.1:47002/v1/health'", card.curl)
        assertTrue(card.copyable)
        assertFalse(card.hasKey)
    }

    @Test
    fun `a live tunnel replaces the local address and stays https`() {
        val card = ConnectModel.build(
            superBlock(),
            publicUrl = "https://grom-123.free.pinggy.net",
            appKeyScopes = emptyList()
        )
        assertEquals(ConnectState.TUNNEL, card.state)
        assertEquals("https://grom-123.free.pinggy.net", card.url)
    }

    @Test
    fun `a stopped plane offers no address even when a tunnel printed one`() {
        // The tunnel forwards to a port nothing listens on; presenting its URL
        // would be the false-green mistake this model exists to prevent.
        val card = ConnectModel.build(
            superBlock(running = false),
            publicUrl = "https://grom-123.free.pinggy.net",
            appKeyScopes = emptyList()
        )
        assertEquals(ConnectState.OFF, card.state)
        assertNull(card.url)
        assertNull(card.curl)
        assertFalse(card.copyable)
    }

    @Test
    fun `a plane bound to an address the phone lost offers no address`() {
        val card = ConnectModel.build(
            superBlock(bind = "LAN", address = "192.168.1.5:47002", stale = true),
            publicUrl = null,
            appKeyScopes = emptyList()
        )
        assertEquals(ConnectState.STALE, card.state)
        assertNull(card.url)
    }

    @Test
    fun `a failed start is named as an error, never as an address`() {
        val card = ConnectModel.build(
            superBlock(running = false, error = "BIND_FAILED: port in use"),
            publicUrl = null,
            appKeyScopes = emptyList()
        )
        assertEquals(ConnectState.ERROR, card.state)
        assertNull(card.url)
    }

    @Test
    fun `a wildcard bind has no single URL to print`() {
        val card = ConnectModel.build(
            superBlock(bind = "PUBLIC", address = "0.0.0.0:47002"),
            publicUrl = null,
            appKeyScopes = emptyList()
        )
        assertEquals(ConnectState.PUBLIC, card.state)
        assertNull(card.url)
        assertEquals(47002, card.port)
    }

    @Test
    fun `a LAN bind is a usable URL for the local network`() {
        val card = ConnectModel.build(
            superBlock(bind = "LAN", address = "192.168.1.5:47002"),
            publicUrl = null,
            appKeyScopes = emptyList()
        )
        assertEquals(ConnectState.LAN, card.state)
        assertEquals("http://192.168.1.5:47002", card.url)
    }

    @Test
    fun `an enabled key turns the probe into a scoped call with a placeholder`() {
        val card = ConnectModel.build(
            superBlock(),
            publicUrl = null,
            appKeyScopes = listOf<List<String>?>(grantable)
        )
        assertTrue(card.hasKey)
        assertEquals(grantable.sorted(), card.scopes)
        assertNotNull(card.curl)
        val curl = card.curl!!
        assertTrue(curl.contains(ConnectModel.BEARER_HEADER))
        assertTrue(curl.endsWith("/v1/status'"))
        // The card is on screen on every refresh: it must never echo a secret.
        assertTrue(curl.contains(ConnectModel.KEY_PLACEHOLDER))
    }

    @Test
    fun `keys that do not share scopes are reported as differing, not unioned`() {
        val card = ConnectModel.build(
            superBlock(),
            publicUrl = null,
            appKeyScopes = listOf<List<String>?>(
                listOf("status.read"),
                listOf("status.read", "ai.chat")
            )
        )
        assertEquals(2, card.keyCount)
        assertTrue(card.scopesVary)
        assertTrue(card.scopes.isEmpty())
        assertFalse(card.scopesUnreadable)
    }

    @Test
    fun `an unreadable scope list is named, never guessed`() {
        // A hand-edited file can carry a scope name this build does not know;
        // printing it as a grant would promise a permission that does not exist.
        val card = ConnectModel.build(
            superBlock(),
            publicUrl = null,
            appKeyScopes = listOf<List<String>?>(null)
        )
        assertTrue(card.scopesUnreadable)
        assertFalse(card.scopesVary)
        assertTrue(card.scopes.isEmpty())
        assertTrue(card.hasKey)
    }

    @Test
    fun `a key with no scopes is empty, not differing or unreadable`() {
        val card = ConnectModel.build(
            superBlock(),
            publicUrl = null,
            appKeyScopes = listOf<List<String>?>(emptyList())
        )
        assertEquals(1, card.keyCount)
        assertFalse(card.scopesVary)
        assertFalse(card.scopesUnreadable)
        assertTrue(card.scopes.isEmpty())
    }

    @Test
    fun `a tunnel address with a path, query or userinfo is refused`() {
        assertNull(ConnectModel.tunnelUrl("https://user@grom.example.net"))
        assertNull(ConnectModel.tunnelUrl("https://grom.example.net/?token=x"))
        assertNull(ConnectModel.tunnelUrl("https://grom.example.net/v1"))
        assertNull(ConnectModel.tunnelUrl("grom.example.net"))
        assertNull(ConnectModel.tunnelUrl(""))
        assertEquals(
            "https://grom.example.net",
            ConnectModel.tunnelUrl("https://grom.example.net/")
        )
    }

    @Test
    fun `a tunnel that is not a base URL falls back to the measured local plane`() {
        val card = ConnectModel.build(
            superBlock(),
            publicUrl = "not an address",
            appKeyScopes = emptyList()
        )
        assertEquals(ConnectState.LOOPBACK, card.state)
        assertEquals("http://127.0.0.1:47002", card.url)
    }

    @Test
    fun `localUrl refuses what is not a listener address`() {
        assertNull(ConnectModel.localUrl(null))
        assertNull(ConnectModel.localUrl("not bound"))
        assertNull(ConnectModel.localUrl("47002"))
        assertNull(ConnectModel.localUrl("0.0.0.0:47002"))
        assertNull(ConnectModel.localUrl("127.0.0.1:0"))
        assertNull(ConnectModel.localUrl("127.0.0.1:70000"))
        assertEquals("http://127.0.0.1:47002", ConnectModel.localUrl("127.0.0.1:47002"))
    }

    @Test
    fun `an empty status has no state to report`() {
        val card = ConnectModel.build(null, publicUrl = "https://grom.example.net", appKeyScopes = emptyList())
        assertEquals(ConnectState.OFF, card.state)
        assertNull(card.url)
        assertFalse(card.copyable)
        assertEquals(0, card.port)
    }
}
