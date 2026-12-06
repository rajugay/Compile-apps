package apis

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"strings"

	"github.com/goccy/go-yaml"
)

const maxImport = 64 << 20

// ImportInput is POST /v1/api/import.
type ImportInput struct {
	Workspace string
	Format    string // auto postman postman_env openapi curl har
	Text      string
	File      string
	Into      string // a collection or folder id ("" = new collection(s); cURL: "My requests")
}

// ImportResult lists what was made.
type ImportResult struct {
	Format   string   `json:"format"`
	Created  []string `json:"created"`
	Warnings []string `json:"warnings"`
}

type importer struct {
	m      *Manager
	ws     string
	res    *ImportResult
	warned map[string]bool
}

func (im *importer) warn(format string, args ...any) {
	msg := fmt.Sprintf(format, args...)
	if im.warned[msg] || len(im.res.Warnings) >= 100 {
		return
	}
	im.warned[msg] = true
	im.res.Warnings = append(im.res.Warnings, msg)
}

func toObject(v any) *object {
	b, _ := json.Marshal(v)
	o, err := parseObject(b)
	if err != nil {
		return newObject()
	}
	return o
}

func (im *importer) collection(c *Container) (string, error) {
	if strings.TrimSpace(c.Name) == "" {
		c.Name = "Imported"
	}
	d, err := im.m.create(im.ws, SaveInput{Kind: "collection"}, toObject(c))
	if err != nil {
		return "", err
	}
	im.res.Created = append(im.res.Created, d.ID)
	return d.ID, nil
}

func (im *importer) folder(parent string, c *Container) (string, error) {
	if strings.TrimSpace(c.Name) == "" {
		c.Name = "Folder"
	}
	d, err := im.m.create(im.ws, SaveInput{Kind: "folder", Parent: &parent}, toObject(c))
	if err != nil {
		return "", err
	}
	im.res.Created = append(im.res.Created, d.ID)
	return d.ID, nil
}

func (im *importer) request(parent string, r *Request) (string, error) {
	normRequest(r)
	if strings.TrimSpace(r.Name) == "" {
		r.Name = r.Method + " " + shortPath(r.URL)
	}
	d, err := im.m.create(im.ws, SaveInput{Kind: "request", Parent: &parent}, toObject(r))
	if err != nil {
		return "", err
	}
	im.res.Created = append(im.res.Created, d.ID)
	return d.ID, nil
}

// normRequest fills the parts the editor expects.
func normRequest(r *Request) {
	if r.Method == "" {
		r.Method = "GET"
	}
	if r.Params == nil {
		r.Params = []KV{}
	}
	if r.Headers == nil {
		r.Headers = []KV{}
	}
	if r.Body == nil {
		r.Body = &Body{Mode: "none"}
	}
	if r.Auth == nil {
		r.Auth = &Auth{Type: "inherit"}
	}
	if r.Scripts == nil {
		r.Scripts = &Scripts{}
	}
}

func shortPath(u string) string {
	s := u
	if i := strings.Index(s, "://"); i >= 0 {
		s = s[i+3:]
	}
	if i := strings.IndexByte(s, '/'); i >= 0 {
		s = s[i:]
	} else {
		s = "/"
	}
	if i := strings.IndexByte(s, '?'); i >= 0 {
		s = s[:i]
	}
	return cutStr(s, 60)
}

// splitURL cuts a URL's query off into params (values kept as written).
func splitURL(raw string) (string, []KV) {
	raw = strings.TrimSpace(raw)
	if i := strings.IndexByte(raw, '#'); i >= 0 {
		raw = raw[:i]
	}
	base, q, ok := strings.Cut(raw, "?")
	if !ok {
		return raw, []KV{}
	}
	return base, parseQuery(q)
}

func parseQuery(q string) []KV {
	out := []KV{}
	for _, p := range strings.Split(q, "&") {
		if p == "" {
			continue
		}
		k, v, _ := strings.Cut(p, "=")
		out = append(out, KV{Key: k, Value: v, On: true})
	}
	return out
}

// detectFormat guesses what text is.
func detectFormat(text string) (string, map[string]json.RawMessage) {
	t := strings.TrimSpace(text)
	t = strings.TrimPrefix(t, "$ ")
	if strings.HasPrefix(t, "curl ") || strings.HasPrefix(t, "curl\t") || strings.HasPrefix(t, "curl\n") || t == "curl" {
		return "curl", nil
	}
	var top map[string]json.RawMessage
	data := []byte(t)
	if !strings.HasPrefix(t, "{") {
		j, err := yaml.YAMLToJSON(data)
		if err != nil {
			return "", nil
		}
		data = j
	}
	if json.Unmarshal(data, &top) != nil {
		return "", nil
	}
	_, hasInfo := top["info"]
	_, hasItem := top["item"]
	_, hasValues := top["values"]
	_, scope := top["_postman_variable_scope"]
	_, hasName := top["name"]
	_, oa3 := top["openapi"]
	_, sw2 := top["swagger"]
	_, hasLog := top["log"]
	switch {
	case oa3 || sw2:
		return "openapi", top
	case hasInfo && hasItem:
		return "postman", top
	case hasValues && (scope || hasName):
		return "postman_env", top
	case hasLog:
		return "har", top
	}
	if hasInfo && bytes.Contains(top["info"], []byte("getpostman.com")) {
		return "postman", top
	}
	return "", nil
}

// Import reads Postman (collection v2.0/v2.1, environment), OpenAPI 3 / Swagger 2 (JSON or YAML), a cURL
// command or a HAR file.
func (m *Manager) Import(in ImportInput) (*ImportResult, error) {
	text := in.Text
	if in.File != "" {
		st, err := os.Stat(in.File)
		if err != nil {
			return nil, fmt.Errorf("file: %v", err)
		}
		if st.Size() > maxImport {
			return nil, fmt.Errorf("%s is bigger than %d MB", in.File, maxImport>>20)
		}
		b, err := os.ReadFile(in.File)
		if err != nil {
			return nil, err
		}
		text = string(bytes.TrimPrefix(b, []byte("\xef\xbb\xbf")))
	}
	if strings.TrimSpace(text) == "" {
		return nil, errors.New("give text or file")
	}
	if len(text) > maxImport {
		return nil, fmt.Errorf("the text is bigger than %d MB", maxImport>>20)
	}
	format := in.Format
	if format == "" || format == "auto" {
		f, _ := detectFormat(text)
		if f == "" {
			return nil, errors.New("can't tell what this is: pick the format (postman, postman_env, openapi, curl, har)")
		}
		format = f
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	ws, err := m.ws(in.Workspace)
	if err != nil {
		return nil, err
	}
	into := ""
	if strings.TrimSpace(in.Into) != "" && format != "postman_env" {
		id, kind, err := m.existing(ws, in.Into)
		if err != nil {
			return nil, err
		}
		if kind == "request" {
			return nil, fmt.Errorf("into: %s is a request: give a collection or folder", id)
		}
		into = id
	}
	im := &importer{m: m, ws: ws, res: &ImportResult{Format: format, Created: []string{}, Warnings: []string{}}, warned: map[string]bool{}}
	fileName := ""
	if in.File != "" {
		fileName = strings.TrimSuffix(filepath.Base(in.File), filepath.Ext(in.File))
	}
	switch format {
	case "postman":
		err = im.postman([]byte(text), into)
	case "postman_env":
		err = im.postmanEnv([]byte(text))
	case "openapi":
		err = im.openapi([]byte(text), into)
	case "curl":
		var r *Request
		if r, err = parseCurl(text, im); err == nil {
			if into == "" {
				if into, err = m.myRequests(ws); err != nil {
					return nil, err
				}
			}
			_, err = im.request(into, r)
		}
	case "har":
		err = im.har([]byte(text), into, fileName)
	default:
		return nil, errors.New("format is auto, postman, postman_env, openapi, curl or har")
	}
	if err != nil {
		return im.res, err
	}
	return im.res, nil
}

// ---- Postman collection (v2.1 and v2.0) ----

type pmKV struct {
	Key      text            `json:"key"`
	Value    text            `json:"value"`
	Type     string          `json:"type"`
	Disabled bool            `json:"disabled"`
	Enabled  *bool           `json:"enabled"`
	Src      json.RawMessage `json:"src"`
	Desc     text            `json:"description"`
}

func (k pmKV) on() bool {
	if k.Enabled != nil {
		return *k.Enabled
	}
	return !k.Disabled
}

type pmAuth struct {
	Type   string
	Params map[string]string
}

func (a *pmAuth) UnmarshalJSON(b []byte) error {
	var raw map[string]json.RawMessage
	if err := json.Unmarshal(b, &raw); err != nil {
		return err
	}
	_ = json.Unmarshal(raw["type"], &a.Type)
	a.Params = map[string]string{}
	p := raw[a.Type]
	var list []pmKV
	if json.Unmarshal(p, &list) == nil {
		for _, kv := range list {
			a.Params[string(kv.Key)] = string(kv.Value)
		}
		return nil
	}
	var obj map[string]text // v2.0
	if json.Unmarshal(p, &obj) == nil {
		for k, v := range obj {
			a.Params[k] = string(v)
		}
	}
	return nil
}

type pmEvent struct {
	Listen string `json:"listen"`
	Script struct {
		Exec json.RawMessage `json:"exec"`
	} `json:"script"`
}

type pmItem struct {
	Name        text            `json:"name"`
	Description text            `json:"description"`
	Item        []pmItem        `json:"item"`
	Request     json.RawMessage `json:"request"`
	Event       []pmEvent       `json:"event"`
	Auth        *pmAuth         `json:"auth"`
	Variable    []pmKV          `json:"variable"`
	Behavior    struct {
		FollowRedirects *bool `json:"followRedirects"`
		StrictSSL       *bool `json:"strictSSL"`
	} `json:"protocolProfileBehavior"`
}

type pmCollection struct {
	Info struct {
		Name        text `json:"name"`
		Description text `json:"description"`
	} `json:"info"`
	pmItem
}

type pmURL struct {
	Raw      text            `json:"raw"`
	Protocol string          `json:"protocol"`
	Host     json.RawMessage `json:"host"`
	Port     text            `json:"port"`
	Path     json.RawMessage `json:"path"`
	Query    []pmKV          `json:"query"`
	Variable []pmKV          `json:"variable"`
}

type pmRequest struct {
	Method string          `json:"method"`
	Header json.RawMessage `json:"header"`
	URL    json.RawMessage `json:"url"`
	Body   *struct {
		Mode       string `json:"mode"`
		Raw        text   `json:"raw"`
		Disabled   bool   `json:"disabled"`
		URLEncoded []pmKV `json:"urlencoded"`
		FormData   []pmKV `json:"formdata"`
		File       struct {
			Src text `json:"src"`
		} `json:"file"`
		GraphQL struct {
			Query     text `json:"query"`
			Variables text `json:"variables"`
		} `json:"graphql"`
		Options struct {
			Raw struct {
				Language string `json:"language"`
			} `json:"raw"`
		} `json:"options"`
	} `json:"body"`
	Auth        *pmAuth `json:"auth"`
	Description text    `json:"description"`
}

func execText(raw json.RawMessage) string {
	var lines []string
	if json.Unmarshal(raw, &lines) == nil {
		return strings.Join(lines, "\n")
	}
	var s string
	_ = json.Unmarshal(raw, &s)
	return s
}

func pmScripts(ev []pmEvent) *Scripts {
	s := &Scripts{}
	for _, e := range ev {
		switch e.Listen {
		case "prerequest":
			s.Pre = joinScript(s.Pre, execText(e.Script.Exec))
		case "test":
			s.Test = joinScript(s.Test, execText(e.Script.Exec))
		}
	}
	return s
}

func joinScript(a, b string) string {
	if strings.TrimSpace(a) == "" {
		return b
	}
	if strings.TrimSpace(b) == "" {
		return a
	}
	return a + "\n" + b
}

func (im *importer) pmAuthOf(a *pmAuth) *Auth {
	if a == nil {
		return nil
	}
	p := a.Params
	switch a.Type {
	case "noauth":
		return &Auth{Type: "none"}
	case "bearer":
		return &Auth{Type: "bearer", Token: p["token"]}
	case "basic":
		return &Auth{Type: "basic", Username: p["username"], Password: p["password"]}
	case "apikey":
		in := "header"
		if p["in"] == "query" {
			in = "query"
		}
		return &Auth{Type: "apikey", Key: p["key"], Value: p["value"], In: in}
	case "oauth2":
		if p["grant_type"] == "client_credentials" {
			ca := ""
			if p["client_authentication"] == "body" {
				ca = "body"
			}
			return &Auth{Type: "oauth2_cc", TokenURL: p["accessTokenUrl"], ClientID: p["clientId"], ClientSecret: p["clientSecret"], Scope: p["scope"], ClientAuth: ca}
		}
		if tok := p["accessToken"]; tok != "" {
			im.warn("OAuth 2 %q: only client credentials are built in; the saved access token is used as a bearer token", p["grant_type"])
			return &Auth{Type: "bearer", Token: tok}
		}
		im.warn("OAuth 2 %q: only client credentials are built in; auth set to none", p["grant_type"])
		return &Auth{Type: "none"}
	}
	im.warn("auth type %q is not built in: set to none", a.Type)
	return &Auth{Type: "none"}
}

func pmVars(list []pmKV) []Var {
	out := []Var{}
	for _, v := range list {
		if v.Key == "" {
			continue
		}
		out = append(out, Var{Key: string(v.Key), Value: string(v.Value), Secret: v.Type == "secret", On: v.on()})
	}
	return out
}

func rawStrings(raw json.RawMessage) []string {
	var list []string
	if json.Unmarshal(raw, &list) == nil {
		return list
	}
	var s string
	if json.Unmarshal(raw, &s) == nil && s != "" {
		return []string{s}
	}
	return nil
}

func (im *importer) pmRequestOf(it *pmItem) *Request {
	r := &Request{Name: string(it.Name), Method: "GET"}
	var pr pmRequest
	var asURL string
	if json.Unmarshal(it.Request, &asURL) == nil {
		pr.URL, _ = json.Marshal(asURL)
	} else if err := json.Unmarshal(it.Request, &pr); err != nil {
		im.warn("%s: %v", it.Name, err)
	}
	if pr.Method != "" {
		r.Method = strings.ToUpper(pr.Method)
	}
	// URL
	var us string
	if json.Unmarshal(pr.URL, &us) == nil {
		r.URL, r.Params = splitURL(us)
	} else {
		var u pmURL
		_ = json.Unmarshal(pr.URL, &u)
		raw := string(u.Raw)
		if raw == "" {
			host := strings.Join(rawStrings(u.Host), ".")
			raw = host
			if u.Protocol != "" {
				raw = u.Protocol + "://" + host
			}
			if u.Port != "" {
				raw += ":" + string(u.Port)
			}
			if p := rawStrings(u.Path); len(p) > 0 {
				raw += "/" + strings.Join(p, "/")
			}
		}
		r.URL, r.Params = splitURL(raw)
		if u.Query != nil {
			r.Params = []KV{}
			for _, q := range u.Query {
				r.Params = append(r.Params, KV{Key: string(q.Key), Value: string(q.Value), On: q.on(), Description: string(q.Desc)})
			}
		}
		for _, v := range u.Variable { // path variables :id
			val := string(v.Value)
			if val == "" {
				val = "{{" + string(v.Key) + "}}"
			}
			r.URL = replacePathVar(r.URL, string(v.Key), val)
		}
	}
	// headers
	var hl []pmKV
	if json.Unmarshal(pr.Header, &hl) == nil {
		for _, h := range hl {
			if h.Key != "" {
				r.Headers = append(r.Headers, KV{Key: string(h.Key), Value: string(h.Value), On: h.on(), Description: string(h.Desc)})
			}
		}
	} else {
		var hs string
		if json.Unmarshal(pr.Header, &hs) == nil {
			for _, line := range strings.Split(hs, "\n") {
				if k, v, ok := strings.Cut(line, ":"); ok && strings.TrimSpace(k) != "" {
					r.Headers = append(r.Headers, KV{Key: strings.TrimSpace(k), Value: strings.TrimSpace(v), On: true})
				}
			}
		}
	}
	// body
	r.Body = &Body{Mode: "none"}
	if b := pr.Body; b != nil && !b.Disabled {
		switch b.Mode {
		case "raw":
			lang := b.Options.Raw.Language
			if lang == "json" || (lang == "" && looksJSON(string(b.Raw)) && strings.Contains(strings.ToLower(headerValue(r.Headers, "Content-Type")), "json")) {
				r.Body = &Body{Mode: "json", Raw: string(b.Raw)}
			} else {
				ct := ""
				if headerValue(r.Headers, "Content-Type") == "" {
					ct = map[string]string{"text": "text/plain", "javascript": "application/javascript", "html": "text/html", "xml": "application/xml"}[lang]
				}
				r.Body = &Body{Mode: "raw", Raw: string(b.Raw), ContentType: ct}
			}
		case "urlencoded":
			r.Body = &Body{Mode: "urlencoded", Form: []KV{}}
			for _, f := range b.URLEncoded {
				r.Body.Form = append(r.Body.Form, KV{Key: string(f.Key), Value: string(f.Value), On: f.on()})
			}
		case "formdata":
			r.Body = &Body{Mode: "multipart", Form: []KV{}}
			for _, f := range b.FormData {
				kv := KV{Key: string(f.Key), Value: string(f.Value), On: f.on(), Type: "text"}
				if f.Type == "file" {
					kv.Type, kv.Value = "file", ""
					if src := rawStrings(f.Src); len(src) > 0 {
						kv.File = src[0]
					}
					if kv.File == "" {
						im.warn("%s: form field %s has no file: pick it in the Body tab", it.Name, f.Key)
					}
				}
				r.Body.Form = append(r.Body.Form, kv)
			}
		case "file":
			r.Body = &Body{Mode: "file", File: string(b.File.Src)}
			if b.File.Src == "" {
				im.warn("%s: the body file is missing: pick it in the Body tab", it.Name)
			}
		case "graphql":
			r.Body = &Body{Mode: "graphql", GraphQL: &GraphQL{Query: string(b.GraphQL.Query), Variables: string(b.GraphQL.Variables)}}
		}
	}
	if pr.Auth != nil {
		r.Auth = im.pmAuthOf(pr.Auth)
	} else {
		r.Auth = &Auth{Type: "inherit"}
	}
	r.Scripts = pmScripts(it.Event)
	r.Docs = string(pr.Description)
	if it.Behavior.FollowRedirects != nil || it.Behavior.StrictSSL != nil {
		r.Settings = &Settings{FollowRedirects: it.Behavior.FollowRedirects, VerifyTLS: it.Behavior.StrictSSL}
	}
	return r
}

func replacePathVar(u, key, val string) string {
	parts := strings.Split(u, "/")
	for i, p := range parts {
		if p == ":"+key {
			parts[i] = val
		}
	}
	return strings.Join(parts, "/")
}

func looksJSON(s string) bool {
	t := strings.TrimSpace(s)
	return strings.HasPrefix(t, "{") || strings.HasPrefix(t, "[")
}

func headerValue(h []KV, name string) string {
	for _, kv := range h {
		if kv.On && strings.EqualFold(kv.Key, name) {
			return kv.Value
		}
	}
	return ""
}

func (im *importer) pmItems(parent string, items []pmItem, depth int) error {
	for i := range items {
		it := &items[i]
		if it.Item != nil || len(it.Request) == 0 {
			if depth > maxDepth {
				im.warn("folders nested deeper than %d were left out", maxDepth)
				continue
			}
			c := &Container{Name: string(it.Name), Description: string(it.Description), Auth: nil, Scripts: pmScripts(it.Event)}
			if it.Auth != nil {
				c.Auth = im.pmAuthOf(it.Auth)
			}
			fid, err := im.folder(parent, c)
			if err != nil {
				return err
			}
			if err := im.pmItems(fid, it.Item, depth+1); err != nil {
				return err
			}
			continue
		}
		if _, err := im.request(parent, im.pmRequestOf(it)); err != nil {
			return err
		}
	}
	return nil
}

func (im *importer) postman(data []byte, into string) error {
	var c pmCollection
	if err := json.Unmarshal(data, &c); err != nil {
		return fmt.Errorf("not a Postman collection: %v", err)
	}
	name := string(c.Info.Name)
	if name == "" {
		name = "Imported collection"
	}
	cont := &Container{Name: name, Description: string(c.Info.Description), Variables: pmVars(c.Variable), Scripts: pmScripts(c.Event)}
	if c.Auth != nil {
		cont.Auth = im.pmAuthOf(c.Auth)
	}
	var root string
	var err error
	if into == "" {
		root, err = im.collection(cont)
	} else {
		vars := cont.Variables
		cont.Variables = nil
		root, err = im.folder(into, cont)
		if err == nil && len(vars) > 0 {
			err = im.mergeVars(strings.Join(strings.Split(into, "/")[:2], "/"), vars)
		}
	}
	if err != nil {
		return err
	}
	return im.pmItems(root, c.Item, 0)
}

// mergeVars adds collection variables that are not there yet.
func (im *importer) mergeVars(cid string, vars []Var) error {
	return patchFile(filepath.Join(im.m.abs(im.ws, cid), "collection.json"), func(o *object) error {
		var have []Var
		_ = json.Unmarshal(o.raw("variables"), &have)
		for _, v := range vars {
			if _, ok := lookupVars(have, v.Key); !ok {
				have = append(have, v)
			} else {
				im.warn("collection variable %s was there already: kept the old value", v.Key)
			}
		}
		o.set("variables", nonNilVars(have))
		return nil
	})
}

// ---- Postman environment ----

func (im *importer) postmanEnv(data []byte) error {
	var e struct {
		Name   text   `json:"name"`
		Values []pmKV `json:"values"`
	}
	if err := json.Unmarshal(data, &e); err != nil {
		return fmt.Errorf("not a Postman environment: %v", err)
	}
	name := string(e.Name)
	if name == "" {
		name = "Imported environment"
	}
	o := newObject()
	o.set("name", name)
	o.set("values", pmVars(e.Values))
	dir := filepath.Join(im.m.wsDir(im.ws), "environments")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	id := strings.TrimSuffix(unique(dir, slug(name, "environment"), ".json", ""), ".json")
	if err := writeAtomic(im.m.envPath(im.ws, id), o.pretty()); err != nil {
		return err
	}
	im.res.Created = append(im.res.Created, "environments/"+id)
	return nil
}

// ---- HAR ----

type harNV struct {
	Name        string `json:"name"`
	Value       string `json:"value"`
	FileName    string `json:"fileName"`
	ContentType string `json:"contentType"`
}

func (im *importer) har(data []byte, into, fileName string) error {
	var h struct {
		Log struct {
			Creator struct {
				Name string `json:"name"`
			} `json:"creator"`
			Entries []struct {
				Request struct {
					Method   string  `json:"method"`
					URL      string  `json:"url"`
					Headers  []harNV `json:"headers"`
					PostData *struct {
						MimeType string  `json:"mimeType"`
						Text     string  `json:"text"`
						Params   []harNV `json:"params"`
					} `json:"postData"`
				} `json:"request"`
			} `json:"entries"`
		} `json:"log"`
	}
	if err := json.Unmarshal(data, &h); err != nil {
		return fmt.Errorf("not a HAR file: %v", err)
	}
	if len(h.Log.Entries) == 0 {
		return errors.New("the HAR file has no entries")
	}
	parent := into
	if parent == "" {
		name := fileName
		if name == "" {
			name = "HAR import"
		}
		id, err := im.collection(&Container{Name: name})
		if err != nil {
			return err
		}
		parent = id
	}
	for _, e := range h.Log.Entries {
		q := e.Request
		r := &Request{Method: strings.ToUpper(q.Method)}
		r.URL, r.Params = splitURL(q.URL)
		host := ""
		if u, err := url.Parse(q.URL); err == nil {
			host = u.Host
		}
		for _, hv := range q.Headers {
			if skipHeader(hv.Name, hv.Value, host) {
				continue
			}
			r.Headers = append(r.Headers, KV{Key: hv.Name, Value: hv.Value, On: true})
		}
		if pd := q.PostData; pd != nil {
			mt := strings.ToLower(pd.MimeType)
			switch {
			case strings.Contains(mt, "json"):
				r.Body = &Body{Mode: "json", Raw: pd.Text}
			case strings.Contains(mt, "x-www-form-urlencoded"):
				r.Body = &Body{Mode: "urlencoded", Form: []KV{}}
				if len(pd.Params) > 0 {
					for _, p := range pd.Params {
						r.Body.Form = append(r.Body.Form, KV{Key: p.Name, Value: p.Value, On: true})
					}
				} else {
					for _, kv := range parseQuery(pd.Text) {
						k, _ := url.QueryUnescape(kv.Key)
						v, _ := url.QueryUnescape(kv.Value)
						r.Body.Form = append(r.Body.Form, KV{Key: k, Value: v, On: true})
					}
				}
			case strings.Contains(mt, "multipart/form-data"):
				r.Body = &Body{Mode: "multipart", Form: []KV{}}
				for _, p := range pd.Params {
					kv := KV{Key: p.Name, Value: p.Value, On: true, Type: "text"}
					if p.FileName != "" {
						kv.Type, kv.Value = "file", ""
						im.warn("HAR files don't keep uploaded files: pick them again in the Body tab")
					}
					r.Body.Form = append(r.Body.Form, kv)
				}
				r.Headers = withoutHeader(r.Headers, "Content-Type")
			case pd.Text != "":
				r.Body = &Body{Mode: "raw", Raw: pd.Text}
			}
		}
		if _, err := im.request(parent, r); err != nil {
			return err
		}
	}
	return nil
}

// skipHeader: headers a saved request shouldn't carry (pseudo headers, lengths, a Host equal to the URL's).
func skipHeader(name, value, host string) bool {
	n := strings.ToLower(name)
	return strings.HasPrefix(name, ":") || n == "content-length" || n == "connection" || n == "transfer-encoding" ||
		(n == "host" && strings.EqualFold(strings.TrimSpace(value), host))
}

func withoutHeader(h []KV, name string) []KV {
	var out []KV
	for _, kv := range h {
		if !strings.EqualFold(kv.Key, name) {
			out = append(out, kv)
		}
	}
	return out
}
