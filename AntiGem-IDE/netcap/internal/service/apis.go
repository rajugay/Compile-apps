package service

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"antigem/netcap/internal/analyze"
	"antigem/netcap/internal/apis"
	"antigem/netcap/internal/flow"
	"antigem/netcap/internal/store"
	"antigem/netcap/internal/view"
)

// The APIs tab (docs/network_interceptor/10-apis.md): the files and sends live in package apis; here are the parts
// that need the engine: each workspace's history is a session store of its own (id "api:<workspace>", under
// <apis>/<workspace>/history), never listed with the capture sessions and never the active one, so the flow viewers
// (/v1/ui/flow, body, code, save, raw, messages) work on it with session=api:<workspace>.

func init() { apis.DecodeBodyFunc = view.Decode }

// APIHistoryCap is how many sends a workspace's history keeps (the oldest are dropped; checked every 25 sends).
var APIHistoryCap = 2000

type apiState struct {
	mu    sync.Mutex
	sess  map[string]*Session // workspace → its history
	sends map[string]int      // sends since the last cap check

	once             sync.Once
	verify, insecure *http.Transport
}

func (s *Service) newAPIs() {
	dir := s.opts.APIsDir
	if dir == "" {
		dir = filepath.Join(filepath.Dir(filepath.Clean(s.opts.DataDir)), "apis")
	}
	s.api.sess = map[string]*Session{}
	s.api.sends = map[string]int{}
	s.APIs = apis.New(apis.Options{Root: dir, Transport: apiTransport{s}, BeforeWorkspaceDelete: s.closeAPISession, Logf: s.opts.Logf})
}

// apiSession opens a workspace's history ("" = the selected workspace).
func (s *Service) apiSession(ws string) (*Session, error) {
	if ws != "" {
		s.api.mu.Lock()
		sess := s.api.sess[ws]
		s.api.mu.Unlock()
		if sess != nil {
			return sess, nil
		}
	}
	var out *Session
	err := s.APIs.WithWorkspace(ws, func(ws string) error {
		s.api.mu.Lock()
		defer s.api.mu.Unlock()
		if sess := s.api.sess[ws]; sess != nil {
			out = sess
			return nil
		}
		dir := s.APIs.HistoryDir(ws)
		st, err := store.Open(dir)
		if err != nil {
			return err
		}
		out = &Session{ID: apis.SessionOf(ws), Name: "APIs · " + s.APIs.WorkspaceName(ws), Created: time.Now(), Dir: dir, Store: st}
		s.api.sess[ws] = out
		return nil
	})
	if err != nil {
		return nil, fmt.Errorf("no session %s%s (%v)", apis.SessionPrefix, ws, err)
	}
	return out, nil
}

// closeAPISession closes a workspace's history before the workspace is deleted.
func (s *Service) closeAPISession(ws string) {
	s.api.mu.Lock()
	sess := s.api.sess[ws]
	delete(s.api.sess, ws)
	delete(s.api.sends, ws)
	s.api.mu.Unlock()
	if sess != nil {
		sess.Store.Close()
		s.live.reset(s, sess.ID)
		s.uiState.invalidate(sess.ID)
	}
}

func (s *Service) closeAPISessions() {
	s.api.mu.Lock()
	list := s.api.sess
	s.api.sess = map[string]*Session{}
	s.api.mu.Unlock()
	for _, sess := range list {
		sess.Store.Close()
	}
}

// ---- sending ----

// apiTransport sends the APIs tab's requests with the engine's dial (its resolver and the hosts list, not the
// apps' simulated network) and records them in the workspace's history.
type apiTransport struct{ s *Service }

func (t apiTransport) RoundTrip(ctx context.Context, o *apis.Outgoing) (*apis.Incoming, error) {
	c := t.s.apiClient(o.VerifyTLS, o.FollowRedirects)
	if !o.Record {
		return apis.Do(ctx, c, o)
	}
	sess, err := t.s.apiSession(o.Workspace)
	if err != nil {
		return nil, err
	}
	return t.s.apiRecord(ctx, sess, o.Workspace, c, o)
}

func (t apiTransport) Annotate(ws string, flowID int64, info flow.APIInfo) {
	sess, err := t.s.apiSession(ws)
	if err != nil {
		return
	}
	if c, err := sess.Store.Edit(flowID, func(f *flow.Flow) { a := info; f.API = &a }); err == nil {
		t.s.live.flow(t.s, sess.ID, c, true)
	}
}

func (s *Service) apiTransports() (*http.Transport, *http.Transport) {
	s.api.once.Do(func() {
		dial := s.hostsDial(s.baseDial())
		mk := func(insecure bool) *http.Transport {
			tr := &http.Transport{DialContext: dial, DisableCompression: true, ForceAttemptHTTP2: true, MaxIdleConnsPerHost: 8,
				IdleConnTimeout: 90 * time.Second, TLSHandshakeTimeout: 15 * time.Second, Proxy: nil}
			tr.DialTLSContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
				host, _, _ := net.SplitHostPort(addr)
				raw, err := dial(ctx, network, addr)
				if err != nil {
					return nil, err
				}
				conf := &tls.Config{ServerName: host, NextProtos: []string{"h2", "http/1.1"}}
				s.mu.RLock()
				conf.InsecureSkipVerify = insecure || matchHosts(s.settings.InsecureUpstream, host)
				s.mu.RUnlock()
				tc := tls.Client(raw, conf)
				if err := tc.HandshakeContext(ctx); err != nil {
					raw.Close()
					return nil, err
				}
				return tc, nil
			}
			return tr
		}
		s.api.verify, s.api.insecure = mk(false), mk(true)
	})
	return s.api.verify, s.api.insecure
}

func (s *Service) apiClient(verify, follow bool) *http.Client {
	v, ins := s.apiTransports()
	c := &http.Client{Transport: v}
	if !verify {
		c.Transport = ins
	}
	if !follow {
		c.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	}
	return c
}

// apiRecord sends o and records it as a flow of the workspace's history.
func (s *Service) apiRecord(ctx context.Context, sess *Session, ws string, c *http.Client, o *apis.Outgoing) (*apis.Incoming, error) {
	req, err := apis.NewHTTPRequest(ctx, o)
	if err != nil {
		return nil, err
	}
	timeout := o.Timeout
	if timeout <= 0 {
		timeout = 30 * time.Second
	}
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	req = req.WithContext(ctx)
	host := req.Host
	if host == "" {
		host = req.URL.Host
	}
	f := &flow.Flow{ID: sess.Store.NewID(), Kind: flow.KindHTTP, App: "APIs", Start: time.Now(), Scheme: req.URL.Scheme,
		Host: req.URL.Hostname(), Port: portNum(req.URL), Method: req.Method, Path: req.URL.EscapedPath(), Query: req.URL.RawQuery,
		Flags: []string{"api"}}
	if f.Path == "" {
		f.Path = "/"
	}
	if o.Info != nil {
		a := *o.Info
		f.API = &a
	}
	f.ReqHeaders = flow.FromHTTP(req.Header, host)
	if req.ContentLength > 0 {
		f.ReqHeaders = append(f.ReqHeaders, [2]string{"Content-Length", strconv.FormatInt(req.ContentLength, 10)})
	}
	f.Req.ContentType, f.Req.Encoding = req.Header.Get("Content-Type"), req.Header.Get("Content-Encoding")
	limit := int64(s.Settings().BodyCapMB) << 20
	reqCap := &bodyCapture{w: sess.Store.Blobs.NewWriter(limit)}
	if req.Body != nil && req.Body != http.NoBody {
		req.Body = struct {
			io.Reader
			io.Closer
		}{io.TeeReader(req.Body, reqCap), req.Body}
	}
	finishCap := func(b *flow.Body, c *bodyCapture) {
		r := c.Done()
		b.Hash, b.Size, b.Stored, b.Truncated = r.Hash, r.Size, r.Stored, r.Size > r.Stored
		b.Type = shortTypeOf(b.ContentType, b.Encoding, r.Sample, b.Size)
	}
	in := &apis.Incoming{Flow: f.ID, ReqHeader: [][2]string(f.ReqHeaders)}
	resp, err := c.Do(req)
	if err != nil {
		f.Error = "send: " + err.Error()
		finishCap(&f.Req, reqCap)
		s.apiFinish(sess, ws, f)
		in.Ms = f.Timings.Total
		return in, err
	}
	f.Timings.TTFB = float64(time.Since(f.Start).Microseconds()) / 1000
	f.Status = resp.StatusCode
	f.HTTPVersion = strconv.Itoa(resp.ProtoMajor)
	if resp.ProtoMajor == 1 {
		f.HTTPVersion = fmt.Sprintf("1.%d", resp.ProtoMinor)
	}
	final := req.URL
	if resp.Request != nil && resp.Request.URL != nil {
		final = resp.Request.URL
	}
	if final.Scheme == "https" {
		f.TLS = flow.TLSDecrypted
	} else {
		f.TLS = flow.TLSPlain
	}
	if final.String() != req.URL.String() {
		f.Flags = append(f.Flags, "redirected") // the request as sent first, the answer of the last URL
	}
	f.ResHeaders = flow.FromHTTP(resp.Header, "")
	f.Res.ContentType, f.Res.Encoding = resp.Header.Get("Content-Type"), resp.Header.Get("Content-Encoding")
	resCap := &bodyCapture{w: sess.Store.Blobs.NewWriter(limit)}
	var buf bytes.Buffer
	n, rerr := io.Copy(io.MultiWriter(resCap, &limitWriter{w: &buf, n: apis.MaxBody + 1}), resp.Body)
	resp.Body.Close()
	if rerr != nil {
		f.Error = "reading the answer: " + rerr.Error()
	}
	f.ResTrailers = flow.FromHTTP(resp.Trailer, "")
	finishCap(&f.Req, reqCap)
	finishCap(&f.Res, resCap)
	s.apiFinish(sess, ws, f)
	data := buf.Bytes()
	if len(data) > apis.MaxBody {
		data, in.BodyTruncated = data[:apis.MaxBody], true
	}
	in.Status, in.Reason, in.Proto = resp.StatusCode, apis.Reason(resp), resp.Proto
	in.Header = [][2]string(f.ResHeaders)
	in.Body = apis.DecodeBody(data, f.Res.Encoding, in.BodyTruncated)
	in.Size = n
	in.Ms = f.Timings.Total
	if rerr != nil {
		return in, fmt.Errorf("reading the answer: %w", rerr)
	}
	return in, nil
}

// apiFinish stores a finished send and keeps the history at its cap.
func (s *Service) apiFinish(sess *Session, ws string, f *flow.Flow) {
	f.End = time.Now()
	f.Timings.Total = float64(f.End.Sub(f.Start).Microseconds()) / 1000
	f.Done = true
	f.Endpoint = analyze.EndpointKey(f)
	s.markHosts(f)
	if stored := sess.Store.Put(f); stored != nil {
		s.live.flow(s, sess.ID, stored, false)
	}
	s.api.mu.Lock()
	s.api.sends[ws]++
	check := s.api.sends[ws] == 1 || s.api.sends[ws]%25 == 0
	s.api.mu.Unlock()
	if !check {
		return
	}
	sess.Store.Flush()
	n := sess.Store.Count("1=1")
	if n <= APIHistoryCap {
		return
	}
	var ids []int64
	_ = sess.Store.Scan("1=1", nil, true, func(old *flow.Flow) bool {
		ids = append(ids, old.ID)
		return len(ids) < n-APIHistoryCap
	})
	if len(ids) > 0 {
		_, _ = sess.Store.Delete(ids)
		s.live.removed(s, sess.ID, ids)
	}
}

// ---- history ----

// APIHistoryEntry is one row of GET /v1/api/history.
type APIHistoryEntry struct {
	Flow        int64   `json:"flow"`
	ID          string  `json:"id"` // the request's id ("" = not saved)
	Name        string  `json:"name"`
	Method      string  `json:"method"`
	URL         string  `json:"url"`
	Status      int     `json:"status"`
	Ms          float64 `json:"ms"`
	Size        int64   `json:"size"`
	TestsOK     int     `json:"tests_ok"`
	TestsFailed int     `json:"tests_failed"`
	At          int64   `json:"at"` // unix ms
	Error       string  `json:"error,omitempty"`
	Run         string  `json:"run,omitempty"`
}

// APIHistory lists a workspace's sends, newest first (before = only flows with a smaller id).
func (s *Service) APIHistory(ws string, limit int, before int64) (string, []APIHistoryEntry, error) {
	sess, err := s.apiSession(ws)
	if err != nil {
		return "", nil, err
	}
	if limit <= 0 {
		limit = 200
	}
	limit = min(limit, APIHistoryCap)
	sess.Store.Flush()
	where, args := "1=1", []any(nil)
	if before > 0 {
		where, args = "id < ?", []any{before}
	}
	out := []APIHistoryEntry{}
	err = sess.Store.Scan(where, args, false, func(f *flow.Flow) bool {
		e := APIHistoryEntry{Flow: f.ID, Method: f.Method, URL: f.URL(), Status: f.Status, Ms: f.Timings.Total, Size: f.Res.Size,
			At: f.Start.UnixMilli(), Error: f.Error}
		if a := f.API; a != nil {
			e.ID, e.Name, e.TestsOK, e.TestsFailed, e.Run = a.Item, a.Name, a.TestsOK, a.TestsFailed, a.Run
		}
		out = append(out, e)
		return len(out) < limit
	})
	return sess.ID, out, err
}

// APIHistoryClear deletes a workspace's history (its bodies too) and returns how many sends it had.
func (s *Service) APIHistoryClear(ws string) (int, error) {
	sess, err := s.apiSession(ws)
	if err != nil {
		return 0, err
	}
	sess.Store.Flush()
	n := sess.Store.Count("1=1")
	id := strings.TrimPrefix(sess.ID, apis.SessionPrefix)
	err = s.APIs.WithWorkspace(id, func(string) error {
		s.closeAPISession(id)
		return os.RemoveAll(sess.Dir)
	})
	return n, err
}

// ---- Traffic → APIs ----

// APIFromFlow saves a captured request as a request of the APIs tab (Traffic's "Save to APIs"): method, URL, the
// query as params, the headers without pseudo / length / connection ones, the body as JSON, form or raw text (a
// binary body as a file in the workspace's files/). into "" = "My requests". Returns the new request's id.
func (s *Service) APIFromFlow(ws, session, id, into, name string) (string, error) {
	sess, err := s.Session(session)
	if err != nil {
		return "", err
	}
	n, _, err := ParseID(id)
	if err != nil {
		return "", err
	}
	f, err := sess.Store.Get(n)
	if err != nil {
		return "", err
	}
	if f.Kind != flow.KindHTTP && f.Kind != flow.KindGRPC && f.Kind != flow.KindWS {
		return "", fmt.Errorf("%s is a %s flow: only HTTP requests can be saved", FID(f.ID), f.Kind)
	}
	if f.Method == "" || f.Host == "" {
		return "", fmt.Errorf("%s has no HTTP request", FID(f.ID))
	}
	r := &apis.Request{Name: strings.TrimSpace(name), Method: f.Method, Params: []apis.KV{}, Headers: []apis.KV{}}
	u := *f
	u.Query = ""
	r.URL = u.URL()
	if f.Query != "" {
		for _, p := range strings.Split(f.Query, "&") {
			if p == "" {
				continue
			}
			k, v, _ := strings.Cut(p, "=")
			r.Params = append(r.Params, apis.KV{Key: k, Value: v, On: true})
		}
	}
	if r.Name == "" {
		r.Name = f.Method + " " + cutBytes(f.Path, 60)
	}
	hostPort := f.Host
	if f.Port != 0 && !((f.Scheme == "https" && f.Port == 443) || (f.Scheme == "http" && f.Port == 80)) {
		hostPort += ":" + strconv.Itoa(f.Port)
	}
	var body []byte
	cut := false
	if f.Req.Hash != "" {
		if body, cut, err = s.Body(sess, f, "req", false, 0); err != nil {
			return "", err
		}
	}
	ct := f.Req.ContentType
	lct := strings.ToLower(ct)
	dropCT := false
	r.Body = &apis.Body{Mode: "none"}
	switch {
	case len(body) == 0:
	case strings.Contains(lct, "json") || (lct == "" && looksJSONBytes(body)):
		r.Body = &apis.Body{Mode: "json", Raw: string(body)}
	case strings.Contains(lct, "x-www-form-urlencoded") && utf8.Valid(body):
		r.Body = &apis.Body{Mode: "urlencoded", Form: []apis.KV{}}
		for _, p := range strings.Split(string(body), "&") {
			if p == "" {
				continue
			}
			k, v, _ := strings.Cut(p, "=")
			if dk, err := url.QueryUnescape(k); err == nil {
				k = dk
			}
			if dv, err := url.QueryUnescape(v); err == nil {
				v = dv
			}
			r.Body.Form = append(r.Body.Form, apis.KV{Key: k, Value: v, On: true})
		}
		dropCT = true
	case utf8.Valid(body) && !strings.ContainsRune(string(body), 0):
		r.Body = &apis.Body{Mode: "raw", Raw: string(body), ContentType: ct}
		dropCT = !strings.Contains(lct, "multipart/") // a multipart body keeps its header (the boundary)
		if !dropCT {
			r.Body.ContentType = ""
		}
	default:
		ext := ".bin"
		if f.Req.Type != "" && f.Req.Type != "binary" {
			ext = "." + f.Req.Type
		}
		p, err := s.APIs.SaveFile(ws, FID(f.ID)+"-request"+ext, body)
		if err != nil {
			return "", err
		}
		r.Body = &apis.Body{Mode: "file", File: p, ContentType: ct}
		dropCT = true
	}
	for _, kv := range f.ReqHeaders {
		k := strings.ToLower(kv[0])
		switch {
		case strings.HasPrefix(kv[0], ":"), k == "content-length", k == "connection", k == "transfer-encoding", k == "keep-alive",
			k == "proxy-connection", k == "te", k == "upgrade", strings.HasPrefix(k, "sec-websocket-"):
			continue
		case k == "host" && strings.EqualFold(strings.TrimSpace(kv[1]), hostPort):
			continue
		case k == "content-type" && dropCT:
			continue
		case k == "content-encoding" && len(body) > 0 && f.Req.Encoding != "":
			continue // the body is kept decoded
		}
		r.Headers = append(r.Headers, apis.KV{Key: kv[0], Value: kv[1], On: true})
	}
	r.Auth = &apis.Auth{Type: "inherit"}
	r.Docs = fmt.Sprintf("Saved from %s (session %s, %s).", FID(f.ID), sess.ID, f.Start.Format("2006-01-02 15:04"))
	if cut {
		r.Docs += fmt.Sprintf(" The request body was stored only in part (%s of %s).", Size(f.Req.Stored), Size(f.Req.Size))
	}
	data, err := jsonMarshalNoEscape(r)
	if err != nil {
		return "", err
	}
	parent := strings.TrimSpace(into)
	d, err := s.APIs.SaveItem(ws, apis.SaveInput{Parent: &parent, Kind: "request", Data: data})
	if err != nil {
		return "", err
	}
	return d.ID, nil
}

func looksJSONBytes(b []byte) bool {
	t := bytes.TrimSpace(b)
	return len(t) > 0 && (t[0] == '{' || t[0] == '[')
}

func jsonMarshalNoEscape(v any) ([]byte, error) {
	var b bytes.Buffer
	enc := json.NewEncoder(&b)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(v); err != nil {
		return nil, err
	}
	return bytes.TrimSpace(b.Bytes()), nil
}
