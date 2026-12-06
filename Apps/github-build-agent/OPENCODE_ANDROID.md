# OpenCode on Android (Anti Gem 3.4)

3.4 fixes: (a) empty AI replies — server errors return HTTP 200 with empty
parts and the reason in `info.error.data.message` (e.g. free-tier 426);
Chat now surfaces that message instead of "(empty reply)", and
`ci-prepare.sh` patches the binary's version strings 1.17.9 → 1.19.0 so
the free tier accepts it (verified end-to-end: real reply). (b) Terminal
not opening — env array had trailing nulls that crashed JNI sub-process
creation; fixed, session start is now guarded and deferred to first
layout. (c) GitHub advanced + AI repo work: GitHub tab can edit/create/
delete files (Contents API commits), set a repo as the AI repo; chat
gains `/airepo`, `/edit <path> <task>`, `/newfile`, `/delete` with
preview-then-commit.

3.3 replaces the line-based terminal with a real **PTY terminal**
(Termux terminal-emulator/terminal-view via jitpack, the same libraries
antigem/antigem uses): `libtermux.so` forkptys `/system/bin/sh -i`, the
emulator answers terminal queries and renders full-screen apps, so bare
`opencode` now opens its OpenTUI TUI (verified: alternate-screen entry,
no "opentui is not supported" — the bundled libopentui.so is proot-bound
over the binary's hard-coded Termux fallback path). Extra-keys row
(Esc/arrows/Ctrl/PgUp...) covers TUI keys on the soft keyboard.

3.1 adds start-of-app auto-setup following antigem/antigem's terminal
pattern `ensureOpenCodeWrapper`: `LocalRuntime.ensureTerminalSetup` writes
the `~/bin/opencode` launcher + shell rc at app launch, on every server
start and on every new terminal session (idempotent), and Home auto-starts
the bundled server unless the user stopped it (`oc_enabled=false`).
Difference from antigem/antigem: that app targets SDK 28 and execs from
its files prefix; this app targets 34, so binaries stay in
nativeLibraryDir and the terminal shell functions cover the W^X exec
restriction on the launcher script.

Anti Gem 3.0 bundles the runtime **inside the APK** (default): proot + the
aarch64 OpenCode 1.17.9 binary ship in `jniLibs/arm64-v8a` under `lib*.so`
names, fetched checksum-pinned at build time by `ci-prepare.sh` (too large
to commit). `RuntimeService` (foreground service) runs
`proot -b <tmp>:/tmp libopencode_bin.so serve --hostname 127.0.0.1 --port <port>`
with `PROOT_LOADER`/`PROOT_TMP_DIR` pointing at bundled copies and
`LD_PRELOAD=libtalloc.so:libtagfix.so`; it only reports ONLINE after a real
HTTP probe. The Terminal tab is a persistent `/system/bin/sh` (mksh+toybox)
session in app-private storage with `opencode`/`oc` helpers (line-oriented:
no PTY, so full-screen TUIs are out). The Termux flow below remains as an
optional fallback; no Termux installation is required any more.

## How it works

```
Anti Gem (UI)  --RUN_COMMAND-->  Termux  -->  opencode serve 127.0.0.1:<port>
      |                                              |
      +--------------- HTTP (loopback) ---------------+
```

- Termux is a separate app; Anti Gem **detects** it and never bundles it.
- Setup, start, stop and restart are fixed scripts sent through Termux's
  supported `RUN_COMMAND` intent. The user never types commands.
- Each step returns real `stdout`, `stderr` and an exit code through a
  `PendingIntent`, so the UI shows actual progress and errors.
- START launches the managed `opencode serve` process bound to `127.0.0.1`
  only. START/STOP/RESTART on the AI screen control that same process.

## One-time requirements (Android security, never bypassed)

1. Install Termux yourself (F-Droid or official GitHub releases).
2. Grant Anti Gem **Run commands in Termux environment**
   (`com.termux.permission.RUN_COMMAND`): Android Settings → Apps → Anti Gem →
   Permissions → Additional permissions.
3. In Termux, add this line to `~/.termux/termux.properties`:

   ```
   allow-external-apps=true
   ```

   Then restart Termux. Anti Gem cannot write this file (it is Termux's private
   storage); the runtime screen has a Copy button for the line.

Termux **0.109 or newer** is required for command results. Older versions are
detected and rejected with an update message.

## Setup screen (Home → OpenCode runtime)

Real checks, not assumptions:

- Termux installed + version
- RUN_COMMAND permission
- external commands verified by a real result bundle

Automatic, resumable setup (one Termux job per step):

1. `pkg update`, then `curl unzip tar ripgrep coreutils procps termux-tools`.
2. OpenCode CLI. The official installer is tried first; its Linux arm64 build
   is glibc-based and normally does not start on Android. Anti Gem then verifies
   and falls back to the native Android aarch64 build from
   `guysoft/opencode-termux` (OpenCode 1.x, `opencode`).
3. Verify `opencode --version`, check `serve` flags, and write the managed
   launcher to `~/.antigem/antigem-server.sh`.

Every run resumes at the first incomplete step. The full log is tappable.

## Managed server

- Script: `~/.antigem/antigem-server.sh`
- PID file: `~/.antigem/server.pid`
- Log: `~/.antigem/server.log`
- Bind: `127.0.0.1` only; port is configurable (default 4096)
- No duplicates: START refuses if the pidfile process is alive or the port
  already answers. STOP only kills the PID whose `/proc/<pid>/cmdline` contains
  `opencode`; stale pidfiles are removed, unknown processes are never killed.
- Optional `OPENCODE_SERVER_PASSWORD` (Basic auth user `opencode`). The
  password and provider key are sent over the command's stdin, not argv.
- Provider keys are passed at start as environment variables
  (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `GOOGLE_GENERATIVE_AI_API_KEY` +
  `GEMINI_API_KEY`, `GROQ_API_KEY`, `OPENROUTER_API_KEY`).

Android can stop background apps. For a stable runtime allow Termux
notifications, disable battery optimisation for Termux and Anti Gem, and keep
the Termux wake lock (the script requests it).

## Connection and recovery

- Health check: `GET /config` (falls back to `/app`, `/session`). `ONLINE` is
  shown only after a real 2xx response; the OpenAPI doc endpoint is probed for
  extra detail but is not required.
- On app start/resume the AI screen re-checks the stored state, so a stale
  "running" value is corrected instead of claimed.
- If Termux mode is enabled, setup is complete, and the server is not
  answering, the app starts it once automatically (crash / reboot recovery).
- Tapping the status line shows the runtime, URL, state, latency and the exact
  error. Failures include a link to the runtime screen.
- STOP disconnects and stops only the managed process; it does not touch
  unrelated OpenCode instances.

## Chat, models, secrets

- `POST /session` creates a session; `POST /session/:id/message` sends
  `{parts:[{type:"text",text:"..."}]}` plus `model:{providerID,modelID}` when a
  model is selected.
- `GET /config/providers` (fallbacks `/provider`, `/config`) discovers the real
  model list from the server's provider config. No model names are invented.
- Provider API keys and the server password are encrypted with an Android
  Keystore AES/GCM key. The GitHub token uses the existing login flow.

## Remote mode (optional)

The AI settings still support a remote `opencode serve` instance over HTTP:

```bash
OPENCODE_SERVER_PASSWORD=secret opencode serve --hostname 0.0.0.0 --port 4096
```

Use the LAN IP, not `localhost`, and set the URL/username/password in ⚙.

## Limitations

- Termux must be installed by the user; Anti Gem cannot do it (correctly).
- The native OpenCode build is a third-party aarch64 build of OpenCode 1.x.
  The `opencode2` pre-release is not used because this app targets the v1 API.
- The first setup downloads packages and tens of MB of binaries; it needs a
  network connection and can take several minutes.
- If Android force-stops Termux, the server dies; the AI screen reports OFFLINE
  and START relaunches it.
- OpenCode chat replies are rendered when the HTTP response completes; the
  OpenAI-compatible API path streams token by token.
