# 01 · Phone study (2026-12-02)

Everything here was measured on the phone (OnePlus CPH2487, Android 16, kernel 5.10, arm64) in the debug app
`ai.antidev`, with dsh **0.2.2-rc.5** (npm `latest` on that day; `0.2.3-alpha.3` was the newest alpha). A small
JSON-RPC driver did what the bridge will do: start `dsh --profile sdk`, send prompts, answer questions, follow the
companion plugin's live stream. Models: OpenRouter free models, then **DeepSeek V4.1 Flash** through Sail (the user's
key).

## Old branch vs. what we found

The old branch (`f5e59dea`) downloaded the **official glibc Node.js** and ran it through the app's glibc loader, with
`libstdc++`, `libgcc_s` and `libutil` embedded in the bridge. That is not needed: **dsh runs on Termux's own Node.js
(bionic, v26.13.1)** with the fixes below. Benefits: no Node download, no extra libraries, and the same way works on
x86_64 (Termux has Node there too; not tested yet).

## Runtime problems and the fixes that worked

| # | Problem on Android | Fix used in the study |
|---|---|---|
| 1 | `dsh-app-boot` always loads the native addon `node-addon-require-builtin` (reaches Node internals); no `android-arm64` build exists | start Node with `--expose-internals` and replace `node-addon-require-builtin/lib/index.js` with a few lines that call `require(id)` |
| 2 | `@deepseek-ai/node-addon-system` (POSIX `flock`) has no Android build; session saving fails ("flock is not supported on android-arm64") | replace `lib/flock.js` with a no-op `tryLockExclusive` (only one dsh process uses a session folder) |
| 3 | SELinux refuses hard links in app storage (`link` → EACCES); dsh publishes files with `link(tmp, final)` in **two** places now (old patch knew one) | a `--require` preload wraps `fs.link`, `fs.linkSync`, `fs.promises.link`: on EACCES/EPERM it does `copyFile(…, COPYFILE_EXCL)` (same no-overwrite rule), then `syncBuiltinESMExports()`. No dsh file is patched |
| 4 | the attachment store fsyncs every parent folder up to `/`; the app cannot open `/data` or `/data/user/0` (EACCES) → image prompts fail | the same preload: a read-only `fs.promises.open` of a directory that fails with EACCES returns a handle whose `sync`/`close` do nothing |
| 5 | `grep`/`glob` tools: `@vscode/ripgrep` downloads its binary in an install script (blocked by npm 12, and no Android build) → "ripgrep launch failed" | a fake package `@vscode/ripgrep-android-arm64` whose `bin/rg` is a symlink to Termux's `rg` (`pkg install ripgrep`) |
| 6 | images: `sharp` (libvips, native) has no Android build → "Could not load the sharp module" | install `@img/sharp-wasm32@<sharp version>` (9 MB, WebAssembly); sharp uses it automatically (~1.7 s for a small image) |

Not needed: `node-pty` (the SDK profile has no persistent-terminal tool; the model said so when asked), `koffi`
(SQLite session store is opt-in, not used).

npm 12 blocked these install scripts (fine on Android): `@deepseek-ai/dsh-subprocess-local` (chmod of node-pty's
helper), `koffi`, `node-pty`, `protobufjs`.

## Numbers

| What | Value |
|---|---|
| `npm install @deepseek-ai/dsh` with Termux npm | 4.3 min, 664 packages |
| `node_modules` | 1.1 GB (931 MB in 337 `@deepseek-ai/*` packages; 72 of them are web/desktop UI; `libreoffice-kit-wasm` alone 146 MB) |
| npm cache after install | 275 MB (can be deleted) |
| start (`initialize` answered) | 11–16 s |
| memory, idle, one chat loaded | ~300 MB RSS |
| `dsh --version` | 0.7 s |
| reading a saved chat (zstd log → JSON lines, old `antigem-read.cjs`) | 0.4 s for a small chat |
| input tokens per request | ~10k (tool schemas 7.4k, system 1.2k); DeepSeek served ~95 % from cache after the first step |

## Protocol facts (SDK JSON-RPC over stdin/stdout, one message per line)

- Methods: `initialize`, `session/query`, `session/prompt`, `session/resume`, `session/wait`,
  `session/working-directory/get|set`, `shutdown`. Server → client requests: `approval/request`, `user-question/ask`.
  Notifications: `session.event`, `session.status` (`running`/`idle`), `session.query.completed`,
  `subagent.started`, `subagent.finished`, `user-question.cancelled`.
- **No cancel, no model switch, no model list, no live text** in the protocol → the companion plugin (03-bridge.md)
  is still needed. Verified working: `cancel`, `setModel`, `currentModel`, `models`, live `subscribe`.
- `initialize {cwd, provider, model, maxTokens, reasoningEffort?, approvalRequests: true, capabilities:{userQuestions: true}}`
  → `{serverInfo:{name:"deepseek-harness-sdk-runtime"}}`.
- `session/query {sessionId, contentBlocks}` → `{kind:"prompt", messageId}` or, for a command,
  `{kind:"command", execution:{commandId, result:{kind:"success"|"error", text}}}`.
- Image input block: `{type:"image", data:<base64>, mimeType}` (the study also sent `name`; accepted).
- New chat: any new id (`session-<uuid>`) is created on first use.
- **A saved chat must be `session/resume`d first** after a restart; any other session call on it fails with
  `session "…" already exists`. Resume took 0.15 s.
- SDK commands (the only ones): `/compact`, `/plan [off|text]`, `/goal …`, `/permission <preset>`. No edit, rewind,
  fork, or queue removal.
- Commands do not toggle `session.status` (no running/idle); `/plan <text>` does (it starts a turn).

## Events seen (type → data keys)

| Event | Data | Notes |
|---|---|---|
| `turn/start`, `turn/end` | `turn`, `reason{kind: completed \| aborted{reason{kind:user}} \| error{error{message, code}}}` | error codes seen: `RATE_LIMIT`, `INVALID_REQUEST`, `UNKNOWN` |
| `step/start`, `step/end` | `turn`, `step` | one model request per step |
| `user/message` | `content[]`, `source{kind}`, `id` | kinds: `user` (real prompt), `runtime-context`, `skill-catalog`, `time-context` (hidden context), `compact-checkpoint`, `subagent-settled`, `tool-jobs`, `plan-mode` (notices) |
| `assistant/message` | `turn`, `step`, `message{content[reasoning \| text \| tool-call{id,name,arguments}], source{provider, model}}`, `usage{inputTokens, outputTokens, totalTokens, cacheReadTokens?, cacheWriteTokens?}`, `stream` | `stream` is the raw model stream (large; the bridge drops it) |
| `assistant/attempt`, `llm/retry`, `llm/retry-started` | `retry`, `maxRetries`, `delayMs`, `failure{message, code}` | 429s retried 5× with backoff, then the turn ends with an error |
| `tool/call` | `callId`, `name`, `arguments` (JSON string) | |
| `tool/result` | `message{toolCallId, content[], isError}`, `meta`, `error{name, code}` | shapes per tool below |
| `job/registered`, `job/settled` | `jobId`, `kind:"bash"`, `label`, `toolCall{callId}`, `startedAt`, `finishedAt`, `status`, `detail:"exit code: N"` | exit code only here |
| `todo/write` | `todos[{content, status}]` | |
| `session/title`, `session/title-llm-request` | `title`, `source{kind: fallback \| provider}` | fallback title first, model title ~1–2 s later (one extra request) |
| `request/context` | `provider`, `model`, `contextWindow` | for the context meter |
| `request/header`, `system/message`, `developer/message` | system prompt, tool list changes | not shown |
| `permission/preset`, `sandbox/mode`, `approval/policy` | `preset:"full"`, `mode:"danger-full-access"`, `policy:"ask"` | |
| `agent/inbox/spliced` | `target: next-turn \| next-step` | prompts sent while a turn runs are steered into the next step |
| `plan/mode` | `active` | |
| `command/run`, `command/done` | `name`, `args`, `kind`, `text` | |
| `compaction/start`, `compaction/summary`, `compaction/end` | `summary[]`, `shadowedTokenCount`, `error?` | `/compact` took 1–35 s |
| `deliverables/presented` | `callId`, `files[{path, description}]` | from the `present` tool |
| `subagent/catalog` (parent) | `childId`, `name`, `label`, `mode:"continuable"` | links the subagent tool call to the child chat |
| `subagent/descriptor` (child) | `label`, `agentProvider`, `agentModel`, `agentReasoningEffort` | first event of a child chat |

## Tools seen (name → arguments → result meta)

| Tool | Arguments | Result `meta` / notes |
|---|---|---|
| `bash` | `command`, `description`, `timeoutMs?` | `{cwd}`; exit code in `job/settled.detail` |
| `read` | `file_path` | `{path, offset, lines[{number, text}], totalLines, lang}` |
| `read_image` | `file_path` | content has an `image` block with an attachment reference |
| `write` | `file_path`, `content` | `{operation:"create"\|…, path, diffs:[]}` |
| `edit` | `file_path`, `old_string`, `new_string` | `{path, diffs[{path, oldText, newText}]}` |
| `grep` | `pattern`, `path?`, `include?` | `{shape:"matches", files[{path, matches[{lineNumber, line}]}], truncated, total}` |
| `glob` | `pattern` | `{shape:"paths", paths[], truncated, total}` |
| `web_fetch` | `url` | `{url, statusCode, truncated}`; text starts "Fetched … External web content follows…" |
| `todo_write` | `todos[{content, status}]` | none (`todo/write` event) |
| `ask_user_question` | `questions[{id, header, question, options[{label, description?}], multi_select?}]` | answered through `user-question/ask`; result text is the answer JSON |
| `exit_plan_mode` | `plan` (markdown) | then a `user-question/ask` with `intent.kind:"plan-review"` |
| `present` | `files[{path, description}]` | `deliverables/presented` event |
| `subagent` | `name`, `description`, `prompt` | `{kind:"activation", name}`; child id from `subagent/catalog` |
| `wait_agent` | `timeout_ms` | `{"timedOut":false}` |
| `job_output`, `job_list` | `job_id`, `wait` | |

Not seen yet: `apply_patch` (default in 0.2.3), `web_search`, MCP tools, `skill`, `document_*`/office tools,
`send_message`, `list_agents`, `job_kill`.

## Questions and plan review

`user-question/ask` params: `{requestId, sessionId, questions[{id, header?, question, detail?, options[{label,
description?}], intent?}]}`. Answer `{answers:[{id, selected:[label…], custom?}]}` or `{cancelled:true}`.
Plan review: `{id:"plan-review", header:"Plan review", question:"Approve this plan and leave plan mode?", detail:<plan
markdown>, options:[Approve, Keep planning], intent:{kind:"plan-review", approve:"Approve", callId}}`. Approve →
`plan/mode {active:false}` and the model carries out the plan.

## Subagents

`subagent` tool → `subagent.started {parentSessionId, childSessionId}` → the child is its own chat (bare uuid id,
`subagent/descriptor` first) → `subagent.finished {status, stopReason, lastAssistantMessage[]}` → the parent gets a
`user/message` with `source.kind:"subagent-settled"` ("Background subagent … finished"). Subagents are background
("continuable"); the parent waits with `wait_agent`.

## Images

Sent images are normalized (EXIF, size) and stored as **webp** at
`<DSH_HOME>/attachments/v1/objects/<first 2 hex>/<sha256>`. The user message keeps
`{type:"image", attachment:{attachmentId:"sha256:…", mediaType:"image/webp", width, height, bytes, name}}`, so the
app can show the picture again when a chat is reopened (path from the sha256).

## Stop

The companion plugin's `cancel` ends the turn at once (`turn/end aborted`, tool result `AbortError`), but **the shell
command keeps running as a background job** and later reports into the chat (`tool-jobs` notice "finished, exit code
0"). Stop must also kill the session's jobs.

## Live typing (companion plugin `subscribe`)

Batches every ~80 ms: `start`, `text`, `reasoning`, `block{blockType: text | reasoning | tool-call}`, `end`. dsh's
stream also has `tool-call-delta {id, name?, argumentsDelta}` chunks, which the old plugin dropped: forwarding them lets
the app show the tool and its file while the model writes the call.

## Chats on disk (no running dsh needed)

- Log: `<DSH_HOME>/sessions/<cwd slug>/<session id>/session.v4.jsonl.zstd` (+ `session.lock`), first line
  `{type:"session", id, createdAt, cwd, delegationDepth, origin?, parentSession?}`.
- Projection cache `<DSH_HOME>/storages/session_projcache/sessions/<id>.json`, `record.rows`: `title`,
  `modelSelection.lastUsed`, `tokenUsage.totals`, `contextPressure{pressureTokens, contextWindow}`,
  `contextBreakdown`, `todos`, `plan`, `goal`, `permissions`, `subagentCatalog`, `workingDirectory`.
- `<DSH_HOME>/storages/workspace.json`: dsh's own archived chats.

## Model list (companion plugin `models`)

415 OpenRouter models + the custom Sail route, each `{provider, providerName, id, name, input:["text","image"]}`.
Reasoning levels and context window are not included yet (add in plugin v2).

## Providers

- **OpenRouter free:** 50 requests per day without credits; `google/gemma-4-31b-it:free` was rate-limited upstream,
  `nvidia/nemotron-3.5-super-vl:free` worked; the free reasoning model sent malformed tool arguments.
- **Sail (custom OpenAI-compatible):** `GET /v1/models` lists `deepseek-ai/DeepSeek-V4.1-Flash-1017` (text + image,
  tools, efforts none…max). The id `ds-v4.1-flash-1017-asap` from the user's OpenCode config is rejected
  (`model_not_found`). Streams DeepSeek-style `reasoning_content`, accepts `reasoning_effort`, default tier `asap`.
  Rejects `store:false`. Sign-up credits are limited per minute (429), so tests were spaced ~40 s apart. Working pi-ai
  route:

```yaml
- id: llm-pi-ai
  config:
    providers:
      sail:
        displayName: Sail
        apiKeyEnv: SAIL_API_KEY
        api: openai-completions
        baseURL: https://api.sailresearch.com/v1
        compat: {thinkingFormat: openai, supportsReasoningEffort: true, supportsStore: false}
        models:
          - id: deepseek-ai/DeepSeek-V4.1-Flash-1017
            name: DeepSeek V4.1 Flash
            contextWindow: 1048576
            maxTokens: 384000
            input: [text, image]
            reasoningEfforts: {off: none, low: low, medium: medium, high: high, max: max}
```

## Upstream changes to watch (from dsh's upgrade guides)

0.2.2-rc.4/rc.5: action cards, `list_agents` returns an object, office skills merged, SDK prompts carry a time zone.
0.2.3-alpha: Node ≥ 24.22.3 or ≥ 26.13.1 (Termux has 26.13.1), `apply_patch` on by default, `office_*` tools renamed
`document_*`, `cordis_inspect` tool in the SDK profile, `initialize.startupWaitMs` (wait for MCP servers),
`session/resume {permissionMode}`, opt-in SQLite session store (JSONL stays the default).
