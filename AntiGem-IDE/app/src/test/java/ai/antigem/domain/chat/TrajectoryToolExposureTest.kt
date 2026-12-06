package ai.antigem.domain.chat

import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import exa.language_server_pb.ChatToolCall
import exa.language_server_pb.CortexErrorDetails
import exa.language_server_pb.CortexStepGeneric
import exa.language_server_pb.CortexStepMetadata
import exa.language_server_pb.CortexStepStatus
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.CortexStepUserInput
import exa.language_server_pb.GenericStepResult
import exa.language_server_pb.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Antigravity tool steps keep their card, output, exit code and real status. */
class TrajectoryToolExposureTest {

    private fun tool(name: String, status: CortexStepStatus, result: String? = null, error: CortexErrorDetails? = null) = Step(
        type = CortexStepType.CORTEX_STEP_TYPE_GENERIC,
        status = status,
        metadata = CortexStepMetadata(tool_call = ChatToolCall(name = name)),
        generic = CortexStepGeneric(args = mapOf("Path" to "/tmp/a.txt"), result = result?.let { GenericStepResult(result = it) }),
        error = error
    )

    private fun run(vararg steps: Step): Pair<String, List<ToolCall>> {
        val all = listOf(
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_USER_INPUT,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                user_input = CortexStepUserInput(query = "go")
            )
        ) + steps
        val msgs = TrajectoryEngine().apply { reset("conv") }.ingestStepsDirect(all, "conv")
        val asst = msgs.firstOrNull { it.role == MessageRole.ASSISTANT }
        assertNotNull(asst)
        return asst!!.content to asst.toolCalls
    }

    @Test
    fun failedToolStepKeepsItsCardWithTheError() {
        val (content, tools) = run(
            tool("manage_task", CortexStepStatus.CORTEX_STEP_STATUS_ERROR,
                error = CortexErrorDetails(short_error = "cannot kill task: task is not running"))
        )
        val t = tools.single()
        assertEquals("FAILED", t.status)
        assertTrue(t.output.contains("cannot kill task"))
        assertFalse(content.contains("<!-- error:"))
    }

    @Test
    fun genericResultTextAndExitCodeAreShown() {
        val (_, tools) = run(
            tool("run_workflow", CortexStepStatus.CORTEX_STEP_STATUS_DONE, result = "Command exited with code 3.\n\nboom")
        )
        val t = tools.single()
        assertTrue(t.output.contains("boom"))
        assertEquals(3, t.exitCode)
    }

    @Test
    fun invalidAndInterruptedNoLongerLookRunning() {
        val (_, tools) = run(
            tool("call_mcp_tool", CortexStepStatus.CORTEX_STEP_STATUS_INVALID),
            tool("invoke_subagent", CortexStepStatus.CORTEX_STEP_STATUS_INTERRUPTED)
        )
        assertEquals(listOf("FAILED", "TERMINATED"), tools.map { it.status })
    }

    @Test
    fun readAndWriteFileGetFileCardTypes() {
        val (_, tools) = run(
            tool("read_file", CortexStepStatus.CORTEX_STEP_STATUS_DONE, result = "1: x"),
            tool("write_file", CortexStepStatus.CORTEX_STEP_STATUS_DONE, result = "ok")
        )
        assertEquals(listOf(ToolType.VIEW_FILE, ToolType.EDIT_FILE), tools.map { it.toolType })
        // the card names the file, not the tool
        assertEquals(listOf("a.txt", "a.txt"), tools.map { it.command })
    }
}
