package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/netip"
	"runtime"
	"strings"
	"sync"
	"time"

	"github.com/pion/ice/v4"
	"github.com/pion/logging"
	"github.com/pion/sdp/v3"
	"github.com/pion/transport/v5"
	"github.com/pion/transport/v5/stdnet"
	"github.com/pion/webrtc/v4"
)

// Use the same ConnectivityManager data as tsnet. Android denies netlink.
type takeNet struct {
	stdnet.Net
	routed net.IP
}

// A split VPN may be Android's active interface while normal Internet
// traffic uses Wi-Fi. Ask the kernel for that source address without
// sending a packet or binding to a different Android network.
func routedSource() net.IP {
	c, err := net.DialUDP("udp4", nil, &net.UDPAddr{IP: net.IPv4(1, 1, 1, 1), Port: 53})
	if err != nil {
		return nil
	}
	defer c.Close()
	return c.LocalAddr().(*net.UDPAddr).IP.To4()
}

func (n *takeNet) Interfaces() ([]*transport.Interface, error) {
	androidIfaces.mu.RLock()
	defer androidIfaces.mu.RUnlock()
	for _, i := range androidIfaces.list {
		if i.Name == androidIfaces.defaultIface && androidIfaces.raw != "" {
			iface := transport.NewInterface(*i.Interface)
			extra := n.routed.IsPrivate()
			for _, addr := range i.AltAddrs {
				iface.AddAddress(addr)
				if ip, ok := addr.(*net.IPNet); ok && ip.IP.Equal(n.routed) {
					extra = false
				}
			}
			if extra {
				iface.AddAddress(&net.IPNet{IP: n.routed, Mask: net.CIDRMask(32, 32)})
			}
			return []*transport.Interface{iface}, nil
		}
	}
	return nil, transport.ErrInterfaceNotFound
}

// A peer belongs to exactly one HTTPS stream. The stream drives lifetime,
// owner checks, release and recovery even after direct connectivity succeeds.
type takePeer struct {
	app            *App
	stream         *takeStream
	owner, session string
	ctx            context.Context
	cancel         context.CancelFunc
	write          sync.Mutex
	channel        *webrtc.DataChannel
}

func (p *takePeer) close() {
	t := &p.app.take
	t.mu.Lock()
	defer t.mu.Unlock()
	p.cancel()
	s := p.stream
	if t.stream == s && s.peer == p {
		s.peer = nil
		if s.path == 1 {
			s.path = 2
			s.kick()
		}
	}
}

func (s *takeStream) kick() {
	select {
	case s.wake <- struct{}{}:
	default:
	}
}

func (a *App) takeSignal(ctx context.Context, op, owner string, m takeMessage) (any, string) {
	t := &a.take
	var p *takePeer
	valid := false
	err := a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		t.inspectLocked("", a.now())
		s := t.stream
		if a.takeTailnetOnly || s == nil || t.owner != owner || t.viewer != m.Session || a.isPaused() {
			return nil
		}
		if op == "relay" {
			s.attempted = true
			p, valid = s.peer, true
		} else if !s.attempted {
			lifetime, cancel := context.WithCancel(context.Background())
			p = &takePeer{app: a, stream: s, owner: owner, session: m.Session, ctx: lifetime, cancel: cancel}
			s.peer, s.attempted, valid = p, true, true
		}
		return nil
	})
	if err != nil {
		return nil, "unauthorized"
	}
	if !valid {
		return nil, "disconnected"
	}
	if op == "relay" {
		if p != nil {
			p.close()
		}
		return map[string]bool{"ok": true}, ""
	}
	answer := p.answer(ctx, m.SDP, m.Endpoint)
	if answer == "" {
		p.close()
		return nil, "unavailable"
	}
	err = a.asOwner(owner, func() error {
		t.mu.Lock()
		defer t.mu.Unlock()
		valid = t.stream == p.stream && p.stream.peer == p && !a.isPaused() && a.now().Before(t.until)
		return nil
	})
	if err != nil || !valid {
		p.close()
		return nil, "disconnected"
	}
	return map[string]string{"sdp": answer}, ""
}

// The offer carries no arbitrary list of ICE destinations. To support
// port-restricted NAT, accept at most one public UDP mapping from STUN.
// Rebuild a data-only candidate without names, extensions or related IPs.
func publicMapping(endpoint string) string {
	ap, err := netip.ParseAddrPort(endpoint)
	ip := ap.Addr()
	if err != nil || ap.Port() < 1024 || !ip.Is4() || !ip.IsGlobalUnicast() || ip.IsPrivate() ||
		netip.MustParsePrefix("100.64.0.0/10").Contains(ip) || ip.As4()[0] == 0 || ip.As4()[0] >= 240 {
		return ""
	}
	return fmt.Sprintf("candidate:1 1 udp 1694498815 %s %d typ srflx raddr 0.0.0.0 rport 0", ip, ap.Port())
}

func (p *takePeer) answer(ctx context.Context, offer, endpoint string) string {
	var desc sdp.SessionDescription
	if len(offer) > 16<<10 || desc.Unmarshal([]byte(offer)) != nil || len(desc.MediaDescriptions) != 1 ||
		desc.MediaDescriptions[0].MediaName.Media != "application" || strings.Contains(strings.ToLower(offer), "candidate:") {
		return ""
	}
	settings := webrtc.SettingEngine{LoggerFactory: &logging.DefaultLoggerFactory{Writer: io.Discard}}
	settings.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4, webrtc.NetworkTypeUDP6})
	settings.SetICEMulticastDNSMode(ice.MulticastDNSModeDisabled)
	settings.SetSTUNGatherTimeout(900 * time.Millisecond)
	settings.SetSCTPMaxMessageSize(64 << 10)
	settings.SetSCTPMaxReceiveBufferSize(256 << 10)
	settings.SetICETimeouts(3*time.Second, 6*time.Second, time.Second)
	if runtime.GOOS == "android" {
		network := &takeNet{}
		if p.app.takeSTUN != "" {
			network.routed = routedSource()
		}
		settings.SetNet(network)
	}
	var cfg webrtc.Configuration
	if url := p.app.takeSTUN; url != "" {
		cfg.ICEServers = []webrtc.ICEServer{{URLs: []string{url}}}
	}
	api := webrtc.NewAPI(webrtc.WithSettingEngine(settings), webrtc.WithMediaEngine(&webrtc.MediaEngine{}))
	pc, err := api.NewPeerConnection(cfg)
	if err != nil {
		return ""
	}
	opened := make(chan struct{})
	go func() {
		defer pc.Close()
		defer p.close()
		select {
		case <-p.ctx.Done():
			return
		case <-p.stream.done:
			return
		case <-time.After(8 * time.Second):
			return
		case <-opened:
		}
		select {
		case <-p.ctx.Done():
		case <-p.stream.done:
		}
	}()
	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		switch state {
		case webrtc.PeerConnectionStateFailed, webrtc.PeerConnectionStateDisconnected, webrtc.PeerConnectionStateClosed:
			p.close()
		}
	})
	var once sync.Once
	pc.OnDataChannel(func(dc *webrtc.DataChannel) {
		if dc.Label() != "take" || !dc.Ordered() || dc.MaxRetransmits() != nil || dc.MaxPacketLifeTime() != nil {
			p.close()
			return
		}
		accepted := false
		once.Do(func() { accepted = true })
		if !accepted {
			p.close()
			return
		}
		dc.OnClose(p.close)
		dc.OnError(func(error) { p.close() })
		dc.OnMessage(p.receive)
		dc.OnOpen(func() {
			t := &p.app.take
			t.mu.Lock()
			defer t.mu.Unlock()
			if t.stream != p.stream || p.stream.peer != p || p.ctx.Err() != nil {
				return
			}
			p.channel = dc
			p.stream.path = 1
			p.stream.kick()
			close(opened)
		})
	})
	if pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeOffer, SDP: offer}) != nil {
		return ""
	}
	if c := publicMapping(endpoint); c != "" && p.app.takeSTUN != "" {
		if pc.AddICECandidate(webrtc.ICECandidateInit{Candidate: c}) != nil {
			return ""
		}
	}
	answer, err := pc.CreateAnswer(nil)
	if err != nil {
		return ""
	}
	ready := webrtc.GatheringCompletePromise(pc)
	if pc.SetLocalDescription(answer) != nil {
		return ""
	}
	select {
	case <-ctx.Done():
		return ""
	case <-p.ctx.Done():
		return ""
	case <-time.After(3 * time.Second):
		return ""
	case <-ready:
	}
	local := pc.LocalDescription()
	if local == nil || !strings.Contains(local.SDP, "a=candidate:") {
		return ""
	}
	return local.SDP
}

// Keep records intact across Safari-sized chunks. Bound the backlog to
// avoid stale frames on a slow direct path.
func (p *takePeer) send(v any) bool {
	raw, err := p.stream.record(v)
	if err != nil {
		return false
	}
	p.write.Lock()
	defer p.write.Unlock()
	if p.ctx.Err() != nil || p.channel.BufferedAmount() > 512<<10 {
		return false
	}
	for len(raw) > 0 {
		n := min(len(raw), 12<<10)
		if p.ctx.Err() != nil {
			return false
		}
		if p.stream.binary {
			err = p.channel.Send(raw[:n])
		} else {
			err = p.channel.SendText(string(raw[:n]))
		}
		if err != nil {
			return false
		}
		raw = raw[n:]
	}
	return true
}

func (p *takePeer) receive(msg webrtc.DataChannelMessage) {
	var m takeMessage
	if !msg.IsString || len(msg.Data) > 64<<10 || json.Unmarshal(msg.Data, &m) != nil || m.Seq == 0 {
		p.close()
		return
	}
	t := &p.app.take
	t.mu.Lock()
	active := t.stream == p.stream && p.stream.peer == p && p.stream.path == 1
	t.mu.Unlock()
	if !active || p.ctx.Err() != nil {
		return
	}
	m.Session = p.session
	_, code := p.app.streamInput(p.ctx, p.owner, m)
	reply := p.app.commandError(p.owner, m, "input", code)
	reply["ack"] = m.Seq
	if !p.send(reply) {
		p.close()
	}
}
