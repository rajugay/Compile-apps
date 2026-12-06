# One repo, everything inside

This repository is the single home for both apps and the APK compiler:

| Path | What it is |
|---|---|
| `Apps/github-build-agent/` | **Anti Gem app** (GitHub + APK-build agent: login, projects, AI chat, PTY terminal, GitHub explorer) |
| `AntiGem-IDE/` | **AntiGem IDE app source** (copied from `antigem/antigem`; includes vendored `termux-am` at the pinned commit) |
| `.github/workflows/build-all-changed.yml` | Universal CI that builds changed projects under `Apps/` |
| `Shared/scripts/` | Project detection / Android env resolution used by CI and seeded into user build repos |

## For a new user: zero setup

1. Install the Anti Gem APK and log in with GitHub (token or device flow).
2. The app automatically forks this repo into the user's own account as
   `Compile-apps` (`AccountSetup`), so the whole project — app, IDE and
   compiler — exists in their account with nothing to configure.
3. Building APKs uses the private `compile-apps-builds` workspace the
   Projects tab creates/seeds in their account (existing flow).

`AntiGem-IDE/` sits at the repo root, outside the `Apps/**` CI trigger
paths, so the generic changed-project builder never tries to build the
IDE from this repo; build it from its own upstream setup as before.
