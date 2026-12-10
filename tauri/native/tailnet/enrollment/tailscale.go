package enrollment

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"regexp"
	"strings"
	"time"

	"golang.org/x/oauth2/clientcredentials"
)

var deviceTag = regexp.MustCompile(`^tag:[a-zA-Z][a-zA-Z0-9-]{0,61}$`)

type TailscaleIssuer struct {
	credentials clientcredentials.Config
	tag         string
}

func NewTailscaleIssuer(id, secret, tag string) (*TailscaleIssuer, error) {
	if id == "" || secret == "" || !deviceTag.MatchString(tag) {
		return nil, errors.New("Tailscale OAuth client ID, secret and a device tag are required")
	}
	return &TailscaleIssuer{credentials: clientcredentials.Config{
		ClientID: id, ClientSecret: secret, TokenURL: "https://api.tailscale.com/api/v2/oauth/token",
	}, tag: tag}, nil
}

func (i *TailscaleIssuer) IssueKey(ctx context.Context, lifetime time.Duration) (string, error) {
	if lifetime < time.Second {
		return "", errors.New("invite expired")
	}
	requestBody, err := json.Marshal(map[string]any{
		"expirySeconds": int(lifetime.Seconds()),
		"capabilities": map[string]any{"devices": map[string]any{"create": map[string]any{
			"reusable": false, "ephemeral": false, "preauthorized": true, "tags": []string{i.tag},
		}}},
	})
	if err != nil {
		return "", err
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, "https://api.tailscale.com/api/v2/tailnet/-/keys", bytes.NewReader(requestBody))
	if err != nil {
		return "", err
	}
	request.Header.Set("Content-Type", "application/json")
	client := i.credentials.Client(ctx)
	client.CheckRedirect = func(_ *http.Request, _ []*http.Request) error { return http.ErrUseLastResponse }
	response, err := client.Do(request)
	if err != nil {
		return "", errors.New("Tailscale auth key request failed")
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK && response.StatusCode != http.StatusCreated {
		return "", errors.New("Tailscale declined auth key request")
	}
	var parsed struct {
		Key string `json:"key"`
	}
	// Tailscale includes metadata that the broker does not need to retain.
	if json.NewDecoder(http.MaxBytesReader(nil, response.Body, maxBody)).Decode(&parsed) != nil || !validAuthKey(parsed.Key) {
		return "", errors.New("invalid Tailscale auth key response")
	}
	return parsed.Key, nil
}

func validAuthKey(value string) bool {
	return strings.HasPrefix(value, "tskey-auth-") && len(value) > len("tskey-auth-") && len(value) <= 256 &&
		!strings.ContainsAny(value, " \r\n\t\x00")
}
