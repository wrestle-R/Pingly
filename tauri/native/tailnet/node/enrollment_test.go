package node

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http/httptest"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"github.com/wrestle-R/Pingly/tailnet/enrollment"
	"tailscale.com/net/netns"
	"tailscale.com/tstest/integration"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/logger"
)

type fixtureIssuer struct{ issued atomic.Int32 }

const fixtureAuthKey = "tskey-auth-local-control-fixture"

func (i *fixtureIssuer) IssueKey(context.Context, time.Duration) (string, error) {
	i.issued.Add(1)
	return fixtureAuthKey, nil
}

func TestInviteEnrollsAndRestartsAnEmbeddedNode(t *testing.T) {
	// Keep the control server, HTTPS broker and node state entirely local.
	netns.SetEnabled(false)
	t.Cleanup(func() { netns.SetEnabled(true) })
	control := &testcontrol.Server{
		DERPMap: integration.RunDERPAndSTUN(t, logger.Discard, "127.0.0.1"),
		Logf:    t.Logf,
	}
	control.HTTPTestServer = httptest.NewUnstartedServer(control)
	control.HTTPTestServer.Start()
	t.Cleanup(control.HTTPTestServer.Close)
	admin := enrollment.NewAdminToken()
	issuer := new(fixtureIssuer)
	broker, err := enrollment.OpenBroker(filepath.Join(t.TempDir(), "broker.db"), admin, issuer)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { broker.Close() })
	service := httptest.NewTLSServer(broker.Handler())
	t.Cleanup(service.Close)
	root := service.Certificate().Raw
	client, err := enrollment.NewClient(service.URL, root)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
	defer cancel()
	invitation, err := client.Invite(ctx, admin)
	if err != nil {
		t.Fatal(err)
	}
	setupCode, err := invitation.SetupCode(service.URL, root)
	if err != nil {
		t.Fatal(err)
	}
	stateDir := t.TempDir()
	owner, err := Open(stateDir, "pingly-enrollment-fixture")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { owner.Close() })
	owner.control = control.HTTPTestServer.URL
	initial, err := owner.Connect(ctx, setupCode)
	if err != nil || !initial.IsValid() {
		t.Fatalf("could not enroll embedded Tailscale node: %v (%v)", err, errors.Unwrap(err))
	}
	if _, err := owner.Invite(ctx); err != nil {
		t.Fatalf("enrolled owner could not create an invite: %v", err)
	}
	if err := owner.Close(); err != nil {
		t.Fatal(err)
	}
	restarted, err := Open(stateDir, "pingly-enrollment-fixture")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { restarted.Close() })
	restarted.control = control.HTTPTestServer.URL
	address, err := restarted.Connect(ctx, "")
	if err != nil || address != initial || issuer.issued.Load() != 1 {
		t.Fatalf("restart did not recover the enrolled node without minting a key: %v (%v)", err, errors.Unwrap(err))
	}
	verifyPairingTunnel(t, ctx, restarted, control.HTTPTestServer.URL)
}

func verifyPairingTunnel(t *testing.T, ctx context.Context, owner *Node, control string) {
	t.Helper()
	var local *net.TCPListener
	for port := 1816; port <= 1864; port++ {
		if listener, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: port}); err == nil {
			local = listener
			break
		}
	}
	if local == nil {
		t.Fatal("no free port for local pairing fixture")
	}
	t.Cleanup(func() { local.Close() })
	if err := local.SetDeadline(time.Now().Add(10 * time.Second)); err != nil {
		t.Fatal(err)
	}
	code, err := owner.CreatePairingInvite(ctx, LanIdentity{
		DeviceID: "desktop-fixture", Protocol: 8, Fingerprint: fmt.Sprintf("%064x", 1),
		Port: local.Addr().(*net.TCPAddr).Port,
	})
	if err != nil {
		t.Fatal(err)
	}
	invite, err := DecodeRemotePairing(code)
	if err != nil {
		t.Fatal(err)
	}
	recipient, err := Open(t.TempDir(), "pingly-pairing-fixture")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { recipient.Close() })
	recipient.control = control
	if _, err := recipient.Connect(ctx, invite.SetupCode); err != nil {
		t.Fatal(err)
	}
	endpoint, err := recipient.OpenPairingSocket(ctx, invite)
	if err != nil {
		t.Fatal(err)
	}
	verifyTunnelBytes(t, local, endpoint)

	if err := owner.SetTrustedPort(local.Addr().(*net.TCPAddr).Port); err != nil {
		t.Fatal(err)
	}
	endpoint, err = recipient.OpenReconnectSocket(ctx, invite.Address.String())
	if err != nil {
		t.Fatal(err)
	}
	verifyTunnelBytes(t, local, endpoint)
}

func verifyTunnelBytes(t *testing.T, local *net.TCPListener, endpoint DialEndpoint) {
	t.Helper()
	if err := local.SetDeadline(time.Now().Add(10 * time.Second)); err != nil {
		t.Fatal(err)
	}
	reply := make(chan error, 1)
	go func() {
		connection, err := local.AcceptTCP()
		if err != nil {
			reply <- err
			return
		}
		defer connection.Close()
		connection.SetDeadline(time.Now().Add(5 * time.Second))
		body := make([]byte, len("pairing fixture"))
		if _, err := io.ReadFull(connection, body); err != nil {
			reply <- err
			return
		}
		if string(body) != "pairing fixture" {
			reply <- errors.New("the tunnel changed the application bytes")
			return
		}
		_, err = io.WriteString(connection, "response fixture")
		reply <- err
	}()
	connection, err := net.DialTimeout("tcp4", fmt.Sprintf("127.0.0.1:%d", endpoint.Port), 5*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer connection.Close()
	connection.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := io.WriteString(connection, endpoint.Pass+"\npairing fixture"); err != nil {
		t.Fatal(err)
	}
	answer := make([]byte, len("response fixture"))
	if _, err := io.ReadFull(connection, answer); err != nil || string(answer) != "response fixture" {
		t.Fatalf("the paired tunnel did not return the expected bytes: %v", err)
	}
	if err := <-reply; err != nil {
		t.Fatal(err)
	}
}
