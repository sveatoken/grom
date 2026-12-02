// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import java.io.File

/**
 * Builds the exact launch of one hosted program (D126).
 *
 * The mechanism is the one the agent already uses, and for the same reason
 * (D34): Android refuses `execve()` of files in app-private storage for apps
 * targeting API 29+, so the Node binary is packaged as an APK native library
 * and executed from `ApplicationInfo.nativeLibraryDir`. The program itself is a
 * JavaScript file that Node *reads* — data, not an executable image — so a host
 * application can run its own code without placing a binary anywhere.
 *
 * Invariants, each asserted by a JVM test:
 *  - argv carries the entry file and declared arguments, and no computed secret;
 *  - the working directory is the application's own `app/` directory, so a
 *    relative `require` resolves inside it and nowhere else;
 *  - the environment is built from scratch (see [AppLayout.environment]).
 */
object AppLauncher {

    data class Runtime(
        val binary: File,
        val libraryDirectory: File? = null
    ) {
        fun missing(): String? = when {
            !binary.isFile -> "libnode.so"
            !binary.canExecute() -> "libnode.so (not executable)"
            else -> null
        }
    }

    data class Launch(
        val argv: List<String>,
        val environment: Map<String, String>,
        val workingDirectory: String
    )

    /**
     * @param runtime the Node binary, normally `nativeLibraryDir/libnode.so`
     * @param spec    the validated definition
     * @param layout  the application's directory tree
     * @param port    the port the supervisor decided on
     * @param codeDir where the program's own files are read from; `app/` for a
     *   live program, `releases/<version>.staging/` for a deploy candidate
     *   (T-11). The entry point is resolved **inside** this directory, so a
     *   candidate is never launched from the code it is about to replace.
     */
    fun build(
        runtime: Runtime,
        spec: AppSpec,
        layout: AppLayout,
        port: Int,
        codeDir: File = layout.appDir
    ): Launch {
        require(runtime.missing() == null) { "app runtime incomplete: ${runtime.missing()}" }

        val entry = File(codeDir, spec.entry)
        val argv = ArrayList<String>(4 + spec.args.size)
        argv.add(runtime.binary.absolutePath)
        argv.add(entry.absolutePath)
        argv.addAll(spec.args)

        val env = LinkedHashMap<String, String>()
        if (runtime.libraryDirectory != null) {
            // Dynamically linked builds (bionic) need their shared objects on the
            // loader path. It is the runtime's own directory, never inherited.
            env["LD_LIBRARY_PATH"] = runtime.libraryDirectory.absolutePath
        }
        env.putAll(layout.environment(spec, port, spec.backend))

        return Launch(
            argv = argv,
            environment = env,
            workingDirectory = codeDir.absolutePath
        )
    }
}
