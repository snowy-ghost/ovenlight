// Package seal is the bytes of Pilot Light's push messages and mailbox, which the connector
// seals and a phone opens. Android's Go core opens them with this same code, and the
// iPhone with CryptoKit, all held to testdata/push and testdata/mailbox.
//
// Push messages and manifests are sealed to a phone's push key for one app with HPKE
// (RFC 9180) base mode, DHKEM(X25519, HKDF-SHA256), HKDF-SHA256 and ChaCha20-Poly1305,
// which CryptoKit opens as HPKE.Ciphersuite.Curve25519_SHA256_ChachaPoly, each under an
// info of its own, so neither opens as the other. Bodies and starters are AES-256-GCM
// with a random nonce in front, and a starter carries the connector's Ed25519 signature.
package seal

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/hkdf"
	"crypto/hpke"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"strings"
)

// The labels that bind each derivation and seal to its one use.
const (
	pushInfo   = "ovenlight push v1"
	copyInfo   = "ovenlight copy v1"
	slotLabel  = "ovenlight slot v1"
	starterID  = "ovenlight starter id v1"
	starterKey = "ovenlight starter key v1"
)

// NameSize is the bytes in a mailbox object's name.
const NameSize = 16

var kem = hpke.DHKEM(ecdh.X25519())

// ErrOpen is something that doesn't open: the wrong key, or one changed or forged.
var ErrOpen = errors.New("the object doesn't open with this key")

// NewPushKey makes a push key as a phone does: the X25519 private key and its public
// half, 32 raw bytes each.
func NewPushKey() (priv, pub []byte, err error) {
	k, err := kem.GenerateKey()
	if err != nil {
		return nil, nil, err
	}
	priv, err = k.Bytes()
	return priv, k.PublicKey().Bytes(), err
}

// PublicKey is the public half of a push key's private key (raw, 32 bytes).
func PublicKey(priv []byte) ([]byte, error) {
	k, err := kem.NewPrivateKey(priv)
	if err != nil {
		return nil, err
	}
	return k.PublicKey().Bytes(), nil
}

func sealTo(pushKey []byte, info string, plain []byte) ([]byte, error) {
	pk, err := kem.NewPublicKey(pushKey)
	if err != nil {
		return nil, err
	}
	return hpke.Seal(pk, hpke.HKDFSHA256(), hpke.ChaCha20Poly1305(), []byte(info), plain)
}

func openWith(priv []byte, info string, sealed []byte) ([]byte, error) {
	k, err := kem.NewPrivateKey(priv)
	if err != nil {
		return nil, err
	}
	plain, err := hpke.Open(k, hpke.HKDFSHA256(), hpke.ChaCha20Poly1305(), []byte(info), sealed)
	if err != nil {
		return nil, ErrOpen
	}
	return plain, nil
}

// SealPush seals a push message's JSON to a phone's push key (raw, 32 bytes), in standard
// base64 as the relay carries it.
func SealPush(pushKey, plain []byte) (string, error) {
	sealed, err := sealTo(pushKey, pushInfo, plain)
	if err != nil {
		return "", err
	}
	return base64.StdEncoding.EncodeToString(sealed), nil
}

// OpenPush opens a sealed push message with the phone's private key.
func OpenPush(priv []byte, sealed string) ([]byte, error) {
	raw, err := base64.StdEncoding.DecodeString(sealed)
	if err != nil {
		return nil, ErrOpen
	}
	return openWith(priv, pushInfo, raw)
}

// SealManifest seals a manifest's JSON to a phone's push key (raw, 32 bytes): the
// encapsulated key, then the ciphertext.
func SealManifest(pushKey, manifest []byte) ([]byte, error) {
	return sealTo(pushKey, copyInfo, manifest)
}

// OpenManifest opens a sealed manifest with the phone's private key.
func OpenManifest(priv, object []byte) ([]byte, error) {
	return openWith(priv, copyInfo, object)
}

// SlotName is where a phone's manifest for an app lives, from the phone's push key for
// that app (its 32-byte raw public key). Both sides derive it, so neither stores it.
func SlotName(pushKey []byte) string {
	sum := sha256.Sum256(append([]byte(slotLabel), pushKey...))
	return base64.RawURLEncoding.EncodeToString(sum[:NameSize])
}

// seal is AES-256-GCM with a random nonce in front and no associated data.
func seal(key, plain []byte) ([]byte, error) {
	aead, err := gcm(key)
	if err != nil {
		return nil, err
	}
	nonce := make([]byte, aead.NonceSize())
	rand.Read(nonce)
	return aead.Seal(nonce, nonce, plain, nil), nil
}

func open(key, object []byte) ([]byte, error) {
	aead, err := gcm(key)
	if err != nil {
		return nil, err
	}
	if len(object) < aead.NonceSize() {
		return nil, ErrOpen
	}
	plain, err := aead.Open(nil, object[:aead.NonceSize()], object[aead.NonceSize():], nil)
	if err != nil {
		return nil, ErrOpen
	}
	return plain, nil
}

func gcm(key []byte) (cipher.AEAD, error) {
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(block)
}

// SealBody seals a body under its key.
func SealBody(key, body []byte) ([]byte, error) { return seal(key, body) }

// OpenBody opens a body.
func OpenBody(key, object []byte) ([]byte, error) { return open(key, object) }

// Starter is the name and key of an invite's starter copy of the app at host, from the
// invite's KeyHash: the SHA-256 of its auth key, which the link carries.
func Starter(keyHash [32]byte, host string) (name string, key []byte) {
	host = strings.ToLower(host)
	id, err := hkdf.Key(sha256.New, keyHash[:], nil, starterID+host, NameSize)
	if err != nil {
		panic(err) // only for a length HKDF can't give
	}
	key, err = hkdf.Key(sha256.New, keyHash[:], nil, starterKey+host, 32)
	if err != nil {
		panic(err)
	}
	return base64.RawURLEncoding.EncodeToString(id), key
}

// SealStarter signs a starter manifest's JSON and seals the signature, then the JSON,
// under the starter's key.
func SealStarter(key []byte, signer ed25519.PrivateKey, manifest []byte) ([]byte, error) {
	return seal(key, append(ed25519.Sign(signer, manifest), manifest...))
}

// OpenStarter opens a starter and checks that signer signed it, and returns the
// manifest's JSON.
func OpenStarter(key []byte, signer ed25519.PublicKey, object []byte) ([]byte, error) {
	plain, err := open(key, object)
	if err != nil {
		return nil, err
	}
	if len(signer) != ed25519.PublicKeySize || len(plain) < ed25519.SignatureSize ||
		!ed25519.Verify(signer, plain[ed25519.SignatureSize:], plain[:ed25519.SignatureSize]) {
		return nil, ErrOpen
	}
	return plain[ed25519.SignatureSize:], nil
}
