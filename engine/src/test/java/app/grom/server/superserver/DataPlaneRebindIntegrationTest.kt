// SPDX-License-Identifier: Apache-2.0
package app.grom.server.superserver

import app.grom.server.core.BindFreshness
import app.grom.server.core.BindMode
import app.grom.server.core.BindResolution
import app.grom.server.core.SuperBindPolicy
import app.grom.server.superserver.auth.LoginLimiter
import app.grom.server.superserver.auth.PasswordHash
import app.grom.server.superserver.auth.RateLimiter
import app.grom.server.superserver.auth.RequestSigner
import app.grom.server.superserver.auth.SessionStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * The rebind itself, over real sockets (D114).
 *
 * [app.grom.server.core.DataPlaneRebindPolicyTest] proves *when* a rebuild is
 * allowed. This proves that the rebuild a LAN plane gets is the right one: the
 * listener is torn down, its port is released, and a new listener on a
 * different address really serves there — while the address it left no longer
 * answers. That is exactly what `SuperServerHost.reload(forceRebind)` does, one
 * layer below the Android `Context` this module cannot build.
 *
 * Two loopback addresses stand in for "the LAN address the phone had" and "the
 * one it has now". A host without a spare 127/8 address skips the test instead
 * of failing: the point is the sequence, and claiming to have measured it on a
 * machine that cannot would be worse than saying it was skipped.
 */
class DataPlaneRebindIntegrationTest {

    private var server: SuperServer? = null

    @After
    fun tearDown() {
        server?.stop()
        server = null
    }

    @Test
    fun aRebindServesTheNewAddressAndStopsServingTheOldOne() {
        val newAddress = InetAddress.getByName("127.0.0.2")
        assumeTrue("127.0.0.2 is not available on this host", canBind(newAddress))

        // The plane as it was: bound to loopback on an ephemeral port.
        val first = start(SuperBindPolicy.resolve(BindMode.LOOPBACK, emptyList()), port = 0)
        val port = first.boundPort
        assertEquals(200, statusOf("127.0.0.1", port))

        // What the rebuild does: stop the old listener, then start a new one on
        // the address the device has now, on the same port. The document is
        // unchanged; only the resolved address differs, which is why an ordinary
        // reload() (the reference-only shortcut) would leave the dead address.
        first.stop()
        val rebound = start(BindResolution.Bound(newAddress, "127.0.0.2"), port)
        server = rebound
        assertEquals(port, rebound.boundPort)

        // The new address serves the same document ...
        assertEquals(200, statusOf("127.0.0.2", port))
        // ... and the one it left no longer does. Nothing listens there, which
        // is exactly why the lamp had to stop saying "running".
        assertTrue(refused("127.0.0.1", port))
    }

    @Test
    fun theFreshnessOfAReboundAddressFollowsTheDevice() {
        val old = InetAddress.getByName("192.168.7.7")
        val current = listOf(InetAddress.getByName("10.1.2.3"))

        // Before: the plane sits on the address the phone had, and it is gone.
        assertEquals(
            BindFreshness.STALE,
            SuperBindPolicy.isStale(BindResolution.Bound(old, "192.168.7.7"), current)
        )
        // After the rebuild resolves the address the phone has now, the same
        // question answers FRESH — so a second callback does nothing, which is
        // what stops a network change from becoming a rebind loop.
        val rebound = SuperBindPolicy.resolve(BindMode.LAN, current)
        assertEquals(BindFreshness.FRESH, SuperBindPolicy.isStale(rebound, current))
    }

    // ----------------------------------------------------------------- support

    private fun start(bind: BindResolution, port: Int): SuperServer {
        val chosen = bind as BindResolution.Bound
        val config = SuperServerConfig(
            enabled = true,
            bind = BindMode.LOOPBACK,
            port = port,
            auth = AuthMode.PASSWORD,
            passwordHash = PasswordHash.create("correct-horse-battery", iterations = 10_000).value
        )
        val auth = SuperAuth(
            config = config,
            passwords = PasswordHash.decode(config.passwordHash),
            sessions = SessionStore(ttlMs = config.sessionTtlMs),
            requestLimiter = RateLimiter(),
            loginLimiter = LoginLimiter(),
            signer = RequestSigner(keyLookup = { null })
        )
        val created = SuperServer(
            config = config,
            bind = chosen,
            router = SuperRouter(
                config = config,
                auth = auth,
                plugins = PluginRegistry(emptyList()),
                events = EventBus(),
                uptimeMs = { 1L },
                serverStatus = { mapOf("address" to "${chosen.display}:$port") }
            )
        )
        created.start()
        server = created
        return created
    }

    private fun statusOf(host: String, port: Int): Int {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), 3_000)
            socket.soTimeout = 5_000
            val head = "GET /v1/health HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(head.toByteArray())
            socket.getOutputStream().flush()
            val buffer = ByteArray(12) // "HTTP/1.1 200"
            val read = socket.getInputStream().read(buffer)
            return String(buffer, 0, read).substringAfter("HTTP/1.1 ").trim().toInt()
        }
    }

    private fun refused(host: String, port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), 1_000) }
        false
    } catch (_: IOException) {
        true
    }

    private fun canBind(address: InetAddress): Boolean = try {
        ServerSocket().use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(address, 0))
        }
        true
    } catch (_: IOException) {
        false
    }
}
