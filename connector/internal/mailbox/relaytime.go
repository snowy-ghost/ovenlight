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
// An invite's starter hold isn't set by it (see reserveStarter), but a round's for a slot a
// lost ledger dropped may be: a review invite's cap moves by the clock's error, which the
// relay refuses past an hour ahead, and past 46 hours behind ends before claimGrace does.
func StandIn(now time.Time) RelayTime { return RelayTime{now} }

// Wire is t as it goes out, to the relay, the phones or the command line: the relay reads
// it in its own clock, and the phones go by the relay's, or by the later of it and the
// computer's for a revocation's made (see boxRound.put).
func Wire(t RelayTime) time.Time { return t.t }

// WireOnComputer is t as it went out (see Wire) on the computer's clock at now, relayNow
// being the relay's time then, as a span is as long on either clock: for a wait on a
// deadline the relay keeps (quiet hours' end, see pilot.alarmLocked) or to show one (the
// status line's day end).
func WireOnComputer(now time.Time, relayNow RelayTime, t time.Time) time.Time {
	return now.Add(t.Sub(relayNow.t))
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
