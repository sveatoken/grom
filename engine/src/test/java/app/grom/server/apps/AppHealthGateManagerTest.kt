// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files

/**
 * The deploy gate as the manager runs it (T-04).
 *
 * Two halves, separated on purpose:
 *
 *  - the **refusal** half needs no process at all: an unknown program, a stopped
 *    program, and a measured release of a stopped program are all decided before
 *    a socket opens;
 *  - the **measured** half spawns a real child from a shell script and answers
 *    it on a real loopback socket, because the only honest way to test "the gate
 *    proves a running program" is to have one. The child is `/bin/sleep`; the
 *    fixture server answers on the port the manager allocated. If `/bin/sh` is
 *    not executable (a non-POSIX host), the process tests are skipped rather
 *    than faked.
 */
class AppHealthGateManagerTest {

    private fun root(): File = Files.createTempDirectory("grom-health-gate").toFile()

    /**
     * A manager over a real registry, a real directory tree and a real
     * executable child. The "runtime" is a shell script that sleeps: it is a
     * live process that binds nothing, so a fixture server can own the port the
     * manager allocated and answer the probe.
     */
    private fun manager(root: File): AndroidAppManager {
        val registry = AppRegistry(File(root, AppRegistry.FILE_NAME), null)
        val spec = AppSpec(id = "wallet-api", title = "Wallet", entry = "server.js")
        assertTrue(registry.upsert(spec) is SpecResult.Ok)
        val layout = AppLayout(root, "wallet-api").also { it.ensure() }
        File(layout.appDir, "server.js").writeText("// v1")
        val binary = File(root, "fake-node")
        binary.writeText("#!/bin/sh\nexec /bin/sleep 30\n")
        assertTrue("the fake runtime must be executable", binary.setExecutable(true))
        return AndroidAppManager(
            rootDir = root,
            registry = registry,
            backupRoot = File(root, "app-backups"),
            runtime = AppLauncher.Runtime(binary = binary),
            // A real clock on purpose: the gate's grace is measured against
            // it, and a frozen clock would make the window never expire.
            clock = { System.currentTimeMillis() }
        )
    }

    private fun code(result: Map<String, Any?>): String = result["code"] as? String ?: ""

    private fun app(status: Map<String, Any?>): Map<*, *> =
        (status["apps"] as List<*>).first() as Map<*, *>

    /** Accepts every connection until closed and answers [status]. */
    private fun acceptOn(port: Int, status: String): ServerSocket {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
        Thread {
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        val reader = BufferedReader(
                            InputStreamReader(socket.getInputStream(), Charsets.US_ASCII)
                        )
                        var line = reader.readLine()
                        while (line != null && line.isNotEmpty()) line = reader.readLine()
                        val answer = "HTTP/1.1 $status\r\nContent-Length: 2\r\n" +
                            "Connection: close\r\n\r\n{}"
                        socket.getOutputStream().write(answer.toByteArray(Charsets.US_ASCII))
                        socket.getOutputStream().flush()
                    }
                } catch (_: Exception) {
                    return@Thread
                }
            }
        }.apply { isDaemon = true }.start()
        return server
    }

    // ------------------------------------------------------------------ refusals

    @Test
    fun `a gate on an unknown program is a named refusal`() {
        val manager = manager(root())
        try {
            assertEquals("UNKNOWN_APP", code(manager.prove("nobody")))
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a gate on a stopped program is refused instead of starting it`() {
        val manager = manager(root())
        try {
            val verdict = manager.prove("wallet-api")
            assertEquals("APP_NOT_RUNNING", code(verdict))
            assertEquals(false, verdict["ok"])
            // Nothing was launched to measure: the program stays stopped.
            assertEquals("STOPPED", app(manager.status())["state"])
            assertNull(app(manager.status())["gate"])
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a measured release of a stopped program stores nothing`() {
        val root = root()
        val manager = manager(root)
        try {
            val created = manager.createRelease("wallet-api", "1.0.0", requireGate = true)
            assertEquals("APP_NOT_RUNNING", code(created))
            assertEquals(false, created["stored"])
            val layout = AppLayout(root, "wallet-api")
            assertTrue(ReleaseStore.releases(layout).isEmpty())
            assertFalse(ReleaseStore.currentFile(layout).exists())
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `an ordinary release is still an operator assertion, not a measurement`() {
        val root = root()
        val manager = manager(root)
        try {
            val created = manager.createRelease("wallet-api", "1.0.0")
            assertEquals(true, created["ok"])
            assertFalse("an ungated release is not a measured one", created.containsKey("measured"))
            val layout = AppLayout(root, "wallet-api")
            assertTrue(ReleaseStore.releases(layout).first().proven)
            // No gate ran, so no verdict is claimed anywhere.
            assertNull(app(manager.status())["gate"])
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a program whose directories were created is not refused for that`() {
        // Regression: `ensure()` returns the directory it could NOT create and
        // null on success, and `start` used to invert that with an elvis, so
        // every start answered APP_DIRECTORY_FAILED. This asserts the code, not
        // the spawn: a host without /bin/sh fails the launch and is still told
        // "starting", because the launch failure is reported separately.
        val manager = manager(root())
        try {
            val started = manager.start("wallet-api")
            assertEquals(started.toString(), true, started["ok"])
            assertEquals("starting", started["state"])
        } finally {
            manager.shutdown()
        }
    }

    // ------------------------------------------------------------------ measured

    @Test
    fun `a program that answers its health endpoint is proven, and the release records that`() {
        assumeTrue("needs a POSIX shell", File("/bin/sh").canExecute())
        val root = root()
        val manager = manager(root)
        var server: ServerSocket? = null
        try {
            val started = manager.start("wallet-api")
            assertEquals(started.toString(), true, started["ok"])
            val port = (started["port"] as Number).toInt()
            server = acceptOn(port, "200 OK")

            val verdict = manager.prove("wallet-api", graceMs = 2_000, intervalMs = 50)
            assertEquals(GateOutcome.PASSED.name, verdict["outcome"])
            assertEquals(HealthGate.Codes.PASSED, verdict["code"])
            assertEquals(true, verdict["proven"])
            // The verdict is now visible in the status document.
            val gate = app(manager.status())["gate"] as Map<*, *>
            assertEquals(true, gate["proven"])
            assertEquals(HealthGate.Codes.PASSED, gate["code"])

            val created = manager.createRelease(
                "wallet-api",
                "1.0.0",
                requireGate = true,
                graceMs = 2_000
            )
            assertEquals(true, created["ok"])
            assertEquals(true, created["measured"])
            assertEquals(HealthGate.Codes.PASSED, created["gate"])
            val release = ReleaseStore.releases(AppLayout(root, "wallet-api")).first()
            assertEquals("1.0.0", release.version)
            assertTrue("the gate passed, so the release is proven", release.proven)
        } finally {
            server?.close()
            manager.shutdown()
        }
    }

    @Test
    fun `a measured release of a program that never answers is refused and stores nothing`() {
        assumeTrue("needs a POSIX shell", File("/bin/sh").canExecute())
        val root = root()
        val manager = manager(root)
        try {
            val started = manager.start("wallet-api")
            assertEquals(started.toString(), true, started["ok"])
            // The child sleeps and binds nothing, so every probe is refused.
            val created = manager.createRelease(
                "wallet-api",
                "1.0.0",
                requireGate = true,
                graceMs = 300
            )
            assertEquals(HealthGate.Codes.TIMED_OUT, code(created))
            assertEquals(false, created["stored"])
            val layout = AppLayout(root, "wallet-api")
            assertTrue(ReleaseStore.releases(layout).isEmpty())
            assertFalse(ReleaseStore.currentFile(layout).exists())
            // The background program was not stopped by a refusal either.
            assertEquals(true, app(manager.status())["alive"])
        } finally {
            manager.shutdown()
        }
    }
}
