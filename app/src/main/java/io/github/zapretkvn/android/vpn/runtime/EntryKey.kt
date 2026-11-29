package io.github.zapretkvn.android.vpn.runtime

import java.util.Locale

/**
 * Which entry a server line goes through. Our rows are named `<id>.<entry>.<zone>`: the second label is the entry
 * (`x964.rufristal.<zone>`, `q573.rurugogo.<zone>`), so several lines of one subscription row share it. An IP address or a
 * short name is its own entry. Lines that share an entry fail together (an overloaded or silent entry), which is why a
 * replacement prefers another one (owner 2026-11-29: no retry storm against the same entry).
 */
internal object EntryKey {
    fun of(host: String?): String? {
        val value = host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        if (value.all { it.isDigit() || it == '.' || it == ':' || it == '[' || it == ']' }) return value
        val labels = value.split('.')
        return if (labels.size >= 3) labels[1] else value
    }
}
