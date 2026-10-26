package core

import (
	"errors"

	"github.com/snowy-ghost/ovenlight/connector/seal"
)

// Pilot Light's push messages and mailbox, opened with the connector's own code. None of
// these needs Init or a node, and none keeps anything, so FCM can wake a cold process
// straight into them. Keys are raw bytes: a push key's halves 32 each.

// NewPushKey makes a push key for one app and owner and returns its private half, which
// Kotlin keeps wrapped under a Keystore key. PublicKey gives the public half.
func NewPushKey() (_ []byte, err error) {
	defer bindable(&err)
	priv, _, err := seal.NewPushKey()
	return priv, err
}

// PublicKey is the public half of a push key, which the phone registers with a computer.
func PublicKey(privateKey []byte) (_ []byte, err error) {
	defer bindable(&err)
	return seal.PublicKey(privateKey)
}

// OpenPush opens a push message, in standard base64 as FCM carries it, and returns its
// JSON.
func OpenPush(privateKey []byte, sealed string) (_ []byte, err error) {
	defer bindable(&err)
	return seal.OpenPush(privateKey, sealed)
}

// SealPush seals plain to a push key's public half as a connector seals a notification,
// in standard base64: the test notification the phone sends itself after a purchase.
func SealPush(publicKey, plain []byte) (_ string, err error) {
	defer bindable(&err)
	return seal.SealPush(publicKey, plain)
}

// SlotName is the name of the phone's manifest for an app on the relay (m/<name>), from
// its push key's public half.
func SlotName(publicKey []byte) string { return seal.SlotName(publicKey) }

// OpenManifest opens a manifest, an m/ object or a wake's record, and returns its JSON.
func OpenManifest(privateKey, object []byte) (_ []byte, err error) {
	defer bindable(&err)
	return seal.OpenManifest(privateKey, object)
}

// OpenBody opens a c/ object with its entry's key.
func OpenBody(key, object []byte) (_ []byte, err error) {
	defer bindable(&err)
	return seal.OpenBody(key, object)
}

// StarterName is the name of an invite's starter copy on the relay (s/<name>), from the
// invite's KeyHash (the SHA-256 of the link's key) and the app's host.
func StarterName(keyHash []byte, host string) (_ string, err error) {
	defer bindable(&err)
	if len(keyHash) != 32 {
		return "", errKeyHash
	}
	name, _ := seal.Starter([32]byte(keyHash), host)
	return name, nil
}

// StarterKey is the key that opens that starter.
func StarterKey(keyHash []byte, host string) (_ []byte, err error) {
	defer bindable(&err)
	if len(keyHash) != 32 {
		return nil, errKeyHash
	}
	_, key := seal.Starter([32]byte(keyHash), host)
	return key, nil
}

var errKeyHash = errors.New("a KeyHash is 32 bytes")

// OpenStarter opens a starter with its key, checks that signingKey (the link's sign,
// 32 bytes) signed it, and returns the manifest's JSON.
func OpenStarter(key, signingKey, object []byte) (_ []byte, err error) {
	defer bindable(&err)
	return seal.OpenStarter(key, signingKey, object)
}
