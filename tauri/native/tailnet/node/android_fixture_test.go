package node

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"math/big"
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
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	root := &x509.Certificate{
		SerialNumber: big.NewInt(1), NotBefore: now.Add(-time.Hour), NotAfter: now.Add(time.Hour),
		BasicConstraintsValid: true, IsCA: true, IPAddresses: []net.IP{net.IPv4(127, 0, 0, 1)},
		KeyUsage: x509.KeyUsageDigitalSignature | x509.KeyUsageCertSign,
	}
	certificate, err := x509.CreateCertificate(rand.Reader, root, root, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	service := httptest.NewUnstartedServer(broker.Handler())
	service.TLS = &tls.Config{Certificates: []tls.Certificate{{Certificate: [][]byte{certificate}, PrivateKey: key}}}
	service.StartTLS()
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
	expectedKeys := int32(1)
	if identityPath := os.Getenv("PINGLY_ANDROID_FIXTURE_PEER"); identityPath != "" {
		identityData, err := os.ReadFile(identityPath)
		if err != nil {
			t.Fatal(err)
		}
		var identity LanIdentity
		if err := json.Unmarshal(identityData, &identity); err != nil {
			t.Fatal(err)
		}
		desktop, err := Open(filepath.Join(dir, "desktop"), "pingly-android-test-desktop")
		if err != nil {
			t.Fatal(err)
		}
		defer desktop.Close()
		desktop.control = control.HTTPTestServer.URL
		if _, err := desktop.Connect(ctx, code); err != nil {
			t.Fatalf("could not enroll the test desktop: %v", err)
		}
		if err := desktop.SetTrustedPort(identity.TrustedPort); err != nil {
			t.Fatal(err)
		}
		code, err = desktop.CreatePairingInvite(ctx, identity)
		if err != nil {
			t.Fatal(err)
		}
		expectedKeys++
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
		t.Fatalf("Android enrollment checks stopped after %d key issuances", issuer.issued.Load())
	}
	if issuer.issued.Load() != expectedKeys {
		t.Fatalf("expected %d key issuances, got %d", expectedKeys, issuer.issued.Load())
	}
}
