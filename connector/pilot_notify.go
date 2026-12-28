package main

import (
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"maps"
	"net"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// Apps the connector runs (--run) notify through a small HTTP server on 127.0.0.1, with
// a token of their own that the connector puts in their environment:
//
//	OVENLIGHT_NOTIFY_URL    http://127.0.0.1:<port>/v1/notify
//	OVENLIGHT_NOTIFY_TOKEN  sent as Authorization: Bearer <token>
//
// A token names one app, so an app notifies only its own people. Tokens are new each
// time the connector starts, as are the apps' processes. Other apps use
// `ovenlight notify`.

// serveNotify starts the server and returns its URL.
func (d *daemon) serveNotify() error {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return err
	}
	base := "http://" + ln.Addr().String()
	d.pilot.mu.Lock()
	d.pilot.notifyURL = base + "/v1/notify"
	d.pilot.mu.Unlock()
	srv := &http.Server{Handler: d.notifyHandler(ln.Addr().String()), ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout: 30 * time.Second, WriteTimeout: 60 * time.Second}
	go func() {
		<-d.stopping()
		srv.Close()
	}()
	go func() {
		if err := srv.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Printf("notifications: the local server stopped: %v", err)
		}
	}()
	return nil
}

// notifyEnv is what the connector adds to the environment of an app it runs, so the app
// can notify its people.
func (d *daemon) notifyEnv(slug string) []string {
	p := d.pilot
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.notifyURL == "" {
		return nil
	}
	token := ""
	for t, s := range p.tokens {
		if s == slug {
			token = t
		}
	}
	if token == "" {
		b := make([]byte, 32)
		rand.Read(b)
		token = hex.EncodeToString(b)
		p.tokens[token] = slug
	}
	return []string{"OVENLIGHT_NOTIFY_URL=" + p.notifyURL, "OVENLIGHT_NOTIFY_TOKEN=" + token}
}

// dropTokens drops the notify token of every app unpublished says was, so an app published
// again under its slug gets another, whether or not its node ever started.
func (p *pilot) dropTokens(unpublished func(slug string) bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	maps.DeleteFunc(p.tokens, func(_, slug string) bool { return unpublished(slug) })
}

// tokenApp is the app a notify token belongs to.
func (p *pilot) tokenApp(token string) (string, bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	for t, slug := range p.tokens {
		if subtle.ConstantTimeCompare([]byte(t), []byte(token)) == 1 {
			return slug, true
		}
	}
	return "", false
}

// notifyHandler answers POST /v1/notify. It checks Host against its own address, so a
// web page can't reach it through a name that points at 127.0.0.1, and it answers no
// CORS preflight, so a page can't send the token either.
func (d *daemon) notifyHandler(addr string) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Host != addr:
			writeError(w, http.StatusMisdirectedRequest, codeBadRequest, "use "+addr)
			return
		case r.URL.Path != "/v1/notify":
			writeError(w, http.StatusNotFound, codeNotFound, "no such endpoint")
			return
		case r.Method != http.MethodPost:
			writeError(w, http.StatusMethodNotAllowed, codeBadRequest, "POST only")
			return
		}
		token, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
		slug, known := d.pilot.tokenApp(token)
		if !ok || !known {
			writeError(w, http.StatusUnauthorized, codeBadRequest, "send Authorization: Bearer $OVENLIGHT_NOTIFY_TOKEN")
			return
		}
		var body struct {
			To    json.RawMessage `json:"to"`
			Title string          `json:"title"`
			Body  string          `json:"body"`
			Path  string          `json:"path"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&body); err != nil {
			if big := (*http.MaxBytesError)(nil); errors.As(err, &big) {
				writeError(w, http.StatusRequestEntityTooLarge, codeTooLarge, "the notification is too large: 1 MB at most")
				return
			}
			writeError(w, http.StatusBadRequest, codeBadRequest, `send {"to": ["<user ID>"] or "everyone", "title", "body", "path"}`)
			return
		}
		var to []string
		everyone := string(body.To) == `"everyone"`
		if !everyone && json.Unmarshal(body.To, &to) != nil {
			writeError(w, http.StatusBadRequest, codeBadRequest, `"to" is a list of user IDs, as Ovenlight-User-Id gives them, or "everyone"`)
			return
		}
		sent, err := d.notify(r.Context(), slug, to, everyone, body.Title, body.Body, body.Path)
		var ne *notifyError
		switch {
		case errors.As(err, &ne):
			if ne.wait > 0 {
				w.Header().Set("Retry-After", strconv.Itoa(int(wholeMinutes(ne.wait)/time.Second)))
			}
			writeError(w, ne.status, ne.code, ne.msg)
		case err != nil:
			log.Printf("[%s] notifying: %v", slug, err)
			writeError(w, http.StatusInternalServerError, codeInternal, fmt.Sprintf("the connector couldn't send it: %v", err))
		default:
			writeJSON(w, http.StatusOK, sent)
		}
	})
}
