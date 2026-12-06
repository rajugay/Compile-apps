package ai.antigem.data.agent.claude

import ai.antigem.domain.model.ToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Claude Code tool cards show the pictures a tool returned and say when a Write made a new file. */
class ClaudeToolMediaTest {

    private val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="

    private fun tools(vararg lines: String): Map<String, ToolCall> =
        ClaudeTranscript().apply {
            reset("11111111-2222-3333-4444-555555555555")
            lines.forEach { applyHistory(Json.parseToJsonElement(it).jsonObject) }
            finishHistory()
        }.toChatMessages().flatMap { it.toolCalls }.associateBy { it.id }

    private val prompt = """{"type":"user","uuid":"u1","message":{"role":"user","content":[{"type":"text","text":"go"}]}}"""

    private fun assistant(vararg toolUses: String) =
        """{"type":"assistant","uuid":"a1","message":{"id":"m1","role":"assistant","model":"claude-opus-5-5","content":[${toolUses.joinToString(",")}]}}"""

    @Test
    fun imagesInAToolResultGoOnTheCard() {
        val t = tools(
            prompt,
            assistant("""{"type":"tool_use","id":"r1","name":"Read","input":{"file_path":"/tmp/a.png"}}""",
                """{"type":"tool_use","id":"s1","name":"mcp__browser__shot","input":{}}"""),
            """{"type":"user","uuid":"x1","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"r1","content":[{"type":"image","source":{"type":"base64","media_type":"image/png","data":"$png"}}]}]},"toolUseResult":{"type":"image","file":{"type":"image/png"}}}""",
            // one picture with data and one the bridge left out
            """{"type":"user","uuid":"x2","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"s1","content":[{"type":"text","text":"shot"},{"type":"image","source":{"type":"base64","media_type":"image/png","data":"$png"}},{"type":"image","source":{"type":"omitted","media_type":"image/png"}}]}]}}"""
        )
        val read = t["r1"]!!
        assertEquals(1, read.images.size)
        assertEquals("image/png", read.images[0].mimeType)
        assertFalse("no [image] line when the picture is shown", read.output.contains("[image]"))
        val shot = t["s1"]!!
        assertEquals(1, shot.images.size)
        assertEquals("shot", shot.output)
    }

    @Test
    fun aPictureWithNothingToShowKeepsItsPlaceholder() {
        val t = tools(
            prompt,
            assistant("""{"type":"tool_use","id":"r1","name":"Read","input":{"file_path":"/tmp/a.png"}}"""),
            """{"type":"user","uuid":"x1","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"r1","content":[{"type":"image","source":{"type":"omitted","media_type":"image/png"}}]}]}}"""
        )
        assertTrue(t["r1"]!!.images.isEmpty())
        assertEquals("[image]", t["r1"]!!.output)
    }

    @Test
    fun aWriteThatMadeANewFileSaysCreated() {
        val t = tools(
            prompt,
            assistant("""{"type":"tool_use","id":"w1","name":"Write","input":{"file_path":"/tmp/new.py","content":"x = 1\n"}}""",
                """{"type":"tool_use","id":"w2","name":"Write","input":{"file_path":"/tmp/old.py","content":"y\n"}}"""),
            """{"type":"user","uuid":"x1","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"w1","content":"File created successfully at: /tmp/new.py"}]},"toolUseResult":{"type":"create","filePath":"/tmp/new.py","content":"x = 1\n","structuredPatch":[]}}""",
            """{"type":"user","uuid":"x2","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"w2","content":"updated"}]},"toolUseResult":{"type":"update","filePath":"/tmp/old.py","content":"y\n","structuredPatch":[{"oldStart":1,"oldLines":1,"newStart":1,"newLines":1,"lines":["-x","+y"]}]}}"""
        )
        assertTrue(t["w1"]!!.createdFile)
        assertTrue(t["w1"]!!.output.startsWith("+x = 1"))
        assertFalse(t["w2"]!!.createdFile)
        assertTrue(t["w2"]!!.output.startsWith("@@ -1,1 +1,1 @@"))
    }
}
