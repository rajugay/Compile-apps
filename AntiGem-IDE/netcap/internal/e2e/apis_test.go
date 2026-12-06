package e2e

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"os"
	"strings"
	"testing"
	"time"

	"antigem/netcap/internal/ingress/proxy"
	"antigem/netcap/internal/mcp"
	"antigem/netcap/internal/resolve"
	"antigem/netcap/internal/resolve/dnstest"
	"antigem/netcap/internal/service"
)

func jsonEcho(t *testing.T) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		w.Header().Set("Content-Type", "application/json")
		json.NewEncoder(w).Encode(map[string]any{"path": r.URL.Path, "query": r.URL.RawQuery, "host": r.Host, "auth": r.Header.Get("Authorization"),
			"body": string(b), "items": []int{1, 2, 3}})
	}))
	t.Cleanup(srv.Close)
	return srv
}

type apiItem struct {
	ID       string    `json:"id"`
	Kind     string    `json:"kind"`
	Name     string    `json:"name"`
	Method   string    `json:"method"`
	URL      string    `json:"url"`
	Children []apiItem `json:"children"`
}

// The routes with the JSON the app's ApiClient.kt reads.
func TestAPIRoutes(t *testing.T) {
	u := setupUI(t)
	srv := jsonEcho(t)
	var ws struct {
		Workspaces []struct {
			ID, Name string
			Selected bool
		}
	}
	u.get(t, "/v1/api/workspaces", &ws)
	if len(ws.Workspaces) != 1 || ws.Workspaces[0].ID != "my-apis" || ws.Workspaces[0].Name != "My APIs" || !ws.Workspaces[0].Selected {
		t.Fatalf("workspaces %+v", ws)
	}
	u.post(t, "/v1/api/workspaces", map[string]any{"action": "create", "name": "Team"}, &ws)
	if len(ws.Workspaces) != 2 || ws.Workspaces[1].ID != "team" || !ws.Workspaces[1].Selected {
		t.Fatalf("create %+v", ws)
	}
	u.post(t, "/v1/api/workspaces", map[string]any{"action": "select", "id": "my-apis"}, &ws)

	var saved struct {
		ID   string          `json:"id"`
		Data json.RawMessage `json:"data"`
	}
	u.post(t, "/v1/api/item", map[string]any{"kind": "collection", "parent": "", "data": map[string]any{"name": "Shop",
		"variables": []map[string]any{{"key": "base", "value": srv.URL, "secret": false, "on": true}}}}, &saved)
	coll := saved.ID
	u.post(t, "/v1/api/item", map[string]any{"kind": "request", "data": map[string]any{"name": "Loose", "url": srv.URL + "/loose"}}, &saved)
	if saved.ID != "collections/my-requests/loose.request.json" {
		t.Fatalf("no parent: %s", saved.ID)
	}
	u.post(t, "/v1/api/item", map[string]any{"kind": "folder", "parent": coll, "data": map[string]any{"name": "Auth"}}, &saved)
	folder := saved.ID
	u.post(t, "/v1/api/item", map[string]any{"kind": "request", "parent": folder, "data": map[string]any{"name": "Get items", "method": "GET",
		"url": "{{base}}/items", "params": []map[string]any{{"key": "page", "value": "{{page}}", "on": true}},
		"auth":     map[string]any{"type": "bearer", "token": "{{token}}"},
		"scripts":  map[string]any{"pre": "", "test": `pm.test("200", () => pm.response.to.have.status(200)); pm.environment.set("last", String(pm.response.json().items.length));`},
		"settings": map[string]any{"follow_redirects": true, "timeout_ms": 30000, "verify_tls": true}, "docs": ""}}, &saved)
	req := saved.ID
	if req != folder+"/get-items.request.json" {
		t.Fatalf("request id %s", req)
	}
	var item struct {
		ID   string         `json:"id"`
		Kind string         `json:"kind"`
		Data map[string]any `json:"data"`
	}
	u.get(t, "/v1/api/item?id="+url.QueryEscape(req), &item)
	if item.Kind != "request" || item.Data["url"] != "{{base}}/items" || item.Data["name"] != "Get items" {
		t.Fatalf("item %+v", item)
	}
	var tree struct {
		Workspace     string    `json:"workspace"`
		WorkspaceName string    `json:"workspace_name"`
		Environment   string    `json:"environment"`
		Items         []apiItem `json:"items"`
	}
	u.get(t, "/v1/api/tree", &tree)
	if tree.Workspace != "my-apis" || tree.WorkspaceName != "My APIs" || len(tree.Items) != 2 || tree.Items[1].Name != "Shop" ||
		tree.Items[1].Children[0].Kind != "folder" || tree.Items[1].Children[0].Children[0].Method != "GET" || tree.Items[1].Children[0].Children[0].URL != "{{base}}/items" {
		t.Fatalf("tree %+v", tree)
	}
	// environments
	var envs struct {
		Active       string `json:"active"`
		Environments []struct {
			ID, Name string
			Values   []map[string]any
		} `json:"environments"`
		Globals []map[string]any `json:"globals"`
		ID      string           `json:"id"`
	}
	u.post(t, "/v1/api/envs", map[string]any{"action": "save", "id": "", "data": map[string]any{"name": "Staging",
		"values": []map[string]any{{"key": "token", "value": "T1", "secret": true, "on": true}, {"key": "page", "value": "2", "secret": false, "on": true}}}}, &envs)
	if envs.ID != "staging" || len(envs.Environments) != 1 || envs.Active != "" {
		t.Fatalf("env save %+v", envs)
	}
	u.post(t, "/v1/api/envs", map[string]any{"action": "select", "id": "staging"}, &envs)
	u.post(t, "/v1/api/envs", map[string]any{"action": "globals", "id": "", "data": map[string]any{"values": []map[string]any{{"key": "g", "value": "1"}}}}, &envs)
	u.get(t, "/v1/api/envs", &envs)
	if envs.Active != "staging" || len(envs.Globals) != 1 || envs.Environments[0].Values[0]["secret"] != true {
		t.Fatalf("envs %+v", envs)
	}
	// send a saved request
	var res struct {
		Flow    int64  `json:"flow"`
		Session string `json:"session"`
		Status  int    `json:"status"`
		Reason  string `json:"reason"`
		Ms      float64
		Size    int64
		Error   string
		Tests   []struct {
			Name, Error string
			OK          bool
		}
		Console          []string
		VariablesChanged []string `json:"variables_changed"`
		Resolved         struct {
			Method, URL string
			Headers     [][2]string
		}
	}
	u.post(t, "/v1/api/send", map[string]any{"id": req, "history": true}, &res)
	if res.Flow == 0 || res.Session != "api:my-apis" || res.Status != 200 || res.Reason != "OK" || res.Size == 0 || len(res.Tests) != 1 || !res.Tests[0].OK ||
		res.Resolved.URL != srv.URL+"/items?page=2" || res.Resolved.Method != "GET" || len(res.VariablesChanged) != 1 || res.VariablesChanged[0] != "last" {
		t.Fatalf("send %+v", res)
	}
	auth := ""
	for _, h := range res.Resolved.Headers {
		if h[0] == "Authorization" {
			auth = h[1]
		}
	}
	if auth != "Bearer T1" {
		t.Fatalf("resolved headers %v", res.Resolved.Headers)
	}
	// the editor's unsaved state, at the item's place
	u.post(t, "/v1/api/send", map[string]any{"id": req, "request": map[string]any{"name": "Get items", "method": "POST", "url": "{{base}}/edited", "auth": map[string]any{"type": "inherit"}}, "history": true}, &res)
	if res.Status != 200 || res.Resolved.Method != "POST" || !strings.HasSuffix(res.Resolved.URL, "/edited") {
		t.Fatalf("unsaved send %+v", res)
	}
	// the flow viewers on the API session, which /v1/ui/sessions doesn't list
	var fd struct {
		Flow    map[string]any         `json:"flow"`
		ResBody struct{ Present bool } `json:"res_body"`
	}
	u.get(t, "/v1/ui/flow?session=api:my-apis&id="+fmt.Sprint(res.Flow), &fd)
	if fd.Flow["path"] != "/edited" || !fd.ResBody.Present {
		t.Fatalf("ui flow %+v", fd)
	}
	var lines struct{ Lines []string }
	u.get(t, fmt.Sprintf("/v1/ui/body?session=api:my-apis&id=f%d&side=res&view=lines", res.Flow), &lines)
	if !strings.Contains(strings.Join(lines.Lines, ""), `"path":"/edited"`) {
		t.Fatalf("ui body %+v", lines)
	}
	var sessions []service.SessionInfo
	u.get(t, "/v1/ui/sessions", &sessions)
	for _, s := range sessions {
		if strings.HasPrefix(s.ID, "api:") {
			t.Fatalf("sessions list %+v", sessions)
		}
	}
	var hist struct {
		Session string           `json:"session"`
		History []map[string]any `json:"history"`
	}
	u.get(t, "/v1/api/history?limit=5", &hist)
	if h := hist.History; hist.Session != "api:my-apis" || len(h) != 2 || h[0]["flow"] != float64(res.Flow) || h[1]["id"] != req || h[1]["tests_ok"] != 1.0 ||
		h[1]["tests_failed"] != 0.0 || h[1]["name"] != "Get items" || h[1]["method"] != "GET" || h[1]["status"] != 200.0 || h[1]["at"] == nil ||
		h[1]["url"] != srv.URL+"/items?page=2" || h[1]["size"] == nil || h[1]["ms"] == nil {
		t.Fatalf("history %+v", hist)
	}
	// duplicate, move, delete
	var idOut struct{ ID string }
	u.post(t, "/v1/api/item/duplicate", map[string]any{"id": req}, &idOut)
	if idOut.ID != folder+"/get-items-copy.request.json" {
		t.Fatalf("duplicate %s", idOut.ID)
	}
	u.post(t, "/v1/api/item/move", map[string]any{"id": idOut.ID, "to": coll, "index": 0}, &idOut)
	if idOut.ID != coll+"/get-items-copy.request.json" {
		t.Fatalf("move %s", idOut.ID)
	}
	var ok map[string]any
	u.post(t, "/v1/api/item/delete", map[string]any{"id": idOut.ID}, &ok)
	var e map[string]string
	if code := u.do(t, "GET", "/v1/api/item?id="+url.QueryEscape(idOut.ID), nil, &e); code != 404 || e["error"] == "" {
		t.Fatalf("deleted item: %d %v", code, e)
	}
	// the runner
	var run struct{ Run string }
	u.post(t, "/v1/api/run", map[string]any{"id": coll, "iterations": 2, "delay_ms": 0, "stop_on_fail": false}, &run)
	var rep struct {
		Run, State                  string
		Done, Total, Passed, Failed int
		Results                     []struct {
			ID, Name  string
			Iteration int
			Flow      int64
			Status    int
			Ms        float64
			Tests     []map[string]any
			Error     string
		}
	}
	deadline := time.Now().Add(10 * time.Second)
	for {
		u.get(t, "/v1/api/run?run="+run.Run, &rep)
		if rep.State != "running" || time.Now().After(deadline) {
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	if rep.Run != run.Run || rep.State != "done" || rep.Done != 2 || rep.Total != 2 || rep.Passed != 2 || rep.Results[1].Iteration != 2 || rep.Results[0].Flow == 0 {
		t.Fatalf("run %+v", rep)
	}
	var runs struct{ Runs []map[string]any }
	u.get(t, "/v1/api/runs", &runs)
	if len(runs.Runs) != 1 || runs.Runs[0]["run"] != run.Run || runs.Runs[0]["state"] != "done" {
		t.Fatalf("runs %+v", runs)
	}
	u.post(t, "/v1/api/run/stop", map[string]any{"run": run.Run}, &rep)
	// import, export
	var imp struct {
		Created  []string
		Warnings []string
	}
	u.post(t, "/v1/api/import", map[string]any{"format": "auto", "text": "curl -H 'X-A: 1' " + srv.URL + "/imported", "into": coll}, &imp)
	if len(imp.Created) != 1 || !strings.HasPrefix(imp.Created[0], coll+"/") {
		t.Fatalf("import %+v", imp)
	}
	var ex struct{ Path, Name, Mime string }
	u.post(t, "/v1/api/export", map[string]any{"id": coll, "format": "postman"}, &ex)
	if b, err := os.ReadFile(ex.Path); err != nil || !strings.Contains(string(b), `"Get items"`) || ex.Mime != "application/json" {
		t.Fatalf("export %+v %v", ex, err)
	}
	u.post(t, "/v1/api/export", map[string]any{"id": req, "format": "curl"}, &ex)
	if b, _ := os.ReadFile(ex.Path); !strings.Contains(string(b), "Authorization: Bearer T1") {
		t.Fatalf("curl export %s", b)
	}
	// Traffic → APIs: a flow captured through the proxy
	c := u.client(false)
	if _, body := get(t, c, srv.URL+"/captured?a=1"); !strings.Contains(body, "/captured") {
		t.Fatal(body)
	}
	flows := u.flows(t, 1)
	u.post(t, "/v1/api/from_flow", map[string]any{"flow": fmt.Sprint(flows[0].ID), "into": coll, "name": "From traffic"}, &idOut)
	if idOut.ID != coll+"/from-traffic.request.json" {
		t.Fatalf("from_flow %s", idOut.ID)
	}
	u.post(t, "/v1/api/send", map[string]any{"id": idOut.ID}, &res)
	if res.Status != 200 || !strings.HasSuffix(res.Resolved.URL, "/captured?a=1") {
		t.Fatalf("send of the saved flow %+v", res)
	}
	if n := len(u.flows(t, 1)); n != 1 { // API sends never land in the capture session
		t.Fatalf("capture session has %d flows", n)
	}
	// clear the history
	u.post(t, "/v1/api/history/clear", map[string]any{}, &ok)
	if ok["deleted"] != 5.0 { // 2 sends, 2 of the run, 1 of the saved flow
		t.Fatalf("clear %+v", ok)
	}
}

func TestAPITools(t *testing.T) {
	e := setup(t)
	srv := jsonEcho(t)
	out := call(t, e, "api_save", map[string]any{"kind": "collection", "data": map[string]any{"name": "Tools",
		"variables": []map[string]any{{"key": "base", "value": srv.URL}, {"key": "key", "value": "k-secret", "secret": true}}}})
	if !strings.Contains(out, "saved collection collections/tools") {
		t.Fatal(out)
	}
	out = call(t, e, "api_save", map[string]any{"parent": "collections/tools", "data": `{"name":"Me","url":"{{base}}/me?api_key={{key}}","auth":{"type":"bearer","token":"tok-very-secret"},
		"scripts":{"test":"pm.test('has items', () => pm.expect(pm.response.json().items).to.have.lengthOf(3)); pm.test('fails', () => pm.expect(1).to.equal(2));"}}`})
	id := "collections/tools/me.request.json"
	if !strings.Contains(out, id) {
		t.Fatal(out)
	}
	// agents don't see secrets
	got := call(t, e, "api_get", map[string]any{"id": id})
	if strings.Contains(got, "tok-very-secret") || !strings.Contains(got, "[hidden #") || !strings.Contains(got, `"{{base}}/me?api_key={{key}}"`) {
		t.Fatalf("api_get %s", got)
	}
	if got = call(t, e, "api_get", map[string]any{"id": "collections/tools"}); strings.Contains(got, "k-secret") {
		t.Fatalf("collection secret shown: %s", got)
	}
	// saving back what they saw keeps the real values
	full := call(t, e, "api_get", map[string]any{"id": id})
	call(t, e, "api_save", map[string]any{"id": id, "replace": true, "data": full[strings.Index(full, "{"):]})
	call(t, e, "api_save", map[string]any{"id": id, "data": map[string]any{"method": "GET"}})
	d, _ := e.svc.APIs.GetItem("", id)
	if !strings.Contains(string(d.Data), `"token":"tok-very-secret"`) {
		t.Fatalf("secret lost: %s", d.Data)
	}
	// tree, env, send, history, run
	if out = call(t, e, "api_tree", nil); !strings.Contains(out, "Tools/  collections/tools") || !strings.Contains(out, "GET Me  {{base}}/me?api_key={{key}}  "+id) {
		t.Fatalf("api_tree %s", out)
	}
	call(t, e, "api_env", map[string]any{"action": "create", "name": "Dev", "values": map[string]any{"user": "ann"}})
	call(t, e, "api_env", map[string]any{"action": "select", "id": "dev"})
	call(t, e, "api_env", map[string]any{"action": "set", "id": "dev", "key": "pw", "value": "pw-secret", "secret": true})
	if out = call(t, e, "api_env", nil); !strings.Contains(out, "active: dev") || strings.Contains(out, "pw-secret") || !strings.Contains(out, "user=ann") {
		t.Fatalf("api_env list %s", out)
	}
	out = call(t, e, "api_send", map[string]any{"id": id})
	if !strings.Contains(out, "200 OK") || !strings.Contains(out, "tests: 1 passed, 1 failed") || !strings.Contains(out, "✗ fails") ||
		strings.Contains(out, "tok-very-secret") || strings.Contains(out, "k-secret") || !strings.Contains(out, `"items"`) || !strings.Contains(out, "session api:my-apis") {
		t.Fatalf("api_send %s", out)
	}
	out = call(t, e, "api_send", map[string]any{"request": map[string]any{"url": srv.URL + "/inline", "method": "POST", "body": map[string]any{"mode": "json", "raw": `{"x":1}`}}})
	if !strings.Contains(out, "200 OK") || !strings.Contains(out, "/inline") {
		t.Fatalf("api_send inline %s", out)
	}
	if out = call(t, e, "api_history", nil); strings.Count(out, "\n") != 2 || !strings.Contains(out, "tests 1✓ 1✗ Me") || !strings.Contains(out, "(unsaved)") {
		t.Fatalf("api_history %s", out)
	}
	out = call(t, e, "api_run", map[string]any{"id": "collections/tools", "iterations": 2, "wait": 20})
	if !strings.Contains(out, "· done ·") || !strings.Contains(out, "2/2 sends: 0 passed, 2 failed") || !strings.Contains(out, "✗ fails") || !strings.Contains(out, "report: ") {
		t.Fatalf("api_run %s", out)
	}
	run := strings.Fields(out)[1]
	if out = call(t, e, "api_run", map[string]any{"run": run, "wait": 0}); !strings.Contains(out, "run "+run) {
		t.Fatalf("api_run status %s", out)
	}
	// the flows are readable with net_get on the API session
	if out = call(t, e, "net_get", map[string]any{"id": "f1", "session": "api:my-apis"}); !strings.Contains(out, "/me") {
		t.Fatalf("net_get %s", out)
	}
	if out = call(t, e, "api_import", map[string]any{"text": "curl " + srv.URL + "/c", "into": "collections/tools"}); !strings.Contains(out, "imported curl: 1 items") {
		t.Fatalf("api_import %s", out)
	}
	if out = call(t, e, "api_export", map[string]any{"id": "collections/tools", "format": "postman"}); !strings.Contains(out, "tools.postman_collection.json") {
		t.Fatalf("api_export %s", out)
	}
	if out = call(t, e, "api_delete", map[string]any{"id": id}); !strings.Contains(out, "deleted") {
		t.Fatalf("api_delete %s", out)
	}
	// with secrets allowed, agents see them
	st := e.svc.Settings()
	st.ShowSecretsToAI = true
	e.svc.SetSettings(st)
	if out = call(t, e, "api_env", map[string]any{"action": "get", "id": "dev"}); !strings.Contains(out, "pw = pw-secret (secret)") {
		t.Fatalf("api_env get with secrets %s", out)
	}
	var names []string
	for _, n := range mcp.New(e.svc).Tools() {
		if strings.HasPrefix(n, "api_") {
			names = append(names, n)
		}
	}
	if strings.Join(names, ",") != "api_delete,api_env,api_export,api_get,api_history,api_import,api_run,api_save,api_send,api_tree" {
		t.Fatalf("tools %v", names)
	}
}

// Names the engine itself dials (the proxy port's CONNECT, map_remote to a name) are looked up with its resolver.
func TestProxyDialsByName(t *testing.T) {
	srv := jsonEcho(t)
	other := jsonEcho(t)
	_, port, _ := net.SplitHostPort(strings.TrimPrefix(srv.URL, "http://"))
	_, oport, _ := net.SplitHostPort(strings.TrimPrefix(other.URL, "http://"))
	dns := dnstest.Start(t, map[string]string{"term.test": "127.0.0.1", "mapped-to.test": "127.0.0.1"})
	r := &resolve.Resolver{Fallback: []netip.AddrPort{}, System: func() bool { return false }}
	r.SetServers([]netip.AddrPort{dns.Addr})
	svc, err := service.New(service.Options{DataDir: t.TempDir(), Resolver: r})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	px := &proxy.Server{Engine: svc.Engine, Addr: "127.0.0.1:0", CertPEM: svc.CA.CertPEM}
	if err := px.Listen(); err != nil {
		t.Fatal(err)
	}
	go px.Serve(ctx)
	t.Cleanup(func() { cancel(); svc.Close() })
	// a terminal tool's CONNECT to host:port (not recorded: no capture runs)
	c := dialConnect(t, px.Addr, "term.test:"+port)
	fmt.Fprintf(c, "GET /tunnel HTTP/1.1\r\nHost: term.test:%s\r\nConnection: close\r\n\r\n", port)
	resp, err := http.ReadResponse(bufio.NewReader(c), nil)
	if err != nil || resp.StatusCode != 200 {
		t.Fatalf("CONNECT by name: %v %v", resp, err)
	}
	c.Close()
	// map_remote to a name
	if err := svc.StartCapture(service.StartOptions{}); err != nil {
		t.Fatal(err)
	}
	e := &env{svc: svc, proxy: px.Addr, mcp: mcp.New(svc)}
	addRule(t, e, `{"match":"path:/to-other","action":{"type":"map_remote","url":"http://mapped-to.test:`+oport+`/v2"}}`)
	_, body := get(t, e.client(false), "http://127.0.0.1:"+port+"/to-other")
	if !strings.Contains(body, `"path":"/v2/to-other"`) || !strings.Contains(body, "mapped-to.test") {
		t.Fatalf("map_remote by name: %s", body)
	}
}
