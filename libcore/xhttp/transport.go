package xhttp

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	mrand "math/rand/v2"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"golang.org/x/net/http2"
)

const maxPaddingBytes = 4096

var xPaddingChars = strings.Repeat("X", maxPaddingBytes)

type Options struct {
	Host                 string            `json:"host,omitempty"`
	Path                 string            `json:"path,omitempty"`
	Mode                 string            `json:"mode,omitempty"`
	Headers              map[string]string `json:"headers,omitempty"`
	XPaddingBytes        string            `json:"x_padding_bytes,omitempty"`
	NoGRPCHeader         bool              `json:"no_grpc_header,omitempty"`
	ScMaxEachPostBytes   int               `json:"sc_max_each_post_bytes,omitempty"`
	ScMinPostsIntervalMs int               `json:"sc_min_posts_interval_ms,omitempty"`
	Extra                json.RawMessage   `json:"extra,omitempty"`
}

type rangeInt struct {
	from int
	to   int
}

func (r rangeInt) pick() int {
	if r.to <= r.from {
		return r.from
	}
	return r.from + mrand.IntN(r.to-r.from+1)
}

func parseRangeInt(raw any, defFrom, defTo, minVal, maxVal int) rangeInt {
	clamp := func(v int) int {
		if v < minVal {
			return minVal
		}
		if v > maxVal {
			return maxVal
		}
		return v
	}
	switch v := raw.(type) {
	case float64:
		n := clamp(int(v))
		return rangeInt{n, n}
	case int:
		n := clamp(v)
		return rangeInt{n, n}
	case string:
		s := strings.TrimSpace(v)
		if s == "" {
			return rangeInt{defFrom, defTo}
		}
		if lo, hi, ok := strings.Cut(s, "-"); ok {
			a, errA := strconv.Atoi(strings.TrimSpace(lo))
			b, errB := strconv.Atoi(strings.TrimSpace(hi))
			if errA == nil && errB == nil {
				a, b = clamp(a), clamp(b)
				if a > b {
					a, b = b, a
				}
				return rangeInt{a, b}
			}
		}
		if n, err := strconv.Atoi(s); err == nil {
			n = clamp(n)
			return rangeInt{n, n}
		}
	case map[string]any:
		from, okF := v["from"].(float64)
		to, okT := v["to"].(float64)
		if okF && okT {
			a, b := clamp(int(from)), clamp(int(to))
			if a > b {
				a, b = b, a
			}
			return rangeInt{a, b}
		}
	}
	return rangeInt{defFrom, defTo}
}

type Client struct {
	parentCtx  context.Context
	dialer     N.Dialer
	serverAddr M.Socksaddr
	tlsConfig  tls.Config
	transport  atomic.Pointer[http.RoundTripper]
	isHTTP2    bool
	closeIdle  atomic.Bool

	lifecycleMu     sync.Mutex
	lifecycleCtx    context.Context
	lifecycleCancel context.CancelFunc

	scheme          string
	authority       string
	basePath        string
	rawQuery        string
	refererQueryPfx string
	mode            string
	headers         http.Header
	noGRPCHeader    bool
	xPadding        rangeInt
	maxPostBytes    rangeInt
	minPostInterval rangeInt
}

func NewClient(ctx context.Context, dialer N.Dialer, serverAddr M.Socksaddr, options Options, tlsConfig tls.Config) (*Client, error) {
	extraMap := make(map[string]any)
	if len(options.Extra) > 0 {
		trimmed := bytes.TrimSpace(options.Extra)
		if len(trimmed) > 0 && trimmed[0] == '"' {
			var inner string
			if err := json.Unmarshal(trimmed, &inner); err == nil && strings.TrimSpace(inner) != "" {
				_ = json.Unmarshal([]byte(inner), &extraMap)
			}
		} else {
			_ = json.Unmarshal(trimmed, &extraMap)
		}
	}

	headers := make(http.Header)
	if hdrs, ok := extraMap["headers"].(map[string]any); ok {
		for k, v := range hdrs {
			if s, ok := v.(string); ok {
				headers.Set(k, s)
			}
		}
	}
	for k, v := range options.Headers {
		headers.Set(k, v)
	}

	noGRPCHeader := options.NoGRPCHeader
	if !noGRPCHeader {
		if b, ok := extraMap["noGRPCHeader"].(bool); ok {
			noGRPCHeader = b
		}
	}

	xPaddingRaw := any(options.XPaddingBytes)
	if options.XPaddingBytes == "" {
		if v, ok := extraMap["xPaddingBytes"]; ok {
			xPaddingRaw = v
		}
	}
	xPadding := parseRangeInt(xPaddingRaw, 100, 1000, 0, maxPaddingBytes)

	var maxPostRaw any
	if options.ScMaxEachPostBytes > 0 {
		maxPostRaw = options.ScMaxEachPostBytes
	} else if v, ok := extraMap["scMaxEachPostBytes"]; ok {
		maxPostRaw = v
	}
	maxPostBytes := parseRangeInt(maxPostRaw, 1_000_000, 1_000_000, 4096, 4*1024*1024)

	var minIntervalRaw any
	if options.ScMinPostsIntervalMs > 0 {
		minIntervalRaw = options.ScMinPostsIntervalMs
	} else if v, ok := extraMap["scMinPostsIntervalMs"]; ok {
		minIntervalRaw = v
	}
	minPostInterval := parseRangeInt(minIntervalRaw, 30, 30, 0, 5000)

	rawPath := strings.TrimSpace(options.Path)
	if rawPath == "" {
		rawPath = "/"
	}
	if !strings.HasPrefix(rawPath, "/") {
		rawPath = "/" + rawPath
	}
	basePath, rawQuery, _ := strings.Cut(rawPath, "?")
	if !strings.HasSuffix(basePath, "/") {
		basePath += "/"
	}

	authority := strings.TrimSpace(options.Host)
	if authority == "" && tlsConfig != nil && tlsConfig.ServerName() != "" {
		authority = tlsConfig.ServerName()
	}
	if authority == "" {
		addrStr := serverAddr.AddrString()
		if strings.Contains(addrStr, ":") && !strings.HasPrefix(addrStr, "[") {
			authority = "[" + addrStr + "]"
		} else {
			authority = addrStr
		}
	}

	mode := strings.ToLower(strings.TrimSpace(options.Mode))
	if mode == "" || mode == "auto" {
		if tlsConfig != nil {
			mode = "stream-one"
		} else {
			mode = "packet-up"
		}
	}

	scheme := "http"
	isHTTP2 := false
	if tlsConfig != nil {
		scheme = "https"
		isHTTP2 = true
		if len(tlsConfig.NextProtos()) == 0 {
			tlsConfig.SetNextProtos([]string{http2.NextProtoTLS})
		}
	}

	var refererQueryPfx string
	if rawQuery != "" {
		if parsed, err := url.ParseQuery(rawQuery); err == nil {
			parsed.Del("x_padding")
			if enc := parsed.Encode(); enc != "" {
				refererQueryPfx = enc + "&x_padding="
			}
		}
	}
	if refererQueryPfx == "" {
		refererQueryPfx = "x_padding="
	}

	lcCtx, lcCancel := context.WithCancel(ctx)
	c := &Client{
		parentCtx:       ctx,
		dialer:          dialer,
		serverAddr:      serverAddr,
		tlsConfig:       tlsConfig,
		isHTTP2:         isHTTP2,
		lifecycleCtx:    lcCtx,
		lifecycleCancel: lcCancel,
		scheme:          scheme,
		authority:       authority,
		basePath:        basePath,
		rawQuery:        rawQuery,
		refererQueryPfx: refererQueryPfx,
		mode:            mode,
		headers:         headers,
		noGRPCHeader:    noGRPCHeader,
		xPadding:        xPadding,
		maxPostBytes:    maxPostBytes,
		minPostInterval: minPostInterval,
	}
	rt := c.buildRoundTripper()
	c.transport.Store(&rt)
	return c, nil
}

func (c *Client) currentLifecycleCtx() context.Context {
	c.lifecycleMu.Lock()
	defer c.lifecycleMu.Unlock()
	return c.lifecycleCtx
}

func (c *Client) buildRoundTripper() http.RoundTripper {
	if c.isHTTP2 && c.tlsConfig != nil {
		tlsDialer := tls.NewDialer(c.dialer, c.tlsConfig)
		return &http2.Transport{
			// ReadIdleTimeout == 0 avoids periodic mobile HTTP/2 PING wakeups;
			// IdleConnTimeout keeps sessions warm across short reading pauses while
			// BoxInstance.Sleep() closes them immediately on screen-off idle.
			IdleConnTimeout: 60 * time.Second,
			DialTLSContext: func(ctx context.Context, network, addr string, _ *tls.STDConfig) (net.Conn, error) {
				return tlsDialer.DialTLSContext(adapter.ContextForMultiplexSession(ctx), c.serverAddr)
			},
		}
	}
	return &http.Transport{
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			return c.dialer.DialContext(ctx, N.NetworkTCP, c.serverAddr)
		},
		MaxIdleConns:        16,
		MaxIdleConnsPerHost: 16,
		IdleConnTimeout:     60 * time.Second,
	}
}

func (c *Client) roundTripper() http.RoundTripper {
	p := c.transport.Load()
	if p == nil {
		rt := c.buildRoundTripper()
		c.transport.Store(&rt)
		return rt
	}
	return *p
}

func closeRoundTripperIdle(rt http.RoundTripper) {
	switch tr := rt.(type) {
	case *http2.Transport:
		tr.CloseIdleConnections()
	case *http.Transport:
		tr.CloseIdleConnections()
	}
}

func (c *Client) Close() error {
	c.lifecycleMu.Lock()
	cancel := c.lifecycleCancel
	c.lifecycleMu.Unlock()
	if cancel != nil {
		cancel()
	}
	c.CloseIdleConnections()
	return nil
}

func (c *Client) SetKeepIdleConnections(keep bool) {
	c.closeIdle.Store(!keep)
	if !keep {
		c.CloseIdleConnections()
	}
}

func (c *Client) CloseIdleConnections() {
	if p := c.transport.Load(); p != nil {
		closeRoundTripperIdle(*p)
	}
}

func (c *Client) ResetTransport() {
	c.lifecycleMu.Lock()
	oldCancel := c.lifecycleCancel
	c.lifecycleCtx, c.lifecycleCancel = context.WithCancel(c.parentCtx)
	c.lifecycleMu.Unlock()
	if oldCancel != nil {
		oldCancel()
	}

	fresh := c.buildRoundTripper()
	if old := c.transport.Swap(&fresh); old != nil {
		closeRoundTripperIdle(*old)
	}
}

func (c *Client) newRequest(ctx context.Context, method, reqPath string, body io.Reader, isStreamBody bool) (*http.Request, error) {
	u := &url.URL{
		Scheme:   c.scheme,
		Host:     c.serverAddr.String(),
		Path:     reqPath,
		RawQuery: c.rawQuery,
	}
	req, err := http.NewRequestWithContext(ctx, method, u.String(), body)
	if err != nil {
		return nil, err
	}
	req.Host = c.authority
	for k, vals := range c.headers {
		req.Header[k] = append([]string(nil), vals...)
	}
	if req.Header.Get("User-Agent") == "" {
		req.Header.Set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
	}
	if isStreamBody && !c.noGRPCHeader {
		req.Header.Set("Content-Type", "application/grpc")
	}

	// Default Xray XHTTP padding placement: PlacementQueryInHeader (Referer: <url>?x_padding=XXX...)
	if padLen := c.xPadding.pick(); padLen > 0 {
		var sb strings.Builder
		sb.Grow(len(c.scheme) + 3 + len(c.authority) + len(reqPath) + 1 + len(c.refererQueryPfx) + padLen)
		sb.WriteString(c.scheme)
		sb.WriteString("://")
		sb.WriteString(c.authority)
		sb.WriteString(reqPath)
		sb.WriteByte('?')
		sb.WriteString(c.refererQueryPfx)
		sb.WriteString(xPaddingChars[:padLen])
		req.Header.Set("Referer", sb.String())
	}
	return req, nil
}

func handshakeTimeout(ctx context.Context) time.Duration {
	if deadline, ok := ctx.Deadline(); ok {
		if d := time.Until(deadline); d > 0 {
			return d
		}
		return time.Millisecond
	}
	return C.TCPTimeout
}

func (c *Client) newStreamContext(ctx context.Context) (context.Context, context.CancelFunc, func()) {
	streamCtx, cancel := context.WithCancel(context.WithoutCancel(ctx))
	stopLifecycle := context.AfterFunc(c.currentLifecycleCtx(), cancel)
	return streamCtx, cancel, func() {
		stopLifecycle()
		if c.closeIdle.Load() {
			c.CloseIdleConnections()
		}
	}
}

func (c *Client) DialContext(ctx context.Context) (net.Conn, error) {
	if err := c.currentLifecycleCtx().Err(); err != nil {
		return nil, err
	}
	switch c.mode {
	case "stream-one":
		return c.dialStreamOne(ctx)
	case "stream-up":
		return c.dialStreamUp(ctx)
	case "packet-up":
		return c.dialPacketUp(ctx)
	default:
		return c.dialStreamOne(ctx)
	}
}

func (c *Client) dialStreamOne(ctx context.Context) (net.Conn, error) {
	streamCtx, cancel, cleanup := c.newStreamContext(ctx)
	pr, pw := io.Pipe()
	req, err := c.newRequest(streamCtx, http.MethodPost, c.basePath, pr, true)
	if err != nil {
		cancel()
		cleanup()
		_ = pr.Close()
		_ = pw.Close()
		return nil, err
	}

	reader := newWaitReadCloser()
	rt := c.roundTripper()
	timeout := handshakeTimeout(ctx)
	go func() {
		hsTimer := time.AfterFunc(timeout, func() {
			timeoutErr := context.DeadlineExceeded
			reader.SetError(timeoutErr)
			_ = pr.CloseWithError(timeoutErr)
			cancel()
		})
		resp, err := rt.RoundTrip(req)
		hsTimer.Stop()
		if err != nil {
			reader.SetError(err)
			_ = pr.CloseWithError(err)
			cancel()
			return
		}
		if resp.StatusCode != http.StatusOK {
			_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1024))
			_ = resp.Body.Close()
			statusErr := fmt.Errorf("xhttp stream-one unexpected status: %s", resp.Status)
			reader.SetError(statusErr)
			_ = pr.CloseWithError(statusErr)
			cancel()
			return
		}
		reader.SetBody(resp.Body)
	}()

	return &xhttpConn{
		reader:     reader,
		writer:     pw,
		cancel:     cancel,
		onClose:    cleanup,
		remoteAddr: c.serverAddr.TCPAddr(),
	}, nil
}

func (c *Client) dialStreamUp(ctx context.Context) (net.Conn, error) {
	sessionID := newSessionUUID()
	sessionPath := c.basePath + sessionID
	streamCtx, cancel, cleanup := c.newStreamContext(ctx)
	rt := c.roundTripper()
	timeout := handshakeTimeout(ctx)

	getReq, err := c.newRequest(streamCtx, http.MethodGet, sessionPath, nil, false)
	if err != nil {
		cancel()
		cleanup()
		return nil, err
	}
	pr, pw := io.Pipe()
	postReq, err := c.newRequest(streamCtx, http.MethodPost, sessionPath, pr, true)
	if err != nil {
		cancel()
		cleanup()
		_ = pr.Close()
		_ = pw.Close()
		return nil, err
	}

	reader := newWaitReadCloser()
	failBoth := func(err error) {
		reader.SetError(err)
		_ = pr.CloseWithError(err)
		cancel()
	}

	// Downlink GET
	go func() {
		hsTimer := time.AfterFunc(timeout, func() {
			failBoth(context.DeadlineExceeded)
		})
		resp, err := rt.RoundTrip(getReq)
		hsTimer.Stop()
		if err != nil {
			failBoth(err)
			return
		}
		if resp.StatusCode != http.StatusOK {
			_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1024))
			_ = resp.Body.Close()
			failBoth(fmt.Errorf("xhttp stream-up GET unexpected status: %s", resp.Status))
			return
		}
		reader.SetBody(resp.Body)
	}()

	// Uplink streaming POST
	go func() {
		resp, err := rt.RoundTrip(postReq)
		if err != nil {
			failBoth(err)
			return
		}
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1024))
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			failBoth(fmt.Errorf("xhttp stream-up POST unexpected status: %s", resp.Status))
		}
	}()

	return &xhttpConn{
		reader:     reader,
		writer:     pw,
		cancel:     cancel,
		onClose:    cleanup,
		remoteAddr: c.serverAddr.TCPAddr(),
	}, nil
}

func (c *Client) dialPacketUp(ctx context.Context) (net.Conn, error) {
	sessionID := newSessionUUID()
	sessionPath := c.basePath + sessionID
	streamCtx, cancel, cleanup := c.newStreamContext(ctx)
	rt := c.roundTripper()
	timeout := handshakeTimeout(ctx)

	getReq, err := c.newRequest(streamCtx, http.MethodGet, sessionPath, nil, false)
	if err != nil {
		cancel()
		cleanup()
		return nil, err
	}

	reader := newWaitReadCloser()
	maxChunk := c.maxPostBytes.pick()
	var writer *packetUpWriter
	failBoth := func(err error) {
		reader.SetError(err)
		if writer != nil {
			writer.fail(err)
		}
		cancel()
	}
	writer = newPacketUpWriter(streamCtx, c, rt, sessionPath, maxChunk, c.minPostInterval, failBoth)

	// Downlink GET stream
	go func() {
		hsTimer := time.AfterFunc(timeout, func() {
			failBoth(context.DeadlineExceeded)
		})
		resp, err := rt.RoundTrip(getReq)
		hsTimer.Stop()
		if err != nil {
			failBoth(err)
			return
		}
		if resp.StatusCode != http.StatusOK {
			_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1024))
			_ = resp.Body.Close()
			failBoth(fmt.Errorf("xhttp packet-up GET unexpected status: %s", resp.Status))
			return
		}
		reader.SetBody(resp.Body)
	}()

	return &xhttpConn{
		reader:     reader,
		writer:     writer,
		cancel:     cancel,
		onClose:    cleanup,
		remoteAddr: c.serverAddr.TCPAddr(),
	}, nil
}

type packetUpWriter struct {
	ctx         context.Context
	client      *Client
	rt          http.RoundTripper
	sessionPath string
	maxChunk    int
	minInterval rangeInt
	onFatal     func(error)

	mu     sync.Mutex
	cond   *sync.Cond
	buf    bytes.Buffer
	closed bool
	err    error
}

func newPacketUpWriter(
	ctx context.Context,
	client *Client,
	rt http.RoundTripper,
	sessionPath string,
	maxChunk int,
	minInterval rangeInt,
	onFatal func(error),
) *packetUpWriter {
	w := &packetUpWriter{
		ctx:         ctx,
		client:      client,
		rt:          rt,
		sessionPath: sessionPath,
		maxChunk:    maxChunk,
		minInterval: minInterval,
		onFatal:     onFatal,
	}
	w.cond = sync.NewCond(&w.mu)
	stopCancel := context.AfterFunc(ctx, func() {
		w.fail(ctx.Err())
	})
	go func() {
		defer stopCancel()
		w.uploadLoop()
	}()
	return w
}

func (w *packetUpWriter) Write(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	written := 0
	w.mu.Lock()
	defer w.mu.Unlock()
	for written < len(p) {
		for w.buf.Len() >= w.maxChunk && !w.closed && w.err == nil {
			w.cond.Wait()
		}
		if w.err != nil {
			return written, w.err
		}
		if w.closed {
			return written, net.ErrClosed
		}
		avail := w.maxChunk - w.buf.Len()
		remain := len(p) - written
		if remain > avail {
			remain = avail
		}
		n, _ := w.buf.Write(p[written : written+remain])
		written += n
		w.cond.Signal()
	}
	return written, nil
}

func (w *packetUpWriter) Close() error {
	w.mu.Lock()
	w.closed = true
	w.cond.Broadcast()
	w.mu.Unlock()
	return nil
}

func (w *packetUpWriter) fail(err error) {
	if err == nil {
		err = net.ErrClosed
	}
	w.mu.Lock()
	if w.err == nil {
		w.err = err
	}
	w.closed = true
	w.cond.Broadcast()
	w.mu.Unlock()
}

func (w *packetUpWriter) failFatal(err error) {
	w.fail(err)
	if w.onFatal != nil {
		w.onFatal(err)
	}
}

func (w *packetUpWriter) uploadLoop() {
	var seq int64
	var lastPost time.Time
	var scratch []byte

	for {
		w.mu.Lock()
		for w.buf.Len() == 0 && !w.closed && w.err == nil {
			w.cond.Wait()
		}
		if w.err != nil || (w.buf.Len() == 0 && w.closed) {
			w.buf = bytes.Buffer{}
			w.mu.Unlock()
			return
		}
		take := w.buf.Len()
		if take > w.maxChunk {
			take = w.maxChunk
		}
		if cap(scratch) < take {
			scratch = make([]byte, take)
		} else {
			scratch = scratch[:take]
		}
		_, _ = w.buf.Read(scratch)
		// Release oversized buffer backing memory once drained
		if w.buf.Len() == 0 && w.buf.Cap() > 64*1024 {
			w.buf = bytes.Buffer{}
		}
		w.cond.Broadcast()
		w.mu.Unlock()

		if interval := w.minInterval.pick(); interval > 0 && !lastPost.IsZero() {
			if wait := time.Duration(interval)*time.Millisecond - time.Since(lastPost); wait > 0 {
				timer := time.NewTimer(wait)
				select {
				case <-w.ctx.Done():
					timer.Stop()
					w.failFatal(w.ctx.Err())
					return
				case <-timer.C:
				}
			}
		}
		lastPost = time.Now()

		postPath := w.sessionPath + "/" + strconv.FormatInt(seq, 10)
		seq++

		chunk := scratch
		req, err := w.client.newRequest(w.ctx, http.MethodPost, postPath, bytes.NewReader(chunk), false)
		if err != nil {
			w.failFatal(err)
			return
		}
		req.ContentLength = int64(len(chunk))
		req.GetBody = func() (io.ReadCloser, error) {
			return io.NopCloser(bytes.NewReader(chunk)), nil
		}

		resp, err := w.rt.RoundTrip(req)
		if err != nil {
			w.failFatal(err)
			return
		}
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1024))
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			w.failFatal(fmt.Errorf("xhttp packet-up POST seq %d status: %s", seq-1, resp.Status))
			return
		}
		if cap(scratch) > 64*1024 {
			scratch = nil
		}
	}
}

type waitReadCloser struct {
	ready  chan struct{}
	once   sync.Once
	mu     sync.Mutex
	body   io.ReadCloser
	err    error
	closed bool
}

func newWaitReadCloser() *waitReadCloser {
	return &waitReadCloser{ready: make(chan struct{})}
}

func (w *waitReadCloser) SetBody(body io.ReadCloser) {
	w.mu.Lock()
	if w.closed {
		w.mu.Unlock()
		_ = body.Close()
		return
	}
	w.body = body
	w.mu.Unlock()
	w.once.Do(func() { close(w.ready) })
}

func (w *waitReadCloser) SetError(err error) {
	w.mu.Lock()
	if w.err == nil {
		w.err = err
	}
	w.mu.Unlock()
	w.once.Do(func() { close(w.ready) })
}

func (w *waitReadCloser) Read(p []byte) (int, error) {
	<-w.ready
	w.mu.Lock()
	body := w.body
	err := w.err
	w.mu.Unlock()
	if err != nil {
		return 0, err
	}
	if body == nil {
		return 0, io.EOF
	}
	return body.Read(p)
}

func (w *waitReadCloser) Close() error {
	w.mu.Lock()
	w.closed = true
	body := w.body
	if w.err == nil {
		w.err = net.ErrClosed
	}
	w.mu.Unlock()
	w.once.Do(func() { close(w.ready) })
	if body != nil {
		return body.Close()
	}
	return nil
}

type xhttpConn struct {
	reader     *waitReadCloser
	writer     io.WriteCloser
	cancel     context.CancelFunc
	onClose    func()
	remoteAddr net.Addr
	closeOnce  sync.Once
}

func (c *xhttpConn) Read(p []byte) (int, error)        { return c.reader.Read(p) }
func (c *xhttpConn) Write(p []byte) (int, error)       { return c.writer.Write(p) }
func (c *xhttpConn) NeedAdditionalReadDeadline() bool  { return true }
func (c *xhttpConn) Close() error {
	var err error
	c.closeOnce.Do(func() {
		c.cancel()
		err = errors.Join(c.writer.Close(), c.reader.Close())
		if c.onClose != nil {
			c.onClose()
		}
	})
	return err
}
func (c *xhttpConn) LocalAddr() net.Addr                { return &net.TCPAddr{} }
func (c *xhttpConn) RemoteAddr() net.Addr               { return c.remoteAddr }
func (c *xhttpConn) SetDeadline(t time.Time) error      { return os.ErrInvalid }
func (c *xhttpConn) SetReadDeadline(t time.Time) error  { return os.ErrInvalid }
func (c *xhttpConn) SetWriteDeadline(t time.Time) error { return os.ErrInvalid }

func newSessionUUID() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	b[6] = (b[6] & 0x0f) | 0x40
	b[8] = (b[8] & 0x3f) | 0x80
	var out [36]byte
	hex.Encode(out[0:8], b[0:4])
	out[8] = '-'
	hex.Encode(out[9:13], b[4:6])
	out[13] = '-'
	hex.Encode(out[14:18], b[6:8])
	out[18] = '-'
	hex.Encode(out[19:23], b[8:10])
	out[23] = '-'
	hex.Encode(out[24:36], b[10:16])
	return string(out[:])
}
