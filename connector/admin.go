package main

import (
	"cmp"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
)

// adminHeader must accompany every request that changes something. Browsers can't add
// it to a cross-site request without a CORS preflight, which the admin API never
// grants, so a web page open on the owner's laptop can't drive the API.
const adminHeader = "X-Ovenlight-Request"

// appView is one app as the owner's Ovenlight lists it.
type appView struct {
	Slug      string `json:"slug"`
	Name      string `json:"name"`
	URL       string `json:"url,omitempty"`
	State     string `json:"state"`
	Online    bool   `json:"online"` // the app answers on its local port
	Shareable bool   `json:"shareable"`
	Guests    int    `json:"guests"`         // people, however many devices each
	KeepWarm  string `json:"keepWarm"`       // whose phones keep a copy: owner, everyone or off
	Node      string `json:"node,omitempty"` // the app node's stable ID, once it has one
}

// computerHeader carries, on the owner's admin answers only, this computer's code (see
// computerCode), so the owner's phone tells this computer's apps from another's.
const computerHeader = "Ovenlight-Computer"

// adminHandler serves the owner's admin API on :8443 of every app node: JSON, owner
// only (an untagged device of the configured owner, by WhoIs). Guests can't reach the
// port at all under the policy setup-sharing writes; this check is the second wall.
func (n *appNode) adminHandler() http.Handler {
	d := n.host
	mux := http.NewServeMux()
	mux.HandleFunc("GET /v1/apps", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, d.appViews())
	})
	mux.HandleFunc("POST /v1/invites", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			guestRef
			App   string `json:"app"`
			Group string `json:"group"` // a group invite's label
		}
		if err := json.NewDecoder(io.LimitReader(r.Body, 8<<10)).Decode(&body); err != nil || body.Group != "" && body.guestRef != (guestRef{}) {
			writeError(w, http.StatusBadRequest, codeBadRequest, `send {"to": "Name", "app": "slug"}, {"person": "id", "app": "slug"} or {"group": "Label", "app": "slug"}`)
			return
		}
		var res shareResult
		var err error
		if body.Group != "" {
			res, err = d.createGroupInvite(body.Group, body.App, "ovenlight")
		} else {
			res, err = d.createInvite(body.guestRef, body.App, "ovenlight", false)
		}
		if errors.As(err, new(errSelfNamed)) {
			writeError(w, http.StatusConflict, codeSelfNamed, err.Error())
			return
		} else if err != nil {
			writeError(w, http.StatusBadRequest, codeBadRequest, err.Error())
			return
		}
		writeJSON(w, http.StatusOK, res.view())
	})
	mux.HandleFunc("DELETE /v1/invites/{id}", func(w http.ResponseWriter, r *http.Request) {
		inv, _, err := d.cancelInvite(r.PathValue("id"))
		if errors.Is(err, errNoInvite) {
			writeError(w, http.StatusNotFound, codeNotFound, err.Error())
			return
		} else if err != nil {
			n.logf("canceling invite %s: %v", r.PathValue("id"), err)
			writeError(w, http.StatusInternalServerError, codeInternal, "the connector couldn't record the cancel; try again in a moment")
			return
		}
		writeJSON(w, http.StatusOK, inv.view())
	})
	mux.HandleFunc("GET /v1/guests", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, d.guestList().view())
	})
	mux.HandleFunc("DELETE /v1/guests/{ref}", func(w http.ResponseWriter, r *http.Request) {
		res, err := d.revoke(r.PathValue("ref"), r.URL.Query().Get("app"), r.URL.Query().Get("by") == "person")
		if err != nil {
			writeError(w, http.StatusNotFound, codeNotFound, err.Error())
			return
		}
		writeJSON(w, http.StatusOK, res.view())
	})
	mux.HandleFunc("POST /v1/guests/{deviceId}/move", func(w http.ResponseWriter, r *http.Request) {
		var ref guestRef
		if err := json.NewDecoder(io.LimitReader(r.Body, 8<<10)).Decode(&ref); err != nil {
			writeError(w, http.StatusBadRequest, codeBadRequest, `send {"to": "Name"}, {"to": "Name", "existing": true} or {"person": "id"}`)
			return
		}
		res, err := d.moveDevice(r.PathValue("deviceId"), ref)
		switch {
		case errors.Is(err, errNoGuestDevice):
			writeError(w, http.StatusNotFound, codeNotFound, err.Error())
		case errors.Is(err, errNotMoved):
			writeError(w, http.StatusInternalServerError, codeInternal, err.Error())
		case errors.As(err, new(errSelfNamed)):
			writeError(w, http.StatusConflict, codeSelfNamed, err.Error())
		case err != nil:
			writeError(w, http.StatusBadRequest, codeBadRequest, err.Error())
		default:
			writeJSON(w, http.StatusOK, res.view())
		}
	})
	mux.HandleFunc("GET /v1/feedback", func(w http.ResponseWriter, r *http.Request) {
		limit, _ := strconv.Atoi(r.URL.Query().Get("limit"))
		fb, err := readFeedback(d.stateDir, r.URL.Query().Get("app"), limit)
		if err != nil {
			writeError(w, http.StatusInternalServerError, codeInternal, err.Error())
			return
		}
		writeJSON(w, http.StatusOK, views(fb, Feedback.view))
	})
	mux.HandleFunc("GET /v1/feedback/{id}/screenshot", func(w http.ResponseWriter, r *http.Request) {
		fb, _ := readFeedback(d.stateDir, "", 0)
		for _, f := range fb {
			if f.ID != r.PathValue("id") {
				continue
			}
			if path, ok := screenshotPath(d.stateDir, f); ok {
				if data, err := os.ReadFile(path); err == nil {
					w.Header().Set("Content-Type", "image/png")
					w.Header().Set("X-Content-Type-Options", "nosniff")
					w.Header().Set("Cache-Control", "private, max-age=3600")
					w.Write(data)
					return
				}
			}
		}
		writeError(w, http.StatusNotFound, codeNotFound, "no such screenshot")
	})
	if d != nil {
		d.pilotRoutes(mux)
	}
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) { // any other path or method
		writeError(w, http.StatusNotFound, codeNotFound, "no such endpoint")
	})

	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		rec := &statusRecorder{ResponseWriter: w}
		var c caller
		defer func() {
			n.logf("admin %s %s %d %s user=%s role=%s", logMethod(r.Method), logPath(r.URL.Path), rec.code(), time.Since(start).Round(time.Millisecond),
				orDash(c.logName()), orDash(string(c.Role)))
		}()
		// Before asking who is calling, so another site's page learns nothing of it.
		if _, status, msg := n.checkRequest(r); status != 0 {
			writeError(rec, status, codeBadRequest, msg)
			return
		}
		c, ok := n.identify(r)
		if !ok || c.Role != RoleOwner {
			writeError(rec, http.StatusForbidden, codeOwnerOnly, "the admin API is for the owner only")
			return
		}
		if d != nil {
			defer d.noteRequest()()
		}
		rec.Header().Set(versionHeader, version())
		switch {
		case r.Method != http.MethodGet && r.Header.Get(adminHeader) != "1":
			writeError(rec, http.StatusForbidden, codeBadRequest, "send the header "+adminHeader+": 1")
		case d == nil:
			writeError(rec, http.StatusServiceUnavailable, codeUnavailable, "not available")
		default:
			switch owner := d.oneOwner(); {
			case !owner.known:
				writeError(rec, http.StatusServiceUnavailable, codeUnavailable, "this computer's apps are still starting; try again in a moment")
			case owner.two != nil:
				writeError(rec, http.StatusForbidden, codeTwoOwners, "This computer's apps are signed in to two Tailscale accounts, so no one owns it, and your phone gets no notifications or offline alerts from it. "+
					"Run ovenlight doctor there to see which app to sign in again.")
			case !owner.is(c.Login):
				writeError(rec, http.StatusForbidden, codeOwnerOnly, "the admin API is for the owner of all this computer's apps")
			default:
				if code := d.computerCode(); code != "" { // never the connector ID itself, a secret with the relay
					rec.Header().Set(computerHeader, code)
				}
				mux.ServeHTTP(rec, r)
			}
		}
	})
}

// sameHost compares a Host header with the node's MagicDNS name, ignoring the port and
// ASCII case. It blocks DNS rebinding: another name pointed at the node's address.
func sameHost(hostHeader, dnsName string) bool {
	host := hostHeader
	if h, _, err := net.SplitHostPort(hostHeader); err == nil {
		host = h
	}
	return dnsName != "" && policy.EqualFoldASCII(strings.TrimSuffix(host, "."), dnsName)
}

func (d *daemon) appViews() []appView {
	cfg := d.config()
	d.sh.mu.Lock()
	guests := map[string]int{}
	counted := map[[2]string]bool{}
	for _, g := range d.sh.st.Guests {
		if key := [2]string{g.App, g.Person}; g.Active() && !counted[key] {
			counted[key] = true
			guests[g.App]++
		}
	}
	shared := cfg.sharedUnlisted(&d.sh.st)
	d.sh.mu.Unlock()
	out := []appView{}
	for _, app := range cfg.Apps {
		v := appView{Slug: app.Slug, Name: app.Name, State: "not running", Shareable: app.Shareable, Guests: guests[app.Slug],
			KeepWarm: cmp.Or(app.KeepWarm, keepWarmOwner)}
		if n := d.node(app.Slug); n != nil {
			st := n.status()
			v.State, v.URL, v.Node = st.State, st.URL, n.deviceID()
		}
		if conn, err := net.DialTimeout("tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(app.Port)), time.Second); err == nil {
			conn.Close()
			v.Online = true
		}
		out = append(out, v)
	}
	// An app only missing from the app list is listed as one that's stopped: the owner's
	// phones delete an app its computer no longer lists, with everything it stored.
	for _, u := range cfg.unlistedApps(shared, d.pilot.reg.All(), d.stateDir) {
		out = append(out, appView{Slug: u.Slug, Name: cmp.Or(u.left.Name, u.Slug), State: "not running", Shareable: u.onRecord != (onRecord{}), Guests: u.People, KeepWarm: keepWarmOwner})
	}
	return out
}
