package main

import (
	"bufio"
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"os"
	"time"

	"github.com/wrestle-R/Pingly/tailnet/node"
)

type request struct {
	Action   string            `json:"action"`
	Code     string            `json:"code"`
	Identity *node.LanIdentity `json:"identity"`
}

type response struct {
	Status node.Status `json:"status"`
	Invite string      `json:"invite,omitempty"`
	Error  string      `json:"error,omitempty"`
}

func main() {
	dir := flag.String("state", "", "private node data directory")
	name := flag.String("name", "", "override the default Tailscale device name")
	flag.Parse()
	if *name == "" {
		host, _ := os.Hostname()
		sum := sha256.Sum256([]byte(host + "\x00" + *dir))
		*name = fmt.Sprintf("pingly-desktop-%x", sum[:6])
	}
	if err := run(*dir, *name); err != nil {
		fmt.Fprintln(os.Stderr, "Pingly Tailscale helper failed")
		os.Exit(1)
	}
}

func run(dir, name string) error {
	instance, err := node.Open(dir, name)
	if err != nil {
		return err
	}
	defer instance.Close()
	input := bufio.NewScanner(os.Stdin)
	input.Buffer(make([]byte, 1024), 8192)
	output := json.NewEncoder(os.Stdout)
	for input.Scan() {
		var req request
		if json.Unmarshal(input.Bytes(), &req) != nil {
			return errors.New("invalid request")
		}
		ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
		reply := handle(ctx, instance, req)
		cancel()
		if err := output.Encode(reply); err != nil {
			return err
		}
	}
	return input.Err()
}

func handle(ctx context.Context, instance *node.Node, req request) response {
	var reply response
	var err error
	switch req.Action {
	case "status":
	case "resume":
		var status node.Status
		status, err = instance.Status(ctx)
		if err == nil && status.Enabled {
			_, err = instance.Connect(ctx, "")
		} else {
			req.Identity = nil
		}
	case "connect":
		_, err = instance.Connect(ctx, req.Code)
	case "pause":
		err = instance.Pause()
	case "clear_route":
		err = instance.SetTrustedPort(0)
	case "invite":
		if req.Identity == nil {
			err = errors.New("the local pairing service is unavailable")
		} else {
			reply.Invite, err = instance.CreatePairingInvite(ctx, *req.Identity)
		}
	default:
		err = errors.New("unsupported Tailscale action")
	}
	if err == nil && req.Identity != nil && (req.Action == "connect" || req.Action == "resume") {
		err = instance.SetTrustedPort(req.Identity.TrustedPort)
	}
	statusCtx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	var statusErr error
	reply.Status, statusErr = instance.Status(statusCtx)
	if err == nil {
		err = statusErr
	}
	if err != nil {
		reply.Error = err.Error()
	}
	return reply
}
