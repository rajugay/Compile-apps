// Package resolve is how the engine itself looks up host names: its own sends (APIs tab, net_send, pm.sendRequest,
// OAuth token URLs), map_remote to a name, and proxy-port CONNECT / SOCKS to host:port. Go's pure resolver reads
// /etc/resolv.conf, which Android doesn't have, so it would ask localhost:53 and fail; this one asks the phone's real
// DNS servers (the app sends them on the control channel). The engine runs outside the VPN, so these queries don't
// go through the tunnel. The captured apps' own DNS doesn't come here: the tunnel's forwarder (dnsx) answers it.
package resolve

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"os"
	"runtime"
	"sync"
	"sync/atomic"
	"time"
)

// Fallback servers: used while no list is known (or it is empty), and last, after the phone's own.
var Fallback = []netip.AddrPort{netip.MustParseAddrPort("8.8.8.8:53"), netip.MustParseAddrPort("1.1.1.1:53")}

// Resolver asks a list of DNS servers. The zero value works.
type Resolver struct {
	mu      sync.RWMutex
	servers []netip.AddrPort
	given   bool

	// Fallback replaces the package's Fallback list (an empty, non-nil list = none).
	Fallback []netip.AddrPort
	// System: while no list was given, use the system's own servers (resolv.conf) the way Go does. nil = yes, unless
	// on Android or when /etc/resolv.conf is missing.
	System func() bool
	// Stagger is how long one server gets before the next one is asked too (default 1 s; twice that before the
	// fallback servers).
	Stagger time.Duration

	once sync.Once
	res  *net.Resolver
	dial net.Dialer // dials the DNS servers' addresses (never names: no lookups of its own)
}

// Default is the engine's resolver (the control channel sets its servers).
var Default = &Resolver{}

var installOnce sync.Once

// Install makes Go's default resolver (used by every net.Dialer without a Resolver of its own, so also the
// tunnel's and the proxy's dials and http.DefaultTransport) ask Default's servers. Call it once at start.
func Install() {
	installOnce.Do(func() {
		net.DefaultResolver.PreferGo = true
		net.DefaultResolver.Dial = Default.Dial
	})
}

// SetServers sets the DNS servers (port 0 = 53; unusable addresses are left out). Kept until the next call, also
// while no capture runs.
func (r *Resolver) SetServers(list []netip.AddrPort) {
	var out []netip.AddrPort
	for _, ap := range list {
		a := ap.Addr().Unmap()
		if !a.IsValid() || a.IsUnspecified() || a.IsMulticast() {
			continue
		}
		port := ap.Port()
		if port == 0 {
			port = 53
		}
		ap = netip.AddrPortFrom(a, port)
		dup := false
		for _, x := range out {
			if x == ap {
				dup = true
			}
		}
		if !dup {
			out = append(out, ap)
		}
	}
	r.mu.Lock()
	r.servers, r.given = out, true
	r.mu.Unlock()
}

// Servers returns the servers set by SetServers.
func (r *Resolver) Servers() []netip.AddrPort {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return append([]netip.AddrPort(nil), r.servers...)
}

// Net is a Go resolver that uses r (for net.Dialer.Resolver).
func (r *Resolver) Net() *net.Resolver {
	r.once.Do(func() { r.res = &net.Resolver{PreferGo: true, Dial: r.Dial} })
	return r.res
}

func (r *Resolver) stagger() time.Duration {
	if r.Stagger > 0 {
		return r.Stagger
	}
	return time.Second
}

func (r *Resolver) system() bool {
	if r.System != nil {
		return r.System()
	}
	if runtime.GOOS == "android" {
		return false
	}
	_, err := os.Stat("/etc/resolv.conf")
	return err == nil
}

// targets: the servers to ask in order and how many of them are the given ones; system = use Go's own choice.
func (r *Resolver) targets() (list []netip.AddrPort, given int, system bool) {
	r.mu.RLock()
	servers, set := r.servers, r.given
	r.mu.RUnlock()
	fb := r.Fallback
	if fb == nil {
		fb = Fallback
	}
	if len(servers) == 0 {
		if !set && r.system() {
			return nil, 0, true
		}
		return fb, 0, false
	}
	list = append([]netip.AddrPort(nil), servers...)
	for _, f := range fb {
		dup := false
		for _, x := range list {
			if x == f {
				dup = true
			}
		}
		if !dup {
			list = append(list, f)
		}
	}
	return list, len(servers), false
}

var errNoServers = errors.New("no DNS servers")

// Dial is net.Resolver.Dial: the address Go picked (from resolv.conf, or localhost on Android) is replaced by the
// servers. UDP asks them one after another (Stagger apart) and takes the first good answer; TCP (for long answers)
// connects to the first one that accepts.
func (r *Resolver) Dial(ctx context.Context, network, address string) (net.Conn, error) {
	list, given, system := r.targets()
	if system {
		return r.dial.DialContext(ctx, network, address)
	}
	if len(list) == 0 {
		return nil, errNoServers
	}
	switch network {
	case "udp", "udp4", "udp6":
		return &fanConn{d: &r.dial, targets: list, given: given, stagger: r.stagger(), replies: make(chan []byte, len(list)+1),
			next: make(chan struct{}, 1), done: make(chan struct{})}, nil
	}
	var last error
	for _, t := range list {
		cctx, cancel := context.WithTimeout(ctx, 3*time.Second)
		c, err := r.dial.DialContext(cctx, "tcp", t.String())
		cancel()
		if err == nil {
			return c, nil
		}
		last = err
		if ctx.Err() != nil {
			break
		}
	}
	return nil, last
}

// ---- one UDP query, asked of several servers ----

type fanConn struct {
	d       *net.Dialer
	targets []netip.AddrPort
	given   int
	stagger time.Duration

	mu       sync.Mutex
	deadline time.Time
	conns    []net.Conn
	started  bool
	held     []byte // a SERVFAIL or REFUSED answer: given only when no server answers better

	answered atomic.Bool
	replies  chan []byte
	next     chan struct{} // a server failed: ask the next one now
	done     chan struct{}
	once     sync.Once
}

var fakeAddr = &net.UDPAddr{IP: net.IPv4zero}

func (c *fanConn) Write(b []byte) (int, error) {
	c.mu.Lock()
	if c.started {
		c.mu.Unlock()
		return 0, errors.New("resolve: one query per connection")
	}
	c.started = true
	c.mu.Unlock()
	go c.send(append([]byte(nil), b...))
	return len(b), nil
}

func (c *fanConn) send(q []byte) {
	for i, t := range c.targets {
		if c.answered.Load() || c.isClosed() {
			return
		}
		if !c.ask(t, q) {
			continue // couldn't even send: the next one at once
		}
		wait := c.stagger
		if i+1 == c.given && i+1 < len(c.targets) {
			wait = 2 * c.stagger // the phone's servers get longer before the fallback ones
		}
		if !c.wait(wait) {
			return
		}
	}
	if !c.answered.Load() {
		c.mu.Lock()
		h := c.held
		c.mu.Unlock()
		if h != nil {
			c.push(h)
		}
	}
}

func (c *fanConn) wait(d time.Duration) bool {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-c.done:
		return false
	case <-c.next:
	case <-t.C:
	}
	return true
}

func (c *fanConn) ask(t netip.AddrPort, q []byte) bool {
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	conn, err := c.d.DialContext(ctx, "udp", t.String())
	cancel()
	if err != nil {
		return false
	}
	c.mu.Lock()
	if c.isClosed() {
		c.mu.Unlock()
		conn.Close()
		return false
	}
	c.conns = append(c.conns, conn)
	c.mu.Unlock()
	if _, err := conn.Write(q); err != nil {
		return false
	}
	go c.read(conn)
	return true
}

func (c *fanConn) read(conn net.Conn) {
	buf := make([]byte, 64<<10)
	n, err := conn.Read(buf)
	if err != nil {
		c.signalNext()
		return
	}
	if n < 12 {
		c.signalNext()
		return
	}
	msg := append([]byte(nil), buf[:n]...)
	if rc := msg[3] & 0x0f; rc == 2 || rc == 5 { // SERVFAIL, REFUSED: maybe another server knows
		c.mu.Lock()
		if c.held == nil {
			c.held = msg
		}
		c.mu.Unlock()
		c.signalNext()
		return
	}
	c.answered.Store(true)
	c.push(msg)
}

func (c *fanConn) signalNext() {
	select {
	case c.next <- struct{}{}:
	default:
	}
}

func (c *fanConn) push(m []byte) {
	select {
	case c.replies <- m:
	default:
	}
}

func (c *fanConn) isClosed() bool {
	select {
	case <-c.done:
		return true
	default:
		return false
	}
}

func (c *fanConn) Read(b []byte) (int, error) {
	c.mu.Lock()
	dl := c.deadline
	c.mu.Unlock()
	var tc <-chan time.Time
	if !dl.IsZero() {
		d := time.Until(dl)
		if d <= 0 {
			return 0, os.ErrDeadlineExceeded
		}
		t := time.NewTimer(d)
		defer t.Stop()
		tc = t.C
	}
	select {
	case m := <-c.replies:
		return copy(b, m), nil
	case <-c.done:
		return 0, net.ErrClosed
	case <-tc:
		return 0, os.ErrDeadlineExceeded
	}
}

func (c *fanConn) Close() error {
	c.once.Do(func() {
		c.mu.Lock()
		close(c.done)
		conns := c.conns
		c.conns = nil
		c.mu.Unlock()
		for _, x := range conns {
			x.Close()
		}
	})
	return nil
}

func (c *fanConn) ReadFrom(p []byte) (int, net.Addr, error) {
	n, err := c.Read(p)
	return n, fakeAddr, err
}

func (c *fanConn) WriteTo(p []byte, _ net.Addr) (int, error) { return c.Write(p) }
func (c *fanConn) LocalAddr() net.Addr                       { return fakeAddr }
func (c *fanConn) RemoteAddr() net.Addr                      { return fakeAddr }
func (c *fanConn) SetWriteDeadline(time.Time) error          { return nil }

func (c *fanConn) SetDeadline(t time.Time) error {
	c.mu.Lock()
	c.deadline = t
	c.mu.Unlock()
	return nil
}

func (c *fanConn) SetReadDeadline(t time.Time) error { return c.SetDeadline(t) }

var _ net.PacketConn = (*fanConn)(nil)
