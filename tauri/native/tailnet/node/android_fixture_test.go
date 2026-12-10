package node

import (
	"context"
	"encoding/json"
	"net"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/wrestle-R/Pingly/tailnet/enrollment"
	"tailscale.com/tstest/integration"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/logger"
)

func TestAndroidEnrollmentFixture(t *testing.T) {
	dir := os.Getenv("PINGLY_ANDROID_FIXTURE_DIR")
	if dir == "" {
		t.Skip("only run with the Android emulator test")
	}
	derpMap := integration.RunDERPAndSTUN(t, logger.Discard, "127.0.0.1")
	// ADB forwards TCP into the host. The test uses the relay instead of UDP.
	relay := derpMap.Regions[1].Nodes[0]
	relay.STUNPort = -1
	control := &testcontrol.Server{DERPMap: derpMap}
	control.HTTPTestServer = httptest.NewUnstartedServer(control)
	control.HTTPTestServer.Listener.Close()
	listener, err := net.Listen("tcp4", "127.0.0.1:39444")
	if err != nil {
		t.Fatal(err)
	}
	control.HTTPTestServer.Listener = listener
	control.HTTPTestServer.Start()
	defer control.HTTPTestServer.Close()

	admin := enrollment.NewAdminToken()
	issuer := new(fixtureIssuer)
	broker, err := enrollment.OpenBroker(filepath.Join(dir, "broker.db"), admin, issuer)
	if err != nil {
		t.Fatal(err)
	}
	defer broker.Close()
	service := httptest.NewTLSServer(broker.Handler())
	defer service.Close()
	client, err := enrollment.NewClient(service.URL, service.Certificate().Raw)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	invitation, err := client.Invite(ctx, admin)
	if err != nil {
		t.Fatal(err)
	}
	code, err := invitation.SetupCode(service.URL, service.Certificate().Raw)
	if err != nil {
		t.Fatal(err)
	}
	config, err := json.Marshal(struct {
		Ports []int  `json:"ports"`
		Code  string `json:"code"`
	}{[]int{39444, relay.DERPPort, service.Listener.Addr().(*net.TCPAddr).Port}, code})
	if err != nil {
		t.Fatal(err)
	}
	ready := filepath.Join(dir, "ready.json")
	if err := os.WriteFile(ready+".tmp", config, 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(ready+".tmp", ready); err != nil {
		t.Fatal(err)
	}
	// The runner writes one byte after the UI verifies enrollment and restart.
	var finished [1]byte
	if _, err := os.Stdin.Read(finished[:]); err != nil || finished[0] != '1' {
		t.Fatal("the Android enrollment checks did not complete")
	}
	if issuer.issued.Load() != 1 {
		t.Fatalf("expected exactly one key issuance, got %d", issuer.issued.Load())
	}
}
