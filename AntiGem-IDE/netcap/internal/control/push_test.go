package control

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"math/rand"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"

	"antigem/netcap/internal/ingress/proxy"
	"antigem/netcap/internal/service"
)

// connect sets up the engine end and the fake app end of a control channel.
func connect(t *testing.T) (*Client, *fakeApp) {
	t.Helper()
	name := fmt.Sprintf("netcap-test-%d", rand.Int63())
	ln, err := net.ListenUnix("unix", &net.UnixAddr{Name: "@" + name, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	type dialRes struct {
		c   *Client
		err error
	}
	done := make(chan dialRes, 1)
	go func() {
		c, err := Dial(context.Background(), name, "tok", "test")
		done <- dialRes{c, err}
	}()
	conn, err := ln.AcceptUnix()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	app := &fakeApp{t: t, conn: conn, r: bufio.NewReader(conn)}
	app.read() // hello
	app.write(map[string]any{"type": "ca_none"}, -1)
	app.read() // ca_new
	res := <-done
	if res.err != nil {
		t.Fatal(res.err)
	}
	return res.c, app
}

// TestPausedPushAndFacts: the app hears about paused flows (and their count in stats), and device facts reach the
// privacy report.
func TestPausedPushAndFacts(t *testing.T) {
	c, app := connect(t)
	svc, err := service.New(service.Options{DataDir: t.TempDir(), CA: c.CA(), Platform: c})
	if err != nil {
		t.Fatal(err)
	}
	defer svc.Close()
	c.Attach(svc)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go c.Run(ctx)
	svc.SetCaptureApps(true, nil, "vpn")

	app.write(map[string]any{"type": "device_facts", "ad_id": "38400000-8cf0-11bd-b23e-10b96e40000d", "model": "Pixel 8",
		"android_ids": map[string]string{"com.x": "9774d56d682e549c"}, "packages": []string{"com.a.b"}}, -1)
	for i := 0; i < 100; i++ {
		if _, text, _ := svc.Privacy("", ""); !strings.Contains(text, "no device facts") {
			break
		}
		if i == 99 {
			t.Fatal("the device facts did not arrive")
		}
		time.Sleep(10 * time.Millisecond)
	}

	px := &proxy.Server{Engine: svc.Engine, Addr: "127.0.0.1:0"}
	if err := px.Listen(); err != nil {
		t.Fatal(err)
	}
	go px.Serve(ctx)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, "ok") }))
	defer srv.Close()
	if _, err := svc.BreakNext("path:/p", "request", 2, 30); err != nil {
		t.Fatal(err)
	}
	pu, _ := url.Parse("http://" + px.Addr)
	client := &http.Client{Transport: &http.Transport{Proxy: http.ProxyURL(pu)}, Timeout: 10 * time.Second}
	got := make(chan string, 2)
	for i := 0; i < 2; i++ {
		go func() {
			resp, err := client.Get(srv.URL + "/p")
			if err != nil {
				got <- err.Error()
				return
			}
			b, _ := io.ReadAll(resp.Body)
			resp.Body.Close()
			got <- string(b)
		}()
	}
	// one message for both (they pause within the debounce), the newest first; stats carry the count too
	var paused map[string]any
	statsPaused := -1.0
	deadline := time.Now().Add(8 * time.Second)
	for (paused == nil || statsPaused < 0) && time.Now().Before(deadline) {
		m := app.read()
		switch m["type"] {
		case "paused":
			if m["count"].(float64) == 2 {
				paused = m
			}
		case "stats":
			if v, ok := m["paused"].(float64); ok && v == 2 {
				statsPaused = v
			}
		}
	}
	if paused == nil || statsPaused != 2 {
		t.Fatalf("paused push %v, stats paused %v", paused, statsPaused)
	}
	items := paused["items"].([]any)
	first, second := items[0].(map[string]any), items[1].(map[string]any)
	if len(items) != 2 || first["phase"] != "request" || first["method"] != "GET" || !strings.HasSuffix(first["url"].(string), "/p") ||
		first["expires_ms"].(float64) < float64(time.Now().Add(20*time.Second).UnixMilli()) || first["id"].(string) <= second["id"].(string) {
		t.Fatalf("items: %v", items)
	}
	for _, it := range items {
		if err := svc.Resolve(it.(map[string]any)["id"].(string), service.Decision{Action: "continue"}); err != nil {
			t.Fatal(err)
		}
	}
	for i := 0; i < 2; i++ {
		if b := <-got; b != "ok" {
			t.Fatalf("app got %q", b)
		}
	}
	for time.Now().Before(deadline) {
		m := app.read()
		if m["type"] == "paused" && m["count"].(float64) == 0 {
			if l, ok := m["items"].([]any); !ok || len(l) != 0 {
				t.Fatalf("empty push: %v", m)
			}
			return
		}
	}
	t.Fatal("no push after the paused flows continued")
}
