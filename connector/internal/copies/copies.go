// Package copies keeps the Keep Warm copies of one app. For each member (the owner, or a
// guest person on all their devices) it records the GET requests their devices made
// through the connector, and keeps what the app answered when those requests were last
// replayed as that member. Ovenlight fetches a member's copy while the app's computer is
// up, and opens it, read-only, while the computer can't be reached.
package copies

import (
	"bytes"
	"cmp"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"maps"
	"mime"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/net/html"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
	"github.com/snowy-ghost/ovenlight/connector/seal"
)

// Version is the manifest's format.
const Version = 1

// MaxAge is the most seconds a phone keeps a copy, its manifest's maxAge, and a store's
// limit until SetMaxAge gives it another.
const MaxAge = 30 * 24 * 60 * 60

// Fresh is how long a copy, or a build that failed, is handed out again instead of a new
// build: a phone asks for the manifest, then fetches the bodies it lacks.
const Fresh = time.Minute

// keepList is the revision of what a copy keeps (Withheld and Unkept), which each member's
// file records for its copy. A build carries no last answer from a copy made under another,
// which may hold what this one refuses: raise it whenever either refuses more.
const keepList = 1

// Limits: generous for the small apps Ovenlight runs, and small enough that copies can't
// fill the computer or the phone.
const (
	maxRequests  = 256                 // paths kept per member besides the start page, the last in byNeed's order dropped first
	maxVariants  = 8                   // queries kept per path, so a poll with a changing query can't push the rest out
	maxPictures  = 64                  // and of a path that answers pictures, each query another one
	requestTTL   = 30 * 24 * time.Hour // a member who hasn't opened the app, a path they haven't used, or a copy made, this long ago is dropped (see Keep)
	seenEvery    = time.Hour           // a path seen again moves up at most this often, while fewer than maxRequests are kept
	MaxBody      = 8 << 20
	maxCopy      = 32 << 20
	maxManifest  = push.MaxManifest - 1<<10 // less 1 KiB for the manifest's fields besides its entries and whoami
	parallel     = 4
	fetchTimeout = 10 * time.Second
	buildTimeout = 30 * time.Second
	saveDelay    = 30 * time.Second // recorded paths are saved this long after the first change
	refusalGrace = 10 * time.Minute // a start page refused this long apart ends the copy, not a moment's refusal
	heldFor      = 24 * time.Hour   // a copy is held at most this long after it was made while the app's new page lacks a file (see held)
	maxPath      = 2048             // longer paths, queries included, aren't recorded
	maxAccept    = 256
)

// entryExtra is what the mailbox adds to each entry of a copy's manifest, as JSON: its
// body's chunk name and key (see mailbox.Entry).
var entryExtra = len(`,"chunk":"","key":""`) + base64.RawURLEncoding.EncodedLen(seal.NameSize) + base64.StdEncoding.EncodedLen(32)

// ErrUnavailable is a build that got no answer worth keeping: the app didn't answer, or
// answered only with errors. The member's last copy stays as it was.
var ErrUnavailable = errors.New("the app isn't answering")

// ErrNoAnswer is the ErrUnavailable of a build no request got any answer to, not even an
// error: the app is down or hung for everyone, not failing one member.
var ErrNoAnswer = fmt.Errorf("%w: no request got an answer", ErrUnavailable)

// ErrNoStartPage is the ErrUnavailable of a build the app answered, but not with the start
// page the member opened, and that has no last answer for it: the app refused it within
// refusalGrace, or failed it while answering other paths. It's also that of a build within
// refusalGrace of the start page leading to a sign-in (see replay).
var ErrNoStartPage = fmt.Errorf("%w: no answer to keep for the start page", ErrUnavailable)

// ErrNoCopy is a build for a member who hasn't opened the app for requestTTL, whose start
// page the app refused or answered with something a copy can't keep, or led to a sign-in, or
// who was deleted, even while it waited: the member has no copy, and their last one goes.
var ErrNoCopy = errors.New("no copy of the app is kept for this person")

// errDeleted is a build's write after its member or the whole store was deleted.
var errDeleted = errors.New("the copies were deleted")

// Request is one recorded GET.
type Request struct {
	Path     string    `json:"path"` // the path and query, as sent
	Accept   string    `json:"accept,omitempty"`
	Seen     time.Time `json:"seen"`
	Answered time.Time `json:"answered,omitzero"` // by the app, to the last build that got an answer
	Opened   bool      `json:"opened,omitempty"`  // asked for by the member, not only by builds, which always ask for the start page
}

// picture reports whether the request was for a picture, by the Accept an <img> sends.
func (r Request) picture() bool { return strings.HasPrefix(r.Accept, "image/") }

// byNeed orders paths as a copy needs them: pictures after everything else, since a page
// opens without one but not without its script, and the most recently seen first.
func byNeed(a, b Request) int {
	switch {
	case a.picture() == b.picture():
		return b.Seen.Compare(a.Seen)
	case a.picture():
		return 1
	}
	return -1
}

// Manifest is a member's copy, as Ovenlight fetches it.
type Manifest struct {
	Version int             `json:"version"`
	Made    time.Time       `json:"made"`
	MaxAge  int64           `json:"maxAge,omitempty"` // how many seconds the phone may keep the copy, the store's limit when it was built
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

// Fetch asks the app for path as the member, under host, the name the copy is built under,
// with the Accept they sent.
type Fetch func(ctx context.Context, host, path, accept string) (*http.Response, error)

// member is one person's file: who they are, the paths they used and their last copy.
type member struct {
	UserID       string    `json:"userId"`
	Requests     []Request `json:"requests"`
	LastOpened   time.Time `json:"lastOpened,omitzero"` // when the member last asked the app for something themselves (see Opened)
	Manifest     *Manifest `json:"manifest,omitempty"`
	KeepList     int       `json:"keepList,omitempty"`    // the keepList of the last build that made a copy or found none, 0 for none yet or before connector 1.2.1
	RefusedSince time.Time `json:"refusedSince,omitzero"` // since the app first refused the start page, or led it to a sign-in, of late

	dirty    bool
	building chan struct{}      // closed when the build under way ends
	stop     context.CancelFunc // ends the build under way early
	pending  []string           // bodies the build under way wrote or found, which no copy names yet
	failed   error              // the last build's error, while it is recent (failedAt)
	failedAt time.Time
	heldAt   time.Time // when a build last held the copy (see held)
	host     string    // the name the build under way or the last one fetched through
	stale    bool      // the app was written to since the build under way or the last one began
	saved    *Manifest // the copy the member's file names, which a restart reads back
}

// Store holds one app's copies under dir: members/<SHA-256 of the user ID>.json, the
// bodies every member's copy shares in bodies/<SHA-256 of the body>, and made, the time the
// folder was first made (see Made).
type Store struct {
	dir string
	// root is opened on a folder above dir, whose path in it is name. Delete and collect,
	// which delete what nothing names, go through it, so a link or junction on the way that
	// leads out of root is refused, and nothing outside it is deleted.
	// writeBody and flush stay by dir's path: they write only files named by a hash.
	root *os.Root
	name string
	// Now is the clock, which tests set.
	Now func() time.Time

	files   sync.Mutex   // taken first: writing and deleting member files never interleave
	bodies  sync.RWMutex // taken next: shared to write a body, alone to collect or delete them
	making  sync.Mutex   // taken next, to write made
	mu      sync.Mutex
	members map[string]*member
	removed map[string]*Manifest // the copy each file Keep couldn't remove names, by member, until a Keep removes it
	loaded  bool
	made    time.Time // when the store found no folder, or what the folder's made says
	written bool      // the folder has made
	old     bool      // the folder is from before connector 1.2.1, which wrote no made
	unread  bool      // a member's file can't be read
	save    *time.Timer
	deleted bool
	maxAge  int64 // what SetMaxAge set
}

// stores is the one store for each folder in this process: two on one folder would each
// delete the bodies the other's builds wrote.
var stores = struct {
	sync.Mutex
	open map[string]*Store
}{open: map[string]*Store{}}

// Open returns the store in the folder name under base, which root is opened on, the same
// one each time until it's deleted. Nothing is read or written until it's used.
func Open(root *os.Root, base, name string) *Store {
	dir := filepath.Join(base, name)
	stores.Lock()
	defer stores.Unlock()
	if s := stores.open[dir]; s != nil {
		return s
	}
	s := newStore(root, name, dir)
	stores.open[dir] = s
	return s
}

// MadeIn is Made for the store in dir, for a reader that keeps none open.
func MadeIn(dir string) time.Time { return newStore(nil, "", dir).Made() }

// newStore's clock is the wall clock alone: Go compares two times that carry a monotonic
// reading by that reading, which stops while macOS or Linux sleeps, so a laptop's 30 days
// would otherwise be 30 days awake.
func newStore(root *os.Root, name, dir string) *Store {
	return &Store{dir: dir, root: root, name: filepath.Clean(name), Now: func() time.Time { return time.Now().Round(0) }, members: map[string]*member{}, removed: map[string]*Manifest{}}
}

// SetMaxAge sets the limit, in seconds, that each copy built from now carries, MaxAge
// when it's 0. A copy built under another is built again, not handed out.
func (s *Store) SetMaxAge(seconds int64) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.maxAge = seconds
}

// Keepable reports whether a GET the connector passed to the app belongs in the member's
// copy, its headers aside (see Withheld): one the app answered in full (any 2xx but a partial
// one, or a redirect), or confirmed with a 304, which the member's cache then holds. Not a
// stream or an upgrade, not one too long to keep, and not one whose query may carry a
// secret, since the paths are kept on disk to replay.
func Keepable(method string, u *url.URL, req http.Header, status int, resp http.Header) bool {
	switch {
	case method != http.MethodGet, req.Get("Range") != "", req.Get("Upgrade") != "":
		return false
	case !ownPath(u.Path), strings.HasPrefix(u.Path, "/__ovenlight/"):
		return false
	case len(u.RequestURI()) > maxPath, len(req.Get("Accept")) > maxAccept:
		return false
	case !keptStatus(status) && status != http.StatusNotModified, isStream(resp):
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

// Followed reports whether a browser follows a redirect with this status.
func Followed(status int) bool { return isRedirect(status) && keptStatus(status) }

// Withheld is why no copy keeps an answer with these headers, live or replayed, or "" when
// one may: one marked no-store, one served as a download (any Content-Disposition but
// inline, which a copy would show as a page at the app's address), or one that clears the
// site's data, which a copy never would.
func Withheld(h http.Header) string {
	switch {
	case noStore(h):
		return WhyNoStore
	case slices.ContainsFunc(h.Values("Content-Disposition"), func(v string) bool {
		kind, _, _ := strings.Cut(v, ";")
		kind = strings.TrimSpace(kind)
		return kind != "" && !strings.EqualFold(kind, "inline")
	}):
		return "answers as a download (Content-Disposition other than inline)"
	case slices.ContainsFunc(h.Values("Clear-Site-Data"), func(v string) bool { return strings.TrimSpace(v) != "" }):
		return "answers with Clear-Site-Data"
	}
	return ""
}

// noStore reports whether an answer says it must never be stored.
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

// secretParts are what the name of a query parameter that carries a credential holds,
// as apps name them after what they hold (invite_code, accessKey, X-Amz-Signature,
// sessionid, passcode), and secretNames the names too short to look for within others
// (sig within assignee or design), OAuth's state among them. An ordinary name that holds
// a part (author, keyword, zipcode) keeps its path out of copies too.
var (
	secretParts = []string{"key", "code", "auth", "sess", "pass", "signature", "cred", "token", "secret"}
	secretNames = []string{"state", "sig", "sid", "otp", "nonce", "ticket", "jwt", "pwd", "pin"}
)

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
		if slices.Contains(secretNames, name) || slices.ContainsFunc(secretParts, func(part string) bool { return strings.Contains(name, part) }) {
			return true
		}
	}
	return false
}

// Opened notes that the member asked the app for something themselves, whether their
// copy keeps it or not, unless their request has ended meanwhile (see Build), and reports
// whether they hadn't lately (see openedLately), so had no copy until now. The time moves
// at most once per seenEvery.
func (s *Store) Opened(ctx context.Context, userID string) (first bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if ctx.Err() != nil {
		return false
	}
	m := s.memberLocked(userID)
	if m == nil {
		return false
	}
	now := s.Now()
	first = !m.openedLately(now)
	if now.Sub(m.LastOpened) >= seenEvery {
		m.LastOpened = now
		s.changedLocked(m)
	}
	return first
}

// Record notes that the member got path (its query included) with the Accept they sent,
// unless their request has ended meanwhile (see Build).
func (s *Store) Record(ctx context.Context, userID, path, accept string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if ctx.Err() != nil {
		return
	}
	m := s.memberLocked(userID)
	if m == nil {
		return
	}
	now := s.Now()
	for i, r := range m.Requests {
		if r.Path != path {
			continue
		}
		// Only while nothing is dropped: at maxRequests, a time an hour old would rank a
		// path the start page asks for at each load below the ones it led to since.
		if r.Accept == accept && r.Opened && now.Sub(r.Seen) < seenEvery && len(m.Requests) < maxRequests {
			return
		}
		m.Requests[i].Accept, m.Requests[i].Seen, m.Requests[i].Opened = accept, now, true
		s.changedLocked(m)
		return
	}
	m.Requests = trim(append(m.Requests, Request{Path: path, Accept: accept, Seen: now, Opened: true}), now)
	s.changedLocked(m)
}

// Requests is the paths the member used, in byNeed's order, and when they last opened the app (see Opened).
func (s *Store) Requests(userID string) ([]Request, time.Time) {
	s.mu.Lock()
	defer s.mu.Unlock()
	m := s.memberLocked(userID)
	if m == nil {
		return nil, time.Time{}
	}
	return trim(slices.Clone(m.Requests), s.Now()), m.LastOpened
}

// SetRequests replaces the paths a member's builds ask for, and when they count as having
// opened the app: a member who never visits, such as someone invited, whose copy is built
// from another member's paths. Other paths make the copy stale, so the next Build asks
// for them.
func (s *Store) SetRequests(userID string, rs []Request, opened time.Time) {
	s.mu.Lock()
	defer s.mu.Unlock()
	m := s.memberLocked(userID)
	if m == nil || slices.Equal(m.Requests, rs) && m.LastOpened.Equal(opened) {
		return
	}
	before := requestPaths(m.Requests)
	m.Requests, m.LastOpened = trim(slices.Clone(rs), s.Now()), opened
	if !slices.Equal(before, requestPaths(m.Requests)) {
		m.stale = true
	}
	s.changedLocked(m)
}

// requestPaths are the requests' paths, sorted.
func requestPaths(rs []Request) []string {
	out := make([]string, len(rs))
	for i, r := range rs {
		out[i] = r.Path
	}
	slices.Sort(out)
	return out
}

// openedLately reports whether the member opened the app within requestTTL. One who
// hasn't has no copy, and Keep deletes what they had: the paths the app answers count as
// seen (see build), so the copies their phone keeps asking for would otherwise keep their
// paths, and the start page every build asks for, going.
func (m *member) openedLately(now time.Time) bool {
	return now.Sub(m.LastOpened) <= requestTTL
}

// Keeps reports whether the store keeps the member a copy that lands on host, as their
// next Build would find it with the app unchanged: they opened the app within requestTTL,
// and their last build made a copy (one that found none saved nil). It asks the app
// nothing, and the member's file outlasts a restart.
func (s *Store) Keeps(userID, host string) bool {
	man := s.Saved(userID)
	return man != nil && LandsInCopy(man.Entries, host)
}

// Saved is the member's copy as their last build made it, nil for none or once they
// haven't opened the app within requestTTL. It asks the app nothing, and makes no member.
func (s *Store) Saved(userID string) *Manifest {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.deleted {
		return nil
	}
	s.loadLocked()
	if m := s.members[userID]; m != nil && m.openedLately(s.Now()) {
		return m.Manifest
	}
	return nil
}

// Made is when the store began: when it first found no folder, which is before anyone's
// opening there and so before any copy of theirs went, long ago for a folder from before
// connector 1.2.1, which has no such time, and now for one whose time is ahead of the clock.
func (s *Store) Made() time.Time {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.madeLocked()
}

func (s *Store) madeLocked() time.Time {
	s.loadLocked()
	if now := s.Now(); s.made.After(now) {
		s.made, s.written = now, false
	}
	return s.made
}

// Lost reports whether the store's having no copy for the member says nothing about one that
// went to their phone at sent: no build has made them one or found none, Forget took none,
// and the store began since or can't read a member's file. It makes no member, as Keeps
// doesn't.
func (s *Store) Lost(userID string, sent time.Time) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	made := s.madeLocked()
	m := s.members[userID]
	return (m == nil || !m.settled()) && (s.unread || sent.Before(made))
}

// Awaits reports whether the member opened the app lately and waits on their first build.
// It makes no member, as Keeps doesn't.
func (s *Store) Awaits(userID string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.loadLocked()
	m := s.members[userID]
	return m != nil && !m.settled() && m.openedLately(s.Now())
}

// settled is whether a build has made the member a copy or found none, or Forget took it.
func (m *member) settled() bool { return m.KeepList > 0 || m.Manifest != nil }

// RefusalDue is whether the member's copy waits on a build to end it: the app has refused
// the start page they opened for refusalGrace, and since then no build has made a copy or
// failed, so their copy stands, made within the grace, however few builds asked. The next
// build asks the app, as none is fresh: it ends the copy, finds the start page answered
// again, or fails, and from then the caller's own waits govern. A clock set back during
// the grace or after it holds it until the clock is past the grace again, or, if the store
// settles the member while the clock is behind the refusal (see settle), only until a
// grace after that settle. Keep's sweep settles every member not mid-build, and the
// member's own next request, build or read of their requests may settle them sooner. It
// asks the app nothing, and makes no member.
func (s *Store) RefusalDue(userID string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.deleted {
		return false
	}
	s.loadLocked()
	m, now := s.members[userID], s.Now()
	if m == nil || m.Manifest == nil || m.RefusedSince.IsZero() || !m.openedLately(now) {
		return false
	}
	// Made is to the second, so the grace ends at the first whole second past it here: a
	// copy made before then came from a build begun within it.
	ends := m.RefusedSince.Add(refusalGrace - time.Nanosecond).Truncate(time.Second).Add(time.Second)
	return !now.Before(ends) && m.Manifest.Made.Before(ends) && !m.failedAt.After(ends) && !fresh(m.Manifest.Made, now) && !fresh(m.failedAt, now)
}

// settle moves the times noted while the clock ran ahead back to now, so they age from
// when it was set right. A copy made ahead becomes one made Fresh ago, so it isn't handed
// out as new, in a new manifest since a handler may still be writing the old one. A failed
// build's time does the same, so it isn't handed out as new either, nor left after the
// grace of a refusal settled with it (see RefusalDue). That time isn't saved, so moving it
// changes no file.
func (m *member) settle(now time.Time) bool {
	moved := false
	back := func(t *time.Time) {
		if t.After(now) {
			*t, moved = now, true
		}
	}
	back(&m.LastOpened)
	back(&m.RefusedSince)
	for i := range m.Requests {
		back(&m.Requests[i].Seen)
		back(&m.Requests[i].Answered)
	}
	if m.Manifest != nil && m.Manifest.Made.After(now) {
		stale := *m.Manifest
		stale.Made, moved = now.Add(-Fresh).UTC().Truncate(time.Second), true
		m.Manifest = &stale
	}
	if m.failedAt.After(now) {
		m.failedAt = now.Add(-Fresh)
	}
	return moved
}

func later(a, b time.Time) time.Time {
	if a.After(b) {
		return a
	}
	return b
}

// trim drops paths not seen for requestTTL, then, in byNeed's order, every query of a path
// past maxVariants, or maxPictures for a picture (the path without one isn't a query), and
// every path past maxRequests. The start page, which every build asks for anyway, goes only with age:
// whether the member opened it decides whether its refusal ends their copy (see replay).
func trim(rs []Request, now time.Time) []Request {
	rs = slices.DeleteFunc(rs, func(r Request) bool { return now.Sub(r.Seen) > requestTTL })
	slices.SortStableFunc(rs, byNeed)
	variants, n := map[string]int{}, 0
	return slices.DeleteFunc(rs, func(r Request) bool {
		if r.Path == "/" {
			return false
		}
		if base, _, query := strings.Cut(r.Path, "?"); query {
			most := maxVariants
			if r.picture() {
				most = maxPictures
			}
			if variants[base] >= most {
				return true
			}
			variants[base]++
		}
		n++
		return n > maxRequests
	})
}

// Build returns the member's copy: the last one if it was made, or held, within Fresh under
// the store's limit (see SetMaxAge) and no build since is under way or failed, as one after
// a write may be, else one made by asking the app, through fetch, for each path the member
// used. host is the app's name, which every fetch asks under and a redirect must stay on,
// and whoami is what the member's whoami answers. A build runs on its own, so one whose
// caller gives up still finishes for the next. One member's builds run one at a time, and a
// build that failed in the last minute answers with its error rather than asking the app
// again.
func (s *Store) Build(ctx context.Context, userID, host string, whoami any, fetch Fetch) (*Manifest, error) {
	who, err := json.Marshal(whoami)
	if err != nil {
		return nil, err
	}
	s.mu.Lock()
	// A caller already gone starts nothing. Removing a guest ends their requests before it
	// deletes their copies, so a request that outlived them can't make the copies again.
	if err := ctx.Err(); err != nil {
		s.mu.Unlock()
		return nil, err
	}
	m := s.memberLocked(userID)
	ran := false
	for {
		now, limit := s.Now(), cmp.Or(s.maxAge, MaxAge)
		switch {
		case m == nil || s.members[userID] != m:
			// Deleted, maybe while this waited: never made again from here.
			s.mu.Unlock()
			return nil, ErrNoCopy
		case !m.openedLately(now):
			s.mu.Unlock()
			return nil, ErrNoCopy
		case m.Manifest != nil && m.building == nil && m.failed == nil && !m.stale && m.host == host && m.Manifest.MaxAge == limit && (fresh(m.Manifest.Made, now) || fresh(m.heldAt, now)):
			man := m.Manifest
			s.mu.Unlock()
			return man, nil
		case m.building == nil && m.failed != nil && !m.stale && m.host == host && fresh(m.failedAt, now):
			err := m.failed
			s.mu.Unlock()
			return nil, err
		case ran && m.building == nil:
			// The build this call started, though a write since marked it stale: waiting for
			// another could go on while writes keep coming, and the write's own poke builds.
			man, err := m.Manifest, m.failed
			s.mu.Unlock()
			if err != nil {
				return nil, err
			}
			return man, nil
		case m.building == nil:
			ran = true
			run, stop := context.WithTimeout(context.Background(), buildTimeout)
			m.building, m.stop, m.failed, m.stale, m.host = make(chan struct{}), stop, nil, false, host
			prev := m.Manifest
			if m.KeepList != keepList {
				prev = nil // made under another keep-list: none of its answers is carried
			}
			go s.build(run, m, prev, m.RefusedSince, wanted(m.Requests, now), host, limit, who, fetch)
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

// Wrote marks every member's copy stale after a write through the app, so the next Build
// makes a new one rather than hand out one made before the write.
func (s *Store) Wrote() {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, m := range s.members {
		m.stale = true
	}
}

// fresh reports whether t was less than Fresh ago. A time ahead of now, from a clock set
// back since, wasn't: the next copy would wait for the clock to catch up.
func fresh(t, now time.Time) bool {
	age := now.Sub(t)
	return age >= 0 && age < Fresh
}

// build makes the member's copy and keeps it, unless the member was deleted meanwhile.
// The paths the app answered count as seen: the member's devices may take those answers
// from their cache, which never reaches the connector. A path kept from an earlier copy
// doesn't, so one that keeps failing drops out after requestTTL. A start page the app
// refuses takes the member's copy with it.
func (s *Store) build(ctx context.Context, m *member, prev *Manifest, refusedSince time.Time, requests []Request, host string, maxAge int64, who json.RawMessage, fetch Fetch) {
	got, err := s.replay(ctx, m, prev, refusedSince, requests, host, maxAge, who, fetch)
	s.mu.Lock()
	m.stop()
	close(m.building)
	m.building, m.stop, m.pending = nil, nil, nil
	if s.members[m.UserID] != m {
		// Deleted meanwhile, and what the build wrote went with them (writeBody).
		s.mu.Unlock()
		return
	}
	now, since := s.Now(), m.RefusedSince
	switch {
	case got.refused && m.RefusedSince.IsZero():
		m.RefusedSince = now
		s.changedLocked(m)
	case slices.Contains(got.answered, "/") && !m.RefusedSince.IsZero():
		m.RefusedSince = time.Time{}
		s.changedLocked(m)
	}
	switch {
	case errors.Is(err, ErrNoCopy):
		m.Manifest, m.KeepList = nil, keepList
		m.failed, m.failedAt = err, now
	case err != nil:
		m.failed, m.failedAt = err, now
		moved := !m.RefusedSince.Equal(since)
		s.mu.Unlock()
		if moved {
			s.Flush() // at once, so a restart doesn't start the grace over
		}
		return
	default:
		m.Manifest, m.KeepList = got.man, keepList
	}
	if got.held {
		m.heldAt = now
	} else {
		m.noteAnswers(got, now)
	}
	s.changedLocked(m)
	s.mu.Unlock()
	s.Flush()
	s.collect()
}

// noteAnswers updates the member's paths after a build that asked for them.
func (m *member) noteAnswers(got replayed, now time.Time) {
	m.Requests = slices.DeleteFunc(m.Requests, func(r Request) bool { return slices.Contains(got.dropped, r.Path) })
	// A browser takes cached answers without asking, so a path the app answers counts as
	// used when the member last opened the app, not when the copy was made: every path
	// drops out once the member stops opening the app, however often copies are made.
	visited := m.LastOpened
	for i, r := range m.Requests {
		if slices.Contains(got.answered, r.Path) {
			m.Requests[i].Seen, m.Requests[i].Answered = later(r.Seen, visited), now
		}
	}
	// The start page, always asked, and the files a build found named in it are kept like paths
	// the member used once answered, so their last answers age as any other does.
	for _, r := range got.found {
		if !slices.ContainsFunc(m.Requests, func(have Request) bool { return have.Path == r.Path }) {
			m.Requests = append(m.Requests, Request{Path: r.Path, Accept: r.Accept, Seen: now, Answered: now})
		}
	}
	m.Requests = trim(m.Requests, now)
}

// wanted is what a build asks for: the member's paths seen within requestTTL, in byNeed's
// order, with the start page always among them.
func wanted(rs []Request, now time.Time) []Request {
	rs = slices.DeleteFunc(slices.Clone(rs), func(r Request) bool { return !ownPath(r.Path) || now.Sub(r.Seen) > requestTTL })
	slices.SortStableFunc(rs, byNeed)
	if !slices.ContainsFunc(rs, func(r Request) bool { return r.Path == "/" }) {
		rs = append([]Request{{Path: "/", Accept: "text/html"}}, rs...)
	}
	return rs
}

// budget is how many bytes of bodies and kept headers a build may still keep, so bodies
// past maxCopy are never written, and how many bytes its manifest may still take, so the
// mailbox's relay never refuses one past its cap.
type budget struct {
	mu             sync.Mutex
	left, manifest int64
}

func (b *budget) take(e *Entry) bool {
	n, m := e.weight(), e.manifestSize()
	b.mu.Lock()
	defer b.mu.Unlock()
	if n > b.left || m > b.manifest {
		return false
	}
	b.left, b.manifest = b.left-n, b.manifest-m
	return true
}

// give hands back what take took for an answer the build doesn't keep after all.
func (b *budget) give(e *Entry) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.left, b.manifest = b.left+e.weight(), b.manifest+e.manifestSize()
}

func (b *budget) spent() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.left <= 0 || b.manifest <= int64(entryExtra)
}

// outcome is what asking the app for one path came to.
type outcome int

const (
	failed outcome = iota // no answer this time: a server error, a 408 or 429, none at all, or past the budget
	kept                  // an answer to keep
	gone                  // an answer a copy can't keep (another 4xx, no-store, a stream...): no longer worth asking
)

type result struct {
	outcome outcome
	status  int    // the answer's when gone, or 404 for one that is a page in place of a file
	entry   *Entry // when kept, or a failed path's last answer
}

// replayed is what a build got from the app.
type replayed struct {
	man      *Manifest
	held     bool      // man is the last copy, held (see held), and the paths stay as they were
	answered []string  // the paths the app answered
	found    []Request // those of them the member never asked for themselves: the start page, and files it names
	dropped  []string  // the paths no longer worth asking
	refused  bool      // the app refused the start page, or led it to a sign-in
}

// replay asks the app for every path, a few at a time, within maxCopy and maxManifest. A
// path that failed this time keeps its last answer, when the copy had one from the last
// requestTTL whose body is still on disk. A path that's gone doesn't, since the member may
// no longer be allowed it. A start page too large for the whole budget is gone too. The
// start page, once the member has opened it, is ErrNoCopy when it's gone and was already
// refusedSince refusalGrace ago, and otherwise keeps its last answer as if it had failed,
// which it reports as refused, as do the paths gone with it, since the refusal may be a
// moment's. A build with nothing new and something
// failed, or without the start page the member opened, not even its last answer, is
// ErrUnavailable, or ErrNoAnswer when no request got a response, or ErrNoStartPage when
// the app answered but not with the start page, so the member's last copy stays: no
// phone shows a copy without its start page, so one would leave the phone the copy it
// holds.
//
// A start page the member opened that redirects to one asking for a password counts as
// refused, and no copy is made meanwhile, since what the app shows is its sign-in. Only the
// start page decides: a 401 elsewhere may be one page's own PIN, so that path alone goes.
//
// A script or style sheet the page a phone opens names, and didn't in the last copy, as after
// a new build of the app, is asked for too, though no device of the member's did yet. While
// one is missing, the last copy may be held in place of the new one (see held).
func (s *Store) replay(ctx context.Context, m *member, prev *Manifest, refusedSince time.Time, requests []Request, host string,
	maxAge int64, whoami json.RawMessage, fetch Fetch) (got replayed, err error) {
	b := &budget{left: maxCopy, manifest: maxManifest - int64(len(whoami))}
	var heard atomic.Bool
	ask := fetch
	fetch = func(ctx context.Context, host, path, accept string) (*http.Response, error) {
		resp, err := ask(ctx, host, path, accept)
		if err == nil {
			heard.Store(true)
		}
		return resp, err
	}
	last := map[string]Entry{}
	if prev != nil {
		for _, e := range prev.Entries {
			last[e.Path] = e
		}
	}
	// keep is what the copy keeps of an answer or a failure, in turn: an answer past the
	// budget, or whose body can't be written, failed, and a failed request keeps its last
	// answer, if it's recent enough, its body is still on disk and the budget holds it.
	now := s.Now()
	keep := func(i int, res result, body []byte) result {
		if res.outcome == kept && !b.take(res.entry) {
			res = result{outcome: failed}
		} else if res.outcome == kept && s.writeBody(m, res.entry.Body, body) != nil {
			b.give(res.entry)
			res = result{outcome: failed}
		}
		if e, ok := last[requests[i].Path]; res.outcome == failed && ok && now.Sub(requests[i].Answered) <= requestTTL {
			if _, err := os.Stat(filepath.Join(s.dir, "bodies", e.Body)); err == nil && b.take(&e) {
				res.entry = &e
			}
		}
		return res
	}
	refusal := func() error {
		if !refusedSince.IsZero() && s.Now().Sub(refusedSince) >= refusalGrace {
			return ErrNoCopy
		}
		return ErrNoStartPage
	}
	askNow := func(i int) (res result, body []byte) {
		if !b.spent() {
			res, body = fetchOne(ctx, requests[i], host, fetch)
		}
		if res.outcome == gone && got.refused {
			res = result{outcome: failed}
		}
		return res, body
	}
	var results []result
	// The first of requests are asked alone, each once the one before it is kept or not.
	front := 0
	toFront := func(path string) bool {
		i := slices.IndexFunc(requests[front:], func(r Request) bool { return r.Path == path })
		if i < 0 {
			return false
		}
		r := requests[front+i]
		copy(requests[front+1:], requests[front:front+i])
		requests[front] = r
		front++
		return true
	}
	// The start page goes first, answer or last answer, so the budget never runs out on it: a
	// copy without its start page is never shown.
	toFront("/")
	res, body := fetchOne(ctx, requests[0], host, fetch)
	if res.outcome == kept && (res.entry.weight() > b.left || res.entry.manifestSize() > b.manifest) {
		res = result{outcome: gone} // past the whole budget, no copy can keep it
	}
	switch {
	case res.outcome == gone && !requests[0].Opened:
		// Never opened: this member's start page is elsewhere, and / goes like any path.
	case res.outcome == gone && refusal() == ErrNoCopy:
		return replayed{refused: true}, ErrNoCopy
	case res.outcome == gone:
		// Refused only now, perhaps for a moment, as while a build tool empties its folder.
		got.refused = true
		res = result{outcome: failed}
	}
	results = append(results, keep(0, res, body))
	// Then where it redirects, which a phone shows in its place.
	for e := results[0].entry; e != nil && toFront(e.leadsTo(host)); e = results[front-1].entry {
		res, body := askNow(front - 1)
		if requests[0].Opened && res.outcome == kept && !isRedirect(res.entry.Status) && AsksPassword(requests[front-1].Path, body) {
			return replayed{refused: true}, refusal()
		}
		results = append(results, keep(front-1, res, body))
	}
	// Then the files that page names, which it opens blank without, even one the member never
	// asked for when the last copy's page didn't name it.
	var files, before []Request
	whole := false
	if prev != nil {
		var page Entry
		if page, whole = landing(prev.Entries, host); whole {
			before = s.filesOf(&page, host)
		}
	}
	if page := results[front-1].entry; page != nil {
		files = s.filesOf(page, host)
	}
	isFile := func(path string) bool { return names(files, path) }
	ordered := slices.Clone(requests[:front])
	for _, f := range files {
		if i := slices.IndexFunc(requests, func(r Request) bool { return r.Path == f.Path }); i >= front {
			ordered = append(ordered, requests[i])
		} else if i < 0 && whole && !names(before, f.Path) {
			ordered = append(ordered, f)
		}
	}
	for _, r := range requests[front:] {
		if !isFile(r.Path) {
			ordered = append(ordered, r)
		}
	}
	requests = ordered[:min(len(ordered), maxRequests+1)]
	results = append(results, make([]result, len(requests)-front)...)
	// The rest are asked a few at a time, in order, and each waits for the one before to be
	// kept or not: the first paths that fit are kept, in wanted's order, the same ones while the
	// app doesn't change, and each request holds at most one body while it waits.
	next := make(chan int)
	go func() {
		defer close(next)
		for i := front; i < len(requests); i++ {
			next <- i
		}
	}()
	decided := make([]chan struct{}, len(requests))
	for i := range decided {
		decided[i] = make(chan struct{})
	}
	close(decided[front-1])
	var wg sync.WaitGroup
	for range parallel {
		wg.Go(func() {
			for i := range next {
				res, body := askNow(i)
				if res.outcome == kept && isFile(requests[i].Path) && inPlaceOfAFile(res.entry, body, results[:front], host) {
					res = result{outcome: gone, status: http.StatusNotFound}
				}
				<-decided[i-1]
				results[i] = keep(i, res, body)
				close(decided[i])
			}
		})
	}
	wg.Wait()

	man := &Manifest{Version: Version, Made: now.UTC().Truncate(time.Second), MaxAge: maxAge, Whoami: whoami, Entries: []Entry{}}
	missed := false
	for i, res := range results {
		r := requests[i]
		switch res.outcome {
		case kept:
			got.answered = append(got.answered, r.Path)
			if r.Seen.IsZero() {
				got.found = append(got.found, r)
			}
			man.Entries = append(man.Entries, *res.entry)
		case gone:
			got.dropped = append(got.dropped, r.Path)
		case failed:
			missed = true
			if res.entry != nil {
				man.Entries = append(man.Entries, *res.entry)
			}
		}
	}
	noStart := requests[0].Opened && results[0].entry == nil
	if len(got.answered) == 0 && missed || noStart {
		switch {
		case !heard.Load():
			return replayed{refused: got.refused}, ErrNoAnswer
		case noStart && (got.refused || len(got.answered) > 0):
			return replayed{refused: got.refused}, ErrNoStartPage
		}
		return replayed{refused: got.refused}, ErrUnavailable
	}
	slices.SortFunc(man.Entries, func(a, b Entry) int { return strings.Compare(a.Path, b.Path) })
	got.man = man
	// A start page still refused or failing after a refusal ends the copy in time, not holds it.
	if !got.refused && (results[0].outcome == kept || refusedSince.IsZero()) && whole && s.held(prev, before, files, requests, results, man) {
		last := *prev
		last.MaxAge, last.Whoami = maxAge, whoami
		got.man, got.held = &last, true
	}
	return got, nil
}

// held reports whether prev, the member's last copy, stays in place of man, the one a build
// just made, for heldFor at most, as while a new build of the app is half in place: man
// would open blank and prev opens whole. before and files are the scripts and style sheets
// their pages name. Either the app no longer gives one prev holds, or it doesn't give a new
// one and the page dropped one prev holds. Any other link that leads nowhere holds nothing.
// Never when the app answered any path with a 403, since the member may have lost access, nor
// when it refuses, or now redirects, anything else prev holds, which may be the member's no
// more: only a script, style sheet or font goes missing with a build.
func (s *Store) held(prev *Manifest, before, files, requests []Request, results []result, man *Manifest) bool {
	if man.Made.Sub(prev.Made) > min(heldFor, time.Duration(man.MaxAge)*time.Second) {
		return false
	}
	had := map[string]Entry{}
	for _, e := range prev.Entries {
		had[e.Path] = e
	}
	lost, lacks := false, false
	for i, res := range results {
		path := requests[i].Path
		e, hadIt := had[path]
		missing := res.status == http.StatusNotFound || res.status == http.StatusGone
		switch {
		case res.outcome == gone && res.status == http.StatusForbidden,
			res.outcome == gone && hadIt && !(missing && e.isBuilt()),
			hadIt && !e.isBuilt() && !isRedirect(e.Status) && res.entry != nil && isRedirect(res.entry.Status):
			return false
		case res.entry != nil || !missing && res.outcome != failed || !names(files, path):
		case hadIt:
			lost = true
		case !names(before, path):
			lacks = true
		}
	}
	dropped := slices.ContainsFunc(before, func(f Request) bool { _, hadIt := had[f.Path]; return hadIt && !names(files, f.Path) })
	return (lost || lacks && dropped) && !slices.ContainsFunc(prev.Entries, func(e Entry) bool {
		_, err := os.Stat(filepath.Join(s.dir, "bodies", e.Body))
		return err != nil
	})
}

// names reports whether path is among files.
func names(files []Request, path string) bool {
	return slices.ContainsFunc(files, func(f Request) bool { return f.Path == path })
}

// isBuilt reports whether an answer is a script, style sheet or font by its declared type.
func (e *Entry) isBuilt() bool {
	kind, _, _ := mime.ParseMediaType(e.Headers["Content-Type"])
	return kind == "text/css" || strings.HasPrefix(kind, "font/") || strings.HasSuffix(kind, "/javascript") || strings.HasSuffix(kind, "/x-javascript")
}

// filesOf is the scripts, style sheets and modulepreload links on host that a kept page
// names, as a browser would ask for them. Files that a script loads aren't among them.
func (s *Store) filesOf(page *Entry, host string) (files []Request) {
	body, err := os.ReadFile(filepath.Join(s.dir, "bodies", page.Body))
	base, baseErr := url.Parse("https://" + host + page.Path)
	if err != nil || baseErr != nil {
		return nil
	}
	based := false // only a page's first <base href> counts
	for z := html.NewTokenizer(bytes.NewReader(body)); len(files) < maxRequests; {
		switch z.Next() {
		case html.ErrorToken:
			return files
		case html.StartTagToken, html.SelfClosingTagToken:
		default:
			continue
		}
		tag, attrs := z.Token(), map[string]string{}
		for _, a := range tag.Attr {
			if _, ok := attrs[a.Key]; !ok {
				attrs[a.Key] = strings.TrimSpace(a.Val)
			}
		}
		rel := strings.Fields(strings.ToLower(attrs["rel"]))
		ref, accept := attrs["href"], "*/*"
		switch {
		case tag.Data == "base" && ref != "" && !based:
			if u, err := base.Parse(ref); err == nil {
				base, based = u, true
			}
			continue
		case tag.Data == "script":
			ref = attrs["src"]
		case tag.Data == "link" && slices.Contains(rel, "stylesheet"):
			accept = "text/css,*/*;q=0.1"
		case tag.Data == "link" && slices.Contains(rel, "modulepreload"):
		default:
			continue
		}
		u, err := base.Parse(ref)
		if ref == "" || err != nil || !sameOrigin(page.Path, u.String(), host) {
			continue
		}
		u.Fragment = ""
		if path := u.RequestURI(); Keepable(http.MethodGet, u, nil, http.StatusOK, nil) && !slices.ContainsFunc(files, func(f Request) bool { return f.Path == path }) {
			files = append(files, Request{Path: path, Accept: accept})
		}
	}
	return files
}

// inPlaceOfAFile reports whether an answer for a script or style sheet is a page instead,
// as from an app that answers every address it doesn't know with its start page, or a
// redirect to it. opening is the answers a phone opens the app through.
func inPlaceOfAFile(e *Entry, body []byte, opening []result, host string) bool {
	if slices.ContainsFunc(opening, func(res result) bool {
		return res.entry != nil && (isRedirect(e.Status) && e.leadsTo(host) == res.entry.Path || e.Size > 0 && e.Body == res.entry.Body)
	}) {
		return true
	}
	// A browser runs a script whatever its declared type, so the body must look like a page too.
	kind, _, _ := mime.ParseMediaType(e.Headers["Content-Type"])
	return !isRedirect(e.Status) && (kind == "" || kind == "text/html") &&
		strings.HasPrefix(http.DetectContentType(bytes.TrimPrefix(body, []byte("\ufeff"))), "text/html")
}

// LandsInCopy reports whether the redirects of a copy's start page, when it holds one,
// end on a page it holds on host. One that doesn't is only a dead end, so it's no copy.
func LandsInCopy(entries []Entry, host string) bool {
	_, ok := landing(entries, host)
	return ok || !slices.ContainsFunc(entries, func(e Entry) bool { return e.Path == "/" })
}

// landing is the page the redirects of a copy's start page end on, if the copy holds it.
func landing(entries []Entry, host string) (Entry, bool) {
	held := map[string]Entry{}
	for _, e := range entries {
		held[e.Path] = e
	}
	e, ok := held["/"]
	for hops := 0; ok && isRedirect(e.Status); hops++ {
		if hops == len(entries) {
			return Entry{}, false
		}
		e, ok = held[e.leadsTo(host)]
	}
	return e, ok
}

// leadsTo is the path on host a redirect leads to, or "" for an answer that isn't one or
// leads out of the app.
func (e *Entry) leadsTo(host string) string {
	base, err := url.Parse(e.Path)
	loc, locErr := url.Parse(e.Headers["Location"])
	if !isRedirect(e.Status) || err != nil || locErr != nil || !sameOrigin(e.Path, e.Headers["Location"], host) {
		return ""
	}
	return base.ResolveReference(loc).RequestURI()
}

// passwordField matches a password input, with the text of a label right before it, and
// fieldName what an input says it's for.
var (
	passwordField = regexp.MustCompile(`(?i)(?:<label\b[^>]*>([^<]*)(?:</label>\s*)?)?<input\b([^>]*\btype\s*=\s*["']?password\b[^>]*)`)
	fieldName     = regexp.MustCompile(`(?i)\s(?:name|id|placeholder|aria-label)\s*=\s*("[^"]*"|'[^']*'|[^\s"'>]+)`)
)

// IsSignIn reports whether an address on an app looks like its sign-in page's.
func IsSignIn(path string) bool {
	path, _, _ = strings.Cut(strings.ToLower(path), "?")
	return strings.Contains(path, "login") || strings.Contains(path, "signin") ||
		strings.Contains(path, "sign-in") || strings.Contains(path, "sign_in")
}

// AsksPassword reports whether the page at path has a field for a password. One that hides a
// key or token, as an app's own settings do, says so and isn't one, except on a sign-in page.
func AsksPassword(path string, page []byte) bool {
	return slices.ContainsFunc(passwordField.FindAllSubmatch(page, -1), func(field [][]byte) bool {
		says := string(field[1])
		for _, name := range fieldName.FindAllSubmatch(field[2], -1) {
			says += " " + string(name[1])
		}
		says = strings.ToLower(says)
		return IsSignIn(path) || strings.Contains(says, "pass") || !strings.Contains(says, "key") && !strings.Contains(says, "token")
	})
}

// fetchOne asks the app for one path, and returns the body of an answer to keep, which
// replay keeps or not in turn.
func fetchOne(ctx context.Context, r Request, host string, fetch Fetch) (result, []byte) {
	ctx, cancel := context.WithTimeout(ctx, fetchTimeout)
	defer cancel()
	resp, err := fetch(ctx, host, r.Path, r.Accept)
	if err != nil {
		return result{outcome: failed}, nil
	}
	defer resp.Body.Close()
	// A 408 or 429 is the app busy, not refusing: a build asks for many paths at once.
	if resp.StatusCode >= 500 || resp.StatusCode == http.StatusRequestTimeout || resp.StatusCode == http.StatusTooManyRequests {
		return result{outcome: failed}, nil
	}
	if Unkept(r.Path, resp.StatusCode, resp.Header, host, 0) != "" { // before reading a body, since a stream's never ends
		return result{outcome: gone, status: resp.StatusCode}, nil
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, MaxBody+1))
	switch {
	case err != nil:
		return result{outcome: failed}, nil
	case Unkept(r.Path, resp.StatusCode, resp.Header, host, len(body)) != "":
		return result{outcome: gone, status: resp.StatusCode}, nil
	}
	sum := sha256.Sum256(body)
	e := &Entry{Path: r.Path, Status: resp.StatusCode, Headers: keptHeaders(resp), Body: hex.EncodeToString(sum[:]), Size: int64(len(body))}
	return result{outcome: kept, entry: e}, body
}

// weight is what an entry takes of its copy's budget: its body and its kept headers.
func (e *Entry) weight() int64 {
	n := e.Size
	for name, value := range e.Headers {
		n += int64(len(name) + len(value))
	}
	return n
}

// manifestSize is what an entry takes of its copy's manifest as the mailbox writes it: its
// JSON, the comma before the next, and entryExtra.
func (e *Entry) manifestSize() int64 {
	data, _ := push.Marshal(e)
	return int64(len(data) + 1 + entryExtra)
}

// copiedHeaders are the response headers a copy keeps: what the body is, and the security
// headers the app chose. Cookies, caching and transfer headers are left out.
var copiedHeaders = []string{"Content-Type", "Content-Language", "Content-Security-Policy", "X-Content-Type-Options",
	"X-Frame-Options", "Referrer-Policy", "Permissions-Policy", "Cross-Origin-Opener-Policy",
	"Cross-Origin-Embedder-Policy", "Cross-Origin-Resource-Policy"}

// keptHeaders picks the headers a copy keeps, and a redirect's Location.
func keptHeaders(resp *http.Response) map[string]string {
	h := map[string]string{}
	for _, name := range copiedHeaders {
		if vs := resp.Header.Values(name); len(vs) > 0 {
			h[name] = strings.Join(vs, ", ")
		}
	}
	if isRedirect(resp.StatusCode) {
		h["Location"] = resp.Header.Get("Location")
	}
	return h
}

// WhyNoStore is what Unkept says of an answer marked no-store.
const WhyNoStore = "answers with Cache-Control: no-store"

// Unkept is why no copy keeps the app's answer to a GET of from on host, the app's name,
// with size bytes of body (0 before it's read), or "" when one can: one that isn't in full (a
// 2xx but a partial one) or a 301, 302, 303, 307 or 308 redirect, one Withheld refuses, one
// whose body is still encoded (Go's client asks for gzip, and undoes only gzip and only on
// a body, so an empty answer keeps its Content-Encoding), a stream,
// one over MaxBody, and a redirect off the app's own host, with a query that may
// hold a secret, or with a fragment, where a token can come too (as OAuth's implicit flow
// puts it). It completes a sentence about the page, as check says it.
func Unkept(from string, status int, h http.Header, host string, size int) string {
	why := Withheld(h)
	switch {
	case !keptStatus(status):
		return fmt.Sprintf("answers with status %d", status)
	case why != "":
		return why
	case size > 0 && slices.ContainsFunc(strings.Split(strings.Join(h.Values("Content-Encoding"), ","), ","), func(c string) bool {
		c = strings.TrimSpace(c)
		return c != "" && !strings.EqualFold(c, "identity")
	}):
		return "answers in an encoding the connector didn't ask for (Content-Encoding)"
	case isStream(h):
		return "answers with a stream (text/event-stream)"
	case size > MaxBody:
		return "is over 8 MB"
	case !isRedirect(status):
		return ""
	}
	loc := h.Get("Location")
	u, err := url.Parse(loc)
	switch {
	case !sameOrigin(from, loc, host) || err != nil:
		return "redirects with a Location that isn't a path on the app"
	case secretQuery(u.RawQuery):
		return "redirects with a query that may hold a secret"
	case strings.Contains(loc, "#"):
		return "redirects with a fragment (#) in its Location"
	}
	return ""
}

// sameOrigin reports whether a Location that from answered with stays on https://host: a
// path, or a full URL with that host, to a path a copy may hold (ownPath, resolved against
// from as a browser does). A browser reads a backslash as a slash, so one is never
// same-origin.
func sameOrigin(from, loc, host string) bool {
	base, baseErr := url.Parse(from)
	u, err := url.Parse(loc)
	if err != nil || baseErr != nil || loc == "" || strings.Contains(loc, `\`) {
		return false
	}
	if p := base.ResolveReference(u).Path; p != "" && !ownPath(p) {
		return false
	}
	if u.Scheme == "" && u.Host == "" {
		return !strings.HasPrefix(loc, "//")
	}
	return strings.EqualFold(u.Scheme, "https") && strings.EqualFold(u.Host, host)
}

// writeBody keeps a body under its hash for the member's build under way, which collect
// spares until the build ends. One already there is kept as it is.
func (s *Store) writeBody(m *member, hash string, body []byte) error {
	s.bodies.RLock()
	defer s.bodies.RUnlock()
	s.mu.Lock()
	if s.members[m.UserID] != m {
		s.mu.Unlock()
		return errDeleted
	}
	m.pending = append(m.pending, hash)
	s.mu.Unlock()
	if err := s.begin(); err != nil {
		return err
	}
	path := filepath.Join(s.dir, "bodies", hash)
	if _, err := os.Stat(path); err == nil {
		return nil
	}
	return writeFile(path, body)
}

// begin writes made before anything else goes in a new folder, or in one deleted since.
func (s *Store) begin() error {
	s.making.Lock()
	defer s.making.Unlock()
	s.mu.Lock()
	made, written, old, now := s.madeLocked(), s.written, s.old, s.Now()
	s.mu.Unlock()
	path := filepath.Join(s.dir, "made")
	if old && s.holdsAnything() {
		return nil
	}
	if old || written {
		if _, err := os.Stat(path); err == nil {
			return nil
		}
		made = now
	}
	if err := jsonfile.WriteFile(path, []byte(made.Format(time.RFC3339Nano)+"\n")); err != nil {
		return err
	}
	s.mu.Lock()
	s.made, s.written, s.old = made, true, false
	s.mu.Unlock()
	return nil
}

// writeFile writes a body and writeMember a member's file: jsonfile.WriteFile, which tests
// replace to fail a write. removeMember is jsonfile.Remove, likewise.
var writeFile, writeMember, removeMember = jsonfile.WriteFile, jsonfile.WriteFile, jsonfile.Remove

// Body returns where the body with this hash is kept, if the member opened the app within
// requestTTL, as Build and Keeps ask, and their current copy names it: no member fetches
// another's answers by guessing their hash. It makes no member, as Keeps doesn't.
func (s *Store) Body(userID, hash string) (string, bool) {
	if !isHash(hash) {
		return "", false
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	s.loadLocked()
	m := s.members[userID]
	if s.deleted || m == nil || !m.openedLately(s.Now()) || m.Manifest == nil || !slices.ContainsFunc(m.Manifest.Entries, func(e Entry) bool { return e.Body == hash }) {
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

// Keep deletes the copies of every member keep doesn't name. A build under way for one
// stops, and keeps nothing. It also ages the others, whose devices may never ask again:
// a member who hasn't opened the app for requestTTL goes, and of the rest, the paths not
// seen for requestTTL and a copy made longer ago. A member whose build is under way is in
// use, and left as it is. A member file it can't remove keeps its copy's bodies, and the
// next Keep tries again.
func (s *Store) Keep(keep func(userID string) bool) {
	s.files.Lock()
	s.mu.Lock()
	s.loadLocked()
	now := s.Now()
	var gone []string
	aged := false
	for id, m := range s.members {
		if m.building == nil {
			if m.settle(now) {
				s.changedLocked(m)
			}
			n := len(m.Requests)
			if m.Requests = trim(m.Requests, now); len(m.Requests) < n {
				s.changedLocked(m)
			}
			if m.Manifest != nil && now.Sub(m.Manifest.Made) > requestTTL {
				m.Manifest, aged = nil, true
				s.changedLocked(m)
			}
		}
		if keep(id) && (m.building != nil || m.openedLately(now) || m.forgotten()) {
			continue
		}
		gone = append(gone, id)
		delete(s.members, id)
		s.removed[id] = m.saved
		if m.stop != nil {
			m.stop()
		}
	}
	for id := range s.removed {
		if err := removeMember(s.memberPath(id)); err == nil || errors.Is(err, fs.ErrNotExist) {
			delete(s.removed, id)
		}
	}
	s.mu.Unlock()
	s.files.Unlock()
	if len(gone) > 0 || aged {
		s.Flush() // first, as a build does, so no saved copy names a body that's gone
		s.collect()
	}
}

// Forget deletes the member's copy and paths, as Keep does, but keeps whether they opened
// the start page and since when the app refuses it, which decide whether the copy their
// phones hold goes (see replay). That record may be the moved device's alone (all of the
// member's was, when it was their only device), so it tells their other devices at most
// that one of theirs opened the start page, and when. They have no copy until they open
// the app again. The member's file is replaced in one write, so a crash leaves the old
// one or the new one, and a build under way keeps nothing. It returns the error of that
// write, or of removing the file, which leaves the old one on disk until a later save.
func (s *Store) Forget(userID string) error {
	s.mu.Lock()
	s.loadLocked()
	m := s.members[userID]
	i := -1
	if m != nil {
		i = slices.IndexFunc(m.Requests, func(r Request) bool { return r.Path == "/" && r.Opened })
	}
	if i < 0 {
		s.mu.Unlock()
		s.Keep(func(id string) bool { return id != userID })
		s.files.Lock()
		defer s.files.Unlock()
		s.mu.Lock()
		defer s.mu.Unlock()
		if _, left := s.removed[userID]; !left {
			return nil
		}
		err := removeMember(s.memberPath(userID)) // again, for its error
		if err == nil || errors.Is(err, fs.ErrNotExist) {
			delete(s.removed, userID)
			return nil
		}
		return err
	}
	r := m.Requests[i]
	if m.stop != nil {
		m.stop()
	}
	// The old member's saved copy stays named until the new file replaces it (see collect).
	f := &member{UserID: userID, Requests: []Request{{Path: "/", Accept: r.Accept, Seen: r.Seen, Opened: true}},
		KeepList: keepList, RefusedSince: m.RefusedSince, saved: m.saved}
	s.members[userID] = f
	s.changedLocked(f)
	s.mu.Unlock()
	err := s.flush(userID)
	s.collect()
	return err
}

// forgotten is a member Forget left only their start page's record, who hasn't opened the
// app since: Keep keeps them, as it doesn't a member who hasn't opened the app lately,
// until the record ages out (see trim). So is a member whose only record is a 2xx GET of /
// that no app page sent (Ovenlight's own, or a script's through the proxy), harmlessly,
// since they have no copy.
func (m *member) forgotten() bool {
	return m.LastOpened.IsZero() && len(m.Requests) == 1 && m.Requests[0].Path == "/" && m.Requests[0].Opened
}

// Delete removes every copy of the app, for good: the app was unpublished.
func (s *Store) Delete() error {
	s.stop()
	defer s.files.Unlock()
	defer s.bodies.Unlock()
	return s.root.RemoveAll(s.name)
}

// CloseForTests stops the store as Delete does and leaves its files, as a process's exit
// leaves them, so a test can open the folder again for a restart. It panics outside a test
// binary.
func (s *Store) CloseForTests() {
	if !testing.Testing() {
		panic("copies.CloseForTests called outside a test binary")
	}
	s.stop()
	s.bodies.Unlock()
	s.files.Unlock()
}

// stop drops the store from the process's cache and stops it for good: no member builds,
// saves or collects again. It returns holding the file and body locks, so no writer is
// mid-write.
func (s *Store) stop() {
	stores.Lock()
	if stores.open[s.dir] == s {
		delete(stores.open, s.dir)
	}
	stores.Unlock()
	s.files.Lock()
	s.mu.Lock()
	s.deleted = true
	for _, m := range s.members {
		if m.stop != nil {
			m.stop()
		}
	}
	s.members = map[string]*member{}
	if s.save != nil {
		s.save.Stop()
		s.save = nil
	}
	s.mu.Unlock()
	s.bodies.Lock()
}

// Flush saves the members whose paths or copy changed. One that can't be saved is tried
// again at the next save.
func (s *Store) Flush() { s.flush("") }

// flush is Flush, returning the error of writing userID's file, if any.
func (s *Store) flush(userID string) (failed error) {
	s.files.Lock()
	defer s.files.Unlock()
	s.mu.Lock()
	if s.save != nil {
		s.save.Stop()
		s.save = nil
	}
	var changed []*member
	var data [][]byte
	var mans []*Manifest
	for _, m := range s.members {
		if !m.dirty {
			continue
		}
		if b, err := json.Marshal(m); err == nil {
			m.dirty = false
			changed, data, mans = append(changed, m), append(data, b), append(mans, m.Manifest)
		}
	}
	s.mu.Unlock()
	var began error
	if len(changed) > 0 {
		began = s.begin()
	}
	for i, m := range changed {
		err := began
		if err == nil {
			err = writeMember(s.memberPath(m.UserID), data[i])
		}
		s.mu.Lock()
		if err != nil {
			s.changedLocked(m)
		} else {
			m.saved = mans[i]
		}
		s.mu.Unlock()
		if err != nil && m.UserID == userID {
			failed = err
		}
	}
	return failed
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

// memberLocked is the member's record, made if new and settled (see settle), or nil once
// the store is deleted.
func (s *Store) memberLocked(userID string) *member {
	if s.deleted {
		return nil
	}
	s.loadLocked()
	m := s.members[userID]
	if m == nil {
		m = &member{UserID: userID, saved: s.removed[userID]} // the file Keep couldn't remove is theirs again
		delete(s.removed, userID)
		s.members[userID] = m
	}
	if m.settle(s.Now()) {
		s.changedLocked(m)
	}
	return m
}

// loadLocked reads when the store began and every member's file, once. A file that can't be
// read is skipped: its member starts over.
func (s *Store) loadLocked() {
	if s.loaded {
		return
	}
	s.loaded = true
	data, err := jsonfile.ReadFile(filepath.Join(s.dir, "made"))
	s.old = errors.Is(err, fs.ErrNotExist) && s.holdsAnything()
	if s.written = err == nil && s.made.UnmarshalText(bytes.TrimSpace(data)) == nil; !s.written && !s.old {
		s.made = s.Now()
	}
	files, _ := filepath.Glob(filepath.Join(s.dir, "members", "*.json"))
	for _, f := range files {
		data, err := jsonfile.ReadFile(f)
		var m member
		if err != nil || json.Unmarshal(data, &m) != nil || m.UserID == "" || s.memberPath(m.UserID) != f {
			s.unread = true
			continue
		}
		m.saved = m.Manifest
		s.members[m.UserID] = &m
	}
}

// holdsAnything is whether the folder holds members or bodies.
func (s *Store) holdsAnything() bool {
	for _, sub := range []string{"members", "bodies"} {
		if _, err := os.Stat(filepath.Join(s.dir, sub)); err == nil {
			return true
		}
	}
	return false
}

// collect deletes the bodies no member's copy names, in memory or in their file (one Keep
// couldn't remove included), and no member's build under way wrote, and the temporary
// member files a crash left mid-write. No body or member file is written meanwhile.
func (s *Store) collect() {
	s.files.Lock()
	defer s.files.Unlock()
	s.bodies.Lock()
	defer s.bodies.Unlock()
	s.mu.Lock()
	if s.deleted {
		s.mu.Unlock()
		return
	}
	s.loadLocked()
	named := map[string]bool{}
	mans := slices.Collect(maps.Values(s.removed))
	for _, m := range s.members {
		for _, hash := range m.pending {
			named[hash] = true
		}
		mans = append(mans, m.Manifest, m.saved)
	}
	for _, man := range mans {
		if man == nil {
			continue
		}
		for _, e := range man.Entries {
			named[e.Body] = true
		}
	}
	s.mu.Unlock()
	s.removeIn("bodies", func(name string) bool { return !named[name] })
	s.removeIn("members", func(name string) bool { return strings.HasPrefix(name, ".") })
}

// removeIn removes what gone picks in the store's folder sub, through the root: a link or
// junction at the folder or above it that leads out of the root is refused and logged, and
// nothing outside the root is deleted. A file that
// can't be removed now is picked again at the next collect.
func (s *Store) removeIn(sub string, gone func(name string) bool) {
	dir := filepath.Join(s.name, sub)
	f, err := s.root.Open(dir)
	if err != nil {
		if !errors.Is(err, fs.ErrNotExist) {
			log.Printf("left the Keep Warm copies folder %s as it is and deleted nothing in it: %v", filepath.Join(s.dir, sub), err)
		}
		return
	}
	entries, _ := f.ReadDir(-1)
	f.Close()
	for _, e := range entries {
		if gone(e.Name()) {
			s.root.Remove(filepath.Join(dir, e.Name()))
		}
	}
}
