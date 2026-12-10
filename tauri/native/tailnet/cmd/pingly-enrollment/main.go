package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"encoding/pem"
	"errors"
	"flag"
	"fmt"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"time"

	"github.com/wrestle-R/Pingly/tailnet/enrollment"
)

func main() {
	if err := run(os.Args[1:]); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func run(args []string) error {
	if len(args) == 0 {
		return errors.New("usage: pingly-enrollment generate-admin-token | serve | bootstrap")
	}
	switch args[0] {
	case "generate-admin-token":
		if len(args) != 1 {
			return errors.New("generate-admin-token takes no arguments")
		}
		fmt.Println(enrollment.NewAdminToken())
		return nil
	case "serve":
		return serve(args[1:])
	case "bootstrap":
		return bootstrap(args[1:])
	default:
		return errors.New("unknown enrollment command")
	}
}

func serve(args []string) error {
	flags := flag.NewFlagSet("serve", flag.ContinueOnError)
	address := flags.String("listen", "127.0.0.1:9443", "HTTPS listen address")
	stateDir := flags.String("state", "", "private enrollment service data directory")
	cert := flags.String("cert", "", "TLS certificate file")
	key := flags.String("key", "", "TLS key file")
	if err := flags.Parse(args); err != nil {
		return err
	}
	if *stateDir == "" || *cert == "" || *key == "" || flags.NArg() != 0 {
		return errors.New("serve requires -state, -cert and -key")
	}
	issuer, err := enrollment.NewTailscaleIssuer(os.Getenv("PINGLY_TAILNET_CLIENT_ID"), os.Getenv("PINGLY_TAILNET_CLIENT_SECRET"), os.Getenv("PINGLY_TAILNET_DEVICE_TAG"))
	if err != nil {
		return err
	}
	if err := os.MkdirAll(*stateDir, 0700); err != nil {
		return err
	}
	broker, err := enrollment.OpenBroker(filepath.Join(*stateDir, "broker.db"), os.Getenv("PINGLY_ENROLLMENT_ADMIN_TOKEN"), issuer)
	if err != nil {
		return err
	}
	defer broker.Close()
	server := &http.Server{
		Addr: *address, Handler: broker.Handler(), TLSConfig: &tls.Config{MinVersion: tls.VersionTLS12},
		ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 8 * time.Second, WriteTimeout: 20 * time.Second,
		IdleTimeout: 30 * time.Second, MaxHeaderBytes: 8192,
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()
	result := make(chan error, 1)
	go func() { result <- server.ListenAndServeTLS(*cert, *key) }()
	select {
	case err := <-result:
		return err
	case <-ctx.Done():
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer cancel()
		return server.Shutdown(ctx)
	}
}

func bootstrap(args []string) error {
	flags := flag.NewFlagSet("bootstrap", flag.ContinueOnError)
	origin := flags.String("origin", "", "HTTPS enrollment service origin")
	ca := flags.String("ca", "", "optional private CA certificate in PEM format")
	if err := flags.Parse(args); err != nil {
		return err
	}
	if flags.NArg() != 0 {
		return errors.New("bootstrap takes only the -origin and optional -ca options")
	}
	var root []byte
	if *ca != "" {
		data, err := os.ReadFile(*ca)
		if err != nil {
			return err
		}
		block, _ := pem.Decode(data)
		if block == nil || block.Type != "CERTIFICATE" {
			return errors.New("invalid enrollment CA certificate")
		}
		root = block.Bytes
	}
	client, err := enrollment.NewClient(*origin, root)
	if err != nil {
		return err
	}
	// Receive an injected secret via stdin so it stays out of command history.
	token, err := bufio.NewReaderSize(os.Stdin, 128).ReadString('\n')
	if err != nil && len(token) == 0 {
		return errors.New("provide the enrollment administrator token on stdin")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	invitation, err := client.Invite(ctx, strings.TrimSpace(token))
	if err != nil {
		return err
	}
	code, err := invitation.SetupCode(*origin, root)
	if err != nil {
		return err
	}
	fmt.Println(code)
	return nil
}
