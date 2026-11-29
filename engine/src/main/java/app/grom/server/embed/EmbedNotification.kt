// SPDX-License-Identifier: Apache-2.0
package app.grom.server.embed

/**
 * What the foreground notification says, and who decides it (D116).
 *
 * The notification is the only part of an embedded server an operator sees
 * every day: it is the reason Android keeps the process alive, the thing they
 * tap to come back, and — until D116 — the one surface that still said "Grom"
 * inside somebody else's application. A host could not rename the channel, could
 * not change the title, and the notification carried no way to stop a server
 * the host had started.
 *
 * This object is the whole decision, in pure Kotlin (no `android.*`), so every
 * branch runs as a JVM test: the service supplies the platform's default strings
 * and the host's request, and receives the exact text that may be drawn.
 *
 * Three rules, and they are the reason this is not a `data class` of raw strings:
 *
 *  1. **The text is the host's, or the engine's own default — never runtime
 *     state.** Nothing here reads a token, a port, a path or an error message.
 *     Whatever the host writes is drawn; everything else is a constant. A
 *     notification cannot become a place where a secret leaks because there is
 *     no code path that puts one there.
 *  2. **Control characters do not survive.** A pasted argument or a half-built
 *     string with a newline makes a notification look like two notifications, and
 *     a very long one replaces the title with an ellipsis. Whitespace is
 *     collapsed and each field is capped, so the layout is predictable.
 *  3. **An empty field means "use the default", never "draw nothing".** A host
 *     that passes `""` gets the engine string; a blank title cannot produce a
 *     notification with no name.
 *
 * The controls (`Stop`, `Restart`) are **off** by default: an existing host that
 * upgrades gets exactly the notification it had, and a host opts in when its
 * screen can explain what the buttons do.
 */
object EmbedNotification {

    /** Limits that keep the collapsed and expanded layouts legible. */
    const val MAX_CHANNEL_CHARS: Int = 40
    const val MAX_TITLE_CHARS: Int = 64
    const val MAX_TEXT_CHARS: Int = 120

    /**
     * Last-resort strings, used only when a caller passes blank defaults.
     *
     * The real defaults are the engine's string resources; this object cannot
     * read resources and must still never return an empty title, so it keeps a
     * written-out fallback. It is not the normal path — [EmbedNotification] is
     * always called with `Defaults` from `GromService` — and the tests assert it
     * exists so a future caller that forgets cannot draw a nameless
     * notification.
     */
    private const val FALLBACK_CHANNEL = "Grom server"
    private const val FALLBACK_TITLE = "Grom is running"
    private const val FALLBACK_TEXT = "Local server"

    /** The platform's defaults, read from the engine's own string resources. */
    data class Defaults(
        val channelTitle: String,
        val title: String,
        val text: String
    )

    /**
     * What a host asked for. Every field is nullable on purpose: `null` means
     * "keep what is stored, or use the default", which is the same convention as
     * `GromEmbed.Options.controlPort` (D85) — a host can change one field on a
     * later start without repeating the others.
     */
    data class HostValues(
        val channelTitle: String? = null,
        val title: String? = null,
        val text: String? = null,
        val controls: Boolean? = null
    ) {
        /** True when this request would change anything at all. */
        fun hasAny(): Boolean =
            channelTitle != null || title != null || text != null || controls != null

        /**
         * This request layered over what was stored: the later value wins per
         * field, `null` keeps the earlier one.
         */
        fun over(stored: HostValues): HostValues = HostValues(
            channelTitle = channelTitle ?: stored.channelTitle,
            title = title ?: stored.title,
            text = text ?: stored.text,
            controls = controls ?: stored.controls
        )
    }

    /** The exact text and flags the service may draw. Always fully populated. */
    data class Settings(
        val channelTitle: String,
        val title: String,
        val text: String,
        val controls: Boolean
    ) {
        fun toHostValues(): HostValues =
            HostValues(channelTitle = channelTitle, title = title, text = text, controls = controls)
    }

    /**
     * Cleans one host-supplied field (D116).
     *
     * Control characters — including a pasted newline, a tab, and the Unicode
     * line separators Android treats as line breaks — become a single space, runs
     * of whitespace collapse, the result is trimmed, and at most [max]
     * characters survive. Surrogate pairs are never split, so an emoji near the
     * limit cannot become a broken character.
     *
     * Returns `null` for a blank result, which the caller turns into the default;
     * "the host said nothing usable" and "the host said an empty string" are the
     * same answer here on purpose.
     */
    fun clean(value: String?, max: Int): String? {
        if (value == null) return null
        val limit = if (max > 0) max else 0
        if (limit == 0) return null
        val out = StringBuilder(minOf(value.length, limit))
        var pendingSpace = false
        var emitted = 0
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            index += Character.charCount(codePoint)
            val whitespace = Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)
            val control = Character.isISOControl(codePoint) || codePoint == 0x2028 || codePoint == 0x2029
            if (whitespace || control) {
                pendingSpace = true
                continue
            }
            if (out.isNotEmpty() && pendingSpace) {
                if (emitted >= limit) break
                out.append(' ')
                emitted++
            }
            pendingSpace = false
            if (emitted >= limit) break
            out.appendCodePoint(codePoint)
            emitted++
        }
        return out.toString().ifEmpty { null }
    }

    /**
     * Resolves the host's request against the engine defaults.
     *
     * Idempotent: resolving already-resolved settings returns them unchanged, so
     * the service can call it on every start, on a sticky restart (which arrives
     * with no intent) and after a control action without the text drifting.
     */
    fun resolve(host: HostValues, defaults: Defaults): Settings = Settings(
        channelTitle = clean(host.channelTitle, MAX_CHANNEL_CHARS)
            ?: clean(defaults.channelTitle, MAX_CHANNEL_CHARS)
            ?: FALLBACK_CHANNEL,
        title = clean(host.title, MAX_TITLE_CHARS)
            ?: clean(defaults.title, MAX_TITLE_CHARS)
            ?: FALLBACK_TITLE,
        text = clean(host.text, MAX_TEXT_CHARS)
            ?: clean(defaults.text, MAX_TEXT_CHARS)
            ?: FALLBACK_TEXT,
        controls = host.controls ?: false
    )
}
