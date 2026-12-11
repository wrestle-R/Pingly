package node

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/wrestle-R/Pingly/tailnet/enrollment"
	"tailscale.com/net/tsaddr"
	"tailscale.com/tailcfg"
	"tailscale.com/tsnet"
)

const pairingPort = 19160
const reconnectPort = 19161
const proxyHandshakeTimeout = 10 * time.Second

type LanIdentity struct {
	DeviceID    string `json:"device_id"`
	Protocol    int    `json:"protocol"`
	Fingerprint string `json:"fingerprint"`
	Port        int    `json:"port"`
	TrustedPort int    `json:"trusted_port"`
}

type RemotePairing struct {
	SetupCode string     `json:"setup_code"`
	Address   netip.Addr `json:"address"`
	DeviceID  string     `json:"device_id"`
	Protocol  int        `json:"protocol"`
	PeerCert  string     `json:"peer_cert"`
	Pass      string     `json:"pass"`
}

type DialEndpoint struct {
	Port int    `json:"port"`
	Pass string `json:"pass"`
}

func (p RemotePairing) valid() bool {
	if !tsaddr.IsTailscaleIP(p.Address) || p.Protocol != 8 || !validToken(p.Pass) || len(p.DeviceID) == 0 || len(p.DeviceID) > 128 {
		return false
	}
	for _, c := range p.DeviceID {
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '_') {
			return false
		}
	}
	hash, err := hex.DecodeString(p.PeerCert)
	return err == nil && len(hash) == 32
}

func DecodeRemotePairing(value string) (RemotePairing, error) {
	var invite RemotePairing
	if len(value) > 8192 {
		return invite, errors.New("invalid Pingly pairing invite")
	}
	encoded, ok := strings.CutPrefix(strings.TrimSpace(value), "pingly-pair1.")
	if !ok {
		return invite, errors.New("invalid Pingly pairing invite")
	}
	data, err := base64.RawURLEncoding.Strict().DecodeString(encoded)
	if err != nil || json.Unmarshal(data, &invite) != nil || !invite.valid() {
		return RemotePairing{}, errors.New("invalid Pingly pairing invite")
	}
	if _, err := enrollment.ParseSetupCode(invite.SetupCode); err != nil {
		return RemotePairing{}, errors.New("invalid Pingly pairing invite")
	}
	return invite, nil
}

func (n *Node) CreatePairingInvite(ctx context.Context, identity LanIdentity) (string, error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.server == nil {
		return "", errors.New("connect Pingly before inviting a device")
	}
	invite := RemotePairing{
		Address: n.address, DeviceID: identity.DeviceID, Protocol: identity.Protocol,
		PeerCert: identity.Fingerprint, Pass: randomToken(),
	}
	if !invite.valid() || identity.Port < 1816 || identity.Port > 1864 {
		return "", errors.New("Pingly's local service is not ready to pair")
	}
	current, err := n.readState()
	if err != nil {
		return "", err
	}
	client, err := enrollment.NewClient(current.Origin, current.Root)
	if err != nil {
		return "", err
	}
	grant, err := client.Invite(ctx, current.DeviceToken)
	if err != nil {
		return "", err
	}
	invite.SetupCode, err = grant.SetupCode(current.Origin, current.Root)
	if err != nil {
		return "", err
	}
	if n.forward == nil {
		listener, err := n.server.Listen("tcp", ":"+strconv.Itoa(pairingPort))
		if err != nil {
			return "", errors.New("could not open Pingly's private pairing listener")
		}
		n.forward = &forwarder{listener: listener, passes: make(map[string]forwardPass)}
		go serveConnections(listener, n.forward.forward)
	}
	if err := n.forward.allow(invite.Pass, identity.Port, grant.ExpiresAt); err != nil {
		return "", err
	}
	data, err := json.Marshal(invite)
	if err != nil {
		return "", err
	}
	return "pingly-pair1." + base64.RawURLEncoding.EncodeToString(data), nil
}

// OpenPairingSocket makes a loopback connection for Android's existing TLS
// handshake. A fresh local pass confines the bridge to the caller even if
// another process on the phone can connect to its temporary port.
func (n *Node) OpenPairingSocket(ctx context.Context, invite RemotePairing) (DialEndpoint, error) {
	if !invite.valid() {
		return DialEndpoint{}, errors.New("invalid Pingly pairing route")
	}
	n.mu.Lock()
	server := n.server
	n.mu.Unlock()
	if server == nil {
		return DialEndpoint{}, errors.New("Pingly is disconnected from Tailscale")
	}
	remote, err := server.Dial(ctx, "tcp", netip.AddrPortFrom(invite.Address, pairingPort).String())
	if err != nil {
		return DialEndpoint{}, errors.New("could not reach the invited Pingly device")
	}
	if err := sendPass(remote, invite.Pass); err != nil {
		remote.Close()
		return DialEndpoint{}, errors.New("could not start the Pingly pairing connection")
	}
	return openLocalProxy(server, invite.Address, remote)
}

// SetTrustedPort points the saved-pair route at the daemon's dedicated
// loopback listener. That listener checks the existing Pingly trust and TLS
// certificate before accepting each connection.
func (n *Node) SetTrustedPort(port int) error {
	n.mu.Lock()
	defer n.mu.Unlock()
	if port == 0 {
		n.stopTrustedListener()
		return nil
	}
	if n.server == nil || port < 1024 || port > 65535 {
		return errors.New("Pingly's reconnect service is unavailable")
	}
	if n.trusted == nil {
		listener, err := n.server.Listen("tcp", ":"+strconv.Itoa(reconnectPort))
		if err != nil {
			return errors.New("could not open Pingly's reconnect listener")
		}
		n.trusted = listener
		go serveConnections(listener, n.forwardTrusted)
	}
	n.trustedPort.Store(int32(port))
	return nil
}

func (n *Node) stopTrustedListener() {
	n.trustedPort.Store(0)
	if n.trusted != nil {
		_ = n.trusted.Close()
		n.trusted = nil
	}
}

func (n *Node) forwardTrusted(remote net.Conn) {
	port := n.trustedPort.Load()
	if port == 0 {
		return
	}
	local, err := net.DialTimeout("tcp4", net.JoinHostPort("127.0.0.1", strconv.Itoa(int(port))), 2*time.Second)
	if err != nil {
		return
	}
	defer local.Close()
	bridge(local, remote, remote)
}

func (n *Node) OpenReconnectSocket(ctx context.Context, address string) (DialEndpoint, error) {
	addr, err := netip.ParseAddr(address)
	if err != nil || !tsaddr.IsTailscaleIP(addr) {
		return DialEndpoint{}, errors.New("invalid Pingly reconnect address")
	}
	n.mu.Lock()
	server := n.server
	n.mu.Unlock()
	if server == nil {
		return DialEndpoint{}, errors.New("Pingly is disconnected from Tailscale")
	}
	remote, err := server.Dial(ctx, "tcp", netip.AddrPortFrom(addr, reconnectPort).String())
	if err != nil {
		return DialEndpoint{}, errors.New("could not reach the saved Pingly device")
	}
	return openLocalProxy(server, addr, remote)
}

func openLocalProxy(server *tsnet.Server, address netip.Addr, remote net.Conn) (DialEndpoint, error) {
	client, err := server.LocalClient()
	if err != nil {
		remote.Close()
		return DialEndpoint{}, errors.New("could not monitor the Pingly pairing connection")
	}
	listener, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		remote.Close()
		return DialEndpoint{}, errors.New("could not start the local Pingly pairing bridge")
	}
	pass := randomToken()
	go waitForLocalSocket(listener, remote, pass, func(ctx context.Context) bool {
		result, err := client.Ping(ctx, address, tailcfg.PingDisco)
		return err == nil && result != nil && result.Err == ""
	})
	return DialEndpoint{Port: listener.Addr().(*net.TCPAddr).Port, Pass: pass}, nil
}

type forwarder struct {
	listener net.Listener
	passes   map[string]forwardPass
	mu       sync.Mutex
}

type forwardPass struct {
	port    int
	expires time.Time
	client  netip.Addr
}

func (f *forwarder) allow(pass string, port int, expires time.Time) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	for token, grant := range f.passes {
		if !grant.expires.After(time.Now()) {
			delete(f.passes, token)
		}
	}
	if len(f.passes) >= 16 {
		return errors.New("there are too many pending pairing invites")
	}
	f.passes[pass] = forwardPass{port: port, expires: expires}
	return nil
}

func (f *forwarder) claim(pass string, peer netip.Addr) (int, bool) {
	f.mu.Lock()
	defer f.mu.Unlock()
	grant, ok := f.passes[pass]
	if !ok || !grant.expires.After(time.Now()) || (grant.client.IsValid() && grant.client != peer) {
		return 0, false
	}
	grant.client = peer
	f.passes[pass] = grant
	return grant.port, true
}

func serveConnections(listener net.Listener, handle func(net.Conn)) {
	active := make(chan struct{}, 12)
	for {
		remote, err := listener.Accept()
		if err != nil {
			return
		}
		select {
		case active <- struct{}{}:
			go func() {
				defer func() { <-active }()
				defer remote.Close()
				handle(remote)
			}()
		default:
			remote.Close()
		}
	}
}

func (f *forwarder) forward(remote net.Conn) {
	peer, err := netip.ParseAddrPort(remote.RemoteAddr().String())
	if err != nil || !tsaddr.IsTailscaleIP(peer.Addr()) {
		return
	}
	reader, token := readPass(remote)
	port, ok := f.claim(token, peer.Addr())
	if !ok {
		return
	}
	local, err := net.DialTimeout("tcp4", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)), 2*time.Second)
	if err != nil {
		return
	}
	defer local.Close()
	bridge(local, remote, reader)
}

func waitForLocalSocket(listener *net.TCPListener, remote net.Conn, pass string, ping func(context.Context) bool) {
	defer listener.Close()
	defer remote.Close()
	listener.SetDeadline(time.Now().Add(proxyHandshakeTimeout))
	for range 4 {
		local, err := listener.AcceptTCP()
		if err != nil {
			return
		}
		reader, token := readPass(local)
		if token == pass {
			listener.Close()
			defer local.Close()
			observed := &observedConnection{Conn: remote}
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			ticker := time.NewTicker(10 * time.Second)
			defer ticker.Stop()
			go monitorIdleConnection(ctx, observed, ticker.C, ping)
			bridge(observed, local, reader)
			return
		}
		local.Close()
	}
}

type observedConnection struct {
	net.Conn
	received atomic.Bool
}

func (c *observedConnection) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	if n > 0 {
		c.received.Store(true)
	}
	return n, err
}

// The Android TCP peer is a local socket. Check the actual remote node when
// the tunnel is quiet, so its local forwarding socket cannot keep a dead peer online.
func monitorIdleConnection(ctx context.Context, remote *observedConnection, ticks <-chan time.Time, ping func(context.Context) bool) {
	misses := 0
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticks:
			if remote.received.Swap(false) {
				misses = 0
				continue
			}
			probe, cancel := context.WithTimeout(ctx, 4*time.Second)
			reachable := ping(probe)
			cancel()
			if reachable || remote.received.Swap(false) {
				misses = 0
			} else {
				misses++
				if misses == 2 {
					_ = remote.Close()
					return
				}
			}
		}
	}
}

func bridge(target, source net.Conn, buffered io.Reader) {
	done := make(chan struct{}, 1)
	go func() {
		_, _ = io.Copy(target, buffered)
		_ = target.Close()
		done <- struct{}{}
	}()
	_, _ = io.Copy(source, target)
	_ = source.Close()
	<-done
}

func sendPass(connection net.Conn, pass string) error {
	connection.SetWriteDeadline(time.Now().Add(proxyHandshakeTimeout))
	_, err := io.WriteString(connection, pass+"\n")
	connection.SetWriteDeadline(time.Time{})
	return err
}

func readPass(connection net.Conn) (*bufio.Reader, string) {
	connection.SetReadDeadline(time.Now().Add(proxyHandshakeTimeout))
	defer connection.SetReadDeadline(time.Time{})
	reader := bufio.NewReaderSize(connection, 128)
	line, err := reader.ReadSlice('\n')
	if err != nil || !validToken(string(line[:len(line)-1])) {
		return reader, ""
	}
	return reader, string(line[:len(line)-1])
}

func randomToken() string {
	var data [32]byte
	rand.Read(data[:])
	return base64.RawURLEncoding.EncodeToString(data[:])
}

func validToken(token string) bool {
	if len(token) != 43 {
		return false
	}
	data, err := base64.RawURLEncoding.Strict().DecodeString(token)
	return err == nil && len(data) == 32
}
