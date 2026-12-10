//go:build linux

package node

import (
	"context"
	"encoding/pem"
	"errors"
	"net/http/httptest"
	"os"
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
	ca := filepath.Join(t.TempDir(), "broker-test-ca.pem")
	if err := os.WriteFile(ca, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: service.Certificate().Raw}), 0600); err != nil {
		t.Fatal(err)
	}
	t.Setenv("SSL_CERT_FILE", ca)
	client, err := enrollment.NewClient(service.URL)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
	defer cancel()
	invitation, err := client.Invite(ctx, admin)
	if err != nil {
		t.Fatal(err)
	}
	setupCode, err := invitation.SetupCode(service.URL)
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
}
