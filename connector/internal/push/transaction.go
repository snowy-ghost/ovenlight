package push

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"strings"
	"time"
)

// Transaction is what the connector reads of an Apple purchase's proof, "apple:" and
// StoreKit's signed transaction, decoded without checking Apple's signature. The relay
// checks it. The connector only shows it and keeps the newest. Other stores' proofs are
// opaque to it.
type Transaction struct {
	Product     string
	Original    string // originalTransactionId, the same across renewals
	Environment string
	Expires     time.Time
	Revoked     bool
}

// ErrTransaction is a proof that isn't "apple:" and a StoreKit signed transaction.
var ErrTransaction = errors.New("not a signed transaction from the App Store")

// ReadTransaction decodes an Apple proof's payload.
func ReadTransaction(proof string) (Transaction, error) {
	jws, ok := strings.CutPrefix(proof, "apple:")
	if !ok {
		return Transaction{}, ErrTransaction
	}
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

// ErrProof is a value that isn't a store's proof of purchase.
var ErrProof = errors.New(`a proof is "<store>:<proof>", as "apple:<StoreKit signed transaction>"`)

// CheckProof reports whether proof can be a store's proof of a purchase: "<store>:" and
// the proof, an Apple one being a signed transaction ReadTransaction reads.
func CheckProof(proof string) error {
	store, rest, _ := strings.Cut(proof, ":")
	if store == "" || rest == "" || len(proof) > 16<<10 || strings.Trim(store, "abcdefghijklmnopqrstuvwxyz") != "" {
		return ErrProof
	}
	if store == "apple" {
		_, err := ReadTransaction(proof)
		return err
	}
	return nil
}
