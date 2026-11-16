package main

import (
	"bytes"
	"encoding/json"
	"io"
	"log"
	"math"
	"math/big"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/mailbox"
)

// Fuzz targets for what the connector reads back from its own state files, and for the
// pacing math the relay's word feeds. `go test` runs them on their seeds.

// A ledger mailbox.json as the connector writes it: a copy's manifest slot, a starter, a
// revocation owed, the day's writes and a rebuild under way.
const ledgerSeed = `{
  "bodies": {"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08": {"name": "Zm9vYmFyYmF6", "key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", "size": 1234}},
  "slots": {
    "m/c2xvdA": {"app": "coach", "host": "coach.example.ts.net", "for": {"device": "nABC123", "key": "BKey=", "owner": true, "to": {"apns": {"token": "ab12", "sandbox": true}}, "grant": "g", "wakes": true},
      "kind": "copy", "as": "u123", "sum": "abc", "seq": 1762300800000, "sent": "2026-11-05T12:00:00Z", "bodies": ["9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"]},
    "m/b2Zm": {"app": "coach", "host": "coach.example.ts.net", "for": {"device": "nDEF", "key": "K="}, "kind": "off", "seq": 1762300800001, "sent": "2026-11-05T12:01:00-05:00",
      "wake": {"to": {"fcm": {"token": "t"}}, "grant": "g", "record": "r"}, "owed": "2026-11-05T12:01:00Z", "revoked": true},
    "s/c3RhcnRlcg": {"app": "coach", "host": "coach.example.ts.net", "kind": "starter", "as": "u9", "seq": 3, "hold": "2026-12-05T00:00:00Z"}
  },
  "writes": {"left": 4321, "day": 20397, "for": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", "computers": 3,
    "paceAt": "2026-11-05T12:00:00Z", "paceLeft": 4400, "ownerAt": "2026-11-05T12:00:00Z", "guestAt": "2026-11-05T11:45:00Z"},
  "seq": 1762300800002,
  "rebuilding": {"until": "2026-11-06T12:00:00Z", "slots": {"m/c2xvdA": true}, "bodies": {"b/Zm9vYmFyYmF6": true}}
}`

// Whatever mailbox.json holds, the mailbox opens; what it opened it saves, and opening
// that again reads the same; and the pace's budget on the writes it holds stays within
// them, with the room for other computers counted without overflow.
func FuzzMailboxLedger(f *testing.F) {
	f.Add([]byte(ledgerSeed), uint16(720))
	f.Add([]byte(`{"bodies": {}, "slots": {}, "writes": {"left": 4800, "day": 20397, "computers": 10, "paceLeft": 4800}}`), uint16(0))
	f.Add([]byte(`{"writes": {"left": 2147483647, "day": 20397, "computers": 2147483647, "paceLeft": 2147483648}}`), uint16(1439))
	f.Add([]byte(`{"writes": {"left": 0, "day": 20397, "computers": 0, "paceAt": "0001-01-01T00:00:00Z"}}`), uint16(1))
	f.Add([]byte(`{"writes": {"left": 100, "day": 20397, "computers": 1, "paceAt": "2025-11-06T00:00:00Z", "paceLeft": 100}}`), uint16(1430))
	f.Add([]byte(`{"slots": {"m/x": {"sent": "9999-12-31T23:59:59-23:59", "seq": 9223372036854775807}}}`), uint16(5))
	f.Add([]byte(`{"rebuilding": {"slots": null}}`), uint16(5))
	f.Add([]byte(`not json`), uint16(5))
	log.SetOutput(io.Discard) // the damaged ledger's line
	f.Cleanup(func() { log.SetOutput(os.Stderr) })
	f.Add([]byte(``), uint16(5))
	f.Fuzz(func(t *testing.T, data []byte, minute uint16) {
		dir := t.TempDir()
		path := filepath.Join(dir, "mailbox.json")
		if err := os.WriteFile(path, data, 0o600); err != nil {
			t.Fatal(err)
		}
		start := time.Now()
		box, err := openMailbox(dir)
		if err != nil {
			t.Fatalf("openMailbox: %v", err)
		}
		rec := box.ledger.Read()
		// Commit is what every PUT waits on: a ledger that opened and can't be saved holds
		// the mailbox up for good.
		if err := box.ledger.Commit(func(*mailbox.Record) {}); err != nil {
			t.Fatalf("a ledger that opened can't be saved: %v\n%q", err, data)
		}
		again, err := openMailbox(dir)
		if err != nil {
			t.Fatalf("reopening: %v", err)
		}
		first, err1 := json.Marshal(rec)
		second, err2 := json.Marshal(again.ledger.Read())
		if err1 != nil || err2 != nil || !bytes.Equal(first, second) {
			t.Fatalf("saved and opened again, the ledger changed (%v, %v):\n%s\n%s", err1, err2, first, second)
		}
		if again.seq != box.seq {
			t.Errorf("seq %d became %d", box.seq, again.seq)
		}
		if _, err := os.Stat(path + ".damaged"); err == nil {
			if again.ledger.Read().Rebuilding == nil {
				t.Errorf("a damaged ledger started over without rebuilding")
			}
		}

		// The budget on the writes it holds, on their day.
		w := rec.Writes
		if w.Day < 0 || w.Day > 2_900_000 { // within time.Time's Unix range for any minute of it
			return
		}
		now := time.Unix(w.Day*86_400, 0).UTC().Add(time.Duration(minute%1440) * time.Minute)
		box.writes.For = proofSum("proof")
		box.heard = true // the start's first answer dated the relay's clock (see knowsLocked)
		budget, left, floors, known := box.budget(mailbox.RelayDate(now), "proof")
		if !known || left != w.Left {
			t.Fatalf("on its day, the ledger's writes weren't known: %v, %d", known, left)
		}
		// In the pace the ledger reached, the next day's first too (see nowLocked).
		paces := int(dayEnd(box.nowLocked(mailbox.RelayDate(now))).Sub(box.writes.PaceAt) / mailboxPace)
		if paces < 1 || paces > 96 {
			t.Fatalf("%d paces to 00:00 at %s from %s", paces, now, box.writes.PaceAt)
		}
		// The connector writes Left and Computers within 2^31 (see push.Relay.Put), PaceLeft
		// at most Left+1 and PaceRefused counting up from 0; past that the file was edited by
		// hand.
		if w.Left < 0 || w.Left > math.MaxInt32 || w.Computers < 0 || w.Computers > math.MaxInt32 || box.writes.PaceLeft < 0 || box.writes.PaceLeft > math.MaxInt32+1 ||
			box.writes.PaceRefused < 0 || box.writes.PaceRefused > math.MaxInt32 {
			return
		}
		room := new(big.Int).Mul(big.NewInt(int64(4*paces)), big.NewInt(int64(max(w.Computers-1, 0))))
		if floors != (room.Cmp(big.NewInt(int64(w.Left))) < 0) {
			t.Errorf("floors %v, with room %s for %d writes left", floors, room, w.Left)
		}
		if budget > w.Left {
			t.Errorf("a pace's budget of %d is past the day's %d writes left (pace began at %d, %d computers, %d paces)", budget, w.Left, box.writes.PaceLeft, w.Computers, paces)
		}
		if took := time.Since(start); took > 10*time.Second {
			t.Errorf("took %s", took)
		}
	})
}

// Whatever pilot-light.json holds, an uninstall's stop reads it without failing, stops each
// watch once and never under an empty proof, and carries the stored purchase's pass only
// under that purchase's proof.
func FuzzSavedWatch(f *testing.F) {
	f.Add([]byte(`{"proof": "play:tok", "pass": "AAAAAAAAAAAAAAAAAAAAAA", "connector": "c1", "watched": "play:tok", "unanswered": {"proof": "play:old", "at": "2026-11-05T12:00:00Z", "to": ["apns:ab"]}}`))
	f.Add([]byte(`{"proof": "apple:jws", "connector": "c1", "watched": "apple:jws", "unanswered": {"proof": "apple:jws"}}`))
	f.Add([]byte(`{"proof": "apple:jws", "pass": 5, "connector": "c1", "watched": "apple:jws"}`))
	f.Add([]byte(`{"unanswered": {"proof": ""}}`))
	f.Add([]byte(`{"proof": "a", "Proof": "b", "pass": "p"}`))
	f.Fuzz(func(t *testing.T, data []byte) {
		dir := t.TempDir()
		if err := os.WriteFile(pilotPath(dir), data, 0o600); err != nil {
			t.Fatal(err)
		}
		proofs, _, relay, err := savedWatch(dir)
		if err != nil {
			t.Fatalf("savedWatch: %v", err)
		}
		if relay == nil || relay.Pass == nil {
			t.Fatalf("no relay or pass")
		}
		for i, p := range proofs {
			if slices.Contains(proofs[:i], p) {
				t.Errorf("stops %q twice: %q", p, proofs)
			}
		}
		st := salvagePilot(data)
		var whole pilotState
		if json.Unmarshal(data, &whole) == nil {
			st = whole
		}
		for _, p := range append(proofs, "other:proof", "") {
			if pass := relay.Pass(p); pass != "" && p != st.Proof {
				t.Errorf("a check-in under %q carries the pass %q of %q", p, pass, st.Proof)
			}
		}
	})
}

// The Fetch Metadata gate the admin API and the app's own paths go through: whatever the
// headers, a browser's request another site's page sent, one it can read the answer of,
// never passes, and neither does a Host other than the node's name.
func FuzzCheckRequest(f *testing.F) {
	f.Add("GET", "coach.example.ts.net", "same-origin", "cors", "empty", "")
	f.Add("POST", "coach.example.ts.net", "cross-site", "no-cors", "empty", "https://evil.example")
	f.Add("GET", "coach.example.ts.net", "cross-site", "navigate", "document", "")
	f.Add("POST", "coach.example.ts.net:443", "", "", "", "https://COACH.example.ts.net")
	f.Add("GET", "COACH.EXAMPLE.TS.NET.", "same-site", "cors", "empty", "https://other.example.ts.net")
	f.Add("GET", "coach.example.ts.net", "", "", "", "null")
	const name = "coach.example.ts.net"
	n := &appNode{dnsName: name}
	f.Fuzz(func(t *testing.T, method, host, site, mode, dest, origin string) {
		r, err := http.NewRequest(http.MethodGet, "https://"+name+"/__ovenlight/admin/apps", nil)
		if err != nil {
			t.Fatal(err)
		}
		r.Method, r.Host = method, host
		for k, v := range map[string]string{"Sec-Fetch-Site": site, "Sec-Fetch-Mode": mode, "Sec-Fetch-Dest": dest, "Origin": origin} {
			if v != "" {
				r.Header.Set(k, v)
			}
		}
		got, status, _ := n.checkRequest(r)
		if status != 0 {
			return
		}
		if !sameHost(host, name) || got != name {
			t.Errorf("Host %q passed for %s as %q", host, name, got)
		}
		switch site {
		case "cross-site", "same-site":
			if mode != "navigate" || dest != "document" || method != http.MethodGet && method != http.MethodHead {
				t.Errorf("a %s %s %s/%s request passed", site, method, mode, dest)
			}
		case "":
			if origin != "" && !bytes.EqualFold([]byte(origin), []byte("https://"+name)) {
				t.Errorf("Origin %q passed for %s", origin, name)
			}
		}
	})
}

// Whatever sharing.json and groups.json hold, a state that loads saves and loads the same,
// with no group link open that someone the owner removed joined with: loading closes them
// all, so closing again finds none.
func FuzzSharingState(f *testing.F) {
	f.Add([]byte(`{"invites": [{"id": "i1", "to": "Sam", "person": "p1", "app": "coach", "state": "sent", "created": "2026-11-05T12:00:00Z", "expires": "2026-11-12T12:00:00Z"}],
"guests": [{"deviceId": "n1", "person": "p2", "name": "Ana", "app": "coach", "inviteId": "g1", "claimedAt": "2026-11-05T12:00:00Z", "removedWhy": "removed by the owner"}], "feedback": [], "openedSince": "2026-10-01T00:00:00Z"}`),
		[]byte(`{"groups": [{"id": "g1", "app": "coach", "state": "sent", "group": true, "reusable": true}], "signed": ["i1"]}`))
	f.Add([]byte(`{"invites": null, "guests": [{"inviteId": "g1", "removedWhy": "left"}]}`), []byte(`{"groups": [{"id": "g1", "state": "sent", "group": true}, {"id": "g1", "state": "sent"}]}`))
	f.Add([]byte(``), []byte(``))
	f.Fuzz(func(t *testing.T, sharingData, groupsData []byte) {
		dir := t.TempDir()
		path := sharingPath(dir)
		for p, data := range map[string][]byte{path: sharingData, groupsPath(path): groupsData} {
			if len(data) > 0 {
				if err := os.WriteFile(p, data, 0o600); err != nil {
					t.Fatal(err)
				}
			}
		}
		st, err := loadSharingState(path)
		if err != nil {
			return
		}
		sh := &sharing{path: path, st: st}
		if err := sh.saveLocked(); err != nil {
			t.Fatalf("a state that loaded can't be saved: %v", err)
		}
		again, err := loadSharingState(path)
		if err != nil {
			t.Fatalf("loading what was saved: %v", err)
		}
		type all struct {
			State  sharingState
			Groups []Invite
			Signed []bool
		}
		view := func(st sharingState) []byte {
			a := all{State: st, Groups: st.Groups}
			if len(a.Groups) == 0 {
				a.Groups = nil // groups.json says [] for none
			}
			for _, inv := range st.Invites {
				a.Signed = append(a.Signed, inv.Signed)
			}
			b, _ := json.Marshal(a)
			return b
		}
		if a, b := view(st), view(again); !bytes.Equal(a, b) {
			t.Fatalf("saved and loaded again, sharing changed:\n%s\n%s", a, b)
		}
		if closed := again.closeRejoinable(); len(closed) > 0 {
			t.Errorf("loading left %d group links open that a removed guest joined with", len(closed))
		}
	})
}
