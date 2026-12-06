# 05 · App wiring: every place a 6th agent goes

`AgentKind` (`domain/model/AgentKind.kt`) gets `DSH` after `LOCAL`. **Best checklist: commit `ae71cde3` (added
LOCAL, 35 files)** — `git show --stat ae71cde3`; a new agent touches nearly the same set. Paths below are under
`app/src/main/java/ai/antigem/`; line numbers as of `643c8e25` (approximate).

## Compiler-checked (`when` over `AgentKind`)

The build fails until each has a DSH branch:

`data/debug/Troubleshoot.kt` (~:56 `Kind`, ~:288, ~:690) · `data/homescreen/HomeIcons.kt` (~:25-38) ·
`data/jarvis/JarvisDriver.kt` (~:39-154) · `data/jarvis/JarvisTasks.kt` (~:181-510) ·
`data/jarvis/JarvisController.kt` (~:569, ~:1580, ~:1776-1886) · `data/jarvis/JarvisMcp.kt` (~:813, ~:1339) ·
`data/jarvis/JarvisSkill.kt` (~:406) · `data/memory/MemorySync.kt` (~:120-128) ·
`data/skills/AgentSkillsClient.kt` (~:105) · `ui/agents/AgentStatusUi.kt` (~:320) · `ui/components/AgentPicker.kt`
(~:57-71, ~:132-138) · `ui/drawer/ChatHistoryDrawer.kt` (~:874, ~:1719) · `ui/jarvis/JarvisSettingsScreen.kt` (~:157) ·
`ui/settings/SetupWithAiDialog.kt` (~:62-135) · `ui/settings/AgentSkillsPanel.kt` (~:92) ·
`ui/settings/SettingsDialog.kt` (~:1102).

## NOT compiler-checked (if/else chains, lists, strings) — easy to miss

- **`ui/chat/ChatViewModel.kt`** — the risky one:
  - backend instance + `isDshActive` / `isDshEnabled` (~:66-123), `applyAgents` start/stop (~:130-170);
  - `byAgent(agy, claude, openCode, codex, local)` (:176) takes exactly 5 flows → add a 6th;
  - startNewChat, selectConversation, conversations, delete, fork, selectModel, `dispatch`, `hiddenPlacement`
    (global context front/after/hold, ~:764-786), regenerate, edit, `loadDshMessages`, rename, archive, stop, queue,
    `refreshQuotas`;
  - **approve / reject / choices (~:957-971): if/else chains whose last branch is AGY** — a missing DSH branch sends
    dsh answers to AGY silently;
  - `allConversations` (~:1033), `messages`, `backendOf` (~:1106), startup (~:1880), skills-changed (~:1900),
    bridge reconnect (~:1922).
- **`ui/chat/ChatScreen.kt`**: `isAgyChat` means "none of the others" (:408) → add `!isDshChat`; status entry
  (~:870-900), app slash commands (~:910), "/" menu (~:1154, ~:3034-3080), model name, `waitingForUser` (~:1551),
  current model (~:1555-1590), subagent chat opening by id prefix (~:1733, see 04-chat.md), setup prompt
  (~:2643-2714), spinner colour, approval panel (~:3324-3366), controls strip (~:3404-3440), isOnline / isAuth /
  offline text (~:3487-3510), send + app commands (~:3526-3560), voice (~:3574-3580: use the Android dictation like
  Codex/OpenCode), model sheet (~:3659), SettingsDialog arguments (~:3864), edit/rewind wording (~:4010-4065: hidden
  for dsh).
- Bridge start flags: `data/agent/AgentPreferences.kt` (:57-60 → `--no-dsh`), `data/local/LocalServerManager.kt`
  (:299 `--dsh-bin` if ever needed), `data/remote/RemoteServerManager.kt` (~:487).
- Backups: `data/local/ChatBackups.kt` (:18 list → `DSH("dsh", AgentKind.DSH, listOf(".dsh"))`), plus
  `scripts/backup_chats.sh` and `scripts/restore_chats.sh` (`agent_paths`). Exclude `~/.dsh/cache`.
- Home screen: `data/homescreen/HomeAction.kt` (:24-42, `NEW_DSH`), widgets use `AgentKind.entries` otherwise.
- `ui/agents/AgentsSetupUi.kt` (~:66-92), `ui/agents/AccountsUi.kt` (~:175-184, ~:328, ~:355-414),
  `ui/agents/AgentStatusUi.kt` (~:186, ~:219, ~:414 → `dshStatusEntry`).
- `ui/settings/SettingsDialog.kt`: `SettingsSection` (~:125-140) and ~:357-395, ~:476, ~:857-880, ~:994.
- `ui/chat/PromptNavigator.kt` (~:173) — prompts chip in the dsh controls strip.
- `ui/drawer/ChatHistoryDrawer.kt` (~:1741).
- Jarvis: `JarvisMcp.kt` agent lists in tool schemas (~:127-277, ~:786, ~:1171-1184, ~:1302, ~:1360, ~:1389, ~:1474),
  `JarvisSettingsScreen.kt` (~:110, ~:177, ~:187, ~:255-283), `JarvisController.kt` (~:1895).
- `data/egm/EgmManager.kt` (~:701): each agent's subagent tool name → `subagent` for dsh.
- i18n: every new text in `app/src/main/assets/i18n/en.json` and used through `L.*`; state labels as lambdas.
- Accent colour (`ui/components` `DshAccent`), agent icon, `HomeIcons` colour.

## New dsh screens (`ui/dsh/`)

Settings → DeepSeek Harness, pages like Codex/OpenCode (`ui/codex/CodexSettingsScreen.kt`,
`ui/opencode/OpenCodeProvidersPage.kt`, `ui/codex/CodexMcpPage.kt`):

| Page | Content |
|---|---|
| Provider & model | built-in providers (key field, "get a key" link), **custom OpenAI-compatible providers** (name, base URL, key, "Fetch models", model list with context / images / efforts, compat switches: store, reasoning effort), default model, effort, max output tokens, model titles on/off |
| Permissions | Android: "Full access" (explained: no sandbox on Android); chroot: same at first |
| MCP servers | shared presets (REA, browser, network…) + own servers; on/off switches (see agent toggles) |
| Skills | the shared skills panel (`AgentSkillsPanel`, GitHub install) for `dsh` |
| Server & install | install / update (pinned version shown) / remove, status, node + ripgrep check, restart / stop, log |

Chat UI: `DshControlsStrip` (model + effort, plan toggle, context meter, prompts chip), `DshModelSheet` (models by
provider, image icon, effort picker), `dshApprovalItems`. Old branch files `ui/dsh/*.kt` are a layout reference only
(not i18n'd, old APIs).

## Shared features that must include dsh

| Feature | Where | Note |
|---|---|---|
| On/off switches for skills / MCP / plugins | agent toggles code (see Codex `setMcpEnabled`) | dsh has no plugin marketplace in the SDK; skills + MCP only |
| Repo install of skills | `data/skills/AgentSkillsClient.kt` + bridge `agentskills.go` | folder `$DSH_HOME/skills` |
| Agent memory | `data/memory/AgentMemory.kt`, `MemorySync.kt`, bridge `pkg/memory/history.go` | |
| Global context / prompt expansion | `ChatViewModel.hiddenPlacement` | slash commands must stay first in the text block |
| Checkpoints | `ProjectCheckpoints.beforeTurn` / `bind` | unchanged API |
| Troubleshoot | `data/debug/Troubleshoot.kt` + bridge `debug_report.go` | dsh status, versions, last log lines |
| Chat backups | `ChatBackups.kt` + scripts | `~/.dsh` minus caches |
| Home actions / widgets | `HomeAction.kt`, `HomeIcons.kt` | |
| Jarvis (drive dsh chats) | Jarvis files above | `createChatNow`, `rememberChoices`, `skipQuestions` |
| EGM reviews | `EgmManager.kt` | subagent tool name |
| Voice dictation | ChatScreen voice flags | Android dictation like Codex |
| REA / MCP presets | MCP page | generic, connected through dsh's own MCP config (agent-neutral rule) |
