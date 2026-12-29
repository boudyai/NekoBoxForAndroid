package xhttp

import (
	"bytes"
	"context"
	"crypto/tls"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	sTLS "github.com/sagernet/sing-box/common/tls"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
)

type localDialer struct{}

func (localDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	return (&net.Dialer{Timeout: 5 * time.Second}).DialContext(ctx, network, destination.String())
}

func (localDialer) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, io.EOF
}

// minimalXHTTPServer implements stream-one, stream-up, and packet-up echo for deterministic unit tests.
type minimalXHTTPServer struct {
	mu       sync.Mutex
	sessions map[string]*sessionPipe
	seenRef  []string
}

type sessionPipe struct {
	mu      sync.Mutex
	pr      *io.PipeReader
	pw      *io.PipeWriter
	nextSeq int64
	pending map[int64][]byte
}

func newMinimalXHTTPServer() *minimalXHTTPServer {
	return &minimalXHTTPServer{sessions: make(map[string]*sessionPipe)}
}

func (s *minimalXHTTPServer) getSession(id string) *sessionPipe {
	s.mu.Lock()
	defer s.mu.Unlock()
	sp, ok := s.sessions[id]
	if !ok {
		pr, pw := io.Pipe()
		sp = &sessionPipe{pr: pr, pw: pw, pending: make(map[int64][]byte)}
		s.sessions[id] = sp
	}
	return sp
}

func (s *minimalXHTTPServer) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if ref := r.Header.Get("Referer"); ref != "" {
		s.mu.Lock()
		s.seenRef = append(s.seenRef, ref)
		s.mu.Unlock()
	}
	trimmed := strings.TrimPrefix(r.URL.Path, "/xhttp/")
	parts := strings.Split(strings.Trim(trimmed, "/"), "/")
	if len(parts) == 1 && parts[0] == "" {
		// stream-one: full-duplex echo over single POST
		flusher, _ := w.(http.Flusher)
		w.WriteHeader(http.StatusOK)
		if flusher != nil {
			flusher.Flush()
		}
		buf := make([]byte, 4096)
		for {
			n, err := r.Body.Read(buf)
			if n > 0 {
				_, _ = w.Write(buf[:n])
				if flusher != nil {
					flusher.Flush()
				}
			}
			if err != nil {
				return
			}
		}
	}

	sessionID := parts[0]
	sp := s.getSession(sessionID)

	if r.Method == http.MethodGet {
		flusher, _ := w.(http.Flusher)
		w.WriteHeader(http.StatusOK)
		if flusher != nil {
			flusher.Flush()
		}
		buf := make([]byte, 4096)
		for {
			n, err := sp.pr.Read(buf)
			if n > 0 {
				_, _ = w.Write(buf[:n])
				if flusher != nil {
					flusher.Flush()
				}
			}
			if err != nil {
				return
			}
		}
	}

	if r.Method == http.MethodPost {
		if len(parts) == 1 {
			// stream-up
			_, _ = io.Copy(sp.pw, r.Body)
			_ = sp.pw.Close()
			w.WriteHeader(http.StatusOK)
			return
		}
		// packet-up: /xhttp/<session>/<seq>
		seq, err := strconv.ParseInt(parts[1], 10, 64)
		if err != nil {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		body, _ := io.ReadAll(r.Body)
		sp.mu.Lock()
		sp.pending[seq] = body
		for {
			next, ok := sp.pending[sp.nextSeq]
			if !ok {
				break
			}
			delete(sp.pending, sp.nextSeq)
			sp.nextSeq++
			sp.mu.Unlock()
			_, _ = sp.pw.Write(next)
			sp.mu.Lock()
		}
		sp.mu.Unlock()
		w.WriteHeader(http.StatusOK)
	}
}

func TestXHTTPModesOverHTTP2(t *testing.T) {
	handler := newMinimalXHTTPServer()
	srv := httptest.NewUnstartedServer(handler)
	srv.EnableHTTP2 = true
	srv.TLS = &tls.Config{NextProtos: []string{"h2"}}
	srv.StartTLS()
	defer srv.Close()

	u, _ := url.Parse(srv.URL)
	host, portStr, _ := net.SplitHostPort(u.Host)
	port, _ := strconv.Atoi(portStr)
	serverAddr := M.ParseSocksaddrHostPort(host, uint16(port))

	for _, mode := range []string{"stream-one", "packet-up", "stream-up"} {
		t.Run(mode, func(t *testing.T) {
			tlsCfg, err := sTLS.NewClient(context.Background(), logger.NOP(), host, option.OutboundTLSOptions{
				Enabled:    true,
				Insecure:   true,
				ServerName: host,
				ALPN:       []string{"h2"},
			})
			if err != nil {
				t.Fatalf("NewClient TLS: %v", err)
			}
			client, err := NewClient(context.Background(), localDialer{}, serverAddr, Options{
				Host:                 host,
				Path:                 "/xhttp",
				Mode:                 mode,
				XPaddingBytes:        "64-128",
				ScMaxEachPostBytes:   4096,
				ScMinPostsIntervalMs: 1,
			}, tlsCfg)
			if err != nil {
				t.Fatalf("NewClient: %v", err)
			}
			defer client.Close()

			conn, err := client.DialContext(context.Background())
			if err != nil {
				t.Fatalf("DialContext: %v", err)
			}
			defer conn.Close()

			payload := bytes.Repeat([]byte("hello-xhttp-"), 600) // 7200 bytes -> spans multiple chunks in packet-up
			if _, err := conn.Write(payload); err != nil {
				t.Fatalf("Write: %v", err)
			}
			got := make([]byte, len(payload))
			if _, err := io.ReadFull(conn, got); err != nil {
				t.Fatalf("ReadFull: %v", err)
			}
			if !bytes.Equal(payload, got) {
				t.Fatalf("echo mismatch for mode=%s", mode)
			}
		})
	}

	handler.mu.Lock()
	refs := append([]string(nil), handler.seenRef...)
	handler.mu.Unlock()
	if len(refs) == 0 {
		t.Fatalf("expected Referer header with x_padding to be sent")
	}
	if !strings.Contains(refs[0], "x_padding=XXXX") {
		t.Fatalf("expected x_padding in Referer, got: %s", refs[0])
	}
}

func TestXHTTPDeadlinesAndLifecycleCancellation(t *testing.T) {
	// Reject POST with 403 to verify stream-up fails cleanly instead of deadlocking
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodPost {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		w.WriteHeader(http.StatusOK)
		if f, ok := w.(http.Flusher); ok {
			f.Flush()
		}
		<-r.Context().Done()
	}))
	srv.EnableHTTP2 = true
	srv.TLS = &tls.Config{NextProtos: []string{"h2"}}
	srv.StartTLS()
	defer srv.Close()

	u, _ := url.Parse(srv.URL)
	host, portStr, _ := net.SplitHostPort(u.Host)
	port, _ := strconv.Atoi(portStr)
	serverAddr := M.ParseSocksaddrHostPort(host, uint16(port))

	tlsCfg, err := sTLS.NewClient(context.Background(), logger.NOP(), host, option.OutboundTLSOptions{
		Enabled:    true,
		Insecure:   true,
		ServerName: host,
		ALPN:       []string{"h2"},
	})
	if err != nil {
		t.Fatalf("NewClient TLS: %v", err)
	}
	client, err := NewClient(context.Background(), localDialer{}, serverAddr, Options{
		Host: host,
		Path: "/xhttp",
		Mode: "stream-up",
	}, tlsCfg)
	if err != nil {
		t.Fatalf("NewClient: %v", err)
	}
	defer client.Close()

	conn, err := client.DialContext(context.Background())
	if err != nil {
		t.Fatalf("DialContext: %v", err)
	}
	defer conn.Close()

	xc := conn.(*xhttpConn)
	if !xc.NeedAdditionalReadDeadline() {
		t.Fatalf("expected NeedAdditionalReadDeadline() == true")
	}
	if err := conn.SetReadDeadline(time.Now()); err != os.ErrInvalid {
		t.Fatalf("expected os.ErrInvalid from SetReadDeadline, got %v", err)
	}

	// Read must unblock promptly with error when POST returns 403
	doneCh := make(chan error, 1)
	go func() {
		buf := make([]byte, 16)
		_, rErr := conn.Read(buf)
		doneCh <- rErr
	}()
	select {
	case rErr := <-doneCh:
		if rErr == nil {
			t.Fatalf("expected error on 403 POST, got nil")
		}
	case <-time.After(3 * time.Second):
		t.Fatalf("Read deadlocked after stream-up 403 POST")
	}
}
