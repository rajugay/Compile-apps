package apis

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"math/big"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
)

// scopes are the variables a send sees. Order (first wins): runtime (pm.variables) → iteration data → environment
// → collection → workspace globals; then the dynamic {{$…}} values.
type scopes struct {
	Runtime map[string]any
	Data    map[string]any
	Env     []Var
	Coll    []Var
	Globals []Var
}

func lookupVars(list []Var, name string) (string, bool) {
	for i := len(list) - 1; i >= 0; i-- { // the last one wins, like Postman's lists
		if list[i].On && list[i].Key == name {
			return list[i].Value, true
		}
	}
	return "", false
}

func (s *scopes) lookup(name string) (string, bool) {
	if v, ok := s.Runtime[name]; ok {
		return valueText(v), true
	}
	if v, ok := s.Data[name]; ok {
		return valueText(v), true
	}
	for _, l := range [][]Var{s.Env, s.Coll, s.Globals} {
		if v, ok := lookupVars(l, name); ok {
			return v, true
		}
	}
	return "", false
}

// valueText is how a script's or a data file's value goes into {{name}}: strings as they are, the rest as JSON.
func valueText(v any) string {
	switch x := v.(type) {
	case nil:
		return ""
	case string:
		return x
	case float64:
		return strconv.FormatFloat(x, 'f', -1, 64)
	case json.Number:
		return x.String()
	case bool:
		return strconv.FormatBool(x)
	}
	b, err := json.Marshal(v)
	if err != nil {
		return ""
	}
	return string(b)
}

var varRe = regexp.MustCompile(`\{\{\s*([^{}]+?)\s*\}\}`)

// resolve replaces {{name}} (values may hold more variables: up to 10 rounds). Unknown names stay as they are.
func (s *scopes) resolve(text string) string {
	if !strings.Contains(text, "{{") {
		return text
	}
	for round := 0; round < 10; round++ {
		changed := false
		text = varRe.ReplaceAllStringFunc(text, func(m string) string {
			name := strings.TrimSpace(m[2 : len(m)-2])
			if strings.HasPrefix(name, "$") {
				if v, ok := dynamic(name); ok {
					changed = true
					return v
				}
			}
			if v, ok := s.lookup(name); ok {
				if v != m {
					changed = true
				}
				return v
			}
			return m
		})
		if !changed || !strings.Contains(text, "{{") {
			break
		}
	}
	return text
}

// unresolved lists the {{names}} still in text.
func unresolved(text string) []string {
	seen := map[string]bool{}
	var out []string
	for _, m := range varRe.FindAllStringSubmatch(text, -1) {
		if n := m[1]; !seen[n] {
			seen[n] = true
			out = append(out, n)
		}
	}
	sort.Strings(out)
	return out
}

func uuid4() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	b[6] = b[6]&0x0f | 0x40
	b[8] = b[8]&0x3f | 0x80
	h := hex.EncodeToString(b[:])
	return h[0:8] + "-" + h[8:12] + "-" + h[12:16] + "-" + h[16:20] + "-" + h[20:]
}

func randInt(n int64) int64 {
	v, err := rand.Int(rand.Reader, big.NewInt(n))
	if err != nil {
		return 0
	}
	return v.Int64()
}

const alnum = "abcdefghijklmnopqrstuvwxyz0123456789"

// dynamic values like Postman's.
func dynamic(name string) (string, bool) {
	switch name {
	case "$guid", "$randomUUID":
		return uuid4(), true
	case "$timestamp":
		return strconv.FormatInt(time.Now().Unix(), 10), true
	case "$isoTimestamp":
		return time.Now().UTC().Format("2006-01-02T15:04:05.000Z"), true
	case "$randomInt":
		return strconv.FormatInt(randInt(1001), 10), true
	case "$randomAlphaNumeric":
		return string(alnum[randInt(int64(len(alnum)))]), true
	case "$randomBoolean":
		return strconv.FormatBool(randInt(2) == 1), true
	}
	return "", false
}
