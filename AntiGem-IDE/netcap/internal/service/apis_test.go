package service

import (
	"bytes"
	"compress/gzip"
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"strconv"
	"strings"
	"testing"
	"time"

	"antigem/netcap/internal/apis"
	"antigem/netcap/internal/flow"
	"antigem/netcap/internal/resolve"
	"antigem/netcap/internal/resolve/dnstest"
)

func apiEcho(t *testing.T) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		w.Header().Set("Content-Type", "application/json")
		if r.URL.Path == "/token" {
			io.WriteString(w, `{"access_token":"tk","expires_in":60}`)
			return
		}
		json.NewEncoder(w).Encode(map[string]any{"ok": true, "path": r.URL.Path, "host": r.Host, "auth": r.Header.Get("Authorization"), "body": string(b)})
	}))
	t.Cleanup(srv.Close)
	return srv
}

func saveAPI(t *testing.T, s *Service, parent *string, kind string, data map[string]any) string {
	t.Helper()
	b, _ := json.Marshal(data)
	d, err := s.APIs.SaveItem("", apis.SaveInput{Parent: parent, Kind: kind, Data: b})
	if err != nil {
		t.Fatal(err)
	}
	return d.ID
}

func TestAPIHistorySession(t *testing.T) {
	s := newSvc(t)
	srv := apiEcho(t)
	id := saveAPI(t, s, nil, "request", map[string]any{"name": "Hello", "method": "POST", "url": srv.URL + "/hello",
		"body":    map[string]any{"mode": "json", "raw": `{"a":1}`},
		"scripts": map[string]any{"test": `pm.test("ok", () => pm.expect(pm.response.json().ok).to.be.true); pm.test("bad", () => pm.expect(1).to.equal(2));`}})
	res, err := s.APIs.Send(context.Background(), apis.SendInput{ID: id, History: true})
	if err != nil || res.Error != "" || res.Status != 200 || res.Flow == 0 || res.Session != "api:my-apis" {
		t.Fatalf("send: %+v %v", res, err)
	}
	if !strings.Contains(string(res.Body), `"path":"/hello"`) || len(res.Resolved.Headers) == 0 {
		t.Fatalf("result %+v", res)
	}
	// the viewers read it with session=api:my-apis
	d, err := s.UIFlow(res.Session, FID(res.Flow))
	if err != nil {
		t.Fatal(err)
	}
	if d.Flow.API == nil || d.Flow.API.Item != id || d.Flow.API.Name != "Hello" || d.Flow.API.TestsOK != 1 || d.Flow.API.TestsFailed != 1 ||
		!hasFlag(d.Flow, "api") || d.Flow.App != "APIs" || !d.ResBody.Present || !d.ReqBody.Present || d.Flow.ReqHeaders.Get("Content-Length") != "7" {
		t.Fatalf("flow %+v", d.Flow)
	}
	lines, err := s.BodyLines(res.Session, FID(res.Flow), "res", 0, 50, false)
	if err != nil || !strings.Contains(strings.Join(lines.Lines, ""), `"path":"/hello"`) {
		t.Fatalf("body lines %+v %v", lines, err)
	}
	if lines, err = s.BodyLines(res.Session, FID(res.Flow), "req", 0, 50, false); err != nil || strings.Join(lines.Lines, "") != `{"a":1}` {
		t.Fatalf("request body lines %+v %v", lines, err)
	}
	if c, err := s.UICode(res.Session, FID(res.Flow), "curl", -1); err != nil || !strings.Contains(c.Code, "/hello") {
		t.Fatalf("code %+v %v", c, err)
	}
	if sv, err := s.UISave(res.Session, FID(res.Flow), "response_body"); err != nil || !strings.HasPrefix(sv.Path, s.APIs.HistoryDir("my-apis")) {
		t.Fatalf("save %+v %v", sv, err)
	}
	if raw, err := s.UIRaw(res.Session, FID(res.Flow), "req"); err != nil || !strings.HasPrefix(raw, "POST /hello") {
		t.Fatalf("raw %q %v", raw, err)
	}
	// not a capture session: not listed, can't become the active one, the capture session stays empty
	for _, info := range s.Sessions() {
		if strings.HasPrefix(info.ID, "api:") {
			t.Fatalf("listed: %+v", info)
		}
	}
	if _, err := s.SwitchSession(res.Session); err == nil {
		t.Fatal("switched to the API session")
	}
	if s.Current().ID != "s1" || s.Current().Store.Count("1=1") != 0 {
		t.Fatalf("current %s", s.Current().ID)
	}
	if _, err := s.Session("api:nope"); err == nil {
		t.Fatal("a missing workspace opened")
	}
	// the history list
	_, list, err := s.APIHistory("", 10, 0)
	if err != nil || len(list) != 1 || list[0].Flow != res.Flow || list[0].ID != id || list[0].Name != "Hello" || list[0].Status != 200 ||
		list[0].TestsOK != 1 || list[0].TestsFailed != 1 || list[0].URL != srv.URL+"/hello" || list[0].At == 0 {
		t.Fatalf("history %+v %v", list, err)
	}
	// unsaved sends and failed sends are recorded too
	res2, _ := s.APIs.Send(context.Background(), apis.SendInput{Request: json.RawMessage(`{"url":"http://127.0.0.1:1/x"}`), History: true})
	if res2.Error == "" || res2.Flow == 0 {
		t.Fatalf("failed send %+v", res2)
	}
	_, list, _ = s.APIHistory("", 10, 0)
	if len(list) != 2 || list[0].Error == "" || list[0].ID != "" {
		t.Fatalf("history after a failure %+v", list)
	}
	if _, older, _ := s.APIHistory("", 10, res2.Flow); len(older) != 1 || older[0].Flow != res.Flow {
		t.Fatalf("before= %+v", older)
	}
	// history: false records nothing
	if r, _ := s.APIs.Send(context.Background(), apis.SendInput{ID: id}); r.Flow != 0 {
		t.Fatalf("unrecorded send has flow %d", r.Flow)
	}
	// the cap
	old := APIHistoryCap
	APIHistoryCap = 3
	defer func() { APIHistoryCap = old }()
	for i := 0; i < 25; i++ {
		s.APIs.Send(context.Background(), apis.SendInput{ID: id, History: true})
	}
	hs, _ := s.Session(res.Session)
	hs.Store.Flush()
	if n := hs.Store.Count("1=1"); n != 5 { // 27 sends: cut to 3 at the 25th, then 2 more
		t.Fatalf("%d sends kept, cap 3", n)
	}
	if _, err := hs.Store.Get(res.Flow); err == nil {
		t.Fatal("the oldest send was kept")
	}
	// clear
	if n, err := s.APIHistoryClear(""); err != nil || n != 5 {
		t.Fatalf("clear %d %v", n, err)
	}
	if _, list, _ = s.APIHistory("", 10, 0); len(list) != 0 {
		t.Fatalf("after clear %+v", list)
	}
	if r, _ := s.APIs.Send(context.Background(), apis.SendInput{ID: id, History: true}); r.Flow == 0 {
		t.Fatal("no history after clear")
	}
	// deleting the workspace closes its history
	if _, err := s.APIs.WorkspaceAction("create", "", "Other"); err != nil {
		t.Fatal(err)
	}
	if _, err := s.APIs.WorkspaceAction("delete", "my-apis", ""); err != nil {
		t.Fatal(err)
	}
	if _, err := s.Session("api:my-apis"); err == nil {
		t.Fatal("deleted workspace's history still opens")
	}
	if _, err := os.Stat(s.APIs.HistoryDir("my-apis")); !os.IsNotExist(err) {
		t.Fatalf("history folder left: %v", err)
	}
}

func TestAPIFromFlow(t *testing.T) {
	s := newSvc(t)
	f := putFlow(t, s, &flow.Flow{Kind: flow.KindHTTP, Method: "POST", Scheme: "https", Host: "api.test", Port: 443, Path: "/v1/login", Query: "lang=en&x=%20y",
		ReqHeaders: flow.Headers{{":authority", "api.test"}, {"Host", "api.test"}, {"Content-Type", "application/json"}, {"Content-Length", "14"},
			{"Authorization", "Bearer t"}, {"Connection", "keep-alive"}},
		Req: flow.Body{ContentType: "application/json"}}, []byte(`{"user":"ann"}`), nil)
	id, err := s.APIFromFlow("", "", FID(f.ID), "", "")
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(id, "collections/my-requests/") {
		t.Fatalf("id %s", id)
	}
	item, _ := s.APIs.GetItem("", id)
	var r apis.Request
	if err := json.Unmarshal(item.Data, &r); err != nil {
		t.Fatal(err)
	}
	if r.Name != "POST /v1/login" || r.Method != "POST" || r.URL != "https://api.test/v1/login" || len(r.Params) != 2 || r.Params[1] != (apis.KV{Key: "x", Value: "%20y", On: true}) {
		t.Fatalf("request %+v", r)
	}
	var names []string
	for _, h := range r.Headers {
		names = append(names, h.Key)
	}
	if strings.Join(names, ",") != "Content-Type,Authorization" || r.Body.Mode != "json" || r.Body.Raw != `{"user":"ann"}` || r.Auth.Type != "inherit" {
		t.Fatalf("headers %v body %+v", names, r.Body)
	}
	// a form body, into a chosen collection, with a name; the port stays in the URL
	coll := saveAPI(t, s, strp(""), "collection", map[string]any{"name": "Saved"})
	f = putFlow(t, s, &flow.Flow{Kind: flow.KindHTTP, Method: "POST", Scheme: "http", Host: "10.0.0.2", Port: 8080, Path: "/f",
		ReqHeaders: flow.Headers{{"Host", "10.0.0.2:8080"}, {"Content-Type", "application/x-www-form-urlencoded"}},
		Req:        flow.Body{ContentType: "application/x-www-form-urlencoded"}}, []byte("a=1&b=two+words%21"), nil)
	id, err = s.APIFromFlow("", "s1", strconv.FormatInt(f.ID, 10), coll, "Form post")
	if err != nil || id != coll+"/form-post.request.json" {
		t.Fatalf("form: %s %v", id, err)
	}
	item, _ = s.APIs.GetItem("", id)
	r = apis.Request{}
	json.Unmarshal(item.Data, &r)
	if r.URL != "http://10.0.0.2:8080/f" || len(r.Headers) != 0 || r.Body.Mode != "urlencoded" || r.Body.Form[1] != (apis.KV{Key: "b", Value: "two words!", On: true}) {
		t.Fatalf("form request %+v", r)
	}
	// a gzip body is saved decoded; a binary one as a file
	var gz bytes.Buffer
	zw := gzip.NewWriter(&gz)
	zw.Write([]byte(`{"z":1}`))
	zw.Close()
	f = putFlow(t, s, &flow.Flow{Kind: flow.KindHTTP, Method: "PUT", Scheme: "https", Host: "a.test", Port: 443, Path: "/z",
		ReqHeaders: flow.Headers{{"Content-Type", "application/json"}, {"Content-Encoding", "gzip"}},
		Req:        flow.Body{ContentType: "application/json", Encoding: "gzip"}}, gz.Bytes(), nil)
	id, _ = s.APIFromFlow("", "", FID(f.ID), "", "")
	item, _ = s.APIs.GetItem("", id)
	r = apis.Request{}
	json.Unmarshal(item.Data, &r)
	if r.Body.Raw != `{"z":1}` || len(r.Headers) != 1 {
		t.Fatalf("gzip request %+v", r)
	}
	f = putFlow(t, s, &flow.Flow{Kind: flow.KindHTTP, Method: "POST", Scheme: "https", Host: "a.test", Port: 443, Path: "/bin",
		ReqHeaders: flow.Headers{{"Content-Type", "application/octet-stream"}}, Req: flow.Body{ContentType: "application/octet-stream"}}, []byte{0xff, 0, 1, 2}, nil)
	id, _ = s.APIFromFlow("", "", FID(f.ID), "", "")
	item, _ = s.APIs.GetItem("", id)
	r = apis.Request{}
	json.Unmarshal(item.Data, &r)
	if b, err := os.ReadFile(r.Body.File); r.Body.Mode != "file" || err != nil || !bytes.Equal(b, []byte{0xff, 0, 1, 2}) || r.Body.ContentType != "application/octet-stream" {
		t.Fatalf("binary request %+v %v", r.Body, err)
	}
	// only HTTP
	tcp := putFlow(t, s, &flow.Flow{Kind: flow.KindTCP, Host: "a.test", Port: 1883}, nil, nil)
	if _, err := s.APIFromFlow("", "", FID(tcp.ID), "", ""); err == nil {
		t.Fatal("a TCP flow was saved")
	}
}

func strp(s string) *string { return &s }

// The engine's own sends resolve names with its resolver (Android has no /etc/resolv.conf), and the hosts list
// still wins.
func TestEngineResolver(t *testing.T) {
	srv := apiEcho(t)
	_, port, _ := net.SplitHostPort(strings.TrimPrefix(srv.URL, "http://"))
	dns := dnstest.Start(t, map[string]string{"myapi.test": "127.0.0.1", "both.test": "127.0.0.3", "fresh.test": "127.0.0.1"})
	r := &resolve.Resolver{Fallback: []netip.AddrPort{}, System: func() bool { return false }}
	s, err := New(Options{DataDir: t.TempDir(), Resolver: r})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(s.Close)
	// before the app sent its DNS servers: no servers at all here, so the lookup fails (on a phone: the fallback ones)
	res, _ := s.APIs.Send(context.Background(), apis.SendInput{Request: json.RawMessage(`{"url":"http://myapi.test:` + port + `/x"}`)})
	if res.Error == "" {
		t.Fatalf("resolved without servers: %+v", res)
	}
	s.SetDNSServers([]netip.AddrPort{dns.Addr}) // what the control channel does with the app's dns_servers message
	base := "http://myapi.test:" + port
	// the APIs tab, with an OAuth token URL and pm.sendRequest by name
	req, _ := json.Marshal(map[string]any{"url": base + "/api", "auth": map[string]any{"type": "oauth2_cc", "token_url": base + "/token", "client_id": "a"},
		"scripts": map[string]any{"pre": `pm.sendRequest("` + base + `/side", (err, r) => { pm.variables.set("side", err ? "ERR " + err.message : r.json().path); });`,
			"test": `pm.test("side", () => pm.expect(pm.variables.get("side")).to.equal("/side"));`}})
	res, err = s.APIs.Send(context.Background(), apis.SendInput{Request: req, History: true})
	if err != nil || res.Status != 200 || len(res.Tests) != 1 || !res.Tests[0].OK || !strings.Contains(string(res.Body), `"auth":"Bearer tk"`) {
		t.Fatalf("APIs send by name: %+v %v", res, err)
	}
	// net_send (the GUI's send is the same client)
	out, err := s.Send(context.Background(), SendOptions{Raw: "GET /net HTTP/1.1\nHost: myapi.test:" + port + "\n\n", Scheme: "http"})
	if err != nil || !strings.Contains(out, "200") {
		t.Fatalf("net_send by name: %s %v", out, err)
	}
	// both.test answers 127.0.0.3 (nothing listens there): the hosts list's 127.0.0.1 wins
	res, _ = s.APIs.Send(context.Background(), apis.SendInput{Request: json.RawMessage(`{"url":"http://both.test:` + port + `/h"}`)})
	if res.Error == "" {
		t.Fatalf("both.test reached without the hosts entry: %+v", res)
	}
	if _, err := s.SetHosts([]HostEntry{{Host: "both.test", IP: "127.0.0.1", On: true}}); err != nil {
		t.Fatal(err)
	}
	res, _ = s.APIs.Send(context.Background(), apis.SendInput{Request: json.RawMessage(`{"url":"http://both.test:` + port + `/h"}`)})
	if res.Status != 200 || !strings.Contains(string(res.Body), `"host":"both.test:`+port+`"`) {
		t.Fatalf("hosts entry: %+v", res)
	}
	if dns.Queries.Load() == 0 {
		t.Fatal("the DNS server was never asked")
	}
	// a server that stops answering: the lookups fail fast enough instead of hanging forever
	dns.SetMode("drop")
	start := time.Now()
	res, _ = s.APIs.Send(context.Background(), apis.SendInput{Request: json.RawMessage(`{"url":"http://fresh.test:` + port + `/x","settings":{"timeout_ms":3000}}`)})
	if res.Error == "" || time.Since(start) > 20*time.Second {
		t.Fatalf("dead DNS: %+v after %v", res, time.Since(start))
	}
}
