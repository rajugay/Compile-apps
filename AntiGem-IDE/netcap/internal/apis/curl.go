package apis

import (
	"errors"
	"fmt"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"unicode/utf8"
)

// shellWords splits a shell command line: '…', "…", $'…', backslashes and line continuations.
func shellWords(s string) ([]string, error) {
	s = strings.ReplaceAll(s, "\r\n", "\n")
	var words []string
	var cur strings.Builder
	in := false
	flush := func() {
		if in {
			words = append(words, cur.String())
			cur.Reset()
			in = false
		}
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch {
		case c == '\\':
			if i+1 < len(s) && s[i+1] == '\n' {
				i++
				continue
			}
			if i+1 < len(s) {
				cur.WriteByte(s[i+1])
				i++
				in = true
			}
		case c == '\'':
			j := strings.IndexByte(s[i+1:], '\'')
			if j < 0 {
				return nil, errors.New("a ' quote is not closed")
			}
			cur.WriteString(s[i+1 : i+1+j])
			i += j + 1
			in = true
		case c == '$' && i+1 < len(s) && s[i+1] == '\'':
			i += 2
			for ; i < len(s) && s[i] != '\''; i++ {
				if s[i] != '\\' || i+1 >= len(s) {
					cur.WriteByte(s[i])
					continue
				}
				i++
				switch e := s[i]; e {
				case 'n':
					cur.WriteByte('\n')
				case 't':
					cur.WriteByte('\t')
				case 'r':
					cur.WriteByte('\r')
				case '0':
					cur.WriteByte(0)
				case 'x':
					if i+2 < len(s) {
						if n, err := strconv.ParseUint(s[i+1:i+3], 16, 8); err == nil {
							cur.WriteByte(byte(n))
							i += 2
							continue
						}
					}
					cur.WriteByte('x')
				case 'u', 'U':
					w := 4
					if e == 'U' {
						w = 8
					}
					if i+w < len(s) {
						if n, err := strconv.ParseUint(s[i+1:i+1+w], 16, 32); err == nil && utf8.ValidRune(rune(n)) {
							cur.WriteRune(rune(n))
							i += w
							continue
						}
					}
					cur.WriteByte(e)
				default:
					cur.WriteByte(e)
				}
			}
			in = true
		case c == '"':
			i++
			for ; i < len(s) && s[i] != '"'; i++ {
				if s[i] == '\\' && i+1 < len(s) && strings.IndexByte("\"\\$`\n", s[i+1]) >= 0 {
					i++
					if s[i] == '\n' {
						continue
					}
				}
				cur.WriteByte(s[i])
			}
			if i >= len(s) {
				return nil, errors.New(`a " quote is not closed`)
			}
			in = true
		case c == ' ' || c == '\t' || c == '\n':
			flush()
		default:
			cur.WriteByte(c)
			in = true
		}
	}
	flush()
	return words, nil
}

var curlArgFlags = map[string]bool{
	"-X": true, "--request": true, "-H": true, "--header": true, "-d": true, "--data": true, "--data-raw": true, "--data-ascii": true,
	"--data-binary": true, "--data-urlencode": true, "-F": true, "--form": true, "--form-string": true, "-u": true, "--user": true,
	"-A": true, "--user-agent": true, "-b": true, "--cookie": true, "-e": true, "--referer": true, "--url": true, "-o": true,
	"--output": true, "-m": true, "--max-time": true, "--connect-timeout": true, "-x": true, "--proxy": true, "-w": true,
	"--write-out": true, "--retry": true, "--cacert": true, "--cert": true, "--key": true, "-c": true, "--cookie-jar": true,
	"-T": true, "--upload-file": true, "--json": true, "-r": true, "--range": true, "-U": true, "--proxy-user": true,
	"--resolve": true, "--interface": true, "-E": true, "--limit-rate": true, "--max-redirs": true, "-K": true, "--config": true,
	"--oauth2-bearer": true, "--aws-sigv4": true, "--retry-delay": true, "--retry-max-time": true, "-Y": true, "-y": true,
	"--capath": true, "--ciphers": true, "--connect-to": true, "--dns-servers": true, "--noproxy": true, "--proto": true,
	"--proto-redir": true, "--stderr": true, "--trace": true, "--trace-ascii": true, "-D": true, "--dump-header": true,
	"-Q": true, "--quote": true, "--keepalive-time": true, "--expect100-timeout": true, "--happy-eyeballs-timeout-ms": true,
}

var formPairRe = regexp.MustCompile(`^[^=&]+=[^&]*(&[^=&]+=[^&]*)*$`)

// parseCurl turns a curl command into a request (common flags; the rest is ignored with a warning).
func parseCurl(cmd string, im *importer) (*Request, error) {
	words, err := shellWords(strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(cmd), "$ ")))
	if err != nil {
		return nil, fmt.Errorf("cURL: %v", err)
	}
	if len(words) == 0 || words[0] != "curl" {
		return nil, errors.New("cURL: the command must start with curl")
	}
	r := &Request{Headers: []KV{}}
	var data []string
	dataFile := ""
	var form []KV
	method, rawURL := "", ""
	get, head, insecure, compressed, jsonFlag := false, false, false, false, false
	upload := ""
	timeoutMs := 0
	for i := 1; i < len(words); i++ {
		w := words[i]
		flag, val, hasVal := w, "", false
		if strings.HasPrefix(w, "--") {
			if k, v, ok := strings.Cut(w, "="); ok && curlArgFlags[k] {
				flag, val, hasVal = k, v, true
			}
		} else if strings.HasPrefix(w, "-") && len(w) > 2 && w != "-" {
			if curlArgFlags[w[:2]] { // -XPOST, -H'…'
				flag, val, hasVal = w[:2], w[2:], true
			} else { // -sSL: several flags without values
				for _, c := range w[1:] {
					switch c {
					case 'G':
						get = true
					case 'I':
						head = true
					case 'k':
						insecure = true
					}
				}
				continue
			}
		}
		if !strings.HasPrefix(flag, "-") || flag == "-" {
			if rawURL == "" {
				rawURL = w
			}
			continue
		}
		if curlArgFlags[flag] && !hasVal {
			if i+1 >= len(words) {
				return nil, fmt.Errorf("cURL: %s needs a value", flag)
			}
			i++
			val = words[i]
		}
		switch flag {
		case "-X", "--request":
			method = strings.ToUpper(val)
		case "-H", "--header":
			if k, v, ok := strings.Cut(val, ":"); ok {
				r.Headers = append(r.Headers, KV{Key: strings.TrimSpace(k), Value: strings.TrimSpace(v), On: true})
			} else if strings.HasSuffix(val, ";") {
				r.Headers = append(r.Headers, KV{Key: strings.TrimSuffix(val, ";"), On: true})
			}
		case "-d", "--data", "--data-ascii", "--data-binary":
			if strings.HasPrefix(val, "@") {
				dataFile = strings.TrimPrefix(val, "@")
			} else {
				data = append(data, val)
			}
		case "--data-raw":
			data = append(data, val)
		case "--json":
			jsonFlag = true
			data = append(data, val)
		case "--data-urlencode":
			if name, v, ok := strings.Cut(val, "="); ok {
				if name == "" {
					data = append(data, url.QueryEscape(v))
				} else {
					data = append(data, name+"="+url.QueryEscape(v))
				}
			} else if strings.Contains(val, "@") {
				im.warn("cURL: --data-urlencode with a file was left out")
			} else {
				data = append(data, url.QueryEscape(val))
			}
		case "-F", "--form", "--form-string":
			name, v, _ := strings.Cut(val, "=")
			kv := KV{Key: name, Value: v, On: true, Type: "text"}
			if flag != "--form-string" && strings.HasPrefix(v, "@") {
				file := strings.TrimPrefix(v, "@")
				if i := strings.Index(file, ";"); i >= 0 {
					file = file[:i]
				}
				kv.Type, kv.Value, kv.File = "file", "", strings.Trim(file, `"`)
			} else if flag != "--form-string" && strings.HasPrefix(v, "<") {
				im.warn("cURL: form field %s reads its text from a file: put the text in", name)
			}
			form = append(form, kv)
		case "-u", "--user":
			user, pass, _ := strings.Cut(val, ":")
			r.Auth = &Auth{Type: "basic", Username: user, Password: pass}
		case "--oauth2-bearer":
			r.Auth = &Auth{Type: "bearer", Token: val}
		case "-A", "--user-agent":
			r.Headers = append(r.Headers, KV{Key: "User-Agent", Value: val, On: true})
		case "-e", "--referer":
			r.Headers = append(r.Headers, KV{Key: "Referer", Value: val, On: true})
		case "-b", "--cookie":
			if strings.Contains(val, "=") {
				r.Headers = append(r.Headers, KV{Key: "Cookie", Value: val, On: true})
			} else {
				im.warn("cURL: the cookie file %s was left out", val)
			}
		case "--url":
			rawURL = val
		case "-G", "--get":
			get = true
		case "-I", "--head":
			head = true
		case "-k", "--insecure":
			insecure = true
		case "--compressed":
			compressed = true
		case "-m", "--max-time":
			if f, err := strconv.ParseFloat(val, 64); err == nil && f > 0 {
				timeoutMs = int(f * 1000)
			}
		case "-T", "--upload-file":
			upload = val
		case "-L", "--location", "-s", "--silent", "-S", "--show-error", "-v", "--verbose", "-i", "--include", "-f", "--fail",
			"--http1.1", "--http2", "--http2-prior-knowledge", "-g", "--globoff", "-N", "--no-buffer", "-#", "--progress-bar":
		default:
			im.warn("cURL: %s was left out", flag)
		}
	}
	if rawURL == "" {
		return nil, errors.New("cURL: no URL")
	}
	if jsonFlag {
		if headerValue(r.Headers, "Content-Type") == "" {
			r.Headers = append(r.Headers, KV{Key: "Content-Type", Value: "application/json", On: true})
		}
		if headerValue(r.Headers, "Accept") == "" {
			r.Headers = append(r.Headers, KV{Key: "Accept", Value: "application/json", On: true})
		}
	}
	if compressed && headerValue(r.Headers, "Accept-Encoding") == "" {
		r.Headers = append(r.Headers, KV{Key: "Accept-Encoding", Value: "gzip, deflate, br", On: true})
	}
	r.URL, r.Params = splitURL(rawURL)
	body := strings.Join(data, "&")
	switch {
	case get && (len(data) > 0):
		r.Params = append(r.Params, parseQuery(body)...)
		r.Body = &Body{Mode: "none"}
	case len(form) > 0:
		r.Body = &Body{Mode: "multipart", Form: form}
		r.Headers = withoutHeader(r.Headers, "Content-Type")
	case dataFile != "" && len(data) == 0:
		r.Body = &Body{Mode: "file", File: dataFile}
	case upload != "":
		r.Body = &Body{Mode: "file", File: upload}
	case len(data) > 0:
		ct := strings.ToLower(headerValue(r.Headers, "Content-Type"))
		switch {
		case strings.Contains(ct, "json") || (ct == "" && looksJSON(body)):
			r.Body = &Body{Mode: "json", Raw: body}
		case (ct == "" || strings.Contains(ct, "x-www-form-urlencoded")) && formPairRe.MatchString(body):
			r.Body = &Body{Mode: "urlencoded", Form: []KV{}}
			for _, kv := range parseQuery(body) {
				k, err1 := url.QueryUnescape(kv.Key)
				v, err2 := url.QueryUnescape(kv.Value)
				if err1 != nil || err2 != nil {
					k, v = kv.Key, kv.Value
				}
				r.Body.Form = append(r.Body.Form, KV{Key: k, Value: v, On: true})
			}
			r.Headers = withoutHeader(r.Headers, "Content-Type")
		default:
			if ct == "" {
				ct = "application/x-www-form-urlencoded"
			}
			r.Body = &Body{Mode: "raw", Raw: body, ContentType: ct}
		}
		if dataFile != "" {
			im.warn("cURL: both text data and @%s were given: only the text was kept", dataFile)
		}
	default:
		r.Body = &Body{Mode: "none"}
	}
	switch {
	case method != "":
		r.Method = method
	case head:
		r.Method = "HEAD"
	case upload != "":
		r.Method = "PUT"
	case (len(data) > 0 || dataFile != "" || len(form) > 0) && !get:
		r.Method = "POST"
	default:
		r.Method = "GET"
	}
	if insecure || timeoutMs > 0 {
		r.Settings = &Settings{TimeoutMs: timeoutMs}
		if insecure {
			f := false
			r.Settings.VerifyTLS = &f
		}
	}
	return r, nil
}
