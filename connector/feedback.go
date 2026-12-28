package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"image/color"
	"image/png"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
)

const (
	maxScreenshot    = 5 << 20         // decoded PNG
	maxNote          = 4000            // characters
	maxFeedbackStore = 500 << 20       // the inbox keeps the newest feedback up to this many bytes
	maxFeedbackItems = 1000            // and this many items
	feedbackPerHour  = 30              // per person
	feedbackAgain    = 5 * time.Minute // the same feedback within this is one whose answer was lost
	maxFeedbackBody  = maxScreenshot*4/3 + 64<<10
	// A small PNG can decode to a huge image, so its size is capped before decoding.
	maxScreenshotSide   = 8192
	maxScreenshotPixels = 16 << 20
)

// feedbackReadTimeout bounds the upload of one feedback body. It is set per request: a
// server-wide ReadTimeout would also cut off WebSockets and streams. A var for tests.
var feedbackReadTimeout = 2 * time.Minute

// feedbackRequest is what Ovenlight posts to /__ovenlight/feedback.
type feedbackRequest struct {
	Note       string `json:"note"`
	PageURL    string `json:"pageUrl"`
	Screenshot string `json:"screenshotPngBase64"`
}

// tooLarge marks a validation error about size, answered with codeTooLarge.
type tooLarge struct{ error }

// pageAddress is the page the feedback came from without its query or fragment, as the
// access log keeps a path: either can hold a token or a share link's key, and feedback
// reaches the owner's coding agent and its AI provider. It's cut as feedback is stored
// and again as it's shown, since an older release stored the whole address.
func pageAddress(raw string) string {
	if i := strings.IndexAny(raw, "?#"); i >= 0 {
		raw = raw[:i]
	}
	return push.StripControl(raw, false)
}

// validateFeedback checks a request and returns the trimmed note and the decoded PNG
// (nil when there is none).
func validateFeedback(req feedbackRequest) (string, []byte, error) {
	if !utf8.ValidString(req.Note) {
		return "", nil, errors.New("the note isn't valid UTF-8")
	}
	note := push.Clean(req.Note, true)
	if utf8.RuneCountInString(note) > maxNote {
		return "", nil, tooLarge{fmt.Errorf("the note is longer than %d characters", maxNote)}
	}
	if len(req.PageURL) > 2048 {
		return "", nil, tooLarge{errors.New("the page URL is too long")}
	}
	if req.Screenshot == "" {
		if note == "" {
			return "", nil, errors.New("send a note, a screenshot or both")
		}
		return note, nil, nil
	}
	if base64.StdEncoding.DecodedLen(len(req.Screenshot)) > maxScreenshot+3 {
		return "", nil, tooLarge{fmt.Errorf("the screenshot is larger than %d MB", maxScreenshot>>20)}
	}
	img, err := base64.StdEncoding.DecodeString(req.Screenshot)
	if err != nil {
		return "", nil, errors.New("the screenshot isn't valid base64")
	}
	if len(img) > maxScreenshot {
		return "", nil, tooLarge{fmt.Errorf("the screenshot is larger than %d MB", maxScreenshot>>20)}
	}
	cfg, err := png.DecodeConfig(bytes.NewReader(img))
	if err != nil {
		return "", nil, errors.New("the screenshot must be a PNG")
	}
	// A 16-bit PNG decodes to 8 bytes a pixel, twice an 8-bit one, so it may have half the
	// pixels: decoding takes at most maxScreenshotPixels*4 bytes either way.
	perPixel := 4
	switch cfg.ColorModel {
	case color.RGBA64Model, color.NRGBA64Model, color.Gray16Model:
		perPixel = 8
	}
	// Ovenlight for Android (1.0.0 and 1.1.0) lays a screenshot out at its column's width, and
	// Compose holds a height under 2^18 - 1 pixels only beside a width under 2^13 - 1. A
	// screenshot no more than 32 times as tall as it's wide fits any such column, and that
	// still takes in the page of an Android freeform window however narrow it is. A wide
	// one lays out shorter than its column, whatever its shape.
	if max(cfg.Width, cfg.Height) > maxScreenshotSide || cfg.Height > 32*cfg.Width || cfg.Width*cfg.Height*perPixel > maxScreenshotPixels*4 {
		return "", nil, errors.New("the screenshot's dimensions are implausible")
	}
	// Decoding all of it rejects a valid header followed by anything else.
	r := bytes.NewReader(img)
	if _, err := png.Decode(r); err != nil || r.Len() != 0 {
		return "", nil, errors.New("the screenshot isn't a whole PNG")
	}
	return note, img, nil
}

// feedbackLimiter allows each person a few notes per hour, and one upload at a time, so
// a guest can't fill the owner's disk or hold the connector with slow uploads.
type feedbackLimiter struct {
	mu   sync.Mutex
	sent map[string][]time.Time
	busy map[string]bool
}

var limiter = &feedbackLimiter{sent: map[string][]time.Time{}}

func (l *feedbackLimiter) allow(who string, now time.Time) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	recent := l.sent[who][:0]
	for _, t := range l.sent[who] {
		if now.Sub(t) < time.Hour {
			recent = append(recent, t)
		}
	}
	if len(recent) >= feedbackPerHour {
		l.sent[who] = recent
		return false
	}
	l.sent[who] = append(recent, now)
	return true
}

// begin takes the person's upload slot; done gives it back.
func (l *feedbackLimiter) begin(who string) (done func(), ok bool) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.busy[who] {
		return nil, false
	}
	if l.busy == nil {
		l.busy = map[string]bool{}
	}
	l.busy[who] = true
	return func() {
		l.mu.Lock()
		defer l.mu.Unlock()
		delete(l.busy, who)
	}, true
}

// makeRoomLocked drops feedback until fb fits: its sender's oldest item first, so one
// person filling the inbox pushes out only their own, and the oldest overall once the
// sender has none. Past the byte limit only items with a screenshot go, since notes alone
// never reach it. A guest's item never pushes out the owner's: with only those left, it is
// kept past the limit, and the next guest's takes its place. It returns the dropped items,
// whose screenshots the caller deletes. The caller holds sh.mu.
func (st *sharingState) makeRoomLocked(fb Feedback) []Feedback {
	total := fb.size()
	for _, f := range st.Feedback {
		total += f.size()
	}
	var dropped []Feedback
	drop := func(full func() bool, goes func(Feedback) bool) {
		for full() {
			// Items are appended in order, so the oldest come first.
			i := slices.IndexFunc(st.Feedback, func(f Feedback) bool { return f.UserID == fb.UserID && goes(f) })
			if i < 0 {
				i = slices.IndexFunc(st.Feedback, func(f Feedback) bool {
					return goes(f) && (fb.Role == string(RoleOwner) || f.Role != string(RoleOwner))
				})
			}
			if i < 0 {
				return
			}
			dropped = append(dropped, st.Feedback[i])
			total -= st.Feedback[i].size()
			st.Feedback = slices.Delete(st.Feedback, i, i+1)
		}
	}
	drop(func() bool { return total > maxFeedbackStore }, func(f Feedback) bool { return f.Screenshot != "" })
	drop(func() bool { return len(st.Feedback) >= maxFeedbackItems }, func(Feedback) bool { return true })
	return dropped
}

func (f Feedback) size() int { return f.ScreenshotBytes + len(f.Note) + len(f.PageURL) }

// handleFeedback stores a note and optional screenshot from the owner or a guest. Only
// Ovenlight itself sends feedback: a web page, even the app's own, sends Origin or
// Sec-Fetch-Site, and one that could post would write in its viewer's name, the owner's
// included, to the owner's agent.
func (d *daemon) handleFeedback(w http.ResponseWriter, r *http.Request, c caller, app App) {
	if r.Method != http.MethodPost {
		writeError(w, http.StatusMethodNotAllowed, codeBadRequest, "POST only")
		return
	}
	if r.Header.Get("Origin") != "" || r.Header.Get("Sec-Fetch-Site") != "" {
		writeError(w, http.StatusForbidden, codeBadRequest, "only Ovenlight sends feedback")
		return
	}
	// The person's slots are taken before the body is read, so neither repeated nor slow
	// uploads cost more than one read of up to maxFeedbackBody at a time.
	done, ok := limiter.begin(c.userID())
	if !ok {
		// The phones answer a 429 with words of their own about the hour's limit.
		writeError(w, http.StatusConflict, codeRateLimited, "your last feedback is still being sent. Try again in a minute")
		return
	}
	defer done()
	if !limiter.allow(c.userID(), time.Now()) {
		writeError(w, http.StatusTooManyRequests, codeRateLimited, "that's a lot of feedback for one hour; try again later")
		return
	}
	http.NewResponseController(w).SetReadDeadline(time.Now().Add(feedbackReadTimeout))
	var req feedbackRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxFeedbackBody)).Decode(&req); err != nil {
		code := codeBadRequest
		if errors.As(err, new(*http.MaxBytesError)) {
			code = codeTooLarge
		}
		writeError(w, http.StatusBadRequest, code, "send JSON {note, pageUrl, screenshotPngBase64} under 7 MB")
		return
	}
	note, img, err := validateFeedback(req)
	if err != nil {
		code := codeBadRequest
		if errors.As(err, new(tooLarge)) {
			code = codeTooLarge
		}
		writeError(w, http.StatusBadRequest, code, err.Error())
		return
	}
	role := c.Role
	if role == RoleOwner && !d.oneOwner().is(c.Login) {
		role = RoleGuest // the node's user but not the computer's owner: fenced for the owner's agent
	}
	fb := Feedback{ID: newID(), At: time.Now(), App: app.Slug, From: c.displayName(), Role: string(role), UserID: c.userID(),
		Device: c.DeviceName, DeviceID: c.DeviceID, PageURL: pageAddress(req.PageURL), Note: note}
	if img != nil {
		fb.Screenshot, fb.ScreenshotBytes = fb.ID+".png", len(img)
		name, _ := screenshotName(fb)
		if err := jsonfile.MkdirPrivate(feedbackDir(d.stateDir)); err != nil || d.root.WriteFile(name, img, 0o600) != nil {
			d.root.Remove(name)
			writeError(w, http.StatusInternalServerError, codeInternal, "couldn't store the screenshot")
			return
		}
	}

	d.sh.mu.Lock()
	// A guest's phone moved while it sent this is its new person's, as a move makes the
	// feedback it already sent; removed, it stays as sent, as a removal leaves the rest.
	if c.Guest != nil {
		if g := d.sh.st.activeGuest(c.DeviceID, app.Slug); g != nil {
			fb.From, fb.UserID = g.Name, g.UserID()
		}
	}
	// Someone whose phone lost the answer sends the same thing again.
	if i := slices.IndexFunc(d.sh.st.Feedback, func(f Feedback) bool {
		return f.UserID == fb.UserID && f.App == fb.App && f.Note == fb.Note && f.PageURL == fb.PageURL && f.ScreenshotBytes == fb.ScreenshotBytes &&
			fb.At.Sub(f.At).Abs() < feedbackAgain
	}); i >= 0 {
		first := d.sh.st.Feedback[i].ID
		d.sh.mu.Unlock()
		d.removeScreenshots(fb)
		writeJSON(w, http.StatusOK, feedbackSentView{ID: first})
		return
	}
	before := slices.Clone(d.sh.st.Feedback) // makeRoomLocked changes the list in place
	dropped := d.sh.st.makeRoomLocked(fb)
	d.sh.st.Feedback = append(d.sh.st.Feedback, fb)
	err = d.sh.saveLocked()
	if err != nil {
		d.sh.st.Feedback = before // so the phone keeps the note and offers to send it again
	}
	d.sh.mu.Unlock()
	if err != nil {
		log.Printf("[%s] feedback %s: saving: %v", app.Slug, fb.ID, err)
		d.removeScreenshots(fb)
		writeError(w, http.StatusInternalServerError, codeInternal, "couldn't save the feedback")
		return
	}
	d.removeScreenshots(dropped...)
	if len(dropped) > 0 {
		log.Printf("[%s] feedback inbox full: dropped %d older items", app.Slug, len(dropped))
	}
	log.Printf("[%s] feedback %s from %s (%s)%s", app.Slug, fb.ID, fb.From, fb.Role, map[bool]string{true: " with a screenshot", false: ""}[img != nil])
	writeJSON(w, http.StatusOK, feedbackSentView{ID: fb.ID})
}

func (d *daemon) removeScreenshots(items ...Feedback) {
	for _, f := range items {
		if name, ok := screenshotName(f); ok {
			d.root.Remove(name)
		}
	}
}

// sweepScreenshots removes the files in the feedback folder that no record in st names: a
// screenshot is written before its record is saved, so a crash in between, or a save that
// failed, leaves one the inbox's bound doesn't count. Only the connector's start runs it,
// before any feedback can arrive, and only when it read the records file. It goes through
// root, the state folder's.
func sweepScreenshots(root *os.Root, st *sharingState) {
	for _, e := range readDirIn(root, feedbackFolder) {
		if !slices.ContainsFunc(st.Feedback, func(f Feedback) bool { return f.Screenshot == e.Name() }) {
			root.Remove(filepath.Join(feedbackFolder, e.Name()))
		}
	}
}

// screenshotName returns where a feedback item's screenshot is stored in the state folder,
// refusing names that aren't plain file names.
func screenshotName(fb Feedback) (string, bool) {
	if fb.Screenshot == "" || fb.Screenshot != filepath.Base(fb.Screenshot) || strings.HasPrefix(fb.Screenshot, ".") {
		return "", false
	}
	return filepath.Join(feedbackFolder, fb.Screenshot), true
}

// screenshotPath is screenshotName's path under stateDir.
func screenshotPath(stateDir string, fb Feedback) (string, bool) {
	if name, ok := screenshotName(fb); ok {
		return filepath.Join(stateDir, name), true
	}
	return "", false
}

// readFeedback lists feedback from the state file, newest first, optionally for one
// app. It works without the daemon.
func readFeedback(stateDir, app string, limit int) ([]Feedback, error) {
	st, err := loadSharingState(sharingPath(stateDir))
	if err != nil {
		return nil, err
	}
	var out []Feedback
	for i := len(st.Feedback) - 1; i >= 0; i-- {
		if app == "" || st.Feedback[i].App == app {
			out = append(out, st.Feedback[i])
		}
		if limit > 0 && len(out) == limit {
			break
		}
	}
	return out, nil
}
