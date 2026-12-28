package io.github.sparkcyf.voicesipagent.agentcore.task

/**
 * Reversible, type-tagged encoding of step arguments/outputs for persistence
 * (Room in :agent, WorkManager input). Covers exactly the shapes tool handlers
 * return in this codebase: null, String, Boolean, Int, Long, Double, List, Map
 * with String keys, and [StepOutputRef]. Anything else encodes as its toString
 * under the "str" tag — persistence layers must never silently drop values.
 */
object ValueCodec {

    fun encode(value: Any?): String = when (value) {
        null -> "null:"
        is String -> "str:$value"
        is Boolean -> "bool:$value"
        is Int -> "int:$value"
        is Long -> "long:$value"
        is Double -> "dbl:$value"
        is StepOutputRef -> "ref:${value.stepId}\n${value.field ?: ""}"
        is List<*> -> "list:" + value.joinToString("\n") { encode(it).length.toString() + ":" + encode(it) }
        is Map<*, *> -> "map:" + value.entries.joinToString("\n") { entry ->
            val k = entry.key.toString()
            val v = encode(entry.value)
            "${k.length}:$k\n${v.length}:$v"
        }
        else -> "str:$value"
    }

    fun decode(encoded: String): Any? {
        // Length-prefixed segments keep lists/maps unambiguous without a JSON dependency.
        val tagEnd = encoded.indexOf(':')
        require(tagEnd > 0) { "malformed encoded value: ${encoded.take(40)}" }
        val tag = encoded.substring(0, tagEnd)
        val rest = encoded.substring(tagEnd + 1)
        return when (tag) {
            "null" -> null
            "str" -> rest
            "bool" -> rest == "true"
            "int" -> rest.toInt()
            "long" -> rest.toLong()
            "dbl" -> rest.toDouble()
            "ref" -> {
                val parts = rest.split("\n", limit = 2)
                StepOutputRef(parts[0], parts.getOrNull(1)?.takeIf { it.isNotEmpty() })
            }
            "list" -> parseSegments(rest).map { decode(it) }
            "map" -> {
                val segments = parseSegments(rest)
                require(segments.size % 2 == 0) { "malformed encoded map" }
                segments.chunked(2).associate { (k, v) -> k to decode(v) }
            }
            else -> error("unknown value tag: $tag")
        }
    }

    /** Splits "<len>:<segment><len>:<segment>…" payloads produced above. */
    private fun parseSegments(payload: String): List<String> {
        if (payload.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        var i = 0
        while (i < payload.length) {
            val colon = payload.indexOf(':', i)
            require(colon > i) { "malformed segment header at $i" }
            val len = payload.substring(i, colon).toInt()
            val start = colon + 1
            require(start + len <= payload.length) { "segment overruns payload" }
            out += payload.substring(start, start + len)
            i = start + len
            if (i < payload.length && payload[i] == '\n') i++
        }
        return out
    }
}
