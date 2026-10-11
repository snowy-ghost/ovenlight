// Package copies keeps the Keep Warm copies of one app. For each member (the owner, or a
// guest person on all their devices) it records the GET requests their devices made
// through the connector, and keeps what the app answered when those requests were last
// replayed as that member. Ovenlight fetches a member's copy while the app's computer is
// up, and opens it, read-only, while the computer can't be reached.
package copies

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
)

// Version is the manifest's format.
const Version = 1

// Fresh is how long a copy, or a build that failed, is handed out again instead of a new
// build: a phone asks for the manifest, then fetches the bodies it lacks.
const Fresh = time.Minute

// Limits: generous for the small apps Ovenlight runs, and small enough that copies can't
// fill the computer or the phone.
const (
	maxRequests  = 256                 // paths kept per member, the least recently seen dropped first
	maxVariants  = 8                   // queries kept per path, so a poll with a changing query can't push the rest out
	requestTTL   = 30 * 24 * time.Hour // a path not seen, and not kept by a build, for this long is dropped
	seenEvery    = time.Hour           // a path seen again moves up at most this often
	maxBody      = 8 << 20
	maxCopy      = 32 << 20
	parallel     = 4
	fetchTimeout = 10 * time.Second
	buildTimeout = 30 * time.Second
	saveDelay    = 30 * time.Second // recorded paths are saved this long after the first change
	bodyGrace    = 5 * time.Minute  // longer than a build, whose new bodies no copy names until it ends
)

// ErrUnavailable is a build that got no answer worth keeping: the app didn't answer, or
// answered only with errors. The member's last copy stays as it was.
var ErrUnavailable = errors.New("the app isn't answering")

// Request is one recorded GET.
type Request struct {
	Path   string    `json:"path"` // the path and query, as sent
	Accept string    `json:"accept,omitempty"`
	Seen   time.Time `json:"seen"`
}

// Manifest is a member's copy, as Ovenlight fetches it.
type Manifest struct {
	Version int             `json:"version"`
	Made    time.Time       `json:"made"`
	Whoami  json.RawMessage `json:"whoami"`
	Entries []Entry         `json:"entries"`
}

// Entry is one answer in a copy. Body is the SHA-256 of the body, in hex.
type Entry struct {
	Path    string            `json:"path"`
	Status  int               `json:"status"`
	Headers map[string]string `json:"headers"`
	Body    string            `json:"body"`
	Size    int64             `json:"size"`
}

// Fetch asks the app for path as the member, with the Accept they sent.
type Fetch func(ctx context.Context, path, accept string) (*http.Response, error)

// member is one person's file: who they are, the paths they used and their last copy.
type member struct {
	UserID   string    `json:"userId"`
	Requests []Request `json:"requests"`
	Manifest *Manifest `json:"manifest,omitempty"`

	dirty    bool
	building chan struct{} // closed when the build under way ends
	failed   error         // the last build's error, while it is recent (failedAt)
	failedAt time.Time
}

// Store holds one app's copies under dir: members/<SHA-256 of the user ID>.json, and the
// bodies every member's copy shares in bodies/<SHA-256 of the body>.
type Store struct {
	dir string
	// Now is the clock, which tests set.
	Now func() time.Time

	files   sync.Mutex // taken before mu: writing and deleting member files never interleave
	mu      sync.Mutex
	members map[string]*member
	builds  int // under way
	loaded  bool
	save    *time.Timer
	deleted bool
}

// Open returns the store in dir. Nothing is read or written until it's used.
func Open(dir string) *Store {
	return &Store{dir: dir, Now: time.Now, members: map[string]*member{}}
}

// Worth reports whether a GET the connector passed to the app belongs in the member's
// copy: one the app answered in full (any 2xx but a partial one, or a redirect), or
// confirmed with a 304, which the member's cache then holds. Not a stream or an upgrade,
// not one the app marked no-store, and not one whose query may carry a secret, since the
// paths are kept on disk to replay.
func Worth(method string, u *url.URL, req http.Header, status int, resp http.Header) bool {
	switch {
	case method != http.MethodGet, req.Get("Range") != "", req.Get("Upgrade") != "":
		return false
	case !ownPath(u.Path), strings.HasPrefix(u.Path, "/__ovenlight/"):
		return false
	case !keptStatus(status) && status != http.StatusNotModified, noStore(resp), isStream(resp):
		return false
	}
	return !secretQuery(u.RawQuery)
}

// ownPath is a path on the app's own origin: absolute, and not one a browser would read as
// another host (`//host/...`).
func ownPath(p string) bool { return strings.HasPrefix(p, "/") && !strings.HasPrefix(p, "//") }

func keptStatus(status int) bool {
	switch status {
	case http.StatusMovedPermanently, http.StatusFound, http.StatusSeeOther, http.StatusTemporaryRedirect, http.StatusPermanentRedirect:
		return true
	}
	return status >= 200 && status < 300 && status != http.StatusPartialContent
}

func isRedirect(status int) bool { return status >= 300 && status < 400 }

func noStore(h http.Header) bool {
	for _, v := range h.Values("Cache-Control") {
		for _, d := range strings.Split(v, ",") {
			if strings.EqualFold(strings.TrimSpace(d), "no-store") {
				return true
			}
		}
	}
	return false
}

func isStream(h http.Header) bool {
	mt, _, _ := mime.ParseMediaType(h.Get("Content-Type"))
	return mt == "text/event-stream"
}

// secretNames are query parameters that carry credentials: OAuth's, and the ones apps
// name after what they hold.
var secretNames = []string{"code", "state", "key", "apikey", "api_key", "auth", "sig", "signature", "session", "sid",
	"otp", "nonce", "ticket", "jwt", "pass", "passwd", "pwd"}

// secretQuery reports whether a query has a parameter that may be a secret, or can't be
// read at all.
func secretQuery(raw string) bool {
	if raw == "" {
		return false
	}
	q, err := url.ParseQuery(raw)
	if err != nil {
		return true
	}
	for name := range q {
		name = strings.ToLower(name)
		if slices.Contains(secretNames, name) || strings.Contains(name, "token") || strings.Contains(name, "secret") ||
			strings.Contains(name, "password") {
			return true
		}
	}
	return false
}

// Record notes that the member got path (its query included) with the Accept they sent.
func (s *Store) Record(userID, path, accept string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	m := s.memberLocked(userID)
	if m == nil {
		return
	}
	now := s.Now()
	for i, r := range m.Requests {
		if r.Path != path {
			continue
		}
		if r.Accept == accept && now.Sub(r.Seen) < seenEvery {
			return
		}
		m.Requests[i].Accept, m.Requests[i].Seen = accept, now
		s.changedLocked(m)
		return
	}
	m.Requests = trim(append(m.Requests, Request{Path: path, Accept: accept, Seen: now}), now)
	s.changedLocked(m)
}

// trim drops paths not seen for requestTTL, then, most recently seen first, every query of
// a path past maxVariants and every path past maxRequests.
func trim(rs []Request, now time.Time) []Request {
	rs = slices.DeleteFunc(rs, func(r Request) bool { return now.Sub(r.Seen) > requestTTL })
	slices.SortStableFunc(rs, func(a, b Request) int { return b.Seen.Compare(a.Seen) })
	variants := map[string]int{}
	rs = slices.DeleteFunc(rs, func(r Request) bool {
		base, _, _ := strings.Cut(r.Path, "?")
		variants[base]++
		return variants[base] > maxVariants
	})
	if len(rs) > maxRequests {
		rs = rs[:maxRequests]
	}
	return rs
}

// Build returns the member's copy: the last one if it was made within Fresh, else one
// made by asking the app, through fetch, for each path the member used. host is the
// app's name, which a redirect must stay on, and whoami is what the member's whoami
// answers. A build runs on its own, so one whose caller gives up still finishes for the
// next; one member's builds run one at a time, and a build that failed in the last
// minute answers with its error rather than asking the app again.
func (s *Store) Build(ctx context.Context, userID, host string, whoami any, fetch Fetch) (*Manifest, error) {
	who, err := json.Marshal(whoami)
	if err != nil {
		return nil, err
	}
	s.mu.Lock()
	m := s.memberLocked(userID)
	for {
		now := s.Now()
		switch {
		case m == nil || s.members[userID] != m:
			// Deleted, maybe while this waited: never made again from here.
			s.mu.Unlock()
			return nil, errors.New("the copies were deleted")
		case m.Manifest != nil && now.Sub(m.Manifest.Made) < Fresh:
			man := m.Manifest
			s.mu.Unlock()
			return man, nil
		case m.building == nil && m.failed != nil && now.Sub(m.failedAt) < Fresh:
			err := m.failed
			s.mu.Unlock()
			return nil, err
		case m.building == nil:
			m.building = make(chan struct{})
			m.failed = nil
			s.builds++
			go s.build(m, m.Manifest, wanted(m.Requests, now), host, who, fetch)
		}
		wait := m.building
		s.mu.Unlock()
		select {
		case <-wait:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
		s.mu.Lock()
	}
}

// build makes the member's copy and keeps it, unless the member was deleted meanwhile.
// The paths it kept count as seen: their answers may come from the member's cache, which
// never reaches the connector.
func (s *Store) build(m *member, prev *Manifest, requests []Request, host string, who json.RawMessage, fetch Fetch) {
	man, dropped, err := s.replay(prev, requests, host, who, fetch)
	s.mu.Lock()
	s.builds--
	close(m.building)
	m.building = nil
	if s.deleted || s.members[m.UserID] != m {
		s.mu.Unlock()
		return
	}
	now := s.Now()
	if err != nil {
		m.failed, m.failedAt = err, now
		s.mu.Unlock()
		return
	}
	m.Manifest = man
	kept := map[string]bool{}
	for _, e := range man.Entries {
		kept[e.Path] = true
	}
	m.Requests = slices.DeleteFunc(m.Requests, func(r Request) bool { return slices.Contains(dropped, r.Path) })
	for i, r := range m.Requests {
		if kept[r.Path] {
			m.Requests[i].Seen = now
		}
	}
	m.Requests = trim(m.Requests, now)
	s.changedLocked(m)
	s.mu.Unlock()
	s.Flush()
	s.collect()
}

// wanted is what a build asks for: the member's paths seen within requestTTL, most
// recently seen first, with the start page always among them.
func wanted(rs []Request, now time.Time) []Request {
	rs = slices.DeleteFunc(slices.Clone(rs), func(r Request) bool { return !ownPath(r.Path) || now.Sub(r.Seen) > requestTTL })
	slices.SortStableFunc(rs, func(a, b Request) int { return b.Seen.Compare(a.Seen) })
	if !slices.ContainsFunc(rs, func(r Request) bool { return r.Path == "/" }) {
		rs = append([]Request{{Path: "/", Accept: "text/html"}}, rs...)
	}
	return rs
}

// budget is how many bytes of bodies a build may still keep, so bodies past maxCopy are
// never written.
type budget struct {
	mu   sync.Mutex
	left int64
}

func (b *budget) take(n int64) bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	if n > b.left {
		return false
	}
	b.left -= n
	return true
}

func (b *budget) spent() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.left <= 0
}

// outcome is what asking the app for one path came to.
type outcome int

const (
	failed outcome = iota // no answer this time: a server error, none at all, or past the budget
	kept                  // an answer to keep
	gone                  // an answer a copy can't keep (a 4xx, no-store, a stream...): no longer worth asking
)

type result struct {
	outcome outcome
	entry   *Entry // when kept
}

// replay asks the app for every path, a few at a time, within maxCopy. A path that failed
// this time keeps its last answer, when the copy had one; a path that's gone doesn't,
// since the member may no longer be allowed it. A build with nothing new and something
// failed is ErrUnavailable, so the member's last copy stays; one where every path is
// gone is an empty copy. It also returns the paths no longer worth asking.
func (s *Store) replay(prev *Manifest, requests []Request, host string, whoami json.RawMessage, fetch Fetch) (*Manifest, []string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), buildTimeout)
	defer cancel()
	b := &budget{left: maxCopy}
	results := make([]result, len(requests))
	slots := make(chan struct{}, parallel)
	var wg sync.WaitGroup
	for i, r := range requests {
		wg.Add(1)
		go func() {
			defer wg.Done()
			slots <- struct{}{}
			defer func() { <-slots }()
			if !b.spent() {
				results[i] = s.fetchOne(ctx, r, host, fetch, b)
			}
		}()
	}
	wg.Wait()

	last := map[string]Entry{}
	if prev != nil {
		for _, e := range prev.Entries {
			last[e.Path] = e
		}
	}
	man := &Manifest{Version: Version, Made: s.Now().UTC().Truncate(time.Second), Whoami: whoami, Entries: []Entry{}}
	var dropped []string
	fresh, missed := false, false
	for i, res := range results {
		path := requests[i].Path
		switch res.outcome {
		case kept:
			fresh = true
			man.Entries = append(man.Entries, *res.entry)
		case gone:
			dropped = append(dropped, path)
		case failed:
			missed = true
			if e, ok := last[path]; ok && b.take(e.Size) {
				man.Entries = append(man.Entries, e)
			}
		}
	}
	if !fresh && missed {
		return nil, nil, ErrUnavailable
	}
	slices.SortFunc(man.Entries, func(a, b Entry) int { return strings.Compare(a.Path, b.Path) })
	return man, dropped, nil
}

func (s *Store) fetchOne(ctx context.Context, r Request, host string, fetch Fetch, b *budget) result {
	ctx, cancel := context.WithTimeout(ctx, fetchTimeout)
	defer cancel()
	resp, err := fetch(ctx, r.Path, r.Accept)
	if err != nil {
		return result{outcome: failed}
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 500 {
		return result{outcome: failed}
	}
	headers, ok := keptHeaders(resp, host)
	if !keptStatus(resp.StatusCode) || noStore(resp.Header) || isStream(resp.Header) || !ok {
		return result{outcome: gone}
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxBody+1))
	switch {
	case err != nil:
		return result{outcome: failed}
	case len(body) > maxBody:
		return result{outcome: gone}
	case !b.take(int64(len(body))):
		return result{outcome: failed}
	}
	sum := sha256.Sum256(body)
	hash := hex.EncodeToString(sum[:])
	if s.writeBody(hash, body) != nil {
		return result{outcome: failed}
	}
	return result{outcome: kept, entry: &Entry{Path: r.Path, Status: resp.StatusCode, Headers: headers, Body: hash, Size: int64(len(body))}}
}

// copiedHeaders are the response headers a copy keeps: what the body is, and the security
// headers the app chose. Cookies, caching and transfer headers are left out.
var copiedHeaders = []string{"Content-Type", "Content-Language", "Content-Security-Policy", "X-Content-Type-Options",
	"X-Frame-Options", "Referrer-Policy", "Permissions-Policy", "Cross-Origin-Opener-Policy",
	"Cross-Origin-Embedder-Policy", "Cross-Origin-Resource-Policy"}

// keptHeaders picks the headers a copy keeps. A redirect keeps its Location, and is kept
// only when that stays on the app's own host.
func keptHeaders(resp *http.Response, host string) (map[string]string, bool) {
	h := map[string]string{}
	for _, name := range copiedHeaders {
		if vs := resp.Header.Values(name); len(vs) > 0 {
			h[name] = strings.Join(vs, ", ")
		}
	}
	if isRedirect(resp.StatusCode) {
		loc := resp.Header.Get("Location")
		if !sameOrigin(loc, host) {
			return nil, false
		}
		h["Location"] = loc
	}
	return h, true
}

// sameOrigin reports whether a Location stays on https://host: a path, or a full URL
// with that host.
func sameOrigin(loc, host string) bool {
	u, err := url.Parse(loc)
	if err != nil || loc == "" {
		return false
	}
	if u.Scheme == "" && u.Host == "" {
		return !strings.HasPrefix(loc, "//")
	}
	return strings.EqualFold(u.Scheme, "https") && strings.EqualFold(u.Host, host)
}

// writeBody keeps a body under its hash. One already there is kept, and its time is
// renewed, so the cleanup after another build doesn't take it from this one.
func (s *Store) writeBody(hash string, body []byte) error {
	path := filepath.Join(s.dir, "bodies", hash)
	if _, err := os.Stat(path); err == nil {
		now := time.Now()
		return os.Chtimes(path, now, now)
	}
	return jsonfile.WriteFile(path, body)
}

// Body returns where the body with this hash is kept, if the member's current copy
// names it: no member fetches another's answers by guessing their hash.
func (s *Store) Body(userID, hash string) (string, bool) {
	if !isHash(hash) {
		return "", false
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	m := s.memberLocked(userID)
	if m == nil || m.Manifest == nil || !slices.ContainsFunc(m.Manifest.Entries, func(e Entry) bool { return e.Body == hash }) {
		return "", false
	}
	return filepath.Join(s.dir, "bodies", hash), true
}

func isHash(s string) bool {
	if len(s) != 64 {
		return false
	}
	_, err := hex.DecodeString(s)
	return err == nil && strings.ToLower(s) == s
}

// Keep deletes the copies of every member keep doesn't name, a build under way included:
// it ends without keeping anything.
func (s *Store) Keep(keep func(userID string) bool) {
	s.files.Lock()
	defer s.files.Unlock()
	s.mu.Lock()
	s.loadLocked()
	var gone []string
	for id := range s.members {
		if !keep(id) {
			gone = append(gone, id)
			delete(s.members, id)
		}
	}
	s.mu.Unlock()
	for _, id := range gone {
		jsonfile.Remove(s.memberPath(id))
	}
	if len(gone) > 0 {
		s.collect()
	}
}

// Delete removes every copy of the app, for good: the app was unpublished.
func (s *Store) Delete() error {
	s.files.Lock()
	defer s.files.Unlock()
	s.mu.Lock()
	s.deleted = true
	s.members = map[string]*member{}
	if s.save != nil {
		s.save.Stop()
		s.save = nil
	}
	s.mu.Unlock()
	return os.RemoveAll(s.dir)
}

// Flush saves the members whose paths or copy changed. One that can't be saved is tried
// again at the next save.
func (s *Store) Flush() {
	s.files.Lock()
	defer s.files.Unlock()
	s.mu.Lock()
	if s.save != nil {
		s.save.Stop()
		s.save = nil
	}
	var changed []*member
	var data [][]byte
	for _, m := range s.members {
		if !m.dirty {
			continue
		}
		if b, err := json.Marshal(m); err == nil {
			m.dirty = false
			changed, data = append(changed, m), append(data, b)
		}
	}
	s.mu.Unlock()
	for i, m := range changed {
		if jsonfile.WriteFile(s.memberPath(m.UserID), data[i]) != nil {
			s.mu.Lock()
			s.changedLocked(m)
			s.mu.Unlock()
		}
	}
}

func (s *Store) changedLocked(m *member) {
	m.dirty = true
	if s.save == nil && !s.deleted {
		s.save = time.AfterFunc(saveDelay, s.Flush)
	}
}

func (s *Store) memberPath(userID string) string {
	sum := sha256.Sum256([]byte(userID))
	return filepath.Join(s.dir, "members", hex.EncodeToString(sum[:])+".json")
}

// memberLocked is the member's record, made if new, or nil once the store is deleted.
func (s *Store) memberLocked(userID string) *member {
	if s.deleted {
		return nil
	}
	s.loadLocked()
	m := s.members[userID]
	if m == nil {
		m = &member{UserID: userID}
		s.members[userID] = m
	}
	return m
}

// loadLocked reads every member's file, once. A file that can't be read is skipped: its
// member starts over.
func (s *Store) loadLocked() {
	if s.loaded {
		return
	}
	s.loaded = true
	files, _ := filepath.Glob(filepath.Join(s.dir, "members", "*.json"))
	for _, f := range files {
		data, err := jsonfile.ReadFile(f)
		var m member
		if err != nil || json.Unmarshal(data, &m) != nil || m.UserID == "" || s.memberPath(m.UserID) != f {
			continue
		}
		s.members[m.UserID] = &m
	}
}

// collect deletes the bodies no member's copy names. While a build is under way it spares
// recent ones, which that build may be about to name.
func (s *Store) collect() {
	s.mu.Lock()
	if s.deleted {
		s.mu.Unlock()
		return
	}
	s.loadLocked()
	grace := time.Duration(0)
	if s.builds > 0 {
		grace = bodyGrace
	}
	named := map[string]bool{}
	for _, m := range s.members {
		if m.Manifest == nil {
			continue
		}
		for _, e := range m.Manifest.Entries {
			named[e.Body] = true
		}
	}
	s.mu.Unlock()
	entries, _ := os.ReadDir(filepath.Join(s.dir, "bodies"))
	for _, e := range entries {
		info, err := e.Info()
		if err != nil || named[e.Name()] || time.Since(info.ModTime()) < grace {
			continue
		}
		jsonfile.Remove(filepath.Join(s.dir, "bodies", e.Name()))
	}
}
