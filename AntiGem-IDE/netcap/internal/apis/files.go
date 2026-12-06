package apis

import (
	"bytes"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"unicode"
)

// ---- JSON objects that keep their key order (files edited by people, agents and git stay readable) ----

type object struct {
	keys []string
	vals map[string]json.RawMessage
}

func newObject() *object { return &object{vals: map[string]json.RawMessage{}} }

// parseObject reads a JSON object ("" or null = an empty one).
func parseObject(data []byte) (*object, error) {
	o := newObject()
	data = bytes.TrimSpace(data)
	if len(data) == 0 || string(data) == "null" {
		return o, nil
	}
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	tok, err := dec.Token()
	if err != nil {
		return nil, err
	}
	if d, ok := tok.(json.Delim); !ok || d != '{' {
		return nil, errors.New("not a JSON object")
	}
	for dec.More() {
		tok, err := dec.Token()
		if err != nil {
			return nil, err
		}
		k, ok := tok.(string)
		if !ok {
			return nil, errors.New("bad JSON object key")
		}
		var raw json.RawMessage
		if err := dec.Decode(&raw); err != nil {
			return nil, err
		}
		o.setRaw(k, raw)
	}
	if _, err := dec.Token(); err != nil {
		return nil, err
	}
	return o, nil
}

func (o *object) has(k string) bool { _, ok := o.vals[k]; return ok }

func (o *object) raw(k string) json.RawMessage { return o.vals[k] }

func (o *object) str(k string) string {
	var s string
	if json.Unmarshal(o.vals[k], &s) == nil {
		return s
	}
	return ""
}

func (o *object) setRaw(k string, v json.RawMessage) {
	if _, ok := o.vals[k]; !ok {
		o.keys = append(o.keys, k)
	}
	o.vals[k] = append(json.RawMessage(nil), v...)
}

func (o *object) set(k string, v any) {
	b, err := json.Marshal(v)
	if err != nil {
		b = []byte("null")
	}
	o.setRaw(k, b)
}

func (o *object) del(k string) {
	if _, ok := o.vals[k]; !ok {
		return
	}
	delete(o.vals, k)
	for i, x := range o.keys {
		if x == k {
			o.keys = append(o.keys[:i], o.keys[i+1:]...)
			break
		}
	}
}

// merge: o's keys replaced by (or added from) p's.
func (o *object) merge(p *object) {
	for _, k := range p.keys {
		o.setRaw(k, p.vals[k])
	}
}

func (o *object) compact() []byte {
	var b bytes.Buffer
	b.WriteByte('{')
	for i, k := range o.keys {
		if i > 0 {
			b.WriteByte(',')
		}
		kb, _ := json.Marshal(k)
		b.Write(kb)
		b.WriteByte(':')
		b.Write(o.vals[k])
	}
	b.WriteByte('}')
	var out bytes.Buffer // values read from indented files keep their spaces: drop them
	if json.Compact(&out, b.Bytes()) == nil {
		return out.Bytes()
	}
	return b.Bytes()
}

func (o *object) pretty() []byte {
	var b bytes.Buffer
	if err := json.Indent(&b, o.compact(), "", "  "); err != nil {
		return o.compact()
	}
	b.WriteByte('\n')
	return b.Bytes()
}

// decode reads the object into a struct (strictness is up to v's UnmarshalJSON).
func (o *object) decode(v any) error { return json.Unmarshal(o.compact(), v) }

// ---- files ----

// writeAtomic writes a file through a temporary file and a rename, so readers never see half a file.
func writeAtomic(path string, data []byte) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	var rnd [4]byte
	_, _ = rand.Read(rnd[:])
	tmp := path + ".tmp-" + hex.EncodeToString(rnd[:])
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		os.Remove(tmp)
		return err
	}
	if err := os.Rename(tmp, path); err != nil {
		os.Remove(tmp)
		return err
	}
	return nil
}

func writeJSON(path string, v any) error {
	b, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	return writeAtomic(path, append(b, '\n'))
}

func readObject(path string) (*object, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	o, err := parseObject(b)
	if err != nil {
		return nil, fmt.Errorf("%s: %v", filepath.Base(path), err)
	}
	return o, nil
}

// patchFile changes a JSON object file in place (missing file = an empty object), keeping the other keys.
func patchFile(path string, fn func(o *object) error) error {
	o, err := readObject(path)
	if errors.Is(err, os.ErrNotExist) {
		o, err = newObject(), nil
	}
	if err != nil {
		return err
	}
	if err := fn(o); err != nil {
		return err
	}
	return writeAtomic(path, o.pretty())
}

func exists(path string) bool { _, err := os.Stat(path); return err == nil }

func isDir(path string) bool { st, err := os.Stat(path); return err == nil && st.IsDir() }

func copyDir(src, dst string) error {
	return filepath.Walk(src, func(p string, info os.FileInfo, err error) error {
		if err != nil {
			return err
		}
		rel, _ := filepath.Rel(src, p)
		target := filepath.Join(dst, rel)
		if info.IsDir() {
			return os.MkdirAll(target, 0o700)
		}
		if !info.Mode().IsRegular() || strings.Contains(info.Name(), ".tmp-") {
			return nil
		}
		in, err := os.Open(p)
		if err != nil {
			return err
		}
		defer in.Close()
		out, err := os.OpenFile(target, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
		if err != nil {
			return err
		}
		_, err = io.Copy(out, in)
		if cerr := out.Close(); err == nil {
			err = cerr
		}
		return err
	})
}

// ---- names ----

// slug makes a file name from a display name: lower case letters and digits (any script), dashes between words.
func slug(name, fallback string) string {
	var b strings.Builder
	dash := false
	for _, r := range strings.ToLower(name) {
		if unicode.IsLetter(r) || unicode.IsDigit(r) {
			b.WriteRune(r)
			dash = false
		} else if b.Len() > 0 && !dash {
			b.WriteByte('-')
			dash = true
		}
	}
	s := strings.Trim(b.String(), "-")
	if r := []rune(s); len(r) > 60 {
		s = strings.Trim(string(r[:60]), "-")
	}
	if s == "" {
		s = fallback
	}
	return s
}

// unique returns base+suffix, or base-2+suffix, base-3+suffix … whichever doesn't exist in dir yet (keep = a name
// that may be reused: the item's own).
func unique(dir, base, suffix, keep string) string {
	for i := 1; ; i++ {
		name := base + suffix
		if i > 1 {
			name = fmt.Sprintf("%s-%d%s", base, i, suffix)
		}
		if name == keep || !exists(filepath.Join(dir, name)) {
			return name
		}
	}
}

func hidden(name string) bool { return strings.HasPrefix(name, ".") || strings.Contains(name, ".tmp-") }
