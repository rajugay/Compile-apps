package ai.antigem.data.agent.opencode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** OpenCode: a background shell's result on its card, wait before running, skill text, background subagent note. */
class OpenCodeP4Test {

    private fun load(vararg items: String) = OpenCodeTranscript("ses_test").apply {
        loadHistory(items.map { Json.parseToJsonElement(it).jsonObject }, active = false)
    }.toChatMessages("ses_test").flatMap { it.toolCalls }

    @Test
    fun backgroundShellResultWaitSkillAndBackgroundSubagent() {
        val calls = load(
            """{"id":"msg_u1","type":"user","time":{"created":2000},"text":"go"}""",
            """{"id":"msg_a1","type":"assistant","time":{"created":2001,"completed":9000},"content":[""" +
                """{"type":"tool","id":"b1","name":"shell","state":{"status":"completed","input":{"command":"sleep 20 && echo done-bg"},"content":[{"type":"text","text":"Command moved to the background (shell ID: sh_7)\nPID: 1\nYou will be notified automatically when the command finishes."}],"metadata":{"shellID":"sh_7","status":"running"}},"time":{"created":2100,"ran":5600,"completed":5700}},""" +
                """{"type":"tool","id":"sk1","name":"skill","state":{"status":"completed","input":{"id":"image-forensics"},"content":[{"type":"text","text":"<skill_content name=\"image-forensics\">\n# Skill: image-forensics\nUse it.\n</skill_content>"}]}},""" +
                """{"type":"tool","id":"sa1","name":"subagent","state":{"status":"completed","input":{"description":"Count lines"},"content":[{"type":"text","text":"The subagent is working in the background (sessionID: ses_child1). You will receive a message.\nDO NOT sleep, poll, proactively check on its progress."}],"metadata":{"sessionID":"ses_child1","status":"running"}}}""" +
                """]}""",
            """{"id":"msg_syn1","type":"synthetic","time":{"created":30000},"description":"sleep 20","metadata":{"source":"shell","shellID":"sh_7","state":"completed","exit":0},"text":"<background-result kind=\"shell\" id=\"sh_7\" state=\"completed\">\ndone-bg\n</background-result>"}"""
        )
        val shell = calls.single { it.name == "shell" }
        assertTrue(shell.output, shell.output.contains("Ran in the background (shell sh_7)"))
        assertFalse(shell.output.contains("Still running"))
        assertTrue(shell.output, shell.output.endsWith("── Result when the shell ended ──\nExit code 0\ndone-bg"))
        assertTrue(shell.output, shell.output.startsWith("Waited 3.5s before it ran"))
        assertFalse(shell.output.contains("PID"))
        assertEquals("# Skill: image-forensics\nUse it.", calls.single { it.name == "skill" }.output)
        val sub = calls.single { it.name == "subagent" }
        assertTrue(sub.output, sub.output.startsWith("Running in the background (ses_child1)"))
        assertFalse(sub.output.contains("DO NOT"))
    }

    @Test
    fun aLiveReadLosesItsLineNumbersOnceAndStaysSoWhileTheReplyStreams() {
        val t = OpenCodeTranscript("ses_test")
        fun ev(type: String, json: String) = t.apply(type, Json.parseToJsonElement(json).jsonObject)
        ev("session.execution.started", """{"sessionID":"ses_test"}""")
        ev("session.step.started", """{"sessionID":"ses_test","assistantMessageID":"msg_a"}""")
        ev("session.tool.called", """{"sessionID":"ses_test","assistantMessageID":"msg_a","id":"r1","name":"read","input":{"path":"/p/a.py","offset":5,"limit":2}}""")
        ev("session.tool.success", """{"sessionID":"ses_test","assistantMessageID":"msg_a","id":"r1","name":"read","content":[{"type":"text","text":"Read file /p/a.py, lines 5-6\n5: x = 1\n6: y = 2"}]}""")
        val first = t.toChatMessages("ses_test").flatMap { it.toolCalls }.single()
        // the streaming reply is made again: the read is the same, not parsed (nor stripped) again
        ev("session.text.delta", """{"sessionID":"ses_test","assistantMessageID":"msg_a","delta":"Done"}""")
        val again = t.toChatMessages("ses_test").flatMap { it.toolCalls }.single()
        for (read in listOf(first, again)) {
            assertEquals("x = 1\ny = 2", read.output)
            assertEquals(5, read.firstLine)
            assertEquals("a.py (lines 5-6)", read.command)
        }
    }

    @Test
    fun readsGetLineNumbersAndSubagentResultsTheirCard() {
        val calls = load(
            """{"id":"msg_u1","type":"user","time":{"created":2000},"text":"go"}""",
            """{"id":"msg_a1","type":"assistant","time":{"created":2001,"completed":9000},"tokens":{"input":10,"output":4,"reasoning":0,"cache":{"read":0,"write":0}},"content":[""" +
                """{"type":"tool","id":"r1","name":"read","state":{"status":"completed","input":{"path":"/p/a.py","offset":5,"limit":2},"content":[{"type":"text","text":"Read file /p/a.py, lines 5-6\n5: x = 1\n6: y = 2\n[Output truncated. Continue reading with offset: 7]"}]}},""" +
                """{"type":"tool","id":"sa1","name":"subagent","state":{"status":"completed","input":{"description":"Count"},"content":[],"metadata":{"sessionID":"ses_c","status":"running"}}}""" +
                """]}""",
            """{"id":"msg_syn","type":"synthetic","time":{"created":9500},"metadata":{"source":"subagent","childID":"ses_c","agent":"Explore","state":"completed"},"text":"<background-result kind=\"subagent\">\nnotes.py: 30\n</background-result>"}"""
        )
        val read = calls.single { it.name == "read" }
        assertEquals("x = 1\ny = 2", read.output)
        assertEquals(5, read.firstLine)
        assertEquals("a.py (lines 5-6)", read.command)
        assertEquals("/p/a.py", read.filePath)
        assertTrue(calls.single { it.name == "subagent" }.output.endsWith("── The subagent's result ──\nnotes.py: 30"))
    }
}
