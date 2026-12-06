package ai.antigem.data.agent.claude

import ai.antigem.domain.model.MessageRole
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Claude Code: subagent links, permission lines, durations from timestamps, turn details, one footer per reply. */
class ClaudeP3Test {

    private fun history(vararg lines: String) = ClaudeTranscript().apply {
        reset("11111111-2222-3333-4444-555555555555")
        lines.forEach { applyHistory(Json.parseToJsonElement(it).jsonObject) }
        finishHistory()
    }.toChatMessages()

    @Test
    fun subagentPermissionDurationAndTurnDetails() {
        val msgs = history(
            """{"type":"user","uuid":"u1","timestamp":"2026-11-30T12:00:00.000Z","permissionMode":"acceptEdits","message":{"role":"user","content":[{"type":"text","text":"go"}]}}""",
            """{"type":"assistant","uuid":"a1","timestamp":"2026-11-30T12:00:01.000Z","requestId":"req_1","message":{"id":"m1","role":"assistant","model":"claude-opus-5-5","stop_reason":"tool_use","content":[{"type":"tool_use","id":"ag1","name":"Agent","input":{"description":"Explore"}},{"type":"tool_use","id":"ts1","name":"ToolSearch","input":{"query":"select:WebSearch"}}],"usage":{"input_tokens":10,"output_tokens":5}}}""",
            """{"type":"user","uuid":"r1","timestamp":"2026-11-30T12:00:13.000Z","permissionDecision":{"decision":"accept","source":"config","reasonType":"classifier"},"message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"ag1","content":"Found 5 files."}]},"toolUseResult":{"agentId":"ae76","status":"completed"}}""",
            """{"type":"user","uuid":"r2","timestamp":"2026-11-30T12:00:02.000Z","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"ts1","content":"Loaded"}]}}""",
            """{"type":"assistant","uuid":"a2","timestamp":"2026-11-30T12:00:20.000Z","requestId":"req_2","message":{"id":"m2","role":"assistant","model":"claude-opus-5-5","stop_reason":"end_turn","content":[{"type":"text","text":"done"}],"usage":{"input_tokens":20,"output_tokens":9}}}"""
        )
        val reply = msgs.single { it.role == MessageRole.ASSISTANT }
        val tools = reply.toolCalls.associateBy { it.id }
        assertEquals("agent-ae76", tools["ag1"]!!.linkedConversationId)
        assertEquals(12_000L, tools["ag1"]!!.durationMs)
        assertEquals("Allowed by the auto-mode check", tools["ag1"]!!.permission)
        // ToolSearch is no longer hidden
        assertNotNull(tools["ts1"])
        assertNull(tools["ts1"]!!.linkedConversationId)
        val usage = reply.tokenUsage!!
        assertEquals(19_000L, usage.durationMs)
        assertEquals("end_turn", usage.stopReason)
        assertEquals(listOf("req_1", "req_2"), usage.requestIds)
        assertEquals("acceptEdits", usage.permissionMode)
    }

    @Test
    fun aReplyTheCliStartsAfterItsResultContinuesTheTurn() {
        val t = ClaudeTranscript().apply { reset("11111111-2222-3333-4444-555555555555") }
        listOf(
            """{"type":"user","session_id":"s","uuid":"lu1","isReplay":true,"message":{"role":"user","content":[{"type":"text","text":"start"}]}}""",
            """{"type":"assistant","session_id":"s","uuid":"la1","message":{"id":"lm1","role":"assistant","model":"claude-opus-5-5","content":[{"type":"text","text":"started"}],"usage":{"input_tokens":50,"output_tokens":12}}}""",
            """{"type":"result","session_id":"s","subtype":"success","is_error":false,"duration_ms":2000,"total_cost_usd":0.01,"usage":{"input_tokens":50,"output_tokens":12}}""",
            """{"type":"user","session_id":"s","uuid":"lu2","message":{"role":"user","content":"<task-notification>\n<task-id>bg1</task-id>\n<status>completed</status>\n<summary>done</summary>\n</task-notification>"}}""",
            """{"type":"assistant","session_id":"s","uuid":"la2","message":{"id":"lm2","role":"assistant","model":"claude-opus-5-5","content":[{"type":"text","text":"finished"}],"usage":{"input_tokens":60,"output_tokens":20}}}""",
            """{"type":"result","session_id":"s","subtype":"success","is_error":false,"duration_ms":1500,"total_cost_usd":0.03,"usage":{"input_tokens":60,"output_tokens":20}}"""
        ).forEach { t.applyLive(Json.parseToJsonElement(it).jsonObject) }
        val replies = t.toChatMessages().filter { it.role == MessageRole.ASSISTANT }
        assertEquals(1, replies.size)
        val usage = replies.single().tokenUsage!!
        assertEquals(32, usage.outputTokens)
        assertEquals(3500L, usage.durationMs)
        assertEquals(0.03, usage.costUsd!!, 1e-9)
        assertTrue(replies.single().content.contains("finished"))
    }

    @Test
    fun aReplyAfterASyntheticTurnDoesNotContinueIt() {
        val t = ClaudeTranscript().apply { reset("11111111-2222-3333-4444-555555555555") }
        listOf(
            """{"type":"user","session_id":"s","uuid":"lu1","isReplay":true,"message":{"role":"user","content":[{"type":"text","text":"start"}]}}""",
            """{"type":"assistant","session_id":"s","uuid":"la1","message":{"id":"lm1","role":"assistant","model":"claude-opus-5-5","content":[{"type":"text","text":"started"}],"usage":{"input_tokens":50,"output_tokens":12}}}""",
            """{"type":"result","session_id":"s","subtype":"success","is_error":false,"duration_ms":2000,"total_cost_usd":0.01,"usage":{"input_tokens":50,"output_tokens":12}}""",
            // a message the CLI makes on its own outside a turn (a live model switch): a turn of its own
            """{"type":"assistant","session_id":"s","uuid":"ls1","message":{"id":"ms1","role":"assistant","model":"<synthetic>","content":[{"type":"text","text":"Set model to Opus"}]}}""",
            """{"type":"assistant","session_id":"s","uuid":"la2","request_id":"req_live","message":{"id":"lm2","role":"assistant","model":"claude-opus-5-5","content":[{"type":"text","text":"finished"}],"usage":{"input_tokens":60,"output_tokens":20}}}""",
            """{"type":"result","session_id":"s","subtype":"success","is_error":false,"duration_ms":1500,"total_cost_usd":0.03,"usage":{"input_tokens":60,"output_tokens":20}}"""
        ).forEach { t.applyLive(Json.parseToJsonElement(it).jsonObject) }
        val replies = t.toChatMessages().filter { it.role == MessageRole.ASSISTANT }
        assertEquals(3, replies.size)
        // the live stream names a message's API request "request_id"
        assertEquals(listOf("req_live"), replies[2].tokenUsage!!.requestIds)
        assertTrue(replies[1].content.contains("Set model to Opus"))
        assertTrue(replies[2].content.contains("finished"))
        assertFalse(replies[2].content.contains("Set model"))
    }

    @Test
    fun notificationTextIsUnescaped() {
        val (title, _) = ClaudeTranscript.systemCardText("<task-notification>\n<status>completed</status>\n<summary>Background command \"cd x &amp;&amp; make &gt; log\" completed</summary>\n</task-notification>")
        assertTrue(title, title.contains("cd x && make > log"))
        assertEquals("&lt;", ClaudeTranscript.unescapeXml("&amp;lt;"))
    }

    @Test
    fun permissionLines() {
        fun p(json: String) = ClaudeTranscript.permissionText(Json.parseToJsonElement(json).jsonObject)
        assertTrue(p("""{"decision":"reject","source":"config","reasonCode":"unknown"}""")!!.startsWith("Denied"))
        assertTrue(p("""{"decision":"accept","source":"user_temporary","grantScope":"once"}""")!!.contains("once"))
        assertNull(p("""{"source":"config"}"""))
        assertEquals("Allowed by your permission mode", p("""{"decision":"accept","source":"config","reasonType":"mode"}"""))
        assertEquals("Allowed by your settings", p("""{"decision":"accept","source":"config","reasonType":"other"}"""))
        assertEquals("You allowed it (once)", p("""{"decision":"accept","grantScope":"once","reasonCode":"workingDir","source":"user_temporary"}"""))
        // only the answers that are not the everyday one get a line on the card
        fun routine(json: String) = ClaudeTranscript.isRoutinePermission(Json.parseToJsonElement(json).jsonObject)
        assertTrue(routine("""{"decision":"accept","source":"config","reasonType":"mode"}"""))
        assertTrue(routine("""{"decision":"accept","source":"config","reasonType":"other"}"""))
        assertFalse(routine("""{"decision":"accept","source":"config","reasonType":"classifier"}"""))
        assertFalse(routine("""{"decision":"accept","grantScope":"once","source":"user_temporary"}"""))
        assertFalse(routine("""{"decision":"reject","source":"config","reasonCode":"unknown"}"""))
    }
}
