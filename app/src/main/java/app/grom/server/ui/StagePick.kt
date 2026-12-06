// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ui

import app.grom.server.apps.ReleaseStore
import app.grom.server.apps.source.LocalSource
import app.grom.server.http.Json

/**
 * The rules a "deliver a release" flow follows on the screen (D145, API 14).
 *
 * The screen does three things and this object decides all of them so the rules
 * are asserted on the JVM (D30):
 *
 *  1. **Which versions may be offered.** A version is the store's own grammar
 *     ([ReleaseStore.isValidVersion]), never "whatever is typed". A name the
 *     archive suggests is only a *suggestion*: it is accepted only when it
 *     already is a version, so a mis-named file cannot pre-fill something the
 *     engine will refuse a moment later.
 *  2. **Which documents may be staged.** The picker hands back a `content://`
 *     document; a `file://` URI or a bare path never comes from
 *     `ACTION_GET_CONTENT`, and the service refuses it with
 *     `STAGE_PICK_INVALID`. The screen says so before the call instead of
 *     showing a remote refusal for a local mistake.
 *  3. **What the two Binder bodies look like.** They are built here, once, so
 *     the field names cannot drift between the button and the service.
 *
 * The display name is a **log word**: it is passed to the engine as `name`, it is
 * never a path, and [LocalSource.label] is the one place that makes it printable
 * — this model does not re-implement that rule.
 */
object StagePick {

    /** The picker's filter: an archive, and the two types providers actually report. */
    const val MIME: String = "application/zip"

    /** What `Intent.EXTRA_MIME_TYPES` carries: some providers report a generic type. */
    val MIME_TYPES: Array<String> = arrayOf(
        "application/zip",
        "application/x-zip-compressed",
        "application/octet-stream"
    )

    /** The service only opens a document, never a path (see `GromService.openPicked`). */
    const val CONTENT_SCHEME: String = "content://"

    /** The only scheme a fetch-from-URL stage may use (T-13, D146). */
    const val HTTPS_SCHEME: String = "https://"

    /**
     * The version to offer, or null when the text is not a version.
     *
     * The store's grammar is reused rather than copied: a second regex would
     * drift, and a version that passes here but not there is a stage refused
     * after the operator already waited for the unpack.
     */
    fun version(text: String?): String? {
        val candidate = text.orEmpty().trim()
        return if (ReleaseStore.isValidVersion(candidate)) candidate else null
    }

    /**
     * The version an archive's own name ends in, or `""`.
     *
     * `wallet-1.2.3.zip` suggests `1.2.3`; `wallet.zip` suggests nothing and the
     * field stays for the operator. A suggestion is returned only when it is a
     * valid version, so the field is never pre-filled with something the engine
     * would refuse.
     */
    fun defaultVersion(fileName: String?): String {
        val name = fileName.orEmpty().trim()
        if (name.isEmpty()) return ""
        // Two attempts, in this order. An archive extension is stripped first,
        // because the store's own suffix grammar happily swallows it
        // (`1.2.3-beta.1.zip` is a syntactically valid version) and a release
        // directory named after the file is not what the operator meant. The
        // whole name is tried second, so `wallet-1.2.3` still suggests `1.2.3`.
        val stripped = name.substringBeforeLast('.', "")
        if (stripped.isNotEmpty()) {
            val fromStripped = tailVersion(stripped)
            if (fromStripped != null) return fromStripped
        }
        return tailVersion(name) ?: ""
    }

    /** The version a name ends in, when that version is one the store accepts. */
    private fun tailVersion(name: String): String? {
        val candidate = VERSION_TAIL.find(name)?.groupValues?.get(1) ?: return null
        return if (ReleaseStore.isValidVersion(candidate)) candidate else null
    }

    /** One printable line for the dialog, from the provider's display name. */
    fun displayName(raw: String?): String = LocalSource.label(raw)

    /**
     * True for a document the service can actually open.
     *
     * `content://` plus something after it. This is deliberately the same test
     * `GromService.openPicked` applies (`Uri.parse(raw).scheme == "content"`), so
     * a URI accepted here is not refused a moment later for its shape.
     */
    fun acceptsUri(uri: String?): Boolean =
        uri != null && uri.startsWith(CONTENT_SCHEME) && uri.length > CONTENT_SCHEME.length

    /** `{id, version, uri, name}` — the body `appsStageJson` expects. */
    fun stageBody(id: String, version: String, uri: String, fileName: String?): String =
        Json.encode(
            mapOf(
                "id" to id,
                "version" to version,
                "uri" to uri,
                "name" to displayName(fileName)
            )
        )

    /** `{id, version}` — the body `appsDeployJson` expects. */
    fun deployBody(id: String, version: String): String =
        Json.encode(mapOf("id" to id, "version" to version))

    /**
     * True for an HTTPS URL, which is the only kind of address the screen will
     * send (T-13, D146).
     *
     * This is the same rule `HttpSource.checkUrl` applies, reduced to what the
     * screen can decide without a network: the scheme must be `https` and there
     * must be a host. The engine re-checks everything, including user-info and
     * length, but a mistyped `http://` is answered here instead of after the
     * operator waited for a refusal.
     */
    fun acceptsUrl(url: String?): Boolean {
        val raw = url.orEmpty().trim()
        if (!raw.startsWith(HTTPS_SCHEME, ignoreCase = true)) return false
        val authority = authorityOf(raw)
        if (authority.isEmpty()) return false
        // The engine refuses a URL that carries a credential; the screen says
        // so before sending instead of after a refusal.
        if (authority.contains('@')) return false
        return authority.substringBefore(':').isNotEmpty()
    }

    /**
     * The host of [url], or `""` when it has none.
     *
     * The dialog never shows the whole URL back: a query string can carry a
     * signed credential, and the screen is the first place it would be read by
     * someone looking over the operator's shoulder.
     */
    fun urlHost(url: String?): String {
        val raw = url.orEmpty().trim()
        if (!raw.startsWith(HTTPS_SCHEME, ignoreCase = true)) return ""
        // Strip any user-info too: `urlHost` is also used on values the dialog
        // will refuse, and it must still name the host rather than the user.
        val host = authorityOf(raw).substringAfter('@').substringBefore(':')
        return if (host.isEmpty()) "" else host
    }

    /** Everything between `https://` and the path, query or fragment. */
    private fun authorityOf(raw: String): String =
        raw.substring(HTTPS_SCHEME.length)
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')

    /** `{id, version, url}` — the body `appsStageUrlJson` expects. */
    fun stageUrlBody(id: String, version: String, url: String): String =
        Json.encode(
            mapOf(
                "id" to id,
                "version" to version,
                // Trimmed here so the engine sees exactly what the screen
                // validated; the value is never echoed into a log by either.
                "url" to url.trim()
            )
        )

    /**
     * The version an archive's name ends in, and nothing else: no separator, no
     * `..`, so a name that is a path cannot contribute one either.
     *
     * The lookbehind is what keeps `wallet-1.2.3.4.zip` from suggesting `2.3.4`:
     * a version has to start at the beginning of the name or after something
     * that is not a digit or a dot.
     */
    private val VERSION_TAIL: Regex = Regex(
        "(?<![0-9.])([0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,4}(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?)$"
    )
}
