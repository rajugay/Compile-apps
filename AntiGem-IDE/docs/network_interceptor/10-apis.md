# 10 · APIs: a Postman-style API client in the Network page (design 2026-11-29; engine as built 2026-11-29)

Engine side built and tested on the PC (`netcap/internal/apis`, `internal/service/apis.go`, `internal/httpapi/apis.go`,
`internal/mcp/apis.go`); not phone-tested yet. Where the build differs from the design below, the table and the
"As built" section at the end say so.

Decided with the user: a tab **APIs** inside the Network page (it is part of the Network Interceptor: hidden while the
feature is off, needs the engine, no capture needed to send). Phone-first: everything Postman's main flows do, usable
with one hand. Agents get the same through MCP (`api_*` tools), so a model can build requests, write tests, run them
and fix what fails.

User decisions: tab (not its own page) · Postman-style `pm.*` scripts · plain files on disk · API sends keep their own
history (not in Traffic).

## Concepts

- **Workspace**: a folder of collections + environments + history. One is selected. A default "My APIs" exists.
- **Collection** → **folders** (nested) → **requests**. Collections and folders can carry auth, variables and scripts that
  their requests inherit.
- **Environment**: named variable sets (Local / Staging / Prod). One active per workspace (or none). Values may be
  **secret**: shown masked in the GUI unless revealed, never shown to agents unless the "Show secrets to AI" setting is on.
- **Variables** `{{name}}` anywhere in URL, params, headers, body, auth. Scope order (first wins): runtime (`pm.variables`)
  → iteration data → environment → collection → workspace globals. `{{$guid}}`, `{{$timestamp}}`, `{{$isoTimestamp}}`,
  `{{$randomInt}}`, `{{$randomUUID}}` dynamic values like Postman (built: also `{{$randomAlphaNumeric}}`,
  `{{$randomBoolean}}`).
- **History**: every send (request as resolved, response, timing, test results), newest first, capped (e.g. 2,000 per
  workspace, oldest dropped). Stored as flows in the workspace's own store, so the existing viewers work on them.
- **Runner**: runs a collection or folder in order (or a chosen subset), N iterations, optional data file (CSV/JSON
  array → `pm.iterationData`), delay between requests, stop on first failure; live progress + a report.

## Files (plain, so agents and git can use them)

Root `~/.antigem/apis/` (the app home; the engine's data dir sibling). Names are slugs; the display name is inside.

```
apis/
  state.json                         {"workspace":"my-apis"}             (selected workspace)
  my-apis/
    workspace.json                   {"name":"My APIs","environment":"staging","globals":[Var]}
    environments/staging.json        {"name":"Staging","values":[Var]}
    collections/shop/
      collection.json                {"name","description","auth","variables":[Var],"scripts":{"pre":"","test":""},"order":["auth","get-products.request.json"]}
      auth/folder.json               {"name","description","auth","scripts","order":[…]}
      auth/login.request.json        Request
      get-products.request.json      Request
    history/                         (engine store, like a capture session)
    runs/<run-id>.json               runner reports
```

`Var` = `{"key":"token","value":"…","secret":false,"on":true}`

`Request` =
```json
{
  "name": "Login", "method": "POST", "url": "{{base}}/v1/login",
  "params": [{"key":"lang","value":"en","on":true}],
  "headers": [{"key":"Accept","value":"application/json","on":true}],
  "body": {"mode":"json","raw":"{\"user\":\"{{user}}\"}"},
  "auth": {"type":"inherit"},
  "scripts": {"pre":"", "test":"pm.test('200', () => pm.response.to.have.status(200));"},
  "settings": {"follow_redirects":true, "timeout_ms":30000, "verify_tls":true},
  "docs": ""
}
```
- body modes: `none`, `json`, `raw` (+ `content_type`), `urlencoded` (`form:[{key,value,on}]`), `multipart`
  (`form:[{key,value,on,type:"text"|"file",file:"/abs/path"}]`), `file` (`file:"/abs/path"`), `graphql`
  (`graphql:{query,variables}`).
- auth types: `inherit`, `none`, `bearer {token}`, `basic {username,password}`, `apikey {key,value,in:"header"|"query"}`,
  `oauth2_cc {token_url,client_id,client_secret,scope}` (client credentials; the token is cached until it expires;
  built: `client_auth: "header"` (Basic, default) or `"body"`).
- Order: `order` lists child file/folder names; missing ones are appended alphabetically (so files added by hand show).
- Ids used by the API = the item's path relative to the workspace, e.g. `collections/shop/auth/login.request.json`.

## Engine API (token auth like /v1/ui; JSON; errors `{"error":"…"}`; ids are strings)

Exact shapes (the app's `data/netcap/ApiClient.kt` reads these):

| Route | Request → answer |
|---|---|
| `GET /v1/api/workspaces` | → `{"workspaces":[{"id":"my-apis","name":"My APIs","selected":true}]}` (a default "My APIs" is made when there is none) |
| `POST /v1/api/workspaces` | `{"action":"create|rename|delete|select","id","name"}` → the same as GET (create selects the new one; its id is the name's slug) |
| `GET /v1/api/tree` | → `{"workspace":"my-apis","workspace_name":"My APIs","environment":"staging"|"","items":[Item]}`; `Item` = `{"id","kind":"collection|folder|request","name","method","url","children":[Item]}` (requests: method/url, no children; empty containers: no `children`; a file that can't be read: `"error"`), collections by name, the rest in `order` |
| `GET /v1/api/item?id=` | → `{"id","kind","data":{…the file's JSON…}}` (404 `{"error"}` when missing) |
| `POST /v1/api/item` | `{"id"?, "parent"?, "kind", "data", "merge"?}` → `{"id","kind","data"}` (no id = create under parent: `"parent":""` or a collection = a new collection at the top; a request with no parent goes into the collection "My requests", made when missing; a folder needs a collection/folder parent. With id: data replaces the file (`order` is kept when data has none), `merge:true` = only the keys given; a changed name renames the file, so the id changes) |
| `POST /v1/api/item/delete` · `/duplicate` · `/move` | `{"id"}` → `{"ok":true}` · `{"id"}` → `{"id": new}` ("<name> copy" right after it) · `{"id","to": parent id,"index"?}` → `{"id": new id}` (same parent = reorder; collections can't be moved) |
| `GET /v1/api/envs` | → `{"active":"staging"|"","environments":[{"id","name","values":[Var]}],"globals":[Var]}` |
| `POST /v1/api/envs` | `{"action":"save|delete|select|globals","id","data":{"name","values":[Var]}}` (save without id = create; select `""` = none; globals: `data.values`) → the same as GET plus `"id"` (the saved environment's) |
| `POST /v1/api/send` | `{"id"? , "request"?: Request, "environment"?, "history"?}` (`request` = the editor's unsaved state; with `id` too, the item's place gives inherited auth/scripts/variables; `history` default true) → `{"flow":123,"session":"api:my-apis","status":200,"reason":"OK","ms":84.2,"size":1234,"error":"","tests":[{"name","ok","error"}],"console":["…"],"variables_changed":["token"],"resolved":{"method","url","headers":[["k","v"]]}}` (`flow` 0 = not recorded; a failed send: `status` 0, `error`, still a flow; bad input: 400 `{"error"}`) |
| `GET /v1/api/history?limit=&before=` | → `{"session":"api:my-apis","history":[{"flow","id","name","method","url","status","ms","size","tests_ok","tests_failed","at": unix ms,"error"?,"run"?}]}` (newest first; limit default 200, max 2,000; before = a flow id); `POST /v1/api/history/clear` → `{"ok":true,"deleted":n}` (removes the history folder, bodies too) |
| `POST /v1/api/run` | `{"id","environment"?,"iterations":1,"data"?:[{…}],"data_file"?:"/abs/x.csv|json","delay_ms":0,"stop_on_fail":false,"only"?:[ids]}` → `{"run":"r1"}` |
| `GET /v1/api/run?run=` | → `{"run","workspace","target","name","state":"running|done|stopped","done","total","passed","failed","tests_passed","tests_failed","iterations","at","ended"?,"note"?,"results":[{"id","name","iteration","flow","status","ms","tests":[…],"error"}]}`; `POST /v1/api/run/stop {"run"}` → the same; `GET /v1/api/runs` → `{"runs":[{"run","name","at","passed","failed","state"}]}` (newest first) |
| `POST /v1/api/import` | `{"format":"auto|postman|postman_env|openapi|curl|har","text"?,"file"?,"into"?}` → `{"format","created":[ids],"warnings":["…"]}` (into = a collection/folder id; else new collection(s), cURL: "My requests"; an environment: `environments/<id>`; OpenAPI JSON and YAML) |
| `POST /v1/api/export` | `{"id","format":"postman|postman_env|curl|python"}` → `{"path","name","mime"}` (written under the workspace's `exports/`: `<slug>.postman_collection.json`, `<slug>.postman_environment.json`, `<slug>.sh`, `<slug>.py`) |
| `POST /v1/api/from_flow` | `{"flow":"123","session"?,"into","name"?}` → `{"id"}` (method, URL, query as params, headers minus pseudo/Content-Length/Connection/Host-like-the-URL, body: JSON/form/raw as fits, binary → a file in the workspace's `files/`) |

Every `/v1/api/` route also takes `workspace` (query for GET, a body field for POST; default the selected one).

API history flows live in session id `api:<workspace>`; `/v1/ui/flow`, `/v1/ui/body`, `/v1/ui/code`, `/v1/ui/save`,
`/v1/ui/raw`, `/v1/ui/messages` (and the other `/v1/ui/` read routes, `net_get` for agents) accept that `session`, and
`/v1/ui/sessions` doesn't list `api:` sessions; it can't be switched to, so it never becomes the capture session.

## Scripts (`pm.*` in goja, like Postman's sandbox)

Pre-request and test scripts per collection, folder and request (run outer → inner). Supported:
`pm.environment|collectionVariables|globals|variables .get/set/unset/has/toObject`, `pm.iterationData.get`,
`pm.request` (`url` with `toString()`, `method`, `headers.get/add/upsert/remove`, `body.raw`; changeable in pre-request),
`pm.response` (`code`, `status`, `responseTime`, `responseSize`, `headers.get`, `text()`, `json()`, `to.have.status(n)`,
`to.have.header(k)`, `to.have.jsonBody(path?)`, `to.be.ok`), `pm.test(name, fn)`, `pm.expect(x)` (chai subset: `to.equal`,
`eql`, `deep.equal`, `include`, `contain`, `have.property`, `have.lengthOf`, `be.a/an`, `be.ok/true/false/null/undefined`,
`above/below/least/most`, `match`, `oneOf`, `not`), `pm.info` (`requestName`, `iteration`, `eventName`),
`pm.sendRequest(req, cb)`, `pm.execution.setNextRequest(name|null)` (runner), `postman.setNextRequest` alias,
`console.log/warn/error`, `atob/btoa`, `JSON`, a small `CryptoJS`-like `crypto.md5/sha1/sha256/hmacSha256/base64`.
Time limit per script (e.g. 5 s), no file/network access except `pm.sendRequest`.

## MCP (`api_*`, in network_mcp, tool group `apis`; as built in 04-mcp.md)

`api_tree`, `api_get`, `api_save` (create/update request/folder/collection, also scripts and tests), `api_delete`,
`api_env` (list/get/set values/select), `api_send` (an item or an inline request; returns status, headers, a body excerpt
(redacted like the rest), test results), `api_run` (collection/folder; waits up to N s and returns the report or the run
id), `api_history`, `api_import`, `api_export`. Secrets follow the interceptor's rules.

## GUI (tab "APIs")

- Header: workspace chip (switch / new / rename), environment chip (No environment / Staging…, edit), search, ⋮
  (Import, Export, Environments, Runner, History, Workspaces).
- Tree: collections → folders → requests (method tag, name; long-press: Rename, Duplicate, Move, Delete, Run, Export,
  Copy as cURL/Python). The bottom button on this tab is **New** (request / folder / collection / import), not the
  capture button.
- Request screen (swipeable tabs): **Params · Headers · Body · Auth · Scripts · Settings · Docs · Response**. URL bar with
  method picker and `{{var}}` colouring + the resolved URL below. **Send** in the top bar; after a send the Response tab
  opens: status / time / size, tests passed/failed, and the usual body viewer (pretty, tree, images, video, big
  bodies), headers, cookies, tests, console. Unsaved changes marked; Save, Save as.
- Collection / folder settings (long-press → Settings): auth, variables (collections), pre-request and test scripts,
  notes; requests with auth "From folder" use it, the scripts run around each request inside (outer first).
- Environments screen (values with secret toggle), History screen (open, send again, save to a collection), Runner
  screen (pick collection/folder, environment, iterations, data file, delay → live list, pass/fail summary, report),
  Import (paste or pick a file; auto-detect Postman / OpenAPI / cURL / HAR; preview), Traffic's long-press **Save to
  APIs**.

## As built (engine, 2026-11-29)

- **Code**: `internal/apis` (files, sends, `pm.*` sandbox in `prelude.js` on goja, runner, import, export, masking),
  `internal/service/apis.go` (the workspaces' history sessions, the recording transport, history, from_flow),
  `internal/httpapi/apis.go` (routes), `internal/mcp/apis.go` (tools). Tests: `internal/apis/*_test.go`,
  `internal/service/apis_test.go`, `internal/e2e/apis_test.go`.
- **Root**: `Options.APIsDir`, default `apis` next to the engine's data dir (`~/.antigem/apis`). Every call reads the
  files again (agents and git may change them); writes go through a temporary file and a rename. `files/`,
  `tmp/`, `state/`, `exports/` are never workspace ids. Ids are paths relative to the workspace; a missing
  `collections/` prefix is added.
- **Sends** go through the engine's own client: its resolver (below), the hosts list (it wins), the user's
  "insecure upstream" hosts; not the apps' simulated network. No compression is added; answers are decoded for
  scripts (up to 16 MB). `settings.timeout_ms` ≤ 10 min. Multipart bodies with files are built in `<root>/.tmp`.
- **History**: each workspace's sends are flows (app `APIs`, flag `api`, a `"api"` object
  `{"workspace","item","name","run","tests_ok","tests_failed"}`) in the store `<workspace>/history` (session
  `api:<workspace>`). 2,000 kept (checked every 25 sends; the oldest dropped; bodies of dropped flows stay until
  "clear", which removes the folder). `pm.sendRequest` and OAuth token requests are not recorded. Capture scripts
  (onComplete) and the mirror never run on these flows.
- **Scripts**: one goja runtime per send: the pre-request scripts collection → folders → request, then the send,
  then the test scripts in the same order (so `pm.variables` set by one is seen by the next). Built beyond the list
  above: chai `members`, `keys` (`any`/`all`), `satisfy`, `throw`, `closeTo`, `within`, `empty`, `exist`, `NaN`,
  `instanceOf`, `string`, `ownProperty`, `nested.property`; `pm.response.to.be.success|info|redirection|clientError|
  serverError|error|accepted|badRequest|unauthorized|forbidden|notFound|rateLimited|json|withBody`,
  `to.have.body(text|regex|object)`; `pm.request.url.query`, `addQueryParams`, `removeQueryParams`,
  `headers.upsert`; `pm.environment.name`; `pm.info.requestId|iterationCount`; `pm.test.skip`; the old `tests[…]`,
  `responseBody`, `responseCode`, `postman.setEnvironmentVariable…`; `CryptoJS.MD5|SHA1|SHA256|SHA512|Hmac*` with
  `enc.Hex|Base64|Utf8|Latin1`; `crypto.md5|sha1|sha256|sha512|hmacSha256|hmacSha1|base64|base64decode|randomUUID`;
  `require('crypto-js'|'uuid'|'chai')`; `setTimeout` (runs when the script ends). Each script has 5 s (time in
  `pm.sendRequest` not counted); a stopped run or a cancelled send interrupts it. `pm.sendRequest` sends as given
  (no `{{variables}}`, not recorded). Changes of `pm.environment` / `pm.collectionVariables` / `pm.globals` are
  written back to the files after the test scripts (without an active environment, environment changes stay in
  that send and the console says so).
- **Runner**: asynchronous; `total` = iterations × requests while running (setNextRequest may skip some; at the end
  `total` = `done`); iterations = max(iterations, data rows); `pm.variables` last the whole run; at most 10,000
  sends per run, delay ≤ 10 min, data file ≤ 50 MB (CSV with a header row, or a JSON list of objects); reports in
  `<workspace>/runs/r<n>.json` (the last 100), the last 20 runs in memory. A failure = a send error or a failed
  test; `stop_on_fail` stops there (`note` says why).
- **Import**: ≤ 64 MB. Postman v2.1 and v2.0 (auth in both forms, string URLs and headers, path variables `:id`,
  disabled rows, events, `protocolProfileBehavior`), Postman environments, OpenAPI 3 / Swagger 2 in JSON or YAML
  (requests grouped in folders by their first tag; the first server → collection variable `baseUrl`; path
  parameters → `{{name}}`; query/header parameters with examples; request bodies from examples or made from the
  schemas; the security scheme → the collection's auth with its secrets as empty secret variables), cURL (common
  flags; others are listed as warnings), HAR (headers without pseudo/length/connection ones).
- **Export**: Postman v2.1 collection (folders, auth, events, variables with `secret` type, settings as
  `protocolProfileBehavior`) and environment; curl / python: the request with the active environment's values and
  the auth filled in (OAuth: a cached token or a placeholder; no token request), scripts not run. A Postman import
  of an export gives the same requests (tested).
- **Agents** (`api_*`): unless "Show secrets to AI" is on, auth credentials, sensitive headers, variables marked
  secret or named like secrets (token, password, …), secret-named query/form/JSON-body fields show as
  `[hidden #abcd]` (values that are only `{{variables}}` stay); saving an item that still holds those
  placeholders keeps the real values. Send answers go through the same redaction as `net_get`. Exports are the
  user's files and hold real values.
- **Host names**: every connection the engine opens itself (these sends, `pm.sendRequest`, OAuth token URLs,
  `net_send` and `/v1/ui/send`, `map_remote` to a name, the proxy port's CONNECT/SOCKS to host:port) looks names
  up with the engine's resolver (`internal/resolve`), which asks the phone's DNS servers from the control
  channel's `dns_servers` message (02-engine.md, "DNS"). Before that, the engine was asking `localhost:53`
  (Android has no `/etc/resolv.conf`) and every send to a name failed.
