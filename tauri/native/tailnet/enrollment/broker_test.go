package enrollment

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"
)

type issuerFunc func(context.Context, time.Duration) (string, error)

func (f issuerFunc) IssueKey(ctx context.Context, lifetime time.Duration) (string, error) {
	return f(ctx, lifetime)
}

func testBroker(t *testing.T, file, admin string, issuer KeyIssuer) (*Broker, *Client) {
	t.Helper()
	broker, err := OpenBroker(file, admin, issuer)
	if err != nil {
		t.Fatal(err)
	}
	server := httptest.NewTLSServer(broker.Handler())
	t.Cleanup(func() {
		server.Close()
		broker.Close()
	})
	client, err := NewClient(server.URL, server.Certificate().Raw)
	if err != nil {
		t.Fatal(err)
	}
	return broker, client
}

func newInvite(t *testing.T, client *Client, token string) Invitation {
	t.Helper()
	invite, err := client.Invite(t.Context(), token)
	if err != nil {
		t.Fatal(err)
	}
	return invite
}

func expectStatus(t *testing.T, err error, status int) {
	t.Helper()
	var httpError HTTPError
	if !errors.As(err, &httpError) || httpError.Status != status {
		t.Fatalf("expected HTTP %d, got %v", status, err)
	}
}

func TestInvitesEnrollOnceAndOnlyTheOwnerCanInvite(t *testing.T) {
	var issued atomic.Int32
	admin := NewAdminToken()
	_, client := testBroker(t, filepath.Join(t.TempDir(), "state.db"), admin, issuerFunc(func(_ context.Context, lifetime time.Duration) (string, error) {
		if lifetime <= 0 || lifetime > inviteLifetime {
			return "", errors.New("incorrect lifetime")
		}
		issued.Add(1)
		return "tskey-auth-test-only", nil
	}))
	ctx := t.Context()
	_, err := client.Invite(ctx, NewAdminToken())
	expectStatus(t, err, http.StatusForbidden)
	first := newInvite(t, client, admin)
	code, err := first.SetupCode(client.origin, nil)
	if err != nil {
		t.Fatal(err)
	}
	setup, err := ParseSetupCode(code)
	if err != nil || setup.Origin != client.origin || setup.Invite != first.Code {
		t.Fatal("setup code did not preserve broker origin and invite")
	}
	invite := setup.Invite
	claim := NewClaim()
	grant, err := client.Redeem(ctx, invite, claim)
	if err != nil {
		t.Fatal(err)
	}
	_, err = client.Invite(ctx, grant.DeviceToken)
	expectStatus(t, err, http.StatusForbidden)
	again, err := client.Redeem(ctx, invite, claim)
	if err != nil || grant != again || issued.Load() != 1 {
		t.Fatalf("a lost response reissued the key or lost the grant: %v", err)
	}
	_, err = client.Redeem(ctx, invite, NewClaim())
	expectStatus(t, err, http.StatusConflict)
	if err := client.Confirm(ctx, grant.DeviceToken, invite, claim); err != nil {
		t.Fatal(err)
	}
	if err := client.Confirm(ctx, grant.DeviceToken, invite, claim); err != nil {
		t.Fatal(err)
	}
	_, err = client.Redeem(ctx, invite, claim)
	expectStatus(t, err, http.StatusConflict)
	second := newInvite(t, client, grant.DeviceToken)
	childClaim := NewClaim()
	child, err := client.Redeem(ctx, second.Code, childClaim)
	if err != nil {
		t.Fatal(err)
	}
	if err := client.Confirm(ctx, child.DeviceToken, second.Code, childClaim); err != nil {
		t.Fatal(err)
	}
	_, err = client.Invite(ctx, child.DeviceToken)
	expectStatus(t, err, http.StatusForbidden)
	third := newInvite(t, client, grant.DeviceToken)
	if err := client.Revoke(ctx, grant.DeviceToken); err != nil {
		t.Fatal(err)
	}
	_, err = client.Redeem(ctx, third.Code, NewClaim())
	expectStatus(t, err, http.StatusGone)
	expectStatus(t, client.Confirm(ctx, grant.DeviceToken, invite, claim), http.StatusForbidden)
}

func TestBrokerHandlesConcurrentRedemptionAndExpiry(t *testing.T) {
	started := make(chan struct{})
	release := make(chan struct{})
	var issued atomic.Int32
	admin := NewAdminToken()
	broker, client := testBroker(t, filepath.Join(t.TempDir(), "state.db"), admin, issuerFunc(func(ctx context.Context, _ time.Duration) (string, error) {
		issued.Add(1)
		close(started)
		select {
		case <-release:
			return "tskey-auth-test-only", nil
		case <-ctx.Done():
			return "", ctx.Err()
		}
	}))
	var elapsed atomic.Int64
	now := time.Now()
	broker.now = func() time.Time { return now.Add(time.Duration(elapsed.Load())) }
	ctx := t.Context()
	invite := newInvite(t, client, admin)
	claim := NewClaim()
	result := make(chan error, 1)
	go func() {
		_, err := client.Redeem(ctx, invite.Code, claim)
		result <- err
	}()
	select {
	case <-started:
	case err := <-result:
		t.Fatalf("first grant did not issue a key: %v", err)
	case <-time.After(5 * time.Second):
		t.Fatal("first grant did not start")
	}
	_, err := client.Redeem(ctx, invite.Code, claim)
	close(release)
	expectStatus(t, err, http.StatusConflict)
	if err := <-result; err != nil || issued.Load() != 1 {
		t.Fatalf("concurrent claim issued a second key: %v", err)
	}
	elapsed.Store(int64(inviteLifetime + time.Second))
	_, err = client.Redeem(ctx, invite.Code, claim)
	expectStatus(t, err, http.StatusGone)
	unused := newInvite(t, client, admin)
	if err := client.Cancel(ctx, admin, unused.Code); err != nil {
		t.Fatal(err)
	}
	_, err = client.Redeem(ctx, unused.Code, NewClaim())
	expectStatus(t, err, http.StatusGone)
}
