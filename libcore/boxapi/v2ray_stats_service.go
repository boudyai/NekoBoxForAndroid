package boxapi

import (
	"context"
	"net"
	"sync/atomic"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/option"
	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/bufio"
	N "github.com/sagernet/sing/common/network"
)

var _ adapter.ConnectionTracker = (*SbStatsService)(nil)

type tagCounters struct {
	up       atomic.Int64
	down     atomic.Int64
	upList   []*atomic.Int64
	downList []*atomic.Int64
	flow     *statsFlowTracker
}

type SbStatsService struct {
	// Immutable after construction -> completely lock-free on the hot path.
	outbounds map[string]*tagCounters
}

func NewSbStatsService(options option.V2RayStatsServiceOptions) *SbStatsService {
	if !options.Enabled {
		return nil
	}
	outbounds := make(map[string]*tagCounters, len(options.Outbounds))
	for _, tag := range options.Outbounds {
		if tag == "" {
			continue
		}
		if _, exists := outbounds[tag]; exists {
			continue
		}
		tc := &tagCounters{}
		tc.upList = []*atomic.Int64{&tc.up}
		tc.downList = []*atomic.Int64{&tc.down}
		tc.flow = &statsFlowTracker{up: &tc.up, down: &tc.down}
		outbounds[tag] = tc
	}
	return &SbStatsService{outbounds: outbounds}
}

func (s *SbStatsService) RoutedConnection(ctx context.Context, conn net.Conn, metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound) net.Conn {
	if s == nil || matchOutbound == nil {
		return conn
	}
	return s.RoutedConnectionInternal(matchOutbound.Tag(), conn, true)
}

func (s *SbStatsService) RoutedConnectionInternal(outbound string, conn net.Conn, directIn bool) net.Conn {
	if s == nil || outbound == "" {
		return conn
	}
	tc := s.outbounds[outbound]
	if tc == nil {
		return conn
	}
	if directIn {
		return bufio.NewInt64CounterConn(conn, tc.upList, tc.downList)
	}
	return bufio.NewInt64CounterConn(conn, tc.downList, tc.upList)
}

func (s *SbStatsService) RoutedPacketConnection(ctx context.Context, conn N.PacketConn, metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound) N.PacketConn {
	if s == nil || matchOutbound == nil {
		return conn
	}
	tc := s.outbounds[matchOutbound.Tag()]
	if tc == nil {
		return conn
	}
	return bufio.NewInt64CounterPacketConn(conn, tc.upList, nil, tc.downList, nil)
}

func (s *SbStatsService) RoutedFlow(ctx context.Context, metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound) tun.FlowTracker {
	if s == nil || matchOutbound == nil {
		return nil
	}
	tc := s.outbounds[matchOutbound.Tag()]
	if tc == nil {
		return nil
	}
	return tc.flow
}

func (s *SbStatsService) SwapOutbound(tag, direct string) int64 {
	tc := s.outbounds[tag]
	if tc == nil {
		return 0
	}
	switch direct {
	case "uplink":
		return tc.up.Swap(0)
	case "downlink":
		return tc.down.Swap(0)
	default:
		return 0
	}
}

func (s *SbStatsService) SwapOutboundPair(tag string) (int64, int64) {
	tc := s.outbounds[tag]
	if tc == nil {
		return 0, 0
	}
	return tc.up.Swap(0), tc.down.Swap(0)
}

var _ tun.FlowTracker = (*statsFlowTracker)(nil)

type statsFlowTracker struct {
	up   *atomic.Int64
	down *atomic.Int64
}

func (t *statsFlowTracker) AttachFlow(handle tun.FlowHandle) {}
func (t *statsFlowTracker) CountForward(n int)               { t.up.Add(int64(n)) }
func (t *statsFlowTracker) CountReverse(n int)               { t.down.Add(int64(n)) }
func (t *statsFlowTracker) FlowEstablished()                 {}
func (t *statsFlowTracker) CloseFlow(tun.FlowCloseReason)    {}
