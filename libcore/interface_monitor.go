package libcore

import (
	"net"
	"sync"

	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/control"
	"github.com/sagernet/sing/common/x/list"
)

var (
	_ tun.DefaultInterfaceMonitor = (*interfaceMonitorStub)(nil)
	// Non-nil synthetic default interface prevents sing-box v1.14 NetworkManager from
	// entering permanent NetworkPause() at StartStatePostStart (which would bring down
	// WireGuard endpoints and stall URLTest groups). Actual socket protection is handled
	// via PlatformInterface.AutoDetectInterfaceControl (VpnService.protect).
	defaultAndroidInterface = &control.Interface{
		Index: 1,
		Name:  "default",
		Flags: net.FlagUp,
	}
)

type interfaceMonitorStub struct {
	access       sync.Mutex
	myInterfaces []string
}

func (s *interfaceMonitorStub) Start() error {
	return nil
}

func (s *interfaceMonitorStub) Close() error {
	return nil
}

func (s *interfaceMonitorStub) DefaultInterface() *control.Interface {
	return defaultAndroidInterface
}

func (s *interfaceMonitorStub) OverrideAndroidVPN() bool {
	return false
}

func (s *interfaceMonitorStub) AndroidVPNEnabled() bool {
	return false
}

func (s *interfaceMonitorStub) RegisterCallback(callback tun.DefaultInterfaceUpdateCallback) *list.Element[tun.DefaultInterfaceUpdateCallback] {
	return nil
}

func (s *interfaceMonitorStub) UnregisterCallback(element *list.Element[tun.DefaultInterfaceUpdateCallback]) {
}

func (s *interfaceMonitorStub) RegisterMyInterface(interfaceName string) {
	s.access.Lock()
	defer s.access.Unlock()
	s.myInterfaces = append(s.myInterfaces, interfaceName)
}

func (s *interfaceMonitorStub) MyInterfaces() []string {
	s.access.Lock()
	defer s.access.Unlock()
	out := make([]string, len(s.myInterfaces))
	copy(out, s.myInterfaces)
	return out
}
