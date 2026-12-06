//go:build !linux

package transparent

import (
	"errors"
	"net"
	"net/netip"
)

// OriginalDst needs Linux's conntrack (Android root mode); elsewhere there is nothing to read.
func OriginalDst(net.Conn) (netip.AddrPort, error) {
	return netip.AddrPort{}, errors.New("transparent capture works only on Linux / Android")
}
