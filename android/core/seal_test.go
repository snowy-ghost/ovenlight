package core

import (
	"bytes"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"

	"github.com/snowy-ghost/ovenlight/connector/seal"
)

// The connector writes these vectors and the iPhone opens them too, so all three are held
// to the same bytes.
func readVectors(t *testing.T, kind string, v any) {
	t.Helper()
	data, err := os.ReadFile(filepath.Join("..", "..", "connector", "testdata", kind, "vectors.json"))
	if err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(data, v); err != nil {
		t.Fatal(err)
	}
}

func decode(t *testing.T, s string) []byte {
	t.Helper()
	b, err := base64.StdEncoding.DecodeString(s)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

// refuses checks that open refuses every cut and every one-bit change of a sealed
// object, and never panics.
func refuses(t *testing.T, what string, object []byte, open func([]byte) ([]byte, error)) {
	t.Helper()
	for n := range len(object) {
		if _, err := open(object[:n]); err == nil {
			t.Errorf("%s opened cut to %d bytes", what, n)
		}
	}
	for i := range object {
		changed := bytes.Clone(object)
		changed[i] ^= 0x80
		if _, err := open(changed); err == nil {
			t.Errorf("%s opened with byte %d changed", what, i)
		}
	}
}

func TestOpensThePushVectors(t *testing.T) {
	var f struct {
		PrivateKey string `json:"privateKey"`
		Vectors    []struct {
			Plain  string `json:"plain"`
			Sealed string `json:"sealed"`
		} `json:"vectors"`
	}
	readVectors(t, "push", &f)
	if len(f.Vectors) == 0 {
		t.Fatal("no vectors")
	}
	priv := decode(t, f.PrivateKey)
	for i, v := range f.Vectors {
		if got, err := OpenPush(priv, v.Sealed); err != nil || string(got) != v.Plain {
			t.Errorf("vector %d opened as %s, %v", i, got, err)
		}
	}
	sealed := decode(t, f.Vectors[0].Sealed)
	refuses(t, "a push message", sealed, func(b []byte) ([]byte, error) {
		return OpenPush(priv, base64.StdEncoding.EncodeToString(b))
	})
	for _, bad := range []string{"", "not base64!", f.Vectors[0].Sealed[1:]} {
		if _, err := OpenPush(priv, bad); err == nil {
			t.Errorf("OpenPush(%q) opened", bad)
		}
	}
	for _, key := range [][]byte{nil, priv[:31], append(bytes.Clone(priv), 0)} {
		if _, err := OpenPush(key, f.Vectors[0].Sealed); err == nil {
			t.Errorf("a %d-byte private key opened it", len(key))
		}
	}
}

func TestOpensTheMailboxVectors(t *testing.T) {
	var f struct {
		Device struct {
			PrivateKey string `json:"privateKey"`
			PublicKey  string `json:"publicKey"`
			Slot       string `json:"slot"`
		} `json:"device"`
		Manifests []struct {
			Kind   string `json:"kind"`
			Plain  string `json:"plain"`
			Sealed string `json:"sealed"`
		} `json:"manifests"`
		Body struct {
			Plain  string `json:"plain"`
			Key    string `json:"key"`
			Sealed string `json:"sealed"`
		} `json:"body"`
		Starter struct {
			KeyHash    string `json:"keyHash"`
			Host       string `json:"host"`
			SigningKey string `json:"signingKey"`
			Name       string `json:"name"`
			Key        string `json:"key"`
			Plain      string `json:"plain"`
			Object     string `json:"object"`
			Forged     string `json:"forged"`
		} `json:"starter"`
	}
	readVectors(t, "mailbox", &f)

	priv := decode(t, f.Device.PrivateKey)
	if got := SlotName(decode(t, f.Device.PublicKey)); got != f.Device.Slot {
		t.Errorf("SlotName = %s, want %s", got, f.Device.Slot)
	}
	kinds := map[string]bool{}
	for _, m := range f.Manifests {
		kinds[m.Kind] = true
		if got, err := OpenManifest(priv, decode(t, m.Sealed)); err != nil || string(got) != m.Plain {
			t.Errorf("the %s manifest opened as %s, %v", m.Kind, got, err)
		}
	}
	if !kinds["copy"] || !kinds["removed"] || !kinds["off"] {
		t.Errorf("manifest kinds %v", kinds)
	}
	refuses(t, "a manifest", decode(t, f.Manifests[0].Sealed), func(b []byte) ([]byte, error) { return OpenManifest(priv, b) })

	bodyKey, body := decode(t, f.Body.Key), decode(t, f.Body.Sealed)
	if got, err := OpenBody(bodyKey, body); err != nil || string(got) != f.Body.Plain {
		t.Errorf("the body opened as %q, %v", got, err)
	}
	refuses(t, "a body", body, func(b []byte) ([]byte, error) { return OpenBody(bodyKey, b) })
	for _, key := range [][]byte{nil, bodyKey[:31], bodyKey[:16]} {
		if _, err := OpenBody(key, body); err == nil {
			t.Errorf("a %d-byte body key opened it", len(key))
		}
	}

	s := f.Starter
	keyHash, err := hex.DecodeString(s.KeyHash)
	if err != nil {
		t.Fatal(err)
	}
	name, err := StarterName(keyHash, s.Host)
	if err != nil || name != s.Name {
		t.Errorf("StarterName = %s, %v, want %s", name, err, s.Name)
	}
	key, err := StarterKey(keyHash, s.Host)
	if err != nil || base64.StdEncoding.EncodeToString(key) != s.Key {
		t.Errorf("StarterKey = %x, %v", key, err)
	}
	if _, err := StarterName(keyHash[:31], s.Host); err == nil {
		t.Error("StarterName took a short KeyHash")
	}
	if _, err := StarterKey(append(keyHash, 0), s.Host); err == nil {
		t.Error("StarterKey took a long KeyHash")
	}
	signer, err := base64.RawURLEncoding.DecodeString(s.SigningKey)
	if err != nil {
		t.Fatal(err)
	}
	object := decode(t, s.Object)
	if got, err := OpenStarter(key, signer, object); err != nil || string(got) != s.Plain {
		t.Errorf("the starter opened as %s, %v", got, err)
	}
	if _, err := OpenStarter(key, signer, decode(t, s.Forged)); err == nil {
		t.Error("the forged starter opened")
	}
	refuses(t, "a starter", object, func(b []byte) ([]byte, error) { return OpenStarter(key, signer, b) })
	for _, k := range [][]byte{nil, signer[:31], append(bytes.Clone(signer), 0)} {
		if _, err := OpenStarter(key, k, object); err == nil {
			t.Errorf("a %d-byte signing key opened it", len(k))
		}
	}
}

func TestANewPushKeyOpensWhatIsSealedToIt(t *testing.T) {
	priv, err := NewPushKey()
	if err != nil {
		t.Fatal(err)
	}
	pub, err := PublicKey(priv)
	if err != nil {
		t.Fatal(err)
	}
	other, _ := NewPushKey()
	otherPub, _ := PublicKey(other)
	if len(priv) != 32 || len(pub) != 32 || bytes.Equal(pub, otherPub) {
		t.Fatalf("push keys %x and %x", pub, otherPub)
	}
	for _, bad := range [][]byte{nil, priv[:31], append(bytes.Clone(priv), 0)} {
		if _, err := PublicKey(bad); err == nil {
			t.Errorf("PublicKey took a %d-byte key", len(bad))
		}
	}
	msg, err := seal.SealPush(pub, []byte(`{"kind":"app"}`))
	if err != nil {
		t.Fatal(err)
	}
	if got, err := OpenPush(priv, msg); err != nil || string(got) != `{"kind":"app"}` {
		t.Errorf("OpenPush = %s, %v", got, err)
	}
	manifest, err := seal.SealManifest(pub, []byte(`{"kind":"copy"}`))
	if err != nil {
		t.Fatal(err)
	}
	if got, err := OpenManifest(priv, manifest); err != nil || string(got) != `{"kind":"copy"}` {
		t.Errorf("OpenManifest = %s, %v", got, err)
	}
	if _, err := OpenManifest(other, manifest); err == nil {
		t.Error("another push key opened the manifest")
	}
	if SlotName(pub) != seal.SlotName(pub) || SlotName(pub) == SlotName(otherPub) {
		t.Error("slot names")
	}
}
