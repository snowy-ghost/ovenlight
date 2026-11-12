package mailbox

import "time"

// RelayTime is a time on the relay's clock: a deadline the relay states, a pace in its
// day, or its time now as its last answer put it. Its own type keeps it from meeting the
// computer's clock but through the conversions below, each sound for the reason it gives.
// It's saved as a time.Time is.
type RelayTime struct{ t time.Time }

// RelayDate is a time an answer of the relay's states, its Date header or a purchase's
// until: where the relay's clock enters.
func RelayDate(date time.Time) RelayTime { return RelayTime{date} }

// TailscaleTime is a time Tailscale's servers stated, an invite key's expiry, taken as the
// relay's: both are servers' clocks, seconds apart against a starter's hold of days, and
// the computer's clock is the only one here that can be badly wrong.
func TailscaleTime(t time.Time) RelayTime { return RelayTime{t} }

// StandIn is the computer's clock at now standing in for the relay's before the relay's
// first answer since the start dates it, which replaces it (see knowsLocked: there's no
// word of the day's writes until then), and the clock a lying relay's time is held near.
func StandIn(now time.Time) RelayTime { return RelayTime{now} }

// Wire is t as it goes out, to the relay or to the phones: the relay reads it in its own
// clock, and the phones go by the relay's, or by the later of it and the computer's for a
// revocation's made (see boxRound.put).
func Wire(t RelayTime) time.Time { return t.t }

// OnComputer is t as the computer's clock shows it at now, relayNow being the relay's time
// then: a span between two relay times is as long on either clock. For what a person
// reads, a status line's time of day.
func OnComputer(now time.Time, relayNow, t RelayTime) time.Time {
	return now.Add(t.Sub(relayNow))
}

// WireOnComputer is OnComputer for t as it went out (see Wire), worked out from the relay's
// time of day by the calendar, as quiet hours' end is: it's still on the relay's clock.
func WireOnComputer(now time.Time, relayNow RelayTime, t time.Time) time.Time {
	return OnComputer(now, relayNow, RelayTime{t})
}

func (t RelayTime) Before(u RelayTime) bool            { return t.t.Before(u.t) }
func (t RelayTime) After(u RelayTime) bool             { return t.t.After(u.t) }
func (t RelayTime) Equal(u RelayTime) bool             { return t.t.Equal(u.t) }
func (t RelayTime) Add(d time.Duration) RelayTime      { return RelayTime{t.t.Add(d)} }
func (t RelayTime) Sub(u RelayTime) time.Duration      { return t.t.Sub(u.t) }
func (t RelayTime) IsZero() bool                       { return t.t.IsZero() }
func (t RelayTime) String() string                     { return t.t.String() }
func (t RelayTime) MarshalJSON() ([]byte, error)       { return t.t.MarshalJSON() }
func (t *RelayTime) UnmarshalJSON(data []byte) error   { return t.t.UnmarshalJSON(data) }
func (t RelayTime) UTC() RelayTime                     { return RelayTime{t.t.UTC()} }
func (t RelayTime) Truncate(d time.Duration) RelayTime { return RelayTime{t.t.Truncate(d)} }

// Day is t's UTC day, as days since 1970: the relay's day, which its answers count writes
// for.
func (t RelayTime) Day() int64 { return t.t.Unix() / 86_400 }
