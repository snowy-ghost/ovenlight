package core

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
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
	// The sleep alert's key and until, and its all-clear under the same key, as the phones read them.
	type message struct {
		Kind     string `json:"kind"`
		Computer string `json:"computer"`
		Key      string `json:"key"`
		ID       string `json:"id"`
		At       int64  `json:"at"`
		Until    int64  `json:"until"`
	}
	var down, up *message
	for i, v := range f.Vectors {
		got, err := OpenPush(priv, v.Sealed)
		if err != nil || string(got) != v.Plain {
			t.Errorf("vector %d opened as %s, %v", i, got, err)
			continue
		}
		var m message
		if err := json.Unmarshal(got, &m); err != nil {
			t.Fatalf("vector %d: %v", i, err)
		}
		switch {
		case m.Kind == "down" && m.Key != "":
			down = &m
		case m.Kind == "up":
			up = &m
		}
	}
	if down == nil || len(down.Key) != 22 || down.Until <= down.At {
		t.Errorf("no down with a 22-character key and an until after its at: %+v", down)
	}
	if up == nil || down == nil || up.Key != down.Key || up.Computer != down.Computer || up.ID == "" || up.ID == down.ID || up.At <= down.At {
		t.Errorf("no up under the down's key, for its computer, with its own id and a later at: %+v", up)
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
			AuthKey2   string `json:"authKey2"`
			Key2       string `json:"key2"`
			// The starter sealed again under the second invite's key: it opens, and the
			// invite it names keeps the phone from taking it as that invite's.
			Resealed string `json:"resealed"`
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

	if got, err := OpenBody(decode(t, f.Body.Key), decode(t, f.Body.Sealed)); err != nil || string(got) != f.Body.Plain {
		t.Errorf("the body opened as %q, %v", got, err)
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
	if got, err := OpenStarter(key, signer, decode(t, s.Object)); err != nil || string(got) != s.Plain {
		t.Errorf("the starter opened as %s, %v", got, err)
	}
	if _, err := OpenStarter(key, signer, decode(t, s.Forged)); err == nil {
		t.Error("the forged starter opened")
	}
	hash2 := sha256.Sum256([]byte(s.AuthKey2))
	key2, err := StarterKey(hash2[:], s.Host)
	if err != nil || base64.StdEncoding.EncodeToString(key2) != s.Key2 {
		t.Errorf("StarterKey for the second invite = %x, %v", key2, err)
	}
	if got, err := OpenStarter(key2, signer, decode(t, s.Resealed)); err != nil || string(got) != s.Plain {
		t.Errorf("the resealed starter opened as %s, %v", got, err)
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
	// The phone's own SealPush, for its test notification, is the connector's.
	msg, err := SealPush(pub, []byte(`{"kind":"app"}`))
	if err != nil {
		t.Fatal(err)
	}
	if got, err := OpenPush(priv, msg); err != nil || string(got) != `{"kind":"app"}` {
		t.Errorf("OpenPush = %s, %v", got, err)
	}
	if _, err := SealPush(pub[:31], []byte("{}")); err == nil {
		t.Error("SealPush took a 31-byte key")
	}
}
