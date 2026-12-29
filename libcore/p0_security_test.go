package libcore

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/option"
	"github.com/ulikunitz/xz"
)

func createTestZip(t *testing.T, entries map[string]string) string {
	t.Helper()
	zipPath := filepath.Join(t.TempDir(), "test.zip")
	f, err := os.Create(zipPath)
	if err != nil {
		t.Fatalf("create zip: %v", err)
	}
	w := zip.NewWriter(f)
	for name, body := range entries {
		fw, err := w.Create(name)
		if err != nil {
			t.Fatalf("zip entry %s: %v", name, err)
		}
		if _, err := fw.Write([]byte(body)); err != nil {
			t.Fatalf("zip write %s: %v", name, err)
		}
	}
	if err := w.Close(); err != nil {
		t.Fatalf("zip close: %v", err)
	}
	if err := f.Close(); err != nil {
		t.Fatalf("file close: %v", err)
	}
	return zipPath
}

func TestUnzipRejectsZipSlip(t *testing.T) {
	base := t.TempDir()
	dest := filepath.Join(base, "extract")
	archive := createTestZip(t, map[string]string{
		"../../escaped.txt": "pwned",
	})

	err := Unzip(archive, dest)
	if err == nil {
		t.Fatalf("expected Zip Slip archive to fail, got nil")
	}
	if _, statErr := os.Stat(filepath.Join(base, "escaped.txt")); !os.IsNotExist(statErr) {
		t.Fatalf("Zip Slip wrote outside destination directory")
	}
}

func TestUnzipExtractsValidArchive(t *testing.T) {
	dest := filepath.Join(t.TempDir(), "out")
	archive := createTestZip(t, map[string]string{
		"nested/dir/hello.txt": "hello world",
	})

	if err := Unzip(archive, dest); err != nil {
		t.Fatalf("Unzip failed on valid archive: %v", err)
	}
	got, err := os.ReadFile(filepath.Join(dest, "nested", "dir", "hello.txt"))
	if err != nil {
		t.Fatalf("read extracted file: %v", err)
	}
	if string(got) != "hello world" {
		t.Fatalf("unexpected content: %q", string(got))
	}
}

func TestUnxzExtractsValidPayload(t *testing.T) {
	dir := t.TempDir()
	xzPath := filepath.Join(dir, "sample.xz")
	outPath := filepath.Join(dir, "sample.out")

	var buf bytes.Buffer
	w, err := xz.NewWriter(&buf)
	if err != nil {
		t.Fatalf("xz writer: %v", err)
	}
	if _, err := w.Write([]byte("compressed-payload")); err != nil {
		t.Fatalf("xz write: %v", err)
	}
	if err := w.Close(); err != nil {
		t.Fatalf("xz close: %v", err)
	}
	if err := os.WriteFile(xzPath, buf.Bytes(), 0o644); err != nil {
		t.Fatalf("write xz: %v", err)
	}

	if err := Unxz(xzPath, outPath); err != nil {
		t.Fatalf("Unxz failed: %v", err)
	}
	got, err := os.ReadFile(outPath)
	if err != nil {
		t.Fatalf("read output: %v", err)
	}
	if string(got) != "compressed-payload" {
		t.Fatalf("unexpected Unxz content: %q", string(got))
	}
}

type fakeLocalDNS struct {
	result string
}

func (f *fakeLocalDNS) Raw() bool            { return false }
func (f *fakeLocalDNS) NetworkHandle() int64 { return 0 }
func (f *fakeLocalDNS) Lookup(ctx *ExchangeContext, network string, domain string) error {
	go func() {
		ctx.Success(f.result)
	}()
	return nil
}
func (f *fakeLocalDNS) Exchange(ctx *ExchangeContext, message []byte) error { return nil }

func TestExchangeContextSuccessSignalsDone(t *testing.T) {
	tr := newPlatformTransport(&fakeLocalDNS{result: "93.184.216.34\n"}, "local", option.LocalDNSServerOptions{})
	msg := new(mDNS.Msg)
	msg.SetQuestion("example.com.", mDNS.TypeA)

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()

	resp, err := tr.Exchange(ctx, msg)
	if err != nil {
		t.Fatalf("Exchange failed (possible deadlock): %v", err)
	}
	if len(resp.Answer) == 0 {
		t.Fatalf("expected DNS answer, got 0 records")
	}
}

type fakeBoxPlatform struct {
	uid             int32
	wifi            string
	packageByUidHit atomic.Bool
}

func (f *fakeBoxPlatform) AutoDetectInterfaceControl(fd int32) error                { return nil }
func (f *fakeBoxPlatform) OpenTun(singTunOptionsJson, tunPlatformOptionsJson string) (int, error) {
	return 0, nil
}
func (f *fakeBoxPlatform) UseProcFS() bool { return false }
func (f *fakeBoxPlatform) FindConnectionOwner(ipProtocol int32, sourceAddress string, sourcePort int32, destinationAddress string, destinationPort int32) (int32, error) {
	return f.uid, nil
}
func (f *fakeBoxPlatform) PackageNameByUid(uid int32) (string, error) {
	f.packageByUidHit.Store(true)
	return "android", nil
}
func (f *fakeBoxPlatform) UIDByPackageName(packageName string) (int32, error) { return 0, nil }
func (f *fakeBoxPlatform) WIFIState() string                                  { return f.wifi }
func (f *fakeBoxPlatform) StartDefaultInterfaceMonitor(listener InterfaceUpdateListener) error {
	return nil
}
func (f *fakeBoxPlatform) CloseDefaultInterfaceMonitor(listener InterfaceUpdateListener) error {
	return nil
}
func (f *fakeBoxPlatform) GetInterfaces() (string, error) { return "[]", nil }

func TestFindProcessInfoRejectsInvalidUidAndReadWifiNoPanic(t *testing.T) {
	prevIntf := getIntfBox()
	prevUseProcfs := useProcfs
	defer func() {
		setIntfBox(prevIntf)
		useProcfs = prevUseProcfs
	}()

	fake := &fakeBoxPlatform{uid: -1, wifi: "malformed-no-comma"}
	setIntfBox(fake)
	useProcfs = false

	w := newBoxPlatformInterface(fake)
	info, err := w.FindConnectionOwner(&adapter.FindConnectionOwnerRequest{
		IpProtocol:         6, // TCP
		SourceAddress:      "127.0.0.1",
		SourcePort:         12345,
		DestinationAddress: "1.1.1.1",
		DestinationPort:    443,
	})
	if err == nil || info != nil {
		t.Fatalf("expected error for INVALID_UID (-1), got info=%v err=%v", info, err)
	}
	if fake.packageByUidHit.Load() {
		t.Fatalf("PackageNameByUid should not be called for INVALID_UID (-1)")
	}

	ws := w.ReadWIFIState(context.Background())
	if ws.SSID != "" || ws.BSSID != "" {
		t.Fatalf("expected empty WIFIState on malformed string, got %+v", ws)
	}
}

func TestStrictSocks5DoesNotFallbackToDirect(t *testing.T) {
	var directHits atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		directHits.Add(1)
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte("leaked-direct"))
	}))
	defer srv.Close()

	// Find a closed localhost TCP port
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	closedPort := ln.Addr().(*net.TCPAddr).Port
	_ = ln.Close()

	client := NewHttpClient()
	defer client.Close()
	client.StrictSocks5(int32(closedPort))
	client.TryH3Direct()

	req := client.NewRequest()
	if err := req.SetURL(srv.URL); err != nil {
		t.Fatalf("SetURL: %v", err)
	}
	resp, err := req.Execute()
	if err == nil || resp != nil {
		t.Fatalf("expected StrictSocks5 to fail closed, got resp=%v err=%v", resp, err)
	}
	if directHits.Load() != 0 {
		t.Fatalf("StrictSocks5 leaked %d direct request(s)", directHits.Load())
	}
}

func TestCustomCACertsPrivateStore(t *testing.T) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("gen key: %v", err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "Test Private CA"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
		IsCA:         true,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatalf("create cert: %v", err)
	}
	pemBytes := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})

	// Invalid PEM block must be rejected and must not overwrite valid loaded certs
	badPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: []byte("not-a-valid-der-cert")})
	updateRootCACerts(badPEM)

	updateRootCACerts(pemBytes)
	certs := getCustomCACerts()
	if len(certs) != 1 {
		t.Fatalf("expected 1 custom CA cert, got %d", len(certs))
	}
	if customRootCAsPool() == nil {
		t.Fatalf("expected non-nil customRootCAsPool")
	}
}

func TestSingBoxV114SchemaAndQueryStatsBatch(t *testing.T) {
	tmp := t.TempDir()
	t.Chdir(tmp)
	// Validates the exact sing-box v1.14.9 config shape emitted by ConfigBuilder.kt
	// (typed DNS servers with no empty-direct detour on dns-direct, detour="proxy" on dns-remote,
	// FakeIP server, default_domain_resolver, route sniff/resolve/predefined, WireGuard endpoint,
	// non-paused NetworkManager, no cache.db lock contention, and lock-free QueryStatsBatch).
	cfg := `{
		"log": {"level": "panic"},
		"dns": {
			"servers": [
				{"type": "local", "tag": "dns-local"},
				{"type": "https", "tag": "dns-direct", "server": "223.5.5.5", "path": "/dns-query"},
				{"type": "https", "tag": "dns-remote", "server": "dns.google", "path": "/dns-query", "detour": "proxy", "domain_resolver": "dns-direct"},
				{"type": "fakeip", "tag": "dns-fake", "inet4_range": "198.18.0.0/15", "inet6_range": "fc00::/18"}
			],
			"rules": [
				{"domain": ["example.com"], "server": "dns-direct"},
				{"domain": ["ads.invalid"], "action": "predefined", "rcode": "NOERROR"},
				{"inbound": ["tun-in"], "query_type": ["A"], "server": "dns-fake", "disable_cache": true}
			],
			"final": "dns-remote",
			"strategy": "ipv4_only"
		},
		"inbounds": [
			{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": 0}
		],
		"endpoints": [
			{
				"type": "wireguard",
				"tag": "wg-test",
				"address": ["10.0.0.2/32"],
				"private_key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
				"peers": [
					{
						"address": "127.0.0.1",
						"port": 51820,
						"public_key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
						"allowed_ips": ["0.0.0.0/0", "::/0"],
						"reserved": [1, 2, 3]
					}
				]
			}
		],
		"outbounds": [
			{"type": "socks", "tag": "proxy", "server": "127.0.0.1", "server_port": 1080},
			{"type": "direct", "tag": "direct"},
			{"type": "direct", "tag": "bypass"}
		],
		"route": {
			"final": "proxy",
			"default_domain_resolver": {"server": "dns-direct", "strategy": "prefer_ipv4"},
			"rules": [
				{"action": "sniff"},
				{"port": [53], "action": "hijack-dns"},
				{"protocol": ["dns"], "action": "hijack-dns"},
				{"action": "resolve", "strategy": "ipv4_only"}
			]
		}
	}`

	inst, err := NewSingBoxInstance(cfg, nil)
	if err != nil {
		t.Fatalf("NewSingBoxInstance failed on v1.14.9 schema: %v", err)
	}
	defer inst.Close()

	if err := inst.Start(); err != nil {
		t.Fatalf("BoxInstance.Start() failed on v1.14.9 schema: %v", err)
	}

	if inst.pauseManager == nil {
		t.Fatalf("expected non-nil pauseManager on BoxInstance")
	}
	if inst.pauseManager.IsPaused() {
		t.Fatalf("expected pauseManager not to be NetworkPaused after Start()")
	}

	// Ensure no spurious cache.db file was created and a concurrent second instance starts cleanly
	if _, err := os.Stat(filepath.Join(tmp, "cache.db")); err == nil {
		t.Fatalf("unexpected cache.db created when CacheFile option is disabled")
	}
	inst2, err := NewSingBoxInstance(cfg, nil)
	if err != nil {
		t.Fatalf("concurrent NewSingBoxInstance #2 failed: %v", err)
	}
	defer inst2.Close()
	if err := inst2.Start(); err != nil {
		t.Fatalf("concurrent BoxInstance #2 Start() failed: %v", err)
	}

	inst.SetV2rayStats("proxy\nbypass")
	if got := inst.QueryStatsBatch("proxy\nbypass"); got != "" {
		t.Fatalf("expected empty batch delta at idle, got %q", got)
	}
	// Exercise Sleep/Wake and verify DeviceWake actually unpauses
	inst.Sleep()
	if !inst.pauseManager.IsPaused() {
		t.Fatalf("expected pauseManager to be paused after Sleep()")
	}
	inst.Wake()
	if inst.pauseManager.IsPaused() {
		t.Fatalf("expected pauseManager to unpause after Wake()")
	}
}
