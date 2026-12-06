# 07 · Handoff to the app (Kotlin) phases

Written 2026-12-04 when the bridge side was finished. Read with [04-chat.md](04-chat.md) (event → chat mapping) and
[05-app-wiring.md](05-app-wiring.md) (every app place a new agent goes). Where this file and 03-bridge.md differ, this
file is what was built.

## State

- **Bridge: done and phone-tested** — `agy_ide_bridge/pkg/dsh/` (install, runtime, manager, handlers, config,
  providers, sessions, plugins, profile, attention + `dsh_test.go`), `main.go` (`--dsh-bin`, `--no-dsh`,
  models.dev/Ollama hooks, attention answers), agent `dsh` in `pkg/attention`, one exported helper in
  `pkg/opencode/capabilities.go`, new go.mod dependency `github.com/klauspost/compress`.
  `go vet` + `go test ./pkg/dsh/ ./pkg/opencode/` pass. Nothing committed (part staged by the user).
- **App: phases 4–6 written, compile, installed on `ai.antidev` and mostly phone-tested** (2026-12-04; 00-README
  status lists what passed and the "To test next" items). Bridge also changed: `pkg/plugins/agentskills.go` (dsh
  skills), `pkg/memory/history.go` + `store.go` (dsh name), `pkg/handlers/debug_report.go` (dsh processes).

## Bridge API the app calls (`/api/dsh/…`, same auth header as the other agents)

| Route | Body / query → answer |
|---|---|
| `GET /status` | installed, version, pinned_version, update_available, node/ripgrep ok, free/needed bytes, running, starting, error, route, restart_pending, pending_requests, running_jobs, statuses{session→running\|idle}, logs[] (timestamped), job, provider, model, has_key, profile, web, web_port |
| `GET /cli/job`, `POST /cli/install`, `/cli/update`, `/cli/remove {delete_settings?}` | install job {kind, running, exit_code, log}; install ≈ 6 min, 1.1 GB |
| `POST /start`, `/restart`, `/stop` | process control (start 7–16 s warm) |
| `POST /rpc {method, params, timeout_ms?}` | one SDK call: `session/query {sessionId, contentBlocks}`, `session/working-directory/set {sessionId, path}`, `session/resume`… A saved chat is resumed first and put back on its own model by the bridge. Error answer: {success:false, error, code?, dsh_unavailable?, not_installed?} |
| `GET /requests`, `POST /requests/{key}/reply {result \| error}` | pending `user-question/ask` / `approval/request`; question answer `{answers:[{id, selected:[label], custom?}]}` or `{cancelled:true}`; approval `{outcome: allowed-once\|rejected\|cancelled}` |
| `GET /ws?since=N` | event stream, below |
| `GET/POST /config` | provider, model, reasoning_effort, max_tokens, keys{ENV: value} ("" deletes; never sent back: `keys_set`), custom_providers[], mcp[], model_titles, idle_stop_minutes (default 30, 0 = never), web. Answer has `restart_pending` (settings apply when dsh restarts, done on its next idle use) |
| `POST /providers/fetch-models {provider fields, api_key? \| id}` | models [{id, name, context, max_tokens, images, reasoning, efforts[], no_tools, detected}] |
| `POST /providers/test {provider fields, api_key? \| id, model?}` | result {ok, status, latency_ms, reply, error, hint, url} |
| `GET /models[?start=1]` | every route's models {provider, providerName, id, name, input[], contextWindow, maxTokens, efforts[], defaultEffort} (dsh running; 0.5 s) |
| `POST /model {session_id, provider, model, reasoning_effort?}` | switch one chat's model (also creates a new chat) |
| `POST /cancel {session_id}` | Stop: turn + the chat's shell jobs → result {cancelled, killedJobs[]} |
| `POST /kill-job {session_id, job_id}` | stop one shell job |
| `GET /sessions` | chats on disk (works with dsh stopped, 30 ms): id, title, custom_title, cwd, created_at, updated_at, provider, model, reasoning_effort, turns, tokens{uncached_input, output, cache_read, cache_write}, context{tokens, window}, todos, plan_active, goal, parent_session (subagent chats), origin, archived, running, loaded |
| `GET /transcript?session=ID[&tail=N[&before_seq=S] \| &after_seq=S]` | {transcript:{session, header, events[], has_more, first_seq, last_seq, turns}}; `tail` = last N turns (pages chain with `before_seq=first_seq` until `has_more:false`) |
| `GET /attachment?sha256=HEX` | a sent picture (webp), cache forever |
| `POST /sessions/{id}/rename {title}` (empty = dsh's title), `/archive {archived}`, `/delete` (also its subagent chats) | |
| `GET /plugins` | {result:{bundles[], plugins[]}, managed[], unsupported[], cached?} (`cached:true`: the saved list while dsh starts) — bundle: name, description, enabled, installed, availability (installation \| profile \| missing), official, optional, removable, version, rows[], readOnlyReason; plugin row: entryId, moduleName, enabled, fiberPhase, readOnlyReason |
| `POST /plugins/inspect {spec}`, `/install {spec, request_id?, registry?, approved_builds?}`, `/cancel {request_id}`, `/bundle {name, enabled}`, `/plugin {id, enabled}`, `/update {name, version, spec?}`, `/remove {name}`, `GET /plugins/versions?name=` | dsh's plugin manager results; `application: restart-required` → applies on restart; answer has restart_pending, request_id |
| `GET/POST /approvals {default?, session_id?, mode?, allow_tool?, reset_allow?}` | approval modes: {approvals:{default, sessions{id→ask\|edits\|full}, allow{id→[tools]}}} (approvals.go; the plugin reads the file on each gated call) |
| `GET /web[?session=ID]` | browser access: {success, url (login link + `#antigem-session=ID`), origin, port}; {web_enabled:false} when off; {restart_required:true} when it was just turned on while a reply runs |

## Notifications, banner and the floating pet (attention feed)

dsh chats are in the bridge's attention feed like Claude/OpenCode/Codex chats (`GET /api/attention`, `"type":
"attention"` messages on the bridge's main `/ws`, `POST /api/attention/answer`), agent name **`dsh`**:
`working` (turn started) with the current step (run / read / edit / search / web / agent / plan / tool from each
`tool/call`; MCP as `server · tool`), waiting items (approvals; questions — a single one-choice question with 2–4
options carries `options`; plan reviews as kind `plan` with the plan text), then `done` (with the last answer as
`final`), `error` (the provider's message) or `stopped`; dsh exiting stops its working chats. Subagent chats are left
out. Answers from outside the chat: approval `approve`/`deny`; question `answer` with one of its options; plan
`approve` (approve) or `deny` (keep planning, `message` as the note). Phone-tested: question waits with its options,
answered through `/api/attention/answer`, chat ends `done` with the answer.

**App work (phase 4):** `data/attention/AttentionHub.kt` — `agentOf("dsh") → AgentKind.DSH`, `bridgeName(DSH) →
"dsh"`, `canAnswerOutside`: dsh questions with options (like Claude) and dsh plans; notifications / banner / pet open a
dsh chat by id (root ids `session-…`).

## Event stream (`/ws`)

- `{"type":"bridge_state","event":"attached|starting|spawned|exited|installed","state":{running, starting,
  generation, buffer_start, next_seq, pending[], statuses{}},"error"?}`
- `{"type":"bridge_line","seq":N,"key"?,"data":<JSON-RPC message>}` — notifications `session.event {sessionId,
  event:{type, seq, time, data}}`, `session.status {sessionId, status}`, `subagent.started|finished`,
  `user-question.cancelled`, `antigem/request-resolved {key}`; requests `user-question/ask`, `approval/request` (with
  `key`). Reconnect with `?since=<last seq+1>`; if `buffer_start` is past it, reload the chat from `/transcript`.
- `{"type":"bridge_live","data":{"method":"antigem/stream","params":{"items":[…]}}}` — never replayed. Items:
  `{sessionId, type: start|end}`, `{…, type: text|reasoning, text}` (deltas), `{…, type: block, blockType}`,
  `{…, type: tool, callId, name, argsSoFar}` (tool call while written, ~0.7 s before `tool/call`), and plugin progress
  `{type: plugin, event: install-state|install-log|update-state, requestId, phase?, step?, stream?, output?}`.

## Facts the app needs (beyond 01-study.md)

- **Live `event.seq` is the log's seq**: merge history (`/transcript`) and live events by seq.
- Live `user/message` kinds `runtime-context`, `skill-catalog`, `time-context` must be hidden (the transcript route
  already drops them); `working-directory` (wd change notice) is hidden too. Other events seen: `model/selection`,
  `agent/inbox/spliced`, `working-directory/change`, `permission/preset`, `sandbox/mode`, `approval/policy`.
- MCP tools are named `mcp__<server>__<tool>`. Exit codes come from `job/settled.data.detail` ("exit code: N").
- A new chat is created in the bridge's cwd (its folder slug); set its working directory first
  (`session/working-directory/set`) and its model (`POST /model`).
- Turn errors carry the provider's message, e.g. `model_not_found`, Anthropic `"thinking.type.enabled" is not
  supported` → error card text.
- A chat continued in the browser shows up live on `/ws` (same process).

## Decisions for the screens

- **Providers page**: built-in providers (24, ids from pi-ai) with key fields; custom provider editor with API type
  (OpenAI chat completions / OpenAI Responses / Anthropic / Gemini), base URL (Anthropic with or without `/v1`; Gemini
  `…/v1beta`), key (optional: local servers get a placeholder), headers, Fetch models, Test, per-model context / max
  output / images / efforts, compat switches. **Anthropic-type providers need an "Adaptive thinking"
  (`compat.forceAdaptiveThinking`) switch** for newer Claude models; recommend the built-in Anthropic provider for
  Anthropic's own API (it knows each model).
- **MCP page**: stdio (command, args, env, cwd) or streamable HTTP (url, headers), on/off; the app's own servers
  (`network_mcp`, `android_automation_mcp` on `127.0.0.1:8768` with `X-Device-Id`) work.
- **Plugins page**: list (hide `managed` and `unsupported`), switch shipped bundles, install by npm name / GitHub /
  URL with the live log, update, remove; show "applies after restart".
- **Browser chip** in dsh chats: dialog "Open in app browser / your browser / copy link". Off → offer to turn on
  (`POST /config {web:true}`); `restart_required` → ask before `POST /restart` (it stops a running reply).
- Install page: say "about 6 minutes, 1.1 GB" before installing; show the job log.

## Open items

- The bridge logs the first 300 chars of a failed request's body (all agents): a failed call carrying a key logs it.
  Masking key fields was offered, not done.
- Not tested: approvals, `/kill-job` alone, a keyless local server, real Gemini, a 100+ turn chat, a real phone
  browser (phone was locked), new chats started in the browser, bridge on a PC/server (browser access would need a
  proxy), install speed (6 min).

## Phone test setup

- Dev app `ai.antidev` (debuggable, `run-as` works). Bridge: `adb shell ps -A -o PID,ARGS | grep agy_ide_bridge`
  → `--token <t> -p 1238`; `adb forward tcp:18238 tcp:1238`; header `x-ag<t>_9qx: 1`.
- New bridge: `GOOS=android GOARCH=arm64 CGO_ENABLED=0 go build -ldflags="-s -w"`, `run-as … cat >
  files/usr/bin/agy_ide_bridge.new`, mv, `kill <pid>`; **in a separate adb call** `setsid sh
  files/usr/tmp/start_bridge.sh &`. The bridge's exit stops dsh.
- On the phone: dsh 0.2.2-rc.5 installed; config has the Sail custom provider (DeepSeek V4.1 Flash, the user's key)
  and an OpenRouter key; chats "File tools demo with calc.py", "Describe attached picture…", "Call network MCP…";
  test folder `~/dsh-p2test`. Sail sign-up credits are rate-limited: space requests.
- The phone has a secure lock: UI tests need the user to unlock it.
- Rules: no Gradle run without the user's OK (then `:app:compileDebugKotlin` only, never release/install unless asked);
  ChatScreen content lambdas are at the JVM capture limit (no new captured locals); performance first (old phones);
  new UI text through `L.*` / `en.json`.
