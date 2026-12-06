package service

import (
	"bytes"
	"compress/gzip"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"antigem/netcap/internal/flow"
)

func newSvc(t *testing.T) *Service {
	t.Helper()
	s, err := New(Options{DataDir: t.TempDir()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(s.Close)
	return s
}

// putFlow stores f with the given request and response bodies (as on the wire).
func putFlow(t *testing.T, s *Service, f *flow.Flow, req, res []byte) *flow.Flow {
	t.Helper()
	st := s.Current().Store
	if f.ID == 0 {
		f.ID = st.NewID()
	}
	if f.Start.IsZero() {
		f.Start = time.Now()
	}
	store := func(data []byte) flow.Body {
		w := st.Blobs.NewWriter(1 << 30)
		w.Write(data)
		r := w.Close()
		return flow.Body{Hash: r.Hash, Size: r.Size, Stored: r.Stored}
	}
	if req != nil {
		b := store(req)
		f.Req.Hash, f.Req.Size, f.Req.Stored = b.Hash, b.Size, b.Stored
	}
	if res != nil {
		b := store(res)
		f.Res.Hash, f.Res.Size, f.Res.Stored = b.Hash, b.Size, b.Stored
	}
	f.Done = true
	st.Put(f)
	st.Flush()
	return f
}

func TestPyStrAndShellQuote(t *testing.T) {
	cases := []string{"plain", `it's "quoted" \ back`, "line\nbreak\r\ttab", "ctl\x01\x7f", "zero\u200bwidth", "é 中 🙂", "a'b''c"}
	want := []string{`"plain"`, `"it's \"quoted\" \\ back"`, `"line\nbreak\r\ttab"`, `"ctl\x01\x7f"`, `"zero\u200bwidth"`, `"é 中 🙂"`, `"a'b''c"`}
	for i, c := range cases {
		if got := pyStr(c); got != want[i] {
			t.Errorf("pyStr(%q) = %s, want %s", c, got, want[i])
		}
	}
	if got := pyStr("bad\xffbyte"); got != `"bad\ufffdbyte"` {
		t.Errorf("invalid UTF-8: %s", got)
	}
	// the real shell and the real Python read them back as the same text
	if sh, err := exec.LookPath("sh"); err == nil {
		for _, c := range cases {
			out, err := exec.Command(sh, "-c", "printf %s "+shellQuote(c)).Output()
			if err != nil || string(out) != c {
				t.Errorf("shell read %q back as %q (%v)", c, out, err)
			}
		}
	}
	if py, err := exec.LookPath("python3"); err == nil {
		for _, c := range cases {
			out, err := exec.Command(py, "-I", "-c", "import sys; sys.stdout.buffer.write("+pyStr(c)+".encode('utf-8'))").Output()
			if err != nil || string(out) != c {
				t.Errorf("python read %q back as %q (%v)", c, out, err)
			}
		}
	}
}

func TestUICodeHeadersAndBodies(t *testing.T) {
	s := newSvc(t)
	body := []byte("{\"a\":\"it's\\n\",\"b\":1}")
	f := putFlow(t, s, &flow.Flow{Kind: flow.KindHTTP, Scheme: "https", Host: "api.example.com", Port: 443, Method: "POST",
		Path: "/v1/items", Query: "q=a%20b&x[0]=1", HTTPVersion: "2", ReqHeaders: flow.Headers{{":authority", "api.example.com"},
			{"content-type", "application/json"}, {"content-length", "20"}, {"x-quote", "it's"}, {"cookie", "a=1"}, {"cookie", "b=2"},
			{"accept-encoding", "gzip, br"}, {"user-agent", "okhttp/4.12"}, {"x-empty", ""}}}, body, nil)
	id := FID(f.ID)
	c, err := s.UICode("", id, "curl", -1)
	if err != nil {
		t.Fatal(err)
	}
	code := c.Code
	for _, want := range []string{"curl -g --http2 -X POST 'https://api.example.com/v1/items?q=a%20b&x[0]=1'",
		`-H 'x-quote: it'\''s'`, `-H 'cookie: a=1'`, `-H 'cookie: b=2'`, `-H 'x-empty;'`, `-H 'Accept:'`, "--compressed",
		`--data-raw '{"a":"it'\''s\n","b":1}'`} {
		if !strings.Contains(code, want) {
			t.Errorf("curl lacks %q:\n%s", want, code)
		}
	}
	for _, not := range []string{":authority", "content-length", "User-Agent:'"} {
		if strings.Contains(code, not) {
			t.Errorf("curl has %q:\n%s", not, code)
		}
	}
	if strings.Index(code, "content-type") > strings.Index(code, "x-quote") || strings.Index(code, "x-quote") > strings.Index(code, "cookie: a") {
		t.Errorf("headers out of order:\n%s", code)
	}
	if c.BodyFile != "" {
		t.Errorf("a short text body is inline: %s", c.BodyFile)
	}
	p, err := s.UICode("", id, "python", -1)
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{"import requests", "HTTP/2", `url = "https://api.example.com/v1/items?q=a%20b&x[0]=1"`,
		`"cookie": "a=1; b=2",`, `"x-quote": "it's",`, `"Accept": None,`, `data = "{\"a\":\"it's\\n\",\"b\":1}".encode("utf-8")`,
		`r = requests.request("POST", url, headers=headers, data=data, allow_redirects=False)`, "print(r.status_code)", "print(r.text[:2000])"} {
		if !strings.Contains(p.Code, want) {
			t.Errorf("python lacks %q:\n%s", want, p.Code)
		}
	}
	if strings.Contains(p.Code, "content-length") || strings.Contains(p.Code, ":authority") {
		t.Errorf("python has framing/pseudo headers:\n%s", p.Code)
	}

	// a binary body, and a big text one, go to a file with the exact bytes
	bin := make([]byte, 256)
	for i := range bin {
		bin[i] = byte(i)
	}
	fb := putFlow(t, s, &flow.Flow{Kind: flow.KindHTTP, Scheme: "http", Host: "h.test", Port: 8080, Method: "PUT", Path: "/up",
		HTTPVersion: "1.1", ReqHeaders: flow.Headers{{"Host", "h.test:8080"}, {"Content-Type", "application/octet-stream"}}}, bin, nil)
	c, err = s.UICode("", FID(fb.ID), "curl", -1)
	if err != nil {
		t.Fatal(err)
	}
	if got, _ := os.ReadFile(c.BodyFile); !bytes.Equal(got, bin) || !filepath.IsAbs(c.BodyFile) ||
		!strings.HasSuffix(c.BodyFile, filepath.Join("out", "ui", FID(fb.ID)+"-request-body.bin")) {
		t.Fatalf("body file %s: %d bytes", c.BodyFile, len(got))
	}
	if !strings.Contains(c.Code, "--data-binary @"+shellQuote(c.BodyFile)) || strings.Contains(c.Code, "Host:") || strings.Contains(c.Code, "--http2") {
		t.Fatalf("binary curl:\n%s", c.Code)
	}
	py, _ := s.UICode("", FID(fb.ID), "python", -1)
	if !strings.Contains(py.Code, `data = open(`+pyStr(c.BodyFile)+`, "rb").read()`) {
		t.Fatalf("binary python:\n%s", py.Code)
	}
	big := putFlow(t, s, &flow.Flow{Kind: flow.KindHTTP, Scheme: "https", Host: "h.test", Port: 443, Method: "POST", Path: "/",
		HTTPVersion: "1.1", ReqHeaders: flow.Headers{{"Host", "other.test"}}}, bytes.Repeat([]byte("text "), 100), nil)
	c, _ = s.UICode("", FID(big.ID), "curl", 100)
	if c.BodyFile == "" || strings.Contains(c.Code, "--data-raw") || !strings.Contains(c.Code, `-H 'Host: other.test'`) ||
		!strings.Contains(c.Code, `-H 'Content-Type:'`) || strings.Contains(c.Code, `-H 'Expect:'`) {
		t.Fatalf("big body / other Host / no Content-Type:\n%s", c.Code)
	}
	// GET without body: no -X; HEAD: -I
	g := putFlow(t, s, &flow.Flow{Kind: flow.KindHTTP, Scheme: "https", Host: "h.test", Port: 443, Method: "GET", Path: "/", HTTPVersion: "1.1"}, nil, nil)
	c, _ = s.UICode("", FID(g.ID), "curl", -1)
	if strings.Contains(c.Code, "-X") || strings.Contains(c.Code, "--data") {
		t.Fatalf("GET:\n%s", c.Code)
	}
	h := putFlow(t, s, &flow.Flow{Kind: flow.KindHTTP, Scheme: "https", Host: "h.test", Port: 443, Method: "HEAD", Path: "/", HTTPVersion: "1.1"}, nil, nil)
	if c, _ = s.UICode("", FID(h.ID), "curl", -1); !strings.Contains(c.Code, "curl -I ") {
		t.Fatalf("HEAD:\n%s", c.Code)
	}
	if _, err := s.UICode("", FID(g.ID), "go", -1); err == nil {
		t.Fatal("unknown lang should fail")
	}
}

// TestUICodeRuns runs the generated curl command and Python script (when installed) against a server and checks it
// got the same request.
func TestUICodeRuns(t *testing.T) {
	type got struct {
		method, path string
		h            http.Header
		body         []byte
	}
	ch := make(chan got, 4)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		ch <- got{r.Method, r.URL.RequestURI(), r.Header.Clone(), b}
		io.WriteString(w, "ok")
	}))
	defer srv.Close()
	u, _ := url.Parse(srv.URL)
	host, portS, _ := net.SplitHostPort(u.Host)
	port, _ := strconv.Atoi(portS)
	s := newSvc(t)
	body := []byte("{\"x\":\"a'b\\\"c\"}\n")
	f := putFlow(t, s, &flow.Flow{Kind: flow.KindHTTP, Scheme: "http", Host: host, Port: port, Method: "PATCH", Path: "/a/b",
		Query: "k=v%2F1", HTTPVersion: "1.1", ReqHeaders: flow.Headers{{"Host", u.Host}, {"Content-Type", "application/json"},
			{"X-Token", "s3cr3t 'x'"}, {"User-Agent", "app/1"}, {"Accept", "*/*"}}}, body, nil)
	check := func(tool string) {
		t.Helper()
		select {
		case g := <-ch:
			if g.method != "PATCH" || g.path != "/a/b?k=v%2F1" || !bytes.Equal(g.body, body) || g.h.Get("X-Token") != "s3cr3t 'x'" ||
				g.h.Get("User-Agent") != "app/1" || g.h.Get("Content-Type") != "application/json" {
				t.Errorf("%s sent %s %s %v %q", tool, g.method, g.path, g.h, g.body)
			}
		case <-time.After(5 * time.Second):
			t.Errorf("%s sent nothing", tool)
		}
	}
	if _, err := exec.LookPath("curl"); err == nil {
		c, _ := s.UICode("", FID(f.ID), "curl", -1)
		if out, err := exec.Command("sh", "-c", c.Code).CombinedOutput(); err != nil {
			t.Fatalf("curl: %v %s\n%s", err, out, c.Code)
		}
		check("curl")
		c, _ = s.UICode("", FID(f.ID), "curl", 0) // body from the file
		if out, err := exec.Command("sh", "-c", c.Code).CombinedOutput(); err != nil {
			t.Fatalf("curl file: %v %s", err, out)
		}
		check("curl (file)")
		// a body without Content-Type (and big enough for curl's Expect): curl adds neither
		raw := bytes.Repeat([]byte("z"), 4000)
		nf := putFlow(t, s, &flow.Flow{Kind: flow.KindHTTP, Scheme: "http", Host: host, Port: port, Method: "POST", Path: "/raw",
			HTTPVersion: "1.1", ReqHeaders: flow.Headers{{"Host", u.Host}, {"User-Agent", "app/1"}}}, raw, nil)
		c, _ = s.UICode("", FID(nf.ID), "curl", -1)
		if out, err := exec.Command("sh", "-c", c.Code).CombinedOutput(); err != nil {
			t.Fatalf("curl raw: %v %s\n%s", err, out, c.Code)
		}
		select {
		case g := <-ch:
			if !bytes.Equal(g.body, raw) || g.h.Get("Content-Type") != "" || g.h.Get("Expect") != "" || g.h.Get("Accept") != "" {
				t.Errorf("curl raw sent %v (%d bytes)", g.h, len(g.body))
			}
		case <-time.After(5 * time.Second):
			t.Error("curl raw sent nothing")
		}
	}
	if py, err := exec.LookPath("python3"); err == nil {
		c, _ := s.UICode("", FID(f.ID), "python", -1)
		dir := t.TempDir()
		script := filepath.Join(dir, "req.py")
		os.WriteFile(script, []byte(c.Code), 0o600)
		// a small stand-in for the requests module (sends with http.client), so the test needs no package
		os.WriteFile(filepath.Join(dir, "requests.py"), []byte(requestsStub), 0o600)
		if out, err := exec.Command(py, script).CombinedOutput(); err != nil || !strings.HasPrefix(string(out), "200\nok") {
			t.Fatalf("python: %v %s\n%s", err, out, c.Code)
		}
		check("python")
	}
}

const requestsStub = `import http.client, urllib.parse
class _R: pass
def request(method, url, headers=None, data=None, allow_redirects=True):
    assert allow_redirects is False
    u = urllib.parse.urlsplit(url)
    c = http.client.HTTPConnection(u.hostname, u.port)
    h = {k: v for k, v in (headers or {}).items() if v is not None}
    c.request(method, u.path + ("?" + u.query if u.query else ""), body=data, headers=h)
    resp = c.getresponse()
    r = _R()
    r.status_code, r.text = resp.status, resp.read().decode()
    return r
`

func gz(b []byte) []byte {
	var buf bytes.Buffer
	w := gzip.NewWriter(&buf)
	w.Write(b)
	w.Close()
	return buf.Bytes()
}

func TestUISave(t *testing.T) {
	s := newSvc(t)
	res := gz([]byte(`{"ok":true}`))
	f := putFlow(t, s, &flow.Flow{Kind: flow.KindHTTP, Scheme: "https", Host: "api.example.com", Port: 443, Method: "POST", Path: "/v1/x",
		Query: "a=1", HTTPVersion: "2", Status: 201, ReqHeaders: flow.Headers{{":authority", "api.example.com"}, {"content-type", "text/plain"}},
		ResHeaders: flow.Headers{{"Content-Encoding", "gzip"}, {"Content-Type", "application/json; charset=utf-8"}}}, []byte("hello"), res)
	f.Res.Encoding, f.Res.ContentType, f.Res.Type = "gzip", "application/json; charset=utf-8", "json"
	s.Current().Store.Put(f)
	s.Current().Store.Flush()
	id := FID(f.ID)
	r, err := s.UISave("", id, "request")
	if err != nil {
		t.Fatal(err)
	}
	b, _ := os.ReadFile(r.Path)
	if string(b) != "POST /v1/x?a=1 HTTP/2\r\nHost: api.example.com\r\ncontent-type: text/plain\r\n\r\nhello" || r.Mime != "message/http" ||
		r.Name != id+"-api.example.com-POST-request.http" || filepath.Dir(r.Path) != filepath.Join(s.Current().Dir, "out", "ui", "save") {
		t.Fatalf("request: %+v %q", r, b)
	}
	r, _ = s.UISave("", id, "response")
	b, _ = os.ReadFile(r.Path)
	want := "HTTP/2 201 Created\r\nContent-Encoding: gzip\r\nContent-Type: application/json; charset=utf-8\r\n\r\n" + string(res)
	if string(b) != want {
		t.Fatalf("response: %q", b)
	}
	r, _ = s.UISave("", id, "response_body")
	b, _ = os.ReadFile(r.Path)
	if string(b) != `{"ok":true}` || r.Mime != "application/json" || !strings.HasSuffix(r.Name, "-response-body.json") {
		t.Fatalf("response body: %+v %q", r, b)
	}
	r, _ = s.UISave("", id, "har")
	b, _ = os.ReadFile(r.Path)
	var har struct {
		Log struct {
			Entries []map[string]any `json:"entries"`
		} `json:"log"`
	}
	if json.Unmarshal(b, &har) != nil || len(har.Log.Entries) != 1 || !strings.HasSuffix(r.Name, ".har") {
		t.Fatalf("har: %s", b)
	}
	png := putFlow(t, s, &flow.Flow{Kind: flow.KindHTTP, Scheme: "https", Host: strings.Repeat("very-long-host-name.", 6) + "example.com", Port: 443,
		Method: "GET", Path: "/i.png", Status: 200, Res: flow.Body{ContentType: "image/png", Type: "image"}}, nil, []byte("\x89PNG..."))
	r, err = s.UISave("", FID(png.ID), "response_body")
	if err != nil || r.Mime != "image/png" || !strings.HasSuffix(r.Name, "-response-body.png") || len(r.Name) > 80 {
		t.Fatalf("png: %+v %v", r, err)
	}
	if _, err := s.UISave("", id, "nope"); err == nil {
		t.Fatal("bad what should fail")
	}
	if _, err := s.UISave("", FID(png.ID), "request_body"); err == nil {
		t.Fatal("no request body should fail")
	}
}

func TestHostsList(t *testing.T) {
	s := newSvc(t)
	for _, bad := range [][]HostEntry{{{Host: "bad host", IP: "1.2.3.4"}}, {{Host: "a.test", IP: "1.2.3"}},
		{{Host: "a.test", IP: "1.2.3.4"}, {Host: "A.test.", IP: "1.2.3.5"}}, {{Host: "1.2.3.4", IP: "1.2.3.4"}},
		{{Host: "-x.test", IP: "::1"}}} {
		if _, err := s.SetHosts(bad); err == nil {
			t.Errorf("%+v should fail", bad)
		}
	}
	many := make([]HostEntry, MaxHosts+1)
	for i := range many {
		many[i] = HostEntry{Host: "h" + strconv.Itoa(i) + ".test", IP: "10.0.0.1", On: true}
	}
	if _, err := s.SetHosts(many); err == nil {
		t.Error("too many hosts should fail")
	}
	list, err := s.SetHosts([]HostEntry{{Host: "API.Example.com.", IP: "192.168.1.10", On: true}, {Host: "*.example.com", IP: "::ffff:10.0.0.2", On: true},
		{Host: "*.dev.example.com", IP: "fd00::1", On: true}, {Host: "off.test", IP: "10.0.0.3", On: false}})
	if err != nil || len(list) != 4 || list[0].Host != "api.example.com" || list[1].IP != "10.0.0.2" {
		t.Fatalf("set: %+v %v", list, err)
	}
	for name, want := range map[string]string{"api.example.com": "192.168.1.10", "x.example.com": "10.0.0.2", "example.com": "10.0.0.2",
		"a.dev.example.com": "fd00::1", "off.test": "", "other.test": ""} {
		ip, ok := s.HostLookup(name)
		if (want == "") == ok || (ok && ip.String() != want) {
			t.Errorf("lookup %s = %v %v, want %s", name, ip, ok, want)
		}
	}
	// saved and loaded again
	s2, err := New(Options{DataDir: s.DataDir()})
	if err != nil {
		t.Fatal(err)
	}
	if got := s2.Hosts(); len(got) != 4 || got[3].On {
		t.Fatalf("reloaded: %+v", got)
	}
	s2.Close()
}

func TestPrivacyReportKeepsValuesOut(t *testing.T) {
	s := newSvc(t)
	adID := "38400000-8cf0-11bd-b23e-10b96e40000d"
	s.SetDeviceFacts(DeviceFacts{AdID: adID, AndroidIDs: map[string]string{"com.shop.app": "9774d56d682e549c"}, Model: "Pixel 8", Brand: "google"})
	start := time.Now().Add(-time.Minute)
	putFlow(t, s, &flow.Flow{Kind: flow.KindHTTP, App: "com.shop.app", Start: start, Scheme: "https", Host: "graph.facebook.com", Port: 443,
		Method: "POST", Path: "/v1/activities", Req: flow.Body{Type: "json", ContentType: "application/json"}},
		[]byte(`{"advertiser_id":"`+adID+`","device":"Pixel 8","brand":"google"}`), nil)
	putFlow(t, s, &flow.Flow{Kind: flow.KindHTTP, App: "com.shop.app", Start: start.Add(30 * time.Second), Scheme: "https", Host: "api.shop.com",
		Port: 443, Method: "GET", Path: "/v2/me", Query: "aid=9774d56d682e549c"}, nil, nil)
	rep, text, err := s.Privacy("", "com.shop.app")
	if err != nil {
		t.Fatal(err)
	}
	if len(rep.Apps) != 1 || rep.Apps[0].Flows != 2 || !strings.HasSuffix(rep.ReportPath, filepath.Join("out", "privacy-com.shop.app.md")) {
		t.Fatalf("report: %+v", rep)
	}
	kinds := map[string]string{}
	for _, f := range rep.Apps[0].Findings {
		kinds[f.Kind] = f.Severity
	}
	if kinds["ad_id"] != "high" || kinds["android_id"] != "medium" || kinds["device_info"] != "medium" || kinds["tracker"] != "low" || kinds["early"] == "" {
		t.Fatalf("findings: %+v", rep.Apps[0].Findings)
	}
	md, _ := os.ReadFile(rep.ReportPath)
	all := string(md) + text
	for _, secret := range []string{adID, "9774d56d682e549c", "Pixel 8"} {
		if strings.Contains(all, secret) {
			t.Fatalf("the report holds the device value %q:\n%s", secret, all)
		}
	}
	if !strings.Contains(text, "HIGH  Advertising ID: sent to graph.facebook.com (1×)") || !strings.Contains(text, "full report: "+rep.ReportPath) {
		t.Fatalf("summary:\n%s", text)
	}
}
