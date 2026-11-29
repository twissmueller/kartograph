package com.ramuslabs.kartograph.mcpskills

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class McpSkillsTest {

    private val planEpisode = Skill.ofText(
        "frame/plan-episode",
        "SKILL.md" to """
            |---
            |name: plan-episode
            |description: >
            |  Plan a YouTube episode in Frame:
            |  scenes, shooting and release dates.
            |license: MIT
            |metadata:
            |  author: Ramus Labs
            |  version: 2
            |---
            |
            |# Plan an episode
            |
            |Read `references/calendar.md`, then call get_calendar.
            |""".trimMargin(),
        "references/calendar.md" to "Shoot on weekends.\n",
        "scripts/check.sh" to "echo ok\n",
    )
    private val packTrip = Skill.ofText(
        "frame/pack-trip",
        "SKILL.md" to "---\nname: pack-trip\ndescription: 'Pack for a trip, it''s quick.'\n---\nPack.\n",
    )
    private val skills = McpSkills(listOf(planEpisode, packTrip))

    @Test fun sha256MatchesKnownVectors() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", Sha256.hex(ByteArray(0)))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Sha256.hex("abc".encodeToByteArray()))
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            Sha256.hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()),
        )
        // Two blocks of padding: 56 to 63 bytes.
        assertEquals("11ee391211c6256460b6ed375957fadd8061cafbb31daf967db875aebd5aaad4", Sha256.hex(ByteArray(64) { 'a'.code.toByte() }.copyOf(60)))
    }

    @Test fun frontmatterBecomesTheJsonAHostParses() {
        val fm = planEpisode.frontmatter
        assertEquals("plan-episode", fm.getValue("name").jsonPrimitive.content)
        assertEquals("Plan a YouTube episode in Frame: scenes, shooting and release dates.\n", fm.getValue("description").jsonPrimitive.content)
        assertEquals(JsonPrimitive("Ramus Labs"), fm.getValue("metadata").jsonObject["author"])
        assertEquals(JsonPrimitive(2L), fm.getValue("metadata").jsonObject["version"])
        assertEquals("Pack for a trip, it's quick.", packTrip.description)
        assertTrue(planEpisode.body.startsWith("# Plan an episode"))
    }

    @Test fun capabilitiesDeclareTheExtension() {
        val caps = skills.withCapabilities(buildJsonObject { put("tools", buildJsonObject { put("listChanged", false) }) })
        assertEquals(JsonPrimitive(true), caps.getValue("extensions").jsonObject.getValue(McpSkills.EXTENSION).jsonObject["directoryRead"])
        assertTrue("resources" in caps && "prompts" in caps && "tools" in caps)
        assertTrue("prompts" !in McpSkills(listOf(planEpisode), prompts = false).capabilities())
    }

    @Test fun listCarriesEveryFileWithDigestAndSize() {
        val result = skills.answer("skills/list")
        assertEquals("complete", result.getValue("resultType").jsonPrimitive.content)
        assertEquals(300_000, result.getValue("ttlMs").jsonPrimitive.int)
        val entry = result.getValue("skills").jsonArray.first().jsonObject
        assertEquals("skill://frame/plan-episode/SKILL.md", entry.getValue("uri").jsonPrimitive.content)
        val files = entry.getValue("resources").jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("skill://frame/plan-episode/SKILL.md", "skill://frame/plan-episode/references/calendar.md", "skill://frame/plan-episode/scripts/check.sh"),
            files.map { it.getValue("uri").jsonPrimitive.content },
        )
        val calendar = files[1]
        assertEquals("sha256:" + Sha256.hex("Shoot on weekends.\n".encodeToByteArray()), calendar.getValue("digest").jsonPrimitive.content)
        assertEquals(19, calendar.getValue("size").jsonPrimitive.int)
    }

    @Test fun listPagesWithACursor() {
        val paged = McpSkills(listOf(planEpisode, packTrip), pageSize = 1)
        val first = paged.answer("skills/list")
        assertEquals(1, first.getValue("skills").jsonArray.size)
        val second = paged.answer("skills/list", buildJsonObject { put("cursor", first.getValue("nextCursor").jsonPrimitive.content) })
        assertEquals("skill://frame/pack-trip/SKILL.md", second.getValue("skills").jsonArray.single().jsonObject.getValue("uri").jsonPrimitive.content)
        assertTrue("nextCursor" !in second)
        assertEquals(-32602, assertFailsWith<McpError> { paged.answer("skills/list", buildJsonObject { put("cursor", "x") }) }.code)
    }

    @Test fun getAnswersAKnownSkillAndRejectsAnUnknownOne() {
        val got = skills.answer("skills/get", uri("skill://frame/pack-trip/SKILL.md"))
        assertEquals("pack-trip", got.getValue("skill").jsonObject.getValue("frontmatter").jsonObject.getValue("name").jsonPrimitive.content)
        assertEquals(-32602, assertFailsWith<McpError> { skills.answer("skills/get", uri("skill://frame/nope/SKILL.md")) }.code)
    }

    @Test fun readReturnsTheExactBytesTheDigestCovers() {
        val content = skills.answer("resources/read", uri("skill://frame/plan-episode/references/calendar.md"))
            .getValue("contents").jsonArray.single().jsonObject
        assertEquals("Shoot on weekends.\n", content.getValue("text").jsonPrimitive.content)
        assertEquals("text/markdown", content.getValue("mimeType").jsonPrimitive.content)
        assertEquals(-32602, assertFailsWith<McpError> { skills.answer("resources/read", uri("skill://frame/plan-episode/x.md")) }.code)
    }

    @Test fun binaryFilesGoOutAsBlob() {
        val png = Skill.of("a/icon", listOf(SkillFile.text("SKILL.md", "---\nname: icon\ndescription: d\n---\n"), SkillFile("logo.png", byteArrayOf(1, 2, 3))))
        val content = McpSkills(listOf(png)).answer("resources/read", uri("skill://a/icon/logo.png")).getValue("contents").jsonArray.single().jsonObject
        assertEquals("AQID", content.getValue("blob").jsonPrimitive.content)
    }

    @Test fun directoryReadListsDirectChildren() {
        val root = skills.answer("resources/directory/read", uri("skill://frame/plan-episode")).getValue("resources").jsonArray.map { it.jsonObject }
        assertEquals(listOf("SKILL.md", "references", "scripts"), root.map { it.getValue("name").jsonPrimitive.content })
        assertEquals("inode/directory", root[1].getValue("mimeType").jsonPrimitive.content)
        val refs = skills.answer("resources/directory/read", uri("skill://frame/plan-episode/references")).getValue("resources").jsonArray
        assertEquals("skill://frame/plan-episode/references/calendar.md", refs.single().jsonObject.getValue("uri").jsonPrimitive.content)
        assertFailsWith<McpError> { skills.answer("resources/directory/read", uri("skill://frame/plan-episode/none")) }
    }

    @Test fun everySkillIsAlsoAPromptAndAnInstructionLine() {
        val names = skills.answer("prompts/list").getValue("prompts").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
        assertEquals(listOf("plan-episode", "pack-trip"), names)
        val text = skills.answer("prompts/get", buildJsonObject { put("name", "plan-episode") })
            .getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonObject.getValue("text").jsonPrimitive.content
        assertTrue(text.startsWith("# Plan an episode") && "skill://frame/plan-episode/references/calendar.md" in text)
        assertTrue("skill://frame/pack-trip/SKILL.md: Pack for a trip" in skills.instructions())
        assertTrue(!McpSkills(listOf(planEpisode), prompts = false).handles("prompts/list"))
    }

    @Test fun resourcesListShowsTheSkillFiles() {
        val list = skills.answer("resources/list").getValue("resources").jsonArray
        assertEquals(4, list.size)
        assertEquals("plan-episode", list.first().jsonObject.getValue("name").jsonPrimitive.content)
    }

    @Test fun respondWrapsAJsonRpcRequestAndLeavesOtherMethodsToTheApp() {
        val request = Json.parseToJsonElement("""{"jsonrpc":"2.0","id":7,"method":"skills/get","params":{"uri":"skill://frame/x/SKILL.md"}}""").jsonObject
        val response = skills.respond(request)!!
        assertEquals(JsonPrimitive(7), response["id"])
        assertEquals(-32602, response.getValue("error").jsonObject.getValue("code").jsonPrimitive.int)
        assertNull(skills.respond(Json.parseToJsonElement("""{"jsonrpc":"2.0","id":8,"method":"tools/list"}""").jsonObject))
        assertNull(skills.respond(Json.parseToJsonElement("""{"jsonrpc":"2.0","method":"skills/list"}""").jsonObject))
    }

    @Test fun brokenSkillsFailWhenTheAppBuildsThem() {
        fun md(fm: String) = "SKILL.md" to "---\n$fm\n---\nbody\n"
        assertFailsWith<IllegalArgumentException> { Skill.ofText("a/b", "README.md" to "x") }
        assertFailsWith<IllegalArgumentException> { Skill.ofText("a/b", "SKILL.md" to "no frontmatter") }
        assertFailsWith<IllegalArgumentException> { Skill.ofText("a/b", md("name: c\ndescription: d")) }
        assertFailsWith<IllegalArgumentException> { Skill.ofText("a/Bad", md("name: Bad\ndescription: d")) }
        assertFailsWith<IllegalArgumentException> { Skill.ofText("a/b--c", md("name: b--c\ndescription: d")) }
        assertFailsWith<IllegalArgumentException> { Skill.ofText("a/b", md("name: b")) }
        assertFailsWith<IllegalArgumentException> { Skill.ofText("a/b", md("name: b\ndescription: d"), "../x" to "y") }
        assertFailsWith<IllegalArgumentException> { Skill.ofText("a/../b", md("name: b\ndescription: d")) }
        assertFailsWith<IllegalArgumentException> { McpSkills(listOf(packTrip, packTrip)) }
    }

    @Test fun sameNameOnTwoPathsGetsDistinctPromptNames() {
        val a = Skill.ofText("frame/review", "SKILL.md" to "---\nname: review\ndescription: a\n---\n")
        val b = Skill.ofText("bento/review", "SKILL.md" to "---\nname: review\ndescription: b\n---\n")
        val names = McpSkills(listOf(a, b)).promptEntries().map { it.getValue("name").jsonPrimitive.content }
        assertEquals(listOf("frame-review", "bento-review"), names)
    }

    @Test fun nullAndBooleansInFrontmatter() {
        val s = Skill.ofText("x/y", "SKILL.md" to "---\nname: y\ndescription: \"Say \\\"hi\\\"\"\nexperimental: true\nowner:\n---\n")
        assertEquals("Say \"hi\"", s.description)
        assertEquals(JsonPrimitive(true), s.frontmatter["experimental"])
        assertEquals(JsonNull, s.frontmatter["owner"])
        assertNull(s.frontmatter["missing"])
    }

    private fun uri(u: String): JsonObject = buildJsonObject { put("uri", u) }
}
