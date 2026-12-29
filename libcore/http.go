package libcore

import (
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"libcore/device"
	"libcore/ech"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/quic-go"
	"github.com/sagernet/quic-go/http3"
	"github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/protocol/socks"
	"github.com/sagernet/sing/protocol/socks/socks5"
)

func SetECHDoHServer(rawURL string) error {
	return ech.SetDoHServer(rawURL)
}

var errFailConnectSocks5 = errors.New("fail connect socks5")

type HTTPClient interface {
	RestrictedTLS()
	ModernTLS()
	PinnedTLS12()
	PinnedSHA256(sumHex string)
	TrySocks5(port int32)
	StrictSocks5(port int32)
	TryH3Direct()
	KeepAlive()
	NewRequest() HTTPRequest
	Close()
}

type HTTPRequest interface {
	SetURL(link string) error
	SetMethod(method string)
	SetHeader(key string, value string)
	SetContent(content []byte)
	SetContentString(content string)
	SetUserAgent(userAgent string)
	AllowInsecure()
	Execute() (HTTPResponse, error)
}

type HTTPResponse interface {
	GetHeader(string) *StringBox
	GetContent() ([]byte, error)
	GetContentString() (*StringBox, error)
	WriteTo(path string) error
}

var (
	_ HTTPClient   = (*httpClient)(nil)
	_ HTTPRequest  = (*httpRequest)(nil)
	_ HTTPResponse = (*httpResponse)(nil)
)

type httpClient struct {
	tls           tls.Config
	h1h2Transport http.Transport
	h1h2Client    http.Client
	trySocks5     bool
	strictSocks5  bool
	tryH3Direct   bool
}

func NewHttpClient() HTTPClient {
	client := new(httpClient)
	if pool := customRootCAsPool(); pool != nil {
		client.tls.RootCAs = pool
	}
	client.h1h2Client.Transport = &client.h1h2Transport
	client.h1h2Transport.DialContext = (&net.Dialer{Timeout: 15 * time.Second}).DialContext
	client.h1h2Transport.TLSHandshakeTimeout = 15 * time.Second
	client.h1h2Transport.ResponseHeaderTimeout = 30 * time.Second
	client.h1h2Transport.IdleConnTimeout = 30 * time.Second
	client.h1h2Transport.TLSClientConfig = &client.tls
	client.h1h2Transport.DisableKeepAlives = true
	return client
}

func (c *httpClient) ModernTLS() {
	c.tls.MinVersion = tls.VersionTLS12
	// c.tls.CipherSuites = nekoutils.Map(tls.CipherSuites(), func(it *tls.CipherSuite) uint16 { return it.ID })
}

func (c *httpClient) RestrictedTLS() {
	c.tls.MinVersion = tls.VersionTLS13
	// c.tls.CipherSuites = nekoutils.Map(nekoutils.Filter(tls.CipherSuites(), func(it *tls.CipherSuite) bool {
	// 	return nekoutils.Contains(it.SupportedVersions, uint16(tls.VersionTLS13))
	// }), func(it *tls.CipherSuite) uint16 {
	// 	return it.ID
	// })
}

func (c *httpClient) PinnedTLS12() {
	c.tls.MinVersion = tls.VersionTLS12
	c.tls.MaxVersion = tls.VersionTLS12
}

func (c *httpClient) PinnedSHA256(sumHex string) {
	c.tls.VerifyPeerCertificate = func(rawCerts [][]byte, verifiedChains [][]*x509.Certificate) error {
		for _, rawCert := range rawCerts {
			certSum := sha256.Sum256(rawCert)
			if sumHex == hex.EncodeToString(certSum[:]) {
				return nil
			}
		}
		return errors.New("pinned sha256 sum mismatch")
	}
}

func (c *httpClient) configureSocks5(port int32, strict bool) {
	dialer := &net.Dialer{Timeout: 15 * time.Second}
	c.h1h2Transport.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
		socksConn, err := dialer.DialContext(ctx, "tcp", "127.0.0.1:"+strconv.Itoa(int(port)))
		if err != nil {
			if strict {
				return nil, fmt.Errorf("%w: %v", errFailConnectSocks5, err)
			}
			if c.tryH3Direct {
				return nil, errFailConnectSocks5
			}
			return dialer.DialContext(ctx, network, addr)
		}
		_, err = socks.ClientHandshake5(socksConn, socks5.CommandConnect, metadata.ParseSocksaddr(addr), "", "")
		if err != nil {
			_ = socksConn.Close()
			if strict {
				return nil, fmt.Errorf("%w: %v", errFailConnectSocks5, err)
			}
			if c.tryH3Direct {
				return nil, errFailConnectSocks5
			}
			return dialer.DialContext(ctx, network, addr)
		}
		return socksConn, nil
	}
	c.trySocks5 = true
	c.strictSocks5 = strict
}

func (c *httpClient) TrySocks5(port int32) {
	c.configureSocks5(port, false)
}

func (c *httpClient) StrictSocks5(port int32) {
	c.configureSocks5(port, true)
}

func (c *httpClient) TryH3Direct() {
	c.tryH3Direct = true
}

func (c *httpClient) KeepAlive() {
	c.h1h2Transport.ForceAttemptHTTP2 = true
	c.h1h2Transport.DisableKeepAlives = false
}

func (c *httpClient) NewRequest() HTTPRequest {
	req := &httpRequest{httpClient: c}
	req.request = http.Request{
		Method: "GET",
		Header: http.Header{},
	}
	return req
}

func (c *httpClient) Close() {
	c.h1h2Transport.CloseIdleConnections()
}

type httpRequest struct {
	*httpClient
	request http.Request
}

func (r *httpRequest) AllowInsecure() {
	r.tls.InsecureSkipVerify = true
}

func (r *httpRequest) SetURL(link string) (err error) {
	r.request.URL, err = url.Parse(link)
	if err != nil {
		return
	}
	if r.request.URL.User != nil {
		user := r.request.URL.User.Username()
		password, _ := r.request.URL.User.Password()
		r.request.SetBasicAuth(user, password)
	}
	return
}

func (r *httpRequest) SetMethod(method string) {
	r.request.Method = method
}

func (r *httpRequest) SetHeader(key string, value string) {
	r.request.Header.Set(key, value)
}

func (r *httpRequest) SetUserAgent(userAgent string) {
	r.request.Header.Set("User-Agent", userAgent)
}

func (r *httpRequest) SetContent(content []byte) {
	buffer := bytes.Buffer{}
	buffer.Write(content)
	r.request.Body = io.NopCloser(bytes.NewReader(buffer.Bytes()))
	r.request.ContentLength = int64(len(content))
}

func (r *httpRequest) SetContentString(content string) {
	r.SetContent([]byte(content))
}

func (r *httpRequest) Execute() (resp HTTPResponse, err error) {
	defer device.DeferPanicToError("http execute", func(e error) {
		log.Println(e)
		err = e
	})
	// full direct (never allowed when strictSocks5 is set)
	if r.tryH3Direct && !r.trySocks5 && !r.strictSocks5 {
		return r.doH3Direct()
	}
	response, err := r.h1h2Client.Do(&r.request)
	if err != nil {
		// trySocks5 && tryH3Direct (blocked when strictSocks5 is set)
		if !r.strictSocks5 && r.tryH3Direct && errors.Is(err, errFailConnectSocks5) {
			return r.doH3Direct()
		}
		return nil, err
	}
	httpResp := &httpResponse{Response: response}
	if response.StatusCode != http.StatusOK {
		return nil, errors.New(httpResp.errorString())
	}
	return httpResp, nil
}

type closerReadCloser struct {
	io.ReadCloser
	onClose func()
	once    sync.Once
}

func (c *closerReadCloser) Close() error {
	err := c.ReadCloser.Close()
	c.once.Do(func() {
		if c.onClose != nil {
			c.onClose()
		}
	})
	return err
}

type requestFunc func(ctx context.Context) (response *http.Response, cleanup func(), err error)

func (r *httpRequest) doH3Direct() (HTTPResponse, error) {
	type winner struct {
		rsp     *http.Response
		cleanup func()
		cancel  context.CancelFunc
	}

	funcs := []requestFunc{
		// Http(s) With Ech
		func(reqCtx context.Context) (*http.Response, func(), error) {
			request := r.request.Clone(reqCtx)
			tlsCfg := r.tls.Clone()
			tr := &http.Transport{
				DialTLSContext: func(dialCtx context.Context, network, addr string) (net.Conn, error) {
					d := net.Dialer{Timeout: 10 * time.Second}
					c, err := d.DialContext(dialCtx, network, addr)
					if err != nil {
						return c, err
					}
					domain := addr
					if host, _, _ := net.SplitHostPort(addr); host != "" {
						domain = host
					}
					echTls := ech.NewECHClientConfig(domain, tlsCfg)
					return echTls.Client(dialCtx, c)
				},
				TLSHandshakeTimeout:   10 * time.Second,
				ResponseHeaderTimeout: 10 * time.Second,
				DisableKeepAlives:     true,
			}
			echClient := &http.Client{Transport: tr}
			rsp, err := echClient.Do(request)
			cleanup := func() { tr.CloseIdleConnections() }
			if err != nil {
				cleanup()
				return nil, nil, err
			}
			return rsp, cleanup, nil
		},
		// H3 HTTPS
		func(reqCtx context.Context) (*http.Response, func(), error) {
			request := r.request.Clone(reqCtx)
			tr := &http3.Transport{
				TLSClientConfig: r.tls.Clone(),
				QUICConfig: &quic.Config{
					MaxIdleTimeout: time.Second,
				},
			}
			h3Client := &http.Client{Transport: tr}
			rsp, err := h3Client.Do(request)
			cleanup := func() { _ = tr.Close() }
			if err != nil {
				cleanup()
				return nil, nil, err
			}
			return rsp, cleanup, nil
		},
	}

	if r.request.URL != nil && r.request.URL.Scheme == "http" {
		funcs = funcs[:1]
	}

	branchCtxs := make([]context.Context, len(funcs))
	branchCancels := make([]context.CancelFunc, len(funcs))
	for i := range funcs {
		branchCtxs[i], branchCancels[i] = context.WithCancel(context.Background())
	}
	cancelAll := func() {
		for _, c := range branchCancels {
			c()
		}
	}
	cancelOthers := func(keepIdx int) {
		for i, c := range branchCancels {
			if i != keepIdx {
				c()
			}
		}
	}

	successCh := make(chan winner, 1)
	allDoneCh := make(chan struct{})
	var allDoneOnce sync.Once
	signalAllDone := func() { allDoneOnce.Do(func() { close(allDoneCh) }) }

	// 0 = pending, 1 = won, 2 = failed/timed out
	var raceState atomic.Int32
	var failedCount atomic.Uint32
	var mu sync.Mutex
	var finalErr error

	// Apply 10s race timeout only to receiving response headers; stop it once a winner claims.
	headerTimer := time.AfterFunc(10*time.Second, func() {
		if raceState.CompareAndSwap(0, 2) {
			cancelAll()
			signalAllDone()
		}
	})

	for i, f := range funcs {
		go func(idx int, fn requestFunc) {
			defer device.DeferPanicToError("http", func(err error) { log.Println(err) })
			defer func() {
				if failedCount.Add(1) >= uint32(len(funcs)) {
					if raceState.CompareAndSwap(0, 2) {
						headerTimer.Stop()
						signalAllDone()
					}
				}
			}()

			var t string
			switch idx {
			case 0:
				t = "http(s)"
			case 1:
				t = "h3"
			}

			rsp, cleanup, err := fn(branchCtxs[idx])
			if rsp == nil || err != nil {
				if rsp != nil && rsp.Body != nil {
					_ = rsp.Body.Close()
				}
				if cleanup != nil {
					cleanup()
				}
				mu.Lock()
				finalErr = errors.Join(finalErr, fmt.Errorf("%s: %w", t, err))
				mu.Unlock()
				return
			}

			if rsp.StatusCode != http.StatusOK {
				hr := &httpResponse{Response: rsp}
				err = fmt.Errorf("%s: %s", t, hr.errorString())
				if cleanup != nil {
					cleanup()
				}
				mu.Lock()
				finalErr = errors.Join(finalErr, err)
				mu.Unlock()
				return
			}

			if raceState.CompareAndSwap(0, 1) {
				headerTimer.Stop()
				cancelOthers(idx)
				successCh <- winner{rsp: rsp, cleanup: cleanup, cancel: branchCancels[idx]}
			} else {
				_ = rsp.Body.Close()
				if cleanup != nil {
					cleanup()
				}
				branchCancels[idx]()
			}
		}(i, f)
	}

	select {
	case w := <-successCh:
		if w.rsp.Body != nil {
			w.rsp.Body = &closerReadCloser{
				ReadCloser: w.rsp.Body,
				onClose: func() {
					if w.cleanup != nil {
						w.cleanup()
					}
					w.cancel()
				},
			}
		} else {
			if w.cleanup != nil {
				w.cleanup()
			}
			w.cancel()
		}
		return &httpResponse{Response: w.rsp}, nil
	case <-allDoneCh:
		headerTimer.Stop()
		cancelAll()
		mu.Lock()
		err := finalErr
		mu.Unlock()
		if err == nil {
			err = context.DeadlineExceeded
		}
		return nil, err
	}
}

type httpResponse struct {
	*http.Response

	getContentOnce sync.Once
	content        []byte
	contentError   error
}

func (h *httpResponse) errorString() string {
	content, err := h.getContentString()
	if err != nil {
		return fmt.Sprint("HTTP ", h.Status)
	}
	if len(content) > 100 {
		content = content[:100] + " ..."
	}
	return fmt.Sprint("HTTP ", h.Status, ": ", content)
}

func (h *httpResponse) GetHeader(key string) *StringBox {
	return wrapString(h.Header.Get(key))
}

func (h *httpResponse) GetContent() ([]byte, error) {
	h.getContentOnce.Do(func() {
		defer h.Body.Close()
		h.content, h.contentError = io.ReadAll(h.Body)
	})
	return h.content, h.contentError
}

func (h *httpResponse) GetContentString() (*StringBox, error) {
	content, err := h.getContentString()
	if err != nil {
		return nil, err
	}
	return wrapString(content), nil
}

func (h *httpResponse) getContentString() (string, error) {
	content, err := h.GetContent()
	if err != nil {
		return "", err
	}
	return string(content), nil
}

func (h *httpResponse) WriteTo(path string) error {
	defer h.Body.Close()
	file, err := os.Create(path)
	if err != nil {
		return err
	}
	defer file.Close()
	_, err = io.Copy(file, h.Body)
	return err
}
