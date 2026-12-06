package ai.antigem.domain.chat

import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.data.remote.core.hubws.HubProtoJson
import exa.language_server_pb.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Antigravity: step types that are not tools become System rows or cards of their kind; system message titles. */
class TrajectoryStepTypesTest {

    private fun run(vararg stepsJson: String): List<ToolCall> {
        val steps = (listOf("""{"type":"CORTEX_STEP_TYPE_USER_INPUT","status":"CORTEX_STEP_STATUS_DONE","user_input":{"query":"go"}}""") + stepsJson)
            .map { HubProtoJson.decode(Step.ADAPTER, it) }
        return TrajectoryEngine().apply { reset("conv") }.ingestStepsDirect(steps, "conv")
            .filter { it.role == MessageRole.ASSISTANT }.flatMap { it.toolCalls }
    }

    private val done = "CORTEX_STEP_STATUS_DONE"

    @Test
    fun stepTypesGetTheirOwnRowsAndCards() {
        val calls = run(
            """{"type":"CORTEX_STEP_TYPE_TASK_BOUNDARY","status":"$done","task_boundary":{"task_name":"Refactor","task_status":"In progress","task_summary":"Splitting"}}""",
            """{"type":"CORTEX_STEP_TYPE_EPHEMERAL_MESSAGE","status":"$done","ephemeral_message":{"content":"hidden"}}""",
            """{"type":"CORTEX_STEP_TYPE_COMMAND_STATUS","status":"$done","command_status":{"command_id":"cmd-7","status":"$done","combined":"42 passed","exit_code":0}}""",
            """{"type":"CORTEX_STEP_TYPE_VIEW_FILE_OUTLINE","status":"$done","view_file_outline":{"absolute_path_uri":"file:///tmp/p.kt","outline_items":["class P"]}}""",
            """{"type":"CORTEX_STEP_TYPE_FILE_CHANGE","status":"$done","file_change":{"absolute_path_uri":"file:///tmp/n.kt","file_change_type":"FILE_CHANGE_TYPE_CREATE","diff":{"unified_diff":{"lines":[{"text":"package p","type":"UNIFIED_DIFF_LINE_TYPE_INSERT"},{"text":"old","type":"UNIFIED_DIFF_LINE_TYPE_DELETE"},{"text":"same","type":"UNIFIED_DIFF_LINE_TYPE_UNCHANGED"}]}}}}""",
            """{"type":"CORTEX_STEP_TYPE_INVOKE_SUBAGENT","status":"$done","invoke_subagent":{"prompt":"find it","subagents":[{"role":"Detective"}],"results":[{"conversation_id":"child-conv"}]}}""",
            """{"type":"CORTEX_STEP_TYPE_WAIT","status":"$done","wait":{"duration_ms":5000}}"""
        )
        assertFalse(calls.any { it.output.contains("hidden") || it.command.contains("hidden") })
        val notice = calls.filter { it.toolType == ToolType.SYSTEM_NOTIFICATION }
        assertTrue(notice.any { it.command.contains("Refactor") && it.output.contains("Splitting") })
        assertTrue(notice.any { it.command.contains("5s") })
        val status = calls.single { it.name == "command_status" }
        assertEquals(ToolType.BASH, status.toolType)
        assertEquals("42 passed", status.output)
        assertEquals(0, status.exitCode)
        assertEquals(ToolType.VIEW_FILE, calls.single { it.name == "view_file_outline" }.toolType)
        val change = calls.single { it.name == "file_change" }
        assertTrue(change.createdFile)
        assertEquals("+package p\n-old\n same", change.output)
        val sub = calls.single { it.name == "subagent" }
        assertEquals("child-conv", sub.linkedConversationId)
        assertEquals("Detective", sub.command)
    }

    @Test
    fun realHubShapesEditsBackgroundTasksAndSubagentReplies() {
        val calls = run(
            // write_file over an existing file, then edit_file: the file and diff live in code_action
            """{"type":"CORTEX_STEP_TYPE_CODE_ACTION","status":"$done","metadata":{"tool_call":{"name":"write_file","arguments_json":"{\"Path\":\"/tmp/x/hello.txt\"}"}},"code_action":{"action_spec":{"create_file":{"path":{"absolute_uri":"file:///tmp/x/hello.txt"},"overwrite":true}},"action_result":{"edit":{"absolute_uri":"file:///tmp/x/hello.txt","diff":{"unified_diff":{"lines":[{"text":"old","type":"UNIFIED_DIFF_LINE_TYPE_DELETE"},{"text":"Line 1","type":"UNIFIED_DIFF_LINE_TYPE_INSERT"}]}}}}}}""",
            """{"type":"CORTEX_STEP_TYPE_CODE_ACTION","status":"$done","metadata":{"tool_call":{"name":"edit_file"}},"code_action":{"action_spec":{"command":{"is_edit":true,"file":{"absolute_uri":"file:///tmp/x/hello.txt"}}},"action_result":{"edit":{"diff":{"unified_diff":{"lines":[{"text":"Line 1","type":"UNIFIED_DIFF_LINE_TYPE_UNCHANGED"},{"text":"Line 2","type":"UNIFIED_DIFF_LINE_TYPE_DELETE"},{"text":"Line 2 (updated)","type":"UNIFIED_DIFF_LINE_TYPE_INSERT"},{"type":"UNIFIED_DIFF_LINE_TYPE_UNCHANGED"}]}}}}}}""",
            """{"type":"CORTEX_STEP_TYPE_CODE_ACTION","status":"$done","metadata":{"tool_call":{"name":"write_file"}},"code_action":{"action_spec":{"create_file":{"path":{"absolute_uri":"file:///tmp/x/new.txt"}}},"action_result":{"edit":{"diff":{"unified_diff":{"lines":[{"text":"a","type":"UNIFIED_DIFF_LINE_TYPE_INSERT"}]}}}}}}""",
            // a command sent to the background, and its result
            """{"type":"CORTEX_STEP_TYPE_RUN_COMMAND","status":"$done","metadata":{"tool_call":{"name":"run_command"}},"task_details":{"id":"conv/task-8","title":"Background sleep task"},"run_command":{"command_line":"sleep 10","exit_code":0,"combined_output":{"full":"Command exited with code 0."}}}""",
            """{"type":"CORTEX_STEP_TYPE_SYSTEM_MESSAGE","status":"$done","system_message":{"message":"[Message] timestamp=2026-11-30T08:38:12Z sender=conv/task-8\nCommand exited with code 0.","render_info":{"title":"Background sleep task finished"},"agent_message":{"sender":"conv/task-8","source_metadata":{"tool":{"conversation_id":"conv","step_index":8}}}}}""",
            // a subagent's reply: its chat is named in source_metadata.tool
            """{"type":"CORTEX_STEP_TYPE_SYSTEM_MESSAGE","status":"$done","system_message":{"message":"[Message] timestamp=2026-11-30T08:38:41Z sender=child-conv\nHere is the list.","render_info":{"title":"Message from File Lister (research)"},"agent_message":{"sender":"child-conv","source_metadata":{"tool":{"conversation_id":"child-conv","step_index":4}}}}}"""
        )
        val edits = calls.filter { it.toolType == ToolType.EDIT_FILE }
        assertEquals(listOf("hello.txt", "hello.txt", "new.txt"), edits.map { it.command })
        assertEquals("-old\n+Line 1", edits[0].output)
        assertFalse("an overwrite is no new file", edits[0].createdFile)
        assertEquals(" Line 1\n-Line 2\n+Line 2 (updated)\n ", edits[1].output)
        assertTrue(edits[2].createdFile)
        val bg = calls.single { it.name == "run_command" }
        assertTrue(bg.output.startsWith("Moved to the background (task-8)"))
        // the task's result is on the card that started it too
        assertTrue(bg.output, bg.output.endsWith("── Result when the task ended ──\nCommand exited with code 0."))
        val task = calls.single { it.command == "Background sleep task finished" }
        assertEquals("Command exited with code 0.", task.output)
        assertEquals(null, task.linkedConversationId)
        val reply = calls.single { it.command.startsWith("Message from File Lister") }
        assertEquals("child-conv", reply.linkedConversationId)
        assertEquals("Here is the list.", reply.output)
    }

    @Test
    fun slimStepsFromTheLiveStreamAreFilledInFromTheirFullCopy() {
        // as the hub sends them: the live stream's PROD_UI copy has no metadata.tool_call at all (and no diff); the full
        // copy has both. The same step all the same: same kind, made at the same instant
        val slim = """{"type":"CORTEX_STEP_TYPE_CODE_ACTION","status":"$done","metadata":{"created_at":"2026-12-01T08:08:37.143458401Z"},"code_action":{"action_spec":{"command":{"file":{"absolute_uri":"file:///tmp/x/a.py"}}}}}"""
        val full = """{"type":"CORTEX_STEP_TYPE_CODE_ACTION","status":"$done","metadata":{"created_at":"2026-12-01T08:08:37.143458401Z","tool_call":{"id":"call_5906","name":"edit_file"}},"code_action":{"action_spec":{"command":{"file":{"absolute_uri":"file:///tmp/x/a.py"}}},"action_result":{"edit":{"diff":{"unified_diff":{"lines":[{"text":"x = 1","type":"UNIFIED_DIFF_LINE_TYPE_DELETE"},{"text":"x = 2","type":"UNIFIED_DIFF_LINE_TYPE_INSERT"}]}}}}}}"""
        val engine = TrajectoryEngine().apply { reset("conv") }
        val steps = listOf("""{"type":"CORTEX_STEP_TYPE_USER_INPUT","status":"$done","user_input":{"query":"go"}}""", slim)
            .map { HubProtoJson.decode(Step.ADAPTER, it) }
        val before = engine.ingestStepsDirect(steps, "conv").flatMap { it.toolCalls }.single()
        assertEquals("a.py", before.command)
        assertEquals("", before.output)
        // nothing is read on its own: the card says its detail is missing, and opening it asks for that step once
        assertTrue(before.detailPending)
        assertTrue(engine.askFullStep(1))
        assertFalse(engine.askFullStep(1))
        // the hub's list may start elsewhere: only the copy of the very same step is used
        val other = HubProtoJson.decode(Step.ADAPTER, """{"type":"CORTEX_STEP_TYPE_USER_INPUT","status":"$done","user_input":{"query":"go"}}""")
        assertTrue(engine.applyFullStep(1, listOf(other, HubProtoJson.decode(Step.ADAPTER, full))))
        val after = engine.toChatMessages("conv").flatMap { it.toolCalls }.single()
        assertEquals("-x = 1\n+x = 2", after.output)
        assertFalse(after.detailPending)
    }

    @Test
    fun aSlimStepWhoseCopyIsAnotherStepStopsWaiting() {
        val slim = """{"type":"CORTEX_STEP_TYPE_CODE_ACTION","status":"$done","metadata":{"created_at":"2026-12-01T08:08:37.143458401Z"},"code_action":{"action_spec":{"command":{"file":{"absolute_uri":"file:///tmp/x/a.py"}}}}}"""
        // the same kind of step, but another one (a hub that ignored the offset, or a revert): its diff is not used
        val wrong = """{"type":"CORTEX_STEP_TYPE_CODE_ACTION","status":"$done","metadata":{"created_at":"2026-12-01T08:09:02.5Z","tool_call":{"name":"edit_file","id":"call-9"}},"code_action":{"action_spec":{"command":{"file":{"absolute_uri":"file:///tmp/x/b.py"}}},"action_result":{"edit":{"diff":{"unified_diff":{"lines":[{"text":"y","type":"UNIFIED_DIFF_LINE_TYPE_INSERT"}]}}}}}}"""
        val engine = TrajectoryEngine().apply { reset("conv") }
        val steps = listOf("""{"type":"CORTEX_STEP_TYPE_USER_INPUT","status":"$done","user_input":{"query":"go"}}""", slim)
            .map { HubProtoJson.decode(Step.ADAPTER, it) }
        assertTrue(engine.ingestStepsDirect(steps, "conv").flatMap { it.toolCalls }.single().detailPending)
        assertTrue(engine.askFullStep(1))
        assertTrue(engine.applyFullStep(1, listOf(HubProtoJson.decode(Step.ADAPTER, wrong))))
        val after = engine.toChatMessages("conv").flatMap { it.toolCalls }.single()
        assertEquals("", after.output)
        assertFalse("the card stops waiting", after.detailPending)
        assertFalse("and is not asked again", engine.askFullStep(1))
    }

    @Test
    fun aReadFileImageIsNamedAndResultsLoseTheirTimingLines() {
        val calls = run(
            """{"type":"CORTEX_STEP_TYPE_VIEW_FILE","status":"$done","metadata":{"tool_call":{"name":"read_file"}},"view_file":{"absolute_path_uri":"file:///sdcard/DCIM/Screenshots/shot.jpg","content":"Created At: 2026-11-30T17:07:32+08:00\nCompleted At: 2026-11-30T17:07:32+08:00\n"}}""",
            """{"type":"CORTEX_STEP_TYPE_GENERIC","status":"$done","metadata":{"tool_call":{"name":"curl_check"}},"generic":{"result":{"result":"Created At: 2026-11-30T17:08:42+08:00\nCompleted At: 2026-11-30T17:08:43+08:00\nCommand exited with code 0.\n\nCommand output:\n200"}}}"""
        )
        assertEquals("shot.jpg", calls[0].command)
        assertEquals("", calls[0].output)
        assertTrue(calls[1].output.startsWith("Command exited with code 0."))
        assertEquals(0, calls[1].exitCode)
    }

    @Test
    fun aFailedEditNamesItsFileAndAGenericToolTakesTheHubsTitle() {
        val calls = run(
            """{"type":"CORTEX_STEP_TYPE_CODE_ACTION","status":"CORTEX_STEP_STATUS_ERROR","metadata":{"tool_call":{"name":"edit_file"}},"error":{"short_error":"target content not found in the file"},"code_action":{"action_spec":{"command":{"is_edit":true,"file":{"absolute_uri":"file:///tmp/x/style.css"}}}}}""",
            """{"type":"CORTEX_STEP_TYPE_GENERIC","status":"$done","metadata":{"tool_call":{"name":"manage_task"}},"generic":{"args":{"Action":"kill","TaskId":"conv/task-24"},"result":{"result":"Created At: 2026-11-30T17:59:58+08:00\nCompleted At: 2026-11-30T17:59:59+08:00\nTask \"conv/task-24\" cancelled.","step_render_info":{"title_prefix":"Killed task","title_parts":[{"text":"Start background HTTP server on port 8123"}]}}}}"""
        )
        val edit = calls[0]
        assertEquals("style.css", edit.command)
        assertEquals(ToolType.EDIT_FILE, edit.toolType)
        assertEquals("FAILED", edit.status)
        assertTrue(edit.output.contains("target content not found"))
        assertEquals("Killed task · Start background HTTP server on port 8123", calls[1].command)
        assertEquals("Task \"conv/task-24\" cancelled.", calls[1].output)
    }

    @Test
    fun systemMessagesNamedAfterTheirSender() {
        val calls = run(
            """{"type":"CORTEX_STEP_TYPE_SYSTEM_MESSAGE","status":"$done","system_message":{"message":"All tests passed.","agent_message":{"sender":"task-3"}}}""",
            """{"type":"CORTEX_STEP_TYPE_SYSTEM_MESSAGE","status":"$done","system_message":{"message":"The slow test is X.","agent_message":{"sender":"Detective","source_metadata":{"conversation_id":"child-conv"}}}}"""
        )
        assertTrue(calls[0].command.contains("task-3"))
        assertEquals("child-conv", calls[1].linkedConversationId)
    }

    @Test
    fun eachModelCallOfAReplyKeepsItsUsage() {
        fun planner(input: Int, output: Int, thinking: Int, cache: Int, id: String) =
            """{"type":"CORTEX_STEP_TYPE_PLANNER_RESPONSE","status":"$done","planner_response":{"response":"ok"},"metadata":{"model_usage":{"input_tokens":"$input","output_tokens":"$output","thinking_output_tokens":"$thinking","cache_read_tokens":"$cache","response_id":"$id"}}}"""
        val steps = listOf(
            """{"type":"CORTEX_STEP_TYPE_USER_INPUT","status":"$done","user_input":{"query":"go"}}""",
            planner(2272, 91, 14, 12274, "r1"),
            planner(310, 40, 6, 14500, "r2")
        ).map { HubProtoJson.decode(Step.ADAPTER, it) }
        val usage = TrajectoryEngine().apply { reset("conv") }.ingestStepsDirect(steps, "conv")
            .filter { it.role == MessageRole.ASSISTANT }.mapNotNull { it.tokenUsage }.last()
        assertEquals(131, usage.outputTokens)
        assertEquals(20, usage.reasoningTokens)
        assertEquals(2, usage.apiCalls.size)
        assertEquals(2272, usage.apiCalls[0].input)
        assertEquals(12274, usage.apiCalls[0].cacheRead)
        assertEquals("r2", usage.apiCalls[1].requestId)
    }
}
