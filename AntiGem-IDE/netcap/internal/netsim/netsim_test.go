package netsim

import (
	"net"
	"path/filepath"
	"testing"
	"time"
)

func TestResolve(t *testing.T) {
	for _, bad := range []Profile{{Preset: "5g"}, {Preset: "custom", LatencyMs: 10001}, {Preset: "custom", DownKbps: -1},
		{Preset: "custom", UpKbps: MaxKbps + 1}, {Preset: "custom", LossPct: 51}, {Preset: "custom", LossPct: -0.5}} {
		if _, err := Resolve(bad); err == nil {
			t.Errorf("%+v should fail", bad)
		}
	}
	p, err := Resolve(Profile{Preset: "3g", LatencyMs: 1})
	if err != nil || p != (Profile{Preset: "3g", LatencyMs: 560, DownKbps: 1440, UpKbps: 675}) {
		t.Fatalf("3g: %+v %v", p, err)
	}
	if p, _ := Resolve(Profile{}); p.Preset != "off" {
		t.Fatalf("empty: %+v", p)
	}
}

func TestSimSaveOfflineAndBandwidth(t *testing.T) {
	path := filepath.Join(t.TempDir(), "conditions.json")
	s := New(path)
	if s.On() || s.Offline() || s.Latency() != 0 || s.Drop() {
		t.Fatal("a new sim must be off")
	}
	if _, err := s.Set(Profile{Preset: "custom", LatencyMs: 50, DownKbps: 800, LossPct: 50}); err != nil {
		t.Fatal(err)
	}
	if got := New(path).Get(); got.LatencyMs != 50 || got.DownKbps != 800 || got.Preset != "custom" {
		t.Fatalf("not saved: %+v", got)
	}
	drops := 0
	for i := 0; i < 4000; i++ {
		if s.Drop() {
			drops++
		}
	}
	if drops < 1700 || drops > 2300 {
		t.Fatalf("50%% loss dropped %d of 4000", drops)
	}
	// 800 kbit/s = 100 KB/s: 60 KB take about 0.55 s (the first 5 KB are the burst)
	t0 := time.Now()
	for i := 0; i < 60; i++ {
		s.Wait(true, 1024)
	}
	if d := time.Since(t0); d < 400*time.Millisecond || d > 1500*time.Millisecond {
		t.Fatalf("60 KB at 100 KB/s took %s", d)
	}
	// offline closes the open connections
	a, b := net.Pipe()
	defer b.Close()
	w := s.Wrap(a)
	if s.Open() != 1 {
		t.Fatalf("open: %d", s.Open())
	}
	if _, err := s.Set(Profile{Preset: "offline"}); err != nil {
		t.Fatal(err)
	}
	if s.Open() != 0 || !s.Offline() {
		t.Fatalf("offline: %d open", s.Open())
	}
	if _, err := w.Write([]byte("x")); err == nil {
		t.Fatal("a closed connection must not write")
	}
	var nilSim *Sim
	if nilSim.On() || nilSim.Offline() || nilSim.Drop() || nilSim.Latency() != 0 || nilSim.Get().Preset != "off" {
		t.Fatal("a nil sim is off")
	}
	if c := nilSim.Wrap(b); c != b {
		t.Fatal("a nil sim does not wrap")
	}
}
