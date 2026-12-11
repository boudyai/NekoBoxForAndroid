package libcore

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"os"
	"runtime"
	"sync"
	"syscall"
	"testing"
	"time"
)

type coreBenchMetrics struct {
	SingBoxVersion     string  `json:"sing_box_version"`
	GoVersion          string  `json:"go_version"`
	IdleCPUMsPerMin    float64 `json:"idle_cpu_ms_per_min"`
	IdleCtxSwPerMin    float64 `json:"idle_ctx_switches_per_min"`
	IdleAllocMBPerMin  float64 `json:"idle_alloc_mb_per_min"`
	IdleGoroutines     int     `json:"idle_goroutines"`
	StatsPollUsPerTick float64 `json:"stats_poll_us_per_tick"`
	StatsPollAllocs    float64 `json:"stats_poll_allocs_per_tick"`
	ActiveMB           float64 `json:"active_mb"`
	ActiveStreams      int     `json:"active_streams"`
	ActiveCPUMs        float64 `json:"active_cpu_ms"`
	ActiveCPUMsPer10MB float64 `json:"active_cpu_ms_per_10mb"`
	ActiveCtxSw        int64   `json:"active_ctx_switches"`
	ActiveAllocMB      float64 `json:"active_alloc_mb"`
	ActiveMallocs      uint64  `json:"active_mallocs"`
	ActiveGCCycles     uint32  `json:"active_gc_cycles"`
	ActiveGCPauseMs    float64 `json:"active_gc_pause_ms"`
	ActiveThroughputMB float64 `json:"active_throughput_mb_s"`
}

func getRusageSelf() (cpuMs float64, ctxSw int64) {
	var ru syscall.Rusage
	if err := syscall.Getrusage(syscall.RUSAGE_SELF, &ru); err != nil {
		return 0, 0
	}
	userMs := float64(ru.Utime.Sec)*1000.0 + float64(ru.Utime.Usec)/1000.0
	sysMs := float64(ru.Stime.Sec)*1000.0 + float64(ru.Stime.Usec)/1000.0
	return userMs + sysMs, ru.Nvcsw + ru.Nivcsw
}

func freeTCPPort(t *testing.T) int {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen free port: %v", err)
	}
	defer ln.Close()
	return ln.Addr().(*net.TCPAddr).Port
}

func startEchoServer(t *testing.T) (int, func()) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen echo: %v", err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()
	return port, func() { _ = ln.Close() }
}

func dialViaSocks5(proxyAddr string, targetIP net.IP, targetPort int) (net.Conn, error) {
	conn, err := net.DialTimeout("tcp", proxyAddr, 3*time.Second)
	if err != nil {
		return nil, err
	}
	// Greeting: SOCKS5, 1 method, NO AUTH
	if _, err := conn.Write([]byte{0x05, 0x01, 0x00}); err != nil {
		conn.Close()
		return nil, err
	}
	var resp [2]byte
	if _, err := io.ReadFull(conn, resp[:]); err != nil || resp[0] != 0x05 || resp[1] != 0x00 {
		conn.Close()
		return nil, fmt.Errorf("socks5 greeting failed: %v %x", err, resp)
	}
	// CONNECT IPv4
	ip4 := targetIP.To4()
	req := make([]byte, 10)
	req[0], req[1], req[2], req[3] = 0x05, 0x01, 0x00, 0x01
	copy(req[4:8], ip4)
	binary.BigEndian.PutUint16(req[8:10], uint16(targetPort))
	if _, err := conn.Write(req); err != nil {
		conn.Close()
		return nil, err
	}
	var cResp [10]byte
	if _, err := io.ReadFull(conn, cResp[:]); err != nil || cResp[1] != 0x00 {
		conn.Close()
		return nil, fmt.Errorf("socks5 connect failed: %v %x", err, cResp)
	}
	return conn, nil
}

func TestBatteryCoreBenchmark(t *testing.T) {
	if os.Getenv("NEKOBOX_RUN_BENCH") == "" && os.Getenv("NEKOBOX_CORE_BENCH_OUT") == "" {
		t.Skip("set NEKOBOX_RUN_BENCH=1 or NEKOBOX_CORE_BENCH_OUT=<path> to run battery core benchmark")
	}
	t.Chdir(t.TempDir())

	echoPort, stopEcho := startEchoServer(t)
	defer stopEcho()

	mixedPort := freeTCPPort(t)
	config := fmt.Sprintf(`{
		"log": {"level": "panic"},
		"inbounds": [
			{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": %d}
		],
		"outbounds": [
			{"type": "direct", "tag": "proxy"},
			{"type": "direct", "tag": "bypass"}
		],
		"route": {
			"final": "proxy"
		}
	}`, mixedPort)

	inst, err := NewSingBoxInstance(config, nil)
	if err != nil {
		t.Fatalf("NewSingBoxInstance: %v", err)
	}
	defer inst.Close()
	if err := inst.Start(); err != nil {
		t.Fatalf("Start: %v", err)
	}

	tags := []string{"proxy", "bypass", "c-1", "c-2", "c-3"}
	inst.SetV2rayStats("proxy\nbypass\nc-1\nc-2\nc-3")

	// Warmup one connection
	proxyAddr := fmt.Sprintf("127.0.0.1:%d", mixedPort)
	targetIP := net.ParseIP("127.0.0.1")
	if c, err := dialViaSocks5(proxyAddr, targetIP, echoPort); err == nil {
		_, _ = c.Write([]byte("ping"))
		buf := make([]byte, 4)
		_, _ = io.ReadFull(c, buf)
		_ = c.Close()
	} else {
		t.Fatalf("warmup dial failed: %v", err)
	}

	runtime.GC()
	time.Sleep(50 * time.Millisecond)

	// 1) Idle connected window (1.5s real-time with 10Hz accelerated tick check or pure idle)
	var mBefore, mAfter runtime.MemStats
	runtime.ReadMemStats(&mBefore)
	cpu0, ctx0 := getRusageSelf()
	idleDur := 1500 * time.Millisecond
	time.Sleep(idleDur)
	cpu1, ctx1 := getRusageSelf()
	runtime.ReadMemStats(&mAfter)
	scaleToMin := 60.0 / idleDur.Seconds()

	idleCPUMsPerMin := (cpu1 - cpu0) * scaleToMin
	idleCtxPerMin := float64(ctx1-ctx0) * scaleToMin
	idleAllocMBPerMin := float64(mAfter.TotalAlloc-mBefore.TotalAlloc) / (1024 * 1024) * scaleToMin
	idleGoroutines := runtime.NumGoroutine()

	// 2) Stats polling cost (2000 ticks across 5 outbound tags)
	const pollTicks = 2000
	runtime.GC()
	runtime.ReadMemStats(&mBefore)
	t0 := time.Now()
	for i := 0; i < pollTicks; i++ {
		for _, tag := range tags {
			_ = inst.QueryStats(tag, "uplink")
			_ = inst.QueryStats(tag, "downlink")
		}
	}
	pollElapsed := time.Since(t0)
	runtime.ReadMemStats(&mAfter)
	statsPollUsPerTick := float64(pollElapsed.Microseconds()) / float64(pollTicks)
	statsPollAllocs := float64(mAfter.Mallocs-mBefore.Mallocs) / float64(pollTicks)

	// 3) Active data-plane forwarding: 128 streams (96 short-lived 16KB + 32 bulk 512KB = ~17.5 MiB roundtrip = 35 MiB total I/O)
	const shortStreams = 96
	const shortBytes = 16 * 1024
	const bulkStreams = 32
	const bulkBytes = 512 * 1024
	totalStreams := shortStreams + bulkStreams
	totalPayloadBytes := int64(shortStreams*shortBytes + bulkStreams*bulkBytes)

	shortPayload := bytes.Repeat([]byte("A"), shortBytes)
	bulkPayload := bytes.Repeat([]byte("B"), 32*1024)

	runtime.GC()
	runtime.ReadMemStats(&mBefore)
	cpu0, ctx0 = getRusageSelf()
	activeStart := time.Now()

	var wg sync.WaitGroup
	errCh := make(chan error, totalStreams)
	sem := make(chan struct{}, 16)

	runStream := func(payload []byte, chunks int) {
		defer wg.Done()
		sem <- struct{}{}
		defer func() { <-sem }()
		conn, err := dialViaSocks5(proxyAddr, targetIP, echoPort)
		if err != nil {
			errCh <- err
			return
		}
		defer conn.Close()
		recvBuf := make([]byte, len(payload))
		for c := 0; c < chunks; c++ {
			if _, err := conn.Write(payload); err != nil {
				errCh <- err
				return
			}
			if _, err := io.ReadFull(conn, recvBuf); err != nil {
				errCh <- err
				return
			}
		}
	}

	for i := 0; i < shortStreams; i++ {
		wg.Add(1)
		go runStream(shortPayload, 1)
	}
	for i := 0; i < bulkStreams; i++ {
		wg.Add(1)
		go runStream(bulkPayload, bulkBytes/len(bulkPayload))
	}
	wg.Wait()
	close(errCh)
	for err := range errCh {
		t.Fatalf("active forwarding error: %v", err)
	}

	activeWall := time.Since(activeStart)
	cpu1, ctx1 = getRusageSelf()
	runtime.ReadMemStats(&mAfter)

	activeMB := float64(totalPayloadBytes) / (1024 * 1024)
	activeCPUMs := cpu1 - cpu0
	activeCPUMsPer10MB := activeCPUMs * (10.0 / activeMB)
	activeAllocMB := float64(mAfter.TotalAlloc-mBefore.TotalAlloc) / (1024 * 1024)
	activeGCCycles := mAfter.NumGC - mBefore.NumGC
	activeGCPauseMs := float64(mAfter.PauseTotalNs-mBefore.PauseTotalNs) / 1e6
	activeThroughput := activeMB / activeWall.Seconds()

	metrics := coreBenchMetrics{
		SingBoxVersion:     VersionBox(),
		GoVersion:          runtime.Version(),
		IdleCPUMsPerMin:    idleCPUMsPerMin,
		IdleCtxSwPerMin:    idleCtxPerMin,
		IdleAllocMBPerMin:  idleAllocMBPerMin,
		IdleGoroutines:     idleGoroutines,
		StatsPollUsPerTick: statsPollUsPerTick,
		StatsPollAllocs:    statsPollAllocs,
		ActiveMB:           activeMB,
		ActiveStreams:      totalStreams,
		ActiveCPUMs:        activeCPUMs,
		ActiveCPUMsPer10MB: activeCPUMsPer10MB,
		ActiveCtxSw:        ctx1 - ctx0,
		ActiveAllocMB:      activeAllocMB,
		ActiveMallocs:      mAfter.Mallocs - mBefore.Mallocs,
		ActiveGCCycles:     activeGCCycles,
		ActiveGCPauseMs:    activeGCPauseMs,
		ActiveThroughputMB: activeThroughput,
	}

	raw, _ := json.MarshalIndent(metrics, "", "  ")
	t.Logf("CORE_BENCH_JSON:\n%s", string(raw))

	if outPath := os.Getenv("NEKOBOX_CORE_BENCH_OUT"); outPath != "" {
		if err := os.WriteFile(outPath, raw, 0644); err != nil {
			t.Fatalf("write core bench json: %v", err)
		}
	}
}
