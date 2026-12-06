package apis

import (
	"bytes"
	"encoding/json"
	"fmt"
	"path/filepath"
	"regexp"
	"sort"
	"strings"

	"github.com/goccy/go-yaml"
)

// OpenAPI 3 and Swagger 2 (JSON or YAML): paths → requests grouped by their first tag, the first server → the
// collection variable baseUrl, examples (or bodies made from the schemas) for request bodies, the security scheme
// → the collection's auth.

type oaParam struct {
	Name     string          `json:"name"`
	In       string          `json:"in"`
	Required bool            `json:"required"`
	Example  json.RawMessage `json:"example"`
	Default  json.RawMessage `json:"default"` // Swagger 2
	Schema   map[string]any  `json:"schema"`
	Type     string          `json:"type"` // Swagger 2
	Desc     string          `json:"description"`
	Ref      string          `json:"$ref"`
}

type oaOp struct {
	OperationID string            `json:"operationId"`
	Summary     string            `json:"summary"`
	Description string            `json:"description"`
	Tags        []string          `json:"tags"`
	Parameters  []oaParam         `json:"parameters"`
	RequestBody json.RawMessage   `json:"requestBody"`
	Consumes    []string          `json:"consumes"`
	Security    *[]map[string]any `json:"security"`
}

type openAPI struct {
	OpenAPI string `json:"openapi"`
	Swagger string `json:"swagger"`
	Info    struct {
		Title       string `json:"title"`
		Description string `json:"description"`
	} `json:"info"`
	Servers []struct {
		URL       string `json:"url"`
		Variables map[string]struct {
			Default string `json:"default"`
		} `json:"variables"`
	} `json:"servers"`
	Host       string                  `json:"host"`
	BasePath   string                  `json:"basePath"`
	Schemes    []string                `json:"schemes"`
	Consumes   []string                `json:"consumes"`
	Security   []map[string]any        `json:"security"`
	Tags       []struct{ Name string } `json:"tags"`
	Components struct {
		Schemas         map[string]any             `json:"schemas"`
		Parameters      map[string]oaParam         `json:"parameters"`
		RequestBodies   map[string]json.RawMessage `json:"requestBodies"`
		SecuritySchemes map[string]map[string]any  `json:"securitySchemes"`
	} `json:"components"`
	Definitions         map[string]any            `json:"definitions"`
	Parameters          map[string]oaParam        `json:"parameters"`
	SecurityDefinitions map[string]map[string]any `json:"securityDefinitions"`
}

var oaMethods = []string{"get", "put", "post", "delete", "options", "head", "patch", "trace"}

var pathParamRe = regexp.MustCompile(`\{([^}/]+)\}`)

func (im *importer) openapi(data []byte, into string) error {
	t := bytes.TrimSpace(data)
	if len(t) > 0 && t[0] != '{' {
		j, err := yaml.YAMLToJSON(t)
		if err != nil {
			return fmt.Errorf("not OpenAPI JSON or YAML: %v", err)
		}
		t = j
	}
	var doc openAPI
	if err := json.Unmarshal(t, &doc); err != nil {
		return fmt.Errorf("not an OpenAPI document: %v", err)
	}
	if doc.OpenAPI == "" && doc.Swagger == "" {
		return fmt.Errorf("not an OpenAPI document (no openapi or swagger field)")
	}
	// the paths, in the file's order
	var top struct {
		Paths json.RawMessage `json:"paths"`
	}
	_ = json.Unmarshal(t, &top)
	paths, err := parseObject(top.Paths)
	if err != nil {
		return fmt.Errorf("paths: %v", err)
	}
	v2 := doc.Swagger != ""
	base := ""
	if v2 {
		scheme := "https"
		if len(doc.Schemes) > 0 {
			scheme = doc.Schemes[0]
		}
		if doc.Host != "" {
			base = scheme + "://" + doc.Host
		}
		base += strings.TrimSuffix(doc.BasePath, "/")
	} else if len(doc.Servers) > 0 {
		base = doc.Servers[0].URL
		for k, v := range doc.Servers[0].Variables {
			base = strings.ReplaceAll(base, "{"+k+"}", v.Default)
		}
		base = strings.TrimSuffix(base, "/")
	}
	if base == "" {
		im.warn("the document names no server: set baseUrl in the collection's variables")
	}
	schemas := doc.Components.Schemas
	if v2 {
		schemas = doc.Definitions
	}
	gen := &exampleGen{schemas: schemas, v2: v2}
	secSchemes := doc.Components.SecuritySchemes
	if v2 {
		secSchemes = doc.SecurityDefinitions
	}
	name := doc.Info.Title
	if name == "" {
		name = "OpenAPI import"
	}
	vars := []Var{{Key: "baseUrl", Value: base, On: true}}
	cont := &Container{Name: name, Description: doc.Info.Description, Auth: im.oaAuth(doc.Security, secSchemes, &vars)}
	var root string
	if into == "" {
		cont.Variables = vars
		root, err = im.collection(cont)
	} else {
		root, err = im.folder(into, cont)
	}
	if err != nil {
		return err
	}
	folders := map[string]string{}
	folderOf := func(tag string) (string, error) {
		if tag == "" {
			return root, nil
		}
		if id, ok := folders[tag]; ok {
			return id, nil
		}
		id, err := im.folder(root, &Container{Name: tag})
		if err != nil {
			return "", err
		}
		folders[tag] = id
		return id, nil
	}
	count := 0
	for _, p := range paths.keys {
		var item map[string]json.RawMessage
		if err := json.Unmarshal(paths.raw(p), &item); err != nil {
			continue
		}
		var shared []oaParam
		_ = json.Unmarshal(item["parameters"], &shared)
		for _, method := range oaMethods {
			raw, ok := item[method]
			if !ok {
				continue
			}
			var op oaOp
			if err := json.Unmarshal(raw, &op); err != nil {
				im.warn("%s %s: %v", strings.ToUpper(method), p, err)
				continue
			}
			r := im.oaRequest(&doc, gen, p, strings.ToUpper(method), &op, shared, secSchemes, &vars, v2)
			tag := ""
			if len(op.Tags) > 0 {
				tag = op.Tags[0]
			}
			parent, err := folderOf(tag)
			if err != nil {
				return err
			}
			if _, err := im.request(parent, r); err != nil {
				return err
			}
			count++
		}
	}
	if count == 0 {
		im.warn("the document has no operations")
	}
	if into != "" {
		return im.mergeVars(strings.Join(strings.Split(into, "/")[:2], "/"), vars)
	}
	if len(vars) > 1 { // auth variables were added while reading the operations
		return patchFile(filepath.Join(im.m.abs(im.ws, root), "collection.json"), func(o *object) error { o.set("variables", vars); return nil })
	}
	return nil
}

func (im *importer) resolveParam(doc *openAPI, p oaParam) oaParam {
	if p.Ref == "" {
		return p
	}
	name := p.Ref[strings.LastIndex(p.Ref, "/")+1:]
	if q, ok := doc.Components.Parameters[name]; ok {
		return q
	}
	if q, ok := doc.Parameters[name]; ok {
		return q
	}
	im.warn("parameter %s was not found", p.Ref)
	return p
}

func (im *importer) oaRequest(doc *openAPI, gen *exampleGen, p, method string, op *oaOp, shared []oaParam, sec map[string]map[string]any, vars *[]Var, v2 bool) *Request {
	r := &Request{Method: method, Params: []KV{}, Headers: []KV{}}
	r.Name = op.Summary
	if r.Name == "" {
		r.Name = op.OperationID
	}
	if r.Name == "" {
		r.Name = method + " " + p
	}
	r.Docs = op.Description
	r.URL = "{{baseUrl}}" + pathParamRe.ReplaceAllString(p, "{{$1}}")
	params := map[string]oaParam{}
	var order []string
	for _, list := range [][]oaParam{shared, op.Parameters} {
		for _, q := range list {
			q = im.resolveParam(doc, q)
			key := q.In + ":" + q.Name
			if _, ok := params[key]; !ok {
				order = append(order, key)
			}
			params[key] = q
		}
	}
	var formFields []KV
	var bodyParam *oaParam
	for _, key := range order {
		q := params[key]
		val := gen.paramValue(q)
		switch q.In {
		case "query":
			r.Params = append(r.Params, KV{Key: q.Name, Value: val, On: q.Required, Description: q.Desc})
		case "header":
			r.Headers = append(r.Headers, KV{Key: q.Name, Value: val, On: true, Description: q.Desc})
		case "path":
			if val != "" {
				r.URL = strings.ReplaceAll(r.URL, "{{"+q.Name+"}}", val)
			}
		case "formData":
			kv := KV{Key: q.Name, Value: val, On: true, Type: "text"}
			if q.Type == "file" {
				kv.Type, kv.Value = "file", ""
			}
			formFields = append(formFields, kv)
		case "body":
			b := q
			bodyParam = &b
		}
	}
	r.Body = &Body{Mode: "none"}
	if v2 {
		consumes := op.Consumes
		if len(consumes) == 0 {
			consumes = doc.Consumes
		}
		switch {
		case bodyParam != nil:
			ex := gen.example(bodyParam.Schema, 0)
			b, _ := json.MarshalIndent(ex, "", "  ")
			r.Body = &Body{Mode: "json", Raw: string(b)}
		case len(formFields) > 0:
			mode := "urlencoded"
			for _, c := range consumes {
				if strings.Contains(c, "multipart") {
					mode = "multipart"
				}
			}
			for _, f := range formFields {
				if f.Type == "file" {
					mode = "multipart"
				}
			}
			r.Body = &Body{Mode: mode, Form: formFields}
		}
	} else if len(op.RequestBody) > 0 {
		r.Body = im.oaBody(doc, gen, op.RequestBody)
	}
	if op.Security != nil {
		if len(*op.Security) == 0 {
			r.Auth = &Auth{Type: "none"}
		} else if a := im.oaAuth(*op.Security, sec, vars); a != nil {
			r.Auth = a
		}
	}
	return r
}

func (im *importer) oaBody(doc *openAPI, gen *exampleGen, raw json.RawMessage) *Body {
	var rb struct {
		Ref     string          `json:"$ref"`
		Content json.RawMessage `json:"content"`
	}
	_ = json.Unmarshal(raw, &rb)
	if rb.Ref != "" {
		name := rb.Ref[strings.LastIndex(rb.Ref, "/")+1:]
		if b, ok := doc.Components.RequestBodies[name]; ok {
			_ = json.Unmarshal(b, &rb)
		}
	}
	content, err := parseObject(rb.Content)
	if err != nil || len(content.keys) == 0 {
		return &Body{Mode: "none"}
	}
	ct := content.keys[0]
	for _, k := range content.keys {
		if strings.Contains(k, "json") {
			ct = k
			break
		}
	}
	var media struct {
		Schema   map[string]any  `json:"schema"`
		Example  json.RawMessage `json:"example"`
		Examples map[string]struct {
			Value json.RawMessage `json:"value"`
		} `json:"examples"`
	}
	_ = json.Unmarshal(content.raw(ct), &media)
	var ex any
	if len(media.Example) > 0 {
		_ = json.Unmarshal(media.Example, &ex)
	} else if len(media.Examples) > 0 {
		names := make([]string, 0, len(media.Examples))
		for n := range media.Examples {
			names = append(names, n)
		}
		sort.Strings(names)
		_ = json.Unmarshal(media.Examples[names[0]].Value, &ex)
	} else {
		ex = gen.example(media.Schema, 0)
	}
	switch {
	case strings.Contains(ct, "json"):
		b, _ := json.MarshalIndent(ex, "", "  ")
		return &Body{Mode: "json", Raw: string(b)}
	case strings.Contains(ct, "x-www-form-urlencoded"), strings.Contains(ct, "multipart/form-data"):
		mode := "urlencoded"
		if strings.Contains(ct, "multipart") {
			mode = "multipart"
		}
		b := &Body{Mode: mode, Form: []KV{}}
		props := gen.properties(media.Schema)
		for _, n := range props {
			ps := gen.deref(gen.prop(media.Schema, n))
			kv := KV{Key: n, On: true, Type: "text"}
			if mode == "multipart" && (ps["format"] == "binary" || ps["type"] == "file") {
				kv.Type = "file"
			} else if m, ok := ex.(map[string]any); ok {
				kv.Value = valueText(m[n])
			}
			b.Form = append(b.Form, kv)
		}
		return b
	default:
		s := ""
		if str, ok := ex.(string); ok {
			s = str
		} else if ex != nil {
			bb, _ := json.Marshal(ex)
			s = string(bb)
		}
		return &Body{Mode: "raw", Raw: s, ContentType: ct}
	}
}

// oaAuth: the first security requirement's scheme as auth (its secrets as collection variables).
func (im *importer) oaAuth(reqs []map[string]any, schemes map[string]map[string]any, vars *[]Var) *Auth {
	addVar := func(k string) string {
		if _, ok := lookupVars(*vars, k); !ok {
			*vars = append(*vars, Var{Key: k, Value: "", Secret: true, On: true})
		}
		return "{{" + k + "}}"
	}
	for _, req := range reqs {
		names := make([]string, 0, len(req))
		for n := range req {
			names = append(names, n)
		}
		sort.Strings(names)
		for _, n := range names {
			s := schemes[n]
			if s == nil {
				continue
			}
			typ, _ := s["type"].(string)
			scheme, _ := s["scheme"].(string)
			switch {
			case typ == "http" && strings.EqualFold(scheme, "bearer"):
				return &Auth{Type: "bearer", Token: addVar("bearerToken")}
			case (typ == "http" && strings.EqualFold(scheme, "basic")) || typ == "basic":
				return &Auth{Type: "basic", Username: addVar("username"), Password: addVar("password")}
			case typ == "apiKey":
				in, _ := s["in"].(string)
				key, _ := s["name"].(string)
				if in == "cookie" {
					im.warn("API key in a cookie: add a Cookie header yourself")
					continue
				}
				if in != "query" {
					in = "header"
				}
				return &Auth{Type: "apikey", Key: key, Value: addVar("apiKey"), In: in}
			case typ == "oauth2":
				tokenURL := ""
				if flows, ok := s["flows"].(map[string]any); ok {
					if cc, ok := flows["clientCredentials"].(map[string]any); ok {
						tokenURL, _ = cc["tokenUrl"].(string)
					}
				} else if flow, _ := s["flow"].(string); flow == "application" {
					tokenURL, _ = s["tokenUrl"].(string)
				}
				if tokenURL != "" {
					return &Auth{Type: "oauth2_cc", TokenURL: tokenURL, ClientID: addVar("clientId"), ClientSecret: addVar("clientSecret")}
				}
				im.warn("OAuth 2 without client credentials: set a bearer token yourself")
				return &Auth{Type: "bearer", Token: addVar("bearerToken")}
			}
		}
	}
	return nil
}

// ---- examples from schemas ----

type exampleGen struct {
	schemas map[string]any
	v2      bool
}

func (g *exampleGen) deref(s map[string]any) map[string]any {
	for i := 0; i < 20 && s != nil; i++ {
		ref, ok := s["$ref"].(string)
		if !ok {
			return s
		}
		name := ref[strings.LastIndex(ref, "/")+1:]
		next, _ := g.schemas[name].(map[string]any)
		if next == nil {
			return map[string]any{}
		}
		s = next
	}
	return s
}

func (g *exampleGen) prop(s map[string]any, name string) map[string]any {
	s = g.deref(s)
	props, _ := s["properties"].(map[string]any)
	p, _ := props[name].(map[string]any)
	return p
}

func (g *exampleGen) properties(s map[string]any) []string {
	s = g.deref(s)
	props, _ := s["properties"].(map[string]any)
	names := make([]string, 0, len(props))
	for n := range props {
		names = append(names, n)
	}
	sort.Strings(names)
	return names
}

func (g *exampleGen) example(s map[string]any, depth int) any {
	s = g.deref(s)
	if s == nil || depth > 8 {
		return nil
	}
	for _, k := range []string{"example", "default"} {
		if v, ok := s[k]; ok {
			return v
		}
	}
	if e, ok := s["enum"].([]any); ok && len(e) > 0 {
		return e[0]
	}
	for _, k := range []string{"oneOf", "anyOf"} {
		if list, ok := s[k].([]any); ok && len(list) > 0 {
			if first, ok := list[0].(map[string]any); ok {
				return g.example(first, depth+1)
			}
		}
	}
	if list, ok := s["allOf"].([]any); ok {
		out := map[string]any{}
		for _, x := range list {
			if m, ok := x.(map[string]any); ok {
				if v, ok := g.example(m, depth+1).(map[string]any); ok {
					for k, vv := range v {
						out[k] = vv
					}
				}
			}
		}
		return out
	}
	typ, _ := s["type"].(string)
	if typ == "" {
		if _, ok := s["properties"]; ok {
			typ = "object"
		} else if _, ok := s["items"]; ok {
			typ = "array"
		}
	}
	switch typ {
	case "object":
		out := map[string]any{}
		props, _ := s["properties"].(map[string]any)
		for n, p := range props {
			if pm, ok := p.(map[string]any); ok {
				out[n] = g.example(pm, depth+1)
			}
		}
		return out
	case "array":
		items, _ := s["items"].(map[string]any)
		return []any{g.example(items, depth+1)}
	case "integer":
		return 0
	case "number":
		return 0.0
	case "boolean":
		return true
	case "string":
		switch s["format"] {
		case "date-time":
			return "2024-01-01T00:00:00Z"
		case "date":
			return "2024-01-01"
		case "email":
			return "user@example.com"
		case "uuid":
			return "00000000-0000-0000-0000-000000000000"
		case "uri", "url":
			return "https://example.com"
		}
		return "string"
	}
	return nil
}

func (g *exampleGen) paramValue(p oaParam) string {
	for _, raw := range []json.RawMessage{p.Example, p.Default} {
		if len(raw) > 0 {
			var v any
			if json.Unmarshal(raw, &v) == nil {
				return valueText(v)
			}
		}
	}
	if p.Schema != nil {
		s := g.deref(p.Schema)
		for _, k := range []string{"example", "default"} {
			if v, ok := s[k]; ok {
				return valueText(v)
			}
		}
		if e, ok := s["enum"].([]any); ok && len(e) > 0 {
			return valueText(e[0])
		}
	}
	return ""
}
