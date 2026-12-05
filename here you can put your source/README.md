# HERE YOU CAN PUT YOUR SOURCE

Put your Android project source **inside this folder** and click **Run workflow** — the 4 inputs are already filled for you.

## What to put here

Either:
- copy the **contents** of your Android project directly here (`gradlew`, `settings.gradle`, `build.gradle`, `app/`, …), or
- copy your whole project folder inside here (e.g. `here you can put your source/my-game/`).

The workflow detects the Android root, module, Gradle task and build type automatically.

## One-click build

1. GitHub repo → **Actions** → **Build Android Project (Manual)**
2. Click **Run workflow** (do not change anything — the fields are prefilled)
3. Click the green **Run workflow** button again
4. Download the APK from **Artifacts**

Fields prefilled by the workflow:
- `project_path` = `here you can put your source`
- `build_type` = `debug`
- `module` = empty → auto-detected (usually `app`)
- `build_task` = empty → auto-detected (`:app:assembleDebug`)

## Note

This folder is intentionally empty (only this README). The old `Apps/video-editor` source copy was removed from this workspace; your original project at `/storage/emulated/0/Music/video editor` was not touched.
