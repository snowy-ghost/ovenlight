package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"math/rand/v2"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
)

// The updater's files in the state folder: update.json, its record, and updates-off,
// there while updates are off. That choice is a file of its own, so a binary that drops
// a field of update.json it doesn't know can't lose it.
const (
	updateStateFile = "update.json"
	updatesOffFile  = "updates-off"
)

// The updater's clock. Every interval is a fraction or a multiple of updateHour, so a
// test-key build can run its days in minutes.
var (
	updateMinute = updateHour / 60
	updateDay    = 24 * updateHour
	// quietFor without a request is a quiet moment, and a swap waits as long after the
	// connector starts or wakes, so its apps are serving when the trial records them.
	quietFor = 10 * updateMinute
	// awakeTick is how often a trial adds up its time awake: 10 seconds.
	awakeTick = updateHour / 360
)

// The night, on dayTime's clock, when a quiet connector takes an update that isn't a
// security fix. Each computer's starts later by up to two hours, by its daily minute
// (nightOf), so computers spread out, and fewer swap as the OS restarts for its own
// updates.
const nightStart, nightEnd = 2 * time.Hour, 5 * time.Hour

// nightOf is when the night starts for the computer whose daily check is at minute.
func nightOf(minute int) time.Duration {
	return nightStart + time.Duration(minute%120)*time.Minute
}

// updateState is update.json. Only the connector writes it, and only uninstall --purge
// deletes it. Fields are added, never renamed or reinterpreted (docs/protocol.md).
type updateState struct {
	// Index is the signed index accepted last, byte for byte as fetched. It's local state
	// and never checked again, so its serial, secure and reinstallBelow still bind a binary
	// whose keys couldn't verify it.
	Index []byte `json:"index,omitempty"`
	// Seen is when this computer first saw the index's latest named: its wait starts then.
	Seen time.Time `json:"seen,omitzero"`
	// Since is when the updater first ran here, and Minute the minute of the day, chosen at
	// random then, of its daily check.
	Since  time.Time `json:"since"`
	Minute int       `json:"minute"`
	// Checked is the last verified check, by the version CheckedBy. NextCheck is when the
	// next one is due, and CheckError why the last one failed, "" once one works.
	Checked    time.Time `json:"checked,omitzero"`
	CheckedBy  string    `json:"checkedBy,omitempty"`
	NextCheck  time.Time `json:"nextCheck,omitzero"`
	CheckError string    `json:"checkError,omitempty"`
	// Updated is the last update that passed its trial. Failed is the last one that
	// failed: a download, a swap, or a trial that rolled back.
	Updated *updateEvent   `json:"updated,omitempty"`
	Failed  *updateFailure `json:"failed,omitempty"`
	// Unpacked is the release whose uninstall script the kept folder (updater.unpacked)
	// was last given (refreshUninstall), and UnpackTries how many times writing the script
	// has failed for the release since. It names a release, not a folder, so a release
	// that keeps the script elsewhere reads it as written.
	Unpacked    string `json:"unpacked,omitempty"`
	UnpackTries int    `json:"unpackTries,omitempty"`
}

// updateEvent is an update from one version to another, and when.
type updateEvent struct {
	From string    `json:"from"`
	To   string    `json:"to"`
	At   time.Time `json:"at"`
}

// updateFailure is the version that failed, when, why, and how many times in a row that
// version has failed. It's tried again the next night.
type updateFailure struct {
	Version string    `json:"version"`
	At      time.Time `json:"at"`
	Error   string    `json:"error"`
	Count   int       `json:"count"`
}

// loadUpdateState reads update.json from the state folder: an empty record when there's
// none.
func loadUpdateState(stateDir string) (*updateState, error) {
	st := &updateState{}
	path := filepath.Join(stateDir, updateStateFile)
	data, err := jsonfile.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return st, nil
	}
	if err == nil {
		err = json.Unmarshal(data, st)
	}
	if err != nil {
		return nil, fmt.Errorf("can't read %s: %w", path, err)
	}
	return st, nil
}

// updatesOff reports whether updates are off. A file it can't check counts as there.
func updatesOff(stateDir string) bool {
	_, err := os.Lstat(filepath.Join(stateDir, updatesOffFile))
	return !errors.Is(err, os.ErrNotExist)
}

// installedBinary is the binary the service runs, in the connector's bin folder.
func installedBinary(stateDir string) string {
	name := "ovenlight"
	if runtime.GOOS == "windows" {
		name += ".exe"
	}
	return filepath.Join(stateDir, "bin", name)
}

// selfUpdating reports whether a connector of version v updates itself: a release build,
// started as the installed service, whose binary exe is the installed one. They're
// compared as files, so a symlinked home or a differently cased Windows path still
// matches. Development builds, pre-releases, builds from source and a foreground run
// never update themselves.
func selfUpdating(v string, service bool, exe, installed string) bool {
	if _, ok := semver(v); !ok || !service {
		return false
	}
	a, errA := os.Stat(exe)
	b, errB := os.Stat(installed)
	return errA == nil && errB == nil && os.SameFile(a, b)
}

// updater checks daily for a new release, downloads it once it's due, and swaps it in at
// a quiet moment. Go's timers stop while the computer sleeps, so it compares the wall
// clock with the times update.json keeps.
type updater struct {
	d    *daemon
	base string // where releases come from: updateBase
	v    string // the running version
	now  func() time.Time
	boot func() time.Duration // sinceBoot; nil to go by the wall clock
	swap func(pendingSwap) error
	// unpacked is the folder that keeps the uninstall script, or "" for none (see
	// uninstallFolder). makeUnpacked, set only where the connector keeps that folder
	// itself, makes it when it's missing.
	unpacked     string
	makeUnpacked func(dir string) error

	mu    sync.Mutex // serializes checks, downloads and swaps: the loop's and update now's
	st    updateState
	ready string // the release extracted into next, waiting for its moment
	next  string
	// wake is when the updater last looked, and since when the connector has been up and
	// awake. polls counts its looks, which a trial watches.
	wake  wakeWatch
	polls atomic.Int64
}

// newUpdater starts the updater from update.json. One it can't read would stop updates
// for good, so it's kept aside as update.json.bad and the updater starts afresh: its first
// check fetches the index again.
func newUpdater(d *daemon) *updater {
	st, err := loadUpdateState(d.stateDir)
	if err != nil {
		path := filepath.Join(d.stateDir, updateStateFile)
		log.Printf("updates: %v; it's kept as %s.bad, and the updater starts afresh", err, updateStateFile)
		if err := os.Rename(path, path+".bad"); err != nil {
			log.Printf("updates: %v", err)
		}
		st = &updateState{}
	}
	u := &updater{d: d, base: updateBase, v: version(),
		now: func() time.Time { return time.Now().Round(0) }, boot: sinceBoot, swap: d.swapIn, st: *st}
	u.unpacked, u.makeUnpacked = uninstallFolder()
	u.start()
	return u
}

// start sets up the record on the first run, and has a version's first run check at once,
// so a new release's first check comes within its trial. That run also forgets which
// release's uninstall script the folder was given, since another release may have run in
// between, an installer's with its own script.
func (u *updater) start() {
	now := u.now()
	u.wake = wakeWatch{awake: now, boot: u.boot}
	u.wake.note(now, 0) // the first run
	if u.st.Since.IsZero() {
		u.st.Since, u.st.Minute = now, rand.N(24*60)
	}
	if u.st.CheckedBy != u.v {
		u.st.NextCheck, u.st.Unpacked, u.st.UnpackTries = time.Time{}, "", 0
	}
	u.save()
}

// run polls every minute until stop is closed.
func (u *updater) run(stop <-chan struct{}) {
	ctx, cancel := context.WithCancel(context.Background())
	go func() { <-stop; cancel() }()
	t := time.NewTicker(updateMinute)
	defer t.Stop()
	for {
		u.poll(ctx)
		select {
		case <-stop:
			return
		case <-t.C:
		}
	}
}

// wakeWatch tells, from a loop that runs every few minutes or more often, since when the
// computer has been awake. Nothing runs while the computer sleeps, so a clock that goes
// on through a sleep shows one: a run more than gap after the last means the computer
// slept in between, and has been awake only since. That clock is the time since boot
// (see sinceBoot), which goes on through a sleep on macOS, Linux and Windows. Go's timers
// stop through one on macOS and Linux and count it on Windows, which changes only when
// the first run after a wake comes, so the watch holds either way. A change of the wall
// clock leaves the time since boot alone, and the time the computer has been awake moves
// with such a change, so it's still now less the time awake. Where the time since boot
// can't be read, the wall clock stands in, and a run before the last counts as a sleep too.
type wakeWatch struct {
	ran, awake time.Time
	ranBoot    time.Duration        // the time since boot at ran; 0 when unread
	boot       func() time.Duration // sinceBoot; nil to go by the wall clock
}

// note notes a run at now and returns since when the computer has been awake.
func (w *wakeWatch) note(now time.Time, gap time.Duration) time.Time {
	var boot time.Duration
	if w.boot != nil {
		boot = w.boot()
	}
	since := now.Sub(w.ran)
	if boot > 0 && w.ranBoot > 0 {
		since = boot - w.ranBoot
		if !w.awake.IsZero() {
			w.awake = w.awake.Add(now.Sub(w.ran) - since) // the wall clock's change
		}
	}
	if !w.ran.IsZero() && (since > gap || since < 0) {
		w.awake = now
	}
	w.ran, w.ranBoot = now, boot
	return w.awake
}

// noteAwake notes that the updater runs at now, and returns since when the connector has
// been up and awake. A poll that held u.mu three minutes looks like a sleep, which only
// delays a swap. u.mu is held.
func (u *updater) noteAwake(now time.Time) time.Time {
	u.polls.Add(1)
	return u.wake.note(now, 3*updateMinute)
}

// poll checks when a check is due, then takes the update the index held names a step
// further: its download once it's due, and its swap at its moment.
func (u *updater) poll(ctx context.Context) {
	u.mu.Lock()
	defer u.mu.Unlock()
	// Once a swap has begun the exit, another would make the new binary .prev.
	if ctx.Err() != nil || u.d.exitBegun.Load() {
		return
	}
	now := u.now()
	u.noteAwake(now)
	if u.st.NextCheck.After(now.Add(updateDay + updateHour)) {
		u.st.NextCheck = now // the clock was set back
	}
	// Times noted while the clock ran ahead would hold the wait, the retry and every quiet
	// moment back as long, and hide a week without a check.
	for _, t := range []*time.Time{&u.st.Seen, &u.st.Checked, &u.st.Since} {
		if t.After(now) {
			*t = now
		}
	}
	// A failure less than a day ahead may be this start's clock still behind, so it keeps
	// its time, and its retry stays in the night.
	if f := u.st.Failed; f != nil && f.At.After(now.Add(updateDay)) {
		f.At = now
	}
	if u.d.lastRequestTime(now).After(now) {
		u.d.lastRequest.Store(now.UnixNano())
	}
	checked := false
	if !now.Before(u.st.NextCheck) {
		_, _, idx, err := u.check(ctx)
		if checked = err == nil; checked {
			u.refreshUninstall(ctx, idx)
		}
	}
	u.advance(ctx, checked)
}

// check fetches the published index and judges it against the one held. A verified
// check holds a new index, and schedules the next check for the next day at the chosen
// minute. A failed one is tried again within the hour.
func (u *updater) check(ctx context.Context) (data, sig []byte, idx *updateIndex, err error) {
	data, sig, err = fetchIndex(ctx, u.base)
	fresh := false
	if err == nil {
		idx, fresh, err = checkIndex(u.st.Index, data, sig)
	}
	if ctx.Err() != nil {
		return nil, nil, nil, ctx.Err() // shutting down
	}
	now := u.now()
	if err != nil {
		log.Printf("update check: %v", err)
		u.st.CheckError, u.st.NextCheck = errorText(err), now.Add(updateMinute+rand.N(59*updateMinute))
		u.save()
		return nil, nil, nil, err
	}
	held := ""
	if h, err := parseIndex(u.st.Index); err == nil {
		held = h.Latest
	}
	if fresh {
		log.Printf("update check: the index names %s as the latest, %s as secure and %s as the oldest to update without its install script",
			idx.Latest, idx.Secure, idx.ReinstallBelow)
		u.st.Index = data
	}
	if idx.Latest != held {
		u.st.Seen = now // its wait starts
	}
	u.st.Checked, u.st.CheckedBy, u.st.CheckError = now, u.v, ""
	u.st.NextCheck = nextAt(now.Add(updateMinute), time.Duration(u.st.Minute)*time.Minute)
	u.save()
	return data, sig, idx, nil
}

// advance downloads the release the index held names once it's due, after a check that
// worked (checked says this poll's did), and swaps it in at its moment, after a fresh fetch
// of the index that still names it. updates-off is read before the download, and before
// the swap once that fetch is done.
func (u *updater) advance(ctx context.Context, checked bool) {
	now := u.now()
	p := planUpdate(&u.st, u.v)
	// Nothing is downloaded or swapped during the last update's trial, which may need the
	// record.
	if p.target == "" || now.Before(p.after) || updatesOff(u.d.stateDir) || u.d.onTrial() {
		return
	}
	// A fetch that failed waits for its retry, as the daily check does.
	if u.st.CheckError != "" && now.Before(u.st.NextCheck) {
		return
	}
	if u.ready != p.target {
		// A download waits as long after a start or a wake as the swap does, so a computer's
		// short wakes in its sleep (a Mac's Power Nap) don't spend each night's try.
		if now.Sub(u.wake.awake) < quietFor {
			return
		}
		// A failed download waits for the night, so it follows a check that worked: a start or
		// a wake before the network is up then costs only the check's retry within the hour.
		if !checked {
			if _, _, _, err := u.check(ctx); err == nil {
				u.advance(ctx, true) // on the index that check holds
			}
			return
		}
		if err := u.download(ctx, p.idx); err != nil && ctx.Err() == nil {
			u.fail(p.target, err)
		}
		return // its swap comes at a later poll
	}
	if !swapNow(now, p, u.d.lastRequestTime(now), u.wake.awake) {
		return
	}
	data, sig, idx, err := u.check(ctx)
	if err != nil {
		return
	}
	if target, _, _ := updateTarget(u.v, idx, u.st.Seen); target != p.target {
		log.Printf("updates: the index no longer names %s, so it isn't installed", p.target)
		return
	}
	// The fetch can take a minute: updates may have gone off meanwhile.
	if updatesOff(u.d.stateDir) {
		return
	}
	u.apply(pendingSwap{Version: p.target, Next: u.next, Index: data, Sig: sig, Namespace: nsLatest})
}

// refreshUninstall gives the kept folder (unpacked) this release's uninstall script, from
// its archive as idx, just checked, lists it. An update swaps only the binary, while
// owners uninstall with the script in that folder, which has to remove what this release
// keeps. Only a release an update swapped in needs it, since an installer brings its own
// script. A failed download is tried at the next check, and a script that can't be
// written at the next 2 (unpackTries in all), so the downloads stay bounded. It waits
// while updates are off or a trial runs. A folder with no uninstall script is left
// alone, unless the connector keeps it itself (makeUnpacked), which then makes it, and an
// index that names a later release leaves the script to that one. Where the connector
// keeps the folder, the archive is downloaded into it too, so the script comes from a
// file only administrators can change.
func (u *updater) refreshUninstall(ctx context.Context, idx *updateIndex) {
	if u.unpacked == "" || u.st.Unpacked == u.v || idx.Latest != u.v || updatesOff(u.d.stateDir) || u.d.onTrial() {
		return
	}
	script := filepath.Join(u.unpacked, uninstallScript())
	swapped := u.st.Updated != nil && u.st.Updated.To == u.v
	fi, err := os.Lstat(script)
	mk := u.makeUnpacked != nil && errors.Is(err, os.ErrNotExist)
	if swapped && (mk || err == nil && fi.Mode().IsRegular()) {
		archives := filepath.Dir(installedBinary(u.d.stateDir))
		if u.makeUnpacked != nil {
			archives = u.unpacked
		}
		// err is nil here unless the folder is to be made.
		if mk {
			err = u.makeUnpacked(u.unpacked)
		}
		if err == nil {
			var archive string
			if archive, err = downloadArchive(ctx, u.base, archives, idx); err != nil {
				if ctx.Err() == nil {
					log.Printf("updates: %s stays as it was for now: %v", script, err)
				}
				return
			}
			defer os.Remove(archive)
			next := script + ".next"
			err = extractEntry(archive, strings.HasSuffix(archiveName(), ".zip"), "ovenlight-connector-"+u.v+"/"+uninstallScript(), next)
			if err == nil {
				if err = os.Rename(next, script); err != nil {
					os.Remove(next)
				}
			}
		}
		if err != nil {
			if u.st.UnpackTries++; u.st.UnpackTries < unpackTries {
				log.Printf("updates: %s stays as it was for now: %v", script, err)
				u.save()
				return
			}
			log.Printf("updates: %s stays as it was: %v", script, err)
		} else {
			log.Printf("updates: %s is now %s's", script, u.v)
		}
	}
	u.st.Unpacked, u.st.UnpackTries = u.v, 0
	u.save()
}

// unpackTries is how many checks try to write a release's uninstall script.
const unpackTries = 3

// uninstallFolderName is the folder under Program Files where Windows keeps the uninstall
// script. install.ps1 and uninstall.ps1 name it too (a test checks).
const uninstallFolderName = "Ovenlight Connector"

// uninstallScript is this system's uninstall script, as a release ships it.
func uninstallScript() string {
	if runtime.GOOS == "windows" {
		return "uninstall.ps1"
	}
	return "uninstall.sh"
}

// download fetches idx's latest release and takes its binary out into bin/ovenlight.next.
func (u *updater) download(ctx context.Context, idx *updateIndex) error {
	u.ready = ""
	bin := filepath.Dir(installedBinary(u.d.stateDir))
	archive, err := downloadArchive(ctx, u.base, bin, idx)
	if err != nil {
		return err
	}
	defer os.Remove(archive)
	next, err := extractBinary(archive, bin, idx.Latest)
	if err != nil {
		return err
	}
	log.Printf("updates: downloaded %s", idx.Latest)
	u.ready, u.next = idx.Latest, next
	return nil
}

// apply hands the swap to swapIn, and records its failure.
func (u *updater) apply(p pendingSwap) {
	u.ready = ""
	log.Printf("updates: installing %s", p.Version)
	if err := u.swap(p); err != nil {
		u.fail(p.Version, err)
	}
}

// fail records a failed update of version.
func (u *updater) fail(version string, err error) {
	log.Printf("updates: %s failed: %v", version, err)
	u.st.noteFailure(version, u.now(), err)
	u.save()
}

// errorText is an update's error as status and doctor show it: on one line and bounded,
// since some of it, such as a downloaded binary's output, isn't ours.
func errorText(err error) string { return clip(err.Error(), maxErrorText) }

// maxErrorText has to hold the longest refusal a start or an update records whole: a
// folder's on macOS, whose advice names the folder twice more, under a home folder whose
// account name is 32 characters, 586 in all (TestFolderRefusalsFitAnUpdateFailure). The
// command that removes the list comes last, and it is the part the owner can't guess.
const maxErrorText = 600

// noteFailure records a failed update of version at at, counting it with the failures of
// that version before it.
func (st *updateState) noteFailure(version string, at time.Time, err error) {
	f := &updateFailure{Version: version, At: at, Error: errorText(err), Count: 1}
	if st.Failed != nil && st.Failed.Version == version {
		f.Count = st.Failed.Count + 1
	}
	st.Failed = f
}

func (u *updater) save() {
	if err := jsonfile.Save(filepath.Join(u.d.stateDir, updateStateFile), &u.st); err != nil {
		log.Printf("updates: saving %s: %v", updateStateFile, err)
	}
}

// updateNowWait bounds an update now request: its download, and the swap.
const updateNowWait = downloadTimeout + 5*time.Minute

// updateNow applies the release a canary index names, at once: every check but the
// serial, the wait and the quiet window, and no fetch of the published index before the
// swap, which never names a release before it's promoted. It applies once and stores
// nothing: the updater never lowers a secure it holds, so a canary index it kept would
// leave the computer unable to take a pull.
func (u *updater) updateNow(ctx context.Context, data, sig []byte) (string, error) {
	u.mu.Lock()
	defer u.mu.Unlock()
	if updatesOff(u.d.stateDir) {
		return "", errors.New("updates are off: ovenlight update on turns them back on")
	}
	if u.d.exitBegun.Load() {
		return "", errors.New("the connector is restarting on a new release")
	}
	if u.d.onTrial() {
		return "", fmt.Errorf("%s is still on its trial, which ends %s after it started: try again then", u.v, humanDuration(quietFor))
	}
	// Every check but the serial: a canary index can't lower the held index's secure or
	// reinstallBelow either.
	idx, _, err := readAgainst(u.st.Index, data, sig, nsCanary)
	if err != nil {
		return "", fmt.Errorf("the connector doesn't take this index: %w", err)
	}
	target, _, script := updateTarget(u.v, idx, u.now())
	switch {
	case script:
		// A canary's release isn't the latest yet, so it's installed from its own folder.
		return "", fmt.Errorf("%s needs its install script: the connector, %s, is below %s, the oldest an update can replace by binary alone. Install %s by hand from %s/%s/ with the steps in %s",
			idx.Latest, u.v, idx.ReinstallBelow, idx.Latest, u.base, idx.Latest, olderDocs)
	case target == "":
		return "", fmt.Errorf("the index names %s, and the connector runs %s: it never installs the same or an older release", idx.Latest, u.v)
	}
	now := u.now()
	if up := now.Sub(u.noteAwake(now)); up < quietFor {
		wait := (quietFor - up + time.Minute - 1).Truncate(time.Minute) // in whole minutes, rounded up
		return "", fmt.Errorf("the connector swaps only once it has been up and awake for %s, so its apps are serving: try again in %s",
			humanDuration(quietFor), humanDuration(wait))
	}
	if err := u.download(ctx, idx); err != nil {
		return "", fmt.Errorf("downloading %s: %w", idx.Latest, err)
	}
	if updatesOff(u.d.stateDir) {
		return "", errors.New("updates were turned off: ovenlight update on turns them back on")
	}
	u.ready = "" // the loop downloads its own target again
	log.Printf("updates: installing %s, as update now --index asked", target)
	if err := u.swap(pendingSwap{Version: target, Next: u.next, Index: data, Sig: sig, Namespace: nsCanary}); err != nil {
		return "", fmt.Errorf("installing %s failed: %w", target, err)
	}
	return fmt.Sprintf("Installing %s: the connector restarts on it.", target), nil
}

// updatePlan is what the updater does with the index held, for a connector at a version:
// the release it installs (target), from when (after) at a quiet moment, and by when
// (by) busy or not. script is set when the latest needs its install script.
type updatePlan struct {
	idx       *updateIndex
	target    string
	after, by time.Time
	night     time.Duration // when this computer's night starts (nightOf)
	security  bool          // the running version is below secure
	script    bool
}

// planUpdate is the update st's index names for version v, as updateTarget times it. One
// still waiting a day after it's due (a security fix, from when it's due) goes at the
// start of the next night, or as soon as the connector runs after that. A version that
// failed is tried again the next night (the first start of one at least an hour after it
// failed), busy or not.
func planUpdate(st *updateState, v string) updatePlan {
	idx, err := parseIndex(st.Index)
	if err != nil {
		return updatePlan{}
	}
	cur, ok := semver(v)
	p := updatePlan{idx: idx, night: nightOf(st.Minute), security: ok && less(cur, idx.secure)}
	// The wait never starts before the index was signed, so a clock that was behind when
	// this computer first saw it, or set back since, can't shorten it once it's put right.
	// A security fix has no wait to shorten.
	seen := st.Seen
	if signed := time.Unix(idx.Serial, 0); !p.security && seen.Before(signed) {
		seen = signed
	}
	var due time.Time
	if p.target, due, p.script = updateTarget(v, idx, seen); p.target == "" {
		return p
	}
	p.after, p.by = due, nextAt(due.Add(updateDay), p.night)
	if p.security {
		p.by = nextAt(due, p.night)
	}
	// A retry that comes later moves both: a computer that's never quiet takes it that
	// night too.
	if f := st.Failed; f != nil && f.Version == p.target {
		if retry := nextAt(f.At.Add(updateHour), p.night); retry.After(p.after) {
			p.after, p.by = retry, retry
		}
	}
	return p
}

// swapNow reports whether p's swap may happen now, given the last request through an app
// node, the admin API or the control socket, and since when the connector has been up and
// awake: never in its first quietFor, then at a quiet moment in the night, at any quiet
// moment for a security fix, and from p.by on busy or not.
func swapNow(now time.Time, p updatePlan, lastRequest, awake time.Time) bool {
	switch {
	case now.Before(p.after) || now.Sub(awake) < quietFor:
		return false
	case !now.Before(p.by):
		return true
	}
	return now.Sub(lastRequest) >= quietFor && (p.security || p.inNight(now))
}

// inNight reports whether t is in this computer's night, from p.night to nightEnd.
func (p updatePlan) inNight(t time.Time) bool {
	d := dayTime(t)
	return d >= p.night && d < nightEnd
}

// nextAt is the first time from t on whose time of day, on dayTime's clock, is at. On a
// night the clocks change it can be an hour off. The time zone is the one the connector
// started in: a change of zone takes effect when it next starts.
func nextAt(t time.Time, at time.Duration) time.Time {
	wait := (at - dayTime(t) + 24*time.Hour) % (24 * time.Hour)
	return t.Add(wait / (time.Hour / updateHour))
}

// updateView is the updater as status, the MCP status tool and doctor show it.
type updateView struct {
	// SelfUpdating is set when the running connector checks daily and installs updates: a
	// release build started as the installed service.
	SelfUpdating bool `json:"selfUpdating"`
	// Off is set by ovenlight update off: the connector still checks, and installs nothing.
	Off        bool      `json:"off"`
	LastCheck  time.Time `json:"lastCheck,omitzero"` // the last verified check
	CheckError string    `json:"checkError,omitempty"`
	// Latest and Secure are as the index held names them, and Serial is that index's.
	Latest string `json:"latest,omitempty"`
	Secure string `json:"secure,omitempty"`
	Serial int64  `json:"serial,omitempty"`
	// Pending is the release it would install next. InstallAfter and InstallBy are set
	// only while SelfUpdating is set and Off isn't: it installs Pending on its own from
	// InstallAfter at a quiet moment, and by InstallBy busy or not. Once its moment has
	// come InstallAfter is now, or for a regular release outside the night the start of
	// the next.
	Pending      string    `json:"pending,omitempty"`
	InstallAfter time.Time `json:"installAfter,omitzero"`
	InstallBy    time.Time `json:"installBy,omitzero"`
	// NeedsScript is set when Latest needs its install script: an update replaces only the
	// binary.
	NeedsScript bool           `json:"needsInstallScript,omitempty"`
	LastUpdate  *updateEvent   `json:"lastUpdate,omitempty"`
	Failure     *updateFailure `json:"failure,omitempty"` // a failed update to the release it installs next
	// BelowSecure is set when the running release has a security problem: it's below Secure.
	BelowSecure bool `json:"belowSecure,omitempty"`

	since time.Time // when the updater first ran here
	// folderRefused is doctor's: the state folder is one the connector refuses, which stops
	// every update before its swap.
	folderRefused bool
}

// when is a time as status and doctor show it.
func when(t time.Time) string { return t.Local().Format("2 Jan 15:04") }

// installs says when Pending installs on its own, as status and doctor put it.
func (u *updateView) installs(now time.Time) string {
	// Once its moment has come, the download and the swap each follow a check that works.
	if u.CheckError != "" && (!now.Before(u.InstallAfter) || !now.Before(u.InstallBy)) {
		return "installs on its own once a check works"
	}
	if !now.Before(u.InstallBy) {
		return "installs on its own as soon as it can"
	}
	if !u.InstallAfter.Before(u.InstallBy) {
		return "installs on its own at " + when(u.InstallBy) + ", busy or not"
	}
	return fmt.Sprintf("installs on its own at a quiet moment from %s, and by %s even if busy", when(u.InstallAfter), when(u.InstallBy))
}

// steps is the way to install a release by hand, as status and doctor put it. The verified
// steps take any index we signed, an older one too, so they come with the serial of the
// index held, which an older one can't reach, whatever the server made the checks fail on.
func (u *updateView) steps() string {
	if u.Serial == 0 {
		return "the verified steps in " + installDocs
	}
	return fmt.Sprintf("the verified steps in %s, checking that the index's serial is at least %d", installDocs, u.Serial)
}

// daemonUpdate is readUpdateView for the connector that sent reply, and its version: with
// none running, for this binary.
func daemonUpdate(stateDir string, reply *controlReply, now time.Time) (*updateView, string) {
	v, self := version(), false
	if reply != nil {
		v, self = reply.Version, reply.SelfUpdating
	}
	return readUpdateView(stateDir, v, self, now), v
}

// readUpdateView describes the updater at now for a connector at version v from
// update.json and updates-off, fetching nothing.
func readUpdateView(stateDir, v string, self bool, now time.Time) *updateView {
	u := &updateView{SelfUpdating: self, Off: updatesOff(stateDir)}
	st, err := loadUpdateState(stateDir)
	if err != nil {
		u.CheckError = err.Error()
		return u
	}
	u.LastCheck, u.CheckError, u.LastUpdate, u.since = st.Checked, st.CheckError, st.Updated, st.Since
	p := planUpdate(st, v)
	if p.idx == nil {
		return u
	}
	u.Latest, u.Secure, u.Serial, u.NeedsScript, u.BelowSecure = p.idx.Latest, p.idx.Secure, p.idx.Serial, p.script, p.security
	if p.target != "" {
		u.Pending = p.target
		if self && !u.Off {
			u.InstallAfter, u.InstallBy = p.after, p.by
			if now.After(p.after) {
				u.InstallAfter = now
			}
			if !p.security && !p.inNight(u.InstallAfter) && u.InstallAfter.Before(p.by) {
				u.InstallAfter = nextAt(u.InstallAfter, p.night) // a quiet moment in the night
			}
		}
		// Only the release it would install: one the index no longer names was pulled.
		if f := st.Failed; f != nil && f.Version == p.target {
			u.Failure = f
		}
	}
	return u
}
