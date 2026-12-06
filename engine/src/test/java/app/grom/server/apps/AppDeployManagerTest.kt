// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import app.grom.server.apps.source.LocalSource
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The deploy transaction as the manager runs it (T-11).
 *
 * A real child JVM (`fixtures/FixtureApp.kt`, launched through the manager's own
 * `ProcessBuilder` path) plays the hosted program, so the parts that only exist
 * at runtime are exercised rather than mocked: a candidate started from the
 * staging directory, a temporary port, the stable port, two real gates, and the
 * file swap in `app/`.
 *
 * What it still cannot prove: that any of this behaves the same under Android's
 * process model or behind bionic. That needs a phone (`androidTest` is still
 * empty), and nothing here claims otherwise.
 */
class AppDeployManagerTest {

    private fun root(): File = Files.createTempDirectory("grom-deploy").toFile()

    /** A shell script is the "Node runtime"; the work is done by the child JVM. */
    private fun runtimeScript(root: File): File {
        val java = File(File(System.getProperty("java.home"), "bin"), "java").absolutePath
        val classpath = System.getProperty("java.class.path")
        val script = File(root, "fake-node")
        script.writeText(
            "#!/bin/sh\n" +
                "exec \"$java\" -cp \"$classpath\" app.grom.server.apps.fixtures.FixtureApp\n"
        )
        assertTrue("the fake runtime must be executable", script.setExecutable(true))
        return script
    }

    /** A runtime that starts and never listens: the "candidate never came up" case. */
    private fun silentRuntime(root: File): File {
        val script = File(root, "silent-node")
        script.writeText("#!/bin/sh\nexec /bin/sleep 30\n")
        assertTrue(script.setExecutable(true))
        return script
    }

    private fun manager(root: File, spec: AppSpec, runtime: File): AndroidAppManager {
        val registry = AppRegistry(File(root, AppRegistry.FILE_NAME), null)
        assertTrue(registry.upsert(spec) is SpecResult.Ok)
        val layout = AppLayout(root, spec.id).also { it.ensure() }
        File(layout.appDir, "server.js").writeText("// old code")
        File(layout.appDir, "version.txt").writeText("old")
        return AndroidAppManager(
            rootDir = root,
            registry = registry,
            backupRoot = File(root, "app-backups"),
            runtime = AppLauncher.Runtime(binary = runtime),
            clock = { System.currentTimeMillis() }
        )
    }

    private fun spec(env: Map<String, String> = emptyMap()) = AppSpec(
        id = "wallet-api",
        title = "Wallet",
        entry = "server.js",
        healthPath = "/healthz",
        env = env
    )

    /** Writes `releases/<version>.staging/` the way a source (T-12/T-13) would. */
    private fun stage(root: File, version: String, marker: String): File {
        val layout = AppLayout(root, "wallet-api")
        val staging = ReleaseStore.stagingDir(layout, version)
        assertTrue(staging.mkdirs())
        File(staging, "server.js").writeText("// $marker")
        File(staging, "version.txt").writeText(marker)
        return staging
    }

    private fun code(result: Map<String, Any?>): String = result["code"] as? String ?: ""

    private fun app(status: Map<String, Any?>): Map<*, *> =
        (status["apps"] as List<*>).first() as Map<*, *>

    private fun live(root: File, file: String = "version.txt"): String? =
        File(AppLayout(root, "wallet-api").appDir, file).takeIf { it.isFile }?.readText()

    // ------------------------------------------------------------------ refusals

    @Test
    fun `a deploy of an unknown program is a named refusal`() {
        val root = root()
        val manager = manager(root, spec(), runtimeScript(root))
        try {
            assertEquals("UNKNOWN_APP", code(manager.deploy("nobody", "1.0.0")))
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a missing staging tree is refused before anything is stopped or started`() {
        val root = root()
        val manager = manager(root, spec(), runtimeScript(root))
        try {
            val result = manager.deploy("wallet-api", "1.0.0")

            assertEquals(AppDeploy.Codes.STAGING_MISSING, code(result))
            assertEquals("PREFLIGHT", result["step"])
            assertEquals(false, result["deployed"])
            assertEquals("STOPPED", app(manager.status())["state"])
            assertEquals("old", live(root))
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a version that is a path is refused`() {
        val root = root()
        val manager = manager(root, spec(), runtimeScript(root))
        try {
            val result = manager.deploy("wallet-api", "../1.0.0")

            assertEquals(ReleaseStore.Codes.BAD_VERSION, code(result))
            assertEquals("PREFLIGHT", result["step"])
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a staged tree without the entry point is refused`() {
        val root = root()
        val manager = manager(root, spec(), runtimeScript(root))
        try {
            val layout = AppLayout(root, "wallet-api")
            val staging = ReleaseStore.stagingDir(layout, "1.0.0")
            assertTrue(staging.mkdirs())
            File(staging, "readme.txt").writeText("no entry here")

            val result = manager.deploy("wallet-api", "1.0.0")

            assertEquals(AppCodes.ENTRY_MISSING, code(result))
            assertEquals("PREFLIGHT", result["step"])
        } finally {
            manager.shutdown()
        }
    }

    // ------------------------------------------------------------- happy path

    @Test
    fun `a staged candidate is installed, proven and published`() {
        assumeTrue("needs /bin/sh and a JVM to spawn", File("/bin/sh").canExecute())
        val root = root()
        val manager = manager(root, spec(), runtimeScript(root))
        try {
            stage(root, "1.1.0", "new")

            val result = manager.deploy("wallet-api", "1.1.0", graceMs = 10_000, intervalMs = 200)

            assertEquals("deploy should succeed: $result", true, result["ok"])
            assertEquals(AppDeploy.Codes.OK, code(result))
            assertEquals("DONE", result["step"])
            assertEquals("1.1.0", result["current"])
            assertNull(result["previous"])
            // Both gates passed, and the report carries each one's verdict.
            assertEquals(true, (result["candidate"] as Map<*, *>)["proven"])
            assertEquals(true, (result["stable"] as Map<*, *>)["proven"])

            // The code that is live is the candidate, not what was there.
            assertEquals("new", live(root))
            assertEquals("// new", live(root, "server.js"))
            assertFalse(
                "staging is renamed, not copied",
                ReleaseStore.stagingDir(AppLayout(root, "wallet-api"), "1.1.0").exists()
            )
            // The release is recorded as measured, and the pointer names it.
            val releases = manager.releases("wallet-api")
            assertEquals("1.1.0", releases["current"])
            val stored = (releases["releases"] as List<*>).first() as Map<*, *>
            assertEquals("1.1.0", stored["version"])
            assertEquals(true, stored["proven"])
            // The parked copy is gone once the deploy published.
            assertFalse(
                File(AppLayout(root, "wallet-api").home, AppLayout.APP + ReleaseStore.PREVIOUS_SUFFIX)
                    .exists()
            )
            // The program is running on its stable port and its gate is recorded.
            assertEquals(true, app(manager.status())["alive"])
            assertEquals(true, (app(manager.status())["gate"] as Map<*, *>)["proven"])
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a second deploy keeps the first release as previous`() {
        assumeTrue("needs /bin/sh and a JVM to spawn", File("/bin/sh").canExecute())
        val root = root()
        val manager = manager(root, spec(), runtimeScript(root))
        try {
            stage(root, "1.1.0", "one")
            assertEquals(true, manager.deploy("wallet-api", "1.1.0", graceMs = 10_000, intervalMs = 200)["ok"])

            stage(root, "1.2.0", "two")
            val second = manager.deploy("wallet-api", "1.2.0", graceMs = 10_000, intervalMs = 200)

            assertEquals(true, second["ok"])
            assertEquals("1.2.0", second["current"])
            assertEquals("1.1.0", second["previous"])
            assertEquals("two", live(root))
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a candidate that arrived as a zip is deployed`() {
        assumeTrue("needs /bin/sh and a JVM to spawn", File("/bin/sh").canExecute())
        val root = root()
        val manager = manager(root, spec(), runtimeScript(root))
        try {
            // T-12: the archive is the only new input; everything after the
            // staging tree is the transaction that was already there.
            val dropBox = File(root, LocalSource.INCOMING)
            assertTrue(dropBox.isDirectory || dropBox.mkdirs())
            val archive = ByteArrayOutputStream()
            ZipOutputStream(archive).use { out ->
                for ((name, content) in listOf(
                    "wallet/server.js" to "// from a zip",
                    "wallet/version.txt" to "zip"
                )) {
                    out.putNextEntry(ZipEntry(name))
                    out.write(content.toByteArray())
                    out.closeEntry()
                }
            }
            File(dropBox, "wallet.zip").writeBytes(archive.toByteArray())

            val staged = manager.stage("wallet-api", "1.3.0", "wallet.zip")
            assertEquals("stage should succeed: $staged", true, staged["ok"])

            val result = manager.deploy("wallet-api", "1.3.0", graceMs = 10_000, intervalMs = 200)

            assertEquals("deploy of a zip-sourced candidate: $result", true, result["ok"])
            assertEquals("1.3.0", result["current"])
            assertEquals("the code that is live came from the archive", "zip", live(root))
            assertEquals("// from a zip", live(root, "server.js"))
        } finally {
            manager.shutdown()
        }
    }

    // --------------------------------------------------------------- undo paths

    @Test
    fun `a candidate that never answers leaves the program and its code alone`() {
        assumeTrue("needs /bin/sh", File("/bin/sh").canExecute())
        val root = root()
        val manager = manager(root, spec(), silentRuntime(root))
        try {
            assertEquals(true, manager.start("wallet-api")["ok"])
            stage(root, "1.1.0", "new")

            val result = manager.deploy("wallet-api", "1.1.0", graceMs = 400, intervalMs = 100)

            assertEquals(false, result["ok"])
            assertEquals(HealthGate.Codes.TIMED_OUT, code(result))
            assertEquals("CANDIDATE_GATE", result["step"])
            assertEquals(false, result["rolledBack"])
            assertEquals("old", live(root))
            assertNull("nothing was published", manager.releases("wallet-api")["current"])
            assertFalse(
                "the refused staging tree is deleted (§G.4 step 3)",
                ReleaseStore.stagingDir(AppLayout(root, "wallet-api"), "1.1.0").exists()
            )
            assertEquals("the running program was never stopped", true, app(manager.status())["alive"])
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a release that fails on the stable port is rolled back`() {
        assumeTrue("needs /bin/sh and a JVM to spawn", File("/bin/sh").canExecute())
        val root = root()
        val fixture = runtimeScript(root)
        val manager = manager(root, spec(), fixture)
        try {
            // Learn the stable port the way the manager will reuse it.
            assertEquals(true, manager.start("wallet-api")["ok"])
            val stablePort = app(manager.status())["port"] as Int
            // The program refuses its health path on exactly that port, so the
            // candidate (a temporary port) proves and the live start does not.
            assertTrue(
                manager.install(spec(env = mapOf("FIXTURE_REFUSE_PORT" to stablePort.toString())))
                    is SpecResult.Ok
            )
            stage(root, "1.1.0", "new")

            // The grace has to cover a child JVM booting under load: this test
            // asserts *which* gate failed, not how fast, and a slow host would
            // otherwise fail the candidate gate and be read as the stable one.
            val result = manager.deploy("wallet-api", "1.1.0", graceMs = 6_000, intervalMs = 250)

            assertEquals("the deploy did not get past the candidate gate: $result", false, result["ok"])
            assertEquals("step of $result", "STABLE_GATE", result["step"])
            assertEquals("code of $result", HealthGate.Codes.TIMED_OUT, code(result))
            assertEquals(true, result["rolledBack"])
            assertEquals("the code that ran before the deploy is back", "old", live(root))
            assertNull("no pointer moved", manager.releases("wallet-api")["current"])
            val stored = (manager.releases("wallet-api")["releases"] as List<*>).first() as Map<*, *>
            assertEquals("1.1.0", stored["version"])
            assertEquals("a release that failed its stable gate is stored unproven", false, stored["proven"])
            assertEquals("the old program was started again", true, app(manager.status())["alive"])
        } finally {
            manager.shutdown()
        }
    }
}
