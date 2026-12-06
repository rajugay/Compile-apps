package ai.antigem.domain.chat

import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolCall
import ai.antigem.i18n.L
import exa.language_server_pb.ChatToolCall
import exa.language_server_pb.CortexStepGeneric
import exa.language_server_pb.CortexStepMcpTool
import exa.language_server_pb.CortexStepMetadata
import exa.language_server_pb.CortexStepStatus
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.CortexStepUserInput
import exa.language_server_pb.CortexStepViewFile
import exa.language_server_pb.GenericStepResult
import exa.language_server_pb.ImageData
import exa.language_server_pb.Media
import exa.language_server_pb.Step
import okio.ByteString.Companion.decodeBase64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Antigravity tool cards show the pictures a tool returned, and say why a call the hub could not run failed. */
class TrajectoryToolImagesTest {

    private val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="

    private fun run(vararg steps: Step): List<ToolCall> {
        val all = listOf(
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_USER_INPUT,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                user_input = CortexStepUserInput(query = "go")
            )
        ) + steps
        val msgs = TrajectoryEngine().apply { reset("conv") }.ingestStepsDirect(all, "conv")
        return msgs.filter { it.role == MessageRole.ASSISTANT }.flatMap { it.toolCalls }
    }

    private fun mcp(status: CortexStepStatus, tool: CortexStepMcpTool) = Step(
        type = CortexStepType.CORTEX_STEP_TYPE_MCP_TOOL,
        status = status,
        metadata = CortexStepMetadata(tool_call = ChatToolCall(name = "call_mcp_tool")),
        mcp_tool = tool
    )

    @Test
    fun picturesOfGenericMcpAndViewFileStepsAreOnTheirCards() {
        val tools = run(
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_GENERIC,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                metadata = CortexStepMetadata(tool_call = ChatToolCall(name = "browser_screenshot")),
                generic = CortexStepGeneric(result = GenericStepResult(
                    result = "Took a screenshot.",
                    media = listOf(Media(mime_type = "image/png", inline_data = png.decodeBase64()!!, display_name = "shot.png"))
                ))
            ),
            mcp(CortexStepStatus.CORTEX_STEP_STATUS_DONE, CortexStepMcpTool(
                server_name = "demo", tool_call = ChatToolCall(name = "snap"), result_string = "ok",
                images = listOf(ImageData(base64_data = png, mime_type = "image/png"))
            )),
            Step(
                type = CortexStepType.CORTEX_STEP_TYPE_VIEW_FILE,
                status = CortexStepStatus.CORTEX_STEP_STATUS_DONE,
                metadata = CortexStepMetadata(tool_call = ChatToolCall(name = "view_file")),
                view_file = CortexStepViewFile(absolute_path_uri = "file:///tmp/a.png", binary_data = ImageData(base64_data = png, mime_type = "image/png"))
            ),
            mcp(CortexStepStatus.CORTEX_STEP_STATUS_DONE, CortexStepMcpTool(
                server_name = "demo", tool_call = ChatToolCall(name = "big"),
                result_string = "[Resource offloaded to file:///data/steps/4/media_0.png]"
            ))
        )
        assertEquals(listOf(1, 1, 1, 1), tools.map { it.images.size })
        assertEquals("shot.png", tools[0].images[0].name)
        // a viewed file without a line range: no "(lines 0-0)"
        assertEquals("a.png", tools[2].command)
        assertEquals("/data/steps/4/media_0.png", tools[3].images[0].path)
        // a step without pictures has none
        assertTrue(run(mcp(CortexStepStatus.CORTEX_STEP_STATUS_DONE, CortexStepMcpTool(server_name = "d", result_string = "text"))).single().images.isEmpty())
    }

    @Test
    fun aCallTheHubCouldNotRunSaysWhy() {
        val tools = run(
            mcp(CortexStepStatus.CORTEX_STEP_STATUS_INVALID, CortexStepMcpTool(
                server_name = "demo", tool_call = ChatToolCall(name = "x", invalid_json_err = "unexpected end of JSON input")
            )),
            mcp(CortexStepStatus.CORTEX_STEP_STATUS_INVALID, CortexStepMcpTool(server_name = "demo", tool_call = ChatToolCall(name = "nope")))
        )
        assertEquals("unexpected end of JSON input", tools[0].output)
        assertEquals(L.chat.trajectoryEngine.invalidToolCall, tools[1].output)
        assertEquals(listOf("FAILED", "FAILED"), tools.map { it.status })
        // an MCP call that returned nothing: no "[Result at ]" with an empty address
        val empty = run(mcp(CortexStepStatus.CORTEX_STEP_STATUS_DONE, CortexStepMcpTool(server_name = "demo", tool_call = ChatToolCall(name = "quiet")))).single()
        assertEquals("", empty.output)
    }

    @Test
    fun anMcpCallTheUserTurnedDownIsRejected() {
        val t = run(mcp(CortexStepStatus.CORTEX_STEP_STATUS_DONE, CortexStepMcpTool(server_name = "demo", tool_call = ChatToolCall(name = "rm"), user_rejected = true))).single()
        assertEquals("REJECTED", t.status)
    }
}
