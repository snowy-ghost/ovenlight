package push

import (
	"errors"
	"strings"
	"unicode"
)

// A proof is the owner's purchase as the store that sold it gives it, "<store>:<proof>":
// "apple:" and StoreKit's signed transaction, or "play:" and Google Play's purchase token.
// The connector never reads one. The relay checks it, and its answers say until when the
// purchase counts.

// ErrProof is a value that isn't a store's proof of purchase.
var ErrProof = errors.New(`a proof is "<store>:<proof>", as "apple:<StoreKit signed transaction>" or "play:<purchase token>"`)

// CheckProof reports whether proof can be a store's proof of a purchase: a lowercase
// store, a colon and the proof, with no whitespace, as the relay takes it, and no control
// character, which no store's proof has and no request header may carry.
func CheckProof(proof string) error {
	store, rest, _ := strings.Cut(proof, ":")
	if store == "" || rest == "" || len(proof) > 16<<10 || strings.Trim(store, "abcdefghijklmnopqrstuvwxyz") != "" ||
		strings.ContainsFunc(rest, func(r rune) bool { return unicode.IsSpace(r) || unicode.IsControl(r) || r == '\ufeff' }) { // JavaScript's \s has U+FEFF
		return ErrProof
	}
	return nil
}
