// Package netsim simulates network conditions for the captured apps: added latency, a bandwidth limit per
// direction shared by all connections, packet loss (the VPN ingress drops packets from the apps) and offline.
package netsim

import (
	"encoding/json"
	"errors"
	"fmt"
	"math/rand/v2"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"time"
)

// Profile is one set of conditions. 0 kbps = no limit.
type Profile struct {
	Preset    string  `json:"preset"` // off, custom, offline, slow3g, 3g, 4g, lossy
	LatencyMs int     `json:"latency_ms"`
	DownKbps  int     `json:"down_kbps"` // to the apps (kilobits per second)
	UpKbps    int     `json:"up_kbps"`   // from the apps
	LossPct   float64 `json:"loss_pct"`  // packets from the apps dropped (VPN capture only)
}

// Presets are the ready-made profiles.
var Presets = []Profile{
	{Preset: "offline"},
	{Preset: "slow3g", LatencyMs: 2000, DownKbps: 400, UpKbps: 400},
	{Preset: "3g", LatencyMs: 560, DownKbps: 1440, UpKbps: 675},
	{Preset: "4g", LatencyMs: 165, DownKbps: 9000, UpKbps: 1500},
	{Preset: "lossy", LatencyMs: 40, LossPct: 5},
}

// Limits of a custom profile.
const (
	MaxLatencyMs = 10000
	MaxKbps      = 1000000
	MaxLossPct   = 50
)

// Resolve checks a profile and fills a preset's values in.
func Resolve(p Profile) (Profile, error) {
	switch p.Preset {
	case "", "off":
		return Profile{Preset: "off"}, nil
	case "custom":
		if p.LatencyMs < 0 || p.LatencyMs > MaxLatencyMs {
			return p, fmt.Errorf("latency_ms is 0–%d", MaxLatencyMs)
		}
		if p.DownKbps < 0 || p.DownKbps > MaxKbps || p.UpKbps < 0 || p.UpKbps > MaxKbps {
			return p, fmt.Errorf("down_kbps and up_kbps are 0–%d (0 = no limit)", MaxKbps)
		}
		if p.LossPct < 0 || p.LossPct > MaxLossPct {
			return p, fmt.Errorf("loss_pct is 0–%d", MaxLossPct)
		}
		return p, nil
	}
	for _, x := range Presets {
		if x.Preset == p.Preset {
			return x, nil
		}
	}
	return p, errors.New("preset is off, custom, offline, slow3g, 3g, 4g or lossy")
}

// Sim holds the current conditions. A nil *Sim means "no conditions" for every method.
type Sim struct {
	path   string
	saveMu sync.Mutex // one Set at a time
	cur    atomic.Pointer[Profile]
	down   bucket
	up     bucket

	mu    sync.Mutex
	conns map[*Conn]struct{}
}

// New makes a Sim that saves its profile to path ("" = not saved) and loads it from there.
func New(path string) *Sim {
	s := &Sim{path: path, conns: map[*Conn]struct{}{}}
	p := Profile{Preset: "off"}
	if path != "" {
		if b, err := os.ReadFile(path); err == nil {
			var saved Profile
			if json.Unmarshal(b, &saved) == nil {
				if r, err := Resolve(saved); err == nil {
					p = r
				}
			}
		}
	}
	s.apply(p)
	return s
}

// Get returns the current profile.
func (s *Sim) Get() Profile {
	if s == nil {
		return Profile{Preset: "off"}
	}
	return *s.cur.Load()
}

// Set checks, applies and saves a profile; switching to offline closes the open connections.
func (s *Sim) Set(p Profile) (Profile, error) {
	r, err := Resolve(p)
	if err != nil {
		return p, err
	}
	s.saveMu.Lock()
	defer s.saveMu.Unlock()
	s.apply(r)
	if s.path != "" {
		b, _ := json.MarshalIndent(r, "", "  ")
		tmp := s.path + ".tmp"
		if err := os.WriteFile(tmp, b, 0o600); err != nil {
			return r, err
		}
		if err := os.Rename(tmp, s.path); err != nil {
			return r, err
		}
	}
	return r, nil
}

func (s *Sim) apply(p Profile) {
	s.cur.Store(&p)
	s.down.setRate(float64(p.DownKbps) * 125) // kilobits → bytes per second
	s.up.setRate(float64(p.UpKbps) * 125)
	if p.Preset == "offline" {
		s.mu.Lock()
		list := make([]*Conn, 0, len(s.conns))
		for c := range s.conns {
			list = append(list, c)
		}
		s.mu.Unlock()
		for _, c := range list {
			c.Close()
		}
	}
}

// On reports whether any condition is set.
func (s *Sim) On() bool { return s != nil && s.cur.Load().Preset != "off" }

// Offline: new connections are refused, DNS fails, UDP is dropped.
func (s *Sim) Offline() bool { return s != nil && s.cur.Load().Preset == "offline" }

// Latency added once per request (half on the way out, half on the way back) and to each new connection.
func (s *Sim) Latency() time.Duration {
	if s == nil {
		return 0
	}
	return time.Duration(s.cur.Load().LatencyMs) * time.Millisecond
}

// Drop decides whether one packet from the apps is lost.
func (s *Sim) Drop() bool {
	if s == nil {
		return false
	}
	p := s.cur.Load()
	if p.LossPct <= 0 {
		return false
	}
	return rand.Float64()*100 < p.LossPct
}

// Wait holds back n bytes going down (to the apps) or up until the bandwidth allows them.
func (s *Sim) Wait(down bool, n int) {
	if s == nil || n <= 0 {
		return
	}
	b := &s.up
	if down {
		b = &s.down
	}
	if d := b.take(n); d > 0 {
		time.Sleep(d)
	}
}

// Sleep waits d (or until done is closed; done may be nil).
func Sleep(d time.Duration, done <-chan struct{}) {
	if d <= 0 {
		return
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-t.C:
	case <-done:
	}
}

// ---- bandwidth ----

// bucket is a token bucket shared by all connections of one direction. take reserves bytes and says how long the
// caller must wait for them (reservations queue up, so connections share the rate).
type bucket struct {
	mu     sync.Mutex
	rate   float64 // bytes per second; 0 = no limit
	tokens float64
	last   time.Time
}

func (b *bucket) setRate(r float64) {
	b.mu.Lock()
	b.rate, b.tokens, b.last = r, 0, time.Now()
	b.mu.Unlock()
}

func (b *bucket) limited() (float64, bool) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.rate, b.rate > 0
}

func (b *bucket) take(n int) time.Duration {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.rate <= 0 {
		return 0
	}
	now := time.Now()
	burst := max(b.rate/20, 4096) // 50 ms worth
	b.tokens = min(burst, b.tokens+now.Sub(b.last).Seconds()*b.rate)
	b.last = now
	b.tokens -= float64(n)
	if b.tokens >= 0 {
		return 0
	}
	return time.Duration(-b.tokens / b.rate * float64(time.Second))
}

// chunk is how many bytes one read or write moves while a limit is on (about 50 ms worth, 1–16 KB).
func chunk(rate float64) int {
	return int(min(16<<10, max(1024, rate/20)))
}

// ---- connections ----

// Conn is an app's connection under the current conditions: reads (from the app) use the upload limit, writes (to
// the app) the download limit; switching to offline closes it.
type Conn struct {
	net.Conn
	s      *Sim
	closed atomic.Bool
	done   chan struct{}
}

// Wrap tracks and throttles an app's connection (s nil: c itself).
func (s *Sim) Wrap(c net.Conn) net.Conn {
	if s == nil {
		return c
	}
	w := &Conn{Conn: c, s: s, done: make(chan struct{})}
	s.mu.Lock()
	s.conns[w] = struct{}{}
	s.mu.Unlock()
	if s.Offline() {
		w.Close()
	}
	return w
}

// Open is how many app connections are tracked (tests).
func (s *Sim) Open() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.conns)
}

func (c *Conn) Read(p []byte) (int, error) {
	rate, on := c.s.up.limited()
	if on && len(p) > chunk(rate) {
		p = p[:chunk(rate)]
	}
	n, err := c.Conn.Read(p)
	if on && n > 0 {
		Sleep(c.s.up.take(n), c.done)
	}
	return n, err
}

func (c *Conn) Write(p []byte) (int, error) {
	rate, on := c.s.down.limited()
	if !on {
		return c.Conn.Write(p)
	}
	total := 0
	for len(p) > 0 {
		part := p[:min(len(p), chunk(rate))]
		Sleep(c.s.down.take(len(part)), c.done)
		n, err := c.Conn.Write(part)
		total += n
		if err != nil {
			return total, err
		}
		p = p[n:]
	}
	return total, nil
}

type closeWriter interface{ CloseWrite() error }

// CloseWrite half-closes the connection when the inner one can.
func (c *Conn) CloseWrite() error {
	inner := c.Conn
	for {
		if u, ok := inner.(interface{ Unwrap() net.Conn }); ok {
			inner = u.Unwrap()
			continue
		}
		break
	}
	if cw, ok := inner.(closeWriter); ok {
		return cw.CloseWrite()
	}
	return c.Close()
}

// Close closes the connection and stops tracking it.
func (c *Conn) Close() error {
	if c.closed.CompareAndSwap(false, true) {
		close(c.done)
		c.s.mu.Lock()
		delete(c.s.conns, c)
		c.s.mu.Unlock()
	}
	return c.Conn.Close()
}
