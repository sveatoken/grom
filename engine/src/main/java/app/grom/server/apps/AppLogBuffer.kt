// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import java.util.ArrayDeque

/**
 * A bounded, per-application log (D126).
 *
 * Hosted programs are unattended, so their output is the only evidence an
 * operator has when one of them misbehaves. It is bounded twice — by line count
 * and by characters — because an unread log is not an archive, it is a memory
 * leak with a filename.
 *
 * Redaction happens on the way in: a log line is the most likely place for a
 * secret to escape, and a shutdown-time redaction cannot unprint it.
 */
class AppLogBuffer(
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxChars: Int = DEFAULT_MAX_CHARS
) {

    private val lines = ArrayDeque<Entry>()
    private var chars = 0

    data class Entry(val at: Long, val text: String)

    @Synchronized
    fun append(text: String, now: Long = System.currentTimeMillis()) {
        val clean = redact(normalise(text))
        if (clean.isEmpty()) return
        lines.addLast(Entry(now, clean))
        chars += clean.length
        while (lines.size > maxLines || (chars > maxChars && lines.size > 1)) {
            val removed = lines.removeFirst()
            chars -= removed.text.length
        }
    }

    @Synchronized
    fun snapshot(limit: Int = maxLines): List<Entry> {
        if (limit <= 0) return emptyList()
        val list = lines.toList()
        return if (list.size <= limit) list else list.subList(list.size - limit, list.size)
    }

    @Synchronized
    fun size(): Int = lines.size

    @Synchronized
    fun clear() {
        lines.clear()
        chars = 0
    }

    companion object {
        const val DEFAULT_MAX_LINES: Int = 400
        const val DEFAULT_MAX_CHARS: Int = 64 * 1024
        const val MAX_LINE_CHARS: Int = 2 * 1024

        /** Stable token that replaces anything that looks like a bearer secret. */
        const val REDACTED: String = "***"

        private val SECRET_PATTERNS = listOf(
            Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}"),
            Regex("(?i)((?:token|secret|password|passwd|api[_-]?key|authorization)\\s*[=:]\\s*)[^\\s,;\"']{4,}"),
            Regex("(?i)([?&](?:token|key|secret|password)=)[^&\\s]{4,}")
        )

        /**
         * One line, no control characters, capped.
         *
         * A log viewer is a terminal. A program that prints `\r` or an ANSI
         * escape must not be able to rewrite what the operator already saw.
         */
        fun normalise(text: String): String {
            val sb = StringBuilder(minOf(text.length, MAX_LINE_CHARS))
            for (ch in text) {
                if (sb.length >= MAX_LINE_CHARS) break
                sb.append(if (ch < ' ' || ch == '\u007f') ' ' else ch)
            }
            return sb.toString().trim()
        }

        fun redact(text: String): String {
            var out = text
            for (pattern in SECRET_PATTERNS) {
                out = pattern.replace(out) { match ->
                    val prefix = match.groupValues[1]
                    if (prefix.isEmpty()) REDACTED else prefix + REDACTED
                }
            }
            return out
        }
    }
}
