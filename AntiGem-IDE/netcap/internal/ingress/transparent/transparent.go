// Package transparent is the root-mode ingress (Android "Root (no VPN)"): the app's iptables rules REDIRECT the
// chosen apps' TCP connections to a loopback port here, one port per app uid, so the port says which app it is. The
// kernel does TCP; each accepted connection's original destination (SO_ORIGINAL_DST) goes to the same
// intercept.Engine.HandleTCP the VPN and proxy ingresses use. The engine itself needs no root.
package transparent

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"antigem/netcap/internal/intercept"
)

// Group is one app uid (several packages can share one) with its own port.
type Group struct {
	UID  int      `json:"uid"`
	Apps []string `json:"apps"`
}

// Port is where a group's connections arrive.
type Port struct {
	UID  int  `json:"uid"`
	Port int  `json:"port"`
	V6   bool `json:"v6"` // also listening on [::1] at the same port
}

// Config of the ingress.
type Config struct {
	Engine *intercept.Engine
	Groups []Group
	// V6: the phone has an IPv6 nat table, so IPv6 connections are redirected to [::1] too.
	V6 bool
	// Names gives a destination address its name when the engine knows it (else the TLS SNI or HTTP Host fills it).
	Names func(netip.Addr) string
	// Hosts is the user's hosts list (applies when Names knows the name).
	Hosts func(name string) (netip.Addr, bool)
	// OnFail is called once when a listener stops by itself (the redirected apps would have no network).
	OnFail func(error)
	Logf   func(string, ...any)
	// OrigDst reads where a redirected connection was going (nil = SO_ORIGINAL_DST). Tests replace it.
	OrigDst func(net.Conn) (netip.AddrPort, error)
}

// Server is a running ingress.
type Server struct {
	cfg    Config
	ctx    context.Context
	cancel context.CancelFunc
	lns    []net.Listener
	ports  []Port
	closed atomic.Bool
	failed sync.Once
	wg     sync.WaitGroup
}

// Start opens one loopback listener per group.
func Start(parent context.Context, cfg Config) (*Server, error) {
	if cfg.Engine == nil {
		return nil, errors.New("no engine")
	}
	if len(cfg.Groups) == 0 {
		return nil, errors.New("no apps to capture")
	}
	if cfg.OrigDst == nil {
		cfg.OrigDst = OriginalDst
	}
	if cfg.Logf == nil {
		cfg.Logf = func(string, ...any) {}
	}
	ctx, cancel := context.WithCancel(parent)
	s := &Server{cfg: cfg, ctx: ctx, cancel: cancel}
	type pending struct {
		ln net.Listener
		g  Group
	}
	var todo []pending
	for _, g := range cfg.Groups {
		ln4, err := net.Listen("tcp4", "127.0.0.1:0")
		if err != nil {
			s.Close()
			return nil, fmt.Errorf("listen for uid %d: %w", g.UID, err)
		}
		s.lns = append(s.lns, ln4)
		todo = append(todo, pending{ln4, g})
		port := ln4.Addr().(*net.TCPAddr).Port
		p := Port{UID: g.UID, Port: port}
		if cfg.V6 {
			if ln6, err := net.Listen("tcp6", net.JoinHostPort("::1", strconv.Itoa(port))); err == nil {
				s.lns = append(s.lns, ln6)
				todo = append(todo, pending{ln6, g})
				p.V6 = true
			}
		}
		s.ports = append(s.ports, p)
	}
	for _, t := range todo {
		s.wg.Add(1)
		go s.serve(t.ln, t.g)
	}
	return s, nil
}

// Ports lists the listeners (one per group, in the order of Config.Groups).
func (s *Server) Ports() []Port { return append([]Port(nil), s.ports...) }

// Close stops accepting; connections already open end with the context.
func (s *Server) Close() {
	if !s.closed.CompareAndSwap(false, true) {
		return
	}
	s.cancel()
	for _, ln := range s.lns {
		ln.Close()
	}
}

// Wait waits until every accept loop has ended (after Close).
func (s *Server) Wait() { s.wg.Wait() }

func (s *Server) serve(ln net.Listener, g Group) {
	defer s.wg.Done()
	backoff := 5 * time.Millisecond
	for {
		c, err := ln.Accept()
		if err != nil {
			if s.closed.Load() || s.ctx.Err() != nil {
				return
			}
			// out of file descriptors and similar: wait and go on, as net/http does
			if errors.Is(err, syscall.EMFILE) || errors.Is(err, syscall.ENFILE) || errors.Is(err, syscall.ECONNABORTED) ||
				errors.Is(err, syscall.ENOBUFS) || errors.Is(err, syscall.ENOMEM) {
				time.Sleep(backoff)
				if backoff < time.Second {
					backoff *= 2
				}
				continue
			}
			s.failed.Do(func() {
				if s.cfg.OnFail != nil {
					s.cfg.OnFail(fmt.Errorf("the listener for uid %d stopped: %w", g.UID, err))
				}
			})
			return
		}
		backoff = 5 * time.Millisecond
		go s.handle(c, g)
	}
}

func (s *Server) handle(c net.Conn, g Group) {
	dst, err := s.cfg.OrigDst(c)
	if err != nil || !usable(dst) {
		// not redirected by the rules (something connected to the port itself): there is nowhere to forward it
		s.cfg.Logf("transparent: refused %s (original destination %v, %v)", c.RemoteAddr(), dst, err)
		c.Close()
		return
	}
	dst = netip.AddrPortFrom(dst.Addr().Unmap(), dst.Port())
	host := dst.Addr().String()
	dialAddr := dst.String()
	if s.cfg.Names != nil {
		if n := s.cfg.Names(dst.Addr()); n != "" {
			host = n
			if s.cfg.Hosts != nil {
				if ip, ok := s.cfg.Hosts(n); ok && ip.Unmap() != dst.Addr() {
					dialAddr = netip.AddrPortFrom(ip.Unmap(), dst.Port()).String()
				}
			}
		}
	}
	m := intercept.Meta{UID: g.UID, Client: c.RemoteAddr().String(), Ingress: "root"}
	if len(g.Apps) > 0 {
		m.App = g.Apps[0]
	}
	s.cfg.Engine.HandleTCP(s.ctx, c, intercept.Target{Addr: dialAddr, Host: host, Port: int(dst.Port())}, m)
}

// usable: a real destination. Loopback means the connection wasn't redirected (the rules leave loopback alone), and
// forwarding it would let any app use this port to reach the phone's local services through the engine.
func usable(ap netip.AddrPort) bool {
	if !ap.IsValid() || ap.Port() == 0 {
		return false
	}
	a := ap.Addr().Unmap()
	return !a.IsLoopback() && !a.IsUnspecified() && !a.IsMulticast()
}
