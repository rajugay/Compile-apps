# GitHub Build Agent (Android app)

An installable Android app that does the whole APK pipeline **on your phone**, inside **your own GitHub account**:

1. **Log in** with a GitHub token (easiest) or with GitHub device login.
2. The app creates a **private** repo `<your-login>/compile-apps-builds` and seeds it with the universal build workflow (private, so your source is not published).
3. Pick a **ZIP or folder** with your Android project (native Gradle, Flutter, React Native, Capacitor, Cordova).
4. The app uploads it, triggers the GitHub Actions build, shows live progress in the app, and **automatically saves the finished APK to `Downloads`**.

## Login (pick one)

### Option A — token (2 minutes, works immediately)

1. Open the app → **Create a token (opens GitHub) ↗**. The link is prefilled with the right scopes:
   `https://github.com/settings/tokens/new?scopes=repo,workflow&description=Compile%20Apps%20Build%20Agent`
2. Set an expiry (e.g. 90 days) → **Generate token** → copy it.
3. Paste it into the app → **Login with token**.

The token needs the **`repo`** and **`workflow`** scopes (private repo + workflow files).

### Option B — GitHub device login (no token typing)

1. Open https://github.com/settings/developers → **OAuth Apps** → **New OAuth App**.
   - Name: `Compile Apps Build Agent`
   - Homepage URL: `https://github.com/rajugay/Compile-apps`
   - Callback URL: `https://github.com/rajugay/Compile-apps`
2. **Create application** → **Enable Device Flow**.
3. Copy the **Client ID**, paste it into the app, tap **Login with GitHub (device code)**.
4. The app opens https://github.com/login/device with the code copied to your clipboard.

## Use

- **STEP 2** → **Select ZIP** (your project archive) or **Select folder** (the project directory; heavy caches like `.git`, `build`, `node_modules` are skipped).
- **STEP 3** → **Upload + Build + Download APK**.
- Watch the status line and log. When the build finishes, the APK is saved to **Downloads**; open Files → Downloads to install it.

## Notes and limits

- Source archives up to **60 MB** (GitHub Contents API limit with base64 encoding).
- The first build installs the Android SDK packages it needs, so it takes longer (≈10 min). Later builds are faster.
- The repo is private; Actions minutes come from your GitHub plan's free quota (2000 min/month on Free).
- The token is stored only in the app's private SharedPreferences and is sent only to GitHub. Log out by clearing app data.
- The log shows each stage: upload → import → build queued → build running → download. Keep the app open while it runs.
- If Actions are disabled in the new repo, open the repo → **Settings → Actions → Allow all workflows**.

## Build it yourself

This project is built by the same universal workflow:
`Actions → Build Android Project (Manual)` with `project_path = Apps/github-build-agent`, or just push it (the changed-project workflow builds it).

- AGP 8.5.2, Gradle 8.7, compileSdk 34, minSdk 24, JDK 17.
- No third-party libraries: only Android framework + `org.json`.

After login the app opens a light-theme GitHub browser (`GitHubActivity`): profile,
repositories with search, code/file browser, Actions runs with re-run/cancel, issues,
pull requests with merge, and commits. The **Builder** tab keeps the one-click APK flow.

CI produces the artifact `apk-Apps-github-build-agent-debug` (debug-signed, installable).

## Anti Gem shell (v2.1)

The app is now one unified shell with bottom navigation on every screen:
**Home · AI · Terminal · Projects · GitHub**.

- **Home** – device/arch/storage summary, setup health (GitHub, AI provider, Termux),
  quick actions and the last APKs with a one-tap **Install** button.
- **AI** – chat sessions (☰), model picker, streaming replies, provider settings,
  and **openCode server mode**: point the app at `opencode serve` on your PC
  (`OPENCODE_SERVER_PASSWORD=… opencode serve --hostname 0.0.0.0 --port 4096`)
  and the chat talks to the real OpenCode HTTP API (`POST /session`,
  `POST /session/:id/message`, HTTP basic auth).
- **Terminal** – real `/system/bin/sh` commands with ANSI colours, command history
  (↑/↓, persisted), working directory, and the Termux bridge for the opencode CLI.
- **Projects** – the ZIP/folder → GitHub Actions → APK pipeline, build log and
  recent-build history.
- **GitHub** – profile, repos, code, Actions (re-run/cancel), issues, PRs, commits.
- Light theme by default, dark theme in **⚙ → Switch theme**.

### Honest limits

- `opencode` itself is a Node.js/Linux CLI; it cannot execute inside the APK sandbox.
  The supported on-device route is **Termux** (the app can download it and copy or run
  the `@nemoobc/opencode-termux` setup command), or run `opencode serve` on a PC and
  use the AI tab's OpenCode server mode.
- The terminal runs each command through `sh` and shows real output; it is not a PTY,
  so full-screen interactive programs (`vim`, `top`) are not supported.
- APKs are built on GitHub Actions, not locally on the phone.
- Termux setup and the Android APK installer always need the user's confirmation;
  Android does not allow an app to install or command another app silently.
