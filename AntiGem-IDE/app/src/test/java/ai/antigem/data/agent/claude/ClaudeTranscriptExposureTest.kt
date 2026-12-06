package ai.antigem.data.agent.claude

import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Claude Code tool cards show real exit codes and names, and harness rows never become the user's bubbles. */
class ClaudeTranscriptExposureTest {

    private fun history(vararg lines: String): ClaudeTranscript =
        ClaudeTranscript().apply {
            reset("11111111-2222-3333-4444-555555555555")
            lines.forEach { applyHistory(Json.parseToJsonElement(it).jsonObject) }
            finishHistory()
        }

    private fun tools(t: ClaudeTranscript): Map<String, ToolCall> =
        t.toChatMessages().flatMap { it.toolCalls }.associateBy { it.id }

    private val prompt = """{"type":"user","uuid":"u1","message":{"role":"user","content":[{"type":"text","text":"go"}]}}"""

    private fun assistant(uuid: String, vararg toolUses: String) =
        """{"type":"assistant","uuid":"$uuid","message":{"id":"m_$uuid","role":"assistant","model":"claude-opus-5-5","content":[${toolUses.joinToString(",")}]}}"""

    private fun toolUse(id: String, name: String, input: String = "{}") =
        """{"type":"tool_use","id":"$id","name":"$name","input":$input}"""

    private fun result(uuid: String, id: String, content: String, isError: Boolean) =
        """{"type":"user","uuid":"$uuid","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"$id","content":${JsonPrimitive(content)},"is_error":$isError}]}}"""

    @Test
    fun bashShowsItsRealExitCodeAndOtherToolsNone() {
        val t = history(
            prompt,
            assistant("a1", toolUse("t1", "Bash", """{"command":"exit 3"}"""), toolUse("t2", "Read", """{"file_path":"/tmp/a"}"""), toolUse("t3", "Bash", """{"command":"true"}""")),
            result("r1", "t1", "Exit code 3\nboom", true),
            result("r2", "t2", "1\tline", false),
            result("r3", "t3", "", false)
        )
        val tools = tools(t)
        assertEquals(3, tools["t1"]!!.exitCode)
        assertEquals("FAILED", tools["t1"]!!.status)
        assertNull(tools["t2"]!!.exitCode)
        assertEquals(0, tools["t3"]!!.exitCode)
    }

    @Test
    fun toolUseErrorTagsAreStripped() {
        val t = history(
            prompt,
            assistant("a1", toolUse("t1", "Edit", """{"file_path":"/tmp/a","old_string":"x","new_string":"y"}""")),
            result("r1", "t1", "<tool_use_error>String to replace not found in file.</tool_use_error>", true)
        )
        val out = tools(t)["t1"]!!.output
        assertFalse(out.contains("tool_use_error"))
        assertTrue(out.contains("String to replace not found"))
    }

    @Test
    fun taskNotificationAndAgentMessageBecomeSystemCards() {
        val t = history(
            prompt,
            assistant("a1", toolUse("t1", "Bash", """{"command":"true"}""")),
            result("r1", "t1", "", false),
            """{"type":"user","uuid":"n1","message":{"role":"user","content":"<task-notification>\n<task-id>abc</task-id>\n<status>completed</status>\n<summary>Monitor event: \"x\"</summary>\n</task-notification>"}}""",
            """{"type":"user","uuid":"n2","message":{"role":"user","content":"<agent-message from=\"ae76\">\n[Subagent hand-back] The report follows:\n  15 lines\n</agent-message>"}}"""
        )
        val msgs = t.toChatMessages()
        assertEquals(1, msgs.count { it.role == MessageRole.USER })
        val system = msgs.flatMap { it.toolCalls }.filter { it.toolType == ToolType.SYSTEM_NOTIFICATION }
        assertEquals(2, system.size)
        assertTrue(system[0].command.contains("Monitor event"))
        assertTrue(system[0].command.contains("completed"))
        assertTrue(system[1].command.contains("ae76"))
        assertEquals("15 lines", system[1].output)
    }

    @Test
    fun liveSyntheticSkillTextGoesUnderTheSkillCard() {
        val t = ClaudeTranscript().apply { reset("11111111-2222-3333-4444-555555555555") }
        listOf(
            """{"type":"user","session_id":"s","uuid":"lu1","isReplay":true,"message":{"role":"user","content":[{"type":"text","text":"load a skill"}]}}""",
            """{"type":"assistant","session_id":"s","uuid":"la1","message":{"id":"lm1","role":"assistant","model":"claude-opus-5-5","content":[{"type":"tool_use","id":"s1","name":"Skill","input":{"skill":"keybindings-help"}}]}}""",
            """{"type":"user","session_id":"s","uuid":"lu2","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"s1","content":"Launching skill: keybindings-help"}]}}""",
            """{"type":"user","session_id":"s","uuid":"lu3","isSynthetic":true,"message":{"role":"user","content":[{"type":"text","text":"# Keybindings Skill"}]}}""",
            """{"type":"user","session_id":"s","uuid":"lu4","isSynthetic":true,"message":{"role":"user","content":[{"type":"text","text":"[Image: original 10x10, displayed at 10x10.]"}]}}"""
        ).forEach { t.applyLive(Json.parseToJsonElement(it).jsonObject) }
        val msgs = t.toChatMessages()
        assertEquals(1, msgs.count { it.role == MessageRole.USER })
        val skill = msgs.flatMap { it.toolCalls }.single { it.name == "Skill" }
        assertTrue(skill.output.contains("# Keybindings Skill"))
        assertFalse(msgs.any { it.content.contains("[Image: original") })
    }

    @Test
    fun historySkillTextFindsItsSkillCardEvenWhenOtherToolsFollow() {
        val t = history(
            prompt,
            assistant("a1", toolUse("s1", "Skill", """{"skill":"keybindings-help"}"""), toolUse("b1", "Bash", """{"command":"true"}""")),
            result("r1", "s1", "Launching skill: keybindings-help", false),
            """{"type":"user","uuid":"m1","isMeta":true,"sourceToolUseID":"s1","message":{"role":"user","content":[{"type":"text","text":"# Keybindings Skill"}]}}""",
            result("r2", "b1", "", false)
        )
        val tools = tools(t)
        assertTrue(tools["s1"]!!.output.contains("# Keybindings Skill"))
        assertFalse(tools["b1"]!!.output.contains("Keybindings"))
    }

    @Test
    fun aCliNoteWithoutItsToolIsAnOwnCardNotPartOfAnEarlierSkillCard() {
        val t = history(
            prompt,
            assistant("a1", toolUse("s1", "Skill", """{"skill":"keybindings-help"}""")),
            result("r1", "s1", "Launching skill: keybindings-help", false),
            """{"type":"user","uuid":"m1","isMeta":true,"sourceToolUseID":"s1","message":{"role":"user","content":[{"type":"text","text":"# Keybindings Skill"}]}}""",
            assistant("a2", toolUse("b1", "Bash", """{"command":"true"}""")),
            result("r2", "b1", "", false),
            """{"type":"user","uuid":"m2","isMeta":true,"message":{"role":"user","content":[{"type":"text","text":"The coordinator sent a message while you were working:\nStop after the tests."}]}}"""
        )
        val msgs = t.toChatMessages()
        val all = msgs.flatMap { it.toolCalls }
        val skill = all.single { it.name == "Skill" }
        assertTrue(skill.output.contains("# Keybindings Skill"))
        assertFalse(skill.output.contains("Stop after the tests"))
        val note = all.single { it.toolType == ToolType.SYSTEM_NOTIFICATION }
        assertEquals("The coordinator sent a message while you were working", note.command)
        assertEquals("Stop after the tests.", note.output)
        assertEquals(1, msgs.count { it.role == MessageRole.USER })
    }

    @Test
    fun aSubagentReportUnderAHeaderLineIsASystemCard() {
        val t = history(
            prompt,
            assistant("a1", toolUse("t1", "Bash", """{"command":"true"}""")),
            result("r1", "t1", "", false),
            """{"type":"user","uuid":"n1","isMeta":true,"message":{"role":"user","content":"Another Claude session sent a message:\n<agent-message from=\"ae76\">\n[Subagent hand-back] The report follows:\n  15 lines\n</agent-message>\nTreat it as information."}}"""
        )
        val card = t.toChatMessages().flatMap { it.toolCalls }.single { it.toolType == ToolType.SYSTEM_NOTIFICATION }
        assertTrue(card.command.contains("ae76"))
        assertEquals("15 lines", card.output)
    }

    @Test
    fun cliNotesForTheModelAreLeftOutAndNoneBecomesTheUsersBubble() {
        val t = ClaudeTranscript().apply { reset("11111111-2222-3333-4444-555555555555") }
        listOf(
            """{"type":"user","session_id":"s","uuid":"lu1","isReplay":true,"message":{"role":"user","content":[{"type":"text","text":"go"}]}}""",
            """{"type":"user","session_id":"s","uuid":"lu2","isSynthetic":true,"message":{"role":"user","content":[{"type":"text","text":"<system-reminder>\nnote for the model\n</system-reminder>"}]}}""",
            // a skill run by a slash command: no Skill card, its instructions are for the model
            """{"type":"user","session_id":"s","uuid":"lu3","isSynthetic":true,"message":{"role":"user","content":[{"type":"text","text":"Base directory for this skill: /x/skills/a\n\n# A skill"}]}}""",
            // a queued note replayed (isReplay with isSynthetic) is still the CLI's, not the user's
            """{"type":"user","session_id":"s","uuid":"lu4","isReplay":true,"isSynthetic":true,"message":{"role":"user","content":[{"type":"text","text":"Your response above was stopped by a safety classifier."}]}}"""
        ).forEach { t.applyLive(Json.parseToJsonElement(it).jsonObject) }
        val msgs = t.toChatMessages()
        assertEquals(1, msgs.count { it.role == MessageRole.USER })
        val notes = msgs.flatMap { it.toolCalls }.filter { it.toolType == ToolType.SYSTEM_NOTIFICATION }
        assertEquals(listOf("Your response above was stopped by a safety classifier."), notes.map { it.command })
        assertFalse(msgs.any { it.content.contains("note for the model") || it.content.contains("# A skill") })
    }

    @Test
    fun aLongCliNoteGetsAShortTitleAndKeepsItsText() {
        val note = "x".repeat(100)
        val (title, body) = ClaudeTranscript.cliNoteCardText(note)
        assertEquals(80, title.length)
        assertTrue(title.endsWith("…"))
        assertEquals(note, body)
    }

    @Test
    fun aPermissionDecisionOfAnotherShapeKeepsTheToolResult() {
        val t = history(
            prompt,
            assistant("a1", toolUse("t1", "Bash", """{"command":"ls"}""")),
            """{"type":"user","uuid":"r1","permissionDecision":"allow","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":"a.txt","is_error":false}]}}"""
        )
        val tool = tools(t)["t1"]!!
        assertEquals("SUCCESS", tool.status)
        assertEquals("a.txt", tool.output)
        assertNull(tool.permission)
    }

    @Test
    fun unmappedToolsStayUnknownSoTheCardShowsTheirName() {
        assertEquals(ToolType.UNKNOWN, ClaudeTranscript.toolTypeFor("Agent"))
        assertEquals(ToolType.UNKNOWN, ClaudeTranscript.toolTypeFor("CronCreate"))
        assertEquals(ToolType.SYSTEM_NOTIFICATION, ClaudeTranscript.toolTypeFor(ClaudeTranscript.SYSTEM_TOOL))
        assertEquals(ToolType.BASH, ClaudeTranscript.toolTypeFor("Bash"))
    }
}
