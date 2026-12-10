package enrollment

import (
	"bytes"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/url"
	"strings"
	"time"
)

const (
	InvitesPath = "/v1/invites"
	RedeemPath  = "/v1/enroll"
	ConfirmPath = "/v1/enroll/confirm"
	RevokePath  = "/v1/enrollment/revoke"
	maxBody     = 4096
)

type Invitation struct {
	Code      string    `json:"code"`
	ExpiresAt time.Time `json:"expires_at"`
}

type Redemption struct {
	AuthKey     string `json:"auth_key"`
	DeviceToken string `json:"device_token"`
}

func secret() string {
	var data [32]byte
	rand.Read(data[:])
	return base64.RawURLEncoding.EncodeToString(data[:])
}

func validSecret(value string) bool {
	if len(value) != base64.RawURLEncoding.EncodedLen(32) {
		return false
	}
	data, err := base64.RawURLEncoding.Strict().DecodeString(value)
	return err == nil && len(data) == 32
}

// Setup codes contain only the HTTPS enrollment origin and an expiring invite.
// They are entered or scanned in Pingly and are never sent as URL parameters.
func (i Invitation) SetupCode(origin string) (string, error) {
	parsed, err := enrollmentOrigin(origin)
	if err != nil || !validSecret(i.Code) {
		return "", errors.New("invalid enrollment invite")
	}
	return "pingly1." + base64.RawURLEncoding.EncodeToString([]byte(parsed.String())) + "." + i.Code, nil
}

func ParseSetupCode(value string) (origin string, invite string, err error) {
	if len(value) > 1024 {
		return "", "", errors.New("invalid enrollment invite")
	}
	version, encoded, ok := strings.Cut(strings.TrimSpace(value), ".")
	address, invite, complete := strings.Cut(encoded, ".")
	if !ok || !complete || version != "pingly1" || !validSecret(invite) {
		return "", "", errors.New("invalid enrollment invite")
	}
	decoded, err := base64.RawURLEncoding.Strict().DecodeString(address)
	if err != nil {
		return "", "", errors.New("invalid enrollment invite")
	}
	parsed, err := enrollmentOrigin(string(decoded))
	if err != nil {
		return "", "", err
	}
	return parsed.String(), invite, nil
}

func enrollmentOrigin(value string) (*url.URL, error) {
	parsed, err := url.Parse(value)
	if err != nil || parsed.Scheme != "https" || parsed.Hostname() == "" || parsed.User != nil ||
		parsed.RawQuery != "" || parsed.ForceQuery || parsed.Fragment != "" || (parsed.Path != "" && parsed.Path != "/") ||
		parsed.RawPath != "" || len(value) > 512 {
		return nil, errors.New("enrollment address must be an HTTPS origin")
	}
	parsed.Path = ""
	return parsed, nil
}

func decodeBody(r io.Reader, dst any) error {
	body, err := io.ReadAll(io.LimitReader(r, maxBody+1))
	if err != nil || len(body) > maxBody {
		return errors.New("invalid response size")
	}
	decoder := json.NewDecoder(bytes.NewReader(body))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(dst); err != nil {
		return err
	}
	if err := decoder.Decode(new(any)); err != io.EOF {
		return errors.New("unexpected data after JSON body")
	}
	return nil
}
