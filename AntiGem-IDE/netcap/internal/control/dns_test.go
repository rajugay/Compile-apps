package control

import (
	"context"
	"net/netip"
	"testing"
	"time"

	"antigem/netcap/internal/resolve"
	"antigem/netcap/internal/resolve/dnstest"
	"antigem/netcap/internal/service"
)

// TestDNSServersMessage: the app's dns_servers message (sent at connect and when the network changes) sets the
// servers of the engine's own lookups, without a capture and without the tunnel's own DNS address.
func TestDNSServersMessage(t *testing.T) {
	c, app := connect(t)
	r := &resolve.Resolver{Fallback: []netip.AddrPort{}, System: func() bool { return false }}
	svc, err := service.New(service.Options{DataDir: t.TempDir(), CA: c.CA(), Platform: c, Resolver: r})
	if err != nil {
		t.Fatal(err)
	}
	defer svc.Close()
	c.Attach(svc)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go c.Run(ctx)
	dns := dnstest.Start(t, map[string]string{"phone.test": "127.0.0.1"})
	app.write(map[string]any{"type": "dns_servers", "servers": []string{"10.111.222.53", dns.Addr.String()}}, -1)
	for i := 0; ; i++ {
		if got := r.Servers(); len(got) == 1 && got[0] == dns.Addr {
			break
		}
		if i == 200 {
			t.Fatalf("servers %v", r.Servers())
		}
		time.Sleep(10 * time.Millisecond)
	}
	lctx, lcancel := context.WithTimeout(ctx, 5*time.Second)
	defer lcancel()
	addrs, err := svc.Resolver().Net().LookupHost(lctx, "phone.test")
	if err != nil || len(addrs) != 1 || addrs[0] != "127.0.0.1" {
		t.Fatalf("lookup %v %v", addrs, err)
	}
	// plain addresses get port 53 (a link-local one keeps its zone)
	app.write(map[string]any{"type": "dns_servers", "servers": []string{"192.168.1.1", "fe80::1%wlan0", "2001:db8::53"}}, -1)
	for i := 0; ; i++ {
		got := r.Servers()
		if len(got) == 3 && got[0].String() == "192.168.1.1:53" && got[1].String() == "[fe80::1%wlan0]:53" && got[2].String() == "[2001:db8::53]:53" {
			break
		}
		if i == 200 {
			t.Fatalf("servers %v", got)
		}
		time.Sleep(10 * time.Millisecond)
	}
}
