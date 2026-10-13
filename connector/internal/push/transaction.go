package push

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"strings"
	"time"
)

// Transaction is what the connector reads of the owner's purchase: StoreKit's signed
// transaction, decoded without checking Apple's signature. The relay checks it. The
// connector only shows it and keeps the newest.
type Transaction struct {
	Product     string
	Original    string // originalTransactionId, the same across renewals
	Environment string
	Expires     time.Time
	Revoked     bool
}

// ErrTransaction is a value that isn't a StoreKit signed transaction.
var ErrTransaction = errors.New("not a signed transaction from the App Store")

// ReadTransaction decodes a signed transaction's payload.
func ReadTransaction(jws string) (Transaction, error) {
	parts := strings.Split(jws, ".")
	if len(parts) != 3 || len(jws) > 16<<10 {
		return Transaction{}, ErrTransaction
	}
	payload, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		return Transaction{}, ErrTransaction
	}
	var p struct {
		ProductID             string `json:"productId"`
		OriginalTransactionID string `json:"originalTransactionId"`
		Environment           string `json:"environment"`
		ExpiresDate           int64  `json:"expiresDate"`
		RevocationDate        int64  `json:"revocationDate"`
	}
	if err := json.Unmarshal(payload, &p); err != nil || p.ProductID == "" || p.OriginalTransactionID == "" || p.ExpiresDate == 0 {
		return Transaction{}, ErrTransaction
	}
	return Transaction{Product: p.ProductID, Original: p.OriginalTransactionID, Environment: p.Environment,
		Expires: time.UnixMilli(p.ExpiresDate), Revoked: p.RevocationDate != 0}, nil
}

// Active reports whether the purchase covers now, as far as the connector can tell.
func (t Transaction) Active(now time.Time) bool { return !t.Revoked && now.Before(t.Expires) }

// Grace is how long past its expiry the relay still takes a purchase, for a renewal the
// owner's iPhone hasn't sent on yet.
const Grace = 72 * time.Hour

// Usable reports whether the relay takes the purchase now: active, or in its grace.
func (t Transaction) Usable(now time.Time) bool {
	return !t.Revoked && now.Before(t.Expires.Add(Grace))
}
