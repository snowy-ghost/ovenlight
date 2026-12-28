package main

import (
	"bytes"
	"cmp"
	"context"
	"encoding/json"
	"errors"
	"io/fs"
	"log"
	"maps"
	"os/exec"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/push"
)

// The Offline Alert's settings, and its all-clear. The owner sets two things per computer,
// from their phones or the CLI: whether the alert is on, which by default it is unless
// the computer has a battery and sleeps when its lid closes, and quiet hours, one daily
// window in this computer's time in which a sleep sounds no alert. The connector owns the
// clock: each check-in whose alert would land in the window sends the window's end, and
// the relay holds the alert until two check-ins and a minute after it.

// quietHours is the owner's one daily window, in this computer's local time, in which
// the Offline Alert waits: From and To as "15:04", crossing midnight when To is earlier.
type quietHours struct {
	From string `json:"from"`
	To   string `json:"to"`
}

// maxQuiet is the longest quiet hours may be, so the relay's hold stays under its cap of
// 26 hours ahead.
const maxQuiet = 23 * time.Hour

// clockMinutes reads "15:04" as minutes past midnight.
func clockMinutes(s string) (int, bool) {
	t, err := time.Parse("15:04", s)
	return t.Hour()*60 + t.Minute(), err == nil && len(s) == 5
}

func (q quietHours) check() error {
	from, ok1 := clockMinutes(q.From)
	to, ok2 := clockMinutes(q.To)
	switch {
	case !ok1 || !ok2:
		return errors.New("quiet hours are two times of day as HH:MM, such as 23:00 and 07:00")
	case from == to:
		return errors.New("quiet hours can't start and end at the same time")
	case time.Duration((to-from+24*60)%(24*60))*time.Minute > maxQuiet:
		return errors.New("quiet hours can't be longer than 23 hours")
	}
	return nil
}

// window is when the window that holds alert, or a moment up to within after it, begins
// and ends, in alert's location, or zero when none does. Its start and end are resolved on
// the day each falls on (see wallTime), so a change to summer time can bring two windows
// within: it's from the first's start to the last's end.
func (q quietHours) window(alert time.Time, within time.Duration) (first, last time.Time) {
	from, _ := clockMinutes(q.From)
	to, _ := clockMinutes(q.To)
	y, m, d := alert.Date()
	// A window under a day that holds alert starts on its day or the one before, and one
	// that begins within an hour of it on its day or the one after.
	for _, day := range []int{d - 1, d, d + 1} {
		endDay := day
		if to < from {
			endDay++
		}
		start, end := wallTime(alert.Location(), y, m, day, from), wallTime(alert.Location(), y, m, endDay, to)
		if !alert.Add(within).Before(start) && alert.Before(end) && end.After(last) {
			if last = end; first.IsZero() {
				first = start
			}
		}
	}
	return first, last
}

// wallTime is minutes past midnight on y-m-d in loc. A time a change to summer time skips
// moves forward by the gap, and one a change back repeats is its first pass. Go's
// time.Date picks either, by the zone's side of UTC.
func wallTime(loc *time.Location, y int, m time.Month, d, minutes int) time.Time {
	t := time.Date(y, m, d, 0, minutes, 0, 0, loc)
	wall := time.Date(y, m, d, 0, minutes, 0, 0, time.UTC)
	shows := func(u time.Time) bool {
		return time.Date(u.Year(), u.Month(), u.Day(), u.Hour(), u.Minute(), 0, 0, time.UTC).Equal(wall)
	}
	// The time at the offset before any change: in a gap, past it by the gap, and in a
	// repeat, its first pass. Changes come months apart.
	_, before := t.Add(-12 * time.Hour).Zone()
	early := wall.Add(-time.Duration(before) * time.Second).In(loc)
	if !shows(t) || early.Before(t) && shows(early) {
		return early
	}
	return t
}

// alertSettings is a change to the Offline Alert's settings, as `PUT
// /v1/pilot-light/alerts` and the pilot-light command take it: each set field changes,
// to on (nil for the default) and quiet (nil for none).
type alertSettings struct {
	setOn    bool
	on       *bool
	setQuiet bool
	quiet    *quietHours
}

// parseAlertSettings reads {"on": true, false or null} and {"quiet": {"from", "to"} or
// null}, either or both.
func parseAlertSettings(body []byte) (alertSettings, error) {
	var fields struct {
		On    json.RawMessage `json:"on"`
		Quiet json.RawMessage `json:"quiet"`
	}
	var s alertSettings
	if err := json.Unmarshal(body, &fields); err != nil || fields.On == nil && fields.Quiet == nil {
		return s, errors.New(`send {"on": true, false or null}, {"quiet": {"from": "23:00", "to": "07:00"} or null}, or both`)
	}
	null := []byte("null")
	if s.setOn = fields.On != nil; s.setOn && !bytes.Equal(fields.On, null) {
		if err := json.Unmarshal(fields.On, &s.on); err != nil {
			return s, errors.New(`on is true, false or null`)
		}
	}
	if s.setQuiet = fields.Quiet != nil; s.setQuiet && !bytes.Equal(fields.Quiet, null) {
		if err := json.Unmarshal(fields.Quiet, &s.quiet); err != nil {
			return s, errors.New(`quiet is {"from": "23:00", "to": "07:00"} or null`)
		}
		if err := s.quiet.check(); err != nil {
			return s, err
		}
	}
	return s, nil
}

func (p *pilot) setAlertSettings(s alertSettings) error {
	return p.update(func(st *pilotState) {
		if s.setOn {
			st.Alerts = s.on
		}
		if s.setQuiet {
			st.Quiet = s.quiet
		}
	})
}

// alertsOn is whether the Offline Alert is on now, and whether that's its default: on,
// unless the computer has a battery and sleeps when its lid closes.
func (p *pilot) alertsOn() (on, byDefault bool) {
	p.mu.Lock()
	set := p.st.Alerts
	p.mu.Unlock()
	if set != nil {
		return *set, false
	}
	return !p.lid.sleepsWithLid(p.now()), true
}

// lidCheck is sleepsWithLid, but for tests.
var lidCheck = sleepsWithLid

// lidWatch is whether the computer has a battery and sleeps when its lid closes, asked of
// check at most hourly, so a change after install counts.
type lidWatch struct {
	mu      sync.Mutex
	check   func() (bool, error)
	at      time.Time     // when the last check to end started, failed or not, zero before one
	sleeps  bool          // the last good check's answer, no before one
	running chan struct{} // closed when the check under way ends, nil when none is
	failing bool          // the last check failed, logged once until one succeeds
}

// sleepsWithLid waits for the first check to end. After that a check under way holds up
// only the caller that runs it, the others answering from the last good one, and a check
// that fails leaves that answer standing for the hour, as a good one would. With no good
// check yet, the answer is no: the Offline Alert stays on.
func (w *lidWatch) sleepsWithLid(now time.Time) bool {
	w.mu.Lock()
	defer w.mu.Unlock()
	if running := w.running; running != nil {
		if w.at.IsZero() {
			w.mu.Unlock()
			<-running
			w.mu.Lock()
		}
		return w.sleeps
	}
	if !w.at.IsZero() && now.Sub(w.at) < time.Hour && !now.Before(w.at) {
		return w.sleeps
	}
	running := make(chan struct{})
	w.running = running
	w.mu.Unlock()
	sleeps, err := w.check()
	w.mu.Lock()
	w.at = now
	if err == nil {
		w.sleeps = sleeps
	} else if !w.failing {
		log.Printf("Pilot Light: checking whether this computer sleeps when its lid closes: %v", err)
	}
	w.failing = err != nil
	w.running = nil
	close(running)
	return w.sleeps
}

// lidCheckTimeout is how long a command the lid check runs may take: one that takes
// longer counts as a failed check.
var lidCheckTimeout = 10 * time.Second

// lidCommand runs a command for the lid check and gives its output.
func lidCommand(name string, args ...string) (string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), lidCheckTimeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, name, args...)
	cmd.WaitDelay = time.Second // past the kill, for a child left holding its output
	out, err := cmd.Output()
	return string(out), err
}

// linuxBattery is whether fsys, /sys/class/power_supply, holds a battery that powers the
// computer: of type Battery, with a scope that isn't Device, as a wireless mouse's is.
func linuxBattery(fsys fs.FS) (bool, error) {
	supplies, err := fs.ReadDir(fsys, ".")
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return false, err
	}
	for _, s := range supplies {
		kind, _ := fs.ReadFile(fsys, s.Name()+"/type")
		scope, _ := fs.ReadFile(fsys, s.Name()+"/scope")
		if strings.TrimSpace(string(kind)) == "Battery" && strings.TrimSpace(string(scope)) != "Device" {
			return true, nil
		}
	}
	return false, nil
}

// linuxSuspends is whether systemd takes this computer off the network when a laptop's
// lid closes while plugged in, as Windows is judged: no with logind ignoring the lid or
// only locking the screen, and for a sleep, with its target (or sleep.target) masked, or
// its setting in sleep.conf set to no (as always-on.md has a server do): AllowSuspend for
// suspend, AllowHibernation for hibernate, and AllowHybridSleep or
// AllowSuspendThenHibernate for the two that use both, each of which, unset, is the
// first two together, as sleep.conf(5) has it. A lid that sleeps tries each of logind's
// SleepOperation in turn, so it's off unless every one is. A lid that powers off, halts
// or reboots takes it off whatever those say. fsys is the root.
func linuxSuspends(fsys fs.FS) (bool, error) {
	login, err := systemdConf(fsys, "logind.conf", "[Login]")
	if err != nil {
		return true, err
	}
	const sleepOps = "suspend-then-hibernate suspend hibernate" // SleepOperation's default
	ops := strings.Fields(sleepOps)
	lid, plugged := "suspend", "" // plugged in, the lid does as on battery unless set
	for _, kv := range login {
		switch kv[0] {
		case "HandleLidSwitch":
			lid = kv[1]
		case "HandleLidSwitchExternalPower":
			plugged = kv[1]
		case "SleepOperation":
			ops = strings.Fields(cmp.Or(kv[1], sleepOps)) // empty sets it back
		}
	}
	action := cmp.Or(plugged, lid)
	switch action {
	case "ignore", "lock":
		return false, nil
	case "poweroff", "halt", "reboot", "kexec":
		return true, nil
	}
	keys := map[string]string{"suspend": "AllowSuspend", "hibernate": "AllowHibernation",
		"hybrid-sleep": "AllowHybridSleep", "suspend-then-hibernate": "AllowSuspendThenHibernate"}
	if action != "sleep" {
		if keys[action] == "" {
			action = "suspend"
		}
		ops = []string{action}
	}
	sleep, err := systemdConf(fsys, "sleep.conf", "[Sleep]")
	if err != nil {
		return true, err
	}
	set := map[string]bool{}
	for _, kv := range sleep {
		switch strings.ToLower(kv[1]) {
		case "1", "yes", "y", "true", "t", "on":
			set[kv[0]] = true
		case "0", "no", "n", "false", "f", "off":
			set[kv[0]] = false
		}
	}
	allowed := func(key string) bool { on, ok := set[key]; return on || !ok }
next:
	for _, op := range ops {
		if keys[op] == "" {
			continue
		}
		for _, unit := range []string{"etc/systemd/system/", "run/systemd/system/"} {
			for _, target := range []string{op + ".target", "sleep.target"} {
				if dest, err := fs.ReadLink(fsys, unit+target); err == nil && dest == "/dev/null" {
					continue next
				}
			}
		}
		if _, ok := set[keys[op]]; ok || op == "suspend" || op == "hibernate" {
			if allowed(keys[op]) {
				return true, nil
			}
		} else if allowed("AllowSuspend") && allowed("AllowHibernation") {
			return true, nil
		}
	}
	return false, nil
}

// systemdConfDirs are where systemd looks for its configuration, first one first: a main
// file in an earlier one is used in place of a later one's, and so is a drop-in of the same
// name.
var systemdConfDirs = []string{"etc", "run", "usr/local/lib", "usr/lib"}

// systemdConf is the settings in section of one of systemd's configuration files (such as
// sleep.conf), as key and value in the order systemd reads them, so the last of a key
// wins: the main file, then its drop-ins in filename order.
func systemdConf(fsys fs.FS, conf, section string) ([][2]string, error) {
	var files []string
	for _, dir := range systemdConfDirs {
		name := dir + "/systemd/" + conf
		if _, err := fs.Stat(fsys, name); err == nil {
			files = append(files, name)
			break
		} else if !errors.Is(err, fs.ErrNotExist) {
			return nil, err
		}
	}
	dropIns := map[string]string{}
	for _, dir := range systemdConfDirs {
		entries, err := fs.ReadDir(fsys, dir+"/systemd/"+conf+".d")
		if err != nil && !errors.Is(err, fs.ErrNotExist) {
			return nil, err
		}
		for _, e := range entries {
			if _, seen := dropIns[e.Name()]; !seen && strings.HasSuffix(e.Name(), ".conf") {
				dropIns[e.Name()] = dir + "/systemd/" + conf + ".d/" + e.Name()
			}
		}
	}
	for _, name := range slices.Sorted(maps.Keys(dropIns)) {
		files = append(files, dropIns[name])
	}
	var settings [][2]string
	for _, name := range files {
		data, err := fs.ReadFile(fsys, name)
		if err != nil {
			return nil, err
		}
		in := ""
		for _, line := range strings.Split(string(data), "\n") {
			line = strings.TrimSpace(line)
			if strings.HasPrefix(line, "[") && strings.HasSuffix(line, "]") {
				in = line
			}
			if key, value, ok := strings.Cut(line, "="); ok && in == section {
				settings = append(settings, [2]string{strings.TrimSpace(key), strings.TrimSpace(value)})
			}
		}
	}
	return settings, nil
}

// windowsLidSleeps reads `powercfg /query SCHEME_CURRENT SUB_BUTTONS LIDACTION`: whether
// closing the lid while plugged in does anything but nothing (sleep, hibernate or shut down).
func windowsLidSleeps(powercfgOutput string) bool {
	values := powercfgValues(powercfgOutput)
	if len(values) < 2 {
		return false
	}
	action, err := strconv.ParseUint(values[len(values)-2], 0, 32)
	return err == nil && action != 0
}

// allClearWait is the first wait before an all-clear that failed for a phone goes to it
// again, doubling after each try, until allClearFor after the first.
const allClearWait, allClearFor = 5 * time.Minute, 24 * time.Hour

// owedAllClear is an all-clear still owed, as pilot-light.json keeps it so a restart
// resumes it: its message's ID and time, when its day of tries ends, and the phones still
// owed it by address (none for all of them).
type owedAllClear struct {
	ID    string    `json:"id"`
	At    int64     `json:"at"`
	Until time.Time `json:"until"`
	To    []string  `json:"to,omitempty"`
}

// oweAllClearLocked notes an all-clear for the alertedAt a check-in's or stop's answer
// carried, once each, owed to the phones the alert went to (all of them when none are
// recorded), and to those of the check-ins with no answer before it, unanswered, as the
// relay may have taken one.
// The phones order a computer's alert and all-clear by at, and a tie goes to the alert:
// it takes at, the stamp of the alert the check-in carried, newer than any the relay
// sent before, or a stamp of its own after an empty check-in or a stop. alertedAt only tells one alert from
// the next. p.mu is held.
func (p *pilot) oweAllClearLocked(st *pilotState, alertedAt, at int64, now time.Time, unanswered *sentCheckIn) {
	if alertedAt == 0 || alertedAt == st.AlertedAt {
		return
	}
	if at == 0 {
		at, _ = p.stampLocked(st, now)
	}
	to := st.AlertTo
	if to != nil && unanswered != nil {
		to = withIDs(to, unanswered.To)
	}
	st.AlertedAt = alertedAt
	if to != nil && len(to) == 0 {
		return // the alert reached no phone
	}
	st.AllClear = &owedAllClear{ID: push.NewID(), At: at, Until: now.Add(allClearFor), To: to}
	p.upNext, p.upWait = time.Time{}, allClearWait
}

// settleAllClearLocked notes that the all-clear id is owed no more. p.mu is held.
func (p *pilot) settleAllClearLocked(id string) {
	if p.st.AllClear == nil || p.st.AllClear.ID != id {
		return // a newer one replaced it
	}
	if err := p.saveLocked(func(st *pilotState) { st.AllClear = nil }); err != nil {
		log.Printf("Pilot Light: %v", err)
	}
}

// allClear sends the all-clear owed to the owner's phones through the relay's send, under
// the purchase. A phone stays owed it for a day, until the relay answers for that phone
// that it went, that the phone is gone, or that the push service failed it for good: one
// the answer didn't reach, the relay refused, or the push service failed in a way that may
// pass gets it again 5 minutes on and doubling, or once the relay's Retry-After ends if
// that's later, and one not reachable yet, as at a start before the config is read, once
// it is. It skips notify's limiter: it follows a Offline Alert, one a check-in at most. It
// goes with the Offline Alert turned off too, which leaves the alert sent standing
// otherwise.
func (d *daemon) allClear(ctx context.Context) {
	p := d.pilot
	// The wall clock, as owed.Until and the relay's Retry-After are, so a sleep counts toward
	// the wait for the next try. A change of the clock moves that try with it: one set back
	// delays it as much, though never past the all-clear's day, which owed.Until keeps on
	// the same clock.
	now := p.now().Round(0)
	p.mu.Lock()
	owed, key, proof, next := p.st.AllClear, p.st.AlertKey, p.st.Proof, p.upNext
	if owed != nil && (proof == "" || !now.Before(owed.Until)) {
		p.settleAllClearLocked(owed.ID)
		owed = nil
	}
	p.mu.Unlock()
	if owed == nil || now.Before(next) {
		return
	}
	msg := push.UpMessage{V: 1, Kind: "up", Computer: computerName(), Key: key, ID: owed.ID, At: owed.At}
	var outs []push.Outgoing
	devices, _ := d.ownerDevices()
	to := owed.To
	if to == nil {
		// Owed to all of them: each one reached now, so one it can't seal for stays owed.
		for _, reg := range devices {
			to = append(to, reg.To.ID())
		}
	}
	for _, reg := range sealable(devices) {
		if !slices.Contains(to, reg.To.ID()) {
			continue
		}
		sealed, err := push.Seal(reg.key, msg)
		if err != nil {
			log.Printf("Pilot Light: sealing the all-clear for a device: %v", err)
			continue
		}
		outs = append(outs, push.Outgoing{To: *reg.To, Grant: reg.Grant, Sealed: sealed, Collapse: key})
	}
	if len(outs) == 0 {
		return // no phone owed it is reachable yet: tried again next tick, within its day
	}
	var again []string
	results, err := p.relay.Send(ctx, proof, p.connectorID(), outs)
	for i, out := range outs {
		// A not_allowed clears that registration (Refused below), so the retry takes the
		// address's next registration, or waits within its day for one.
		if i >= len(results) || results[i].Status == push.StatusFailed && results[i].Passing || results[i].Status == push.StatusNotAllowed {
			again = append(again, out.To.ID())
		}
	}
	if err != nil {
		log.Printf("Pilot Light: sending the all-clear: %v", err)
	}
	if err := p.reg.Refused(outs, results); err != nil {
		log.Printf("Pilot Light: forgetting the addresses of phones that no longer take the all-clear: %v", err)
	}
	// The phones owed it that weren't reachable stay owed, besides those to try again.
	left := slices.DeleteFunc(slices.Clone(to), func(id string) bool {
		return slices.ContainsFunc(outs, func(out push.Outgoing) bool { return out.To.ID() == id })
	})
	left = append(left, again...)
	p.mu.Lock()
	defer p.mu.Unlock()
	if len(left) == 0 {
		p.settleAllClearLocked(owed.ID)
		return
	}
	if p.st.AllClear == nil || p.st.AllClear.ID != owed.ID {
		return // a newer one replaced it
	}
	if len(again) > 0 {
		// No try goes before the relay's Retry-After ends. The day's last lands inside the
		// day, or as the Retry-After ends if that's later: one that ends past the day leaves
		// no try, and the all-clear ends with its day.
		next = now.Add(p.upWait)
		after := now
		if e := (*push.Error)(nil); errors.As(err, &e) && e.RetryAfter > 0 {
			after = now.Add(e.RetryAfter)
			if next.Before(after) {
				next = after
			}
		}
		last := owed.Until.Add(-allClearWait)
		if last.Before(after) {
			last = after
		}
		if now.Before(last) && next.After(last) {
			next = last
		}
		p.upNext, p.upWait = next, 2*p.upWait
	}
	if err := p.saveLocked(func(st *pilotState) {
		owed := *st.AllClear
		owed.To = left
		st.AllClear = &owed
	}); err != nil {
		log.Printf("Pilot Light: %v", err)
	}
}
