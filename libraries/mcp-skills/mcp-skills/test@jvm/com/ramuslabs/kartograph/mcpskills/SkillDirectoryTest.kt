package com.ramuslabs.kartograph.mcpskills

import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

class SkillDirectoryTest {

    @Test fun everySubdirectoryWithASkillMdIsOneSkill() {
        val root = Files.createTempDirectory("skills")
        root.resolve("plan-episode/references").createDirectories()
        root.resolve("plan-episode/SKILL.md").writeText("---\nname: plan-episode\ndescription: Plan an episode.\n---\nSteps.\n")
        root.resolve("plan-episode/references/calendar.md").writeText("Weekends.\n")
        root.resolve("plan-episode/.DS_Store").writeBytes(byteArrayOf(0))
        root.resolve("notes").createDirectories()
        root.resolve("notes/todo.md").writeText("not a skill")

        val skills = SkillDirectory.load(root, "frame")

        assertEquals(listOf("frame/plan-episode"), skills.map { it.path })
        assertEquals(listOf("SKILL.md", "references/calendar.md"), skills.single().files.map { it.path })
    }
}
