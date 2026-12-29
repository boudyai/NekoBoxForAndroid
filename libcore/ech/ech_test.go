package ech

import (
	"context"
	"crypto/tls"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	mDNS "github.com/miekg/dns"
)

func newMockDoHServer(t *testing.T, echPayload []byte, ttl uint32, hits *atomic.Int32) *httptest.Server {
	t.Helper()
	return httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if hits != nil {
			hits.Add(1)
		}
		if r.Method != http.MethodPost {
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
			return
		}
		if r.Header.Get("Content-Type") != "application/dns-message" {
			http.Error(w, "bad content-type", http.StatusUnsupportedMediaType)
			return
		}
		body, err := io.ReadAll(r.Body)
		if err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		req := new(mDNS.Msg)
		if err := req.Unpack(body); err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		resp := new(mDNS.Msg)
		resp.SetReply(req)
		if len(req.Question) > 0 && req.Question[0].Qtype == mDNS.TypeHTTPS && len(echPayload) > 0 {
			resp.Answer = append(resp.Answer, &mDNS.HTTPS{
				SVCB: mDNS.SVCB{
					Hdr: mDNS.RR_Header{
						Name:   req.Question[0].Name,
						Rrtype: mDNS.TypeHTTPS,
						Class:  mDNS.ClassINET,
						Ttl:    ttl,
					},
					Priority: 1,
					Target:   ".",
					Value: []mDNS.SVCBKeyValue{
						&mDNS.SVCBECHConfig{ECH: echPayload},
					},
				},
			})
		}
		packed, err := resp.Pack()
		if err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "application/dns-message")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(packed)
	}))
}

func TestECHFetchOverEncryptedDoH(t *testing.T) {
	wantECH := []byte{0x00, 0x20, 0xfe, 0x0d, 0x01, 0x02, 0x03, 0x04}
	var hits atomic.Int32
	srv := newMockDoHServer(t, wantECH, 300, &hits)
	defer srv.Close()

	cfg := NewECHClientConfigWithDoH("crypto.cloudflare.com", &tls.Config{MinVersion: tls.VersionTLS13}, srv.URL, srv.Client())
	got, err := cfg.FetchECHConfigList(context.Background())
	if err != nil {
		t.Fatalf("FetchECHConfigList failed: %v", err)
	}
	if string(got) != string(wantECH) {
		t.Fatalf("ECH payload mismatch: got %x, want %x", got, wantECH)
	}
	if hits.Load() != 1 {
		t.Fatalf("expected 1 DoH request, got %d", hits.Load())
	}
}

func TestECHRejectsPlaintextDoHURLs(t *testing.T) {
	prev := GetDoHServer()
	defer func() { _ = SetDoHServer(prev) }()

	for _, bad := range []string{
		"",
		"http://1.1.1.1/dns-query",
		"udp://1.1.1.1:53",
		"tcp://8.8.8.8:53",
		"https://",
		"https://:443/dns-query",
	} {
		if err := SetDoHServer(bad); err == nil {
			t.Fatalf("expected SetDoHServer(%q) to fail", bad)
		}
		cfg := NewECHClientConfigWithDoH("example.com", nil, bad, nil)
		if _, err := cfg.FetchECHConfigList(context.Background()); err == nil {
			t.Fatalf("expected FetchECHConfigList with %q to fail closed", bad)
		}
	}

	if err := SetDoHServer("https://8.8.8.8/dns-query"); err != nil {
		t.Fatalf("expected valid https DoH URL to succeed: %v", err)
	}
	if GetDoHServer() != "https://8.8.8.8/dns-query" {
		t.Fatalf("unexpected GetDoHServer: %q", GetDoHServer())
	}
}

func TestECHCacheAndConcurrency(t *testing.T) {
	ClearCache()
	defer ClearCache()

	wantECH := []byte{0xfe, 0x0d, 0xaa, 0xbb}
	var hits atomic.Int32
	srv := newMockDoHServer(t, wantECH, 120, &hits)
	defer srv.Close()

	cfg := NewECHClientConfigWithDoH("cached.example.com", &tls.Config{MinVersion: tls.VersionTLS13}, srv.URL, srv.Client())
	cfg.useCache = true

	got1, err := cfg.FetchECHConfigList(context.Background())
	if err != nil || string(got1) != string(wantECH) {
		t.Fatalf("first fetch failed: got=%x err=%v", got1, err)
	}
	got2, err := cfg.FetchECHConfigList(context.Background())
	if err != nil || string(got2) != string(wantECH) {
		t.Fatalf("cached fetch failed: got=%x err=%v", got2, err)
	}
	if hits.Load() != 1 {
		t.Fatalf("expected 1 DoH request due to TTL cache, got %d", hits.Load())
	}

	// Concurrent Client() calls must not race on tls.Config
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			c1, c2 := net.Pipe()
			defer c1.Close()
			defer c2.Close()
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			tlsConn, err := cfg.Client(ctx, c1)
			if err != nil || tlsConn == nil {
				t.Errorf("Client() returned unexpected err=%v conn=%v", err, tlsConn)
			}
		}()
	}
	wg.Wait()
}

func TestECHSkipsIPLiteralAndHandlesNoRecordGracefully(t *testing.T) {
	var hits atomic.Int32
	srv := newMockDoHServer(t, nil, 60, &hits)
	defer srv.Close()

	ipCfg := NewECHClientConfigWithDoH("1.1.1.1", nil, srv.URL, srv.Client())
	got, err := ipCfg.FetchECHConfigList(context.Background())
	if err != nil || got != nil {
		t.Fatalf("expected nil ECH for IP literal, got=%x err=%v", got, err)
	}
	if hits.Load() != 0 {
		t.Fatalf("IP literal should not trigger DoH query, got %d hits", hits.Load())
	}

	noRecCfg := NewECHClientConfigWithDoH("no-ech.example.com", nil, srv.URL, srv.Client())
	got, err = noRecCfg.FetchECHConfigList(context.Background())
	if err != nil || got != nil {
		t.Fatalf("expected nil ECH when no HTTPS RR exists, got=%x err=%v", got, err)
	}
}

func TestECHRefusesRedirectsAndHonorsCustomRootCAs(t *testing.T) {
	var plaintextHits atomic.Int32
	plainSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		plaintextHits.Add(1)
		w.WriteHeader(http.StatusOK)
	}))
	defer plainSrv.Close()

	redirectSrv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, plainSrv.URL+"/dns-query", http.StatusTemporaryRedirect)
	}))
	defer redirectSrv.Close()

	SetRootCAs(redirectSrv.Client().Transport.(*http.Transport).TLSClientConfig.RootCAs)
	defer SetRootCAs(nil)

	cfg := NewECHClientConfigWithDoH("redirect.example.com", nil, redirectSrv.URL, nil)
	if _, err := cfg.FetchECHConfigList(context.Background()); err == nil {
		t.Fatalf("expected redirect DoH response to fail closed")
	}
	if plaintextHits.Load() != 0 {
		t.Fatalf("DoH client followed redirect to plaintext HTTP (%d hit(s))", plaintextHits.Load())
	}

	// Verify SetRootCAs enables the default DoH client to trust custom CA roots
	wantECH := []byte{0xfe, 0x0d, 0x55, 0x66}
	dohSrv := newMockDoHServer(t, wantECH, 120, nil)
	defer dohSrv.Close()
	SetRootCAs(dohSrv.Client().Transport.(*http.Transport).TLSClientConfig.RootCAs)
	ClearCache()

	caCfg := NewECHClientConfigWithDoH("custom-ca.example.com", nil, dohSrv.URL, nil)
	got, err := caCfg.FetchECHConfigList(context.Background())
	if err != nil || string(got) != string(wantECH) {
		t.Fatalf("expected default DoH client with SetRootCAs to succeed, got=%x err=%v", got, err)
	}
}
