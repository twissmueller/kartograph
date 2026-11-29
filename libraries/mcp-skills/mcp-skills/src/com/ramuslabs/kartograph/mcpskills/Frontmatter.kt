package com.ramuslabs.kartograph.mcpskills

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The YAML frontmatter of a SKILL.md, turned into the JSON object that skills/list sends verbatim.
 *
 * Covers the YAML that Agent Skills use: `key: value` (plain, "double" or 'single' quoted), block scalars
 * (`key: >` folded, `key: |` literal) and one nested level of `key: value` pairs (`metadata:`). Plain values
 * that YAML reads as booleans, numbers or null become JSON booleans, numbers or null, so a host that parses
 * the same file gets the same object. Anything else fails loudly when the skill is built, not at a client.
 */
internal object Frontmatter {

    class Parsed(val fields: JsonObject, val body: String)

    fun split(text: String): Parsed {
        val normalized = text.removePrefix("﻿").replace("\r\n", "\n")
        require(normalized.startsWith("---\n")) { "SKILL.md must begin with a YAML frontmatter block (---)" }
        val end = normalized.indexOf("\n---", startIndex = 3)
        require(end >= 0) { "SKILL.md frontmatter is not closed with ---" }
        val yaml = normalized.substring(4, end + 1)
        val afterFence = normalized.indexOf('\n', end + 4).let { if (it < 0) normalized.length else it + 1 }
        return Parsed(parse(yaml), normalized.substring(afterFence).trimStart('\n'))
    }

    fun parse(yaml: String): JsonObject {
        val lines = yaml.split('\n')
        val result = LinkedHashMap<String, JsonElement>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank() || line.trimStart().startsWith("#")) { i++; continue }
            require(!line.startsWith(" ") && !line.startsWith("\t")) { "Unexpected indentation in frontmatter: \"$line\"" }
            val (key, rest) = keyValue(line)
            when {
                rest == ">" || rest == "|" || rest == ">-" || rest == "|-" -> {
                    val block = indentedBlock(lines, i + 1)
                    result[key] = JsonPrimitive(blockScalar(rest, block))
                    i += 1 + block.size
                }
                rest.isEmpty() -> {
                    val block = indentedBlock(lines, i + 1)
                    if (block.isEmpty()) {
                        result[key] = JsonNull
                    } else {
                        val nested = LinkedHashMap<String, JsonElement>()
                        val indent = block.first { it.isNotBlank() }.takeWhile { it == ' ' }.length
                        for (b in block) {
                            if (b.isBlank()) continue
                            require(b.takeWhile { it == ' ' }.length == indent) { "Only one nested level is supported in frontmatter: \"$b\"" }
                            require(!b.trim().startsWith("- ")) { "Lists are not supported in frontmatter: \"$b\"" }
                            val (k, v) = keyValue(b.trim())
                            nested[k] = scalar(v)
                        }
                        result[key] = JsonObject(nested)
                    }
                    i += 1 + block.size
                }
                else -> { result[key] = scalar(rest); i++ }
            }
        }
        return JsonObject(result)
    }

    private fun keyValue(line: String): Pair<String, String> {
        val colon = line.indexOf(':')
        require(colon > 0) { "Expected \"key: value\" in frontmatter: \"$line\"" }
        val key = line.substring(0, colon).trim().let { unquote(it) ?: it }
        return key to line.substring(colon + 1).trim()
    }

    private fun indentedBlock(lines: List<String>, from: Int): List<String> {
        var j = from
        while (j < lines.size && (lines[j].isBlank() || lines[j].startsWith(" ") || lines[j].startsWith("\t"))) j++
        // Trailing blank lines belong to the document, not to the block.
        while (j > from && lines[j - 1].isBlank()) j--
        return lines.subList(from, j)
    }

    private fun blockScalar(indicator: String, block: List<String>): String {
        val indent = block.filter { it.isNotBlank() }.minOfOrNull { l -> l.takeWhile { it == ' ' }.length } ?: 0
        val content = block.map { if (it.isBlank()) "" else it.substring(indent) }
        val text = if (indicator.startsWith("|")) {
            content.joinToString("\n")
        } else {
            // Folded: single newlines become spaces, empty lines stay as newlines.
            val sb = StringBuilder()
            for ((n, l) in content.withIndex()) {
                if (l.isEmpty()) sb.append('\n')
                else {
                    if (n > 0 && content[n - 1].isNotEmpty()) sb.append(' ')
                    sb.append(l)
                }
            }
            sb.toString()
        }
        return if (indicator.endsWith("-")) text else text + "\n"
    }

    private fun unquote(v: String): String? = when {
        v.length >= 2 && v.startsWith('"') && v.endsWith('"') -> unescapeDouble(v.substring(1, v.length - 1))
        v.length >= 2 && v.startsWith('\'') && v.endsWith('\'') -> v.substring(1, v.length - 1).replace("''", "'")
        else -> null
    }

    private fun unescapeDouble(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    'n' -> sb.append('\n'); 't' -> sb.append('\t'); '"' -> sb.append('"'); '\\' -> sb.append('\\')
                    else -> { sb.append('\\'); sb.append(n) }
                }
                i += 2
            } else { sb.append(c); i++ }
        }
        return sb.toString()
    }

    private val INTEGER = Regex("^[-+]?[0-9]+$")
    private val FLOAT = Regex("^[-+]?([0-9]+\\.[0-9]*|\\.[0-9]+)([eE][-+]?[0-9]+)?$")

    private fun scalar(raw: String): JsonElement {
        unquote(raw)?.let { return JsonPrimitive(it) }
        // A trailing " # comment" is not part of a plain value.
        val v = raw.substringBefore(" #").trim()
        require(!v.startsWith("[") && !v.startsWith("{")) { "Flow collections are not supported in frontmatter: \"$raw\"" }
        return when {
            v.isEmpty() || v == "~" || v == "null" || v == "Null" || v == "NULL" -> JsonNull
            v == "true" || v == "True" || v == "TRUE" -> JsonPrimitive(true)
            v == "false" || v == "False" || v == "FALSE" -> JsonPrimitive(false)
            INTEGER.matches(v) -> v.toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(v)
            FLOAT.matches(v) -> JsonPrimitive(v.toDouble())
            else -> JsonPrimitive(v)
        }
    }
}
