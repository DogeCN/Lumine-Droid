//go:build unix

package fdbased

import (
	"fmt"
	"strconv"

	"gvisor.dev/gvisor/pkg/tcpip/stack"

	"github.com/xjasonlyu/tun2socks/v2/core/device"
)

const defaultMTU = 1500

type FD struct {
	stack.LinkEndpoint

	fd  int
	mtu uint32
}

func Open(name string, mtu uint32, offset int) (device.Device, error) {
	fd, err := strconv.Atoi(name)
	if err != nil {
		return nil, fmt.Errorf("cannot open fd: %s", name)
	}
	if mtu == 0 {
		mtu = defaultMTU
	}
	return open(fd, mtu, offset)
}

func (f *FD) Type() string {
	return Driver
}

func (f *FD) Name() string {
	return strconv.Itoa(f.fd)
}

func (f *FD) Close() {
	defer f.LinkEndpoint.Close()
	// Deliberately do not close f.fd here. The fd is a
	// bionic-tracked dup owned by the host app, which closes it
	// exactly once after engine stop. A raw close here bypasses
	// Android fdsan bookkeeping: when the number is later reused
	// by a tracked allocation, fdsan aborts the process with a
	// spurious double-close (observed as silent death on VPN
	// stop). Standalone CLI use leaks the fd until exit, which
	// is harmless there.
}

var _ device.Device = (*FD)(nil)
