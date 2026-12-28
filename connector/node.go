package main

import (
	"cmp"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/net/http/httpproxy"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"tailscale.com/client/local"
	"tailscale.com/client/tailscale/apitype"
	"tailscale.com/envknob"
	"tailscale.com/hostinfo"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/net/netmon"
	"tailscale.com/tailcfg"
	"tailscale.com/tka"
	"tailscale.com/tsnet"
	"tailscale.com/wgengine/netstack"

	"github.com/snowy-ghost/ovenlight/connector/internal/copies"
	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
)

// devOptions point the connector at a local control server (Headscale) for testing.
// They are only accepted with OVENLIGHT_DEV=1 and never used by the installed agent.
type devOptions struct {
	ControlURL      string
	AuthKey         string
	TLSCert         *tls.Certificate // Headscale can't issue ts.net certificates
	Headscale       string           // headscale binary: stands in for the Tailscale API
	HeadscaleConfig string
}

// appNode is one published app: its own tsnet node, named after the slug, serving
// HTTPS on :443 (proxying to the app on 127.0.0.1) and the admin API on :8443.
type appNode struct {
	dir     string
	dev     devOptions
	host    *daemon // sharing, guests and the admin API; nil in unit tests
	authKey string  // a key for the first login: tagged for a shareable node
	// untaggedKey marks authKey as the owner's untagged key: once logged in, the node
	// turns off its key expiry, so it never needs a browser sign-in.
	untaggedKey bool

	srv     *tsnet.Server
	servers []*http.Server  // the ones serving, for close(); guarded by mu
	logs    *restartingFile // backend.log, which close() closes so the node's directory can go
	lc      *local.Client
	whoIs   func(ctx context.Context, remoteAddr string) (*apitype.WhoIsResponse, error)     // lc.WhoIs; tests stub it
	lcStat  func(ctx context.Context) (*ipnstate.Status, error)                              // lc.Status, for peers; tests stub it
	query   func(ctx context.Context, feature string) (*tailcfg.QueryFeatureResponse, error) // lc.QueryFeature; tests stub it
	login   func(ctx context.Context) error                                                  // lc.StartLoginInteractive; tests stub it
	proxy   *httputil.ReverseProxy
	copies  *copies.Store // Keep Warm copies of the app (see copies.go)
	ctx     context.Context
	cancel  context.CancelFunc
	logf    func(format string, args ...any)

	mu          sync.Mutex
	app         App
	cfgOwner    string // the owner login from the config; wins over the node's own user
	ownerSeen   string // the owner's login as the network map spells it (see ownerLogin)
	backend     string // tailscale backend state: NoState, NeedsLogin, Starting, Running...
	authURL     string
	dnsName     string
	selfID      string // stable node ID
	tags        []string
	owner       string // the node's user, for an untagged node
	ownerName   string
	serving     bool
	adminUp     bool
	lastErr     string
	cert        string        // the HTTPS certificate: "" until the node serves, then certFetching, certReady or certFailed
	certErr     string        // why the last try to get it failed
	https       string        // while the running node can't serve HTTPS: httpsAsking, httpsLink or httpsOff (see noteHTTPS)
	httpsURL    string        // with httpsLink, Tailscale's link that turns HTTPS on for the tailnet
	httpsNext   time.Time     // while HTTPS is off, when the connector next asks for that link
	httpsGap    time.Duration // the wait before that ask, doubling from httpsRetry to httpsRetryMax
	httpsAsk    bool          // an ask is under way
	httpsNoWait bool          // with httpsLink, Tailscale said nothing waits for the owner at that link (ShouldWait false)
	meta        *SiteManifest
	metaErr     error
	metaBegun   uint64        // how many reads of the app refreshMeta has begun
	metaFrom    uint64        // which of them meta and metaErr come from
	reread      chan struct{} // closed when siteManifest's reread of the app ends; nil while none runs
	loggedURL   string
	noLinkAt    time.Time     // when the node began waiting for a login link, or to learn whether it needs one; zero when it isn't
	linkAsked   time.Time     // when the connector last asked for a link (see wantsLinkLocked)
	statusAt    time.Time     // the wall clock at the last status read
	outOfTouch  time.Duration // how long awake the running node has been out of touch with Tailscale's servers
	loginErr    string        // tsnet's last login error, from its health warnings
	lockSign    string        // while Tailnet Lock hasn't signed the running node: the command that signs it
	lockOn      bool          // the running node's tailnet has Tailnet Lock on
	lockedOut   []string      // the devices Tailnet Lock keeps from the running node (see applyLock)
	lockMore    int           // and how many more it keeps out
	noLinkLog   bool          // the log has said why no link came, since noLinkAt
	reached     bool          // the node has had a network map this run
	expired     bool          // the node's key has expired
	keyID       string        // authKey's ID until the node first runs, so an unused key can be deleted
	keyMinted   time.Time     // when authKey was minted; it expires appKeyTTL later
	keyExpiry   *time.Time    // when the node's key expires; nil when it doesn't
	signedIn    bool          // the node had a login before this run (its saved state) or has run since

	connMu     sync.Mutex
	guestConns map[string]map[*http.Request]context.CancelFunc // a guest's device ID, or loginKey and an untagged caller's login -> live requests
}

// loginKey starts the key of an untagged caller's live requests, which no device ID does.
const loginKey = "login:"

// nodeDir is where an app's node keeps its tailnet state.
func nodeDir(stateDir, slug string) string { return filepath.Join(stateDir, "nodes", slug) }

// clearNodeState deletes the app's node state but keeps its certs folder, where tsnet keeps
// the certificate for the app's name and the ACME account key that renews it. The node that
// logs in next under the same name serves that certificate rather than asking for one:
// Let's Encrypt issues only 5 a week for one name. It goes through root, the state folder's,
// so a link or junction at nodes or the node's folder that leads out of the state folder is
// refused, and nothing outside it is deleted.
func clearNodeState(root *os.Root, slug string) error {
	dir := filepath.Join("nodes", slug)
	if _, err := root.Stat(filepath.Join(dir, "certs")); errors.Is(err, fs.ErrNotExist) {
		return root.RemoveAll(dir)
	}
	f, err := root.Open(dir)
	if err != nil {
		return err
	}
	entries, err := f.ReadDir(-1)
	f.Close()
	if err != nil {
		return err
	}
	for _, e := range entries {
		if e.Name() != "certs" {
			if err := root.RemoveAll(filepath.Join(dir, e.Name())); err != nil {
				return err
			}
		}
	}
	return nil
}

// nodeLoggedIn reports whether the node in dir has logged in: its state holds a login
// profile, which tsnet saves once the node has one, not just the machine key it saves as
// it starts.
func nodeLoggedIn(dir string) bool { return len(nodeIDs(dir)) > 0 }

// nodeIDs lists the stable IDs of the devices the node in dir has logged in as, from the
// login profiles in its state. They tell this computer's node from another connector's
// node for an app of the same slug, which carries the same tag.
func nodeIDs(dir string) []string {
	var ids []string
	profiles, _ := nodeProfiles(dir)
	for _, p := range profiles {
		ids = append(ids, p.NodeID)
	}
	return ids
}

// nodeLogin is the Tailscale login the node in dir is logged in as, by the current
// profile in its state, or its only one: "" when it never logged in or is tagged, which
// tsnet saves as the user tagged-devices.
func nodeLogin(dir string) string {
	profiles, current := nodeProfiles(dir)
	for _, p := range profiles {
		if login := p.UserProfile.LoginName; (p.Key == current || len(profiles) == 1) && login != "tagged-devices" {
			return login
		}
	}
	return ""
}

// nodeProfiles is the login profiles in the state of the node in dir, none when it
// can't be read, and the key of the current one.
func nodeProfiles(dir string) (profiles map[string]nodeProfile, current string) {
	data, err := jsonfile.ReadFile(filepath.Join(dir, "tailscaled.state"))
	var state map[string][]byte
	if err != nil || json.Unmarshal(data, &state) != nil || json.Unmarshal(state["_profiles"], &profiles) != nil {
		return nil, ""
	}
	return profiles, string(state["_current-profile"])
}

// nodeProfile is what the connector reads of an ipn.LoginProfile.
type nodeProfile struct {
	NodeID      string
	Key         string
	UserProfile struct{ LoginName string }
}

func newAppNode(app App, stateDir string, root *os.Root, dev devOptions, host *daemon) *appNode {
	ctx, cancel := context.WithCancel(context.Background())
	n := &appNode{
		app:        app,
		dir:        nodeDir(stateDir, app.Slug),
		dev:        dev,
		host:       host,
		copies:     openCopies(root, stateDir, app.Slug),
		ctx:        ctx,
		cancel:     cancel,
		guestConns: map[string]map[*http.Request]context.CancelFunc{},
	}
	n.copies.SetMaxAge(app.maxAge())
	prefix := "[" + app.Slug + "] "
	n.logf = func(format string, args ...any) { log.Printf(prefix+format, args...) }
	n.proxy = &httputil.ReverseProxy{
		Rewrite:        n.rewrite,
		ModifyResponse: n.answer,
		FlushInterval:  -1, // stream: server-sent events and long polls must not buffer
		Transport:      newAppTransport(),
		ErrorHandler:   n.noAnswer,
		ErrorLog:       log.New(log.Writer(), prefix, log.LstdFlags),
	}
	return n
}

// statusGone is what the access log keeps for a request that ended before the app
// answered, as nginx logs one: the caller left, or the connector ended it.
const statusGone = 499

// noAnswer is the proxy's ErrorHandler, for a request the app gave no answer. A live
// page's event stream ends with the connection: a browser opens one again by itself after a
// dropped connection, and never after a 502.
func (n *appNode) noAnswer(w http.ResponseWriter, r *http.Request, err error) {
	code := statusGone
	if r.Context().Err() == nil {
		code = http.StatusBadGateway
		n.logf("upstream error %s %s: %v", logMethod(r.Method), logPath(r.URL.Path), err)
		if r.Method != http.MethodGet || !strings.Contains(r.Header.Get("Accept"), "text/event-stream") {
			textError(w, code, codeUnavailable, fmt.Sprintf("%s isn't responding on its computer right now. Try again in a moment.", n.App().Name))
			return
		}
	}
	if rec, ok := w.(*statusRecorder); ok {
		rec.status = code
	}
	panic(http.ErrAbortHandler) // the server ends the connection, with nothing sent or logged
}

// appTransport carries the proxy's requests to the app on 127.0.0.1. Only a request Go sends
// again when the app closes a kept connection under it, a GET, HEAD, OPTIONS or TRACE with
// no body, rides a kept connection. Every other one, each write above all, gets a connection
// of its own: on a kept one, the app closing it for idleness just as the write goes out
// answers 502, and the app may or may not have taken the write.
type appTransport struct{ kept, own *http.Transport }

func newAppTransport() appTransport {
	dial := (&net.Dialer{Timeout: 5 * time.Second}).DialContext
	return appTransport{
		kept: &http.Transport{DialContext: dial, MaxIdleConnsPerHost: 16, IdleConnTimeout: 90 * time.Second},
		own:  &http.Transport{DialContext: dial, DisableKeepAlives: true},
	}
}

func (t appTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	if r.Body == nil || r.Body == http.NoBody {
		switch r.Method {
		case http.MethodGet, http.MethodHead, http.MethodOptions, http.MethodTrace:
			return t.kept.RoundTrip(r)
		}
	}
	return t.own.RoundTrip(r)
}

func (n *appNode) App() App {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.app
}

// setApp applies a config change (name or port) without restarting the node.
func (n *appNode) setApp(app App) {
	n.mu.Lock()
	changed := n.app != app
	n.app = app
	n.mu.Unlock()
	n.copies.SetMaxAge(app.maxAge())
	if changed {
		n.logf("now proxying %q to 127.0.0.1:%d", app.Name, app.Port)
	}
	go n.refreshMeta()
}

// setOwner applies the configured owner login. When that changes who owns the app, the live
// requests of anyone else signed in end, a WebSocket and a page's event stream among them:
// everyone's when no owner is known.
func (n *appNode) setOwner(login string) {
	n.mu.Lock()
	was := cmp.Or(n.cfgOwner, n.owner)
	n.cfgOwner = login
	owner := cmp.Or(n.cfgOwner, n.owner)
	n.mu.Unlock()
	if sameUser(owner, was) {
		return
	}
	n.connMu.Lock()
	var theirs []string
	for key := range n.guestConns {
		if who, ok := strings.CutPrefix(key, loginKey); ok && !sameUser(who, owner) {
			theirs = append(theirs, key)
		}
	}
	n.connMu.Unlock()
	for _, key := range theirs {
		n.dropGuest(key)
	}
}

func (n *appNode) upstream() *url.URL {
	return upstreamOf(n.App())
}

// upstreamOf is where an app with this config listens.
func upstreamOf(app App) *url.URL {
	return &url.URL{Scheme: "http", Host: net.JoinHostPort("127.0.0.1", strconv.Itoa(app.Port))}
}

func (n *appNode) start() error {
	if err := jsonfile.MkdirPrivate(n.dir); err != nil {
		return err
	}
	loggedIn := nodeLoggedIn(n.dir)
	if loggedIn {
		n.mu.Lock()
		n.signedIn = true
		n.mu.Unlock()
	}
	authKey := n.dev.AuthKey
	if n.authKey != "" {
		authKey = n.authKey
	}
	// A tagged key tags the node by itself. Without one, a shareable app's first
	// (interactive) login asks for the tag. An existing node keeps its identity;
	// converting it is makeShareable's job.
	var tags []string
	if n.App().Shareable && n.authKey == "" && !loggedIn {
		tags = []string{policy.AppTag(n.App().Slug)}
	}
	var logf func(string, ...any)
	n.logs, logf = backendLogger(filepath.Join(n.dir, "backend.log"))
	// Names the app in the device information the node sends Tailscale, as tsnet apps
	// such as golinks do.
	hostinfo.SetApp("ovenlight")
	// A node never starts on a network map saved to disk, even in a build that links the
	// cache (one from source): a saved map hides a guest's removal until control answers.
	envknob.Setenv("TS_USE_CACHED_NETMAP", "false")
	signIn := proxySignIn()
	n.srv = &tsnet.Server{
		Dir:           n.dir,
		Hostname:      n.App().Slug,
		ControlURL:    n.dev.ControlURL,
		AuthKey:       authKey,
		AdvertiseTags: tags,
		Logf:          logf,
		UserLogf: func(format string, args ...any) {
			// tsnet's own login hint talks about TS_AUTHKEY; watch() prints a clearer one.
			if msg := fmt.Sprintf(format, args...); !strings.Contains(msg, "go to: ") {
				n.logf("%s", msg)
			}
		},
	}
	if err := n.srv.Start(); err != nil {
		// A start that fails partway leaves what tsnet began running, its netstack's
		// goroutines among them, and each reload tries the node again. Close stops it all,
		// once tsnet got far enough to have anything to stop (Sys is set).
		if n.srv.Sys() != nil {
			n.srv.Close()
		}
		n.logs.Close()
		return err
	}
	if signIn {
		stopUpload(n.srv.LogtailWriter())
	}
	setTimeWait(n.srv, n.logf)
	lc, err := n.srv.LocalClient()
	if err != nil {
		n.close()
		return err
	}
	n.lc, n.whoIs, n.lcStat, n.query, n.login = lc, lc.WhoIs, lc.Status, lc.QueryFeature, lc.StartLoginInteractive
	go n.watch()
	go n.serve(443, n, func(up bool, errText string) { n.setServing(up, errText) })
	go n.serve(policy.DefaultAdminPort, n.adminHandler(), func(up bool, _ string) {
		n.mu.Lock()
		n.adminUp = up
		n.mu.Unlock()
	})
	go n.refreshMeta()
	return nil
}

// proxySignIn is whether the proxy this computer's environment names has a sign-in in its
// address. Tailscale keeps the address in its state of the network, which it logs as each
// node starts and as the network changes, so then the state is read for this computer
// itself, which goes through no proxy, before the first node starts.
var proxySignIn = sync.OnceValue(func() bool {
	env := httpproxy.FromEnvironment()
	if !strings.Contains(env.HTTPSProxy+env.HTTPProxy, "@") {
		return false
	}
	netmon.LoginEndpointForProxyDetermination = "https://localhost/"
	return true
})

// stopUpload has a node send no more of its backend log to Tailscale, whose errors can name
// the proxy. Tailscale's switch for a whole program (TS_NO_LOGS_NO_SUPPORT) also stops a
// node on a tailnet with network flow logs, which this leaves going.
func stopUpload(backend io.Writer) {
	if upload, ok := backend.(interface{ SetEnabled(bool) }); ok {
		upload.SetEnabled(false)
	}
}

// timeWait is how long an app's node holds a connection it closed. tsnet takes connections
// through gVisor's forwarder with no listening endpoint, so a new SYN on a four-tuple the
// node still holds in TIME_WAIT is dropped until it ends (60 s by default), and a phone that
// picks that port again waits for it.
const timeWait = time.Second

func setTimeWait(srv *tsnet.Server, logf func(string, ...any)) {
	ns, _ := srv.Sys().Netstack.GetOK()
	impl, ok := ns.(*netstack.Impl)
	if !ok {
		logf("can't shorten TIME_WAIT: no netstack (%T)", ns)
		return
	}
	opt := tcpip.TCPTimeWaitTimeoutOption(timeWait)
	if err := impl.SetTransportProtocolOption(tcp.ProtocolNumber, &opt); err != nil {
		logf("can't shorten TIME_WAIT: %v", err)
	}
}

// closeGrace is how long a closing node goes on carrying packets once its servers have
// closed their connections, so the pages open on phones hear that theirs ended. They would
// otherwise wait on a connection nothing answers any more.
const closeGrace = 250 * time.Millisecond

func (n *appNode) close() {
	n.cancel()
	n.mu.Lock()
	servers := n.servers
	n.servers = nil
	n.mu.Unlock()
	for _, hs := range servers {
		hs.Close()
	}
	if len(servers) > 0 {
		time.Sleep(closeGrace)
	}
	if n.srv != nil {
		n.srv.Close()
	}
	n.copies.Flush()
	if n.logs != nil {
		n.logs.Close() // Windows can't delete the directory while it's open
	}
}

// watch polls the node's status: quickly while it starts or waits for login, slowly
// once it runs. It records the owner login used for the role decision.
func (n *appNode) watch() {
	var expiryTried time.Time // the last try to turn off key expiry, until one works
	expiryOff := false
	for {
		interval := 2 * time.Second
		if n.refreshStatus() {
			interval = 15 * time.Second
			if !expiryOff && time.Since(expiryTried) >= keyExpiryRetry && n.wantsKeyExpiryOff() {
				expiryTried = time.Now()
				expiryOff = n.disableKeyExpiry() == nil
			}
		}
		select {
		case <-n.ctx.Done():
			return
		case <-time.After(interval):
		}
	}
}

// refreshStatus reads the node's state, MagicDNS name and owner, and reports whether
// the node is running.
func (n *appNode) refreshStatus() bool {
	ctx, cancel := context.WithTimeout(n.ctx, 5*time.Second)
	defer cancel()
	st, err := n.lc.Status(ctx)
	if err != nil {
		return false
	}
	// Before applyStatus, so the node never shows its name and tags as running before it
	// shows whether Tailnet Lock keeps it locked out. A failed read keeps the last one.
	if st.BackendState != "Running" {
		n.applyLock(nil)
	} else if lock, err := n.lc.TailnetLockStatus(ctx); err == nil {
		n.applyLock(lock)
	}
	return n.noteStatus(st)
}

// noteStatus records a read of the node's status, and reports whether it runs: what HTTPS
// waits for first, so status never shows the node running without it.
func (n *appNode) noteStatus(st *ipnstate.Status) bool {
	n.noteHTTPS(st)
	return n.applyStatus(st)
}

// What a running node that can't serve HTTPS waits for, as status reports it.
const (
	httpsAsking = "asking" // the connector is asking Tailscale for the link that turns HTTPS on
	httpsLink   = "link"   // Tailscale gave that link, and the node waits for the owner to accept it
	httpsOff    = "off"    // no link came: the owner turns HTTPS on in the admin console, as before
)

// While HTTPS is off, the connector asks for the link again after httpsRetry, then after
// twice as long each time, up to httpsRetryMax, whatever the last answer was: a link can
// go stale, and a member who isn't an admin, or Headscale, gets none.
const (
	httpsRetry    = 5 * time.Minute
	httpsRetryMax = 24 * time.Hour
)

// noteHTTPS asks Tailscale for the link that turns on HTTPS certificates for the tailnet,
// as `tailscale serve` does, while the running node can't serve HTTPS for want of them, so
// the owner needn't find the admin console's DNS page. The node serves HTTPS once MagicDNS
// is on and it has a certificate domain, which is what tsnet's ListenTLS checks. Only a
// node without the "https" capability asks, as `tailscale serve` does: one that has it but
// can't serve, as where MagicDNS is off, gets no link.
func (n *appNode) noteHTTPS(st *ipnstate.Status) {
	running := st.BackendState == "Running" && st.Self != nil && n.dev.TLSCert == nil
	served := running && st.CurrentTailnet != nil && st.CurrentTailnet.MagicDNSEnabled && len(st.CertDomains) > 0
	n.mu.Lock()
	defer n.mu.Unlock()
	if st.Self != nil && st.Self.ID != "" && n.selfID != "" && string(st.Self.ID) != n.selfID { // logged in again, perhaps to another tailnet: the last answer was for the old node
		n.https, n.httpsURL, n.httpsNoWait, n.httpsNext, n.httpsGap = "", "", false, time.Time{}, 0
	}
	switch {
	case served:
		if n.https != "" {
			n.logf("HTTPS certificates are on")
		}
		n.https, n.httpsURL, n.httpsNext, n.httpsGap = "", "", time.Time{}, 0
	case !running: // the last answer stands for when it runs again
	case st.Self.HasCap(tailcfg.CapabilityHTTPS):
		n.https, n.httpsURL = httpsOff, ""
	case !n.httpsAsk && !time.Now().Before(n.httpsNext):
		n.httpsGap = min(max(2*n.httpsGap, httpsRetry), httpsRetryMax)
		n.httpsNext, n.httpsAsk = time.Now().Add(n.httpsGap), true
		if n.https == "" {
			n.https = httpsAsking
		}
		go n.askHTTPS()
	}
}

// askHTTPS asks Tailscale for the link that turns on HTTPS (see noteHTTPS), and keeps the
// answer. A failed ask keeps the last one.
func (n *appNode) askHTTPS() {
	ctx, cancel := context.WithTimeout(n.ctx, 30*time.Second)
	defer cancel()
	info, err := n.query(ctx, "serve")
	n.mu.Lock()
	defer n.mu.Unlock()
	n.httpsAsk = false
	switch {
	case n.https == "": // the node got HTTPS, or stopped running, meanwhile
	case err != nil:
		n.logf("couldn't ask Tailscale for the link that turns on HTTPS: %v", err)
		if n.https == httpsAsking {
			n.https = httpsOff
		}
	case info == nil || info.URL == "" || info.Complete:
		if info == nil {
			info = &tailcfg.QueryFeatureResponse{}
		}
		n.logf("Tailscale gave no link to turn on HTTPS (complete %t): %q", info.Complete, info.Text)
		n.https, n.httpsURL = httpsOff, ""
	default:
		if info.URL != n.httpsURL {
			n.logf("HTTPS certificates are off for the tailnet. This link turns them on: %s", info.URL)
		}
		n.https, n.httpsURL, n.httpsNoWait = httpsLink, info.URL, !info.ShouldWait
	}
}

// applyLock records what Tailnet Lock says of the running node, nil when it isn't
// running: whether the lock is on; while the node is locked out, the command that signs
// it, as `tailscale lock status` gives it, which signs each later key of the node too;
// and the devices the lock keeps from the node because nobody has signed them, the first
// maxLockedOut by name and the rest counted. A device kept out for another reason, such
// as an old key it has since rotated, isn't one.
func (n *appNode) applyLock(lock *ipnstate.TailnetLockStatus) {
	sign, on := "", lock != nil && lock.Enabled
	if on && !lock.NodeKeySigned && lock.NodeKey != nil && !lock.PublicKey.IsZero() {
		sign = "tailscale lock sign " + lock.NodeKey.String() + " " + lock.PublicKey.CLIString()
	}
	var out []string
	more := 0
	if on {
		for _, p := range lock.FilteredPeers {
			// A signature, if not a valid one, isn't a device nobody signed (an old key since
			// rotated, say). The name is the one the device's owner chose, as control relays
			// it: kept to a DNS label's 63 bytes, without control characters, and fenced by
			// the surfaces (see fenceStatus).
			if p.NodeKeySignature.SigKind == tka.SigInvalid {
				out = append(out, cmp.Or(logText(strings.Split(p.Name, ".")[0], 63), p.NodeKey.ShortString()))
			}
		}
		slices.Sort(out) // FilteredPeers comes in map order: sorted, each refresh names the same devices
		if len(out) > maxLockedOut {
			out, more = out[:maxLockedOut], len(out)-maxLockedOut
		}
	}
	n.mu.Lock()
	defer n.mu.Unlock()
	if sign != "" && n.lockSign == "" {
		n.logf("locked out by Tailnet Lock until it is signed: %s", sign)
	}
	n.lockSign, n.lockOn, n.lockedOut, n.lockMore = sign, on, out, more
}

// maxLockedOut is how many of the devices Tailnet Lock keeps from a node it names.
const maxLockedOut = 10

// applyStatus records the node's status, as refreshStatus reads it. A node's first name
// brings a mailbox round, since a round before it left the app's copies as they were.
// The owner's name as apps are shown it, when the network map has their profile, is
// noted from the start, before any request of theirs.
func (n *appNode) applyStatus(st *ipnstate.Status) bool {
	named, ownerShown, ownerLogin, person, says := false, "", "", "", false
	defer func() {
		if says && n.host != nil {
			n.host.notePerson(n, person)
		}
		if named && n.host != nil {
			n.host.pilot.pokeMailbox()
		}
		if n.host != nil {
			n.host.noteOwnerName(ownerLogin, ownerShown)
		}
	}()
	n.mu.Lock()
	defer n.mu.Unlock()
	if st.BackendState != n.backend {
		n.logf("node state %s", st.BackendState)
		n.noLinkAt, n.noLinkLog = time.Time{}, false
	}
	n.backend = st.BackendState
	now := time.Now().Round(0) // the wall clock, whose gaps show a sleep (see awakeFor)
	if st.BackendState == "Running" && st.Self != nil && !st.Self.Online {
		n.outOfTouch += awakeFor(n.statusAt, now)
	} else {
		n.outOfTouch = 0
	}
	n.statusAt = now
	n.authURL = st.AuthURL
	n.loginErr = ""
	for _, h := range st.Health {
		if e, ok := strings.CutPrefix(h, loginErrorHealth); ok {
			n.loginErr = e
		}
	}
	if st.Self != nil {
		n.reached = n.reached || st.Self.InNetworkMap
		n.expired = st.Self.Expired || st.Self.KeyExpiry != nil && time.Now().After(*st.Self.KeyExpiry)
	}
	if n.wantsLinkLocked() && time.Since(n.linkAsked) >= linkRetry {
		n.linkAsked = time.Now()
		go n.askLink()
	}
	switch {
	case st.BackendState != "NeedsLogin" && st.BackendState != "NoState" || st.AuthURL != "":
		n.noLinkAt, n.noLinkLog = time.Time{}, false
	case n.noLinkAt.IsZero():
		n.noLinkAt = time.Now()
	case time.Since(n.noLinkAt) >= loginLinkWait && !n.noLinkLog:
		n.noLinkLog = true
		switch loginErr, unreachable, restart := n.noLinkLocked(); {
		case unreachable:
			n.logf("not signed in, and no login link, after %v: the node %s. %s", loginLinkWait, unreachableText(loginErr), noServerFix(loginErr))
		case restart:
			n.logf("no login link after %v: the node lost its login; restart the connector to get a new link", loginLinkWait)
		case loginErr != "":
			n.logf("no login link after %v: the last login error was: %s", loginLinkWait, loginErr)
		}
	}
	if st.BackendState == "Running" {
		n.keyID = "" // logged in, so the key is spent
		n.signedIn = true
	}
	if st.Self != nil {
		name := strings.TrimSuffix(st.Self.DNSName, ".")
		named = n.dnsName == "" && name != ""
		n.dnsName = name
		n.selfID = string(st.Self.ID)
		n.keyExpiry = st.Self.KeyExpiry
		n.tags = nil
		if st.Self.Tags != nil {
			n.tags = st.Self.Tags.AsSlice()
		}
		owner, ownerName := "", ""
		if len(n.tags) == 0 {
			owner, ownerName = st.User[st.Self.UserID].LoginName, st.User[st.Self.UserID].DisplayName
		}
		if owner != n.owner && owner != "" {
			n.logf("owner is %s", owner)
		}
		n.owner, n.ownerName = owner, ownerName
		// Only a network map names the node's person: tagged, or its user's login. Without
		// one, as after a restart with an expired key, it stays as its saved login names.
		person, says = owner, owner != "" || len(n.tags) > 0
	}
	if login := cmp.Or(n.cfgOwner, n.owner); login != "" {
		for _, u := range st.User {
			if sameUser(u.LoginName, login) {
				ownerShown, ownerLogin, n.ownerSeen = cmp.Or(u.DisplayName, u.LoginName), login, u.LoginName
			}
		}
	}
	if st.BackendState == "NeedsLogin" && st.AuthURL != "" && st.AuthURL != n.loggedURL {
		n.loggedURL = st.AuthURL
		if n.app.Shareable {
			log.Printf("\n\n    LOGIN NEEDED for %q: run `%s`\n\n", n.app.Name, reshareCommand(n.app.Slug))
		} else {
			log.Printf("\n\n    LOGIN NEEDED for %q: open this link and sign in to Tailscale with %s\n    %s\n\n", n.app.Name, phoneAccount, st.AuthURL)
		}
	}
	return st.BackendState == "Running"
}

// loginLinkWait is how long a node waits for a login link before the connector says why
// none came. A link comes within seconds when it can.
const loginLinkWait = 30 * time.Second

// loginErrorHealth starts tsnet's health warning that holds its last login error.
const loginErrorHealth = "You are logged out. The last login error was: "

// linkRetry is how long after asking for a login link a node that still has none asks again.
const linkRetry = 3 * time.Minute

// wantsLinkLocked is whether the connector asks for the node's login link: tsnet asks only
// as it starts, so a node whose key expires later would get none until the connector
// restarts. One removed from the tailnet stays Running and out of touch, so it isn't known
// to need a login before a restart (see offlineChecks). A shareable or tagged node asks
// for none, as it logs in again with reshareCommand, nor does one waiting for its first
// login, which tsnet asked for.
func (n *appNode) wantsLinkLocked() bool {
	return n.backend == "NeedsLogin" && n.authURL == "" && n.login != nil && (n.reached || n.expired) && !n.app.Shareable && len(n.tags) == 0
}

// askLink asks Tailscale for a login link, which the status then shows. It opens no browser.
func (n *appNode) askLink() {
	ctx, cancel := context.WithTimeout(n.ctx, 30*time.Second)
	defer cancel()
	if err := n.login(ctx); err != nil && n.ctx.Err() == nil {
		n.logf("couldn't ask Tailscale for a new login link: %v", err)
	}
}

// noLinkLocked says why the node has had no login link for loginLinkWait, or hasn't learnt
// whether it needs one: its last login error, whether it can't reach Tailscale's login
// server, and whether it needs the connector restarted. Only a node that hasn't reached the
// server this run, and whose key hasn't expired, counts as unreachable, and only while it
// has no error or one from a request that got no answer. A node that lost its login and got
// no link by asking (see wantsLinkLocked) gets one when the connector restarts.
func (n *appNode) noLinkLocked() (loginErr string, unreachable, restart bool) {
	if n.noLinkAt.IsZero() || time.Since(n.noLinkAt) < loginLinkWait {
		return "", false, false
	}
	unreachable = !n.reached && !n.expired && (n.loginErr == "" || unansweredLogin.MatchString(n.loginErr))
	return n.loginErr, unreachable, n.backend == "NeedsLogin" && (n.reached || n.expired) && !n.app.Shareable && len(n.tags) == 0
}

// unansweredLogin matches a login error from a request that got no answer, which Go's
// HTTP client words with the method and quoted URL, as in
// `fetch control key: Get "https://...": dial tcp ...`.
var unansweredLogin = regexp.MustCompile(`\b(Get|Post) "[^"]*": `)

// unreachableText says the node can't reach Tailscale's login server, and why if known.
func unreachableText(loginErr string) string {
	if loginErr == "" {
		return "can't reach Tailscale's login server"
	}
	return "can't reach Tailscale's login server: " + loginErr
}

// reshareCommand logs a shareable app's node back in. Its login link would sign it in
// untagged, as whoever opens it.
func reshareCommand(slug string) string {
	return "ovenlight publish --slug " + slug + " --shareable"
}

// wantsKeyExpiryOff reports whether the connector should turn off the running node's key
// expiry: it logged in with the owner's untagged key, or it is an untagged node of the
// owner's whose key still expires (a browser login) and an API credential is stored. A
// stored one that doesn't load counts, so disableKeyExpiry logs why.
func (n *appNode) wantsKeyExpiryOff() bool {
	if n.untaggedKey {
		return true
	}
	if n.host == nil {
		return false
	}
	n.mu.Lock()
	user, expires := n.owner, n.keyExpiry != nil // owner is empty for a tagged node
	n.mu.Unlock()
	if user == "" || !expires {
		return false
	}
	d := n.host
	d.mu.Lock()
	owner := d.appOwner(d.cfg)
	d.mu.Unlock()
	if !policy.EqualFoldASCII(user, owner) {
		return false
	}
	_, err := d.api()
	return !errors.Is(err, tsapi.ErrNoCredentials)
}

// keyExpiryRetry is how often watch tries again to turn off key expiry until it works,
// so a new credential (`ovenlight auth set`) takes effect without a restart.
const keyExpiryRetry = time.Hour

// disableKeyExpiry turns off the logged-in node's key expiry through the API, once.
func (n *appNode) disableKeyExpiry() error {
	api, err := n.host.api()
	if err == nil {
		ctx, cancel := context.WithTimeout(n.ctx, apiTimeout) // closing the node stops it
		err = withAuthHint(api.DisableKeyExpiry(ctx, n.deviceID()), n.host.configPath)
		cancel()
	}
	if err != nil {
		if n.ctx.Err() == nil { // a closed node isn't tried again
			n.logf("couldn't turn off its key expiry (tried again within the hour; until then it expires as after a browser sign-in): %v", err)
		}
		return err
	}
	n.logf("key expiry turned off")
	return nil
}

// taggedLoginPending reports whether the node's first login is under way with a tagged
// key it can still use: not spent (the node never ran) and not expired.
func (n *appNode) taggedLoginPending() bool {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.authKey != "" && !n.untaggedKey && n.keyID != "" && time.Since(n.keyMinted) < appKeyTTL
}

// dropUnusedKey deletes the node's first-login key if the node never ran with it, as
// when it didn't start or was unpublished first. It is best effort, like dropKey.
func (n *appNode) dropUnusedKey() {
	n.mu.Lock()
	id := n.keyID
	n.keyID = ""
	n.mu.Unlock()
	if id == "" {
		return
	}
	api, err := n.host.api()
	if err != nil {
		n.logf("couldn't delete the unused auth key %s: %v", id, err)
		return
	}
	n.host.dropKey(api, n.App().Slug, id)
}

// serve waits for the node to come up (through login if needed), then serves HTTPS on
// the port until the node closes. Certificate or HTTPS setup errors are retried slowly.
// report tells the caller whether the port is up.
func (n *appNode) serve(port int, handler http.Handler, report func(up bool, errText string)) {
	for attempt := 0; ; attempt++ {
		ln, err := n.listen(port)
		if err == nil {
			n.refreshStatus() // the owner must be known before the first request
			if port == 443 {
				n.warmCertificate() // before it reports serving, so status never shows one without the other
			}
			report(true, "")
			if port == 443 {
				n.logf("serving https://%s/ -> %s", n.DNSName(), n.upstream())
			} else {
				n.logf("admin API on https://%s:%d/", n.DNSName(), port)
			}
			hs := &http.Server{
				Handler:           handler,
				ReadHeaderTimeout: 30 * time.Second,
				IdleTimeout:       2 * time.Minute,
				MaxHeaderBytes:    64 << 10,
				ErrorLog:          log.New(log.Writer(), "["+n.App().Slug+"] ", log.LstdFlags),
				// A WebSocket's connection is no longer the server's to close. The proxy
				// closes it when its request's context ends, which the node's ends.
				BaseContext: func(net.Listener) context.Context { return n.ctx },
			}
			n.mu.Lock()
			if n.ctx.Err() == nil {
				n.servers = append(n.servers, hs) // close closes it
			} else {
				hs.Close() // the node closed meanwhile, so Serve returns at once
			}
			n.mu.Unlock()
			err = hs.Serve(ln)
			report(false, "")
		}
		if n.ctx.Err() != nil {
			return
		}
		report(false, err.Error())
		n.logf("can't serve :%d yet: %v", port, err)
		select {
		case <-n.ctx.Done():
			return
		case <-time.After(min(30*time.Second, time.Duration(attempt+1)*5*time.Second)):
		}
	}
}

func (n *appNode) listen(port int) (net.Listener, error) {
	addr := ":" + strconv.Itoa(port)
	if n.dev.TLSCert == nil {
		return n.srv.ListenTLS("tcp", addr) // blocks until the node is up
	}
	if _, err := n.srv.Up(n.ctx); err != nil {
		return nil, err
	}
	ln, err := n.srv.Listen("tcp", addr)
	if err != nil {
		return nil, err
	}
	return tls.NewListener(ln, &tls.Config{Certificates: []tls.Certificate{*n.dev.TLSCert}}), nil
}

func (n *appNode) setServing(serving bool, errText string) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.serving = serving
	n.lastErr = errText
}

func (n *appNode) DNSName() string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.dnsName
}

// ownerLogin is who counts as the owner: the configured owner, or else the user who
// owns an untagged node. A tagged node without a configured owner has none. The
// configured owner, which setup may have taken typed in another case, is spelled as the
// network map spells their login once it holds their profile, as every request and
// registration of theirs is, so the owner's copies and starters are kept under one ID.
func (n *appNode) ownerLogin() string {
	n.mu.Lock()
	defer n.mu.Unlock()
	switch {
	case n.cfgOwner == "":
		return n.owner
	case sameUser(n.ownerSeen, n.cfgOwner):
		return n.ownerSeen
	}
	return n.cfgOwner
}

// isTagged reports whether the node is logged in with the tag. A node that lost its
// login still reports the tags of its last network map.
func (n *appNode) isTagged(tag string) bool {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.backend == "Running" && slices.Contains(n.tags, tag)
}

func (n *appNode) deviceID() string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.selfID
}

// trackGuest registers a caller's request under key (see guestConns) so revoking a guest,
// or a new owner, can end it, including a WebSocket that outlives the request: the proxy
// closes the upgraded connection when the request's context ends.
func (n *appNode) trackGuest(r *http.Request, key string) (*http.Request, func()) {
	ctx, cancel := context.WithCancel(r.Context())
	r = r.WithContext(ctx)
	n.connMu.Lock()
	if n.guestConns[key] == nil {
		n.guestConns[key] = map[*http.Request]context.CancelFunc{}
	}
	n.guestConns[key][r] = cancel
	n.connMu.Unlock()
	return r, func() {
		cancel()
		n.connMu.Lock()
		delete(n.guestConns[key], r)
		if len(n.guestConns[key]) == 0 {
			delete(n.guestConns, key)
		}
		n.connMu.Unlock()
	}
}

// dropGuest ends every live request under key (see guestConns).
func (n *appNode) dropGuest(key string) {
	n.connMu.Lock()
	defer n.connMu.Unlock()
	for _, cancel := range n.guestConns[key] {
		cancel()
	}
	delete(n.guestConns, key)
}

// peerInfo is a device the node can see, for the post-change health check.
type peerInfo struct {
	ID     string   `json:"id"`
	Name   string   `json:"name"`
	Online bool     `json:"online"`
	Login  string   `json:"login,omitempty"` // empty for tagged devices
	Tags   []string `json:"tags,omitempty"`
	// expired is whether its key has expired, as a logout leaves it (see leftNetmaps).
	expired bool
}

func (n *appNode) peers(ctx context.Context) ([]peerInfo, error) {
	if n.lcStat == nil {
		return nil, errors.New("node not started")
	}
	st, err := n.lcStat(ctx)
	if err != nil {
		return nil, err
	}
	var out []peerInfo
	for _, p := range st.Peer {
		pi := peerInfo{ID: string(p.ID), Name: strings.TrimSuffix(p.DNSName, "."), Online: p.Online, expired: p.Expired}
		if p.Tags != nil && p.Tags.Len() > 0 {
			pi.Tags = p.Tags.AsSlice()
		} else {
			pi.Login = st.User[p.UserID].LoginName
		}
		out = append(out, pi)
	}
	return out, nil
}

// refreshMeta rebuilds ovenlight.json from the app's own page and manifest. Reads are
// numbered as they begin, with the app's config they read under, and a read is kept only
// when no read that began after it is kept already, so a slow read can't bring back an
// old name or port.
func (n *appNode) refreshMeta() {
	ctx, cancel := context.WithTimeout(n.ctx, 5*time.Second)
	defer cancel()
	n.mu.Lock()
	n.metaBegun++
	read, app := n.metaBegun, n.app
	n.mu.Unlock()
	meta, err := fetchSiteManifest(ctx, metaClient, upstreamOf(app), app)
	n.mu.Lock()
	if read > n.metaFrom {
		n.meta, n.metaErr, n.metaFrom = &meta, err, read
	}
	n.mu.Unlock()
	if err != nil {
		n.logf("couldn't read the app's page or web manifest for ovenlight.json (will retry): %v", err)
	}
}

// siteManifest answers ovenlight.json. When the last read failed, as it does when an app the
// connector runs isn't listening yet, it reads the app again, one read at a time, and waits
// for that read up to 2 s, half a phone's 4 s probe: a phone saves what it answers. Page
// loads ask lastManifest, which never waits on a reread.
func (n *appNode) siteManifest() SiteManifest {
	n.mu.Lock()
	if n.meta != nil && n.metaErr != nil && n.reread == nil {
		done := make(chan struct{})
		n.reread = done
		go func() {
			n.refreshMeta()
			n.mu.Lock()
			n.reread = nil
			n.mu.Unlock()
			close(done)
		}()
	}
	reread := n.reread
	n.mu.Unlock()
	if reread != nil {
		select {
		case <-reread:
		case <-time.After(2 * time.Second):
		}
	}
	return n.lastManifest()
}

// lastManifest returns what the connector last read of the app, reading it first when it
// never has.
func (n *appNode) lastManifest() SiteManifest {
	n.mu.Lock()
	meta := n.meta
	n.mu.Unlock()
	if meta == nil {
		n.refreshMeta()
		n.mu.Lock()
		meta = n.meta
		n.mu.Unlock()
	}
	return *meta
}

var errLeavesApp = errors.New("redirect leaves the app")

// metaClient reads the app for discovery, following as many redirects as check allows
// while they stay on the app, and over plain http, the one scheme the app answers there.
var metaClient = &http.Client{
	Transport: onApp{http.DefaultTransport},
	Timeout:   5 * time.Second,
	CheckRedirect: func(req *http.Request, via []*http.Request) error {
		if req.URL.Host != via[0].URL.Host || len(via) > maxRedirects {
			return errLeavesApp
		}
		req.URL.Scheme = "http"
		return nil
	},
}

// NodeStatus is one app's live state, as `status` and `doctor` report it.
type NodeStatus struct {
	appInfo
	State       string     `json:"state"` // starting, needs-login, needs-approval, locked-out, running, serving, stopped
	Backend     string     `json:"backend"`
	DNSName     string     `json:"dnsName,omitempty"`
	URL         string     `json:"url,omitempty"`
	AdminURL    string     `json:"adminURL,omitempty"`
	LoginURL    string     `json:"loginURL,omitempty"`
	Offline     bool       `json:"offline,omitempty"`         // running, but out of touch with Tailscale's servers for offlineAfter
	LoginErr    string     `json:"loginError,omitempty"`      // tsnet's last login error, once the node has waited loginLinkWait to sign in or for a link
	NoServer    bool       `json:"noLoginServer,omitempty"`   // that wait is because it can't reach Tailscale's login server (see noLinkLocked)
	Restart     bool       `json:"restartForLogin,omitempty"` // or because it lost its login (removed, or its key expired) and asking brought no link: one comes when the connector restarts
	Owner       string     `json:"owner,omitempty"`           // who counts as the owner
	NodeUser    string     `json:"nodeUser,omitempty"`        // the untagged node's own user
	OwnerName   string     `json:"ownerName,omitempty"`       // that user's display name
	Tags        []string   `json:"tags,omitempty"`
	DeviceID    string     `json:"deviceId,omitempty"`
	KeyExpiry   *time.Time `json:"keyExpiry,omitempty"` // nil when the node's key doesn't expire
	Error       string     `json:"error,omitempty"`
	Cert        string     `json:"certificate,omitempty"`      // fetching, ready or failed, once the node serves HTTPS
	CertErr     string     `json:"certificateError,omitempty"` // why the last try to get it failed
	HTTPS       string     `json:"https,omitempty"`            // running, it can't serve HTTPS yet: asking, link or off (see noteHTTPS)
	HTTPSURL    string     `json:"httpsURL,omitempty"`         // with link, Tailscale's link that turns HTTPS on for the tailnet
	HTTPSNoWait bool       `json:"httpsNoWait,omitempty"`      // with link, Tailscale says publish needn't wait at it, as `tailscale serve` doesn't
	LockSign    string     `json:"lockSign,omitempty"`         // locked out: the command that signs the node (see applyLock)
	Lock        bool       `json:"tailnetLock,omitempty"`      // the tailnet has Tailnet Lock on
	LockedOut   []string   `json:"lockedOutDevices,omitempty"` // the devices the lock keeps from the app until signed
	LockMore    int        `json:"lockedOutMore,omitempty"`    // and how many more, past the first maxLockedOut
	serves      bool       // the node serves, whatever State shows ahead of it (see servesLoggedIn); unexported, so no reply or JSON carries it
}

func (n *appNode) status() NodeStatus {
	n.mu.Lock()
	defer n.mu.Unlock()
	owner := n.cfgOwner
	if owner == "" {
		owner = n.owner
	}
	s := NodeStatus{appInfo: n.app.view(), Backend: n.backend, DNSName: n.dnsName, Owner: owner, NodeUser: n.owner, OwnerName: n.ownerName,
		Tags: slices.Clone(n.tags), DeviceID: n.selfID, KeyExpiry: n.keyExpiry, Error: n.lastErr, Cert: n.cert, CertErr: n.certErr, LockSign: n.lockSign,
		Lock: n.lockOn, LockedOut: slices.Clone(n.lockedOut), LockMore: n.lockMore, serves: n.serving,
		Offline: n.backend == "Running" && n.outOfTouch >= offlineAfter}
	switch {
	case n.lockSign != "": // running, and serving if it can, but no device can reach it
		s.State = "locked-out"
	// tsnet keeps serving when the node loses its login, though nobody can reach it then.
	case n.serving && n.backend != "NeedsLogin" && n.backend != "NeedsMachineAuth":
		s.State = "serving"
	case n.backend == "NeedsLogin":
		s.State = "needs-login"
		s.LoginErr, s.NoServer, s.Restart = n.noLinkLocked()
		if !n.app.Shareable { // see reshareCommand
			s.LoginURL = n.authURL
		}
	case n.backend == "NeedsMachineAuth": // logged in, and waiting for device approval
		s.State = "needs-approval"
	case n.backend == "Running":
		s.State = "running"
		s.HTTPS, s.HTTPSURL, s.HTTPSNoWait = n.https, n.httpsURL, n.httpsNoWait
	case n.backend == "Stopped":
		s.State = "stopped"
	default:
		s.State = "starting"
		s.LoginErr, s.NoServer, _ = n.noLinkLocked()
	}
	if n.dnsName != "" && (s.State == "serving" || n.backend == "Running") {
		s.URL = "https://" + n.dnsName + "/"
	}
	if n.dnsName != "" && n.adminUp {
		s.AdminURL = fmt.Sprintf("https://%s:%d/", n.dnsName, policy.DefaultAdminPort)
	}
	return s
}

// keyExpired reports whether the node's key has expired by now.
func (s NodeStatus) keyExpired(now time.Time) bool {
	return s.KeyExpiry != nil && !s.KeyExpiry.After(now)
}

// signedOut reports whether the node waits for a person to sign it in again: its key
// expired, or it lost its login or its device approval. A node waiting for its first
// login, or still starting, doesn't, nor one waiting for its first approval until a
// restart: its saved login can't tell that wait from a lost approval.
func (n *appNode) signedOut(now time.Time) bool {
	s := n.status()
	n.mu.Lock()
	signedIn := n.signedIn
	n.mu.Unlock()
	return s.keyExpired(now) || signedIn && (s.State == "needs-login" || s.State == "needs-approval")
}

// Certificate states, as status reports them once the node serves HTTPS.
const (
	certFetching = "fetching"
	certReady    = "ready"
	certFailed   = "failed"
)

// certRefresh is how often a node asks for its certificate again once it has one. tsnet
// answers from its cache, and starts a renewal in the background once one is due, so
// it happens before anyone opens the app rather than during their visit.
const certRefresh = 12 * time.Hour

// certTimeout bounds one try. The first certificate can take over half a minute.
const certTimeout = 5 * time.Minute

// warmCertificate starts keepCertificate, once, as the node starts serving HTTPS.
func (n *appNode) warmCertificate() {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.cert == "" {
		n.cert = certFetching
		go n.keepCertificate()
	}
}

// keepCertificate gets the node's certificate now, which tsnet would otherwise do only
// at the first visit, keeping that visit waiting for it, and again every certRefresh. A
// failure is tried again after a minute, then less often, up to hourly, so a fix in the
// admin console shows without a restart.
func (n *appNode) keepCertificate() {
	retry := time.Minute
	for {
		ctx, cancel := context.WithTimeout(n.ctx, certTimeout)
		err := n.checkCertificate(ctx)
		cancel()
		if n.ctx.Err() != nil {
			return
		}
		n.noteCertificate(err)
		wait := certRefresh
		if err != nil {
			wait, retry = retry, min(retry*2, time.Hour)
		} else {
			retry = time.Minute
		}
		select {
		case <-n.ctx.Done():
			return
		case <-time.After(wait):
		}
	}
}

// noteCertificate records how the last try to get the certificate went, for status,
// once the node serves HTTPS.
func (n *appNode) noteCertificate(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.cert == "" {
		return
	}
	switch {
	case err == nil && n.cert != certReady:
		n.logf("HTTPS certificate ready")
		n.cert, n.certErr = certReady, ""
	case err != nil && n.certErr != err.Error():
		n.logf("can't get its HTTPS certificate: %v", err)
		n.cert, n.certErr = certFailed, err.Error()
	}
}

// checkCertificate asks the tailnet for this node's certificate, which is what HTTPS
// needs; it fails when MagicDNS or HTTPS certificates are off for the tailnet.
func (n *appNode) checkCertificate(ctx context.Context) error {
	name := n.DNSName()
	if name == "" {
		return errors.New("the node has no MagicDNS name yet")
	}
	if n.dev.TLSCert != nil {
		leaf, err := x509.ParseCertificate(n.dev.TLSCert.Certificate[0])
		if err != nil {
			return err
		}
		return leaf.VerifyHostname(name)
	}
	_, _, err := n.lc.CertPair(ctx, name)
	return err
}

// urlSignIn is the sign-in in a URL, a proxy's.
var urlSignIn = regexp.MustCompile(`://[^\s/@"]+@`)

// backendLogger writes tsnet's verbose backend log, but for a sign-in in a URL, to a file in
// the node's directory, moving it to backend.log.1 whenever it grows past 10 MB. Lines
// after the file is closed, or when it can't be opened, are dropped.
func backendLogger(path string) (*restartingFile, func(string, ...any)) {
	f := &restartingFile{path: path, max: 10 << 20}
	if err := f.open(0); err != nil {
		f.closed = true
	}
	lines := log.New(f, "", log.LstdFlags|log.Lmicroseconds)
	return f, func(format string, args ...any) {
		lines.Print(urlSignIn.ReplaceAllString(fmt.Sprintf(format, args...), "://"))
	}
}

// restartingFile is a log file that starts over once it would grow past max bytes,
// keeping the full one as path.1 (replacing an older one there). Several loggers may
// share one. Once closed, it takes no more writes and never opens the file again.
type restartingFile struct {
	path   string
	max    int64
	alone  bool // the file must be the account's alone, as an app's log must (see open)
	mu     sync.Mutex
	f      *os.File
	size   int64
	closed bool
}

// open opens the file to append, emptied first if flag holds O_TRUNC. A file that must be
// the account's alone is looked at before it is opened, as readRecord looks at a record: a
// link, a pipe or any file that isn't a regular one is refused unopened, since opening a
// pipe waits for a writer and Windows' open follows a link; a missing one is made new, so
// nothing is made through a link; a regular one is opened, confirmed to be the file looked
// at, and judged on its handle before anything is written or emptied. A link another
// account left while the folder let it so gets none of the app's output, which can hold its
// secrets. Such a check stays only where a planted file would receive the owner's secrets
// or direct the connector to act, as with an app's log and its process group record
// (readRecord, which looks through a folder it holds open instead). Anything else left in a
// folder that was open to others is the refusal's to answer, in the words it gives the owner.
func (r *restartingFile) open(flag int) error {
	if !r.alone {
		return r.use(os.OpenFile(r.path, os.O_CREATE|os.O_WRONLY|os.O_APPEND|flag, 0o600))
	}
	seen, err := os.Lstat(r.path)
	var f *os.File
	switch {
	case errors.Is(err, fs.ErrNotExist):
		if f, err = os.OpenFile(r.path, os.O_CREATE|os.O_EXCL|os.O_WRONLY|os.O_APPEND|noFollow, 0o600); errors.Is(err, fs.ErrExist) {
			return notAloneError{r.path} // something was put there since the look
		} else if err != nil {
			return err
		}
		flag &^= os.O_TRUNC // new, so empty
	case err != nil:
		return err
	case !seen.Mode().IsRegular():
		return notAloneError{r.path}
	default:
		if f, err = os.OpenFile(r.path, os.O_WRONLY|os.O_APPEND|noFollow, 0); err != nil {
			return err
		}
		if now, err := f.Stat(); err != nil || !os.SameFile(seen, now) {
			f.Close()
			return cmp.Or(err, error(notAloneError{r.path}))
		}
	}
	if ok, err := jsonfile.OwnsAlone(f, os.Geteuid()); err != nil || !ok {
		f.Close()
		return cmp.Or(err, error(notAloneError{r.path}))
	}
	if flag&os.O_TRUNC != 0 {
		if err := emptyFile(f, r.path); err != nil {
			f.Close()
			return err
		}
	}
	return r.use(f, nil)
}

// notAloneError is an app's log, or the name it is to have, that is a link, a pipe, another
// account's file or a file with another name too, which could pass what the app prints to
// another account. The supervisor adds what to do.
type notAloneError struct{ path string }

func (e notAloneError) Error() string {
	return e.path + " is another account's file or also has another name, so what the app prints could reach another account"
}

// emptyFile empties the file f has open to append, through a second handle onto the same
// file: Windows doesn't let an append handle shorten the file.
func emptyFile(f *os.File, path string) error {
	t, err := os.OpenFile(path, os.O_WRONLY|noFollow, 0)
	if err != nil {
		return err
	}
	defer t.Close()
	a, err := f.Stat()
	if err != nil {
		return err
	}
	if b, err := t.Stat(); err != nil || !os.SameFile(a, b) {
		return cmp.Or(err, fmt.Errorf("%s changed while it was opened", path))
	}
	return t.Truncate(0)
}

// use takes f as the file written to.
func (r *restartingFile) use(f *os.File, err error) error {
	if err != nil {
		return err
	}
	info, err := f.Stat()
	if err != nil {
		f.Close()
		return err
	}
	r.f, r.size = f, info.Size()
	return nil
}

func (r *restartingFile) Write(p []byte) (int, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.closed {
		return 0, os.ErrClosed
	}
	if r.size+int64(len(p)) > r.max {
		r.f.Close()
		os.Rename(r.path, r.path+".1") // Windows refuses while another process has it open; O_TRUNC then starts it over in place
		if err := r.open(os.O_TRUNC); err != nil {
			return 0, err
		}
	}
	n, err := r.f.Write(p)
	r.size += int64(n)
	return n, err
}

func (r *restartingFile) Close() error {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.closed {
		return nil
	}
	r.closed = true
	return r.f.Close()
}
