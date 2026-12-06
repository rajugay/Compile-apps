package tun_test

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"

	"antigem/netcap/internal/dnsx"
	"antigem/netcap/internal/flow"
	"antigem/netcap/internal/ingress/tun"
	"antigem/netcap/internal/netsim"
	"antigem/netcap/internal/service"
)

func dnsAsk(t *testing.T, phone *stack.Stack, name string) dnsmessage.Message {
	t.Helper()
	uc, err := gonet.DialUDP(phone, nil, &tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4([4]byte{10, 111, 222, 53}), Port: 53}, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer uc.Close()
	b := dnsmessage.NewBuilder(nil, dnsmessage.Header{ID: 9, RecursionDesired: true})
	b.StartQuestions()
	b.Question(dnsmessage.Question{Name: dnsmessage.MustNewName(name), Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET})
	q, _ := b.Finish()
	uc.SetDeadline(time.Now().Add(5 * time.Second))
	uc.Write(q)
	buf := make([]byte, 1500)
	n, err := uc.Read(buf)
	if err != nil {
		t.Fatalf("DNS %s: %v", name, err)
	}
	var m dnsmessage.Message
	if err := m.Unpack(buf[:n]); err != nil {
		t.Fatal(err)
	}
	return m
}

// TestTunnelHostsAndOffline: the hosts list answers the app's DNS and redirects connections to a name the app
// resolved before; offline refuses connections and fails DNS.
func TestTunnelHostsAndOffline(t *testing.T) {
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		io.WriteString(w, "sni="+r.TLS.ServerName+" host="+r.Host)
	}))
	defer srv.Close()
	realAddr := strings.TrimPrefix(srv.URL, "https://")
	var mu sync.Mutex
	var dialed []string
	dialer := &net.Dialer{}
	dial := func(ctx context.Context, network, addr string) (net.Conn, error) {
		mu.Lock()
		dialed = append(dialed, addr)
		mu.Unlock()
		if strings.HasPrefix(addr, "192.0.2.10:") {
			// the address from the hosts list is the local test server (seen from the engine as that address)
			c, err := dialer.DialContext(ctx, network, realAddr)
			if err != nil {
				return nil, err
			}
			ap := netip.MustParseAddrPort(addr)
			return remoteConn{c, net.TCPAddrFromAddrPort(ap)}, nil
		}
		return dialer.DialContext(ctx, network, addr)
	}
	svc, err := service.New(service.Options{DataDir: t.TempDir(), Dial: dial})
	if err != nil {
		t.Fatal(err)
	}
	defer svc.Close()
	st := svc.Settings()
	st.InsecureUpstream = []string{"mapped.test"}
	svc.SetSettings(st)
	svc.StartCapture(service.StartOptions{})
	if _, err := svc.SetHosts([]service.HostEntry{{Host: "mapped.test", IP: "192.0.2.10", On: true}}); err != nil {
		t.Fatal(err)
	}
	fds, err := syscall.Socketpair(syscall.AF_UNIX, syscall.SOCK_SEQPACKET, 0)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	names := dnsx.NewNames(100)
	names.Put(netip.MustParseAddr("198.51.100.99"), "mapped.test") // an answer the app got before the entry existed
	tn, err := tun.Start(ctx, tun.Config{
		FD: fds[0], MTU: 1500, Engine: svc.Engine, Sink: svc, Decide: svc.Decide, Dial: dial,
		Owner: func(string, netip.AddrPort, netip.AddrPort) (int, string) { return 10123, "com.test.app" },
		DNS: &dnsx.Forwarder{Names: names, Record: svc.RecordDNS, Hosts: svc.HostLookup, Offline: svc.Sim.Offline,
			Upstreams: func() []netip.AddrPort { return []netip.AddrPort{netip.MustParseAddrPort("127.0.0.1:9")} }},
		FakeDNS: []netip.Addr{netip.MustParseAddr("10.111.222.53")}, BlockQUIC: true,
		Hosts: svc.HostLookup, Sim: svc.Sim,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer tn.Close()
	phone := phoneStack(t, fds[1])
	defer phone.Close()

	m := dnsAsk(t, phone, "mapped.test.")
	if len(m.Answers) != 1 || m.Answers[0].Body.(*dnsmessage.AResource).A != [4]byte{192, 0, 2, 10} || m.Answers[0].Header.TTL != dnsx.HostsTTL {
		t.Fatalf("hosts DNS answer: %+v", m)
	}
	pool := x509.NewCertPool()
	pool.AppendCertsFromPEM(svc.CA.CertPEM)
	get := func(ip [4]byte) (string, error) {
		tr := &http.Transport{TLSClientConfig: &tls.Config{RootCAs: pool}, DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			return gonet.DialContextTCP(ctx, phone, tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFrom4(ip), Port: 443}, ipv4.ProtocolNumber)
		}}
		defer tr.CloseIdleConnections()
		resp, err := (&http.Client{Transport: tr, Timeout: 10 * time.Second}).Get("https://mapped.test/x")
		if err != nil {
			return "", err
		}
		b, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		return string(b), nil
	}
	for _, ip := range [][4]byte{{192, 0, 2, 10}, {198, 51, 100, 99}} {
		body, err := get(ip)
		if err != nil || body != "sni=mapped.test host=mapped.test" {
			t.Fatalf("via %v: %q %v", ip, body, err)
		}
	}
	mu.Lock()
	for _, d := range dialed {
		if strings.HasPrefix(d, "198.51.100.99") {
			t.Fatalf("the cached address was dialed: %v", dialed)
		}
	}
	mu.Unlock()
	var got []*flow.Flow
	for i := 0; i < 100 && len(got) < 2; i++ {
		got = got[:0]
		svc.Current().Store.Flush()
		svc.Current().Store.Scan("done = 1 AND host = 'mapped.test'", nil, true, func(f *flow.Flow) bool { got = append(got, f); return true })
		time.Sleep(20 * time.Millisecond)
	}
	if len(got) != 2 || !hasFlag(got[0], "hosts") || !hasFlag(got[1], "hosts") {
		t.Fatalf("flows: %+v", got)
	}

	// offline: DNS fails, connections are refused
	if _, err := svc.SetConditions(netsim.Profile{Preset: "offline"}); err != nil {
		t.Fatal(err)
	}
	if m := dnsAsk(t, phone, "mapped.test."); m.RCode != dnsmessage.RCodeServerFailure {
		t.Fatalf("offline DNS: %+v", m.Header)
	}
	if _, err := get([4]byte{192, 0, 2, 10}); err == nil {
		t.Fatal("offline: the connection should be refused")
	}
	svc.SetConditions(netsim.Profile{Preset: "off"})
	if body, err := get([4]byte{192, 0, 2, 10}); err != nil || !strings.HasPrefix(body, "sni=") {
		t.Fatalf("back online: %q %v", body, err)
	}
}

// remoteConn reports another remote address (the one the engine dialed).
type remoteConn struct {
	net.Conn
	remote net.Addr
}

func (c remoteConn) RemoteAddr() net.Addr { return c.remote }

func hasFlag(f *flow.Flow, flag string) bool {
	for _, x := range f.Flags {
		if x == flag {
			return true
		}
	}
	return false
}
