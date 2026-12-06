package tun

import (
	"path/filepath"
	"testing"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"

	"antigem/netcap/internal/netsim"
)

type countDispatcher struct{ n int }

func (d *countDispatcher) DeliverNetworkPacket(tcpip.NetworkProtocolNumber, *stack.PacketBuffer) {
	d.n++
}
func (d *countDispatcher) DeliverLinkPacket(tcpip.NetworkProtocolNumber, *stack.PacketBuffer) {}

// TestLossyLink: the simulated loss drops that share of the packets from the apps before the stack sees them.
func TestLossyLink(t *testing.T) {
	sim := netsim.New(filepath.Join(t.TempDir(), "c.json"))
	l := newLossy(channel.New(16, 1500, ""), sim)
	d := &countDispatcher{}
	l.Attach(d)
	deliver := func(n int) {
		for i := 0; i < n; i++ {
			pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{})
			l.DeliverNetworkPacket(ipv4.ProtocolNumber, pkt)
			pkt.DecRef()
		}
	}
	deliver(1000)
	if d.n != 1000 || l.dropped.Load() != 0 {
		t.Fatalf("no loss: %d delivered, %d dropped", d.n, l.dropped.Load())
	}
	sim.Set(netsim.Profile{Preset: "custom", LossPct: 30})
	d.n = 0
	deliver(4000)
	if d.n < 2600 || d.n > 3000 || int(l.dropped.Load())+d.n != 4000 {
		t.Fatalf("30%% loss: %d of 4000 delivered, %d dropped", d.n, l.dropped.Load())
	}
}
