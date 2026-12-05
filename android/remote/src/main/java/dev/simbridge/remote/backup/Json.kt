package dev.simbridge.remote.backup

/** Just enough JSON for the lines of a backup: objects, arrays, strings, numbers, booleans and null. Keys are written sorted, as the iPhone writes them. Pure. */
internal object Json {
    fun write(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    private fun write(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is Boolean -> out.append(value)
            is Int, is Long -> out.append(value.toString())
            is Double -> out.append(if (value == Math.floor(value) && Math.abs(value) < 1e15) value.toLong().toString() else value.toString())
            is String -> string(out, value)
            is Map<*, *> -> {
                out.append('{')
                value.entries.filter { it.value != null }.sortedBy { it.key as String }.forEachIndexed { i, (k, v) ->
                    if (i > 0) out.append(',')
                    string(out, k as String)
                    out.append(':')
                    write(out, v)
                }
                out.append('}')
            }
            is List<*> -> {
                out.append('[')
                value.forEachIndexed { i, v ->
                    if (i > 0) out.append(',')
                    write(out, v)
                }
                out.append(']')
            }
            else -> throw IllegalArgumentException("not JSON")
        }
    }

    private fun string(out: StringBuilder, s: String) {
        out.append('"')
        for (c in s) when {
            c == '"' -> out.append("\\\"")
            c == '\\' -> out.append("\\\\")
            c == '\n' -> out.append("\\n")
            c == '\r' -> out.append("\\r")
            c == '\t' -> out.append("\\t")
            c < ' ' || c == ' ' || c == ' ' -> out.append(String.format("\\u%04x", c.code))
            else -> out.append(c)
        }
        out.append('"')
    }

    class Malformed : Exception("malformed")

    /** Numbers come as Long or Double. */
    fun read(text: String): Any? {
        val p = Parser(text)
        val v = p.value(0)
        p.space()
        if (p.i != text.length) throw Malformed()
        return v
    }

    private class Parser(val s: String) {
        var i = 0

        fun space() {
            while (i < s.length && s[i] in " \t\r\n") i++
        }

        fun value(depth: Int): Any? {
            if (depth > 32) throw Malformed()
            space()
            if (i >= s.length) throw Malformed()
            return when (s[i]) {
                '{' -> {
                    i++
                    val map = LinkedHashMap<String, Any?>()
                    space()
                    if (s.getOrNull(i) == '}') {
                        i++
                        return map
                    }
                    while (true) {
                        space()
                        if (s.getOrNull(i) != '"') throw Malformed()
                        val key = string()
                        space()
                        if (s.getOrNull(i++) != ':') throw Malformed()
                        map[key] = value(depth + 1)
                        space()
                        when (s.getOrNull(i++)) {
                            ',' -> continue
                            '}' -> return map
                            else -> throw Malformed()
                        }
                    }
                    @Suppress("UNREACHABLE_CODE") map
                }
                '[' -> {
                    i++
                    val list = ArrayList<Any?>()
                    space()
                    if (s.getOrNull(i) == ']') {
                        i++
                        return list
                    }
                    while (true) {
                        list += value(depth + 1)
                        space()
                        when (s.getOrNull(i++)) {
                            ',' -> continue
                            ']' -> return list
                            else -> throw Malformed()
                        }
                    }
                    @Suppress("UNREACHABLE_CODE") list
                }
                '"' -> string()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> number()
            }
        }

        fun word(w: String, v: Any?): Any? {
            if (!s.startsWith(w, i)) throw Malformed()
            i += w.length
            return v
        }

        fun number(): Any {
            val start = i
            while (i < s.length && s[i] in "+-0123456789.eE") i++
            val t = s.substring(start, i)
            if (t.isEmpty()) throw Malformed()
            return t.toLongOrNull() ?: t.toDoubleOrNull() ?: throw Malformed()
        }

        fun string(): String {
            i++
            val out = StringBuilder()
            while (true) {
                if (i >= s.length) throw Malformed()
                val c = s[i++]
                when (c) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (i >= s.length) throw Malformed()
                        when (val e = s[i++]) {
                            '"', '\\', '/' -> out.append(e)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000c')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) throw Malformed()
                                out.append(s.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: throw Malformed())
                                i += 4
                            }
                            else -> throw Malformed()
                        }
                    }
                    else -> out.append(c)
                }
            }
        }
    }
}
