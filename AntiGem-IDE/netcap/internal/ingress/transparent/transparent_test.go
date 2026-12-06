package transparent

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"antigem/netcap/internal/flow"
	"antigem/netcap/internal/service"
)

// newService: a capture of com.example.app whose upstream dials are mapped by dial.
func newService(t *testing.T, dial func(ctx context.Context, network, addr string) (net.Conn, error)) *service.Service {
	t.Helper()
	svc, err := service.New(service.Options{DataDir: t.TempDir(), Dial: dial})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(svc.Close)
	svc.SetCaptureApps(true, []string{"com.example.app"}, "root")
	return svc
}

func doneFlows(svc *service.Service) []*flow.Flow {
	sess := svc.Current()
	sess.Store.Flush()
	var out []*flow.Flow
	sess.Store.Scan("done = 1", nil, true, func(f *flow.Flow) bool { out = append(out, f); return true })
	return out
}

// A redirected connection goes through the engine to its original destination and is recorded with the app of
// the port it came in on.
func TestRedirectedConnection(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprintf(w, "hello %s", r.URL.Path)
	}))
	defer srv.Close()
	public := netip.MustParseAddrPort("192.0.2.10:80") // where the app was going (TEST-NET-1)
	var dialed atomic.Value
	svc := newService(t, func(ctx context.Context, network, addr string) (net.Conn, error) {
		dialed.Store(addr)
		if addr == public.String() {
			addr = srv.Listener.Addr().String()
		}
		var d net.Dialer
		return d.DialContext(ctx, network, addr)
	})
	tr, err := Start(context.Background(), Config{
		Engine:  svc.Engine,
		Groups:  []Group{{UID: 10234, Apps: []string{"com.example.app"}}, {UID: 10235, Apps: []string{"com.other.app"}}},
		OrigDst: func(net.Conn) (netip.AddrPort, error) { return public, nil },
	})
	if err != nil {
		t.Fatal(err)
	}
	defer tr.Close()
	ports := tr.Ports()
	if len(ports) != 2 || ports[0].UID != 10234 || ports[1].UID != 10235 || ports[0].Port == ports[1].Port || ports[0].Port == 0 {
		t.Fatalf("ports %+v", ports)
	}
	c, err := net.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", ports[0].Port))
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	fmt.Fprintf(c, "GET /x HTTP/1.1\r\nHost: api.example.test\r\nConnection: close\r\n\r\n")
	resp, err := http.ReadResponse(bufio.NewReader(c), nil)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if string(body) != "hello /x" {
		t.Fatalf("body %q", body)
	}
	if dialed.Load() != public.String() {
		t.Fatalf("the engine dialed %v, want the original destination %s", dialed.Load(), public)
	}
	var fs []*flow.Flow
	for deadline := time.Now().Add(5 * time.Second); time.Now().Before(deadline); time.Sleep(20 * time.Millisecond) {
		if fs = doneFlows(svc); len(fs) > 0 {
			break
		}
	}
	if len(fs) != 1 {
		t.Fatalf("want 1 flow, have %d", len(fs))
	}
	f := fs[0]
	if f.App != "com.example.app" || f.UID != 10234 || f.Host != "api.example.test" || f.Path != "/x" || f.Status != 200 || f.Port != 80 {
		t.Fatalf("flow %+v", f)
	}
}

// A connection to the port that wasn't redirected (its original destination is the port itself, or there is none)
// is closed without dialing anything.
func TestDirectConnectionRefused(t *testing.T) {
	var dials atomic.Int32
	svc := newService(t, func(ctx context.Context, network, addr string) (net.Conn, error) {
		dials.Add(1)
		return nil, fmt.Errorf("must not dial %s", addr)
	})
	tr, err := Start(context.Background(), Config{Engine: svc.Engine, Groups: []Group{{UID: 10234, Apps: []string{"com.example.app"}}}})
	if err != nil {
		t.Fatal(err)
	}
	defer tr.Close()
	c, err := net.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", tr.Ports()[0].Port))
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	fmt.Fprintf(c, "GET / HTTP/1.1\r\nHost: x\r\n\r\n")
	c.SetReadDeadline(time.Now().Add(3 * time.Second))
	n, err := c.Read(make([]byte, 64))
	if n != 0 || err == nil || strings.Contains(err.Error(), "timeout") {
		t.Fatalf("want the connection closed at once, got %d bytes, %v", n, err)
	}
	if dials.Load() != 0 {
		t.Fatalf("dialed %d times", dials.Load())
	}
	if fs := doneFlows(svc); len(fs) != 0 {
		t.Fatalf("recorded %d flows", len(fs))
	}
}

func TestUsable(t *testing.T) {
	for s, want := range map[string]bool{
		"93.184.216.34:443": true, "[2606:2800:220:1::1]:443": true, "192.168.1.71:18080": true,
		"127.0.0.1:41234": false, "[::1]:41234": false, "[::ffff:127.0.0.1]:80": false, "0.0.0.0:80": false,
		"93.184.216.34:0": false, "224.0.0.1:80": false,
	} {
		if got := usable(netip.MustParseAddrPort(s)); got != want {
			t.Errorf("usable(%s) = %v, want %v", s, got, want)
		}
	}
}

// Close stops the accept loops; a listener that fails by itself is reported once.
func TestCloseAndFail(t *testing.T) {
	svc := newService(t, nil)
	failed := make(chan error, 2)
	tr, err := Start(context.Background(), Config{Engine: svc.Engine, Groups: []Group{{UID: 1, Apps: []string{"a"}}},
		OnFail: func(err error) { failed <- err }})
	if err != nil {
		t.Fatal(err)
	}
	tr.lns[0].Close() // as if the listener broke
	select {
	case err := <-failed:
		if !strings.Contains(err.Error(), "uid 1") {
			t.Fatal(err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("no failure reported")
	}
	tr.Close()
	tr.Wait()
	tr.Close() // twice is fine
	tr2, err := Start(context.Background(), Config{Engine: svc.Engine, Groups: []Group{{UID: 1}}, OnFail: func(err error) { failed <- err }})
	if err != nil {
		t.Fatal(err)
	}
	port := tr2.Ports()[0].Port
	tr2.Close()
	tr2.Wait()
	select {
	case err := <-failed:
		t.Fatalf("Close reported a failure: %v", err)
	default:
	}
	if c, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", port), time.Second); err == nil {
		c.Close()
		t.Fatal("still listening after Close")
	}
}
