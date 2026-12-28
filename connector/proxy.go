package main

import (
	"cmp"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httputil"
	"net/url"
	"path"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
)

type callerKey struct{}

type caller struct {
	Identity
	Role  Role
	Guest *Guest // set for RoleGuest
	share bool   // this request is a phone's share (see recordForCopy)
	// host is the node's name the request came through, as checkRequest read it. What a
	// request stores, builds or sends for a name uses it, never the name read again, so a
	// rename mid-request can't key it to a name the phone doesn't hold the app at.
	host string
}

// logName is who the access logs name: a login, or a tagged device and its guest.
func (c caller) logName() string {
	switch {
	case !c.Tagged:
		return c.Login
	case c.Guest != nil:
		return c.Guest.Name + " (" + c.DeviceName + ")"
	}
	return c.DeviceName
}

// displayName is how the app and the owner's feedback list see the caller.
func (c caller) displayName() string {
	switch {
	case c.Guest != nil:
		return c.Guest.Name
	case c.Name != "":
		return c.Name
	}
	return c.Login
}

func (c caller) userID() string {
	if c.Guest != nil {
		return c.Guest.UserID()
	}
	return c.Login
}

// Paths the connector answers itself on :443. Everything else goes to the app.
const (
	claimPath    = "/__ovenlight/claim"
	feedbackPath = "/__ovenlight/feedback"
	whoamiPath   = "/__ovenlight/whoami"
)

// nodeHeader names the app node, by its stable ID, that a phone's request is only for: a
// notification's tap, whose path only the node its push key was made for may serve. Like
// every Ovenlight-* header it stops here.
const nodeHeader = "Ovenlight-Node"

// identify asks the tailnet who is calling and decides their role for this app.
func (n *appNode) identify(r *http.Request) (caller, bool) {
	c, ok := n.whois(r)
	if ok {
		n.decide(&c)
	}
	return c, ok
}

// whois asks the tailnet who is calling.
func (n *appNode) whois(r *http.Request) (caller, bool) {
	who, err := n.whoIs(r.Context(), r.RemoteAddr)
	if err != nil || who.UserProfile == nil || who.Node == nil {
		return caller{}, false
	}
	c := caller{Identity: Identity{Login: who.UserProfile.LoginName, Name: who.UserProfile.DisplayName, Tagged: who.Node.IsTagged(),
		Tags: who.Node.Tags, DeviceID: string(who.Node.StableID), DeviceName: who.Node.ComputedName}}
	if c.Tagged {
		c.Login, c.Name = "", "" // a tagged device's "user" is a placeholder, not a person
	}
	return c, true
}

// decide sets the caller's role for this app.
func (n *appNode) decide(c *caller) {
	// Only a shareable app has guests. A slug republished as an ordinary app admits no
	// one from an older guest record.
	if n.host != nil && c.Tagged && n.App().Shareable {
		c.Guest = n.host.sh.guestFor(c.DeviceID, n.App().Slug)
	}
	c.Role = decideRole(c.Identity, n.ownerLogin(), c.Guest, n.App().Slug)
	if c.Role != RoleGuest {
		c.Guest = nil
	}
	if c.Role == RoleOwner && n.host != nil {
		n.host.noteOwnerName(c.Login, cmp.Or(c.Name, c.Login)) // Ovenlight-User, as applyIdentity sends it
	}
}

// checkRequest refuses, before asking who is calling, a target that isn't a path (an
// opaque one, or one that starts with //, reaches the app as another host's URL, which
// it may take for its Host), a Host that isn't this node's name (DNS rebinding, Host
// poisoning) and requests a browser makes on another site's behalf. Identity comes from
// the device, not a cookie, so any page open on an admitted device could otherwise act
// as that device and read the answers. It returns the name it matched, the caller's host.
func (n *appNode) checkRequest(r *http.Request) (string, int, string) {
	name := n.DNSName()
	switch {
	case r.URL.Opaque != "" || !strings.HasPrefix(r.URL.Path, "/") || strings.HasPrefix(r.URL.EscapedPath(), "//"):
		return "", http.StatusBadRequest, "Ask for a path that starts with a single /."
	case !sameHost(r.Host, name):
		return "", http.StatusMisdirectedRequest, "Use this node's tailnet name."
	case !fromThisSite(r, name):
		return "", http.StatusForbidden, "Cross-site requests are refused."
	}
	return name, 0, ""
}

// fromThisSite is a Fetch Metadata resource isolation policy. It admits requests from
// this origin, typed into the address bar, and top-level navigations from elsewhere,
// which the other site can start but neither read nor frame. Native clients such as Ovenlight send no
// Sec-Fetch-Site; a browser that doesn't either (an old one, or a WebSocket handshake)
// is judged by its Origin.
func fromThisSite(r *http.Request, name string) bool {
	switch r.Header.Get("Sec-Fetch-Site") {
	case "same-origin", "none":
		return true
	case "":
		origin := r.Header.Get("Origin")
		return origin == "" || policy.EqualFoldASCII(origin, "https://"+name)
	}
	return r.Header.Get("Sec-Fetch-Mode") == "navigate" && r.Header.Get("Sec-Fetch-Dest") == "document" &&
		(r.Method == http.MethodGet || r.Method == http.MethodHead)
}

// fromAppPage reports whether one of the app's own pages sent the request, which counts as
// opening the app, for the guest list and for Keep Warm. The web view sends Fetch Metadata
// with a page's requests, though perhaps not with a WebSocket handshake. Ovenlight's own
// checks and icon fetches send neither, and don't count.
func fromAppPage(r *http.Request) bool {
	return r.Header.Get("Sec-Fetch-Site") != "" || strings.EqualFold(r.Header.Get("Upgrade"), "websocket")
}

// ServeHTTP admits the owner and claimed guests, lets unclaimed guest devices claim an
// invite, serves ovenlight.json itself and proxies everything else to the app with
// verified identity headers.
func (n *appNode) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	start := time.Now()
	rec := &statusRecorder{ResponseWriter: w}
	var c caller
	defer func() {
		code := rec.code()
		if rec.status == 0 && r.Header.Get("Upgrade") != "" {
			code = http.StatusSwitchingProtocols // the proxy hijacks without WriteHeader
		}
		user := c.logName()
		n.logf("%s %s %d %s user=%s role=%s", logMethod(r.Method), logPath(r.URL.Path), code,
			time.Since(start).Round(time.Millisecond), orDash(user), orDash(string(c.Role)))
	}()

	host, status, msg := n.checkRequest(r)
	if status != 0 {
		if name := n.DNSName(); status == http.StatusMisdirectedRequest && name != "" {
			msg = "Open this app at its full address, https://" + name + "/."
		}
		textError(rec, status, codeBadRequest, msg)
		return
	}
	var ok bool
	if c, ok = n.whois(r); !ok {
		if r.Context().Err() != nil { // the node closes, or the caller left
			n.noAnswer(rec, r, nil)
		}
		textError(rec, http.StatusForbidden, codeUnknownCaller, "Unknown caller.")
		return
	}
	c.host = host
	// Track a request before its caller's role is decided: a revoke, or a new owner, that
	// races it either comes first (the request is refused) or finds this request and ends it.
	key := loginKey + c.Login
	if c.Tagged {
		key = c.DeviceID
	}
	r, done := n.trackGuest(r, key)
	defer done()
	if c.Tagged && n.host != nil && n.host.sh.vouch(n.host.sh.now(), n.App().Slug, c.DeviceID) { // the node's map holds it (see sharing.doubted)
		n.host.pilot.pokeMailbox()
	}
	n.decide(&c)
	if n.host != nil && (c.Role == RoleOwner || c.Role == RoleGuest) {
		defer n.host.noteRequest()() // only an admitted caller holds the updater back
	}
	switch {
	case r.URL.Path == claimPath && (c.Role == RoleUnclaimed || c.Role == RoleGuest) && n.host != nil:
		n.host.handleClaim(rec, r, c.Identity, n.App())
		return
	case c.Role == RoleUnclaimed && n.host != nil && !n.host.sh.removalOnRecord(c.DeviceID, n.App().Slug):
		// A phone deletes the app on codeNotInvited, so only a removal says that.
		textError(rec, http.StatusForbidden, codeUnknownCaller, "This computer has no record of your invite. Ask the person who shared this app.")
		return
	case c.Role == RoleUnclaimed:
		textError(rec, http.StatusForbidden, codeNotInvited, "You're not invited to this app.")
		return
	case c.Role == RoleDenied:
		textError(rec, http.StatusForbidden, codeOwnerOnly, "This app is private to its owner. If it's yours, sign in to Tailscale on this device with the account the app uses.")
		return
	}
	// Until the node has read its own ID it can't tell another's, and answers as an app still
	// starting: a 409 would have the phone wipe the app's data for nothing.
	if node, ok := r.Header[nodeHeader]; ok {
		self := n.deviceID()
		switch {
		case len(node) != 1 || node[0] == "" || self != "" && node[0] != self:
			textError(rec, http.StatusConflict, codeOtherNode, "This request is for another app node.")
			return
		case self == "":
			textError(rec, http.StatusServiceUnavailable, codeUnavailable, "This app's computer is still starting.")
			return
		}
	}

	switch r.URL.Path {
	case feedbackPath:
		if n.host == nil {
			textError(rec, http.StatusNotFound, codeNotFound, "404 page not found")
			return
		}
		n.host.handleFeedback(rec, r, c, n.App())
		return
	case whoamiPath:
		if c.Role == RoleOwner {
			rec.Header().Set(versionHeader, version()) // guests don't learn the build
		}
		writeJSON(rec, http.StatusOK, n.whoami(c))
		return
	case copyPath:
		n.handleCopy(rec, r, c)
		return
	case pushPath:
		n.handlePush(rec, r, c)
		return
	}
	if strings.HasPrefix(r.URL.Path, copyBodyPrefix) {
		n.handleCopy(rec, r, c)
		return
	}
	if inOwnNamespace(r.URL.Path) {
		textError(rec, http.StatusNotFound, codeNotFound, "404 page not found") // the connector's own namespace never reaches the app
		return
	}

	if up := r.Header.Get("Upgrade"); up != "" && !strings.EqualFold(up, "websocket") {
		// Another protocol, h2c above all, would carry requests past the header checks.
		textError(rec, http.StatusBadRequest, codeBadRequest, "Only WebSocket upgrades are supported.")
		return
	}
	if r.URL.Path == siteManifestPath {
		writeJSON(rec, http.StatusOK, n.siteManifest())
		return
	}
	if c.Role == RoleGuest && n.host != nil && fromAppPage(r) {
		n.host.sh.noteOpened(c.DeviceID, n.App().Slug, start)
	}
	c.share = r.Header.Get(shareHeader) != ""
	n.proxy.ServeHTTP(rec, r.WithContext(context.WithValue(r.Context(), callerKey{}, c)))
	stripOwnAnswerHeaders(rec.Header()) // the app's trailers, copied in after the body
}

// answer is the proxy's ModifyResponse, for every final answer the app makes, a WebSocket
// upgrade's included: the phone gets none of the connector's own names from the app, and
// recordForCopy notes it. Its trailers go unannounced here and are stripped after
// ServeHTTP, a 1xx before it in statusRecorder.WriteHeader.
func (n *appNode) answer(resp *http.Response) error {
	stripOwnAnswerHeaders(resp.Header)
	stripOwnAnswerHeaders(resp.Trailer)
	keepOnApp(resp)
	return n.recordForCopy(resp)
}

// keepOnApp makes an answer's Location a path when the app wrote the address it listens on
// here (http://localhost:3000/x), which on a phone is the phone, or its tailnet name over
// plain http, which the node doesn't serve. Any other Location stays as written, as does
// one whose path a browser would read as another host, or one back to the page just asked
// for: an app that sends other names to localhost would have the phone ask for ever. It
// reads the app's port and the name from the request the connector sent.
func keepOnApp(resp *http.Response) {
	to := resp.Header.Get("Location")
	u, err := url.Parse(to)
	if err != nil || u.Scheme != "http" && u.Scheme != "https" || strings.HasPrefix(u.EscapedPath(), "//") || strings.Contains(to, `\`) {
		return
	}
	asked := resp.Request
	here := isLocalHost(u.Hostname()) && u.Port() == asked.URL.Port()
	plainHTTP := u.Scheme == "http" && (u.Port() == "" || u.Port() == "80") && sameHost(u.Host, asked.Host)
	again := asked.Method == http.MethodGet && u.RequestURI() == asked.URL.RequestURI()
	if !here && !plainHTTP || again {
		return
	}
	_, to, _ = strings.Cut(to, "//")
	if i := strings.IndexAny(to, "/?#"); i >= 0 {
		to = to[i:]
	} else {
		to = ""
	}
	if !strings.HasPrefix(to, "/") {
		to = "/" + to
	}
	resp.Header.Set("Location", to)
}

// onApp asks an app through its RoundTripper as a phone would find its answer (keepOnApp).
type onApp struct{ http.RoundTripper }

func (t onApp) RoundTrip(r *http.Request) (*http.Response, error) {
	resp, err := t.RoundTripper.RoundTrip(r)
	if err == nil {
		keepOnApp(resp)
	}
	return resp, err
}

// inOwnNamespace reports whether an app that routes on the raw path or the cleaned one,
// reads a backslash as a slash or ignores ASCII case would take it for one under
// /__ovenlight/, or for /__ovenlight with a ; parameter or a dot after it.
func inOwnNamespace(p string) bool {
	p = strings.ToLower(strings.ReplaceAll(p, `\`, "/"))
	for _, p := range []string{p, path.Clean(p)} {
		if rest, ok := strings.CutPrefix(p, "/__ovenlight"); ok && (rest == "" || strings.ContainsRune("/;.", rune(rest[0]))) {
			return true
		}
	}
	return false
}

// whoami is who the caller is to this app.
func (n *appNode) whoami(c caller) whoamiView {
	ownerLabel := ""
	if n.host != nil {
		ownerLabel = n.host.config().OwnerLabel
	}
	return whoamiView{Role: c.Role, User: c.displayName(), UserID: c.userID(), App: n.App().Slug, AppName: n.App().Name, Owner: ownerLabel}
}

// rewrite routes the request to the app on 127.0.0.1, sends the node's tailnet name as
// Host (as `tailscale serve` does), however the caller spelled it, and replaces the
// identity and client-address headers. A request
// with a body (ContentLength is -1 when chunked) closes its connection to the app, so an
// app that answers without reading the body can't take it for a request of its own,
// with identity headers the caller wrote into it.
func (n *appNode) rewrite(pr *httputil.ProxyRequest) {
	pr.SetURL(n.upstream())
	pr.Out.URL.RawQuery = pr.In.URL.RawQuery // as written: the proxy drops what Go can't parse, such as ?q=50%
	pr.Out.Host = n.DNSName()
	if pr.In.ContentLength != 0 {
		pr.Out.Close = true
	}
	c, _ := pr.In.Context().Value(callerKey{}).(caller)
	applyIdentity(pr.Out.Header, c)
	// A trailer the guest declares is a header the app may merge in, so reserved ones go too.
	stripReservedHeaders(pr.Out.Trailer)
	setForwarded(pr.Out.Header, pr.Out.Host, pr.In.RemoteAddr)
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	json.NewEncoder(w).Encode(v)
}

// statusRecorder notes the response code for the access log. Unwrap lets the reverse
// proxy reach the real writer's Flush and Hijack (WebSockets).
type statusRecorder struct {
	http.ResponseWriter
	status int
}

// WriteHeader notes the final code: the reverse proxy passes on a 100 or 103 first,
// which carries none of the connector's own names from the app. An answer whose app named
// no type goes on without one, where Go would guess it: a style sheet guessed to be plain
// text is one the browser refuses.
func (s *statusRecorder) WriteHeader(code int) {
	if code < 200 {
		stripOwnAnswerHeaders(s.Header())
	} else if _, ok := s.Header()["Content-Type"]; !ok && code != http.StatusNoContent && code != http.StatusNotModified {
		s.Header()["Content-Type"] = nil
	}
	if s.status == 0 && (code >= 200 || code == http.StatusSwitchingProtocols) {
		s.status = code
	}
	s.ResponseWriter.WriteHeader(code)
}

func (s *statusRecorder) Write(b []byte) (int, error) {
	if s.status == 0 {
		s.status = http.StatusOK
	}
	return s.ResponseWriter.Write(b)
}

func (s *statusRecorder) Unwrap() http.ResponseWriter { return s.ResponseWriter }

func (s *statusRecorder) code() int {
	if s.status == 0 {
		return http.StatusOK
	}
	return s.status
}

// maxLogPath bounds a request path in the log, so a refused device can't grow the log
// as fast as it sends.
const maxLogPath = 200

// logPath is a request path as the log keeps it: never the query, which can carry OAuth
// codes and tokens, without control characters, and cut to maxLogPath bytes.
func logPath(path string) string { return logText(path, maxLogPath) }

// logMethod is a request method as the log keeps it, without control characters and cut
// to 16 bytes, since a method has no length limit.
func logMethod(m string) string { return logText(m, 16) }

// logText is s without control characters, cut to max bytes at a character boundary.
func logText(s string, max int) string {
	s = push.StripControl(s, false)
	if len(s) <= max {
		return s
	}
	cut := max
	for cut > 0 && !utf8.RuneStart(s[cut]) {
		cut--
	}
	return s[:cut] + "..."
}

func orDash(s string) string {
	if s == "" {
		return "-"
	}
	return s
}

// humanDuration says a duration the way a person would: "24 hours", "7 days", "90 seconds".
func humanDuration(d time.Duration) string {
	n, unit := int64(d/time.Second), "second"
	switch day := 24 * time.Hour; {
	case d >= 2*day && d%day == 0:
		n, unit = int64(d/day), "day"
	case d >= time.Hour && d%time.Hour == 0:
		n, unit = int64(d/time.Hour), "hour"
	case d >= time.Minute && d%time.Minute == 0:
		n, unit = int64(d/time.Minute), "minute"
	}
	if n != 1 {
		unit += "s"
	}
	return fmt.Sprintf("%d %s", n, unit)
}
