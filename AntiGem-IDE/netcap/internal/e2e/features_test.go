package e2e

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"reflect"
	"strconv"
	"strings"
	"testing"
	"time"

	"antigem/netcap/internal/flow"
	"antigem/netcap/internal/netsim"
	"antigem/netcap/internal/rules"
	"antigem/netcap/internal/service"
)

func flagged(r service.UIRow, flag string) bool {
	for _, f := range r.Flags {
		if f == flag {
			return true
		}
	}
	return false
}

// rowsOf lists the finished rows matching q.
func (u *uiEnv) rowsOf(t *testing.T, q string, n int) []service.UIRow {
	t.Helper()
	var res service.UIRowsResult
	var done []service.UIRow
	for i := 0; i < 200; i++ {
		u.get(t, "/v1/ui/rows?q="+url.QueryEscape(q), &res)
		done = done[:0]
		for _, r := range res.Rows {
			if r.Done {
				done = append(done, r)
			}
		}
		if len(done) >= n {
			return done
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatalf("want %d rows for %q, have %+v", n, q, res.Rows)
	return nil
}

func TestHostsOverrideProxy(t *testing.T) {
	u := setupUI(t)
	st := u.svc.Settings()
	st.InsecureUpstream = append(st.InsecureUpstream, "mapped.test")
	u.svc.SetSettings(st)
	plain := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, "plain host="+r.Host) }))
	defer plain.Close()
	secure := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		io.WriteString(w, "tls sni="+r.TLS.ServerName+" host="+r.Host)
	}))
	defer secure.Close()
	var hosts struct{ Hosts []service.HostEntry }
	if code := u.do(t, "POST", "/v1/ui/hosts", map[string]any{"hosts": []map[string]any{{"host": "bad name", "ip": "1.2.3.4"}}}, &hosts); code != 400 {
		t.Fatalf("a bad host must be refused: %d", code)
	}
	u.post(t, "/v1/ui/hosts", map[string]any{"hosts": []map[string]any{{"host": "Mapped.Test", "ip": "127.0.0.1"}, {"host": "*.off.test", "ip": "::1", "on": false}}}, &hosts)
	if len(hosts.Hosts) != 2 || hosts.Hosts[0] != (service.HostEntry{Host: "mapped.test", IP: "127.0.0.1", On: true}) || hosts.Hosts[1].On {
		t.Fatalf("hosts: %+v", hosts)
	}
	u.get(t, "/v1/ui/hosts", &hosts)
	if len(hosts.Hosts) != 2 {
		t.Fatalf("GET hosts: %+v", hosts)
	}
	c := u.client(true)
	pp := strings.TrimPrefix(plain.URL, "http://127.0.0.1")
	sp := strings.TrimPrefix(secure.URL, "https://127.0.0.1")
	if _, body := get(t, c, "http://mapped.test"+pp+"/a"); body != "plain host=mapped.test"+pp {
		t.Fatalf("plain: %s", body)
	}
	if _, body := get(t, c, "https://mapped.test"+sp+"/b"); body != "tls sni=mapped.test host=mapped.test"+sp {
		t.Fatalf("tls: %s", body)
	}
	for _, r := range u.rowsOf(t, "host:mapped.test", 2) {
		if !flagged(r, "hosts") {
			t.Fatalf("flow without the hosts flag: %+v", r)
		}
	}
	// agents: list, set, remove
	out := call(t, u.env, "net_hosts", map[string]any{"action": "set", "host": "api.dev.test", "ip": "10.0.0.9"})
	if !strings.Contains(out, "api.dev.test → 10.0.0.9 (on)") || !strings.Contains(out, "mapped.test → 127.0.0.1 (on)") {
		t.Fatalf("net_hosts set: %s", out)
	}
	call(t, u.env, "net_hosts", map[string]any{"action": "set", "host": "api.dev.test", "on": false})
	if ip, ok := u.svc.HostLookup("api.dev.test"); ok {
		t.Fatalf("switched off, still %v", ip)
	}
	out = call(t, u.env, "net_hosts", map[string]any{"action": "remove", "host": "mapped.test"})
	if strings.Contains(out, "mapped.test") {
		t.Fatalf("net_hosts remove: %s", out)
	}
	if !strings.Contains(call(t, u.env, "net_status", nil), "hosts list: 0") && strings.Contains(call(t, u.env, "net_status", nil), "hosts list") {
		t.Fatalf("status: %s", call(t, u.env, "net_status", nil))
	}
}

func TestNetworkConditions(t *testing.T) {
	u := setupUI(t)
	big := bytes.Repeat([]byte("x"), 400<<10)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n, _ := io.Copy(io.Discard, r.Body)
		if r.URL.Path == "/big" {
			w.Write(big)
			return
		}
		fmt.Fprintf(w, "got %d", n)
	}))
	defer srv.Close()
	var cond service.UIConditions
	u.get(t, "/v1/ui/conditions", &cond)
	if cond.Preset != "off" || len(cond.Presets) != 5 || cond.Presets[2] != (service.UIPreset{ID: "3g", LatencyMs: 560, DownKbps: 1440, UpKbps: 675}) {
		t.Fatalf("conditions: %+v", cond)
	}
	var raw map[string]any
	u.get(t, "/v1/ui/conditions", &raw)
	if p := raw["presets"].([]any)[0].(map[string]any); p["id"] != "offline" || raw["loss_pct"] != float64(0) {
		t.Fatalf("JSON shape: %v", raw)
	}
	if code := u.do(t, "POST", "/v1/ui/conditions", map[string]any{"preset": "custom", "latency_ms": 20000}, nil); code != 400 {
		t.Fatalf("latency over 10 s must be refused: %d", code)
	}
	u.post(t, "/v1/ui/conditions", map[string]any{"preset": "3g", "latency_ms": 1}, &cond)
	if cond.Preset != "3g" || cond.LatencyMs != 560 {
		t.Fatalf("3g: %+v", cond)
	}
	var st service.UIState
	u.get(t, "/v1/ui/state", &st)
	if st.Conditions != "3g" {
		t.Fatalf("state: %+v", st)
	}

	timed := func(c *http.Client, method, path string, body []byte) (time.Duration, string, error) {
		t0 := time.Now()
		req, _ := http.NewRequest(method, srv.URL+path, bytes.NewReader(body))
		resp, err := c.Do(req)
		if err != nil {
			return time.Since(t0), "", err
		}
		b, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		return time.Since(t0), string(b), nil
	}
	// latency: once per request (half each way) plus once for a new connection
	call(t, u.env, "net_conditions", map[string]any{"latency_ms": 300})
	c := u.client(false)
	d1, _, err := timed(c, "GET", "/a", nil)
	if err != nil {
		t.Fatal(err)
	}
	d2, _, _ := timed(c, "GET", "/a", nil)
	if d1 < 580*time.Millisecond || d2 < 290*time.Millisecond || d2 > 550*time.Millisecond {
		t.Fatalf("latency 300 ms: new connection %s, kept-alive %s", d1, d2)
	}
	// bandwidth: 4000 kbit/s = 500 KB/s each way
	call(t, u.env, "net_conditions", map[string]any{"preset": "custom", "down_kbps": 4000, "up_kbps": 4000})
	if out := call(t, u.env, "net_conditions", nil); !strings.Contains(out, "down 4000 kbit/s, up 4000 kbit/s") {
		t.Fatalf("net_conditions: %s", out)
	}
	dd, body, err := timed(c, "GET", "/big", nil)
	if err != nil || len(body) != len(big) || dd < 600*time.Millisecond || dd > 3*time.Second {
		t.Fatalf("download 400 KB at 500 KB/s: %s %v", dd, err)
	}
	du, body, err := timed(c, "POST", "/up", big)
	if err != nil || body != "got 409600" || du < 600*time.Millisecond || du > 3*time.Second {
		t.Fatalf("upload 400 KB at 500 KB/s: %s %q %v", du, body, err)
	}
	u.post(t, "/v1/ui/conditions", map[string]any{"preset": "off"}, nil)
	if d, _, _ := timed(c, "GET", "/big", nil); d > 500*time.Millisecond {
		t.Fatalf("no limit: %s", d)
	}
	// offline: open connections are closed, new ones refused
	if u.svc.Sim.Open() == 0 {
		t.Fatal("the client's connection should be open")
	}
	u.post(t, "/v1/ui/conditions", map[string]any{"preset": "offline"}, nil)
	if u.svc.Sim.Open() != 0 {
		t.Fatalf("offline left %d connections open", u.svc.Sim.Open())
	}
	if _, _, err := timed(u.client(false), "GET", "/a", nil); err == nil {
		t.Fatal("offline: the request should fail")
	}
	// a CONNECT through the proxy port is refused before anything is dialed
	if _, err := u.client(false).Get("https://" + strings.TrimPrefix(srv.URL, "http://") + "/a"); err == nil || !strings.Contains(err.Error(), "Service Unavailable") {
		t.Fatalf("offline CONNECT: %v", err)
	}
	u.post(t, "/v1/ui/conditions", map[string]any{"preset": "off"}, nil)
	if _, body, err := timed(u.client(false), "GET", "/a", nil); err != nil || body != "got 0" {
		t.Fatalf("online again: %q %v", body, err)
	}
	// kept after a restart
	u.svc.SetConditions(netsim.Profile{Preset: "4g"})
	svc2, err := service.New(service.Options{DataDir: u.svc.DataDir()})
	if err != nil {
		t.Fatal(err)
	}
	defer svc2.Close()
	if svc2.Sim.Get().Preset != "4g" {
		t.Fatalf("not kept: %+v", svc2.Sim.Get())
	}
}

func TestBreakpointEditsAndRule(t *testing.T) {
	u := setupUI(t)
	srv, seen := uiEchoServer(t)
	last := func() echoed { s := seen(); return s[len(s)-1] }
	c := u.client(false)
	send := func(method, path, body string, h map[string]string) chan string {
		ch := make(chan string, 1)
		go func() {
			req, _ := http.NewRequest(method, srv.URL+path, strings.NewReader(body))
			for k, v := range h {
				req.Header.Set(k, v)
			}
			resp, err := c.Do(req)
			if err != nil {
				ch <- "error " + err.Error()
				return
			}
			b, _ := io.ReadAll(resp.Body)
			resp.Body.Close()
			ch <- fmt.Sprintf("%d %s", resp.StatusCode, b)
		}()
		return ch
	}
	hdr := map[string]string{"Content-Type": "application/json", "X-Old": "1", "X-Keep": "k"}

	// 1. a request edited at a breakpoint: headers and JSON body
	u.post(t, "/v1/ui/breaknext", map[string]any{"match": "path:/edit", "phase": "request"}, nil)
	ans := send("POST", "/edit?page=1", `{"a":1,"b":"x","list":[1,2]}`, hdr)
	p := u.waitPaused(t, 1)[0]
	var edited flow.Headers
	for _, kv := range p.Headers {
		if kv[0] != "X-Old" {
			edited = append(edited, kv)
		}
	}
	edited = append(edited, [2]string{"X-New", "yes"})
	u.post(t, "/v1/ui/paused/resolve", map[string]any{"id": p.ID, "replace": map[string]any{
		"headers": edited, "body_text": `{"a":2,"c":true,"list":[1,2]}`}}, nil)
	if a := <-ans; a != `200 {"len":29}` {
		t.Fatalf("app got %s", a)
	}
	id := "f" + strconv.FormatInt(p.Flow, 10)
	if r := u.rowsOf(t, "path:/edit", 1)[0]; !flagged(r, "edited") {
		t.Fatalf("row flags: %+v", r.Flags)
	}
	var edits struct{ Edits []service.UIEdit }
	u.get(t, "/v1/ui/edits?id="+id, &edits)
	if len(edits.Edits) != 1 {
		t.Fatalf("edits: %+v", edits)
	}
	e := edits.Edits[0]
	if e.Phase != "request" || e.By != "breakpoint" || e.Answered || e.Status != nil || e.Method != nil || e.URL != nil ||
		fmt.Sprint(e.Headers.Removed) != "[[X-Old 1]]" || fmt.Sprint(e.Headers.Added) != "[[X-New yes]]" || len(e.Headers.Changed) != 0 {
		t.Fatalf("edit: %+v", e)
	}
	if !e.Body.Changed || e.Body.FromSize != 28 || e.Body.ToSize != 29 || e.Body.JSONChanges == nil ||
		!strings.Contains(e.Body.Diff, "-  \"a\": 1,") || !strings.Contains(e.Body.Diff, "+  \"a\": 2,") || !strings.HasPrefix(e.Body.Diff, "--- before\n+++ after\n@@") {
		t.Fatalf("body: %+v", e.Body)
	}
	ops, _ := json.Marshal(*e.Body.JSONChanges)
	if string(ops) != `[{"path":".a","op":"set","value":2},{"path":".b","op":"delete","value":null},{"path":".c","op":"set","value":true}]` {
		t.Fatalf("json changes: %s", ops)
	}
	var raw map[string]any
	u.get(t, "/v1/ui/edits?id="+id, &raw)
	if e0 := raw["edits"].([]any)[0].(map[string]any); e0["status"] != nil || e0["method"] != nil {
		t.Fatalf("unchanged parts are null: %v", e0)
	}
	// the edit as a rule: saved and applied to the next request, it does the same
	var sug struct{ Rule map[string]any }
	u.post(t, "/v1/ui/edits/rule", map[string]any{"id": id, "phase": "request"}, &sug)
	if _, hasID := sug.Rule["id"]; hasID || sug.Rule["name"] != "From breakpoint "+id || sug.Rule["enabled"] != true ||
		sug.Rule["match"] != "method:POST host:127.0.0.1 path:/edit" || sug.Rule["phase"] != "request" {
		t.Fatalf("rule: %v", sug.Rule)
	}
	var saved struct{ Rule *rules.Rule }
	u.post(t, "/v1/ui/rules", map[string]any{"rule": sug.Rule}, &saved)
	if a := <-send("POST", "/edit?page=2", `{"a":1,"b":"x","list":[1,2]}`, hdr); !strings.HasPrefix(a, "200 ") {
		t.Fatalf("with the rule: %s", a)
	}
	g := last()
	var gotBody, wantBody any
	json.Unmarshal([]byte(g.Body), &gotBody)
	json.Unmarshal([]byte(`{"a":2,"c":true,"list":[1,2]}`), &wantBody)
	if g.Header.Get("X-Old") != "" || g.Header.Get("X-New") != "yes" || g.Header.Get("X-Keep") != "k" || !reflect.DeepEqual(gotBody, wantBody) {
		t.Fatalf("the rule did not repeat the edit: %+v", g)
	}
	u.post(t, "/v1/ui/rules/remove", map[string]any{"id": saved.Rule.ID}, nil)

	// 2. a response edited: status, a header, the body
	var bp struct{ Rule *rules.Rule }
	u.post(t, "/v1/ui/rules", map[string]any{"rule": map[string]any{"match": "path:/res", "phase": "response", "action": map[string]any{"type": "breakpoint"}}}, &bp)
	ans = send("GET", "/res", "", nil)
	p = u.waitPaused(t, 1)[0]
	u.post(t, "/v1/ui/paused/resolve", map[string]any{"id": p.ID, "replace": map[string]any{"status": 201,
		"headers": [][2]string{{"Content-Type", "text/plain"}, {"X-R", "1"}}, "body_text": "new body"}}, nil)
	if a := <-ans; a != "201 new body" {
		t.Fatalf("app got %s", a)
	}
	u.post(t, "/v1/ui/rules/remove", map[string]any{"id": bp.Rule.ID}, nil)
	rid := "f" + strconv.FormatInt(p.Flow, 10)
	u.rowsOf(t, "path:/res", 1)
	edits.Edits = nil
	u.get(t, "/v1/ui/edits?id="+rid, &edits)
	e = edits.Edits[0]
	if e.Phase != "response" || e.Status == nil || *e.Status != (service.UIFromTo[int]{From: 200, To: 201}) || !e.Body.Changed ||
		fmt.Sprint(e.Headers.Changed) != "[[Content-Type application/json text/plain]]" || e.Body.JSONChanges != nil ||
		!strings.Contains(e.Body.Diff, "-{\"len\":0}\n+new body") {
		t.Fatalf("response edit: %+v", e)
	}
	u.post(t, "/v1/ui/edits/rule", map[string]any{"id": rid, "phase": "response"}, &sug)
	act := sug.Rule["action"].(map[string]any)
	if act["type"] != "rewrite" || act["set_status"] != float64(201) || act["body"] != "new body" {
		t.Fatalf("response rule: %v", sug.Rule)
	}
	u.post(t, "/v1/ui/rules", map[string]any{"rule": sug.Rule}, &saved)
	if a := <-send("GET", "/res", "", nil); a != "201 new body" {
		t.Fatalf("with the response rule: %s", a)
	}
	u.post(t, "/v1/ui/rules/remove", map[string]any{"id": saved.Rule.ID}, nil)

	// 3. answered with a made-up response
	u.post(t, "/v1/ui/breaknext", map[string]any{"match": "path:/ans"}, nil)
	ans = send("GET", "/ans", "", nil)
	p = u.waitPaused(t, 1)[0]
	u.post(t, "/v1/ui/paused/resolve", map[string]any{"id": p.ID, "action": "respond", "respond": map[string]any{"status": 418,
		"headers": [][2]string{{"Content-Type", "text/plain"}}, "body_text": "teapot"}}, nil)
	if a := <-ans; a != "418 teapot" {
		t.Fatalf("answered: %s", a)
	}
	aid := "f" + strconv.FormatInt(p.Flow, 10)
	u.rowsOf(t, "path:/ans", 1)
	edits.Edits = nil
	u.get(t, "/v1/ui/edits?id="+aid, &edits)
	e = edits.Edits[0]
	if !e.Answered || e.Phase != "request" || *e.Status != (service.UIFromTo[int]{From: 0, To: 418}) || e.Body.FromSize != 0 || e.Body.ToSize != 6 {
		t.Fatalf("answered edit: %+v", e)
	}
	n := len(seen())
	u.post(t, "/v1/ui/edits/rule", map[string]any{"id": aid, "phase": "request"}, &sug)
	if act := sug.Rule["action"].(map[string]any); act["type"] != "mock" || act["status"] != float64(418) || act["body"] != "teapot" {
		t.Fatalf("mock rule: %v", sug.Rule)
	}
	u.post(t, "/v1/ui/rules", map[string]any{"rule": sug.Rule}, nil)
	if a := <-send("GET", "/ans", "", nil); a != "418 teapot" || len(seen()) != n {
		t.Fatalf("the mock rule: %s (server asked %d times)", a, len(seen())-n)
	}
	var e404 struct{ Error string }
	if code := u.do(t, "POST", "/v1/ui/edits/rule", map[string]any{"id": aid, "phase": "response"}, &e404); code != 404 {
		t.Fatalf("no response edit: %d %+v", code, e404)
	}
	plainRow := u.rowsOf(t, "path:/edit", 2)[0] // the one the rule changed (no breakpoint)
	edits.Edits = nil
	u.get(t, "/v1/ui/edits?id=f"+strconv.FormatInt(plainRow.ID, 10), &edits)
	if edits.Edits == nil || len(edits.Edits) != 0 {
		t.Fatalf("a flow without edits: %+v", edits)
	}
	// an unchanged "apply" is not an edit
	u.post(t, "/v1/ui/breaknext", map[string]any{"match": "path:/same"}, nil)
	ans = send("POST", "/same", `{"z":1}`, map[string]string{"Content-Type": "application/json"})
	p = u.waitPaused(t, 1)[0]
	u.post(t, "/v1/ui/paused/resolve", map[string]any{"id": p.ID, "replace": map[string]any{"headers": p.Headers, "body_text": *p.BodyText}}, nil)
	<-ans
	if r := u.rowsOf(t, "path:/same", 1)[0]; flagged(r, "edited") {
		t.Fatalf("nothing changed but edited: %+v", r.Flags)
	}
}

func TestCodeSaveAndPrivacyRoutes(t *testing.T) {
	u := setupUI(t)
	srv, _ := uiEchoServer(t)
	c := u.client(false)
	req, _ := http.NewRequest("POST", srv.URL+"/v1/track?api_key=abcdef123456", strings.NewReader(`{"email":"jane@gmail.com"}`))
	req.Header.Set("Content-Type", "application/json")
	resp, err := c.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	row := u.rowsOf(t, "path:/v1/track", 1)[0]
	id := "f" + strconv.FormatInt(row.ID, 10)
	var code service.UICode
	u.get(t, "/v1/ui/code?id="+id+"&lang=python", &code)
	if code.Lang != "python" || !strings.Contains(code.Code, `data = "{\"email\":\"jane@gmail.com\"}".encode("utf-8")`) || code.BodyFile != "" {
		t.Fatalf("code: %+v", code)
	}
	u.get(t, "/v1/ui/code?id="+id+"&inline_max=4", &code)
	if code.Lang != "curl" || code.BodyFile == "" || !strings.Contains(code.Code, "--data-binary @") {
		t.Fatalf("curl with a file: %+v", code)
	}
	var old struct{ Curl string }
	u.get(t, "/v1/ui/curl?id="+id, &old)
	if !strings.Contains(old.Curl, "--data-raw") {
		t.Fatalf("old route: %s", old.Curl)
	}
	var saved service.UISaved
	u.post(t, "/v1/ui/save", map[string]any{"id": row.ID, "what": "request"}, &saved)
	b, _ := os.ReadFile(saved.Path)
	if !strings.HasPrefix(string(b), "POST /v1/track?api_key=abcdef123456 HTTP/1.1\r\nHost: 127.0.0.1") || !strings.HasSuffix(string(b), "\r\n\r\n"+`{"email":"jane@gmail.com"}`) {
		t.Fatalf("saved request: %q", b)
	}
	var priv service.UIPrivacy
	u.get(t, "/v1/ui/privacy", &priv)
	if len(priv.Apps) != 1 || priv.ReportPath == "" {
		t.Fatalf("privacy: %+v", priv)
	}
	kinds := map[string]bool{}
	for _, f := range priv.Apps[0].Findings {
		kinds[f.Kind] = true
	}
	if !kinds["email"] || !kinds["secret_in_url"] {
		t.Fatalf("privacy findings: %+v", priv.Apps[0].Findings)
	}
	out := call(t, u.env, "net_privacy", nil)
	if !strings.Contains(out, "j***@gmail.com") || strings.Contains(out, "jane@") || !strings.Contains(out, "full report: "+priv.ReportPath) {
		t.Fatalf("net_privacy: %s", out)
	}
}
