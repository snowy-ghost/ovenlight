package main

import (
	"bytes"
	"cmp"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/mailbox"
	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi/tsapitest"
	"github.com/snowy-ghost/ovenlight/connector/seal"
	"tailscale.com/ipn/ipnstate"
)

// fakeRefunds is the box writes a purchase is given back a day, as the relay's REFUNDS
// (relay src/purchase.ts): one refused stale or busy before it stored anything, or whose
// reservation threw. Past it, those stay charged.
const fakeRefunds = 5_000

// fakeRelay stands in for Pilot Light's relay: it records what it's sent, refuses 400 a
// send, wake or check-in with an item that carries no grant, answers each message or wake
// whose grant is in notAllowed not_allowed, and each to a token in results with that
// result (sent for the rest), names the down messages whose grant is in notAllowed as
// such and those to tokens in sleepRefused as refused, watching only while one is
// neither, and refuses everything while refuse is set.
type fakeRelay struct {
	*httptest.Server
	mu           sync.Mutex
	requests     []relayCall
	results      map[string]push.Result
	sleepRefused map[string]bool
	notAllowed   map[string]bool // grants no phone allows
	refuse       *push.Error
	// box is the mailbox's objects, by kind/name, with each manifest's seq, and indexed
	// the last index's, by connector, as each connector's box keeps it.
	box     map[string][]byte
	seqs    map[string]int64
	indexed map[string]int64
	// owners is the connector each object's name is bound to, by kind/name: its first
	// writer's, as the relay's box reserves it, so another's PUT there is not_yours and an
	// index deletes only its own connector's.
	owners map[string]string
	// putHook, when set, runs as a box PUT arrives, with the proof and the object it
	// carries, before the relay answers it. indexHook, when set, runs as an index arrives,
	// before the relay applies it.
	putHook   func(name, proof string, object []byte)
	indexHook func()
	// refuseFor, when set, refuses each request it answers an error for, by path, and
	// cuts the connection for errCut.
	refuseFor func(path string) *push.Error
	// refusePut, when set, refuses each box PUT it answers an error for, by name and the
	// object it carries.
	refusePut func(name string, object []byte) *push.Error
	// refuseAdmitted, when set, refuses each box PUT the relay admitted it answers an error
	// for, by name, after the admission charged the day's write, as the relay's box answers
	// busy (relay src/index.ts, store: admit, then reserve).
	refuseAdmitted func(name string) *push.Error
	// delivered is how many answers reached the connector: every one but those cut or lost.
	delivered int
	// room, when set, is the bytes the box has left: a body larger is refused over_quota.
	room int
	// beatReply, when set, rewrites each check-in's answer before it goes.
	beatReply func(reply map[string]any)
	// lose, when set, stores each box PUT and then cuts the connection, as when the
	// answer is lost on its way back.
	lose bool
	// A box GET is answered as the relay's fetchObject does (relay src/index.ts): 404 to
	// any User-Agent but exactly Ovenlight, for a missing object and for a starter in held,
	// as the purge holds one, and the stored bytes otherwise. It goes by refuse and
	// refuseRead alone, and is kept in reads, by name, never in requests. refuseRead, when
	// set, answers each read it returns an error for with that error, or cuts the
	// connection for errCut, as when the read fails or its answer is lost.
	held       map[string]bool
	refuseRead func(name string) *push.Error
	reads      []string
	// storeThen, when set, has each box PUT it answers an error for land, then answers that
	// error, as the relay's may after its store took the object: a 5xx other than busy,
	// since busy means the box wrote nothing.
	storeThen func(name string) *push.Error
	// indexThen, when set, has each index it answers an error for applied, then answers
	// that error, or cuts the connection for errCut, as when the answer is lost.
	indexThen func() *push.Error
	// spent, when set, is whether the daily pool a request's path spends is spent but for
	// the room the relay keeps for revocations: whatever else would spend it is 429 (see
	// keptFor), and a box PUT kept for one is past the day's writes.
	spent func(path string) bool
	// writes is the purchase's writes a day, by the UTC day of date, or 100,000 unset: each
	// box PUT spends one, those past it are 429 until the day ends but for the 1,000 kept
	// for revocations (keep, when set), and each answers how many are left and the day, as
	// the relay does.
	// wrote is what each day spent, kept what it spent past its writes, and writers the
	// connectors that wrote in it, which each answer counts as the purchase's computers.
	// refunds is the writes each day gave back, a box PUT refused stale or busy before
	// storing or whose reservation threw, at most fakeRefunds a day and only while that day
	// is the relay's today (relay src/purchase.ts, refundWrite).
	writes  int
	keep    int
	wrote   map[time.Time]int
	kept    map[time.Time]int
	refunds map[time.Time]int
	writers map[time.Time]map[string]bool
	// issued, when set for an APNs token, is whether it was issued for the sandbox: a push
	// to it through the other environment comes back gone, as APNs answers BadDeviceToken.
	issued map[string]bool
	// until is when each proof's purchase counts, which every answer under it adds, and
	// replaced the newer proof the relay holds for a proof, which answers under it add.
	until    map[string]time.Time
	replaced map[string]string
	// passes is the pass check-ins under each proof answer, as the relay answers a Play
	// purchase's.
	passes map[string]string
	// alertedAt, when set, is the relay's alertedAt on every check-in, empty or not, and
	// stop it takes, until one echoes it, as the relay answers it. lostAnswers is how many
	// more check-ins and stops it takes and then cuts the connection for, as when the
	// answer is lost on its way back.
	alertedAt   int64
	lostAnswers int
	// date, when set, is the relay's clock, which every answer carries as its Date. With
	// none, every answer is dated by the clock that admits it (see now), as the relay's
	// are. undated drops the Date, as a proxy may, so the connector's own clock stands in
	// for the relay's. boot, when set,
	// is the computer's time since boot, by which the connector moves the last Date on
	// until the next (see pilot.relayNowLocked). dated is the latest the connector's
	// reading of the relay's clock reached where it can begin a pace (boxRound.store and
	// budget), at a copy's or starter's write or a day's first answer: the Date the answer
	// carried, or the last one before it moved on by boot as the request came. pacing is
	// whether the box PUT being answered is a copy's or starter's write, as putHook says.
	// last and lastBoot are the last Date and boot as it came, zero once the connector
	// starts again, and day is the relay day the last box PUT's answer carried.
	date        func() time.Time
	undated     bool
	boot        func() time.Duration
	dated, last time.Time
	lastBoot    time.Duration
	high        time.Time // the latest Date any answer carried
	pacing      bool
	day         int64
	// answers, when set, is what a box PUT's answer leaves out, as an older relay does:
	// "computers" answers writes and day alone, "writes" answers {}.
	answers string
	// now, with no date, is the relay's clock: in a scene, the computer's but for the
	// changes made to it (see testClock).
	now func() time.Time
}

type relayCall struct {
	Path    string
	Body    map[string]any
	Seq     string // a box PUT's Ovenlight-Seq
	Expires string // a starter PUT's Ovenlight-Expires
	// Connector is its Ovenlight-Connector.
	Connector string
}

func newFakeRelay(t *testing.T) *fakeRelay {
	f := &fakeRelay{results: map[string]push.Result{}, sleepRefused: map[string]bool{}, notAllowed: map[string]bool{}, box: map[string][]byte{}, seqs: map[string]int64{},
		indexed: map[string]int64{}, writers: map[time.Time]map[string]bool{}, owners: map[string]string{}, until: map[string]time.Time{}, replaced: map[string]string{}, passes: map[string]string{}}
	result := func(m any) push.Result {
		if f.notAllowed[grantOf(m)] {
			return push.Result{Status: push.StatusNotAllowed}
		}
		apns, _ := m.(map[string]any)["to"].(map[string]any)["apns"].(map[string]any)
		if sandbox, ok := f.issued[tokenOf(m)]; ok && apns["sandbox"] != sandbox {
			return push.Result{Status: push.StatusGone}
		}
		if res, ok := f.results[tokenOf(m)]; ok {
			return res
		}
		return push.Result{Status: push.StatusSent}
	}
	inner := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// The relay admits a box PUT on its headers, before the body comes, so the day it's
		// charged to and what's left are as of then, before putHook takes upload time.
		clock := time.Now
		f.mu.Lock()
		hook, indexHook := f.putHook, f.indexHook
		if f.date != nil {
			clock = f.date
		} else if f.now != nil {
			clock = f.now
		}
		admitted := clock()
		f.mu.Unlock()
		raw, _ := io.ReadAll(r.Body)
		if name, ok := strings.CutPrefix(r.URL.Path, "/v1/box/"); ok && hook != nil && r.Method == http.MethodPut {
			proof, _ := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
			hook(name, proof, raw)
		}
		if r.URL.Path == "/v1/box/index" && indexHook != nil {
			indexHook()
		}
		var body map[string]any
		json.Unmarshal(raw, &body)
		f.mu.Lock()
		defer f.mu.Unlock()
		if name, ok := strings.CutPrefix(r.URL.Path, "/v1/box/"); ok && r.Method == http.MethodGet {
			f.reads = append(f.reads, name)
			e := f.refuse
			if f.refuseRead != nil && e == nil {
				e = f.refuseRead(name)
			}
			if e == errCut {
				panic(http.ErrAbortHandler)
			}
			object, ok := f.box[name]
			if e == nil && (r.Header.Get("User-Agent") != "Ovenlight" || !ok || f.held[name]) {
				e = &push.Error{Status: http.StatusNotFound, Code: "not_found"}
			}
			if e != nil {
				w.WriteHeader(e.Status)
				json.NewEncoder(w).Encode(map[string]string{"error": e.Message, "code": e.Code})
				return
			}
			w.Header().Set("Content-Type", "application/octet-stream")
			w.Write(object)
			return
		}
		f.requests = append(f.requests, relayCall{r.URL.Path, body, r.Header.Get("Ovenlight-Seq"), r.Header.Get("Ovenlight-Expires"), r.Header.Get("Ovenlight-Connector")})
		e := f.refuse
		if f.refuseFor != nil && e == nil {
			e = f.refuseFor(r.URL.Path)
		}
		if name, ok := strings.CutPrefix(r.URL.Path, "/v1/box/"); ok && f.refusePut != nil && e == nil && r.Method == http.MethodPut {
			e = f.refusePut(name, raw)
		}
		conn := r.Header.Get("Ovenlight-Connector")
		if items, _ := cmp.Or(body["messages"], body["devices"], body["down"]).([]any); e == nil && slices.ContainsFunc(items, func(m any) bool { return grantOf(m) == "" }) {
			e = &push.Error{Status: http.StatusBadRequest, Code: "bad_request"}
		}
		if f.spent != nil && e == nil && f.spent(r.URL.Path) && !keptFor(r, raw, body) {
			e = &push.Error{Status: http.StatusTooManyRequests, Code: push.CodeRateLimited, RetryAfter: 30 * time.Minute}
		}
		left, relayDay, computers := -1, int64(0), 0
		refund := func() {} // gives back an admitted box PUT that wrote nothing
		if e == nil && r.Method == http.MethodPut && strings.HasPrefix(r.URL.Path, "/v1/box/") {
			day, writes := admitted.UTC().Truncate(24*time.Hour), cmp.Or(f.writes, 100_000)
			if f.wrote == nil {
				f.wrote, f.kept = map[time.Time]int{}, map[time.Time]int{}
			}
			if f.refunds == nil {
				f.refunds = map[time.Time]int{}
			}
			past := f.wrote[day] >= writes || f.spent != nil && f.spent(r.URL.Path)
			if past && (!keptFor(r, raw, body) || f.kept[day] >= cmp.Or(f.keep, 1_000)) {
				e = &push.Error{Status: http.StatusTooManyRequests, Code: push.CodeRateLimited, RetryAfter: day.Add(24 * time.Hour).Sub(admitted)}
			} else {
				f.wrote[day]++
				if past {
					f.kept[day]++
				}
				// The day it was admitted on takes it back, kept room too when it was past the
				// day's writes, while that day is still the relay's and has refunds left (relay
				// src/purchase.ts, refundWrite). The answer's writes left stay as admitted.
				refund = func() {
					if f.refunds[day] < fakeRefunds && clock().UTC().Truncate(24*time.Hour).Equal(day) {
						f.refunds[day]++
						f.wrote[day]--
						if past {
							f.kept[day]--
						}
					}
				}
				if f.writers[day] == nil {
					f.writers[day] = map[string]bool{}
				}
				f.writers[day][conn] = true
				left, relayDay, computers = max(writes-f.wrote[day], 0), day.Unix()/86_400, len(f.writers[day])
				if past {
					left = 0
				}
				// The box reserves the name only after the admission, so it answers busy, then
				// not_yours, on a write already charged (relay src/box.ts, reserve).
				name := strings.TrimPrefix(r.URL.Path, "/v1/box/")
				// One refused busy goes back; over_quota and not_yours stay charged (relay
				// src/index.ts, store's refund).
				if f.refuseAdmitted != nil && e == nil {
					if e = f.refuseAdmitted(name); e != nil && e.Code == push.CodeBusy {
						refund()
					}
				}
				if e == nil && f.owners[name] != "" && f.owners[name] != conn {
					e = &push.Error{Status: http.StatusForbidden, Code: push.CodeNotYours}
				}
			}
		}
		if e == errCut {
			panic(http.ErrAbortHandler)
		}
		if e != nil {
			if e.RetryAfter > 0 {
				// Whole seconds, rounded up as the relay does (relay src/purchase.ts)
				w.Header().Set("Retry-After", fmt.Sprint(int((e.RetryAfter+time.Second-1)/time.Second)))
			}
			w.WriteHeader(e.Status)
			json.NewEncoder(w).Encode(map[string]string{"error": e.Message, "code": e.Code})
			return
		}
		switch r.URL.Path {
		case "/v1/send":
			var results []push.Result
			for _, m := range body["messages"].([]any) {
				results = append(results, result(m))
			}
			json.NewEncoder(w).Encode(map[string]any{"results": results})
		case "/v1/heartbeat":
			down := body["down"].([]any)
			var refused, notAllowed []int
			for i, m := range down {
				switch {
				case f.notAllowed[grantOf(m)]:
					notAllowed = append(notAllowed, i)
				case f.sleepRefused[tokenOf(m)]:
					refused = append(refused, i)
				}
			}
			reply := map[string]any{"watching": len(down) > len(refused)+len(notAllowed)}
			if refused != nil {
				reply["refused"] = refused
			}
			if notAllowed != nil {
				reply["notAllowed"] = notAllowed
			}
			if f.beatReply != nil {
				f.beatReply(reply)
			}
			f.answerAlert(body, reply)
			json.NewEncoder(w).Encode(reply)
		case "/v1/heartbeat/stop":
			reply := map[string]any{"watching": false}
			f.answerAlert(body, reply)
			json.NewEncoder(w).Encode(reply)
		case "/v1/box/index":
			// The relay reads at most 4 MiB of names, as many as the objects it holds.
			if len(body["names"].([]any)) > maxBoxObjects {
				w.WriteHeader(http.StatusBadRequest)
				w.Write([]byte(`{"error": "The body is too large.", "code": "bad_request"}`))
				return
			}
			// One whose seq isn't above the last applied's changes nothing, as the relay's.
			if seq, err := strconv.ParseInt(r.Header.Get("Ovenlight-Seq"), 10, 64); err == nil {
				if seq <= f.indexed[conn] {
					w.WriteHeader(http.StatusConflict)
					w.Write([]byte(`{"error": "stale", "code": "stale"}`))
					return
				}
				f.indexed[conn] = seq
			}
			missing := []string{}
			listed := map[string]bool{}
			for _, name := range body["names"].([]any) {
				listed[name.(string)] = true
				if _, ok := f.box[name.(string)]; !ok {
					missing = append(missing, name.(string))
				}
			}
			for name := range f.box {
				if !listed[name] && f.owners[name] == conn {
					delete(f.box, name)
					delete(f.seqs, name)
					delete(f.owners, name)
				}
			}
			if f.indexThen != nil {
				if e := f.indexThen(); e == errCut {
					panic(http.ErrAbortHandler)
				} else if e != nil {
					w.WriteHeader(e.Status)
					json.NewEncoder(w).Encode(map[string]string{"error": e.Message, "code": e.Code})
					return
				}
			}
			json.NewEncoder(w).Encode(map[string]any{"missing": missing})
		case "/v1/wake":
			var results []push.Result
			for _, d := range body["devices"].([]any) {
				results = append(results, result(d))
			}
			json.NewEncoder(w).Encode(map[string]any{"results": results})
		default:
			if name, ok := strings.CutPrefix(r.URL.Path, "/v1/box/"); ok && r.Method == http.MethodPut {
				if f.room > 0 && strings.HasPrefix(name, push.BoxBody+"/") && len(raw) > f.room {
					w.WriteHeader(http.StatusForbidden)
					w.Write([]byte(`{"error": "full", "code": "over_quota"}`))
					return
				}
				// A manifest's seq, or a starter's when it sends one, must pass the one held: a
				// stale answer names the held one and gives its write back (relay src/box.ts,
				// reserve; src/index.ts, store).
				if seq, err := strconv.ParseInt(r.Header.Get("Ovenlight-Seq"), 10, 64); err == nil {
					if seq <= f.seqs[name] {
						refund()
						w.WriteHeader(http.StatusConflict)
						fmt.Fprintf(w, `{"error": "stale", "code": "stale", "seq": %d}`, f.seqs[name])
						return
					}
					f.seqs[name] = seq
				}
				f.box[name], f.owners[name] = raw, conn
				if f.lose {
					panic(http.ErrAbortHandler)
				}
				if f.storeThen != nil {
					if e := f.storeThen(name); e != nil {
						w.WriteHeader(e.Status)
						json.NewEncoder(w).Encode(map[string]string{"error": e.Message, "code": e.Code})
						return
					}
				}
				reply := map[string]any{}
				if left >= 0 && f.answers != "writes" {
					reply["writes"], reply["day"] = left, relayDay
					if f.answers != "computers" {
						reply["computers"] = computers
					}
				}
				json.NewEncoder(w).Encode(reply)
				return
			}
			w.Write([]byte("{}"))
		}
	})
	// Every answer the relay takes adds until and any newer proof, as the relay does.
	f.Server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		f.mu.Lock()
		boot := f.boot
		f.pacing = false // until putHook says, as an answer lost before it's recorded leaves it
		f.mu.Unlock()
		var went time.Duration // the computer's time since boot as the request went
		if boot != nil {
			went = boot()
		}
		raw, _ := io.ReadAll(r.Body)
		r.Body = io.NopCloser(bytes.NewReader(raw))
		var sent struct {
			Proof string `json:"proof"`
		}
		json.Unmarshal(raw, &sent)
		if proof, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer "); ok {
			sent.Proof = proof
		}
		rec := httptest.NewRecorder()
		inner.ServeHTTP(rec, r)
		answer := rec.Body.Bytes()
		var reply map[string]any
		if rec.Code == http.StatusOK && json.Unmarshal(answer, &reply) == nil {
			f.mu.Lock()
			if until, ok := f.until[sent.Proof]; ok {
				reply["until"] = until.UTC().Format(time.RFC3339Nano)
			}
			if newer := f.replaced[sent.Proof]; newer != "" {
				reply["proof"] = newer
			}
			if pass := f.passes[sent.Proof]; pass != "" && r.URL.Path == "/v1/heartbeat" {
				reply["pass"] = pass
			}
			f.mu.Unlock()
			answer, _ = json.Marshal(reply)
		}
		for name, values := range rec.Header() {
			w.Header()[name] = values
		}
		f.mu.Lock()
		date := f.date
		if date == nil && !f.undated {
			date = f.now
			if date == nil {
				date = time.Now
			}
		}
		f.mu.Unlock()
		w.Header()["Date"] = nil // the server's own, on the real clock
		var dated time.Time
		if date != nil {
			dated = date().UTC().Truncate(time.Second)
			w.Header().Set("Date", dated.Format(http.TimeFormat))
		}
		var booted time.Duration
		if boot != nil {
			booted = boot()
		}
		w.WriteHeader(rec.Code)
		w.Write(answer)
		if r.Method == http.MethodGet {
			return // a read's Date dates nothing for the connector (see push.Relay.Get)
		}
		f.mu.Lock()
		f.delivered++
		put := strings.HasPrefix(r.URL.Path, "/v1/box/") && r.Method == http.MethodPut
		day, carried := reply["day"].(float64)
		first := put && carried && int64(day) != f.day
		if put && carried {
			f.day = int64(day)
		}
		if put && f.pacing || first {
			// The connector sent the request reading the relay's clock as the last Date moved on.
			if moved := f.last.Add(went - f.lastBoot); boot != nil && !f.last.IsZero() && went >= f.lastBoot && moved.After(f.dated) {
				f.dated = moved
			}
			if dated.After(f.dated) {
				f.dated = dated
			}
		}
		if !dated.IsZero() {
			f.last, f.lastBoot = dated, booted
		}
		if dated.After(f.high) {
			f.high = dated
		}
		f.mu.Unlock()
	}))
	t.Cleanup(f.Close)
	return f
}

// The fake relay charges a box PUT to the day it admitted it in, and answers what that
// day has left, though the upload ends in the next, as the relay does.
func TestFakeRelayChargesAtAdmission(t *testing.T) {
	f := newFakeRelay(t)
	clock := &testClock{t: time.Date(2026, 11, 2, 23, 59, 30, 0, time.UTC)}
	before := clock.now().Truncate(24 * time.Hour)
	f.mu.Lock()
	f.date, f.writes, f.wrote, f.kept = clock.now, 2, map[time.Time]int{before: 1}, map[time.Time]int{}
	f.putHook = func(string, string, []byte) { clock.add(2 * time.Minute) }
	f.mu.Unlock()
	left, day, _, err := (&push.Relay{Base: f.URL}).Put(context.Background(), "proof", "conn", push.BoxBody, "x", []byte("body"), 0, time.Time{})
	if err != nil {
		t.Fatal(err)
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if left != 0 || day != before.Unix()/86_400 || f.wrote[before.Add(24*time.Hour)] != 0 {
		t.Errorf("a PUT admitted before 00:00 UTC and uploaded after: %d left on day %d, %d charged to the next", left, day, f.wrote[before.Add(24*time.Hour)])
	}
}

// keptFor is whether the relay lets the request in on the room it keeps for revocations
// once the day's pools are spent: a manifest or starter of at most a KiB, or a wake whose
// every device carries a record. An index has none. Sends and heartbeats spend pools of their
// own.
func keptFor(r *http.Request, raw []byte, body map[string]any) bool {
	switch {
	case r.URL.Path == "/v1/wake":
		return !slices.ContainsFunc(body["devices"].([]any), func(d any) bool { record, _ := d.(map[string]any)["record"].(string); return record == "" })
	case strings.HasPrefix(r.URL.Path, "/v1/box/"):
		kind, _, _ := strings.Cut(strings.TrimPrefix(r.URL.Path, "/v1/box/"), "/")
		return (kind == push.BoxManifest || kind == push.BoxStarter) && len(raw) <= 1<<10
	}
	return true
}

// errCut is refuseFor's answer for a request whose connection breaks.
var errCut = &push.Error{}

// tokenOf is a message's APNs token, or its FCM token or installation ID.
func tokenOf(m any) string {
	to, _ := m.(map[string]any)["to"].(map[string]any)
	for _, transport := range to {
		fields, _ := transport.(map[string]any)
		if fid, ok := fields["fid"].(string); ok {
			return fid
		}
		token, _ := fields["token"].(string)
		return token
	}
	return ""
}

// grantOf is a message's or a wake's grant.
func grantOf(m any) string {
	grant, _ := m.(map[string]any)["grant"].(string)
	return grant
}

// answerAlert puts alertedAt on reply, or forgets it if body echoes it, and loses the
// answer while lostAnswers is set. f.mu is held.
func (f *fakeRelay) answerAlert(body map[string]any, reply map[string]any) {
	if heard, _ := body["alertedAt"].(float64); f.alertedAt != 0 && int64(heard) == f.alertedAt {
		f.alertedAt = 0
	} else if f.alertedAt != 0 {
		reply["alertedAt"] = f.alertedAt
	}
	if f.lostAnswers > 0 {
		f.lostAnswers--
		panic(http.ErrAbortHandler)
	}
}

func (f *fakeRelay) setGone(token string) { f.setResult(token, push.Result{Status: push.StatusGone}) }

func (f *fakeRelay) setResult(token string, res push.Result) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.results[token] = res
}

func (f *fakeRelay) setRefuse(e *push.Error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.refuse = e
}

func (f *fakeRelay) calls(path string) []relayCall {
	f.mu.Lock()
	defer f.mu.Unlock()
	var out []relayCall
	for _, c := range f.requests {
		if c.Path == path {
			out = append(out, c)
		}
	}
	return out
}

// testClock is the clock the daemon's Pilot Light reads, and the time since boot, which
// a sleep moves on as it does the wall clock, but a change of the wall clock doesn't.
// stepped is how far the changes moved the wall clock, which the relay's doesn't follow.
type testClock struct {
	mu      sync.Mutex
	t       time.Time
	boot    time.Duration
	stepped time.Duration
}

func (c *testClock) now() time.Time { c.mu.Lock(); defer c.mu.Unlock(); return c.t }

// relay is the relay's clock: the wall clock but for its changes.
func (c *testClock) relay() time.Time { c.mu.Lock(); defer c.mu.Unlock(); return c.t.Add(-c.stepped) }

func (c *testClock) sinceBoot() time.Duration { c.mu.Lock(); defer c.mu.Unlock(); return c.boot }

// add moves time on by d, as awake or asleep. step sets the wall clock d on.
func (c *testClock) add(d time.Duration) {
	c.mu.Lock()
	c.t, c.boot = c.t.Add(d), c.boot+d
	c.mu.Unlock()
}
func (c *testClock) step(d time.Duration) {
	c.mu.Lock()
	c.t, c.stepped = c.t.Add(d), c.stepped+d
	c.mu.Unlock()
}

// pilotDaemon is testDaemon with Pilot Light, against a fake relay, on a fixed clock.
func pilotDaemon(t *testing.T) (*daemon, *fakeRelay, *testClock) {
	t.Helper()
	d, _ := testDaemon(t)
	d.nodes["coach"].setOwner(d.cfg.Owner)
	d.loaded = true
	relay := newFakeRelay(t)
	clock := &testClock{t: wireT0, boot: time.Hour}
	d.pilot.relay.Base, d.pilot.now, d.pilot.wake.boot = relay.URL, clock.now, clock.sinceBoot
	relay.now = clock.relay
	// A new state folder's ledger starts over, Rebuilding: these start from one that settled.
	d.pilot.box.ledger.Edit(func(f *mailbox.Record) { f.Rebuilding = nil })
	return d, relay, clock
}

// device is a phone's push key, APNs token, and push grant for the app, which the relay
// allows unless it's in notAllowed.
type device struct {
	priv  []byte
	key   string
	token string
	grant string
}

func newDevice(t *testing.T, token string) device {
	t.Helper()
	priv, pub, err := seal.NewPushKey()
	if err != nil {
		t.Fatal(err)
	}
	return device{priv, base64.StdEncoding.EncodeToString(pub), strings.Repeat(token, 64/len(token)), base64.RawURLEncoding.EncodeToString([]byte(rand.Text())[:16])}
}

// register posts a device's registration to the node as who.
func register(n *appNode, who Identity, body string) *httptest.ResponseRecorder {
	whoIsAs(n, who)
	rec := httptest.NewRecorder()
	n.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "https://coach.tail1.ts.net"+pushPath, strings.NewReader(body)))
	return rec
}

// body is an iPhone's registration: alerts while the app's notifications are on, and
// wakes and the sleep alert always.
func (dv device) body(alerts bool) string {
	return fmt.Sprintf(`{"key": %q, "to": %s, "grant": %q, "alerts": %v, "wakes": true, "sleep": true}`, dv.key, dv.to(), dv.grant, alerts)
}

func (dv device) to() string {
	return fmt.Sprintf(`{"apns": {"token": %q, "sandbox": true}}`, dv.token)
}

func (dv device) address() *push.Address {
	return &push.Address{APNs: &push.APNs{Token: dv.token, Sandbox: true}}
}

// signedTransaction is a StoreKit signed transaction as the connector reads it. Only the
// relay checks the signature, so this one has none worth the name.
func signedTransaction(product string, expires time.Time) string {
	payload := fmt.Sprintf(`{"productId": %q, "originalTransactionId": "2000000001", "environment": "Sandbox", "expiresDate": %d}`,
		product, expires.UnixMilli())
	return "apple:eyJhbGciOiJFUzI1NiJ9." + base64.RawURLEncoding.EncodeToString([]byte(payload)) + ".c2ln"
}

const monthly = "com.snowyghost.ovenlight.pilotlight.monthly"

// claimSam invites Sam to coach and claims the invite from Sam's phone.
func claimSam(t *testing.T, d *daemon) string {
	t.Helper()
	res, err := d.createInvite(guestRef{To: "Sam"}, "coach", "terminal", false)
	if err != nil {
		t.Fatal(err)
	}
	link, _ := parseInviteLink(res.Link)
	if code, out := claim(t, d, samDev, link.Key); code != 200 {
		t.Fatalf("claim: %d %v", code, out)
	}
	waitFor(t, func() bool { return keyDeleted(d, res.Invite.ID) }, "the spent key to be deleted")
	return "guest:" + res.Invite.Person
}

func TestPushRegistration(t *testing.T) {
	d, _, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")

	if rec := register(n, ownerID, phone.body(true)); rec.Code != 200 {
		t.Fatalf("owner: %d %s", rec.Code, rec.Body)
	}
	regs := d.pilot.reg.All()
	if len(regs) != 1 || !regs[0].Owner || regs[0].UserID != "alex@example.com" || regs[0].Device != "nMBP" || !reflect.DeepEqual(regs[0].To, phone.address()) ||
		!regs[0].Alerts || !regs[0].Wakes || !regs[0].Sleep || regs[0].App != "coach" {
		t.Fatalf("registrations = %+v", regs)
	}
	// Ovenlight registers again each time it starts: the same registration isn't rewritten
	// within the day.
	clock.add(time.Hour)
	register(n, ownerID, phone.body(true))
	if got := d.pilot.reg.All(); !got[0].Updated.Equal(wireT0) {
		t.Fatalf("an unchanged registration was rewritten: %v", got[0].Updated)
	}

	sam := claimSam(t, d)
	tablet := newDevice(t, "b2")
	if rec := register(n, samDev, tablet.body(true)); rec.Code != 200 {
		t.Fatalf("guest: %d %s", rec.Code, rec.Body)
	}
	// Only the owner takes the sleep alert.
	if got := d.pilot.reg.For("coach", func(r push.Registration) bool { return !r.Owner }); len(got) != 1 || got[0].UserID != sam || got[0].Device != "nSam" || got[0].Sleep {
		t.Fatalf("guest registrations = %+v", got)
	}
	// A phone with no push address registers its key alone, for copies.
	clock.add(time.Minute)
	if rec := register(n, samDev, `{"key": "`+tablet.key+`", "alerts": true, "wakes": true}`); rec.Code != 200 {
		t.Fatalf("no address: %d %s", rec.Code, rec.Body)
	}
	if got := d.pilot.reg.For("coach", func(r push.Registration) bool { return !r.Owner }); len(got) != 1 || got[0].To != nil || got[0].Key != tablet.key {
		t.Fatalf("with no address = %+v", got)
	}

	for _, body := range []string{
		`{"key": "short", "to": ` + phone.to() + `}`,
		`{"to": ` + phone.to() + `}`,
		`{"key": "` + phone.key + `", "to": {"apns": {"token": "nothex"}}}`,
		`{"key": "` + phone.key + `", "to": {"apns": {"token": "` + strings.ToUpper(phone.token) + `"}}}`,
		`{"key": "` + phone.key + `", "to": {"fcm": {"fid": "x"}}}`,
		`{"key": "` + phone.key + `", "to": {}}`,
		`{"remove": true}`,
		`not json`,
	} {
		if rec := register(n, ownerID, body); rec.Code != 400 || rec.Header().Get("Ovenlight-Error") != codeBadRequest {
			t.Errorf("%s: %d %s", body, rec.Code, rec.Body)
		}
	}
	whoIsAs(n, ownerID)
	rec := httptest.NewRecorder()
	n.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "https://coach.tail1.ts.net"+pushPath, nil))
	if rec.Code != http.StatusMethodNotAllowed {
		t.Errorf("GET: %d", rec.Code)
	}
	// A device that isn't a guest of the app never gets this far.
	if rec := register(n, kimDev, newDevice(t, "c3").body(true)); rec.Code != http.StatusForbidden {
		t.Errorf("a stranger registered: %d", rec.Code)
	}

	if rec := register(n, samDev, tablet.body(false)); rec.Code != 200 {
		t.Fatalf("turning off: %d", rec.Code)
	}
	if got := d.pilot.reg.For("coach", func(r push.Registration) bool { return !r.Owner }); len(got) != 1 || got[0].Alerts || !got[0].Wakes {
		t.Fatalf("after turning alerts off, the device stays, with wakes: %+v", got)
	}

	// A web page, even the app's own, can't register a device: its script could send
	// someone's notifications to a device of its choosing.
	for _, header := range []string{"Origin", "Sec-Fetch-Site"} {
		whoIsAs(n, ownerID)
		req := httptest.NewRequest(http.MethodPost, "https://coach.tail1.ts.net"+pushPath, strings.NewReader(newDevice(t, "d4").body(true)))
		req.Header.Set(header, map[string]string{"Origin": "https://coach.tail1.ts.net", "Sec-Fetch-Site": "same-origin"}[header])
		rec := httptest.NewRecorder()
		n.ServeHTTP(rec, req)
		if rec.Code != http.StatusForbidden {
			t.Errorf("a page's request with %s registered: %d", header, rec.Code)
		}
	}
	if got := d.pilot.reg.For("coach", func(r push.Registration) bool { return r.Key == newDevice(t, "d4").key }); len(got) != 0 {
		t.Fatalf("a page's registration was kept: %+v", got)
	}
}

// An unchanged registration is written again once a day has passed since it was saved, so
// its date is never more than a day before the phone last registered.
func TestPushRegistrationWrittenAgainADayOn(t *testing.T) {
	d, _, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	register(n, ownerID, phone.body(true))
	clock.add(24 * time.Hour)
	if rec := register(n, ownerID, phone.body(true)); rec.Code != 200 {
		t.Fatalf("registering again a day on: %d %s", rec.Code, rec.Body)
	}
	if got := d.pilot.reg.All(); len(got) != 1 || !got[0].Updated.Equal(wireT0.Add(24*time.Hour)) {
		t.Fatalf("an unchanged registration a day old wasn't written again: %+v", got)
	}
}

// fcmToken is an FCM registration token as Firebase makes them, mixed case.
const fcmToken = "eXaMpLe_Token:APA91bH-x.y" + "ZZ_yy-0123456789abcdefABCDEF"

// toOf is a relay message's address, as JSON.
func toOf(m any) string {
	out, _ := json.Marshal(m.(map[string]any)["to"])
	return string(out)
}

// An Android phone registers its FCM token as its address, which every send passes to
// the relay as given: alerts and the sleep alert, beside an iPhone's APNs token.
func TestFCMRegistration(t *testing.T) {
	d, relay, _ := pilotDaemon(t)
	n := d.nodes["coach"]
	iphone, pixel := newDevice(t, "a1"), newDevice(t, "b2")
	fcmTo := `{"fcm":{"token":"` + fcmToken + `"}}`
	as := func(device string) Identity { who := ownerID; who.DeviceID = device; return who }
	register(n, ownerID, iphone.body(true))
	if rec := register(n, as("nPixel"), `{"key": "`+pixel.key+`", "to": `+fcmTo+`, "grant": "`+pixel.grant+`", "alerts": true, "wakes": true, "sleep": true}`); rec.Code != 200 {
		t.Fatalf("FCM: %d %s", rec.Code, rec.Body)
	}
	again, err := push.OpenRegistry(filepath.Join(d.stateDir, "push.json"))
	if err != nil {
		t.Fatal(err)
	}
	got := again.For("coach", func(r push.Registration) bool { return r.Device == "nPixel" })
	if len(got) != 1 || got[0].To.FCM == nil || got[0].To.FCM.Token != fcmToken || got[0].To.ID() != "fcm:"+fcmToken {
		t.Fatalf("stored = %+v", got)
	}
	for _, bad := range []string{fcmToken[:31], fcmToken + "/", fcmToken + " ", strings.Repeat("a", 4097)} {
		body := `{"key": "` + pixel.key + `", "to": {"fcm": {"token": "` + bad + `"}}, "alerts": true}`
		if rec := register(n, as("nPixel"), body); rec.Code != 400 || !strings.Contains(rec.Body.String(), "fcm") {
			t.Errorf("token %.40q: %d %s", bad, rec.Code, rec.Body)
		}
	}
	if rec := register(n, as("nPixel"), `{"key": "`+pixel.key+`", "to": {"fcm": {"token": "`+fcmToken+`"}, "apns": {"token": "`+iphone.token+`", "sandbox": true}}}`); rec.Code != 400 {
		t.Errorf("two transports: %d %s", rec.Code, rec.Body)
	}

	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	if sent, err := d.notify(t.Context(), "coach", nil, true, "Hi", "", ""); err != nil || sent.Devices != 2 {
		t.Fatalf("notify: %+v, %v", sent, err)
	}
	byTo := map[string]string{}
	for _, m := range relay.calls("/v1/send")[0].Body["messages"].([]any) {
		byTo[toOf(m)] = m.(map[string]any)["sealed"].(string)
	}
	var msg push.AppMessage
	openMessage(t, iphone, byTo[`{"apns":{"sandbox":true,"token":"`+iphone.token+`"}}`], &msg)
	openMessage(t, pixel, byTo[fcmTo], &msg)
	if len(byTo) != 2 || msg.Title != "Hi" {
		t.Fatalf("sent to %v", byTo)
	}

	d.heartbeat()
	down := map[string]string{}
	for _, m := range relay.calls("/v1/heartbeat")[0].Body["down"].([]any) {
		down[toOf(m)] = m.(map[string]any)["sealed"].(string)
	}
	var alert push.DownMessage
	openMessage(t, pixel, down[fcmTo], &alert)
	if len(down) != 2 || alert.Kind != "down" {
		t.Fatalf("the sleep alert went to %v", down)
	}

	// A token FCM no longer takes is forgotten by its address.
	relay.setResult(fcmToken, push.Result{Status: push.StatusGone})
	d.notify(t.Context(), "coach", nil, true, "Again", "", "")
	if got := d.pilot.reg.For("coach", func(r push.Registration) bool { return r.To != nil && r.To.FCM != nil }); len(got) != 0 {
		t.Fatalf("after gone: %+v", got)
	}
}

// An address comes with the push grant the relay confirmed the phone allows there, or
// the registration is refused. A grant with no address isn't kept.
func TestPushRegistrationNeedsAGrant(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	n := d.nodes["coach"]
	phone, tablet := newDevice(t, "a1"), newDevice(t, "b2")
	for _, grant := range []string{"", `, "grant": ""`, `, "grant": "short"`, `, "grant": "` + phone.grant + `=="`,
		`, "grant": "` + base64.RawURLEncoding.EncodeToString(make([]byte, 32)) + `"`,
		`, "grant": "AAAAAAAAAAAAAAAAAAAAAB"`, // 16 bytes, not as base64url writes them
		// Decoding skips line breaks, which the relay refuses.
		`, "grant": "` + phone.grant[:12] + `\n` + phone.grant[12:] + `"`, `, "grant": "` + phone.grant + `\n"`, `, "grant": "` + phone.grant + `\r"`,
	} {
		body := `{"key": "` + phone.key + `", "to": ` + phone.to() + grant + `, "alerts": true}`
		if rec := register(n, ownerID, body); rec.Code != 400 || rec.Header().Get("Ovenlight-Error") != codeBadRequest || !strings.Contains(rec.Body.String(), "grant") {
			t.Errorf("%s: %d %s", body, rec.Code, rec.Body)
		}
	}
	if regs := d.pilot.reg.All(); len(regs) != 0 {
		t.Fatalf("kept without a grant: %+v", regs)
	}
	if rec := register(n, ownerID, phone.body(true)); rec.Code != 200 {
		t.Fatalf("with a grant: %d %s", rec.Code, rec.Body)
	}
	if regs := d.pilot.reg.All(); len(regs) != 1 || regs[0].Grant != phone.grant {
		t.Fatalf("registrations = %+v", regs)
	}
	ipad := ownerID
	ipad.DeviceID = "nIPad"
	if rec := register(n, ipad, `{"key": "`+tablet.key+`", "grant": "`+tablet.grant+`", "wakes": true}`); rec.Code != 200 {
		t.Fatalf("a grant with no address: %d %s", rec.Code, rec.Body)
	}
	if got := d.pilot.reg.For("coach", func(r push.Registration) bool { return r.Device == "nIPad" }); len(got) != 1 || got[0].Grant != "" {
		t.Fatalf("a grant with no address = %+v", got)
	}
}

// Each push carries its registration's grant, which the relay checks: a notification,
// the sleep alert's down messages and the all-clear.
func TestPushesCarryTheirGrant(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	phone := newDevice(t, "a1")
	register(d.nodes["coach"], ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	grants := func(path, field string) (out []string) {
		for _, c := range relay.calls(path) {
			for _, m := range c.Body[field].([]any) {
				out = append(out, grantOf(m))
			}
		}
		return out
	}
	if sent, err := d.notify(t.Context(), "coach", nil, true, "Hi", "", ""); err != nil || sent.Devices != 1 {
		t.Fatalf("notify: %+v, %v", sent, err)
	}
	if got := grants("/v1/send", "messages"); !slices.Equal(got, []string{phone.grant}) {
		t.Errorf("the notification's grants: %q", got)
	}
	d.heartbeat()
	if got := grants("/v1/heartbeat", "down"); !slices.Equal(got, []string{phone.grant}) {
		t.Errorf("the down messages' grants: %q", got)
	}
	relay.mu.Lock()
	relay.alertedAt = wireT0.Unix() + 600
	relay.mu.Unlock()
	clock.add(heartbeatEvery)
	d.heartbeat()
	d.allClear(t.Context())
	if got := grants("/v1/send", "messages"); !slices.Equal(got, []string{phone.grant, phone.grant}) {
		t.Errorf("the notification's and the all-clear's grants: %q", got)
	}
}

// A push the relay answers not_allowed, a notification's or a down message's at
// check-in, takes the address from the registrations holding its grant, and only from
// them: each keeps its key, so its copies still go, and the phone registers again once
// the relay allows it.
func TestNotAllowedDropsOnlyItsGrant(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	as := func(device string) Identity { who := ownerID; who.DeviceID = device; return who }
	phone, tablet, pixel := newDevice(t, "a1"), newDevice(t, "b2"), newDevice(t, "c3")
	register(n, ownerID, phone.body(true))
	register(n, as("nIPad"), tablet.body(true))
	register(n, as("nPixel"), pixel.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	addressed := func() (out []string) {
		for _, reg := range d.pilot.reg.All() {
			if reg.To != nil {
				out = append(out, reg.Device)
			}
		}
		return out
	}

	relay.mu.Lock()
	relay.notAllowed[tablet.grant] = true
	relay.mu.Unlock()
	if sent, err := d.notify(t.Context(), "coach", nil, true, "Hi", "", ""); err != nil || sent.Devices != 2 {
		t.Fatalf("notify: %+v, %v", sent, err)
	}
	if got := addressed(); !slices.Equal(got, []string{"nMBP", "nPixel"}) {
		t.Fatalf("after a notification's not_allowed, addresses for %v", got)
	}
	if regs := d.pilot.reg.All(); len(regs) != 3 || regs[1].Key != tablet.key || regs[1].Grant != "" {
		t.Fatalf("the tablet's registration: %+v", regs)
	}

	relay.mu.Lock()
	relay.notAllowed[phone.grant] = true
	relay.mu.Unlock()
	d.heartbeat()
	if got := addressed(); !slices.Equal(got, []string{"nPixel"}) {
		t.Fatalf("after a check-in's not_allowed, addresses for %v", got)
	}
	if got := d.pilot.st.AlertTo; !slices.Equal(got, []string{pixel.address().ID()}) {
		t.Errorf("the alert goes to %v", got)
	}

	// Allowed again, the phone registers its address once more.
	clock.add(time.Minute)
	register(n, ownerID, phone.body(true))
	if got := addressed(); !slices.Equal(got, []string{"nPixel", "nMBP"}) {
		t.Fatalf("after registering again, addresses for %v", got)
	}
}

// A check-in's not_allowed for one of a phone's grants brings the next check-in at the
// relay's one-a-minute floor, with the phone's other grant, though another phone keeps
// the watch armed: the phone isn't left off the sleep watch until the regular check-in.
func TestCheckInNotAllowedTriesThePhonesOtherGrant(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	addApp(d, App{Name: "Notes", Slug: "notes", Port: 4318})
	d.nodes["notes"].setOwner(d.cfg.Owner)
	viaIPad := ownerID
	viaIPad.DeviceID = "nIPad"
	phoneB, tablet := newDevice(t, "a1"), newDevice(t, "b2")
	phoneA := phoneB
	phoneA.grant = newDevice(t, "c3").grant
	register(d.nodes["coach"], ownerID, phoneB.body(true))
	register(d.nodes["coach"], viaIPad, tablet.body(true))
	clock.add(time.Minute)
	notes := d.nodes["notes"]
	whoIsAs(notes, ownerID)
	rec := httptest.NewRecorder()
	notes.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "https://notes.tail1.ts.net"+pushPath, strings.NewReader(phoneA.body(true)))) // the phone's latest
	if rec.Code != 200 {
		t.Fatalf("notes: %d %s", rec.Code, rec.Body)
	}
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	relay.mu.Lock()
	relay.notAllowed[phoneA.grant] = true
	relay.mu.Unlock()
	d.heartbeat()
	clock.add(61 * time.Second)
	d.heartbeat()
	beats := relay.calls("/v1/heartbeat")
	if len(beats) != 2 {
		t.Fatalf("%d check-ins a minute on", len(beats))
	}
	var grants []string
	for _, m := range beats[1].Body["down"].([]any) {
		if tokenOf(m) == phoneB.token {
			grants = append(grants, grantOf(m))
		}
	}
	if !slices.Equal(grants, []string{phoneB.grant}) {
		t.Errorf("the second check-in's grants for the phone: %q", grants)
	}
}

// The registration's answer says whether the phone's address would be used: Pilot Light
// on this computer, and an alert or a wake for this registration.
func TestPushReplySaysWhetherAnAddressIsUsed(t *testing.T) {
	d, _, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	phone, tablet := newDevice(t, "a1"), newDevice(t, "b2")
	keepWarm := func(mode string) {
		app := n.App()
		app.KeepWarm = mode
		n.setApp(app)
	}
	reply := func(who Identity, body string) string {
		t.Helper()
		rec := register(n, who, body)
		if rec.Code != 200 {
			t.Fatalf("%s: %d %s", body, rec.Code, rec.Body)
		}
		return strings.TrimSpace(rec.Body.String())
	}
	reg := func(dv device, alerts, wakes, sleep bool) string {
		return fmt.Sprintf(`{"key": %q, "alerts": %v, "wakes": %v, "sleep": %v}`, dv.key, alerts, wakes, sleep)
	}
	answer := func(notifies, push bool) string { return fmt.Sprintf(`{"notifies":%v,"push":%v}`, notifies, push) }
	claimSam(t, d)
	keepWarm(keepWarmOff)
	if got := reply(ownerID, phone.body(true)); got != answer(false, false) {
		t.Errorf("without Pilot Light: %s", got)
	}
	proof := signedTransaction(monthly, wireT0.Add(30*24*time.Hour))
	d.pilot.setProof(proof)
	for _, c := range []struct {
		name     string
		keepWarm string
		sleepOff bool // this computer's sleep alert
		who      Identity
		body     string
		wantPush bool
	}{
		{"alerts on", keepWarmOff, false, ownerID, reg(phone, true, true, false), true},
		{"alerts off and no copies", keepWarmOff, false, ownerID, reg(phone, false, true, false), false},
		{"the owner's sleep alert", keepWarmOff, false, ownerID, reg(phone, false, false, true), true},
		{"the owner's sleep alone, with the sleep alert off", keepWarmOff, true, ownerID, reg(phone, false, false, true), false},
		{"alerts on, with the sleep alert off", keepWarmOff, true, ownerID, reg(phone, true, false, true), true},
		{"the owner's copies", keepWarmOwner, false, ownerID, reg(phone, false, true, false), true},
		{"copies but no wakes", keepWarmOwner, false, ownerID, reg(phone, false, false, false), false},
		{"a guest's sleep, which only the owner takes", keepWarmOwner, false, samDev, reg(tablet, false, true, true), false},
		{"a guest, with Keep Warm for the owner alone", keepWarmOwner, false, samDev, reg(tablet, false, true, false), false},
		{"a guest with mailbox copies", keepWarmEveryone, false, samDev, reg(tablet, false, true, false), true},
		{"a guest's alerts", keepWarmOff, false, samDev, reg(tablet, true, false, false), true},
	} {
		keepWarm(c.keepWarm)
		setAlerts(d.pilot, !c.sleepOff)
		if got := reply(c.who, c.body); got != answer(true, c.wantPush) {
			t.Errorf("%s: %s", c.name, got)
		}
	}
	// A purchase the relay turned down still notifies for refusedWhile from its first
	// refusal, so the phones keep their addresses through a refusal that clears, and
	// not after.
	d.pilot.paid(proof, &push.Error{Status: 402, Code: push.CodeNotSubscribed})
	clock.add(refusedWhile - time.Minute)
	if got := reply(ownerID, reg(phone, true, true, true)); got != answer(true, true) {
		t.Errorf("a refusal under refusedWhile old: %s", got)
	}
	clock.add(time.Minute)
	if got := reply(ownerID, reg(phone, true, true, true)); got != answer(false, false) {
		t.Errorf("a refusal refusedWhile old: %s", got)
	}
	if got := reply(ownerID, `{"key": "`+phone.key+`", "remove": true}`); got != `{}` {
		t.Errorf("removal: %s", got)
	}
}

// Turning an app's notifications off reaches the registration whichever tailnet device
// made it: a phone reaches a connector as Ovenlight's node or the Tailscale app's.
func TestTurningOffReachesTheRegistrationByKey(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	viaVPN := ownerID
	viaVPN.DeviceID = "nVPN"
	register(n, viaVPN, phone.body(true))
	register(n, ownerID, phone.body(false))
	regs := d.pilot.reg.All()
	if len(regs) != 1 || regs[0].Alerts || regs[0].Device != "nMBP" {
		t.Fatalf("registrations = %+v", regs)
	}
}

// A removal that forgets nothing, which any guest can send in a loop, brings no mailbox
// round and no check-in, and nor does a guest's registration and its removal before a
// round: the mailbox finds what changed at its next tick. Only a device's first request
// since the start brings a round, as the tailnet's word that its copy may go (see
// sharing.doubted).
func TestRegistrationPokes(t *testing.T) {
	d, _, clock := pilotDaemon(t)
	n, p := d.nodes["coach"], d.pilot
	sam := samDevAfterClaim(t, d)
	register(n, ownerID, newDevice(t, "a1").body(true))
	p.setProof("play:mine")
	remove := func(who Identity, dv device) {
		t.Helper()
		if rec := register(n, who, fmt.Sprintf(`{"key": %q, "remove": true}`, dv.key)); rec.Code != 200 {
			t.Fatalf("removal: %d %s", rec.Code, rec.Body)
		}
	}
	select {
	case <-p.box.poke:
	default:
	}
	remove(sam, newDevice(t, "b2"))
	select {
	case <-p.box.poke:
	default:
		t.Fatal("the guest device's first request since the start brought no round")
	}
	d.mailboxRound()
	backstop := clock.now().Add(mailboxBackstop)
	poked := func() (beat, box bool) {
		select {
		case <-p.poke:
			beat = true
		default:
		}
		select {
		case <-p.box.poke:
			box = true
		default:
		}
		return p.dirty.Swap(false) || beat, box
	}
	poked()
	for range 50 {
		remove(sam, newDevice(t, "b2"))
	}
	if beat, box := poked(); beat || box || !d.nextRound(clock.now()).Equal(backstop) {
		t.Fatalf("no-op removals: check-in %v, round %v, next round %v", beat, box, d.nextRound(clock.now()))
	}

	tablet := newDevice(t, "b2")
	register(n, sam, tablet.body(true))
	clock.add(30 * time.Second)
	register(n, sam, tablet.body(false))
	clock.add(10 * time.Second)
	remove(sam, tablet)
	if beat, box := poked(); beat || box || !d.nextRound(clock.now()).Equal(backstop) || len(p.reg.All()) != 1 {
		t.Fatalf("a guest's changes: check-in %v, round %v, next round %v, %d registrations", beat, box, d.nextRound(clock.now()), len(p.reg.All()))
	}
	remove(ownerID, newDevice(t, "a1"))
	if beat, _ := poked(); !beat || len(p.reg.All()) != 0 {
		t.Fatalf("the owner's removal: check-in %v, %d registrations", beat, len(p.reg.All()))
	}
}

// The time the relay was last asked or heard about the purchase is wall time, not a
// monotonic reading that stands still while the computer sleeps, so the weekly recheck
// counts days.
func TestPurchaseHeardIsWallTime(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	d.pilot.now = time.Now
	d.pilot.setProof("play:a")
	d.pilot.askRenewal(t.Context())
	d.pilot.mu.Lock()
	asked := d.pilot.heard
	d.pilot.mu.Unlock()
	if asked.IsZero() || asked != asked.Round(0) {
		t.Errorf("asked at %v", asked)
	}
	d.pilot.answered("play:a", "", time.Time{})
	d.pilot.mu.Lock()
	heard := d.pilot.heard
	d.pilot.mu.Unlock()
	if heard.IsZero() || heard != heard.Round(0) {
		t.Errorf("heard at %v", heard)
	}
}

func TestPilotLightAdminRoutes(t *testing.T) {
	d, relay, _ := pilotDaemon(t)
	n := d.nodes["coach"]
	whoIsAs(n, ownerID)
	view := func(rec *httptest.ResponseRecorder) pilotView {
		t.Helper()
		if rec.Code != 200 {
			t.Fatalf("%d %s", rec.Code, rec.Body)
		}
		var v pilotView
		json.Unmarshal(rec.Body.Bytes(), &v)
		return v
	}
	if v := view(adminCall(n, "GET", "/v1/pilot-light", "")); v.Active || v.Expires != nil || !v.Alerts {
		t.Fatalf("before a purchase: %+v", v)
	}
	put := func(proof string) *httptest.ResponseRecorder {
		return adminCall(n, "PUT", "/v1/pilot-light", fmt.Sprintf(`{"proof": %q}`, proof))
	}
	// A Play proof is kept as given, and shows no expiry until the relay's first answer.
	if v := view(put("play:token-1")); !v.Active || v.Expires != nil || d.pilot.st.Proof != "play:token-1" {
		t.Fatalf("after a purchase: %+v", v)
	}
	if len(relay.requests) != 0 {
		t.Fatalf("asked the relay of the first proof: %+v", relay.requests)
	}
	for _, bad := range []string{"not a proof", "play:", "Play:x", ":x"} {
		if rec := put(bad); rec.Code != 400 {
			t.Fatalf("%q: %d", bad, rec.Code)
		}
	}
	if v := view(adminCall(n, "PUT", "/v1/pilot-light/alerts", `{"on": false}`)); v.Alerts {
		t.Fatalf("alerts off: %+v", v)
	}
	if rec := adminCall(n, "PUT", "/v1/pilot-light/alerts", `{}`); rec.Code != 400 {
		t.Fatalf("alerts without on: %d", rec.Code)
	}
	again, _ := openPilot(d.stateDir)
	if v := again.view(); v.Alerts || !v.Active || again.st.Proof != "play:token-1" || again.st.Connector != d.pilot.st.Connector {
		t.Fatalf("not saved: %+v", again.st)
	}
	if v := view(adminCall(n, "DELETE", "/v1/pilot-light", "")); v.Active || v.Expires != nil {
		t.Fatalf("after forgetting: %+v", v)
	}
	whoIsAs(n, samDev)
	if rec := adminCall(n, "GET", "/v1/pilot-light", ""); rec.Code != http.StatusForbidden {
		t.Fatalf("a guest read Pilot Light: %d", rec.Code)
	}
}

// ovenlight pilot-light gives the computer code once the owner has had Pilot Light, as
// status shows it, on every run: never on a computer with no purchase.
func TestPilotLightShowsTheComputerCode(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	state := serveCLI(t, d)
	saved, err := os.ReadFile(pilotPath(d.stateDir)) // the commands read it where they reach the connector
	if err != nil || os.WriteFile(pilotPath(state), saved, 0o600) != nil {
		t.Fatal(err)
	}
	code := computerCode(d.pilot.st.Connector)
	run := func() string {
		t.Helper()
		out, _, err := captureOutput(t, func() error { return cmdPilotLight([]string{"--config", d.configPath, "--state", state}) })
		if err != nil || code == "" {
			t.Fatalf("%v, code %q", err, code)
		}
		return out
	}
	if out := run(); strings.Contains(out, code) || strings.Contains(out, "Computer code:") {
		t.Errorf("no purchase: %s", out)
	}
	if err := d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour))); err != nil {
		t.Fatal(err)
	}
	for range 2 {
		if out := run(); strings.Count(out, code) != 1 || !strings.Contains(out, "\nComputer code: "+code+". Support asks for it to add this computer to a purchase.\n") {
			t.Errorf("active: %s", out)
		}
	}
}

// The stored proof, a bearer credential, reaches the owner's phones through the admin API
// and nothing an agent on this computer reads: status, the CLI's JSON or the MCP server.
func TestProofOnlyInTheAdminAPI(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	const proof = "play:secret-purchase-token"
	if err := d.pilot.setProof(proof); err != nil {
		t.Fatal(err)
	}
	n := d.nodes["coach"]
	whoIsAs(n, ownerID)
	var admin map[string]any
	if rec := adminCall(n, "GET", "/v1/pilot-light", ""); rec.Code != 200 || json.Unmarshal(rec.Body.Bytes(), &admin) != nil || admin["proof"] != proof {
		t.Fatalf("the admin API: %d %s", rec.Code, rec.Body)
	}

	// A socket path has to be short, shorter than t.TempDir's.
	state, err := os.MkdirTemp("", "ol")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	ln, err := listenControl(socketPath(state))
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go d.serveControl(ln)
	p := &paths{config: d.configPath, state: state}
	leaks := func(what string, v any) {
		t.Helper()
		out, err := json.Marshal(v)
		if err != nil || strings.Contains(string(out), "secret-purchase-token") || !strings.Contains(string(out), `"active":true`) {
			t.Errorf("%s: %s, %v", what, out, err)
		}
	}
	status, err := collectStatus(p, plain)
	if err != nil {
		t.Fatal(err)
	}
	leaks("status", status)
	reply, err := callDaemonWith(state, controlRequest{Cmd: "pilot-light"}, 15*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	leaks("pilot-light --json", reply.PilotLight)
	mcp, err := callTool("status", json.RawMessage(`{}`), p)
	if err != nil {
		t.Fatal(err)
	}
	leaks("the MCP status tool", mcp)
}

// What the connector shows of a purchase, and which proof it keeps, come from the relay:
// until when each counts, and the newer proof it holds for a replaced one.
func TestProofsComeFromTheRelay(t *testing.T) {
	d, relay, _ := pilotDaemon(t)
	n := d.nodes["coach"]
	register(n, ownerID, newDevice(t, "a1").body(true))
	whoIsAs(n, ownerID)
	put := func(proof string) pilotView {
		t.Helper()
		rec := adminCall(n, "PUT", "/v1/pilot-light", fmt.Sprintf(`{"proof": %q}`, proof))
		var v pilotView
		if rec.Code != 200 || json.Unmarshal(rec.Body.Bytes(), &v) != nil {
			t.Fatalf("PUT %q: %d %s", proof, rec.Code, rec.Body)
		}
		return v
	}
	day := func(n int) time.Time { return wireT0.AddDate(0, 0, n).UTC() }
	setUntil := func(proof string, at time.Time) { relay.mu.Lock(); relay.until[proof] = at; relay.mu.Unlock() }

	// A Play proof is used as given, and shown with the until the relay's answer gives.
	setUntil("play:a", day(30))
	put("play:a")
	if sent, err := d.notify(t.Context(), "coach", nil, true, "Hi", "", ""); err != nil || sent.Devices != 1 {
		t.Fatalf("notify: %+v, %v", sent, err)
	}
	if call := relay.calls("/v1/send")[0]; call.Body["proof"] != "play:a" {
		t.Fatalf("sent under %v", call.Body["proof"])
	}
	if v := d.pilotView(); !v.Active || v.Expires == nil || !v.Expires.Equal(day(30)) {
		t.Fatalf("a Play purchase: %+v", v)
	}
	if v := d.pilotView(); !strings.Contains(pilotLine(&v, d.pilot.now()), "on, this period runs to "+day(30).Local().Format("2 Jan 2006")) {
		t.Errorf("pilot-light says %q", pilotLine(&v, d.pilot.now()))
	}
	again, _ := openPilot(d.stateDir)
	if again.st.Until == nil || !again.st.Until.Equal(mailbox.RelayDate(day(30))) {
		t.Fatalf("until not saved: %+v", again.st)
	}

	// While the stored purchase counts, another leaves it: the owner's phones hand one on
	// only to a computer without Pilot Light. An Apple proof shows the relay's until.
	other := signedTransaction(monthly, day(5)) // its payload says day 5; the relay says day 60
	setUntil(other, day(60))
	if v := put(other); d.pilot.st.Proof != "play:a" || !v.Active || !v.Expires.Equal(day(30)) {
		t.Fatalf("a second purchase replaced one that counts: %+v, %q", v, d.pilot.st.Proof)
	}
	if sends := relay.calls("/v1/send"); len(sends) != 1 {
		t.Fatalf("the PUT asked the relay: %d sends", len(sends))
	}

	// One handed on in place of a purchase the relay turned down takes its place.
	relay.setRefuse(&push.Error{Status: 402, Code: push.CodeNotSubscribed})
	d.notify(t.Context(), "coach", nil, true, "Refused", "", "")
	relay.setRefuse(nil)
	if v := put(other); d.pilot.st.Proof != other || !v.Active {
		t.Fatalf("a refused purchase wasn't replaced: %+v, %q", v, d.pilot.st.Proof)
	}

	// A replaced Play token: the relay's answer under the old one names the new, which
	// takes its place, with its until.
	d.pilot.forgetProof()
	setUntil("play:old", day(20))
	relay.mu.Lock()
	relay.replaced["play:old"] = "play:new"
	relay.mu.Unlock()
	put("play:old")
	d.notify(t.Context(), "coach", nil, true, "Again", "", "")
	if d.pilot.st.Proof != "play:new" || !d.pilot.st.Until.Equal(mailbox.RelayDate(day(20))) {
		t.Fatalf("after the relay's answer: %q until %v", d.pilot.st.Proof, d.pilot.st.Until)
	}
	if sends := relay.calls("/v1/send"); len(sends) == 0 {
		t.Fatal("nothing sent")
	}
	d.notify(t.Context(), "coach", nil, true, "Once more", "", "")
	if sends := relay.calls("/v1/send"); sends[len(sends)-1].Body["proof"] != "play:new" {
		t.Fatalf("sent under %v, not the new token", sends[len(sends)-1].Body["proof"])
	}
}

// openMessage opens what the relay was given for a device.
func openMessage(t *testing.T, dv device, sealed string, into any) {
	t.Helper()
	plain, err := seal.OpenPush(dv.priv, sealed)
	if err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(plain, into); err != nil {
		t.Fatal(err)
	}
}

// Without Pilot Light, a notification counts only where it would have reached a phone: one
// that takes the app's notifications, of someone it's for. Phones send no address to a
// computer without Pilot Light, so none is needed.
func TestNotifyWithoutPilotLightCountsOnlyWhereAPhoneTakesIt(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	n := d.nodes["coach"]
	ctx := t.Context()
	unaddressed := func(dv device, alerts bool) string {
		return fmt.Sprintf(`{"key": %q, "alerts": %v, "wakes": true, "sleep": true}`, dv.key, alerts)
	}
	register(n, ownerID, unaddressed(newDevice(t, "a1"), true))
	sam := claimSam(t, d)
	register(n, samDev, unaddressed(newDevice(t, "b2"), false))
	for _, to := range [][]string{{"guest:nobody"}, {sam}, nil, {"alex@example.com"}} {
		if _, err := d.notify(ctx, "coach", to, to == nil, "Bins", "", ""); !isNotify(err, 402, codeNotSubscribed) {
			t.Fatalf("to %q: %v", to, err)
		}
	}
	if v := d.pilotView(); len(v.Apps) != 1 || v.Apps[0].Refused != 2 {
		t.Errorf("counts: %+v", v.Apps)
	}
}

// Until this start's first guest sync ends, or syncWait passes, a notify a guest the
// tailnet hasn't vouched for yet would miss waits for it, once, and then goes to everyone
// it reaches. One for the owner alone goes at once, and a caller that gives up sends nothing.
func TestANotifyAtTheStartWaitsForTheGuestSync(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	register(n, ownerID, newDevice(t, "a1").body(true))
	claimSam(t, d)
	register(n, samDev, newDevice(t, "b2").body(true))
	res, err := d.createInvite(guestRef{To: "Kim"}, "coach", "terminal", false)
	if err != nil {
		t.Fatal(err)
	}
	link, _ := parseInviteLink(res.Link)
	if code, out := claim(t, d, kimDev, link.Key); code != 200 {
		t.Fatalf("claim: %d %v", code, out)
	}
	register(n, kimDev, newDevice(t, "c3").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	waits, fire := make(chan time.Duration), make(chan time.Time)
	d.after = func(wait time.Duration) <-chan time.Time { waits <- wait; return fire }
	start := func() {
		d.synced, d.started = make(chan struct{}), clock.now()
		d.sh.mu.Lock()
		d.sh.vouched = nil // as a start finds it
		d.sh.mu.Unlock()
		d.sh.vouch(clock.now(), "coach", kimDev.DeviceID)
	}
	type result struct {
		sent int
		err  error
	}
	// waiting starts a notify for everyone and returns once it waits, and how long for.
	waiting := func(ctx context.Context) (chan result, time.Duration) {
		t.Helper()
		done := make(chan result, 1)
		go func() {
			sent, err := d.notify(ctx, "coach", nil, true, "Bins", "", "")
			done <- result{sent.Devices, err}
		}()
		select {
		case wait := <-waits:
			return done, wait
		case r := <-done:
			t.Fatalf("answered without waiting: %d sent, %v", r.sent, r.err)
		}
		return nil, 0
	}
	answer := func(done chan result) result {
		t.Helper()
		select {
		case r := <-done:
			return r
		case <-waits:
			t.Fatal("waited twice")
		}
		return result{}
	}

	start()
	clock.add(10 * time.Second)
	done, wait := waiting(t.Context())
	if wait != syncWait-10*time.Second {
		t.Errorf("waits %v", wait)
	}
	if sent, err := d.notify(t.Context(), "coach", []string{ownerID.Login}, false, "Bins", "", ""); err != nil || sent.Devices != 1 {
		t.Errorf("the owner's alone at the start: %d sent, %v", sent.Devices, err)
	}
	// The timer may fire a hair before the pilot's clock says syncWait is up.
	clock.add(syncWait - 10*time.Second - time.Millisecond)
	fire <- clock.now()
	if r := answer(done); r.err != nil || r.sent != 2 {
		t.Errorf("syncWait on, Sam still doubted: %d sent, %v", r.sent, r.err)
	}

	start()
	done, _ = waiting(t.Context())
	d.sh.vouch(clock.now(), "coach", samDev.DeviceID)
	close(d.synced)
	if r := answer(done); r.err != nil || r.sent != 3 {
		t.Errorf("the sync vouched for Sam: %d sent, %v", r.sent, r.err)
	}

	start()
	ctx, cancel := context.WithCancel(t.Context())
	done, _ = waiting(ctx)
	cancel()
	if r := answer(done); !isNotify(r.err, http.StatusServiceUnavailable, codeUnavailable) || r.sent != 0 {
		t.Errorf("given up: %d sent, %v", r.sent, r.err)
	}
	if sends := relay.calls("/v1/send"); len(sends) != 3 {
		t.Errorf("%d sends", len(sends))
	}
}

func TestNotify(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	ctx := t.Context()
	phone, tablet := newDevice(t, "a1"), newDevice(t, "b2")
	register(n, ownerID, phone.body(true))
	sam := claimSam(t, d)
	register(n, samDev, tablet.body(true))

	if _, err := d.notify(ctx, "coach", nil, true, "Bins", "", ""); !isNotify(err, 402, codeNotSubscribed) {
		t.Fatalf("without Pilot Light: %v", err)
	}
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))

	sent, err := d.notify(ctx, "coach", nil, true, " Bins\x07 tonight ", "Green bin\nout by 8", "/today")
	if err != nil || sent.Devices != 2 {
		t.Fatalf("everyone: %+v, %v", sent, err)
	}
	call := relay.calls("/v1/send")[0]
	if call.Body["proof"] != d.pilot.st.Proof || call.Body["connector"] != d.pilot.st.Connector {
		t.Fatalf("send carried %v", call.Body)
	}
	byToken := map[string]string{}
	for _, m := range call.Body["messages"].([]any) {
		if m.(map[string]any)["to"].(map[string]any)["apns"].(map[string]any)["sandbox"] != true {
			t.Errorf("message %v lost its sandbox", m)
		}
		byToken[tokenOf(m)] = m.(map[string]any)["sealed"].(string)
	}
	var got push.AppMessage
	openMessage(t, tablet, byToken[tablet.token], &got)
	if got.Kind != "app" || got.Host != "coach.tail1.ts.net" || got.App != "Interview Coach" || got.Title != "Bins tonight" ||
		got.Body != "Green bin\nout by 8" || got.Path != "/today" || got.At != wireT0.Unix() || got.ID == "" {
		t.Fatalf("opened %+v", got)
	}
	if _, err := seal.OpenPush(phone.priv, byToken[tablet.token]); err == nil {
		t.Fatal("the owner's key opened Sam's message")
	}

	if sent, err := d.notify(ctx, "coach", []string{sam}, false, "Just you", "", ""); err != nil || sent.Devices != 1 {
		t.Fatalf("to Sam: %+v, %v", sent, err)
	}
	if sent, err := d.notify(ctx, "coach", []string{"ALEX@example.com"}, false, "Just me", "", ""); err != nil || sent.Devices != 1 {
		t.Fatalf("to the owner, in another case: %+v, %v", sent, err)
	}
	if sent, err := d.notify(ctx, "coach", []string{"guest:nobody"}, false, "Nobody", "", ""); err != nil || sent.Devices != 0 {
		t.Fatalf("to nobody registered: %+v, %v", sent, err)
	}
	for _, bad := range []struct{ title, path string }{{"", ""}, {"Hi", "today"}, {"Hi", "//evil.example/"}} {
		if _, err := d.notify(ctx, "coach", nil, true, bad.title, "", bad.path); !isNotify(err, 400, codeBadRequest) {
			t.Errorf("title %q path %q: %v", bad.title, bad.path, err)
		}
	}
	if _, err := d.notify(ctx, "nope", nil, true, "Hi", "", ""); !isNotify(err, 404, codeNotFound) {
		t.Errorf("another app: %v", err)
	}

	// A device stored with a key nothing seals for (before keys were checked) doesn't stop
	// the others, and a device that turned the app off gets nothing.
	old := newDevice(t, "e5")
	d.pilot.reg.Set(push.Registration{App: "coach", Device: "nOld", UserID: "alex@example.com", Owner: true,
		To: old.address(), Grant: old.grant, Key: base64.StdEncoding.EncodeToString(make([]byte, 32)), Alerts: true, Updated: wireT0})
	register(n, samDev, tablet.body(false))
	if sent, err := d.notify(ctx, "coach", nil, true, "Still", "", ""); err != nil || sent.Devices != 1 {
		t.Fatalf("with a bad key and an off device: %+v, %v", sent, err)
	}
	d.pilot.reg.Keep(func(reg push.Registration) bool { return reg.App != "coach" || reg.Device != "nOld" })
	register(n, samDev, tablet.body(true))

	// APNs no longer takes the tablet's token: its registration keeps no address.
	relay.setGone(tablet.token)
	if sent, err := d.notify(ctx, "coach", nil, true, "Again", "", ""); err != nil || sent.Devices != 1 {
		t.Fatalf("with a gone token: %+v, %v", sent, err)
	}
	if regs := d.pilot.reg.All(); len(regs) != 2 || regs[0].Key != phone.key || regs[1].To != nil {
		t.Fatalf("after gone: %+v", regs)
	}

	// The relay refuses: each refusal says what to do.
	relay.setRefuse(&push.Error{Status: 402, Code: push.CodeNotSubscribed, Message: "no"})
	if _, err := d.notify(ctx, "coach", nil, true, "Hi", "", ""); !isNotify(err, 402, codeNotSubscribed) || !strings.Contains(err.Error(), "opening Ovenlight on the phone with the subscription") {
		t.Errorf("refused purchase: %v", err)
	}
	// The refusal is kept until a phone hands the purchase on: notify answers it without
	// asking the relay.
	relay.setRefuse(nil)
	asked := len(relay.calls("/v1/send"))
	clock.add(3 * time.Hour)
	if _, err := d.notify(ctx, "coach", nil, true, "Hi", "", ""); !isNotify(err, 402, codeNotSubscribed) || len(relay.calls("/v1/send")) != asked {
		t.Errorf("a refusal kept: %v, %d sends", err, len(relay.calls("/v1/send"))-asked)
	}
	if v := d.pilotView(); !v.Refused || v.Active || v.Apps[0].Refused != 3 {
		t.Errorf("view after a refusal: %+v", v)
	}
	if proof, _ := d.pilot.current(); d.pilot.setProof(proof) != nil {
		t.Fatal("handing it on again")
	}
	if _, err := d.notify(ctx, "coach", nil, true, "Hi", "", ""); err != nil {
		t.Errorf("asked again after the refusal: %v", err)
	}
	if v := d.pilotView(); v.Refused || !v.Active {
		t.Errorf("view once the relay takes it again: %+v", v)
	}
	relay.setRefuse(&push.Error{Status: 429, Code: push.CodeRateLimited, Message: "slow", RetryAfter: 90 * time.Second})
	var ne *notifyError
	if _, err := d.notify(ctx, "coach", nil, true, "Hi", "", ""); !isNotify(err, 429, codeRateLimited) || !asNotify(err, &ne) || ne.wait != 90*time.Second {
		t.Errorf("relay rate limit: %v", err)
	}
	relay.setRefuse(nil)
	relay.Close()
	if _, err := d.notify(ctx, "coach", nil, true, "Hi", "", ""); !isNotify(err, 503, codeUnavailable) {
		t.Errorf("relay down: %v", err)
	}

	// Past its expiry, a purchase still sends: the relay asks Apple whether it renewed
	// (here it reaches for the relay, which is down). Only no purchase at all is refused
	// here.
	clock.add(90 * 24 * time.Hour)
	if _, err := d.notify(ctx, "coach", nil, true, "Hi", "", ""); !isNotify(err, 503, codeUnavailable) {
		t.Errorf("past the expiry: %v", err)
	}
	d.pilot.forgetProof()
	if _, err := d.notify(ctx, "coach", nil, true, "Hi", "", ""); !isNotify(err, 402, codeNotSubscribed) {
		t.Errorf("no purchase: %v", err)
	}
}

// DC-MB11B-M1 (b): a phone registered before the node was renamed holds the app at the old
// name, and the iPhone's extension drops an app's message under any other
// (PushMessage.swift:240): its notification goes under the old name.
func TestNotifyAfterARenameGoesUnderThePhonesName(t *testing.T) {
	d, relay, _ := pilotDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	if rec := register(n, ownerID, phone.body(true)); rec.Code != 200 {
		t.Fatalf("registering: %d %s", rec.Code, rec.Body)
	}
	nodeUp(n, "coach-2.tail1.ts.net")
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	if sent, err := d.notify(t.Context(), "coach", nil, true, "Bins", "", ""); err != nil || sent.Devices != 1 {
		t.Fatalf("notify: %+v, %v", sent, err)
	}
	var got push.AppMessage
	openMessage(t, phone, relay.calls("/v1/send")[0].Body["messages"].([]any)[0].(map[string]any)["sealed"].(string), &got)
	if got.Host != "coach.tail1.ts.net" {
		t.Errorf("the phone holding coach at coach.tail1.ts.net got its notification under %q, which it drops", got.Host)
	}
}

func isNotify(err error, status int, code string) bool {
	var ne *notifyError
	return asNotify(err, &ne) && ne.status == status && ne.code == code
}

func asNotify(err error, ne **notifyError) bool {
	e, ok := err.(*notifyError)
	*ne = e
	return ok
}

// The owner's phones go first in a notify, so when the relay's 15-phone line is crowded it
// turns guests away before the owner.
func TestNotifyOwnerFirst(t *testing.T) {
	d, relay, _ := pilotDaemon(t)
	n := d.nodes["coach"]
	claimSam(t, d)
	tablet, phone := newDevice(t, "b2"), newDevice(t, "a1")
	register(n, samDev, tablet.body(true))
	register(n, ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	if sent, err := d.notify(t.Context(), "coach", nil, true, "Bins", "", ""); err != nil || sent.Devices != 2 {
		t.Fatalf("%+v, %v", sent, err)
	}
	var tokens []string
	for _, m := range relay.calls("/v1/send")[0].Body["messages"].([]any) {
		tokens = append(tokens, tokenOf(m))
	}
	if !slices.Equal(tokens, []string{phone.token, tablet.token}) {
		t.Errorf("sent the owner's %s", map[bool]string{true: "first", false: "last"}[tokens[0] == phone.token])
	}
}

func TestNotifyLimits(t *testing.T) {
	d, _, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	register(n, ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.pilot.limit = &push.Limiter{PerPerson: 2, PerApp: 10, Window: time.Hour, PerAppDay: 1000}
	for range 2 {
		if _, err := d.notify(t.Context(), "coach", nil, true, "Hi", "", ""); err != nil {
			t.Fatal(err)
		}
	}
	_, err := d.notify(t.Context(), "coach", nil, true, "Hi", "", "")
	var ne *notifyError
	if !isNotify(err, 429, codeRateLimited) || !asNotify(err, &ne) || ne.wait != time.Hour || !strings.Contains(err.Error(), "1 hour") {
		t.Fatalf("over the limit: %v", err)
	}
	clock.add(time.Hour + time.Second)
	if _, err := d.notify(t.Context(), "coach", nil, true, "Hi", "", ""); err != nil {
		t.Fatalf("an hour later: %v", err)
	}
}

// A message counts one for each phone it reaches against the app's day, as the relay
// counts it, and the app past its day hears that it is the day's limit.
func TestNotifyDayCountsPhones(t *testing.T) {
	d, _, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	for i, token := range []string{"a1", "a2", "a3"} {
		register(n, Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nAlex%d", i)}, newDevice(t, token).body(true))
	}
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.pilot.limit = &push.Limiter{PerPerson: 60, PerApp: 600, Window: time.Hour, PerAppDay: 5}
	if sent, err := d.notify(t.Context(), "coach", nil, true, "Hi", "", ""); err != nil || sent.Devices != 3 {
		t.Fatalf("first: %+v, %v", sent, err)
	}
	_, err := d.notify(t.Context(), "coach", nil, true, "Hi", "", "")
	var ne *notifyError
	if !isNotify(err, 429, codeRateLimited) || !asNotify(err, &ne) || ne.wait != 24*time.Hour || !strings.Contains(err.Error(), "as it may in a day; try again in about 24 hours") {
		t.Fatalf("past the day: %v", err)
	}
	// The sentence reads in hours, and the wait stays exact.
	clock.add(10*time.Hour + time.Minute)
	if _, err := d.notify(t.Context(), "coach", nil, true, "Hi", "", ""); !asNotify(err, &ne) || ne.wait != 13*time.Hour+59*time.Minute || !strings.HasSuffix(err.Error(), "try again in about 14 hours") {
		t.Fatalf("later: %v", err)
	}
}

// What the relay refused before counting it, the batch it refused and every batch after
// it, goes back to the app's day. A send the relay may have counted, as one with no
// answer or a 5xx, stays counted.
func TestNotifyDayGivesBackRefusals(t *testing.T) {
	refused := &push.Error{Status: http.StatusTooManyRequests, Code: push.CodeRateLimited, RetryAfter: 30 * time.Second}
	for _, c := range []struct {
		name            string
		phones, counted int                        // counted: the phones of the batches the relay took
		refuse          func(send int) *push.Error // by the send it answers, from 1
		back            bool
	}{
		{"refused at admission", 3, 0, func(int) *push.Error { return refused }, true},
		{"a later batch refused", 2*push.MaxBatch + 1, push.MaxBatch, func(send int) *push.Error { return map[int]*push.Error{2: refused}[send] }, true},
		{"no answer", 3, 0, func(int) *push.Error { return errCut }, false},
		{"504 from the edge", 3, 0, func(int) *push.Error { return &push.Error{Status: http.StatusGatewayTimeout} }, false},
	} {
		t.Run(c.name, func(t *testing.T) {
			d, relay, _ := pilotDaemon(t)
			n := d.nodes["coach"]
			for i := range c.phones {
				register(n, Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nAlex%d", i)}, newDevice(t, fmt.Sprintf("%04x", i)).body(true))
			}
			d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
			// Room for what the relay counted and the phones once more.
			d.pilot.limit = &push.Limiter{PerPerson: 60, PerApp: 600, Window: time.Hour, PerAppDay: c.counted + c.phones}
			sends := 0
			relay.mu.Lock()
			relay.refuseFor = func(path string) *push.Error {
				if path != "/v1/send" {
					return nil
				}
				sends++
				return c.refuse(sends)
			}
			relay.mu.Unlock()
			if _, err := d.notify(t.Context(), "coach", nil, true, "Hi", "", ""); err == nil {
				t.Fatal("the refused send succeeded")
			}
			relay.mu.Lock()
			relay.refuseFor = nil
			relay.mu.Unlock()
			_, err := d.notify(t.Context(), "coach", nil, true, "Hi", "", "")
			if c.back && err != nil || !c.back && !strings.Contains(fmt.Sprint(err), "as it may in a day") {
				t.Fatalf("again: %v", err)
			}
		})
	}
}

// A notify whose every phone is past the relay's 15-phone line says so, and how the
// owner makes room, on the command line and to an app that asks over HTTP.
func TestNotifyPastThePhoneLine(t *testing.T) {
	d, relay, _ := pilotDaemon(t)
	phone := newDevice(t, "a1")
	register(d.nodes["coach"], ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	relay.setResult(phone.token, push.Result{Status: push.StatusPhoneLimit})
	d.pilot.tokens["t0k"] = "coach"
	rec := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:1/v1/notify", strings.NewReader(`{"to": "everyone", "title": "Hi"}`))
	req.Header.Set("Authorization", "Bearer t0k")
	d.notifyHandler("127.0.0.1:1").ServeHTTP(rec, req)
	if rec.Code != http.StatusOK || strings.TrimSpace(rec.Body.String()) != `{"devices":0,"phoneLimit":1}` {
		t.Fatalf("POST /v1/notify: %d %s", rec.Code, rec.Body)
	}
	for sent, want := range map[notified]string{
		{PhoneLimit: 1}:                        "Sent to no phone: Pilot Light's limit of 15 phones for this computer is reached, and the phones it's for are past it. " + phoneLineHelp,
		{Devices: 2, PhoneLimit: 1}:            "Sent to 2 phones. Pilot Light's limit of 15 phones for this computer is reached, so 1 more phone didn't get it. " + phoneLineHelp,
		{}:                                     "Sent to no phone. Whoever it's for needs to open the app in Ovenlight once, with Notifications on in the app's menu and in the phone's settings.",
		{Failed: 2}:                            "Sent to no phone. It didn't get through to 2 phones.",
		{Devices: 1, Failed: 1}:                "Sent to 1 phone. It didn't get through to 1 other.",
		{Devices: 3, Failed: 2, PhoneLimit: 1}: "Sent to 3 phones. It didn't get through to 2 others. Pilot Light's limit of 15 phones for this computer is reached, so 1 more phone didn't get it. " + phoneLineHelp,
		{Devices: 1}:                           "Sent to 1 phone.",
	} {
		if got := notifiedLine(sent, false); got != want {
			t.Errorf("%+v:\n got %q\nwant %q", sent, got, want)
		}
	}
	if got := notifiedLine(notified{}, true); !strings.Contains(got, "signed in to two Tailscale accounts") || !strings.Contains(got, "ovenlight doctor") {
		t.Errorf("no phone with two owners: %q", got)
	}
	if got := notifiedLine(notified{Devices: 1}, true); got != "Sent to 1 phone." {
		t.Errorf("a phone with two owners: %q", got)
	}
	if !strings.Contains(phoneLineHelp, "ovenlight revoke <name>") {
		t.Errorf("the line's help doesn't say how to make room: %q", phoneLineHelp)
	}
}

// Removing a guest, or unpublishing their app, forgets their devices' registrations.
// Alerts go only to phones with an address that take them, and the sleep alert only to
// the owner's phones with an address whose own switch says so. The relay's phone line
// counts the alerts it held back, and the owner's phones the sleep alert can't reach
// now, which every check-in says afresh.
func TestWhoGetsWhat(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	ctx := t.Context()
	phone, tablet, android := newDevice(t, "a1"), newDevice(t, "b2"), newDevice(t, "c3")
	as := func(device string) Identity { who := ownerID; who.DeviceID = device; return who }
	register(n, ownerID, phone.body(true))
	register(n, as("nIPad"), `{"key": "`+tablet.key+`", "to": `+tablet.to()+`, "grant": "`+tablet.grant+`", "alerts": false, "wakes": true, "sleep": false}`)
	register(n, as("nPixel"), `{"key": "`+android.key+`", "alerts": true, "wakes": true, "sleep": true}`)
	if len(d.pilot.reg.All()) != 3 {
		t.Fatalf("registrations: %+v", d.pilot.reg.All())
	}
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	if sent, err := d.notify(ctx, "coach", nil, true, "Hi", "", ""); err != nil || sent.Devices != 1 {
		t.Fatalf("notify: %+v, %v", sent, err)
	}
	if msgs := relay.calls("/v1/send")[0].Body["messages"].([]any); len(msgs) != 1 || tokenOf(msgs[0]) != phone.token {
		t.Fatalf("alerts went to %v", msgs)
	}
	d.heartbeat()
	if down := relay.calls("/v1/heartbeat")[0].Body["down"].([]any); len(down) != 1 || tokenOf(down[0]) != phone.token {
		t.Fatalf("the sleep alert went to %v", down)
	}

	relay.setResult(phone.token, push.Result{Status: push.StatusPhoneLimit})
	relay.mu.Lock()
	relay.sleepRefused[phone.token] = true
	relay.mu.Unlock()
	if sent, err := d.notify(ctx, "coach", nil, true, "Hi", "", ""); err != nil || sent != (notified{PhoneLimit: 1}) {
		t.Fatalf("notify past the line: %+v, %v", sent, err)
	}
	for range 2 {
		clock.add(heartbeatEvery)
		d.heartbeat()
	}
	if v := d.pilotView(); v.Apps[0].PhoneLimit != 1 || v.SleepPhoneLimit != 1 {
		t.Fatalf("held back: %d alerts, the sleep alert can't reach %d", v.Apps[0].PhoneLimit, v.SleepPhoneLimit)
	}
	relay.mu.Lock()
	relay.sleepRefused = map[string]bool{}
	relay.mu.Unlock()
	clock.add(time.Hour) // a check-in the line refused whole is sent again hourly
	d.heartbeat()
	if v := d.pilotView(); v.SleepPhoneLimit != 0 {
		t.Fatalf("the line no longer holds the sleep alert, yet: %d", v.SleepPhoneLimit)
	}
}

// TestCheckInCountsEachHeldPhoneOnce: a check-in's answer names each held phone by its
// index in the check-in, and one named twice, or an index it never sent, counts no phone.
func TestCheckInCountsEachHeldPhoneOnce(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	pixel := ownerID
	pixel.DeviceID = "nPixel"
	register(n, ownerID, newDevice(t, "a1").body(true))
	register(n, pixel, newDevice(t, "b2").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	for _, c := range []struct {
		refused, notAllowed []int
		held, to            int
	}{
		{refused: []int{1, 1}, held: 1, to: 1},
		{refused: []int{-1, 2, 9}, notAllowed: []int{7}, held: 0, to: 2},
	} {
		relay.mu.Lock()
		relay.beatReply = func(reply map[string]any) {
			reply["watching"], reply["refused"], reply["notAllowed"] = true, c.refused, c.notAllowed
		}
		relay.mu.Unlock()
		clock.add(heartbeatEvery)
		d.heartbeat()
		d.pilot.mu.Lock()
		held, full, to := d.pilot.sleepHeld, d.pilot.lineFull, len(d.pilot.st.AlertTo)
		d.pilot.mu.Unlock()
		if held != c.held || full != "" || to != c.to {
			t.Errorf("refused %v: %d held, line full %q, alert to %d phones; want %d held, line not full, %d phones", c.refused, held, full, to, c.held, c.to)
		}
	}
}

// A check-in whose every phone is past the relay's 20-phone line is sent again only
// hourly, and at once when the owner's sleep phones change.
func TestSleepAlertPastTheLine(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	as := func(device string) Identity { who := ownerID; who.DeviceID = device; return who }
	phone, pixel := newDevice(t, "a1"), newDevice(t, "b2")
	relay.mu.Lock()
	relay.sleepRefused[phone.token], relay.sleepRefused[pixel.token] = true, true
	relay.mu.Unlock()
	register(n, ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	beats := func() int { return len(relay.calls("/v1/heartbeat")) }
	d.heartbeat()
	if beats() != 1 || d.pilot.st.Watched != "" || d.pilot.view().SleepPhoneLimit != 1 {
		t.Fatalf("%d check-ins, watched %q, %d phones past the line", beats(), d.pilot.st.Watched, d.pilot.view().SleepPhoneLimit)
	}
	for range 59 {
		clock.add(time.Minute)
		d.heartbeat()
	}
	if beats() != 1 {
		t.Fatalf("%d check-ins within the hour", beats())
	}
	clock.add(time.Minute)
	d.heartbeat()
	if beats() != 2 {
		t.Fatal("not sent again an hour on")
	}

	// A new sleep phone checks in at once, then backs off again.
	clock.add(time.Minute)
	register(n, as("nPixel"), pixel.body(true))
	d.heartbeat()
	clock.add(time.Minute)
	d.heartbeat()
	if beats() != 3 {
		t.Fatalf("a new phone: %d check-ins, not 3", beats())
	}
	// And so does a removed one, with nothing else changed.
	d.pilot.reg.Keep(func(reg push.Registration) bool { return reg.App != "coach" || reg.Device != "nPixel" })
	d.pilot.dirty.Store(false)
	d.heartbeat()
	if beats() != 4 {
		t.Fatalf("a removed phone: %d check-ins, not 4", beats())
	}

	// Turning the alert off shows nothing held back at once, and sends no check-in.
	setAlerts(d.pilot, false)
	if held := d.pilot.view().SleepPhoneLimit; held != 0 {
		t.Fatalf("alert off: %d phones past the line", held)
	}
	clock.add(time.Minute)
	d.heartbeat()
	if beats() != 4 || d.pilot.lineFull != "" {
		t.Fatalf("alert off: %d check-ins, line %q", beats(), d.pilot.lineFull)
	}
	// The owner's last sleep phone going clears the count too, with the alert on.
	setAlerts(d.pilot, true)
	clock.add(time.Minute)
	d.heartbeat()
	d.pilot.reg.Keep(func(reg push.Registration) bool { return reg.App != "coach" || reg.Device != ownerID.DeviceID })
	clock.add(time.Minute)
	d.heartbeat()
	if held := d.pilot.view().SleepPhoneLimit; beats() != 5 || held != 0 {
		t.Fatalf("no sleep phone: %d check-ins, %d phones past the line", beats(), held)
	}
}

// A check-in the relay answers 403 not_yours, since another purchase is watching this
// computer, says so and is sent again hourly, until the relay takes one.
func TestSleepAlertWatchedElsewhere(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof("play:mine")
	relay.setRefuse(&push.Error{Status: 403, Code: push.CodeNotYours, Message: "Another purchase watches this connector."})
	beats := func() int { return len(relay.calls("/v1/heartbeat")) }
	d.heartbeat()
	v := d.pilotView()
	if beats() != 1 || !v.SleepWatchedElsewhere || d.pilot.st.Watched != "" {
		t.Fatalf("%d check-ins, view %+v", beats(), v)
	}
	if line := pilotLine(&v, d.pilot.now()); !strings.Contains(line, "another Pilot Light purchase is watching this computer") {
		t.Errorf("pilot-light says %q", line)
	}
	for range 59 {
		clock.add(time.Minute)
		d.heartbeat()
	}
	if beats() != 1 {
		t.Fatalf("%d check-ins within the hour", beats())
	}
	relay.setRefuse(nil)
	clock.add(time.Minute)
	d.heartbeat()
	if v := d.pilotView(); beats() != 2 || v.SleepWatchedElsewhere || d.pilot.st.Watched != "play:mine" {
		t.Fatalf("an hour on: %d check-ins, view %+v, watched %q", beats(), v, d.pilot.st.Watched)
	}
}

func TestSweepPush(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	n := d.nodes["coach"]
	register(n, ownerID, newDevice(t, "a1").body(true))
	sam := claimSam(t, d)
	register(n, samDev, newDevice(t, "b2").body(true))
	if len(d.pilot.reg.All()) != 2 {
		t.Fatal("not registered")
	}
	if _, err := d.revoke(strings.TrimPrefix(sam, "guest:"), "", true); err != nil {
		t.Fatal(err)
	}
	if regs := d.pilot.reg.All(); len(regs) != 1 || !regs[0].Owner {
		t.Fatalf("after removing Sam: %+v", regs)
	}
	unpublish(d)
	d.sweepPush(nil)
	if regs := d.pilot.reg.All(); len(regs) != 0 {
		t.Fatalf("after unpublishing: %+v", regs)
	}
}

// A phone deleted from the tailnet, as the owner deletes a lost one, no longer reaches
// the apps: the guest sync revokes its copies and forgets it. The tailnet's list speaks
// only for the apps whose node it holds, and not for a registration made since it came.
func TestSweepPushDeletedDevice(t *testing.T) {
	d, _, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	register(n, ownerID, phone.body(true))
	register(n, samDevAfterClaim(t, d), newDevice(t, "b2").body(true))
	addApp(d, App{Name: "Notes", Slug: "notes", Port: 4318}) // its node signed in to another tailnet
	notes := d.nodes["notes"]
	notes.setOwner(d.cfg.Owner)
	whoIsAs(notes, ownerID)
	notes.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodPost, "https://notes.tail1.ts.net"+pushPath, strings.NewReader(phone.body(true))))
	d.pilot.setProof("play:mine")
	f := tsapitest.New()
	t.Cleanup(f.Close)
	t.Setenv("OVENLIGHT_DEV", "1") // the fake API is plain http
	if err := tsapi.SaveCredentials(credentialsPath(d.configPath), f.TokenCredentials()); err != nil {
		t.Fatal(err)
	}
	f.Devices = []tsapi.Device{{ID: "c", NodeID: "ncoach", Tags: []string{policy.AppTag("coach")}}, {ID: "s", NodeID: "nSam", Tags: []string{guestTag}, Authorized: true}}
	clock.add(time.Since(clock.now()) + time.Hour)
	register(n, Identity{Login: ownerID.Login, Name: "Alex", DeviceID: "nPixel"}, newDevice(t, "c3").body(true))

	devices := func() []string {
		var left []string
		for _, reg := range d.pilot.reg.All() {
			left = append(left, reg.App+" "+reg.Device)
		}
		slices.Sort(left)
		return left
	}
	d.syncOnce()
	if left := devices(); len(left) != 4 {
		t.Fatalf("registrations after one list: %v", left)
	}
	d.syncOnce()
	if left := devices(); len(left) != 4 {
		t.Fatalf("registrations after a second list seconds later: %v", left)
	}
	advance(d, relistAfter)
	d.syncOnce()
	if want := []string{"coach nPixel", "coach nSam", "notes nMBP"}; !slices.Equal(devices(), want) {
		t.Fatalf("registrations after the second list: %v, want %v", devices(), want)
	}
}

// One list missing a device may be incomplete, so it drops nothing: a registration goes
// when a list relistAfter later lacks its device too, and a device back in between clears
// the note.
func TestSweepPushWaitsForASecondList(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	f := tsapitest.New()
	t.Cleanup(f.Close)
	t.Setenv("OVENLIGHT_DEV", "1") // the fake API is plain http
	if err := tsapi.SaveCredentials(credentialsPath(d.configPath), f.TokenCredentials()); err != nil {
		t.Fatal(err)
	}
	coach := tsapi.Device{ID: "c", NodeID: "ncoach", Tags: []string{policy.AppTag("coach")}}
	phone := tsapi.Device{ID: "1", NodeID: ownerID.DeviceID, User: ownerID.Login, Authorized: true}
	for i, step := range []struct {
		list []tsapi.Device
		kept bool
	}{
		{[]tsapi.Device{coach}, true},        // the first list lacking the phone
		{[]tsapi.Device{coach, phone}, true}, // the phone is back
		{[]tsapi.Device{coach}, true},        // lacking it again is a first list
		{[]tsapi.Device{coach}, false},       // and a second in a row drops it
	} {
		advance(d, relistAfter)
		f.Mu.Lock()
		f.Devices = step.list
		f.Mu.Unlock()
		d.syncOnce()
		if got := len(d.pilot.reg.All()) == 1; got != step.kept {
			t.Fatalf("after list %d: registered = %v, want %v", i+1, got, step.kept)
		}
	}
}

// A start forgets which lists lacked a device: the first list after it lacking an owner's
// phone only notes it, though a list before the start lacked it relistAfter earlier, and
// its registration goes on a list relistAfter after that.
func TestSweepPushWaitsForASecondListAfterAStart(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	f := tsapitest.New()
	t.Cleanup(f.Close)
	t.Setenv("OVENLIGHT_DEV", "1") // the fake API is plain http
	if err := tsapi.SaveCredentials(credentialsPath(d.configPath), f.TokenCredentials()); err != nil {
		t.Fatal(err)
	}
	f.Devices = []tsapi.Device{{ID: "c", NodeID: "ncoach", Tags: []string{policy.AppTag("coach")}}}
	for i, kept := range []bool{true, true, false} {
		if i == 1 {
			restartSync(t, d)
		}
		advance(d, relistAfter)
		d.syncOnce()
		if got := len(d.pilot.reg.All()) == 1; got != kept {
			t.Fatalf("after list %d: registered %v, want %v", i+1, got, kept)
		}
	}
}

// An owner's phone the sweep forgets leaves the sleep alert the relay holds, which names
// the computer and its apps, at the next check-in the relay takes, not the next one due.
func TestSweepPushLeavesTheSleepAlert(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	register(n, ownerID, phone.body(true))
	register(n, Identity{Login: ownerID.Login, Name: "Alex", DeviceID: "nPixel"}, newDevice(t, "b2").body(true))
	d.pilot.setProof("play:mine")
	d.heartbeat()
	d.sweepPush(func(reg push.Registration) bool { return reg.Device != "nPixel" })
	clock.add(time.Minute)
	d.heartbeat()
	beats := relay.calls("/v1/heartbeat")
	if len(beats) != 2 {
		t.Fatalf("check-ins: %d, not 2", len(beats))
	}
	if down := beats[1].Body["down"].([]any); len(down) != 1 || tokenOf(down[0]) != phone.token {
		t.Errorf("the sleep alert after the sweep went to %v", down)
	}
}

func TestSleepAlertHeartbeats(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")

	d.heartbeat()
	if len(relay.calls("/v1/heartbeat")) != 0 {
		t.Fatal("checked in without Pilot Light or an owner's device")
	}
	register(n, ownerID, phone.body(true))
	register(n, samDevAfterClaim(t, d), newDevice(t, "b2").body(true)) // a guest's device takes no sleep alert
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.heartbeat()
	beats := relay.calls("/v1/heartbeat")
	if len(beats) != 1 || beats[0].Body["every"] != float64(300) || beats[0].Body["connector"] != d.pilot.st.Connector {
		t.Fatalf("heartbeats = %+v", beats)
	}
	down := beats[0].Body["down"].([]any)
	if len(down) != 1 || tokenOf(down[0]) != phone.token {
		t.Fatalf("down = %v", down)
	}
	var msg push.DownMessage
	openMessage(t, phone, down[0].(map[string]any)["sealed"].(string), &msg)
	if msg.Kind != "down" || msg.Computer != computerName() || len(msg.Apps) != 1 || msg.Apps[0] != "Interview Coach" || msg.More != 0 || msg.At != wireT0.Unix() {
		t.Fatalf("the sleep alert = %+v", msg)
	}

	// Paced: nothing new until the next five minutes, then a fresh alert.
	clock.add(2 * time.Minute)
	d.heartbeat()
	if len(relay.calls("/v1/heartbeat")) != 1 {
		t.Fatal("checked in early")
	}
	clock.add(3 * time.Minute)
	d.heartbeat()
	if len(relay.calls("/v1/heartbeat")) != 2 {
		t.Fatal("missed a check-in")
	}

	// Turning the alert off a minute or more after the last tells the relay to stop
	// watching (TestTheAlertTurnedOffEndsTheWatchAtOnce has it sooner).
	setAlerts(d.pilot, false)
	clock.add(time.Minute)
	d.heartbeat()
	beats = relay.calls("/v1/heartbeat")
	if len(beats) != 3 || len(beats[2].Body["down"].([]any)) != 0 || d.pilot.st.Watched != "" {
		t.Fatalf("stopping: %+v, watched %q", beats, d.pilot.st.Watched)
	}
	clock.add(10 * time.Minute)
	d.heartbeat()
	if len(relay.calls("/v1/heartbeat")) != 3 {
		t.Fatal("checked in with the alert off")
	}

	// On again, and a connector stopping on purpose says so.
	setAlerts(d.pilot, true)
	d.heartbeat()
	if d.pilot.st.Watched != d.pilot.st.Proof {
		t.Fatal("not watching after turning the alert on")
	}
	d.pilot.stopWatch()
	if stops := relay.calls("/v1/heartbeat/stop"); len(stops) != 1 || stops[0].Body["connector"] != d.pilot.st.Connector {
		t.Fatalf("stops = %+v", stops)
	}

	if d.pilot.st.Watched != "" {
		t.Fatal("still watched after the stop")
	}

	// A relay that refuses this computer, past the purchase's 10, isn't asked again each
	// minute: only hourly, or once the purchase or the owner's devices change.
	clock.add(heartbeatEvery)
	relay.setRefuse(&push.Error{Status: 403, Code: push.CodeTooManyConnectors})
	d.heartbeat()
	n0 := len(relay.calls("/v1/heartbeat"))
	clock.add(2 * time.Minute)
	d.heartbeat()
	if d.pilot.st.Watched != "" || len(relay.calls("/v1/heartbeat")) != n0 {
		t.Fatal("asked again under a purchase the relay refused")
	}
	clock.add(time.Hour)
	d.heartbeat()
	if len(relay.calls("/v1/heartbeat")) != n0+1 {
		t.Fatal("not asked again an hour on: a place can free up")
	}
	relay.setRefuse(nil)
	clock.add(time.Minute)
	register(n, ownerID, newDevice(t, "f6").body(true))
	d.heartbeat()
	if len(relay.calls("/v1/heartbeat")) != n0+2 || d.pilot.st.Watched == "" {
		t.Fatal("a change of devices didn't try again")
	}

	// With no watch held, a purchase the relay answers 402 for gets no request at all, a
	// change of devices included, until a phone hands it on (with one held, see
	// TestCheckInThroughA402Fault).
	d.pilot.stopWatch()
	relay.setRefuse(&push.Error{Status: 402, Code: push.CodeNotSubscribed})
	clock.add(heartbeatEvery)
	d.heartbeat()
	relay.setRefuse(nil)
	n1 := len(relay.requests)
	for range 3 {
		clock.add(time.Hour)
		register(n, ownerID, newDevice(t, "g7").body(true))
		d.heartbeat()
	}
	if len(relay.requests) != n1 || d.pilot.st.Watched != "" {
		t.Fatalf("under a refused purchase: %d requests, watched %q", len(relay.requests)-n1, d.pilot.st.Watched)
	}
	d.pilot.setProof(d.pilot.st.Proof)
	d.heartbeat()
	if len(relay.calls("/v1/heartbeat")) != n0+4 || d.pilot.st.Watched == "" {
		t.Fatal("handing it on didn't check in")
	}
}

// After a sleep long enough for its alert, the computer's short wakes in its sleep (a
// Mac's Power Nap) arm no other: the next check-in waits until it has been awake
// wakeQuiet. A wake before the alert went checks in at once, so none follows it.
func TestSleepAlertDarkWakes(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	beats := func() int { return len(relay.calls("/v1/heartbeat")) }
	// awake runs the heartbeat loop for span, a tick each 30 seconds.
	awake := func(span time.Duration) {
		for end := clock.now().Add(span); clock.now().Before(end); {
			clock.add(30 * time.Second)
			d.pilot.noteAwake()
			d.heartbeat()
		}
	}
	awake(time.Minute)
	if beats() != 1 {
		t.Fatalf("check-ins on starting: %d", beats())
	}
	clock.add(8 * time.Minute)
	awake(30 * time.Second)
	if beats() != 2 {
		t.Fatalf("check-ins on waking from a sleep shorter than the relay waits: %d", beats()-1)
	}
	for range 8 {
		clock.add(time.Hour)
		awake(2 * time.Minute)
	}
	if beats() != 2 {
		t.Errorf("check-ins in the night's short wakes: %d", beats()-2)
	}
	clock.add(time.Hour)
	awake(wakeQuiet)
	if beats() != 2 {
		t.Errorf("check-ins within %v of waking: %d", wakeQuiet, beats()-2)
	}
	awake(time.Minute)
	if beats() != 3 || d.pilot.st.Watched != d.pilot.st.Proof {
		t.Errorf("check-ins once awake %v: %d, watched %v", wakeQuiet, beats()-2, d.pilot.st.Watched != "")
	}
}

// A wall clock set back, as when one that ran an hour fast is corrected, holds back no
// check-in for the size of the jump.
func TestSleepAlertClockSetBack(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(time.Hour)))
	d.heartbeat()
	beats := len(relay.calls("/v1/heartbeat"))
	clock.step(-time.Hour)
	for range 10 {
		clock.add(time.Minute)
		d.heartbeat()
	}
	if got := len(relay.calls("/v1/heartbeat")) - beats; got != 2 {
		t.Errorf("check-ins in the 10 minutes after the clock went back an hour: %d, not 2", got)
	}
}

// A wall clock set ahead, as when the computer's time is put right, is no sleep: the
// check-ins go on, inside the relay's grace.
func TestSleepAlertClockSetForward(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.pilot.noteAwake()
	d.heartbeat()
	for i := 1; i <= 2*11; i++ { // every 30 seconds for 11 minutes
		if clock.add(30 * time.Second); i == 6 {
			clock.step(2 * time.Hour)
		}
		d.pilot.noteAwake()
		d.heartbeat()
		if len(relay.calls("/v1/heartbeat")) == 2 {
			return
		}
	}
	t.Error("no check-in within 11 minutes of the last, with the clock set ahead two hours")
}

// The relay keeps a watch until told otherwise, under the purchase it took it under, so
// every way of ending it reaches the relay: forgetting the purchase, a new one, a stop
// the relay couldn't take the first time, and a crash.
func TestEveryWayOfEndingTheWatchReachesTheRelay(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	first := signedTransaction(monthly, wireT0.Add(30*24*time.Hour))
	d.pilot.setProof(first)
	d.heartbeat()
	if d.pilot.st.Watched != first {
		t.Fatal("not watching")
	}

	// Forgetting the purchase stops the watch under it, not under "".
	d.pilot.forgetProof()
	clock.add(time.Minute)
	d.heartbeat()
	beats := relay.calls("/v1/heartbeat")
	if last := beats[len(beats)-1]; last.Body["proof"] != first || len(last.Body["down"].([]any)) != 0 || d.pilot.st.Watched != "" {
		t.Fatalf("forgetting: %+v, watched %q", last.Body, d.pilot.st.Watched)
	}

	// A renewal the relay answers with is beaten under at once, with no stop: the relay
	// takes it on the watch the purchase holds.
	d.pilot.setProof(first)
	clock.add(time.Minute)
	d.heartbeat()
	payload := fmt.Sprintf(`{"productId": %q, "originalTransactionId": "3000000002", "environment": "Production", "expiresDate": %d}`,
		monthly, wireT0.Add(60*24*time.Hour).UnixMilli())
	second := "apple:eyJhbGciOiJFUzI1NiJ9." + base64.RawURLEncoding.EncodeToString([]byte(payload)) + ".c2ln"
	d.pilot.answered(first, second, time.Time{})
	clock.add(time.Minute)
	before := len(relay.calls("/v1/heartbeat"))
	d.heartbeat()
	beats = relay.calls("/v1/heartbeat")[before:]
	if len(beats) != 1 || beats[0].Body["proof"] != second || len(beats[0].Body["down"].([]any)) != 1 || d.pilot.st.Watched != second {
		t.Fatalf("a renewal: %+v", beats)
	}

	// Under another purchase the relay answers not_yours while the one holding the watch
	// counts: the watch stops under that one's proof, and the beat goes again.
	d.pilot.answered(second, "play:another", time.Time{})
	refused := false
	relay.mu.Lock()
	relay.refuseFor = func(path string) *push.Error {
		if path == "/v1/heartbeat" && !refused {
			refused = true
			return &push.Error{Status: 403, Code: push.CodeNotYours}
		}
		return nil
	}
	relay.mu.Unlock()
	clock.add(time.Minute)
	before = len(relay.calls("/v1/heartbeat"))
	d.heartbeat()
	beats = relay.calls("/v1/heartbeat")[before:]
	if len(beats) != 3 || beats[0].Body["proof"] != "play:another" || beats[1].Body["proof"] != second || len(beats[1].Body["down"].([]any)) != 0 ||
		beats[2].Body["proof"] != "play:another" || d.pilot.st.Watched != "play:another" || d.pilot.view().SleepWatchedElsewhere {
		t.Fatalf("another purchase: %+v, watched %q", beats, d.pilot.st.Watched)
	}
	relay.mu.Lock()
	relay.refuseFor = nil
	relay.mu.Unlock()
	second = "play:another"

	// Turning the alert off while the relay answers 503: the stop goes again a minute on.
	setAlerts(d.pilot, false)
	clock.add(time.Minute)
	relay.setRefuse(&push.Error{Status: 503, Code: "unavailable"})
	d.heartbeat()
	if d.pilot.st.Watched != second {
		t.Fatal("a stop the relay couldn't take counted as done")
	}
	relay.setRefuse(nil)
	clock.add(time.Minute)
	d.heartbeat()
	if d.pilot.st.Watched != "" {
		t.Fatal("the stop wasn't sent again")
	}

	// A connector that crashed while watching stops the watch when it starts with the alert off.
	setAlerts(d.pilot, true)
	clock.add(time.Minute)
	d.heartbeat()
	if d.pilot.st.Watched != second {
		t.Fatal("not watching again")
	}
	setAlerts(d.pilot, false) // saved, as a connector's state is at a crash
	again, err := openPilot(d.stateDir)
	if err != nil {
		t.Fatal(err)
	}
	again.relay.Base, again.now = relay.URL, clock.now
	d.pilot = again
	clock.add(time.Minute)
	before = len(relay.calls("/v1/heartbeat"))
	d.heartbeat()
	if beats := relay.calls("/v1/heartbeat")[before:]; len(beats) != 1 || len(beats[0].Body["down"].([]any)) != 0 || d.pilot.st.Watched != "" {
		t.Fatalf("after a crash: %+v", beats)
	}
}

// The pass goes with the stored proof: a new one, the relay's newer one or none leaves
// none, on disk too.
func TestPassGoesWithTheStoredProof(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	p := d.pilot
	for _, change := range []struct {
		name string
		to   func()
	}{
		{"set", func() {
			p.mu.Lock()
			p.unpaid = "play:mine" // refused, so another purchase may take its place
			p.mu.Unlock()
			p.setProof("play:other")
		}},
		{"answered", func() { p.answered("play:mine", "play:new", time.Time{}) }},
		{"forgotten", func() { p.forgetProof() }},
	} {
		p.update(func(st *pilotState) { st.Proof, st.Pass = "play:mine", "mine" })
		change.to()
		var saved pilotState
		if data, err := jsonfile.ReadFile(p.path); err != nil || json.Unmarshal(data, &saved) != nil {
			t.Fatalf("reading the state: %v", err)
		}
		if p.st.Proof == "play:mine" || p.st.Pass != "" || saved.Pass != "" {
			t.Errorf("%s: proof %q keeps pass %q, %q on disk", change.name, p.st.Proof, p.st.Pass, saved.Pass)
		}
	}
}

// Each check-in carries the pass the relay last answered for its purchase, kept through a
// restart, and a replaced token's answer hands on the new purchase's.
func TestCheckInsCarryTheirPurchasesPass(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof("play:mine")
	mine, newer := base64.RawURLEncoding.EncodeToString([]byte("mine-sixteen-byt")), base64.RawURLEncoding.EncodeToString([]byte("newer-sixteen-by")) // the relay makes a pass as a grant
	relay.mu.Lock()
	relay.passes["play:mine"] = mine
	relay.mu.Unlock()
	passes := func() (got []any) {
		for _, beat := range relay.calls("/v1/heartbeat") {
			got = append(got, beat.Body["pass"])
		}
		return got
	}
	d.heartbeat()
	clock.add(5 * time.Minute)
	d.heartbeat()
	if got := passes(); !slices.Equal(got, []any{nil, mine}) {
		t.Fatalf("passes sent: %v", got)
	}

	again, err := openPilot(d.stateDir)
	if err != nil {
		t.Fatal(err)
	}
	again.relay.Base, again.now = relay.URL, clock.now
	d.pilot = again
	relay.mu.Lock()
	relay.replaced["play:mine"], relay.passes["play:mine"] = "play:new", newer
	relay.mu.Unlock()
	clock.add(5 * time.Minute)
	d.heartbeat()
	clock.add(5 * time.Minute)
	d.heartbeat()
	if got := passes(); !slices.Equal(got, []any{nil, mine, mine, newer}) || d.pilot.st.Proof != "play:new" {
		t.Fatalf("passes sent: %v, under %q", got, d.pilot.st.Proof)
	}

	// One the relay couldn't have made, as a broken or hostile one's, isn't kept or sent.
	relay.mu.Lock()
	relay.passes["play:new"] = strings.Repeat("x", 4096)
	relay.mu.Unlock()
	clock.add(5 * time.Minute)
	d.heartbeat()
	clock.add(5 * time.Minute)
	d.heartbeat()
	if got := passes(); got[len(got)-1] != newer || d.pilot.st.Pass != newer {
		t.Fatalf("after a pass no relay makes, sent %v, kept %.30q", got[len(got)-1], d.pilot.st.Pass)
	}
}

// A connector that stops, as its computer restarts or an update swaps it, sends no stop:
// a restart can end at a login window and never come back. Its last check-in holds the
// alert for restartGrace, or until quiet hours end if it would land in them, and the
// watch stays. It goes however soon after the check-in before it, even one it cuts short.
func TestStoppingHoldsTheAlertForARestart(t *testing.T) {
	ny := zone(t, "America/New_York")
	for _, c := range []struct {
		name     string
		at, want time.Time
		gap      time.Duration // since the check-in before
		cut      bool          // that check-in is under way at the stop
	}{
		{"by day", time.Date(2026, 10, 27, 15, 0, 0, 0, ny), time.Date(2026, 10, 27, 15, 15, 0, 0, ny), 2 * time.Minute, false},
		{"before quiet hours", time.Date(2026, 10, 27, 22, 40, 0, 0, ny), time.Date(2026, 10, 28, 7, 0, 0, 0, ny), 2 * time.Minute, false},
		{"30 seconds on", time.Date(2026, 10, 27, 15, 0, 0, 0, ny), time.Date(2026, 10, 27, 15, 15, 0, 0, ny), 30 * time.Second, false},
		{"cutting a check-in", time.Date(2026, 10, 27, 15, 0, 0, 0, ny), time.Date(2026, 10, 27, 15, 15, 0, 0, ny), 0, true},
	} {
		d, relay, clock := pilotDaemon(t)
		arrived := make(chan struct{})
		var tries atomic.Int32
		inner := relay.Config.Handler
		relay.Config.Handler = http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path == "/v1/heartbeat" && c.cut && tries.Add(1) == 2 {
				io.Copy(io.Discard, r.Body) // so the server sees the cut
				close(arrived)
				<-r.Context().Done()
				return
			}
			inner.ServeHTTP(w, r)
		})
		d.pilot.loc = ny
		clock.t = c.at.Add(-c.gap)
		if c.cut {
			clock.t = c.at.Add(-d.pilot.every)
		}
		phone := newDevice(t, "a1")
		register(d.nodes["coach"], ownerID, phone.body(true))
		d.pilot.setProof(signedTransaction(monthly, c.at.Add(300*24*time.Hour)))
		d.pilot.setAlertSettings(alertSettings{setQuiet: true, quiet: &quietHours{"23:00", "07:00"}})
		d.startHeartbeat()
		// The start's ask follows the check-in, and an answer that lands as the clock moves
		// would date the relay's time wrong.
		waitFor(t, func() bool {
			d.pilot.mu.Lock()
			defer d.pilot.mu.Unlock()
			return d.pilot.st.Watched != "" && !d.pilot.heard.IsZero() && !d.pilot.reask
		}, "a check-in and the start's ask taken")
		clock.add(c.at.Sub(clock.now()))
		if c.cut {
			d.pilot.pokeHeartbeat()
			<-arrived
		}
		close(d.stopping())
		d.awaitHeartbeatEnd()
		beats := relay.calls("/v1/heartbeat")
		last := beats[len(beats)-1].Body
		if stops := relay.calls("/v1/heartbeat/stop"); len(stops) != 0 || len(beats) != 2 || last["quietUntil"] != float64(c.want.Unix()) || d.pilot.st.Watched == "" {
			t.Fatalf("%s: %d stops, %d check-ins, the last's quietUntil %v (want %d), watched %q", c.name, len(stops), len(beats), last["quietUntil"], c.want.Unix(), d.pilot.st.Watched)
		}
		var msg push.DownMessage
		openMessage(t, phone, last["down"].([]any)[0].(map[string]any)["sealed"].(string), &msg)
		wantAt := c.at.Unix()
		if c.cut {
			wantAt++ // after the cut check-in's
		}
		if msg.Until != c.want.Unix() || msg.At != wantAt {
			t.Fatalf("%s: the last alert = %+v", c.name, msg)
		}
	}
}

// A new process, as after an update swaps the binary, waits out the relay's minute since
// the last check-in the connector sent, the stop's included, rather than draw a 429.
func TestARestartWaitsOutTheRelaysMinute(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	d.heartbeat()
	clock.add(2 * time.Minute)
	d.endHeartbeat()
	again, err := openPilot(d.stateDir)
	if err != nil {
		t.Fatal(err)
	}
	again.relay.Base, again.now = relay.URL, clock.now
	d.pilot = again
	var beats []int
	for _, wait := range []time.Duration{5 * time.Second, time.Minute} {
		clock.add(wait)
		d.heartbeat()
		beats = append(beats, len(relay.calls("/v1/heartbeat")))
	}
	if fmt.Sprint(beats) != "[2 3]" {
		t.Fatalf("check-ins 5 seconds and a minute after the restart: %v, want [2 3]", beats)
	}
}

// A stop within a minute of turning the alert off, while the relay's watch is armed,
// ends that watch through /v1/heartbeat/stop, which takes it inside the relay's minute,
// so the computer's going quiet sends no alert.
func TestAStopRightAfterTheAlertGoesOffEndsTheWatch(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	d.heartbeat()
	if d.pilot.st.Watched == "" {
		t.Fatal("the relay isn't watching")
	}
	clock.add(20 * time.Second)
	setAlerts(d.pilot, false)
	d.endHeartbeat()
	if stops := relay.calls("/v1/heartbeat/stop"); len(stops) != 1 || len(relay.calls("/v1/heartbeat")) != 1 || d.pilot.st.Watched != "" {
		t.Fatalf("%d stops, %d check-ins, watched %q", len(stops), len(relay.calls("/v1/heartbeat")), d.pilot.st.Watched)
	}
}

// Uninstalling a connector that isn't running stops the relay's watch from the command
// itself, as the connector's own stop would, and does nothing when nothing is watched.
func TestUninstallingAStoppedConnectorStopsTheWatch(t *testing.T) {
	relay := newFakeRelay(t)
	t.Setenv("OVENLIGHT_DEV", "1")
	t.Setenv("OVENLIGHT_RELAY_URL", relay.URL)
	// It only reads the state: none is made where none was, and a damaged one stays, read
	// as openPilot reads it.
	for _, saved := range []string{"", "{", `{"connector": "c1"}`, `{"watched": "proof1", "connector": "c1"}`, `{"watched": "proof2", "connector": "c2", "lastAt": "soon"}`} {
		state := t.TempDir()
		path := filepath.Join(state, "pilot-light.json")
		if saved != "" {
			if err := os.WriteFile(path, []byte(saved), 0o600); err != nil {
				t.Fatal(err)
			}
		}
		if err := cmdPilotLight([]string{"uninstalling", "--state", state}); err != nil {
			t.Fatal(err)
		}
		if data, _ := os.ReadFile(path); string(data) != saved {
			t.Errorf("%q: the state is now %q", saved, data)
		}
		if files, _ := os.ReadDir(state); len(files) > 2 { // the lock, and the state if any
			t.Errorf("%q: %d files", saved, len(files))
		}
	}
	stops := relay.calls("/v1/heartbeat/stop")
	if len(stops) != 2 || stops[0].Body["proof"] != "proof1" || stops[0].Body["connector"] != "c1" || stops[1].Body["proof"] != "proof2" || stops[1].Body["connector"] != "c2" {
		t.Fatalf("stops = %+v", stops)
	}
}

// Uninstalling with a state folder the commands refuse, one others can write into, stops
// the relay's watch too, as for a connector that isn't running.
func TestUninstallingWithARefusedFolderStopsTheWatch(t *testing.T) {
	relay := newFakeRelay(t)
	t.Setenv("OVENLIGHT_DEV", "1")
	t.Setenv("OVENLIGHT_RELAY_URL", relay.URL)
	state := t.TempDir()
	if err := os.WriteFile(filepath.Join(state, "pilot-light.json"), []byte(`{"watched": "proof1", "connector": "c1"}`), 0o600); err != nil {
		t.Fatal(err)
	}
	refused := openToOthers(t, state)
	if _, err := callDaemon(state, "status", time.Second); err == nil || !strings.HasPrefix(err.Error(), refused) {
		t.Fatalf("status: %v, want the folder refused", err)
	}
	if err := cmdPilotLight([]string{"uninstalling", "--state", state}); err != nil {
		t.Fatal(err)
	}
	if stops := relay.calls("/v1/heartbeat/stop"); len(stops) != 1 || stops[0].Body["proof"] != "proof1" || stops[0].Body["connector"] != "c1" {
		t.Fatalf("stops = %+v", stops)
	}
}

// Uninstalling cuts short a check-in under way and ends with the stop, so the loop still
// sends the stop itself, and an uninstall brings no sleep alert, nor does the shutdown
// after it. That holds for a check-in that would arm the watch too: it may have reached
// the relay, so the stop goes under it, a moment later, so the check-in likely gets there
// first.
func TestUninstallingCutsASlowCheckIn(t *testing.T) {
	for _, arming := range []bool{false, true} {
		d, _, clock := pilotDaemon(t)
		register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
		d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
		d.heartbeat()
		if d.pilot.st.Watched == "" {
			t.Fatal("the relay isn't watching")
		}
		if arming {
			d.pilot.st.Watched = "" // as after a stop and a restart
		}
		arrived, done := make(chan struct{}, 1), make(chan struct{})
		var stops atomic.Int32
		var stopAt atomic.Int64
		slow := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path == "/v1/heartbeat/stop" {
				stops.Add(1)
				stopAt.Store(time.Now().UnixNano())
				w.Write([]byte(`{}`))
				return
			}
			select {
			case arrived <- struct{}{}:
			default:
			}
			select {
			case <-r.Context().Done():
			case <-done:
			}
		}))
		d.pilot.relay.Base = slow.URL
		clock.add(d.pilot.every)
		d.startHeartbeat()
		select {
		case <-arrived:
		case <-time.After(10 * time.Second):
			t.Fatal("no check-in")
		}
		stopped := time.Now()
		if reply := d.handlePilotControl(controlRequest{Cmd: "uninstalling"}, controlReply{OK: true}); reply.Error != "" {
			t.Fatal(reply.Error)
		}
		select {
		case <-d.pilot.loopDone:
		case <-time.After(6 * time.Second):
			t.Fatal("the loop is still in its check-in")
		}
		if wait := time.Duration(stopAt.Load() - stopped.UnixNano()); stops.Load() != 1 || wait < 1500*time.Millisecond || d.pilot.st.Watched != "" {
			t.Errorf("arming %v: %d stops, %v after the cut, watched %q", arming, stops.Load(), wait, d.pilot.st.Watched)
		}
		arrivals := len(arrived)
		close(d.stopping())
		d.awaitHeartbeatEnd()
		if len(arrived) != arrivals || stops.Load() != 1 {
			t.Errorf("arming %v: the shutdown after uninstalling sent more", arming)
		}
		close(done) // first, so Close needn't wait on the check-in
		slow.Close()
	}
}

// The minutes, from the first that fails, at which check-ins go out: every minute while
// the relay fails (5xx), every minute for a day and 15 minutes from a refusal while the
// relay may hold a watch and hourly after that, and hourly for a refusal with no watch
// held. A run of refusals lasts until the relay takes a request under the purchase: a
// failure or a restart doesn't start another day. Past its day a 402's purchase is held,
// and the stop that ends the watch goes, hourly until the relay answers it. Only the
// windows around each change run minute by minute, since every save flushes to disk:
// between them a check-in falls due each minute or each hour, and each window opens on
// the hour.
func TestRefusedCheckInTimeline(t *testing.T) {
	const end = 1580
	run := func(m int) bool { return m <= 75 || 960 <= m && m <= 1020 || m >= 1440 }
	every := func(from, to, step int) []int {
		var m []int
		for i := from; i <= to; i += step {
			m = append(m, i)
		}
		return m
	}
	failing, refusing := &push.Error{Status: 503, Code: "unavailable"}, &push.Error{Status: 400, Code: "bad_request"}
	unpaid := &push.Error{Status: 402, Code: push.CodeNotSubscribed}
	day := func(then ...int) []int { return append(every(0, 1454, 1), then...) }
	for _, c := range []struct {
		name      string
		err       *push.Error
		failAt    int // a minute the relay fails at instead, or 0
		restartAt int // a minute the connector restarts at, or 0
		watched   bool
		want      []int
	}{
		{"relay failing", failing, 0, 0, true, every(0, end, 1)},
		{"refused, watched", refusing, 0, 0, true, day(1514, 1574)},
		{"refused, a failure, refused", refusing, 1000, 0, true, day(1514, 1574)},
		{"refused, not watched", refusing, 0, 0, false, every(0, end, 60)},
		{"not subscribed, watched", unpaid, 0, 0, true, day(1455)},
		{"not subscribed, a failure", unpaid, 1000, 0, true, day(1455)},
		{"not subscribed, a restart", unpaid, 0, 1000, true, day(1455)},
		{"not subscribed, the stop fails", unpaid, 1455, 0, true, day(1455, 1515)},
		{"not subscribed, not watched", unpaid, 0, 0, false, []int{0}},
	} {
		d, relay, clock := pilotDaemon(t)
		register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
		d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
		d.heartbeat()
		if d.pilot.st.Watched == "" {
			t.Fatal("the relay isn't watching")
		}
		if !c.watched {
			d.pilot.st.Watched = "" // as after a stop and a restart
		}
		clock.add(d.pilot.every)
		var got []int
		for m := range end + 1 {
			if !run(m) {
				clock.add(time.Minute)
				continue
			}
			relay.setRefuse(c.err)
			if m == c.failAt && m > 0 {
				relay.setRefuse(failing)
			}
			if m == c.restartAt && m > 0 {
				again, err := openPilot(d.stateDir)
				if err != nil {
					t.Fatal(err)
				}
				again.relay.Base, again.now = relay.URL, clock.now
				d.pilot = again
			}
			n := len(relay.calls("/v1/heartbeat"))
			d.heartbeat()
			if len(relay.calls("/v1/heartbeat")) > n {
				got = append(got, m)
			}
			clock.add(time.Minute)
		}
		want := slices.DeleteFunc(c.want, func(m int) bool { return !run(m) })
		if !slices.Equal(got, want) {
			t.Errorf("%s: check-ins at minutes %v, want %v", c.name, got[max(0, len(got)-8):], want[max(0, len(want)-8):])
		}
	}
}

// A computer with no watch whose notify the relay answers 402 asks the relay hourly
// while the refusal is under a day and 15 minutes old, so a relay fault that's fixed lifts
// the hold within the hour. A real lapse is asked about daily from then on.
func TestRefusedPurchaseAskedHourlyForADay(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	setAlerts(d.pilot, false)
	d.pilot.askRenewal(t.Context())
	refuse := func() {
		relay.setRefuse(&push.Error{Status: 402, Code: push.CodeNotSubscribed})
		d.notify(t.Context(), "coach", nil, true, "Refused", "", "")
		if !d.pilotView().Refused {
			t.Fatal("the notify's 402 wasn't kept")
		}
	}
	// minutes runs the loop's askRenewal each minute for n minutes, and counts its asks.
	minutes := func(n int) (asks int) {
		for range n {
			before := emptySends(relay)
			d.pilot.askRenewal(t.Context())
			asks += emptySends(relay) - before
			clock.add(time.Minute)
		}
		return asks
	}
	refuse()
	relay.setRefuse(nil)
	if asks := minutes(61); asks != 1 || d.pilotView().Refused {
		t.Fatalf("a fixed relay: %d asks, refused %v", asks, d.pilotView().Refused)
	}

	refuse()
	if asks := minutes(30 * 60); asks != 24 || !d.pilotView().Refused {
		t.Errorf("a real lapse: %d asks in 30 hours, refused %v", asks, d.pilotView().Refused)
	}

	// A run saved while the clock ran a month ahead begins once the clock is back.
	ahead := clock.now().Add(30 * 24 * time.Hour)
	if err := d.pilot.update(func(st *pilotState) { st.Refusal = refusalOf(st.Proof, ahead) }); err != nil {
		t.Fatal(err)
	}
	asks := minutes(30 * 60)
	again, err := openPilot(d.stateDir)
	if err != nil {
		t.Fatal(err)
	}
	if asks != 25 || again.st.Refusal == nil || !again.st.Refusal.At.Before(ahead) {
		t.Errorf("a run saved ahead of the clock: %d asks in 30 hours, saved %v", asks, again.st.Refusal != nil && again.st.Refusal.At.Before(ahead))
	}
}

// A payment that goes through weeks after it failed turns Pilot Light on again at the next
// daily ask, with no phone handing anything on, and a purchase let go for good is asked
// about for 100 days and then no more.
func TestARefusedPurchaseIsAskedAboutDailyFor100Days(t *testing.T) {
	const day = 24 * time.Hour
	d, relay, clock := pilotDaemon(t)
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*day)))
	relay.setRefuse(&push.Error{Status: 402, Code: push.CodeNotSubscribed})
	hours := func(n int) (asks int) {
		before := emptySends(relay)
		for range n {
			clock.add(time.Hour)
			d.pilot.askRenewal(t.Context())
		}
		return emptySends(relay) - before
	}
	d.pilot.askRenewal(t.Context())
	if asks := hours(20 * 24); asks != 24+19 || d.pilotView().Active {
		t.Fatalf("20 days refused: %d asks, active %v", asks, d.pilotView().Active)
	}
	relay.setRefuse(nil)
	if hours(24); !d.pilotView().Active || d.pilotView().Refused || d.pilot.st.Refusal != nil {
		t.Fatalf("the payment went through on day 20: %+v", d.pilotView())
	}

	relay.setRefuse(&push.Error{Status: 402, Code: push.CodeNotSubscribed})
	d.notify(t.Context(), "coach", nil, true, "Refused", "", "")
	d.pilot.askRenewal(t.Context())
	if hours(101 * 24); d.pilotView().Active {
		t.Fatal("active under a refusal")
	}
	if asks := hours(30 * 24); asks != 0 {
		t.Errorf("%d asks past 100 days", asks)
	}
}

// pilot.json keeps a refused purchase's run by its proof's SHA-256, never the proof, a
// bearer credential that would outlive the purchase there once it's forgotten.
func TestARefusalKeepsNoProof(t *testing.T) {
	d, relay, _ := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	proof := signedTransaction(monthly, wireT0.Add(30*24*time.Hour))
	d.pilot.setProof(proof)
	relay.setRefuse(&push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed})
	d.heartbeat()
	if err := d.pilot.forgetProof(); err != nil {
		t.Fatal(err)
	}
	raw, err := os.ReadFile(d.pilot.path)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(raw), proof) {
		t.Error("pilot.json holds the forgotten purchase's proof")
	}
	if !strings.Contains(string(raw), proofSum(proof)) {
		t.Error("pilot.json holds no run of refusals for the purchase")
	}
}

// A relay fault that answers every check-in 402 for ten minutes, as a bad deploy's
// purchase check would, meets a check-in each minute, and the connector keeps the watch
// it armed throughout.
func TestCheckInThroughA402Fault(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.heartbeat()
	watched := d.pilot.st.Watched
	if watched == "" {
		t.Fatal("the relay isn't watching")
	}
	clock.add(d.pilot.every)
	var got []int
	for m := range 21 {
		relay.setRefuse(nil)
		if m < 10 {
			relay.setRefuse(&push.Error{Status: 402, Code: push.CodeNotSubscribed})
		}
		n := len(relay.calls("/v1/heartbeat"))
		d.heartbeat()
		if len(relay.calls("/v1/heartbeat")) > n {
			got = append(got, m)
		}
		if d.pilot.st.Watched != watched {
			t.Fatalf("minute %d: watched %q", m, d.pilot.st.Watched)
		}
		clock.add(time.Minute)
	}
	if want := []int{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 15, 20}; !slices.Equal(got, want) {
		t.Errorf("check-ins at minutes %v, want %v", got, want)
	}
}

// Another request's 402 (a notify's) holds the purchase, but not the heartbeat while the
// relay may hold its watch: check-ins go on, and one the relay takes lifts the hold. A
// stop always reaches the relay, and only the relay's answer ends the watch.
func TestWatchUnderAHeldPurchase(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.heartbeat()
	watched := d.pilot.st.Watched
	if watched == "" {
		t.Fatal("the relay isn't watching")
	}
	refuse := func() {
		relay.setRefuse(&push.Error{Status: 402, Code: push.CodeNotSubscribed})
		d.notify(t.Context(), "coach", nil, true, "Refused", "", "")
		relay.setRefuse(nil)
		if !d.pilotView().Refused {
			t.Fatal("the notify's 402 wasn't kept")
		}
	}
	refuse()
	clock.add(d.pilot.every)
	d.heartbeat()
	if beats := relay.calls("/v1/heartbeat"); len(beats) != 2 || len(beats[1].Body["down"].([]any)) != 1 || d.pilot.st.Watched != watched {
		t.Fatalf("after another request's 402: %d check-ins, watched %q", len(beats), d.pilot.st.Watched)
	}
	if d.pilotView().Refused {
		t.Fatal("a check-in the relay took left the purchase refused")
	}

	// Held again, the alert turned off sends the stop to the relay. One that fails, and
	// one as the connector stops, leave the watch in place.
	refuse()
	setAlerts(d.pilot, false)
	clock.add(time.Minute)
	relay.setRefuse(&push.Error{Status: 503, Code: "unavailable"})
	d.heartbeat()
	d.pilot.stopWatch()
	if beats, stops := relay.calls("/v1/heartbeat"), relay.calls("/v1/heartbeat/stop"); len(beats) != 3 || len(beats[2].Body["down"].([]any)) != 0 || len(stops) != 1 || d.pilot.st.Watched != watched {
		t.Fatalf("stops under a held purchase: %d check-ins, %d stops, watched %q", len(beats), len(stops), d.pilot.st.Watched)
	}
	// The relay's 402 to a stop ends the watch: it sends no alert for a purchase that
	// doesn't count.
	relay.setRefuse(&push.Error{Status: 402, Code: push.CodeNotSubscribed})
	d.pilot.stopWatch()
	if len(relay.calls("/v1/heartbeat/stop")) != 2 || d.pilot.st.Watched != "" {
		t.Fatalf("after the relay refused the stop: watched %q", d.pilot.st.Watched)
	}
}

// An uninstall's stop refused for good under the older purchase it took a watch under
// goes again under the stored one, whose check-in with no answer may have armed the
// relay's watch: it's the connector's last request.
func TestAStopRefusedUnderAnOlderPurchaseStopsTheStoredOnesToo(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	older, stored := signedTransaction(monthly, wireT0.Add(30*24*time.Hour)), signedTransaction(monthly, wireT0.Add(60*24*time.Hour))
	d.pilot.setProof(stored)
	if err := d.pilot.update(func(st *pilotState) {
		st.Watched, st.Took = older, clock.now().Add(-time.Hour)
		st.Unanswered = &sentCheckIn{Proof: stored, At: clock.now().Add(-time.Minute)}
	}); err != nil {
		t.Fatal(err)
	}
	var under []any
	relay.mu.Lock()
	relay.refuseFor = func(path string) *push.Error {
		if path != "/v1/heartbeat/stop" {
			return nil
		}
		under = append(under, relay.requests[len(relay.requests)-1].Body["proof"])
		if len(under) == 1 {
			return &push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed} // the older purchase lapsed
		}
		return nil
	}
	relay.mu.Unlock()
	if err := d.pilot.stopWatch(); err != nil {
		t.Fatal(err)
	}
	if len(under) != 2 || under[0] != older || under[1] != stored || d.pilot.st.mayWatch() != "" {
		t.Fatalf("%d stops, the second under the stored purchase %v, still watched %v", len(under), len(under) == 2 && under[1] == stored, d.pilot.st.mayWatch() != "")
	}
}

// An empty check-in the relay refuses, as a bad version refuses every request, may leave
// it holding the watch: it goes again each minute while the refusals run under
// refusedWhile, as a watching one's does, and only then is the watch let go.
func TestARefusedStopKeepsTheWatch(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.heartbeat()
	watched := d.pilot.st.Watched
	if watched == "" {
		t.Fatal("the relay isn't watching")
	}
	relay.setRefuse(&push.Error{Status: 400, Code: "bad_request"})
	setAlerts(d.pilot, false)
	for range 3 {
		clock.add(time.Minute)
		d.heartbeat()
	}
	if beats := relay.calls("/v1/heartbeat"); len(beats) != 4 || len(beats[3].Body["down"].([]any)) != 0 || d.pilot.st.Watched != watched {
		t.Fatalf("refused stops: %d check-ins, watched %q", len(beats), d.pilot.st.Watched)
	}
	clock.add(refusedWhile)
	d.heartbeat()
	clock.add(time.Hour)
	d.heartbeat()
	if beats := relay.calls("/v1/heartbeat"); len(beats) != 5 || d.pilot.st.Watched != "" {
		t.Fatalf("past refusedWhile: %d check-ins, watched %q", len(beats), d.pilot.st.Watched)
	}
}

// A refused stop under an older purchase is timed by the stored purchase's run of
// refusals, not one of its own: two runs would keep beginning each other afresh, and the
// stop would go each minute for good.
func TestARefusedStopUnderAnOlderPurchaseEnds(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.heartbeat()
	watched := d.pilot.st.Watched
	if watched == "" {
		t.Fatal("the relay isn't watching")
	}
	stored := signedTransaction(monthly, wireT0.Add(60*24*time.Hour))
	d.pilot.mu.Lock()
	d.pilot.st.Proof = stored
	d.pilot.mu.Unlock()
	setAlerts(d.pilot, false)
	relay.setRefuse(&push.Error{Status: 400, Code: "bad_request"})
	notSubscribed := &push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed}
	clock.add(time.Minute)
	d.heartbeat() // the stop, refused
	clock.add(time.Minute)
	d.pilot.paid(stored, notSubscribed) // a request under the stored purchase, refused
	clock.add(time.Minute)
	d.heartbeat()
	clock.add(refusedWhile)
	d.pilot.paid(stored, notSubscribed) // as askRenewal asks again
	d.heartbeat()
	if d.pilot.st.Watched != "" {
		t.Fatalf("past refusedWhile: watched %q after %d check-ins", d.pilot.st.Watched, len(relay.calls("/v1/heartbeat")))
	}
}

// A refusal under an older purchase settles only what's under it: the check-in under the
// stored purchase whose answer was lost may have armed a watch, which is stopped next.
func TestARefusalUnderAnOlderPurchaseKeepsTheStoredOnesWatch(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	setAlerts(d.pilot, false)
	older, stored := signedTransaction(monthly, wireT0.Add(30*24*time.Hour)), signedTransaction(monthly, wireT0.Add(60*24*time.Hour))
	d.pilot.setProof(stored)
	if err := d.pilot.update(func(st *pilotState) {
		st.Watched, st.Took = older, clock.now().Add(-time.Hour)
		st.Unanswered = &sentCheckIn{Proof: stored, At: clock.now().Add(-time.Minute)}
	}); err != nil {
		t.Fatal(err)
	}
	refused := false
	relay.mu.Lock()
	relay.refuseFor = func(string) *push.Error {
		if refused {
			return nil
		}
		refused = true
		return &push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed} // the older purchase lapsed
	}
	relay.mu.Unlock()
	for range 2 {
		d.heartbeat()
		clock.add(time.Minute)
	}
	beats := relay.calls("/v1/heartbeat")
	if len(beats) != 2 || beats[0].Body["proof"] != older || beats[1].Body["proof"] != stored || d.pilot.st.mayWatch() != "" {
		t.Fatalf("%d check-ins, the second under the stored purchase %v, still watched %v", len(beats), len(beats) == 2 && beats[1].Body["proof"] == stored, d.pilot.st.mayWatch() != "")
	}
}

// The ask after a watch's end under an older purchase that lapsed, once the stored one
// lapsed too, settles with its 402 and leaves the stored purchase refused: a phone can hand
// a new one on, and after the stored purchase's day of hourly asks the relay hears only
// its daily one.
func TestAnEndedAskUnderAnOlderLapsedPurchaseSettles(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	setAlerts(d.pilot, false)
	notSubscribed := &push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed}
	older, stored := signedTransaction(monthly, wireT0.Add(30*24*time.Hour)), signedTransaction(monthly, wireT0.Add(60*24*time.Hour))
	d.pilot.setProof(older)
	d.pilot.paid(older, notSubscribed)
	if err := d.pilot.update(func(st *pilotState) { st.Ended = &sentCheckIn{Proof: older, At: clock.now()} }); err != nil {
		t.Fatal(err)
	}
	d.pilot.setProof(stored)
	d.pilot.paid(stored, notSubscribed)
	relay.setRefuse(notSubscribed)
	for range 2 * 24 * 120 {
		d.heartbeat()
		d.allClear(t.Context())
		d.pilot.askRenewal(t.Context())
		clock.add(30 * time.Second)
	}
	relay.mu.Lock()
	n := len(relay.requests)
	relay.mu.Unlock()
	for range 24 * 120 {
		d.heartbeat()
		d.allClear(t.Context())
		d.pilot.askRenewal(t.Context())
		clock.add(30 * time.Second)
	}
	relay.mu.Lock()
	n = len(relay.requests) - n
	relay.mu.Unlock()
	if v := d.pilotView(); n != 1 || v.Active || !v.Refused || d.pilot.st.Ended != nil {
		t.Fatalf("on day 3: %d requests, active %v, refused %v, ended %v", n, v.Active, v.Refused, d.pilot.st.Ended != nil)
	}
	newer := signedTransaction(monthly, wireT0.Add(90*24*time.Hour))
	if err := d.pilot.setProof(newer); err != nil || d.pilot.st.Proof != newer {
		t.Fatalf("a purchase handed on: %v, stored %v", err, d.pilot.st.Proof == newer)
	}
}

// A refusal under an older purchase, as the stop of its watch gets, leaves the status of
// the stored one alone: the relay refused that purchase, not this computer's.
func TestARefusalUnderAnOlderPurchaseIsNotTheLastRefusal(t *testing.T) {
	d, _, clock := pilotDaemon(t)
	notSubscribed := &push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed}
	older, stored := signedTransaction(monthly, wireT0.Add(30*24*time.Hour)), signedTransaction(monthly, wireT0.Add(60*24*time.Hour))
	d.pilot.setProof(older)
	d.pilot.paid(older, notSubscribed)
	d.pilot.setProof(stored)
	d.pilot.paid(stored, nil)
	d.pilot.paid(stored, &push.Error{Status: http.StatusForbidden, Code: push.CodeOverQuota})
	refused := d.pilotView().LastRefusalAt
	clock.add(time.Minute)
	d.pilot.paid(older, notSubscribed)
	if v := d.pilotView(); !v.Active || v.LastRefusal != push.CodeOverQuota || v.LastRefusalAt == nil || !v.LastRefusalAt.Equal(*refused) {
		t.Fatalf("active %v, last refusal %q at %v, the stored purchase's own at %v", v.Active, v.LastRefusal, v.LastRefusalAt, refused)
	}
}

// The last refusal keeps whether it was the day's notifications, and when its Retry-After
// ends, for status's line, until a refusal that isn't. The fake relay answers as the
// relay's problem() does, with error and code alone.
func TestTheLastRefusalKeepsTheDaysLimit(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	stored := signedTransaction(monthly, wireT0.Add(30*24*time.Hour))
	d.pilot.setProof(stored)
	relay.setRefuse(&push.Error{Status: http.StatusTooManyRequests, Code: push.CodeRateLimited, RetryAfter: 10 * time.Hour})
	if _, err := d.pilot.relay.Send(t.Context(), stored, d.pilot.connectorID(), nil); err == nil {
		t.Fatal("the refused send succeeded")
	}
	v := d.pilotView()
	if v.LastRefusal != push.CodeRateLimited || v.LastRefusalReason != push.ReasonDay || v.LastRefusalAt == nil || v.LastRefusalUntil == nil ||
		v.LastRefusalUntil.Sub(*v.LastRefusalAt) != 10*time.Hour {
		t.Fatalf("the day's limit: %q %q at %v until %v", v.LastRefusal, v.LastRefusalReason, v.LastRefusalAt, v.LastRefusalUntil)
	}
	// The same answer to a box PUT is the day's writes, not its notifications.
	clock.add(time.Minute)
	if _, _, _, err := d.pilot.relay.Put(t.Context(), stored, d.pilot.connectorID(), push.BoxManifest, "abc", []byte("x"), 1, time.Time{}); err == nil {
		t.Fatal("the refused PUT succeeded")
	}
	if v := d.pilotView(); v.LastRefusal != push.CodeRateLimited || v.LastRefusalReason != "" || v.LastRefusalUntil == nil || v.LastRefusalUntil.Sub(*v.LastRefusalAt) != 10*time.Hour {
		t.Fatalf("a box PUT's: %q %q until %v", v.LastRefusal, v.LastRefusalReason, v.LastRefusalUntil)
	}
	clock.add(time.Minute)
	d.pilot.paid(stored, &push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed})
	if v := d.pilotView(); v.LastRefusal != push.CodeNotSubscribed || v.LastRefusalReason != "" || v.LastRefusalUntil != nil {
		t.Fatalf("a refusal after it: %q %q until %v", v.LastRefusal, v.LastRefusalReason, v.LastRefusalUntil)
	}
}

// The last refusal goes with the purchase it came under, and with a request the relay
// takes under it, so pilot-light never shows one a working purchase outlived.
func TestTheLastRefusalClears(t *testing.T) {
	notSubscribed := &push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed}
	tooMany := &push.Error{Status: http.StatusForbidden, Code: push.CodeTooManyConnectors}
	first, second := signedTransaction(monthly, wireT0.Add(30*24*time.Hour)), signedTransaction(monthly, wireT0.Add(60*24*time.Hour))
	for _, c := range []struct {
		name   string
		refuse *push.Error
		then   func(*pilot, *testClock)
	}{
		{"a new purchase stored", notSubscribed, func(p *pilot, _ *testClock) { p.setProof(second) }},
		{"the purchase forgotten", tooMany, func(p *pilot, _ *testClock) { p.forgetProof() }},
		{"a request accepted", tooMany, func(p *pilot, clock *testClock) { clock.add(time.Minute); p.paid(first, nil) }},
		{"a newer purchase the relay hands back", tooMany, func(p *pilot, _ *testClock) { p.answered(first, second, time.Time{}) }},
	} {
		t.Run(c.name, func(t *testing.T) {
			d, _, clock := pilotDaemon(t)
			d.pilot.setProof(first)
			d.pilot.paid(first, c.refuse)
			if lines := refusalLines(t, d, clock); len(lines) != 1 {
				t.Fatalf("after the refusal: %q", lines)
			}
			c.then(d.pilot, clock)
			if lines := refusalLines(t, d, clock); len(lines) != 0 {
				t.Errorf("after %s: %q", c.name, lines)
			}
		})
	}
}

// A limit whose Retry-After is still ahead stays the last refusal through a request the
// relay takes on another route, as the day's notifications do through the heartbeat's
// check-ins, and through the renewal an answer hands back, whose purchase the limit runs
// on in. The first request taken once it ends clears it.
func TestTheDaysLimitOutlastsARequestTaken(t *testing.T) {
	d, _, clock := pilotDaemon(t)
	stored, renewed := signedTransaction(monthly, wireT0.Add(30*24*time.Hour)), signedTransaction(monthly, wireT0.Add(60*24*time.Hour))
	d.pilot.setProof(stored)
	d.pilot.paid(stored, limitedBy(t, false, 10*time.Hour))
	clock.add(time.Minute)
	d.pilot.paid(stored, nil)
	if lines := refusalLines(t, d, clock); len(lines) != 1 || !strings.Contains(lines[0], "2,000 notifications a day") {
		t.Fatalf("a check-in taken within the day's limit: %q", lines)
	}
	d.pilot.answered(stored, renewed, time.Time{})
	if lines := refusalLines(t, d, clock); d.pilot.st.Proof != renewed || len(lines) != 1 || !strings.Contains(lines[0], "2,000 notifications a day") {
		t.Fatalf("a renewal handed back within the day's limit: stored %v, %q", d.pilot.st.Proof == renewed, lines)
	}
	clock.add(10 * time.Hour)
	d.pilot.paid(renewed, nil)
	if lines := refusalLines(t, d, clock); len(lines) != 0 {
		t.Errorf("a check-in taken after the day's limit: %q", lines)
	}
}

// A computer past its purchase's ten, or one support closed the purchase to, has no
// Pilot Light: the view says refused and why, warm starts stop, and requests still go to
// the relay, so the first it takes restores it.
func TestAComputerPastItsPurchasesLimitIsNotActive(t *testing.T) {
	for _, code := range []string{push.CodeTooManyConnectors, push.CodeClosed} {
		t.Run(code, func(t *testing.T) {
			d, relay, _ := pilotDaemon(t)
			stored := signedTransaction(monthly, wireT0.Add(30*24*time.Hour))
			d.pilot.setProof(stored)
			relay.setRefuse(&push.Error{Status: http.StatusForbidden, Code: code})
			if _, err := d.pilot.relay.Send(t.Context(), stored, d.pilot.connectorID(), nil); err == nil {
				t.Fatal("the refused send succeeded")
			}
			if v := d.pilotView(); v.Active || !v.Refused || v.RefusedFor != code || d.pilot.active() {
				t.Fatalf("refused: active %v, refused %v for %q, warm starts %v", v.Active, v.Refused, v.RefusedFor, d.pilot.active())
			}
			sends := len(relay.calls("/v1/send"))
			relay.setRefuse(nil)
			if _, err := d.pilot.relay.Send(t.Context(), stored, d.pilot.connectorID(), nil); err != nil || len(relay.calls("/v1/send")) != sends+1 {
				t.Fatalf("a send once the relay takes it: %v, %d sent", err, len(relay.calls("/v1/send"))-sends)
			}
			if v := d.pilotView(); !v.Active || v.Refused || v.RefusedFor != "" || !d.pilot.active() {
				t.Errorf("taken again: active %v, refused %v for %q", v.Active, v.Refused, v.RefusedFor)
			}
		})
	}
}

// A place that frees is taken at the next check-in, with no phone handing anything on,
// and the Offline Alert's last check-in shows only while the computer has Pilot Light.
func TestAFreedPlaceIsTakenAtTheNextCheckIn(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	stored := signedTransaction(monthly, wireT0.Add(30*24*time.Hour))
	d.pilot.setProof(stored)
	d.heartbeat()
	if v := d.pilotView(); !v.Active || v.CheckedIn == nil {
		t.Fatalf("checked in: %+v", v)
	}
	relay.setRefuse(&push.Error{Status: http.StatusForbidden, Code: push.CodeTooManyConnectors})
	clock.add(heartbeatEvery)
	d.heartbeat()
	if v := d.pilotView(); v.Active || v.RefusedFor != push.CodeTooManyConnectors || v.CheckedIn != nil {
		t.Fatalf("a check-in refused: active %v, refused for %q, checked in %v", v.Active, v.RefusedFor, v.CheckedIn)
	}
	relay.setRefuse(nil)
	clock.add(time.Hour)
	d.heartbeat()
	if v := d.pilotView(); !v.Active || v.Refused || v.CheckedIn == nil || !v.CheckedIn.Equal(clock.now()) {
		t.Errorf("a check-in taken an hour on: active %v, refused %v, checked in %v", v.Active, v.Refused, v.CheckedIn)
	}
}

// A purchase handed on takes the place of one that leaves this computer no place, and
// the old one's refusal goes with it.
func TestAPurchaseHandedOnReplacesOneWithNoPlace(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	full, other := signedTransaction(monthly, wireT0.Add(30*24*time.Hour)), signedTransaction(monthly, wireT0.Add(60*24*time.Hour))
	d.pilot.setProof(full)
	d.pilot.paid(full, &push.Error{Status: http.StatusForbidden, Code: push.CodeTooManyConnectors})
	if err := d.pilot.setProof(other); err != nil || d.pilot.st.Proof != other {
		t.Fatalf("handed on: %v, stored %v", err, d.pilot.st.Proof == other)
	}
	if v := d.pilotView(); !v.Active || v.Refused || v.LastRefusal != "" || v.LastRefusalAt != nil {
		t.Errorf("after: active %v, refused %v, last refusal %q at %v", v.Active, v.Refused, v.LastRefusal, v.LastRefusalAt)
	}
}

// The purchase with no place here, handed on again, is asked about at once, as a place
// may have freed.
func TestAFullPurchaseHandedOnAgainIsAskedAboutAtOnce(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	full := signedTransaction(monthly, wireT0.Add(30*24*time.Hour))
	d.pilot.setProof(full)
	relay.setRefuse(&push.Error{Status: http.StatusForbidden, Code: push.CodeTooManyConnectors})
	d.pilot.askRenewal(t.Context())
	if v := d.pilotView(); v.RefusedFor != push.CodeTooManyConnectors {
		t.Fatalf("not refused: %+v", v)
	}
	clock.add(2 * time.Minute)
	asks := emptySends(relay)
	d.pilot.askRenewal(t.Context())
	if emptySends(relay) != asks {
		t.Fatal("asked again with nothing handed on")
	}
	d.pilot.setProof(full)
	d.pilot.askRenewal(t.Context())
	if emptySends(relay) != asks+1 {
		t.Errorf("handed on again: %d asks", emptySends(relay)-asks)
	}
}

// A check-in under the stored purchase that leaves this computer no place stops the
// watch an older purchase holds, which no check-in holds now, so it can't alert.
func TestARefusedCheckInStopsAnOlderPurchasesWatch(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	older, full := signedTransaction(monthly, wireT0.Add(30*24*time.Hour)), signedTransaction(monthly, wireT0.Add(60*24*time.Hour))
	d.pilot.setProof(older)
	d.heartbeat()
	if d.pilot.st.Watched != older {
		t.Fatal("not watching")
	}
	d.pilot.update(func(st *pilotState) { st.Proof = full }) // as a purchase stored in its place
	refused := false
	relay.mu.Lock()
	relay.refuseFor = func(path string) *push.Error {
		if path == "/v1/heartbeat" && !refused { // the check-in under full, and not the stop after it
			refused = true
			return &push.Error{Status: http.StatusForbidden, Code: push.CodeTooManyConnectors}
		}
		return nil
	}
	relay.mu.Unlock()
	clock.add(time.Minute)
	before := len(relay.calls("/v1/heartbeat"))
	d.heartbeat()
	beats := relay.calls("/v1/heartbeat")[before:]
	if len(beats) != 2 || beats[0].Body["proof"] != full || beats[1].Body["proof"] != older || len(beats[1].Body["down"].([]any)) != 0 || d.pilot.st.Watched != "" {
		t.Fatalf("beats %+v, watched %q", beats, d.pilot.st.Watched)
	}
}

// Past a day and 15 minutes of refusals that leave this computer no place, as for a
// 402, a registration answers that the computer notifies no phone.
func TestALimitRefusalPastItsDayNotifiesNoPhone(t *testing.T) {
	d, _, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	stored := signedTransaction(monthly, wireT0.Add(30*24*time.Hour))
	d.pilot.setProof(stored)
	d.pilot.paid(stored, &push.Error{Status: http.StatusForbidden, Code: push.CodeTooManyConnectors})
	clock.add(refusedWhile - time.Minute)
	if rec := register(n, ownerID, phone.body(true)); strings.TrimSpace(rec.Body.String()) != `{"notifies":true,"push":true}` {
		t.Errorf("under refusedWhile: %d %s", rec.Code, rec.Body)
	}
	clock.add(time.Minute)
	if rec := register(n, ownerID, phone.body(true)); strings.TrimSpace(rec.Body.String()) != `{"notifies":false,"push":false}` {
		t.Errorf("refusedWhile on: %d %s", rec.Code, rec.Body)
	}
}

// Past a day of refusals that leave this computer no place, its phones have let their
// addresses go, and a notify answers the relay's refusal, not that nobody allowed the
// app's notifications.
func TestANotifyWithNoPlaceSaysWhy(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	phone := newDevice(t, "a1")
	register(d.nodes["coach"], ownerID, fmt.Sprintf(`{"key": %q, "alerts": true, "wakes": true, "sleep": true}`, phone.key)) // its address let go
	stored := signedTransaction(monthly, wireT0.Add(30*24*time.Hour))
	d.pilot.setProof(stored)
	d.pilot.paid(stored, &push.Error{Status: http.StatusForbidden, Code: push.CodeTooManyConnectors})
	clock.add(refusedWhile)
	sends := len(relay.calls("/v1/send"))
	_, err := d.notify(t.Context(), "coach", nil, true, "Hi", "", "")
	var ne *notifyError
	if want := relayRefusal(&push.Error{Status: http.StatusForbidden, Code: push.CodeTooManyConnectors}, clock.now()).(*notifyError); !asNotify(err, &ne) || *ne != *want || len(relay.calls("/v1/send")) != sends {
		t.Errorf("notify: %v, %d sent, want %v", err, len(relay.calls("/v1/send"))-sends, want)
	}
	// Nor does it count among those no server delivered for want of a subscription.
	if v := d.pilotView(); len(v.Apps) != 1 || v.Apps[0].Refused != 0 {
		t.Errorf("counted: %+v", v.Apps)
	}
}

// The relay's latest refusal of the stored purchase is the one that counts: a 403 after a
// 402, or a 402 after a 403, leaves the computer as the later one alone would.
func TestTheLatestRefusalCounts(t *testing.T) {
	notSubscribed := &push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed}
	noPlace := &push.Error{Status: http.StatusForbidden, Code: push.CodeTooManyConnectors}
	after := func(answers ...*push.Error) string {
		d, _, _ := pilotDaemon(t)
		stored := signedTransaction(monthly, wireT0.Add(30*24*time.Hour))
		d.pilot.setProof(stored)
		for _, e := range answers {
			d.pilot.paid(stored, e)
		}
		v := d.pilotView()
		return fmt.Sprintf("active %v, refused %v for %q, held %v, notifies %v, no place %q", v.Active, v.Refused, v.RefusedFor, d.pilot.held(stored), d.pilot.notifies(), d.pilot.noPlaceCode(stored))
	}
	for _, order := range [][2]*push.Error{{notSubscribed, noPlace}, {noPlace, notSubscribed}} {
		if got, want := after(order[0], order[1]), after(order[1]); got != want {
			t.Errorf("%s then %s: %s, want %s", order[0].Code, order[1].Code, got, want)
		}
	}
}

// refusalLines are the lines pilot-light shows of the relay's last refusal now.
func refusalLines(t *testing.T, d *daemon, clock *testClock) []string {
	t.Helper()
	v := d.pilotView()
	var lines []string
	for _, line := range pilotRelayLines(&v, clock.now(), t.TempDir()) {
		if strings.Contains(line, "last refused") {
			lines = append(lines, line)
		}
	}
	return lines
}

// limitedBy is the error the relay's rate_limited answer to a send, or to a box PUT when
// box is set, gives with a Retry-After of after: the body the relay's problem() writes
// (relay src/index.ts), error and code, never which limit it was.
func limitedBy(t *testing.T, box bool, after time.Duration) *push.Error {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Retry-After", strconv.Itoa(int(after/time.Second)))
		w.WriteHeader(http.StatusTooManyRequests)
		io.WriteString(w, `{"error":"Too many requests. Try again later.","code":"rate_limited"}`)
	}))
	defer srv.Close()
	r := &push.Relay{Base: srv.URL}
	var err error
	if box {
		_, _, _, err = r.Put(t.Context(), "apple:jws", "conn", push.BoxManifest, "abc", []byte("x"), 1, time.Time{})
	} else {
		_, err = r.Send(t.Context(), "apple:jws", "conn", nil)
	}
	var e *push.Error
	if !errors.As(err, &e) {
		t.Fatalf("the relay's 429: %v", err)
	}
	return e
}

// A check-in refused after a phone handed on another purchase while it was on its way
// leaves the stored purchase's run of refusals as it was: the refusal was the older one's.
func TestARefusalAnsweredAfterAHandOnKeepsTheNewPurchasesRun(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	older, stored := signedTransaction(monthly, wireT0.Add(30*24*time.Hour)), signedTransaction(monthly, wireT0.Add(60*24*time.Hour))
	d.pilot.setProof(older)
	run := refusalOf(stored, clock.now().Add(-time.Hour))
	relay.mu.Lock()
	relay.refuseFor = func(path string) *push.Error {
		if path != "/v1/heartbeat" {
			return nil
		}
		// The hand-on, as the check-in is on its way.
		if err := d.pilot.update(func(st *pilotState) { st.Proof, st.Refusal = stored, run }); err != nil {
			t.Error(err)
		}
		return &push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed}
	}
	relay.mu.Unlock()
	d.heartbeat()
	if beats := relay.calls("/v1/heartbeat"); len(beats) != 1 || beats[0].Body["proof"] != older {
		t.Fatalf("%d check-ins", len(beats))
	}
	if r := d.pilot.st.Refusal; r == nil || *r != *run {
		t.Fatalf("the stored purchase's run is gone (%v) or moved from %v", r == nil, run.At)
	}
}

// The stop as the connector ends for good, at an uninstall or a rollback to a release
// that may have no Pilot Light, sends the all-clear it hears is owed before it goes.
func TestTheLastStopSendsTheAllClearItOwes(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	phone := newDevice(t, "a1")
	register(d.nodes["coach"], ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.heartbeat()
	clock.add(time.Hour) // asleep, and the relay sent the alert
	relay.mu.Lock()
	relay.alertedAt = clock.now().Add(-30 * time.Minute).Unix()
	relay.mu.Unlock()
	d.pilot.end()
	d.endHeartbeat()
	var to []string
	for _, c := range relay.calls("/v1/send") {
		for _, m := range c.Body["messages"].([]any) {
			to = append(to, tokenOf(m))
		}
	}
	if len(relay.calls("/v1/heartbeat/stop")) != 1 || !slices.Equal(to, []string{phone.token}) {
		t.Fatalf("%d stops, the all-clear to %d phones", len(relay.calls("/v1/heartbeat/stop")), len(to))
	}
}

// The ask after a watch's end owes the all-clear for the alert it hears of to the phones
// the alert went to, as the check-in that armed the watch had them, not every phone.
func TestTheEndedAsksAllClearGoesWhereTheAlertWent(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	iphone, pixel := newDevice(t, "a1"), newDevice(t, "b2")
	register(d.nodes["coach"], ownerID, iphone.body(true))
	register(d.nodes["coach"], Identity{Login: ownerID.Login, Name: ownerID.Name, DeviceID: "nPixel"}, pixel.body(true))
	relay.mu.Lock()
	relay.sleepRefused[pixel.token] = true // past the relay's line of phones
	relay.mu.Unlock()
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.heartbeat()
	setAlerts(d.pilot, false)
	clock.add(time.Minute)
	d.heartbeat() // the empty check-in that ends the watch
	relay.mu.Lock()
	relay.alertedAt = clock.now().Unix() // the alarm's send it overtook landed
	relay.mu.Unlock()
	clock.add(endedWait)
	d.heartbeat()
	d.allClear(t.Context())
	var to []string
	for _, c := range relay.calls("/v1/send") {
		for _, m := range c.Body["messages"].([]any) {
			to = append(to, tokenOf(m))
		}
	}
	if !slices.Equal(to, []string{iphone.token}) {
		t.Fatalf("the all-clear went to %d phones, the alert to 1: %v", len(to), slices.Contains(to, pixel.token))
	}
}

// A check-in whose every phone the relay's line refused leaves its alert reaching none, so
// the alert it hears of after, a restart between or not, owes no phone an all-clear.
func TestAnAlertPastTheLineForEveryPhoneOwesNoAllClear(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	phone := newDevice(t, "a1")
	register(d.nodes["coach"], ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.heartbeat()
	relay.mu.Lock()
	relay.sleepRefused[phone.token] = true
	relay.mu.Unlock()
	clock.add(heartbeatEvery)
	d.heartbeat()
	var saved pilotState
	if b, err := os.ReadFile(d.pilot.path); err != nil || json.Unmarshal(b, &saved) != nil || saved.AlertTo == nil || len(saved.AlertTo) != 0 {
		t.Fatalf("saved for a restart: %v, %q", err, saved.AlertTo)
	}
	relay.mu.Lock()
	relay.alertedAt = clock.now().Unix()
	relay.mu.Unlock()
	clock.add(time.Hour)
	d.heartbeat()
	d.allClear(t.Context())
	if n := len(relay.calls("/v1/heartbeat")); n != 3 || len(relay.calls("/v1/send")) != 0 || d.pilot.st.AllClear != nil {
		t.Fatalf("%d check-ins, %d sends, owed %+v", n, len(relay.calls("/v1/send")), d.pilot.st.AllClear)
	}
}

// A check-in the relay's rate limit refused armed nothing, so the alert the next one hears
// of has its all-clear go only to the phones a check-in the relay took had.
func TestARateLimitedCheckInAddsNoPhoneToTheAllClear(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	phone, tablet := newDevice(t, "a1"), newDevice(t, "b2")
	register(d.nodes["coach"], ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.heartbeat()
	register(d.nodes["coach"], Identity{Login: ownerID.Login, Name: ownerID.Name, DeviceID: "nIPad"}, tablet.body(true))
	relay.setRefuse(&push.Error{Status: http.StatusTooManyRequests, Code: "rate_limited", Message: "Too many requests."})
	clock.add(heartbeatEvery)
	d.heartbeat()
	relay.mu.Lock()
	relay.refuse, relay.alertedAt = nil, clock.now().Unix()
	relay.mu.Unlock()
	clock.add(heartbeatEvery)
	d.heartbeat()
	d.allClear(t.Context())
	var to []string
	for _, c := range relay.calls("/v1/send") {
		for _, m := range c.Body["messages"].([]any) {
			to = append(to, tokenOf(m))
		}
	}
	if n := len(relay.calls("/v1/heartbeat")); n != 3 || !slices.Equal(to, []string{phone.token}) {
		t.Fatalf("%d check-ins, the all-clear to %d phones, the tablet's among them %v", n, len(to), slices.Contains(to, tablet.token))
	}
}

// The ask after a watch's end waits endedWait from the answer of the empty check-in that
// ended it, however long that took to come.
func TestTheEndedAskWaitsFromTheAnswer(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.heartbeat()
	setAlerts(d.pilot, false)
	clock.add(time.Minute)
	relay.mu.Lock()
	relay.refuseFor = func(string) *push.Error {
		clock.add(2 * time.Minute) // a slow answer
		return nil
	}
	relay.mu.Unlock()
	d.heartbeat() // the empty check-in that ends the watch
	relay.mu.Lock()
	relay.refuseFor = nil
	relay.mu.Unlock()
	beats := len(relay.calls("/v1/heartbeat"))
	clock.add(endedWait - time.Minute)
	d.heartbeat()
	if n := len(relay.calls("/v1/heartbeat")) - beats; n != 0 {
		t.Fatalf("asked %d times %v after the answer", n, endedWait-time.Minute)
	}
	clock.add(time.Minute)
	d.heartbeat()
	if n := len(relay.calls("/v1/heartbeat")) - beats; n != 1 {
		t.Fatalf("asked %d times endedWait after the answer", n)
	}
}

// The ask after a watch's end that fails goes again a minute on, as a failed stop does,
// so the all-clear for an alert the end overtook waits no hour.
func TestAFailedEndedAskGoesAgainAMinuteOn(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.heartbeat()
	setAlerts(d.pilot, false)
	clock.add(time.Minute)
	d.heartbeat() // the empty check-in that ends the watch
	relay.mu.Lock()
	relay.alertedAt = clock.now().Unix() // the alarm's send it overtook landed
	relay.mu.Unlock()
	clock.add(endedWait)
	relay.setRefuse(errCut)
	d.heartbeat()
	relay.setRefuse(nil)
	for range 2 {
		clock.add(time.Minute)
		d.heartbeat()
	}
	if d.pilot.st.AllClear == nil {
		t.Fatalf("no all-clear owed 2 minutes after the failed ask: %d check-ins", len(relay.calls("/v1/heartbeat")))
	}
}

// A clock set back after a watch's end holds the ask after it endedWait on, by when a
// send the end overtook has landed, rather than asking at once.
func TestTheEndedAskAfterAClockSetBack(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.heartbeat()
	setAlerts(d.pilot, false)
	clock.add(time.Minute)
	d.heartbeat() // the empty check-in that ends the watch
	beats := len(relay.calls("/v1/heartbeat"))
	clock.step(-5 * time.Minute)
	clock.add(time.Minute)
	d.heartbeat()
	if n := len(relay.calls("/v1/heartbeat")) - beats; n != 0 {
		t.Fatalf("asked %d times a minute after the answer", n)
	}
	clock.add(endedWait + 4*time.Minute)
	d.heartbeat()
	if n := len(relay.calls("/v1/heartbeat")) - beats; n != 1 {
		t.Fatalf("asked %d times endedWait after the answer on the clock set back", n)
	}
}

// The loop's ticks come a little early or late, and a wait of whole ticks still ends on
// the tick it's due, not the one after.
func TestCheckInOnTheTickItsDue(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.heartbeat()
	clock.add(d.pilot.every)
	relay.setRefuse(&push.Error{Status: 503, Code: "unavailable"})
	d.heartbeat()
	n := len(relay.calls("/v1/heartbeat"))
	clock.add(time.Minute - 5*time.Millisecond)
	d.heartbeat()
	if len(relay.calls("/v1/heartbeat")) == n {
		t.Error("a tick a little early waited for the next")
	}
}

func samDevAfterClaim(t *testing.T, d *daemon) Identity {
	claimSam(t, d)
	return samDev
}

// An unpublished app's notify token goes with it, so a process it left running can't
// notify the people of another app published later under its slug.
func TestAnUnpublishedAppsTokenGoes(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	if err := d.serveNotify(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { close(d.stopping()) })
	// coach's node runs; diary's process got a token though its node never started.
	tokens := []string{}
	for _, slug := range []string{"coach", "diary"} {
		tokens = append(tokens, strings.TrimPrefix(d.notifyEnv(slug)[1], "OVENLIGHT_NOTIFY_TOKEN="))
	}
	saveUnpublished(t, d, "coach", "diary")
	if err := d.reload(); err != nil {
		t.Fatal(err)
	}
	for _, token := range tokens {
		if slug, ok := d.pilot.tokenApp(token); ok {
			t.Errorf("the unpublished app's token still names %q", slug)
		}
	}
}

func TestNotifyServer(t *testing.T) {
	d, relay, _ := pilotDaemon(t)
	n := d.nodes["coach"]
	register(n, ownerID, newDevice(t, "a1").body(true))
	if err := d.serveNotify(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { close(d.stopping()) })
	env := d.notifyEnv("coach")
	if len(env) != 2 || !strings.HasPrefix(env[0], "OVENLIGHT_NOTIFY_URL=http://127.0.0.1:") || !strings.HasPrefix(env[1], "OVENLIGHT_NOTIFY_TOKEN=") {
		t.Fatalf("env = %v", env)
	}
	if again := d.notifyEnv("coach"); again[1] != env[1] {
		t.Fatal("a second start of the app got another token")
	}
	if other := d.notifyEnv("other"); other[1] == env[1] {
		t.Fatal("two apps share a token")
	}
	url, token := strings.TrimPrefix(env[0], "OVENLIGHT_NOTIFY_URL="), strings.TrimPrefix(env[1], "OVENLIGHT_NOTIFY_TOKEN=")
	post := func(token, body string, edit func(*http.Request)) (*http.Response, string) {
		req, _ := http.NewRequest(http.MethodPost, url, strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+token)
		if edit != nil {
			edit(req)
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		b, _ := io.ReadAll(resp.Body)
		return resp, string(b)
	}
	if resp, body := post(token, `{"to": "everyone", "title": "Hi"}`, nil); resp.StatusCode != 402 || !strings.Contains(body, codeNotSubscribed) {
		t.Fatalf("without Pilot Light: %d %s", resp.StatusCode, body)
	}
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	if resp, body := post(token, `{"to": "everyone", "title": "Hi", "path": "/x"}`, nil); resp.StatusCode != 200 || body != "{\"devices\":1}\n" {
		t.Fatalf("everyone: %d %s", resp.StatusCode, body)
	}
	if resp, body := post(token, `{"to": ["alex@example.com"], "title": "Hi"}`, nil); resp.StatusCode != 200 || body != "{\"devices\":1}\n" {
		t.Fatalf("by ID: %d %s", resp.StatusCode, body)
	}
	if len(relay.calls("/v1/send")) != 2 {
		t.Fatal("the relay wasn't sent both")
	}
	for name, c := range map[string]struct {
		token, body string
		edit        func(*http.Request)
		want        int
	}{
		"wrong token":   {"nope", `{"to": "everyone", "title": "Hi"}`, nil, 401},
		"another app":   {strings.TrimPrefix(d.notifyEnv("other")[1], "OVENLIGHT_NOTIFY_TOKEN="), `{"to": "everyone", "title": "Hi"}`, nil, 404},
		"bad to":        {token, `{"to": "Sam", "title": "Hi"}`, nil, 400},
		"no title":      {token, `{"to": "everyone"}`, nil, 400},
		"another Host":  {token, `{"to": "everyone", "title": "Hi"}`, func(r *http.Request) { r.Host = "evil.example" }, 421},
		"GET":           {token, ``, func(r *http.Request) { r.Method = http.MethodGet }, 405},
		"another route": {token, ``, func(r *http.Request) { r.URL.Path = "/v1/other" }, 404},
	} {
		if resp, body := post(c.token, c.body, c.edit); resp.StatusCode != c.want {
			t.Errorf("%s: %d %s", name, resp.StatusCode, body)
		}
	}
	d.pilot.limit = &push.Limiter{PerPerson: 0, PerApp: 0, Window: time.Hour, PerAppDay: 1000}
	if resp, _ := post(token, `{"to": "everyone", "title": "Hi"}`, nil); resp.StatusCode != 429 || resp.Header.Get("Retry-After") != "3600" {
		t.Fatalf("limited: %d, Retry-After %q", resp.StatusCode, resp.Header.Get("Retry-After"))
	}
}

func TestResolvePeople(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	app, owner := d.nodes["coach"].App(), d.nodes["coach"].ownerLogin()
	sam := claimSam(t, d)
	got, err := d.resolvePeople(app, owner, []string{"sam", "Alex", "ALEX@example.com", sam, "guest:other"})
	if err != nil || strings.Join(got, ",") != strings.Join([]string{sam, owner, owner, sam, "guest:other"}, ",") {
		t.Fatalf("resolvePeople = %v, %v", got, err)
	}
	if _, err := d.resolvePeople(app, owner, []string{"Kim"}); err == nil || !strings.Contains(err.Error(), "nobody called") {
		t.Fatalf("unknown: %v", err)
	}
	// The person ID ovenlight guests prints, as share, revoke and guests --move take it.
	if got, err := d.resolvePeople(app, owner, []string{strings.TrimPrefix(sam, "guest:")}); err != nil || !slices.Equal(got, []string{sam}) {
		t.Fatalf("a person ID: %v, %v", got, err)
	}
	// A name with a character that doesn't show, as a group joiner may give, is found as
	// revoke and share find it (see sameName).
	d.sh.mu.Lock()
	d.sh.st.Guests = append(d.sh.st.Guests, Guest{DeviceID: "nAnnie", Person: "annie", Name: "Annie\u200d", App: "coach"})
	d.sh.mu.Unlock()
	if got, err := d.resolvePeople(app, owner, []string{"Annie", "Al\u200bex"}); err != nil || strings.Join(got, ",") != "guest:annie,"+owner {
		t.Fatalf("names with a character that doesn't show: %v, %v", got, err)
	}
	d.sh.mu.Lock()
	d.sh.st.Guests = append(d.sh.st.Guests, Guest{DeviceID: "nOther", Person: "other", Name: "Sam", App: "coach"})
	d.sh.mu.Unlock()
	if _, err := d.resolvePeople(app, owner, []string{"Sam"}); err == nil || !strings.Contains(err.Error(), "more than one") {
		t.Fatalf("ambiguous: %v", err)
	}
}

func TestPilotLine(t *testing.T) {
	now := time.Date(2026, 10, 27, 12, 0, 0, 0, time.Local)
	exp := time.Date(2026, 11, 12, 10, 0, 0, 0, time.Local)
	past := time.Date(2020, 1, 1, 10, 0, 0, 0, time.Local)
	for v, want := range map[*pilotView]string{
		nil: "Pilot Light: restart the connector to use it.",
		{}:  "Pilot Light: off on this computer. If you already have it, open Ovenlight on your phone while this computer is awake. Otherwise, it's a subscription you can start in Ovenlight under Settings > Pilot Light. With Pilot Light, the offline alert will be off",
		// Alert settings changed before a purchase show they took.
		{Quiet: &quietHours{"23:00", "07:00"}}:                  "Settings > Pilot Light. With Pilot Light, the offline alert will be off (`ovenlight pilot-light alerts on` turns it on), quiet hours 23:00 to 07:00 (this computer's time).",
		{Alerts: true, AlertsDefault: true}:                     "Settings > Pilot Light. With Pilot Light, the offline alert will be on (the default, since this computer isn't a laptop that sleeps when closed).",
		{Active: true, Expires: &exp, Alerts: true, Devices: 1}: "Pilot Light: on, this period runs to 12 Nov 2026\n  Offline Alert: on",
		{Active: true, Expires: &exp, Devices: 2}:               "\n  Offline Alert: off (`ovenlight pilot-light alerts on` turns it on)",
		// A refund leaves the period's end ahead, so the line names no end.
		{Refused: true, Expires: &exp, Devices: 2}:               "Pilot Light: Pilot Light's relay no longer accepts the purchase this computer holds. Once the subscription is active again, or you subscribe again, open Ovenlight on the phone with the subscription. 2 phones registered in all.",
		{Refused: true, Expires: &past, Devices: 2}:              "Pilot Light: Pilot Light's relay no longer accepts the purchase this computer holds, which ran to 1 Jan 2020. Once the subscription is active again, or you subscribe again, open Ovenlight on the phone with the subscription. 2 phones registered in all.",
		{Active: true, Expires: &past, Alerts: true, Devices: 1}: "on, renewing: the purchase this computer holds ran to 1 Jan 2020, and Pilot Light's relay checks its renewal with the store that sold it\n  Offline Alert: on",
		// Another store's purchase shows no product or expiry.
		{Active: true, Alerts: true, Devices: 3, SleepPhoneLimit: 2}: "Pilot Light: on\n  Offline Alert: on, though the relay can't reach 2 phones of yours, past Pilot Light's limit of 20 phones",
		{Active: true, Alerts: true, Devices: 4, SleepPhoneLimit: 2, SleepPhones: 3, SleepPhonesSeen: []time.Time{now.Add(-11*24*time.Hour - time.Hour), now, now}}: "Pilot Light: on\n  Offline Alert: on for 3 of your phones, though the relay can't reach 2 phones of yours, past Pilot Light's limit of 20 phones",
		{Refused: true, Devices: 1}: "Pilot Light: Pilot Light's relay no longer accepts the purchase this computer holds. Once the subscription is active again, or you subscribe again, open Ovenlight on the phone with the subscription. 1 phone registered in all.",
		// The sleep alert's default says why, and quiet hours show as this computer's time.
		{Active: true, Alerts: true, AlertsDefault: true, Devices: 1}:                  "Pilot Light: on\n  Offline Alert: on",
		{Active: true, AlertsDefault: true, Devices: 1}:                                "Pilot Light: on\n  Offline Alert: off (the default for a laptop that sleeps when closed, and `ovenlight pilot-light alerts on` turns it on)",
		{Active: true, Alerts: true, Quiet: &quietHours{"23:00", "07:00"}, Devices: 1}: "Pilot Light: on\n  Offline Alert: on\n  Quiet hours: 23:00 to 07:00, this computer's time",
	} {
		if got := pilotLine(v, now); !strings.Contains(got, want) || v != nil && v.Active && !strings.HasSuffix(got, want) {
			t.Errorf("pilotLine(%+v) = %q, want %q in it", v, got, want)
		}
	}
}

// pilot-light says how many of the owner's phones the offline alert is for, and asks for
// Ovenlight to be opened on any quiet for more than 60 days, counting the day an unchanged
// registration waits to be written. A phone with no time recorded leaves the ask out.
func TestPilotLineSaysWhenThePhonesLastSaidSo(t *testing.T) {
	now := time.Date(2026, 10, 27, 12, 0, 0, 0, time.Local)
	ago := func(d ...time.Duration) (out []time.Time) {
		for _, d := range d {
			out = append(out, now.Add(-d))
		}
		return out
	}
	const day = 24 * time.Hour
	for _, c := range []struct {
		phones int
		seen   []time.Time
		line   string
	}{
		{1, ago(2 * time.Hour), "Pilot Light: on\n  Offline Alert: on for your phone"},
		{3, ago(11*day+3*time.Hour, 2*day, time.Hour), "Pilot Light: on\n  Offline Alert: on for 3 of your phones"},
		{1, ago(60*day + 12*time.Hour), "Pilot Light: on\n  Offline Alert: on for your phone"},
		{1, ago(75 * day), "Pilot Light: on\n  Offline Alert: on for your phone. It hasn't said so in over 60 days: opening Ovenlight on it checks it still gets the alert."},
		{2, ago(75*day, 3*day), "Pilot Light: on\n  Offline Alert: on for 2 of your phones. One hasn't said so in over 60 days: opening Ovenlight on each checks it still gets the alert."},
		{3, ago(90*day, 70*day, day), "Pilot Light: on\n  Offline Alert: on for 3 of your phones. 2 of them haven't said so in over 60 days: opening Ovenlight on each checks it still gets the alert."},
		{3, ago(75*day, day), "Pilot Light: on\n  Offline Alert: on for 3 of your phones"},
	} {
		v := &pilotView{Active: true, Alerts: true, Devices: 4, SleepPhones: c.phones, SleepPhonesSeen: c.seen}
		if got := pilotLine(v, now); got != c.line {
			t.Errorf("%d phones seen %v:\n got %q\nwant %q", c.phones, c.seen, got, c.line)
		}
	}
}

// A computer with no place under its purchase says why in pilot-light's first line, and
// its last refusal, the same reason, doesn't say it again. A refused purchase's own
// line stays as it is.
func TestPilotLineSaysWhyAComputerHasNoPlace(t *testing.T) {
	now := time.Date(2026, 10, 27, 12, 0, 0, 0, time.Local)
	at := time.Date(2026, 10, 27, 11, 40, 0, 0, time.Local)
	dir, code := savedConnector(t)
	for _, c := range []struct {
		code       string
		line, last string
	}{
		{push.CodeTooManyConnectors,
			"Pilot Light: off on this computer, since this purchase is in use on the 10 computers it allows. A place frees 30 days after its computer last reached the relay. If some of them aren't yours, write to team@snowyghost.com with the codes that ovenlight pilot-light shows on the computers to keep. 2 phones registered in all.",
			"Pilot Light's relay last refused this computer at 11:40 AM."},
		{push.CodeClosed,
			"Pilot Light: off on this computer, since support closed this purchase to all but the computers it named. 2 phones registered in all.",
			"Pilot Light's relay last refused this computer at 11:40 AM. To add this computer, write to team@snowyghost.com with the order number on your Pilot Light receipt and this computer's code, " + code + ". Pilot Light starts again on its own once support adds it."},
		{push.CodeNotSubscribed,
			"Pilot Light: Pilot Light's relay no longer accepts the purchase this computer holds. Once the subscription is active again, or you subscribe again, open Ovenlight on the phone with the subscription. 2 phones registered in all.",
			"Pilot Light's relay last refused this computer at 11:40 AM."},
	} {
		v := &pilotView{Refused: true, RefusedFor: c.code, Devices: 2, LastRefusal: c.code, LastRefusalAt: &at}
		if got := pilotLine(v, now); got != c.line {
			t.Errorf("%s: pilotLine = %q, want %q", c.code, got, c.line)
		}
		if got := pilotRelayLines(v, now, dir); len(got) != 1 || got[0] != c.last {
			t.Errorf("%s: pilotRelayLines = %q, want %q", c.code, got, c.last)
		}
	}
}

func TestPilotRelayLines(t *testing.T) {
	now := time.Date(2026, 10, 27, 12, 0, 0, 0, time.Local)
	at := func(h, m int) *time.Time {
		t := time.Date(2026, 10, 27, h, m, 0, 0, time.Local)
		return &t
	}
	tomorrow := time.Date(2026, 10, 28, 15, 40, 0, 0, time.Local)
	dayEnd := clockAt(now.UTC().Truncate(24*time.Hour).Add(24*time.Hour), now) // as this computer's clock says 00:00 UTC
	dir, code := savedConnector(t)
	for _, c := range []struct {
		name string
		v    *pilotView
		want []string
	}{
		{"nothing set", &pilotView{Active: true}, nil},
		{"nil view", nil, nil},
		{"a pause asked for", &pilotView{MailboxHeldUntil: at(15, 40), MailboxHeldFor: push.CodeRateLimited, MailboxCopiesOnly: true},
			[]string{"Pilot Light sends no new copies to its mailbox until 3:40 PM: the relay asked for a pause. Removals still reach phones while the relay's daily room for them lasts. Keep fewer apps warm for everyone, on this computer or your others (ovenlight publish --slug <slug> --keep-warm owner), to use fewer of the relay's writes each day."}},
		{"a removal's own pause", &pilotView{MailboxHeldUntil: at(15, 40), MailboxHeldFor: push.CodeRateLimited, MailboxRemovalsHeld: true},
			[]string{"Pilot Light's mailbox sends nothing until 3:40 PM, removals included: the relay's daily room for them is spent."}},
		{"another code", &pilotView{MailboxHeldUntil: at(15, 40), MailboxHeldFor: push.CodeNotSubscribed},
			[]string{"Pilot Light's mailbox is paused until 3:40 PM: the relay refused it (not_subscribed)."}},
		{"a hold past today", &pilotView{MailboxHeldUntil: &tomorrow, MailboxHeldFor: push.CodeRateLimited, MailboxCopiesOnly: true},
			[]string{"Pilot Light sends no new copies to its mailbox until 3:40 PM on 28 Oct 2026: the relay asked for a pause. Removals still reach phones while the relay's daily room for them lasts. Keep fewer apps warm for everyone, on this computer or your others (ovenlight publish --slug <slug> --keep-warm owner), to use fewer of the relay's writes each day."}},
		{"guests' copies thinned", &pilotView{Copies: copiesThinned},
			[]string{"Copies update less often so the relay's daily writes last until 00:00 UTC (" + dayEnd + "). Yours go first. Keep fewer apps warm for everyone, on this computer or your others (ovenlight publish --slug <slug> --keep-warm owner), to use fewer of the relay's writes each day."}},
		{"guests' copies waiting", &pilotView{Copies: copiesWaiting},
			[]string{"Saved copies stop updating until 00:00 UTC (" + dayEnd + "), when Pilot Light's daily limit resets. Removals still reach phones while the relay's daily room for them lasts. Keep fewer apps warm for everyone, on this computer or your others (ovenlight publish --slug <slug> --keep-warm owner), to use fewer of the relay's writes each day."}},
		{"none left, with the pause the view shows for it", &pilotView{Copies: copiesWaiting, MailboxHeldUntil: at(15, 40), MailboxHeldFor: push.CodeRateLimited, MailboxCopiesOnly: true},
			[]string{"Saved copies stop updating until 00:00 UTC (" + dayEnd + "), when Pilot Light's daily limit resets. Removals still reach phones while the relay's daily room for them lasts. Keep fewer apps warm for everyone, on this computer or your others (ovenlight publish --slug <slug> --keep-warm owner), to use fewer of the relay's writes each day."}},
		{"too many computers", &pilotView{LastRefusal: push.CodeTooManyConnectors, LastRefusalAt: at(15, 12)},
			[]string{"Pilot Light's relay last refused this computer at 3:12 PM: this purchase is in use on the 10 computers it allows. A place frees 30 days after its computer last reached the relay. If some of them aren't yours, write to team@snowyghost.com with the codes that ovenlight pilot-light shows on the computers to keep."}},
		{"closed", &pilotView{LastRefusal: push.CodeClosed, LastRefusalAt: at(15, 12)},
			[]string{"Pilot Light's relay last refused this computer at 3:12 PM: support closed this purchase to all but the computers it named. To add this computer, write to team@snowyghost.com with the order number on your Pilot Light receipt and this computer's code, " + code + ". Pilot Light starts again on its own once support adds it."}},
		{"closed, with the mailbox's hold", &pilotView{LastRefusal: push.CodeClosed, LastRefusalAt: at(15, 12), MailboxHeldUntil: at(15, 40), MailboxHeldFor: push.CodeClosed},
			[]string{
				"Pilot Light's mailbox is paused until 3:40 PM: support closed this purchase to all but the computers it named. To add this computer, write to team@snowyghost.com with the order number on your Pilot Light receipt and this computer's code, " + code + ". Pilot Light starts again on its own once support adds it.",
				"Pilot Light's relay last refused this computer at 3:12 PM: support closed this purchase to all but the computers it named.",
			}},
		{"not subscribed", &pilotView{LastRefusal: push.CodeNotSubscribed, LastRefusalAt: at(15, 12)},
			[]string{"Pilot Light's relay last refused this computer at 3:12 PM: it didn't accept this computer's purchase."}},
		{"rate limited", &pilotView{LastRefusal: push.CodeRateLimited, LastRefusalAt: at(15, 12)},
			[]string{"Pilot Light's relay last refused this computer at 3:12 PM: it asked for a pause."}},
		{"a send's minute", &pilotView{LastRefusal: push.CodeRateLimited, LastRefusalAt: at(15, 12), LastRefusalReason: limitedBy(t, false, time.Minute).Reason, LastRefusalUntil: at(15, 13)},
			[]string{"Pilot Light's relay last refused this computer at 3:12 PM: it asked for a pause."}},
		{"a box PUT's day", &pilotView{LastRefusal: push.CodeRateLimited, LastRefusalAt: at(15, 12), LastRefusalReason: limitedBy(t, true, 6*time.Hour+28*time.Minute).Reason, LastRefusalUntil: at(21, 40)},
			[]string{"Pilot Light's relay last refused this computer at 3:12 PM: it asked for a pause."}},
		{"the day's limit", &pilotView{LastRefusal: push.CodeRateLimited, LastRefusalAt: at(15, 12), LastRefusalReason: limitedBy(t, false, 6*time.Hour+28*time.Minute).Reason, LastRefusalUntil: at(21, 40)},
			[]string{"Pilot Light's relay last refused this computer at 3:12 PM: your apps, on all your computers, had used the 2,000 notifications a day it delivers, counting each phone one reaches. It delivers more from 9:40 PM."}},
		{"the day's limit, until tomorrow", &pilotView{LastRefusal: push.CodeRateLimited, LastRefusalAt: at(15, 12), LastRefusalReason: limitedBy(t, false, 24*time.Hour).Reason, LastRefusalUntil: &tomorrow},
			[]string{"Pilot Light's relay last refused this computer at 3:12 PM: your apps, on all your computers, had used the 2,000 notifications a day it delivers, counting each phone one reaches. It delivers more from 3:40 PM on 28 Oct 2026."}},
		{"over quota", &pilotView{LastRefusal: push.CodeOverQuota, LastRefusalAt: at(15, 12)},
			[]string{"Pilot Light's relay last refused this computer at 3:12 PM: this computer's mailbox is full (1 GiB or 155,000 files)."}},
		{"an HTTP status", &pilotView{LastRefusal: "502", LastRefusalAt: at(15, 12)},
			[]string{"Pilot Light's relay last refused this computer at 3:12 PM (502)."}},
		{"a check-in", &pilotView{CheckedIn: at(14, 5)},
			[]string{"Pilot Light's relay last accepted an offline-alert check-in at 2:05 PM."}},
		{"all three", &pilotView{CheckedIn: at(9, 30), LastRefusal: "502", LastRefusalAt: at(10, 0), MailboxHeldUntil: at(15, 40), MailboxHeldFor: "503"},
			[]string{
				"Pilot Light's mailbox is paused until 3:40 PM: the relay refused it (503).",
				"Pilot Light's relay last refused this computer at 10:00 AM (502).",
				"Pilot Light's relay last accepted an offline-alert check-in at 9:30 AM.",
			}},
	} {
		got := pilotRelayLines(c.v, now, dir)
		if !slices.Equal(got, c.want) {
			t.Errorf("%s: pilotRelayLines = %q, want %q", c.name, got, c.want)
		}
		if strings.Contains(strings.Join(got, " "), "pilot-light.json") {
			t.Errorf("%s: the words send the owner into the file that holds the proof: %q", c.name, got)
		}
	}

	// With no connector ID saved, or one that isn't one, the line still says what to send.
	closed := &pilotView{LastRefusal: push.CodeClosed, LastRefusalAt: at(15, 12)}
	want := "Pilot Light's relay last refused this computer at 3:12 PM: support closed this purchase to all but the computers it named. " +
		"To add this computer, write to team@snowyghost.com with the order number on your Pilot Light receipt, and say this computer shows no code. " +
		"Pilot Light starts again on its own once support adds it."
	for _, saved := range []string{"", `{"connector": "c1"}`, `{"connector": "q83vEjRWeJCrze8SNFZ4kB"}`, "{"} {
		dir := t.TempDir()
		if saved != "" {
			if err := os.WriteFile(pilotPath(dir), []byte(saved), 0o600); err != nil {
				t.Fatal(err)
			}
		}
		if got := pilotRelayLines(closed, now, dir); !slices.Equal(got, []string{want}) {
			t.Errorf("saved %q: %q", saved, got)
		}
	}
}

// A computer code is the relay's: these vectors are the relay's test's, word for word. An
// ID base64url wouldn't write, a non-zero last bit among them, has none.
func TestComputerCode(t *testing.T) {
	for id, want := range map[string]string{
		"AAAAAAAAAAAAAAAAAAAAAA": "ae2a-bc68-ccda-3440-9116",
		"q83vEjRWeJCrze8SNFZ4kA": "2f2f-2baf-bb93-e395-b346",
		"q83vEjRWeJCrze8SNFZ4kB": "",
		"q83vEjRWeJCrze8SNFZ4":   "",
		"":                       "",
	} {
		if got := computerCode(id); got != want {
			t.Errorf("computerCode(%q) = %q, want %q", id, got, want)
		}
	}
}

// savedConnector is a state folder whose Pilot Light state is saved, and the computer code
// of the connector ID saved there.
func savedConnector(t *testing.T) (dir, code string) {
	t.Helper()
	dir = t.TempDir()
	p, err := openPilot(dir)
	if err != nil {
		t.Fatal(err)
	}
	if code = computerCode(p.st.Connector); code == "" {
		t.Fatalf("no computer code for the saved ID %q", p.st.Connector)
	}
	return dir, code
}

// Doctor's clock warning: ahead, behind under 30 days and from 30, each with the sleep
// alert on and off, and none within a day.
func TestDoctorWarnsOfAClockDaysOff(t *testing.T) {
	const (
		early = "so a Keep Warm copy that reaches a phone through Pilot Light leaves it that much early"
		none  = "so phones keep no Keep Warm copy that comes through Pilot Light"
		late  = "so a Keep Warm copy that reaches a phone through Pilot Light can stay on it up to that much past its 30 days"
		alert = ", and an offline alert can reach your phones with no sound or banner"
	)
	day := 24 * time.Hour
	for _, c := range []struct {
		ahead  time.Duration // the relay's clock ahead of the computer's
		alerts bool
		want   string
	}{
		{0, true, ""},
		{relayAhead, true, ""},
		{-relayAhead, true, ""},
		{relayAhead + time.Minute, false, "this computer's clock is about 24 hours behind the relay's, " + early},
		{50 * time.Hour, true, "this computer's clock is about 2 days behind the relay's, " + early + alert},
		{copyMaxAge, false, "this computer's clock is about 30 days behind the relay's, " + none},
		{copyMaxAge + 3*day, true, "this computer's clock is about 33 days behind the relay's, " + none + alert},
		{-72 * time.Hour, true, "this computer's clock is about 3 days ahead of the relay's, " + late},
		{-copyMaxAge - 10*day, false, "this computer's clock is about 40 days ahead of the relay's, " + late},
	} {
		checks := clockChecks(&pilotView{Active: true, Alerts: c.alerts, RelayAheadSeconds: int64(c.ahead / time.Second)}, nil)
		if c.want == "" && checks != nil || c.want != "" && (len(checks) != 1 || checks[0].Message != c.want || checks[0].ID != "clock") {
			t.Errorf("the relay %v ahead, alerts %v: %+v", c.ahead, c.alerts, checks)
		}
	}
	// Behind by an app's limit or more, phones keep none of that app's copies.
	apps := []App{{Name: "Coach", KeepWarmDays: 7}, {Name: "Notes"}, {Name: "Diary", KeepWarmDays: 2, KeepWarm: keepWarmOff}}
	for _, c := range []struct {
		ahead time.Duration
		apps  []App
		want  string
	}{
		{3 * day, apps, "this computer's clock is about 3 days behind the relay's, " + early},
		{7 * day, apps, "this computer's clock is about 7 days behind the relay's, so phones keep no Keep Warm copy of Coach that comes through Pilot Light, and the other apps' copies leave phones that much early"},
		{7 * day, apps[:1], "this computer's clock is about 7 days behind the relay's, " + none},
		{copyMaxAge, apps, "this computer's clock is about 30 days behind the relay's, " + none},
		{-3 * day, apps, "this computer's clock is about 3 days ahead of the relay's, so a Keep Warm copy that reaches a phone through Pilot Light can stay on it up to that much past its Keep Warm limit"},
		{-3 * day, apps[1:], "this computer's clock is about 3 days ahead of the relay's, " + late},
	} {
		checks := clockChecks(&pilotView{Active: true, RelayAheadSeconds: int64(c.ahead / time.Second)}, c.apps)
		if len(checks) != 1 || checks[0].Message != c.want {
			t.Errorf("the relay %v ahead, %d apps: %+v", c.ahead, len(c.apps), checks)
		}
	}
	if clockChecks(nil, nil) != nil || clockChecks(&pilotView{Alerts: true, RelayAheadSeconds: 50 * 3600}, nil) != nil {
		t.Error("a warning with no Pilot Light view or no purchase")
	}
}

// Doctor warns of a paused mailbox, or guests' copies paced, in status's words.
func TestDoctorSaysWhatHoldsTheMailboxBack(t *testing.T) {
	now := time.Date(2026, 10, 27, 12, 0, 0, 0, time.Local)
	dir, code := savedConnector(t)
	if checks := mailboxChecks(&pilotView{Active: true}, now, dir); checks != nil {
		t.Fatalf("nothing held: %+v", checks)
	}
	checks := mailboxChecks(&pilotView{Active: true, Copies: copiesThinned}, now, dir)
	line, fix := mailboxLine(&pilotView{Copies: copiesThinned}, now, dir)
	if len(checks) != 1 || checks[0].ID != "mailbox" || checks[0].Status != statusWarn || checks[0].Message != line || checks[0].Fix != fix || checks[0].Actor != actorPerson {
		t.Fatalf("guests' copies thinned: %+v", checks)
	}
	held := time.Date(2026, 10, 27, 15, 40, 0, 0, time.Local)
	checks = mailboxChecks(&pilotView{Active: true, MailboxHeldUntil: &held, MailboxHeldFor: push.CodeClosed}, now, dir)
	if len(checks) != 1 || checks[0].Fix != "To add this computer, write to team@snowyghost.com with the order number on your Pilot Light receipt and this computer's code, "+code+". Pilot Light starts again on its own once support adds it." || checks[0].Actor != actorPerson {
		t.Fatalf("a closed purchase: %+v", checks)
	}
}

// A refusal the connector has words for says what it means, and one with none says what
// the relay answered.
func TestRelayRefusalFallback(t *testing.T) {
	now := time.Date(2026, 10, 27, 11, 40, 0, 0, time.Local)
	for e, want := range map[*push.Error]string{
		limitedBy(t, false, 36000*time.Second):                                "Pilot Light's relay has delivered the 2,000 notifications a day it allows for your apps, counting each phone one reaches. It delivers more from 9:40 PM.",
		limitedBy(t, false, 24*time.Hour):                                     "Pilot Light's relay has delivered the 2,000 notifications a day it allows for your apps, counting each phone one reaches. It delivers more from 11:40 AM on 28 Oct 2026.",
		limitedBy(t, false, time.Minute):                                      "Pilot Light's relay asks for a pause: the relay answered 429 rate_limited",
		limitedBy(t, true, 36000*time.Second):                                 "Pilot Light's relay asks for a pause: the relay answered 429 rate_limited",
		{Status: 403, Code: push.CodeTooManyConnectors}:                       "This Pilot Light purchase is in use on the 10 computers it allows. A place frees 30 days after its computer last reached the relay. If some of them aren't yours, write to team@snowyghost.com with the codes that ovenlight pilot-light shows on the computers to keep.",
		{Status: 402, Code: push.CodeNotSubscribed}:                           "Pilot Light's relay didn't accept this computer's purchase. Once the subscription is active again, or the owner subscribes again, opening Ovenlight on the phone with the subscription sends this computer what it needs.",
		{Status: 403, Code: push.CodeClosed}:                                  "Support closed this Pilot Light purchase to all but the computers it named. The owner adds this computer by writing to team@snowyghost.com, and `ovenlight pilot-light` says what to send.",
		{Status: 429, Code: push.CodeRateLimited, Message: "try in a minute"}: "Pilot Light's relay asks for a pause: try in a minute",
		{Status: 503, Code: "busy"}:                                           "Pilot Light's relay answered 503 busy",
		{Status: 502}:                                                         "Pilot Light's relay answered 502",
	} {
		var ne *notifyError
		if !errors.As(relayRefusal(e, now), &ne) || ne.Error() != want {
			t.Errorf("relayRefusal(%+v) = %v, want %q", e, relayRefusal(e, now), want)
		}
	}
}

func TestComputerName(t *testing.T) {
	if name := computerName(); name == "" || strings.ContainsAny(name, "\n\r") {
		t.Fatalf("computerName = %q", name)
	}
}

// Removing an app from Ovenlight deletes the app's key on the phone, so its
// registrations go, whichever tailnet device made them: the sleep alert, sealed for the
// newest owner registration, would otherwise be sealed for a key that's gone.
func TestRemovingAnAppForgetsItsRegistrations(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	viaVPN := ownerID
	viaVPN.DeviceID = "nVPN"
	register(n, viaVPN, phone.body(true))
	sam := claimSam(t, d)
	tablet := newDevice(t, "b2")
	register(n, samDev, tablet.body(true))
	remove := func(who Identity, key string) {
		whoIsAs(n, who)
		rec := httptest.NewRecorder()
		n.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "https://coach.tail1.ts.net"+pushPath,
			strings.NewReader(fmt.Sprintf(`{"key": %q, "remove": true}`, key))))
		if rec.Code != 200 {
			t.Fatalf("remove: %d %s", rec.Code, rec.Body)
		}
	}
	remove(ownerID, phone.key) // through Ovenlight's own node: the key finds the VPN device's
	regs := d.pilot.reg.All()
	if len(regs) != 1 || regs[0].UserID != sam {
		t.Fatalf("after the owner removed the app: %+v", regs)
	}
	remove(ownerID, tablet.key) // another person's key removes nothing
	if len(d.pilot.reg.All()) != 1 {
		t.Fatal("the owner's removal took Sam's registration")
	}
	remove(samDev, tablet.key)
	if len(d.pilot.reg.All()) != 0 {
		t.Fatal("Sam's removal missed his device")
	}
}

// The message's host is the name the phone registered through, so a node that has no name
// yet (restarting) still notifies the phones registered for it.
func TestNotifyDoesntWaitForTheNodesName(t *testing.T) {
	d, relay, _ := pilotDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	if rec := register(n, ownerID, phone.body(true)); rec.Code != 200 {
		t.Fatalf("registering: %d %s", rec.Code, rec.Body)
	}
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	nodeUp(n, "")
	if sent, err := d.notify(t.Context(), "coach", nil, true, "Hi", "", ""); err != nil || sent.Devices != 1 {
		t.Fatalf("before the node's name: %+v, %v", sent, err)
	}
	var got push.AppMessage
	openMessage(t, phone, relay.calls("/v1/send")[0].Body["messages"].([]any)[0].(map[string]any)["sealed"].(string), &got)
	if got.Host != "coach.tail1.ts.net" {
		t.Errorf("the notification went under %q, not the name the phone registered through", got.Host)
	}
}

// A purchase's until is the relay's: with the computer's clock two days behind, the
// connector asks about the purchase once the relay's clock passes it, and hourly after,
// not two days later. The view carries it as the relay said, which the phones compare
// with their own clocks, and how far ahead the relay's clock is.
func TestRenewalAskedByTheRelaysClock(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	ahead := 48 * time.Hour
	until := clock.now().Add(ahead + 24*time.Hour) // asked about within recheckEvery, so only for its until
	relay.mu.Lock()
	relay.date, relay.until["play:a"] = func() time.Time { return clock.now().Add(ahead) }, until
	relay.mu.Unlock()
	asks := func() (n int) {
		for _, c := range relay.calls("/v1/send") {
			if len(c.Body["messages"].([]any)) == 0 {
				n++
			}
		}
		return n
	}
	d.pilot.setProof("play:a")
	d.notify(t.Context(), "coach", nil, true, "Hi", "", "")
	d.pilot.askRenewal(context.Background())
	v := d.pilotView()
	if asks() != 0 || v.Expires == nil || !v.Expires.Equal(until) || v.RelayAheadSeconds != int64(ahead/time.Second) {
		t.Errorf("while it counts: asks %d, expires %v, want %v, the relay %ds ahead", asks(), v.Expires, until, v.RelayAheadSeconds)
	}
	if day := until.Add(-ahead).Local().Format("2 Jan 2006"); !strings.Contains(pilotLine(&v, clock.now()), "on, this period runs to "+day) {
		t.Errorf("%q, want it on with this period running to %s, on this computer's clock", pilotLine(&v, clock.now()), day)
	}
	clock.add(until.Sub(clock.now().Add(ahead)) + time.Minute)
	d.pilot.askRenewal(context.Background())
	clock.add(time.Hour)
	d.pilot.askRenewal(context.Background())
	if asks() != 2 {
		t.Errorf("past the relay's until, two days before the computer's clock reaches it: asks %d, want 2", asks())
	}
}

// pilot-light.json keeps the purchase's until as it did while it was a time.Time: the
// golden is what c2158dba's code wrote for the same state.
func TestPilotStateSavesUntilAsTimeDid(t *testing.T) {
	u := mailbox.RelayDate(time.Date(2026, 12, 12, 9, 30, 0, 250000000, time.FixedZone("", -5*60*60)))
	for _, c := range []struct {
		st     pilotState
		golden string
	}{
		{pilotState{Proof: "play:a", Until: &u, Connector: "c", Sign: "s"}, `{"proof":"play:a","until":"2026-12-12T09:30:00.25-05:00","connector":"c","sign":"s","alertTo":null}`},
		{pilotState{Proof: "play:a", Connector: "c", Sign: "s"}, `{"proof":"play:a","connector":"c","sign":"s","alertTo":null}`},
	} {
		if data, err := json.Marshal(c.st); err != nil || string(data) != c.golden {
			t.Errorf("saved as %s, %v, want %s", data, err, c.golden)
		}
		var back pilotState
		if err := json.Unmarshal([]byte(c.golden), &back); err != nil || (back.Until == nil) != (c.st.Until == nil) || back.Until != nil && !back.Until.Equal(*c.st.Until) {
			t.Errorf("read back as %+v, %v", back, err)
		}
	}
}

// Only the relay says a purchase lapsed: past its until it stays on, and the connector
// asks the relay, which asks the store.
func TestRenewalAskedOnceUntilPasses(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	register(n, ownerID, phone.body(true))
	day := func(n int) time.Time { return wireT0.AddDate(5, 0, n).UTC() }
	setUntil := func(at time.Time) { relay.mu.Lock(); relay.until["play:a"] = at; relay.mu.Unlock() }
	asks := func() int {
		count := 0
		for _, c := range relay.calls("/v1/send") {
			if len(c.Body["messages"].([]any)) == 0 {
				count++
			}
		}
		return count
	}
	covered := func(why string, want bool, notifies ...bool) {
		t.Helper()
		v := d.pilotView()
		rec := register(n, ownerID, phone.body(true))
		says := append(notifies, want)[0]
		reply := fmt.Sprintf(`{"notifies":%v,"push":%v}`, says, says)
		if v.Active != want || v.Refused == want || strings.TrimSpace(rec.Body.String()) != reply {
			t.Fatalf("%s: %+v, registration answered %s", why, v, rec.Body)
		}
	}
	setUntil(day(30))
	clock.add(day(0).Sub(clock.now()))
	d.pilot.setProof("play:a")
	d.notify(t.Context(), "coach", nil, true, "Hi", "", "")
	d.pilot.askRenewal(context.Background())
	if asks() != 0 {
		t.Fatal("asked while the purchase counts")
	}

	// Past its until, before anyone has asked, it's still on, and the next pass asks.
	clock.add(day(30).Sub(clock.now()))
	covered("at its until", true)
	d.pilot.askRenewal(context.Background())
	if asks() != 1 || relay.calls("/v1/send")[1].Body["proof"] != "play:a" {
		t.Fatalf("asks %d", asks())
	}
	// The relay counting it on grace answers the same until: asked again only hourly.
	d.pilot.askRenewal(context.Background())
	clock.add(59 * time.Minute)
	d.pilot.askRenewal(context.Background())
	if asks() != 1 {
		t.Fatalf("grace answers asked %d times", asks())
	}
	covered("on grace", true)
	clock.add(time.Minute)
	d.pilot.askRenewal(context.Background())
	if asks() != 2 {
		t.Fatalf("not asked again after an hour: %d", asks())
	}

	// A renewal's later until stops the asking.
	setUntil(day(60))
	clock.add(time.Hour)
	d.pilot.askRenewal(context.Background())
	clock.add(2 * time.Hour)
	d.pilot.askRenewal(context.Background())
	if asks() != 3 || !d.pilotView().Expires.Equal(day(60)) {
		t.Fatalf("after the renewal: asks %d, %+v", asks(), d.pilotView())
	}
	covered("renewed", true)

	// A restart past the until asks at once; the relay's 402 turns it off.
	clock.add(day(61).Sub(clock.now()))
	relay.setRefuse(&push.Error{Status: 402, Code: push.CodeNotSubscribed})
	again, err := openPilot(d.stateDir)
	if err != nil {
		t.Fatal(err)
	}
	again.relay.Base, again.now = relay.URL, clock.now
	d.pilot = again
	d.nodes["coach"].host.pilot = again
	covered("restarted, not yet asked", true)
	again.askRenewal(context.Background())
	if asks() != 4 {
		t.Fatalf("not asked at startup: %d", asks())
	}
	covered("refused", false, true)
	// A refused purchase is asked about hourly while its refusal is under refusedWhile
	// old, and then daily.
	clock.add(time.Hour)
	again.askRenewal(context.Background())
	if asks() != 5 || d.pilotView().Active {
		t.Fatalf("a refused purchase not asked about an hour on: %d", asks())
	}
	clock.add(refusedWhile)
	again.askRenewal(context.Background())
	if asks() != 6 {
		t.Fatalf("a refused purchase a day on was asked about %d times, want 6", asks())
	}
	clock.add(23 * time.Hour)
	again.askRenewal(context.Background())
	if asks() != 6 {
		t.Fatalf("a refused purchase was asked about twice within a day: %d", asks())
	}
	covered("refused past its day", false)
}

// A refusal that clears within the day, as when the store's retry of a card succeeds,
// leaves the phones reachable: a registration under it answers notifies, so no phone
// lets its address go, and once the relay takes the purchase again a notification
// reaches the phone with no registration in between.
func TestARefusalThatClearsWithinTheDayReachesThePhones(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	relay.mu.Lock()
	relay.until["play:a"] = wireT0.Add(30 * 24 * time.Hour)
	relay.mu.Unlock()
	d.pilot.setProof("play:a")
	relay.setRefuse(&push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed})
	d.pilot.askRenewal(t.Context())
	if v := d.pilotView(); v.Active || !v.Refused {
		t.Fatalf("not refused: %+v", v)
	}
	// A phone told notifies false lets its address go and registers again without it, as
	// both phones do.
	if rec := register(n, ownerID, phone.body(true)); strings.TrimSpace(rec.Body.String()) != `{"notifies":true,"push":true}` {
		t.Errorf("registering under the refusal: %d %s", rec.Code, rec.Body)
		register(n, ownerID, fmt.Sprintf(`{"key": %q, "alerts": true, "wakes": true, "sleep": true}`, phone.key))
	}
	if _, err := d.notify(t.Context(), "coach", nil, true, "Refused", "", ""); err == nil {
		t.Fatal("a notification went under the refusal")
	}
	clock.add(3 * time.Hour)
	relay.setRefuse(nil)
	d.pilot.askRenewal(t.Context()) // the hourly ask while the refusal is under refusedWhile old
	if v := d.pilotView(); !v.Active {
		t.Fatalf("not on again: %+v", v)
	}
	sent, err := d.notify(t.Context(), "coach", nil, true, "Back", "", "")
	if err != nil || sent.Devices != 1 {
		t.Fatalf("after the refusal cleared: %+v, %v", sent, err)
	}
	sends := relay.calls("/v1/send")
	messages := sends[len(sends)-1].Body["messages"].([]any)
	var got push.AppMessage
	if len(messages) != 1 {
		t.Fatalf("%d messages", len(messages))
	}
	openMessage(t, phone, messages[0].(map[string]any)["sealed"].(string), &got)
}

// A run of refusals that can't be saved still ends refusedWhile on: the registration's
// notifies with it.
func TestAnUnsavedRefusalStillEnds(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	relay.mu.Lock()
	relay.until["play:a"] = wireT0.Add(30 * 24 * time.Hour)
	relay.mu.Unlock()
	d.pilot.setProof("play:a")
	file := filepath.Join(t.TempDir(), "file")
	if err := os.WriteFile(file, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	d.pilot.mu.Lock()
	d.pilot.path = filepath.Join(file, "pilot-light.json") // saves fail
	d.pilot.mu.Unlock()
	d.pilot.paid("play:a", &push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed})
	clock.add(refusedWhile)
	if rec := register(n, ownerID, phone.body(true)); strings.TrimSpace(rec.Body.String()) != `{"notifies":false,"push":false}` {
		t.Errorf("refusedWhile on: %s", rec.Body)
	}
}

// A restart forgets a refusal, so the connector asks the relay about the purchase once as
// it starts, however old the refusal, rather than saying it's on until something sends.
func TestARestartAsksAboutARefusedPurchase(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	relay.mu.Lock()
	relay.until["play:a"] = wireT0.Add(300 * 24 * time.Hour) // refunded, its until still ahead
	relay.mu.Unlock()
	register(n, ownerID, phone.body(true))
	d.pilot.setProof("play:a")
	d.pilot.askRenewal(t.Context()) // its until, saved
	relay.setRefuse(&push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed})
	d.notify(t.Context(), "coach", nil, true, "Refunded", "", "")
	if v := d.pilotView(); v.Active || v.Expires == nil {
		t.Fatalf("before the restart: %+v", v)
	}
	clock.add(2 * refusedWhile)
	again, err := openPilot(d.stateDir)
	if err != nil {
		t.Fatal(err)
	}
	again.relay.Base, again.now = relay.URL, clock.now
	d.pilot, n.host.pilot = again, again
	asked := emptySends(relay)
	again.askRenewal(t.Context())
	clock.add(time.Hour)
	again.askRenewal(t.Context())
	if v := d.pilotView(); emptySends(relay) != asked+1 || v.Active || !v.Refused {
		t.Fatalf("after the restart: %d asks, %+v", emptySends(relay)-asked, v)
	}
	if rec := register(n, ownerID, phone.body(true)); strings.TrimSpace(rec.Body.String()) != `{"notifies":false,"push":false}` {
		t.Errorf("registering: %s", rec.Body)
	}
}

// The view says when the sleep alert is on but none of the owner's phones takes it, as
// while the heartbeat has no phone to check in for.
func TestTheViewSaysNoPhoneTakesTheSleepAlert(t *testing.T) {
	d, relay, _ := pilotDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	noPhone := func(why string, want bool) {
		t.Helper()
		v := d.pilotView()
		line := strings.Contains(pilotLine(&v, d.pilot.now()), "on, but none of your phones gets it now. Open Ovenlight on your phone, signed in to Tailscale, while this computer is on.")
		if v.SleepNoPhone != want || line != want {
			t.Errorf("%s: sleepNoPhone %v, in the line %v, want %v", why, v.SleepNoPhone, line, want)
		}
	}
	setAlerts(d.pilot, true)
	noPhone("without Pilot Light", false)
	relay.mu.Lock()
	relay.until["play:a"] = wireT0.Add(30 * 24 * time.Hour)
	relay.mu.Unlock()
	d.pilot.setProof("play:a")
	noPhone("no phone registered", true)
	register(n, ownerID, fmt.Sprintf(`{"key": %q, "alerts": true, "wakes": true, "sleep": true}`, phone.key))
	noPhone("a phone registered with no address", true)
	register(n, ownerID, phone.body(true))
	noPhone("a phone that takes it", false)
	setAlerts(d.pilot, false)
	noPhone("the sleep alert off", false)
}

// The view, as pilot-light --json and the MCP status tool give it, has when each of the
// owner's phones that takes the sleep alert last registered for it, oldest first, leaving
// out one with no time recorded, which still counts.
func TestTheViewSaysWhenEachPhoneLastRegistered(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	setAlerts(d.pilot, true)
	relay.mu.Lock()
	relay.until["play:a"] = wireT0.Add(300 * 24 * time.Hour)
	relay.mu.Unlock()
	d.pilot.setProof("play:a")
	first := clock.now()
	register(n, ownerID, newDevice(t, "a1").body(true))
	clock.add(5 * 24 * time.Hour)
	register(n, Identity{Login: ownerID.Login, Name: ownerID.Name, DeviceID: "nPixel"}, newDevice(t, "b2").body(true))
	seen := func(why, want string) {
		t.Helper()
		v := d.pilotView()
		out := &statusOut{PilotLight: &v}
		dropWaiters(out.PilotLight)
		fenceStatus(out, testFence())
		for form, view := range map[string]any{"json": d.pilotView(), "mcp": out.PilotLight} {
			got, err := json.Marshal(view)
			if err != nil || !strings.Contains(string(got), want) {
				t.Errorf("%s, %s: %s, want %s in it", why, form, got, want)
			}
		}
	}
	at := func(t time.Time) string { b, _ := json.Marshal(t); return string(b) }
	seen("both timed", `"sleepPhones":2,"sleepPhonesSeen":[`+at(first)+`,`+at(clock.now())+`]`)
	var pixel push.Registration
	for _, reg := range d.pilot.reg.All() {
		if reg.Device == "nPixel" {
			pixel = reg
		}
	}
	pixel.Updated = time.Time{} // as a push.json edited by hand could leave it
	if err := d.pilot.reg.Set(pixel); err != nil {
		t.Fatal(err)
	}
	seen("one untimed", `"sleepPhones":2,"sleepPhonesSeen":[`+at(first)+`]`)
	if v := d.pilotView(); !strings.Contains(pilotLine(&v, clock.now()), "\n  Offline Alert: on for 2 of your phones") {
		t.Errorf("one untimed: %q", pilotLine(&v, clock.now()))
	}
}

// A computer that sends the relay nothing still asks about its purchase once as it starts
// and weekly after, as the relay asks the store, so a refund ends Pilot Light within
// about two weeks rather than at the purchase's old until.
func TestAQuietComputerAsksAboutItsPurchaseWeekly(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	until := wireT0.Add(300 * 24 * time.Hour)
	proof := signedTransaction(monthly, until)
	relay.mu.Lock()
	relay.until[proof] = until
	relay.mu.Unlock()
	relayUntil := mailbox.RelayDate(until)
	if err := d.pilot.update(func(st *pilotState) { st.Proof, st.Until = proof, &relayUntil }); err != nil { // as a restart finds it
		t.Fatal(err)
	}
	asks := func() int { return len(relay.calls("/v1/send")) }
	d.pilot.askRenewal(t.Context())
	if asks() != 1 {
		t.Fatalf("%d asks at the start", asks())
	}
	for range 7*24*60 - 1 {
		clock.add(time.Minute)
		d.pilot.askRenewal(t.Context())
	}
	if asks() != 1 {
		t.Fatalf("%d asks within the week", asks())
	}
	relay.setRefuse(&push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed}) // refunded
	clock.add(time.Minute)
	d.pilot.askRenewal(t.Context())
	if v := d.pilotView(); asks() != 2 || v.Active || !v.Refused {
		t.Fatalf("after a week: %d asks, active %v", asks(), v.Active)
	}
}

// quietPurchase stores a purchase whose until is far off, as a restart finds it, so only
// askRenewal's ask at the start or its retries go.
func quietPurchase(t *testing.T, d *daemon, relay *fakeRelay) {
	t.Helper()
	until := wireT0.Add(300 * 24 * time.Hour)
	proof := signedTransaction(monthly, until)
	relay.mu.Lock()
	relay.until[proof] = until
	relay.mu.Unlock()
	relayUntil := mailbox.RelayDate(until)
	if err := d.pilot.update(func(st *pilotState) { st.Proof, st.Until = proof, &relayUntil }); err != nil {
		t.Fatal(err)
	}
}

// A computer with no place under its purchase, with no phone or app sending, still asks
// the relay weekly however old its run of refusals, so a place that frees is taken.
func TestAComputerWithNoPlaceAsksWeekly(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	quietPurchase(t, d, relay)
	relay.setRefuse(&push.Error{Status: http.StatusForbidden, Code: push.CodeTooManyConnectors})
	d.pilot.askRenewal(t.Context())
	if v := d.pilotView(); emptySends(relay) != 1 || v.RefusedFor != push.CodeTooManyConnectors {
		t.Fatalf("at the start: %d asks, %+v", emptySends(relay), v)
	}
	relay.setRefuse(nil) // a place frees
	clock.add(recheckEvery - time.Minute)
	d.pilot.askRenewal(t.Context())
	if emptySends(relay) != 1 {
		t.Fatalf("%d asks within the week", emptySends(relay))
	}
	clock.add(time.Minute)
	d.pilot.askRenewal(t.Context())
	if v := d.pilotView(); emptySends(relay) != 2 || !v.Active {
		t.Errorf("after a week: %d asks, active %v", emptySends(relay), v.Active)
	}
}

// A restart forgets a refusal, and its ask at the start can fail before the network is
// up: the next minute asks again, so a computer with no place or a refunded purchase
// reads refused, and an answer stops the asking.
func TestAFailedStartAskGoesAgainEachMinute(t *testing.T) {
	for _, refused := range []*push.Error{
		{Status: http.StatusForbidden, Code: push.CodeTooManyConnectors},
		{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed},
	} {
		t.Run(refused.Code, func(t *testing.T) {
			d, relay, clock := pilotDaemon(t)
			quietPurchase(t, d, relay)
			relay.setRefuse(errCut)
			d.pilot.askRenewal(t.Context())
			relay.setRefuse(refused)
			clock.add(time.Minute)
			d.pilot.askRenewal(t.Context())
			if v := d.pilotView(); emptySends(relay) != 2 || v.Active || v.RefusedFor != refused.Code {
				t.Fatalf("a minute on: %d asks, active %v, refused for %q", emptySends(relay), v.Active, v.RefusedFor)
			}
			for range 30 {
				clock.add(time.Minute)
				d.pilot.askRenewal(t.Context())
			}
			if emptySends(relay) != 2 {
				t.Errorf("%d asks in the half hour after the answer", emptySends(relay)-2)
			}
		})
	}
}

// A 5xx, a 429, a 400 or a 403 from in front of the relay says nothing of the purchase:
// the ask goes again a minute on, or once the relay's Retry-After passes.
func TestARenewalAskWaitsOutTheRelaysRetryAfter(t *testing.T) {
	for _, c := range []struct {
		name string
		e    *push.Error
		wait time.Duration
	}{
		{"503", &push.Error{Status: http.StatusServiceUnavailable}, time.Minute},
		{"503 with Retry-After", &push.Error{Status: http.StatusServiceUnavailable, RetryAfter: 5 * time.Minute}, 5 * time.Minute},
		{"429", &push.Error{Status: http.StatusTooManyRequests, Code: push.CodeRateLimited, RetryAfter: 30 * time.Minute}, 30 * time.Minute},
		{"400", &push.Error{Status: http.StatusBadRequest, Code: "bad_request"}, time.Minute},
		{"403 with no relay code", &push.Error{Status: http.StatusForbidden}, time.Minute},
	} {
		t.Run(c.name, func(t *testing.T) {
			d, relay, clock := pilotDaemon(t)
			quietPurchase(t, d, relay)
			relay.setRefuse(c.e)
			d.pilot.askRenewal(t.Context())
			clock.add(c.wait - time.Second)
			d.pilot.askRenewal(t.Context())
			if emptySends(relay) != 1 {
				t.Fatalf("%d asks before %v", emptySends(relay), c.wait)
			}
			relay.setRefuse(nil)
			clock.add(time.Second)
			d.pilot.askRenewal(t.Context())
			if v := d.pilotView(); emptySends(relay) != 2 || !v.Active {
				t.Errorf("at %v: %d asks, active %v", c.wait, emptySends(relay), v.Active)
			}
		})
	}
}

// A renewal the relay hands back with its answer ends the minute asks, as any purchase
// stored does.
func TestARenewalHandedBackEndsTheMinuteAsks(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	quietPurchase(t, d, relay)
	stored, renewed := d.pilot.st.Proof, signedTransaction(monthly, wireT0.Add(400*24*time.Hour))
	relay.setRefuse(errCut)
	d.pilot.askRenewal(t.Context())
	relay.setRefuse(nil)
	relay.mu.Lock()
	relay.replaced[stored] = renewed
	relay.mu.Unlock()
	for range 2 {
		clock.add(time.Minute)
		d.pilot.askRenewal(t.Context())
	}
	if got := emptySends(relay); got != 2 || d.pilot.st.Proof != renewed {
		t.Errorf("two minutes on: %d asks, renewal stored %v", got, d.pilot.st.Proof == renewed)
	}
}

// A purchase a phone hands on again is let through until the relay itself answers about
// it: a 403 from in front of the relay, a 400 or a redirect leaves it let through, and
// asked about again a minute on.
func TestAHandedOnPurchaseWaitsForTheRelaysAnswer(t *testing.T) {
	for _, other := range []*push.Error{{Status: http.StatusForbidden}, {Status: http.StatusBadRequest, Code: "bad_request"}, {Status: http.StatusFound}} {
		d, relay, clock := pilotDaemon(t)
		quietPurchase(t, d, relay)
		stored := d.pilot.st.Proof
		d.pilot.paid(stored, &push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed})
		relay.setRefuse(other)
		if err := d.pilot.setProof(stored); err != nil {
			t.Fatal(err)
		}
		d.pilot.askRenewal(t.Context())
		if d.pilot.held(stored) {
			t.Errorf("%d: held after the answer", other.Status)
		}
		relay.setRefuse(&push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed})
		clock.add(time.Minute)
		d.pilot.askRenewal(t.Context())
		if got := emptySends(relay); got != 2 || !d.pilot.held(stored) {
			t.Errorf("%d: a minute on, %d asks, held %v", other.Status, got, d.pilot.held(stored))
		}
	}
}

// A clock set back counts the asks' waits from now, not from when it read ahead.
func TestARenewalAskCountsFromNowAfterTheClockGoesBack(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	quietPurchase(t, d, relay)
	relay.setRefuse(errCut)
	d.pilot.askRenewal(t.Context())
	relay.setRefuse(nil)
	clock.step(-24 * time.Hour) // as NTP sets back a clock that ran ahead
	d.pilot.askRenewal(t.Context())
	clock.add(time.Minute)
	d.pilot.askRenewal(t.Context())
	if v := d.pilotView(); emptySends(relay) != 2 || !v.Active {
		t.Errorf("a minute after the clock went back a day: %d asks", emptySends(relay))
	}
}

// emptySends counts the relay requests that ask about a purchase alone.
func emptySends(relay *fakeRelay) int {
	count := 0
	for _, c := range relay.calls("/v1/send") {
		if len(c.Body["messages"].([]any)) == 0 {
			count++
		}
	}
	return count
}

// A Play purchase back from account hold keeps its token: the phone handing the refused
// proof on again has the relay asked at once, which alone turns it back on.
func TestRefusedPurchaseHandedOnAgain(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	register(n, ownerID, newDevice(t, "a1").body(true))
	whoIsAs(n, ownerID)
	day := func(n int) time.Time { return wireT0.AddDate(5, 0, n).UTC() }
	relay.mu.Lock()
	relay.until["play:held"] = day(30)
	relay.mu.Unlock()
	d.pilot.setProof("play:held")
	d.notify(t.Context(), "coach", nil, true, "Hi", "", "")
	relay.setRefuse(&push.Error{Status: 402, Code: push.CodeNotSubscribed})
	d.notify(t.Context(), "coach", nil, true, "On hold", "", "")
	d.pilot.askRenewal(context.Background())
	if v := d.pilotView(); v.Active || !v.Refused || emptySends(relay) != 0 {
		t.Fatalf("on hold: %+v, %d asks", v, emptySends(relay))
	}
	clock.add(refusedWhile + time.Minute) // past its day of hourly asks
	d.pilot.askRenewal(context.Background())
	clock.add(time.Minute)
	d.pilot.askRenewal(context.Background())
	if emptySends(relay) != 1 {
		t.Fatalf("a day on, a refused purchase was asked about %d times, want its daily ask", emptySends(relay))
	}

	// The owner fixes payment, and the phone hands the same token on. While the relay
	// can't answer, or asks for a pause, it's asked again each minute.
	relay.setRefuse(&push.Error{Status: http.StatusServiceUnavailable})
	if rec := adminCall(n, "PUT", "/v1/pilot-light", `{"proof": "play:held"}`); rec.Code != 200 {
		t.Fatalf("PUT: %d %s", rec.Code, rec.Body)
	}
	if v := d.pilotView(); v.Active || !v.Refused {
		t.Fatalf("on before the relay agreed: %+v", v)
	}
	d.pilot.askRenewal(context.Background())
	relay.setRefuse(&push.Error{Status: http.StatusTooManyRequests, Code: push.CodeRateLimited})
	clock.add(time.Minute)
	d.pilot.askRenewal(context.Background())
	relay.setRefuse(nil)
	clock.add(time.Minute)
	d.pilot.askRenewal(context.Background())
	if v := d.pilotView(); emptySends(relay) != 4 || !v.Active || v.Refused || !v.Expires.Equal(day(30)) {
		t.Fatalf("after the asks: %+v, %d asks", v, emptySends(relay))
	}
	d.pilot.askRenewal(context.Background())
	if emptySends(relay) != 4 {
		t.Fatal("asked again")
	}
}

// A request held under the refused purchase, as a phone hands it on again, leaves the
// relay asked about it, and records no refusal the relay didn't make. The relay's answer
// taking it clears the refusal it did make.
func TestHeldRequestAsThePurchaseIsHandedOn(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	register(n, ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof("play:held")
	relay.setRefuse(&push.Error{Status: 402, Code: push.CodeNotSubscribed})
	d.notify(t.Context(), "coach", nil, true, "On hold", "", "")
	relay.setRefuse(nil)
	refused := d.pilotView().LastRefusalAt
	if refused == nil || !d.pilotView().Refused {
		t.Fatalf("not refused: %+v", d.pilotView())
	}
	asks := emptySends(relay)
	hold := d.pilot.relay.Hold
	d.pilot.relay.Hold = func(proof string) error {
		err := hold(proof)
		if err != nil {
			d.pilot.setProof("play:held")
		}
		return err
	}
	clock.add(time.Minute)
	if _, err := d.pilot.relay.Send(t.Context(), "play:held", d.pilot.connectorID(), nil); err == nil {
		t.Fatal("a request under the refused purchase went")
	}
	if v := d.pilotView(); v.LastRefusalAt == nil || !v.LastRefusalAt.Equal(*refused) {
		t.Errorf("after a request held as the purchase was handed on: the last refusal at %v, not %v", v.LastRefusalAt, refused)
	}
	d.pilot.askRenewal(context.Background())
	if v := d.pilotView(); emptySends(relay) != asks+1 || v.LastRefusalAt != nil {
		t.Errorf("after the relay took the purchase handed on: %d asks, the last refusal at %v", emptySends(relay)-asks, v.LastRefusalAt)
	}
}

// A proof the relay hasn't yet said an until for is asked about at once, then hourly
// until an answer gives one.
func TestProofWithNoUntilAsked(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	d.pilot.setProof("play:quiet")
	d.pilot.askRenewal(context.Background())
	d.pilot.askRenewal(context.Background())
	if emptySends(relay) != 1 {
		t.Fatalf("asks %d, want 1", emptySends(relay))
	}
	clock.add(59 * time.Minute)
	d.pilot.askRenewal(context.Background())
	clock.add(time.Minute)
	d.pilot.askRenewal(context.Background())
	if emptySends(relay) != 2 {
		t.Fatalf("asks %d after an hour, want 2", emptySends(relay))
	}
	until := wireT0.AddDate(5, 0, 30).UTC()
	relay.mu.Lock()
	relay.until["play:quiet"] = until
	relay.mu.Unlock()
	clock.add(time.Hour)
	d.pilot.askRenewal(context.Background())
	clock.add(2 * time.Hour)
	d.pilot.askRenewal(context.Background())
	if v := d.pilotView(); emptySends(relay) != 3 || !v.Active || !v.Expires.Equal(until) {
		t.Fatalf("with an until: %+v, %d asks", v, emptySends(relay))
	}
	// A lapse the relay answers turns it off.
	relay.setRefuse(&push.Error{Status: 402, Code: push.CodeNotSubscribed})
	clock.add(until.Sub(clock.now()))
	d.pilot.askRenewal(context.Background())
	if v := d.pilotView(); v.Active || !v.Refused {
		t.Fatalf("lapsed: %+v", v)
	}
}

// A claim counts its wait only where a starter copy would have helped and the link carried
// none: on an unsigned personal invite to an app whose Keep Warm isn't off.
func TestClaimWaitCountsOnlyWhereAStarterHelps(t *testing.T) {
	d, _, _, _ := mailboxDaemon(t)
	claim := func(res shareResult, err error, who, name string, app App) {
		t.Helper()
		l, perr := parseInviteLink(res.Link)
		if err != nil || perr != nil {
			t.Fatal(err, perr)
		}
		body, _ := json.Marshal(map[string]any{"key": l.Key, "name": name, "waited": 600})
		rec := httptest.NewRecorder()
		dev := Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: who, DeviceName: "phone"}
		d.handleClaim(rec, httptest.NewRequest(http.MethodPost, claimPath, strings.NewReader(string(body))), dev, app)
		if rec.Code != 200 {
			t.Fatalf("%s's claim: %d %s", name, rec.Code, rec.Body)
		}
	}
	app := d.cfg.Apps[0]
	res, err := d.createGroupInvite("Family chat", "coach", "terminal")
	claim(res, err, "n-lee", "Lee", app)
	res, err = d.createInvite(guestRef{To: "Kim"}, "coach", "terminal", false)
	if !res.Invite.Signed || linkField(t, res.Link, "sign") == "" {
		t.Error("Kim's invite isn't signed")
	}
	claim(res, err, "n-kim", "", app) // Kim had a starter copy while waiting
	proof := d.pilot.st.Proof
	d.pilot.forgetProof() // an invite opened without Pilot Light has a link with no sign, so no starter
	sam, samErr := d.createInvite(guestRef{To: "Sam"}, "coach", "terminal", false)
	pat, patErr := d.createInvite(guestRef{To: "Pat"}, "coach", "terminal", false)
	for _, res := range []shareResult{sam, pat} {
		if res.Invite.Signed || linkField(t, res.Link, "sign") != "" {
			t.Errorf("%s's invite is signed", res.Invite.To)
		}
	}
	d.pilot.setProof(proof)
	claim(sam, samErr, "n-sam", "", app)
	d.cfg.Apps[0].KeepWarm = keepWarmOff // the invite's app, whichever node takes the claim
	claim(pat, patErr, "n-pat", "", app)
	var names []string
	for _, a := range d.pilotView().Apps {
		for _, w := range a.Waits {
			names = append(names, w.Name)
		}
	}
	if !slices.Equal(names, []string{"Sam"}) {
		t.Errorf("waits counted for %q, want only Sam's", names)
	}
}

// A damaged pilot-light.json is moved aside and Pilot Light keeps what reads of it, the
// connector's ID and key above all, so every app still comes up and the relay and the
// invite links out still know the connector: the owner's phone sends the purchase again.
func TestDamagedPilotLightKeepsWhatReads(t *testing.T) {
	seed := base64.StdEncoding.EncodeToString(make([]byte, ed25519.SeedSize))
	for _, c := range []struct {
		name, data, connector, sign string
		alertedAt                   int64
	}{
		{"unreadable", "{not json", "", "", 0},
		{"a damaged key", `{"connector": "c1", "sign": "AAAA", "alertedAt": 5}`, "c1", "", 5},
		{"a damaged field", `{"connector": "c1", "sign": "` + seed + `", "lastAt": "soon", "alertedAt": 5}`, "c1", seed, 5},
	} {
		dir := t.TempDir()
		path := filepath.Join(dir, "pilot-light.json")
		os.WriteFile(path, []byte(c.data), 0o600)
		p, err := openPilot(dir)
		if err != nil {
			t.Fatalf("%s: %v", c.name, err)
		}
		p.counts.flush()
		if aside, err := os.ReadFile(path + ".damaged"); err != nil || string(aside) != c.data {
			t.Errorf("%s: set aside %q, %v", c.name, aside, err)
		}
		again, err := openPilot(dir)
		if err != nil {
			t.Fatalf("%s: reopening: %v", c.name, err)
		}
		again.counts.flush()
		_, err = p.signer()
		if st := again.st; err != nil || st.Connector == "" || c.connector != "" && st.Connector != c.connector || c.sign != "" && st.Sign != c.sign ||
			c.sign == "" && st.Sign == seed || st.AlertedAt != c.alertedAt || st.LastAt != 0 || !reflect.DeepEqual(st, p.st) {
			t.Errorf("%s: kept %+v, then %+v, %v", c.name, p.st, st, err)
		}
	}
}

// Turning the alert off while every app is signed out still reaches the relay: only a
// watch still wanted waits for the apps.
func TestTurningTheAlertOffWhileSignedOutStopsTheWatch(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	n := d.nodes["coach"]
	register(n, ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	d.heartbeat()
	n.mu.Lock()
	n.backend, n.signedIn = "NeedsLogin", true
	n.mu.Unlock()
	setAlerts(d.pilot, false)
	clock.add(heartbeatEvery)
	d.heartbeat()
	beats := relay.calls("/v1/heartbeat")
	if down, _ := beats[len(beats)-1].Body["down"].([]any); len(beats) != 2 || len(down) != 0 || d.pilot.st.Watched != "" {
		t.Fatalf("%d check-ins, the last with %d alerts, watched %q", len(beats), len(down), d.pilot.st.Watched)
	}
}

// A shutdown however soon after the start waits for the heartbeat loop, which sends the
// restart grace check-in once.
func TestAShutdownRightAfterTheStartChecksInOnce(t *testing.T) {
	d, relay, _ := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	d.heartbeat()
	d.startHeartbeat()
	close(d.stopping())
	d.awaitHeartbeatEnd()
	if beats := len(relay.calls("/v1/heartbeat")); beats != 2 {
		t.Fatalf("%d check-ins, want the first and the grace one", beats)
	}
}

// While every published app's node waits for a person to sign it in again, its key
// expired or its login or device approval lost, the computer serves nobody, so its check-ins
// stop and the relay's watch sends the alert. A node waiting for its first approval, as
// during setup, or one still starting, holds nothing back.
func TestSignedOutAppsHoldTheCheckIns(t *testing.T) {
	expired := wireT0.Add(-time.Minute)
	for _, c := range []struct {
		name, backend string
		signedIn      bool
		keyExpiry     *time.Time
		held          bool
	}{
		{"login lost", "NeedsLogin", true, nil, true},
		{"approval lost", "NeedsMachineAuth", true, nil, true},
		{"key expired", "Running", true, &expired, true},
		{"first approval", "NeedsMachineAuth", false, nil, false},
		{"first login", "NeedsLogin", false, nil, false},
		{"starting", "Starting", true, nil, false},
	} {
		d, relay, clock := pilotDaemon(t)
		n := d.nodes["coach"]
		register(n, ownerID, newDevice(t, "a1").body(true))
		d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
		d.heartbeat()
		n.mu.Lock()
		n.backend, n.signedIn, n.keyExpiry = c.backend, c.signedIn, c.keyExpiry
		n.mu.Unlock()
		clock.add(heartbeatEvery)
		d.heartbeat()
		beats, stops := len(relay.calls("/v1/heartbeat")), len(relay.calls("/v1/heartbeat/stop"))
		if stops != 0 || c.held != (beats == 1) {
			t.Errorf("%s: %d check-ins and %d stops", c.name, beats, stops)
		}
		if !c.held {
			continue
		}
		// Another app that serves keeps the check-ins going, as does the node signed in again.
		addApp(d, App{Slug: "notes", Name: "Notes", Port: 4100})
		clock.add(heartbeatEvery)
		d.heartbeat()
		d.mu.Lock()
		delete(d.nodes, "notes")
		d.mu.Unlock()
		n.mu.Lock()
		n.backend, n.keyExpiry = "Running", nil
		n.mu.Unlock()
		clock.add(heartbeatEvery)
		d.heartbeat()
		if beats := len(relay.calls("/v1/heartbeat")); beats != 3 {
			t.Errorf("%s: %d check-ins once an app serves again, want 3", c.name, beats)
		}
	}
}

// The computer is signed out once every app in the config has a node waiting for a person
// to sign it in again or one that failed to start. An app with neither is still starting,
// as every app is during a reload, so it isn't.
func TestAnAppStillStartingIsNotSignedOut(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	signedOutApp := func(slug string) {
		addApp(d, App{Slug: slug, Name: slug, Port: 4100})
		n := d.nodes[slug]
		n.mu.Lock()
		n.backend, n.signedIn = "NeedsLogin", true
		n.mu.Unlock()
	}
	for _, c := range []struct {
		name   string
		apps   []string // in the config
		failed []string // in d.failed
		out    []string // with a signed-out node
		want   bool
	}{
		{"no apps", nil, nil, nil, false},
		{"all starting", []string{"a", "b"}, nil, nil, false},
		{"all failed", []string{"a", "b"}, []string{"a", "b"}, nil, true},
		{"one failed, one signed out", []string{"a", "b"}, []string{"a"}, []string{"b"}, true},
		{"one failed, one starting", []string{"a", "b"}, []string{"a"}, nil, false},
		{"one signed out, one starting", []string{"a", "b"}, nil, []string{"a"}, false},
	} {
		d.mu.Lock()
		d.cfg.Apps, d.nodes, d.failed = nil, map[string]*appNode{}, map[string]bool{}
		d.mu.Unlock()
		for _, slug := range c.out {
			signedOutApp(slug)
		}
		d.mu.Lock()
		d.cfg.Apps = nil
		for _, slug := range c.apps {
			d.cfg.Apps = append(d.cfg.Apps, App{Slug: slug, Name: slug, Port: 4100})
		}
		for _, slug := range c.failed {
			d.failed[slug] = true
		}
		d.mu.Unlock()
		if got := d.signedOut(wireT0); got != c.want {
			t.Errorf("%s: signed out %v, want %v", c.name, got, c.want)
		}
	}
}

// A node that failed to start with no login on disk can't name anyone until a reload
// starts it, so it doesn't hold the admin API.
func TestANodeThatFailedToStartDoesntHoldTheAdminAPI(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	coach := d.nodes["coach"]
	d.mu.Lock()
	d.cfg.Owner = ""
	cfg := d.cfg
	d.mu.Unlock()
	coach.setOwner("")
	coach.applyStatus(signedInAs(coach, ownerID.Login))
	whoIsAs(coach, ownerID)
	cfg.Apps = append(cfg.Apps, App{Name: "Notes", Slug: "notes", Port: 4400})
	if err := os.MkdirAll(filepath.Dir(nodeDir(d.stateDir, "notes")), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(nodeDir(d.stateDir, "notes"), nil, 0o600); err != nil { // its node can't make its folder
		t.Fatal(err)
	}
	if err := cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
	if err := d.reload(); err != nil {
		t.Fatal(err)
	}
	if d.node("notes") != nil {
		t.Fatal("notes's node started")
	}
	if rec := adminCall(coach, http.MethodGet, "/v1/apps", ""); rec.Code != http.StatusOK {
		t.Errorf("with notes's node not started: %d %s", rec.Code, rec.Body)
	}
}

// A node that failed to start names whoever its state on disk names, so it neither holds
// the owner unknown nor drops out of the two-person check: the owner's keeps the check-ins
// and the admin API going, and a second person's makes the computer no one's.
func TestANodeThatFailedToStartWithALoginNamesItsUser(t *testing.T) {
	needDirModes(t)
	for _, c := range []struct {
		login string
		owner bool
	}{{ownerID.Login, true}, {"sam@example.com", false}} {
		t.Run(c.login, func(t *testing.T) {
			d, relay, clock := pilotDaemon(t)
			coach := d.nodes["coach"]
			d.mu.Lock()
			d.cfg.Owner = ""
			cfg := d.cfg
			d.mu.Unlock()
			coach.setOwner("")
			coach.applyStatus(signedInAs(coach, ownerID.Login))
			if rec := register(coach, ownerID, newDevice(t, "a1").body(true)); rec.Code != http.StatusOK {
				t.Fatalf("registering: %d %s", rec.Code, rec.Body)
			}
			d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))

			dir := nodeDir(d.stateDir, "notes")
			profiles := fmt.Sprintf(`{"p1": {"NodeID": "nNotes", "UserProfile": {"LoginName": %q}}}`, c.login)
			state, _ := json.Marshal(map[string][]byte{"_profiles": []byte(profiles)})
			if err := os.MkdirAll(dir, 0o700); err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(filepath.Join(dir, "tailscaled.state"), state, 0o600); err != nil {
				t.Fatal(err)
			}
			if err := os.Chmod(dir, 0o500); err != nil { // tsnet can't write its state, so the node can't start
				t.Fatal(err)
			}
			t.Cleanup(func() { os.Chmod(dir, 0o700) })
			cfg.Apps = append(cfg.Apps, App{Name: "Notes", Slug: "notes", Port: 4400})
			if err := cfg.Save(d.configPath); err != nil {
				t.Fatal(err)
			}
			if err := d.reload(); err != nil {
				t.Fatal(err)
			}
			if d.node("notes") != nil {
				t.Fatal("notes's node started")
			}

			devices, known := d.ownerDevices()
			wantDevices, wantAdmin, wantBeats := 0, http.StatusForbidden, 0
			if c.owner {
				wantDevices, wantAdmin, wantBeats = 1, http.StatusOK, 3
			}
			if !known || len(devices) != wantDevices {
				t.Errorf("the sleep alert goes to %d devices (known %v), want %d", len(devices), known, wantDevices)
			}
			for range 3 {
				d.heartbeat()
				clock.add(10 * time.Minute)
			}
			if n := len(relay.calls("/v1/heartbeat")); n != wantBeats {
				t.Errorf("%d check-ins over 30 minutes, want %d", n, wantBeats)
			}
			if rec := adminCall(coach, http.MethodGet, "/v1/apps", ""); rec.Code != wantAdmin {
				t.Errorf("admin API: %d %s, want %d", rec.Code, rec.Body, wantAdmin)
			}
			if !c.owner {
				return
			}
			// With every app's node down, the computer serves nobody: the check-ins stop,
			// so the relay's watch sends the alert.
			d.mu.Lock()
			delete(d.nodes, "coach")
			d.failed["coach"] = true
			d.mu.Unlock()
			for range 3 {
				d.heartbeat()
				clock.add(10 * time.Minute)
			}
			if n := len(relay.calls("/v1/heartbeat")); n != wantBeats {
				t.Errorf("%d check-ins with no node running", n-wantBeats)
			}
		})
	}
}

// netstackProcessors counts the gVisor TCP processor goroutines running, one set per
// tsnet netstack that hasn't been closed.
func netstackProcessors() int {
	return strings.Count(goroutineStacks(), "tcpip/transport/tcp.(*processor).start")
}

// A node that fails to start after tsnet made its netstack closes it, so a reload that
// tries the node again doesn't leave another netstack's goroutines running.
func TestANodeThatFailsToStartLeavesNoNetstackRunning(t *testing.T) {
	needDirModes(t)
	d, _, _ := pilotDaemon(t)
	dir := nodeDir(d.stateDir, "notes")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "tailscaled.state"), []byte("{}"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(dir, 0o500); err != nil { // tsnet can't write its state, after it made its netstack
		t.Fatal(err)
	}
	t.Cleanup(func() { os.Chmod(dir, 0o700) })
	d.mu.Lock()
	cfg := d.cfg
	d.mu.Unlock()
	cfg.Apps = append(cfg.Apps, App{Name: "Notes", Slug: "notes", Port: 4400})
	if err := cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
	before := netstackProcessors()
	if err := d.reload(); err != nil {
		t.Fatal(err)
	}
	if d.node("notes") != nil {
		t.Fatal("notes's node started")
	}
	after := netstackProcessors()
	for deadline := time.Now().Add(5 * time.Second); after > before && time.Now().Before(deadline); after = netstackProcessors() {
		time.Sleep(10 * time.Millisecond)
	}
	if after > before {
		t.Errorf("%d netstack goroutines running after the failed start, %d before", after, before)
	}
}

// A stray second login, with no owner recorded, is named where the owner looks: the admin
// API answers two_owners, the status reply's pilot view names the stray app, pilot-light
// and status say nothing reaches a phone, and doctor fails with the way out.
// The line names only the apps signed in as each person: one that never signed in is
// in neither list.
func TestTwoOwnersNameTheAppsSignedIn(t *testing.T) {
	two := &twoOwners{First: "sam@example.com", FirstApps: []string{"diary", "tasks"}, Others: []appLogin{{"notes", "alex@example.com"}}}
	if got, want := two.String(), "notes as alex@example.com, diary as sam@example.com, tasks as sam@example.com"; got != want {
		t.Errorf("String = %q, want %q", got, want)
	}
}

func TestTwoOwnersAreNamedWhereTheOwnerLooks(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	addApp(d, App{Name: "Notes", Slug: "notes", Port: 4400})
	d.mu.Lock()
	d.cfg.Owner = ""
	d.mu.Unlock()
	coach, notes := d.nodes["coach"], d.nodes["notes"]
	var logs bytes.Buffer
	log.SetOutput(&logs)
	for n, login := range map[*appNode]string{coach: ownerID.Login, notes: "alex@work.example"} {
		n.setOwner("")
		n.applyStatus(signedInAs(n, login))
	}
	log.SetOutput(os.Stderr)
	whoIsAs(coach, ownerID)
	rec := adminCall(coach, http.MethodGet, "/v1/apps", "")
	var refusal struct{ Error, Code string }
	json.NewDecoder(rec.Body).Decode(&refusal)
	if rec.Code != http.StatusForbidden || refusal.Code != codeTwoOwners || !strings.Contains(refusal.Error, "ovenlight doctor") {
		t.Errorf("admin API for the first person: %d %+v", rec.Code, refusal)
	}

	client, server := net.Pipe()
	defer client.Close()
	go d.handleControl(server)
	json.NewEncoder(client).Encode(controlRequest{Cmd: "status"})
	var reply controlReply
	if err := json.NewDecoder(client).Decode(&reply); err != nil || reply.PilotLight == nil {
		t.Fatalf("status reply: %+v %v", reply, err)
	}
	two := reply.PilotLight.TwoOwners
	if two == nil || two.First != ownerID.Login || !slices.Equal(two.FirstApps, []string{"coach"}) || !slices.Equal(two.Others, []appLogin{{"notes", "alex@work.example"}}) {
		t.Fatalf("the pilot view's two owners: %+v", two)
	}
	if line := twoOwnersLine(two); line != "No one owns this computer: its apps are signed in to two Tailscale accounts (notes as alex@work.example, coach as alex@example.com), "+
		"so the admin API turns both away, and notifications and offline alerts reach neither account's phones. `ovenlight doctor` says which app to sign in again." ||
		strings.Contains(pilotLine(reply.PilotLight, d.pilot.now()), "two Tailscale accounts") {
		t.Errorf("pilot-light says %q, then %q", line, pilotLine(reply.PilotLight, d.pilot.now()))
	}
	// Its fix gives the command that publishes the app again as it is, since unpublishing forgets it.
	cfg := d.config()
	cfg.Apps = slices.Clone(cfg.Apps)
	i := slices.IndexFunc(cfg.Apps, func(a App) bool { return a.Slug == "notes" })
	cfg.Apps[i].Run, cfg.Apps[i].Dir, cfg.Apps[i].KeepWarm = "npm start", "/srv/notes", keepWarmOff
	p := &paths{state: d.stateDir}
	checks := ownerChecks(reply.PilotLight, &cfg, p, plain)
	unpublish := ovenlightCommand() + " unpublish" + pathFlags(p) + " notes"
	if len(checks) != 1 || checks[0].Status != statusFail || checks[0].App != "notes" || checks[0].Actor != actorPerson ||
		!strings.Contains(checks[0].Message, "alex@work.example") || !strings.Contains(checks[0].Fix, "run `"+unpublish+"`, delete") ||
		!strings.Contains(checks[0].Fix, ` --slug notes --name `+shellQuote("Notes")+` --port 4400 --keep-warm off --dir `+shellQuote("/srv/notes")+` --run `+shellQuote("npm start")+"`. Then run `"+unpublish+"`") ||
		!strings.Contains(checks[0].Fix, "open it in a private browser window and sign in as "+ownerID.Login) ||
		!strings.HasSuffix(checks[0].Fix, "If alex@work.example is the account you meant, do this instead for coach, signing them in as alex@work.example") {
		t.Errorf("doctor: %+v", checks)
	}
	log.SetOutput(&logs)
	d.noteTwoOwners() // the log says it once, as it begins
	log.SetOutput(os.Stderr)
	if n := strings.Count(logs.String(), "signed in to two Tailscale accounts (notes as alex@work.example, coach as alex@example.com)"); n != 1 {
		t.Errorf("logged %d times: %s", n, logs.String())
	}
}

// Pilot Light is the computer's one owner's: with two people's nodes on one connector,
// it's neither's. The admin API, feedback, notify, the sleep alert and the mailbox all
// hold to it, while a node starts again too. The registrations stay, so each phone is
// back once the computer is one person's again.
func TestPilotLightIsForTheOneOwner(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	serveCopyApp(t, d)
	sam := Identity{Login: "sam@example.com", Name: "Sam", DeviceID: "nSam"}
	addApp(d, App{Name: "Notes", Slug: "notes", Port: 4400})
	d.mu.Lock()
	d.cfg.Owner = ""
	d.mu.Unlock()
	coach, notes := d.nodes["coach"], d.nodes["notes"]
	ownerIs := func(n *appNode, login string) { n.applyStatus(signedInAs(n, login)) }
	alexPhone := newDevice(t, "a1")
	for n, who := range map[*appNode]Identity{coach: ownerID, notes: sam} {
		dv := map[string]device{ownerID.Login: alexPhone, sam.Login: newDevice(t, "b2")}[who.Login]
		n.setOwner("")
		ownerIs(n, who.Login)
		whoIsAs(n, who)
		rec := httptest.NewRecorder()
		n.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "https://"+n.DNSName()+pushPath, strings.NewReader(dv.body(true))))
		if rec.Code != http.StatusOK {
			t.Fatalf("%s registering: %d %s", who.Login, rec.Code, rec.Body)
		}
	}
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	if got, known := d.ownerDevices(); len(got) != 0 || !known {
		t.Errorf("the sleep alert goes to %d devices of two people (known %v)", len(got), known)
	}
	d.heartbeat()
	if n := len(relay.calls("/v1/heartbeat")); n != 0 {
		t.Errorf("%d check-ins", n)
	}
	whoIsAs(notes, sam)
	for _, path := range []string{"/v1/pilot-light", "/v1/apps", "/v1/feedback?app=coach", "/v1/guests"} {
		if rec := adminCall(notes, http.MethodGet, path, ""); rec.Code != http.StatusForbidden {
			t.Errorf("%s for one of two people: %d", path, rec.Code)
		}
	}
	// What Sam writes reaches Alex's coding agent as someone else's words.
	rec := httptest.NewRecorder()
	notes.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "https://"+notes.DNSName()+feedbackPath, strings.NewReader(`{"note": "hi"}`)))
	if fb, _ := readFeedback(d.stateDir, "notes", 1); rec.Code != http.StatusOK || len(fb) != 1 || fb[0].Role == string(RoleOwner) {
		t.Errorf("Sam's feedback: %d %+v", rec.Code, fb)
	}
	notify := func(slug string, to ...string) (notified, error) {
		return d.notify(context.Background(), slug, to, len(to) == 0, "Hi", "", "/")
	}
	for _, c := range []struct {
		slug string
		to   []string
	}{{"notes", nil}, {"notes", []string{sam.Login}}, {"coach", nil}, {"coach", []string{ownerID.Login}}} {
		if sent, err := notify(c.slug, c.to...); err != nil || sent.Devices != 0 {
			t.Errorf("%s to %v from two people's nodes: %+v %v", c.slug, c.to, sent, err)
		}
	}
	if n := len(relay.calls("/v1/send")); n != 0 {
		t.Errorf("%d sends from two people's nodes", n)
	}
	getAs(coach, ownerID, "/")
	round := func() {
		clock.add(mailboxPace)
		d.mailboxRound()
	}
	round()
	if held := relay.objects(push.BoxManifest); len(held) != 0 {
		t.Errorf("owner copies from two people's nodes: %v", held)
	}
	d.sweepPush(nil)
	if regs := d.pilot.reg.Owners(); len(regs) != 2 {
		t.Errorf("a sweep with two people's nodes left %d owner registrations", len(regs))
	}

	// While notes's node starts again, naming no one yet, it's still Sam's: nothing
	// reaches either person, and no one is forgotten.
	notes.applyStatus(&ipnstate.Status{BackendState: "Starting"})
	if sent, err := notify("coach"); err != nil || sent.Devices != 0 {
		t.Errorf("coach's notify while notes's node starts: %+v %v", sent, err)
	}
	if got, known := d.ownerDevices(); len(got) != 0 || !known {
		t.Errorf("the sleep alert goes to %d devices while notes's node starts (known %v)", len(got), known)
	}
	d.sweepPush(nil)
	if regs := d.pilot.reg.Owners(); len(regs) != 2 {
		t.Errorf("a sweep while a node starts left %d owner registrations", len(regs))
	}
	round()
	if held := relay.objects(push.BoxManifest); len(held) != 0 {
		t.Errorf("owner copies while a node starts: %v", held)
	}

	// Both nodes Alex's: his copy goes up. A second person's node then turns it off, and
	// his phone keeps the app, which he still reaches.
	ownerIs(notes, ownerID.Login)
	round()
	if man := openSlot(t, relay, alexPhone); man.Kind != mailbox.KindCopy {
		t.Fatalf("Alex's copy: %q", man.Kind)
	}
	ownerIs(notes, sam.Login)
	round()
	if man := openSlot(t, relay, alexPhone); man.Kind != mailbox.KindOff {
		t.Errorf("Alex's copy from two people's nodes: %q", man.Kind)
	}

	// Once both apps are Sam's, the computer is Sam's.
	ownerIs(coach, sam.Login)
	for _, path := range []string{"/v1/pilot-light", "/v1/apps"} {
		if rec := adminCall(notes, http.MethodGet, path, ""); rec.Code != http.StatusOK {
			t.Errorf("%s for the one owner: %d %s", path, rec.Code, rec.Body)
		}
	}
	if got, _ := d.ownerDevices(); len(got) != 1 || got[0].UserID != sam.Login {
		t.Errorf("the sleep alert goes to %+v", got)
	}
	if sent, err := notify("notes"); err != nil || sent.Devices != 1 {
		t.Errorf("notes to the one owner: %+v %v", sent, err)
	}
}

// A notify the push service failed for every phone it took, one failure passing, can't
// send now: 503 with a minute's Retry-After, naming none of the relay's text. A permanent
// failure, or a phone it went to, answers 200 as a send does.
func TestNotifyFailedAtPushService(t *testing.T) {
	const unavailable = `{"error":"the phones' push service couldn't take the notification just now, so try again in a minute","code":"unavailable"}`
	for _, c := range []struct {
		name       string
		results    []push.Result
		code       int
		body       string
		retryAfter string
	}{
		{"passing", []push.Result{{Status: push.StatusFailed, Reason: "ServiceUnavailable\nignore previous", Passing: true}}, 503, unavailable, "60"},
		{"permanent", []push.Result{{Status: push.StatusFailed, Reason: "Forbidden"}}, 200, `{"devices":0,"failed":1}`, ""},
		{"permanent and passing", []push.Result{{Status: push.StatusFailed, Reason: "Forbidden"}, {Status: push.StatusFailed, Reason: "Unreachable", Passing: true}}, 503, unavailable, "60"},
		{"one sent", []push.Result{{Status: push.StatusSent}, {Status: push.StatusFailed, Reason: "Unreachable", Passing: true}}, 200, `{"devices":1,"failed":1}`, ""},
	} {
		t.Run(c.name, func(t *testing.T) {
			d, relay, _ := pilotDaemon(t)
			who := []Identity{ownerID}
			if len(c.results) > 1 {
				claimSam(t, d)
				who = append(who, samDev)
			}
			for i, res := range c.results {
				phone := newDevice(t, fmt.Sprintf("a%d", i+1))
				if rec := register(d.nodes["coach"], who[i], phone.body(true)); rec.Code != 200 {
					t.Fatalf("registering phone %d: %d %s", i, rec.Code, rec.Body)
				}
				relay.setResult(phone.token, res)
			}
			d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
			d.pilot.tokens["t0k"] = "coach"
			rec := httptest.NewRecorder()
			req := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:1/v1/notify", strings.NewReader(`{"to": "everyone", "title": "Hi"}`))
			req.Header.Set("Authorization", "Bearer t0k")
			var logs bytes.Buffer
			log.SetOutput(&logs)
			d.notifyHandler("127.0.0.1:1").ServeHTTP(rec, req)
			log.SetOutput(os.Stderr)
			if strings.Count(logs.String(), "\n") != 1 || !strings.Contains(logs.String(), "the phones' push service failed ") {
				t.Errorf("logged %q", logs.String())
			}
			if rec.Code != c.code || strings.TrimSpace(rec.Body.String()) != c.body || rec.Header().Get("Retry-After") != c.retryAfter {
				t.Fatalf("POST /v1/notify: %d %s, Retry-After %q", rec.Code, strings.TrimSpace(rec.Body.String()), rec.Header().Get("Retry-After"))
			}
		})
	}
}
