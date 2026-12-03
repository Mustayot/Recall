package com.mustayot.recall.core.importing

/**
 * Detects duplicate keys inside JSON objects. `kotlinx.serialization` keeps the last value for a
 * duplicated key, which would silently accept a broken deck file; the contract requires rejection
 * (§5: “schema 拒绝未知版本、重复 JSON 键…”), so the raw text is scanned before parsing.
 *
 * The scanner is a small hand written tokenizer: it only tracks object key/value positions, strings
 * (with escapes) and nesting, not full JSON semantics.
 */
object DuplicateKeyDetector {

    data class Finding(val path: String, val key: String, val offset: Int)

    fun find(text: String): List<Finding> = Scanner(text).scan()

    private class Scanner(private val text: String) {
        private var i = 0
        private val findings = mutableListOf<Finding>()

        fun scan(): List<Finding> {
            parseValue("")
            return findings
        }

        private fun skipWhitespace() {
            while (i < text.length && text[i].isWhitespace()) i++
        }

        private fun parseString(): String {
            i++ // opening quote
            val sb = StringBuilder()
            while (i < text.length) {
                val c = text[i]
                when {
                    c == '\\' -> {
                        i++
                        if (i >= text.length) break
                        when (val esc = text[i]) {
                            'u' -> {
                                if (i + 4 < text.length) {
                                    sb.append(text.substring(i + 1, i + 5).toIntOrNull(16)?.toChar() ?: '?')
                                    i += 5
                                } else {
                                    i++
                                }
                            }

                            'n' -> { sb.append('\n'); i++ }
                            't' -> { sb.append('\t'); i++ }
                            'r' -> { sb.append('\r'); i++ }
                            'b' -> { sb.append('\b'); i++ }
                            'f' -> { sb.append('\u000C'); i++ }
                            else -> { sb.append(esc); i++ }
                        }
                    }

                    c == '"' -> {
                        i++
                        return sb.toString()
                    }

                    else -> {
                        sb.append(c)
                        i++
                    }
                }
            }
            return sb.toString()
        }

        private fun parseValue(path: String) {
            skipWhitespace()
            if (i >= text.length) return
            when (text[i]) {
                '{' -> parseObject(path)
                '[' -> parseArray(path)
                '"' -> parseString()
                else -> while (i < text.length && text[i] !in ",]}") i++
            }
        }

        private fun parseArray(path: String) {
            i++ // [
            skipWhitespace()
            if (i < text.length && text[i] == ']') {
                i++
                return
            }
            var index = 0
            while (i < text.length) {
                parseValue("$path[$index]")
                index++
                skipWhitespace()
                if (i < text.length && text[i] == ',') {
                    i++
                    continue
                }
                if (i < text.length && text[i] == ']') i++
                return
            }
        }

        private fun parseObject(path: String) {
            i++ // {
            skipWhitespace()
            if (i < text.length && text[i] == '}') {
                i++
                return
            }
            val seen = mutableSetOf<String>()
            while (i < text.length) {
                skipWhitespace()
                if (i < text.length && text[i] == '}') {
                    i++
                    return
                }
                if (i >= text.length || text[i] != '"') return
                val keyOffset = i
                val key = parseString()
                if (!seen.add(key)) {
                    findings += Finding(path.ifEmpty { "$" }, key, keyOffset)
                }
                skipWhitespace()
                if (i < text.length && text[i] == ':') i++
                parseValue(if (path.isEmpty()) ".$key" else "$path.$key")
                skipWhitespace()
                if (i < text.length && text[i] == ',') {
                    i++
                    continue
                }
                if (i < text.length && text[i] == '}') i++
                return
            }
        }
    }
}
