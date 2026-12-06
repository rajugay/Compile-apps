package apis

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// seen is what the echo server got.
type seen struct {
	Method  string            `json:"method"`
	Path    string            `json:"path"`
	Query   string            `json:"query"`
	Headers map[string]string `json:"headers"`
	Body    string            `json:"body"`
	Form    map[string]string `json:"form"`
	Files   map[string]string `json:"files"`
}

type echoServer struct {
	*httptest.Server
	mu     sync.Mutex
	last   seen
	paths  []string
	tokens atomic.Int32
}

func newEcho(t *testing.T) *echoServer {
	t.Helper()
	e := &echoServer{}
	e.Server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/token" {
			e.tokens.Add(1)
			_ = r.ParseForm()
			u, p, _ := r.BasicAuth()
			if u != "cid" || p != "csecret" || r.PostForm.Get("grant_type") != "client_credentials" || r.PostForm.Get("scope") != "read" {
				w.WriteHeader(401)
				io.WriteString(w, `{"error":"bad client"}`)
				return
			}
			w.Header().Set("Content-Type", "application/json")
			io.WriteString(w, `{"access_token":"tok123","token_type":"bearer","expires_in":3600}`)
			return
		}
		if strings.HasPrefix(r.URL.Path, "/status/") {
			code, _ := strconv.Atoi(strings.TrimPrefix(r.URL.Path, "/status/"))
			if code >= 300 && code < 400 {
				w.Header().Set("Location", "/echo/redirected")
			}
			w.WriteHeader(code)
			return
		}
		s := seen{Method: r.Method, Path: r.URL.Path, Query: r.URL.RawQuery, Headers: map[string]string{}, Form: map[string]string{}, Files: map[string]string{}}
		for k, v := range r.Header {
			s.Headers[k] = strings.Join(v, ", ")
		}
		if strings.HasPrefix(r.Header.Get("Content-Type"), "multipart/") {
			if err := r.ParseMultipartForm(1 << 20); err == nil {
				for k, v := range r.MultipartForm.Value {
					s.Form[k] = v[0]
				}
				for k, fh := range r.MultipartForm.File {
					f, _ := fh[0].Open()
					b, _ := io.ReadAll(f)
					f.Close()
					s.Files[k] = fh[0].Filename + ":" + string(b)
				}
			}
		} else {
			b, _ := io.ReadAll(r.Body)
			s.Body = string(b)
		}
		e.mu.Lock()
		e.last = s
		e.paths = append(e.paths, r.URL.Path)
		e.mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("X-Echo", "yes")
		_ = json.NewEncoder(w).Encode(s)
	}))
	t.Cleanup(e.Close)
	return e
}

func (e *echoServer) seen() seen {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.last
}

func (e *echoServer) allPaths() []string {
	e.mu.Lock()
	defer e.mu.Unlock()
	return append([]string(nil), e.paths...)
}

func js(v any) json.RawMessage {
	b, _ := json.Marshal(v)
	return b
}

func send(t *testing.T, m *Manager, in SendInput) *SendResult {
	t.Helper()
	res, err := m.Send(context.Background(), in)
	if err != nil {
		t.Fatalf("send %s: %v", in.ID, err)
	}
	return res
}

func readVars(t *testing.T, path, key string) []Var {
	t.Helper()
	o, err := readObject(path)
	if err != nil {
		t.Fatal(err)
	}
	var v []Var
	_ = json.Unmarshal(o.raw(key), &v)
	return v
}

func varValue(list []Var, key string) (string, bool) { return lookupVars(list, key) }

// shop makes a collection with variables and bearer auth, a folder with basic auth, an active environment and globals.
func shop(t *testing.T, m *Manager, base string) (coll, folder string) {
	t.Helper()
	coll = mustSave(t, m, SaveInput{Kind: "collection", Data: js(map[string]any{"name": "Shop",
		"variables": []Var{{Key: "base", Value: base, On: true}, {Key: "who", Value: "coll", On: true}},
		"auth":      map[string]any{"type": "bearer", "token": "{{token}}"}})})
	folder = mustSave(t, m, SaveInput{Kind: "folder", Parent: strp(coll), Data: js(map[string]any{"name": "Admin",
		"auth": map[string]any{"type": "basic", "username": "user", "password": "{{pw}}"}})})
	if _, _, err := m.EnvAction("", "save", "", js(map[string]any{"name": "Staging", "values": []Var{{Key: "token", Value: "envtok", On: true},
		{Key: "who", Value: "env", On: true}, {Key: "pw", Value: "pass", Secret: true, On: true}}})); err != nil {
		t.Fatal(err)
	}
	if _, _, err := m.EnvAction("", "select", "staging", nil); err != nil {
		t.Fatal(err)
	}
	if _, _, err := m.EnvAction("", "globals", "", js(map[string]any{"values": []Var{{Key: "g", Value: "glob", On: true}, {Key: "who", Value: "glob", On: true}}})); err != nil {
		t.Fatal(err)
	}
	return coll, folder
}

func TestVariablesAndAuth(t *testing.T) {
	srv := newEcho(t)
	m := newTestManager(t)
	coll, folder := shop(t, m, srv.URL)
	get := mustSave(t, m, SaveInput{Kind: "request", Parent: strp(coll), Data: js(map[string]any{"name": "Get", "method": "get",
		"url": "{{base}}/echo/{{who}}?x=1",
		"params": []map[string]any{{"key": "q", "value": "{{g}}"}, {"key": "off", "value": "1", "on": false}, {"key": "n", "value": "{{$randomInt}}"},
			{"key": "sp", "value": "a b&c"}},
		"headers": []map[string]any{{"key": "X-Who", "value": "{{who}}"}, {"key": "X-Off", "value": "1", "on": false}}})})
	res := send(t, m, SendInput{ID: get})
	if res.Error != "" || res.Status != 200 {
		t.Fatalf("send: %+v", res)
	}
	s := srv.seen()
	if s.Method != "GET" || s.Path != "/echo/env" { // the environment wins over the collection and the globals
		t.Fatalf("seen %+v", s)
	}
	if !strings.HasPrefix(s.Query, "x=1&q=glob&n=") || !strings.HasSuffix(s.Query, "&sp=a%20b%26c") || strings.Contains(s.Query, "off") {
		t.Fatalf("query %q", s.Query)
	}
	if s.Headers["X-Who"] != "env" || s.Headers["X-Off"] != "" || s.Headers["Authorization"] != "Bearer envtok" {
		t.Fatalf("headers %+v", s.Headers)
	}
	if res.Resolved.Method != "GET" || !strings.HasPrefix(res.Resolved.URL, srv.URL+"/echo/env?x=1&q=glob") {
		t.Fatalf("resolved %+v", res.Resolved)
	}
	// runtime (pm.variables) and data rows come first
	send(t, m, SendInput{ID: get, Data: map[string]any{"who": "row"}})
	if p := srv.seen().Path; p != "/echo/row" {
		t.Fatalf("data row: %s", p)
	}
	send(t, m, SendInput{ID: get, Runtime: map[string]any{"who": "rt"}, Data: map[string]any{"who": "row"}})
	if p := srv.seen().Path; p != "/echo/rt" {
		t.Fatalf("runtime: %s", p)
	}
	// no environment: the collection's value, then the globals
	none := ""
	send(t, m, SendInput{ID: get, Environment: &none})
	if s := srv.seen(); s.Path != "/echo/coll" || s.Headers["Authorization"] != "Bearer {{token}}" && s.Headers["Authorization"] != "" {
		t.Fatalf("no environment: %+v", s)
	}

	// the folder's basic auth
	admin := mustSave(t, m, SaveInput{Kind: "request", Parent: strp(folder), Data: js(map[string]any{"name": "Admin call", "url": "{{base}}/echo/admin"})})
	send(t, m, SendInput{ID: admin})
	if a := srv.seen().Headers["Authorization"]; a != "Basic "+base64.StdEncoding.EncodeToString([]byte("user:pass")) {
		t.Fatalf("folder basic auth: %q", a)
	}
	// a request's own auth: none, api key in the query and in a header
	own := func(auth map[string]any) seen {
		t.Helper()
		send(t, m, SendInput{ID: admin, Request: js(map[string]any{"name": "Admin call", "url": "{{base}}/echo/own", "auth": auth})})
		return srv.seen()
	}
	if s := own(map[string]any{"type": "none"}); s.Headers["Authorization"] != "" {
		t.Fatalf("auth none: %+v", s.Headers)
	}
	if s := own(map[string]any{"type": "apikey", "key": "api_key", "value": "{{token}}", "in": "query"}); s.Query != "api_key=envtok" {
		t.Fatalf("api key query: %q", s.Query)
	}
	if s := own(map[string]any{"type": "apikey", "key": "X-Key", "value": "k1"}); s.Headers["X-Key"] != "k1" {
		t.Fatalf("api key header: %+v", s.Headers)
	}
	// OAuth 2 client credentials: one token request, then the cached token
	oauth := map[string]any{"type": "oauth2_cc", "token_url": "{{base}}/token", "client_id": "cid", "client_secret": "csecret", "scope": "read"}
	for i := 0; i < 2; i++ {
		if s := own(oauth); s.Headers["Authorization"] != "Bearer tok123" {
			t.Fatalf("oauth2: %+v", s.Headers)
		}
	}
	if n := srv.tokens.Load(); n != 1 {
		t.Fatalf("token asked %d times", n)
	}
	bad := map[string]any{"type": "oauth2_cc", "token_url": "{{base}}/token", "client_id": "cid", "client_secret": "wrong"}
	res = send(t, m, SendInput{ID: admin, Request: js(map[string]any{"url": "{{base}}/echo/x", "auth": bad})})
	if !strings.Contains(res.Error, "oauth2 token") || !strings.Contains(res.Error, "401") {
		t.Fatalf("bad oauth: %q", res.Error)
	}
	// an unknown variable in the host is an error, not a send
	res = send(t, m, SendInput{Request: js(map[string]any{"url": "{{nohost}}/x"})})
	if !strings.Contains(res.Error, "nohost") || res.Status != 0 {
		t.Fatalf("unknown host variable: %+v", res)
	}
	// dynamic values
	sc := &scopes{}
	if v := sc.resolve("{{$guid}}|{{$timestamp}}|{{$isoTimestamp}}|{{$randomUUID}}"); strings.Contains(v, "{{") || len(strings.Split(v, "|")[0]) != 36 {
		t.Fatalf("dynamic: %s", v)
	}
	// settings: no redirects, a short timeout
	res = send(t, m, SendInput{Request: js(map[string]any{"url": srv.URL + "/status/302", "settings": map[string]any{"follow_redirects": false}})})
	if res.Status != 302 {
		t.Fatalf("redirect not followed: %+v", res)
	}
	res = send(t, m, SendInput{Request: js(map[string]any{"url": srv.URL + "/status/302"})})
	if res.Status != 200 || srv.seen().Path != "/echo/redirected" {
		t.Fatalf("redirect followed: %+v", res)
	}
}

func TestBodyModes(t *testing.T) {
	srv := newEcho(t)
	m := newTestManager(t)
	dir := t.TempDir()
	upload := filepath.Join(dir, "hello.txt")
	os.WriteFile(upload, []byte("file body"), 0o600)
	cases := []struct {
		name  string
		body  map[string]any
		check func(s seen) bool
	}{
		{"none", map[string]any{"mode": "none"}, func(s seen) bool { return s.Body == "" && s.Headers["Content-Type"] == "" }},
		{"json", map[string]any{"mode": "json", "raw": `{"v":"{{v}}"}`}, func(s seen) bool {
			return s.Body == `{"v":"1"}` && s.Headers["Content-Type"] == "application/json"
		}},
		{"raw", map[string]any{"mode": "raw", "raw": "<a>{{v}}</a>", "content_type": "text/xml"}, func(s seen) bool {
			return s.Body == "<a>1</a>" && s.Headers["Content-Type"] == "text/xml"
		}},
		{"raw default type", map[string]any{"mode": "raw", "raw": "hi"}, func(s seen) bool { return s.Headers["Content-Type"] == "text/plain" }},
		{"urlencoded", map[string]any{"mode": "urlencoded", "form": []map[string]any{{"key": "a", "value": "{{v}}"}, {"key": "b", "value": "x y&z"}, {"key": "c", "value": "no", "on": false}}},
			func(s seen) bool {
				return s.Body == "a=1&b=x+y%26z" && s.Headers["Content-Type"] == "application/x-www-form-urlencoded"
			}},
		{"multipart", map[string]any{"mode": "multipart", "form": []map[string]any{{"key": "t", "value": "{{v}}", "type": "text"},
			{"key": "up", "type": "file", "file": upload}}}, func(s seen) bool {
			return s.Form["t"] == "1" && s.Files["up"] == "hello.txt:file body" && strings.HasPrefix(s.Headers["Content-Type"], "multipart/form-data; boundary=")
		}},
		{"file", map[string]any{"mode": "file", "file": upload}, func(s seen) bool {
			return s.Body == "file body" && s.Headers["Content-Type"] == "text/plain; charset=utf-8"
		}},
		{"graphql", map[string]any{"mode": "graphql", "graphql": map[string]any{"query": "query { a(v: {{v}}) }", "variables": `{"x": 2}`}}, func(s seen) bool {
			var g map[string]any
			return json.Unmarshal([]byte(s.Body), &g) == nil && g["query"] == "query { a(v: 1) }" && g["variables"].(map[string]any)["x"] == 2.0 &&
				s.Headers["Content-Type"] == "application/json"
		}},
	}
	for _, c := range cases {
		res := send(t, m, SendInput{Request: js(map[string]any{"method": "POST", "url": srv.URL + "/body", "body": c.body}), Runtime: map[string]any{"v": "1"}})
		if res.Error != "" || res.Status != 200 {
			t.Fatalf("%s: %+v", c.name, res)
		}
		if s := srv.seen(); !c.check(s) {
			t.Fatalf("%s: seen %+v", c.name, s)
		}
	}
	// a missing file is an error before sending
	res := send(t, m, SendInput{Request: js(map[string]any{"method": "POST", "url": srv.URL, "body": map[string]any{"mode": "file", "file": filepath.Join(dir, "nope")}})})
	if !strings.Contains(res.Error, "not a readable file") {
		t.Fatalf("missing file: %+v", res)
	}
	// a bad mode can't be saved
	if _, err := m.SaveItem("", SaveInput{Kind: "request", Data: js(map[string]any{"body": map[string]any{"mode": "xml"}})}); err == nil {
		t.Fatal("bad body mode saved")
	}
}

func TestScripts(t *testing.T) {
	srv := newEcho(t)
	m := newTestManager(t)
	coll, folder := shop(t, m, srv.URL)
	if _, _, err := m.EnvAction("", "save", "staging", js(map[string]any{"values": []Var{{Key: "token", Value: "envtok", On: true},
		{Key: "gone", Value: "x", On: true}}})); err != nil {
		t.Fatal(err)
	}
	if _, err := m.SaveItem("", SaveInput{ID: coll, Merge: true, Data: js(map[string]any{"scripts": map[string]any{
		"pre":  `pm.variables.set("order", "c"); console.log("coll pre", pm.info.requestName, pm.info.eventName);`,
		"test": `pm.test("coll test", () => pm.expect(pm.response.code).to.be.below(300));`}})}); err != nil {
		t.Fatal(err)
	}
	if _, err := m.SaveItem("", SaveInput{ID: folder, Merge: true, Data: js(map[string]any{"auth": map[string]any{"type": "inherit"},
		"scripts": map[string]any{"pre": `pm.variables.set("order", pm.variables.get("order") + "f");`}})}); err != nil {
		t.Fatal(err)
	}
	req := mustSave(t, m, SaveInput{Kind: "request", Parent: strp(folder), Data: js(map[string]any{"name": "Scripted", "url": "{{base}}/echo/s",
		"scripts": map[string]any{
			"pre": `pm.variables.set("order", pm.variables.get("order") + "r");
pm.request.headers.add({key: "X-Order", value: pm.variables.get("order")});
pm.request.url.query.add("added=1");
pm.environment.set("token", "fromscript");
pm.sendRequest(pm.variables.get("base") + "/echo/side", function (err, res) { pm.variables.set("side", res.json().path); });
pm.request.headers.upsert({key: "X-Side", value: pm.variables.get("side")});`,
			"test": `pm.test("status 200", () => pm.response.to.have.status(200));
pm.test("fails", () => pm.expect(pm.response.json().method).to.equal("PUT"));
pm.test("json path", () => pm.response.to.have.jsonBody("method", "GET"));
pm.test("header", () => { pm.response.to.have.header("X-Echo"); pm.expect(pm.response.headers.get("x-echo")).to.eql("yes"); });
pm.test("chai", () => { pm.expect([1, 2]).to.include(2); pm.expect({a: {b: 1}}).to.have.nested.property("a.b", 1); pm.expect("abc").to.match(/b/); pm.expect(5).to.be.oneOf([4, 5]); pm.expect(null).to.be.null; pm.expect(1).to.not.equal(2); });
pm.test("sent", () => pm.expect(pm.request.headers.get("X-Order")).to.equal("cfr"));
pm.collectionVariables.set("cv", "1");
pm.globals.set("gv", "2");
pm.environment.unset("gone");
console.warn("done", 1 + 1, {a: 1});`}})})
	res := send(t, m, SendInput{ID: req})
	if res.Error != "" {
		t.Fatalf("send: %+v", res)
	}
	s := srv.seen()
	if s.Headers["X-Order"] != "cfr" || s.Headers["X-Side"] != "/echo/side" || s.Query != "added=1" { // outer → inner, pm.sendRequest
		t.Fatalf("pre-request scripts: %+v", s)
	}
	if s.Headers["Authorization"] != "Bearer fromscript" { // the folder now inherits the collection's bearer {{token}}
		t.Fatalf("auth after the pre-request script: %+v", s.Headers)
	}
	want := map[string]bool{"coll test": true, "status 200": true, "fails": false, "json path": true, "header": true, "chai": true, "sent": true}
	if len(res.Tests) != len(want) || res.Tests[0].Name != "coll test" {
		t.Fatalf("tests %+v", res.Tests)
	}
	for _, tr := range res.Tests {
		if ok, known := want[tr.Name]; !known || ok != tr.OK {
			t.Fatalf("test %+v", tr)
		}
		if tr.Name == "fails" && !strings.Contains(tr.Error, "expected 'GET' to equal 'PUT'") {
			t.Fatalf("failure text: %q", tr.Error)
		}
	}
	if len(res.Console) != 2 || res.Console[0] != "coll pre Scripted prerequest" || res.Console[1] != `warn: done 2 {"a":1}` {
		t.Fatalf("console %q", res.Console)
	}
	changed := strings.Join(res.VariablesChanged, ",")
	for _, k := range []string{"token", "cv", "gv", "gone"} {
		if !strings.Contains(changed, k) {
			t.Fatalf("variables_changed %v", res.VariablesChanged)
		}
	}
	// saved to the files, like Postman
	env := readVars(t, m.envPath("my-apis", "staging"), "values")
	if v, _ := varValue(env, "token"); v != "fromscript" {
		t.Fatalf("environment %+v", env)
	}
	if _, ok := varValue(env, "gone"); ok {
		t.Fatalf("unset kept: %+v", env)
	}
	if v, _ := varValue(readVars(t, filepath.Join(m.abs("my-apis", coll), "collection.json"), "variables"), "cv"); v != "1" {
		t.Fatal("collection variable not saved")
	}
	if v, _ := varValue(readVars(t, filepath.Join(m.wsDir("my-apis"), "workspace.json"), "globals"), "gv"); v != "2" {
		t.Fatal("global not saved")
	}
	// a failing pre-request script stops the send
	res = send(t, m, SendInput{ID: req, Request: js(map[string]any{"url": "{{base}}/echo/never", "scripts": map[string]any{"pre": "\n  throw new Error('boom')"}})})
	if !strings.Contains(res.Error, "pre-request script (request") || !strings.Contains(res.Error, "boom") || res.Status != 0 {
		t.Fatalf("failing pre-request: %+v", res)
	}
	if strings.Contains(strings.Join(srv.allPaths(), ","), "never") {
		t.Fatal("sent after a failing pre-request script")
	}
	// the time limit
	old := ScriptLimit
	ScriptLimit = 300 * time.Millisecond
	defer func() { ScriptLimit = old }()
	start := time.Now()
	res = send(t, m, SendInput{Request: js(map[string]any{"url": srv.URL + "/echo/loop", "scripts": map[string]any{"test": "while (true) {}"}})})
	if time.Since(start) > 5*time.Second || len(res.Tests) != 1 || res.Tests[0].OK || !strings.Contains(res.Tests[0].Error, "took longer") {
		t.Fatalf("endless test script: %+v", res.Tests)
	}
	// no environment selected: pm.environment changes are kept for this send only
	none := ""
	res = send(t, m, SendInput{Environment: &none, Request: js(map[string]any{"url": srv.URL + "/echo/x", "scripts": map[string]any{"test": `pm.environment.set("x", "1")`}})})
	if len(res.VariablesChanged) != 0 || !strings.Contains(strings.Join(res.Console, ""), "no environment is selected") {
		t.Fatalf("no environment: %+v", res)
	}
}
