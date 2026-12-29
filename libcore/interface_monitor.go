package libcore

import (
	"sync"
	"sync/atomic"

	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/control"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	"github.com/sagernet/sing/common/x/list"
)

var (
	_ tun.DefaultInterfaceMonitor = (*platformDefaultInterfaceMonitor)(nil)
	_ InterfaceUpdateListener     = (*platformDefaultInterfaceMonitor)(nil)

	nextInterfaceMonitorID atomic.Int64
)

type platformDefaultInterfaceMonitor struct {
	id       int64
	platform *boxPlatformInterfaceWrapper
	logger   logger.Logger

	// updateAccess serializes UpdateDefaultInterface calls and lets Close() drain any
	// in-flight UpdateInterfaces() before sing-box tears down timers/loggers.
	updateAccess sync.Mutex

	access                      sync.Mutex
	callbacks                   list.List[tun.DefaultInterfaceUpdateCallback]
	myInterfaces                []string
	defaultInterfaceInitialized bool
	started                     bool
	closed                      atomic.Bool
}

func newPlatformDefaultInterfaceMonitor(platform *boxPlatformInterfaceWrapper, l logger.Logger) *platformDefaultInterfaceMonitor {
	return &platformDefaultInterfaceMonitor{
		id:       nextInterfaceMonitorID.Add(1),
		platform: platform,
		logger:   l,
	}
}

func (m *platformDefaultInterfaceMonitor) ID() int64 {
	return m.id
}

func (m *platformDefaultInterfaceMonitor) Start() error {
	if m.closed.Load() {
		return nil
	}
	m.access.Lock()
	if m.started {
		m.access.Unlock()
		return nil
	}
	m.started = true
	m.access.Unlock()

	if m.platform == nil || m.platform.iif == nil {
		return nil
	}
	if err := m.platform.iif.StartDefaultInterfaceMonitor(m); err != nil {
		m.access.Lock()
		m.started = false
		m.access.Unlock()
		return err
	}
	return nil
}

func (m *platformDefaultInterfaceMonitor) Close() error {
	if !m.closed.CompareAndSwap(false, true) {
		return nil
	}

	// Drain any in-flight UpdateDefaultInterface() before clearing callbacks or
	// letting sing-box stop environmentUpdateTimer and close LogFactory.
	m.updateAccess.Lock()
	m.updateAccess.Unlock()

	m.access.Lock()
	wasStarted := m.started
	m.started = false
	m.callbacks.Init()
	m.access.Unlock()

	if wasStarted && m.platform != nil && m.platform.iif != nil {
		return m.platform.iif.CloseDefaultInterfaceMonitor(m)
	}
	return nil
}

func (m *platformDefaultInterfaceMonitor) DefaultInterface() *control.Interface {
	if m.platform == nil {
		return nil
	}
	return m.platform.getDefaultInterface()
}

func (m *platformDefaultInterfaceMonitor) OverrideAndroidVPN() bool {
	return false
}

func (m *platformDefaultInterfaceMonitor) AndroidVPNEnabled() bool {
	return false
}

func (m *platformDefaultInterfaceMonitor) RegisterCallback(callback tun.DefaultInterfaceUpdateCallback) *list.Element[tun.DefaultInterfaceUpdateCallback] {
	if callback == nil || m.closed.Load() {
		return nil
	}
	m.access.Lock()
	defer m.access.Unlock()
	if m.closed.Load() {
		return nil
	}
	return m.callbacks.PushBack(callback)
}

func (m *platformDefaultInterfaceMonitor) UnregisterCallback(element *list.Element[tun.DefaultInterfaceUpdateCallback]) {
	if element == nil {
		return
	}
	m.access.Lock()
	defer m.access.Unlock()
	m.callbacks.Remove(element)
}

func (m *platformDefaultInterfaceMonitor) RegisterMyInterface(interfaceName string) {
	if interfaceName == "" {
		return
	}
	m.access.Lock()
	exists := false
	for _, existing := range m.myInterfaces {
		if existing == interfaceName {
			exists = true
			break
		}
	}
	if !exists {
		m.myInterfaces = append(m.myInterfaces, interfaceName)
	}
	m.access.Unlock()

	if m.platform != nil {
		m.platform.setMyTunName(interfaceName)
	}
}

func (m *platformDefaultInterfaceMonitor) MyInterfaces() []string {
	m.access.Lock()
	defer m.access.Unlock()
	out := make([]string, len(m.myInterfaces))
	copy(out, m.myInterfaces)
	return out
}

func (m *platformDefaultInterfaceMonitor) UpdateDefaultInterface(interfaceName string, interfaceIndex32 int32, isExpensive bool, isConstrained bool, resetNetwork bool) {
	if m.closed.Load() || m.platform == nil {
		return
	}

	m.updateAccess.Lock()
	if m.closed.Load() {
		m.updateAccess.Unlock()
		return
	}
	nm := m.platform.getNetworkManager()
	if nm == nil {
		m.updateAccess.Unlock()
		return
	}

	// Record target interface identity & network flags BEFORE UpdateInterfaces()
	// so NetworkInterfaces() immediately reflects Expensive/Constrained on the new default.
	m.platform.setDefaultMeta(interfaceName, int(interfaceIndex32), isExpensive, isConstrained)

	if err := nm.UpdateInterfaces(); err != nil && m.logger != nil {
		m.logger.Error(E.Cause(err, "update interfaces"))
	}

	if m.closed.Load() {
		m.updateAccess.Unlock()
		return
	}

	var (
		nextInterface *control.Interface
		callbacks     []tun.DefaultInterfaceUpdateCallback
	)

	if interfaceIndex32 < 0 || interfaceName == "" {
		oldInterface := m.platform.swapDefaultInterface(nil)
		m.access.Lock()
		if !m.closed.Load() {
			wasInitialized := m.defaultInterfaceInitialized
			m.defaultInterfaceInitialized = true
			if !wasInitialized || oldInterface != nil {
				callbacks = m.callbacks.Array()
			}
		}
		m.access.Unlock()
		m.updateAccess.Unlock()

		for _, callback := range callbacks {
			if m.closed.Load() {
				return
			}
			callback(nil, 0)
		}
		return
	}

	newInterface, err := nm.InterfaceFinder().ByIndex(int(interfaceIndex32))
	if err != nil {
		newInterface, err = nm.InterfaceFinder().ByName(interfaceName)
	}
	if err != nil {
		m.updateAccess.Unlock()
		if m.logger != nil {
			m.logger.Error(E.Cause(err, "find updated interface: ", interfaceName))
		}
		return
	}

	oldInterface := m.platform.swapDefaultInterface(newInterface)
	nextInterface = newInterface

	m.access.Lock()
	if !m.closed.Load() {
		wasInitialized := m.defaultInterfaceInitialized
		m.defaultInterfaceInitialized = true
		changed := !wasInitialized || tun.InterfaceChanged(oldInterface, newInterface)
		// Always dispatch on initial setup or nil -> non-nil recovery (NetworkWake).
		// On non-nil -> non-nil interface changes, honor the user's resetNetwork preference.
		if changed && (resetNetwork || !wasInitialized || oldInterface == nil) {
			callbacks = m.callbacks.Array()
		}
	}
	m.access.Unlock()
	m.updateAccess.Unlock()

	for _, callback := range callbacks {
		if m.closed.Load() {
			return
		}
		callback(nextInterface, 0)
	}
}
