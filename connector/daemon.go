package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"maps"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"slices"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
	"tailscale.com/feature/buildfeatures"
)

// daemon runs one node per published app, keeps the sharing records (invites, guests,
// feedback) and answers the CLI over a unix socket in the state directory.
type daemon struct {
	configPath string
	stateDir   string
	root       *os.Root // the state folder, opened once at the start (see recordFolder), which sweeps go through
	dev        devOptions
	sh         *sharing
	procs      *supervisors // the apps' own processes, for apps published with --run
	pilot      *pilot       // Pilot Light: notifications and the Offline Alert (pilot.go)

	opMu  sync.Mutex // serializes reloads and node conversions
	tagMu sync.Mutex // serializes guest device tag changes; see retag

	// background is what the daemon goes on with after it answers or reloads: a claim
	// deleting its spent key and retagging the device, a reload's guest sync and its
	// unpublished apps' key deletions. Shutdown leaves what it cuts off to the next guest
	// sync; tests wait for it before their state folder goes.
	background sync.WaitGroup

	// stop is closed when shutdown begins, so a conversion waiting on a login gives up.
	stopOnce sync.Once
	stop     chan struct{}

	mu       sync.Mutex
	nodes    map[string]*appNode
	cfg      Config
	loaded   bool      // cfg was read from the config file, so its Unpublished says what the owner took away
	loadedAt time.Time // when the last read of it began, zero before the first
	noConfig bool      // the last reload found no config file (logged once)
	// persons is the person behind each configured app's node, in every state it can be
	// in: the login its saved state names (nodeLogin), replaced only by a status that names
	// someone else (notePerson). It's "" for a node that never signed in, or is tagged.
	persons map[string]string
	// failed is the apps whose node failed to start, until a later reload starts it again.
	failed map[string]bool
	// twoLogged is whether two people's nodes left the connector no owner when it last
	// looked (see noteTwoOwners).
	twoLogged bool

	apiMu     sync.Mutex
	apiClient controlAPI
	apiFinger string

	upd   *updater // nil unless the connector updates itself (see selfUpdating)
	trial *trial   // the last update's trial, while this binary is on it

	synced chan struct{} // closed once the first guest sync ends (see mailboxLoop)
	syncMu sync.Mutex    // one guest sync at a time (see syncOnce)
	// started is when the connector started, by the pilot's clock (see starting).
	started time.Time
	// after is time.After but for tests, for a notify's wait for the first guest sync.
	after func(time.Duration) <-chan time.Time

	// exits takes why the connector exits through its normal shutdown for the service to
	// start the binary in bin, after a swap or a rollback.
	exits     chan string
	exitBegun atomic.Bool  // set by exit: the updater does nothing more
	calls     atomic.Int32 // control requests being answered
	// lastRequest is when an admitted request through an app node, the admin API or the
	// control socket last started or ended, in Unix nanoseconds, and openRequests counts
	// those not yet ended: the updater swaps at a quiet moment.
	lastRequest  atomic.Int64
	openRequests atomic.Int32
}

// noteRequest notes a request's start, and returns what notes its end.
func (d *daemon) noteRequest() (end func()) {
	d.openRequests.Add(1)
	d.lastRequest.Store(time.Now().UnixNano())
	return func() {
		d.lastRequest.Store(time.Now().UnixNano())
		d.openRequests.Add(-1)
	}
}

// lastRequestTime is when the last request ended, or now while one is open: a stream or a
// WebSocket through an app is in use until it closes.
func (d *daemon) lastRequestTime(now time.Time) time.Time {
	if d.openRequests.Load() > 0 {
		return now
	}
	return time.Unix(0, d.lastRequest.Load())
}

func socketPath(stateDir string) string { return filepath.Join(stateDir, "ovenlight.sock") }

// maxSocketPath is the longest path a unix socket can have: the address holds 108 bytes
// on Linux and 104 on macOS and the BSDs, the NUL that ends the path included.
func maxSocketPath() int {
	if runtime.GOOS == "linux" {
		return 107
	}
	return 103
}

// untaggedBuild is why a connector built without the tags in build-tags refuses to run.
const untaggedBuild = `this connector was built without the tags in connector/build-tags, so its app nodes would carry parts of Tailscale that Ovenlight leaves out (the peer API server and the saved network map): build it again in the connector folder, adding -tags "$(cat build-tags)" to the go build command`

func runDaemon(configPath, stateDir string, dev devOptions, service bool) error {
	// A build without build-tags links Tailscale's peer API server and its saved network
	// map, which an app's node must not run, so it refuses before it touches anything.
	// Both are checked: the peer API has no run-time switch, and node.go's
	// TS_USE_CACHED_NETMAP=false is a knob Tailscale calls a rollout override, so it may
	// go. testing.Testing is set only by go test, when it links the test binary, never by
	// the environment, so the package's own untagged tests still run a daemon.
	// OVENLIGHT_DEV doesn't skip it.
	// A build that keeps the peer API on purpose changes this condition in the same commit
	// as its build-tags, or every connector it builds refuses to start.
	if (buildfeatures.HasPeerAPIServer || buildfeatures.HasCacheNetMap) && !testing.Testing() {
		err := errors.New(untaggedBuild)
		serviceTrial.rollBackRefused(err, nil) // then exits, as the error does
		return err
	}
	if n := len(socketPath(stateDir)); n > maxSocketPath() {
		return fmt.Errorf("the state directory's path is too long for its control socket (%d bytes, at most %d); use a shorter --state", n, maxSocketPath())
	}
	// Signals are caught from the start, so a SIGHUP while starting doesn't kill it.
	signals := make(chan os.Signal, 1)
	signal.Notify(signals, syscall.SIGHUP, syscall.SIGINT, syscall.SIGTERM)
	// tailscale.com reads most of its debug settings as it starts, before main, so
	// unsetting one now wouldn't undo it.
	if knobs := tsDebugEnv(); len(knobs) > 0 && os.Getenv("OVENLIGHT_DEV") != "1" {
		what, them := "is set in the connector's environment, a Tailscale debug setting it can't clear in time", "it"
		if len(knobs) > 1 {
			what, them = "are set in the connector's environment, Tailscale debug settings it can't clear in time", "them"
		}
		err := fmt.Errorf("%s %s: unset %s and start the connector again", andList(knobs, 0), what, them)
		serviceTrial.rollBackRefused(err, nil) // then exits, as the error does
		return err
	}
	if err := jsonfile.MkdirPrivate(stateDir); err != nil {
		return err
	}
	// The check reads the owner and the access list, which the label leaves alone, so it
	// comes first and a refused folder is never labeled.
	if err := readyStateFolder(stateDir); err != nil {
		serviceTrial.rollBackRefused(err, nil) // then exits, as the error does
		return err
	}
	if err := labelStateDir(stateDir); err != nil {
		log.Printf("labeling %s so sandboxed programs can't read it: %v", stateDir, err)
	}
	lock, err := lockStateDir(stateDir)
	if err != nil {
		return err
	}
	defer lock.Close()
	root, err := recordFolder(stateDir)
	if err != nil {
		serviceTrial.rollBackRefused(err, nil) // then exits, as the error does
		return err
	}
	defer root.Close()
	// Backups would keep a person's copies past their 30 days. An uninstall deletes the
	// folder, so it's marked again at each start.
	if err := keepOutOfBackups(filepath.Join(stateDir, "copies")); err != nil {
		log.Printf("keeping the Keep Warm copies out of backups: %v", err)
	}
	ln, err := listenControl(socketPath(stateDir))
	if err != nil {
		return err
	}
	sh, err := openSharing(stateDir, root)
	if err != nil {
		ln.Close()
		return err
	}
	pl, err := openPilot(stateDir)
	if err != nil {
		ln.Close()
		return err
	}
	d := &daemon{configPath: configPath, stateDir: stateDir, root: root, dev: dev, sh: sh, nodes: map[string]*appNode{},
		procs: newSupervisors(appLogDir(stateDir)), trial: serviceTrial, exits: make(chan string, 1), synced: make(chan struct{}), pilot: pl, started: pl.now()}
	if err := d.serveNotify(); err != nil {
		log.Printf("notifications: apps the connector runs can't notify, since the local server can't start: %v", err)
	}
	d.procs.appEnv = d.notifyEnv
	log.Printf("Ovenlight connector starting (config %s, state %s)", configPath, stateDir)
	if dev.ControlURL != "" {
		log.Printf("DEV MODE: control server %s", dev.ControlURL)
	}
	if exe, err := os.Executable(); err == nil && selfUpdating(version(), service, exe, installedBinary(stateDir)) {
		d.upd = newUpdater(d)
		log.Printf("updates: checking daily (off: %v)", updatesOff(stateDir))
		go d.upd.run(d.stopping())
	}
	go d.serveControl(ln)
	go d.syncLoop()
	d.startHeartbeat()
	go d.mailboxLoop()
	if d.trial != nil {
		d.trial.attach(d)
	}
	// Reloads run beside the signal loop, so SIGTERM never waits for one to finish
	// starting every node; opMu keeps them in order.
	go d.reloadLogged("config")
	for {
		restart := false
		select {
		case sig := <-signals:
			if sig == syscall.SIGHUP {
				go d.reloadLogged("reload")
				continue
			}
			log.Printf("%v: shutting down", sig)
			// The computer restarting, or the service restarted, isn't the release failing.
			if d.trial != nil {
				d.trial.stopped()
			}
		case why := <-d.exits:
			log.Printf("%s: shutting down, for the service to start the connector again", why)
			// A shutdown that hangs mustn't keep the service from starting the binary in bin.
			time.AfterFunc(time.Minute, func() {
				log.Printf("the shutdown took over a minute: exiting")
				os.Exit(1)
			})
			restart = true
		}
		ln.Close()
		// Control requests being answered, such as the update now that swapped, get their
		// answer first.
		for wait := time.Now().Add(5 * time.Second); restart && d.calls.Load() > 0 && time.Now().Before(wait); {
			time.Sleep(50 * time.Millisecond)
		}
		d.shutdown()
		return nil
	}
}

// exit has the connector shut down as on SIGTERM, and exit for the service to start it
// again: the binary now in bin.
func (d *daemon) exit(why string) {
	d.exitBegun.Store(true)
	select {
	case d.exits <- why:
	default: // already exiting
	}
}

func (d *daemon) onTrial() bool { return d.trial != nil && d.trial.running() }

// servingApps are the apps serving with their node logged in and its key unexpired, as
// an update's trial records them.
func (d *daemon) servingApps(now time.Time) []string {
	var apps []string
	for _, n := range d.snapshot() {
		if s := n.status(); servesLoggedIn(s) && !s.keyExpired(now) {
			apps = append(apps, s.Slug)
		}
	}
	return apps
}

// signedOut reports whether every app in the config has a node waiting for a person to
// sign it in again, or failed to start, so the computer serves nobody. An app with neither
// is still starting, as every app is during a reload, so it doesn't count. With no apps,
// it isn't signed out.
func (d *daemon) signedOut(now time.Time) bool {
	d.mu.Lock()
	var waiting []*appNode // the nodes to ask, outside d.mu: signedOut takes n.mu
	for _, app := range d.cfg.Apps {
		if d.failed[app.Slug] {
			continue
		}
		n := d.nodes[app.Slug]
		if n == nil {
			d.mu.Unlock()
			return false
		}
		waiting = append(waiting, n)
	}
	apps := len(d.cfg.Apps)
	d.mu.Unlock()
	for _, n := range waiting {
		if !n.signedOut(now) {
			return false
		}
	}
	return apps > 0
}

// settleFor bounds settling.
const settleFor = 2 * time.Minute

// settling is whether an app is yet to run or ask for its sign-in since the connector
// started, for settleFor at most, so whether the computer serves anyone isn't known.
func (d *daemon) settling(now time.Time) bool {
	if up := now.Sub(d.started); d.started.IsZero() || up < 0 || up >= settleFor {
		return false
	}
	return len(d.unstarted()) > 0 || slices.ContainsFunc(d.snapshot(), func(n *appNode) bool { return n.status().State == "starting" })
}

// errLocked is lockFile's answer when another process holds the lock.
var errLocked = errors.New("locked by another process")

// lockStateDir takes the state directory for this daemon until the returned file is
// closed, or the process ends. A second daemon gets an error.
func lockStateDir(stateDir string) (*os.File, error) {
	lock, err := os.OpenFile(filepath.Join(stateDir, "ovenlight.lock"), os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return nil, err
	}
	if err := lockFile(lock, false); err != nil {
		lock.Close()
		if errors.Is(err, errLocked) {
			return nil, errors.New("another Ovenlight connector is already running")
		}
		return nil, err
	}
	return lock, nil
}

// shutdown stops the apps' processes and closes every node. It stops the processes first,
// without waiting for the last check-in or opMu: launchd kills the connector 5 seconds
// after its SIGTERM, and the apps, in process groups of their own, would outlive it (see
// stopGrace). The supervisors' own lock keeps a reload from starting any after that. It
// takes opMu for the nodes, as the other mutators do, so it waits for a reload or
// conversion that is still starting a node.
func (d *daemon) shutdown() {
	close(d.stopping())
	var procs sync.WaitGroup
	procs.Go(d.procs.close) // beside the nodes, which can take seconds each to close
	d.awaitHeartbeatEnd()
	d.opMu.Lock()
	defer d.opMu.Unlock()
	d.mu.Lock()
	closeAll(slices.Collect(maps.Values(d.nodes)))
	d.mu.Unlock()
	procs.Wait()
	d.pilot.counts.close()
	if err := d.sh.saveUnsaved(); err != nil {
		log.Printf("saving the guest records: %v", err)
	}
}

// closeAll closes nodes side by side: each can take seconds.
func closeAll(nodes []*appNode) {
	var closing sync.WaitGroup
	for _, n := range nodes {
		closing.Go(n.close)
	}
	closing.Wait()
}

func (d *daemon) stopping() chan struct{} {
	d.stopOnce.Do(func() { d.stop = make(chan struct{}) })
	return d.stop
}

func (d *daemon) isStopping() bool {
	select {
	case <-d.stopping():
		return true
	default:
		return false
	}
}

// reload makes the running nodes and the apps' processes match the config: new apps get
// a node, removed apps lose theirs, and changed ports take effect without restarting the
// node (a supervised app's process restarts with the new PORT). The config is read under
// opMu, so reloads apply in order; nodes start and stop outside mu, so requests (and a
// revoke cutting off a guest) never wait on the network. named are the apps unpublish says
// it took off the list since the last read.
func (d *daemon) reload(named ...string) error {
	d.opMu.Lock()
	defer d.opMu.Unlock()
	if d.isStopping() {
		return nil
	}
	began := time.Now()
	missing, err := readyConfigFolder(d.configPath)
	if err != nil {
		return err
	}
	cfg, found, err := loadConfigFile(d.configPath)
	if missing && found {
		return madeAfterCheck(d.configPath)
	}
	if err != nil {
		return err
	}
	want := map[string]App{}
	for _, app := range cfg.Apps {
		want[app.Slug] = app
	}
	saved := savedPersons(d.stateDir, cfg.Apps)
	var gone []*appNode
	var added []App
	d.mu.Lock()
	// With no config file, no guest is retired, not even for an unpublish still on record.
	logMissing := !found && !d.noConfig
	first := found && !d.loaded
	// An app unpublished since this connector last read the list may have been served until
	// now, so what it gained in between goes too, whatever its time. Unpublish names it,
	// since two clock readings can't tell once the clock is set back. They only decide for
	// one it couldn't name, and equal ones are of a clock that moves in steps.
	for slug, when := range cfg.Unpublished {
		if slices.Contains(named, slug) || !d.loadedAt.IsZero() && !when.Before(d.loadedAt) || d.cfg.Unpublished[slug].Equal(always) {
			cfg.Unpublished[slug] = always
		}
	}
	d.cfg, d.loaded, d.loadedAt, d.noConfig = *cfg, found, began, !found
	for slug, n := range d.nodes {
		if _, ok := want[slug]; !ok {
			gone = append(gone, n)
			delete(d.nodes, slug)
		}
	}
	for slug, app := range want {
		if n, ok := d.nodes[slug]; ok {
			n.setOwner(cfg.Owner)
			n.setApp(app)
			continue
		}
		added = append(added, app)
	}
	d.adoptPersonsLocked(saved)
	owner := d.appOwner(*cfg)
	d.mu.Unlock()
	if first {
		d.pilot.pokeHeartbeat() // its check-ins wait for the config, which names the owner's phones
	}
	if logMissing {
		log.Printf("no config at %s: serving no apps, and keeping every app's guests until there is one", d.configPath)
	}

	// Guests of apps no longer published lose them now, whether the app went in this
	// reload or while the connector was down; a sync then deletes their keys and retags
	// or deletes their devices, and retries what fails.
	if d.retireUnpublished() {
		d.background.Go(func() { d.syncOnce() })
	}
	closeAll(gone)
	for _, n := range gone {
		slug := n.App().Slug
		if cfg.unpublished(slug, began) {
			n.copies.Delete()
			log.Printf("[%s] unpublished", slug)
		} else if found {
			log.Printf("[%s] isn't in the app list, though nothing says it was unpublished: serving it to no one, and keeping its guests", slug)
		}
		d.background.Go(n.dropUnusedKey)
	}
	d.pilot.dropTokens(func(slug string) bool { return cfg.unpublished(slug, began) })
	// The apps' own processes start before the new nodes, whose first login can take a while.
	d.procs.apply(cfg.Apps)
	for _, app := range added {
		if d.isStopping() {
			break // shutdown is waiting on opMu
		}
		n := newAppNode(app, d.stateDir, d.root, d.dev, d)
		n.setOwner(cfg.Owner)
		d.firstLoginKey(n, owner)
		d.mu.Lock()
		delete(d.failed, app.Slug)
		d.mu.Unlock()
		if err := n.start(); err != nil {
			log.Printf("[%s] can't start its node: %v", app.Slug, err)
			n.dropUnusedKey()
			d.noteFailed(app.Slug)
			continue
		}
		d.mu.Lock()
		d.nodes[app.Slug] = n
		d.mu.Unlock()
		log.Printf("[%s] published %q -> 127.0.0.1:%d", app.Slug, app.Name, app.Port)
	}
	d.noteTwoOwners()
	d.deleteUnpublishedCopies()
	d.sweepCopies()
	d.sweepPush(nil)
	d.pilot.pokeMailbox() // an app published or unpublished, or its Keep Warm changed
	return nil
}

// reloadLogged is the start's reload, and SIGHUP's, which log what fails. A release on
// trial refused its config folder rolls back (see rollBackRefused).
func (d *daemon) reloadLogged(what string) {
	err := d.reload()
	if err == nil {
		return
	}
	log.Printf("%s: %v", what, err)
	if errors.As(err, new(configFolderError)) && d.trial.rollBackRefused(err, d) {
		d.trial.exit("rolled back to " + d.trial.rec.From)
	}
}

// firstLoginKey gives a node that never logged in a key for its first login, when the
// API credential can make one. A shareable node's key is tagged, so it never belongs to
// a user; an unshared node's is untagged and logs it in as owner (see appOwner). Without
// a key the node falls back to an interactive login, which for a shareable node still
// asks for the tag.
func (d *daemon) firstLoginKey(n *appNode, owner string) {
	app := n.App()
	if nodeLoggedIn(n.dir) {
		return
	}
	if app.Shareable {
		if key, err := d.mintAppKey(app.Slug); tsapi.IsUnauthorized(err) {
			log.Printf("[%s] no tagged key for the first login, so it will ask for an interactive login instead. %v", app.Slug, withAuthHint(err, d.configPath))
		} else if err != nil {
			log.Printf("[%s] no tagged key for the first login (%v); it will ask for an interactive login instead", app.Slug, err)
		} else {
			n.authKey, n.keyID, n.keyMinted = key.Key, key.ID, time.Now()
		}
		return
	}
	if key, err := d.mintOwnerKey(app.Slug, owner); tsapi.IsUnauthorized(err) {
		log.Printf("[%s] no key for the first login, so it will ask for an interactive login instead. %v", app.Slug, withAuthHint(err, d.configPath))
	} else if err != nil {
		log.Printf("[%s] no key for the first login (%v); it will ask for an interactive login instead", app.Slug, err)
	} else if key.Key != "" {
		n.authKey, n.keyID, n.keyMinted, n.untaggedKey = key.Key, key.ID, time.Now(), true
	}
}

// appOwner is who an untagged app node must belong to: the recorded owner, or else the
// one user behind the untagged app nodes already running. Call with d.mu held.
func (d *daemon) appOwner(cfg Config) string {
	owner, _ := d.nodesOwnerLocked(cfg)
	return owner
}

// nodesOwnerLocked is appOwner, and, with no owner recorded, the two people whose
// untagged nodes share the connector, when they do, so no one owns all its apps. Each app
// counts as its node's person (see persons), whatever state the node is in. d.mu is held.
func (d *daemon) nodesOwnerLocked(cfg Config) (owner string, two *twoOwners) {
	if cfg.Owner != "" {
		return cfg.Owner, nil
	}
	var logins []appLogin
	for _, app := range cfg.Apps {
		if login := d.persons[app.Slug]; login != "" {
			logins = append(logins, appLogin{app.Slug, login})
		}
	}
	// The person most apps name is the one the others most likely strayed from.
	most := 0
	for _, l := range logins {
		n := 0
		for _, m := range logins {
			if policy.EqualFoldASCII(m.Login, l.Login) {
				n++
			}
		}
		if n > most {
			owner, most = l.Login, n
		}
	}
	var others []appLogin
	var firstApps []string
	for _, l := range logins {
		if policy.EqualFoldASCII(l.Login, owner) {
			firstApps = append(firstApps, l.Slug)
		} else {
			others = append(others, l)
		}
	}
	if others != nil {
		return "", &twoOwners{owner, firstApps, others}
	}
	return owner, nil
}

// savedPersons is the login each app's saved node state names (see persons), read
// outside d.mu.
func savedPersons(stateDir string, apps []App) map[string]string {
	saved := map[string]string{}
	for _, app := range apps {
		saved[app.Slug] = nodeLogin(nodeDir(stateDir, app.Slug))
	}
	return saved
}

// adoptPersonsLocked takes saved, from savedPersons, as the person behind each app with
// no node yet, from the moment it's in the config, and forgets the apps no longer in it.
// A node's person stays as its status named it. d.mu is held.
func (d *daemon) adoptPersonsLocked(saved map[string]string) {
	for slug := range d.persons {
		if _, ok := saved[slug]; !ok {
			delete(d.persons, slug)
		}
	}
	for slug, login := range saved {
		if d.nodes[slug] == nil {
			d.setPersonLocked(slug, login)
		}
	}
}

// setPersonLocked records login as the person behind the app's node, and reports
// whether that changed. d.mu is held.
func (d *daemon) setPersonLocked(slug, login string) bool {
	if d.persons == nil {
		d.persons = map[string]string{}
	}
	changed := d.persons[slug] != login
	d.persons[slug] = login
	return changed
}

// notePerson records the person n's status names (see persons), while n is its app's
// node: one being replaced names no one.
func (d *daemon) notePerson(n *appNode, login string) {
	slug := n.App().Slug
	d.mu.Lock()
	changed := d.nodes[slug] == n && d.setPersonLocked(slug, login)
	d.mu.Unlock()
	if changed {
		d.noteTwoOwners()
	}
}

// noteTwoOwners logs when two people's nodes come to leave the connector no owner.
func (d *daemon) noteTwoOwners() {
	d.mu.Lock()
	_, two := d.nodesOwnerLocked(d.cfg)
	begins := two != nil && !d.twoLogged
	d.twoLogged = two != nil
	d.mu.Unlock()
	if begins {
		log.Printf("this computer's apps are signed in to two Tailscale accounts (%s), so no one owns it: the admin API turns both away, "+
			"and notifications and offline alerts reach neither account's phones. `ovenlight doctor` says how to fix it", two)
	}
}

// twoOwners is two people's untagged app nodes on a connector with no owner recorded,
// which leave it no owner: First is the person most apps are signed in as (the earliest
// in the config, of two as many), FirstApps the apps signed in as First, and Others the
// apps signed in as anyone else.
type twoOwners struct {
	First     string     `json:"first"`
	FirstApps []string   `json:"firstApps"`
	Others    []appLogin `json:"others"`
}

// appLogin is an app whose untagged node is signed in as Login.
type appLogin struct {
	Slug  string `json:"slug"`
	Login string `json:"login"`
}

// String names each app signed in and its login: "notes as sam@example.com, diary as
// alex@example.com". An app that never signed in is in neither list.
func (t *twoOwners) String() string {
	var parts []string
	for _, o := range t.Others {
		parts = append(parts, o.Slug+" as "+o.Login)
	}
	for _, slug := range t.FirstApps {
		parts = append(parts, slug+" as "+t.First)
	}
	return strings.Join(parts, ", ")
}

// restartApp stops the app's process and starts it again, as published.
func (d *daemon) restartApp(slug string) error {
	d.opMu.Lock()
	defer d.opMu.Unlock()
	if d.isStopping() {
		return errors.New("the connector is shutting down")
	}
	cfg := d.config()
	app, err := cfg.Published(slug)
	switch {
	case err != nil:
		return err
	case app.Run == "":
		return fmt.Errorf("the connector doesn't run %s, so it has nothing to restart", app.Name)
	}
	d.procs.restart(app)
	return nil
}

func (d *daemon) snapshot() []*appNode {
	d.mu.Lock()
	defer d.mu.Unlock()
	nodes := make([]*appNode, 0, len(d.nodes))
	for _, n := range d.nodes {
		nodes = append(nodes, n)
	}
	sort.Slice(nodes, func(i, j int) bool { return nodes[i].App().Slug < nodes[j].App().Slug })
	return nodes
}

func (d *daemon) config() Config {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.cfg
}

func (d *daemon) node(slug string) *appNode {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.nodes[slug]
}

// Control protocol: the client sends one JSON request line and reads one JSON reply.

type controlRequest struct {
	Cmd      string `json:"cmd"` // see handleControl
	Slug     string `json:"slug,omitempty"`
	guestRef        // share: who the invite is for; revoke: Person, for --person; guests-move: whom ID moves to
	ID       string `json:"id,omitempty"`
	App      string `json:"app,omitempty"`
	// Review asks share for a review invite (terminal only), and Group for a group invite
	// with this label.
	Review bool   `json:"review,omitempty"`
	Group  string `json:"group,omitempty"`
	// Notify is the notify command's message (cmd_pilot.go).
	Notify *notifyRequest `json:"notify,omitempty"`
	// Alerts changes this computer's Offline Alert, for pilot-light, as `PUT
	// /v1/pilot-light/alerts` takes it; nil only reads.
	Alerts json.RawMessage `json:"alerts,omitempty"`
	// Index and Sig are the canary index update-now applies, and its signature.
	Index []byte `json:"index,omitempty"`
	Sig   []byte `json:"sig,omitempty"`
	// CommandFound has reload then look up Slug's command as the connector runs it, for
	// publish (see supervisors.commandFound).
	CommandFound bool `json:"commandFound,omitempty"`
	// Unpublished names, for reload, the app just unpublished.
	Unpublished string `json:"unpublished,omitempty"`
}

type controlReply struct {
	OK      bool              `json:"ok"`
	Error   string            `json:"error,omitempty"`
	PID     int               `json:"pid,omitempty"`
	Version string            `json:"version,omitempty"`
	Dev     bool              `json:"dev,omitempty"`
	Apps    []NodeStatus      `json:"apps,omitempty"`
	Certs   map[string]string `json:"certs,omitempty"` // slug -> error, "" when obtainable

	Share   *shareResult          `json:"share,omitempty"`
	Invite  *Invite               `json:"invite,omitempty"`
	Guests  *guestList            `json:"guests,omitempty"`
	Revoke  *revokeResult         `json:"revoke,omitempty"`
	Moved   *moveResult           `json:"moved,omitempty"`
	Health  map[string][]peerInfo `json:"health,omitempty"`
	Message string                `json:"message,omitempty"`
	// Confirm is, in a share or guests-move reply refused for someone who named themselves,
	// the person ID that confirms the request (see errSelfNamed).
	Confirm string `json:"confirm,omitempty"`
	// StillJoined is, in a share-cancel reply, how many of the devices that joined with the
	// invite still have the app (Invite.Joined counts removed ones too).
	StillJoined int `json:"stillJoined,omitempty"`
	// CancelErrors are, in a share-cancel reply, what the cancel couldn't change in the
	// tailnet, worded as a revoke's Errors.
	CancelErrors []string `json:"cancelErrors,omitempty"`
	// SyncError is why the last guest sync with the tailnet failed, "" once one works.
	SyncError string `json:"syncError,omitempty"`
	// TokenExpires is, in a status reply, when the API access token expires, as the guest
	// sync last read it; zero when unknown.
	TokenExpires time.Time `json:"tokenExpires,omitzero"`
	// PolicyWarning is what the tailnet policy lets guest devices reach beyond their apps, as
	// of the last check (see checkPolicy).
	PolicyWarning string `json:"policyWarning,omitempty"`
	// Away is, in a status reply, the guests absent from their apps' node maps (see
	// sharing.awayLocked).
	Away []awayGuest `json:"away,omitempty"`
	// Processes are the supervised apps' processes, by slug, in every status reply.
	Processes map[string]ProcessStatus `json:"processes"`
	// EnvError is why the login shell's environment can't be read for the apps' commands,
	// while it never has been, so they run with the connector's own.
	EnvError string `json:"envError,omitempty"`
	// PilotLight is in the status, notify and pilot-light replies.
	PilotLight *pilotView `json:"pilotLight,omitempty"`
	Notified   *notified  `json:"notified,omitempty"` // where a notify went
	// SelfUpdating is set when the connector updates itself (see selfUpdating).
	SelfUpdating bool `json:"selfUpdating,omitempty"`
	// CommandFound is, in a reload reply that asked, why the app's command may not start.
	CommandFound *Check `json:"commandFound,omitempty"`
}

// labelStateDir labels the state folder so sandboxed programs can't read what it holds, the
// default config and credential included, whether it was made before the label or by
// install.ps1. Its bin folder keeps Windows' default, so a sandboxed agent still finds
// ovenlight.exe and hears why it can't use it, and the binaries the updater writes there
// take that. A folder the connector makes itself has no bin, which only an install makes.
// A config folder elsewhere is labeled only when the connector makes it, so a folder of
// the owner's own never is.
func labelStateDir(stateDir string) error {
	if err := jsonfile.LabelPrivate(stateDir); err != nil {
		return err
	}
	bin := filepath.Dir(installedBinary(stateDir))
	if _, err := os.Stat(bin); errors.Is(err, os.ErrNotExist) {
		return nil
	}
	return jsonfile.LabelReadable(bin)
}

// listenControl clears a stale socket and listens. The caller holds lockStateDir, so no
// other daemon is using it. The socket's access list and its folder's are the only check
// on who connects, on Windows too: there, measured on build 26300, connecting checks the
// socket file's access list, against a restricted token's restricting SIDs as well, and
// its mandatory label, and binding checks the folder's access list. So another account, an
// AppContainer, a program below medium integrity and a restricted token whose restricting
// SIDs the folder doesn't grant, as Codex's sandbox's, never reach the daemon, and
// stateFolderPrivate keeps them from putting a socket of their own in its place.
func listenControl(path string) (net.Listener, error) {
	os.Remove(path)
	ln, err := net.Listen("unix", path)
	if err != nil {
		return nil, err
	}
	if err := os.Chmod(path, 0o600); err != nil {
		ln.Close()
		return nil, err
	}
	return ln, nil
}

func (d *daemon) serveControl(ln net.Listener) {
	for {
		conn, err := ln.Accept()
		if err != nil {
			return
		}
		go d.handleControl(conn)
	}
}

func (d *daemon) handleControl(conn net.Conn) {
	d.calls.Add(1)
	defer d.calls.Add(-1)
	defer conn.Close()
	defer d.noteRequest()()
	conn.SetDeadline(time.Now().Add(3 * time.Minute)) // make-shareable waits for a login
	var req controlRequest
	if err := json.NewDecoder(bufio.NewReader(conn)).Decode(&req); err != nil {
		return
	}
	reply := controlReply{OK: true, PID: os.Getpid(), Version: version(), Dev: d.dev.ControlURL != "", SelfUpdating: d.upd != nil}
	switch req.Cmd {
	case "update-now":
		if d.upd == nil {
			reply = controlReply{Error: "this connector doesn't update itself: only a release build the service runs from the connector's bin folder does"}
			break
		}
		conn.SetDeadline(time.Now().Add(updateNowWait))
		msg, err := d.upd.updateNow(context.Background(), req.Index, req.Sig)
		if err != nil {
			reply = controlReply{Error: err.Error()}
		}
		reply.Message = msg
	case "reload":
		if err := d.reload(req.Unpublished); err != nil {
			reply = controlReply{Error: err.Error()}
		} else if req.CommandFound {
			d.mu.Lock()
			app, ok := d.cfg.Find(req.Slug)
			d.mu.Unlock()
			if ok {
				reply.CommandFound = d.procs.commandFound(app)
			}
		}
	case "restart":
		if err := d.restartApp(req.Slug); err != nil {
			reply = controlReply{Error: err.Error()}
		}
	case "status":
		d.sh.mu.Lock()
		reply.SyncError, reply.PolicyWarning, reply.Away = d.sh.syncErr, policyWarning(d.sh.policyRisks), d.sh.awayLocked()
		reply.TokenExpires = d.sh.tokenExpires
		d.sh.mu.Unlock()
		reply.Processes = d.procs.status()
		reply.EnvError = d.procs.envError()
		v := d.pilotView()
		reply.PilotLight = &v
	case "notify", "pilot-light", "uninstalling":
		reply = d.handlePilotControl(req, reply)
	case "share", "share-cancel", "guests", "guests-move", "revoke", "make-shareable", "health", "sync":
		reply = d.handleSharingControl(req, reply)
	case "certs":
		// At once, so that a few slow ones still answer within doctor's wait. Slug, when
		// set, limits it to that app's node.
		reply.Certs = map[string]string{}
		var mu sync.Mutex
		var wg sync.WaitGroup
		for _, n := range d.snapshot() {
			if req.Slug != "" && n.App().Slug != req.Slug {
				continue
			}
			wg.Go(func() {
				ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
				defer cancel()
				msg := ""
				err := n.checkCertificate(ctx)
				if err != nil {
					msg = err.Error()
				}
				if ctx.Err() == nil { // a try cut short says nothing new; keepCertificate's goes on
					n.noteCertificate(err)
				}
				mu.Lock()
				reply.Certs[n.App().Slug] = msg
				mu.Unlock()
			})
		}
		wg.Wait()
	default:
		reply = controlReply{Error: fmt.Sprintf("unknown command %q", req.Cmd)}
	}
	for _, n := range d.snapshot() {
		reply.Apps = append(reply.Apps, n.status())
	}
	for _, app := range d.unstarted() {
		reply.Apps = append(reply.Apps, NodeStatus{appInfo: app.view(), State: "starting"})
	}
	json.NewEncoder(conn).Encode(reply)
}

// noteFailed notes that the app's node failed to start (see daemon.failed).
func (d *daemon) noteFailed(slug string) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.failed == nil {
		d.failed = map[string]bool{}
	}
	d.failed[slug] = true
}

// unstarted are the apps in the list whose nodes haven't started yet and haven't failed to,
// as in the first moments after the connector starts, before it has read the list too.
func (d *daemon) unstarted() []App {
	d.mu.Lock()
	apps, unread := d.cfg.Apps, !d.loaded && !d.noConfig
	d.mu.Unlock()
	if unread {
		if cfg, err := LoadConfig(d.configPath); err == nil {
			apps = cfg.Apps
		}
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	return slices.DeleteFunc(slices.Clone(apps), func(app App) bool { return d.nodes[app.Slug] != nil || d.failed[app.Slug] })
}

// callDaemon sends one control request, with dialDaemon's errors.
func callDaemon(stateDir, cmd string, timeout time.Duration) (*controlReply, error) {
	return callDaemonWith(stateDir, controlRequest{Cmd: cmd}, timeout)
}

func callDaemonWith(stateDir string, req controlRequest, timeout time.Duration) (*controlReply, error) {
	conn, err := dialDaemon(stateDir)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	return askDaemon(conn, req, timeout)
}

// askDaemon sends req over conn and reads the reply. Windows ends its errors with a
// period, and callers add a sentence, so neither error here keeps one.
func askDaemon(conn net.Conn, req controlRequest, timeout time.Duration) (*controlReply, error) {
	conn.SetDeadline(time.Now().Add(timeout))
	if err := json.NewEncoder(conn).Encode(req); err != nil {
		return nil, errors.New(strings.TrimSuffix(err.Error(), "."))
	}
	var reply controlReply
	if err := json.NewDecoder(conn).Decode(&reply); err != nil {
		return nil, fmt.Errorf("the connector didn't answer: %s", strings.TrimSuffix(err.Error(), "."))
	}
	noteLoginLinks(reply.Apps)
	if !reply.OK {
		return &reply, errors.New(reply.Error)
	}
	return &reply, nil
}

// dialDaemon connects to the control socket. It returns errDaemonDown when nothing
// listens, and errDaemonUnreachable when the system keeps this process from the socket.
func dialDaemon(stateDir string) (net.Conn, error) {
	if err := stateFolderPrivate(stateDir); errors.Is(err, os.ErrNotExist) {
		return nil, errDaemonDown
	} else if errors.Is(err, os.ErrPermission) {
		return nil, errDaemonUnreachable
	} else if err != nil {
		return nil, err
	}
	conn, err := net.DialTimeout("unix", socketPath(stateDir), time.Second)
	if err != nil {
		return nil, dialError(err)
	}
	return conn, nil
}

// refusedReach is errDaemonUnreachable when the system keeps this process from the
// connector, and nil otherwise, for a command to learn before it changes anything.
func refusedReach(stateDir string) error {
	conn, err := dialDaemon(stateDir)
	if conn != nil {
		conn.Close()
	}
	if errors.Is(err, errDaemonUnreachable) {
		return err
	}
	return nil
}

var errDaemonDown = errors.New("the Ovenlight connector isn't running")

// errDaemonUnreachable is a connection, or a look at the state folder, the system refused,
// as an agent's sandbox does (EPERM from macOS seatbelt and Linux seccomp, WSAEACCES on
// Windows). The connector may be running, and starting one is no fix, so its message
// stands alone: no fix to start or restart the connector, no other check that would go
// through the same sandbox (its loopback probes fail too), and nothing saved that the
// connector would then never confirm.
var errDaemonUnreachable = errors.New("this command isn't allowed to reach the Ovenlight connector, which may well be running. " +
	"If an agent runs it in a sandbox, let the agent run it outside the sandbox, or run it in your own terminal")

// dialError is what a failed dial of the control socket means.
func dialError(err error) error {
	var errno syscall.Errno
	if errors.Is(err, os.ErrPermission) || runtime.GOOS == "windows" && errors.As(err, &errno) && errno == 10013 { // WSAEACCES
		return errDaemonUnreachable
	}
	return errDaemonDown
}

// ownFolder makes the owner's state folder, app log folder or default config folder
// theirs alone, as install.sh and MkdirPrivate make it, where only its mode lets others
// read or enter it, and leaves its setuid, setgid and sticky bits as they are. The folders
// hold the credentials, and no one else can then reach the control socket in the moment
// between its bind and its chmod. Only the connector does: a command changes nothing.
// A folder others could write into, which CheckFolderOf refuses, is left as it is for the
// check after it to refuse as found: what it holds may not be the owner's, and a folder
// mended and used would use it. Root, who could change it, and Windows, whose modes mean
// nothing, leave it alone.
func ownFolder(dir string) {
	if runtime.GOOS == "windows" || os.Geteuid() == 0 {
		return
	}
	info, err := os.Stat(dir)
	if err != nil || info.Mode().Perm()&0o077 == 0 || jsonfile.CheckFolderOf(dir, os.Geteuid()) != nil {
		return
	}
	mode := info.Mode() & (os.ModePerm | os.ModeSetuid | os.ModeSetgid | os.ModeSticky) &^ 0o077
	if os.Chmod(dir, mode) == nil {
		log.Printf("made %s yours alone (mode was %v)", dir, info.Mode().Perm())
	}
}

// readyStateFolder is each start's check of its state folder and its app log folder, which
// it makes once the state folder passes, so nothing is made in a refused one: made the
// owner's alone where ownFolder can, and refused where stateFolderPrivate finds others can
// write or read.
// An update runs it before its swap, since a release refused here would only roll back.
// That is the running release's check, so a swap refuses only where this release couldn't
// restart either.
func readyStateFolder(stateDir string) error {
	ownFolder(stateDir)
	if err := stateFolderAlone(stateDir, chooseState); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	logs := appLogDir(stateDir)
	os.MkdirAll(logs, 0o700) // a failure leaves it to the app's start to log
	ownFolder(logs)
	return stateFolderPrivate(stateDir)
}

// readDirIn lists the folder name in root for a sweep that deletes what it doesn't know of
// there. A link or junction at the folder or above it that leads out of root is refused and
// logged, and the sweep gets nothing to delete, so nothing outside root is deleted.
func readDirIn(root *os.Root, name string) []os.DirEntry {
	f, err := root.Open(name)
	if err != nil {
		if !errors.Is(err, os.ErrNotExist) {
			log.Printf("left %s as it is and deleted nothing in it: %v", filepath.Join(root.Name(), name), err)
		}
		return nil
	}
	defer f.Close()
	entries, _ := f.ReadDir(-1)
	return entries
}

// stateFolderError is stateFolderPrivate's refusal, which says what to do, so status and
// doctor add no restart to it.
type stateFolderError struct{ error }

func (e stateFolderError) Unwrap() error { return e.error }

// stateFolderPrivate refuses a state folder that anyone but the owner (and on Windows,
// SYSTEM and the Administrators) can write into, where they could put a socket of their
// own in the connector's place and answer the CLI and the agent as it. On macOS it also
// refuses one whose access list lets them read it, since the node keys and the store proof
// in its files would take an inheritable entry whatever their modes.
//
// It judges the app log folder the same way, inside the state folder or not, and the state
// folder missing or not, since logs reads it either way: what the apps print there can
// include their secrets, and an account that could write into it could plant a record of a
// process group for the connector to end, or a link for the app's output to be written
// through. A state folder that passes says nothing about the folders in it.
func stateFolderPrivate(stateDir string) error { return statePrivate(stateDir, chooseState) }

// statePrivate is stateFolderPrivate with choose ending each refusal of the state folder
// itself: chooseState, or "" where --state can't choose another.
func statePrivate(stateDir, choose string) error {
	err := stateFolderAlone(stateDir, choose)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	if err := appLogFolderPrivate(appLogDir(stateDir)); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	return err
}

// appLogFolderPrivate is stateFolderPrivate's judgment of the app log folder, which the
// supervisor makes when it finds it gone.
func appLogFolderPrivate(logs string) error {
	return folderPrivate(logs, ", so another account could have the connector end your programs: make the folder yours alone"+changedAdvice,
		", so another account could read what your apps print, which can include their secrets: make the folder yours alone")
}

// stateFolderAlone is statePrivate's judgment of the state folder without its log folder.
func stateFolderAlone(stateDir, choose string) error {
	return folderPrivate(stateDir, ", so another program could stand in for the connector: make the folder yours alone"+choose+changedAdvice,
		", so another account could read what the connector keeps there, such as its keys: make the folder yours alone"+choose)
}

// chooseState ends a refusal of the state folder where --state can name another: at the
// connector's start and in its commands, not in an installer's check.
const chooseState = ", or choose another with --state"

// stateFolderCommand is the hidden command an install script runs with the binary it
// installs, before putting it in place: `ovenlight __state-folder <dir>` fails, with the
// refusal status would give, where the connector's start would refuse dir as its state
// folder. stateFolderPrivate is that start's verdict, here without chooseState, since an
// installer has no --state to give: ownFolder, which runs first, only mends a folder that
// passes either way.
const stateFolderCommand = "__state-folder"

func cmdStateFolder(args []string) error {
	if len(args) != 1 {
		return usageError("usage: ovenlight " + stateFolderCommand + " <dir>")
	}
	if err := statePrivate(args[0], ""); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	return nil
}

// folderPrivate is stateFolderPrivate's refusal of dir, with what to add for an account
// that can write into it and one that can read it.
func folderPrivate(dir, write, read string) error {
	if err := jsonfile.CheckFolderOf(dir, os.Geteuid()); err != nil {
		return stateFolderError{refusedKept(err, write, dir)}
	}
	if err := jsonfile.CheckUnreadable(dir); err != nil {
		return stateFolderError{refusedKept(err, read, dir)}
	}
	return nil
}
