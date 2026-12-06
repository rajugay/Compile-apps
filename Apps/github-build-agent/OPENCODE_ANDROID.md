# OpenCode on Android (Anti Gem 2.7)

## What is supported

Anti Gem talks to a **real OpenCode server** over HTTP:

- `POST /session` creates a session.
- `POST /session/:id/message` sends `{parts:[{type:"text",text:"..."}]}`
  (plus `model:{providerID,modelID}` when a model is selected).
- `GET /config` is the health check; `ONLINE` is only shown after a 2xx.
- `GET /config/providers` (fallback `/provider`) discovers the real model
  list, so the app never invents model names.
- Basic auth uses the OpenCode server username/password
  (`OPENCODE_SERVER_PASSWORD`).

The AI tab has **START / STOP / RESTART** controls:

- START enables the integration and health-checks the configured URL.
- STOP disables it and the app falls back to the OpenAI-compatible endpoint.
- RESTART clears the stored session id, then reconnects.

Tapping the status line shows the full URL, state, latency and the exact
HTTP/network error.

## Why there is no embedded runtime

`opencode` is a Node.js/Linux CLI. An ordinary Android APK sandbox cannot
execute a Node runtime, and shipping one would require a bundled native
runtime plus a full Linux userland. There is no supported embedded Android
distribution of the CLI. The honest options are:

1. run `opencode serve` on a PC / home server / LAN machine and connect over
   HTTP (implemented, recommended), or
2. use the OpenAI-compatible API mode with GitHub Models or another provider
   (implemented).

The app does **not** silently depend on Termux, does not ask for
`com.termux.permission.RUN_COMMAND`, and no longer shows a terminal or shell.

## Server setup (on the machine that runs OpenCode)

```bash
OPENCODE_SERVER_PASSWORD=secret opencode serve --hostname 0.0.0.0 --port 4096
```

Then in Anti Gem → AI → ⚙:

- OpenCode URL: `http://<LAN-IP>:4096`
- Username: `opencode` (default)
- Password: `secret`
- Tap **Save + load models**, then **START**.

Notes:

- Use the LAN IP, not `localhost`; the phone is a different host.
- Cleartext HTTP to the LAN is enabled in the manifest for this use case.
- If the server is not reachable the status shows `OFFLINE` with the actual
  error; chat then uses the API endpoint (if configured) instead.

## Secrets

Provider API keys and the OpenCode password are encrypted with an
Android Keystore AES/GCM key before being stored in SharedPreferences.
Old plaintext values are migrated on first read. The GitHub token is handled
by the existing GitHub login flow.

## Limitations

- Chat replies from the OpenCode server are rendered after the HTTP response
  completes (the server API returns the finished message). The OpenAI-
  compatible path streams token by token.
- A remote server must be reachable from the phone (same network or a tunnel).
- The app cannot start a process on another machine; START/STOP/RESTART act on
  the app's connection and session, not on the remote daemon.
