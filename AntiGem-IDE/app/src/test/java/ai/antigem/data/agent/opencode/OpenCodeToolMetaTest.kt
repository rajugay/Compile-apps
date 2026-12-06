package ai.antigem.data.agent.opencode

import ai.antigem.domain.model.ToolCall
import ai.antigem.i18n.L
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** OpenCode tool cards show what the tool's metadata knows: signals, background shells, failed runs, diffs, pictures. */
class OpenCodeToolMetaTest {

    private val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="

    private fun tool(id: String, name: String, status: String, input: String, content: String, metadata: String) =
        """{"type":"tool","id":"$id","name":"$name","state":{"status":"$status","input":$input,"content":$content,"metadata":$metadata},"time":{"created":1000,"ran":1010,"completed":1500}}"""

    private fun load(vararg tools: String): Map<String, ToolCall> {
        val items = listOf(
            """{"id":"msg_u1","type":"user","time":{"created":1000},"text":"go"}""",
            """{"id":"msg_a1","type":"assistant","time":{"created":1001,"completed":2000},"content":[${tools.joinToString(",")}]}"""
        ).map { Json.parseToJsonElement(it).jsonObject }
        val t = OpenCodeTranscript("ses_test")
        t.loadHistory(items, active = false)
        return t.toChatMessages("ses_test").flatMap { it.toolCalls }.associateBy { it.id }
    }

    @Test
    fun aKilledShellIsStoppedAndSaysWhy() {
        val t = load(tool("s1", "shell", "completed", """{"command":"sleep 9"}""",
            """[{"type":"text","text":"Exit code: 143 (SIGTERM)"}]""", """{"status":"completed","signal":"SIGTERM"}"""))["s1"]!!
        assertEquals("TERMINATED", t.status)
        assertTrue(t.output.startsWith(L.agent.openCodeTranscript.endedBySignal("SIGTERM")))
        assertTrue(t.output.contains("Exit code: 143"))
    }

    @Test
    fun aBackgroundShellSaysItIsStillRunning() {
        val t = load(tool("s2", "shell", "completed", """{"command":"serve"}""", "[]",
            """{"status":"running","shellID":"sh_abc","truncated":false}"""))["s2"]!!
        assertEquals("SUCCESS", t.status)
        assertTrue(t.output.contains(L.agent.openCodeTranscript.runningInBackground("sh_abc")))
    }

    @Test
    fun aFailedCodeRunIsRedAndListsItsCalls() {
        val t = load(tool("x1", "execute", "completed", """{"code":"x"}""", """[{"type":"text","text":"Error: boom"}]""",
            """{"toolCalls":[{"tool":"read","status":"completed"},{"tool":"jarvis.update","status":"error"}],"error":true}"""))["x1"]!!
        assertEquals("FAILED", t.status)
        assertTrue(t.output.contains("↳ read (completed)"))
        assertTrue(t.output.contains("↳ jarvis.update (error)"))
        assertTrue(t.output.contains("Error: boom"))
    }

    @Test
    fun aCutOutputSaysWhereTheRestIs() {
        val t = load(tool("r1", "read", "completed", """{"filePath":"/tmp/a.html"}""", """[{"type":"text","text":"1: <html>"}]""",
            """{"truncated":true,"outputPath":"/data/tool-output/tool_1"}"""))["r1"]!!
        assertTrue(t.output.contains(L.agent.openCodeTranscript.outputTruncatedAt("/data/tool-output/tool_1")))
    }

    @Test
    fun editsShowTheirDiffAndNewFilesTheirLines() {
        val patch = "Index: a.py\\n===\\n--- a.py\\n+++ a.py\\n@@ -1,2 +1,2 @@\\n keep\\n-x = 1\\n+x = 2\\n"
        val tools = load(
            tool("e1", "edit", "completed", """{"path":"/tmp/a.py"}""", """[{"type":"text","text":"Edited a.py (1 replacement)"}]""",
                """{"files":[{"file":"a.py","patch":"$patch"}]}"""),
            tool("e2", "apply_patch", "completed", """{"patchText":"x"}""", """[{"type":"text","text":"ok"}]""",
                """{"files":[{"file":"a.py","patch":"$patch"},{"file":"b.py","patch":"@@ -1 +1 @@\n-b\n+c\n"}]}"""),
            tool("w1", "write", "completed", """{"path":"/tmp/S.md","content":"# S\nline\n"}""", """[{"type":"text","text":"Created file successfully: S.md"}]""", "{}")
        )
        assertEquals("@@ -1,2 +1,2 @@\n keep\n-x = 1\n+x = 2", tools["e1"]!!.output)
        assertTrue(tools["e2"]!!.output.contains("▸ a.py\n@@"))
        assertTrue(tools["e2"]!!.output.contains("▸ b.py\n@@ -1 +1 @@\n-b\n+c"))
        assertTrue(tools["w1"]!!.createdFile)
        assertEquals("+# S\n+line", tools["w1"]!!.output)
        assertFalse(tools["e1"]!!.createdFile)
    }

    @Test
    fun aReadImageIsShownOnTheCard() {
        val t = load(tool("r2", "read", "completed", """{"filePath":"/tmp/a.png"}""",
            """[{"type":"text","text":"Image read successfully"},{"type":"file","uri":"data:image/png;base64,$png","mime":"image/png","name":"/tmp/a.png"}]""",
            """{"truncated":false}"""))["r2"]!!
        assertEquals(1, t.images.size)
        assertEquals("a.png", t.images[0].name)
        assertEquals("Image read successfully", t.output)
    }
}
