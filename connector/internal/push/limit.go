package push

import (
	"slices"
	"sync"
	"time"
)

// Limiter caps how often an app notifies: PerPerson messages to one person and PerApp in
// all, in any Window, and PerAppDay phones in any Day, a phone being how Pilot Light's
// relay counts a message.
type Limiter struct {
	PerPerson, PerApp int
	Window            time.Duration
	PerAppDay         int

	mu   sync.Mutex
	sent map[string][]time.Time // "app", "app\x00person" and the day's phones "\x01app" -> when, oldest first
}

// Day is PerAppDay's window.
const Day = 24 * time.Hour

// NewLimiter is the connector's: 60 messages an hour to one person, 600 an hour in all, and
// 1,000 phones a day, half the 2,000 the relay allows a purchase.
func NewLimiter() *Limiter {
	return &Limiter{PerPerson: 60, PerApp: 600, Window: time.Hour, PerAppDay: 1000}
}

// Allow counts one message to each person and phones to the app's day, if none of them,
// the app as a whole, or its day would pass a limit. Otherwise it counts nothing, says how
// long until it would, and whether the day's limit is one that refused. A message that
// doesn't fit whole is refused whole.
func (l *Limiter) Allow(app string, people []string, phones int, now time.Time) (ok bool, wait time.Duration, day bool) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.sent == nil {
		l.sent = map[string][]time.Time{}
	}
	keep := func(key string, window time.Duration) []time.Time {
		ts := l.sent[key]
		i, _ := slices.BinarySearchFunc(ts, now.Add(-window), func(t, s time.Time) int { return t.Compare(s) })
		ts = ts[i:]
		if len(ts) == 0 {
			delete(l.sent, key)
		} else {
			l.sent[key] = ts
		}
		return ts
	}
	full := func(ts []time.Time, window time.Duration, room, n int) bool {
		if len(ts)+n > room {
			// The oldest that must age out for n more to fit.
			i := min(len(ts)+n-room, len(ts)) - 1
			if i >= 0 {
				wait = max(wait, ts[i].Add(window).Sub(now))
			} else {
				wait = max(wait, window)
			}
		}
		return len(ts)+n > room
	}
	full(keep(app, l.Window), l.Window, l.PerApp, len(people))
	for _, p := range people {
		full(keep(app+"\x00"+p, l.Window), l.Window, l.PerPerson, 1)
	}
	if day = full(keep("\x01"+app, Day), Day, l.PerAppDay, phones); wait > 0 {
		return false, wait, day
	}
	l.sent[app] = append(l.sent[app], slices.Repeat([]time.Time{now}, len(people))...)
	for _, p := range people {
		l.sent[app+"\x00"+p] = append(l.sent[app+"\x00"+p], now)
	}
	l.sent["\x01"+app] = append(l.sent["\x01"+app], slices.Repeat([]time.Time{now}, phones)...)
	return true, 0, false
}

// Return gives back up to phones counted to app's day at at, which the relay never counted.
func (l *Limiter) Return(app string, phones int, at time.Time) {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.sent["\x01"+app] = slices.DeleteFunc(l.sent["\x01"+app], func(t time.Time) bool {
		back := phones > 0 && t.Equal(at)
		if back {
			phones--
		}
		return back
	})
}
