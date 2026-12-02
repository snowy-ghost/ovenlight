package seal

import (
	"bytes"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/base64"
	"testing"
)

func TestSealingRoundTrips(t *testing.T) {
	key := make([]byte, 32)
	object, err := SealBody(key, []byte("hello"))
	if err != nil {
		t.Fatal(err)
	}
	if got, err := OpenBody(key, object); err != nil || string(got) != "hello" {
		t.Fatalf("OpenBody = %q, %v", got, err)
	}
	if len(object) != 12+5+16 {
		t.Errorf("a body object is %d bytes, want nonce, ciphertext and tag", len(object))
	}
	object[len(object)-1] ^= 1
	if _, err := OpenBody(key, object); err != ErrOpen {
		t.Errorf("a changed body opened: %v", err)
	}
	if _, err := OpenBody(key, object[:5]); err != ErrOpen {
		t.Errorf("a short object: %v", err)
	}

	priv, pub, err := NewPushKey()
	if err != nil {
		t.Fatal(err)
	}
	other, otherPub, _ := NewPushKey()
	if len(priv) != 32 || len(pub) != 32 {
		t.Fatalf("push key halves of %d and %d bytes", len(priv), len(pub))
	}
	if got, err := PublicKey(priv); err != nil || !bytes.Equal(got, pub) {
		t.Fatalf("PublicKey = %x, %v, want %x", got, err, pub)
	}
	if _, err := PublicKey(priv[:31]); err == nil {
		t.Error("PublicKey took a 31-byte key")
	}
	sealed, err := SealManifest(pub, []byte(`{"kind":"copy"}`))
	if err != nil {
		t.Fatal(err)
	}
	if got, err := OpenManifest(priv, sealed); err != nil || string(got) != `{"kind":"copy"}` {
		t.Fatalf("OpenManifest = %q, %v", got, err)
	}
	if _, err := OpenManifest(other, sealed); err != ErrOpen {
		t.Errorf("another phone opened the manifest: %v", err)
	}
	msg, err := SealPush(pub, []byte(`{"kind":"app"}`))
	if err != nil {
		t.Fatal(err)
	}
	if got, err := OpenPush(priv, msg); err != nil || string(got) != `{"kind":"app"}` {
		t.Fatalf("OpenPush = %q, %v", got, err)
	}
	// Each use has its own info, so a manifest never opens as a push message or back.
	if _, err := OpenPush(priv, base64.StdEncoding.EncodeToString(sealed)); err != ErrOpen {
		t.Errorf("a manifest opened as a push message: %v", err)
	}
	raw, _ := base64.StdEncoding.DecodeString(msg)
	if _, err := OpenManifest(priv, raw); err != ErrOpen {
		t.Errorf("a push message opened as a manifest: %v", err)
	}

	signer, signerKey, _ := ed25519.GenerateKey(nil)
	forger, forgerKey, _ := ed25519.GenerateKey(nil)
	name, skey := Starter(sha256.Sum256([]byte("tskey-auth-1")), "Coach.tail1.ts.net")
	if n2, k2 := Starter(sha256.Sum256([]byte("tskey-auth-1")), "coach.tail1.ts.net"); n2 != name || !bytes.Equal(k2, skey) {
		t.Error("the starter's name and key depend on the host's case")
	}
	if n2, _ := Starter(sha256.Sum256([]byte("tskey-auth-2")), "coach.tail1.ts.net"); n2 == name || len(name) != 22 {
		t.Errorf("starter names %q and %q", name, n2)
	}
	object, err = SealStarter(skey, signerKey, []byte(`{"kind":"starter"}`))
	if err != nil {
		t.Fatal(err)
	}
	if got, err := OpenStarter(skey, signer, object); err != nil || string(got) != `{"kind":"starter"}` {
		t.Fatalf("OpenStarter = %q, %v", got, err)
	}
	if _, err := OpenStarter(skey, forger, object); err != ErrOpen {
		t.Errorf("a starter opened for another signing key: %v", err)
	}
	if _, err := OpenStarter(skey, signer[:31], object); err != ErrOpen {
		t.Errorf("a short signing key: %v", err)
	}
	forged, _ := SealStarter(skey, forgerKey, []byte(`{"kind":"starter"}`))
	if _, err := OpenStarter(skey, signer, forged); err != ErrOpen {
		t.Errorf("a forged starter opened: %v", err)
	}
	if len(SlotName(pub)) != 22 || SlotName(pub) == SlotName(otherPub) {
		t.Error("slot names")
	}
}

// A starter is sealed again under the same invite's key each time it changes, so each
// seal takes a fresh nonce and the same input never seals the same way twice.
func TestSealingTakesAFreshNonce(t *testing.T) {
	key := make([]byte, 32)
	first, _ := SealBody(key, []byte("hello"))
	second, _ := SealBody(key, []byte("hello"))
	if bytes.Equal(first, second) {
		t.Error("one body sealed the same way twice")
	}
	_, signerKey, _ := ed25519.GenerateKey(nil)
	first, _ = SealStarter(key, signerKey, []byte(`{"kind":"starter"}`))
	second, _ = SealStarter(key, signerKey, []byte(`{"kind":"starter"}`))
	if bytes.Equal(first, second) {
		t.Error("one starter sealed the same way twice")
	}
}
