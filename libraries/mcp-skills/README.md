# mcp-skills

An app's MCP server ships its own skills: short, tested instructions for the jobs its tools do together
("plan an episode", "run an event storming"). The tools are the surface anyone can copy; the skills are the
worked-out way to use them, and they change with every app version.

The library serves a `skills/` directory over MCP in three ways at once, so every client finds them:

| Client knows | It gets |
|---|---|
| the skills extension `io.modelcontextprotocol/skills` (spec 2026-07-28) | `skills/list`, `skills/get`, `resources/directory/read`, files with `sha256` digests |
| resources | every skill file in `resources/list` and `resources/read` as `skill://<app>/<skill>/<file>` |
| prompts only, or only `instructions` | each skill as a prompt of the same name, and one line per skill in the server's instructions |

It is common Kotlin with no dependency but `kotlinx-serialization-json`, for every platform the apps build
(JVM, Android, iOS, macOS, wasm). It does not need the MCP Kotlin SDK: hand-written JSON-RPC endpoints (Bento,
Darwin, MIDI Aid) and the SDK's `Server` both use it.

## In an app

1. Write the skills in the app repository, one directory each: `skills/<skill-name>/SKILL.md` plus any
   supporting files (`references/…`, `scripts/…`). `SKILL.md` starts with YAML frontmatter with `name`
   (lowercase letters, digits, single hyphens; equal to the directory name) and `description` (what it does
   and when to use it, at most 1024 characters). Follow agentskills.io; the library rejects what clients reject.
2. Depend on `com.ramuslabs.kartograph:mcp-skills:1` (`repositories: [ mavenLocal ]`).
3. Get the skills into the app:
   - JVM (stdio servers, backends): `SkillDirectory.load(path, "<app>")`, or
   - every platform: embed them as Kotlin source and commit the result:
     `kartograph/libraries/mcp-skills/tools/embed-skills.py ../skills <app> <module>/src/<package path>/AppSkills.kt <package>`
     gives `val appSkills: List<Skill>`. Run it again after every skill change.
4. Wire it into the endpoint:

   ```kotlin
   val skills = McpSkills(appSkills)

   // initialize
   put("capabilities", skills.withCapabilities(buildJsonObject { putJsonObject("tools") { put("listChanged", false) } }))
   put("instructions", INSTRUCTIONS + "\n\n" + skills.instructions())

   // every request, before the app's own methods
   skills.respond(request)?.let { return it }
   ```

   With the Kotlin SDK, put `skills.capabilities()` into `ServerCapabilities(extensions = …)` and register
   `skills.answer(method, params)` for the methods in `McpSkills.METHODS`.
5. Test: one test that builds `McpSkills(appSkills)` (a broken skill fails it) and one that calls `skills/list`
   through the app's endpoint.

## Build and publish

From this directory: `./kotlin test` runs the tests; `./kotlin publish -m mcp-skills mavenLocal` publishes
version 1 for the app repositories. Bump `version` in `mcp-skills/module.yaml` for a change that breaks callers.

## What the spec says

- Extension overview: https://modelcontextprotocol.io/extensions/skills/overview
- Normative text: https://github.com/modelcontextprotocol/ext-skills (specification/stable/skills.mdx)
- SKILL.md format: https://agentskills.io/specification

Client support was thin in November 2026 (ChatGPT, fast-agent and the MCP Inspector partly; Claude not yet), which
is why the resource, prompt and instruction fallbacks exist.
