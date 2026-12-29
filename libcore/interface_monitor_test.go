package libcore

import (
	"encoding/json"
	"net/netip"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/route/rule"
	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/control"
)

type mockNetworkPlatform struct {
	mu         sync.Mutex
	listener   InterfaceUpdateListener
	startCalls int
	closeCalls int
	interfaces []platformNetworkInterfaceJSON
	wifiState  string
}

func (m *mockNetworkPlatform) AutoDetectInterfaceControl(fd int32) error { return nil }
func (m *mockNetworkPlatform) OpenTun(singTunOptionsJson, tunPlatformOptionsJson string) (int, error) {
	return 0, nil
}
func (m *mockNetworkPlatform) UseProcFS() bool { return false }
func (m *mockNetworkPlatform) FindConnectionOwner(int32, string, int32, string, int32) (int32, error) {
	return -1, nil
}
func (m *mockNetworkPlatform) PackageNameByUid(int32) (string, error) { return "", nil }
func (m *mockNetworkPlatform) UIDByPackageName(string) (int32, error) { return 0, nil }
func (m *mockNetworkPlatform) WIFIState() string {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.wifiState
}

func (m *mockNetworkPlatform) StartDefaultInterfaceMonitor(listener InterfaceUpdateListener) error {
	m.mu.Lock()
	m.listener = listener
	m.startCalls++
	ifaces := append([]platformNetworkInterfaceJSON(nil), m.interfaces...)
	m.mu.Unlock()

	if len(ifaces) > 0 {
		first := ifaces[0]
		listener.UpdateDefaultInterface(first.Name, first.Index, first.Metered, first.Constrained, true)
	}
	return nil
}

func (m *mockNetworkPlatform) CloseDefaultInterfaceMonitor(listener InterfaceUpdateListener) error {
	m.mu.Lock()
	if m.listener == listener {
		m.listener = nil
	}
	m.closeCalls++
	m.mu.Unlock()
	return nil
}

func (m *mockNetworkPlatform) GetInterfaces() (string, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	raw, err := json.Marshal(m.interfaces)
	if err != nil {
		return "", err
	}
	return string(raw), nil
}

func (m *mockNetworkPlatform) setInterfaces(ifaces []platformNetworkInterfaceJSON) {
	m.mu.Lock()
	m.interfaces = ifaces
	m.mu.Unlock()
}

func (m *mockNetworkPlatform) currentListener() InterfaceUpdateListener {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.listener
}

func (m *mockNetworkPlatform) counts() (starts, closes int) {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.startCalls, m.closeCalls
}

func waitForCondition(t *testing.T, timeout time.Duration, cond func() bool, msg string) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for: %s", msg)
}

func TestPlatformInterfaceMonitorWiFiTo5GAndMobileRules(t *testing.T) {
	prevIntf := getIntfBox()
	defer setIntfBox(prevIntf)

	wifiIface := platformNetworkInterfaceJSON{
		Index:       10,
		MTU:         1500,
		Name:        "wlan0",
		Addresses:   []string{"192.168.1.42/24", "fe80::1/64"},
		Flags:       int32(syscall.IFF_UP | syscall.IFF_RUNNING | syscall.IFF_BROADCAST),
		Type:        InterfaceTypeWIFI,
		DNSServers:  []string{"192.168.1.1"},
		Gateways:    []string{"192.168.1.1"},
		Metered:     false,
		Constrained: false,
	}
	cell5GIface := platformNetworkInterfaceJSON{
		Index:       22,
		MTU:         1420,
		Name:        "rmnet_data0",
		Addresses:   []string{"10.120.0.5/32", "2001:db8:5::5/64"},
		Flags:       int32(syscall.IFF_UP | syscall.IFF_RUNNING | syscall.IFF_POINTOPOINT),
		Type:        InterfaceTypeCellular,
		DNSServers:  []string{"1.1.1.1"},
		Gateways:    []string{"10.120.0.1"},
		Metered:     true,
		Constrained: true,
	}

	mock := &mockNetworkPlatform{
		interfaces: []platformNetworkInterfaceJSON{wifiIface},
		wifiState:  "HomeWiFi,aa:bb:cc:dd:ee:ff",
	}
	setIntfBox(mock)

	cfg := `{
		"log": {"level": "panic"},
		"dns": {
			"servers": [
				{"type": "local", "tag": "dns-local"},
				{"type": "local", "tag": "dns-direct"}
			],
			"final": "dns-direct"
		},
		"inbounds": [
			{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": 0}
		],
		"outbounds": [
			{"type": "direct", "tag": "proxy"},
			{"type": "direct", "tag": "direct"}
		],
		"route": {
			"auto_detect_interface": true,
			"final": "proxy",
			"default_domain_resolver": "dns-direct",
			"rules": [
				{"network_type": ["cellular"], "network_is_expensive": true, "network_is_constrained": true, "outbound": "direct"}
			]
		}
	}`

	inst, err := NewSingBoxInstance(cfg, nil)
	if err != nil {
		t.Fatalf("NewSingBoxInstance failed: %v", err)
	}
	defer inst.Close()

	if err := inst.Start(); err != nil {
		t.Fatalf("BoxInstance.Start failed: %v", err)
	}

	nm := inst.Box.Network()
	if inst.pauseManager.IsPaused() {
		t.Fatalf("expected pauseManager not paused when initial Wi-Fi interface is present")
	}

	defWiFi := nm.DefaultNetworkInterface()
	if defWiFi == nil || defWiFi.Name != "wlan0" || defWiFi.Index != 10 {
		t.Fatalf("expected default interface wlan0 (10), got %+v", defWiFi)
	}
	if defWiFi.Type != C.InterfaceTypeWIFI || defWiFi.Expensive || defWiFi.Constrained {
		t.Fatalf("unexpected initial Wi-Fi flags: %+v", defWiFi)
	}

	wifiRule := rule.NewNetworkTypeItem(nm, []C.InterfaceType{C.InterfaceTypeWIFI})
	cellRule := rule.NewNetworkTypeItem(nm, []C.InterfaceType{C.InterfaceTypeCellular})
	expRule := rule.NewNetworkIsExpensiveItem(nm)
	conRule := rule.NewNetworkIsConstrainedItem(nm)
	meta := &adapter.InboundContext{}

	if !wifiRule.Match(meta) || cellRule.Match(meta) || expRule.Match(meta) || conRule.Match(meta) {
		t.Fatalf("mobile rules mismatch on Wi-Fi: wifi=%v cell=%v exp=%v con=%v",
			wifiRule.Match(meta), cellRule.Match(meta), expRule.Match(meta), conRule.Match(meta))
	}

	var callbackHits atomic.Int32
	var lastIfaceName atomic.Value
	cbEl := nm.InterfaceMonitor().RegisterCallback(func(iface *control.Interface, _ int) {
		callbackHits.Add(1)
		if iface == nil {
			lastIfaceName.Store("")
		} else {
			lastIfaceName.Store(iface.Name)
		}
	})
	defer nm.InterfaceMonitor().UnregisterCallback(cbEl)

	listener := mock.currentListener()
	if listener == nil {
		t.Fatalf("expected StartDefaultInterfaceMonitor to register listener")
	}
	if listener.ID() <= 0 {
		t.Fatalf("expected positive monotonic listener ID, got %d", listener.ID())
	}

	// Duplicate event on identical wlan0 must NOT spuriously trigger callback / ResetNetwork
	listener.UpdateDefaultInterface("wlan0", 10, false, false, true)
	if callbackHits.Load() != 0 {
		t.Fatalf("duplicate identical interface update should not trigger callback, got %d", callbackHits.Load())
	}

	// Switch Wi-Fi -> 5G (expensive + constrained) while wlan0 is STILL present in allNetworks;
	// verify wlan0 is NOT tainted by 5G's expensive/constrained flags.
	envBefore := nm.NetworkEnvironment()
	mock.setInterfaces([]platformNetworkInterfaceJSON{wifiIface, cell5GIface})
	listener.UpdateDefaultInterface("rmnet_data0", 22, true, true, true)

	if callbackHits.Load() != 1 {
		t.Fatalf("expected 1 callback hit on Wi-Fi->5G switch, got %d", callbackHits.Load())
	}
	if got, _ := lastIfaceName.Load().(string); got != "rmnet_data0" {
		t.Fatalf("expected callback interface rmnet_data0, got %q", got)
	}
	for _, ni := range nm.NetworkInterfaces() {
		if ni.Name == "wlan0" && (ni.Expensive || ni.Constrained) {
			t.Fatalf("stale default tainted previous wlan0 flags: %+v", ni)
		}
	}

	// NetworkManager.updateInterface runs asynchronously and bumps NetworkEnvironment & triggers Router.ResetNetwork()
	waitForCondition(t, 2*time.Second, func() bool {
		return nm.NetworkEnvironment() != envBefore
	}, "NetworkManager environment update after Wi-Fi->5G switch")

	def5G := nm.DefaultNetworkInterface()
	if def5G == nil || def5G.Name != "rmnet_data0" || def5G.Index != 22 {
		t.Fatalf("expected default interface rmnet_data0 (22), got %+v", def5G)
	}
	if def5G.Type != C.InterfaceTypeCellular || !def5G.Expensive || !def5G.Constrained {
		t.Fatalf("expected cellular+expensive+constrained on 5G, got %+v", def5G)
	}
	if wifiRule.Match(meta) || !cellRule.Match(meta) || !expRule.Match(meta) || !conRule.Match(meta) {
		t.Fatalf("mobile rules mismatch on 5G: wifi=%v cell=%v exp=%v con=%v",
			wifiRule.Match(meta), cellRule.Match(meta), expRule.Match(meta), conRule.Match(meta))
	}

	// When resetNetwork=false on non-nil -> non-nil switch, default interface & rules still update without callback reset
	listener.UpdateDefaultInterface("wlan0", 10, false, false, false)
	if callbackHits.Load() != 1 {
		t.Fatalf("expected resetNetwork=false not to fire callback on non-nil switch, got %d", callbackHits.Load())
	}
	if cur := nm.DefaultNetworkInterface(); cur == nil || cur.Name != "wlan0" {
		t.Fatalf("expected wlan0 after resetNetwork=false switch, got %+v", cur)
	}

	// Switch back to 5G with changed IP and resetNetwork=true MUST trigger callback
	cell5GNewIP := cell5GIface
	cell5GNewIP.Addresses = []string{"10.120.99.8/32", "2001:db8:5::8/64"}
	mock.setInterfaces([]platformNetworkInterfaceJSON{cell5GNewIP})
	listener.UpdateDefaultInterface("rmnet_data0", 22, true, true, true)
	if callbackHits.Load() != 2 {
		t.Fatalf("expected callback hit on IP address change, got %d", callbackHits.Load())
	}

	// Network lost -> NetworkPause
	mock.setInterfaces(nil)
	listener.UpdateDefaultInterface("", -1, false, false, true)
	waitForCondition(t, 2*time.Second, func() bool {
		return inst.pauseManager.IsPaused()
	}, "NetworkPause when default interface is lost")

	// Wi-Fi restored -> NetworkWake (always fires even when resetNetwork=false)
	mock.setInterfaces([]platformNetworkInterfaceJSON{wifiIface})
	listener.UpdateDefaultInterface("wlan0", 10, false, false, false)
	waitForCondition(t, 2*time.Second, func() bool {
		return !inst.pauseManager.IsPaused()
	}, "NetworkWake when Wi-Fi is restored")

	if err := inst.Close(); err != nil {
		t.Fatalf("BoxInstance.Close failed: %v", err)
	}
	starts, closes := mock.counts()
	if starts != 1 || closes != 1 {
		t.Fatalf("expected 1 Start and 1 Close call on platform monitor, got starts=%d closes=%d", starts, closes)
	}
}

func TestPlatformInterfaceMonitorCloseRaceAndNoLeaks(t *testing.T) {
	prevIntf := getIntfBox()
	defer setIntfBox(prevIntf)

	wifi := platformNetworkInterfaceJSON{
		Index:     10,
		MTU:       1500,
		Name:      "wlan0",
		Addresses: []string{"192.168.1.10/24"},
		Flags:     int32(syscall.IFF_UP | syscall.IFF_RUNNING),
		Type:      InterfaceTypeWIFI,
	}
	cell := platformNetworkInterfaceJSON{
		Index:     22,
		MTU:       1420,
		Name:      "rmnet_data0",
		Addresses: []string{"10.0.0.5/32"},
		Flags:     int32(syscall.IFF_UP | syscall.IFF_RUNNING),
		Type:      InterfaceTypeCellular,
		Metered:   true,
	}
	mock := &mockNetworkPlatform{interfaces: []platformNetworkInterfaceJSON{wifi, cell}}
	setIntfBox(mock)

	cfg := `{
		"log": {"level": "panic"},
		"dns": {"servers": [{"type": "local", "tag": "dns-direct"}], "final": "dns-direct"},
		"inbounds": [{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": 0}],
		"outbounds": [{"type": "direct", "tag": "proxy"}],
		"route": {"auto_detect_interface": true, "final": "proxy"}
	}`

	inst, err := NewSingBoxInstance(cfg, nil)
	if err != nil {
		t.Fatalf("NewSingBoxInstance failed: %v", err)
	}
	if err := inst.Start(); err != nil {
		t.Fatalf("Start failed: %v", err)
	}

	listener := mock.currentListener()
	if listener == nil {
		t.Fatalf("missing listener")
	}

	var wg sync.WaitGroup
	stopCh := make(chan struct{})
	for g := 0; g < 4; g++ {
		wg.Add(1)
		go func(id int) {
			defer wg.Done()
			for i := 0; ; i++ {
				select {
				case <-stopCh:
					return
				default:
					if (i+id)%2 == 0 {
						listener.UpdateDefaultInterface("wlan0", 10, false, false, true)
					} else {
						listener.UpdateDefaultInterface("rmnet_data0", 22, true, false, true)
					}
				}
			}
		}(g)
	}

	time.Sleep(30 * time.Millisecond)
	if err := inst.Close(); err != nil {
		t.Fatalf("Close failed: %v", err)
	}
	close(stopCh)
	wg.Wait()

	// Late callbacks after Close must be ignored safely
	listener.UpdateDefaultInterface("wlan0", 10, false, false, true)

	starts, closes := mock.counts()
	if starts != 1 || closes != 1 {
		t.Fatalf("expected exactly 1 start & 1 close, got starts=%d closes=%d", starts, closes)
	}
	if mock.currentListener() != nil {
		t.Fatalf("listener leaked after BoxInstance.Close()")
	}
}

func TestMarshalTunOptionsCleanSerialization(t *testing.T) {
	opts := &tun.Options{
		MTU:                      9000,
		Inet4Address:             []netip.Prefix{netip.MustParsePrefix("172.19.0.1/28")},
		Inet6Address:             []netip.Prefix{netip.MustParsePrefix("fdfe:dcba:9876::1/126")},
		Inet4RouteExcludeAddress: []netip.Prefix{netip.MustParsePrefix("10.0.0.0/8")},
		AutoRoute:                true,
		InterfaceMonitor:         &platformDefaultInterfaceMonitor{},
	}
	raw, err := marshalTunOptions(opts)
	if err != nil {
		t.Fatalf("marshalTunOptions failed: %v", err)
	}
	var decoded tunOptionsPayload
	if err := json.Unmarshal([]byte(raw), &decoded); err != nil {
		t.Fatalf("unmarshal tunOptionsPayload failed: %v", err)
	}
	if decoded.MTU != 9000 {
		t.Fatalf("unexpected MTU: %d", decoded.MTU)
	}
	if len(decoded.Inet4Address) != 1 || decoded.Inet4Address[0].String() != "172.19.0.1/28" {
		t.Fatalf("unexpected Inet4Address: %+v", decoded.Inet4Address)
	}
	if len(decoded.Inet6Address) != 1 || decoded.Inet6Address[0].String() != "fdfe:dcba:9876::1/126" {
		t.Fatalf("unexpected Inet6Address: %+v", decoded.Inet6Address)
	}
}
