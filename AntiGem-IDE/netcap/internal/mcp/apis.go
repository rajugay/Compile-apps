package mcp

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"path/filepath"
	"strings"
	"time"

	"antigem/netcap/internal/apis"
	"antigem/netcap/internal/redact"
	"antigem/netcap/internal/service"
)

// The APIs tab for agents (group "apis"): collections, environments, sends, runs, import / export. Secrets in the
// files (auth, sensitive headers, secret variables) show as [hidden #abcd] unless the user allowed them; saving an
// item that still has those placeholders keeps the real values.

func apiTools(svc *service.Service) []Tool {
	secrets := func() bool { return svc.Settings().ShowSecretsToAI }
	str := func(desc string) map[string]any { return map[string]any{"type": "string", "description": desc} }
	num := func(desc string) map[string]any { return map[string]any{"type": "integer", "description": desc} }
	boo := func(desc string) map[string]any { return map[string]any{"type": "boolean", "description": desc} }
	list := func(desc string) map[string]any {
		return map[string]any{"type": "array", "items": map[string]any{"type": "string"}, "description": desc}
	}
	enum := func(desc string, vals ...string) map[string]any {
		return map[string]any{"type": "string", "enum": vals, "description": desc}
	}
	obj := func(desc string) map[string]any { return map[string]any{"type": "object", "description": desc} }
	ws := str("Workspace id (default: the selected one)")
	m := svc.APIs

	return []Tool{
		{
			Name: "api_tree", Group: "apis",
			Desc: "The APIs tab (a Postman-like client): the workspace's collections → folders → requests with their ids (paths like collections/shop/auth/login.request.json), the active environment and the other workspaces. " +
				"Items are plain JSON files under ~/.antigem/apis/<workspace>/ (file format: api_get). Collections and folders give their requests auth, variables (collections) and pre-request/test scripts (pm.* like Postman, run outer → inner).",
			Props: map[string]any{"workspace": ws, "id": str("Only this collection or folder")},
			Run: func(ctx context.Context, a Args) (string, error) {
				t, err := m.Tree(a.Str("workspace"))
				if err != nil {
					return "", err
				}
				list, _ := m.Workspaces()
				var b strings.Builder
				fmt.Fprintf(&b, "workspace %s %q · environment: %s", t.Workspace, t.WorkspaceName, nonEmpty(t.Environment, "none"))
				var others []string
				for _, w := range list {
					if w.ID != t.Workspace {
						others = append(others, w.ID)
					}
				}
				if len(others) > 0 {
					b.WriteString(" · other workspaces: " + strings.Join(others, ", "))
				}
				b.WriteString("\n")
				items := t.Items
				if id := a.Str("id"); id != "" {
					items = findItems(t.Items, strings.TrimPrefix(strings.Trim(id, "/"), "collections/"))
					if items == nil {
						return "", fmt.Errorf("no collection or folder %s", id)
					}
				}
				if len(items) == 0 {
					b.WriteString("no collections yet: api_save kind=collection data={\"name\":\"…\"}, api_save kind=request (goes into \"My requests\"), or api_import")
				}
				writeTree(&b, items, 0, secrets())
				return strings.TrimRight(b.String(), "\n"), nil
			},
		},
		{
			Name: "api_get", Group: "apis",
			Desc: "One item's file as JSON. A request: {name, method, url, params:[{key,value,on}], headers:[…], body:{mode: none|json|raw (+content_type)|urlencoded|multipart (form:[{key,value,on,type:text|file,file}])|file (file)|graphql (graphql:{query,variables})}, " +
				"auth:{type: inherit|none|bearer (token)|basic (username,password)|apikey (key,value,in:header|query)|oauth2_cc (token_url,client_id,client_secret,scope)}, scripts:{pre,test}, settings:{follow_redirects,timeout_ms,verify_tls}, docs}. " +
				"A collection/folder: {name, description, auth, variables:[{key,value,secret,on}] (collections), scripts, order}. {{name}} variables work everywhere.",
			Props: map[string]any{"id": str("Item id (from api_tree)"), "workspace": ws},
			Req:   []string{"id"},
			Run: func(ctx context.Context, a Args) (string, error) {
				d, err := m.GetItem(a.Str("workspace"), a.Str("id"))
				if err != nil {
					return "", err
				}
				data := []byte(d.Data)
				if !secrets() {
					data = apis.MaskItem(data, apis.Hidden{})
				} else {
					data = pretty(data)
				}
				return fmt.Sprintf("%s %s\n%s", d.Kind, d.ID, strings.TrimSpace(string(data))), nil
			},
		},
		{
			Name: "api_save", Group: "apis",
			Desc: "Create or change a collection, folder or request (also its scripts and tests). No id: creates under parent (a collection or folder id; a request without parent goes into the collection \"My requests\"; a collection needs no parent). " +
				"With id: the keys in data replace those of the file (replace=true replaces the whole file); a new name renames the file, so the id changes. move_to moves the item into another collection/folder. " +
				"Scripts use pm.* like Postman: pm.test(name, fn), pm.expect(x).to.equal(y), pm.response.to.have.status(200), pm.response.json(), pm.environment.set(k, v) (saved), pm.collectionVariables, pm.globals, pm.variables, pm.request (changeable in pre-request), pm.sendRequest, pm.execution.setNextRequest(name) (runner). Secrets shown as [hidden #…] stay as they are when sent back.",
			Props: map[string]any{
				"id":        str("The item to change (omit to create)"),
				"parent":    str("Create under this collection or folder id"),
				"kind":      enum("What to create (default request)", "request", "folder", "collection"),
				"data":      obj("The item's JSON (see api_get), e.g. {\"name\":\"Login\",\"method\":\"POST\",\"url\":\"{{base}}/login\",\"body\":{\"mode\":\"json\",\"raw\":\"{…}\"},\"scripts\":{\"test\":\"pm.test('ok', () => pm.response.to.have.status(200));\"}}"),
				"replace":   boo("Replace the whole file instead of only the keys given"),
				"move_to":   str("Then move the item into this collection or folder"),
				"index":     num("move_to: position (default at the end)"),
				"workspace": ws,
			},
			Run: func(ctx context.Context, a Args) (string, error) {
				data, err := rawJSON(a["data"])
				if err != nil {
					return "", fmt.Errorf("data: %v", err)
				}
				id := a.Str("id")
				if id != "" && !secrets() {
					if old, err := m.GetItem(a.Str("workspace"), id); err == nil {
						h := apis.Hidden{}
						apis.MaskItem(old.Data, h)
						data = apis.Unmask(data, h)
					}
				}
				in := apis.SaveInput{ID: id, Kind: a.Str("kind"), Data: data, Merge: !a.Bool("replace", false)}
				if id == "" {
					p := a.Str("parent")
					in.Parent = &p
				}
				d, err := m.SaveItem(a.Str("workspace"), in)
				if err != nil {
					return "", err
				}
				out := d.ID
				if to := a.Str("move_to"); to != "" {
					if out, err = m.MoveItem(a.Str("workspace"), d.ID, to, a.Int("index", -1)); err != nil {
						return "", fmt.Errorf("saved %s, but moving it failed: %v", d.ID, err)
					}
				}
				msg := fmt.Sprintf("saved %s %s", d.Kind, out)
				if d.Kind == "request" {
					msg += " (send it: api_send id=" + out + ")"
				}
				return msg, nil
			},
		},
		{
			Name: "api_delete", Group: "apis",
			Desc:  "Delete a request, folder or collection (folders and collections with everything inside).",
			Props: map[string]any{"id": str("Item id"), "workspace": ws},
			Req:   []string{"id"},
			Run: func(ctx context.Context, a Args) (string, error) {
				if err := m.DeleteItem(a.Str("workspace"), a.Str("id")); err != nil {
					return "", err
				}
				return "deleted " + a.Str("id"), nil
			},
		},
		{
			Name: "api_env", Group: "apis",
			Desc: "Environments (named variable sets, one active) and the workspace's globals. action list (default) | get (id; id=globals for the globals) | set (id or globals, key, value, secret) | unset (id, key) | select (id; empty = none) | create (name, values {key: value}) | delete (id). " +
				"Variable order (first wins): pm.variables → data row → environment → collection → globals; dynamic {{$guid}} {{$timestamp}} {{$isoTimestamp}} {{$randomInt}} {{$randomUUID}}.",
			Props: map[string]any{
				"action":    enum("What to do (default list)", "list", "get", "set", "unset", "select", "create", "delete"),
				"id":        str("Environment id (or globals)"),
				"name":      str("create: the environment's name"),
				"key":       str("set/unset: variable name"),
				"value":     str("set: the value"),
				"secret":    boo("set: a secret value (hidden from agents unless the user allows secrets)"),
				"values":    obj("create: initial values {\"base\":\"https://…\"}"),
				"workspace": ws,
			},
			Run: func(ctx context.Context, a Args) (string, error) {
				return apiEnv(m, a, secrets())
			},
		},
		{
			Name: "api_send", Group: "apis",
			Desc: "Send a saved request (id) or an inline one (request, same JSON as api_get; with id too, the item's place still gives inherited auth, variables and scripts). Runs the pre-request and test scripts, saves pm.environment/collectionVariables/globals changes, records it in the workspace's history (session api:<workspace>, readable with net_get). " +
				"Returns status, time, size, the test results, console lines, the response headers and the body (small bodies whole, big JSON as an outline; ask net_get id=… session=… view=jq for parts).",
			Props: map[string]any{
				"id":          str("A saved request's id"),
				"request":     obj("An inline request (see api_get)"),
				"environment": str("Use this environment id instead of the active one (\"\" = none)"),
				"max_chars":   num("Cut the answer at this many characters (default 3000)"),
				"workspace":   ws,
			},
			Run: func(ctx context.Context, a Args) (string, error) {
				in := apis.SendInput{Workspace: a.Str("workspace"), ID: a.Str("id"), History: true}
				if _, ok := a["request"]; ok {
					raw, err := rawJSON(a["request"])
					if err != nil {
						return "", fmt.Errorf("request: %v", err)
					}
					in.Request = raw
				}
				if in.ID == "" && len(in.Request) == 0 {
					return "", errors.New("give id (a saved request) or request")
				}
				if _, ok := a["environment"]; ok {
					e := a.Str("environment")
					in.Environment = &e
				}
				res, err := m.Send(ctx, in)
				if err != nil {
					return "", err
				}
				return sendText(svc, res, a.Int("max_chars", 3000), secrets()), nil
			},
		},
		{
			Name: "api_run", Group: "apis",
			Desc: "The collection runner: runs a collection, folder or request in order (tree order; pm.execution.setNextRequest(name) jumps, null ends the iteration), N iterations, data rows (pm.iterationData) inline or from a CSV/JSON file, delay between requests, stop on the first failure. " +
				"Waits up to wait seconds and returns the report (failures listed), or the run id while it still runs: call again with run=… to wait more, stop=true to stop it.",
			Props: map[string]any{
				"id":           str("Collection, folder or request id"),
				"iterations":   num("Iterations (default 1; at least one per data row)"),
				"data":         map[string]any{"type": "array", "items": map[string]any{"type": "object"}, "description": "Data rows, e.g. [{\"user\":\"a\"},{\"user\":\"b\"}]"},
				"data_file":    str("Or a CSV (header row) or JSON (list of objects) file"),
				"delay_ms":     num("Pause between requests"),
				"stop_on_fail": boo("Stop at the first failed request or test"),
				"only":         list("Run only these requests (or the requests in these folders)"),
				"environment":  str("Use this environment id instead of the active one"),
				"wait":         num("Seconds to wait for the end (default 30, max 300)"),
				"run":          str("An earlier run's id: its state (waits like above)"),
				"stop":         boo("With run: stop it"),
				"workspace":    ws,
			},
			Run: func(ctx context.Context, a Args) (string, error) {
				wait := time.Duration(min(max(a.Int("wait", 30), 0), 300)) * time.Second
				id := a.Str("run")
				if id != "" && a.Bool("stop", false) {
					if err := m.StopRun(id); err != nil {
						return "", err
					}
					wait = 0
				}
				if id == "" {
					if a.Str("id") == "" {
						return "", errors.New("give id (a collection, folder or request) or run")
					}
					in := apis.RunInput{Workspace: a.Str("workspace"), ID: a.Str("id"), Iterations: a.Int("iterations", 1), DataFile: a.Str("data_file"),
						DelayMs: a.Int("delay_ms", 0), StopOnFail: a.Bool("stop_on_fail", false), Only: a.Strs("only")}
					if _, ok := a["environment"]; ok {
						e := a.Str("environment")
						in.Environment = &e
					}
					if rows, ok := a["data"].([]any); ok {
						for _, r := range rows {
							if o, ok := r.(map[string]any); ok {
								in.Data = append(in.Data, o)
							}
						}
					}
					var err error
					if id, err = m.StartRun(in); err != nil {
						return "", err
					}
				}
				rep, err := m.WaitRun(ctx, id, wait)
				if err != nil {
					return "", err
				}
				return runText(m, rep, secrets()), nil
			},
		},
		{
			Name: "api_history", Group: "apis",
			Desc:  "The workspace's sends, newest first: flow id, time, method, status, time taken, size, tests passed/failed, name, URL. net_get id=f… session=api:<workspace> shows one in full.",
			Props: map[string]any{"limit": num("Rows (default 20, max 500)"), "workspace": ws},
			Run: func(ctx context.Context, a Args) (string, error) {
				sess, list, err := svc.APIHistory(a.Str("workspace"), min(a.Int("limit", 20), 500), 0)
				if err != nil {
					return "", err
				}
				if len(list) == 0 {
					return "no sends yet in " + sess, nil
				}
				var b strings.Builder
				for _, e := range list {
					status := fmt.Sprint(e.Status)
					if e.Status == 0 {
						status = "ERR"
					}
					fmt.Fprintf(&b, "%s %s %-6s %s %6.0fms %6s", service.FID(e.Flow), time.UnixMilli(e.At).Format("01-02 15:04:05"), e.Method, status, e.Ms, service.Size(e.Size))
					if e.TestsOK+e.TestsFailed > 0 {
						fmt.Fprintf(&b, " tests %d✓ %d✗", e.TestsOK, e.TestsFailed)
					}
					name := e.Name
					if name == "" {
						name = "(unsaved)"
					}
					fmt.Fprintf(&b, " %s %s", name, maskURL(cutText(e.URL, 120), secrets()))
					if e.Error != "" {
						b.WriteString(" · " + cutText(maybeRedact(e.Error, secrets()), 160))
					}
					b.WriteString("\n")
				}
				fmt.Fprintf(&b, "net_get id=f… session=%s shows one", sess)
				return b.String(), nil
			},
		},
		{
			Name: "api_import", Group: "apis",
			Desc: "Import into the workspace: a Postman collection (v2.1/v2.0) or environment, OpenAPI 3 / Swagger 2 (JSON or YAML), a curl command, or a HAR file. format auto detects it. " +
				"into = a collection or folder id (default: new collection(s); a curl command goes into \"My requests\").",
			Props: map[string]any{
				"format":    enum("Format (default auto)", "auto", "postman", "postman_env", "openapi", "curl", "har"),
				"text":      str("The text (a JSON/YAML document or a curl command)"),
				"file":      str("Or a file path"),
				"into":      str("A collection or folder id to import into"),
				"workspace": ws,
			},
			Run: func(ctx context.Context, a Args) (string, error) {
				res, err := m.Import(apis.ImportInput{Workspace: a.Str("workspace"), Format: a.Str("format"), Text: a.Str("text"), File: a.Str("file"), Into: a.Str("into")})
				if err != nil {
					if res != nil && len(res.Created) > 0 {
						return "", fmt.Errorf("%v (made before the error: %s)", err, strings.Join(res.Created, ", "))
					}
					return "", err
				}
				var b strings.Builder
				fmt.Fprintf(&b, "imported %s: %d items", res.Format, len(res.Created))
				for i, id := range res.Created {
					if i == 40 {
						fmt.Fprintf(&b, "\n… %d more (api_tree)", len(res.Created)-i)
						break
					}
					b.WriteString("\n  " + id)
				}
				for _, w := range res.Warnings {
					b.WriteString("\nwarning: " + w)
				}
				return b.String(), nil
			},
		},
		{
			Name: "api_export", Group: "apis",
			Desc: "Write a file under the workspace's exports/ and return its path: postman (a collection or folder as Postman v2.1), postman_env (an environment, id = its id), curl or python (a request as a command: variables of the active environment and auth filled in, scripts not run). " +
				"The file holds real values (the user's file).",
			Props: map[string]any{
				"id":        str("Item id (or an environment id for postman_env)"),
				"format":    enum("Format", "postman", "postman_env", "curl", "python"),
				"workspace": ws,
			},
			Req: []string{"id", "format"},
			Run: func(ctx context.Context, a Args) (string, error) {
				r, err := m.Export(ctx, a.Str("workspace"), a.Str("id"), a.Str("format"))
				if err != nil {
					return "", err
				}
				return fmt.Sprintf("wrote %s (%s)", r.Path, r.Mime), nil
			},
		},
	}
}

func nonEmpty(s, def string) string {
	if s == "" {
		return def
	}
	return s
}

func cutText(s string, n int) string {
	r := []rune(s)
	if len(r) <= n {
		return s
	}
	return string(r[:n]) + "…"
}

func maybeRedact(s string, secrets bool) string {
	if secrets {
		return s
	}
	return redact.Text(s)
}

func maskURL(u string, secrets bool) string {
	if secrets {
		return u
	}
	return apis.MaskURL(u)
}

func pretty(b []byte) []byte {
	var out strings.Builder
	var v any
	if json.Unmarshal(b, &v) != nil {
		return b
	}
	enc := json.NewEncoder(&out)
	enc.SetEscapeHTML(false)
	enc.SetIndent("", "  ")
	_ = enc.Encode(v)
	return []byte(out.String())
}

// rawJSON turns a tool argument (an object, or JSON text) into JSON.
func rawJSON(v any) (json.RawMessage, error) {
	switch x := v.(type) {
	case nil:
		return json.RawMessage("{}"), nil
	case string:
		t := strings.TrimSpace(x)
		if t == "" {
			return json.RawMessage("{}"), nil
		}
		if !json.Valid([]byte(t)) {
			return nil, errors.New("not JSON")
		}
		return json.RawMessage(t), nil
	}
	b, err := json.Marshal(v)
	return b, err
}

func findItems(items []apis.Item, id string) []apis.Item {
	for _, it := range items {
		if strings.TrimPrefix(it.ID, "collections/") == id {
			return []apis.Item{it}
		}
		if found := findItems(it.Children, id); found != nil {
			return found
		}
	}
	return nil
}

func writeTree(b *strings.Builder, items []apis.Item, depth int, secrets bool) {
	for _, it := range items {
		pad := strings.Repeat("  ", depth)
		switch it.Kind {
		case "request":
			fmt.Fprintf(b, "%s%s %s  %s  %s", pad, it.Method, it.Name, maskURL(cutText(it.URL, 120), secrets), it.ID)
		default:
			fmt.Fprintf(b, "%s%s/  %s", pad, it.Name, it.ID)
		}
		if it.Error != "" {
			b.WriteString("  (" + it.Error + ")")
		}
		b.WriteString("\n")
		writeTree(b, it.Children, depth+1, secrets)
	}
}

func apiEnv(m *apis.Manager, a Args, secrets bool) (string, error) {
	ws := a.Str("workspace")
	id := strings.TrimSuffix(strings.TrimPrefix(a.Str("id"), "environments/"), ".json")
	envs, err := m.Envs(ws)
	if err != nil {
		return "", err
	}
	show := func(v []apis.Var) []apis.Var {
		if secrets {
			return v
		}
		return apis.MaskVars(v, apis.Hidden{})
	}
	find := func() (*apis.EnvInfo, error) {
		for i := range envs.Environments {
			if envs.Environments[i].ID == id {
				return &envs.Environments[i], nil
			}
		}
		return nil, fmt.Errorf("no environment %q (api_env lists them)", id)
	}
	line := func(v apis.Var) string {
		s := v.Key + " = " + v.Value
		if v.Secret {
			s += " (secret)"
		}
		if !v.On {
			s += " (off)"
		}
		return s
	}
	key := strings.TrimSpace(a.Str("key"))
	switch a.Str("action") {
	case "", "list":
		var b strings.Builder
		fmt.Fprintf(&b, "active: %s\n", nonEmpty(envs.Active, "none"))
		for _, e := range envs.Environments {
			var keys []string
			for _, v := range show(e.Values) {
				keys = append(keys, v.Key+"="+cutText(v.Value, 60))
			}
			mark := ""
			if e.ID == envs.Active {
				mark = " (active)"
			}
			fmt.Fprintf(&b, "%s %q%s: %s\n", e.ID, e.Name, mark, strings.Join(keys, ", "))
		}
		var g []string
		for _, v := range show(envs.Globals) {
			g = append(g, v.Key+"="+cutText(v.Value, 60))
		}
		fmt.Fprintf(&b, "globals: %s", nonEmpty(strings.Join(g, ", "), "none"))
		return b.String(), nil
	case "get":
		vals := envs.Globals
		title := "globals"
		if id != "globals" {
			e, err := find()
			if err != nil {
				return "", err
			}
			vals, title = e.Values, fmt.Sprintf("%s %q", e.ID, e.Name)
		}
		var b strings.Builder
		b.WriteString(title)
		for _, v := range show(vals) {
			b.WriteString("\n  " + line(v))
		}
		if len(vals) == 0 {
			b.WriteString(" (no values)")
		}
		return b.String(), nil
	case "set", "unset":
		if key == "" {
			return "", errors.New("give key")
		}
		vals := envs.Globals
		if id != "globals" {
			e, err := find()
			if err != nil {
				return "", err
			}
			vals = e.Values
		}
		var out []apis.Var
		found := false
		for _, v := range vals {
			if v.Key == key {
				found = true
				if a.Str("action") == "unset" {
					continue
				}
				v.Value, v.On = a.Str("value"), true
				if _, ok := a["secret"]; ok {
					v.Secret = a.Bool("secret", false)
				}
			}
			out = append(out, v)
		}
		if !found {
			if a.Str("action") == "unset" {
				return "", fmt.Errorf("no variable %s", key)
			}
			out = append(out, apis.Var{Key: key, Value: a.Str("value"), Secret: a.Bool("secret", false), On: true})
		}
		if out == nil {
			out = []apis.Var{}
		}
		data, _ := json.Marshal(map[string]any{"values": out})
		if id == "globals" {
			_, _, err = m.EnvAction(ws, "globals", "", data)
		} else {
			_, _, err = m.EnvAction(ws, "save", id, data)
		}
		if err != nil {
			return "", err
		}
		return fmt.Sprintf("%s %s in %s", a.Str("action"), key, id), nil
	case "select":
		if id == "none" {
			id = ""
		}
		if _, _, err := m.EnvAction(ws, "select", id, nil); err != nil {
			return "", err
		}
		return "active environment: " + nonEmpty(id, "none"), nil
	case "create":
		vals := []apis.Var{}
		if o, ok := a["values"].(map[string]any); ok {
			for k, v := range o {
				vals = append(vals, apis.Var{Key: k, Value: Args{"v": v}.Str("v"), On: true})
			}
		}
		data, _ := json.Marshal(map[string]any{"name": a.Str("name"), "values": vals})
		_, nid, err := m.EnvAction(ws, "save", "", data)
		if err != nil {
			return "", err
		}
		return "created environment " + nid + " (api_env action=select id=" + nid + " makes it active)", nil
	case "delete":
		if _, _, err := m.EnvAction(ws, "delete", id, nil); err != nil {
			return "", err
		}
		return "deleted environment " + id, nil
	}
	return "", errors.New("action is list, get, set, unset, select, create or delete")
}

func sendText(svc *service.Service, r *apis.SendResult, maxChars int, secrets bool) string {
	var b strings.Builder
	if r.Error != "" && r.Status == 0 {
		fmt.Fprintf(&b, "failed: %s", maybeRedact(r.Error, secrets))
	} else {
		fmt.Fprintf(&b, "%d %s · %.0f ms · %s", r.Status, r.Reason, r.Ms, service.Size(r.Size))
		if r.Error != "" {
			b.WriteString(" · " + maybeRedact(r.Error, secrets))
		}
	}
	if r.Flow > 0 {
		fmt.Fprintf(&b, " · %s (session %s)", service.FID(r.Flow), r.Session)
	}
	fmt.Fprintf(&b, "\n%s %s", r.Resolved.Method, maskURL(r.Resolved.URL, secrets))
	if len(r.Tests) > 0 {
		ok := 0
		for _, t := range r.Tests {
			if t.OK {
				ok++
			}
		}
		fmt.Fprintf(&b, "\ntests: %d passed, %d failed", ok, len(r.Tests)-ok)
		for i, t := range r.Tests {
			if i == 50 {
				fmt.Fprintf(&b, "\n  … %d more", len(r.Tests)-i)
				break
			}
			if t.OK {
				b.WriteString("\n  ✓ " + t.Name)
			} else {
				b.WriteString("\n  ✗ " + t.Name + ": " + cutText(maybeRedact(t.Error, secrets), 300))
			}
		}
	}
	if len(r.Console) > 0 {
		b.WriteString("\nconsole:")
		for i, l := range r.Console {
			if i == 30 {
				fmt.Fprintf(&b, "\n  … %d more lines", len(r.Console)-i)
				break
			}
			b.WriteString("\n  " + cutText(maybeRedact(l, secrets), 300))
		}
	}
	if len(r.VariablesChanged) > 0 {
		b.WriteString("\nvariables saved: " + strings.Join(r.VariablesChanged, ", "))
	}
	if r.Flow > 0 && r.Status > 0 {
		left := maxChars - b.Len()
		if left < 400 {
			left = 400
		}
		view, err := svc.Get(service.GetOptions{Session: r.Session, ID: service.FID(r.Flow), Parts: []string{"res.headers", "res.body"}, MaxChars: left, Secrets: secrets})
		if err == nil {
			b.WriteString("\n" + view)
		}
	}
	return b.String()
}

func runText(m *apis.Manager, r *apis.RunReport, secrets bool) string {
	var b strings.Builder
	fmt.Fprintf(&b, "run %s · %s · %s · %d/%d sends: %d passed, %d failed · tests %d passed, %d failed", r.Run, r.Name, r.State, r.Done, r.Total,
		r.Passed, r.Failed, r.TestsPassed, r.TestsFailed)
	if r.Ended > 0 {
		fmt.Fprintf(&b, " · %.1f s", float64(r.Ended-r.At)/1000)
	}
	if r.Note != "" {
		b.WriteString("\n" + r.Note)
	}
	n := 0
	for _, x := range r.Results {
		failed := x.Error != ""
		for _, t := range x.Tests {
			if !t.OK {
				failed = true
			}
		}
		if !failed {
			continue
		}
		if n == 0 {
			b.WriteString("\nfailed:")
		}
		n++
		if n > 30 {
			b.WriteString("\n  …")
			break
		}
		fmt.Fprintf(&b, "\n  #%d %s %d", x.Iteration, x.Name, x.Status)
		if x.Error != "" {
			b.WriteString(" · " + cutText(maybeRedact(x.Error, secrets), 200))
		}
		for _, t := range x.Tests {
			if !t.OK {
				b.WriteString(" · ✗ " + t.Name + ": " + cutText(maybeRedact(t.Error, secrets), 200))
			}
		}
		if x.Flow > 0 {
			b.WriteString(" · " + service.FID(x.Flow))
		}
	}
	switch r.State {
	case "running":
		fmt.Fprintf(&b, "\nstill running: api_run run=%s waits again (stop=true stops it)", r.Run)
	default:
		fmt.Fprintf(&b, "\nreport: %s · flows: net_get id=f… session=%s", filepath.Join(m.Root(), r.Workspace, "runs", r.Run+".json"), apis.SessionOf(r.Workspace))
	}
	return b.String()
}
