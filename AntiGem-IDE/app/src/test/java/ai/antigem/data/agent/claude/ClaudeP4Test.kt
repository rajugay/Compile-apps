package ai.antigem.data.agent.claude

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Claude Code: subagent results, WebSearch links, ToolSearch, per-call usage (real shapes from a live run). */
class ClaudeP4Test {

    @Test
    fun subagentResultKeepsTheReportAndOneUsageLine() {
        val text = "  This agent's report was delivered to you as a message from \"a58c\" (its SubagentHandback call). Read it there; it is not repeated here.\n  \n" +
            "  [Harness note, not part of the agent's report: WebFetch saved no files during this run.]\n" +
            "agentId: a58c (use SendMessage with to: 'a58c', summary: '<5-10 word recap>' to continue this agent)\n" +
            "<usage>subagent_tokens: 19690\ntool_uses: 4\nduration_ms: 13198</usage>"
        assertEquals("19.7k tokens · 4 tool uses · 13.2s", ClaudeTranscript.agentResultText(text, null))
        val structured = Json.parseToJsonElement("""{"agentId":"a58c","handbackReport":{"text":"- notes.py: 30"}}""").jsonObject
        assertEquals("- notes.py: 30\n\n19.7k tokens · 4 tool uses · 13.2s", ClaudeTranscript.agentResultText(text, structured))
        // a plain report stays as it is
        assertEquals("Found 5 files.", ClaudeTranscript.agentResultText("Found 5 files.", null))
    }

    @Test
    fun webSearchLinksAsAListWithoutTheReminder() {
        val text = "Web search results for query: \"python\"\n\nLinks: [{\"title\":\"Active Python releases\",\"url\":\"https://www.python.org/downloads/\"},{\"title\":\"dup\",\"url\":\"https://www.python.org/downloads/\"},{\"title\":\"Python 3.14.0\",\"url\":\"https://python.org/downloads/release/python-3140\"}]\n\n" +
            "The latest is 3.15.\n\n\nREMINDER: You MUST include the sources above in your response to the user using markdown hyperlinks."
        val out = ClaudeTranscript.webSearchText(text)
        assertTrue(out, out.contains("Links:\n• Active Python releases: https://www.python.org/downloads/\n• Python 3.14.0: https://python.org/downloads/release/python-3140"))
        assertFalse(out.contains("REMINDER"))
        assertFalse(out.contains("[{"))
        assertTrue(out.endsWith("The latest is 3.15."))
    }

    @Test
    fun fieldsOfAnotherShapeAreSkippedNotThrown() {
        val structured = Json.parseToJsonElement("""{"handbackReport":{"text":["not","a","string"]}}""").jsonObject
        assertEquals("Found 5 files.", ClaudeTranscript.agentResultText("Found 5 files.", structured))
        val links = "Links: [{\"title\":\"ok\",\"url\":\"https://a.example\"},{\"title\":{\"x\":1},\"url\":[\"b\"]}]"
        assertEquals("Links:\n• ok: https://a.example", ClaudeTranscript.webSearchText(links))
        val content = Json.parseToJsonElement("""[{"type":"text","text":{"x":1}},{"type":"tool_reference","tool_name":["x"]},{"type":"text","text":"kept"}]""")
        assertEquals("kept", ClaudeTranscript.contentText(content))
    }

    @Test
    fun toolSearchSaysWhatItLoaded() {
        val content = Json.parseToJsonElement("""[{"type":"tool_reference","tool_name":"WebSearch"}]""")
        assertEquals("Loaded: WebSearch", ClaudeTranscript.contentText(content))
    }

    @Test
    fun readsGetLineNumbersAndBackgroundResultsTheirCard() {
        val t = ClaudeTranscript()
        t.reset("11111111-2222-3333-4444-555555555555")
        listOf(
            """{"type":"user","uuid":"u1","message":{"role":"user","content":[{"type":"text","text":"go"}]}}""",
            """{"type":"assistant","uuid":"a1","message":{"id":"m1","role":"assistant","model":"claude-fable-5-2","content":[{"type":"tool_use","id":"rd","name":"Read","input":{"file_path":"/p/a.kt","offset":40,"limit":2}},{"type":"tool_use","id":"bg","name":"Bash","input":{"command":"sleep 20"}}]}}""",
            """{"type":"user","uuid":"r1","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"rd","content":"    40→val a = 1\n    41→val b = 2"}]},"toolUseResult":{"type":"text","file":{"filePath":"/p/a.kt","content":"val a = 1\nval b = 2\n","numLines":2,"startLine":40,"totalLines":90}}}""",
            """{"type":"user","uuid":"r2","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"bg","content":"Command running in background"}]}}""",
            """{"type":"user","uuid":"n1","message":{"role":"user","content":"<task-notification>\n<task-id>b1</task-id>\n<tool-use-id>bg</tool-use-id>\n<status>completed</status>\n<summary>Background command \"sleep\" completed (exit code 0)</summary>\n</task-notification>"}}"""
        ).forEach { t.applyHistory(Json.parseToJsonElement(it).jsonObject) }
        t.finishHistory()
        val tools = t.toChatMessages().flatMap { it.toolCalls }.associateBy { it.id }
        assertEquals("val a = 1\nval b = 2", tools["rd"]!!.output)
        assertEquals(40, tools["rd"]!!.firstLine)
        assertEquals("a.kt (lines 40-41)", tools["rd"]!!.command)
        assertTrue(tools["bg"]!!.output, tools["bg"]!!.output.endsWith("── Result when the task ended ──\nBackground command \"sleep\" completed (exit code 0)"))
    }
}
