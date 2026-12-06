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
