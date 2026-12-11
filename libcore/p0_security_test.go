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
	"net/netip"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	mDNS "github.com/miekg/dns"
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

func TestFindProcessInfoRejectsInvalidUidAndReadWifiNoPanic(t *testing.T) {
	prevIntf := intfBox
	prevUseProcfs := useProcfs
	defer func() {
		intfBox = prevIntf
		useProcfs = prevUseProcfs
	}()

	fake := &fakeBoxPlatform{uid: -1, wifi: "malformed-no-comma"}
	intfBox = fake
	useProcfs = false

	w := &boxPlatformInterfaceWrapper{}
	info, err := w.FindProcessInfo(
		context.Background(),
		"tcp",
		netip.MustParseAddrPort("127.0.0.1:12345"),
		netip.MustParseAddrPort("1.1.1.1:443"),
	)
	if err == nil || info != nil {
		t.Fatalf("expected error for INVALID_UID (-1), got info=%v err=%v", info, err)
	}
	if fake.packageByUidHit.Load() {
		t.Fatalf("PackageNameByUid should not be called for INVALID_UID (-1)")
	}

	ws := w.ReadWIFIState()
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
	// SystemCertificates must return nil so sing-box preserves x509.SystemCertPool()
	w := &boxPlatformInterfaceWrapper{}
	if sys := w.SystemCertificates(); sys != nil {
		t.Fatalf("expected SystemCertificates() == nil to preserve system root CAs, got %d certs", len(sys))
	}
}
