package main

import (
	"encoding/json"
	"log"
	"maps"
	"path/filepath"
	"slices"
	"sync"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
)

// The counts behind the owner's Pilot Light card: for each app and day, the
// notifications no server delivered, since Pilot Light's servers deliver only while the
// owner subscribes, those the relay didn't deliver past its push.LinePhones, the claims
// that waited for this computer, and the times a person's phone had no copy, or an old
// one, while it couldn't reach it.
// They stay on this computer in <state>/pilot-counts.json, for as long as they're shown.
const (
	countsShown = 7 // days, today included
	countsSave  = time.Minute
	// maxWait is the longest claim wait counted: an invite lasts a week, plus its grace.
	maxWait = 8 * 24 * time.Hour
	// minWait is the shortest: a claim that waited less didn't wait for this computer.
	minWait = time.Minute
	// maxMisses is the most misses one device counts in a day, so a phone can't inflate
	// them by registering again and again.
	maxMisses = 100
)

// claimWait is one claim that waited for this computer: whose, how long, and when it
// landed.
type claimWait struct {
	Name    string    `json:"name,omitempty"`
	Seconds int64     `json:"seconds"`
	At      time.Time `json:"at,omitzero"`
}

type dayCounts struct {
	Refused    int         `json:"refused,omitempty"`
	PhoneLimit int         `json:"phoneLimit,omitempty"`
	Waits      []claimWait `json:"waits,omitempty"`
	Missing    int         `json:"missing,omitempty"`
	Old        int         `json:"old,omitempty"`
	CopiesOff  int         `json:"copiesOff,omitempty"`
	// Devices is the misses each device counted that day, by its tailnet ID.
	Devices map[string]int `json:"devices,omitempty"`
}

// appCounts is one app's counts over the last countsShown days, as pilotView shows them.
// Missing and Old are for people whose copies the app keeps, CopiesOff for those it
// doesn't, which `--keep-warm everyone` changes for free.
type appCounts struct {
	Slug    string `json:"slug"`
	Refused int    `json:"refused"`
	// PhoneLimit is the notifications the relay didn't deliver: phones past the push.LinePhones
	// a computer may send notifications to in 30 days.
	PhoneLimit int         `json:"phoneLimit"`
	Waits      []claimWait `json:"waits"`
	Missing    int         `json:"missing"`
	Old        int         `json:"old"`
	CopiesOff  int         `json:"copiesOff"`
	// TooLarge is an app the mailbox leaves out, its bodies past maxBoxApp or its objects
	// past maxBoxObjects (see fit).
	TooLarge bool `json:"tooLarge,omitempty"`
}

// pilotCounts is the counts, saved within countsSave of a change, at each midnight while
// any are kept, and at shutdown (close), after which nothing saves or waits to.
type pilotCounts struct {
	path string
	now  func() time.Time

	mu    sync.Mutex
	days  map[string]map[string]*dayCounts // slug -> day (2006-01-02, this computer's calendar) -> counts
	saved time.Time
	save  *time.Timer
	// closed is set at shutdown: a save already on its way (a timer that fired before
	// close stopped it) finds it and writes nothing.
	closed bool
}

func openCounts(stateDir string, now func() time.Time) *pilotCounts {
	c := &pilotCounts{path: filepath.Join(stateDir, "pilot-counts.json"), now: now, days: map[string]map[string]*dayCounts{}}
	// Counts that can't be read start over: they only inform.
	if data, err := jsonfile.ReadFile(c.path); err == nil && json.Unmarshal(data, &c.days) != nil || c.days == nil {
		c.days = map[string]map[string]*dayCounts{} // a file holding null too
	}
	for _, days := range c.days {
		maps.DeleteFunc(days, func(_ string, d *dayCounts) bool { return d == nil }) // a day holding null
	}
	if len(c.days) > 0 {
		c.flush() // without the days no longer shown
	}
	return c
}

func (c *pilotCounts) add(slug string, change func(*dayCounts)) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed {
		return
	}
	day := c.now().Format(time.DateOnly)
	if c.days[slug] == nil {
		c.days[slug] = map[string]*dayCounts{}
	}
	if c.days[slug][day] == nil {
		c.days[slug][day] = &dayCounts{}
	}
	change(c.days[slug][day])
	if c.save != nil {
		c.save.Stop() // the midnight save, or this same one
	}
	c.save = time.AfterFunc(max(0, countsSave-time.Since(c.saved)), c.flush)
}

// refused counts a notification no server delivered, since Pilot Light's servers deliver
// only while the owner subscribes.
func (c *pilotCounts) refused(slug string) { c.add(slug, func(d *dayCounts) { d.Refused++ }) }

// phoneLimit counts n notifications the relay didn't deliver past its push.LinePhones.
func (c *pilotCounts) phoneLimit(slug string, n int) {
	if n > 0 {
		c.add(slug, func(d *dayCounts) { d.PhoneLimit += n })
	}
}

// waited counts a fresh claim that waited, from minWait up, for at most maxWait.
func (c *pilotCounts) waited(slug, name string, waited time.Duration) {
	if waited < minWait {
		return
	}
	at := c.now().UTC().Truncate(time.Second)
	c.add(slug, func(d *dayCounts) {
		d.Waits = append(d.Waits, claimWait{Name: name, Seconds: int64(min(waited, maxWait) / time.Second), At: at})
	})
}

// missed counts the openings a device found no copy (none) or an old one, up to
// maxMisses a day: as missing and old when the app keeps copies for that person, else as
// copiesOff.
func (c *pilotCounts) missed(slug, device string, none, old int, kept bool) {
	none, old = max(none, 0), max(old, 0)
	if none+old == 0 {
		return
	}
	c.add(slug, func(d *dayCounts) {
		if d.Devices == nil {
			d.Devices = map[string]int{}
		}
		left := maxMisses - d.Devices[device]
		none = min(none, left)
		old = min(old, left-none)
		d.Devices[device] += none + old
		if kept {
			d.Missing, d.Old = d.Missing+none, d.Old+old
		} else {
			d.CopiesOff += none + old
		}
	})
}

// flush saves the counts, the ones no longer shown left out. While any are kept it saves
// again at the next midnight, so a day leaves the file as it stops being shown, with
// nothing new counted.
func (c *pilotCounts) flush() {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed {
		return
	}
	c.saveLocked()
	if len(c.days) > 0 {
		now := c.now()
		y, m, d := now.Date()
		c.save = time.AfterFunc(time.Date(y, m, d+1, 0, 0, 0, 0, now.Location()).Sub(now), c.flush)
	}
}

// close is the last save, at shutdown. Nothing counted after it is kept, and no save
// follows it, whether from a timer that has already fired or from one to come.
func (c *pilotCounts) close() {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed {
		return
	}
	c.closed = true
	c.saveLocked()
}

// saveLocked writes the counts, the ones no longer shown left out, and stops the save
// that was waiting. It holds mu.
func (c *pilotCounts) saveLocked() {
	if c.save != nil {
		c.save.Stop()
		c.save = nil
	}
	oldest := c.now().AddDate(0, 0, 1-countsShown).Format(time.DateOnly)
	for slug, days := range c.days {
		maps.DeleteFunc(days, func(day string, _ *dayCounts) bool { return day < oldest })
		if len(days) == 0 {
			delete(c.days, slug)
		}
	}
	if err := jsonfile.Save(c.path, c.days); err != nil {
		log.Printf("Pilot Light: saving the counts: %v", err)
	}
	c.saved = time.Now()
}

// view is the counts of each app over the last countsShown days, in the order given.
func (c *pilotCounts) view(slugs []string) []appCounts {
	out := []appCounts{}
	c.mu.Lock()
	defer c.mu.Unlock()
	today := c.now()
	from := today.AddDate(0, 0, 1-countsShown).Format(time.DateOnly)
	for _, slug := range slugs {
		a := appCounts{Slug: slug, Waits: []claimWait{}}
		for _, day := range slices.Sorted(maps.Keys(c.days[slug])) {
			if day < from {
				continue
			}
			d := c.days[slug][day]
			a.Refused, a.PhoneLimit, a.Missing, a.Old, a.CopiesOff = a.Refused+d.Refused, a.PhoneLimit+d.PhoneLimit, a.Missing+d.Missing, a.Old+d.Old, a.CopiesOff+d.CopiesOff
			a.Waits = append(a.Waits, d.Waits...)
		}
		out = append(out, a)
	}
	return out
}
