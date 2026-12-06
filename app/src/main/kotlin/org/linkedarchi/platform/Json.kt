package org.linkedarchi.platform

/** Encodes only API JSON values; no reflection or raw JSON interpolation. */
object Json {
    @JvmStatic fun encode(value: Any?): String = when (value) {
        null -> "null"
        is String -> quote(value)
        is Boolean, is Int, is Long -> value.toString()
        is Map<*, *> -> value.entries.joinToString(",", "{", "}") { quote(it.key as String) + ":" + encode(it.value) }
        is Iterable<*> -> value.joinToString(",", "[", "]") { encode(it) }
        else -> throw IllegalArgumentException("Unsupported JSON value type")
    }
    private fun quote(text: String): String = buildString {
        append('"')
        for (c in text) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ' || c == '<' || c == '\u2028' || c == '\u2029') append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }
}
