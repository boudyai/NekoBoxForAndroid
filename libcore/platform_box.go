package libcore

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"libcore/procfs"
	"log"
	"net/netip"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/matsuridayo/libneko/neko_log"
	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	sblog "github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common"
	"github.com/sagernet/sing/common/control"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	N "github.com/sagernet/sing/common/network"
)

type boxPlatformInterfaceWrapper struct {
	iif BoxPlatformInterface

	networkManagerMu sync.RWMutex
	networkManager   adapter.NetworkManager

	defaultInterfaceMu    sync.RWMutex
	defaultInterface      *control.Interface
	defaultInterfaceIndex int
	defaultInterfaceName  string
	isExpensive           bool
	isConstrained         bool
	myTunName             string

	myAddrs atomic.Pointer[[]netip.Addr]

	uidPkgMu    sync.RWMutex
	uidPkgCache map[int32]uidPkgEntry
}

type uidPkgEntry struct {
	pkg      string
	expireAt int64
}

const (
	uidPkgCacheTTLSeconds = 60
	uidPkgCacheMaxEntries = 512
)

func newBoxPlatformInterface(iif BoxPlatformInterface) *boxPlatformInterfaceWrapper {
	return &boxPlatformInterfaceWrapper{
		iif:                   iif,
		defaultInterfaceIndex: -1,
	}
}

func (w *boxPlatformInterfaceWrapper) getNetworkManager() adapter.NetworkManager {
	w.networkManagerMu.RLock()
	defer w.networkManagerMu.RUnlock()
	return w.networkManager
}

func (w *boxPlatformInterfaceWrapper) getDefaultInterface() *control.Interface {
	w.defaultInterfaceMu.RLock()
	defer w.defaultInterfaceMu.RUnlock()
	return w.defaultInterface
}

func (w *boxPlatformInterfaceWrapper) swapDefaultInterface(next *control.Interface) *control.Interface {
	w.defaultInterfaceMu.Lock()
	prev := w.defaultInterface
	w.defaultInterface = next
	w.defaultInterfaceMu.Unlock()
	return prev
}

func (w *boxPlatformInterfaceWrapper) setDefaultMeta(name string, index int, isExpensive, isConstrained bool) {
	w.defaultInterfaceMu.Lock()
	w.defaultInterfaceName = name
	w.defaultInterfaceIndex = index
	w.isExpensive = isExpensive
	w.isConstrained = isConstrained
	w.defaultInterfaceMu.Unlock()
}

func (w *boxPlatformInterfaceWrapper) setMyTunName(name string) {
	w.defaultInterfaceMu.Lock()
	w.myTunName = name
	w.defaultInterfaceMu.Unlock()
}

func (w *boxPlatformInterfaceWrapper) Initialize(n adapter.NetworkManager) error {
	w.networkManagerMu.Lock()
	w.networkManager = n
	w.networkManagerMu.Unlock()
	return nil
}

func (w *boxPlatformInterfaceWrapper) UsePlatformAutoDetectInterfaceControl() bool {
	return w.iif != nil
}

func (w *boxPlatformInterfaceWrapper) AutoDetectInterfaceControl(fd int) error {
	if !isBgProcess {
		_ = sendFdToProtect(fd, "protect_path")
		return nil
	}
	if w.iif == nil {
		return errors.New("platform interface not initialized")
	}
	return w.iif.AutoDetectInterfaceControl(int32(fd))
}

func (w *boxPlatformInterfaceWrapper) UsePlatformInterface() bool {
	return true
}

// tunOptionsPayload is a clean JSON-serializable projection of tun.Options
// passed across JNI to VpnService.startVpn(), avoiding unexported/interface fields.
type tunOptionsPayload struct {
	Name                     string         `json:"Name,omitempty"`
	Inet4Address             []netip.Prefix `json:"Inet4Address,omitempty"`
	Inet6Address             []netip.Prefix `json:"Inet6Address,omitempty"`
	MTU                      uint32         `json:"MTU"`
	AutoRoute                bool           `json:"AutoRoute"`
	StrictRoute              bool           `json:"StrictRoute"`
	Inet4RouteAddress        []netip.Prefix `json:"Inet4RouteAddress,omitempty"`
	Inet6RouteAddress        []netip.Prefix `json:"Inet6RouteAddress,omitempty"`
	Inet4RouteExcludeAddress []netip.Prefix `json:"Inet4RouteExcludeAddress,omitempty"`
	Inet6RouteExcludeAddress []netip.Prefix `json:"Inet6RouteExcludeAddress,omitempty"`
	IncludePackage           []string       `json:"IncludePackage,omitempty"`
	ExcludePackage           []string       `json:"ExcludePackage,omitempty"`
}

func marshalTunOptions(options *tun.Options) (string, error) {
	payload := tunOptionsPayload{
		Name:                     options.Name,
		Inet4Address:             options.Inet4Address,
		Inet6Address:             options.Inet6Address,
		MTU:                      options.MTU,
		AutoRoute:                options.AutoRoute,
		StrictRoute:              options.StrictRoute,
		Inet4RouteAddress:        options.Inet4RouteAddress,
		Inet6RouteAddress:        options.Inet6RouteAddress,
		Inet4RouteExcludeAddress: options.Inet4RouteExcludeAddress,
		Inet6RouteExcludeAddress: options.Inet6RouteExcludeAddress,
		IncludePackage:           options.IncludePackage,
		ExcludePackage:           options.ExcludePackage,
	}
	raw, err := json.Marshal(payload)
	if err != nil {
		return "", err
	}
	return string(raw), nil
}

func (w *boxPlatformInterfaceWrapper) OpenInterface(options *tun.Options, platformOptions option.TunPlatformOptions) (tun.Tun, error) {
	if len(options.IncludeUID) > 0 || len(options.ExcludeUID) > 0 {
		return nil, E.New("android: unsupported uid options")
	}
	if len(options.IncludeAndroidUser) > 0 {
		return nil, E.New("android: unsupported android_user option")
	}
	if w.iif == nil {
		return nil, E.New("android: platform interface not initialized")
	}
	tunOptsJson, err := marshalTunOptions(options)
	if err != nil {
		return nil, fmt.Errorf("marshal tun options: %w", err)
	}
	platformOptsBytes, err := json.Marshal(platformOptions)
	if err != nil {
		return nil, fmt.Errorf("marshal tun platform options: %w", err)
	}
	tunFd, err := w.iif.OpenTun(tunOptsJson, string(platformOptsBytes))
	if err != nil {
		return nil, fmt.Errorf("intfBox.OpenTun: %v", err)
	}
	if tunName, nameErr := getTunnelName(int32(tunFd)); nameErr == nil && tunName != "" {
		options.Name = tunName
		w.setMyTunName(tunName)
		if options.InterfaceMonitor != nil {
			options.InterfaceMonitor.RegisterMyInterface(tunName)
		}
	}
	tunFd, err = syscall.Dup(tunFd)
	if err != nil {
		return nil, fmt.Errorf("syscall.Dup: %v", err)
	}
	options.FileDescriptor = int(tunFd)
	tunIf, err := tun.New(*options)
	if err != nil {
		_ = syscall.Close(tunFd)
		return nil, err
	}
	addrs := make([]netip.Addr, 0, len(options.Inet4Address)+len(options.Inet6Address))
	for _, p := range options.Inet4Address {
		addrs = append(addrs, p.Addr())
	}
	for _, p := range options.Inet6Address {
		addrs = append(addrs, p.Addr())
	}
	w.myAddrs.Store(&addrs)
	return tunIf, nil
}

func (w *boxPlatformInterfaceWrapper) ProcessPlatformOptions(options option.TunPlatformOptions) error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) UsePlatformDefaultInterfaceMonitor() bool {
	return w.iif != nil
}

func (w *boxPlatformInterfaceWrapper) CreateDefaultInterfaceMonitor(l logger.Logger) tun.DefaultInterfaceMonitor {
	return newPlatformDefaultInterfaceMonitor(w, l)
}

func (w *boxPlatformInterfaceWrapper) UsePlatformNetworkInterfaces() bool {
	return w.iif != nil
}

type platformNetworkInterfaceJSON struct {
	Index       int32    `json:"index"`
	MTU         int32    `json:"mtu"`
	Name        string   `json:"name"`
	Addresses   []string `json:"addresses"`
	Flags       int32    `json:"flags"`
	Type        int32    `json:"type"`
	DNSServers  []string `json:"dns_servers,omitempty"`
	Gateways    []string `json:"gateways,omitempty"`
	Metered     bool     `json:"metered"`
	Constrained bool     `json:"constrained"`
}

func (w *boxPlatformInterfaceWrapper) NetworkInterfaces() ([]adapter.NetworkInterface, error) {
	if w.iif == nil {
		return nil, os.ErrInvalid
	}
	raw, err := w.iif.GetInterfaces()
	if err != nil {
		return nil, err
	}
	if strings.TrimSpace(raw) == "" {
		return nil, nil
	}
	var decoded []platformNetworkInterfaceJSON
	if err := json.Unmarshal([]byte(raw), &decoded); err != nil {
		return nil, fmt.Errorf("decode platform network interfaces: %w", err)
	}

	w.defaultInterfaceMu.RLock()
	myTunName := w.myTunName
	defaultIdx := w.defaultInterfaceIndex
	defaultName := w.defaultInterfaceName
	defaultIf := w.defaultInterface
	defaultExpensive := w.isExpensive
	defaultConstrained := w.isConstrained
	w.defaultInterfaceMu.RUnlock()

	interfaces := make([]adapter.NetworkInterface, 0, len(decoded))
	for _, netIf := range decoded {
		if netIf.Name == "" || (myTunName != "" && netIf.Name == myTunName) {
			continue
		}
		prefixes := make([]netip.Prefix, 0, len(netIf.Addresses))
		for _, addrStr := range netIf.Addresses {
			if p, err := netip.ParsePrefix(addrStr); err == nil {
				prefixes = append(prefixes, p)
			}
		}
		gateways := make([]netip.Addr, 0, len(netIf.Gateways))
		for _, gwStr := range netIf.Gateways {
			if gw, err := netip.ParseAddr(gwStr); err == nil {
				gw = gw.Unmap().WithZone("")
				if gw.IsValid() {
					gateways = append(gateways, gw)
				}
			}
		}
		var isDefault bool
		switch {
		case defaultIdx >= 0:
			isDefault = int(netIf.Index) == defaultIdx
		case defaultName != "":
			isDefault = netIf.Name == defaultName
		case defaultIf != nil:
			isDefault = int(netIf.Index) == defaultIf.Index
		}
		ifType := C.InterfaceType(netIf.Type)
		if netIf.Type < 0 || netIf.Type > int32(C.InterfaceTypeOther) {
			ifType = C.InterfaceTypeOther
		}
		interfaces = append(interfaces, adapter.NetworkInterface{
			Interface: control.Interface{
				Index:     int(netIf.Index),
				MTU:       int(netIf.MTU),
				Name:      netIf.Name,
				Addresses: prefixes,
				Flags:     linkFlags(uint32(netIf.Flags)),
			},
			Type:        ifType,
			DNSServers:  netIf.DNSServers,
			Gateways:    gateways,
			Expensive:   netIf.Metered || (isDefault && defaultExpensive),
			Constrained: netIf.Constrained || (isDefault && defaultConstrained),
		})
	}
	interfaces = common.UniqBy(interfaces, func(it adapter.NetworkInterface) string {
		return it.Name
	})
	return interfaces, nil
}

func (w *boxPlatformInterfaceWrapper) UnderNetworkExtension() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) UnderAppStore() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) NetworkExtensionIncludeAllNetworks() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) ClearDNSCache() {
}

func (w *boxPlatformInterfaceWrapper) RequestPermissionForWIFIState() error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) ReadWIFIState(ctx context.Context) adapter.WIFIState {
	if w.iif == nil {
		return adapter.WIFIState{}
	}
	state := strings.Split(w.iif.WIFIState(), ",")
	if len(state) < 2 {
		return adapter.WIFIState{}
	}
	return adapter.WIFIState{
		SSID:  state[0],
		BSSID: state[1],
	}
}

func (w *boxPlatformInterfaceWrapper) UsePlatformConnectionOwnerFinder() bool {
	return true
}

func (w *boxPlatformInterfaceWrapper) FindConnectionOwner(request *adapter.FindConnectionOwnerRequest) (*adapter.ConnectionOwner, error) {
	if request == nil {
		return nil, errors.New("nil connection owner request")
	}
	var uid int32
	if useProcfs {
		var network string
		switch request.IpProtocol {
		case syscall.IPPROTO_TCP:
			network = N.NetworkTCP
		case syscall.IPPROTO_UDP:
			network = N.NetworkUDP
		default:
			return nil, E.New("unknown ip protocol: ", request.IpProtocol)
		}
		srcAddr, err := netip.ParseAddr(request.SourceAddress)
		if err != nil {
			return nil, err
		}
		dstAddr, err := netip.ParseAddr(request.DestinationAddress)
		if err != nil {
			return nil, err
		}
		uid = procfs.ResolveSocketByProcSearch(
			network,
			netip.AddrPortFrom(srcAddr, uint16(request.SourcePort)),
			netip.AddrPortFrom(dstAddr, uint16(request.DestinationPort)),
		)
		if uid < 0 {
			return nil, E.New("procfs: not found")
		}
	} else {
		if w.iif == nil {
			return nil, E.New("android: platform interface not initialized")
		}
		var err error
		uid, err = w.iif.FindConnectionOwner(
			request.IpProtocol,
			request.SourceAddress,
			request.SourcePort,
			request.DestinationAddress,
			request.DestinationPort,
		)
		if err != nil {
			return nil, err
		}
		if uid < 0 {
			return nil, E.New("android: process owner not found")
		}
	}
	var packages []string
	if w.iif != nil {
		if pkg := w.lookupPackageByUidCached(uid); pkg != "" {
			packages = []string{pkg}
		}
	}
	return &adapter.ConnectionOwner{
		UserId:              uid,
		AndroidPackageNames: packages,
	}, nil
}

func (w *boxPlatformInterfaceWrapper) lookupPackageByUidCached(uid int32) string {
	now := time.Now().Unix()
	w.uidPkgMu.RLock()
	if w.uidPkgCache != nil {
		if entry, ok := w.uidPkgCache[uid]; ok && now < entry.expireAt {
			w.uidPkgMu.RUnlock()
			return entry.pkg
		}
	}
	w.uidPkgMu.RUnlock()

	pkg, err := w.iif.PackageNameByUid(uid)
	if err != nil {
		return ""
	}
	w.uidPkgMu.Lock()
	if w.uidPkgCache == nil || len(w.uidPkgCache) >= uidPkgCacheMaxEntries {
		w.uidPkgCache = make(map[int32]uidPkgEntry, 32)
	}
	w.uidPkgCache[uid] = uidPkgEntry{
		pkg:      pkg,
		expireAt: now + uidPkgCacheTTLSeconds,
	}
	w.uidPkgMu.Unlock()
	return pkg
}

func (w *boxPlatformInterfaceWrapper) UsePlatformWIFIMonitor() bool {
	return w.iif != nil
}

func (w *boxPlatformInterfaceWrapper) UsePlatformNotification() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) SendNotification(notification *adapter.Notification) error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) CancelNotification(identifier string, typeID int32) error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) MyInterfaceAddress() []netip.Addr {
	p := w.myAddrs.Load()
	if p == nil || len(*p) == 0 {
		return nil
	}
	return *p
}

func (w *boxPlatformInterfaceWrapper) UsePlatformNeighborResolver() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) StartNeighborMonitor(listener adapter.NeighborUpdateListener) error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) CloseNeighborMonitor(listener adapter.NeighborUpdateListener) error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) UsePlatformShell() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) CheckPlatformShell() error {
	return os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) OpenShellSession(user *adapter.PlatformUser, command string, env []string, term string, rows int32, cols int32) (adapter.ShellSession, error) {
	return nil, os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) LookupUser(username string) (*adapter.PlatformUser, error) {
	return nil, os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) LookupSFTPServer() (string, error) {
	return "", os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) ReadSystemSSHHostKey() ([]byte, error) {
	return nil, os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) TailscaleHostname() string {
	return ""
}

func (w *boxPlatformInterfaceWrapper) UsePlatformBridge() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) CreateBridge(options adapter.BridgeOptions) (adapter.BridgeSession, error) {
	return nil, os.ErrInvalid
}

// io.Writer

var disableSingBoxLog = false

func (w *boxPlatformInterfaceWrapper) Write(p []byte) (n int, err error) {
	if !disableSingBoxLog {
		log.Print(string(p))
	}
	return len(p), nil
}

// Log writer

type boxPlatformLogWriterWrapper struct {
	maxLevel uint8
}

func newLevelFilteredLogWriter(maxLevel sblog.Level) sblog.PlatformWriter {
	return &boxPlatformLogWriterWrapper{maxLevel: maxLevel}
}

func (w *boxPlatformLogWriterWrapper) DisableColors() bool { return true }

func (w *boxPlatformLogWriterWrapper) WriteMessage(level uint8, message string) {
	if level > w.maxLevel || neko_log.LogWriter == nil {
		return
	}
	if !strings.HasSuffix(message, "\n") {
		message += "\n"
	}
	neko_log.LogWriter.Write([]byte(message))
}
