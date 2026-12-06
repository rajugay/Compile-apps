package apis

import (
	"context"
	"crypto/hmac"
	"crypto/md5"
	"crypto/sha1"
	"crypto/sha256"
	"crypto/sha512"
	_ "embed"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"hash"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/dop251/goja"
)

//go:embed prelude.js
var preludeSrc string

var preludeProg = goja.MustCompile("pm-sandbox.js", preludeSrc, false)

// ScriptLimit is each pre-request or test script's time limit (time spent in pm.sendRequest doesn't count).
var ScriptLimit = 5 * time.Second

const (
	maxConsole     = 1000
	maxConsoleLine = 4000
)

// TestResult is one pm.test.
type TestResult struct {
	Name  string `json:"name"`
	OK    bool   `json:"ok"`
	Error string `json:"error"`
}

type sbVar struct {
	Key   string `json:"key"`
	Value string `json:"value"`
}

type sbInfo struct {
	RequestName    string `json:"requestName"`
	RequestID      string `json:"requestId"`
	Iteration      int    `json:"iteration"`
	IterationCount int    `json:"iterationCount"`
}

type sbInput struct {
	Request json.RawMessage `json:"request"`
	Vars    struct {
		Runtime map[string]any `json:"runtime"`
		Data    map[string]any `json:"data"`
		Env     []sbVar        `json:"environment"`
		Coll    []sbVar        `json:"collection"`
		Globals []sbVar        `json:"globals"`
	} `json:"vars"`
	EnvName string `json:"env_name"`
	Info    sbInfo `json:"info"`
}

// sbState is what the scripts left behind.
type sbState struct {
	Request json.RawMessage `json:"request"`
	Runtime map[string]any  `json:"runtime"`
	Env     []sbVar         `json:"environment"`
	Coll    []sbVar         `json:"collection"`
	Globals []sbVar         `json:"globals"`
	Changes struct {
		Order   [][2]string        `json:"order"`
		Env     map[string]*string `json:"environment"`
		Coll    map[string]*string `json:"collection"`
		Globals map[string]*string `json:"globals"`
	} `json:"changes"`
	Tests []TestResult `json:"tests"`
	Next  struct {
		Set   bool    `json:"set"`
		Value *string `json:"value"`
	} `json:"next"`
}

func onVars(list []Var) []sbVar {
	out := []sbVar{}
	for _, v := range list {
		if v.On {
			out = append(out, sbVar{v.Key, v.Value})
		}
	}
	return out
}

func varsOf(list []sbVar) []Var {
	out := make([]Var, 0, len(list))
	for _, v := range list {
		out = append(out, Var{Key: v.Key, Value: v.Value, On: true})
	}
	return out
}

// sandbox is one send's JavaScript runtime.
type sandbox struct {
	vm      *goja.Runtime
	ctx     context.Context
	console []string
	send    func(spec json.RawMessage) (string, error) // pm.sendRequest
	lim     *limit
	calls   map[string]goja.Callable
}

func newSandbox(ctx context.Context, in *sbInput, send func(json.RawMessage) (string, error)) (*sandbox, error) {
	vm := goja.New()
	vm.SetMaxCallStackSize(500)
	sb := &sandbox{vm: vm, ctx: ctx, send: send, calls: map[string]goja.Callable{}}
	sb.lim = &limit{vm: vm}
	g := vm.NewObject()
	set := func(name string, fn any) { _ = g.Set(name, fn) }
	set("log", func(level, text string) {
		if len(sb.console) >= maxConsole {
			return
		}
		if len(sb.console) == maxConsole-1 {
			sb.console = append(sb.console, "… more console lines were left out")
			return
		}
		line := text
		if level != "log" && level != "debug" {
			line = level + ": " + text
		}
		sb.console = append(sb.console, cutStr(line, maxConsoleLine))
	})
	set("send", func(spec string) string {
		var out string
		var err error
		sb.lim.io(func() { out, err = sb.send(json.RawMessage(spec)) })
		if err != nil {
			b, _ := json.Marshal(map[string]string{"error": err.Error()})
			return string(b)
		}
		return out
	})
	set("uuid", uuid4)
	set("hash", func(alg, hexData string) string {
		h := newHash(alg)
		if h == nil {
			panic(vm.NewTypeError("unknown hash " + alg))
		}
		h.Write(fromHex(vm, hexData))
		return hex.EncodeToString(h.Sum(nil))
	})
	set("hmac", func(alg, hexKey, hexData string) string {
		if newHash(alg) == nil {
			panic(vm.NewTypeError("unknown hash " + alg))
		}
		h := hmac.New(func() hash.Hash { return newHash(alg) }, fromHex(vm, hexKey))
		h.Write(fromHex(vm, hexData))
		return hex.EncodeToString(h.Sum(nil))
	})
	set("utf8ToHex", func(s string) string { return hex.EncodeToString([]byte(s)) })
	set("hexToUtf8", func(h string) string { return string(fromHex(vm, h)) })
	set("hexToB64", func(h string) string { return base64.StdEncoding.EncodeToString(fromHex(vm, h)) })
	set("b64ToHex", func(s string) string { return hex.EncodeToString(b64(vm, s)) })
	set("latin1ToHex", func(s string) string { return hex.EncodeToString(latin1(vm, s)) })
	set("hexToLatin1", func(h string) string { return fromLatin1(fromHex(vm, h)) })
	set("btoa", func(s string) string { return base64.StdEncoding.EncodeToString(latin1(vm, s)) })
	set("atob", func(s string) string { return fromLatin1(b64(vm, s)) })
	_ = vm.Set("__go", g)
	if _, err := vm.RunProgram(preludeProg); err != nil {
		return nil, fmt.Errorf("sandbox: %v", err)
	}
	for _, n := range []string{"__init", "__begin", "__end", "__setSent", "__setResponse", "__state"} {
		fn, ok := goja.AssertFunction(vm.Get(n))
		if !ok {
			return nil, fmt.Errorf("sandbox: %s missing", n)
		}
		sb.calls[n] = fn
	}
	b, _ := json.Marshal(in)
	if _, err := sb.calls["__init"](goja.Undefined(), vm.ToValue(string(b))); err != nil {
		return nil, fmt.Errorf("sandbox: %v", cleanJSErr(err))
	}
	return sb, nil
}

func newHash(alg string) hash.Hash {
	switch strings.ToLower(alg) {
	case "md5":
		return md5.New()
	case "sha1":
		return sha1.New()
	case "sha256":
		return sha256.New()
	case "sha512":
		return sha512.New()
	}
	return nil
}

func fromHex(vm *goja.Runtime, h string) []byte {
	b, err := hex.DecodeString(h)
	if err != nil {
		panic(vm.NewTypeError("bad hex data"))
	}
	return b
}

func b64(vm *goja.Runtime, s string) []byte {
	s = strings.TrimSpace(s)
	for _, enc := range []*base64.Encoding{base64.StdEncoding, base64.RawStdEncoding, base64.URLEncoding, base64.RawURLEncoding} {
		if b, err := enc.DecodeString(s); err == nil {
			return b
		}
	}
	panic(vm.NewTypeError("the string is not base64"))
}

// latin1: btoa takes characters 0–255 as bytes.
func latin1(vm *goja.Runtime, s string) []byte {
	out := make([]byte, 0, len(s))
	for _, r := range s {
		if r > 0xff {
			panic(vm.NewTypeError("the string has characters outside Latin-1 (encode it as UTF-8 first)"))
		}
		out = append(out, byte(r))
	}
	return out
}

func fromLatin1(b []byte) string {
	var sb strings.Builder
	for _, c := range b {
		sb.WriteRune(rune(c))
	}
	return sb.String()
}

func (sb *sandbox) call(name string, args ...any) (goja.Value, error) {
	vals := make([]goja.Value, len(args))
	for i, a := range args {
		vals[i] = sb.vm.ToValue(a)
	}
	return sb.calls[name](goja.Undefined(), vals...)
}

// run runs one script (where = "collection Shop", "request Login" …) with the time limit.
func (sb *sandbox) run(where, event, code string) error {
	if strings.TrimSpace(code) == "" {
		return nil
	}
	if err := sb.ctx.Err(); err != nil {
		return errors.New("stopped")
	}
	prog, err := goja.Compile(where, "(function(){"+code+"\n})()", false)
	if err != nil {
		return errors.New(cleanJSErr(err))
	}
	if _, err := sb.call("__begin", event); err != nil {
		return errors.New(cleanJSErr(err))
	}
	stop := context.AfterFunc(sb.ctx, func() { sb.vm.Interrupt("stopped") })
	defer stop()
	_, err = sb.lim.run(ScriptLimit, func() (goja.Value, error) {
		if _, err := sb.vm.RunProgram(prog); err != nil {
			return nil, err
		}
		return sb.call("__end")
	})
	sb.vm.ClearInterrupt()
	if err != nil && sb.ctx.Err() != nil {
		return errors.New("stopped")
	}
	return err
}

func (sb *sandbox) setSent(p *prepared) {
	body := any(nil)
	if p.bodyMode != "none" && p.bodyMode != "" {
		body = p.bodyText
		if p.bodyMode == "file" {
			body = "(file " + p.file + ")"
		} else if p.bodyMode == "multipart" && p.bodyText == "" {
			body = "(multipart form with files)"
		}
	}
	b, _ := json.Marshal(map[string]any{"method": p.method, "url": p.url, "headers": p.header, "body": body})
	_, _ = sb.call("__setSent", string(b))
}

func (sb *sandbox) setResponse(in *Incoming) {
	b, _ := json.Marshal(map[string]any{"code": in.Status, "status": in.Reason, "headers": in.Header, "responseTime": in.Ms, "responseSize": in.Size})
	_, _ = sb.call("__setResponse", string(b), string(in.Body))
}

func (sb *sandbox) state() (*sbState, error) {
	v, err := sb.call("__state")
	if err != nil {
		return nil, errors.New(cleanJSErr(err))
	}
	var st sbState
	dec := json.NewDecoder(strings.NewReader(v.String()))
	dec.UseNumber()
	if err := dec.Decode(&st); err != nil {
		return nil, fmt.Errorf("script state: %v", err)
	}
	return &st, nil
}

// cleanJSErr turns a goja error into "TypeError: x is not a function at request Login:3:5".
func cleanJSErr(err error) string {
	var ex *goja.Exception
	if errors.As(err, &ex) {
		msg := ""
		if v := ex.Value(); v != nil {
			msg = v.String()
		}
		for _, fr := range ex.Stack() {
			pos := fr.Position()
			if pos.Line == 0 || fr.SrcName() == "" || fr.SrcName() == "<native>" || fr.SrcName() == "pm-sandbox.js" {
				continue
			}
			col := pos.Column
			if pos.Line == 1 && col > len("(function(){") {
				col -= len("(function(){")
			}
			return strings.TrimSpace(msg) + fmt.Sprintf(" at %s:%d:%d", fr.SrcName(), pos.Line, col)
		}
		if msg != "" {
			return strings.TrimSpace(msg)
		}
	}
	var ie *goja.InterruptedError
	if errors.As(err, &ie) {
		return "stopped"
	}
	s := err.Error()
	if i := strings.Index(s, " at <eval>"); i > 0 {
		s = s[:i]
	}
	if !utf8.ValidString(s) {
		s = strings.ToValidUTF8(s, "?")
	}
	return s
}

// ---- time limit ----

type limit struct {
	vm     *goja.Runtime
	mu     sync.Mutex
	t      *time.Timer
	left   time.Duration
	since  time.Time
	gen    int
	paused bool
	done   bool
	fired  bool
	active bool
}

func (l *limit) run(d time.Duration, fn func() (goja.Value, error)) (goja.Value, error) {
	l.mu.Lock()
	l.left, l.done, l.fired, l.paused, l.active = d, false, false, false, true
	l.arm()
	l.mu.Unlock()
	v, err := fn()
	l.mu.Lock()
	l.done, l.active = true, false
	if l.t != nil {
		l.t.Stop()
	}
	fired := l.fired
	l.mu.Unlock()
	if err != nil {
		var ie *goja.InterruptedError
		if errors.As(err, &ie) && fired {
			return nil, fmt.Errorf("took longer than %s and was stopped", d)
		}
		return nil, errors.New(cleanJSErr(err))
	}
	return v, nil
}

func (l *limit) arm() {
	l.gen++
	g := l.gen
	l.since = time.Now()
	l.t = time.AfterFunc(l.left, func() {
		l.mu.Lock()
		defer l.mu.Unlock()
		if g != l.gen || l.paused || l.done {
			return
		}
		l.fired = true
		l.vm.Interrupt("timeout")
	})
}

// io runs blocking work (pm.sendRequest) without counting it.
func (l *limit) io(fn func()) {
	l.mu.Lock()
	if !l.active || l.paused || l.done {
		l.mu.Unlock()
		fn()
		return
	}
	l.t.Stop()
	l.left -= time.Since(l.since)
	l.paused = true
	l.mu.Unlock()
	fn()
	l.mu.Lock()
	defer l.mu.Unlock()
	l.paused = false
	if l.done {
		return
	}
	if l.left <= 0 {
		l.fired = true
		l.vm.Interrupt("timeout")
		return
	}
	l.arm()
}
