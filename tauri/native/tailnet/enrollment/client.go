package enrollment

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"time"
)

type Client struct {
	origin string
	http   *http.Client
}

func NewClient(origin string, root []byte) (*Client, error) {
	parsed, err := enrollmentOrigin(origin)
	if err != nil {
		return nil, err
	}
	client := &http.Client{
		Timeout: 15 * time.Second,
		CheckRedirect: func(_ *http.Request, _ []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	if len(root) != 0 {
		cert, err := x509.ParseCertificate(root)
		if err != nil {
			return nil, errors.New("invalid enrollment trust root")
		}
		roots := x509.NewCertPool()
		roots.AddCert(cert)
		client.Transport = &http.Transport{
			TLSClientConfig:     &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12},
			TLSHandshakeTimeout: 5 * time.Second,
			DisableKeepAlives:   true,
		}
	}
	return &Client{origin: parsed.String(), http: client}, nil
}

// NewClaim creates the device's retry proof. Persist it before redeeming an
// invite, so an interrupted response can be fetched by the same device.
func NewClaim() string { return secret() }

func (c *Client) Invite(ctx context.Context, token string) (Invitation, error) {
	var invitation Invitation
	err := c.request(ctx, http.MethodPost, InvitesPath, token, nil, http.StatusCreated, &invitation)
	if err == nil && (!validSecret(invitation.Code) || invitation.ExpiresAt.IsZero()) {
		err = errors.New("invalid invite response")
	}
	return invitation, err
}

func (c *Client) Cancel(ctx context.Context, token, invite string) error {
	return c.request(ctx, http.MethodDelete, InvitesPath, token, map[string]string{"code": invite}, http.StatusNoContent, nil)
}

func (c *Client) Redeem(ctx context.Context, invite, claim string) (Redemption, error) {
	var grant Redemption
	err := c.request(ctx, http.MethodPost, RedeemPath, invite, map[string]string{"claim": claim}, http.StatusOK, &grant)
	if err == nil && (!validAuthKey(grant.AuthKey) || !validSecret(grant.DeviceToken)) {
		err = errors.New("invalid enrollment response")
	}
	return grant, err
}

func (c *Client) Confirm(ctx context.Context, token, invite, claim string) error {
	return c.request(ctx, http.MethodPost, ConfirmPath, token, map[string]string{"code": invite, "claim": claim}, http.StatusNoContent, nil)
}

func (c *Client) Revoke(ctx context.Context, token string) error {
	return c.request(ctx, http.MethodPost, RevokePath, token, nil, http.StatusNoContent, nil)
}

type HTTPError struct{ Status int }

func (e HTTPError) Error() string { return fmt.Sprintf("enrollment request failed (%d)", e.Status) }

func (c *Client) request(ctx context.Context, method, path, token string, body any, expected int, result any) error {
	if !validSecret(token) {
		return errors.New("invalid enrollment credential")
	}
	var payload io.Reader
	if body != nil {
		data, err := json.Marshal(body)
		if err != nil {
			return err
		}
		payload = bytes.NewReader(data)
	}
	request, err := http.NewRequestWithContext(ctx, method, c.origin+path, payload)
	if err != nil {
		return errors.New("invalid enrollment request")
	}
	request.Header.Set("Authorization", "Bearer "+token)
	request.Header.Set("Content-Type", "application/json")
	response, err := c.http.Do(request)
	if err != nil {
		return errors.New("could not reach enrollment service")
	}
	defer response.Body.Close()
	if response.StatusCode != expected {
		return HTTPError{Status: response.StatusCode}
	}
	if result != nil && decodeBody(response.Body, result) != nil {
		return errors.New("invalid enrollment response")
	}
	return nil
}
