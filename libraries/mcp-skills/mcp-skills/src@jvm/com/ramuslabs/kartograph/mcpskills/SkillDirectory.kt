package com.ramuslabs.kartograph.mcpskills

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readBytes

/**
 * Reads skills from a directory on disk (JVM: stdio servers, backends, tests): every subdirectory of [root] with a
 * `SKILL.md` is one skill, served under `<server>/<directory name>`. Hidden files and directories are skipped.
 * Apps on iOS and Android embed their skills instead (`tools/embed-skills.py`).
 */
object SkillDirectory {
    fun load(root: Path, server: String): List<Skill> {
        require(root.isDirectory()) { "Skills directory $root does not exist" }
        return Files.list(root).use { dirs ->
            dirs.filter { it.isDirectory() && !it.name.startsWith(".") && it.resolve("SKILL.md").isRegularFile() }
                .sorted()
                .map { dir -> Skill.of("$server/${dir.name}", files(dir)) }
                .toList()
        }
    }

    private fun files(dir: Path): List<SkillFile> = Files.walk(dir).use { paths ->
        paths.filter { it.isRegularFile() && dir.relativize(it).none { part -> part.name.startsWith(".") } }
            .sorted()
            .map { SkillFile(dir.relativize(it).joinToString("/") { part -> part.name }, it.readBytes()) }
            .toList()
    }
}
