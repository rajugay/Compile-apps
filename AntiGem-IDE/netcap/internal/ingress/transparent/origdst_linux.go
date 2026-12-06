package transparent

import (
	"encoding/binary"
	"errors"
	"net"
	"net/netip"
	"unsafe"

	"golang.org/x/sys/unix"
)

// SO_ORIGINAL_DST (IPv4, level SOL_IP) and IP6T_SO_ORIGINAL_DST (IPv6, level SOL_IPV6) are both 80.
const soOriginalDst = 80

// OriginalDst reads where a connection redirected by iptables (nat REDIRECT / DNAT) was going, from conntrack. No
// root is needed. A connection that wasn't redirected reports its own local address (or an error without conntrack).
func OriginalDst(c net.Conn) (netip.AddrPort, error) {
	tc, ok := c.(*net.TCPConn)
	if !ok {
		return netip.AddrPort{}, errors.New("not a TCP connection")
	}
	rc, err := tc.SyscallConn()
	if err != nil {
		return netip.AddrPort{}, err
	}
	la, _ := tc.LocalAddr().(*net.TCPAddr)
	v6 := la != nil && la.IP.To4() == nil
	var out netip.AddrPort
	var gerr error
	if err := rc.Control(func(fd uintptr) {
		var buf [28]byte // sockaddr_in6; sockaddr_in is 16
		level, size := unix.SOL_IP, 16
		if v6 {
			level, size = unix.SOL_IPV6, 28
		}
		l := uint32(size)
		_, _, e := unix.Syscall6(unix.SYS_GETSOCKOPT, fd, uintptr(level), soOriginalDst,
			uintptr(unsafe.Pointer(&buf[0])), uintptr(unsafe.Pointer(&l)), 0)
		if e != 0 {
			gerr = e
			return
		}
		port := binary.BigEndian.Uint16(buf[2:4])
		if v6 {
			if l < 24 {
				gerr = errors.New("short IPv6 address")
				return
			}
			out = netip.AddrPortFrom(netip.AddrFrom16([16]byte(buf[8:24])), port)
		} else {
			if l < 8 {
				gerr = errors.New("short IPv4 address")
				return
			}
			out = netip.AddrPortFrom(netip.AddrFrom4([4]byte(buf[4:8])), port)
		}
	}); err != nil {
		return netip.AddrPort{}, err
	}
	return out, gerr
}
