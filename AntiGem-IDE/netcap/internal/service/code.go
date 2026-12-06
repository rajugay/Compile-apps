package service

import (
	"bytes"
	"errors"
	"fmt"
	"io"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"unicode"
	"unicode/utf8"

	"antigem/netcap/internal/flow"
)

// Code export for the GUI: a flow's request exactly as the app sent it (secrets shown: the GUI is the user), as a
// curl command or a Python script. The body is inline when it is short UTF-8 text, else the exact bytes go to a file
// the code reads. The MCP's curl export (export.go curl(), secrets hidden) stays as it is.

// UICode is GET /v1/ui/code.
type UICode struct {
	Lang     string `json:"lang"`
	Code     string `json:"code"`
	BodyFile string `json:"body_file"`
}

// DefaultInlineMax is how big an inline body may be by default.
const DefaultInlineMax = 256 << 10

// exactRequest is a stored request ready to be written as code.
type exactRequest struct {
	method    string
	url       string
	http2     bool
	headers   flow.Headers // pseudo headers, Content-Length and a Host equal to the URL's host left out
	hasBody   bool
	inline    bool   // text body inline
	text      string // inline body
	bodyFile  string // or the exact bytes in this file
	size      int64  // body bytes on the wire
	truncated bool   // only the first part of the body was stored
	stored    int64
}

// UICode writes a flow's request as code (lang curl or python). inlineMax < 0 = the default.
func (s *Service) UICode(session, id, lang string, inlineMax int) (*UICode, error) {
	switch lang {
	case "", "curl":
		lang = "curl"
	case "python":
	default:
		return nil, errors.New("lang is curl or python")
	}
	if inlineMax < 0 {
		inlineMax = DefaultInlineMax
	}
	sess, f, err := s.uiFlowOf(session, id)
	if err != nil {
		return nil, err
	}
	r, err := s.exactRequest(sess, f, int64(inlineMax))
	if err != nil {
		return nil, err
	}
	out := &UICode{Lang: lang, BodyFile: r.bodyFile}
	if lang == "curl" {
		out.Code = curlCode(r, f)
	} else {
		out.Code = pythonCode(r, f)
	}
	return out, nil
}

func (s *Service) exactRequest(sess *Session, f *flow.Flow, inlineMax int64) (*exactRequest, error) {
	if f.Kind != flow.KindHTTP && f.Kind != flow.KindWS && f.Kind != flow.KindGRPC {
		return nil, fmt.Errorf("%s is a %s flow: it has no HTTP request", FID(f.ID), f.Kind)
	}
	r := &exactRequest{method: nonEmpty(f.Method, "GET"), url: f.URL(), http2: f.HTTPVersion == "2"}
	authority := ""
	if u, err := url.Parse(r.url); err == nil {
		authority = u.Host
	}
	for _, kv := range f.ReqHeaders {
		k := kv[0]
		lk := strings.ToLower(k)
		switch {
		case strings.HasPrefix(k, ":"), lk == "content-length":
			continue // the URL carries the host; curl and requests set the length
		case lk == "host" && strings.EqualFold(strings.TrimSpace(kv[1]), authority):
			continue
		}
		r.headers = append(r.headers, kv)
	}
	b := f.Req
	if b.Hash == "" {
		return r, nil
	}
	r.hasBody, r.size, r.truncated, r.stored = true, b.Size, b.Truncated, b.Stored
	if b.Stored <= inlineMax && !b.Truncated {
		data, _, err := sess.Store.Blobs.Read(b.Hash, 0)
		if err != nil {
			return nil, fmt.Errorf("reading the body: %w", err)
		}
		if int64(len(data)) <= inlineMax && utf8.Valid(data) && bytes.IndexByte(data, 0) < 0 && isText(data) {
			r.inline, r.text = true, string(data)
			return r, nil
		}
	}
	p, err := s.requestBodyFile(sess, f)
	if err != nil {
		return nil, err
	}
	r.bodyFile = p
	return r, nil
}

// requestBodyFile writes the request body bytes exactly as sent to <session>/out/ui/f<id>-request-body.bin.
func (s *Service) requestBodyFile(sess *Session, f *flow.Flow) (string, error) {
	dir := filepath.Join(sess.Dir, "out", "ui")
	if abs, err := filepath.Abs(dir); err == nil {
		dir = abs
	}
	p := filepath.Join(dir, FID(f.ID)+"-request-body.bin")
	if st, err := os.Stat(p); err == nil && st.Size() == f.Req.Stored {
		return p, nil
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", err
	}
	return p, copyBlob(sess, f.Req.Hash, p)
}

// copyBlob streams a stored body (as stored, not decoded) into a file.
func copyBlob(sess *Session, hash, path string) error {
	in, err := sess.Store.Blobs.Open(hash)
	if err != nil {
		return fmt.Errorf("reading the body: %w", err)
	}
	defer in.Close()
	tmp := path + ".tmp"
	out, err := os.OpenFile(tmp, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	_, err = io.Copy(out, in)
	if cerr := out.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		os.Remove(tmp)
		return err
	}
	return os.Rename(tmp, path)
}

func wantsCompressed(h flow.Headers) bool {
	for _, kv := range h {
		if strings.EqualFold(kv[0], "accept-encoding") {
			v := strings.ToLower(kv[1])
			if strings.Contains(v, "gzip") || strings.Contains(v, "br") || strings.Contains(v, "deflate") {
				return true
			}
		}
	}
	return false
}

func truncNote(r *exactRequest, comment string) string {
	if !r.truncated {
		return ""
	}
	return fmt.Sprintf("%s only the first %s of the %s body were stored: the file holds that part\n", comment, Size(r.stored), Size(r.size))
}

// ---- curl ----

func curlCode(r *exactRequest, f *flow.Flow) string {
	var b strings.Builder
	b.WriteString(truncNote(r, "#"))
	b.WriteString("curl")
	if strings.ContainsAny(r.url, "[]{}") {
		b.WriteString(" -g") // no URL globbing: [ ] { } are part of the URL
	}
	if r.http2 {
		if f.Scheme == "http" {
			b.WriteString(" --http2-prior-knowledge")
		} else {
			b.WriteString(" --http2")
		}
	}
	switch {
	case r.method == "HEAD" && !r.hasBody:
		b.WriteString(" -I") // -X HEAD would wait for a body
	case r.method != "GET" || r.hasBody:
		b.WriteString(" -X " + shellQuoteIf(r.method))
	}
	b.WriteString(" " + shellQuote(r.url))
	for _, kv := range r.headers {
		if kv[1] == "" {
			b.WriteString(" \\\n  -H " + shellQuote(kv[0]+";")) // "name;" sends an empty header ("name:" would remove it)
		} else {
			b.WriteString(" \\\n  -H " + shellQuote(kv[0]+": "+kv[1]))
		}
	}
	// curl adds these by itself: send none when the app sent none (with a body: its form Content-Type, and
	// Expect: 100-continue for bigger bodies)
	defaults := []string{"User-Agent", "Accept"}
	if r.hasBody {
		defaults = append(defaults, "Content-Type")
		if r.size > 1024 {
			defaults = append(defaults, "Expect")
		}
	}
	for _, name := range defaults {
		if !r.headers.Has(name) {
			b.WriteString(" \\\n  -H " + shellQuote(name+":"))
		}
	}
	if wantsCompressed(r.headers) {
		b.WriteString(" \\\n  --compressed")
	}
	switch {
	case r.inline:
		b.WriteString(" \\\n  --data-raw " + shellQuote(r.text))
	case r.bodyFile != "":
		b.WriteString(" \\\n  --data-binary @" + shellQuote(r.bodyFile))
	}
	b.WriteString("\n")
	return b.String()
}

// shellQuoteIf quotes s only when it holds characters the shell would read.
func shellQuoteIf(s string) string {
	for _, c := range s {
		if !(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '_') {
			return shellQuote(s)
		}
	}
	return s
}

// ---- Python (requests) ----

func pythonCode(r *exactRequest, f *flow.Flow) string {
	var b strings.Builder
	b.WriteString("import requests\n\n")
	if r.http2 {
		b.WriteString("# The app sent this over HTTP/2; requests speaks HTTP/1.1 (httpx with http2=True can send HTTP/2).\n")
	}
	b.WriteString(truncNote(r, "#"))
	b.WriteString("url = " + pyStr(r.url) + "\n")
	// one entry per name (dict keys): repeated headers joined, cookies with "; "
	type entry struct{ name, value string }
	var order []string
	vals := map[string]*entry{}
	for _, kv := range r.headers {
		lk := strings.ToLower(kv[0])
		if e, ok := vals[lk]; ok {
			sep := ", "
			if lk == "cookie" {
				sep = "; "
			}
			e.value += sep + kv[1]
			continue
		}
		vals[lk] = &entry{kv[0], kv[1]}
		order = append(order, lk)
	}
	b.WriteString("headers = {\n")
	for _, lk := range order {
		e := vals[lk]
		b.WriteString("    " + pyStr(e.name) + ": " + pyStr(e.value) + ",\n")
	}
	var missing []string
	for _, name := range []string{"User-Agent", "Accept", "Accept-Encoding"} {
		if _, ok := vals[strings.ToLower(name)]; !ok {
			missing = append(missing, name)
		}
	}
	if len(missing) > 0 {
		b.WriteString("    # None: don't send requests' own default (the app sent none)\n")
		for _, name := range missing {
			b.WriteString("    " + pyStr(name) + ": None,\n")
		}
	}
	b.WriteString("}\n")
	switch {
	case r.inline:
		b.WriteString("data = " + pyStr(r.text) + ".encode(\"utf-8\")\n")
	case r.bodyFile != "":
		b.WriteString("data = open(" + pyStr(r.bodyFile) + ", \"rb\").read()\n")
	default:
		b.WriteString("data = None\n")
	}
	b.WriteString("\nr = requests.request(" + pyStr(r.method) + ", url, headers=headers, data=data, allow_redirects=False)\n")
	b.WriteString("print(r.status_code)\n")
	b.WriteString("print(r.text[:2000])\n")
	return b.String()
}

// pyStr is a Python string literal of s: backslash, quote, \n \r \t escaped, other control and non-printable
// characters as \x / \u / \U (an invalid UTF-8 byte becomes \ufffd).
func pyStr(s string) string {
	var b strings.Builder
	b.WriteByte('"')
	for i := 0; i < len(s); {
		r, size := utf8.DecodeRuneInString(s[i:])
		i += size
		switch {
		case r == '\\':
			b.WriteString(`\\`)
		case r == '"':
			b.WriteString(`\"`)
		case r == '\n':
			b.WriteString(`\n`)
		case r == '\r':
			b.WriteString(`\r`)
		case r == '\t':
			b.WriteString(`\t`)
		case r == utf8.RuneError && size == 1:
			b.WriteString(`\ufffd`)
		case r < 0x20 || r == 0x7f:
			fmt.Fprintf(&b, `\x%02x`, r)
		case r < 0x80:
			b.WriteRune(r)
		case !unicode.IsPrint(r):
			if r <= 0xffff {
				fmt.Fprintf(&b, `\u%04x`, r)
			} else {
				fmt.Fprintf(&b, `\U%08x`, r)
			}
		default:
			b.WriteRune(r)
		}
	}
	b.WriteByte('"')
	return b.String()
}
