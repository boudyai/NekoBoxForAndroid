package ech

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing/common/exceptions"
)

// DefaultDoHServer uses an IP-literal HTTPS endpoint so fetching ECH keys
// never triggers a plaintext system DNS lookup for either the target domain
// or the DoH server hostname.
const (
	DefaultDoHServer = "https://1.1.1.1/dns-query"

	minCacheTTL       = 60 * time.Second
	maxCacheTTL       = 1 * time.Hour
	maxCacheEntries   = 128
	maxDoHRespBytes   = 64 * 1024
	dohRequestTimeout = 5 * time.Second
)

var (
	dohServerMu sync.RWMutex
	dohServer   = DefaultDoHServer

	dohClientMu      sync.RWMutex
	defaultDoHClient *http.Client
	customRootCAs    *x509.CertPool

	cacheMu sync.Mutex
	cache   = make(map[string]echCacheEntry)
)

type echCacheEntry struct {
	configList []byte
	expireAt   time.Time
}

func validateDoHURL(rawURL string) (string, error) {
	trimmed := strings.TrimSpace(rawURL)
	if trimmed == "" {
		return "", errors.New("empty ECH DoH server URL")
	}
	u, err := url.Parse(trimmed)
	if err != nil {
		return "", fmt.Errorf("invalid ECH DoH server URL: %w", err)
	}
	if !strings.EqualFold(u.Scheme, "https") || u.Hostname() == "" {
		return "", errors.New("ECH DoH server must use https:// scheme with valid host")
	}
	return u.String(), nil
}

// SetDoHServer configures the encrypted DNS-over-HTTPS endpoint used to fetch ECH configs.
// Non-HTTPS endpoints are rejected to prevent plaintext DNS leaks.
func SetDoHServer(rawURL string) error {
	validated, err := validateDoHURL(rawURL)
	if err != nil {
		return err
	}
	dohServerMu.Lock()
	dohServer = validated
	dohServerMu.Unlock()
	ClearCache()
	return nil
}

// GetDoHServer returns the currently configured encrypted DoH endpoint URL.
func GetDoHServer() string {
	dohServerMu.RLock()
	defer dohServerMu.RUnlock()
	return dohServer
}

// ClearCache drops cached ECHConfigList entries (e.g., on DoH server or network change).
func ClearCache() {
	cacheMu.Lock()
	clear(cache)
	cacheMu.Unlock()
}

// SetRootCAs updates the trusted CA pool used by the default ECH DoH client
// (e.g., when private ca.pem certificates are loaded at startup).
func SetRootCAs(pool *x509.CertPool) {
	dohClientMu.Lock()
	customRootCAs = pool
	if defaultDoHClient != nil {
		if tr, ok := defaultDoHClient.Transport.(*http.Transport); ok {
			tr.CloseIdleConnections()
		}
		defaultDoHClient = nil
	}
	dohClientMu.Unlock()
}

func buildDoHClient(rootCAs *x509.CertPool) *http.Client {
	tr := &http.Transport{
		DialContext: (&net.Dialer{
			Timeout: dohRequestTimeout,
		}).DialContext,
		TLSClientConfig: &tls.Config{
			MinVersion: tls.VersionTLS12,
			RootCAs:    rootCAs,
		},
		TLSHandshakeTimeout:   dohRequestTimeout,
		ResponseHeaderTimeout: dohRequestTimeout,
		IdleConnTimeout:       30 * time.Second,
		ForceAttemptHTTP2:     true,
	}
	return &http.Client{
		Transport: tr,
		// Refuse redirects so a DoH endpoint cannot redirect to http:// or a hostname.
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
}

func getDefaultDoHClient() *http.Client {
	dohClientMu.RLock()
	client := defaultDoHClient
	dohClientMu.RUnlock()
	if client != nil {
		return client
	}
	dohClientMu.Lock()
	defer dohClientMu.Unlock()
	if defaultDoHClient == nil {
		defaultDoHClient = buildDoHClient(customRootCAs)
	}
	return defaultDoHClient
}

type ECHClientConfig struct {
	*tls.Config
	domain     string
	dohURL     string
	httpClient *http.Client
	useCache   bool
}

// NewECHClientConfig constructs an ECH-capable TLS client config that fetches
// HTTPS RR ECH keys exclusively over encrypted DNS-over-HTTPS (RFC 8484).
func NewECHClientConfig(domain string, tlsConfig *tls.Config) *ECHClientConfig {
	return NewECHClientConfigWithDoH(domain, tlsConfig, GetDoHServer(), nil)
}

// NewECHClientConfigWithDoH constructs an ECHClientConfig with an explicit DoH URL
// and optional custom HTTP client (primarily for custom TLS roots or tests).
func NewECHClientConfigWithDoH(domain string, tlsConfig *tls.Config, dohURL string, httpClient *http.Client) *ECHClientConfig {
	var config *tls.Config
	if tlsConfig != nil {
		config = tlsConfig.Clone()
	} else {
		config = &tls.Config{MinVersion: tls.VersionTLS12}
	}
	config.ServerName = domain
	return &ECHClientConfig{
		Config:     config,
		domain:     domain,
		dohURL:     dohURL,
		httpClient: httpClient,
		useCache:   httpClient == nil,
	}
}

func (s *ECHClientConfig) Client(ctx context.Context, conn net.Conn) (*tls.Conn, error) {
	cfg := s.Config.Clone()
	echConfigList, err := s.FetchECHConfigList(ctx)
	if err != nil {
		// Allow standard TLS handshake when ECH keys are unavailable,
		// without ever falling back to plaintext system DNS.
		log.Println("fetchEchKeys (DoH):", err)
	} else if len(echConfigList) > 0 {
		cfg.EncryptedClientHelloConfigList = echConfigList
	}
	return tls.Client(conn, cfg), nil
}

// FetchECHConfigList queries the HTTPS DNS record for s.domain over encrypted DoH (RFC 8484).
func (s *ECHClientConfig) FetchECHConfigList(ctx context.Context) ([]byte, error) {
	domain := strings.TrimSpace(s.domain)
	if domain == "" {
		return nil, errors.New("empty ECH domain")
	}
	if net.ParseIP(domain) != nil {
		return nil, nil
	}

	dohEndpoint, err := validateDoHURL(s.dohURL)
	if err != nil {
		return nil, err
	}

	cacheKey := dohEndpoint + "\x00" + strings.ToLower(domain)
	if s.useCache {
		if cached, ok := lookupCache(cacheKey); ok {
			return cached, nil
		}
	}

	message := &mDNS.Msg{
		MsgHdr: mDNS.MsgHdr{
			RecursionDesired: true,
		},
		Question: []mDNS.Question{
			{
				Name:   mDNS.Fqdn(domain),
				Qtype:  mDNS.TypeHTTPS,
				Qclass: mDNS.ClassINET,
			},
		},
	}
	wireQuery, err := message.Pack()
	if err != nil {
		return nil, exceptions.Cause(err, "pack ECH DNS query")
	}

	queryCtx, cancel := context.WithTimeout(ctx, dohRequestTimeout)
	defer cancel()

	req, err := http.NewRequestWithContext(queryCtx, http.MethodPost, dohEndpoint, bytes.NewReader(wireQuery))
	if err != nil {
		return nil, exceptions.Cause(err, "create ECH DoH request")
	}
	req.Header.Set("Content-Type", "application/dns-message")
	req.Header.Set("Accept", "application/dns-message")

	client := s.httpClient
	if client == nil {
		client = getDefaultDoHClient()
	}

	resp, err := client.Do(req)
	if err != nil {
		return nil, exceptions.Cause(err, "fetch ECH config list via DoH")
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("ECH DoH HTTP status %d", resp.StatusCode)
	}
	wireResp, err := io.ReadAll(io.LimitReader(resp.Body, maxDoHRespBytes))
	if err != nil {
		return nil, exceptions.Cause(err, "read ECH DoH response")
	}

	response := new(mDNS.Msg)
	if err := response.Unpack(wireResp); err != nil {
		return nil, exceptions.Cause(err, "unpack ECH DNS response")
	}
	if response.Rcode != mDNS.RcodeSuccess {
		return nil, exceptions.Cause(dns.RcodeError(response.Rcode), "fetch ECH config list")
	}

	echConfigList, ttl := extractECHFromResponse(response)
	if len(echConfigList) == 0 {
		return nil, nil
	}

	if s.useCache {
		storeCache(cacheKey, echConfigList, ttl)
	}
	out := make([]byte, len(echConfigList))
	copy(out, echConfigList)
	return out, nil
}

func extractECHFromResponse(response *mDNS.Msg) ([]byte, time.Duration) {
	for _, rr := range response.Answer {
		httpsRR, ok := rr.(*mDNS.HTTPS)
		if !ok {
			continue
		}
		for _, value := range httpsRR.Value {
			if echVal, ok := value.(*mDNS.SVCBECHConfig); ok && len(echVal.ECH) > 0 {
				return echVal.ECH, clampTTL(rr.Header().Ttl)
			}
			if value.Key().String() == "ech" {
				if decoded, err := base64.StdEncoding.DecodeString(value.String()); err == nil && len(decoded) > 0 {
					return decoded, clampTTL(rr.Header().Ttl)
				}
			}
		}
	}
	return nil, 0
}

func clampTTL(ttlSec uint32) time.Duration {
	ttl := time.Duration(ttlSec) * time.Second
	if ttl < minCacheTTL {
		return minCacheTTL
	}
	if ttl > maxCacheTTL {
		return maxCacheTTL
	}
	return ttl
}

func lookupCache(key string) ([]byte, bool) {
	now := time.Now()
	cacheMu.Lock()
	defer cacheMu.Unlock()
	entry, ok := cache[key]
	if !ok {
		return nil, false
	}
	if now.After(entry.expireAt) {
		delete(cache, key)
		return nil, false
	}
	out := make([]byte, len(entry.configList))
	copy(out, entry.configList)
	return out, true
}

func storeCache(key string, configList []byte, ttl time.Duration) {
	now := time.Now()
	copied := make([]byte, len(configList))
	copy(copied, configList)

	cacheMu.Lock()
	defer cacheMu.Unlock()
	if len(cache) >= maxCacheEntries {
		for k, v := range cache {
			if now.After(v.expireAt) {
				delete(cache, k)
			}
		}
		if len(cache) >= maxCacheEntries {
			clear(cache)
		}
	}
	cache[key] = echCacheEntry{
		configList: copied,
		expireAt:   now.Add(ttl),
	}
}
