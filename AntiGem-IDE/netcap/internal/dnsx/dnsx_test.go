package dnsx

import (
	"context"
	"net"
	"net/netip"
	"testing"

	"golang.org/x/net/dns/dnsmessage"

	"antigem/netcap/internal/flow"
)

func query(t *testing.T, name string, typ dnsmessage.Type) []byte {
	t.Helper()
	b := dnsmessage.NewBuilder(nil, dnsmessage.Header{ID: 42, RecursionDesired: true})
	b.StartQuestions()
	b.Question(dnsmessage.Question{Name: dnsmessage.MustNewName(name), Type: typ, Class: dnsmessage.ClassINET})
	q, err := b.Finish()
	if err != nil {
		t.Fatal(err)
	}
	return q
}

func TestHostsAndOffline(t *testing.T) {
	asked := 0
	var recs []flow.DNS
	offline := false
	f := &Forwarder{Names: NewNames(10),
		Dial: func(ctx context.Context, network, addr string) (net.Conn, error) {
			asked++
			return nil, &net.OpError{Op: "dial", Err: net.UnknownNetworkError("none in tests")}
		},
		Record: func(d flow.DNS) { recs = append(recs, d) },
		Hosts: func(name string) (netip.Addr, bool) {
			switch name {
			case "api.example.com":
				return netip.MustParseAddr("192.168.1.10"), true
			case "v6.example.com":
				return netip.MustParseAddr("fd00::7"), true
			}
			return netip.Addr{}, false
		},
		Offline: func() bool { return offline },
	}
	dst := netip.MustParseAddrPort("10.111.222.53:53")
	ask := func(name string, typ dnsmessage.Type) dnsmessage.Message {
		t.Helper()
		reply, err := f.Exchange(context.Background(), query(t, name, typ), dst, false, "com.app")
		if err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		var m dnsmessage.Message
		if err := m.Unpack(reply); err != nil {
			t.Fatal(err)
		}
		if m.ID != 42 || !m.Response || len(m.Questions) != 1 {
			t.Fatalf("bad reply %+v", m.Header)
		}
		return m
	}
	m := ask("API.example.com.", dnsmessage.TypeA)
	if m.RCode != dnsmessage.RCodeSuccess || len(m.Answers) != 1 || m.Answers[0].Header.TTL != HostsTTL ||
		m.Answers[0].Body.(*dnsmessage.AResource).A != [4]byte{192, 168, 1, 10} {
		t.Fatalf("A: %+v", m)
	}
	if f.Names.Get(netip.MustParseAddr("192.168.1.10")) != "api.example.com" {
		t.Fatal("the answered address must map back to the name")
	}
	if m := ask("api.example.com.", dnsmessage.TypeAAAA); m.RCode != dnsmessage.RCodeSuccess || len(m.Answers) != 0 {
		t.Fatalf("AAAA of an IPv4 entry: %+v", m)
	}
	if m := ask("api.example.com.", dnsmessage.Type(65)); m.RCode != dnsmessage.RCodeSuccess || len(m.Answers) != 0 {
		t.Fatalf("HTTPS record of a listed name: %+v", m)
	}
	m = ask("v6.example.com.", dnsmessage.TypeAAAA)
	if len(m.Answers) != 1 || netip.AddrFrom16(m.Answers[0].Body.(*dnsmessage.AAAAResource).AAAA).String() != "fd00::7" {
		t.Fatalf("AAAA: %+v", m)
	}
	if asked != 0 {
		t.Fatalf("listed names must not go upstream (%d asked)", asked)
	}
	offline = true
	if m := ask("api.example.com.", dnsmessage.TypeA); m.RCode != dnsmessage.RCodeServerFailure || len(m.Answers) != 0 {
		t.Fatalf("offline: %+v", m)
	}
	if asked != 0 {
		t.Fatal("offline must not ask upstream")
	}
	if len(recs) != 5 || recs[0].Answers[0] != "192.168.1.10 (hosts)" || recs[0].App != "com.app" || recs[4].RCode != "offline" {
		t.Fatalf("records: %+v", recs)
	}
}
