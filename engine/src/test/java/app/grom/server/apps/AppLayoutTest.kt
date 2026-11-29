// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppLogBufferTest {

    @Test
    fun `the buffer is bounded by line count`() {
        val buffer = AppLogBuffer(maxLines = 5, maxChars = 1_000)
        for (i in 1..50) buffer.append("line $i")
        assertEquals(5, buffer.size())
        assertEquals(listOf("line 46", "line 47", "line 48", "line 49", "line 50"),
            buffer.snapshot().map { it.text })
    }

    @Test
    fun `the buffer is bounded by characters too`() {
        val buffer = AppLogBuffer(maxLines = 1_000, maxChars = 100)
        for (i in 1..20) buffer.append("x".repeat(40))
        assertTrue(buffer.size() < 20)
        assertTrue(buffer.snapshot().sumOf { it.text.length } <= 100)
    }

    @Test
    fun `a bearer token never reaches the buffer`() {
        val buffer = AppLogBuffer()
        buffer.append("Authorization: Bearer abcdef1234567890")
        buffer.append("token=supersecretvalue")
        val text = buffer.snapshot().joinToString(" ") { it.text }
        assertFalse(text.contains("abcdef1234567890"))
        assertFalse(text.contains("supersecretvalue"))
        assertTrue(text.contains(AppLogBuffer.REDACTED))
    }

    @Test
    fun `control characters cannot rewrite what was already printed`() {
        // Control characters become spaces, so an escape cannot move the cursor
        // or colour anything; the printable remainder stays visible.
        assertEquals("a b [31mc", AppLogBuffer.normalise("a\u0000b\u001b[31mc"))
        assertEquals("one line", AppLogBuffer.normalise("one\nline"))
        assertTrue(AppLogBuffer.normalise("x\u0007y").none { it < ' ' })
    }

    @Test
    fun `a very long line is cut instead of being stored whole`() {
        val line = AppLogBuffer.normalise("y".repeat(10_000))
        assertEquals(AppLogBuffer.MAX_LINE_CHARS, line.length)
    }

    @Test
    fun `an empty line is not stored`() {
        val buffer = AppLogBuffer()
        buffer.append("   ")
        assertEquals(0, buffer.size())
    }

    @Test
    fun `snapshot honours a smaller limit`() {
        val buffer = AppLogBuffer()
        for (i in 1..10) buffer.append("l$i")
        assertEquals(listOf("l8", "l9", "l10"), buffer.snapshot(3).map { it.text })
    }

    @Test
    fun `clear empties the buffer`() {
        val buffer = AppLogBuffer()
        buffer.append("x")
        buffer.clear()
        assertEquals(0, buffer.size())
    }
}

class AppLayoutTest {

    @Rule
    @JvmField
    val folder: TemporaryFolder = TemporaryFolder()

    private fun layout(id: String = "wallet-api") = AppLayout(folder.newFolder("apps"), id)

    private fun spec() = AppSpec(id = "wallet-api", title = "Wallet", entry = "main.js")

    @Test
    fun `each application owns three directories`() {
        val layout = layout()
        assertNull(layout.ensure())
        assertTrue(layout.appDir.isDirectory)
        assertTrue(layout.dataDir.isDirectory)
        assertTrue(layout.logsDir.isDirectory)
        assertTrue(layout.appDir.absolutePath.endsWith("/wallet-api/app"))
    }

    @Test
    fun `the entry file is resolved inside the application directory`() {
        val layout = layout()
        val entry = layout.entryFile(spec().copy(entry = "src/index.js"))
        assertEquals(File(layout.appDir, "src/index.js").absolutePath, entry.absolutePath)
    }

    @Test
    fun `the environment is built from scratch, not inherited`() {
        val env = layout().environment(spec(), 47200, AppBackend.None)
        assertFalse(env.containsKey("ANDROID_HOME"))
        assertFalse(env.containsKey("GRADLE_USER_HOME"))
        assertEquals("/system/bin:/system/xbin", env["PATH"])
    }

    @Test
    fun `the supervisor's variables describe the program's own resources`() {
        val layout = layout()
        val env = layout.environment(spec(), 47234, AppBackend.None)
        assertEquals("wallet-api", env[AppLayout.ENV_ID])
        assertEquals("47234", env[AppLayout.ENV_PORT])
        assertEquals(layout.dataDir.absolutePath, env[AppLayout.ENV_DATA])
        assertEquals(layout.logFile().absolutePath, env[AppLayout.ENV_LOG])
    }

    @Test
    fun `a declared variable is present`() {
        val env = layout().environment(spec().copy(env = mapOf("RPC_URL" to "http://x")), 47200, AppBackend.None)
        assertEquals("http://x", env["RPC_URL"])
    }

    @Test
    fun `a declared variable cannot aim another application's data directory`() {
        // The validator refuses it; the layout refuses it again.
        val layout = layout()
        val env = layout.environment(
            spec().copy(env = mapOf("GROM_APP_DATA" to "/elsewhere")),
            47200,
            AppBackend.None
        )
        assertEquals(layout.dataDir.absolutePath, env[AppLayout.ENV_DATA])
    }

    @Test
    fun `the sqlite backend points at a file inside the data directory`() {
        val layout = layout()
        val env = layout.environment(spec(), 47200, AppBackend.Sqlite)
        assertEquals(layout.dbFile().absolutePath, env[AppLayout.ENV_DB])
        assertTrue(env.getValue(AppLayout.ENV_DB_URL).startsWith("sqlite:"))
    }

    @Test
    fun `the pglite backend points at a cluster inside the data directory`() {
        val layout = layout()
        val env = layout.environment(spec(), 47200, AppBackend.Pglite)
        assertEquals(layout.pgDir().absolutePath, env[AppLayout.ENV_DB])
        assertTrue(env.getValue(AppLayout.ENV_DB_URL).startsWith("pglite:"))
    }
}

class AppRegistryTest {

    @Rule
    @JvmField
    val folder: TemporaryFolder = TemporaryFolder()

    private fun spec(id: String = "wallet-api") = AppSpec(id = id, title = "Wallet", entry = "main.js")

    @Test
    fun `an absent file is an empty registry, not an error`() {
        val registry = AppRegistry(File(folder.root, "apps.json"))
        assertTrue(registry.load().isEmpty())
        assertNull(registry.loadError)
    }

    @Test
    fun `a definition survives a round trip`() {
        val file = File(folder.root, "apps.json")
        val registry = AppRegistry(file)
        assertTrue(registry.upsert(spec().copy(
            args = listOf("--x"),
            env = mapOf("RPC_URL" to "http://x"),
            port = PortMode.Fixed(47500),
            healthPath = "/healthz",
            backend = AppBackend.Sqlite
        )) is SpecResult.Ok)

        val reopened = AppRegistry(file)
        val loaded = reopened.load()
        assertEquals(1, loaded.size)
        val round = loaded[0]
        assertEquals("wallet-api", round.id)
        assertEquals(listOf("--x"), round.args)
        assertEquals("http://x", round.env["RPC_URL"])
        assertEquals(PortMode.Fixed(47500), round.port)
        assertEquals("/healthz", round.healthPath)
        assertEquals(AppBackend.Sqlite, round.backend)
    }

    @Test
    fun `a duplicate id replaces instead of duplicating`() {
        val registry = AppRegistry(File(folder.root, "apps.json"))
        registry.upsert(spec())
        registry.upsert(spec().copy(title = "Wallet 2"))
        assertEquals(1, registry.specs.size)
        assertEquals("Wallet 2", registry.specs[0].title)
    }

    @Test
    fun `an invalid definition is not written`() {
        val registry = AppRegistry(File(folder.root, "apps.json"))
        val result = registry.upsert(spec().copy(entry = "../x.js"))
        assertTrue(result is SpecResult.Invalid)
        assertTrue(registry.specs.isEmpty())
    }

    @Test
    fun `a corrupt file refuses to load and is reported`() {
        val file = File(folder.root, "apps.json")
        file.writeText("{not json")
        val registry = AppRegistry(file)
        assertTrue(registry.load().isEmpty())
        assertEquals("unreadable", registry.loadError)
    }

    @Test
    fun `a corrupt file is not overwritten by a load`() {
        val file = File(folder.root, "apps.json")
        file.writeText("{not json")
        AppRegistry(file).load()
        assertEquals("{not json", file.readText())
    }

    @Test
    fun `remove reports whether anything changed`() {
        val registry = AppRegistry(File(folder.root, "apps.json"))
        registry.upsert(spec())
        assertTrue(registry.remove("wallet-api"))
        assertFalse(registry.remove("wallet-api"))
    }

    @Test
    fun `the registry caps how many programs one phone hosts`() {
        val registry = AppRegistry(File(folder.root, "apps.json"))
        for (i in 0..AppRegistry.MAX_APPS) {
            registry.upsert(spec("app-$i"))
        }
        assertEquals(AppRegistry.MAX_APPS, registry.specs.size)
    }
}

class AppLauncherTest {

    @Rule
    @JvmField
    val folder: TemporaryFolder = TemporaryFolder()

    private fun runtime(): AppLauncher.Runtime {
        val binary = File(folder.newFolder("lib"), "libnode.so")
        binary.writeText("#!/bin/sh\n")
        binary.setExecutable(true)
        return AppLauncher.Runtime(binary, libraryDirectory = binary.parentFile)
    }

    @Test
    fun `argv is the runtime, the entry, then the declared arguments`() {
        val rt = runtime()
        val layout = AppLayout(folder.newFolder("apps"), "svc")
        layout.ensure()
        val spec = AppSpec(id = "svc", title = "Svc", entry = "main.js", args = listOf("--a", "b"))
        val launch = AppLauncher.build(rt, spec, layout, 47200)
        assertEquals(rt.binary.absolutePath, launch.argv[0])
        assertEquals(layout.entryFile(spec).absolutePath, launch.argv[1])
        assertEquals(listOf("--a", "b"), launch.argv.drop(2))
    }

    @Test
    fun `argv carries no secret and no port the program did not ask for`() {
        val rt = runtime()
        val layout = AppLayout(folder.newFolder("apps"), "svc")
        layout.ensure()
        val spec = AppSpec(id = "svc", title = "Svc", entry = "main.js", env = mapOf("API_KEY" to "sekrit"))
        val launch = AppLauncher.build(rt, spec, layout, 47200)
        assertFalse(launch.argv.any { it.contains("sekrit") })
        assertEquals("47200", launch.environment[AppLayout.ENV_PORT])
    }

    @Test
    fun `the working directory is the application's own directory`() {
        val layout = AppLayout(folder.newFolder("apps"), "svc")
        layout.ensure()
        val launch = AppLauncher.build(runtime(), AppSpec(id = "svc", title = "Svc", entry = "main.js"), layout, 47200)
        assertEquals(layout.appDir.absolutePath, launch.workingDirectory)
    }

    @Test
    fun `the runtime's own directory is the only library path`() {
        val rt = runtime()
        val layout = AppLayout(folder.newFolder("apps"), "svc")
        layout.ensure()
        val launch = AppLauncher.build(rt, AppSpec(id = "svc", title = "Svc", entry = "main.js"), layout, 47200)
        assertEquals(rt.libraryDirectory!!.absolutePath, launch.environment["LD_LIBRARY_PATH"])
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a missing runtime is refused rather than launched`() {
        val rt = AppLauncher.Runtime(File(folder.root, "absent/libnode.so"))
        val layout = AppLayout(folder.newFolder("apps"), "svc")
        AppLauncher.build(rt, AppSpec(id = "svc", title = "Svc", entry = "main.js"), layout, 47200)
    }
}
