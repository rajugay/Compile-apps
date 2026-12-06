https://rajugay.github.io/compile-apps-dashboard/







# My-Android-Projects

One workspace for Android games/apps with automatic project detection and independent GitHub Actions APK builds.

## ONE-CLICK BUILD (recommended)

1. Put your Android project source inside **`here you can put your source/`** (either the project contents, or a project subfolder).
2. GitHub → **Actions** → **Build Android Project (Manual)** → **Run workflow** → click the green **Run workflow** again.
3. You do **not** fill anything: the 4 inputs are prefilled, and `module`/`build_task` are auto-detected from the folder.
4. Download the APK from **Artifacts**.

The old `Apps/video-editor` copy was removed from this workspace. Your original project at `/storage/emulated/0/Music/video editor` was not touched.

## PHONE APP (optional, easiest)

`Apps/github-build-agent/` is an installable app that does everything from the phone:

1. Log in with your GitHub account (token, or device login).
2. After login it opens a **light-theme GitHub browser**: your profile, repositories,
   search, **+ New repository**, code/file viewer, Actions runs (re-run / cancel), issues,
   pull requests (merge) and commits.
3. **Chat** tab: assistant connected to GitHub Models (uses the same GitHub token) with
   side buttons for Chat / Repos / Build / Terminal.
4. **Terminal** tab: real on-device shell (`help`, `newrepo`, `repos`, `open`, plus
   `pwd`/`ls`/`cat`…). opencode itself is a Linux/Node CLI and cannot run inside an
   Android app sandbox.
5. The **Builder** tab is the one-click APK flow: it creates a **private** repo
   `<you>/compile-apps-builds`, uploads a ZIP **or folder**, builds, and saves the
   **APK to `Downloads`**.

Install the built APK: `Builds/GitHubBuildAgent-1.5-debug.apk` (also copied to `Download/GitHubBuildAgent-1.5-debug.apk`). Updates install over older builds (same debug signing key).

The private repo `rajugay/compile-apps-builds` already exists and is seeded, so the first login is instant.

## Structure

```
My-Android-Projects/
  .github/workflows/
    build-project.yml          # Manual: pick a project and build APK
    build-all-changed.yml      # Optional: build changed projects on push
  Apps/                        # Android apps (native/Flutter/RN/Capacitor/Cordova)
  Games/                       # Games
  Websites/                    # Web-wrapper projects
  Other/
  Incoming/                    # Drop source ZIPs here (optional)
  Builds/                      # Local staging (gitignored)
  Shared/scripts/
    detect_android_project.sh  # Detects type/root/module/versions
    resolve_android_env.sh     # Picks compatible JDK/SDK/NDK
    import_zip.sh              # Import a source ZIP into the workspace
  tools/
```

## Manual build (GitHub Actions)

1. Push this workspace to GitHub.
2. Open repo → **Actions** → **Build Android Project (Manual)**.
3. Click **Run workflow**.
4. Inputs are already prefilled:
   - `project_path` = `here you can put your source`
   - `build_type` = `debug`
   - `module` = empty → auto-detected (usually `app`)
   - `build_task` = empty → auto-detected (`:app:assembleDebug`)
5. Wait for green ✅, then download the APK artifact from the run.

The workflow builds **only the selected project** (independent builds).

## Add a new project (folder)

Copy your project into `Games/` or `Apps/` (keep it in its own folder), commit and push, then run the manual workflow with its path.

## Add a project from a ZIP (source zip)

On-device (Termux/AntiGem terminal):

```bash
cd /storage/emulated/0/My-Android-Projects
bash Shared/scripts/import_zip.sh "/sdcard/Download/your-project.zip" Apps your-project-name
```

- Category: `Games`, `Apps`, `Websites`, or `Other`
- The script extracts the zip, copies it into the workspace, and runs detection.
- It **does not delete** the zip and **does not overwrite** an existing project (unless you set `OVERWRITE=1`).

Then commit & push, and build it via Actions:

```bash
git add Apps/your-project-name
git commit -m "Add project: Apps/your-project-name"
git push
```

## What the detector supports

- Native Android (Gradle, Groovy or Kotlin DSL)
- Flutter (`android/` project)
- React Native (`android/` project)
- Capacitor / Cordova (`android/` or `platforms/android`)
- Other projects with a valid Gradle Android build (manual root/module may be needed)

It reads Gradle wrapper/AGP/SDK/NDK/JDK needs from project files and uses compatible versions (no blind upgrades).

## Signed release (optional)

`release` build works only if the project has signing configured. You can provide signing via repo secrets and a `keystore.properties`/Gradle signing config in the project. The workflow never prints secrets.

## Notes

- Paths with spaces are supported.
- The workflow installs compatible Android SDK packages (and NDK when needed for old AGP).
- Original source projects are never deleted by the scripts.

## Local Build Dashboard (web UI)

A local web dashboard is included — no token is stored by the app; it uses your already logged-in GitHub CLI (`gh`).

Start it:

```bash
cd /storage/emulated/0/My-Android-Projects
python3 tools/dashboard/server.py
```

Then open **http://127.0.0.1:8787** in a browser on this device.

Features:
- Lists projects found in `Apps/`, `Games/`, `Websites/`, `Other/`
- Triggers the manual GitHub Actions build for a selected project
- Shows recent GitHub Actions runs and artifact download links
- Imports a source ZIP into the workspace (with optional overwrite)

If you want a different port: `PORT=9000 python3 tools/dashboard/server.py`

## Repository visibility

`https://github.com/rajugay/Compile-apps` is now **public** so the online dashboard can list projects, runs and artifacts without a token. Source code is public — do not put signing keys, keystores or API secrets in this repo (they are gitignored).
Build triggering still requires authentication: use GitHub's own "Run workflow" UI (your GitHub login) or a PAT entered in the dashboard browser.

## Any user can build with their own GitHub login

The online dashboard (https://rajugay.github.io/compile-apps-dashboard/) has a **Login with GitHub → Run build** button. It opens GitHub's own login page and then the manual workflow page. Each person signs in with their own GitHub account — no shared token is involved.

Important: GitHub only lets a user dispatch a workflow in a repo where they have **write access**. Therefore:
- Collaborators of `rajugay/Compile-apps` can build there directly.
- Everyone else can click **Fork to my account**, set the dashboard's repository field to their fork (`their-user/Compile-apps`), and build in their own fork with their own login/token.

For dashboard-button triggering, each user enters their own PAT in the browser (stored only in that browser). Project/runs/artifact reads need no token because the repo is public.

## Build inside the logged-in user's own account

The **Build in my own account (fork + build)** button in the online dashboard does this automatically using the user's own GitHub token (entered in their browser only):

1. Identifies the user via `GET /user`.
2. If `<user>/Compile-apps` does not exist, creates a fork with `POST /repos/rajugay/Compile-apps/forks`.
3. Switches the dashboard repository to that fork and dispatches `build-project.yml` there.

Result: the project files and APK artifacts live in **that user's account**, not in `rajugay/Compile-apps`. If the fork's Actions are disabled, enable them under fork Settings → Actions → Allow all workflows and retry.

## Full OAuth login (no PAT) — Cloudflare Worker

`tools/dashboard-oauth/` contains a self-hosted Cloudflare Worker that serves the dashboard and handles GitHub OAuth web flow. Users log in on github.com with their own account (no PAT typed anywhere); their token lives in an HttpOnly cookie. See `tools/dashboard-oauth/README.md` for GitHub OAuth App + `wrangler` setup.

It is not deployed here because deployment requires the owner's Cloudflare login and a GitHub OAuth App client secret.
