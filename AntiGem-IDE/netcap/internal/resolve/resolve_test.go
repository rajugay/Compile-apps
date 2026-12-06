package resolve

import (
	"context"
	"net"
	"net/netip"
	"testing"
	"time"

	"antigem/netcap/internal/resolve/dnstest"
)

func testResolver(servers ...netip.AddrPort) *Resolver {
	r := &Resolver{Fallback: []netip.AddrPort{}, System: func() bool { return false }, Stagger: 150 * time.Millisecond}
	if servers != nil {
		r.SetServers(servers)
	}
	return r
}

func lookup(t *testing.T, r *Resolver, name string) ([]string, time.Duration) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	start := time.Now()
	addrs, err := r.Net().LookupHost(ctx, name)
	if err != nil {
		t.Fatalf("lookup %s: %v", name, err)
	}
	return addrs, time.Since(start)
}

func TestLookupAsksTheGivenServer(t *testing.T) {
	dns := dnstest.Start(t, map[string]string{"api.test": "127.0.0.1"})
	r := testResolver(dns.Addr)
	addrs, _ := lookup(t, r, "api.test")
	if len(addrs) != 1 || addrs[0] != "127.0.0.1" {
		t.Fatalf("addrs %v", addrs)
	}
	if dns.Queries.Load() == 0 {
		t.Fatal("the server was not asked")
	}
	// unknown names fail (NXDOMAIN), not hang
	if _, err := r.Net().LookupHost(context.Background(), "nope.test"); err == nil {
		t.Fatal("nope.test resolved")
	}
}

func TestSilentServerFallsThroughToTheNext(t *testing.T) {
	dead := dnstest.Start(t, nil)
	dead.SetMode("drop")
	good := dnstest.Start(t, map[string]string{"api.test": "127.0.0.1"})
	r := testResolver(dead.Addr, good.Addr)
	addrs, took := lookup(t, r, "api.test")
	if len(addrs) != 1 || addrs[0] != "127.0.0.1" {
		t.Fatalf("addrs %v", addrs)
	}
	if took > 3*time.Second {
		t.Fatalf("took %v: the second server should be asked after the stagger", took)
	}
	if dead.Queries.Load() == 0 {
		t.Fatal("the first server was not asked first")
	}
}

func TestServfailAsksTheNextAtOnce(t *testing.T) {
	bad := dnstest.Start(t, nil)
	bad.SetMode("servfail")
	good := dnstest.Start(t, map[string]string{"api.test": "127.0.0.1"})
	r := testResolver(bad.Addr, good.Addr)
	r.Stagger = 3 * time.Second // the SERVFAIL must not wait for it
	addrs, took := lookup(t, r, "api.test")
	if len(addrs) != 1 || addrs[0] != "127.0.0.1" {
		t.Fatalf("addrs %v", addrs)
	}
	if took > 2*time.Second {
		t.Fatalf("took %v after a SERVFAIL", took)
	}
}

func TestTruncatedAnswerRetriesOverTCP(t *testing.T) {
	dns := dnstest.Start(t, map[string]string{"big.test": "127.0.0.1"})
	dns.Truncate("big.test")
	r := testResolver(dns.Addr)
	addrs, _ := lookup(t, r, "big.test")
	if len(addrs) != 1 || addrs[0] != "127.0.0.1" {
		t.Fatalf("addrs %v", addrs)
	}
}

func TestFallbackWhenNoListIsKnown(t *testing.T) {
	dns := dnstest.Start(t, map[string]string{"api.test": "127.0.0.1"})
	r := &Resolver{Fallback: []netip.AddrPort{dns.Addr}, System: func() bool { return false }}
	if addrs, _ := lookup(t, r, "api.test"); len(addrs) != 1 {
		t.Fatalf("no list: %v", addrs)
	}
	r.SetServers(nil) // an empty list from the app: still the fallback
	if addrs, _ := lookup(t, r, "api.test"); len(addrs) != 1 {
		t.Fatalf("empty list: %v", addrs)
	}
	// nothing at all: an error, quickly
	none := &Resolver{Fallback: []netip.AddrPort{}, System: func() bool { return false }}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if _, err := none.Net().LookupHost(ctx, "api.test"); err == nil {
		t.Fatal("resolved without servers")
	}
}

func TestSetServersCleansTheList(t *testing.T) {
	r := &Resolver{}
	r.SetServers([]netip.AddrPort{netip.MustParseAddrPort("[::ffff:10.0.0.1]:0"), netip.MustParseAddrPort("10.0.0.1:53"),
		netip.MustParseAddrPort("0.0.0.0:53"), netip.MustParseAddrPort("[2001:db8::1]:5353")})
	got := r.Servers()
	if len(got) != 2 || got[0].String() != "10.0.0.1:53" || got[1].String() != "[2001:db8::1]:5353" {
		t.Fatalf("servers %v", got)
	}
}

func TestDialerConnectsByName(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			c.Write([]byte("hi"))
			c.Close()
		}
	}()
	dns := dnstest.Start(t, map[string]string{"svc.test": "127.0.0.1"})
	r := testResolver(dns.Addr)
	d := &net.Dialer{Resolver: r.Net(), Timeout: 5 * time.Second}
	_, port, _ := net.SplitHostPort(ln.Addr().String())
	c, err := d.DialContext(context.Background(), "tcp", net.JoinHostPort("svc.test", port))
	if err != nil {
		t.Fatal(err)
	}
	c.Close()
}
