package node

import (
	"context"
	"errors"
	"io"
	"net"
	"testing"
	"time"
)

func TestIdleTunnelClosesAfterPeerStopsAnswering(t *testing.T) {
	local, remote := net.Pipe()
	defer local.Close()
	defer remote.Close()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	observed := &observedConnection{Conn: remote}
	ticks := make(chan time.Time)
	replies := make(chan bool)
	go monitorIdleConnection(ctx, observed, ticks, func(ctx context.Context) bool {
		select {
		case ok := <-replies:
			return ok
		case <-ctx.Done():
			return false
		}
	})

	probe := func(reachable bool) {
		t.Helper()
		select {
		case ticks <- time.Now():
		case <-time.After(time.Second):
			t.Fatal("the monitor stopped before the peer failed twice")
		}
		select {
		case replies <- reachable:
		case <-time.After(time.Second):
			t.Fatal("the idle tunnel did not check its remote peer")
		}
	}
	probe(false)
	probe(true) // A restored route clears the first failure.
	probe(false)
	probe(false)

	_ = local.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := local.Read(make([]byte, 1)); !errors.Is(err, io.EOF) {
		t.Fatalf("the local tunnel stayed open after its peer disappeared: %v", err)
	}
}
