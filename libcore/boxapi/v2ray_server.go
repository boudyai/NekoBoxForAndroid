package boxapi

import (
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/option"
)

type SbV2rayServer struct {
	ss *SbStatsService
}

func NewSbV2rayServer(options option.V2RayStatsServiceOptions) *SbV2rayServer {
	return &SbV2rayServer{
		ss: NewSbStatsService(options),
	}
}

func (s *SbV2rayServer) Start() error                            { return nil }
func (s *SbV2rayServer) Close() error                            { return nil }
func (s *SbV2rayServer) StatsService() adapter.ConnectionTracker { return s.ss }

func (s *SbV2rayServer) QueryOutboundStats(tag, direct string) int64 {
	if s.ss == nil {
		return 0
	}
	return s.ss.SwapOutbound(tag, direct)
}

func (s *SbV2rayServer) QueryOutboundPair(tag string) (uplink int64, downlink int64) {
	if s.ss == nil {
		return 0, 0
	}
	return s.ss.SwapOutboundPair(tag)
}
