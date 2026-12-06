package service

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"antigem/netcap/internal/flow"
	"antigem/netcap/internal/rules"
	"antigem/netcap/internal/view"
)

// Breakpoint edits: when a paused flow is resolved with changes (or answered with a made-up response) the flow keeps
// what it was before (flow.Edit, stored with the flow; the old body in the blob store) and gets the flag "edited".
// The GUI shows the difference (UIEdits) and can turn an edit into a rule (UIEditRule).

// editSnapshot is a paused message as the breakpoint saw it.
type editSnapshot struct {
	phase    string
	method   string
	url      string
	status   int
	headers  flow.Headers
	body     []byte // decoded when it could be
	raw      []byte // as received
	encoding string // Content-Encoding of body ("" = decoded or none)
	ctype    string
	btype    string
	tooBig   bool
	size     int64
}

func (s *Service) editBefore(p *Paused, phase string, req *http.Request, resp *http.Response, lb *liveBody) editSnapshot {
	b := editSnapshot{phase: phase, method: req.Method, url: p.URL, status: p.Status, headers: p.Headers, body: p.full,
		raw: lb.raw, tooBig: lb.tooBig, size: p.size, btype: p.BodyType}
	h := req.Header
	if phase == "response" && resp != nil {
		h = resp.Header
	}
	if ce := h.Get("Content-Encoding"); ce != "" && !lb.decoded && !lb.replaced {
		b.encoding = ce
	}
	b.ctype = h.Get("Content-Type")
	return b
}

// cleanHeaders leaves out what follows the body or the engine sets by itself (framing headers, pseudo headers,
// the empty User-Agent that keeps Go from adding its own).
func cleanHeaders(h flow.Headers) flow.Headers {
	out := flow.Headers{}
	for _, kv := range h {
		lk := strings.ToLower(kv[0])
		switch {
		case strings.HasPrefix(lk, ":"), lk == "content-length", lk == "transfer-encoding":
			continue
		case lk == "user-agent" && kv[1] == "":
			continue
		}
		out = append(out, kv)
	}
	return out
}

func afterURL(before string, req *http.Request, patchURL string) string {
	if patchURL != "" {
		if u, err := url.Parse(patchURL); err == nil && u.Scheme != "" && u.Host != "" {
			return patchURL
		}
	}
	u, err := url.Parse(before)
	if err != nil {
		return before
	}
	u.Path, u.RawPath, u.RawQuery = req.URL.Path, req.URL.RawPath, req.URL.RawQuery
	if u.Path == "" {
		u.Path = "/"
	}
	return u.String()
}

// recordEdit keeps what a breakpoint's decision changed on the flow (nothing when it changed nothing).
func (s *Service) recordEdit(f *flow.Flow, p *Paused, b editSnapshot, d Decision, req *http.Request, resp, out *http.Response, lb *liveBody) {
	answered := d.Action == "respond"
	if d.Action == "drop" || (!answered && d.Patch.Empty()) {
		return
	}
	e := flow.Edit{Phase: b.phase, By: "breakpoint", Answered: answered, Paused: p.ID, Rule: p.Rule, Time: time.Now()}
	if b.phase == "request" {
		e.Method, e.URL = b.method, b.url // the request line before (also what a rule made from it matches)
	}
	keepBefore, bodyChanged := true, false
	switch {
	case answered:
		if out == nil {
			return
		}
		e.ToStatus = out.StatusCode
		e.ToHeaders = cleanHeaders(flow.FromHTTP(out.Header, ""))
		if b.phase == "response" {
			e.Status, e.Headers = b.status, cleanHeaders(b.headers)
		} else {
			keepBefore = false // there was no response before
		}
		bodyChanged = true
	case b.phase == "request":
		e.ToMethod = req.Method
		e.ToURL = afterURL(b.url, req, d.Patch.URL)
		e.Headers = cleanHeaders(b.headers)
		e.ToHeaders = cleanHeaders(flow.FromHTTP(req.Header, req.Host))
		bodyChanged = editedBody(b, lb, d.Patch)
	default:
		r := resp
		if out != nil {
			r = out
		}
		e.Status, e.ToStatus = b.status, r.StatusCode
		e.Headers = cleanHeaders(b.headers)
		e.ToHeaders = cleanHeaders(flow.FromHTTP(r.Header, ""))
		bodyChanged = editedBody(b, lb, d.Patch)
	}
	if !answered && !bodyChanged && e.Method == nonEmpty(e.ToMethod, e.Method) && (e.ToURL == "" || e.URL == e.ToURL) &&
		e.Status == e.ToStatus && sameHeaders(e.Headers, e.ToHeaders) {
		return
	}
	if keepBefore {
		e.Body = flow.Body{Size: int64(len(b.body)), ContentType: b.ctype, Encoding: b.encoding, Type: b.btype}
		switch {
		case !bodyChanged:
			e.Same = true
		case b.tooBig:
			e.TooBig, e.Body.Size = true, b.size
		case len(b.body) > 0:
			w := s.sessOf(f).Store.Blobs.NewWriter(int64(len(b.body)) + 1)
			w.Write(b.body)
			r := w.Close()
			e.Body.Hash, e.Body.Stored = r.Hash, r.Stored
		}
	}
	f.Edits = append(f.Edits, e)
	mark(f, "edited")
}

// editedBody: the decision gave the body other bytes than the breakpoint saw.
func editedBody(b editSnapshot, lb *liveBody, p Patch) bool {
	var after []byte
	switch {
	case p.BodyFile != "":
		return true
	case p.BodySet:
		after = p.Body
	case b.tooBig:
		return false // too big to change: only a whole new body can replace it
	default:
		after = lb.data
	}
	return !bytes.Equal(after, b.body) && !(len(b.raw) > 0 && bytes.Equal(after, b.raw))
}

func sameHeaders(a, b flow.Headers) bool {
	d := headerDiff(a, b)
	return len(d.Added) == 0 && len(d.Removed) == 0 && len(d.Changed) == 0
}

// ---- GET /v1/ui/edits ----

// UIFromTo is a value before and after.
type UIFromTo[T any] struct {
	From T `json:"from"`
	To   T `json:"to"`
}

// UIHeaderDiff lists header changes: [name, value] and [name, from, to].
type UIHeaderDiff struct {
	Added   [][2]string `json:"added"`
	Removed [][2]string `json:"removed"`
	Changed [][3]string `json:"changed"`
}

// JSONChange is one step that turns the JSON before into the JSON after (rules' json_set / json_delete paths).
type JSONChange struct {
	Path  string `json:"path"`
	Op    string `json:"op"` // set or delete
	Value any    `json:"value"`
	odd   bool   // the rules' path language can't name this path (a key with ] or ")
}

// UIBodyDiff compares the bodies (decoded).
type UIBodyDiff struct {
	Changed     bool          `json:"changed"`
	FromSize    int64         `json:"from_size"`
	ToSize      int64         `json:"to_size"`
	Diff        string        `json:"diff"`                   // unified diff of the text (pretty JSON), at most 400 lines
	JSONChanges *[]JSONChange `json:"json_changes,omitempty"` // only when both bodies are JSON
}

// UIEdit is one breakpoint edit.
type UIEdit struct {
	Phase    string            `json:"phase"`
	By       string            `json:"by"`
	Answered bool              `json:"answered"`
	Status   *UIFromTo[int]    `json:"status"`
	Method   *UIFromTo[string] `json:"method"`
	URL      *UIFromTo[string] `json:"url"`
	Headers  UIHeaderDiff      `json:"headers"`
	Body     UIBodyDiff        `json:"body"`
}

const editDiffLines = 400

// UIEdits lists what breakpoints changed on a flow.
func (s *Service) UIEdits(session, id string) ([]UIEdit, error) {
	sess, f, err := s.uiFlowOf(session, id)
	if err != nil {
		return nil, err
	}
	out := []UIEdit{}
	for _, e := range f.Edits {
		out = append(out, s.uiEdit(sess, f, e))
	}
	return out, nil
}

// editBodies returns the body before (decoded) and after (the flow's own, decoded) of an edit.
func (s *Service) editBodies(sess *Session, f *flow.Flow, e flow.Edit) (before, after []byte, beforeKnown bool) {
	beforeKnown = !e.TooBig
	if e.Body.Hash != "" {
		if data, _, err := sess.Store.Blobs.Read(e.Body.Hash, 0); err == nil {
			before = data
			if e.Body.Encoding != "" {
				if d, err := view.Decode(data, e.Body.Encoding); err == nil {
					before = d
				}
			}
		} else {
			beforeKnown = false
		}
	}
	side := "res"
	if e.Phase == "request" && !e.Answered {
		side = "req"
	}
	after, _, _ = s.Body(sess, f, side, false, 0)
	return before, after, beforeKnown
}

func (s *Service) uiEdit(sess *Session, f *flow.Flow, e flow.Edit) UIEdit {
	u := UIEdit{Phase: e.Phase, By: nonEmpty(e.By, "breakpoint"), Answered: e.Answered}
	if e.Status != e.ToStatus && (e.Phase == "response" || e.Answered) {
		u.Status = &UIFromTo[int]{e.Status, e.ToStatus}
	}
	if e.Phase == "request" && !e.Answered {
		if e.ToMethod != "" && e.Method != e.ToMethod {
			u.Method = &UIFromTo[string]{e.Method, e.ToMethod}
		}
		if e.ToURL != "" && e.URL != e.ToURL {
			u.URL = &UIFromTo[string]{e.URL, e.ToURL}
		}
	}
	u.Headers = headerDiff(e.Headers, e.ToHeaders)
	before, after, known := s.editBodies(sess, f, e)
	u.Body.FromSize, u.Body.ToSize = int64(len(before)), int64(len(after))
	if e.TooBig {
		u.Body.FromSize = e.Body.Size
	}
	if e.Same {
		// unchanged bodies are not kept twice: the body before is the one after
		u.Body.FromSize = u.Body.ToSize
		return u
	}
	if !known {
		u.Body.Changed = true
		return u
	}
	u.Body.Changed = !bytes.Equal(before, after)
	if !u.Body.Changed {
		return u
	}
	ja, aJSON := parseJSON(before)
	jb, bJSON := parseJSON(after)
	if aJSON && bJSON {
		ops := []JSONChange{}
		jsonDiff("", ja, jb, &ops, 2000)
		u.Body.JSONChanges = &ops
		u.Body.Diff = unifiedDiff(textLines(view.Pretty(before, "json")), textLines(view.Pretty(after, "json")), editDiffLines)
		return u
	}
	if textual(before) && textual(after) {
		u.Body.Diff = unifiedDiff(textLines(string(before)), textLines(string(after)), editDiffLines)
	}
	return u
}

// textual: empty, or UTF-8 text.
func textual(b []byte) bool { return len(b) == 0 || (utf8.Valid(b) && isText(b)) }

func textLines(s string) []string {
	if s == "" {
		return nil
	}
	return strings.Split(strings.TrimSuffix(s, "\n"), "\n")
}

// parseJSON decodes a JSON document (numbers kept as written); ok=false when b is not exactly one JSON value.
func parseJSON(b []byte) (any, bool) {
	t := bytes.TrimSpace(b)
	if len(t) == 0 || (t[0] != '{' && t[0] != '[') {
		return nil, false
	}
	dec := json.NewDecoder(bytes.NewReader(t))
	dec.UseNumber()
	var v any
	if dec.Decode(&v) != nil || dec.More() {
		return nil, false
	}
	return v, true
}

// headerDiff compares header lists by name (case-insensitive), keeping the order they appear in.
func headerDiff(a, b flow.Headers) UIHeaderDiff {
	d := UIHeaderDiff{Added: [][2]string{}, Removed: [][2]string{}, Changed: [][3]string{}}
	type vals struct {
		name string
		list []string
	}
	group := func(h flow.Headers) (map[string]*vals, []string) {
		m := map[string]*vals{}
		var order []string
		for _, kv := range h {
			lk := strings.ToLower(kv[0])
			if m[lk] == nil {
				m[lk] = &vals{name: kv[0]}
				order = append(order, lk)
			}
			m[lk].list = append(m[lk].list, kv[1])
		}
		return m, order
	}
	ma, oa := group(a)
	mb, ob := group(b)
	seen := map[string]bool{}
	for _, lk := range append(oa, ob...) {
		if seen[lk] {
			continue
		}
		seen[lk] = true
		va, vb := ma[lk], mb[lk]
		switch {
		case va == nil:
			for _, v := range vb.list {
				d.Added = append(d.Added, [2]string{vb.name, v})
			}
		case vb == nil:
			for _, v := range va.list {
				d.Removed = append(d.Removed, [2]string{va.name, v})
			}
		case strings.Join(va.list, "\x00") == strings.Join(vb.list, "\x00"):
		case len(va.list) == 1 && len(vb.list) == 1:
			d.Changed = append(d.Changed, [3]string{vb.name, va.list[0], vb.list[0]})
		default:
			left := map[string]int{}
			for _, v := range vb.list {
				left[v]++
			}
			for _, v := range va.list {
				if left[v] > 0 {
					left[v]--
				} else {
					d.Removed = append(d.Removed, [2]string{va.name, v})
				}
			}
			had := map[string]int{}
			for _, v := range va.list {
				had[v]++
			}
			for _, v := range vb.list {
				if had[v] > 0 {
					had[v]--
				} else {
					d.Added = append(d.Added, [2]string{vb.name, v})
				}
			}
		}
	}
	return d
}

var simplePathKey = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]*$`)

// jsonKeyPath appends key to a rules JSON path; ok=false when the path language can't name it.
func jsonKeyPath(parent, key string) (string, bool) {
	if simplePathKey.MatchString(key) {
		return parent + "." + key, true
	}
	if strings.ContainsAny(key, `]"`) {
		q, _ := json.Marshal(key)
		return parent + "[" + string(q) + "]", false
	}
	return parent + `["` + key + `"]`, true
}

// jsonDiff lists set/delete steps that turn a into b (arrays of another length are set whole).
func jsonDiff(path string, a, b any, ops *[]JSONChange, max int) {
	jsonDiffAt(path, false, a, b, ops, max)
}

func jsonDiffAt(path string, odd bool, a, b any, ops *[]JSONChange, max int) {
	if len(*ops) >= max {
		return
	}
	root := path
	if root == "" {
		root = "."
	}
	switch x := a.(type) {
	case map[string]any:
		y, ok := b.(map[string]any)
		if !ok {
			*ops = append(*ops, JSONChange{Path: root, Op: "set", Value: b, odd: odd})
			return
		}
		keys := make([]string, 0, len(x))
		for k := range x {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, k := range keys {
			p, okp := jsonKeyPath(path, k)
			if yv, has := y[k]; !has {
				*ops = append(*ops, JSONChange{Path: p, Op: "delete", Value: nil, odd: odd || !okp})
			} else {
				jsonDiffAt(p, odd || !okp, x[k], yv, ops, max)
			}
		}
		keys = keys[:0]
		for k := range y {
			if _, has := x[k]; !has {
				keys = append(keys, k)
			}
		}
		sort.Strings(keys)
		for _, k := range keys {
			p, okp := jsonKeyPath(path, k)
			*ops = append(*ops, JSONChange{Path: p, Op: "set", Value: y[k], odd: odd || !okp})
		}
	case []any:
		y, ok := b.([]any)
		if !ok || len(x) != len(y) {
			*ops = append(*ops, JSONChange{Path: root, Op: "set", Value: b, odd: odd})
			return
		}
		for i := range x {
			jsonDiffAt(path+"["+strconv.Itoa(i)+"]", odd, x[i], y[i], ops, max)
		}
	default:
		if !jsonEqual(a, b) {
			*ops = append(*ops, JSONChange{Path: root, Op: "set", Value: b, odd: odd})
		}
	}
}

func jsonEqual(a, b any) bool {
	ja, _ := json.Marshal(a)
	jb, _ := json.Marshal(b)
	return bytes.Equal(ja, jb)
}

// unifiedDiff is a unified diff (3 lines of context) of two texts, cut at maxLines lines.
func unifiedDiff(a, b []string, maxLines int) string {
	// common start and end are context only
	pre := 0
	for pre < len(a) && pre < len(b) && a[pre] == b[pre] {
		pre++
	}
	suf := 0
	for suf < len(a)-pre && suf < len(b)-pre && a[len(a)-1-suf] == b[len(b)-1-suf] {
		suf++
	}
	ma, mb := a[pre:len(a)-suf], b[pre:len(b)-suf]
	type op struct {
		kind byte // ' ', '-', '+'
		ai   int  // line index in a (for ' ' and '-')
		bi   int
	}
	var ops []op
	for i := 0; i < pre; i++ {
		ops = append(ops, op{' ', i, i})
	}
	if len(ma)*len(mb) <= 4_000_000 {
		n, m := len(ma), len(mb)
		dp := make([][]int32, n+1)
		for i := range dp {
			dp[i] = make([]int32, m+1)
		}
		for i := n - 1; i >= 0; i-- {
			for j := m - 1; j >= 0; j-- {
				if ma[i] == mb[j] {
					dp[i][j] = dp[i+1][j+1] + 1
				} else if dp[i+1][j] >= dp[i][j+1] {
					dp[i][j] = dp[i+1][j]
				} else {
					dp[i][j] = dp[i][j+1]
				}
			}
		}
		i, j := 0, 0
		for i < n || j < m {
			switch {
			case i < n && j < m && ma[i] == mb[j]:
				ops = append(ops, op{' ', pre + i, pre + j})
				i++
				j++
			case i < n && (j == m || dp[i+1][j] >= dp[i][j+1]):
				ops = append(ops, op{'-', pre + i, pre + j})
				i++
			default:
				ops = append(ops, op{'+', pre + i, pre + j})
				j++
			}
		}
	} else { // too long for a line-by-line diff: the middle as replaced
		for i := range ma {
			ops = append(ops, op{'-', pre + i, pre})
		}
		for j := range mb {
			ops = append(ops, op{'+', pre + len(ma), pre + j})
		}
	}
	for i := 0; i < suf; i++ {
		ops = append(ops, op{' ', len(a) - suf + i, len(b) - suf + i})
	}
	var out []string
	out = append(out, "--- before", "+++ after")
	const ctx = 3
	cut := false
	for k := 0; k < len(ops); {
		if ops[k].kind == ' ' {
			k++
			continue
		}
		start := max(0, k-ctx) // the lines before k are context (hunks further apart than 2×ctx are separate)
		end := k
		for end < len(ops) {
			if ops[end].kind != ' ' {
				end++
				continue
			}
			run := end
			for run < len(ops) && ops[run].kind == ' ' {
				run++
			}
			if run-end > 2*ctx || run == len(ops) {
				end = min(len(ops), end+ctx)
				break
			}
			end = run
		}
		aStart, bStart, aN, bN := -1, -1, 0, 0
		for _, o := range ops[start:end] {
			if o.kind != '+' {
				if aStart < 0 {
					aStart = o.ai
				}
				aN++
			}
			if o.kind != '-' {
				if bStart < 0 {
					bStart = o.bi
				}
				bN++
			}
		}
		if aStart < 0 {
			aStart = ops[start].ai - 1
		}
		if bStart < 0 {
			bStart = ops[start].bi - 1
		}
		out = append(out, fmt.Sprintf("@@ -%d,%d +%d,%d @@", aStart+1, aN, bStart+1, bN))
		for _, o := range ops[start:end] {
			line := ""
			if o.kind == '+' {
				line = b[o.bi]
			} else {
				line = a[o.ai]
			}
			out = append(out, string(o.kind)+cutBytes(line, 2000))
			if len(out) >= maxLines {
				cut = true
				break
			}
		}
		if cut {
			break
		}
		k = end
	}
	if len(out) == 2 {
		return ""
	}
	if cut {
		out = append(out[:maxLines-1], "… (diff cut at "+strconv.Itoa(maxLines)+" lines)")
	}
	return strings.Join(out, "\n") + "\n"
}

// ---- POST /v1/ui/edits/rule ----

// UIEditRule turns a flow's breakpoint edit on phase into a rule that does the same to later requests of the same
// endpoint (not saved: the GUI shows it in the rule editor). The JSON is the shape GET /v1/ui/rules returns, without id.
func (s *Service) UIEditRule(session, id, phase string) (map[string]any, error) {
	if phase != "request" && phase != "response" {
		return nil, errors.New("phase is request or response")
	}
	sess, f, err := s.uiFlowOf(session, id)
	if err != nil {
		return nil, err
	}
	var e *flow.Edit
	for i := range f.Edits {
		if f.Edits[i].Phase == phase {
			e = &f.Edits[i]
		}
	}
	if e == nil {
		return nil, fmt.Errorf("no breakpoint edit on the %s of %s", phase, FID(f.ID))
	}
	r := &rules.Rule{Name: "From breakpoint " + FID(f.ID), Enabled: true, Match: s.editMatch(f), Phase: phase}
	if err := s.editAction(sess, f, *e, r); err != nil {
		return nil, err
	}
	if err := r.Validate(); err != nil {
		return nil, fmt.Errorf("the rule made from the edit is not valid: %w", err)
	}
	b, _ := json.Marshal(r)
	var m map[string]any
	if err := json.Unmarshal(b, &m); err != nil {
		return nil, err
	}
	delete(m, "id")
	return m, nil
}

// editMatch matches the endpoint the app called (method, host, path; not the query), as the app sent it.
func (s *Service) editMatch(f *flow.Flow) string {
	method, host, path := f.Method, f.Host, f.Path
	for _, e := range f.Edits {
		if e.Phase == "request" && e.URL != "" {
			if u, err := url.Parse(e.URL); err == nil {
				method, host, path = nonEmpty(e.Method, method), nonEmpty(u.Hostname(), host), nonEmpty(u.EscapedPath(), "/")
			}
			break
		}
	}
	parts := []string{"method:" + nonEmpty(method, "GET"), "host:" + filterValue(host)}
	if path == "" {
		path = "/"
	}
	parts = append(parts, "path:"+pathValue(path))
	return strings.Join(parts, " ")
}

var plainFilterValue = regexp.MustCompile(`^[A-Za-z0-9/._~%:@!$&'+;=-]+$`)

func filterValue(v string) string {
	if plainFilterValue.MatchString(v) {
		return v
	}
	return strconv.Quote(v)
}

// pathValue is a path term that matches exactly this path (paths with glob characters become a regex).
func pathValue(p string) string {
	if plainFilterValue.MatchString(p) {
		return p
	}
	re := strings.ReplaceAll(regexp.QuoteMeta(p), `"`, `\x22`)
	return `~"^` + re + `$"`
}

// skipRuleHeader: headers a rule must not set (framing, the engine's mark; Content-Encoding goes with the body).
func skipRuleHeader(name string) bool {
	switch strings.ToLower(name) {
	case "content-length", "transfer-encoding", "x-netcap", "content-encoding", "connection":
		return true
	}
	return false
}

func joinedHeaders(h flow.Headers) (map[string]string, []string) {
	m := map[string]string{}
	var order []string
	names := map[string]string{}
	for _, kv := range h {
		lk := strings.ToLower(kv[0])
		if _, ok := names[lk]; ok {
			m[names[lk]] += ", " + kv[1]
			continue
		}
		names[lk] = kv[0]
		m[kv[0]] = kv[1]
		order = append(order, kv[0])
	}
	return m, order
}

func (s *Service) editAction(sess *Session, f *flow.Flow, e flow.Edit, r *rules.Rule) error {
	before, after, known := s.editBodies(sess, f, e)
	if e.Answered {
		a := rules.Action{Type: "mock", Status: e.ToStatus, Headers: map[string]string{}}
		hm, _ := joinedHeaders(e.ToHeaders)
		for k, v := range hm {
			if !skipRuleHeader(k) {
				a.Headers[k] = v
			}
		}
		if err := s.ruleBody(sess, f, e, after, &a); err != nil {
			return err
		}
		r.Action = a
		return nil
	}
	a := rules.Action{Type: "rewrite"}
	if e.Phase == "request" && e.ToURL != "" && e.URL != e.ToURL {
		bu, err1 := url.Parse(e.URL)
		au, err2 := url.Parse(e.ToURL)
		if err1 == nil && err2 == nil {
			if bu.Scheme != au.Scheme || bu.Host != au.Host || bu.EscapedPath() != au.EscapedPath() {
				// another server or path: rules can only send the request there (the other changes can't come along)
				keep := false
				r.Action = rules.Action{Type: "map_remote", URL: e.ToURL, KeepPath: &keep}
				return nil
			}
			bq, _ := url.ParseQuery(bu.RawQuery)
			aq, _ := url.ParseQuery(au.RawQuery)
			for k, v := range aq {
				if old, ok := bq[k]; !ok || strings.Join(old, "\x00") != strings.Join(v, "\x00") {
					if a.SetQuery == nil {
						a.SetQuery = map[string]string{}
					}
					a.SetQuery[k] = v[0]
				}
			}
			for k := range bq {
				if _, ok := aq[k]; !ok {
					a.RemoveQuery = append(a.RemoveQuery, k)
				}
			}
			sort.Strings(a.RemoveQuery)
		}
	}
	if e.Phase == "request" && e.ToMethod != "" && e.ToMethod != e.Method {
		a.SetMethod = e.ToMethod
	}
	if e.Phase == "response" && e.ToStatus != e.Status {
		a.SetStatus = e.ToStatus
	}
	hb, _ := joinedHeaders(e.Headers)
	ha, _ := joinedHeaders(e.ToHeaders)
	lower := func(m map[string]string) map[string]string {
		out := map[string]string{}
		for k, v := range m {
			out[strings.ToLower(k)] = v
		}
		return out
	}
	lb, la := lower(hb), lower(ha)
	for k, v := range ha {
		if skipRuleHeader(k) {
			continue
		}
		if old, ok := lb[strings.ToLower(k)]; !ok || old != v {
			if a.SetHeaders == nil {
				a.SetHeaders = map[string]string{}
			}
			a.SetHeaders[k] = v
		}
	}
	for k := range hb {
		if _, ok := la[strings.ToLower(k)]; !ok && !skipRuleHeader(k) {
			a.RemoveHeaders = append(a.RemoveHeaders, k)
		}
	}
	sort.Strings(a.RemoveHeaders)
	if known && !e.Same && !bytes.Equal(before, after) {
		ja, aJSON := parseJSON(before)
		jb, bJSON := parseJSON(after)
		var ops []JSONChange
		if aJSON && bJSON {
			jsonDiff("", ja, jb, &ops, 201)
		}
		usable := aJSON && bJSON && len(ops) > 0 && len(ops) <= 200
		for _, o := range ops {
			if o.odd || o.Path == "." {
				usable = false
			}
		}
		switch {
		case usable:
			for _, o := range ops {
				if o.Op == "delete" {
					a.JSONDelete = append(a.JSONDelete, o.Path)
				} else {
					if a.JSONSet == nil {
						a.JSONSet = map[string]any{}
					}
					a.JSONSet[o.Path] = o.Value
				}
			}
		case len(after) == 0:
			a.ClearBody = true
		case textual(after):
			a.Body = string(after)
		case e.Phase == "response":
			// a binary body: answer with the whole edited response instead
			m := rules.Action{Type: "mock", Status: e.ToStatus, Headers: map[string]string{}}
			for k, v := range ha {
				if !skipRuleHeader(k) {
					m.Headers[k] = v
				}
			}
			if err := s.ruleBody(sess, f, e, after, &m); err != nil {
				return err
			}
			r.Action = m
			return nil
		}
	}
	if a.SetMethod == "" && a.SetStatus == 0 && len(a.SetHeaders) == 0 && len(a.RemoveHeaders) == 0 && len(a.SetQuery) == 0 &&
		len(a.RemoveQuery) == 0 && len(a.JSONSet) == 0 && len(a.JSONDelete) == 0 && a.Body == "" && !a.ClearBody {
		return errors.New("the edit can't be written as a rule (it only replaced a binary request body or a body too big to keep)")
	}
	r.Action = a
	return nil
}

// ruleBody puts a mock's body into the action: text inline, binary in a file under <session>/out/ui/rules/.
func (s *Service) ruleBody(sess *Session, f *flow.Flow, e flow.Edit, body []byte, a *rules.Action) error {
	switch {
	case len(body) == 0:
	case textual(body):
		a.Body = string(body)
	default:
		dir := filepath.Join(sess.Dir, "out", "ui", "rules")
		if abs, err := filepath.Abs(dir); err == nil {
			dir = abs
		}
		if err := os.MkdirAll(dir, 0o700); err != nil {
			return err
		}
		p := filepath.Join(dir, fmt.Sprintf("%s-%s-mock.bin", FID(f.ID), e.Phase))
		if err := writeFileAtomic(p, body); err != nil {
			return err
		}
		a.File = p
	}
	return nil
}
