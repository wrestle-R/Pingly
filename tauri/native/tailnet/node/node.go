// Package node manages the Pingly-owned Tailscale instance and enrollment state.
package node

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"regexp"
	"sync"
	"sync/atomic"
	"time"

	"github.com/wrestle-R/Pingly/tailnet/enrollment"
	bolt "go.etcd.io/bbolt"
	"tailscale.com/ipn"
	"tailscale.com/tsnet"
)

var (
	stateBucket = []byte("tailnet")
	stateKey    = []byte("enrollment")
	hostname    = regexp.MustCompile(`^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$`)
	controlURL  = ipn.DefaultControlURL
)

type connectError struct{ cause error }

func (e connectError) Error() string { return "the embedded Tailscale node could not connect" }
func (e connectError) Unwrap() error { return e.cause }

type Node struct {
	mu          sync.Mutex
	db          *bolt.DB
	dir         string
	name        string
	server      *tsnet.Server
	forward     *forwarder
	trusted     net.Listener
	trustedPort atomic.Int32
	address     netip.Addr
	control     string
}

type state struct {
	Origin      string `json:"origin"`
	Root        []byte `json:"root,omitempty"`
	Invite      string `json:"invite,omitempty"`
	Claim       string `json:"claim,omitempty"`
	AuthKey     string `json:"auth_key,omitempty"`
	DeviceToken string `json:"device_token,omitempty"`
	CanInvite   bool   `json:"can_invite,omitempty"`
	Enabled     bool   `json:"enabled,omitempty"`
}

type Status struct {
	Configured bool `json:"configured"`
	Connected  bool `json:"connected"`
	CanInvite  bool `json:"can_invite"`
	Enabled    bool `json:"enabled"`
}

func Open(dir, name string) (*Node, error) {
	if !filepath.IsAbs(dir) || !hostname.MatchString(name) {
		return nil, errors.New("invalid Pingly node directory or name")
	}
	if err := os.MkdirAll(filepath.Join(dir, "node"), 0700); err != nil {
		return nil, err
	}
	db, err := bolt.Open(filepath.Join(dir, "enrollment.db"), 0600, &bolt.Options{Timeout: time.Second})
	if err != nil {
		return nil, errors.New("could not open private enrollment state")
	}
	if err := db.Update(func(tx *bolt.Tx) error {
		_, err := tx.CreateBucketIfNotExists(stateBucket)
		return err
	}); err != nil {
		db.Close()
		return nil, err
	}
	return &Node{db: db, dir: dir, name: name, control: controlURL}, nil
}

func (n *Node) Configured() (bool, error) {
	status, err := n.Status(context.Background())
	return status.Configured, err
}

func (n *Node) NetworkChanged() {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.server != nil {
		if monitor, ok := n.server.Sys().NetMon.GetOK(); ok {
			monitor.InjectEvent()
		}
	}
}

func (n *Node) Status(ctx context.Context) (Status, error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.db == nil {
		return Status{}, errors.New("Pingly node is closed")
	}
	current, err := n.readState()
	if err != nil {
		return Status{}, err
	}
	status := Status{Configured: current.Origin != "", Enabled: current.Enabled}
	if n.server != nil {
		if client, err := n.server.LocalClient(); err == nil {
			if backend, err := client.StatusWithoutPeers(ctx); err == nil {
				status.Connected = backend.BackendState == ipn.Running.String() && len(backend.TailscaleIPs) != 0
			}
		}
	}
	status.CanInvite = status.Connected && current.CanInvite
	return status, nil
}

// Connect redeems a setup code or resumes a previously configured node. It
// persists the retry proof before contacting the broker, and confirms the
// enrollment only after the embedded node is running.
func (n *Node) Connect(ctx context.Context, setupCode string) (netip.Addr, error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.db == nil {
		return netip.Addr{}, errors.New("Pingly node is closed")
	}
	if n.server != nil {
		if setupCode != "" {
			return netip.Addr{}, errors.New("Pingly is already connected")
		}
		return n.address, nil
	}
	current, err := n.readState()
	if err != nil {
		return netip.Addr{}, err
	}
	if setupCode != "" {
		setup, err := enrollment.ParseSetupCode(setupCode)
		if err != nil {
			return netip.Addr{}, err
		}
		if current.DeviceToken != "" && current.Invite == "" {
			return netip.Addr{}, errors.New("Pingly already has an enrolled tailnet")
		}
		if current.Origin != setup.Origin || current.Invite != setup.Invite {
			if current.DeviceToken != "" {
				return netip.Addr{}, errors.New("finish or remove the current enrollment first")
			}
			current = state{Origin: setup.Origin, Root: setup.Root, Invite: setup.Invite, Claim: enrollment.NewClaim()}
			if err := n.writeState(current); err != nil {
				return netip.Addr{}, err
			}
		}
	}
	if current.Origin == "" {
		return netip.Addr{}, errors.New("a Pingly setup code is required")
	}
	client, err := enrollment.NewClient(current.Origin, current.Root)
	if err != nil {
		return netip.Addr{}, err
	}
	if current.DeviceToken == "" {
		grant, err := client.Redeem(ctx, current.Invite, current.Claim)
		if err != nil {
			return netip.Addr{}, err
		}
		current.AuthKey, current.DeviceToken = grant.AuthKey, grant.DeviceToken
		current.CanInvite = grant.CanInvite
		if err := n.writeState(current); err != nil {
			return netip.Addr{}, err
		}
	}
	server := &tsnet.Server{
		Dir: filepath.Join(n.dir, "node"), Hostname: n.name, AuthKey: current.AuthKey,
		ControlURL: n.control, UserLogf: func(string, ...any) {},
	}
	defer func() {
		if n.server != server {
			_ = server.Close()
		}
	}()
	if _, err := server.Up(ctx); err != nil {
		return netip.Addr{}, connectError{cause: err}
	}
	ip4, ip6 := server.TailscaleIPs()
	address := ip4
	if !address.IsValid() {
		address = ip6
	}
	if !address.IsValid() {
		return netip.Addr{}, errors.New("Tailscale did not assign an address")
	}
	if current.Invite != "" {
		current.AuthKey = ""
		if err := n.writeState(current); err != nil {
			return netip.Addr{}, err
		}
		if err := client.Confirm(ctx, current.DeviceToken, current.Invite, current.Claim); err != nil {
			return netip.Addr{}, err
		}
		current.Invite, current.Claim = "", ""
	}
	current.Enabled = true
	if err := n.writeState(current); err != nil {
		return netip.Addr{}, err
	}
	n.server, n.address = server, address
	return address, nil
}

func (n *Node) Pause() error {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.db == nil {
		return errors.New("Pingly node is closed")
	}
	current, err := n.readState()
	if err != nil {
		return err
	}
	current.Enabled = false
	if err := n.writeState(current); err != nil {
		return err
	}
	if n.server != nil {
		if n.forward != nil {
			_ = n.forward.listener.Close()
			n.forward = nil
		}
		n.stopTrustedListener()
		err = n.server.Close()
		n.server = nil
		n.address = netip.Addr{}
	}
	return err
}

func (n *Node) Invite(ctx context.Context) (string, error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.server == nil {
		return "", errors.New("connect Pingly before inviting a device")
	}
	current, err := n.readState()
	if err != nil {
		return "", err
	}
	client, err := enrollment.NewClient(current.Origin, current.Root)
	if err != nil {
		return "", err
	}
	invitation, err := client.Invite(ctx, current.DeviceToken)
	if err != nil {
		return "", err
	}
	return invitation.SetupCode(current.Origin, current.Root)
}

func (n *Node) Close() error {
	n.mu.Lock()
	defer n.mu.Unlock()
	var err error
	if n.server != nil {
		if n.forward != nil {
			_ = n.forward.listener.Close()
			n.forward = nil
		}
		n.stopTrustedListener()
		err = n.server.Close()
		n.server = nil
		n.address = netip.Addr{}
	}
	if n.db != nil {
		err = errors.Join(err, n.db.Close())
		n.db = nil
	}
	return err
}

func (n *Node) readState() (state, error) {
	var current state
	err := n.db.View(func(tx *bolt.Tx) error {
		data := tx.Bucket(stateBucket).Get(stateKey)
		if data == nil {
			return nil
		}
		return json.Unmarshal(data, &current)
	})
	if err != nil {
		return state{}, errors.New("could not read private enrollment state")
	}
	return current, nil
}

func (n *Node) writeState(current state) error {
	data, err := json.Marshal(current)
	if err != nil {
		return errors.New("could not encode enrollment state")
	}
	if err := n.db.Update(func(tx *bolt.Tx) error {
		return tx.Bucket(stateBucket).Put(stateKey, data)
	}); err != nil {
		return errors.New("could not save private enrollment state")
	}
	return nil
}
