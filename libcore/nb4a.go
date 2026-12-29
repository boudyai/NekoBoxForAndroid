package libcore

import (
	"fmt"
	"libcore/device"
	"os"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	_ "unsafe"

	"log"

	"github.com/matsuridayo/libneko/neko_common"
	"github.com/matsuridayo/libneko/neko_log"
	"github.com/sagernet/sing-box/option"
	"golang.org/x/sys/unix"
)

//go:linkname resourcePaths github.com/sagernet/sing-box/constant.resourcePaths
var resourcePaths []string

func NekoLogPrintln(s string) {
	log.Println(s)
}

func NekoLogClear() {
	neko_log.LogWriter.Truncate()
}

var (
	lastForceGcUnix       atomic.Int64
	lastSleepFreeUnix     atomic.Int64
	runtimePolicyInitOnce sync.Once
)

// applyMobileRuntimePolicy tunes Go's scheduler, GC target, and soft memory limit for mobile VPN:
//   - Capping GOMAXPROCS (<=4 for :bg VPN core, <=2 for Android UI helper) keeps work on
//     efficiency/mid cores on 8-12 core mobile SoCs, eliminates work-stealing spin & futex
//     thrashing, and shrinks per-P mcache memory while sustaining >2 Gbps throughput.
//   - GOGC=200 with GOMEMLIMIT (48 MiB :bg, 32 MiB Android UI helper) cuts active GC cycles &
//     pauses while bounding worst-case heap footprint without GC thrashing.
// Explicit GOMAXPROCS/GOGC/GOMEMLIMIT environment variables are respected when set.
func applyMobileRuntimePolicy(bgProcess bool, isAndroid bool) {
	if os.Getenv("GOMAXPROCS") == "" {
		maxProcs := 4
		if !bgProcess && isAndroid {
			// Android UI helper process (URL test / HTTP client) only needs <=2 threads.
			maxProcs = 2
		}
		if n := runtime.NumCPU(); n < maxProcs {
			maxProcs = n
		}
		if maxProcs < 1 {
			maxProcs = 1
		}
		runtime.GOMAXPROCS(maxProcs)
	}
	if os.Getenv("GOGC") == "" {
		debug.SetGCPercent(200)
	}
	if os.Getenv("GOMEMLIMIT") == "" {
		if bgProcess || !isAndroid {
			debug.SetMemoryLimit(48 << 20)
		} else {
			debug.SetMemoryLimit(32 << 20)
		}
	}
}

func ensureMobileRuntimePolicy() {
	runtimePolicyInitOnce.Do(func() {
		applyMobileRuntimePolicy(isBgProcess, intfNB4A != nil)
	})
}

func ForceGc() {
	now := time.Now().Unix()
	prev := lastForceGcUnix.Load()
	if now-prev < 15 {
		return
	}
	if !lastForceGcUnix.CompareAndSwap(prev, now) {
		return
	}
	go debug.FreeOSMemory()
}

// releaseIdleMemory returns unused heap pages to the OS when entering deep sleep,
// gated by a 60s cooldown and a 4 MiB reclaimable-heap threshold to avoid thrashing.
func releaseIdleMemory() {
	now := time.Now().Unix()
	prev := lastSleepFreeUnix.Load()
	if now-prev < 60 {
		return
	}
	var ms runtime.MemStats
	runtime.ReadMemStats(&ms)
	reclaimable := uint64(0)
	if ms.HeapIdle > ms.HeapReleased {
		reclaimable = ms.HeapIdle - ms.HeapReleased
	}
	if reclaimable < 4<<20 {
		return
	}
	if !lastSleepFreeUnix.CompareAndSwap(prev, now) {
		return
	}
	go debug.FreeOSMemory()
}

func InitCore(process, cachePath, internalAssets, externalAssets string,
	maxLogSizeKb int32, logEnable bool,
	if1 NB4AInterface, if2 BoxPlatformInterface, if3 LocalDNSTransport,
) {
	defer device.DeferPanicToError("InitCore", func(err error) { log.Println(err) })
	isBgProcess = strings.HasSuffix(process, ":bg")
	neko_common.RunMode = neko_common.RunMode_NekoBoxForAndroid
	intfNB4A = if1
	setIntfBox(if2)

	// Apply mobile GC/memory budget after process role & Android interface are known.
	applyMobileRuntimePolicy(isBgProcess, if1 != nil)
	runtimePolicyInitOnce.Do(func() {})

	if if2 != nil {
		useProcfs = if2.UseProcFS()
	}
	if if3 != nil {
		gLocalDNSTransport = newPlatformTransport(if3, "", option.LocalDNSServerOptions{})
	}

	// Working dir
	tmp := filepath.Join(cachePath, "../no_backup")
	os.MkdirAll(tmp, 0755)
	os.Chdir(tmp)

	// sing-box fs
	resourcePaths = append(resourcePaths, externalAssets)
	externalAssetsPath = externalAssets
	internalAssetsPath = internalAssets

	// Load optional private ca.pem synchronously before returning so lazy :bg InitCore()
	// immediately followed by NewSingBoxInstance() never misses user CAs.
	ensureCustomCALoaded()

	// Set up log
	if maxLogSizeKb < 50 {
		maxLogSizeKb = 50
	}
	neko_log.LogWriterDisable = !logEnable
	neko_log.TruncateOnStart = isBgProcess
	neko_log.SetupLog(int(maxLogSizeKb)*1024, filepath.Join(cachePath, "neko.log"))

	// Set up some component
	go func() {
		defer device.DeferPanicToError("InitCore-go", func(err error) { log.Println(err) })
		device.GoDebug(process)

		// bg
		if isBgProcess {
			ensureAssetsExtracted()
		}
	}()
}

func sendFdToProtect(fd int, path string) error {
	socketFd, err := unix.Socket(unix.AF_UNIX, unix.SOCK_STREAM, 0)
	if err != nil {
		return fmt.Errorf("failed to create unix socket: %w", err)
	}
	defer unix.Close(socketFd)

	var timeout unix.Timeval
	timeout.Usec = 100 * 1000

	_ = unix.SetsockoptTimeval(socketFd, unix.SOL_SOCKET, unix.SO_RCVTIMEO, &timeout)
	_ = unix.SetsockoptTimeval(socketFd, unix.SOL_SOCKET, unix.SO_SNDTIMEO, &timeout)

	err = unix.Connect(socketFd, &unix.SockaddrUnix{Name: path})
	if err != nil {
		return fmt.Errorf("failed to connect: %w", err)
	}

	err = unix.Sendmsg(socketFd, nil, unix.UnixRights(fd), nil, 0)
	if err != nil {
		return fmt.Errorf("failed to send: %w", err)
	}

	dummy := []byte{1}
	n, err := unix.Read(socketFd, dummy)
	if err != nil {
		return fmt.Errorf("failed to receive: %w", err)
	}
	if n != 1 {
		return fmt.Errorf("socket closed unexpectedly")
	}
	return nil
}
