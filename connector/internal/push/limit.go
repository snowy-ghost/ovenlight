package push

import (
	"slices"
	"sync"
	"time"
)

// Limiter caps how often an app notifies: PerPerson messages to one person and PerApp in
// all, in any Window.
type Limiter struct {
	PerPerson, PerApp int
	Window            time.Duration

	mu   sync.Mutex
	sent map[string][]time.Time // "app" and "app\x00person" -> when, oldest first
}

// NewLimiter is the connector's: 60 messages an hour to one person, 600 an hour in all.
func NewLimiter() *Limiter { return &Limiter{PerPerson: 60, PerApp: 600, Window: time.Hour} }

// Allow counts one message to each person, if none of them, and the app as a whole,
// would pass a limit. Otherwise it counts nothing and says how long until it would.
func (l *Limiter) Allow(app string, people []string, now time.Time) (ok bool, wait time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.sent == nil {
		l.sent = map[string][]time.Time{}
	}
	since := now.Add(-l.Window)
	keep := func(key string) []time.Time {
		ts := l.sent[key]
		i, _ := slices.BinarySearchFunc(ts, since, func(t, s time.Time) int { return t.Compare(s) })
		ts = ts[i:]
		if len(ts) == 0 {
			delete(l.sent, key)
		} else {
			l.sent[key] = ts
		}
		return ts
	}
	full := func(ts []time.Time, room, n int) {
		if len(ts)+n > room {
			// The oldest that must age out for n more to fit.
			i := min(len(ts)+n-room, len(ts)) - 1
			if i >= 0 {
				wait = max(wait, ts[i].Add(l.Window).Sub(now))
			} else {
				wait = max(wait, l.Window)
			}
		}
	}
	full(keep(app), l.PerApp, len(people))
	for _, p := range people {
		full(keep(app+"\x00"+p), l.PerPerson, 1)
	}
	if wait > 0 {
		return false, wait
	}
	l.sent[app] = append(l.sent[app], slices.Repeat([]time.Time{now}, len(people))...)
	for _, p := range people {
		l.sent[app+"\x00"+p] = append(l.sent[app+"\x00"+p], now)
	}
	return true, 0
}

// Forget drops what the app sent, so a republished app starts afresh.
func (l *Limiter) Forget(app string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	for key := range l.sent {
		if key == app || len(key) > len(app) && key[:len(app)+1] == app+"\x00" {
			delete(l.sent, key)
		}
	}
}
