package com.mustayot.recall.core.text

import java.text.Normalizer
import java.util.Locale

/**
 * Text normalization frozen by the contract (§4):
 * Unicode NFC, trim, and a single documented whitespace collapse. Original spelling, punctuation and
 * case are always preserved on the stored value; [normalizedKey] is only used for matching.
 */
object TextNormalization {
    /** Characters treated as collapsible whitespace. */
    private val WHITESPACE = Regex("[\\s\\u00A0\\u2007\\u202F]+")

    /** NFC + trim + collapse internal whitespace runs to a single U+0020. */
    fun normalize(text: String): String {
        // Single printable ASCII tokens are already NFC and contain no whitespace.
        // This is the common path when comparing a deck against an English catalog.
        if (text.all { it in '!'..'~' }) return text
        return WHITESPACE.replace(Normalizer.normalize(text, Normalizer.Form.NFC).trim(), " ")
    }

    /**
     * Matching key: [normalize], lower-cased with [Locale.ROOT]. Case folding is only used to *suspect*
     * duplication; it never merges records by itself.
     */
    fun normalizedKey(text: String): String = normalize(text).lowercase(Locale.ROOT)

    fun isBlankKey(text: String): Boolean = normalize(text).isEmpty()

    /** UTF-8 byte length, used for the 16 KiB per-field limit of the import protocol. */
    fun utf8ByteLength(text: String): Int = text.toByteArray(Charsets.UTF_8).size
}
