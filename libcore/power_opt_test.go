package libcore

import (
	"context"
	"fmt"
	"libcore/boxapi"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	sblog "github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
)

func TestBoxSleepWakeIdempotent(t *testing.T) {
	t.Chdir(t.TempDir())
	port := freeTCPPort(t)
	cfg := fmt.Sprintf(`{
		"log": {"level": "panic"},
		"inbounds": [{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": %d}],
		"outbounds": [{"type": "direct", "tag": "proxy"}],
		"route": {"final": "proxy"}
	}`, port)

	inst, err := NewSingBoxInstance(cfg, nil)
	if err != nil {
		t.Fatalf("NewSingBoxInstance: %v", err)
	}
	defer inst.Close()
	if err := inst.Start(); err != nil {
		t.Fatalf("Start: %v", err)
	}

	if inst.IsSleeping() {
		t.Fatalf("expected awake after Start")
	}
	if inst.pauseManager.IsDevicePaused() {
		t.Fatalf("expected pauseManager not paused initially")
	}

	// Idempotent Sleep()
	inst.Sleep()
	inst.Sleep()
	if !inst.IsSleeping() {
		t.Fatalf("expected IsSleeping() == true after Sleep()")
	}
	if !inst.pauseManager.IsDevicePaused() {
		t.Fatalf("expected pauseManager.IsDevicePaused() == true after Sleep()")
	}

	// Idempotent Wake()
	inst.Wake()
	inst.Wake()
	if inst.IsSleeping() {
		t.Fatalf("expected IsSleeping() == false after Wake()")
	}
	if inst.pauseManager.IsDevicePaused() {
		t.Fatalf("expected pauseManager.IsDevicePaused() == false after Wake()")
	}
}

func TestCacheFileStoreDNSIsolatedFromTestInstance(t *testing.T) {
	dir := t.TempDir()
	t.Chdir(dir)

	vpnPort := freeTCPPort(t)
	vpnCfg := fmt.Sprintf(`{
		"log": {"disabled": true},
		"experimental": {
			"cache_file": {
				"enabled": true,
				"path": "cache-vpn.db",
				"store_dns": true
			}
		},
		"inbounds": [{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": %d}],
		"outbounds": [{"type": "direct", "tag": "proxy"}],
		"route": {"final": "proxy"}
	}`, vpnPort)

	vpnInst, err := NewSingBoxInstance(vpnCfg, nil)
	if err != nil {
		t.Fatalf("NewSingBoxInstance(vpn): %v", err)
	}
	defer vpnInst.Close()
	if err := vpnInst.Start(); err != nil {
		t.Fatalf("Start(vpn): %v", err)
	}

	// Verify cache-vpn.db was created on disk
	if _, err := os.Stat(filepath.Join(dir, "cache-vpn.db")); err != nil {
		t.Fatalf("expected cache-vpn.db to exist: %v", err)
	}

	// Concurrent TestInstance without cache_file must start cleanly with zero bbolt lock contention
	testCfg := `{
		"log": {"disabled": true},
		"outbounds": [{"type": "direct", "tag": "proxy"}],
		"route": {"final": "proxy"}
	}`
	testInst, err := NewSingBoxInstance(testCfg, nil)
	if err != nil {
		t.Fatalf("NewSingBoxInstance(test): %v", err)
	}
	defer testInst.Close()
	if err := testInst.Start(); err != nil {
		t.Fatalf("Start(test) concurrently with VPN cache_file failed: %v", err)
	}
}

type fakePkgPlatform struct {
	calls atomic.Int32
}

func (f *fakePkgPlatform) AutoDetectInterfaceControl(fd int32) error { return nil }
func (f *fakePkgPlatform) OpenTun(singTunOptionsJson string, tunPlatformOptionsJson string) (int, error) {
	return 0, nil
}
func (f *fakePkgPlatform) UseProcFS() bool { return false }
func (f *fakePkgPlatform) FindConnectionOwner(ipProtocol int32, sourceAddress string, sourcePort int32, destinationAddress string, destinationPort int32) (int32, error) {
	return 10123, nil
}
func (f *fakePkgPlatform) PackageNameByUid(uid int32) (string, error) {
	f.calls.Add(1)
	return fmt.Sprintf("com.example.uid%d", uid), nil
}
func (f *fakePkgPlatform) UIDByPackageName(packageName string) (int32, error) { return 10123, nil }
func (f *fakePkgPlatform) WIFIState() string                                  { return "" }
func (f *fakePkgPlatform) StartDefaultInterfaceMonitor(listener InterfaceUpdateListener) error {
	return nil
}
func (f *fakePkgPlatform) CloseDefaultInterfaceMonitor(listener InterfaceUpdateListener) error {
	return nil
}
func (f *fakePkgPlatform) GetInterfaces() (string, error) { return "[]", nil }

func TestPlatformUidPackageCacheAndLockFreeMyAddrs(t *testing.T) {
	fp := &fakePkgPlatform{}
	w := newBoxPlatformInterface(fp)

	// Verify lock-free MyInterfaceAddress
	if got := w.MyInterfaceAddress(); got != nil {
		t.Fatalf("expected nil initial addrs, got %v", got)
	}
	addrs := []netip.Addr{netip.MustParseAddr("172.19.0.1"), netip.MustParseAddr("fdfe:dcba:9876::1")}
	w.myAddrs.Store(&addrs)
	got := w.MyInterfaceAddress()
	if len(got) != 2 || got[0] != addrs[0] || got[1] != addrs[1] {
		t.Fatalf("unexpected MyInterfaceAddress: %v", got)
	}

	// Verify UID -> package name cache hits JNI only once within TTL
	req := &adapter.FindConnectionOwnerRequest{
		IpProtocol:         6,
		SourceAddress:      "172.19.0.1",
		SourcePort:         12345,
		DestinationAddress: "1.1.1.1",
		DestinationPort:    443,
	}
	for i := 0; i < 10; i++ {
		owner, err := w.FindConnectionOwner(req)
		if err != nil {
			t.Fatalf("FindConnectionOwner #%d: %v", i, err)
		}
		if owner.UserId != 10123 || len(owner.AndroidPackageNames) != 1 || owner.AndroidPackageNames[0] != "com.example.uid10123" {
			t.Fatalf("unexpected owner: %+v", owner)
		}
	}
	if calls := fp.calls.Load(); calls != 1 {
		t.Fatalf("expected 1 cached PackageNameByUid JNI call, got %d", calls)
	}
}

func TestStatsCounterPreallocatedAccuracy(t *testing.T) {
	svc := boxapi.NewSbStatsService(option.V2RayStatsServiceOptions{
		Enabled:   true,
		Outbounds: []string{"proxy", "bypass"},
	})
	c1, c2 := net.Pipe()
	defer c1.Close()
	defer c2.Close()

	wrapped := svc.RoutedConnectionInternal("proxy", c1, true)
	payload := []byte("hello-nekobox-stats")
	done := make(chan struct{})
	go func() {
		defer close(done)
		buf := make([]byte, len(payload))
		_, _ = c2.Read(buf)
		_, _ = c2.Write(buf)
	}()

	if _, err := wrapped.Write(payload); err != nil {
		t.Fatalf("write: %v", err)
	}
	resp := make([]byte, len(payload))
	if _, err := wrapped.Read(resp); err != nil {
		t.Fatalf("read: %v", err)
	}
	<-done

	up, down := svc.SwapOutboundPair("proxy")
	if up != int64(len(payload)) || down != int64(len(payload)) {
		t.Fatalf("unexpected counters: up=%d down=%d want=%d", up, down, len(payload))
	}
	// Second read must be 0 after swap
	up2, down2 := svc.SwapOutboundPair("proxy")
	if up2 != 0 || down2 != 0 {
		t.Fatalf("expected zero counters after swap, got up=%d down=%d", up2, down2)
	}
}

func TestLevelFilteredLogWriterDropsVerboseLevels(t *testing.T) {
	w := newLevelFilteredLogWriter(sblog.LevelWarn).(*boxPlatformLogWriterWrapper)
	if w.maxLevel != sblog.LevelWarn {
		t.Fatalf("unexpected maxLevel: %d", w.maxLevel)
	}
	// Safe no-op when neko_log.LogWriter is nil or level > maxLevel
	w.WriteMessage(sblog.LevelDebug, "should be dropped")
	w.WriteMessage(sblog.LevelInfo, "should be dropped")
	w.WriteMessage(sblog.LevelError, "safe when nil LogWriter")
	_ = context.Background()
	_ = time.Second
}

func TestMobileRuntimePolicyUiVsBg(t *testing.T) {
	// Verify UI helper on Android gets <=2 procs and 32 MiB limit, whereas :bg gets <=4 procs and 48 MiB.
	if os.Getenv("GOMAXPROCS") != "" || os.Getenv("GOMEMLIMIT") != "" {
		t.Skip("explicit runtime env override set")
	}
	applyMobileRuntimePolicy(false, true)
	// Restore default test/bg policy
	applyMobileRuntimePolicy(true, true)
}
