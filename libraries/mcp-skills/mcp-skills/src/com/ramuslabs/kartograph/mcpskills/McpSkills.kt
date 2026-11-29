package com.ramuslabs.kartograph.mcpskills

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** A JSON-RPC error the app's endpoint sends back as `{"code": code, "message": message}`. */
class McpError(val code: Int, message: String) : Exception(message) {
    companion object {
        const val INVALID_PARAMS = -32602
    }
}

/**
 * Serves an app's skills over MCP, for any JSON-RPC endpoint: the hand-written ones (Bento, Darwin, MIDI Aid) and
 * the Kotlin SDK's. It answers the skills extension (`skills/list`, `skills/get`, `resources/directory/read`), the
 * skill files as plain resources (`resources/list`, `resources/read`) and, for clients without the extension yet,
 * every skill as a prompt (`prompts/list`, `prompts/get`) and as a line in the server's `instructions`.
 *
 * The app keeps its own `initialize` and tools; it adds [capabilities] to its capabilities, [instructions] to its
 * instructions and routes every method [handles] says yes to into [answer].
 */
class McpSkills(
    skills: List<Skill>,
    /** Also serve each skill as a prompt (for clients that know prompts but not skills). */
    val prompts: Boolean = true,
    /** How long a client may cache a listing or a file (the extension's `ttlMs`). */
    val ttlMs: Long = 300_000,
    /** Skills per `skills/list` page. */
    val pageSize: Int = 100,
) {
    val skills: List<Skill> = skills.toList()

    private val byUri: Map<String, Pair<Skill, SkillFile>>
    private val promptNames: Map<String, Skill>

    init {
        require(pageSize > 0) { "pageSize must be positive" }
        val paths = HashSet<String>()
        for (s in this.skills) require(paths.add(s.path)) { "Two skills share the path ${s.path}" }
        for (a in this.skills) for (b in this.skills) {
            require(a === b || !b.path.startsWith(a.path + "/")) { "Skill ${b.path} lies inside skill ${a.path}" }
        }
        byUri = this.skills.flatMap { s -> s.files.map { f -> s.uriOf(f) to (s to f) } }.toMap()
        val counts = this.skills.groupingBy { it.name }.eachCount()
        promptNames = this.skills.associateBy { if (counts.getValue(it.name) == 1) it.name else it.path.replace('/', '-') }
    }

    companion object {
        const val EXTENSION = "io.modelcontextprotocol/skills"
        val METHODS = setOf(
            "skills/list", "skills/get", "resources/list", "resources/read", "resources/directory/read",
            "prompts/list", "prompts/get",
        )
    }

    /** What this adds to the server's `capabilities` in the `initialize` result. */
    fun capabilities(): JsonObject = buildJsonObject {
        putJsonObject("resources") {}
        if (prompts) putJsonObject("prompts") {}
        putJsonObject("extensions") { putJsonObject(EXTENSION) { put("directoryRead", true) } }
    }

    /** [existing] capabilities with [capabilities] merged in; keys the app already set win. */
    fun withCapabilities(existing: JsonObject): JsonObject = merge(capabilities(), existing)

    /** One paragraph for the server's `instructions`, so agents that read only instructions still find the skills. */
    fun instructions(): String = if (skills.isEmpty()) "" else buildString {
        append("Skills: before a task one of them covers, read its SKILL.md with resources/read and follow it")
        if (prompts) append(" (each is also a prompt of the same name)")
        append(".")
        for (s in skills) append("\n- ").append(s.uri).append(": ").append(s.description.trim().replace('\n', ' '))
    }

    fun handles(method: String): Boolean =
        method in METHODS && (prompts || !method.startsWith("prompts/"))

    /** The `result` of one request; throws [McpError] for a request the client got wrong. */
    fun answer(method: String, params: JsonObject = JsonObject(emptyMap())): JsonObject = when (method) {
        "skills/list" -> listSkills(params)
        "skills/get" -> {
            val uri = uriParam(params)
            val skill = skills.firstOrNull { it.uri == uri } ?: throw McpError(McpError.INVALID_PARAMS, "Unknown skill: $uri")
            complete(cache = true) { put("skill", entry(skill)) }
        }
        "resources/list" -> complete(cache = true) { putJsonArray("resources") { resourceEntries().forEach { add(it) } } }
        "resources/read" -> {
            val uri = uriParam(params)
            read(uri) ?: throw McpError(McpError.INVALID_PARAMS, "Unknown resource: $uri")
        }
        "resources/directory/read" -> readDirectory(uriParam(params))
        "prompts/list" -> if (prompts) complete(cache = true) { putJsonArray("prompts") { promptEntries().forEach { add(it) } } } else unknown(method)
        "prompts/get" -> if (prompts) getPrompt(params) else unknown(method)
        else -> unknown(method)
    }

    /**
     * A whole JSON-RPC response for [request] when this serves its method, else null (the app answers it).
     * Lets a hand-written endpoint add skills with one line before its own `when`.
     */
    fun respond(request: JsonObject): JsonObject? {
        val method = (request["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (!handles(method)) return null
        val id = request["id"]?.takeIf { it !is JsonNull } ?: return null
        val params = request["params"] as? JsonObject ?: JsonObject(emptyMap())
        return buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            try {
                put("result", answer(method, params))
            } catch (e: McpError) {
                putJsonObject("error") { put("code", e.code); put("message", e.message ?: "") }
            }
        }
    }

    /** The skill files as `resources/list` entries, for an app that serves its own resources too and merges them. */
    fun resourceEntries(): List<JsonObject> = skills.flatMap { s ->
        s.files.map { f ->
            buildJsonObject {
                put("uri", s.uriOf(f))
                put("name", if (f.path == "SKILL.md") s.name else "${s.name}/${f.path}")
                if (f.path == "SKILL.md") put("description", s.description)
                put("mimeType", f.mimeType)
                put("size", f.size)
            }
        }
    }

    /** The skills as `prompts/list` entries. */
    fun promptEntries(): List<JsonObject> = promptNames.map { (name, s) ->
        buildJsonObject {
            put("name", name)
            put("description", s.description)
            putJsonArray("arguments") {}
        }
    }

    /** The `resources/read` result for [uri], or null when no skill has that file. */
    @OptIn(ExperimentalEncodingApi::class)
    fun read(uri: String): JsonObject? {
        val (_, file) = byUri[uri] ?: return null
        return complete(cache = true) {
            putJsonArray("contents") {
                add(buildJsonObject {
                    put("uri", uri)
                    put("mimeType", file.mimeType)
                    if (file.isText) put("text", file.bytes.decodeToString()) else put("blob", Base64.encode(file.bytes))
                })
            }
        }
    }

    private fun listSkills(params: JsonObject): JsonObject {
        val cursor = (params["cursor"] as? JsonPrimitive)?.contentOrNull
        val start = when (cursor) {
            null -> 0
            else -> cursor.toIntOrNull()?.takeIf { it in 0..skills.size } ?: throw McpError(McpError.INVALID_PARAMS, "Invalid cursor")
        }
        val page = skills.subList(start, minOf(skills.size, start + pageSize))
        val next = start + page.size
        return complete(cache = true) {
            putJsonArray("skills") { page.forEach { add(entry(it)) } }
            if (next < skills.size) put("nextCursor", next.toString())
        }
    }

    private fun readDirectory(uri: String): JsonObject {
        val dir = uri.removeSuffix("/")
        val skill = skills.firstOrNull { dir == it.baseUri || dir.startsWith(it.baseUri + "/") }
            ?: throw McpError(McpError.INVALID_PARAMS, "Unknown directory: $uri")
        val inside = dir.removePrefix(skill.baseUri).removePrefix("/")
        val prefix = if (inside.isEmpty()) "" else "$inside/"
        val children = LinkedHashMap<String, JsonObject>()
        for (f in skill.files) {
            if (!f.path.startsWith(prefix)) continue
            val rest = f.path.removePrefix(prefix)
            val child = rest.substringBefore('/')
            if ('/' in rest) {
                children.getOrPut(child) {
                    buildJsonObject { put("uri", "$dir/$child"); put("name", child); put("mimeType", "inode/directory") }
                }
            } else {
                children[child] = buildJsonObject { put("uri", "$dir/$child"); put("name", child); put("mimeType", f.mimeType) }
            }
        }
        if (children.isEmpty()) throw McpError(McpError.INVALID_PARAMS, "Unknown directory: $uri")
        return complete { putJsonArray("resources") { children.keys.sorted().forEach { add(children.getValue(it)) } } }
    }

    private fun getPrompt(params: JsonObject): JsonObject {
        val name = (params["name"] as? JsonPrimitive)?.contentOrNull ?: throw McpError(McpError.INVALID_PARAMS, "\"name\" is missing")
        val skill = promptNames[name] ?: throw McpError(McpError.INVALID_PARAMS, "Unknown prompt: $name")
        val text = buildString {
            append(skill.body.trimEnd())
            val others = skill.files.filter { it.path != "SKILL.md" }
            if (others.isNotEmpty()) {
                append("\n\nThis skill's files (read them with resources/read when the steps above need them):")
                for (f in others) append("\n- ").append(skill.uriOf(f))
            }
        }
        return buildJsonObject {
            put("description", skill.description)
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "user")
                    putJsonObject("content") { put("type", "text"); put("text", text) }
                })
            }
        }
    }

    private fun entry(skill: Skill): JsonObject = buildJsonObject {
        put("uri", skill.uri)
        put("frontmatter", skill.frontmatter)
        putJsonArray("resources") {
            for (f in skill.files) add(buildJsonObject {
                put("uri", skill.uriOf(f))
                put("digest", f.digest)
                put("size", f.size)
            })
        }
    }

    private fun uriParam(params: JsonObject): String =
        (params["uri"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw McpError(McpError.INVALID_PARAMS, "\"uri\" is missing")

    private fun unknown(method: String): Nothing = throw McpError(-32601, "Method not found: $method")

    /** A result with the fields protocol revision 2026-07-28 adds; older clients ignore them. */
    private inline fun complete(cache: Boolean = false, crossinline body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        buildJsonObject {
            put("resultType", "complete")
            body()
            if (cache) { put("ttlMs", ttlMs); put("cacheScope", "public") }
        }

    private fun merge(base: JsonObject, over: JsonObject): JsonObject {
        val out = LinkedHashMap<String, JsonElement>(base)
        for ((k, v) in over) {
            val b = out[k]
            out[k] = if (b is JsonObject && v is JsonObject) merge(b, v) else v
        }
        return JsonObject(out)
    }
}
