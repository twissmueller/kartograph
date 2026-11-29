package com.ramuslabs.kartograph.mcpskills

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** One file of a skill: its path inside the skill directory (`SKILL.md`, `references/checklist.md`) and its bytes. */
class SkillFile(val path: String, val bytes: ByteArray) {
    val size: Int get() = bytes.size

    /** `sha256:` and the lowercase hex SHA-256 of the raw bytes, as the skills extension requires. */
    val digest: String = "sha256:" + Sha256.hex(bytes)

    val mimeType: String = mimeTypeOf(path)

    /** Text files go out as `text`, everything else as a base64 `blob`. */
    val isText: Boolean = mimeType.startsWith("text/") || mimeType == "application/json" ||
        mimeType == "application/x-sh" || mimeType == "application/yaml"

    companion object {
        fun text(path: String, content: String) = SkillFile(path, content.encodeToByteArray())

        fun mimeTypeOf(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
            "md", "markdown" -> "text/markdown"
            "txt" -> "text/plain"
            "csv" -> "text/csv"
            "html", "htm" -> "text/html"
            "json" -> "application/json"
            "yaml", "yml" -> "application/yaml"
            "sh" -> "application/x-sh"
            "py" -> "text/x-python"
            "js", "mjs" -> "text/javascript"
            "kt", "kts" -> "text/x-kotlin"
            "swift" -> "text/x-swift"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "svg" -> "image/svg+xml"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
    }
}

/**
 * A skill as the MCP skills extension (`io.modelcontextprotocol/skills`) serves it: a directory with a `SKILL.md`
 * and optional supporting files, addressed as `skill://<path>/<file>`.
 *
 * [path] is the skill path, one or more segments; the first names the server (the app), the last must equal the
 * skill's `name`: `frame/plan-episode` is served as `skill://frame/plan-episode/SKILL.md`.
 * Everything a client would reject is rejected here, when the app builds its skills, so a broken skill fails a test
 * instead of failing silently in someone's agent.
 */
class Skill private constructor(val path: String, val files: List<SkillFile>, val frontmatter: JsonObject, val body: String) {

    val name: String get() = frontmatter.getValue("name").jsonPrimitive.content
    val description: String get() = frontmatter.getValue("description").jsonPrimitive.content

    /** `skill://<path>`, the directory URI (no trailing slash). */
    val baseUri: String get() = "skill://$path"
    val uri: String get() = "$baseUri/SKILL.md"

    fun uriOf(file: SkillFile) = "$baseUri/${file.path}"

    companion object {
        const val MAX_FILES = 512
        const val MAX_BYTES = 16 * 1024 * 1024
        private val NAME = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")
        private val SEGMENT = Regex("^[A-Za-z0-9._~-]+$")

        fun of(path: String, files: List<SkillFile>): Skill {
            val segments = path.split('/')
            require(segments.all { it.isNotEmpty() && it != "." && it != ".." && SEGMENT.matches(it) }) {
                "Skill path \"$path\" must be one or more plain segments separated by /"
            }
            require(files.size <= MAX_FILES) { "Skill $path has ${files.size} files; at most $MAX_FILES are allowed" }
            val total = files.sumOf { it.size.toLong() }
            require(total <= MAX_BYTES) { "Skill $path has $total bytes; at most $MAX_BYTES are allowed" }
            val seen = HashSet<String>()
            for (f in files) {
                require(f.path.isNotEmpty() && !f.path.startsWith("/") && f.path.split('/').none { it.isEmpty() || it == "." || it == ".." }) {
                    "File \"${f.path}\" of skill $path must be a relative path inside the skill directory"
                }
                require(seen.add(f.path)) { "File \"${f.path}\" appears twice in skill $path" }
            }
            val skillMd = files.firstOrNull { it.path == "SKILL.md" } ?: throw IllegalArgumentException("Skill $path has no SKILL.md")
            val parsed = try {
                Frontmatter.split(skillMd.bytes.decodeToString())
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("Skill $path: ${e.message}", e)
            }
            val fm = parsed.fields
            val name = (fm["name"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?: throw IllegalArgumentException("Skill $path: frontmatter needs a name")
            require(name.length in 1..64 && NAME.matches(name)) {
                "Skill $path: name \"$name\" must be 1 to 64 lowercase letters, digits and single hyphens"
            }
            require(segments.last() == name) { "Skill $path: the last path segment must equal the name \"$name\"" }
            val description = (fm["description"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?: throw IllegalArgumentException("Skill $path: frontmatter needs a description")
            require(description.isNotBlank() && description.length <= 1024) { "Skill $path: description must be 1 to 1024 characters" }
            (fm["compatibility"] as? JsonPrimitive)?.contentOrNull?.let {
                require(it.length in 1..500) { "Skill $path: compatibility must be 1 to 500 characters" }
            }
            // SKILL.md first, then the rest in a stable order, so listings and digests never reorder between builds.
            val ordered = listOf(skillMd) + files.filter { it !== skillMd }.sortedBy { it.path }
            return Skill(path, ordered, fm, parsed.body)
        }

        /** A skill from text files: `Skill.ofText("frame/plan-episode", "SKILL.md" to "...")`. */
        fun ofText(path: String, vararg files: Pair<String, String>): Skill =
            of(path, files.map { (p, content) -> SkillFile.text(p, content) })
    }
}
