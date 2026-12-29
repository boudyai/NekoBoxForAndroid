package libcore

import (
	"sync"

	C "github.com/sagernet/sing-box/constant"
)

const (
	InterfaceTypeWIFI     int32 = int32(C.InterfaceTypeWIFI)
	InterfaceTypeCellular int32 = int32(C.InterfaceTypeCellular)
	InterfaceTypeEthernet int32 = int32(C.InterfaceTypeEthernet)
	InterfaceTypeOther    int32 = int32(C.InterfaceTypeOther)
)

var (
	intfMu   sync.RWMutex
	intfBox  BoxPlatformInterface
	intfNB4A NB4AInterface
)

var useProcfs bool
var isBgProcess bool

func getIntfBox() BoxPlatformInterface {
	intfMu.RLock()
	defer intfMu.RUnlock()
	return intfBox
}

func setIntfBox(iif BoxPlatformInterface) {
	intfMu.Lock()
	intfBox = iif
	intfMu.Unlock()
}

type NB4AInterface interface {
	UseOfficialAssets() bool
	Selector_OnProxySelected(selectorTag string, tag string)
}

type InterfaceUpdateListener interface {
	ID() int64
	UpdateDefaultInterface(interfaceName string, interfaceIndex int32, isExpensive bool, isConstrained bool, resetNetwork bool)
}

type BoxPlatformInterface interface {
	AutoDetectInterfaceControl(fd int32) error
	OpenTun(singTunOptionsJson, tunPlatformOptionsJson string) (int, error)
	UseProcFS() bool
	FindConnectionOwner(ipProtocol int32, sourceAddress string, sourcePort int32, destinationAddress string, destinationPort int32) (int32, error)
	PackageNameByUid(uid int32) (string, error)
	UIDByPackageName(packageName string) (int32, error)
	WIFIState() string
	StartDefaultInterfaceMonitor(listener InterfaceUpdateListener) error
	CloseDefaultInterfaceMonitor(listener InterfaceUpdateListener) error
	GetInterfaces() (string, error)
}
