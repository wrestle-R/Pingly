package enrollment

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"

	bolt "go.etcd.io/bbolt"
)

const (
	inviteLifetime = 15 * time.Minute
	maxInvites     = 256
	maxDevices     = 128
)

var (
	invites = []byte("invites")
	devices = []byte("devices")

	errDenied  = errors.New("enrollment authorization required")
	errInvalid = errors.New("invalid request")
	errExpired = errors.New("invite expired or unavailable")
	errClaimed = errors.New("invite already claimed")
	errPending = errors.New("enrollment pending or interrupted")
	errLimit   = errors.New("enrollment limit reached")
	errIssuer  = errors.New("key service unavailable")
)

// KeyIssuer registers no devices itself. It only returns a short-lived,
// single-use auth key scoped to the configured tailnet and device tag.
type KeyIssuer interface {
	IssueKey(context.Context, time.Duration) (string, error)
}

type Broker struct {
	db        *bolt.DB
	issuer    KeyIssuer
	adminHash string
	now       func() time.Time
}

type inviteRecord struct {
	ExpiresAt   time.Time `json:"expires_at"`
	IssuerHash  string    `json:"issuer_hash"`
	ClaimHash   string    `json:"claim_hash,omitempty"`
	AuthKey     string    `json:"auth_key,omitempty"`
	DeviceToken string    `json:"device_token,omitempty"`
	CanInvite   bool      `json:"can_invite,omitempty"`
	Confirmed   bool      `json:"confirmed,omitempty"`
}

type deviceRecord struct {
	CanInvite bool `json:"can_invite"`
}

func OpenBroker(file, adminToken string, issuer KeyIssuer) (*Broker, error) {
	if !validSecret(adminToken) || issuer == nil {
		return nil, errors.New("broker requires a generated administrator token and key issuer")
	}
	db, err := bolt.Open(file, 0600, &bolt.Options{Timeout: time.Second})
	if err != nil {
		return nil, err
	}
	if err := db.Update(func(tx *bolt.Tx) error {
		if _, err := tx.CreateBucketIfNotExists(invites); err != nil {
			return err
		}
		_, err := tx.CreateBucketIfNotExists(devices)
		return err
	}); err != nil {
		db.Close()
		return nil, err
	}
	return &Broker{db: db, issuer: issuer, adminHash: digest(adminToken), now: time.Now}, nil
}

func (b *Broker) Close() error { return b.db.Close() }

func NewAdminToken() string { return secret() }

func (b *Broker) Handler() http.Handler {
	routes := http.NewServeMux()
	routes.HandleFunc("POST "+InvitesPath, b.createInvite)
	routes.HandleFunc("DELETE "+InvitesPath, b.deleteInvite)
	routes.HandleFunc("POST "+RedeemPath, b.redeemInvite)
	routes.HandleFunc("POST "+ConfirmPath, b.confirmEnrollment)
	routes.HandleFunc("POST "+RevokePath, b.revokeDevice)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		routes.ServeHTTP(w, r)
	})
}

func (b *Broker) identity(r *http.Request) string {
	token, _ := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
	if !validSecret(token) {
		return ""
	}
	return digest(token)
}

func (b *Broker) isAdmin(identity string) bool {
	return subtle.ConstantTimeCompare([]byte(identity), []byte(b.adminHash)) == 1
}

func (b *Broker) createInvite(w http.ResponseWriter, r *http.Request) {
	identity := b.identity(r)
	if identity == "" {
		writeError(w, errDenied)
		return
	}
	code := secret()
	now := b.now()
	expires := now.Add(inviteLifetime)
	admin := b.isAdmin(identity)
	err := b.db.Update(func(tx *bolt.Tx) error {
		if !admin {
			var device deviceRecord
			if readRecord(tx.Bucket(devices), identity, &device) != nil || !device.CanInvite {
				return errDenied
			}
		}
		if err := removeExpired(tx.Bucket(invites), now); err != nil {
			return err
		}
		if tx.Bucket(invites).Stats().KeyN >= maxInvites || tx.Bucket(devices).Stats().KeyN >= maxDevices {
			return errLimit
		}
		return putRecord(tx.Bucket(invites), digest(code), inviteRecord{
			ExpiresAt: expires, IssuerHash: identity, CanInvite: admin,
		})
	})
	if err != nil {
		writeError(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, Invitation{Code: code, ExpiresAt: expires})
}

func (b *Broker) deleteInvite(w http.ResponseWriter, r *http.Request) {
	identity := b.identity(r)
	var request struct {
		Code string `json:"code"`
	}
	if identity == "" {
		writeError(w, errDenied)
		return
	}
	if decodeBody(r.Body, &request) != nil || !validSecret(request.Code) {
		writeError(w, errInvalid)
		return
	}
	key := digest(request.Code)
	err := b.db.Update(func(tx *bolt.Tx) error {
		bucket := tx.Bucket(invites)
		var record inviteRecord
		if err := readRecord(bucket, key, &record); err != nil {
			return err
		}
		if !b.isAdmin(identity) && (identity != record.IssuerHash || tx.Bucket(devices).Get([]byte(identity)) == nil) {
			return errDenied
		}
		if record.ClaimHash != "" {
			return errClaimed
		}
		return bucket.Delete([]byte(key))
	})
	if err != nil {
		writeError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (b *Broker) redeemInvite(w http.ResponseWriter, r *http.Request) {
	key := b.identity(r)
	var request struct {
		Claim string `json:"claim"`
	}
	if key == "" || decodeBody(r.Body, &request) != nil || !validSecret(request.Claim) {
		writeError(w, errInvalid)
		return
	}
	claim := digest(request.Claim)
	var record inviteRecord
	var pending bool
	err := b.db.Update(func(tx *bolt.Tx) error {
		bucket := tx.Bucket(invites)
		if err := b.activeInvite(tx, key, &record); err != nil {
			return err
		}
		if record.ClaimHash == "" {
			record.ClaimHash = claim
			pending = true
			return putRecord(bucket, key, record)
		}
		if record.ClaimHash != claim || record.Confirmed {
			return errClaimed
		}
		if record.AuthKey == "" {
			return errPending
		}
		return nil
	})
	if err != nil {
		writeError(w, err)
		return
	}
	if pending {
		// A request can disconnect after Tailscale issues the key. Complete
		// persistence anyway so the same device can retry without another key.
		ctx, cancel := context.WithTimeout(context.WithoutCancel(r.Context()), 12*time.Second)
		defer cancel()
		record.AuthKey, err = b.issuer.IssueKey(ctx, record.ExpiresAt.Sub(b.now()))
		if err != nil || record.AuthKey == "" {
			// Leave the claim recorded. A transport error cannot establish that
			// Tailscale failed to mint the first key.
			writeError(w, errIssuer)
			return
		}
		record.DeviceToken = secret()
		err = b.db.Update(func(tx *bolt.Tx) error {
			var current inviteRecord
			if err := b.activeInvite(tx, key, &current); err != nil {
				return err
			}
			return putRecord(tx.Bucket(invites), key, record)
		})
		if err != nil {
			writeError(w, err)
			return
		}
	}
	writeJSON(w, http.StatusOK, Redemption{AuthKey: record.AuthKey, DeviceToken: record.DeviceToken, CanInvite: record.CanInvite})
}

func (b *Broker) confirmEnrollment(w http.ResponseWriter, r *http.Request) {
	identity := b.identity(r)
	var request struct {
		Code  string `json:"code"`
		Claim string `json:"claim"`
	}
	if identity == "" || decodeBody(r.Body, &request) != nil || !validSecret(request.Code) || !validSecret(request.Claim) {
		writeError(w, errInvalid)
		return
	}
	err := b.db.Update(func(tx *bolt.Tx) error {
		bucket := tx.Bucket(devices)
		if bucket.Get([]byte(identity)) != nil {
			return nil
		}
		var record inviteRecord
		key := digest(request.Code)
		if err := b.activeInvite(tx, key, &record); err != nil {
			return err
		}
		if record.Confirmed || record.ClaimHash != digest(request.Claim) ||
			subtle.ConstantTimeCompare([]byte(digest(record.DeviceToken)), []byte(identity)) != 1 {
			return errDenied
		}
		if bucket.Stats().KeyN >= maxDevices {
			return errLimit
		}
		if err := putRecord(bucket, identity, deviceRecord{CanInvite: record.CanInvite}); err != nil {
			return err
		}
		record.AuthKey = ""
		record.DeviceToken = ""
		record.Confirmed = true
		return putRecord(tx.Bucket(invites), key, record)
	})
	if err != nil {
		writeError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (b *Broker) revokeDevice(w http.ResponseWriter, r *http.Request) {
	identity := b.identity(r)
	if identity == "" {
		writeError(w, errDenied)
		return
	}
	err := b.db.Update(func(tx *bolt.Tx) error {
		return tx.Bucket(devices).Delete([]byte(identity))
	})
	if err != nil {
		writeError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (b *Broker) activeInvite(tx *bolt.Tx, key string, record *inviteRecord) error {
	if err := readRecord(tx.Bucket(invites), key, record); err != nil {
		return err
	}
	if !record.ExpiresAt.After(b.now()) {
		return errExpired
	}
	if !record.CanInvite && !record.Confirmed && tx.Bucket(devices).Get([]byte(record.IssuerHash)) == nil {
		return errExpired
	}
	return nil
}

func removeExpired(bucket *bolt.Bucket, now time.Time) error {
	var expired [][]byte
	if err := bucket.ForEach(func(key, data []byte) error {
		var record inviteRecord
		if err := json.Unmarshal(data, &record); err != nil {
			return err
		}
		if !record.ExpiresAt.After(now) {
			expired = append(expired, append([]byte(nil), key...))
		}
		return nil
	}); err != nil {
		return err
	}
	for _, key := range expired {
		if err := bucket.Delete(key); err != nil {
			return err
		}
	}
	return nil
}

func digest(value string) string {
	sum := sha256.Sum256([]byte(value))
	return hex.EncodeToString(sum[:])
}

func readRecord(bucket *bolt.Bucket, key string, value any) error {
	data := bucket.Get([]byte(key))
	if data == nil {
		return errExpired
	}
	return json.Unmarshal(data, value)
}

func putRecord(bucket *bolt.Bucket, key string, value any) error {
	data, err := json.Marshal(value)
	if err != nil {
		return err
	}
	return bucket.Put([]byte(key), data)
}

func writeJSON(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(value)
}

func writeError(w http.ResponseWriter, err error) {
	status, message := http.StatusInternalServerError, "enrollment unavailable"
	switch err {
	case errDenied:
		status, message = http.StatusForbidden, err.Error()
	case errInvalid:
		status, message = http.StatusBadRequest, err.Error()
	case errExpired:
		status, message = http.StatusGone, err.Error()
	case errClaimed, errPending:
		status, message = http.StatusConflict, err.Error()
	case errLimit:
		status, message = http.StatusTooManyRequests, err.Error()
	case errIssuer:
		status, message = http.StatusBadGateway, err.Error()
	}
	writeJSON(w, status, map[string]string{"error": message})
}
