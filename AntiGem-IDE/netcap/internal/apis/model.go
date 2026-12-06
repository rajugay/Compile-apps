package apis

import (
	"bytes"
	"encoding/json"
	"strings"
)

// The file formats (docs/network_interceptor/10-apis.md). Reading is lenient (hand-edited files: numbers where
// strings are expected, missing "on" = on); writing goes through the ordered object so unknown keys stay.

// text is a string that also accepts numbers, booleans and null (and objects or arrays as their JSON text).
type text string

func (t *text) UnmarshalJSON(b []byte) error {
	b = bytes.TrimSpace(b)
	switch {
	case len(b) == 0 || string(b) == "null":
		*t = ""
	case b[0] == '"':
		var s string
		if err := json.Unmarshal(b, &s); err != nil {
			return err
		}
		*t = text(s)
	case b[0] == '{':
		var d struct { // Postman descriptions: {"content": "…", "type": "text/markdown"}
			Content *string `json:"content"`
		}
		if json.Unmarshal(b, &d) == nil && d.Content != nil {
			*t = text(*d.Content)
			return nil
		}
		*t = text(b)
	default:
		*t = text(b)
	}
	return nil
}

// Var is a variable of an environment, a collection or the workspace's globals.
type Var struct {
	Key    string `json:"key"`
	Value  string `json:"value"`
	Secret bool   `json:"secret"`
	On     bool   `json:"on"`
}

func (v *Var) UnmarshalJSON(b []byte) error {
	var raw struct {
		Key     text  `json:"key"`
		Value   text  `json:"value"`
		Secret  bool  `json:"secret"`
		On      *bool `json:"on"`
		Enabled *bool `json:"enabled"`
	}
	if err := json.Unmarshal(b, &raw); err != nil {
		return err
	}
	*v = Var{Key: string(raw.Key), Value: string(raw.Value), Secret: raw.Secret, On: true}
	if raw.On != nil {
		v.On = *raw.On
	} else if raw.Enabled != nil {
		v.On = *raw.Enabled
	}
	return nil
}

// KV is one row of params, headers or form fields.
type KV struct {
	Key         string `json:"key"`
	Value       string `json:"value"`
	On          bool   `json:"on"`
	Type        string `json:"type,omitempty"` // multipart: text | file
	File        string `json:"file,omitempty"`
	Description string `json:"description,omitempty"`
}

func (k *KV) UnmarshalJSON(b []byte) error {
	var raw struct {
		Key         text   `json:"key"`
		Value       text   `json:"value"`
		On          *bool  `json:"on"`
		Type        string `json:"type"`
		File        string `json:"file"`
		Description text   `json:"description"`
	}
	if err := json.Unmarshal(b, &raw); err != nil {
		return err
	}
	*k = KV{Key: string(raw.Key), Value: string(raw.Value), On: true, Type: raw.Type, File: raw.File, Description: string(raw.Description)}
	if raw.On != nil {
		k.On = *raw.On
	}
	return nil
}

// GraphQL body: variables are JSON text (the editor's field); an object is read as its JSON.
type GraphQL struct {
	Query     string `json:"query"`
	Variables string `json:"variables"`
}

func (g *GraphQL) UnmarshalJSON(b []byte) error {
	var raw struct {
		Query     text `json:"query"`
		Variables text `json:"variables"`
	}
	if err := json.Unmarshal(b, &raw); err != nil {
		return err
	}
	*g = GraphQL{Query: string(raw.Query), Variables: string(raw.Variables)}
	return nil
}

// Body of a request.
type Body struct {
	Mode        string   `json:"mode"` // none json raw urlencoded multipart file graphql
	Raw         string   `json:"raw,omitempty"`
	ContentType string   `json:"content_type,omitempty"`
	Form        []KV     `json:"form,omitempty"`
	File        string   `json:"file,omitempty"`
	GraphQL     *GraphQL `json:"graphql,omitempty"`
}

// Auth of a request, folder or collection.
type Auth struct {
	Type         string `json:"type"` // inherit none bearer basic apikey oauth2_cc
	Token        string `json:"token,omitempty"`
	Username     string `json:"username,omitempty"`
	Password     string `json:"password,omitempty"`
	Key          string `json:"key,omitempty"`
	Value        string `json:"value,omitempty"`
	In           string `json:"in,omitempty"` // header | query
	TokenURL     string `json:"token_url,omitempty"`
	ClientID     string `json:"client_id,omitempty"`
	ClientSecret string `json:"client_secret,omitempty"`
	Scope        string `json:"scope,omitempty"`
	ClientAuth   string `json:"client_auth,omitempty"` // oauth2_cc: header (Basic, default) | body
}

func (a *Auth) inherits() bool { return a == nil || a.Type == "" || a.Type == "inherit" }

// Scripts: pre-request and test JavaScript.
type Scripts struct {
	Pre  string `json:"pre"`
	Test string `json:"test"`
}

func (s *Scripts) UnmarshalJSON(b []byte) error {
	var raw struct {
		Pre  text `json:"pre"`
		Test text `json:"test"`
	}
	if err := json.Unmarshal(b, &raw); err != nil {
		return err
	}
	*s = Scripts{Pre: string(raw.Pre), Test: string(raw.Test)}
	return nil
}

// Settings of a request.
type Settings struct {
	FollowRedirects *bool `json:"follow_redirects,omitempty"`
	TimeoutMs       int   `json:"timeout_ms,omitempty"`
	VerifyTLS       *bool `json:"verify_tls,omitempty"`
}

// Request is a *.request.json file (or the editor's unsaved state).
type Request struct {
	Name     string    `json:"name"`
	Method   string    `json:"method"`
	URL      string    `json:"url"`
	Params   []KV      `json:"params"`
	Headers  []KV      `json:"headers"`
	Body     *Body     `json:"body,omitempty"`
	Auth     *Auth     `json:"auth,omitempty"`
	Scripts  *Scripts  `json:"scripts,omitempty"`
	Settings *Settings `json:"settings,omitempty"`
	Docs     string    `json:"docs"`
}

func (r *Request) UnmarshalJSON(b []byte) error {
	type plain Request
	var raw struct {
		plain
		Name text `json:"name"`
		URL  text `json:"url"`
		Docs text `json:"docs"`
	}
	if err := json.Unmarshal(b, &raw); err != nil {
		return err
	}
	*r = Request(raw.plain)
	r.Name, r.URL, r.Docs = string(raw.Name), string(raw.URL), string(raw.Docs)
	r.Method = strings.ToUpper(strings.TrimSpace(r.Method))
	if r.Method == "" {
		r.Method = "GET"
	}
	return nil
}

func (r *Request) scripts() Scripts {
	if r.Scripts == nil {
		return Scripts{}
	}
	return *r.Scripts
}

// Container is collection.json or folder.json.
type Container struct {
	Name        string   `json:"name"`
	Description string   `json:"description,omitempty"`
	Auth        *Auth    `json:"auth,omitempty"`
	Variables   []Var    `json:"variables,omitempty"` // collections
	Scripts     *Scripts `json:"scripts,omitempty"`
	Order       []string `json:"order,omitempty"`
}

func (c *Container) UnmarshalJSON(b []byte) error {
	type plain Container
	var raw struct {
		plain
		Name        text `json:"name"`
		Description text `json:"description"`
	}
	if err := json.Unmarshal(b, &raw); err != nil {
		return err
	}
	*c = Container(raw.plain)
	c.Name, c.Description = string(raw.Name), string(raw.Description)
	return nil
}

func (c *Container) scripts() Scripts {
	if c.Scripts == nil {
		return Scripts{}
	}
	return *c.Scripts
}

// WorkspaceFile is workspace.json.
type WorkspaceFile struct {
	Name        string `json:"name"`
	Environment string `json:"environment"`
	Globals     []Var  `json:"globals"`
}

// Environment is environments/<id>.json.
type Environment struct {
	Name   string `json:"name"`
	Values []Var  `json:"values"`
}

func nonNilVars(v []Var) []Var {
	if v == nil {
		return []Var{}
	}
	return v
}
