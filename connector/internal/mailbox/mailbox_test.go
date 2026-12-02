package mailbox

import (
	"bytes"
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/hpke"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/copies"
	"github.com/snowy-ghost/ovenlight/connector/seal"
)

var update = flag.Bool("update", false, "rewrite testdata/mailbox/vectors.json")

// The phone's tests open these with CryptoKit (OvenlightTests/MailboxTests.swift), so a
// change on either side that breaks the other fails a test. Every key in them is a test
// key, derived from a fixed seed, and opens nothing else.
func TestVectorsForThePhone(t *testing.T) {
	path := filepath.Join("..", "..", "testdata", "mailbox", "vectors.json")
	type sealedManifest struct {
		Kind   string `json:"kind"`
		Plain  string `json:"plain"`  // the exact JSON the device opens
		Sealed string `json:"sealed"` // the object, in standard base64
	}
	type file struct {
		Comment string `json:"comment"`
		Device  struct {
			PrivateKey string `json:"privateKey"`
			PublicKey  string `json:"publicKey"`
			Slot       string `json:"slot"`
		} `json:"device"`
		Manifests []sealedManifest `json:"manifests"`
		Body      struct {
			Plain  string `json:"plain"`
			SHA256 string `json:"sha256"`
			Key    string `json:"key"`
			Sealed string `json:"sealed"`
		} `json:"body"`
		Starter struct {
			AuthKey    string `json:"authKey"`
			KeyHash    string `json:"keyHash"`
			Host       string `json:"host"`
			SigningKey string `json:"signingKey"` // as the link's sign carries it
			Name       string `json:"name"`
			Key        string `json:"key"`
			Plain      string `json:"plain"`
			Object     string `json:"object"`
			// Forged is the same manifest signed by another key: the phone refuses it.
			Forged string `json:"forged"`
			// Invite is the link's invite, which the manifest's invite must be.
			Invite string `json:"invite"`
			// Resealed is the starter, signature and all, sealed again under the key of
			// another invite to the app (its auth key AuthKey2, its ID Invite2): it opens and
			// its signature checks with Key2, but it names Invite, so the phone that
			// followed Invite2's link refuses it.
			AuthKey2 string `json:"authKey2"`
			Invite2  string `json:"invite2"`
			Key2     string `json:"key2"`
			Resealed string `json:"resealed"`
		} `json:"starter"`
		// Padded is the copy and the starter as the connector sends them, padded past Small
		// (see Pad), the starter sealed as its object is: the phone opens and reads each as
		// the unpadded one.
		Padded struct {
			Copy    sealedManifest `json:"copy"`
			Starter sealedManifest `json:"starter"`
		} `json:"padded"`
	}
	b64 := base64.StdEncoding
	pair, err := hpke.DHKEM(ecdh.X25519()).DeriveKeyPair([]byte("ovenlight mailbox test vectors, not a real key"))
	if err != nil {
		t.Fatal(err)
	}
	priv, _ := pair.Bytes()
	signSeed := sha256.Sum256([]byte("ovenlight mailbox test signing key, not a real key"))
	signer := ed25519.NewKeyFromSeed(signSeed[:])
	forgeSeed := sha256.Sum256([]byte("ovenlight mailbox test forger, not a real key"))
	forger := ed25519.NewKeyFromSeed(forgeSeed[:])
	pub := pair.PublicKey().Bytes()
	host := "chores.tailabc123.ts.net"
	decode := func(s string) []byte {
		b, err := b64.DecodeString(s)
		if err != nil {
			t.Fatal(err)
		}
		return b
	}
	if *update {
		var f file
		f.Comment = "Test vectors for Pilot Light's mailbox. Every key here is a test key and opens nothing real. Binary values are standard base64, names unpadded base64url."
		f.Device.PrivateKey, f.Device.PublicKey, f.Device.Slot = b64.EncodeToString(priv), b64.EncodeToString(pub), seal.SlotName(pub)

		body := []byte("<!doctype html><title>Chores</title><p>Bins tonight.</p>")
		sum := sha256.Sum256(body)
		bodyKey := sha256.Sum256([]byte("ovenlight mailbox test body key"))
		sealedBody, _ := seal.SealBody(bodyKey[:], body)
		f.Body.Plain, f.Body.SHA256, f.Body.Key, f.Body.Sealed = string(body), hex.EncodeToString(sum[:]), b64.EncodeToString(bodyKey[:]), b64.EncodeToString(sealedBody)

		made := time.Date(2026, 10, 23, 18, 30, 0, 0, time.UTC)
		entry := Entry{Entry: copies.Entry{Path: "/", Status: 200, Headers: map[string]string{"Content-Type": "text/html; charset=utf-8"},
			Body: hex.EncodeToString(sum[:]), Size: int64(len(body))}, Chunk: "AAECAwQFBgcICQoLDA0ODw", Key: f.Body.Key}
		whoami := json.RawMessage(`{"role":"guest","user":"Sam","userId":"guest:5ac9f2d1e0","app":"chores","appName":"Chores","owner":"Riley"}`)
		for _, m := range []Manifest{
			{Version: 1, Kind: KindCopy, Host: host, Seq: 1761244200000, Made: made, Whoami: whoami, Entries: []Entry{entry}},
			{Version: 1, Kind: KindRemoved, Host: host, Seq: 1761244260000, Made: made.Add(time.Minute), Whoami: json.RawMessage("null"), Entries: []Entry{}},
			{Version: 1, Kind: KindOff, Host: host, Seq: 1761244320000, Made: made.Add(2 * time.Minute), Whoami: json.RawMessage(`{"userId":"guest:5ac9f2d1e0"}`), Entries: []Entry{}},
		} {
			plain, _ := json.Marshal(m)
			sealed, err := seal.SealManifest(pub, plain)
			if err != nil {
				t.Fatal(err)
			}
			f.Manifests = append(f.Manifests, sealedManifest{Kind: m.Kind, Plain: string(plain), Sealed: b64.EncodeToString(sealed)})
		}

		authKey := "tskey-auth-kTESTCNTRL-NotARealKeyOnlyForTheMailboxVectors"
		keyHash := sha256.Sum256([]byte(authKey))
		name, key := seal.Starter(keyHash, host)
		expires := made.Add(7*24*time.Hour + time.Hour)
		starter := Manifest{Version: 1, Kind: KindStarter, Host: host, Seq: 1761244380000, Made: made, Expires: &expires, Invite: "a1b2c3d4e5",
			Whoami:  json.RawMessage(`{"role":"guest","user":"Sam","userId":"guest:5ac9f2d1e0","app":"chores","appName":"Chores","owner":"Riley"}`),
			Entries: []Entry{entry}}
		plain, _ := json.Marshal(starter)
		object, _ := seal.SealStarter(key, signer, plain)
		forged, _ := seal.SealStarter(key, forger, plain)
		s := &f.Starter
		s.AuthKey, s.KeyHash, s.Host, s.SigningKey = authKey, hex.EncodeToString(keyHash[:]), host, SigningKeyText(signer.Public().(ed25519.PublicKey))
		s.Name, s.Key, s.Plain, s.Object, s.Forged = name, b64.EncodeToString(key), string(plain), b64.EncodeToString(object), b64.EncodeToString(forged)
		s.Invite, s.AuthKey2, s.Invite2 = starter.Invite, "tskey-auth-kTEST2CNTRL-AnotherInviteOnlyForTheMailboxVectors", "f6a7b8c9d0"
		_, key2 := seal.Starter(sha256.Sum256([]byte(s.AuthKey2)), host)
		signed, _ := seal.OpenBody(key, object)
		resealed, _ := seal.SealBody(key2, signed)
		s.Key2, s.Resealed = b64.EncodeToString(key2), b64.EncodeToString(resealed)

		copyPlain := []byte(f.Manifests[0].Plain)
		padded := Pad(copyPlain, len(decode(f.Manifests[0].Sealed)))
		sealed, _ := seal.SealManifest(pub, padded)
		f.Padded.Copy = sealedManifest{Kind: KindCopy, Plain: string(padded), Sealed: b64.EncodeToString(sealed)}
		padded = Pad(plain, len(object))
		sealed, _ = seal.SealStarter(key, signer, padded)
		f.Padded.Starter = sealedManifest{Kind: KindStarter, Plain: string(padded), Sealed: b64.EncodeToString(sealed)}

		var data bytes.Buffer
		enc := json.NewEncoder(&data)
		enc.SetEscapeHTML(false)
		enc.SetIndent("", "  ")
		enc.Encode(f)
		os.MkdirAll(filepath.Dir(path), 0o755)
		if err := os.WriteFile(path, data.Bytes(), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("%v (go test ./internal/mailbox -run TestVectorsForThePhone -update writes it)", err)
	}
	var f file
	if err := json.Unmarshal(data, &f); err != nil || len(f.Manifests) != 3 {
		t.Fatalf("vectors: %v", err)
	}
	if f.Device.PublicKey != b64.EncodeToString(pub) || f.Device.Slot != seal.SlotName(pub) {
		t.Fatal("the vectors' device key or slot isn't the one derived from the seed")
	}
	for _, m := range f.Manifests {
		if got, err := seal.OpenManifest(priv, decode(m.Sealed)); err != nil || string(got) != m.Plain {
			t.Errorf("the %s manifest opened as %s, %v", m.Kind, got, err)
		}
		var man Manifest
		if json.Unmarshal([]byte(m.Plain), &man) != nil || man.Kind != m.Kind || man.Host != host {
			t.Errorf("the %s manifest: %s", m.Kind, m.Plain)
		}
	}
	if got, err := seal.OpenBody(decode(f.Body.Key), decode(f.Body.Sealed)); err != nil || string(got) != f.Body.Plain {
		t.Errorf("the body opened as %q, %v", got, err)
	}
	s := f.Starter
	keyHash := sha256.Sum256([]byte(s.AuthKey))
	name, key := seal.Starter(keyHash, s.Host)
	if s.KeyHash != hex.EncodeToString(keyHash[:]) || s.Name != name || s.Key != b64.EncodeToString(key) ||
		s.SigningKey != SigningKeyText(signer.Public().(ed25519.PublicKey)) {
		t.Fatal("the starter's derivation isn't the vectors'")
	}
	if got, err := seal.OpenStarter(key, signer.Public().(ed25519.PublicKey), decode(s.Object)); err != nil || string(got) != s.Plain {
		t.Errorf("the starter opened as %s, %v", got, err)
	}
	if _, err := seal.OpenStarter(key, signer.Public().(ed25519.PublicKey), decode(s.Forged)); err != seal.ErrOpen {
		t.Errorf("the forged starter: %v", err)
	}
	var man Manifest
	if json.Unmarshal([]byte(s.Plain), &man) != nil || man.Invite != s.Invite || s.Invite == "" {
		t.Errorf("the starter names invite %q, the vectors %q", man.Invite, s.Invite)
	}
	_, key2 := seal.Starter(sha256.Sum256([]byte(s.AuthKey2)), s.Host)
	got, err := seal.OpenStarter(key2, signer.Public().(ed25519.PublicKey), decode(s.Resealed))
	if err != nil || s.Key2 != b64.EncodeToString(key2) || json.Unmarshal(got, &man) != nil || man.Invite == s.Invite2 {
		t.Errorf("the resealed starter: %v, naming %q", err, man.Invite)
	}
	same := func(what, padded, plain string) {
		var got, want Manifest
		if json.Unmarshal([]byte(padded), &got) != nil || json.Unmarshal([]byte(plain), &want) != nil || !strings.Contains(padded, `"pad":"`) {
			t.Errorf("the padded %s: %s", what, padded)
		}
		if g, w := fmt.Sprint(got), fmt.Sprint(want); g != w {
			t.Errorf("the padded %s reads %s, the unpadded %s", what, g, w)
		}
	}
	p := f.Padded
	if got, err := seal.OpenManifest(priv, decode(p.Copy.Sealed)); err != nil || string(got) != p.Copy.Plain || len(decode(p.Copy.Sealed)) != Small+1 {
		t.Errorf("the padded copy opened as %s, %v, sealed in %d bytes", got, err, len(decode(p.Copy.Sealed)))
	}
	same("copy", p.Copy.Plain, f.Manifests[0].Plain)
	if got, err := seal.OpenStarter(key, signer.Public().(ed25519.PublicKey), decode(p.Starter.Sealed)); err != nil || string(got) != p.Starter.Plain || len(decode(p.Starter.Sealed)) != Small+1 {
		t.Errorf("the padded starter opened as %s, %v, sealed in %d bytes", got, err, len(decode(p.Starter.Sealed)))
	}
	same("starter", p.Starter.Plain, s.Plain)
}

func TestLedger(t *testing.T) {
	path := filepath.Join(t.TempDir(), "mailbox.json")
	l, err := OpenLedger(path)
	if err != nil {
		t.Fatal(err)
	}
	// A ledger that starts over rebuilds, whatever the connector holds: the relay keeps what
	// it held for a month.
	if l.Read().Rebuilding == nil {
		t.Fatal("a new ledger isn't Rebuilding")
	}
	l.Edit(func(r *Record) {
		r.Bodies["ab"] = Chunk{Name: "n", Key: "k"}
		r.Slots["m/x"] = Slot{App: "coach", Kind: KindCopy, Seq: 9, Bodies: []string{"ab"}}
	})
	if err := l.Commit(func(r *Record) {
		r.Slots["m/x"] = Slot{App: "coach", Kind: KindCopy, Seq: 10, Bodies: []string{"ab"}, For: &Recipient{Key: "key"}}
	}); err != nil {
		t.Fatal(err)
	}
	// A copy read is the reader's own.
	r := l.Read()
	r.Slots["m/y"] = Slot{}
	again, err := OpenLedger(path)
	if err != nil {
		t.Fatal(err)
	}
	got := again.Read()
	if len(got.Slots) != 1 || got.Slots["m/x"].Seq != 10 || got.Bodies["ab"].Name != "n" || got.Slots["m/x"].For.Key != "key" {
		t.Fatalf("read back: %+v", got)
	}
	// An edit that changes nothing saves nothing, and one that changes something does.
	saved, _ := os.Stat(path)
	l.Edit(func(r *Record) { r.Slots["m/x"] = r.Slots["m/x"] })
	if now, _ := os.Stat(path); !os.SameFile(saved, now) {
		t.Error("an edit that changed nothing saved the ledger")
	}
	l.Edit(func(r *Record) { delete(r.Bodies, "ab") })
	if now, _ := os.Stat(path); os.SameFile(saved, now) {
		t.Error("an edit that changed the ledger didn't save it")
	}
	// After a save that failed, the next edit saves though it changes nothing, so the file
	// catches up as soon as saving works.
	os.Remove(path)
	os.MkdirAll(filepath.Join(path, "x"), 0o700)
	if l.Edit(func(r *Record) { r.Slots["m/y"] = Slot{App: "coach"} }) == nil {
		t.Fatal("a ledger saved where a directory stands")
	}
	// A commit that can't be saved isn't taken, but what an edit couldn't save stays.
	if l.Commit(func(r *Record) { r.Slots["m/z"] = Slot{App: "coach"} }) == nil {
		t.Fatal("a commit saved where a directory stands")
	}
	if got := l.Read().Slots; len(got) != 2 || got["m/y"].App != "coach" {
		t.Fatalf("after a commit that failed: %+v", got)
	}
	if l.Edit(func(*Record) {}) == nil {
		t.Error("after a save that failed, an edit that changed nothing saved nothing")
	}
	os.RemoveAll(path)
	if err := l.Edit(func(*Record) {}); err != nil {
		t.Fatal(err)
	}
	if saved, err := os.Stat(path); err != nil || l.Edit(func(*Record) {}) != nil {
		t.Fatal(err)
	} else if now, _ := os.Stat(path); !os.SameFile(saved, now) {
		t.Error("once a save went through, an edit that changed nothing saved the ledger")
	}
	// A damaged ledger is kept aside and starts over: the next round sends everything, under
	// seqs from the clock.
	os.WriteFile(path, []byte("{"), 0o600)
	if l, err := OpenLedger(path); err != nil || len(l.Read().Slots) != 0 {
		t.Fatalf("damaged: %v", err)
	}
	if kept, err := os.ReadFile(path + ".damaged"); err != nil || string(kept) != "{" {
		t.Errorf("the damaged ledger isn't kept aside: %q %v", kept, err)
	}
}

// Pad lands a manifest that seals to Small or less on Small+1 sealed bytes, or past it by
// the fewest the pad field's own bytes allow, and leaves one past Small as it is.
func TestPad(t *testing.T) {
	plain := []byte(`{"kind":"copy"}`)
	for _, tc := range []struct{ sealed, want int }{{100, Small + 1}, {Small - 9, Small + 1}, {Small - 8, Small + 2}, {Small, Small + 10}, {Small + 1, Small + 1}} {
		got := Pad(plain, tc.sealed)
		if n := tc.sealed + len(got) - len(plain); n != tc.want || !json.Valid(got) {
			t.Errorf("sealed in %d: %s, %d sealed, not %d", tc.sealed, got, n, tc.want)
		}
	}
	if string(plain) != `{"kind":"copy"}` {
		t.Errorf("Pad wrote into plain: %s", plain)
	}
}

// Each body has its own random key.
func TestNewKeysAreRandom(t *testing.T) {
	a, b := NewKey(), NewKey()
	if len(a) != 32 || bytes.Equal(a, b) || bytes.Equal(a, make([]byte, 32)) {
		t.Errorf("NewKey gave %d bytes, the same key twice or zeros", len(a))
	}
}
