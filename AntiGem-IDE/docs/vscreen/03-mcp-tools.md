# MCP tools (`android_automation_mcp`)

All of this applies only when the user enabled "Virtual screen" in Settings → Android Automation **and** the phone is
Android 11+. Otherwise `tools()` and every tool behave exactly as today.

## The `screen` argument

Every tool that reads or touches the screen gets an optional argument:

```
"screen": "virtual" | "main"   (default "virtual" when the feature is on)
```

With `screen: "virtual"`, a tool call starts the virtual screen if it's Off (02 § Lifecycle). Coordinates are always
pixels **of the screen the tool targets**. The virtual screen's size is reported by `android_get_status`,
`android_virtual_screen status` and every screenshot note.

## New tool: `android_virtual_screen`

| action | args | does |
|---|---|---|
| `start` | `size`: light / balanced / sharp (optional) | Creates the virtual screen (no-op if running). Returns display id, size, trusted, Android-version notes. |
| `stop` | — | Destroys it. Apps on it are closed (decision 4). |
| `status` | — | Running or not, size, idle time, which apps (package, task) are on it, whether the user is watching. |
| `move_app` | `package`, `to`: `virtual` / `main` | Moves a running app's task between screens. Moving to `main` puts the app in front of the user, so the AI should only do it when the user asked. |

It isn't listed in `tools()` when the feature is off. Tool lists are built per request (`AndroidLocalBridgeServer` line
~536), so turning the toggle on shows the tool on the agent's next tools/list.

## Changes per existing tool

| Tool | On the virtual screen |
|---|---|
| `android_get_status` | Adds a `virtual_screen` section: off/running, display id, size, app in front there, trusted, version notes. |
| `android_get_device_info` | Unchanged. |
| `android_get_ui_tree` | Roots from `svc.windowsOnAllDisplays[N]` instead of `rootInActiveWindow` / `svc.windows` (both are the focused display only). Without `all_windows`: the top application window on N. Element ids remember their display. |
| `android_screenshot` | Newest `ImageReader` frame (02 § Frames). Note uses the virtual screen's size. Black areas → "this app blocks screenshots; use the UI tree". |
| `android_tap` | Element: `performAction(ACTION_CLICK)` as today; fallback touch at its center → helper injection on N. Coordinates: helper injection on N. |
| `android_type_text` | `ACTION_SET_TEXT` as today (works on any display). The focused field comes from N's windows, not `rootInActiveWindow`. `submit`: `ACTION_IME_ENTER`, fallback ENTER key injected on N (not `input keyevent`, which goes to the main screen). |
| `android_scroll` | Node scroll actions as today; the swipe fallback uses N's size and helper injection. |
| `android_swipe` | Helper injection on N. |
| `android_global_action` | `back` → BACK key injected on N. `home` → error: "the virtual screen has no home screen; use android_launch_app or android_virtual_screen stop". `recents`, `notifications`, `quick_settings`, `power_dialog`, `lock_screen`, `split_screen` → always the main screen; the result says so. |
| `android_list_apps` | Unchanged. |
| `android_launch_app` | Helper `LAUNCH` on N. Refuses `ai.antigem*`. |
| `android_open_intent` | Helper `LAUNCH` on N with the built intent. |
| `android_wait_for` | Searches windows of N; idle wait uses N's last event time (events filtered by `AccessibilityEvent.getDisplayId()`). |
| `android_press_key` | Helper key injection on N (BACK, ENTER, DEL, … all work without the `input` command). Hardware-ish keys (VOLUME_*, POWER, MEDIA_*) still go through the main screen path. |
| `android_install_apk`, `android_uninstall_app`, `android_force_stop_app`, `android_adb_shell` | Unchanged (not screen tools). |

## Accessibility service changes (`AutomationAccessibilityService.kt`)

- `foregroundPackage` / `lastEventAt` become per display (`Map<Int, …>`, display 0 = today's values), fed by
  `event.displayId` on API 30+.
- `gesture(path, ms, displayId = DEFAULT_DISPLAY)` → `GestureDescription.Builder().setDisplayId(displayId)` (fallback
  path only).
- `screenshot(displayId = DEFAULT_DISPLAY)` (fallback path only).
- `awaitIdle(displayId)`.
- The service XML already has `flagRetrieveInteractiveWindows` and `canRetrieveWindowContent`, which
  `getWindowsOnAllDisplays` needs. No new user permission.

## Instructions text (`AndroidAutomation.INSTRUCTIONS`)

When the feature is on, add roughly:

> "A virtual screen is enabled: apps you open run on a hidden second screen, so the user can keep using their phone.
> Screen tools target it by default (`screen: "virtual"`); use `screen: "main"` only to look at what the user has on
> their own screen. Coordinates are pixels of the targeted screen. Move an app to the main screen only when the user
> asks. Screens that block screenshots show black, so use the UI tree there."

## Errors the AI must get clearly

| Situation | Message (shape) |
|---|---|
| Android 10 or older | "The virtual screen needs Android 11+." (the tool isn't listed anyway) |
| No shell access | Today's `DeviceAccess.notReadyMessage()` plus: "the virtual screen needs ADB, Shizuku or root." |
| Helper died | "The virtual screen stopped (Shizuku/ADB stopped). Call again to restart it; apps that were on it are closed." |
| App moved itself back to the main screen | "<pkg> refuses to run on the virtual screen and is now on the user's screen." |
| Phone locked on 11–12 | "The phone is locked; the virtual screen is paused until it's unlocked." |
