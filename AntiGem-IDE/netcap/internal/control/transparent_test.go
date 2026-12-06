package control

import (
	"bufio"
	"context"
	"fmt"
	"math/rand"
	"net"
	"testing"
	"time"

	"antigem/netcap/internal/service"
)

// connectApp opens a control channel to a fake app and runs it.
func connectApp(t *testing.T) (*Client, *fakeApp, *service.Service) {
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
	app := &fakeApp{t: t, conn: conn, r: bufio.NewReader(conn)}
	app.read() // hello
	app.write(map[string]any{"type": "ca_none"}, -1)
	app.read() // ca_new
	res := <-done
	if res.err != nil {
		t.Fatal(res.err)
	}
	svc, err := service.New(service.Options{DataDir: t.TempDir(), CA: res.c.CA(), Platform: res.c})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(svc.Close)
	res.c.Attach(svc)
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	go res.c.Run(ctx)
	return res.c, app, svc
}

func (a *fakeApp) reply(id float64) map[string]any {
	a.t.Helper()
	for {
		m := a.read()
		if m["type"] == "reply" && m["id"] == id {
			return m
		}
	}
}

// Root mode: the app asks for one port per uid, the engine listens there and says the capture runs in mode "root";
// transparent_stop closes the ports.
func TestTransparentMessages(t *testing.T) {
	c, app, svc := connectApp(t)
	app.write(map[string]any{"type": "transparent", "id": 7, "v6": false, "groups": []map[string]any{
		{"uid": 10234, "apps": []string{"com.a"}}, {"uid": 10235, "apps": []string{"com.b", "com.c"}}}}, -1)
	rep := app.reply(7)
	if rep["error"] != nil {
		t.Fatalf("reply: %v", rep)
	}
	ports, _ := rep["ports"].([]any)
	if len(ports) != 2 {
		t.Fatalf("ports: %v", rep["ports"])
	}
	var nums []int
	for i, p := range ports {
		m := p.(map[string]any)
		if int(m["uid"].(float64)) != 10234+i || m["port"].(float64) == 0 {
			t.Fatalf("port %d: %v", i, m)
		}
		nums = append(nums, int(m["port"].(float64)))
	}
	ci := svc.CaptureInfo()
	if !ci.On || ci.Mode != "root" || len(ci.Apps) != 3 {
		t.Fatalf("capture: %+v", ci)
	}
	conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", nums[1]), time.Second)
	if err != nil {
		t.Fatalf("not listening: %v", err)
	}
	conn.Close()

	// starting again replaces the old listeners
	app.write(map[string]any{"type": "transparent", "id": 8, "groups": []map[string]any{{"uid": 10234, "apps": []string{"com.a"}}}}, -1)
	if rep := app.reply(8); rep["error"] != nil || len(rep["ports"].([]any)) != 1 {
		t.Fatalf("second start: %v", rep)
	}
	if ci := svc.CaptureInfo(); len(ci.Apps) != 1 || ci.Mode != "root" {
		t.Fatalf("capture after the second start: %+v", ci)
	}
	if conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", nums[1]), time.Second); err == nil {
		conn.Close()
		t.Fatal("the old port still listens")
	}

	app.write(map[string]any{"type": "transparent_stop"}, -1)
	for deadline := time.Now().Add(3 * time.Second); svc.CaptureInfo().On && time.Now().Before(deadline); {
		time.Sleep(10 * time.Millisecond)
	}
	if svc.CaptureInfo().On {
		t.Fatal("capture still on after transparent_stop")
	}
	c.tmu.Lock()
	tr := c.tr
	c.tmu.Unlock()
	if tr != nil {
		t.Fatal("listeners still open")
	}

	// no apps: refused
	app.write(map[string]any{"type": "transparent", "id": 9, "groups": []map[string]any{}}, -1)
	if rep := app.reply(9); rep["error"] == nil {
		t.Fatalf("want an error: %v", rep)
	}
}
