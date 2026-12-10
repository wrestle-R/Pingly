// Package mobile provides the gomobile interface used by Android.
package mobile

import (
	"context"
	"time"

	"github.com/wrestle-R/Pingly/tailnet/node"
)

type Node struct{ node *node.Node }

type Pairing struct{ invite node.RemotePairing }

type Endpoint struct{ endpoint node.DialEndpoint }

func ParsePairing(code string) (*Pairing, error) {
	invite, err := node.DecodeRemotePairing(code)
	if err != nil {
		return nil, err
	}
	return &Pairing{invite: invite}, nil
}

func (p *Pairing) DeviceID() string    { return p.invite.DeviceID }
func (p *Pairing) Protocol() int       { return p.invite.Protocol }
func (p *Pairing) Fingerprint() string { return p.invite.PeerCert }
func (p *Pairing) Address() string     { return p.invite.Address.String() }
func (e *Endpoint) Port() int          { return e.endpoint.Port }
func (e *Endpoint) Pass() string       { return e.endpoint.Pass }

func Open(dir, name string) (*Node, error) {
	instance, err := node.Open(dir, name)
	if err != nil {
		return nil, err
	}
	return &Node{node: instance}, nil
}

func (n *Node) Configured() (bool, error) { return n.node.Configured() }

func (n *Node) NetworkChanged() { n.node.NetworkChanged() }

func (n *Node) Connect(setupCode string) (string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()
	address, err := n.node.Connect(ctx, setupCode)
	if err != nil {
		return "", err
	}
	return address.String(), nil
}

func (n *Node) Invite() (string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	return n.node.Invite(ctx)
}

func (n *Node) EnrollPairing(pairing *Pairing) error {
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()
	_, err := n.node.Connect(ctx, pairing.invite.SetupCode)
	return err
}

func (n *Node) DialPairing(pairing *Pairing) (*Endpoint, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()
	endpoint, err := n.node.OpenPairingSocket(ctx, pairing.invite)
	if err != nil {
		return nil, err
	}
	return &Endpoint{endpoint: endpoint}, nil
}

func (n *Node) DialReconnect(address string) (*Endpoint, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()
	endpoint, err := n.node.OpenReconnectSocket(ctx, address)
	if err != nil {
		return nil, err
	}
	return &Endpoint{endpoint: endpoint}, nil
}

func (n *Node) Close() error { return n.node.Close() }
