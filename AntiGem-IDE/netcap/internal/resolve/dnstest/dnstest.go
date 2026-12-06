// Package dnstest is a small DNS server for tests (UDP and TCP on the same port of 127.0.0.1).
package dnstest

import (
	"encoding/binary"
	"io"
	"net"
	"net/netip"
	"strings"
	"sync"
	"sync/atomic"
	"testing"

	"golang.org/x/net/dns/dnsmessage"
)

// Server answers A queries from Names (others get an empty answer, unknown names NXDOMAIN).
type Server struct {
	Addr    netip.AddrPort
	Queries atomic.Int64

	mu    sync.Mutex
	names map[string]netip.Addr
	mode  string
	trunc map[string]bool
}

// Start runs a server until the test ends. names: "api.test" → "127.0.0.1".
func Start(t testing.TB, names map[string]string) *Server {
	t.Helper()
	pc, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := pc.LocalAddr().(*net.UDPAddr).Port
	ln, err := net.Listen("tcp", pc.LocalAddr().String())
	if err != nil {
		pc.Close()
		t.Fatal(err)
	}
	s := &Server{Addr: netip.AddrPortFrom(netip.MustParseAddr("127.0.0.1"), uint16(port)), names: map[string]netip.Addr{}, trunc: map[string]bool{}}
	for k, v := range names {
		s.names[strings.ToLower(k)] = netip.MustParseAddr(v)
	}
	t.Cleanup(func() { pc.Close(); ln.Close() })
	go s.serveUDP(pc)
	go s.serveTCP(ln)
	return s
}

// SetMode: "" answers, "servfail" answers SERVFAIL, "drop" never answers.
func (s *Server) SetMode(mode string) {
	s.mu.Lock()
	s.mode = mode
	s.mu.Unlock()
}

// Truncate makes UDP answers for name come with the TC bit (the client must ask again over TCP).
func (s *Server) Truncate(name string) {
	s.mu.Lock()
	s.trunc[strings.ToLower(name)] = true
	s.mu.Unlock()
}

func (s *Server) serveUDP(pc net.PacketConn) {
	buf := make([]byte, 4096)
	for {
		n, from, err := pc.ReadFrom(buf)
		if err != nil {
			return
		}
		if out := s.answer(buf[:n], true); out != nil {
			_, _ = pc.WriteTo(out, from)
		}
	}
}

func (s *Server) serveTCP(ln net.Listener) {
	for {
		c, err := ln.Accept()
		if err != nil {
			return
		}
		go func() {
			defer c.Close()
			for {
				var l [2]byte
				if _, err := io.ReadFull(c, l[:]); err != nil {
					return
				}
				q := make([]byte, binary.BigEndian.Uint16(l[:]))
				if _, err := io.ReadFull(c, q); err != nil {
					return
				}
				out := s.answer(q, false)
				if out == nil {
					return
				}
				binary.BigEndian.PutUint16(l[:], uint16(len(out)))
				_, _ = c.Write(append(l[:], out...))
			}
		}()
	}
}

func (s *Server) answer(q []byte, udp bool) []byte {
	var m dnsmessage.Message
	if m.Unpack(q) != nil || len(m.Questions) == 0 {
		return nil
	}
	s.Queries.Add(1)
	s.mu.Lock()
	mode := s.mode
	qq := m.Questions[0]
	name := strings.ToLower(strings.TrimSuffix(qq.Name.String(), "."))
	ip, known := s.names[name]
	trunc := udp && s.trunc[name]
	s.mu.Unlock()
	if mode == "drop" {
		return nil
	}
	h := dnsmessage.Header{ID: m.ID, Response: true, RecursionDesired: m.RecursionDesired, RecursionAvailable: true}
	out := dnsmessage.Message{Header: h, Questions: m.Questions}
	switch {
	case mode == "servfail":
		out.RCode = dnsmessage.RCodeServerFailure
	case trunc:
		out.Truncated = true
	case !known:
		out.RCode = dnsmessage.RCodeNameError
	case qq.Type == dnsmessage.TypeA && ip.Is4():
		out.Answers = []dnsmessage.Resource{{Header: dnsmessage.ResourceHeader{Name: qq.Name, Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET, TTL: 60},
			Body: &dnsmessage.AResource{A: ip.As4()}}}
	case qq.Type == dnsmessage.TypeAAAA && ip.Is6():
		out.Answers = []dnsmessage.Resource{{Header: dnsmessage.ResourceHeader{Name: qq.Name, Type: dnsmessage.TypeAAAA, Class: dnsmessage.ClassINET, TTL: 60},
			Body: &dnsmessage.AAAAResource{AAAA: ip.As16()}}}
	}
	b, err := out.Pack()
	if err != nil {
		return nil
	}
	return b
}
