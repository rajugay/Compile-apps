# 04 · Chat: dsh events → today's chat

App side lives in `app/src/main/java/ai/antigem/data/agent/dsh/` (`DshBridgeClient`, `DshChatBackend`,
`DshTranscript`, `DshPreferences`) and `ui/dsh/` (controls strip, model sheet, settings pages). **Template: Codex**
(`data/agent/codex/`, `ui/codex/`), the closest agent today (JSON-RPC through the bridge, shadows for chats running off
screen, paged history, approvals/questions). The old branch's `DshTranscript.kt` (`git show f5e59dea:…/dsh/DshTranscript.kt`)
is the starting point for the event folding; its mapping is replaced by the real shapes in 01-study.md.

Line numbers below are as of `643c8e25` (approximate).

## Backend contract

`AgentChatBackend` (`data/agent/AgentChatBackend.kt`) is unchanged since November; the real contract is what
ChatViewModel / ChatScreen / Jarvis call on the Codex backend by name (`CodexChatBackend.kt`). DshChatBackend needs:
`start/stop/detach`, `state` (enum with `isBlocking`, lambda labels for i18n like `CodexState`),
`isCurrentChatActivelyRunning`, `availableModels`, `selectedModelId`, `isRefreshingModels`, `selectModel`,
`refreshModels`, `slashCommands`, `appCommand()`, `queuedMessages`, `sendQueuedNow`, `deleteQueued`, `regenerate`,
`editMessage`, `renameConversation`, `setArchived`, `loadMessages`, `interrupt`, `hasOlderHistory`, `approveTool`,
`rejectTool`, `submitChoices`, `cancelChoices`, `toasts`, and for Jarvis `createChatNow`, `setWorkspaceOfNewChat`
and the constructor flags `rememberChoices`/`skipQuestions`. Shared state through `ChatSessionStore`
(`sendMessage` reads and clears `store.attachments`).

## Messages

One **user bubble** per `user/message` with `source.kind == "user"`. Everything a turn does after it is **one
assistant message** (like a Codex turn), built from `assistant/message` blocks in order:

| Block / event | In the message |
|---|---|
| `reasoning` | `<!-- thought -->…<!-- /thought -->` + `thoughtText`; live: `<!-- thought:streaming -->` until text starts |
| `text` | markdown |
| `tool-call` | `<!-- tool_call:<safeId> -->` + a `ToolCall` (cards below) |
| `turn/end error` | error card `<!-- error -->{title, userMessage, shortError, fullError}<!-- /error -->` (`CodexTranscript.errorMarker` :792). Title from `error.code`: `RATE_LIMIT` "Rate limited", `QUOTA` "Out of credits", `INVALID_CREDENTIAL`/`MISSING_CREDENTIAL` "API key problem", `UNKNOWN_MODEL`, `INVALID_REQUEST`, else "DeepSeek Harness error" |
| `turn/end aborted` | running tools → TERMINATED; message ends normally |
| `llm/retry` (live only) | status line "Retrying (2/5)…" with the reason; gone when the step continues |
| `compaction/summary` | a SUMMARY message (`contextSummary`); `compaction/end.error` → error card |
| `goal/change` | one italic line (old branch's wording) |
| `command/done kind=error` | error card |
| `user/message` kinds `subagent-settled`, `tool-jobs`, `plan-mode` | **system notice** card (`SYSTEM_NOTIFICATION`, `OpenCodeTranscript.kt` ~:1130 style), never folded into step groups |
| kinds `runtime-context`, `skill-catalog`, `time-context`, `compact-checkpoint` | hidden |

- Ids: user message id = dsh's message id; assistant message id named after the event it follows (stable while live
  and after reload, as the old branch did).
- `ChatMessage.modelId` = `provider/model` from `message.source` (drives "Switched to model" dividers);
  `createdAt` from event `time`.
- `TokenUsage` only on finished messages: sum of the turn's `usage` (`inputTokens`, `outputTokens`,
  `cacheReadTokens`, `cacheWriteTokens`, `totalTokens`), `apiCalls` = one per step, `stopReason` from `turn/end`,
  `durationMs` first→last event, `model`.
- Live text: companion stream items for the open chat (and shadows); replaced by the finished `assistant/message`.
- Reuse unchanged `ChatMessage`/`ToolCall` objects by fingerprint (performance fix in Codex/OpenCode transcripts).

## Tool cards (`ToolCall` per `tool/call`, result from `tool/result`)

Status: `PENDING_APPROVAL` (pending approval names the call) → `RUNNING` → `SUCCESS` / `FAILED` (`isError` or exit ≠ 0)
→ `TERMINATED` (turn aborted without a result). `durationMs` = result time − call time (bash: job times).

| dsh tool | `ToolType` | `command` / fields | `output` |
|---|---|---|---|
| `bash` | BASH | `arguments.command`; `exitCode` from `job/settled.detail` "exit code: N" | result text |
| `read` | VIEW_FILE | `filePath` = `meta.path`, `firstLine` = `meta.offset` | `meta.lines[].text` joined (gutter from `firstLine`) |
| `read_image` | VIEW_FILE | `filePath` | `images` = the result's image block (attachment → file, 03-bridge § attachment) |
| `write` | EDIT_FILE | `filePath`, `createdFile` = `meta.operation == "create"` | `+` lines from `arguments.content` |
| `edit` | EDIT_FILE | `filePath` | `meta.diffs[]` → `-oldText` / `+newText` lines (one `@@` hunk per diff; line numbers unknown) |
| `apply_patch` (0.2.3) | EDIT_FILE | per file | patch text cleaned like `CodexTranscript.diffOf` (:767); **check real shape when adopting 0.2.3** |
| `grep` | GREP_SEARCH | `arguments.pattern` | `meta.files[].matches` as `path:line: text` |
| `glob` | FIND | `arguments.pattern` | `meta.paths` |
| `web_fetch` | READ_URL | `meta.url` (+ status code) | result text without the "External web content" header |
| `web_search` | SEARCH_WEB | query | **not seen yet** |
| `todo_write` | UNKNOWN name `update_plan` | "Plan (done/total)" | ☑/◐/☐ lines (Codex :719 style); newest list also feeds the plan chip |
| `exit_plan_mode` | UNKNOWN name `plan` | "Plan" | the plan markdown; the review is the question card |
| `ask_user_question` | hidden card | — | the question card comes from `user-question/ask` |
| `present` | file cards | each `deliverables/presented.files[]` → `ChatAttachment` (path, description), `createdFile` | — |
| `subagent` | UNKNOWN name `subagent` | `arguments.description` | `linkedConversationId` = `subagent/catalog.childId` (matched by `name`) → tap opens the child chat |
| `wait_agent`, `send_message`, `list_agents` | UNKNOWN name `subagent` | short text | result text |
| `job_output`, `job_list`, `job_kill` | BASH-like small cards | job id / label | result text |
| MCP tools | MCP | `server · tool` | **name format not seen yet** (old branch guessed `mcp__server__tool`) |
| anything else | UNKNOWN | `name` + short args | result text |

Step grouping (`StepGroups.isStep` in `ui/chat/ChatFeedCache.kt`) works automatically when `ToolCall` is filled right;
pictures, questions, approvals and system notices are never folded.

Live tool call (plugin v2 `tool` items): a RUNNING card with the tool name and, once known, the file/command from the
partial arguments ("Editing calc.py…"), replaced by the real `tool/call`.

## Images

- Sending: `store.attachments` → base64 via `InlineMediaStore` (`data/media/InlineMediaStore.kt`) → image content
  blocks `{type:"image", data, mimeType, name}` (only png/jpeg/webp/gif); other files are uploaded to the project and
  named in the text (as the old branch / Codex :836-856). File-by-path attachments go as the hidden `AttachedFiles`
  block ChatViewModel adds.
- History: the user message's `image.attachment.attachmentId` (sha256) → `ChatAttachment(url = bridge /attachment?sha256=…)`,
  so reopened chats show their pictures (old branch showed "📎 image").
- Model without image input (`models[].input` lacks `image`) → `AiModel.supportsImages = false` → the input bar warns
  (`ChatInputBar.kt` ~:1237).

## Questions and plan

- `user-question/ask` → a `ToolCall(ASK_CHOICE, status AWAITING_CHOICE, questionnaire)` at the end of the running
  reply; `findPendingQuestion` (`ui/agents/AgentQuestionPanel.kt`) docks it. Answer → `{answers:[{id, selected,
  custom?}]}`, dismiss → `{cancelled:true}`.
- `intent.kind == "plan-review"`: title "Review the plan", `detail` (plan markdown) shown, fixed answers (Approve / Keep
  planning), "Keep planning" may carry a note (`custom`).
- `/plan` toggle in the controls strip (`/plan`, `/plan off`), state from `plan/mode`; `/plan <text>` starts planning.
  After approval an "Implement plan" chip is not needed (dsh continues by itself); the todo list feeds the plan chip
  like Codex (`ui/codex/CodexChatUi.kt` :209-260).
- `/goal …`: SDK command; show goal lines; optional goal chip later.

## Approvals

Android runs "full access", so `approval/request` is rare (dsh asks only for actions it flags). When it comes:
`{sessionId, toolName, callId?, reason?}` → the call's card goes `PENDING_APPROVAL`, the approval panel
(`ui/agents/AgentApprovalPanel.kt` :79, a `dshApprovalItems` like `codexApprovalItems`) docks it; answers
`allowed-once` / `rejected` (+ optional note sent as the next prompt).

**Built 2026-12-04 — approval modes:** the companion plugin's `tools/pre-execute` listener returns `{kind:"ask"}` for
tools the chat's mode does not let run (Ask first: everything but reads/searches/todos/questions/plan; Auto-accept
edits: also write/edit/apply_patch/str_replace_editor run; Full access: nothing asks), and dsh's approval service sends
`approval/request` to the bridge. Modes and "always allow" lists live in the bridge's `antigem/approvals.json`.
Subagents: dsh pins their approval policy to "never", so the plugin denies their gated calls with a reason that sends
the step back to the main agent.

## Sending, queue, steer, Stop

- Send: `session/query {sessionId, contentBlocks}`; first message of a new chat: `session/working-directory/set` and
  the chat's model first (both create the session). A project checkpoint before the turn (`ProjectCheckpoints.beforeTurn`
  / `bind`, unchanged API).
- While a turn runs dsh **steers** a new prompt into the next step (`agent/inbox/spliced target next-step`) and has no
  way to remove queued input. App behaviour: queue in the app like Codex (`queuedMessages`), "Send now" = steer
  (send immediately), delete = only while still in the app's queue.
- Slash commands: dsh's own (`/compact`, `/plan`, `/goal`, `/permission`) go as the only text block; app commands
  (`/model`, `/settings`, `/mcp`, `/new`) open app screens (`appCommand`); installed skills appear as `/name` items
  (dsh recognizes them in prompts).
- Stop: `POST /cancel` (turn + the session's jobs). Running cards → TERMINATED. A job card can also be stopped alone
  (`/kill-job`).
- Edit / rewind / fork: not supported by the SDK → hidden for dsh chats. Retry = send the same prompt again (optional).

## Chat list, history, running state

- Conversations from `GET /sessions` (works before dsh starts); subagent chats hidden from the main list and opened
  from their card (`linkedConversationId`; ChatScreen's id-prefix check ~:1733 needs a dsh branch: root ids start with
  `session-`, child ids are bare uuids, so match by the parent's catalog, not by prefix).
- `Conversation.isRunning` from `session.status` (sidebar dot, completion buzz, memory sync read it:
  `data/agent/ChatCompletionMonitor.kt` :65-100).
- History: `GET /transcript?tail=N` first, older turns on scroll (`hasOlderHistory`), `after_seq` after a reconnect
  (Codex's `latestOnly` / `mergeHistory` pattern, `CodexTranscript.kt` :113-123).
- Shadows: a chat left while running keeps its live transcript (old branch + Codex :810-818).
- Titles: `session/title` (fallback first, model title later) unless the user renamed it.

## Context meter and quota

- Context: last request's total tokens vs `request/context.contextWindow` (or the projection cache's
  `contextPressure.pressureTokens` / `contextWindow` for chats not loaded). Shown in the dsh controls strip like
  Claude's/AGY's meter.
- No quota API for API-key providers; the quota pill stays empty (or "pay as you go").
