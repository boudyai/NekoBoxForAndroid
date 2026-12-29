package libcore

import (
	"context"
	"errors"
	"fmt"
	"io"
	"libcore/boxapi"
	"libcore/device"
	"log"
	"net"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"

	"github.com/matsuridayo/libneko/protect_server"
	"github.com/matsuridayo/libneko/speedtest"
	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/urltest"
	"github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/group"
	tun "github.com/sagernet/sing-tun"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/pause"
)

// atomicStatsTracker is permanently registered on Router before Box.Start()
// so SetV2rayStats() only performs an atomic pointer store without racing on Router.trackers.
type atomicStatsTracker struct {
	v2api *atomic.Pointer[boxapi.SbV2rayServer]
}

var _ adapter.ConnectionTracker = (*atomicStatsTracker)(nil)

func (t *atomicStatsTracker) RoutedConnection(ctx context.Context, conn net.Conn, metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound) net.Conn {
	if s := t.v2api.Load(); s != nil {
		return s.StatsService().RoutedConnection(ctx, conn, metadata, matchedRule, matchOutbound)
	}
	return conn
}

func (t *atomicStatsTracker) RoutedPacketConnection(ctx context.Context, conn N.PacketConn, metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound) N.PacketConn {
	if s := t.v2api.Load(); s != nil {
		return s.StatsService().RoutedPacketConnection(ctx, conn, metadata, matchedRule, matchOutbound)
	}
	return conn
}

func (t *atomicStatsTracker) RoutedFlow(ctx context.Context, metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound) tun.FlowTracker {
	if s := t.v2api.Load(); s != nil {
		return s.StatsService().RoutedFlow(ctx, metadata, matchedRule, matchOutbound)
	}
	return nil
}

var (
	mainInstanceMu sync.Mutex
	mainInstance   *BoxInstance
	protectCloser  io.Closer
)

func getMainInstance() *BoxInstance {
	mainInstanceMu.Lock()
	defer mainInstanceMu.Unlock()
	return mainInstance
}

func VersionBox() string {
	sbVersion := constant.Version
	var tags string
	debugInfo, loaded := debug.ReadBuildInfo()
	if loaded {
		if sbVersion == "" || sbVersion == "unknown" {
			for _, dep := range debugInfo.Deps {
				if dep.Path == "github.com/sagernet/sing-box" && dep.Version != "" {
					sbVersion = strings.TrimPrefix(dep.Version, "v")
					break
				}
			}
		}
		for _, setting := range debugInfo.Settings {
			switch setting.Key {
			case "-tags":
				tags = setting.Value
			}
		}
	}

	version := []string{
		"sing-box: " + sbVersion,
		runtime.Version() + "@" + runtime.GOOS + "/" + runtime.GOARCH,
	}

	if tags != "" {
		version = append(version, tags)
	}

	return strings.Join(version, "\n")
}

func ResetAllConnections(system bool) {
	if system {
		if inst := getMainInstance(); inst != nil && inst.Box != nil {
			inst.Box.Network().ResetNetwork(context.Background())
		}
		log.Println("Reset system connections done")
	} else {
		if inst := getMainInstance(); inst != nil && inst.Box != nil {
			inst.Box.CloseIdleConnections()
		}
	}
}

type BoxInstance struct {
	access sync.Mutex

	*box.Box
	ctx            context.Context
	cancel         context.CancelFunc
	state          int

	v2api          atomic.Pointer[boxapi.SbV2rayServer]
	selector       *group.Selector
	historyStorage *urltest.HistoryStorage
	pauseManager   pause.Manager
}

// materializeLegacyGeoRuleSets resolves legacy "geoip:<code>" and "geosite:<code>"
// local rule-set entries into vanilla sing-box inline rule-sets using geoip.db / geosite.db,
// opening each database at most once per instance creation.
func materializeLegacyGeoRuleSets(options *option.Options) error {
	if options.Route == nil || len(options.Route.RuleSet) == 0 {
		return nil
	}
	var (
		geoipDB   *geoipCache
		geositeR  *geositeDB
		geoipErr  error
		geositeEr error
	)
	defer func() {
		if geositeR != nil {
			_ = geositeR.Close()
		}
	}()

	for i := range options.Route.RuleSet {
		rs := &options.Route.RuleSet[i]
		if rs.Type != constant.RuleSetTypeLocal {
			continue
		}
		path := rs.LocalOptions.Path
		switch {
		case strings.HasPrefix(path, "geoip:"):
			code := strings.TrimPrefix(path, "geoip:")
			if geoipDB == nil && geoipErr == nil {
				geoipDB, geoipErr = loadGeoIPCache(filepath.Join(externalAssetsPath, "geoip.db"))
			}
			if geoipErr != nil {
				return fmt.Errorf("load geoip.db for %s: %w", path, geoipErr)
			}
			rules, err := geoipDB.Rules(code)
			if err != nil {
				return err
			}
			rs.Type = constant.RuleSetTypeInline
			rs.Format = ""
			rs.LocalOptions = option.LocalRuleSet{}
			rs.InlineOptions = option.PlainRuleSet{Rules: rules}

		case strings.HasPrefix(path, "geosite:"):
			code := strings.TrimPrefix(path, "geosite:")
			if geositeR == nil && geositeEr == nil {
				geositeR, geositeEr = openGeoSiteDB(filepath.Join(externalAssetsPath, "geosite.db"))
			}
			if geositeEr != nil {
				return fmt.Errorf("load geosite.db for %s: %w", path, geositeEr)
			}
			rules, err := geositeR.Rules(code)
			if err != nil {
				return err
			}
			rs.Type = constant.RuleSetTypeInline
			rs.Format = ""
			rs.LocalOptions = option.LocalRuleSet{}
			rs.InlineOptions = option.PlainRuleSet{Rules: rules}
		}
	}
	return nil
}

func NewSingBoxInstance(config string, localTransport LocalDNSTransport) (b *BoxInstance, err error) {
	defer device.DeferPanicToError("NewSingBoxInstance", func(err_ error) { err = err_ })

	// create box context
	ctx, cancel := context.WithCancel(context.Background())
	ctx = box.Context(ctx,
		nekoboxAndroidInboundRegistry(),
		nekoboxAndroidOutboundRegistry(),
		nekoboxAndroidEndpointRegistry(),
		nekoboxAndroidDNSTransportRegistry(localTransport),
		nekoboxAndroidServiceRegistry(),
		nekoboxAndroidCertificateProviderRegistry(),
	)
	ctx = service.ContextWithDefaultRegistry(ctx)
	ctx = pause.WithDefaultManager(ctx)
	service.MustRegister[adapter.PlatformInterface](ctx, newBoxPlatformInterface(getIntfBox()))

	historyStorage := urltest.NewHistoryStorage()
	ctx = service.ContextWithPtr(ctx, historyStorage)

	// parse options
	var options option.Options
	err = options.UnmarshalJSONContext(ctx, []byte(config))
	if err != nil {
		cancel()
		return nil, fmt.Errorf("decode config: %v", err)
	}

	if err = materializeLegacyGeoRuleSets(&options); err != nil {
		cancel()
		return nil, fmt.Errorf("materialize geo rule-sets: %v", err)
	}

	// Append optional private ca.pem certificates on top of system CAs without replacing systemPool
	if customCerts := getCustomCACerts(); len(customCerts) > 0 {
		if options.Certificate == nil {
			options.Certificate = &option.CertificateOptions{
				Store: constant.CertificateStoreSystem,
			}
		}
		if options.Certificate.Store == "" || options.Certificate.Store == constant.CertificateStoreSystem {
			options.Certificate.Certificate = append(options.Certificate.Certificate, customCerts...)
		}
	}

	// create box (pass nil PlatformLogWriter so sing-box does not unconditionally open
	// an exclusive bbolt cache.db lock that breaks concurrent TestInstance URL tests, then
	// attach our platform log writer directly to LogFactory).
	instance, err := box.New(box.Options{
		Options: options,
		Context: ctx,
	})
	if err != nil {
		cancel()
		return nil, fmt.Errorf("create service: %v", err)
	}
	if lf := instance.LogFactory(); lf != nil {
		lf.AttachPlatformWriter(boxPlatformLogWriter)
	}

	b = &BoxInstance{
		Box:            instance,
		ctx:            ctx,
		cancel:         cancel,
		historyStorage: historyStorage,
		pauseManager:   service.FromContext[pause.Manager](ctx),
	}

	// Register a permanent lock-free tracker BEFORE Start() so SetV2rayStats() never mutates Router.trackers post-start.
	instance.Router().AppendTracker(&atomicStatsTracker{v2api: &b.v2api})

	// selector (watcher is started inside Start() once initial selection is populated)
	if proxy, ok := b.Outbound().Outbound("proxy"); ok {
		if selector, ok := proxy.(*group.Selector); ok {
			b.selector = selector
		}
	}

	return b, nil
}

func (b *BoxInstance) Start() (err error) {
	b.access.Lock()
	defer b.access.Unlock()

	defer device.DeferPanicToError("box.Start", func(err_ error) { err = err_ })

	if b.state == 0 {
		if err := b.Box.Start(); err != nil {
			return err
		}
		b.state = 1
		if b.selector != nil {
			watchSelectorChanges(b.ctx, b.historyStorage, b.selector)
		}
		return nil
	}
	return errors.New("already started")
}

func (b *BoxInstance) Close() (err error) {
	b.access.Lock()
	defer b.access.Unlock()

	defer device.DeferPanicToError("box.Close", func(err_ error) { err = err_ })

	// no double close
	if b.state == 2 {
		return nil
	}
	b.state = 2

	// clear main instance
	mainInstanceMu.Lock()
	if mainInstance == b {
		mainInstance = nil
		goServeProtectLocked(false)
	}
	mainInstanceMu.Unlock()

	// close box
	if b.cancel != nil {
		b.cancel()
	}
	if b.Box != nil {
		b.Box.Close()
	}

	return nil
}

func (b *BoxInstance) Sleep() {
	if b.pauseManager != nil {
		b.pauseManager.DevicePause()
	}
	if b.Box != nil {
		b.Box.CloseIdleConnections()
	}
}

func (b *BoxInstance) Wake() {
	if b.pauseManager != nil {
		b.pauseManager.DeviceWake()
	}
}

func (b *BoxInstance) SetAsMain() {
	mainInstanceMu.Lock()
	defer mainInstanceMu.Unlock()
	mainInstance = b
	goServeProtectLocked(true)
}

func (b *BoxInstance) SetV2rayStats(outbounds string) {
	b.access.Lock()
	defer b.access.Unlock()
	if b.v2api.Load() != nil {
		log.Println("duplicate call of SetV2rayStats")
		return
	}
	v2api := boxapi.NewSbV2rayServer(option.V2RayStatsServiceOptions{
		Enabled:   true,
		Outbounds: strings.Split(outbounds, "\n"),
	})
	b.v2api.Store(v2api)
}

func (b *BoxInstance) QueryStats(tag, direct string) int64 {
	v2api := b.v2api.Load()
	if v2api == nil {
		return 0
	}
	return v2api.QueryOutboundStats(tag, direct)
}

// QueryStatsBatch reads and resets uplink/downlink counters for all newline-separated
// outbound tags in a single JNI crossing, returning "tag\ttx\trx\n" lines for tags with non-zero deltas.
func (b *BoxInstance) QueryStatsBatch(tags string) string {
	v2api := b.v2api.Load()
	if v2api == nil || tags == "" {
		return ""
	}
	var sb strings.Builder
	start := 0
	for start <= len(tags) {
		end := strings.IndexByte(tags[start:], '\n')
		var tag string
		if end < 0 {
			tag = tags[start:]
			start = len(tags) + 1
		} else {
			tag = tags[start : start+end]
			start += end + 1
		}
		if tag == "" {
			continue
		}
		tx, rx := v2api.QueryOutboundPair(tag)
		if tx != 0 || rx != 0 {
			sb.WriteString(tag)
			sb.WriteByte('\t')
			sb.WriteString(strconv.FormatInt(tx, 10))
			sb.WriteByte('\t')
			sb.WriteString(strconv.FormatInt(rx, 10))
			sb.WriteByte('\n')
		}
	}
	return sb.String()
}

func (b *BoxInstance) SelectOutbound(tag string) bool {
	if b.selector != nil {
		return b.selector.SelectOutbound(tag)
	}
	return false
}

func UrlTest(i *BoxInstance, link string, timeout int32) (latency int32, err error) {
	defer device.DeferPanicToError("box.UrlTest", func(err_ error) { err = err_ })
	var connectionTracker adapter.ConnectionTracker
	if i != nil {
		if v2api := i.v2api.Load(); v2api != nil {
			connectionTracker = v2api.StatsService()
		}
		return speedtest.UrlTest(boxapi.CreateProxyHttpClient(i.Box, connectionTracker), link, timeout, speedtest.UrlTestStandard_RTT)
	}
	inst := getMainInstance()
	if inst == nil {
		return speedtest.UrlTest(boxapi.CreateProxyHttpClient(nil, nil), link, timeout, speedtest.UrlTestStandard_RTT)
	}
	if v2api := inst.v2api.Load(); v2api != nil {
		connectionTracker = v2api.StatsService()
	}
	return speedtest.UrlTest(boxapi.CreateProxyHttpClient(inst.Box, connectionTracker), link, timeout, speedtest.UrlTestStandard_RTT)
}

func goServeProtectLocked(start bool) {
	if protectCloser != nil {
		_ = protectCloser.Close()
		protectCloser = nil
	}
	if start {
		protectCloser = protect_server.ServeProtect("protect_path", false, 0, func(fd int) {
			if iif := getIntfBox(); iif != nil {
				_ = iif.AutoDetectInterfaceControl(int32(fd))
			}
		})
	}
}
