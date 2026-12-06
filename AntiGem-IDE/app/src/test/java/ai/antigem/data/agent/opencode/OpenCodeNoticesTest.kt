package ai.antigem.data.agent.opencode

import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** OpenCode: background / subagent results, switches and retries are System cards; subagent calls link to their chat. */
class OpenCodeNoticesTest {

    private fun load(vararg items: String) = OpenCodeTranscript("ses_test").apply {
        loadHistory(items.map { Json.parseToJsonElement(it).jsonObject }, active = false)
    }.toChatMessages("ses_test")

    @Test
    fun noticesLinksAndRetries() {
        val msgs = load(
            """{"id":"msg_u1","type":"user","time":{"created":2000},"text":"go"}""",
            """{"id":"msg_a1","type":"assistant","time":{"created":2001,"completed":2700},"tokens":{"input":10,"output":4,"reasoning":7,"cache":{"read":0,"write":0}},"content":[{"type":"tool","id":"sa1","name":"subagent","state":{"status":"completed","input":{"description":"Explore"},"content":[],"metadata":{"sessionID":"ses_child","status":"running"}}}]}""",
            """{"id":"msg_syn1","type":"synthetic","time":{"created":3000},"description":"npm run dev","metadata":{"source":"shell","shellID":"sh_1","state":"completed","signal":"SIGTERM"},"text":"<background-result kind=\"shell\" id=\"sh_1\" state=\"completed\">\nready\n</background-result>"}""",
            """{"id":"msg_syn2","type":"synthetic","time":{"created":3100},"metadata":{"source":"subagent","childID":"ses_child","agent":"Explore","state":"completed"},"text":"<background-result kind=\"subagent\">\nreport\n</background-result>"}""",
            """{"id":"msg_sys","type":"system","time":{"created":3200},"metadata":{"notice":"instructions"},"text":"date","description":"Instructions updated"}""",
            """{"id":"msg_as","type":"agent-switched","time":{"created":3300},"agent":"plan","previous":"build"}""",
            """{"id":"msg_u2","type":"user","time":{"created":4000},"text":"again"}""",
            """{"id":"msg_a2","type":"assistant","time":{"created":4001,"completed":4500},"retry":{"attempt":2,"error":{"message":"Connection lost"}},"content":[{"type":"text","text":"ok"}]}"""
        )
        val calls = msgs.flatMap { it.toolCalls }
        assertEquals("ses_child", calls.single { it.name == "subagent" }.linkedConversationId)
        val notices = calls.filter { it.toolType == ToolType.SYSTEM_NOTIFICATION }
        val shell = notices.single { it.output.contains("ready") }
        assertEquals("TERMINATED", shell.status)
        assertFalse(shell.output.contains("background-result"))
        assertEquals("ses_child", notices.single { it.output.contains("report") }.linkedConversationId)
        // instruction updates stay hidden; the agent switch and the retry show
        assertFalse(notices.any { it.output == "date" })
        assertTrue(notices.any { it.command.contains("build → plan") })
        assertTrue(notices.any { it.output.contains("Connection lost") })
        // thinking tokens are counted apart in the reply's usage
        assertEquals(7, msgs.first { it.role == MessageRole.ASSISTANT }.tokenUsage!!.reasoningTokens)
        // the notices that came after the reply (until 3300) don't stretch its time: 2001 → 2700
        assertEquals(699L, msgs.first { it.role == MessageRole.ASSISTANT }.tokenUsage!!.durationMs)
    }

    @Test
    fun liveSyntheticAndSwitchEvents() {
        val t = OpenCodeTranscript("ses_test")
        t.apply("session.synthetic", Json.parseToJsonElement("""{"sessionID":"ses_test","text":"<background-result kind=\"image\">\nfailed\n</background-result>","metadata":{"source":"generate_image","state":"error"}}""").jsonObject)
        t.apply("session.model.selected", Json.parseToJsonElement("""{"model":{"id":"b","providerID":"p"},"previous":{"id":"a","providerID":"p"}}""").jsonObject)
        val calls = t.toChatMessages("ses_test").flatMap { it.toolCalls }
        assertEquals("FAILED", calls.single { it.output.contains("failed") }.status)
        assertTrue(calls.any { it.command.contains("p/a → p/b") })
    }
}
