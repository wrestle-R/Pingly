// Package mobile provides the gomobile interface used by Android.
package mobile

import (
	"context"
	"time"

	"github.com/wrestle-R/Pingly/tailnet/node"
)

type Node struct{ node *node.Node }

func Open(dir, name string) (*Node, error) {
	instance, err := node.Open(dir, name)
	if err != nil {
		return nil, err
	}
	return &Node{node: instance}, nil
}

func (n *Node) Configured() (bool, error) { return n.node.Configured() }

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

func (n *Node) Close() error { return n.node.Close() }
