package service

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"antigem/netcap/internal/flow"
	"antigem/netcap/internal/netsim"
	"antigem/netcap/internal/resolve"
)

// ---- hosts: the user's DNS override ----

// HostEntry is one line of the hosts list: name (or *.suffix, which also matches suffix itself) → IP address.
type HostEntry struct {
	Host string `json:"host"`
	IP   string `json:"ip"`
	On   bool   `json:"on"`
}

// MaxHosts is how many entries the list may have.
const MaxHosts = 500

type hostsTable struct {
	path   string
	saveMu sync.Mutex // one SetHosts at a time (file and table stay the same)
	mu     sync.RWMutex
	list   []HostEntry
	exact  map[string]netip.Addr
	wild   []wildHost // longest suffix first
	on     atomic.Int32
}

type wildHost struct {
	suffix string // "example.com"
	ip     netip.Addr
}

func (t *hostsTable) load(path string) {
	t.path = path
	var file struct {
		Hosts []HostEntry `json:"hosts"`
	}
	if b, err := os.ReadFile(path); err == nil && json.Unmarshal(b, &file) == nil {
		if list, err := normHosts(file.Hosts); err == nil {
			t.set(list)
			return
		}
	}
	t.set(nil)
}

func (t *hostsTable) set(list []HostEntry) {
	exact := map[string]netip.Addr{}
	var wild []wildHost
	on := 0
	for _, e := range list {
		if !e.On {
			continue
		}
		ip, err := netip.ParseAddr(e.IP)
		if err != nil {
			continue
		}
		on++
		if strings.HasPrefix(e.Host, "*.") {
			wild = append(wild, wildHost{suffix: e.Host[2:], ip: ip.Unmap()})
		} else {
			exact[e.Host] = ip.Unmap()
		}
	}
	sort.SliceStable(wild, func(i, j int) bool { return len(wild[i].suffix) > len(wild[j].suffix) })
	t.mu.Lock()
	t.list, t.exact, t.wild = append([]HostEntry{}, list...), exact, wild
	t.mu.Unlock()
	t.on.Store(int32(on))
}

func (t *hostsTable) lookup(name string) (netip.Addr, bool) {
	if t.on.Load() == 0 || name == "" {
		return netip.Addr{}, false
	}
	h := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(name), "."))
	t.mu.RLock()
	defer t.mu.RUnlock()
	if ip, ok := t.exact[h]; ok {
		return ip, true
	}
	for _, w := range t.wild {
		if h == w.suffix || strings.HasSuffix(h, "."+w.suffix) {
			return w.ip, true
		}
	}
	return netip.Addr{}, false
}

// normHosts checks and normalizes a hosts list.
func normHosts(in []HostEntry) ([]HostEntry, error) {
	if len(in) > MaxHosts {
		return nil, fmt.Errorf("at most %d hosts", MaxHosts)
	}
	out := make([]HostEntry, 0, len(in))
	seen := map[string]bool{}
	for _, e := range in {
		h := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(e.Host), "."))
		name := strings.TrimPrefix(h, "*.")
		if !validDNSName(name) {
			return nil, fmt.Errorf("host %q is not a DNS name (or *.suffix)", e.Host)
		}
		ip, err := netip.ParseAddr(strings.Trim(strings.TrimSpace(e.IP), "[]"))
		if err != nil || ip.Zone() != "" {
			return nil, fmt.Errorf("ip %q of %s is not an IPv4 or IPv6 address", e.IP, h)
		}
		if seen[h] {
			return nil, fmt.Errorf("%s is listed twice", h)
		}
		seen[h] = true
		out = append(out, HostEntry{Host: h, IP: ip.Unmap().String(), On: e.On})
	}
	return out, nil
}

// validDNSName: labels of letters, digits, '-' and '_' (1–63 characters, no '-' at either end), at most 253 in all.
func validDNSName(s string) bool {
	if s == "" || len(s) > 253 {
		return false
	}
	if _, err := netip.ParseAddr(s); err == nil {
		return false // an address is not a name
	}
	for _, label := range strings.Split(s, ".") {
		if label == "" || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
			return false
		}
		for i := 0; i < len(label); i++ {
			c := label[i]
			if !(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '_') {
				return false
			}
		}
	}
	return true
}

// Hosts returns the hosts list.
func (s *Service) Hosts() []HostEntry {
	s.hosts.mu.RLock()
	defer s.hosts.mu.RUnlock()
	return append([]HostEntry{}, s.hosts.list...)
}

// SetHosts replaces the hosts list (checked) and saves it.
func (s *Service) SetHosts(list []HostEntry) ([]HostEntry, error) {
	norm, err := normHosts(list)
	if err != nil {
		return nil, err
	}
	s.hosts.saveMu.Lock()
	defer s.hosts.saveMu.Unlock()
	b, _ := json.MarshalIndent(map[string]any{"hosts": norm}, "", "  ")
	tmp := s.hosts.path + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return nil, err
	}
	if err := os.Rename(tmp, s.hosts.path); err != nil {
		return nil, err
	}
	s.hosts.set(norm)
	return s.Hosts(), nil
}

// HostLookup returns the address the hosts list gives a name (the DNS answers and the proxy port's dials use it).
func (s *Service) HostLookup(name string) (netip.Addr, bool) { return s.hosts.lookup(name) }

// markHosts flags a flow that went to an address from the hosts list.
func (s *Service) markHosts(f *flow.Flow) {
	if s.hosts.on.Load() == 0 || f.Host == "" || hasFlag(f, "hosts") {
		return
	}
	ip, ok := s.hosts.lookup(f.Host)
	if !ok {
		return
	}
	sh := f.Server
	if h, _, err := net.SplitHostPort(sh); err == nil {
		sh = h
	}
	sh = strings.Trim(sh, "[]")
	if a, err := netip.ParseAddr(sh); err == nil {
		if a.Unmap() != ip {
			return // it went to the real address (an answer the app had before the entry existed)
		}
	} else if sh != "" && !strings.EqualFold(sh, f.Host) {
		return
	}
	mark(f, "hosts")
}

// ---- upstream dials ----

type dialFunc func(ctx context.Context, network, addr string) (net.Conn, error)

// baseDial is every engine-originated connection's dial (sends, the apps' upstream connections, the proxy port):
// names are looked up with the engine's resolver (the phone's DNS servers, see package resolve).
func (s *Service) baseDial() dialFunc {
	if s.opts.Dial != nil {
		return s.opts.Dial
	}
	d := &net.Dialer{Timeout: 15 * time.Second, KeepAlive: 30 * time.Second, Resolver: s.Resolver().Net()}
	return d.DialContext
}

// Resolver is the engine's own name lookup (Options.Resolver, else resolve.Default).
func (s *Service) Resolver() *resolve.Resolver {
	if s.opts.Resolver != nil {
		return s.opts.Resolver
	}
	return resolve.Default
}

// SetDNSServers sets the DNS servers the engine's own lookups ask (the phone's real ones, from the app).
func (s *Service) SetDNSServers(list []netip.AddrPort) { s.Resolver().SetServers(list) }

// hostsDial dials name:port at the hosts list's address for name (TLS names and Host headers stay as they are).
func (s *Service) hostsDial(base dialFunc) dialFunc {
	return func(ctx context.Context, network, addr string) (net.Conn, error) {
		if host, port, err := net.SplitHostPort(addr); err == nil {
			if _, perr := netip.ParseAddr(strings.Trim(host, "[]")); perr != nil {
				if ip, ok := s.hosts.lookup(host); ok {
					addr = net.JoinHostPort(ip.String(), port)
				}
			}
		}
		return base(ctx, network, addr)
	}
}

var errOffline = errors.New("offline (network conditions)")

// appDial is the engine's upstream dial: the hosts list, then the simulated network (offline refuses, latency
// delays the connection's setup).
func (s *Service) appDial(base dialFunc) dialFunc {
	return func(ctx context.Context, network, addr string) (net.Conn, error) {
		if s.Sim.Offline() {
			return nil, errOffline
		}
		if d := s.Sim.Latency(); d > 0 {
			if err := sleepCtx(ctx, d); err != nil {
				return nil, err
			}
		}
		return base(ctx, network, addr)
	}
}

// ---- network conditions ----

// UIPreset is one ready-made profile.
type UIPreset struct {
	ID        string  `json:"id"`
	LatencyMs int     `json:"latency_ms"`
	DownKbps  int     `json:"down_kbps"`
	UpKbps    int     `json:"up_kbps"`
	LossPct   float64 `json:"loss_pct"`
}

// UIConditions is GET/POST /v1/ui/conditions.
type UIConditions struct {
	netsim.Profile
	Presets []UIPreset `json:"presets"`
}

// Conditions returns the current network conditions and the presets.
func (s *Service) Conditions() UIConditions {
	out := UIConditions{Profile: s.Sim.Get(), Presets: make([]UIPreset, 0, len(netsim.Presets))}
	for _, p := range netsim.Presets {
		out.Presets = append(out.Presets, UIPreset{ID: p.Preset, LatencyMs: p.LatencyMs, DownKbps: p.DownKbps, UpKbps: p.UpKbps, LossPct: p.LossPct})
	}
	return out
}

// SetConditions applies and saves network conditions (a preset id, or "custom" with values, or "off").
func (s *Service) SetConditions(p netsim.Profile) (UIConditions, error) {
	if _, err := s.Sim.Set(p); err != nil {
		return UIConditions{}, err
	}
	return s.Conditions(), nil
}

// ConditionsText describes the conditions in one line (MCP, status).
func ConditionsText(p netsim.Profile) string {
	switch p.Preset {
	case "off":
		return "off (normal network)"
	case "offline":
		return "offline: new connections refused, DNS fails, UDP dropped"
	}
	var parts []string
	if p.LatencyMs > 0 {
		parts = append(parts, fmt.Sprintf("+%d ms per request", p.LatencyMs))
	}
	kb := func(n int) string {
		if n == 0 {
			return "no limit"
		}
		return fmt.Sprintf("%d kbit/s", n)
	}
	if p.DownKbps > 0 || p.UpKbps > 0 {
		parts = append(parts, "down "+kb(p.DownKbps)+", up "+kb(p.UpKbps))
	}
	if p.LossPct > 0 {
		parts = append(parts, fmt.Sprintf("%g%% packet loss (VPN capture)", p.LossPct))
	}
	if len(parts) == 0 {
		parts = append(parts, "no changes")
	}
	return p.Preset + ": " + strings.Join(parts, " · ")
}

func hostsPath(dataDir string) string      { return filepath.Join(dataDir, "hosts.json") }
func conditionsPath(dataDir string) string { return filepath.Join(dataDir, "conditions.json") }
