package apis

import (
	"bytes"
	"encoding/json"
	"regexp"
	"strings"

	"antigem/netcap/internal/redact"
)

// What agents see of the files when the user has not allowed secrets (network_mcp's api_* tools): auth credentials,
// sensitive headers, variables marked secret (or named like a secret), secret-looking query/form fields and JSON body
// fields become "[hidden #abcd]" (the same fingerprint as net_*). Values that are only {{variables}} stay. Hidden
// maps each placeholder to its value, so Unmask can put the values back when an agent saves the item again.

// Hidden maps placeholders to the values they hide.
type Hidden map[string]string

func (h Hidden) hide(v string) string {
	if v == "" || strings.Contains(v, "{{") {
		return v
	}
	p := redact.Hide(v)
	if _, ok := h[p]; !ok {
		h[p] = v
	}
	return p
}

func (h Hidden) header(k, v string) string {
	switch strings.ToLower(strings.TrimSpace(k)) {
	case "authorization", "proxy-authorization":
		if scheme, cred, ok := strings.Cut(v, " "); ok && !strings.Contains(scheme, "{{") {
			return scheme + " " + h.hide(cred)
		}
		return h.hide(v)
	case "cookie", "set-cookie":
		return h.hide(v)
	}
	if redact.SensitiveHeader(k) {
		return h.hide(v)
	}
	return v
}

func sensitiveVar(key, value string) bool {
	v := strings.ToLower(strings.TrimSpace(value))
	if strings.HasPrefix(v, "http://") || strings.HasPrefix(v, "https://") {
		return false
	}
	return redact.SensitiveKey(key)
}

// MaskVars hides the values of secret (or secret-named) variables.
func MaskVars(vars []Var, h Hidden) []Var {
	out := make([]Var, 0, len(vars))
	for _, v := range vars {
		if v.Secret || sensitiveVar(v.Key, v.Value) {
			v.Value = h.hide(v.Value)
		}
		out = append(out, v)
	}
	return out
}

var jsonFieldRe = regexp.MustCompile(`("((?:[^"\\]|\\.)+)"\s*:\s*")((?:[^"\\]|\\.)*)(")`)

var formFieldRe = regexp.MustCompile(`(^|[&?\s])([A-Za-z0-9_.\-]+)=([^&\s#]*)`)

// formText hides secret-named fields (token=…) of a query or form text.
func (h Hidden) formText(s string) string {
	return formFieldRe.ReplaceAllStringFunc(s, func(m string) string {
		g := formFieldRe.FindStringSubmatch(m)
		if !redact.SensitiveKey(g[2]) {
			return m
		}
		return g[1] + g[2] + "=" + h.hide(g[3])
	})
}

// MaskURL hides secret-named query values of a URL ({{variables}} stay) and tokens that look like secrets.
func MaskURL(u string) string {
	base, q, ok := strings.Cut(u, "?")
	base = redact.Text(base)
	if !ok {
		return base
	}
	h := Hidden{}
	parts := strings.Split(q, "&")
	for i, p := range parts {
		k, v, _ := strings.Cut(p, "=")
		switch {
		case strings.Contains(v, "{{"):
		case redact.SensitiveKey(k):
			parts[i] = k + "=" + h.hide(v)
		default:
			parts[i] = k + "=" + redact.Text(v)
		}
		if !strings.Contains(p, "=") {
			parts[i] = p
		}
	}
	return base + "?" + strings.Join(parts, "&")
}

// rawText hides secret-named JSON fields ("password": "…") and form fields (token=…) in a body's text.
func (h Hidden) rawText(s string) string {
	s = jsonFieldRe.ReplaceAllStringFunc(s, func(m string) string {
		g := jsonFieldRe.FindStringSubmatch(m)
		if !redact.SensitiveKey(g[2]) {
			return m
		}
		return g[1] + h.hide(g[3]) + g[4]
	})
	if !strings.Contains(s, "{") {
		s = h.formText(s)
	}
	return s
}

func asMap(v any) map[string]any { m, _ := v.(map[string]any); return m }

func (h Hidden) rows(v any, header bool) {
	list, _ := v.([]any)
	for _, x := range list {
		row := asMap(x)
		if row == nil {
			continue
		}
		k, _ := row["key"].(string)
		val, ok := row["value"].(string)
		if !ok {
			continue
		}
		if header {
			row["value"] = h.header(k, val)
		} else if redact.SensitiveKey(k) {
			row["value"] = h.hide(val)
		}
	}
}

func (h Hidden) auth(v any) {
	a := asMap(v)
	for _, k := range []string{"token", "password", "value", "client_secret"} {
		if s, ok := a[k].(string); ok {
			a[k] = h.hide(s)
		}
	}
}

func (h Hidden) varList(v any) {
	list, _ := v.([]any)
	for _, x := range list {
		row := asMap(x)
		if row == nil {
			continue
		}
		k, _ := row["key"].(string)
		val, ok := row["value"].(string)
		secret, _ := row["secret"].(bool)
		if ok && (secret || sensitiveVar(k, val)) {
			row["value"] = h.hide(val)
		}
	}
}

func decodeAny(raw json.RawMessage) (any, bool) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var v any
	if dec.Decode(&v) != nil {
		return nil, false
	}
	return v, true
}

// MaskItem returns an item's file (a request, folder or collection) with its secrets hidden, as indented JSON.
func MaskItem(data []byte, h Hidden) []byte {
	o, err := parseObject(data)
	if err != nil {
		return data
	}
	edit := func(key string, fn func(v any)) {
		if !o.has(key) {
			return
		}
		v, ok := decodeAny(o.raw(key))
		if !ok {
			return
		}
		fn(v)
		o.set(key, v)
	}
	if u := o.str("url"); u != "" {
		if _, q, ok := strings.Cut(u, "?"); ok && q != "" {
			o.set("url", h.formText(u))
		}
	}
	edit("auth", h.auth)
	edit("headers", func(v any) { h.rows(v, true) })
	edit("params", func(v any) { h.rows(v, false) })
	edit("variables", h.varList)
	edit("body", func(v any) {
		b := asMap(v)
		if b == nil {
			return
		}
		if s, ok := b["raw"].(string); ok {
			b["raw"] = h.rawText(s)
		}
		h.rows(b["form"], false)
		if g := asMap(b["graphql"]); g != nil {
			if s, ok := g["variables"].(string); ok {
				g["variables"] = h.rawText(s)
			}
		}
	})
	return o.pretty()
}

// Unmask puts hidden values back into JSON an agent sends (placeholders inside any string value).
func Unmask(data []byte, h Hidden) []byte {
	if len(h) == 0 || !bytes.Contains(data, []byte("[hidden #")) {
		return data
	}
	var out bytes.Buffer
	for i := 0; i < len(data); {
		c := data[i]
		if c != '"' {
			out.WriteByte(c)
			i++
			continue
		}
		j := i + 1
		for j < len(data) && data[j] != '"' {
			if data[j] == '\\' {
				j++
			}
			j++
		}
		if j >= len(data) {
			out.Write(data[i:])
			break
		}
		lit := data[i : j+1]
		i = j + 1
		var s string
		if !bytes.Contains(lit, []byte("[hidden #")) || json.Unmarshal(lit, &s) != nil {
			out.Write(lit)
			continue
		}
		for p, v := range h {
			s = strings.ReplaceAll(s, p, v)
		}
		var b bytes.Buffer
		enc := json.NewEncoder(&b)
		enc.SetEscapeHTML(false)
		_ = enc.Encode(s)
		out.Write(bytes.TrimSpace(b.Bytes()))
	}
	return out.Bytes()
}
