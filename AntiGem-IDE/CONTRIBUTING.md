# Contributing to AntiGem

Thank you for wanting to help. AntiGem is run by a small team, and every change has to stay fast, secure and easy to use on real phones. So we work in a fixed order: **issue first, then approval, then code**. Please read this page before you write any code. A pull request that skips these steps will most likely be closed, however good the code is.

## Ways to help without code

- **Report a bug or a crash:** read the [issue guide](ISSUE_GUIDE.md), then [open an issue](https://github.com/antigem/antigem/issues/new/choose) with the matching template, and include what the template asks for (phone, Android version, app version, steps, logs).
- **Translate the app:** translations live in [AntiGem Languages](https://github.com/antigem/antigem_languages), not here.
- **Make a plugin, a mini app or a pet:** keep it in your own repository and list it in [antigem_plugins](https://github.com/antigem/antigem_plugins), [antigem_mini_apps](https://github.com/antigem/antigem_mini_apps) or [antigem_pets](https://github.com/antigem/antigem_pets) (each has a `community/README.md`).
- **Improve the docs:** every page on the [website](https://antigem.github.io/docs/) has an *Edit this page* link.
- **Help other people** on [Discord](https://discord.gg/pJvvTDTc6G).

## What we focus on

When we decide what goes in, these come first, in this order:

1. **Performance.** The app must stay fast and smooth, start quickly, and use little memory and battery, also on cheap and older phones (AntiGem supports Android 7 and newer).
2. **Security and privacy.** Your code, keys, chats and phone must stay safe. A change must not open new ways in for other apps, websites or untrusted content.
3. **Usability.** Every task should be possible in the app, and clear to do: fewer steps, better errors, nothing that only works in one setup. Accessibility (TalkBack, text size) belongs here.

Bug and crash fixes are always welcome.

**Lowest priority, usually declined:**

- Visual restyles and redesigns: new looks, animations, colors or layout changes that don't make a task easier.
- Features that aren't closely related to AntiGem's purpose: coding with AI agents on your phone.
- Anything that can be a **plugin, a mini app, a skill or an MCP server** instead. Make it one.
- Large refactors, renames or reformatting without a measured benefit.
- New libraries, permissions or services that make the app bigger or slower, without a strong reason agreed in the issue.

## Before you write code: issue first

1. **Find or open an issue.** Every pull request must be linked to an issue. Search the [issues](https://github.com/antigem/antigem/issues) first. If your idea or bug isn't there, open a new one with the matching template. That includes your own ideas: **open the issue before you write the code**, even if you already have it working.
2. **Claim it.** Comment on the issue that you are working on it. For anything bigger than a small fix, add a short plan: what you will change and where. If someone else already claimed it, talk to them there instead of starting your own. A claim with no progress for 14 days can go to someone else.
3. **Wait for a maintainer's approval.** A maintainer replies on the issue when the change is wanted and the plan looks right. Only then start the pull request. A clear bug fix (a crash, a wrong result) can start right after you claim it.

A pull request without an approved issue isn't forbidden, but it will most likely be closed without review. It is not personal: it saves your time and ours.

## Making the change

- **Branch from `standalone`** (the default branch), and open the pull request against `standalone`.
- **One issue per pull request.** Keep it small and focused. Don't mix in unrelated fixes, renames or formatting.
- **Follow the code around you.** The app is Kotlin with Jetpack Compose (`app/`); the bridge is Go (`agy_ide_bridge/`). Use the same style, names and patterns as the existing code.
- **Every text on screen must be translatable.** Add it to `app/src/main/assets/i18n/en.json` and use it through `L` (`scripts/i18n/add_text.py` does both). Never hard-code UI text.
- **Agree on new dependencies and permissions in the issue first.**
- **Never commit secrets,** API keys, personal data, signing keys or build outputs.

## Using AI

You are free to use AI to write your code. Most of AntiGem itself is written with AI. What matters is the result, so one of these must be true:

- **The model is strong enough** to understand AntiGem's code around your change (how the app, the bridge and the agents fit together), not just the file it edits, **or**
- **you understand the code yourself,** and you direct the model: you tell it what to do, check what it wrote, and fix what it got wrong.

Either way, you are the author. Read every line before you submit it, and be ready to explain any of it in the review. Code that shows nobody checked it (invented APIs, copies of code that already exists, changes nobody asked for, broken edge cases) is closed. Repeated low-quality pull requests also affect how your future ones are treated.

## Test it

**Every pull request must be built and run on a real device before you open it.** Don't open a pull request because you think it will work: run it, use the thing you changed, and see that it works. Code that was never run is, for us, almost the same as code that was never written.

There are only two exceptions:

- **A very small change** of a few lines whose effect is clear just from reading it (a typo, a text, a one-line fix).
- **A maintainer agreed to it on the issue.** In rare cases, for example when you have no computer or phone you can build and test on, a maintainer may say on the issue that you can open the pull request untested, and they will test it. Ask first: don't assume it. Even then, check everything you can yourself.

- Build and install a debug build (see *Building from source* in the [README](README.md#building-from-source)): `./gradlew installDebug`. It installs as **AntiGem Dev** (`ai.antidev`), next to the release app.
- **Test on a real phone,** with the agent, setting or screen you changed, and the normal use around it. Say in the pull request which phone and Android version you used and what you tried.
- **Bridge changes:** also run `go vet ./...` and `go test ./...` in `agy_ide_bridge/`.
- **Check you didn't make things slower:** app start, chat scrolling, long chats.
- **Screen changes:** add before and after screenshots.

## What gets rejected

Even with an approved issue, a pull request is closed if it has:

- **Low code quality:** hard to read, copied code instead of reusing what exists, missing error handling, or leftovers (debug code, unused code, unrelated changes).
- **Security not handled properly:** unchecked input, secrets in logs, new ways in for other apps, websites or untrusted content, or permissions it doesn't need.
- **A design that conflicts with the existing one:** its own way of doing something the app already does, or code in the wrong place.
- **A cost for people who don't use it:** a new feature or a fix that makes the app slower, heavier, or worse to use for everyone, including people who never touch that feature.
- **No real test** on a device (see above).

## Opening the pull request

- **Title:** a short sentence that says what it does.
- **Description:** `Closes #<issue>`, what changed and why, how you tested it (phone, Android version), screenshots for screen changes, and anything risky a reviewer should look at.
- **Keep it up to date** with `standalone`, and answer review comments. A pull request with no reply for 14 days may be closed.
- Maintainers may ask for changes, or close a pull request that doesn't fit the priorities above, even with an issue. You can always discuss it on the issue.

## Security problems

**Don't open a public issue for a security problem.** Report it privately on the repository's **Security** tab → **Report a vulnerability**, with the steps to reproduce it. We answer there and publish a fix before the details.

## License

By contributing, you agree that your contribution is licensed under the [GNU General Public License v3.0 or later](LICENSE), like the rest of AntiGem. Only submit work you wrote yourself, or that you may share under that license.

## Be kind

Be respectful and patient with everyone: other contributors, people asking for help, and maintainers. Harassment or abuse gets you removed from the project's spaces. The full rules, and how to report a problem privately, are in our [Code of Conduct](https://github.com/antigem/.github/blob/main/CODE_OF_CONDUCT.md).
