# 06 · Phases, phone tests, risks

Each phase ends with a test on the phone (debug app `ai.antidev` over adb, `run-as`), never only a compile. Models for
tests: a DeepSeek key, or a custom OpenAI-compatible key (Sail worked; space requests ~40 s on sign-up credits),
OpenRouter free models as a fallback (50 requests/day).

| Phase | What | Done when |
|---|---|---|
| 0 Study | runtime + protocol study on the phone | **done 2026-12-02** (01-study.md) |
| 1 Runtime + install | bridge `install.go` / `runtime.go`: Termux deps, pinned npm install, sharp wasm, the fixes with their checks, launcher, remove; `GET /status`, `/cli/*` | install from a bridge call on the phone; `dsh --version` from the terminal launcher; a broken fix check refuses the install |
| 2 Bridge core | `manager.go`, `handlers.go`, `config.go`: process, JSON-RPC, resume-before-use, event buffer + WS replay, pending questions, companion plugin v2 (cancel + jobs, killJob, models with efforts, tool deltas), profile patch with built-in + custom providers + MCP | with curl/websocat on the phone: prompt → events; question answered; cancel kills a `sleep 40`; model switch; models list has efforts; restart + resume; custom provider works |
| 3 Chats on disk | `sessions.go`: list, paged transcript, attachment route, rename/archive/delete, meta | list works with dsh stopped; `tail`/`after_seq` correct on a long chat; a sent image comes back |
| 4 App backend | `data/agent/dsh/`: client, backend, transcript (04-chat.md), `AgentKind.DSH` + the compiler-checked places (05-app-wiring.md) so it builds | the phone checklist below passes |
| 5 Screens + wiring | settings pages, model sheet, controls strip, all non-compiler places, i18n | install, keys, custom provider, MCP, skills all from the UI; no dsh action reaches AGY |
| 6 Shared features | toggles, memory, backups, Troubleshoot, home actions, Jarvis, EGM, voice | each feature tried once with a dsh chat |
| 7 Chroot | Ubuntu Node ≥ 24.22.3, official prebuilds, link check | chroot build: same checklist |
| 8 x86_64 | Termux Node x64 + same fixes | emulator: same checklist |
| 9 Optional | "Ask before running" hook; goal chip; action cards; changed-files card | as decided then |
| — Version bump | new dsh version: install in a study folder, run the checklist, update the pin + 01-study.md | checklist passes |

## Phone checklist (phase 4 onward, and for every dsh version bump)

1. New chat in a project folder; a prompt that lists files, reads one, greps, writes, runs `python3`, edits, writes
   a todo list → every card right (edit diff, read line numbers, grep matches, exit code), live reasoning, title.
2. Image prompt → model describes it; reopen the chat → the image is still shown.
3. Question tool → card docks, answer goes back, reply continues.
4. `/plan <task>` → plan card, plan review question, Approve → work continues; `/plan off`.
5. Subagent → card links to the child chat; "finished" notice; parent answers.
6. `sleep 40` + Stop → turn stops **and** the shell job is gone (no "finished" notice later).
7. `/compact` → summary message.
8. Switch model / effort mid-chat → next reply uses it; "Switched to model" divider.
9. Kill the app / restart the bridge → chat list before dsh starts; open a chat → history; send → resumed.
10. A long chat (100+ turns) opens fast (paged), scrolling loads older turns.
11. MCP server (REA or browser) tools appear and run.
12. A skill installed from GitHub appears in the "/" menu and runs.
13. Errors: wrong key, rate limit (429 retry line, then error card), no network.

## Risks

| Risk | Plan |
|---|---|
| dsh changes internals the fixes or the companion plugin use (it releases every few days, pre-1.0) | pinned version; fix checks refuse unknown versions; version bump only through the checklist |
| Termux `nodejs` updates to a Node dsh does not support | check the Node version before start; clear message; if needed fall back to the official Node tarball (old branch code, glibc loader) |
| Install size 1.1 GB and 4+ minutes | say so before installing; delete npm cache; one version kept |
| ~300 MB RAM while running, 11–16 s start | start on first use, stop when idle for a long time (setting), start in background when the app opens a dsh chat |
| ~10k input tokens per request | prompt cache helps (DeepSeek ~95 %); show token use; model titles can be turned off |
| No sandbox on Android → no real approvals | explained in Permissions; optional Ask hook later |
| Shell jobs survive Stop | companion plugin kills the session's jobs |
| Rate-limited / free keys | retries are visible ("Retrying 2/5"), clear error cards with the provider's message |
| Termux mirror 404s during `pkg install` | visible install log; retry button |
| Hard links inside the chroot | tested in phase 7; the preload stays loaded |
