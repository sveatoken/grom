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
        port: Int = 47002,
        lanAddress: String? = null,
        probe: Map<String, Any?>? = null,
        operatorUrl: String? = null,
        operatorSource: String = "operator"
    ): Map<String, Any?> = mapOf(
        "enabled" to enabled,
        "running" to running,
        "bind" to bind,
        "address" to address,
        "stale" to stale,
        "error" to error,
        "port" to port,
        "lanAddress" to lanAddress,
        "probe" to probe,
        // The shape the engine publishes (D150): the address, its source, and
        // the fact that it was never measured.
        "operatorUrl" to mapOf(
            "url" to operatorUrl,
            "source" to operatorSource,
            "measured" to false
        )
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
    fun `a published address is offered first and never as measured`() {
        val card = ConnectModel.build(
            superBlock(operatorUrl = "https://grom.example.com"),
            publicUrl = null,
            appKeyScopes = emptyList()
        )
        assertEquals(ConnectState.PUBLISHED, card.state)
        assertEquals("https://grom.example.com", card.url)
        val row = card.endpoint(EndpointKind.PUBLISHED)!!
        assertEquals("https://grom.example.com", row.url)
        // The operator named it; this phone never checked it (D150, D148).
        assertNull(row.reachable)
        assertFalse(row.measured)
        assertFalse(card.hasMeasuredAnswer)
        assertEquals("curl -sS 'https://grom.example.com/v1/health'", card.curl)
    }

    @Test
    fun `a published address leads a live tunnel and both roads stay`() {
        val card = ConnectModel.build(
            superBlock(operatorUrl = "https://grom.example.com"),
            publicUrl = "https://grom-123.free.pinggy.net",
            appKeyScopes = emptyList()
        )
        assertEquals(ConnectState.PUBLISHED, card.state)
        assertEquals("https://grom.example.com", card.url)
        // The tunnel road is still printed: the operator's address may be the
        // stable one, but nothing hides the road that is live right now.
        assertEquals("https://grom-123.free.pinggy.net", card.remoteUrl)
        // published, the live tunnel, and the loopback road the bind still serves.
        assertEquals(3, card.endpoints.size)
        assertEquals(EndpointKind.PUBLISHED, card.endpoints.first().kind)
    }

    @Test
    fun `an address published by something other than the operator is not printed`() {
        val card = ConnectModel.build(
            superBlock(operatorUrl = "https://grom.example.com", operatorSource = "tunnel"),
            publicUrl = null,
            appKeyScopes = emptyList()
        )
        assertNull(card.publishedUrl)
        assertNull(card.endpoint(EndpointKind.PUBLISHED))
    }

    @Test
    fun `a published address that is not https is not printed`() {
        // The engine refuses to save one; the card refuses to print one it was
        // handed anyway, because a client key over plain http is on the path.
        val card = ConnectModel.build(
            superBlock(operatorUrl = "http://grom.example.com"),
            publicUrl = null,
            appKeyScopes = emptyList()
        )
        assertNull(card.publishedUrl)
    }

    @Test
    fun `a stopped plane drops the published address too`() {
        val card = ConnectModel.build(
            superBlock(running = false, operatorUrl = "https://grom.example.com"),
            publicUrl = null,
            appKeyScopes = emptyList()
        )
        assertEquals(ConnectState.OFF, card.state)
        assertNull(card.url)
        assertTrue(card.endpoints.isEmpty())
    }

    @Test
    fun `a stale bind drops the published address too`() {
        val card = ConnectModel.build(
            superBlock(stale = true, operatorUrl = "https://grom.example.com"),
            publicUrl = null,
            appKeyScopes = emptyList()
        )
        assertEquals(ConnectState.STALE, card.state)
        assertNull(card.url)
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
    fun `a wildcard bind names the loopback road, and the LAN road when measured`() {
        // D148: 0.0.0.0 has no single address to print, but loopback is still
        // reachable on it, so a client on this phone has a URL.
        val card = ConnectModel.build(
            superBlock(bind = "PUBLIC", address = "0.0.0.0:47002"),
            publicUrl = null,
            appKeyScopes = emptyList()
        )
        assertEquals(ConnectState.PUBLIC, card.state)
        assertEquals("http://127.0.0.1:47002", card.url)
        assertEquals(listOf(EndpointKind.LOCAL), card.endpoints.map { it.kind })
        assertEquals(47002, card.port)
    }

    @Test
    fun `a wildcard bind offers the measured LAN address as well`() {
        val card = ConnectModel.build(
            superBlock(bind = "PUBLIC", address = "0.0.0.0:47002", lanAddress = "192.168.1.5"),
            publicUrl = null,
            appKeyScopes = emptyList()
        )
        assertEquals(ConnectState.PUBLIC, card.state)
        assertEquals("http://192.168.1.5:47002", card.lanUrl)
        assertEquals("http://127.0.0.1:47002", card.localUrl)
        assertEquals(listOf(EndpointKind.LAN, EndpointKind.LOCAL), card.endpoints.map { it.kind })
        // The primary base is the widest road that exists.
        assertEquals("http://192.168.1.5:47002", card.url)
    }

    @Test
    fun `three roads are named side by side, never one replacing another`() {
        val card = ConnectModel.build(
            superBlock(bind = "LAN", address = "192.168.1.5:47002"),
            publicUrl = "https://grom-123.free.pinggy.net",
            appKeyScopes = emptyList()
        )
        assertEquals(ConnectState.TUNNEL, card.state)
        assertEquals("https://grom-123.free.pinggy.net", card.remoteUrl)
        assertEquals("http://192.168.1.5:47002", card.lanUrl)
        // A LAN listener answers only on that address, so there is no loopback
        // road to promise.
        assertNull(card.localUrl)
        assertEquals(listOf(EndpointKind.REMOTE, EndpointKind.LAN), card.endpoints.map { it.kind })
        assertEquals("https://grom-123.free.pinggy.net", card.url)
    }

    @Test
    fun `a loopback plane with a live tunnel keeps both roads`() {
        val card = ConnectModel.build(
            superBlock(),
            publicUrl = "https://grom-123.free.pinggy.net",
            appKeyScopes = emptyList()
        )
        assertEquals(listOf(EndpointKind.REMOTE, EndpointKind.LOCAL), card.endpoints.map { it.kind })
    }

    @Test
    fun `a measured answer is attached to the exact URL that was probed`() {
        val card = ConnectModel.build(
            superBlock(
                bind = "LAN",
                address = "192.168.1.5:47002",
                probe = mapOf(
                    "atMs" to 1_700_000_000_000L,
                    "lan" to mapOf(
                        "url" to "http://192.168.1.5:47002",
                        "state" to "up",
                        "latencyMs" to 7L,
                        "atMs" to 1_700_000_000_000L
                    )
                )
            ),
            publicUrl = null,
            appKeyScopes = emptyList()
        )
        val lan = card.endpoint(EndpointKind.LAN)!!
        assertTrue(lan.measured)
        assertEquals(true, lan.reachable)
        assertEquals(7L, lan.latencyMs)
        assertEquals(1_700_000_000_000L, lan.probedAtMs)
        // The primary road is the LAN one here (a LAN bind has no loopback
        // road), so the card's URL is the measured one.
        assertEquals(card.url, lan.url)
        assertTrue(card.hasMeasuredAnswer)
    }

    @Test
    fun `a measurement of a different address is not reused`() {
        // The phone changed network between the probe and the render. The old
        // "up" answers a URL that is no longer on screen, so it is dropped.
        val card = ConnectModel.build(
            superBlock(
                bind = "LAN",
                address = "192.168.1.5:47002",
                probe = mapOf(
                    "atMs" to 1L,
                    "lan" to mapOf(
                        "url" to "http://10.0.0.9:47002",
                        "state" to "up",
                        "latencyMs" to 4L,
                        "atMs" to 1L
                    )
                )
            ),
            publicUrl = null,
            appKeyScopes = emptyList()
        )
        assertFalse(card.endpoint(EndpointKind.LAN)!!.measured)
        assertNull(card.endpoint(EndpointKind.LAN)!!.reachable)
        assertFalse(card.hasMeasuredAnswer)
    }

    @Test
    fun `a failed probe is a measured no and keeps its own colour`() {
        val card = ConnectModel.build(
            superBlock(
                probe = mapOf(
                    "atMs" to 5L,
                    "local" to mapOf(
                        "url" to "http://127.0.0.1:47002",
                        "state" to "down",
                        "code" to "PROBE_REFUSED",
                        "latencyMs" to 2L,
                        "atMs" to 5L
                    )
                )
            ),
            publicUrl = null,
            appKeyScopes = emptyList()
        )
        val local = card.endpoint(EndpointKind.LOCAL)!!
        assertTrue(local.measured)
        assertEquals(false, local.reachable)
        assertNull(local.latencyMs)
        // A measured "did not answer" is still a measurement: the card has an
        // answer, it is simply negative.
        assertTrue(card.hasMeasuredAnswer)
    }

    @Test
    fun `a tunnel address is never reported as measured, even if a probe says up`() {
        // A phone cannot honestly probe its own public URL; the engine reports
        // it unknown, and a hand-written "up" is not adopted either.
        val card = ConnectModel.build(
            superBlock(
                probe = mapOf(
                    "atMs" to 9L,
                    "remote" to mapOf(
                        "url" to "https://grom-123.free.pinggy.net",
                        "state" to "unknown",
                        "latencyMs" to 0L,
                        "atMs" to 0L
                    )
                )
            ),
            publicUrl = "https://grom-123.free.pinggy.net",
            appKeyScopes = emptyList()
        )
        val remote = card.endpoint(EndpointKind.REMOTE)!!
        assertFalse(remote.measured)
        assertNull(remote.reachable)
    }

    @Test
    fun `a LAN URL needs a measured IPv4 literal, not a name or a wildcard`() {
        assertNull(ConnectModel.lanUrl(null, 47002))
        assertNull(ConnectModel.lanUrl("", 47002))
        assertNull(ConnectModel.lanUrl("0.0.0.0", 47002))
        assertNull(ConnectModel.lanUrl("127.0.0.1", 47002))
        assertNull(ConnectModel.lanUrl("phone.local", 47002))
        assertNull(ConnectModel.lanUrl("192.168.1.5", 0))
        assertNull(ConnectModel.lanUrl("192.168.1.5", 70000))
        assertEquals("http://192.168.1.5:47002", ConnectModel.lanUrl("192.168.1.5", 47002))
    }

    @Test
    fun `a wildcard bind never invents a loopback URL without a port`() {
        assertNull(ConnectModel.loopbackUrl(0))
        assertNull(ConnectModel.loopbackUrl(70000))
        assertEquals("http://127.0.0.1:47002", ConnectModel.loopbackUrl(47002))
    }

    @Test
    fun `a stopped plane drops every road even when a probe says all roads were up`() {
        val card = ConnectModel.build(
            superBlock(
                running = false,
                probe = mapOf(
                    "atMs" to 3L,
                    "local" to mapOf("url" to "http://127.0.0.1:47002", "state" to "up", "latencyMs" to 1L, "atMs" to 3L)
                )
            ),
            publicUrl = "https://grom-123.free.pinggy.net",
            appKeyScopes = emptyList()
        )
        assertEquals(ConnectState.OFF, card.state)
        assertTrue(card.endpoints.isEmpty())
        assertNull(card.localUrl)
        assertNull(card.lanUrl)
        assertNull(card.remoteUrl)
        // The probe document claimed every road was up, but a stopped plane has
        // no road at all, so nothing was measured.
        assertFalse(card.hasMeasuredAnswer)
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
