package apis

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"strings"
	"time"

	"antigem/netcap/internal/flow"
)

// SessionPrefix starts the ids of the engine sessions that hold the workspaces' sends.
const SessionPrefix = "api:"

// SessionOf is the engine session that holds a workspace's sends (for the flow viewers).
func SessionOf(ws string) string { return SessionPrefix + ws }

// SendInput is POST /v1/api/send (and one step of a run).
type SendInput struct {
	Workspace   string          // "" = the selected one
	ID          string          // the request's id: its place gives inherited auth, scripts and collection variables
	Request     json.RawMessage // the editor's unsaved state (nil = the saved request)
	Environment *string         // an environment id instead of the active one ("" = none)
	History     bool            // record it in the workspace's history
	// the runner
	Runtime    map[string]any // pm.variables, kept across a run (updated in place)
	Data       map[string]any // pm.iterationData
	Iteration  int            // 0-based
	Iterations int
	Run        string
}

// Resolved is the request as it was sent.
type Resolved struct {
	Method  string      `json:"method"`
	URL     string      `json:"url"`
	Headers [][2]string `json:"headers"`
}

// SendResult is the answer of /v1/api/send.
type SendResult struct {
	Flow             int64        `json:"flow"`
	Session          string       `json:"session"`
	Status           int          `json:"status"`
	Reason           string       `json:"reason"`
	Ms               float64      `json:"ms"`
	Size             int64        `json:"size"`
	Error            string       `json:"error"`
	Tests            []TestResult `json:"tests"`
	Console          []string     `json:"console"`
	VariablesChanged []string     `json:"variables_changed"`
	Resolved         Resolved     `json:"resolved"`

	Workspace  string      `json:"-"`
	ID         string      `json:"-"`
	Name       string      `json:"-"`
	NextSet    bool        `json:"-"` // pm.execution.setNextRequest was called
	Next       *string     `json:"-"` // its argument (nil = stop)
	ResHeaders [][2]string `json:"-"`
	Body       []byte      `json:"-"` // the decoded answer (≤ MaxBody)
}

// Failed reports whether the send failed or a test did.
func (r *SendResult) Failed() bool {
	if r.Error != "" {
		return true
	}
	for _, t := range r.Tests {
		if !t.OK {
			return true
		}
	}
	return false
}

type sendPlan struct {
	ws      string
	id      string
	req     *Request
	chain   []*Container // collection first, then the folders
	labels  []string     // "collection Shop", "folder Auth"
	collID  string
	envID   string
	env     *Environment
	globals []Var
}

func (m *Manager) plan(in SendInput) (*sendPlan, error) {
	ws, err := m.ws(in.Workspace)
	if err != nil {
		return nil, err
	}
	p := &sendPlan{ws: ws}
	w, err := m.readWorkspace(ws)
	if err != nil {
		return nil, err
	}
	p.globals = w.Globals
	p.envID = w.Environment
	if in.Environment != nil {
		p.envID = strings.TrimSpace(*in.Environment)
	}
	if p.envID != "" {
		env, err := m.readEnv(ws, p.envID)
		if err != nil {
			if in.Environment != nil {
				return nil, err
			}
			p.envID = "" // the active one was deleted by hand
		} else {
			p.env = env
		}
	}
	if in.ID != "" {
		id, err := cleanID(in.ID)
		if err != nil {
			return nil, err
		}
		if kindOf(id) != "request" {
			return nil, fmt.Errorf("%s is a %s: send a request (or give request without id)", id, kindOf(id))
		}
		p.id = id
		parts := strings.Split(path.Dir(id), "/")
		for i := 2; i <= len(parts); i++ {
			cid := strings.Join(parts[:i], "/")
			if !isDir(m.abs(ws, cid)) {
				break
			}
			c, _, err := m.readContainer(ws, cid)
			if err != nil {
				return nil, err
			}
			p.chain = append(p.chain, c)
			p.labels = append(p.labels, kindOf(cid)+" "+c.Name)
			if i == 2 {
				p.collID = cid
			}
		}
	}
	if len(in.Request) > 0 && string(in.Request) != "null" {
		var r Request
		if err := json.Unmarshal(in.Request, &r); err != nil {
			return nil, fmt.Errorf("request: %v", err)
		}
		p.req = &r
	} else if p.id != "" {
		r, err := m.readRequest(ws, p.id)
		if err != nil {
			if errors.Is(err, os.ErrNotExist) {
				return nil, fmt.Errorf("no request %s", p.id)
			}
			return nil, err
		}
		p.req = r
	} else {
		return nil, errors.New("give id (a saved request) or request")
	}
	if p.req.Name == "" && p.id != "" {
		p.req.Name = strings.TrimSuffix(path.Base(p.id), requestSuffix)
	}
	return p, nil
}

// Send sends a request: pre-request scripts (outer first), variables, auth, body, the send, test scripts, and the
// variable changes saved back to the files. Errors are only for bad input; a failed send is in the result.
func (m *Manager) Send(ctx context.Context, in SendInput) (*SendResult, error) {
	m.mu.Lock()
	p, err := m.plan(in)
	m.mu.Unlock()
	if err != nil {
		return nil, err
	}
	return m.execute(ctx, p, in), nil
}

func (m *Manager) execute(ctx context.Context, p *sendPlan, in SendInput) *SendResult {
	req := p.req
	res := &SendResult{Session: SessionOf(p.ws), Tests: []TestResult{}, Console: []string{}, VariablesChanged: []string{},
		Workspace: p.ws, ID: p.id, Name: req.Name, Resolved: Resolved{Method: req.Method, URL: req.URL, Headers: [][2]string{}}}
	sc := &scopes{Runtime: in.Runtime, Data: in.Data, Globals: p.globals}
	if p.env != nil {
		sc.Env = p.env.Values
	}
	if len(p.chain) > 0 {
		sc.Coll = p.chain[0].Variables
	}
	type script struct{ where, code string }
	var pre, post []script
	for i, c := range p.chain {
		s := c.scripts()
		pre = append(pre, script{p.labels[i], s.Pre})
		post = append(post, script{p.labels[i], s.Test})
	}
	rs := req.scripts()
	pre = append(pre, script{"request " + req.Name, rs.Pre})
	post = append(post, script{"request " + req.Name, rs.Test})
	need := false
	for _, s := range append(append([]script{}, pre...), post...) {
		if strings.TrimSpace(s.code) != "" {
			need = true
		}
	}
	verify := req.Settings == nil || req.Settings.VerifyTLS == nil || *req.Settings.VerifyTLS
	var sb *sandbox
	if need {
		var sin sbInput
		sin.Request, _ = json.Marshal(req)
		sin.Vars.Runtime, sin.Vars.Data = in.Runtime, in.Data
		sin.Vars.Env, sin.Vars.Coll, sin.Vars.Globals = onVars(sc.Env), onVars(sc.Coll), onVars(sc.Globals)
		if p.env != nil {
			sin.EnvName = p.env.Name
		}
		sin.Info = sbInfo{RequestName: req.Name, RequestID: p.id, Iteration: in.Iteration, IterationCount: max(in.Iterations, 1)}
		var err error
		sb, err = newSandbox(ctx, &sin, func(spec json.RawMessage) (string, error) { return m.scriptSend(ctx, p.ws, spec, verify) })
		if err != nil {
			res.Error = err.Error()
			return res
		}
	}
	finish := func() *SendResult {
		if sb == nil {
			return res
		}
		res.Console = append(res.Console, sb.console...)
		st, err := sb.state()
		if err != nil {
			res.Console = append(res.Console, "error: "+err.Error())
			return res
		}
		res.Tests = append(append([]TestResult{}, st.Tests...), res.Tests...)
		res.NextSet, res.Next = st.Next.Set, st.Next.Value
		if in.Runtime != nil {
			for k := range in.Runtime {
				delete(in.Runtime, k)
			}
			for k, v := range st.Runtime {
				in.Runtime[k] = v
			}
		}
		m.persist(p, st, res)
		return res
	}
	// pre-request scripts, outer first
	for _, s := range pre {
		if err := sbRun(sb, s.where, "prerequest", s.code); err != nil {
			res.Error = "pre-request script (" + s.where + "): " + err.Error()
			return finish()
		}
	}
	if sb != nil {
		st, err := sb.state()
		if err != nil {
			res.Error = err.Error()
			return finish()
		}
		var r Request
		if err := json.Unmarshal(st.Request, &r); err == nil {
			r.Auth, r.Settings, r.Scripts = req.Auth, req.Settings, req.Scripts
			req = &r
		}
		sc.Runtime = st.Runtime
		sc.Env, sc.Coll, sc.Globals = varsOf(st.Env), varsOf(st.Coll), varsOf(st.Globals)
	}
	prep, err := m.prepare(ctx, p.ws, req, effectiveAuth(req, p.chain), sc)
	if err != nil {
		res.Error = err.Error()
		res.Resolved.URL = sc.resolve(req.URL)
		return finish()
	}
	defer prep.close()
	res.Resolved = Resolved{Method: prep.method, URL: prep.url, Headers: nonNilPairs(prep.header)}
	info := &flow.APIInfo{Workspace: p.ws, Item: p.id, Name: req.Name, Run: in.Run}
	inc, err := m.opts.Transport.RoundTrip(ctx, &Outgoing{Workspace: p.ws, Method: prep.method, URL: prep.url, Header: prep.header, Body: prep.body,
		FollowRedirects: prep.follow, VerifyTLS: prep.verify, Timeout: prep.timeout, Record: in.History, Info: info})
	if inc != nil {
		res.Flow = inc.Flow
		if len(inc.ReqHeader) > 0 {
			res.Resolved.Headers = inc.ReqHeader
		}
	}
	if err != nil {
		res.Error = err.Error()
		if ctx.Err() != nil {
			res.Error = "stopped"
		}
		return finish()
	}
	res.Status, res.Reason, res.Ms, res.Size = inc.Status, inc.Reason, inc.Ms, inc.Size
	res.ResHeaders, res.Body = inc.Header, inc.Body
	// test scripts, outer first
	if sb != nil {
		sb.setSent(prep)
		sb.setResponse(inc)
		for _, s := range post {
			if err := sbRun(sb, s.where, "test", s.code); err != nil {
				res.Tests = append(res.Tests, TestResult{Name: "test script (" + s.where + ")", OK: false, Error: err.Error()})
			}
		}
	}
	finish()
	if res.Flow > 0 {
		info.TestsOK, info.TestsFailed = 0, 0
		for _, t := range res.Tests {
			if t.OK {
				info.TestsOK++
			} else {
				info.TestsFailed++
			}
		}
		m.opts.Transport.Annotate(p.ws, res.Flow, *info)
	}
	return res
}

func sbRun(sb *sandbox, where, event, code string) error {
	if sb == nil {
		return nil
	}
	return sb.run(where, event, code)
}

func nonNilPairs(h [][2]string) [][2]string {
	if h == nil {
		return [][2]string{}
	}
	return h
}

// persist saves what scripts changed: environment, collection variables and globals, like Postman does.
func (m *Manager) persist(p *sendPlan, st *sbState, res *SendResult) {
	if len(st.Changes.Order) == 0 {
		return
	}
	seen := map[string]bool{}
	type change struct {
		scope, key string
		val        *string
	}
	var list []change
	for _, sk := range st.Changes.Order {
		id := sk[0] + "\x00" + sk[1]
		if seen[id] {
			continue
		}
		seen[id] = true
		var src map[string]*string
		switch sk[0] {
		case "environment":
			src = st.Changes.Env
		case "collection":
			src = st.Changes.Coll
		case "globals":
			src = st.Changes.Globals
		default:
			continue
		}
		v, ok := src[sk[1]]
		if !ok {
			continue
		}
		list = append(list, change{sk[0], sk[1], v})
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	names := map[string]bool{}
	apply := func(scope, file, key string) {
		var ch []change
		for _, c := range list {
			if c.scope == scope {
				ch = append(ch, c)
			}
		}
		if len(ch) == 0 {
			return
		}
		err := patchFile(file, func(o *object) error {
			var vars []Var
			if raw := o.raw(key); len(raw) > 0 {
				if err := json.Unmarshal(raw, &vars); err != nil {
					return err
				}
			}
			for _, c := range ch {
				vars = applyChange(vars, c.key, c.val)
			}
			o.set(key, nonNilVars(vars))
			return nil
		})
		if err != nil {
			res.Console = append(res.Console, "error: saving "+scope+" variables: "+err.Error())
			return
		}
		for _, c := range ch {
			if !names[c.key] {
				names[c.key] = true
				res.VariablesChanged = append(res.VariablesChanged, c.key)
			}
		}
	}
	if p.envID != "" {
		apply("environment", m.envPath(p.ws, p.envID), "values")
	} else if hasScope(st, "environment") {
		res.Console = append(res.Console, "warn: no environment is selected: pm.environment changes were kept for this send only")
	}
	if p.collID != "" {
		apply("collection", filepath.Join(m.abs(p.ws, p.collID), "collection.json"), "variables")
	} else if hasScope(st, "collection") {
		res.Console = append(res.Console, "warn: the request is not in a collection: pm.collectionVariables changes were kept for this send only")
	}
	apply("globals", filepath.Join(m.wsDir(p.ws), "workspace.json"), "globals")
}

func hasScope(st *sbState, scope string) bool {
	for _, sk := range st.Changes.Order {
		if sk[0] == scope {
			return true
		}
	}
	return false
}

func applyChange(vars []Var, key string, val *string) []Var {
	if val == nil {
		out := vars[:0]
		for _, v := range vars {
			if v.Key != key {
				out = append(out, v)
			}
		}
		return out
	}
	found := false
	for i := range vars {
		if vars[i].Key == key {
			vars[i].Value, vars[i].On = *val, true
			found = true
		}
	}
	if !found {
		vars = append(vars, Var{Key: key, Value: *val, On: true})
	}
	return vars
}

// ---- pm.sendRequest ----

type sendSpec struct {
	URL     json.RawMessage `json:"url"`
	Method  string          `json:"method"`
	Header  json.RawMessage `json:"header"`
	Headers json.RawMessage `json:"headers"`
	Body    *struct {
		Mode       string `json:"mode"`
		Raw        text   `json:"raw"`
		URLEncoded []struct {
			Key      text `json:"key"`
			Value    text `json:"value"`
			Disabled bool `json:"disabled"`
		} `json:"urlencoded"`
		FormData []struct {
			Key      text `json:"key"`
			Value    text `json:"value"`
			Disabled bool `json:"disabled"`
		} `json:"formdata"`
		GraphQL *struct {
			Query     text `json:"query"`
			Variables any  `json:"variables"`
		} `json:"graphql"`
	} `json:"body"`
	Timeout int `json:"timeout"`
}

func specHeaders(raw json.RawMessage) [][2]string {
	var out [][2]string
	if len(raw) == 0 || string(raw) == "null" {
		return nil
	}
	var list []struct {
		Key      text `json:"key"`
		Value    text `json:"value"`
		Disabled bool `json:"disabled"`
	}
	if json.Unmarshal(raw, &list) == nil {
		for _, h := range list {
			if !h.Disabled && h.Key != "" {
				out = append(out, [2]string{string(h.Key), string(h.Value)})
			}
		}
		return out
	}
	var obj map[string]text
	if json.Unmarshal(raw, &obj) == nil {
		for k, v := range obj {
			out = append(out, [2]string{k, string(v)})
		}
		return out
	}
	var s string
	if json.Unmarshal(raw, &s) == nil {
		for _, line := range strings.Split(s, "\n") {
			if k, v, ok := strings.Cut(line, ":"); ok && strings.TrimSpace(k) != "" {
				out = append(out, [2]string{strings.TrimSpace(k), strings.TrimSpace(v)})
			}
		}
	}
	return out
}

// scriptSend is pm.sendRequest: sent as given (no variables, not in the history).
func (m *Manager) scriptSend(ctx context.Context, ws string, raw json.RawMessage, verify bool) (string, error) {
	var sp sendSpec
	if err := json.Unmarshal(raw, &sp); err != nil {
		return "", fmt.Errorf("pm.sendRequest: %v", err)
	}
	var u string
	if json.Unmarshal(sp.URL, &u) != nil {
		var obj struct {
			Raw text `json:"raw"`
		}
		_ = json.Unmarshal(sp.URL, &obj)
		u = string(obj.Raw)
	}
	u = strings.TrimSpace(u)
	if u == "" {
		return "", errors.New("pm.sendRequest: no url")
	}
	if !strings.Contains(u, "://") {
		u = "http://" + u
	}
	if _, err := url.Parse(u); err != nil {
		return "", fmt.Errorf("pm.sendRequest: bad url %s", u)
	}
	method := strings.ToUpper(strings.TrimSpace(sp.Method))
	if method == "" {
		method = "GET"
	}
	header := specHeaders(sp.Header)
	if header == nil {
		header = specHeaders(sp.Headers)
	}
	var body func() (io.ReadCloser, int64, error)
	if b := sp.Body; b != nil {
		ct := ""
		switch b.Mode {
		case "", "raw":
			if b.Raw != "" {
				body = textBody([]byte(b.Raw))
				t := strings.TrimSpace(string(b.Raw))
				if strings.HasPrefix(t, "{") || strings.HasPrefix(t, "[") {
					ct = "application/json"
				} else {
					ct = "text/plain"
				}
			}
		case "urlencoded":
			form := url.Values{}
			for _, f := range b.URLEncoded {
				if !f.Disabled {
					form.Add(string(f.Key), string(f.Value))
				}
			}
			body, ct = textBody([]byte(form.Encode())), "application/x-www-form-urlencoded"
		case "formdata":
			var fields []KV
			for _, f := range b.FormData {
				if !f.Disabled {
					fields = append(fields, KV{Key: string(f.Key), Value: string(f.Value), On: true})
				}
			}
			p := &prepared{}
			if err := m.multipart(ws, fields, &scopes{}, p, func(c string) { ct = c }); err != nil {
				return "", err
			}
			defer p.close()
			body = p.body
		case "graphql":
			if b.GraphQL != nil {
				data, _ := json.Marshal(map[string]any{"query": string(b.GraphQL.Query), "variables": b.GraphQL.Variables})
				body, ct = textBody(data), "application/json"
			}
		}
		if ct != "" && !hasHeader(header, "Content-Type") {
			header = append(header, [2]string{"Content-Type", ct})
		}
	}
	timeout := 30 * time.Second
	if sp.Timeout > 0 {
		timeout = min(time.Duration(sp.Timeout)*time.Millisecond, 5*time.Minute)
	}
	in, err := m.opts.Transport.RoundTrip(ctx, &Outgoing{Workspace: ws, Method: method, URL: u, Header: header, Body: body,
		FollowRedirects: true, VerifyTLS: verify, Timeout: timeout})
	if err != nil {
		return "", err
	}
	out, _ := json.Marshal(map[string]any{"code": in.Status, "status": in.Reason, "headers": nonNilPairs(in.Header), "body": string(in.Body),
		"responseTime": in.Ms, "responseSize": in.Size})
	return string(out), nil
}
