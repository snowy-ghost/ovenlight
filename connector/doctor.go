package main

import (
	"cmp"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/copies"
	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
)

// Check is one doctor finding. Fix says what to do about anything that isn't ok, Actor
// who can do it, and URL where the person does it, when there is such a page.
type Check struct {
	ID      string `json:"id"`
	App     string `json:"app,omitempty"`
	Status  string `json:"status"` // ok, warn, fail
	Message string `json:"message"`
	Fix     string `json:"fix,omitempty"`
	Actor   string `json:"actor,omitempty"`
	URL     string `json:"url,omitempty"`

	unanswered       string // the request the app didn't answer, for checkApp and inviteAnyway
	shows            string // what a failed check found, to follow the app's name, for inviteAnyway
	unkeptAt, unkept string // the first page from / to the start page that no copy keeps, and why (copies.Unkept), for appChecks
}

const (
	statusOK   = "ok"
	statusWarn = "warn"
	statusFail = "fail"
)

// Who can apply a fix: a coding agent on this computer, or only the person (the Tailscale
// admin console, a login link, their phone, or a terminal command that asks them).
const (
	actorAgent  = "agent"
	actorPerson = "person"
)

// Tailscale admin console pages that fixes send the person to.
const (
	consoleMachines = "https://console.tailscale.com/admin/machines"
	consoleDNS      = "https://console.tailscale.com/admin/dns"
	consoleKeys     = "https://console.tailscale.com/admin/settings/keys"
)

// checksOK reports whether no check failed.
func checksOK(checks []Check) bool {
	for _, c := range checks {
		if c.Status == statusFail {
			return false
		}
	}
	return true
}

// reportChecks prints checks, or encodes them as {"ok", "checks"} with asJSON, and exits
// 1 when any failed.
func reportChecks(checks []Check, asJSON bool) {
	ok := checksOK(checks)
	if asJSON {
		checks = slices.Clone(checks)
		for i := range checks {
			hideLoginLink(&checks[i]) // plain doctor gives the link
		}
		printJSON(struct {
			OK     bool    `json:"ok"`
			Checks []Check `json:"checks"`
		}{ok, checks})
	} else {
		printChecks(checks, false)
	}
	if !ok {
		exit(1)
	}
}

// printJSON writes v, indented, as the output of a --json command, which an agent may
// read whether or not a terminal is attached. Like an MCP answer it carries no login link
// this process has read (see loginLinks), in any field or sentence; status and doctor
// first leave out the fields that hold one (hideStatusLoginLinks, hideLoginLink).
func printJSON(v any) error {
	var b strings.Builder
	enc := json.NewEncoder(&b)
	enc.SetIndent("", "  ")
	enc.SetEscapeHTML(false)
	if err := enc.Encode(v); err != nil {
		return err
	}
	_, err := io.WriteString(os.Stdout, withoutLoginLinks(b.String()))
	return err
}

// exit is os.Exit, which the tests stand in for.
var exit = os.Exit

// bindAddrs lists the addresses of listeners, and those of them that aren't loopback: a
// wildcard or LAN address, reachable around the connector.
func bindAddrs(ls []listener) (addrs, exposed []string) {
	for _, l := range ls {
		if slices.Contains(addrs, l.addr) {
			continue
		}
		addrs = append(addrs, l.addr)
		if !l.loopback() {
			exposed = append(exposed, l.addr)
		}
	}
	return addrs, exposed
}

// listener is a process listening on a port, by pid and command name, and an address it
// listens on, such as "127.0.0.1:4317", "*:4317" or "[::1]:4317".
type listener struct {
	pid  int
	name string
	addr string
}

// host is the address the listener listens on without its port, "*" for every address.
func (l listener) host() string {
	host, _, err := net.SplitHostPort(l.addr)
	if err != nil {
		return l.addr
	}
	if host == "0.0.0.0" || host == "::" {
		return "*"
	}
	return host
}

// loopback reports whether the listener listens on a loopback address only, which the
// network can't reach.
func (l listener) loopback() bool {
	ip := net.ParseIP(l.host())
	return ip != nil && ip.IsLoopback()
}

// who names the listener's process for a message: its name, quoted with quote, and pid,
// or "another user's process" for pid 0, as Linux reports a process it can't look into.
func (l listener) who(quote func(string) string) string {
	if l.pid == 0 {
		return "another user's process"
	}
	return fmt.Sprintf("%s (pid %d)", cmp.Or(quote(clip(l.name, 40)), "a process"), l.pid)
}

// parseListeners reads `lsof -F pcn` output: a listener for each process and address.
func parseListeners(lsofOutput string) []listener {
	var found []listener
	var cur listener
	for _, line := range strings.Split(lsofOutput, "\n") {
		line = strings.TrimSpace(line)
		switch {
		case strings.HasPrefix(line, "p"):
			cur = listener{}
			cur.pid, _ = strconv.Atoi(line[1:])
		case strings.HasPrefix(line, "c"):
			cur.name = line[1:]
		case strings.HasPrefix(line, "n") && len(line) > 1:
			if l := (listener{cur.pid, cur.name, line[1:]}); !slices.Contains(found, l) {
				found = append(found, l)
			}
		}
	}
	return found
}

// appListeners splits what listens on a port into the app's and the others'. The app's
// are the processes a connection to 127.0.0.1 reaches, which listen on 127.0.0.1 or, with
// none there, on every address, and the rest of their process groups. Another program,
// such as macOS's AirPlay Receiver on *:5000 and *:7000, can listen on every address
// beside an app on 127.0.0.1, and AirPlay Receiver is never the app.
func appListeners(all []listener) (own, others []listener) {
	reached := func(host string) []listener {
		return slices.DeleteFunc(slices.Clone(all), func(l listener) bool { return l.host() != host || airPlay(l) })
	}
	reach := reached("127.0.0.1")
	if len(reach) == 0 {
		reach = reached("*")
	}
	pids, groups := map[int]bool{}, map[int]bool{}
	for _, l := range reach {
		pids[l.pid], groups[processGroup(l.pid)] = true, true
	}
	delete(groups, -1) // no such process
	for _, l := range all {
		if pids[l.pid] || groups[processGroup(l.pid)] {
			own = append(own, l)
		} else {
			others = append(others, l)
		}
	}
	return own, others
}

// airPlay reports whether the listener is macOS's AirPlay Receiver, which ControlCenter,
// or on newer macOS a process named AirPlay Receiver, runs on every address, on 5000 and
// 7000.
func airPlay(l listener) bool {
	return (strings.HasPrefix(l.name, "ControlCe") || strings.HasPrefix(l.name, "AirPlay")) && l.host() == "*" // lsof may cut the name to 9 letters
}

// airPlayCheck fails when AirPlay Receiver is all that listens on the app's port: it
// answers on 127.0.0.1 too, so the port seems taken by the app.
func airPlayCheck(app App) *Check {
	all, err := listeners(app.Port)
	if err != nil || len(all) == 0 || slices.ContainsFunc(all, func(l listener) bool { return !airPlay(l) }) {
		return nil
	}
	return &Check{ID: "port-listening", App: app.Slug, Status: statusFail, Actor: actorAgent,
		Message: fmt.Sprintf("nothing of the app's listens on 127.0.0.1:%d; AirPlay Receiver answers on this port", app.Port),
		Fix:     otherPortFix(app)}
}

// appChecks are the checks that need no daemon: the app itself. host is the app node's
// tailnet name, "" when it isn't known.
func appChecks(app App, host string, quote func(string) string) []Check {
	var checks []Check
	addr := net.JoinHostPort("127.0.0.1", strconv.Itoa(app.Port))
	if !accepts("127.0.0.1", app.Port) {
		if accepts("::1", app.Port) {
			return append(checks, Check{ID: "bind-address", App: app.Slug, Status: statusFail, Actor: actorAgent,
				Message: fmt.Sprintf("nothing is listening on %s, but something listens on [::1]:%d, IPv6's loopback: an app that binds localhost may get only ::1, and the connector reaches apps at 127.0.0.1", addr, app.Port),
				Fix:     "Bind 127.0.0.1, not localhost: `app.listen(port, '127.0.0.1')` in Node, `-H 127.0.0.1` for Next.js, `--host 127.0.0.1` for Vite and uvicorn."})
		}
		if !nothingListens(app.Port) && !accepts("127.0.0.1", app.Port) { // nor has it just started
			return append(checks, queueFullCheck(app))
		}
		fix := fmt.Sprintf("Start %s, or publish the port it really uses: ovenlight publish --slug %s --port <n>", app.Name, app.Slug)
		if app.Run != "" {
			fix = fmt.Sprintf("%s hasn't opened its port yet. It may still be building, or its code may have an error: ovenlight logs %s. "+
				"The app must listen on $PORT, which the connector sets.", app.Name, app.Slug)
		}
		return append(checks, Check{ID: "port-listening", App: app.Slug, Status: statusFail,
			Message: fmt.Sprintf("nothing is listening on %s", addr), Fix: fix, Actor: actorAgent})
	}
	if c := airPlayCheck(app); c != nil {
		return append(checks, *c)
	}
	checks = append(checks, Check{ID: "port-listening", App: app.Slug, Status: statusOK, Message: addr + " accepts connections"})
	up := upstreamCheck(app, host, quote)
	checks = append(checks, bindCheck(app), up)
	if up.unkept != "" && app.KeepWarm != keepWarmOff {
		msg := fmt.Sprintf("%s's start page %s, so no phone keeps a copy of it for when this computer can't be reached", app.Name, up.unkept)
		if up.unkeptAt != "/" {
			msg = fmt.Sprintf("%s's / redirects to %s, which %s, so no phone keeps a copy of its start page for when this computer can't be reached",
				app.Name, quote(clip(up.unkeptAt, 80)), up.unkept)
		}
		fix := keepableFix
		if up.unkept == copies.WhyNoStore {
			fix = noCacheFix
		}
		checks = append(checks, Check{ID: "keep-warm", App: app.Slug, Status: statusWarn, Actor: actorAgent, Message: msg, Fix: fix})
	}
	return checks
}

// keepWarmDaysCheck says the app's Keep Warm limit while Keep Warm is on and the limit
// isn't the default.
func keepWarmDaysCheck(app App) *Check {
	if app.KeepWarm == keepWarmOff || app.keepWarmDays() == keepWarmMaxDays {
		return nil
	}
	return &Check{ID: "keep-warm-days", App: app.Slug, Status: statusOK, Message: keepWarmDaysLine(app.Name, app.keepWarmDays())}
}

// noCacheFix is what to send instead of no-store, so Keep Warm can keep an answer.
const noCacheFix = "Send Cache-Control: no-cache instead of no-store for pages and data that hold no secret: they stay as fresh, and each phone's copy keeps them."

// keepableFix is what makes a start page one a copy keeps, for the rest of what copies.Unkept says.
const keepableFix = "Have / lead to a page a copy can keep: a 200 under 8 MB that isn't a stream or a download, with no Clear-Site-Data and in no encoding the request didn't ask for. Redirect on the way only with 301, 302, 303, 307 or 308, to a path on the app such as /app, with no # and no query that may hold a secret."

// acceptTimeout bounds accepts' dial.
const acceptTimeout = time.Second

// accepts reports whether something accepts a connection on the port at host.
func accepts(host string, port int) bool {
	conn, err := net.DialTimeout("tcp", net.JoinHostPort(host, strconv.Itoa(port)), acceptTimeout)
	if err != nil {
		return false
	}
	conn.Close()
	return true
}

// bindCheck judges the addresses of the app's processes on its port (see appListeners).
func bindCheck(app App) Check {
	c := Check{ID: "bind-address", App: app.Slug}
	all, err := listeners(app.Port)
	if err != nil {
		c.Status, c.Message = statusWarn, "couldn't check which address the app listens on: "+err.Error()
		return c
	}
	own, _ := appListeners(all)
	addrs, exposed := bindAddrs(own)
	switch {
	case len(addrs) == 0:
		c.Status, c.Message = statusWarn, "couldn't see the listening process (is it running as another user?)"
	case len(exposed) == 0:
		c.Status, c.Message = statusOK, "listens on loopback only ("+strings.Join(addrs, ", ")+")"
	default:
		c.Status = statusFail
		c.Message = fmt.Sprintf("the app listens on %s, so anyone on your network can reach it without going through Ovenlight and forge the identity headers (Ovenlight-User-Id, Ovenlight-Role)", strings.Join(exposed, ", "))
		c.shows = "answers anyone on your network without going through Ovenlight, since it listens on " + strings.Join(exposed, ", ") + "."
		c.Fix = "Bind it to 127.0.0.1 only: `app.listen(port, '127.0.0.1')` in Node, `-H 127.0.0.1` for Next.js, `--host 127.0.0.1` for Vite and uvicorn, `--bind 127.0.0.1` for python -m http.server, " +
			"`http.ListenAndServe(\"127.0.0.1:\"+os.Getenv(\"PORT\"), mux)` in Go, " +
			"`gunicorn --bind 127.0.0.1:$PORT` (gunicorn binds 0.0.0.0 when PORT is set), `manage.py runserver 127.0.0.1:$PORT` for Django, " +
			"`flask run` without --host (Flask binds 127.0.0.1) or with `--host 127.0.0.1`; some servers ignore HOST"
		if flag := wildcardFlag(app.Run); flag != "" {
			c.Fix = fmt.Sprintf("The app's command passes `%s`: make that address 127.0.0.1 and publish again with the corrected --run. %s", flag, c.Fix)
		}
		c.Actor = actorAgent
	}
	return c
}

// wildcardFlag is the flag in a command that gives a server every address, 0.0.0.0 or ::,
// as written, such as --host 0.0.0.0 or --bind=0.0.0.0:$PORT, or "" when it has none.
func wildcardFlag(run string) string {
	fields := strings.Fields(run)
	for i, field := range fields {
		name, value, joined := strings.Cut(field, "=")
		if !slices.Contains([]string{"--host", "-H", "--hostname", "--bind", "-b"}, name) || (!joined && i+1 == len(fields)) {
			continue
		}
		written := field
		if !joined {
			value, written = fields[i+1], field+" "+fields[i+1]
		}
		host := strings.Trim(value, `"'`)
		if h, _, err := net.SplitHostPort(host); err == nil {
			host = h
		}
		if host == "0.0.0.0" || host == "::" {
			return written
		}
	}
	return ""
}

// appClient asks the app directly, following no redirects.
var appClient = &http.Client{Transport: onApp{http.DefaultTransport}, Timeout: 5 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}

// assetClient asks the app for what its page loads, an icon or a stylesheet, as the
// phones do: it follows the redirects they follow (Go's client follows the statuses
// copies.Followed does) while each Location stays on the app's origin, asking 127.0.0.1
// with the first request's Host each time. A redirect that leaves the app is the answer.
var assetClient = &http.Client{Transport: onApp{http.DefaultTransport}, Timeout: appClient.Timeout, CheckRedirect: func(req *http.Request, via []*http.Request) error {
	first := via[0]
	home := homeURL(0, cmp.Or(first.Host, first.URL.Host))
	next, err := home.Parse(req.Response.Header.Get("Location"))
	if err != nil || len(via) > maxRedirects || origin(next) != origin(home) {
		return http.ErrUseLastResponse
	}
	req.URL.Scheme, req.URL.Host, req.Host = "http", first.URL.Host, first.Host
	return nil
}}

// withOwner is app with the owner its checks' requests through the tailnet name come
// from: the one the connector reports for the app's node (reply, nil when it isn't
// running), else the one the config records, else none.
func withOwner(app App, cfg *Config, reply *controlReply) App {
	app.owner, app.ownerName = cfg.Owner, cfg.OwnerLabel
	if reply != nil {
		for _, st := range reply.Apps {
			if st.Slug == app.Slug && st.Owner != "" {
				app.owner, app.ownerName = st.Owner, cmp.Or(st.OwnerName, app.ownerName)
			}
		}
	}
	return app
}

// appRequest is a GET for path on the app at 127.0.0.1, with the forwarding headers the
// connector's proxy sends with every request. With host, the app node's tailnet name, it
// carries that Host and X-Forwarded-Host too, as the phone's requests reach the app,
// and the owner's identity headers when the owner is known (see withOwner). A made-up
// owner would be no one the app knows.
func appRequest(app App, host, path string) (*http.Request, error) {
	req, err := http.NewRequest(http.MethodGet, fmt.Sprintf("http://127.0.0.1:%d%s", app.Port, path), nil)
	if err != nil {
		return nil, err
	}
	if host != "" {
		if app.owner != "" {
			applyIdentity(req.Header, caller{Identity: Identity{Login: app.owner, Name: app.ownerName}, Role: RoleOwner})
		}
		req.Host = host
	}
	setForwarded(req.Header, host, noAddress)
	return req, nil
}

// probeHome writes the upstream check's GET / (see appRequest) to the app at 127.0.0.1
// and reads one byte of the answer within wait, returning nil when the app sends one and
// otherwise what ended the try.
func probeHome(app App, wait time.Duration) error {
	req, err := appRequest(app, "", "/")
	if err != nil {
		return err
	}
	req.Close = true
	conn, err := net.DialTimeout("tcp", req.URL.Host, wait)
	if err != nil {
		return err
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(wait))
	if err = req.Write(conn); err == nil {
		_, err = conn.Read(make([]byte, 1))
	}
	return err
}

// closedUnanswered reports whether a probeHome error is a connection the app accepted
// and ended without a byte of answer, as Docker's port forward does while the
// container's app isn't listening yet. A refusal or a timeout isn't.
func closedUnanswered(err error) bool {
	var errno syscall.Errno
	return errors.Is(err, io.EOF) || errors.As(err, &errno) && (errno == syscall.ECONNRESET || errno == syscall.EPIPE ||
		runtime.GOOS == "windows" && (errno == 10054 || errno == 10053)) // WSAECONNRESET, WSAECONNABORTED
}

// answerWait bounds how long publish and restart wait for an app that accepts
// connections and closes them unanswered, as a container does while its app starts
// (Paperless migrates its database first). Over MCP, with a new node's 45 s login key
// and certWait, publish stays within the 240 s claude.ai and Claude Desktop allow a tool
// call (claude.com/docs/connectors/building).
var answerWait = 60 * time.Second

// firstPageWait is how long publish and restart give an app that takes a connection to
// begin its answer, longer than the checks after them do: the first page can wait for a
// database, a model or a build.
var firstPageWait = 30 * time.Second

// waitAnswering waits up to answerWait for the app to answer GET / while it accepts
// connections and closes them unanswered, and up to firstPageWait while it holds one,
// calling waiting with a line saying so if it has to wait. An answer, a refused connection
// or a timeout ends it, for the checks to judge.
func waitAnswering(app App, waiting func(string)) {
	say := func() {}
	if waiting != nil {
		say = sync.OnceFunc(func() { waiting(fmt.Sprintf("waiting for %s to answer on 127.0.0.1:%d", app.Name, app.Port)) })
	}
	defer sayLate(say)()
	for deadline := time.Now().Add(answerWait); ; time.Sleep(250 * time.Millisecond) {
		wait := min(firstPageWait, max(time.Until(deadline), appClient.Timeout))
		if !closedUnanswered(probeHome(app, wait)) || !time.Now().Before(deadline) {
			return
		}
		say()
	}
}

// lateAfter is how long publish and restart wait before they say what for.
var lateAfter = 2 * time.Second

// sayLate calls say once lateAfter has passed, unless the stop it returns comes first.
// Nothing says anything after stop.
func sayLate(say func()) (stop func()) {
	stopped := make(chan struct{})
	var wg sync.WaitGroup
	wg.Go(func() {
		select {
		case <-stopped:
		case <-time.After(lateAfter):
			say()
		}
	})
	return func() {
		close(stopped)
		wg.Wait()
	}
}

// queueFullCheck is the finding for an app that has stopped taking connections, so those
// it was sent wait in its queue, which is full.
func queueFullCheck(app App) Check {
	return Check{ID: "upstream", App: app.Slug, Status: statusFail, Actor: actorAgent,
		Message: fmt.Sprintf("something listens on 127.0.0.1:%d but takes no new connections, so %s is probably stuck", app.Port, app.Name),
		Fix:     "If it doesn't answer in a minute, " + startAgain(app) + "."}
}

// startAgain is how an app that is stuck is started again, by whoever has a terminal.
func startAgain(app App) string {
	if app.Run == "" {
		return "stop it and start it again"
	}
	return "run ovenlight restart " + app.Slug
}

func upstreamCheck(app App, host string, quote func(string) string) Check {
	c := Check{ID: "upstream", App: app.Slug}
	connected := false
	answer := func(host string, limit int64) (*http.Response, string, error) {
		req, err := appRequest(app, host, "/")
		if err != nil {
			return nil, "", err
		}
		req = req.WithContext(httptrace.WithClientTrace(req.Context(), &httptrace.ClientTrace{GotConn: func(httptrace.GotConnInfo) { connected = true }}))
		resp, err := appClient.Do(req)
		if err != nil {
			return nil, "", err
		}
		defer resp.Body.Close()
		body, _ := io.ReadAll(io.LimitReader(resp.Body, limit))
		return resp, string(body), nil
	}
	resp, body, err := answer(host, copies.MaxBody+1) // all a copy keeps, to tell one too long
	if err != nil {
		c.Status, c.Message = statusFail, "GET / failed: "+quote(clip(err.Error(), 200))
		c.Fix, c.Actor = "Check the app's own log; it accepts connections but doesn't answer HTTP.", actorAgent
		// Only a connection the app accepted can have closed unanswered.
		switch {
		case os.IsTimeout(err) && !connected:
			c = queueFullCheck(app)
		case os.IsTimeout(err):
			c.Message = fmt.Sprintf("%s took the connection but didn't send its start page within %s", app.Name, humanDuration(appClient.Timeout))
			c.Fix = "If it's only slow, answer the start page at once and do the slow work after. If it's stuck, " + startAgain(app) + "."
		case connected && closedUnanswered(probeHome(app, appClient.Timeout)):
			c.Fix = fmt.Sprintf("It accepted the connection and closed it without answering, as Docker's port forwarding does while a container's app isn't listening yet. "+
				"If it's starting, run `ovenlight check %s` in a moment. Otherwise check the app's own log.", app.Slug)
		}
		c.unanswered = "GET / (" + noAnswer(err, quote) + ")"
		return c
	}
	status := quote(clip(resp.Status, 80)) // the app chose its words
	if resp.StatusCode >= 200 && resp.StatusCode < 400 {
		c.Status, c.Message = statusOK, "GET / returned "+status
		if c.unkept = copies.Unkept("/", resp.StatusCode, resp.Header, homeURL(app.Port, host).Host, len(body)); c.unkept != "" {
			c.unkeptAt = "/"
		} else if resp.StatusCode >= 300 {
			_, _, c.unkeptAt, c.unkept, _ = fetchHome(app, host, quote) // a copy holds the page / leads to
		}
		return c
	}
	c.Status, c.Message, c.Actor = statusFail, "GET / returned "+status, actorAgent
	c.Fix = "Ovenlight opens the app at /, so / must answer with a page or a redirect."
	if message, fix := proxyRejection(app, host, resp.StatusCode); fix != "" {
		c.Message, c.Fix = message, fix
		return c
	}
	if resp.StatusCode == http.StatusUnauthorized {
		c.Fix = "If the app has a sign-in, let / show a page that asks for it: Ovenlight on the phone doesn't show the browser's own sign-in window. " + loginFix
		c.Message += withoutOwner(app, host)
		return c
	}
	if host == "" {
		return c
	}
	if server, fix := hostRejection(resp.StatusCode, body); fix != "" {
		c.Message = fmt.Sprintf("%s refuses the app's tailnet name, %s, with %s, so Ovenlight shows that error", server, host, status)
		c.Fix = fix
	} else if local, _, err := answer("", 0); err == nil && local.StatusCode >= 200 && local.StatusCode < 400 {
		c.Message = fmt.Sprintf("GET / returned %s for the app's tailnet name, %s, though %s for 127.0.0.1: the app answers only host names it knows", status, host, quote(clip(local.Status, 80)))
		c.Fix = `Allow every .ts.net name in the app's allowed hosts setting, such as ALLOWED_HOSTS = [".ts.net", "127.0.0.1", "localhost"] in Django or config.hosts in Rails, then restart it.`
		if app.owner == "" {
			c.Fix += " If the app wants identity headers on / instead, check again once the connector knows the owner."
		}
	}
	c.Message += withoutOwner(app, host)
	return c
}

// withoutOwner says, of a request through the tailnet name, that it carried no identity
// headers because the owner isn't known, which can be why the app refused it.
func withoutOwner(app App, host string) string {
	if host == "" || app.owner != "" {
		return ""
	}
	return ". The owner isn't known yet (the connector reports it once the app's node logs in), so this asked without the identity headers the phone's requests carry; an app that wants them on / answers so too"
}

// hostRejection recognizes a dev server refusing a Host it doesn't know, by the answer
// each one gives, and returns the server's name and the setting that allows it.
func hostRejection(status int, body string) (server, fix string) {
	if status != http.StatusForbidden {
		return "", ""
	}
	switch {
	case strings.Contains(body, "Blocked request. This host") && strings.Contains(body, "angular.json"):
		return "The Angular dev server", `In angular.json, add "allowedHosts": [".ts.net"] to the serve target's options, then restart ng serve.`
	case strings.Contains(body, "Blocked request. This host") && strings.Contains(body, "preview.allowedHosts"):
		return "vite preview", "In vite.config.js (or .ts), set preview: { allowedHosts: ['.ts.net'] }, then restart vite preview."
	case strings.Contains(body, "Blocked request. This host"):
		return "The Vite dev server", "In vite.config.js (or .ts), set server: { allowedHosts: ['.ts.net'] }, then restart the dev server."
	case strings.TrimSpace(body) == "Invalid Host header":
		return "webpack-dev-server", "In webpack.config.js, set devServer: { allowedHosts: ['.ts.net'] }, then restart the dev server."
	}
	return "", ""
}

// lingerCheck reads `loginctl show-user <user> -p Linger --value`. Without linger, systemd
// stops the user's services when their last login ends, such as the SSH session that ran
// the install, and starts them again only at the next login: the apps are offline in between
// and after a restart.
func lingerCheck(lingerOutput, user string) Check {
	if strings.TrimSpace(lingerOutput) == "yes" {
		return Check{ID: "linger", Status: statusOK, Message: "the connector keeps running with nobody logged in, and starts after a restart"}
	}
	return Check{ID: "linger", Status: statusWarn, Actor: actorPerson,
		Message: "the connector runs only while " + user + " is logged in: it stops when the last login ends (an SSH session too), and your apps are offline until the next one",
		Fix:     "Run `sudo loginctl enable-linger " + user + "` in a terminal"}
}

// sleepCheck reads `pmset -g` output and warns when the Mac sleeps on its own, which
// takes every app offline. Something holding sleep off now (caffeinate, a Screen Sharing
// session) still warns: the Mac sleeps once it lets go. With sleep disabled outright
// (`pmset -a disablesleep 1`), it never sleeps, whatever the idle timer says. On a laptop,
// where `pmset -g batt` shows an internal battery, a Mac that doesn't sleep on its own
// otherwise still sleeps when its lid closes.
func sleepCheck(pmsetOutput, battOutput string) Check {
	c := Check{ID: "sleep", Status: statusWarn}
	laptop := internalBattery(battOutput)
	if sleepDisabled(pmsetOutput) {
		c.Status, c.Message = statusOK, "sleep is turned off, so the Mac never sleeps"
		if laptop {
			c.Message += ", even with its lid closed"
		}
		return c
	}
	for _, line := range strings.Split(pmsetOutput, "\n") {
		fields := strings.Fields(line)
		if len(fields) < 2 || fields[0] != "sleep" {
			continue
		}
		minutes, err := strconv.Atoi(fields[1])
		idle := humanDuration(time.Duration(minutes) * time.Minute)
		switch {
		case err == nil && minutes == 0:
			c.Status, c.Message = statusOK, "the Mac doesn't sleep on its own"
			if laptop {
				c.Message += ", but closing its lid puts it to sleep"
			}
		case err == nil:
			c.Message = "the Mac sleeps after " + idle + " idle, and your apps are offline while it does"
			if strings.Contains(line, "sleep prevented by") {
				c.Message = "the Mac sleeps after " + idle + " idle once nothing holds it off (" + strings.Trim(strings.Join(fields[2:], " "), "()") + ")"
			}
			c.Fix = "System Settings > Energy (or Battery > Options on a laptop): turn on Prevent automatic sleeping when the display is off; or run `sudo pmset -c sleep 0`"
			c.Actor = actorPerson
		default:
			c.Message = "couldn't read the sleep setting from pmset: " + line
		}
		return c
	}
	c.Message = "couldn't find the sleep setting in pmset's output"
	return c
}

// sleepDisabled is whether `pmset -g` output shows sleep turned off outright (`pmset -a
// disablesleep 1`).
func sleepDisabled(pmsetOutput string) bool {
	return slices.ContainsFunc(strings.Split(pmsetOutput, "\n"), func(line string) bool {
		return slices.Equal(strings.Fields(line), []string{"SleepDisabled", "1"})
	})
}

// internalBattery is whether `pmset -g batt` output shows a laptop's battery.
func internalBattery(battOutput string) bool { return strings.Contains(battOutput, "InternalBattery") }

// powercfgPath is Windows' own powercfg, not one earlier on PATH or in a folder the
// environment names.
func powercfgPath() string { return filepath.Join(systemDir, "powercfg.exe") }

// systemDir is Windows' system folder, as GetSystemDirectory answers on Windows (see
// pilot_alerts_windows.go).
var systemDir = `C:\Windows\System32`

// powercfgValues is the hex numbers in `powercfg /query` output for one setting, whose
// last two are its value on power and on battery. Its labels are in the system's
// language.
func powercfgValues(powercfgOutput string) []string {
	var values []string
	for _, field := range strings.Fields(powercfgOutput) {
		if strings.HasPrefix(field, "0x") {
			values = append(values, field)
		}
	}
	return values
}

// windowsSleepCheck reads `powercfg /query SCHEME_CURRENT SUB_SLEEP STANDBYIDLE` output, and
// HIBERNATEIDLE's, and warns when the computer sleeps or hibernates on its own while plugged
// in. powercfg's labels are in the system's language, so it reads only the values: the last
// two hex numbers are the setting on power and on battery, in seconds. A computer that
// can't hibernate may give no HIBERNATEIDLE.
func windowsSleepCheck(standby, hibernate string) Check {
	c := Check{ID: "sleep", Status: statusWarn}
	values := powercfgValues(standby)
	if len(values) < 2 {
		c.Message = "couldn't find the sleep setting in powercfg's output"
		return c
	}
	seconds, err := strconv.ParseUint(values[len(values)-2], 0, 32)
	if err != nil {
		c.Message = "couldn't read the sleep setting from powercfg: " + values[len(values)-2]
		return c
	}
	var hibernates uint64
	if values := powercfgValues(hibernate); len(values) >= 2 {
		hibernates, _ = strconv.ParseUint(values[len(values)-2], 0, 32)
	}
	if seconds == 0 && hibernates == 0 {
		c.Status, c.Message = statusOK, "the computer doesn't sleep on its own while plugged in"
		return c
	}
	c.Actor = actorPerson
	does, after := "sleeps", seconds
	if seconds == 0 || hibernates != 0 && hibernates < seconds {
		does, after = "hibernates", hibernates
	}
	c.Message = "the computer " + does + " after " + humanDuration(time.Duration(after)*time.Second) + " idle, and your apps are offline while it does"
	const hibernateFix = "`powercfg /change hibernate-timeout-ac 0`"
	if seconds == 0 {
		c.Fix = "Run " + hibernateFix
		return c
	}
	c.Fix = "Settings > System > Power (Power & battery on a laptop): set sleep when plugged in to Never; or run `powercfg /change standby-timeout-ac 0`"
	if hibernates != 0 {
		c.Fix += ". Then run " + hibernateFix + ", since it hibernates on its own too"
	}
	return c
}

// doctorGOOS is the system whose own checks doctor runs, and doctorOutput runs one of their
// commands and gives its output: variables, so a test gives each system on one computer.
var (
	doctorGOOS   = runtime.GOOS
	doctorOutput = func(name string, arg ...string) ([]byte, error) { return exec.Command(name, arg...).Output() }
)

// sleepFinding is doctor's sleep check, and whether closing a laptop's lid puts it to
// sleep, which the check counts as ok. On Linux it is only about the lid, and ok is false
// when that doesn't put the computer to sleep, or can't be read.
func sleepFinding() (c Check, lid, ok bool) {
	unread := func(err error) Check {
		return Check{ID: "sleep", Status: statusWarn, Message: "couldn't read the sleep setting: " + err.Error()}
	}
	switch doctorGOOS {
	case "darwin":
		out, err := doctorOutput("/usr/bin/pmset", "-g")
		if err != nil {
			return unread(err), false, true
		}
		batt, _ := doctorOutput("/usr/bin/pmset", "-g", "batt")
		c, lid := sleepCheck(string(out), string(batt)), internalBattery(string(batt)) && !sleepDisabled(string(out))
		if lid && c.Status == statusOK {
			c.Message += ". " + lidSetting
		}
		return c, lid, true
	case "windows":
		out, err := doctorOutput(powercfgPath(), "/query", "SCHEME_CURRENT", "SUB_SLEEP", "STANDBYIDLE")
		if err != nil {
			return unread(err), false, true
		}
		hibernate, _ := doctorOutput(powercfgPath(), "/query", "SCHEME_CURRENT", "SUB_SLEEP", "HIBERNATEIDLE")
		c := windowsSleepCheck(string(out), string(hibernate))
		if c.Status != statusOK {
			return c, false, true
		}
		if lid, _ = lidCheck(); lid {
			c.Message += ", but closing its lid puts it to sleep"
		}
		return c, lid, true
	case "linux":
		lid, _ = lidCheck()
		return Check{ID: "sleep", Status: statusOK, Message: "closing the lid puts this computer to sleep and your apps offline"}, lid, lid
	}
	return Check{}, false, false
}

// awakeChecks is doctor's sleep finding where it matters to someone who just published an
// app or made an invite: when it warns with a fix, as for a computer that sleeps on its
// own. lid is for a laptop whose lid puts it to sleep, which doctor counts as ok. Neither
// comes for a setting it can't read.
func awakeChecks() (checks []Check, lid bool) {
	c, lid, ok := sleepFinding()
	if !ok {
		return nil, false
	}
	if c.Fix != "" {
		return []Check{c}, false
	}
	return nil, lid && c.Status == statusOK
}

// lidLine is what publish and share say of a laptop whose lid puts it to sleep, with
// lidSetting on a Mac, whose Settings don't have it.
const (
	lidLine    = "Closing the lid puts this computer to sleep and your apps offline."
	lidSetting = "One setting changes that: https://ovenlight.app/docs/connector#a-laptop-with-its-lid-closed"
)

// printAwake says, after a new app's address and in an invite, what awakeChecks found:
// doctor's finding as doctor prints it, or lidLine, with before printed first.
func printAwake(before string) {
	switch checks, lid := awakeChecks(); {
	case len(checks) > 0:
		fmt.Print(before)
		printChecks(checks, false)
	case lid:
		fmt.Print(before)
		fmt.Println(lidLine)
		if doctorGOOS == "darwin" {
			fmt.Println(lidSetting)
		}
	}
}

// unreachableChecks is check's and doctor's only finding for errDaemonUnreachable.
func unreachableChecks() []Check {
	return []Check{{ID: "daemon", Status: statusFail, Message: errDaemonUnreachable.Error(), Actor: actorAgent}}
}

// runDoctor combines the app checks with what the daemon knows about each node, and
// checks sharing when any app is shareable. f fences each Tailscale login a node reports,
// which whoever signed the node in chose, but the recorded owner's (see fenceStatus).
func runDoctor(cfg *Config, stateDir, configPath string, f *fence) []Check {
	quote := func(login string) string { return f.login(login, login, cfg.Owner) }
	var checks []Check
	p := &paths{config: configPath, state: stateDir}
	reply, err := callDaemon(stateDir, "certs", 2*time.Minute)
	if errors.Is(err, errDaemonUnreachable) {
		return unreachableChecks()
	}
	down := errors.Is(err, errDaemonDown)
	// A state folder the connector refuses keeps this command from asking it (dialDaemon)
	// and each night's update from installing (swapIn). A running connector never judges
	// its folder again, so with the folder's mode changed since it started it may still
	// run, which nothing here can tell without trusting the folder.
	refusedFolder := errors.As(err, new(stateFolderError))
	if err != nil {
		fix := startFix(p)
		if !down {
			fix = daemonFix(p, err)
		}
		checks = append(checks, Check{ID: "daemon", Status: statusFail, Message: err.Error(), Fix: fix, Actor: actorPerson})
	} else {
		checks = append(checks, Check{ID: "daemon", Status: statusOK, Message: fmt.Sprintf("running (pid %d)", reply.PID)})
	}
	now := time.Now()
	u, v := daemonUpdate(stateDir, reply, now)
	u.folderRefused = refusedFolder
	if c := updateFinding(u, v, reply != nil, now); c != nil {
		checks = append(checks, *c)
	}
	if c, _, ok := sleepFinding(); ok {
		checks = append(checks, c)
	}
	switch doctorGOOS {
	case "linux":
		// Only for the user service install.sh sets up: a connector run another way stops
		// with whatever started it, linger or not.
		if _, err := doctorOutput("systemctl", "--user", "is-enabled", "--quiet", "ovenlight"); err == nil {
			u := cmp.Or(os.Getenv("USER"), os.Getenv("LOGNAME"))
			if out, err := doctorOutput("loginctl", "show-user", u, "-p", "Linger", "--value"); err == nil && u != "" {
				checks = append(checks, lingerCheck(string(out), u))
			}
		}
	case "windows":
		if _, err := os.Stat(stateDir); err == nil && !jsonfile.LabeledPrivate(stateDir) {
			checks = append(checks, Check{ID: "label", Status: statusWarn, Actor: actorPerson,
				Message: stateDir + " lacks the label that keeps programs below medium integrity from reading it, so a sandboxed program running as you could read the connector's credential and node keys",
				Fix:     restartFix(p) + ". The connector labels the folder as it starts, and when it can't, its log says why on a line that starts with \"labeling\""})
		}
	}
	checks = append(checks, unlistedChecks(&paths{config: configPath, state: stateDir}, cfg)...)
	checks = append(checks, taggedPrivateChecks(&paths{config: configPath, state: stateDir}, cfg, reply)...)
	if len(cfg.Apps) == 0 {
		return append(checks, Check{ID: "apps", Status: statusWarn, Message: "no apps are published",
			Fix: `ovenlight new "<App Name>" --dir ~/src`, Actor: actorAgent})
	}
	var status *controlReply // the processes the connector runs, for portHeldCheck
	if reply != nil {
		status, _ = callDaemon(stateDir, "status", 10*time.Second)
	}
	if status != nil {
		var slugs []string
		for _, app := range cfg.Apps {
			if app.Run != "" {
				slugs = append(slugs, app.Slug)
			}
		}
		if c, ok := envWarning(status.EnvError, status.Processes, slugs); ok {
			checks = append(checks, c)
		}
	}
	for _, app := range cfg.Apps {
		found := appChecks(withOwner(app, cfg, reply), nodeHost(app, reply), f.wrap)
		connectorDownFix(found, app, err)
		downReason(found, app, status)
		if c := heldByOther(app, status, down, stateDir, f.wrap); c != nil {
			found = append([]Check{*c}, found...)
		}
		checks = append(checks, withPortChoice(found, app, f.wrap)...)
		if c := keepWarmDaysCheck(app); c != nil {
			checks = append(checks, *c)
		}
		if reply == nil {
			continue
		}
		checks = append(checks, nodeChecks(app, reply, p, quote)...)
		if st := nodeStatus(app.Slug, reply); st != nil {
			if c := lockedOutDevicesCheck(*st, f.wrap); c != nil {
				checks = append(checks, *c)
			}
		}
	}
	if c := tailnetLockCheck(reply); c != nil {
		checks = append(checks, *c)
	}
	if reply != nil {
		checks = append(checks, offlineChecks(reply.Apps, p)...)
	}
	checks = append(checks, sharedPortChecks(cfg)...)
	if status != nil {
		checks = append(checks, ownerChecks(status.PilotLight, cfg, p, quote)...)
		checks = append(checks, mailboxChecks(status.PilotLight, now, stateDir)...)
		checks = append(checks, clockChecks(status.PilotLight, cfg.Apps)...)
		checks = append(checks, unheardChecks(status.PilotLight, now)...)
		if len(status.Away) > 0 {
			checks = append(checks, Check{ID: "guests-away", Status: statusWarn, Message: awayWarning(status.Away, f.wrap), Actor: actorPerson})
		}
	}
	var tokenExpires time.Time // as the connector's guest sync read it
	if status != nil {
		tokenExpires = status.TokenExpires
	}
	return append(checks, sharingChecks(cfg, configPath, stateDir, reply, tokenExpires, f.invitee)...)
}

// updateStale is how long without a verified update check doctor warns after, and
// failuresToWarn how many failures in a row of one release.
const (
	updateStale    = 7 * 24 * time.Hour
	failuresToWarn = 3
)

// updateFinding judges the connector, at version v, by what its updater recorded, and
// fetches nothing. An update waiting its turn is ok. Below secure it fails, even with
// updates off, and it warns only when this computer won't update on its own. running says
// the connector answered, so u.SelfUpdating is known.
func updateFinding(u *updateView, v string, running bool, now time.Time) *Check {
	if _, ok := semver(v); !ok {
		return nil // a development build
	}
	byHand := func(release string) string {
		return fmt.Sprintf("Install %s with %s; your apps and node state are kept", release, u.steps())
	}
	last := u.LastCheck
	if last.IsZero() {
		last = u.since
	}
	// stuck is why this computer won't update on its own.
	var stuck *Check
	warn := func(msg, fix string) {
		stuck = &Check{ID: "update", Status: statusWarn, Message: msg, Fix: fix, Actor: actorPerson}
	}
	stale := u.SelfUpdating && now.Sub(last) > updateStale
	failed := u.Failure != nil && u.Failure.Count >= failuresToWarn
	switch {
	case u.NeedsScript:
		warn(fmt.Sprintf("%s needs its install script: an update replaces only the binary, and %s is too old for that", u.Latest, v), byHand(u.Latest))
	case u.Off:
		msg, fix := "updates are off, so the connector installs no release on its own", "Turn them back on with `ovenlight update on`"
		if stale {
			msg += ", and no update check has worked for 7 days, so it can't learn of a new security problem"
			if u.CheckError != "" {
				msg += ": " + u.CheckError
			}
			fix += ". If its checks still fail, install the latest release with " + u.steps()
		}
		warn(msg, fix)
	case failed && strings.Contains(u.Failure.Error, notRunnable):
		fix := "It most likely needs a newer version of the operating system. Once that's installed"
		if runtime.GOOS == "windows" {
			// Any Windows the connector supports runs a new release, so a block is likelier.
			fix = "Windows or its security software may be blocking it, or it may need a newer Windows. Once it's allowed or Windows is updated"
		}
		warn(fmt.Sprintf("%s doesn't run on this computer, so updating to it has failed %d times in a row: %s", u.Failure.Version, u.Failure.Count, u.Failure.Error),
			fix+", the connector installs "+u.Failure.Version+" on its own the next night")
	case failed && u.folderRefused:
		// Each night's try stops at the state folder before anything is swapped (swapIn),
		// and an install by hand refuses it too, so the folder comes first.
		warn(fmt.Sprintf("updating to %s has failed %d times in a row, last on %s: %s", u.Failure.Version, u.Failure.Count, when(u.Failure.At), u.Failure.Error),
			"Make the state folder yours alone, as the daemon finding says, and from then on the next night's update installs "+u.Failure.Version)
	case failed:
		warn(fmt.Sprintf("updating to %s has failed %d times in a row, last on %s: %s", u.Failure.Version, u.Failure.Count, when(u.Failure.At), u.Failure.Error),
			"It tries again each night. "+byHand(u.Failure.Version)+". If it then keeps stopping, install "+v+" again with the steps for an older release in "+olderDocs)
	case running && !u.SelfUpdating:
		warn("the running connector isn't the installed service, so it doesn't update itself",
			serviceFix("Stop the connector started by hand, and start the installed one", serviceCommands[runtime.GOOS].start))
	case stale:
		msg := "no update check has worked for 7 days"
		if u.CheckError != "" {
			msg += ": " + u.CheckError
		}
		warn(msg, "If the check couldn't connect, check that this computer reaches "+updateBase+": its network connection, and any firewall or proxy, "+
			"with the reason on the `updates: fetching` lines in "+defaultLogPath()+". Otherwise, or once it does, install the latest release with "+u.steps())
	}
	// Failed checks warn only after 7 days, but say so before.
	failedCheck := ""
	if u.CheckError != "" {
		failedCheck = "; the last check failed: " + u.CheckError
	}
	switch {
	case u.BelowSecure:
		c := &Check{ID: "update", Status: statusFail, Message: fmt.Sprintf("the connector, %s, has a security problem fixed in %s", v, u.Secure)}
		if stuck != nil {
			c.Message += "; " + stuck.Message
			c.Fix, c.Actor = stuck.Fix, actorPerson
		} else {
			c.Message += failedCheck
			if u.Pending != "" && running {
				c.Fix = "Nothing to do: " + u.Pending + " " + u.installs(now)
			}
		}
		return c
	case stuck != nil:
		return stuck
	}
	cur, _ := semver(v)
	latest, _ := semver(u.Latest)
	var msg string
	switch {
	case u.Pending != "":
		msg = u.Pending + " is out"
		if running {
			msg += ", and " + u.installs(now)
		}
	case u.Latest == "":
		msg = "no update check has worked yet"
	case less(latest, cur):
		// A pulled release: the index went back to the one before it.
		msg = fmt.Sprintf("%s is newer than the latest release, %s, and stays until the next one (checked %s)", v, u.Latest, when(u.LastCheck))
	default:
		msg = fmt.Sprintf("%s is up to date (checked %s)", v, when(u.LastCheck))
	}
	return &Check{ID: "update", Status: statusOK, Message: msg + failedCheck}
}

// heldByOther is portHeldCheck for check and doctor, for an app the connector runs: with
// status, its status reply, while it runs, or with none while it is down, as publish asks.
func heldByOther(app App, status *controlReply, down bool, stateDir string, quote func(string) string) *Check {
	if app.Run == "" || (status == nil && !down) {
		return nil
	}
	return portHeldCheck(app, status, stateDir, quote)
}

// sharedPortChecks warn of two apps published on one port, which publish refuses to set
// up but an older config can have: both reach whatever listens there.
func sharedPortChecks(cfg *Config) []Check {
	var checks []Check
	for i, app := range cfg.Apps {
		for _, other := range cfg.Apps[:i] {
			if other.Port == app.Port {
				move, actor := app, actorAgent
				if app.Shareable { // which only the person can move
					move = other
				}
				if move.Shareable {
					actor = actorPerson
				}
				checks = append(checks, Check{ID: "shared-port", App: move.Slug, Status: statusWarn, Actor: actor,
					Message: fmt.Sprintf("%s (%s) and %s (%s) are both published on port %d, so both open whatever listens there", other.Name, other.Slug, app.Name, app.Slug, app.Port),
					Fix:     otherPortFix(move)})
			}
		}
	}
	return checks
}

// connectorDownFix points an app the connector runs that isn't listening at the daemon
// finding, rather than at its output or its port, when err, what asking the connector
// came to, is that it's down or that its state folder is refused. A connector started
// before its folder's mode changed still runs, so for a refused folder the fix holds
// either way. Doctor and check both go through it.
func connectorDownFix(checks []Check, app App, err error) {
	var fix string
	switch {
	case errors.Is(err, errDaemonDown):
		fix = app.Name + " isn't running because the connector, which runs it, isn't. Once the connector runs, it starts the app (see the daemon finding)."
	case errors.As(err, new(stateFolderError)):
		fix = app.Name + " runs only while the connector does, and the connector won't start with its state folder as it is (see the daemon finding)."
	default:
		return
	}
	for i, c := range checks {
		if c.ID == "port-listening" && c.Status != statusOK && app.Run != "" {
			checks[i].Fix = fix
			checks[i].Actor = actorPerson
		}
	}
}

// credentialCheck is doctor's check of a stored credential that works: OK, with the day an
// API access token expires when that is known, and a warning from tokenWarnDays before.
func credentialCheck(creds tsapi.Credentials, expires, now time.Time) Check {
	if ends := tokenEnds(expires, now); ends != "" {
		return Check{ID: "sharing-credential", Status: statusWarn, Actor: actorPerson, URL: consoleKeys, Message: ends, Fix: newTokenFix}
	}
	works := "Tailscale API credential works (" + creds.Type + " " + creds.Fingerprint() + ")"
	if days, ok := tokenDaysLeft(expires, now); ok && days >= 0 {
		works += ", until " + expires.In(now.Location()).Format("Mon 2 Jan")
	}
	return Check{ID: "sharing-credential", Status: statusOK, Message: works}
}

// nodeHost is the app node's tailnet name as the connector reports it, "" when it
// doesn't know one.
func nodeHost(app App, reply *controlReply) string {
	if st := nodeStatus(app.Slug, reply); st != nil {
		return st.DNSName
	}
	return ""
}

// sharingChecks covers what invites need: the owner recorded, an API credential, a tailnet
// policy that keeps guest devices to their apps, and shareable apps running as tagged nodes.
// tokenExpires is when the API access token expires, zero when that isn't known.
func sharingChecks(cfg *Config, configPath, stateDir string, reply *controlReply, tokenExpires time.Time, invitee func(Invite) string) []Check {
	shareable := false
	for _, app := range cfg.Apps {
		shareable = shareable || app.Shareable
	}
	creds, err := loadCredentials(configPath)
	refused := Check{ID: "sharing-credential", Status: statusFail, Fix: "ovenlight auth set", Actor: actorPerson, URL: consoleKeys}
	if err != nil {
		refused.Message = err.Error()
	}
	if errors.As(err, new(configFolderError)) { // the message says what to do, and a new credential wouldn't help
		refused.Fix, refused.URL = "", ""
	}
	if !shareable && cfg.Owner == "" {
		// A credential stored only to turn off app nodes' key expiry still has to load.
		if err != nil && !errors.Is(err, tsapi.ErrNoCredentials) {
			return []Check{refused}
		}
		return nil
	}
	var checks []Check
	if cfg.Owner == "" {
		checks = append(checks, Check{ID: "sharing-owner", Status: statusFail, Message: "shareable apps, but no owner is recorded, so nobody can use the admin API",
			Fix: "ovenlight setup-sharing --owner <your Tailscale login>", Actor: actorPerson})
	} else {
		checks = append(checks, Check{ID: "sharing-owner", Status: statusOK, Message: "owner is " + cfg.Owner})
		if _, err := validGuestName(cfg.OwnerLabel); cfg.OwnerLabel != "" && err != nil {
			checks = append(checks, Check{ID: "sharing-owner-label", Status: statusWarn, Actor: actorPerson,
				Message: fmt.Sprintf("guests see you as %q, but %v", cfg.OwnerLabel, err), Fix: `ovenlight setup-sharing --owner-label "Name"`})
		}
	}
	if reply == nil || !reply.Dev {
		if err != nil {
			checks = append(checks, refused)
		} else if devices, pol, err := credentialAccess(creds); err != nil {
			c := Check{ID: "sharing-credential", Status: statusWarn, Message: "couldn't check the Tailscale API credential: " + err.Error(),
				Fix: "Run ovenlight doctor again in a few minutes"}
			// Only a refusal says anything of the token.
			if e := (*tsapi.APIError)(nil); errors.As(err, &e) && (e.StatusCode == http.StatusUnauthorized || e.StatusCode == http.StatusForbidden) {
				c = Check{ID: "sharing-credential", Status: statusFail,
					Message: "the Tailscale API credential (" + creds.Type + " " + creds.Fingerprint() + ") doesn't work: " + err.Error(),
					Fix:     "ovenlight auth set, with a new API access token if this one expired", Actor: actorPerson, URL: consoleKeys}
			}
			checks = append(checks, c)
		} else {
			checks = append(checks, credentialCheck(creds, tokenExpires, time.Now()))
			checks = append(checks, policyChecks(pol.Body, devices, stateDir, cfg, invitee)...)
		}
	}
	if reply == nil {
		return checks
	}
	for _, app := range cfg.Apps {
		for _, st := range reply.Apps {
			if st.Slug != app.Slug || (st.State != "serving" && st.State != "running") {
				continue
			}
			if app.Shareable {
				tag := policy.AppTag(app.Slug)
				c := Check{ID: "shareable-node", App: app.Slug, Status: statusOK, Message: "runs as a tagged app node (" + tag + ")"}
				if !slices.Contains(st.Tags, tag) {
					c.Status, c.Message = statusFail, "the app is marked shareable but its node isn't tagged "+tag+", so guests can't reach it"
					c.Fix = "ovenlight publish --slug " + app.Slug + " --shareable"
					c.Actor = actorPerson
				}
				checks = append(checks, c)
			}
			c := Check{ID: "admin-api", App: app.Slug, Status: statusOK, Message: "owner admin API at " + st.AdminURL}
			if st.AdminURL == "" {
				c.Status, c.Message = statusWarn, fmt.Sprintf("the owner admin API isn't up on port %d yet", policy.DefaultAdminPort)
			}
			checks = append(checks, c)
		}
	}
	return checks
}

// policyChecks fail a policy that lets guest devices reach more than their apps, and warn of
// one that lost an app's rules, as the connector's own check does (see checkPolicy), with
// the guest records' keys and the guests the next invite could add. Records it can't read
// count none: status says why.
func policyChecks(body []byte, devices []tsapi.Device, stateDir string, cfg *Config, invitee func(Invite) string) []Check {
	st, _ := loadSharingState(sharingPath(stateDir))
	found, err := judgePolicy(body, policyDevices(devices), st.prospectiveTags(*cfg), cfg)
	if err != nil {
		return []Check{{ID: "sharing-policy", Status: statusWarn, Message: "couldn't check what the tailnet policy lets guest devices reach: " + err.Error()}}
	}
	var checks []Check
	if len(found.risks) > 0 {
		checks = append(checks, Check{ID: "sharing-policy", Status: statusFail, Message: exposureWarning(found.risks), Fix: policyFix(&st, found.risks, invitee), Actor: actorPerson})
	}
	for _, app := range found.lost {
		checks = append(checks, Check{ID: "sharing-rules", App: app.slug, Status: statusWarn, Message: lostRules([]lostApp{app}), Fix: "Run ovenlight setup-sharing in a terminal", Actor: actorPerson})
	}
	return checks
}

// ownerChecks fails each app signed in to a second Tailscale account while that leaves
// this computer no owner (pilotView.TwoOwners), with the way out: an app keeps its login
// through an unpublish, so it goes from that account, and its node signs in again.
func ownerChecks(v *pilotView, cfg *Config, p *paths, quote func(string) string) []Check {
	if v == nil || v.TwoOwners == nil {
		return nil
	}
	var checks []Check
	first := quote(v.TwoOwners.First)
	unpublish := ovenlightCommand() + " unpublish" + pathFlags(p)
	for _, o := range v.TwoOwners.Others {
		login := quote(o.Login)
		// Unpublishing forgets the app, so the command that publishes it again comes first.
		again, publish := "", "publish the app again"
		if app, ok := cfg.Find(o.Slug); ok {
			again, publish = "first copy the command that publishes the app again as it is now: `"+publishAgain(p, app)+"`. Then ", "run that command"
		}
		checks = append(checks, Check{ID: "one-owner", App: o.Slug, Status: statusFail, Actor: actorPerson, URL: consoleMachines,
			Message: fmt.Sprintf("its node is signed in as %s but another app's as %s, so no one owns this computer: "+
				"the admin API turns both away, and notifications and offline alerts reach neither account's phones", login, first),
			Fix: fmt.Sprintf("In the Tailscale admin console signed in as %s, remove %s (Machines). %s: open it in a private browser window and sign in as %s. "+
				"If you can't sign in as %s, %srun `%s`, delete %s (publishing again without deleting it keeps the login), "+
				"%s, and sign in as %s if it asks. "+
				"If %s is the account you meant, do this instead for %s, signing them in as %s",
				login, o.Slug, restartLoginFix(p), first, login, again, unpublish+" "+o.Slug, nodeDir(p.state, o.Slug), publish, first,
				login, strings.Join(v.TwoOwners.FirstApps, ", "), login)})
	}
	return checks
}

// mailboxChecks warns while Pilot Light's mailbox holds back, as status says it.
func mailboxChecks(v *pilotView, now time.Time, stateDir string) []Check {
	if v == nil {
		return nil
	}
	line, fix := mailboxLine(v, now, stateDir)
	if line == "" {
		return nil
	}
	c := Check{ID: "mailbox", Status: statusWarn, Message: line, Fix: fix}
	if fix != "" {
		c.Actor = actorPerson
	}
	return []Check{c}
}

// clockChecks warns while Pilot Light is active and this computer's clock is more than
// relayAhead off the relay's either way, as its last answer gave it. A Keep Warm copy is
// made on this computer's clock and a phone keeps it its app's limit from then (see
// App.keepFor), so behind it leaves that much early, or comes too old to keep for an app
// whose limit it's behind by, and ahead it can stay that much late.
// Behind, with the Offline Alert on, a stamp also goes no further than relayAhead past the
// computer's clock (see stampLocked), so it is that much older than it should be, on top
// of the minutes the relay waits before it sends the alert, and the phones show an alert
// older than alertNews quietly.
func clockChecks(v *pilotView, apps []App) []Check {
	if v == nil || !v.Active {
		return nil
	}
	behind := time.Duration(v.RelayAheadSeconds) * time.Second
	about := humanDuration(behind.Abs().Round(24 * time.Hour))
	// warm are the apps with Keep Warm on, and none those of them whose limit the clock is
	// behind by.
	var warm, none []string
	limit := "its 30 days"
	for _, app := range apps {
		if app.KeepWarm == keepWarmOff {
			continue
		}
		warm = append(warm, app.Name)
		if behind >= app.keepFor() {
			none = append(none, app.Name)
		}
		if app.keepWarmDays() != keepWarmMaxDays {
			limit = "its Keep Warm limit"
		}
	}
	var msg string
	switch {
	case behind >= copyMaxAge || len(none) > 0 && len(none) == len(warm):
		msg = "this computer's clock is about " + about + " behind the relay's, so phones keep no Keep Warm copy that comes through Pilot Light"
	case len(none) > 0:
		msg = "this computer's clock is about " + about + " behind the relay's, so phones keep no Keep Warm copy of " + strings.Join(none, " or ") +
			" that comes through Pilot Light, and the other apps' copies leave phones that much early"
	case behind > relayAhead:
		msg = "this computer's clock is about " + about + " behind the relay's, so a Keep Warm copy that reaches a phone through Pilot Light leaves it that much early"
	case -behind > relayAhead:
		msg = "this computer's clock is about " + about + " ahead of the relay's, so a Keep Warm copy that reaches a phone through Pilot Light can stay on it up to that much past " + limit
	default:
		return nil
	}
	if behind > 0 && v.Alerts {
		msg += ", and an offline alert can reach your phones with no sound or banner"
	}
	return []Check{{ID: "clock", Status: statusWarn, Actor: actorPerson, Message: msg,
		Fix: clockFix}}
}

// publishAgain is the command that publishes app as the config has it now: its name,
// port, Keep Warm setting and command.
func publishAgain(p *paths, app App) string {
	cmd := fmt.Sprintf("%s --name %s --port %d", republish(p, app.Slug), shellQuote(app.Name), app.Port)
	if app.KeepWarm != "" {
		cmd += " --keep-warm " + app.KeepWarm
	}
	if d := app.keepWarmDays(); d != keepWarmMaxDays {
		cmd += fmt.Sprintf(" --keep-warm-days %d", d)
	}
	if app.Run != "" {
		cmd += " --dir " + shellQuote(app.Dir) + " --run " + shellQuote(app.Run)
	}
	return cmd
}

// keyExpiryWarning is how long before a node's key expires doctor warns about it.
const keyExpiryWarning = 30 * 24 * time.Hour

// keyExpiryCheck warns that the node's key expires, and says how to keep it signed in.
func keyExpiryCheck(slug, name string, expiry time.Time) Check {
	return Check{ID: "key-expiry", App: slug, Status: statusWarn,
		Message: "the node's key expires on " + expiry.Local().Format("2 Jan 2006") + ", and then it needs a browser sign-in",
		Fix:     keyExpiryFix(name), Actor: actorPerson, URL: consoleMachines}
}

// keyExpiryNote is what publish says about a new node's key expiry, for a node signed in
// with expiry set, or one waiting for its sign-in, else "". It's a note, not a check:
// doctor's keyExpiryCheck is the warning.
func keyExpiryNote(slug, name string, expiry *time.Time, awaitingLogin bool) string {
	const keep = "To keep it signed in for good, choose Disable key expiry for %s in the Tailscale admin console's Machines page, or store an API access token with `ovenlight auth set` and the connector does it."
	now := time.Now()
	switch {
	case expiry != nil && expiry.Sub(now) < keyExpiryWarning && expiry.After(now):
		return signInEndsLine(slug, *expiry, now)
	case expiry != nil && expiry.After(now):
		return slug + "'s node stays signed in until " + expiry.Local().Format("2 Jan 2006") +
			", then needs a browser sign-in again. Nothing needs doing now, and `ovenlight doctor` warns 30 days before then. " + fmt.Sprintf(keep, orDash(name))
	case awaitingLogin:
		return "Once " + slug + "'s node signs in, it stays signed in for as long as your tailnet's key expiry allows (180 days by default), then needs a browser sign-in again. Nothing needs doing now, and `ovenlight doctor` warns 30 days before it runs out. " + fmt.Sprintf(keep, slug)
	}
	return ""
}

// keyExpiryFix keeps the node called name signed in for good.
func keyExpiryFix(name string) string {
	return "In the Tailscale admin console, Machines, choose Disable key expiry for " + orDash(name) + ", or store an API access token (ovenlight auth set) and the connector does it"
}

// noLinkCheck says why the node hasn't signed in and has had no login link for
// loginLinkWait, or is nil: it can't reach Tailscale's login server, it lost its login after
// running, or its login failed. A shareable app logs in again with reshareCommand. Only the
// person sees to any of these.
func noLinkCheck(st NodeStatus, p *paths) *Check {
	c := &Check{ID: "node-login", App: st.Slug, Status: statusWarn, Actor: actorPerson}
	switch {
	case startingNowhere(st):
		c.Message, c.Fix = noWayOut, offlineFix
		if fix := noServerFix(st.LoginErr); fix == clockFix {
			c.Message, c.Fix = noWayOut+": "+st.LoginErr, fix
		}
	case st.NoServer:
		c.Message = fmt.Sprintf("the node has had no login link for over %v: it %s", loginLinkWait, unreachableText(st.LoginErr))
		c.Fix = noServerFix(st.LoginErr) + "; the node keeps trying, and ovenlight status shows the link once it comes"
	case st.Restart:
		c.Message = "the node lost its login, and asking for a new login link has brought none"
		c.Fix = restartLoginFix(p)
	case st.Shareable && loginRefused(st):
		c.Message, c.Fix = refusedText(st.Name, st.LoginErr), refusedFix(st.Slug)
	case st.LoginErr != "" && st.State != "starting" && !st.Shareable:
		c.Message = "the node's last login failed: " + st.LoginErr
		c.Fix = "Act on that error; the node keeps trying, and ovenlight status shows a login link once one comes"
	default:
		return nil
	}
	return c
}

// lockedOutCheck says the node waits for Tailnet Lock to sign it, and how the person
// signs it, or is nil. A locked-out node runs, and serves if it can.
func lockedOutCheck(st NodeStatus) *Check {
	if st.State != "locked-out" {
		return nil
	}
	return &Check{ID: "node-login", App: st.Slug, Status: statusWarn, Actor: actorPerson, URL: consoleMachines,
		Message: "the node waits to be signed: your tailnet has Tailnet Lock on, so no device can reach it until then",
		Fix:     fmt.Sprintf("Run `%s` on one of your signing computers, or select %s, marked Locked out, on the admin console's Machines page and sign it from one of your signing devices", st.LockSign, st.Slug)}
}

// lockedOutDevicesCheck names the unsigned devices Tailnet Lock keeps from the app, each
// fenced by wrap, since others chose them, or is nil. It tells the person to sign only one
// they expect: any device the policy lets near the app is listed, under the name control
// gives it, and control is what the lock guards against.
func lockedOutDevicesCheck(st NodeStatus, wrap func(string) string) *Check {
	if len(st.LockedOut) == 0 {
		return nil
	}
	names := make([]string, len(st.LockedOut))
	for i, name := range st.LockedOut {
		names[i] = wrap(name)
	}
	return &Check{ID: "tailnet-lock-devices", App: st.Slug, Status: statusWarn, Actor: actorPerson, URL: consoleMachines,
		Message: "Tailnet Lock keeps these unsigned devices from the app, under the names Tailscale gives them: " + andList(names, st.LockMore),
		Fix:     "Sign only a device you expect, such as the phone of someone you just invited: select it, marked Locked out, on the admin console's Machines page and sign it from one of your signing devices, or run the `tailscale lock sign` command shown there on one of your signing computers"}
}

// andList joins names with ", ", and " and " before the last, or before how many more
// there are.
func andList(names []string, more int) string {
	if more > 0 {
		return strings.Join(names, ", ") + fmt.Sprintf(" and %d more", more)
	}
	if len(names) < 2 {
		return strings.Join(names, "")
	}
	return strings.Join(names[:len(names)-1], ", ") + " and " + names[len(names)-1]
}

// tailnetLockCheck says once that Tailnet Lock is on, when an app's node says so, or is nil.
func tailnetLockCheck(reply *controlReply) *Check {
	if reply == nil || !slices.ContainsFunc(reply.Apps, func(st NodeStatus) bool { return st.Lock }) {
		return nil
	}
	return &Check{ID: "tailnet-lock", Status: statusOK, Message: "Tailnet Lock is on, so each new phone has to be signed before it can open your apps"}
}

func nodeChecks(app App, reply *controlReply, p *paths, quote func(string) string) []Check {
	st := nodeStatus(app.Slug, reply)
	if st == nil {
		return []Check{{ID: "node", App: app.Slug, Status: statusFail, Message: "the connector has no node for this app",
			Fix: "Reload the connector: ovenlight publish --slug " + app.Slug + ", or restart it", Actor: actorAgent}}
	}
	login := Check{ID: "node-login", App: app.Slug}
	switch st.State {
	case "serving", "running":
		as := strings.Join(st.Tags, ", ") // a tagged node is no one's
		if as == "" {
			as = quote(st.NodeUser)
		}
		login.Status, login.Message = statusOK, fmt.Sprintf("logged in as %s, its address is %s", orDash(as), orDash(st.URL))
	case "locked-out":
		login = *lockedOutCheck(*st)
		login.Status = statusFail
	case "needs-login":
		login.Status, login.Message = statusFail, "the node needs a one-time login"
		login.Fix = "Open " + st.LoginURL + " and sign in with your Tailscale account"
		if st.LoginURL == "" {
			login.Fix = "The node hasn't given a login link yet: run `ovenlight status` in a moment, which shows it, then open it and sign in with your Tailscale account"
		}
		login.Actor, login.URL = actorPerson, st.LoginURL
		if app.Shareable {
			login.Message = "the node needs to log in again as a shareable app node"
			login.Fix = reshareCommand(app.Slug)
		}
		if c := noLinkCheck(*st, p); c != nil {
			login = *c
			login.Status = statusFail
		}
	case "needs-approval":
		login.Status, login.Message = statusFail, "the node waits for approval: your tailnet has device approval on"
		login.Fix = "Approve " + app.Slug + " in the Tailscale admin console (Machines page)"
		login.Actor, login.URL = actorPerson, consoleMachines
	default:
		login.Status, login.Message = statusWarn, "the node is "+st.State
		if st.Backend != "" {
			login.Message += " (" + st.Backend + ")"
		}
		if c := noLinkCheck(*st, p); c != nil {
			login = *c
		}
	}
	checks := []Check{login}
	if ends := signInEnds(*st, time.Now()); ends != nil {
		checks = append(checks, keyExpiryCheck(app.Slug, st.DNSName, *ends))
	}
	if c := wrongAccountCheck(*st, p, quote); c != nil {
		checks = append(checks, *c)
	}
	if certErr, ok := reply.Certs[app.Slug]; ok && (st.State == "serving" || st.State == "running") {
		state := certReady
		switch {
		case certErr != "" && st.Cert == certFetching: // doctor's wait ran out first
			state = certFetching
		case certErr != "":
			state = certFailed
		}
		c := certificateCheck(app.Slug, st.DNSName, state, certErr)
		if state == certFailed {
			c.offerHTTPSLink(st.HTTPSURL)
		}
		checks = append(checks, c)
	}
	return checks
}

// offerHTTPSLink gives a failed certificate check Tailscale's link that turns HTTPS on,
// when the node has one (see noteHTTPS), in place of the admin console's page.
func (c *Check) offerHTTPSLink(link string) {
	if link != "" {
		c.Fix, c.URL = "Open this link to turn on HTTPS for your tailnet (Ovenlight never uses the Funnel the page also offers, so you can turn it off)", link
	}
}

// certificateFinding is the finding on the app node's HTTPS certificate from a status
// reply, nil when the node doesn't serve yet or the connector predates keepCertificate.
// A failure the node recorded earlier is tried again first, since the person may have
// just turned HTTPS certificates on.
func certificateFinding(p *paths, slug string, reply *controlReply) *Check {
	st := nodeStatus(slug, reply)
	if st != nil && st.Cert == certFailed {
		if again, err := callDaemonWith(p.state, controlRequest{Cmd: "certs", Slug: slug}, time.Minute); err == nil {
			st = cmp.Or(nodeStatus(slug, again), st)
		}
	}
	if st == nil || st.Cert == "" {
		return nil
	}
	c := certificateCheck(slug, st.DNSName, st.Cert, st.CertErr)
	return &c
}

// nodeStatus is the app node's status in a status reply, nil when it has none.
func nodeStatus(slug string, reply *controlReply) *NodeStatus {
	if reply == nil {
		return nil
	}
	for i := range reply.Apps {
		if reply.Apps[i].Slug == slug {
			return &reply.Apps[i]
		}
	}
	return nil
}

// certificateCheck is the finding on a node's HTTPS certificate, in state (see
// keepCertificate), which failed for errText.
func certificateCheck(slug, name, state, errText string) Check {
	c := Check{ID: "certificate", App: slug, Status: statusOK, Message: "HTTPS certificate for " + name + " is available"}
	switch state {
	case certFetching:
		c.Status, c.Message = statusWarn, "the node is still getting its HTTPS certificate, and the phone can't open the app until it has one"
		c.Fix, c.Actor = "Wait a minute, then check again", actorAgent
	case certFailed:
		c.Status, c.Message = statusFail, "can't get an HTTPS certificate: "+errText
		c.Fix = "Turn on MagicDNS and HTTPS Certificates in the Tailscale admin console (DNS page)"
		c.Actor, c.URL = actorPerson, consoleDNS
	}
	return c
}
