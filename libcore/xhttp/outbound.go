package xhttp

import (
	"context"
	"net"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/tls"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/transport/trojan"
	"github.com/sagernet/sing-vmess"
	"github.com/sagernet/sing-vmess/packetaddr"
	"github.com/sagernet/sing-vmess/vless"
	"github.com/sagernet/sing/common"
	"github.com/sagernet/sing/common/bufio"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/common/ntp"
)

const (
	TypeVLESSXHTTP  = "xhttp-vless"
	TypeVMessXHTTP  = "xhttp-vmess"
	TypeTrojanXHTTP = "xhttp-trojan"
)

type VLESSOutboundOptions struct {
	option.DialerOptions
	option.ServerOptions
	UUID    string             `json:"uuid"`
	Flow    string             `json:"flow,omitempty"`
	Network option.NetworkList `json:"network,omitempty"`
	option.OutboundTLSOptionsContainer
	PacketEncoding *string `json:"packet_encoding,omitempty"`
	XHTTP          Options `json:"xhttp"`
}

type VMessOutboundOptions struct {
	option.DialerOptions
	option.ServerOptions
	UUID     string             `json:"uuid"`
	Security string             `json:"security,omitempty"`
	AlterId  int                `json:"alter_id,omitempty"`
	Network  option.NetworkList `json:"network,omitempty"`
	option.OutboundTLSOptionsContainer
	PacketEncoding *string `json:"packet_encoding,omitempty"`
	XHTTP          Options `json:"xhttp"`
}

type TrojanOutboundOptions struct {
	option.DialerOptions
	option.ServerOptions
	Password string             `json:"password"`
	Network  option.NetworkList `json:"network,omitempty"`
	option.OutboundTLSOptionsContainer
	XHTTP Options `json:"xhttp"`
}

func RegisterOutbounds(registry *outbound.Registry) {
	outbound.Register[VLESSOutboundOptions](registry, TypeVLESSXHTTP, newVLESSOutbound)
	outbound.Register[VMessOutboundOptions](registry, TypeVMessXHTTP, newVMessOutbound)
	outbound.Register[TrojanOutboundOptions](registry, TypeTrojanXHTTP, newTrojanOutbound)
}

func buildTLSAndXHTTP(
	ctx context.Context,
	logger log.ContextLogger,
	dialerOpts option.DialerOptions,
	serverOpts option.ServerOptions,
	tlsOpts *option.OutboundTLSOptions,
	xhttpOpts Options,
) (*Client, error) {
	outboundDialer, err := dialer.New(ctx, dialerOpts, serverOpts.ServerIsDomain())
	if err != nil {
		return nil, err
	}
	var tlsConfig tls.Config
	if tlsOpts != nil {
		tlsConfig, err = tls.NewClientWithOptions(tls.ClientOptions{
			Context:        ctx,
			Logger:         logger,
			ServerAddress:  serverOpts.Server,
			Options:        common.PtrValueOrDefault(tlsOpts),
			DomainResolver: dialerOpts.DomainResolver,
		})
		if err != nil {
			return nil, err
		}
	}
	return NewClient(ctx, outboundDialer, serverOpts.Build(), xhttpOpts, tlsConfig)
}

// --- VLESS + XHTTP ---

var (
	_ adapter.InterfaceUpdateListener = (*vlessOutbound)(nil)
	_ adapter.IdleConnectionKeeper    = (*vlessOutbound)(nil)
)

type vlessOutbound struct {
	outbound.Adapter
	logger     logger.ContextLogger
	client     *vless.Client
	transport  *Client
	packetAddr bool
	xudp       bool
}

func newVLESSOutbound(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, options VLESSOutboundOptions) (adapter.Outbound, error) {
	tr, err := buildTLSAndXHTTP(ctx, logger, options.DialerOptions, options.ServerOptions, options.TLS, options.XHTTP)
	if err != nil {
		return nil, err
	}
	// XHTTP transport cannot wrap XTLS Vision flow; always construct VLESS client with empty flow.
	vlessClient, err := vless.NewClient(options.UUID, "", logger)
	if err != nil {
		return nil, err
	}
	o := &vlessOutbound{
		Adapter:   outbound.NewAdapterWithDialerOptions(TypeVLESSXHTTP, tag, options.Network.Build(), options.DialerOptions),
		logger:    logger,
		client:    vlessClient,
		transport: tr,
	}
	if options.PacketEncoding == nil {
		o.xudp = true
	} else {
		switch *options.PacketEncoding {
		case "":
		case "packetaddr":
			o.packetAddr = true
		case "xudp":
			o.xudp = true
		default:
			return nil, E.New("unknown packet encoding: ", *options.PacketEncoding)
		}
	}
	return o, nil
}

func (o *vlessOutbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = o.Tag()
	metadata.Destination = destination
	conn, err := o.transport.DialContext(ctx)
	if err != nil {
		return nil, err
	}
	switch N.NetworkName(network) {
	case N.NetworkTCP:
		o.logger.InfoContext(ctx, "outbound connection to ", destination)
		outConn, err := o.client.DialEarlyConn(conn, destination)
		if err != nil {
			_ = conn.Close()
			return nil, err
		}
		return outConn, nil
	case N.NetworkUDP:
		o.logger.InfoContext(ctx, "outbound packet connection to ", destination)
		if o.xudp {
			pc, err := o.client.DialEarlyXUDPPacketConn(conn, destination)
			if err != nil {
				_ = conn.Close()
				return nil, err
			}
			return pc, nil
		} else if o.packetAddr {
			if destination.IsFqdn() {
				_ = conn.Close()
				return nil, E.New("packetaddr: domain destination is not supported")
			}
			pc, err := o.client.DialEarlyPacketConn(conn, M.Socksaddr{Fqdn: packetaddr.SeqPacketMagicAddress})
			if err != nil {
				_ = conn.Close()
				return nil, err
			}
			return bufio.NewBindPacketConn(packetaddr.NewConn(pc, destination), destination), nil
		}
		pc, err := o.client.DialEarlyPacketConn(conn, destination)
		if err != nil {
			_ = conn.Close()
			return nil, err
		}
		return pc, nil
	default:
		_ = conn.Close()
		return nil, E.Extend(N.ErrUnknownNetwork, network)
	}
}

func (o *vlessOutbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = o.Tag()
	metadata.Destination = destination
	conn, err := o.transport.DialContext(ctx)
	if err != nil {
		return nil, err
	}
	o.logger.InfoContext(ctx, "outbound packet connection to ", destination)
	if o.xudp {
		pc, err := o.client.DialEarlyXUDPPacketConn(conn, destination)
		if err != nil {
			_ = conn.Close()
			return nil, err
		}
		return pc, nil
	} else if o.packetAddr {
		if destination.IsFqdn() {
			_ = conn.Close()
			return nil, E.New("packetaddr: domain destination is not supported")
		}
		pc, err := o.client.DialEarlyPacketConn(conn, M.Socksaddr{Fqdn: packetaddr.SeqPacketMagicAddress})
		if err != nil {
			_ = conn.Close()
			return nil, err
		}
		return packetaddr.NewConn(pc, destination), nil
	}
	pc, err := o.client.DialEarlyPacketConn(conn, destination)
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	return pc, nil
}

func (o *vlessOutbound) InterfaceUpdated(_ context.Context) { o.transport.ResetTransport() }
func (o *vlessOutbound) SetKeepIdleConnections(keep bool)   { o.transport.SetKeepIdleConnections(keep) }
func (o *vlessOutbound) CloseIdleConnections()              { o.transport.CloseIdleConnections() }
func (o *vlessOutbound) Close() error                       { return o.transport.Close() }
func (o *vlessOutbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage == adapter.StartStateInitialize {
		scope.Add(o.transport.Close)
	}
	return nil
}

// --- VMess + XHTTP ---

var (
	_ adapter.InterfaceUpdateListener = (*vmessOutbound)(nil)
	_ adapter.IdleConnectionKeeper    = (*vmessOutbound)(nil)
)

type vmessOutbound struct {
	outbound.Adapter
	logger     logger.ContextLogger
	client     *vmess.Client
	transport  *Client
	packetAddr bool
	xudp       bool
}

func newVMessOutbound(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, options VMessOutboundOptions) (adapter.Outbound, error) {
	tr, err := buildTLSAndXHTTP(ctx, logger, options.DialerOptions, options.ServerOptions, options.TLS, options.XHTTP)
	if err != nil {
		return nil, err
	}
	security := options.Security
	if security == "" {
		security = "auto"
	}
	var clientOpts []vmess.ClientOption
	if timeFunc := ntp.TimeFuncFromContext(ctx); timeFunc != nil {
		clientOpts = append(clientOpts, vmess.ClientWithTimeFunc(timeFunc))
	}
	vmessClient, err := vmess.NewClient(options.UUID, security, options.AlterId, clientOpts...)
	if err != nil {
		return nil, err
	}
	o := &vmessOutbound{
		Adapter:   outbound.NewAdapterWithDialerOptions(TypeVMessXHTTP, tag, options.Network.Build(), options.DialerOptions),
		logger:    logger,
		client:    vmessClient,
		transport: tr,
	}
	if options.PacketEncoding == nil {
		o.xudp = true
	} else {
		switch *options.PacketEncoding {
		case "":
		case "packetaddr":
			o.packetAddr = true
		case "xudp":
			o.xudp = true
		default:
			return nil, E.New("unknown packet encoding: ", *options.PacketEncoding)
		}
	}
	return o, nil
}

func (o *vmessOutbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = o.Tag()
	metadata.Destination = destination
	conn, err := o.transport.DialContext(ctx)
	if err != nil {
		return nil, err
	}
	switch N.NetworkName(network) {
	case N.NetworkTCP:
		o.logger.InfoContext(ctx, "outbound connection to ", destination)
		return o.client.DialEarlyConn(conn, destination), nil
	case N.NetworkUDP:
		o.logger.InfoContext(ctx, "outbound packet connection to ", destination)
		if o.xudp {
			return o.client.DialEarlyXUDPPacketConn(conn, destination), nil
		}
		return o.client.DialEarlyPacketConn(conn, destination), nil
	default:
		_ = conn.Close()
		return nil, E.Extend(N.ErrUnknownNetwork, network)
	}
}

func (o *vmessOutbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = o.Tag()
	metadata.Destination = destination
	conn, err := o.transport.DialContext(ctx)
	if err != nil {
		return nil, err
	}
	o.logger.InfoContext(ctx, "outbound packet connection to ", destination)
	if o.xudp {
		return o.client.DialEarlyXUDPPacketConn(conn, destination), nil
	} else if o.packetAddr {
		if destination.IsFqdn() {
			_ = conn.Close()
			return nil, E.New("packetaddr: domain destination is not supported")
		}
		return packetaddr.NewConn(o.client.DialEarlyPacketConn(conn, M.Socksaddr{Fqdn: packetaddr.SeqPacketMagicAddress}), destination), nil
	}
	return o.client.DialEarlyPacketConn(conn, destination), nil
}

func (o *vmessOutbound) InterfaceUpdated(_ context.Context) { o.transport.ResetTransport() }
func (o *vmessOutbound) SetKeepIdleConnections(keep bool)   { o.transport.SetKeepIdleConnections(keep) }
func (o *vmessOutbound) CloseIdleConnections()              { o.transport.CloseIdleConnections() }
func (o *vmessOutbound) Close() error                       { return o.transport.Close() }
func (o *vmessOutbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage == adapter.StartStateInitialize {
		scope.Add(o.transport.Close)
	}
	return nil
}

// --- Trojan + XHTTP ---

var (
	_ adapter.InterfaceUpdateListener = (*trojanOutbound)(nil)
	_ adapter.IdleConnectionKeeper    = (*trojanOutbound)(nil)
)

type trojanOutbound struct {
	outbound.Adapter
	logger    logger.ContextLogger
	key       [56]byte
	transport *Client
}

func newTrojanOutbound(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, options TrojanOutboundOptions) (adapter.Outbound, error) {
	tr, err := buildTLSAndXHTTP(ctx, logger, options.DialerOptions, options.ServerOptions, options.TLS, options.XHTTP)
	if err != nil {
		return nil, err
	}
	return &trojanOutbound{
		Adapter:   outbound.NewAdapterWithDialerOptions(TypeTrojanXHTTP, tag, options.Network.Build(), options.DialerOptions),
		logger:    logger,
		key:       trojan.Key(options.Password),
		transport: tr,
	}, nil
}

func (o *trojanOutbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = o.Tag()
	metadata.Destination = destination
	conn, err := o.transport.DialContext(ctx)
	if err != nil {
		return nil, err
	}
	switch N.NetworkName(network) {
	case N.NetworkTCP:
		o.logger.InfoContext(ctx, "outbound connection to ", destination)
		return trojan.NewClientConn(conn, o.key, destination), nil
	case N.NetworkUDP:
		o.logger.InfoContext(ctx, "outbound packet connection to ", destination)
		return bufio.NewBindPacketConn(trojan.NewClientPacketConn(conn, o.key), destination), nil
	default:
		_ = conn.Close()
		return nil, E.Extend(N.ErrUnknownNetwork, network)
	}
}

func (o *trojanOutbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = o.Tag()
	metadata.Destination = destination
	conn, err := o.transport.DialContext(ctx)
	if err != nil {
		return nil, err
	}
	o.logger.InfoContext(ctx, "outbound packet connection to ", destination)
	return trojan.NewClientPacketConn(conn, o.key), nil
}

func (o *trojanOutbound) InterfaceUpdated(_ context.Context) { o.transport.ResetTransport() }
func (o *trojanOutbound) SetKeepIdleConnections(keep bool)   { o.transport.SetKeepIdleConnections(keep) }
func (o *trojanOutbound) CloseIdleConnections()              { o.transport.CloseIdleConnections() }
func (o *trojanOutbound) Close() error                       { return o.transport.Close() }
func (o *trojanOutbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage == adapter.StartStateInitialize {
		scope.Add(o.transport.Close)
	}
	return nil
}
