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

// Fresh is how long a copy is handed out again instead of being made anew: a phone asks
// for the manifest, then fetches the bodies it lacks.
const Fresh = time.Minute

// Limits: generous for the small apps Ovenlight runs, and small enough that copies can't
// fill the computer or the phone.
const (
	maxRequests  = 256                 // paths kept per member, the least recently seen dropped first
	requestTTL   = 30 * 24 * time.Hour // a path not seen for this long is dropped
	seenEvery    = time.Hour           // a path seen again moves up at most this often
	maxBody      = 8 << 20
	maxCopy      = 32 << 20
	parallel     = 4
	fetchTimeout = 10 * time.Second
	buildTimeout = 30 * time.Second
	saveDelay    = 30 * time.Second // recorded paths are saved this long after the first change
	bodyGrace    = time.Hour        // an unreferenced body this recent may belong to a build under way
)

// ErrUnavailable is a build in which the app gave no answer at all.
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
}

// Store holds one app's copies under dir: members/<SHA-256 of the user ID>.json, and the
// bodies every member's copy shares in bodies/<SHA-256 of the body>.
type Store struct {
	dir string
	// Now is the clock, which tests set.
	Now func() time.Time

	mu      sync.Mutex
	members map[string]*member
	loaded  bool
	save    *time.Timer
	deleted bool
}

// Open returns the store in dir. Nothing is read or written until it's used.
func Open(dir string) *Store {
	return &Store{dir: dir, Now: time.Now, members: map[string]*member{}}
}

// Worth reports whether a GET the connector passed to the app belongs in the member's
// copy: an answer given in full (any 2xx but a partial one, or a redirect), not a stream
// or an upgrade, not one the app marked no-store, and not one whose query may carry a
// secret, since the paths are kept on disk to replay.
func Worth(method string, u *url.URL, req http.Header, status int, resp http.Header) bool {
	switch {
	case method != http.MethodGet, req.Get("Range") != "", req.Get("Upgrade") != "":
		return false
	case !strings.HasPrefix(u.Path, "/"), strings.HasPrefix(u.Path, "/__ovenlight/"):
		return false
	case !keptStatus(status), noStore(resp), isStream(resp):
		return false
	}
	return !secretQuery(u.RawQuery)
}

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
	m.Requests = append(m.Requests, Request{Path: path, Accept: accept, Seen: now})
	m.Requests = trim(m.Requests, now)
	s.changedLocked(m)
}

// trim drops paths not seen for requestTTL, then the least recently seen beyond
// maxRequests. It leaves the most recently seen first.
func trim(rs []Request, now time.Time) []Request {
	rs = slices.DeleteFunc(rs, func(r Request) bool { return now.Sub(r.Seen) > requestTTL })
	slices.SortStableFunc(rs, func(a, b Request) int { return b.Seen.Compare(a.Seen) })
	if len(rs) > maxRequests {
		rs = rs[:maxRequests]
	}
	return rs
}

// Build returns the member's copy: the last one if it was made within Fresh, else one
// made now by asking the app, through fetch, for each path the member used. host is the
// app's name, which a redirect must stay on, and whoami is what the member's whoami answers.
// One member's builds run one at a time, and a caller that finds one under way waits for
// it.
func (s *Store) Build(ctx context.Context, userID, host string, whoami any, fetch Fetch) (*Manifest, error) {
	who, err := json.Marshal(whoami)
	if err != nil {
		return nil, err
	}
	for {
		s.mu.Lock()
		m := s.memberLocked(userID)
		switch {
		case m == nil:
			s.mu.Unlock()
			return nil, errors.New("the copies were deleted")
		case m.Manifest != nil && s.Now().Sub(m.Manifest.Made) < Fresh:
			man := m.Manifest
			s.mu.Unlock()
			return man, nil
		case m.building != nil:
			wait := m.building
			s.mu.Unlock()
			select {
			case <-wait:
				continue
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		}
		done := make(chan struct{})
		m.building = done
		requests := wanted(m.Requests)
		s.mu.Unlock()

		man, gone, err := s.replay(ctx, requests, host, who, fetch)

		s.mu.Lock()
		m.building = nil
		close(done)
		if err == nil && !s.deleted {
			m.Manifest = man
			m.Requests = slices.DeleteFunc(m.Requests, func(r Request) bool { return slices.Contains(gone, r.Path) })
			s.changedLocked(m)
		}
		s.mu.Unlock()
		if err != nil {
			return nil, err
		}
		s.Flush()
		s.collect(bodyGrace)
		return man, nil
	}
}

// wanted is what a build asks for: the member's paths, most recently seen first, with
// the start page always among them.
func wanted(rs []Request) []Request {
	rs = slices.DeleteFunc(slices.Clone(rs), func(r Request) bool { return !strings.HasPrefix(r.Path, "/") })
	slices.SortStableFunc(rs, func(a, b Request) int { return b.Seen.Compare(a.Seen) })
	if !slices.ContainsFunc(rs, func(r Request) bool { return r.Path == "/" }) {
		rs = append([]Request{{Path: "/", Accept: "text/html"}}, rs...)
	}
	return rs
}

type result struct {
	answered bool   // the app sent an HTTP answer
	gone     bool   // the path is no longer worth keeping: gone, or no-store now
	entry    *Entry // nil when the answer isn't kept
}

// replay asks the app for every path, a few at a time, and keeps the answers in the order
// asked until the copy reaches maxCopy. It also returns the paths no longer worth asking.
func (s *Store) replay(ctx context.Context, requests []Request, host string, whoami json.RawMessage, fetch Fetch) (*Manifest, []string, error) {
	ctx, cancel := context.WithTimeout(ctx, buildTimeout)
	defer cancel()
	results := make([]result, len(requests))
	slots := make(chan struct{}, parallel)
	var wg sync.WaitGroup
	for i, r := range requests {
		wg.Add(1)
		go func() {
			defer wg.Done()
			slots <- struct{}{}
			defer func() { <-slots }()
			results[i] = s.fetchOne(ctx, r, host, fetch)
		}()
	}
	wg.Wait()

	// Whole seconds: every RFC 3339 reader takes them.
	man := &Manifest{Version: Version, Made: s.Now().UTC().Truncate(time.Second), Whoami: whoami, Entries: []Entry{}}
	var total int64
	var gone []string
	answered := false
	for i, res := range results {
		answered = answered || res.answered
		switch {
		case res.gone:
			gone = append(gone, requests[i].Path)
		case res.entry == nil, total+res.entry.Size > maxCopy:
		default:
			total += res.entry.Size
			man.Entries = append(man.Entries, *res.entry)
		}
	}
	if !answered {
		return nil, nil, ErrUnavailable
	}
	slices.SortFunc(man.Entries, func(a, b Entry) int { return strings.Compare(a.Path, b.Path) })
	return man, gone, nil
}

func (s *Store) fetchOne(ctx context.Context, r Request, host string, fetch Fetch) result {
	ctx, cancel := context.WithTimeout(ctx, fetchTimeout)
	defer cancel()
	resp, err := fetch(ctx, r.Path, r.Accept)
	if err != nil {
		return result{}
	}
	defer resp.Body.Close()
	res := result{answered: true}
	switch {
	case resp.StatusCode == http.StatusNotFound, resp.StatusCode == http.StatusGone, noStore(resp.Header):
		res.gone = true
		return res
	case !keptStatus(resp.StatusCode), isStream(resp.Header):
		return res
	}
	headers, ok := keptHeaders(resp, host)
	if !ok {
		return res
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxBody+1))
	if err != nil || len(body) > maxBody {
		return res
	}
	sum := sha256.Sum256(body)
	hash := hex.EncodeToString(sum[:])
	if s.writeBody(hash, body) != nil {
		return res
	}
	res.entry = &Entry{Path: r.Path, Status: resp.StatusCode, Headers: headers, Body: hash, Size: int64(len(body))}
	return res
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

// Keep deletes the copies of every member keep doesn't name. Once none is left, every
// body goes at once.
func (s *Store) Keep(keep func(userID string) bool) {
	s.mu.Lock()
	s.loadLocked()
	var gone []string
	for id, m := range s.members {
		if !keep(id) && m.building == nil {
			gone = append(gone, id)
			delete(s.members, id)
		}
	}
	empty := len(s.members) == 0
	s.mu.Unlock()
	for _, id := range gone {
		jsonfile.Remove(s.memberPath(id))
	}
	switch {
	case empty:
		s.collect(0)
	case len(gone) > 0:
		s.collect(bodyGrace)
	}
}

// Delete removes every copy of the app, for good: the app was unpublished.
func (s *Store) Delete() error {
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

// collect deletes bodies no member's copy names, except ones newer than grace, which a
// build under way may be about to name.
func (s *Store) collect(grace time.Duration) {
	s.mu.Lock()
	if s.deleted {
		s.mu.Unlock()
		return
	}
	s.loadLocked()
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
