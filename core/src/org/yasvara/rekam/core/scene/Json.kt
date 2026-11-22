/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.core.scene

/** Minimal JSON for scene documents: `Map`, `List`, `String`, `Double`, `Boolean`, null. */
object Json {
    class Malformed(message: String) : Exception(message)

    /** Parses [text]; [Malformed] on anything else, including nesting past [MAX_DEPTH]. */
    fun parse(text: String): Any? {
        val p = Parser(text)
        val v = p.value(0)
        p.space()
        if (!p.done) throw Malformed("trailing data")
        return v
    }

    fun write(v: Any?): String = StringBuilder().also { write(v, it) }.toString()

    private fun write(v: Any?, o: StringBuilder) {
        when (v) {
            null -> o.append("null")
            is Boolean -> o.append(v)
            is Int -> o.append(v)
            is Long -> o.append(v)
            is Number -> {
                val d = v.toDouble()
                if (!d.isFinite()) o.append("0") else if (d == Math.rint(d) && Math.abs(d) < 1e15) o.append(d.toLong()) else o.append(d)
            }
            is String -> quote(v, o)
            is Map<*, *> -> {
                o.append('{')
                var first = true
                for ((k, e) in v) {
                    if (!first) o.append(',')
                    first = false
                    quote(k as String, o)
                    o.append(':')
                    write(e, o)
                }
                o.append('}')
            }
            is List<*> -> {
                o.append('[')
                v.forEachIndexed { i, e ->
                    if (i > 0) o.append(',')
                    write(e, o)
                }
                o.append(']')
            }
            else -> throw IllegalArgumentException("not JSON: ${v::class}")
        }
    }

    private fun quote(s: String, o: StringBuilder) {
        o.append('"')
        for (c in s) {
            when {
                c == '"' -> o.append("\\\"")
                c == '\\' -> o.append("\\\\")
                c == '\n' -> o.append("\\n")
                c == '\r' -> o.append("\\r")
                c == '\t' -> o.append("\\t")
                c < ' ' -> o.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                else -> o.append(c)
            }
        }
        o.append('"')
    }

    private class Parser(private val s: String) {
        private var i = 0
        val done: Boolean get() = i >= s.length

        fun space() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\n' || s[i] == '\r' || s[i] == '\t')) i++
        }

        fun value(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw Malformed("too deep")
            space()
            if (done) throw Malformed("unexpected end")
            return when (s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> num()
            }
        }

        private fun word(w: String, v: Any?): Any? {
            if (!s.startsWith(w, i)) throw Malformed("bad literal at $i")
            i += w.length
            return v
        }

        private fun obj(depth: Int): Map<String, Any?> {
            i++
            val m = LinkedHashMap<String, Any?>()
            space()
            if (!done && s[i] == '}') { i++; return m }
            while (true) {
                space()
                if (done || s[i] != '"') throw Malformed("expected key at $i")
                val k = str()
                space()
                if (done || s[i] != ':') throw Malformed("expected : at $i")
                i++
                m[k] = value(depth + 1)
                space()
                if (done) throw Malformed("unexpected end")
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return m
                    else -> throw Malformed("expected , or } at ${i - 1}")
                }
            }
        }

        private fun arr(depth: Int): List<Any?> {
            i++
            val l = ArrayList<Any?>()
            space()
            if (!done && s[i] == ']') { i++; return l }
            while (true) {
                l += value(depth + 1)
                space()
                if (done) throw Malformed("unexpected end")
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return l
                    else -> throw Malformed("expected , or ] at ${i - 1}")
                }
            }
        }

        private fun str(): String {
            i++
            val o = StringBuilder()
            while (true) {
                if (done) throw Malformed("unterminated string")
                val c = s[i++]
                when (c) {
                    '"' -> return o.toString()
                    '\\' -> {
                        if (done) throw Malformed("unterminated escape")
                        when (val e = s[i++]) {
                            '"', '\\', '/' -> o.append(e)
                            'n' -> o.append('\n')
                            'r' -> o.append('\r')
                            't' -> o.append('\t')
                            'b' -> o.append('\b')
                            'f' -> o.append('\u000C')
                            'u' -> {
                                if (i + 4 > s.length) throw Malformed("short escape")
                                o.append((s.substring(i, i + 4).toIntOrNull(16) ?: throw Malformed("bad escape")).toChar())
                                i += 4
                            }
                            else -> throw Malformed("bad escape")
                        }
                    }
                    else -> o.append(c)
                }
            }
        }

        private fun num(): Double {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            if (start == i) throw Malformed("unexpected ${s[i]} at $i")
            return s.substring(start, i).toDoubleOrNull() ?: throw Malformed("bad number at $start")
        }
    }

    private const val MAX_DEPTH = 16
}
