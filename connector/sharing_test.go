package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"image/png"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"reflect"
	"regexp"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
)

// nothingUnpublished is a config with no unpublish on record.
func nothingUnpublished(string, time.Time) bool { return false }

// The tags of the app most tests share, "coach".
var (
	appTag   = policy.AppTag("coach")
	guestTag = policy.GuestTag("coach")
)

// The shareable apps the claim tests' invites are for.
var shareableApps = []string{"coach", "notes", "echo"}

var (
	t0      = time.Date(2026, 9, 28, 12, 0, 0, 0, time.UTC)
	samDev  = Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: "nSam", DeviceName: "sam-iphone"}
	kimDev  = Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: "nKim", DeviceName: "kim-iphone"}
	ownerID = Identity{Login: "alex@example.com", Name: "Alex", DeviceID: "nMBP"}
)

func sentInvite(id, to, app, key string) Invite {
	return Invite{ID: id, To: to, Person: "p-" + strings.ToLower(to), App: app, State: inviteSent, Created: t0, Expires: t0.Add(inviteTTL), KeyID: "k" + id, KeyHash: hashKey(key)}
}

func match(t *testing.T, st *sharingState, ref, app string) []int {
	t.Helper()
	idx, _, err := st.matchGuests(ref, app, false)
	if err != nil {
		t.Fatal(err)
	}
	return idx
}

func TestDecideRoleWithGuests(t *testing.T) {
	owner := "alex@example.com"
	sam := &Guest{DeviceID: "nSam", Person: "nSam", Name: "Sam", App: "coach"}
	removedAt := t0
	removed := &Guest{DeviceID: "nSam", Person: "nSam", Name: "Sam", App: "coach", RemovedAt: &removedAt}
	cases := []struct {
		name   string
		caller Identity
		guest  *Guest
		want   Role
	}{
		{"owner's untagged device", ownerID, nil, RoleOwner},
		{"claimed guest", samDev, sam, RoleGuest},
		{"guest device with no claim", samDev, nil, RoleUnclaimed},
		{"removed guest", samDev, removed, RoleUnclaimed},
		{"claim of another device", kimDev, sam, RoleUnclaimed},
		{"tagged, not a guest", Identity{Tagged: true, Tags: []string{appTag}, DeviceID: "nApp"}, nil, RoleDenied},
		{"guest tag but no device ID", Identity{Tagged: true, Tags: []string{guestTag}}, sam, RoleUnclaimed},
		{"guest of another app", Identity{Tagged: true, Tags: []string{policy.GuestTag("notes")}, DeviceID: "nSam"}, sam, RoleDenied},
		{"another user", Identity{Login: "sam@example.com", DeviceID: "nX"}, nil, RoleDenied},
		{"owner login on a tagged device", Identity{Login: owner, Tagged: true, Tags: []string{"tag:server"}}, nil, RoleDenied},
	}
	for _, c := range cases {
		if got := decideRole(c.caller, owner, c.guest, "coach"); got != c.want {
			t.Errorf("%s: got %q, want %q", c.name, got, c.want)
		}
	}
	if decideRole(ownerID, "", nil, "coach") != RoleDenied {
		t.Error("no owner configured must deny untagged callers")
	}
}

func TestGuestHeaders(t *testing.T) {
	h := http.Header{}
	h.Set("Ovenlight-Role", "owner")
	h.Set("Tailscale-User-Login", "alex@example.com")
	h.Set("Ovenlight-User-Id", "alex@example.com")
	g := &Guest{DeviceID: "nSam", Person: "nSam", Name: "Sam Q", App: "coach"}
	applyIdentity(h, caller{Identity: samDev, Role: RoleGuest, Guest: g})
	want := http.Header{"Ovenlight-Role": {"guest"}, "Ovenlight-User": {"Sam Q"}, "Ovenlight-User-Id": {"guest:nSam"}}
	if !reflect.DeepEqual(h, want) {
		t.Fatalf("headers = %v, want %v", h, want)
	}
	// Anyone else gets no identity at all, only the forged headers removed.
	h = http.Header{"Ovenlight-Role": {"owner"}}
	applyIdentity(h, caller{Identity: samDev, Role: RoleUnclaimed})
	if len(h) != 0 {
		t.Errorf("unclaimed caller got headers %v", h)
	}
}

func TestClaimInvite(t *testing.T) {
	st := sharingState{Invites: []Invite{sentInvite("i1", "Sam", "coach", "key-sam"), sentInvite("i2", "Kim", "coach", "key-kim")}}

	if _, _, _, err := st.claimInvite(hashKey("wrong"), "coach", shareableApps, samDev, t0, "", ""); !errors.Is(err, errNotInvited) {
		t.Errorf("wrong key: %v", err)
	}
	if _, _, _, err := st.claimInvite(hashKey("key-sam"), "notes", shareableApps, samDev, t0, "", ""); !errors.Is(err, errNotInvited) {
		t.Errorf("key for another app: %v", err)
	}
	if _, _, _, err := st.claimInvite(hashKey("key-sam"), "coach", shareableApps, ownerID, t0, "", ""); !errors.Is(err, errNotInvited) {
		t.Errorf("untagged caller: %v", err)
	}

	inv, g, fresh, err := st.claimInvite(hashKey("key-sam"), "coach", shareableApps, samDev, t0, "", "")
	if err != nil || !fresh || g.Name != "Sam" || g.DeviceID != "nSam" || inv.State != inviteClaimed || inv.ClaimedBy != "nSam" {
		t.Fatalf("claim: %+v %+v %v %v", inv, g, fresh, err)
	}
	// Same device again: fine, not fresh. Another device with the same key: refused.
	if _, _, fresh, err := st.claimInvite(hashKey("key-sam"), "coach", shareableApps, samDev, t0, "", ""); err != nil || fresh {
		t.Errorf("repeat claim: fresh=%v err=%v", fresh, err)
	}
	if _, _, _, err := st.claimInvite(hashKey("key-sam"), "coach", shareableApps, kimDev, t0, "", ""); !errors.Is(err, errInviteUsed) {
		t.Errorf("stolen key: %v", err)
	}
	if len(st.Guests) != 1 {
		t.Fatalf("guests = %v", st.Guests)
	}

	// Removed, then presenting the spent key again doesn't bring the guest back.
	st.removeGuests(match(t, &st, "Sam", ""), "test", t0)
	if _, _, _, err := st.claimInvite(hashKey("key-sam"), "coach", shareableApps, samDev, t0, "", ""); !errors.Is(err, errNotInvited) {
		t.Errorf("claim after removal: %v", err)
	}

	// Past expiry plus grace: refused. Canceled: refused.
	if _, _, _, err := st.claimInvite(hashKey("key-kim"), "coach", shareableApps, kimDev, t0.Add(inviteTTL+claimGrace+time.Minute), "", ""); !errors.Is(err, errNotInvited) {
		t.Errorf("expired: %v", err)
	}
	st.Invites[1].State = inviteCanceled
	if _, _, _, err := st.claimInvite(hashKey("key-kim"), "coach", shareableApps, kimDev, t0, "", ""); !errors.Is(err, errNotInvited) {
		t.Errorf("canceled: %v", err)
	}
	st.Invites[1].State = inviteSent
	if _, _, fresh, err := st.claimInvite(hashKey("key-kim"), "coach", shareableApps, kimDev, t0.Add(inviteTTL+time.Minute), "", ""); err != nil || !fresh {
		t.Errorf("claim within the grace period: %v", err)
	}
	// Kim's device holds coach now. An invite for Sam, who has a device, presented from it,
	// is refused and stays usable; one for Kim again (any case) is taken.
	st.Invites = append(st.Invites, sentInvite("i3", "Sam", "coach", "key-lee"), sentInvite("i4", "KIM", "coach", "key-kim2"))
	if _, _, _, err := st.claimInvite(hashKey("key-lee"), "coach", shareableApps, kimDev, t0, "", ""); !errors.Is(err, errOtherPerson) {
		t.Errorf("another person's invite from a guest device: %v", err)
	}
	if st.Invites[2].State != inviteSent || st.Invites[2].ClaimedBy != "" {
		t.Errorf("the refused invite was used up: %+v", st.Invites[2])
	}
	// Kim's invite again, from the device that already holds coach: fine, and the invite
	// stays for another device of Kim's.
	if _, g, fresh, err := st.claimInvite(hashKey("key-kim2"), "coach", shareableApps, kimDev, t0, "", ""); err != nil || fresh || g.Name != "Kim" || len(st.Guests) != 2 {
		t.Errorf("second invite for the same person: %+v %v %v, guests %d", g, fresh, err, len(st.Guests))
	}
	if st.Invites[3].State != inviteSent {
		t.Errorf("the invite for another device was used up: %+v", st.Invites[3])
	}
	// Kim's device reaches every app Kim has an open invite to, to claim it there.
	st.Invites = append(st.Invites, sentInvite("i5", "Kim", "notes", "key-kim3"))
	if got := st.guestTags("nKim"); !reflect.DeepEqual(got, []string{guestTag, policy.GuestTag("notes")}) {
		t.Errorf("Kim's device is tagged %v", got)
	}
	// Taken off coach, it doesn't: Kim's open coach invite is for another device.
	st.Guests = append(st.Guests, Guest{DeviceID: "nKim", Person: "p-kim", Name: "Kim", App: "notes"})
	st.removeGuests(match(t, &st, "nKim", "coach"), "owner", t0)
	if got := st.guestTags("nKim"); !reflect.DeepEqual(got, []string{policy.GuestTag("notes")}) {
		t.Errorf("after removal from coach Kim's device is tagged %v", got)
	}
	if _, _, _, err := st.claimInvite(hashKey("key-kim2"), "coach", shareableApps, kimDev, t0, "", ""); !errors.Is(err, errNotInvited) {
		t.Errorf("a removed device claimed coach again: %v", err)
	}
	if hashKey("key-kim") == "key-kim" || len(hashKey("x")) != 64 {
		t.Error("hashKey must be a SHA-256 hex digest")
	}
}

// A review invite admits up to reviewInviteDevices devices, each counted once, and a
// device taken off the app keeps its place: removing it frees none for another.
func TestClaimReviewInvite(t *testing.T) {
	review := sentInvite("r1", "App Review", "coach", "key-review")
	review.Review, review.Reusable = true, true
	st := sharingState{Invites: []Invite{review}}
	dev := func(i int) Identity {
		return Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: fmt.Sprint("n", i), DeviceName: fmt.Sprint("review-", i)}
	}
	for i := range reviewInviteDevices - 1 {
		if _, _, fresh, err := st.claimInvite(hashKey("key-review"), "coach", shareableApps, dev(i), t0, "", ""); err != nil || !fresh {
			t.Fatalf("claim %d: %v %v", i, fresh, err)
		}
		if _, _, fresh, err := st.claimInvite(hashKey("key-review"), "coach", shareableApps, dev(i), t0, "", ""); err != nil || fresh {
			t.Fatalf("claim %d again: %v %v", i, fresh, err)
		}
	}
	if st.Invites[0].State != inviteSent || st.Invites[0].ClaimedBy != "" || len(st.spentKeys()) != 0 {
		t.Fatalf("one place left, the invite is %+v", st.Invites[0])
	}
	// The first device is taken off coach: it can't claim again, and its place stays taken.
	st.removeGuests(match(t, &st, "n0", "coach"), "owner", t0)
	if _, _, _, err := st.claimInvite(hashKey("key-review"), "coach", shareableApps, dev(0), t0, "", ""); !errors.Is(err, errNotInvited) {
		t.Errorf("a removed device claimed again: %v", err)
	}
	last := reviewInviteDevices - 1
	inv, _, fresh, err := st.claimInvite(hashKey("key-review"), "coach", shareableApps, dev(last), t0, "", "")
	if err != nil || !fresh || inv.State != inviteClaimed || inv.ClaimedBy != dev(last).DeviceID || len(st.spentKeys()) != 1 {
		t.Fatalf("last claim: %+v %v %v", inv, fresh, err)
	}
	if _, _, _, err := st.claimInvite(hashKey("key-review"), "coach", shareableApps, dev(last+1), t0, "", ""); !errors.Is(err, errInviteUsed) {
		t.Errorf("one device too many: %v", err)
	}
	if _, g, fresh, err := st.claimInvite(hashKey("key-review"), "coach", shareableApps, dev(1), t0, "", ""); err != nil || fresh || g.DeviceID != "n1" {
		t.Errorf("a device that claimed, once the invite is used up: %+v %v %v", g, fresh, err)
	}
}

// A reviewer's device that opens the newer review link moves to that invite, so revoking
// the older one by its ID removes only the devices still on it. Opening the older link
// again doesn't move it back.
func TestRevokeOldReviewInviteKeepsDeviceOnNewOne(t *testing.T) {
	older, newer := sentInvite("r1", "App Review", "coach", "key-r1"), sentInvite("r2", "App Review", "coach", "key-r2")
	newer.Created = t0.Add(time.Hour)
	for _, inv := range []*Invite{&older, &newer} {
		inv.Review, inv.Reusable = true, true
	}
	st := sharingState{Invites: []Invite{older}}
	dev := func(i int) Identity {
		return Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: fmt.Sprint("n", i), DeviceName: fmt.Sprint("review-", i)}
	}
	for i := range 2 {
		if _, _, fresh, err := st.claimInvite(hashKey("key-r1"), "coach", shareableApps, dev(i), t0, "", ""); err != nil || !fresh {
			t.Fatalf("claim %d of the older invite: %v %v", i, fresh, err)
		}
	}
	st.Invites = append(st.Invites, newer)
	if _, g, fresh, err := st.claimInvite(hashKey("key-r2"), "coach", shareableApps, dev(0), t0.Add(time.Hour), "", ""); err != nil || !fresh || g.InviteID != "r2" || len(st.Guests) != 2 {
		t.Fatalf("the newer invite from a device on the older one: %+v %v %v, guests %d", g, fresh, err, len(st.Guests))
	}
	if _, g, fresh, err := st.claimInvite(hashKey("key-r1"), "coach", shareableApps, dev(0), t0.Add(time.Hour), "", ""); err != nil || fresh || g.InviteID != "r2" {
		t.Errorf("the older invite again: %+v %v %v", g, fresh, err)
	}
	if idx := match(t, &st, "r1", ""); len(idx) != 1 || st.Guests[idx[0]].DeviceID != "n1" {
		t.Errorf("revoking the older invite takes %v", idx)
	}
	if got := st.claimants("r2"); !slices.Equal(got, []string{"n0"}) {
		t.Errorf("the newer invite's places: %v", got)
	}
	// The moved device keeps its place on the older invite, so that link admits no more
	// devices in all than before, and opening it once it's used up or expired gives the
	// device its record back.
	for i := 2; i < reviewInviteDevices; i++ {
		if _, _, fresh, err := st.claimInvite(hashKey("key-r1"), "coach", shareableApps, dev(i), t0.Add(time.Hour), "", ""); err != nil || !fresh {
			t.Fatalf("claim %d of the older invite after the move: %v %v", i, fresh, err)
		}
	}
	if _, _, _, err := st.claimInvite(hashKey("key-r1"), "coach", shareableApps, dev(reviewInviteDevices), t0.Add(time.Hour), "", ""); st.Invites[0].State != inviteClaimed || !errors.Is(err, errInviteUsed) {
		t.Errorf("one device too many on the older invite: %s, %v", st.Invites[0].State, err)
	}
	for _, state := range []string{inviteClaimed, inviteExpired} {
		st.Invites[0].State = state
		if _, g, fresh, err := st.claimInvite(hashKey("key-r1"), "coach", shareableApps, dev(0), t0.Add(reviewInviteTTL+claimGrace+time.Hour), "", ""); err != nil || fresh || g.InviteID != "r2" {
			t.Errorf("the older invite, %s, from the moved device: %+v %v %v", state, g, fresh, err)
		}
	}
}

// A device that claimed may claim again after its invite was canceled or expired (a
// retry after a lost answer); no other device may.
func TestClaimAgainAfterTheInviteEnded(t *testing.T) {
	for _, state := range []string{inviteCanceled, inviteExpired} {
		review := sentInvite("r1", "App Review", "coach", "key-review")
		review.Review, review.Reusable = true, true
		st := sharingState{Invites: []Invite{review}}
		if _, _, fresh, err := st.claimInvite(hashKey("key-review"), "coach", shareableApps, samDev, t0, "", ""); err != nil || !fresh {
			t.Fatalf("claim: %v %v", fresh, err)
		}
		st.Invites[0].State = state
		if _, g, fresh, err := st.claimInvite(hashKey("key-review"), "coach", shareableApps, samDev, t0.Add(reviewInviteTTL+claimGrace+time.Hour), "", ""); err != nil || fresh || g.DeviceID != "nSam" {
			t.Errorf("%s: claiming again: %+v %v %v", state, g, fresh, err)
		}
		if _, _, _, err := st.claimInvite(hashKey("key-review"), "coach", shareableApps, kimDev, t0, "", ""); !errors.Is(err, errNotInvited) {
			t.Errorf("%s: another device: %v", state, err)
		}
	}
}

// A phone that holds coach claims an invite to another app through coach's node, which
// its node reaches. An invite for its person admits it as on the app's own node. One for
// someone who has never had a device becomes its person's. Anyone else's stays unused.
func TestClaimThroughAnotherApp(t *testing.T) {
	notesTag, echoTag := policy.GuestTag("notes"), policy.GuestTag("echo")
	samOnCoach := func(invites ...Invite) *sharingState {
		return &sharingState{Guests: []Guest{{DeviceID: "nSam", Person: "p-sam", Name: "Sam", App: "coach", InviteID: "i0"}}, Invites: invites}
	}
	claimed := func(st *sharingState, key string, at time.Time) (*Invite, *Guest, bool, error) {
		return st.claimInvite(hashKey(key), "coach", shareableApps, samDev, at, "", "")
	}

	// Sam's own invite: admitted as Sam, the invite used up, the device given notes' tag.
	st := samOnCoach(sentInvite("i1", "Sam", "notes", "k1"))
	inv, g, fresh, err := claimed(st, "k1", t0)
	if err != nil || !fresh || g.App != "notes" || g.Person != "p-sam" || g.Name != "Sam" || inv.State != inviteClaimed || inv.ClaimedBy != "nSam" {
		t.Fatalf("Sam's invite: %+v %+v %v %v", inv, g, fresh, err)
	}
	if got := st.guestTags("nSam"); !reflect.DeepEqual(got, []string{guestTag, notesTag}) {
		t.Errorf("Sam's device is tagged %v", got)
	}
	if _, _, fresh, err := claimed(st, "k1", t0); err != nil || fresh {
		t.Errorf("claiming again: %v %v", fresh, err)
	}
	if _, _, _, err := st.claimInvite(hashKey("k1"), "coach", shareableApps, kimDev, t0, "", ""); !errors.Is(err, errNotInvited) {
		t.Errorf("a device that holds no app: %v", err)
	}

	// Two invites for "Sam Lee", who has never had a device: each one opened on Sam's
	// phone becomes Sam's, and the guest record carries Sam's name.
	st = samOnCoach(sentInvite("i1", "Sam Lee", "notes", "k1"), sentInvite("i2", "Sam Lee", "echo", "k2"))
	inv, g, fresh, err = claimed(st, "k1", t0)
	if err != nil || !fresh || g.App != "notes" || g.Person != "p-sam" || g.Name != "Sam" || inv.Person != "p-sam" || inv.To != "Sam" || inv.State != inviteClaimed {
		t.Fatalf("settle: %+v %+v %v %v", inv, g, fresh, err)
	}
	if inv := st.Invites[1]; inv.Person != "p-sam lee" || inv.To != "Sam Lee" || inv.State != inviteSent {
		t.Errorf("Sam Lee's other invite moved: %+v", inv)
	}
	if _, _, fresh, err := claimed(st, "k1", t0); err != nil || fresh {
		t.Errorf("claiming the settled invite again: %v %v", fresh, err)
	}
	both := Identity{Tagged: true, Tags: []string{guestTag, notesTag}, DeviceID: "nSam", DeviceName: "sam-iphone"}
	if _, g, fresh, err := st.claimInvite(hashKey("k2"), "notes", shareableApps, both, t0, "", ""); err != nil || !fresh || g.App != "echo" || g.Person != "p-sam" || g.Name != "Sam" {
		t.Fatalf("Sam Lee's second invite: %+v %v %v", g, fresh, err)
	}
	if got := st.people(); !reflect.DeepEqual(got, map[string]string{"p-sam": "Sam"}) {
		t.Errorf("people = %v", got)
	}
	if got := st.guestTags("nSam"); !reflect.DeepEqual(got, []string{guestTag, echoTag, notesTag}) {
		t.Errorf("Sam's device is tagged %v", got)
	}

	// Kim has a device elsewhere, even one removed: Kim's invite stays Kim's.
	st = samOnCoach(sentInvite("i1", "Kim", "notes", "k1"))
	st.Guests = append(st.Guests, Guest{DeviceID: "nKim", Person: "p-kim", Name: "Kim", App: "coach"})
	for range 2 {
		if _, _, _, err := claimed(st, "k1", t0); !errors.Is(err, errOtherPerson) {
			t.Errorf("Kim's invite: %v", err)
		}
		st.removeGuests(match(t, st, "nKim", ""), "owner", t0)
	}
	if inv := st.Invites[0]; inv.Person != "p-kim" || inv.State != inviteSent {
		t.Errorf("Kim's invite changed: %+v", inv)
	}

	// At the invite's own app the rule is the same. A phone that still holds coach, as
	// after Remove App on the phone, gets coach back and gains nothing, so Sam Lee's invite
	// stays open. One that reaches notes for an open invite of Sam's settles Sam Lee's.
	st = samOnCoach(sentInvite("i1", "Sam Lee", "coach", "k1"))
	if _, g, fresh, err := claimed(st, "k1", t0); err != nil || fresh || g.App != "coach" || g.Person != "p-sam" || !reflect.DeepEqual(st.Invites[0], sentInvite("i1", "Sam Lee", "coach", "k1")) {
		t.Errorf("Sam Lee's coach invite: %+v %v %v, %+v", g, fresh, err, st.Invites[0])
	}
	st = samOnCoach(sentInvite("i3", "Sam", "notes", "k3"), sentInvite("i1", "Sam Lee", "notes", "k1"))
	if inv, g, fresh, err := st.claimInvite(hashKey("k1"), "notes", shareableApps, both, t0, "", ""); err != nil || !fresh || g.Person != "p-sam" || g.Name != "Sam" || inv.Person != "p-sam" || inv.To != "Sam" {
		t.Errorf("Sam Lee's notes invite at notes: %+v %+v %v %v", inv, g, fresh, err)
	}

	// Refused, and nothing moves: expired, canceled, used, for an app that isn't shareable,
	// from a device the owner took off notes, or through an app the device doesn't hold.
	refusals := []struct {
		name string
		want error
		edit func(*sharingState)
		at   time.Time
	}{
		{"expired", errNotInvited, func(*sharingState) {}, t0.Add(inviteTTL + claimGrace + time.Minute)},
		{"canceled", errNotInvited, func(st *sharingState) { st.Invites[0].State = inviteCanceled }, t0},
		{"used", errInviteUsed, func(st *sharingState) { st.Invites[0].State = inviteClaimed }, t0},
		{"not shareable", errNotInvited, func(st *sharingState) { st.Invites[0].App = "games" }, t0},
		{"removed from notes", errNotInvited, func(st *sharingState) {
			st.Guests = append(st.Guests, Guest{DeviceID: "nSam", Person: "p-sam", Name: "Sam", App: "notes", RemovedAt: &t0})
		}, t0},
		{"removed from coach", errNotInvited, func(st *sharingState) { st.removeGuests([]int{0}, "owner", t0) }, t0},
	}
	for _, to := range []string{"Sam", "Sam Lee"} {
		for _, c := range refusals {
			st := samOnCoach(sentInvite("i1", to, "notes", "k1"))
			c.edit(st)
			before, guests := st.Invites[0], len(st.Guests)
			if _, _, _, err := claimed(st, "k1", c.at); !errors.Is(err, c.want) || !reflect.DeepEqual(st.Invites[0], before) || len(st.Guests) != guests {
				t.Errorf("%s, for %s: %v, invite %+v", c.name, to, err, st.Invites[0])
			}
		}
	}

	// A review invite through another app takes one of its places and stays open while
	// others remain. One for someone else never moves, even someone who never had a device.
	review := sentInvite("r1", "Sam", "notes", "kr")
	review.Review, review.Reusable = true, true
	st = samOnCoach(review)
	if inv, _, fresh, err := claimed(st, "kr", t0); err != nil || !fresh || inv.State != inviteSent || len(st.claimants("r1")) != 1 {
		t.Errorf("review invite: %+v %v %v", inv, fresh, err)
	}
	newcomer := review
	newcomer.To, newcomer.Person = "App Review", "p-app review"
	st = samOnCoach(newcomer)
	if _, _, _, err := claimed(st, "kr", t0); !errors.Is(err, errOtherPerson) || !reflect.DeepEqual(st.Invites[0], newcomer) || len(st.Guests) != 1 {
		t.Errorf("someone new's review invite: %v, %+v", err, st.Invites[0])
	}
	// With its places taken on notes' own node, the phone's claim through coach is refused.
	st = samOnCoach(review)
	for i := range reviewInviteDevices {
		dev := Identity{Tagged: true, Tags: []string{notesTag}, DeviceID: fmt.Sprint("n", i)}
		if _, _, _, err := st.claimInvite(hashKey("kr"), "notes", shareableApps, dev, t0, "", ""); err != nil {
			t.Fatal(err)
		}
	}
	if _, _, _, err := claimed(st, "kr", t0); !errors.Is(err, errInviteUsed) {
		t.Errorf("a used-up review invite: %v", err)
	}
}

func TestRevokeKeepsDevicesThatHoldAnotherApp(t *testing.T) {
	st := sharingState{Guests: []Guest{
		{DeviceID: "nSam", Person: "nSam", Name: "Sam", App: "coach"},
		{DeviceID: "nSam", Person: "nSam", Name: "Sam", App: "notes"},
		{DeviceID: "nKim", Person: "nKim", Name: "Kim", App: "coach"},
	}}
	st.removeGuests(match(t, &st, "sam", "coach"), "owner", t0)
	changes := st.changesFor([]string{"nSam"}, nil, nothingUnpublished)
	if !reflect.DeepEqual(changes, []deviceChange{{DeviceID: "nSam", Tags: []string{policy.GuestTag("notes")}}}) {
		t.Errorf("Sam still holds notes, so the device must stay with only its tag: %+v", changes)
	}
	if st.Guests[0].Active() || !st.Guests[1].Active() {
		t.Errorf("wrong records removed: %+v", st.Guests)
	}
	st.removeGuests(match(t, &st, "nSam", ""), "owner", t0)
	changes = st.changesFor([]string{"nSam"}, nil, nothingUnpublished)
	if len(changes) != 1 || changes[0].DeviceID != "nSam" || !changes[0].delete() {
		t.Errorf("changes = %+v, want the device deleted", changes)
	}
	if got := match(t, &st, "Sam", ""); len(got) != 0 {
		t.Errorf("removed guests still match: %v", got)
	}
}

func TestReconcile(t *testing.T) {
	removedAt := t0
	st := sharingState{
		Guests: []Guest{
			{DeviceID: "nSam", Name: "Sam", App: "coach"},                        // device still there
			{DeviceID: "nKim", Name: "Kim", App: "coach"},                        // deleted in the admin console
			{DeviceID: "nPat", Name: "Pat", App: "coach", RemovedAt: &removedAt}, // removed, device lingers
		},
		Invites: []Invite{sentInvite("old", "Lee", "coach", "k1"), sentInvite("new", "Max", "coach", "k2")},
	}
	st.Invites[0].Expires = t0.Add(-2 * time.Hour)
	devices := []tsapi.Device{
		{NodeID: "nSam", Tags: []string{guestTag}, Authorized: true},
		{NodeID: "nPat", Tags: []string{guestTag}, Authorized: true},
		{NodeID: "nNew", Name: "max-iphone", Tags: []string{guestTag}, Authorized: false},
		{NodeID: "nMBP", User: "alex@example.com", Authorized: true},
	}
	res := st.reconcile(devices, []string{"coach"}, t0, nothingUnpublished)
	if len(res.Removed) != 0 || !st.Guests[1].Active() {
		t.Errorf("removed on one list = %v, guests %+v", res.Removed, st.Guests)
	}
	if changes := st.changesFor(res.Devices, devices, nothingUnpublished); len(changes) != 1 || changes[0].DeviceID != "nPat" || !changes[0].delete() {
		t.Errorf("device changes = %+v, want nPat deleted", changes)
	}
	if len(res.Expired) != 1 || st.Invites[0].State != inviteExpired || st.Invites[1].State != inviteSent {
		t.Errorf("expired = %v, invites %+v", res.Expired, st.Invites)
	}
	if len(res.Unclaimed) != 1 || res.Unclaimed[0].NodeID != "nNew" {
		t.Errorf("unclaimed = %v", res.Unclaimed)
	}
	if !st.Guests[0].Active() {
		t.Error("a present guest was removed")
	}
	// A later list without the device removes the guest, and running again changes nothing more.
	if again := st.reconcile(devices, []string{"coach"}, t0.Add(relistAfter), nothingUnpublished); len(again.Removed) != 1 || !strings.Contains(again.Removed[0], "Kim") || st.Guests[1].Active() || !st.Guests[1].DeviceGone {
		t.Errorf("second reconcile removed %v, guests %+v", again.Removed, st.Guests)
	}
	if again := st.reconcile(devices, []string{"coach"}, t0.Add(2*relistAfter), nothingUnpublished); again.changed() {
		t.Errorf("third reconcile changed %+v", again)
	}
}

// One device list that lacks a guest's device doesn't remove the guest, which a list that
// is short, or from another moment, would wrongly do: a later list that lacks it does,
// and a device that comes back starts over.
func TestReconcileNeedsTwoListsToRemoveAGuest(t *testing.T) {
	st := sharingState{Guests: []Guest{{DeviceID: "nSam", Name: "Sam", App: "coach"}}}
	without := []tsapi.Device{{NodeID: "nMBP", User: "alex@example.com", Authorized: true}}
	with := append([]tsapi.Device{{NodeID: "nSam", Tags: []string{guestTag}, Authorized: true}}, without...)
	for i, step := range []struct {
		list    []tsapi.Device
		removed bool
	}{{without, false}, {with, false}, {without, false}, {without, true}} {
		res := st.reconcile(step.list, []string{"coach"}, t0.Add(time.Duration(i)*reconcileEvery), nothingUnpublished)
		if got := len(res.Removed) == 1; got != step.removed || st.Guests[0].Active() == step.removed {
			t.Fatalf("list %d: removed %v, guest active %v", i+1, res.Removed, st.Guests[0].Active())
		}
	}
}

// Tagged devices are counted from the tailnet itself: this connector's app nodes, its
// guest devices whether or not they claimed, and every tagged device for the total.
func TestReconcileCountsTaggedDevices(t *testing.T) {
	st := sharingState{Guests: []Guest{{DeviceID: "nSam", Name: "Sam", App: "coach"}}}
	devices := []tsapi.Device{
		{NodeID: "nCoach", Tags: []string{appTag}},
		{NodeID: "nSam", Tags: []string{guestTag}},
		{NodeID: "nStray", Tags: []string{guestTag}},                            // never claimed
		{NodeID: "nOther", Tags: []string{policy.GuestTag("notes")}},            // another connector's guest
		{NodeID: "nServer", Tags: []string{"tag:server"}},                       // not Ovenlight's
		{NodeID: "nMBP", User: "alex@example.com"},                              // a person's own device
		{NodeID: "nOldApp", Tags: []string{policy.AppTag("gone"), "tag:extra"}}, // an app this connector doesn't publish
	}
	got := st.reconcile(devices, []string{"coach"}, t0, nothingUnpublished).Tagged
	if want := (taggedDevices{Apps: 1, Guests: 2, Tailnet: 6}); got != want {
		t.Errorf("tagged = %+v, want %+v", got, want)
	}
}

// An open is noted to the day, for an active guest's own app only, and only moves forward.
func TestNoteOpened(t *testing.T) {
	dir := t.TempDir()
	sh, err := openSharing(dir, stateRoot(t, dir))
	if err != nil {
		t.Fatal(err)
	}
	removed := t0
	sh.st.Guests = []Guest{
		{DeviceID: "nSam", Name: "Sam", App: "coach"},
		{DeviceID: "nPat", Name: "Pat", App: "coach", RemovedAt: &removed},
	}
	opened := func() string { return sh.st.Guests[0].LastOpened }
	const day = "2026-09-28" // t0's

	sh.noteOpened("nSam", "coach", t0.Add(42*time.Minute))
	if got := opened(); got != day || !sh.unsaved {
		t.Fatalf("first open: %v, unsaved %v; want %v", got, sh.unsaved, day)
	}
	if err := sh.saveUnsaved(); err != nil || sh.unsaved {
		t.Fatalf("save: %v, still unsaved %v", err, sh.unsaved)
	}
	st, err := loadSharingState(sh.path)
	if err != nil || st.Guests[0].LastOpened != day {
		t.Fatalf("saved: %+v %v", st.Guests, err)
	}
	sh.noteOpened("nSam", "coach", t0.Add(11*time.Hour))  // the same day
	sh.noteOpened("nSam", "coach", t0.Add(-13*time.Hour)) // the clock went back
	if opened() != day || sh.unsaved {
		t.Errorf("an earlier or same day changed it: %v, unsaved %v", opened(), sh.unsaved)
	}
	sh.noteOpened("nSam", "coach", t0.Add(12*time.Hour))
	if opened() != "2026-09-29" || !sh.unsaved {
		t.Errorf("the next day: %v, unsaved %v", opened(), sh.unsaved)
	}
	sh.noteOpened("nPat", "coach", t0) // removed
	sh.noteOpened("nSam", "notes", t0) // not their app
	sh.noteOpened("nKim", "coach", t0) // no record
	if sh.st.Guests[1].LastOpened != "" || len(sh.st.Guests) != 2 {
		t.Errorf("noted for someone who isn't a guest of the app: %+v", sh.st.Guests)
	}
}

// The connector notes opens from its first start with this feature: a state without
// OpenedSince gets the start time, saved by the first sync if there are guests to note.
func TestOpenSharingStartsNotingOpens(t *testing.T) {
	dir := t.TempDir()
	before := time.Now()
	sh, err := openSharing(dir, stateRoot(t, dir))
	if err != nil || sh.st.OpenedSince.Before(before) || sh.unsaved {
		t.Fatalf("fresh: since %v, unsaved %v, %v", sh.st.OpenedSince, sh.unsaved, err)
	}
	sh.st.Guests = []Guest{{DeviceID: "nSam", Name: "Sam", App: "coach"}}
	sh.st.OpenedSince = time.Time{}
	if err := sh.saveLocked(); err != nil {
		t.Fatal(err)
	}
	if sh, err = openSharing(dir, stateRoot(t, dir)); err != nil || sh.st.OpenedSince.IsZero() || !sh.unsaved {
		t.Fatalf("with guests: since %v, unsaved %v, %v", sh.st.OpenedSince, sh.unsaved, err)
	}
	since := sh.st.OpenedSince
	if err := sh.saveUnsaved(); err != nil {
		t.Fatal(err)
	}
	if sh, err = openSharing(dir, stateRoot(t, dir)); err != nil || !sh.st.OpenedSince.Equal(since) || sh.unsaved {
		t.Errorf("reopened: since %v, want %v, unsaved %v, %v", sh.st.OpenedSince, since, sh.unsaved, err)
	}
}

func TestTaggedShare(t *testing.T) {
	for _, c := range []struct {
		t    taggedDevices
		want string
	}{
		{taggedDevices{Apps: 1, Guests: 3, Tailnet: 5}, "4 of your tailnet's 5 tagged devices"},
		{taggedDevices{Apps: 3, Guests: 4, Tailnet: 7}, "all 7 of your tailnet's tagged devices"},
		{taggedDevices{Apps: 1, Tailnet: 1}, "your tailnet's only tagged device"},
	} {
		if got := taggedShare(c.t); got != c.want {
			t.Errorf("taggedShare(%+v) = %q, want %q", c.t, got, c.want)
		}
	}
}

func TestLastOpenedColumn(t *testing.T) {
	since := time.Date(2026, 10, 14, 9, 0, 0, 0, time.Local)
	for _, c := range []struct {
		g     Guest
		since time.Time
		want  string
	}{
		{Guest{ClaimedAt: since.Add(-time.Hour), LastOpened: "2026-10-20"}, since, "20 Oct"},
		{Guest{ClaimedAt: since.Add(-time.Hour)}, since, "not since 14 Oct"},
		{Guest{ClaimedAt: since.Add(time.Hour)}, since, "not yet"},
		{Guest{ClaimedAt: since}, time.Time{}, "-"}, // records from a connector that didn't note opens
	} {
		if got := lastOpened(c.g, c.since); got != c.want {
			t.Errorf("lastOpened(%+v, %v) = %q, want %q", c.g, c.since, got, c.want)
		}
	}
}

func TestInviteLinkRoundTrip(t *testing.T) {
	l := InviteLink{Control: "https://controlplane.tailscale.com", Key: "tskey-auth-kAbc-123&x=y", Owner: "Alex", App: "coach",
		Invite: "a1b2c3", Host: "coach.tailabc123.ts.net", Name: "Interview Coach", To: "Sam Q"}
	s := l.String()
	if !strings.HasPrefix(s, "https://ovenlight.app/join#") || !strings.Contains(s, "v=1") {
		t.Fatalf("link = %s", s)
	}
	// The key rides in the fragment, so a request for the page never carries it.
	if u, err := url.Parse(s); err != nil || u.RawQuery != "" || strings.Contains(u.Path, "tskey") {
		t.Fatalf("link = %s", s)
	}
	app := l.AppLink()
	if !strings.HasPrefix(app, "ovenlight://join?") || strings.TrimPrefix(app, "ovenlight://join?") != strings.TrimPrefix(s, joinPage+"#") {
		t.Fatalf("app link = %s", app)
	}
	for _, link := range []string{s, app} {
		got, err := parseInviteLink(link)
		if err != nil || got != l {
			t.Fatalf("round trip %s: %+v %v", link, got, err)
		}
	}
	for _, bad := range []string{"https://join?v=1", "ovenlight://open?app=x", "ovenlight://join?v=2&control=x&key=k&app=a&invite=i&host=h",
		"ovenlight://join?v=1&control=x", "https://ovenlight.app/join", "https://example.com/join#" + l.query(),
		"https://ovenlight.app/joined#" + l.query()} {
		if _, err := parseInviteLink(bad); err == nil {
			t.Errorf("%s: expected an error", bad)
		}
	}
	// The message says how long the key lasts, to the hour.
	res := &shareResult{Link: s, AppName: "Interview Coach", Invite: Invite{Created: t0, Expires: t0.Add(inviteTTL - time.Second)}}
	if msg := inviteMessage(res); msg != "I'm sharing Interview Coach with you in Ovenlight, an app for your phone. Open this link on your phone within 7 days to join: "+s {
		t.Errorf("message = %s", msg)
	}
	res.Invite.Expires, res.Owner = t0.Add(reviewInviteTTL), "Sam"
	if msg := inviteMessage(res); !strings.HasPrefix(msg, "I'm sharing Interview Coach with you in Ovenlight, an app for your phone. Open this link on your phone within 90 days to join: ") {
		t.Errorf("review message = %s", msg)
	}
	// A group invite's link is v=2, with group=1 and no to, and its message says so.
	g := l
	g.To, g.Group = "", true
	gs := g.String()
	if q, _ := url.ParseQuery(strings.TrimPrefix(gs, joinPage+"#")); q.Get("v") != "2" || q.Get("group") != "1" || q.Has("to") || q.Get("key") != l.Key {
		t.Errorf("group link = %s", gs)
	}
	if got, err := parseInviteLink(gs); err != nil || got != g {
		t.Errorf("group round trip: %+v %v", got, err)
	}
	res = &shareResult{Link: gs, AppName: "Interview Coach", Invite: Invite{Group: true, Created: t0, Expires: t0.Add(groupInviteTTL)}}
	if msg := inviteMessage(res); msg != "I'm sharing Interview Coach with you all in Ovenlight, an app for your phone. Open this link on your phone within 3 days and type your name to join. It works for up to 10 phones: "+gs {
		t.Errorf("group message = %s", msg)
	}
	var buf bytes.Buffer
	if err := writeQR(&buf, s); err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(strings.TrimRight(buf.String(), "\n"), "\n")
	if len(lines) < 15 || !strings.Contains(lines[0], "\x1b[") || !strings.HasSuffix(lines[0], "\x1b[0m") {
		t.Errorf("QR output looks wrong: %d lines", len(lines))
	}
}

func pngBase64(t *testing.T, w, h int) string {
	var buf bytes.Buffer
	if err := png.Encode(&buf, image.NewGray(image.Rect(0, 0, w, h))); err != nil {
		t.Fatal(err)
	}
	return base64.StdEncoding.EncodeToString(buf.Bytes())
}

func TestValidateFeedback(t *testing.T) {
	note, img, err := validateFeedback(feedbackRequest{Note: "  button overlaps  ", Screenshot: pngBase64(t, 10, 10)})
	if err != nil || note != "button overlaps" || len(img) == 0 {
		t.Fatalf("valid feedback: %q %d %v", note, len(img), err)
	}
	if _, img, err := validateFeedback(feedbackRequest{Note: "just words"}); err != nil || img != nil {
		t.Errorf("note only: %v", err)
	}
	bad := []feedbackRequest{
		{},
		{Note: strings.Repeat("x", maxNote+1)},
		{Note: "x", Screenshot: "not base64!"},
		{Note: "x", Screenshot: base64.StdEncoding.EncodeToString([]byte("GIF89a not a png"))},
		{Note: "x", Screenshot: base64.StdEncoding.EncodeToString(make([]byte, maxScreenshot+10))},
		{Note: "x", PageURL: strings.Repeat("u", 3000)},
		{Screenshot: pngBase64(t, 8, 8192)},
		{Screenshot: pngBase64(t, 100, 3201)},
	}
	// An Android freeform window's page: as narrow as a window goes on a tall screen, or
	// as short on a wide one.
	for _, side := range [][2]int{{220, 3800}, {3840, 100}, {100, 3200}} {
		if _, _, err := validateFeedback(feedbackRequest{Screenshot: pngBase64(t, side[0], side[1])}); err != nil {
			t.Errorf("a %d by %d screenshot: %v", side[0], side[1], err)
		}
	}
	for i, req := range bad {
		if _, _, err := validateFeedback(req); err == nil {
			t.Errorf("case %d: expected an error", i)
		}
	}
	l := &feedbackLimiter{sent: map[string][]time.Time{}}
	for i := range feedbackPerHour {
		if !l.allow("guest:nSam", t0.Add(time.Duration(i)*time.Second)) {
			t.Fatalf("refused note %d", i)
		}
	}
	if l.allow("guest:nSam", t0.Add(time.Minute)) || !l.allow("guest:nKim", t0.Add(time.Minute)) || !l.allow("guest:nSam", t0.Add(61*time.Minute)) {
		t.Error("rate limit is wrong")
	}
}

func TestSameHost(t *testing.T) {
	for host, want := range map[string]bool{
		"coach.tail1.ts.net:8443": true, "COACH.tail1.ts.net": true, "coach.tail1.ts.net.:8443": true,
		"evil.example.com:8443": false, "100.64.0.1:8443": false, "": false, "\u212Aoach.tail1.ts.net": false,
	} {
		if got := sameHost(host, "coach.tail1.ts.net"); got != want {
			t.Errorf("sameHost(%q) = %v", host, got)
		}
	}
	if sameHost("coach.tail1.ts.net", "") {
		t.Error("an unknown node name must never match")
	}
}

func TestScreenshotPathRefusesTraversal(t *testing.T) {
	for _, name := range []string{"../../etc/passwd", ".hidden.png", "a/b.png", ""} {
		if _, ok := screenshotPath("/state", Feedback{Screenshot: name}); ok {
			t.Errorf("%q accepted", name)
		}
	}
	if p, ok := screenshotPath("/state", Feedback{Screenshot: "abc.png"}); !ok || p != filepath.Join("/state", "feedback", "abc.png") {
		t.Errorf("path = %q", p)
	}
}

// Guest devices the connector has no record of are listed, and never touched, whether
// or not they're authorized; another connector's guest devices aren't listed at all.
func TestReconcileListsUnclaimedDevices(t *testing.T) {
	coach := policy.GuestTag("coach")
	used := sentInvite("i1", "Sam", "coach", "k1")
	used.State = inviteClaimed
	st := sharingState{Guests: []Guest{{DeviceID: "nSam", Person: "nSam", Name: "Sam", App: "coach"}}, Invites: []Invite{used}}
	devices := []tsapi.Device{
		{NodeID: "nSam", Tags: []string{coach}, Authorized: true},                 // the guest
		{NodeID: "nStray", Tags: []string{coach}, Authorized: true},               // joined, never claimed
		{NodeID: "nMixed", Tags: []string{coach, "tag:server"}, Authorized: true}, // not only a guest
		{NodeID: "nUnauthorized", Tags: []string{coach}},                          // de-authorized, or from an old key
		{NodeID: "nMBP", User: "alex@example.com", Authorized: true},              // the owner's
		{NodeID: "nServer", Tags: []string{"tag:server"}, Authorized: true},       // no guest tag
		{NodeID: "nTheirs", Tags: []string{policy.GuestTag("other")}, Authorized: true},
		{NodeID: "nTheirsWaiting", Tags: []string{policy.GuestTag("other")}},
	}
	res := st.reconcile(devices, []string{"coach"}, t0.Add(2*inviteTTL), nothingUnpublished)
	var got []string
	for _, d := range res.Unclaimed {
		got = append(got, d.NodeID)
	}
	if !reflect.DeepEqual(got, []string{"nStray", "nMixed", "nUnauthorized"}) || len(res.Devices) != 0 {
		t.Errorf("unclaimed = %v, changes %+v", got, res.Devices)
	}
}

// A guest who claims while the device list is being fetched is missing from it, not
// gone: the sync must neither remove them nor, next time, delete their device.
func TestReconcileKeepsAGuestWhoClaimedAfterTheFetch(t *testing.T) {
	st := sharingState{Guests: []Guest{{DeviceID: "nMax", Name: "Max", App: "coach", ClaimedAt: t0.Add(time.Second)}}}
	devices := []tsapi.Device{{NodeID: "nMBP", User: "alex@example.com", Authorized: true}}
	if res := st.reconcile(devices, []string{"coach"}, t0, nothingUnpublished); res.changed() || !st.Guests[0].Active() {
		t.Errorf("a guest who claimed after the fetch was removed: %+v", res)
	}
}

// A device given another app's tag for an invite keeps it while the invite is open and
// loses it when the invite lapses, or once the owner cancels it or moves the device to
// someone else. A tag that nothing on record explains stays.
func TestReconcileDeviceTags(t *testing.T) {
	coach, notes := policy.GuestTag("coach"), policy.GuestTag("notes")
	st := sharingState{
		Guests: []Guest{
			{DeviceID: "nSam", Person: "p-sam", Name: "Sam", App: "coach"},
			{DeviceID: "nSam", Person: "p-sam", Name: "Sam", App: "notes", RemovedAt: &t0}, // back only through the invite
			{DeviceID: "nKim", Person: "p-kim", Name: "Kim", App: "coach"},
		},
		Invites: []Invite{sentInvite("i1", "Sam", "notes", "k1"), sentInvite("i2", "Kim", "notes", "k2")},
	}
	st.Invites[0].Devices = []string{"nSam"}
	st.Invites[1].State, st.Invites[1].Devices = inviteCanceled, []string{"nKim"}
	st.Guests = append(st.Guests, Guest{DeviceID: "nPat", Person: "p-pat", Name: "Pat", App: "coach"},
		Guest{DeviceID: "nLee", Person: "p-lee", Name: "Lee", App: "coach", RemovedAt: &t0})
	devices := []tsapi.Device{
		{NodeID: "nPat", Tags: []string{coach, notes}, Authorized: true}, // nothing says why it has notes
		{NodeID: "nLee", Tags: []string{coach, notes}, Authorized: true}, // the same, and removed from coach
		{NodeID: "nSam", Tags: []string{coach}, Authorized: true},        // the invite's tag is missing
		{NodeID: "nKim", Tags: []string{coach, notes}, Authorized: true}, // had an invite to notes
		{NodeID: "nNew", Tags: []string{notes}, Authorized: true},        // joined with a key, not claimed yet
		{NodeID: "nMBP", User: "alex@example.com", Authorized: true},     // not a guest
	}
	res := st.reconcile(devices, []string{"coach"}, t0, nothingUnpublished)
	want := []deviceChange{{DeviceID: "nKim", Tags: []string{coach}}, {DeviceID: "nLee", Tags: []string{notes}}, {DeviceID: "nSam", Tags: []string{coach, notes}}}
	if got := st.changesFor(res.Devices, devices, nothingUnpublished); !reflect.DeepEqual(got, want) {
		t.Errorf("changes = %+v, want %+v", got, want)
	}
	devices = devices[2:]
	// The invite lapses: Sam's device goes back to coach only.
	devices[0].Tags = []string{coach, notes}
	devices[1].Tags = []string{coach}
	res = st.reconcile(devices, []string{"coach"}, t0.Add(inviteTTL+claimGrace+time.Minute), nothingUnpublished)
	if got := st.changesFor(res.Devices, devices, nothingUnpublished); !reflect.DeepEqual(got, []deviceChange{{DeviceID: "nSam", Tags: []string{coach}}}) {
		t.Errorf("after expiry: %+v", got)
	}
}

// A new person's name is checked again as the invite is recorded: another may have taken
// it while the key was minted.
func TestNameTaken(t *testing.T) {
	st := sharingState{
		Guests:  []Guest{{DeviceID: "nSam", Person: "p1", Name: "Sam", App: "coach"}},
		Invites: []Invite{{ID: "i1", To: "Lee", Person: "p2", State: inviteSent}},
	}
	for _, c := range []struct {
		inv  Invite
		want bool
	}{
		{Invite{ID: "x", To: "sam", Person: "new"}, true},
		{Invite{ID: "x", To: "LEE", Person: "new"}, true},
		{Invite{ID: "x", To: "Sam", Person: "p1"}, false},  // Sam again
		{Invite{ID: "x", To: "Lee", Person: "p2"}, false},  // Lee, still only invited
		{Invite{ID: "i1", To: "Lee", Person: "p2"}, false}, // the invite itself
		{Invite{ID: "x", To: "Kim", Person: "new"}, false},
	} {
		if got := st.nameTaken(c.inv); got != c.want {
			t.Errorf("nameTaken(%+v) = %v", c.inv, got)
		}
	}
}

// Two people with one name: revoking by that name is refused, by person it's exact.
func TestMatchGuestsRefusesAnAmbiguousName(t *testing.T) {
	st := sharingState{Guests: []Guest{
		{DeviceID: "nSam", Person: "p1", Name: "Sam", App: "coach"},
		{DeviceID: "nSam2", Person: "p2", Name: "sam", App: "coach"},
	}}
	_, _, err := st.matchGuests("Sam", "", false)
	if err == nil || !strings.Contains(err.Error(), "p1, p2") {
		t.Errorf("ambiguous name: %v", err)
	}
	if got := match(t, &st, "p2", ""); !reflect.DeepEqual(got, []int{1}) {
		t.Errorf("by person: %v", got)
	}
	// One Sam with a device and another with only an open invite are still two people.
	st = sharingState{
		Guests:  []Guest{{DeviceID: "nSam", Person: "p1", Name: "Sam", App: "coach"}},
		Invites: []Invite{{ID: "i2", To: "Sam", Person: "p2", App: "coach", State: inviteSent}},
	}
	if _, _, err := st.matchGuests("sam", "", false); err == nil {
		t.Error("a name with an invite-only namesake matched")
	}
}

// A device that becomes someone else's loses the open invites it was listed in.
func TestListedDeviceThatChangesPersonLosesTheInvite(t *testing.T) {
	st := sharingState{
		Guests:  []Guest{{DeviceID: "nPhone", Person: "q", Name: "Quinn", App: "coach", RemovedAt: &t0}},
		Invites: []Invite{{ID: "i1", To: "Quinn", Person: "q", App: "notes", State: inviteSent, Devices: []string{"nPhone"}}},
	}
	st.Guests = append(st.Guests, Guest{DeviceID: "nPhone", Person: "p", Name: "Pat", App: "echo"})
	if got := st.guestTags("nPhone"); !reflect.DeepEqual(got, []string{policy.GuestTag("echo")}) {
		t.Errorf("tags = %v", got)
	}
	if got := st.reachOf(st.Invites[0]); len(got) != 0 {
		t.Errorf("Quinn's invite reaches %v", got)
	}
}

// A device the owner took off every app is nobody's: an invite listing it can't bring
// it back to an app it was removed from.
func TestRemovedDeviceCantClaimAnInviteThatListedIt(t *testing.T) {
	inv := sentInvite("i1", "Sam", "coach", "k1")
	inv.Devices = []string{"nSam"}
	st := sharingState{
		Guests: []Guest{
			{DeviceID: "nSam", Person: inv.Person, Name: "Sam", App: "coach", RemovedAt: &t0},
			{DeviceID: "nSam", Person: inv.Person, Name: "Sam", App: "notes", RemovedAt: &t0},
		},
		Invites: []Invite{inv},
	}
	dev := Identity{Tagged: true, Tags: []string{policy.GuestTag("coach")}, DeviceID: "nSam"}
	if _, _, _, err := st.claimInvite(hashKey("k1"), "coach", shareableApps, dev, t0, "", ""); err != errNotInvited {
		t.Errorf("claim = %v, want %v", err, errNotInvited)
	}
}

// Someone the owner took off an app can't get it back through the invite of someone who
// has never had a device, opened on another of their phones, as with a group link.
func TestRemovedPersonCantSettleIntoTheApp(t *testing.T) {
	st := sharingState{
		Guests: []Guest{
			{DeviceID: "nSam1", Person: "p-sam", Name: "Sam", App: "coach"},
			{DeviceID: "nSam1", Person: "p-sam", Name: "Sam", App: "notes", RemovedAt: &t0},
			{DeviceID: "nSam2", Person: "p-sam", Name: "Sam", App: "coach"},
		},
		Invites: []Invite{sentInvite("i1", "Lee", "notes", "k1")},
	}
	dev := Identity{Tagged: true, Tags: []string{policy.GuestTag("notes")}, DeviceID: "nSam2"}
	if _, _, _, err := st.claimInvite(hashKey("k1"), "notes", shareableApps, dev, t0, "", ""); err != errNotInvited {
		t.Errorf("claim = %v, want %v", err, errNotInvited)
	}
}

// Removing a person cancels their open invites, and only theirs.
func TestCancelInvitesOf(t *testing.T) {
	st := sharingState{
		Guests: []Guest{{DeviceID: "nSam", Person: "p1", Name: "Sam", App: "coach"}},
		Invites: []Invite{
			{ID: "i1", To: "Sam", Person: "p1", App: "notes", State: inviteSent},
			{ID: "i2", To: "Lee", Person: "p2", App: "notes", State: inviteSent},
		},
	}
	if got := st.reachOf(st.Invites[0]); !reflect.DeepEqual(got, []string{"nSam"}) {
		t.Errorf("reach of Sam's invite: %v", got)
	}
	canceled := st.cancelInvitesOf("p1", "")
	if len(canceled) != 1 || canceled[0].ID != "i1" || st.Invites[0].State != inviteCanceled {
		t.Errorf("canceled %+v", canceled)
	}
	if st.Invites[1].State != inviteSent {
		t.Errorf("Lee's invite: %+v", st.Invites[1])
	}
}

// groupInvite is an open group invite to coach labeled "Family chat", with key-group.
func groupInvite() Invite {
	inv := sentInvite("g1", "Family chat", "coach", "key-group")
	inv.Person, inv.Group, inv.Reusable, inv.Expires = "", true, true, t0.Add(groupInviteTTL)
	return inv
}

// A group invite admits up to groupInviteDevices devices, each as whoever types a name no
// one here has, or as the person it already belongs to. It belongs to no one itself.
func TestClaimGroupInvite(t *testing.T) {
	dev := func(i int) Identity {
		return Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: fmt.Sprint("n", i), DeviceName: fmt.Sprint("phone-", i)}
	}
	claim := func(st *sharingState, who Identity, at time.Time, name string) (*Invite, *Guest, bool, error) {
		return st.claimInvite(hashKey("key-group"), "coach", shareableApps, who, at, name, "Alex")
	}
	st := sharingState{Groups: []Invite{groupInvite()}, Invites: []Invite{sentInvite("i-kim", "Kim", "notes", "k-kim")}}

	// Someone new needs a valid name.
	for _, name := range []string{"", "  ", strings.Repeat("a", 65), "Ann\x07ie", "Ann\u202eie", "Ann\u2066ie"} {
		if _, _, _, err := claim(&st, dev(0), t0, name); !errors.Is(err, errNeedName) {
			t.Errorf("name %q: %v", name, err)
		}
	}
	inv, annie, fresh, err := claim(&st, dev(0), t0, " Annie\u200d ")
	if err != nil || !fresh || annie.Name != "Annie\u200d" || annie.Person == "" || inv.Person != "" || inv.To != "Family chat" || st.counted(*inv).Joined != 1 || inv.State != inviteSent {
		t.Fatalf("Annie: %+v %+v %v %v", inv, annie, fresh, err)
	}
	// Again from her phone, under another name: nothing changes.
	if _, g, fresh, err := claim(&st, dev(0), t0, "Eugene"); err != nil || fresh || g.Person != annie.Person || g.Name != annie.Name {
		t.Errorf("Annie again: %+v %v %v", g, fresh, err)
	}
	// A name someone here has, the owner's, or one that only looks different, is taken.
	for _, name := range []string{"annie", "ANN\u200bIE", "alex", "Kim"} {
		var taken errJoinNameTaken
		if _, _, _, err := claim(&st, dev(1), t0, name); !errors.As(err, &taken) {
			t.Errorf("%q: %v", name, err)
		}
	}
	// The invite is no one's: nobody is called by its label.
	if len(st.peopleNamed("Family chat")) != 0 || len(st.people()) != 2 {
		t.Errorf("people: %v", st.people())
	}

	// Sam, who holds notes, joins coach as Sam: the name typed goes unused.
	st.Guests = append(st.Guests, Guest{DeviceID: "nSam", Person: "p-sam", Name: "Sam", App: "notes", InviteID: "i0"})
	if _, g, fresh, err := claim(&st, samDev, t0, "Annie"); err != nil || !fresh || g.Person != "p-sam" || g.Name != "Sam" || st.Groups[0].Person != "" {
		t.Errorf("Sam: %+v %v %v", g, fresh, err)
	}
	// Lee was taken off coach, and holds it on no device: his other phone can't bring him
	// back on it.
	lee := Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: "nLee", DeviceName: "lee-iphone"}
	st.Guests = append(st.Guests, Guest{DeviceID: "nLeeOld", Person: "p-lee", Name: "Lee", App: "coach", RemovedAt: &t0},
		Guest{DeviceID: "nLee", Person: "p-lee", Name: "Lee", App: "notes"})
	if _, _, _, err := claim(&st, lee, t0, ""); !errors.Is(err, errNotInvited) {
		t.Errorf("a person removed from coach: %v", err)
	}
	// A device the owner took off coach can't come back on it.
	if _, _, _, err := claim(&st, dev(1), t0, "Bea"); err != nil {
		t.Fatal(err)
	}
	st.removeGuests(match(t, &st, "n1", "coach"), "owner", t0)
	if _, _, _, err := claim(&st, dev(1), t0, "Bea"); !errors.Is(err, errNotInvited) {
		t.Errorf("a removed device: %v", err)
	}
	// Its place stays taken: 3 of 10 have joined (n0, Sam and n1), so n8 is the tenth,
	// which closes the invite.
	last := groupInviteDevices - 2
	for i := 2; i <= last; i++ {
		if _, _, fresh, err := claim(&st, dev(i), t0, fmt.Sprint("Guest ", i)); err != nil || !fresh {
			t.Fatalf("device %d: %v %v", i, fresh, err)
		}
		if st.Groups[0].open() != (i < last) {
			t.Fatalf("after device %d the invite is %+v", i, st.Groups[0])
		}
	}
	if inv := st.counted(st.Groups[0]); inv.Joined != groupInviteDevices || inv.ClaimedBy != dev(last).DeviceID || len(st.spentKeys()) != 1 {
		t.Errorf("the full invite: %+v", inv)
	}
	if _, _, _, err := claim(&st, dev(last+1), t0, "Late"); !errors.Is(err, errInviteUsed) {
		t.Errorf("one device too many: %v", err)
	}

	// Past its expiry and the grace, or once canceled, no one new joins; those who did
	// may claim again.
	st = sharingState{Groups: []Invite{groupInvite()}}
	if _, _, _, err := claim(&st, dev(0), t0.Add(groupInviteTTL+claimGrace+time.Minute), "Annie"); !errors.Is(err, errNotInvited) {
		t.Errorf("expired: %v", err)
	}
	if r := st.reconcile(nil, []string{"coach"}, t0.Add(groupInviteTTL+claimGrace+time.Minute), nothingUnpublished); len(r.Expired) != 1 || st.Groups[0].State != inviteExpired || len(st.spentKeys()) != 1 {
		t.Errorf("the sync didn't expire it: %+v %+v", r, st.Groups[0])
	}
	st = sharingState{Groups: []Invite{groupInvite()}}
	claim(&st, dev(0), t0, "Annie")
	st.Groups[0].State = inviteCanceled
	if _, _, _, err := claim(&st, dev(1), t0, "Lee"); !errors.Is(err, errNotInvited) {
		t.Errorf("canceled: %v", err)
	}
	if _, g, fresh, err := claim(&st, dev(0), t0, "Annie"); err != nil || fresh || g.Name != "Annie" {
		t.Errorf("Annie after the cancel: %+v %v %v", g, fresh, err)
	}
	// Revoking by the invite's ID names every device that joined with it.
	if got := match(t, &st, "g1", ""); len(got) != 1 || st.Guests[got[0]].DeviceID != "n0" {
		t.Errorf("by invite ID: %v", got)
	}
}

// Group invites are saved in groups.json, so sharing.json, all an older connector
// reads, never has one.
func TestGroupInvitesHaveTheirOwnFile(t *testing.T) {
	dir := t.TempDir()
	sh, err := openSharing(dir, stateRoot(t, dir))
	if err != nil {
		t.Fatal(err)
	}
	sh.st.Invites, sh.st.Groups = []Invite{sentInvite("i1", "Sam", "coach", "k1")}, []Invite{groupInvite()}
	if err := sh.saveLocked(); err != nil {
		t.Fatal(err)
	}
	if data := mustRead(t, sharingPath(dir)); strings.Contains(data, "g1") {
		t.Errorf("sharing.json has the group invite: %s", data)
	}
	st, err := loadSharingState(sharingPath(dir))
	if err != nil || len(st.Invites) != 1 || len(st.Groups) != 1 || st.Groups[0].ID != "g1" || !st.Groups[0].Group {
		t.Fatalf("loaded %+v %v", st, err)
	}
	os.WriteFile(filepath.Join(dir, groupsFileName), []byte("{"), 0o600)
	if _, err := loadSharingState(sharingPath(dir)); err == nil || !strings.Contains(err.Error(), "groups.json is damaged") {
		t.Errorf("a damaged groups.json: %v", err)
	}
}

// Which invites' links carried the signing key is saved in groups.json too, so an older
// connector's rewrite of sharing.json, which drops what it doesn't know, keeps it.
func TestAnInviteStaysSignedThroughAnOlderConnectorsRewrite(t *testing.T) {
	dir := t.TempDir()
	sh, err := openSharing(dir, stateRoot(t, dir))
	if err != nil {
		t.Fatal(err)
	}
	signed := sentInvite("i1", "Sam", "coach", "k1")
	signed.Signed = true
	sh.st.Invites = []Invite{signed, sentInvite("i2", "Lee", "coach", "k2")}
	if err := sh.saveLocked(); err != nil {
		t.Fatal(err)
	}
	var old map[string]any
	if err := json.Unmarshal([]byte(mustRead(t, sharingPath(dir))), &old); err != nil {
		t.Fatal(err)
	}
	for _, inv := range old["invites"].([]any) {
		delete(inv.(map[string]any), "signed") // 1.1.3's Invite has no such field
	}
	data, _ := json.Marshal(old)
	os.WriteFile(sharingPath(dir), data, 0o600)
	st, err := loadSharingState(sharingPath(dir))
	if err != nil || len(st.Invites) != 2 || !st.Invites[0].Signed || st.Invites[1].Signed {
		t.Fatalf("loaded %+v %v", st.Invites, err)
	}
}

// A group link more devices joined than its places left, unclaimed for strayAfter of the
// sync's own time, is canceled, with why.
func TestReconcileCancelsALeakedGroupLink(t *testing.T) {
	st := sharingState{Groups: []Invite{groupInvite()}, Guests: []Guest{{DeviceID: "nAnnie", Person: "p-annie", Name: "Annie", App: "coach", InviteID: "g1"}}}
	st.Groups[0].Created = t0
	stray := func(i int, joined time.Time) tsapi.Device {
		return tsapi.Device{NodeID: fmt.Sprint("nStray", i), Tags: []string{guestTag}, Created: joined.UTC().Format(time.RFC3339)}
	}
	devices := []tsapi.Device{{NodeID: "nAnnie", Tags: []string{guestTag}, Created: t0.Format(time.RFC3339)}, {NodeID: "ncoach", Tags: []string{appTag}}}
	for i := range groupInviteDevices - 1 { // as many as the places left: not too many
		devices = append(devices, stray(i, t0.Add(time.Minute)))
	}
	devices = append(devices, stray(98, t0.Add(-time.Minute))) // joined before the link was made
	st.reconcile(devices, []string{"coach"}, t0.Add(10*time.Minute), nothingUnpublished)
	if r := st.reconcile(devices, []string{"coach"}, t0.Add(20*time.Minute), nothingUnpublished); len(r.Leaked) != 0 || !st.Groups[0].open() {
		t.Fatalf("canceled with as many strays as places: %+v", st.Groups[0])
	}
	// One more, seen just now, counts only after strayAfter.
	devices = append(devices, stray(99, t0.Add(19*time.Minute)))
	if r := st.reconcile(devices, []string{"coach"}, t0.Add(21*time.Minute), nothingUnpublished); len(r.Leaked) != 0 {
		t.Fatalf("a device seen a minute ago counted: %+v", r)
	}
	r := st.reconcile(devices, []string{"coach"}, t0.Add(21*time.Minute+strayAfter), nothingUnpublished)
	if inv := st.Groups[0]; len(r.Leaked) != 1 || !r.changed() || inv.State != inviteCanceled || !strings.Contains(inv.CanceledWhy, "10 devices") ||
		len(st.spentKeys()) != 1 {
		t.Fatalf("the leaked link: %+v %+v", r, inv)
	}
	// The guest list keeps it, with why, until it would have expired.
	if l := buildGuestList(st, nil, nil, time.Time{}, "", t0.Add(time.Hour)); len(l.GroupInvites) != 1 || l.GroupInvites[0].view().CanceledWhy == "" {
		t.Errorf("listed %+v", l.GroupInvites)
	}
	if l := buildGuestList(st, nil, nil, time.Time{}, "", t0.Add(groupInviteTTL+claimGrace+time.Minute)); len(l.GroupInvites) != 0 {
		t.Errorf("still listed after its expiry: %+v", l.GroupInvites)
	}
}

// A device that joined with one of the app's open invites and hasn't claimed yet, as while
// this computer slept, isn't a stray: a group link is canceled only past the places those
// invites have left too, whenever they were made. Another app's don't count.
func TestReconcileLeavesTheAppsOpenInvitesPlaces(t *testing.T) {
	st := sharingState{
		Groups:  []Invite{groupInvite()},
		Invites: []Invite{sentInvite("i1", "Sam", "coach", "key-sam"), sentInvite("i2", "Kim", "notes", "key-kim")},
		Guests:  []Guest{{DeviceID: "nAnnie", Person: "p-annie", Name: "Annie", App: "coach", InviteID: "g1"}},
	}
	st.Invites[0].Created = t0.Add(-time.Hour) // before the link
	stray := func(i int) tsapi.Device {
		return tsapi.Device{NodeID: fmt.Sprint("nStray", i), Tags: []string{guestTag}, Created: t0.Add(time.Minute).UTC().Format(time.RFC3339)}
	}
	devices := []tsapi.Device{{NodeID: "nAnnie", Tags: []string{guestTag}, Created: t0.Format(time.RFC3339)}, {NodeID: "ncoach", Tags: []string{appTag}}}
	for i := range groupInviteDevices { // the link's places left, and Sam's
		devices = append(devices, stray(i))
	}
	st.reconcile(devices, []string{"coach"}, t0.Add(10*time.Minute), nothingUnpublished)
	if r := st.reconcile(devices, []string{"coach"}, t0.Add(10*time.Minute+strayAfter), nothingUnpublished); len(r.Leaked) != 0 || !st.Groups[0].open() {
		t.Fatalf("canceled with Sam's invite open: %+v", st.Groups[0])
	}
	devices = append(devices, stray(99))
	st.reconcile(devices, []string{"coach"}, t0.Add(20*time.Minute), nothingUnpublished)
	if r := st.reconcile(devices, []string{"coach"}, t0.Add(20*time.Minute+strayAfter), nothingUnpublished); len(r.Leaked) != 1 || st.Groups[0].State != inviteCanceled {
		t.Fatalf("one past them all: %+v %+v", r, st.Groups[0])
	}
	why := "Since this link was made, %s joined for coach without claiming an invite, and its open invites and group links had %s left. " +
		"A link may have been passed on, more people than you planned for may have joined while this computer slept, or its sharing records came from an older backup. " +
		"ovenlight guests lists the devices as unclaimed"
	if want := fmt.Sprintf(why, fmt.Sprint(groupInviteDevices+1, " devices"), fmt.Sprint(groupInviteDevices, " places")); st.Groups[0].CanceledWhy != want {
		t.Errorf("CanceledWhy = %q, want %q", st.Groups[0].CanceledWhy, want)
	}
	// With one place left, two strays cancel the link, and the reason says "1 place".
	one := sharingState{Groups: []Invite{groupInvite()}}
	devices = []tsapi.Device{{NodeID: "ncoach", Tags: []string{appTag}}, stray(0), stray(1)}
	for i := range groupInviteDevices - 1 {
		one.Guests = append(one.Guests, Guest{DeviceID: fmt.Sprint("nGuest", i), Person: fmt.Sprint("p-", i), Name: fmt.Sprint("Guest ", i), App: "coach", InviteID: "g1"})
		devices = append(devices, tsapi.Device{NodeID: fmt.Sprint("nGuest", i), Tags: []string{guestTag}, Created: t0.Format(time.RFC3339)})
	}
	one.reconcile(devices, []string{"coach"}, t0.Add(10*time.Minute), nothingUnpublished)
	one.reconcile(devices, []string{"coach"}, t0.Add(10*time.Minute+strayAfter), nothingUnpublished)
	if want := fmt.Sprintf(why, "2 devices", "1 place"); one.Groups[0].CanceledWhy != want {
		t.Errorf("one place left: CanceledWhy = %q, want %q", one.Groups[0].CanceledWhy, want)
	}
}

// Phones that joined with one of the app's group links while this computer slept aren't
// strays to its other link: both stay open with as many waiting as they have places in
// all, and both are canceled with one more. Another app's link lends them none.
func TestReconcileCountsTheAppsOtherGroupLinks(t *testing.T) {
	st := sharingState{Groups: []Invite{groupInvite(), groupInvite(), groupInvite()}}
	st.Groups[1].ID, st.Groups[1].KeyHash = "g2", "key-g2"
	st.Groups[2].ID, st.Groups[2].KeyHash, st.Groups[2].App = "g3", "key-g3", "notes"
	devices := []tsapi.Device{{NodeID: "ncoach", Tags: []string{appTag}}}
	wake := t0.Add(8 * time.Hour)
	sync := func(phones int) syncResult {
		for i := len(devices); i <= phones; i++ {
			devices = append(devices, tsapi.Device{NodeID: fmt.Sprint("nPhone", i), Tags: []string{guestTag}, Created: t0.Add(time.Hour).UTC().Format(time.RFC3339)})
		}
		wake = wake.Add(time.Hour)
		st.reconcile(devices, []string{"coach"}, wake, nothingUnpublished)
		return st.reconcile(devices, []string{"coach"}, wake.Add(strayAfter), nothingUnpublished)
	}
	for _, phones := range []int{12, 2 * groupInviteDevices} {
		if r := sync(phones); len(r.Leaked) != 0 || !st.Groups[0].open() || !st.Groups[1].open() {
			t.Fatalf("canceled with %d phones waiting for %d places: %q", phones, 2*groupInviteDevices, r.Leaked)
		}
	}
	if r := sync(2*groupInviteDevices + 1); len(r.Leaked) != 2 || st.Groups[0].open() || st.Groups[1].open() || !st.Groups[2].open() {
		t.Fatalf("one phone past the places: %q %+v", r.Leaked, st.Groups)
	}
}

// A phone already in the tailnet, holding notes, claims a group invite to coach through
// notes' node, as its person, and is then tagged for coach.
func TestClaimGroupInviteThroughAnotherApp(t *testing.T) {
	st := sharingState{
		Guests: []Guest{{DeviceID: "nSam", Person: "p-sam", Name: "Sam", App: "notes", InviteID: "i0"}},
		Groups: []Invite{groupInvite()},
	}
	phone := Identity{Tagged: true, Tags: []string{policy.GuestTag("notes")}, DeviceID: "nSam", DeviceName: "sam-iphone"}
	inv, g, fresh, err := st.claimInvite(hashKey("key-group"), "notes", shareableApps, phone, t0, "", "")
	if err != nil || !fresh || g.App != "coach" || g.Person != "p-sam" || g.Name != "Sam" || inv.Person != "" {
		t.Fatalf("claim: %+v %+v %v %v", inv, g, fresh, err)
	}
	if got := st.guestTags("nSam"); !reflect.DeepEqual(got, []string{guestTag, policy.GuestTag("notes")}) {
		t.Errorf("tags = %v", got)
	}
}

// An unpublish ends sharing without the owner taking anyone off, so after the app is
// published again its old guests can join it like anyone else. Someone the owner removed,
// or whose phone was deleted from the tailnet, still needs an invite of their own.
func TestGroupClaimAfterRepublish(t *testing.T) {
	phone := Identity{Tagged: true, Tags: []string{policy.GuestTag("notes")}, DeviceID: "nSam", DeviceName: "sam-iphone"}
	for _, c := range []struct {
		why, device string
		want        error
	}{
		{removedUnpublished, "nSam", nil},
		{removedByOwner, "nSam", errNotInvited},
		{removedDeviceDeleted, "nSamOld", errNotInvited},
	} {
		st := sharingState{
			Guests: []Guest{
				{DeviceID: "nSam", Person: "p-sam", Name: "Sam", App: "notes", InviteID: "i0"},
				{DeviceID: c.device, Person: "p-sam", Name: "Sam", App: "coach", InviteID: "i1", RemovedAt: &t0, RemovedWhy: c.why},
			},
			Groups: []Invite{groupInvite()},
		}
		_, g, _, err := st.claimInvite(hashKey("key-group"), "notes", shareableApps, phone, t0, "", "")
		if err != c.want || c.want == nil && (g == nil || !g.Active() || g.App != "coach" || g.Person != "p-sam") {
			t.Errorf("%s: %+v %v", c.why, g, err)
		}
	}
}

// moveScene is Annie's phone under Eugene: it holds coach and notes and was taken off
// echo. With eugenesPhone, Eugene has a phone of his own. Eugene has an open invite that
// lists her phone, Kim has one to chores, and a store's reviewer holds coach.
func moveScene(eugenesPhone bool) sharingState {
	eugeneInv := sentInvite("i-eu", "Eugene", "chores", "k-eu")
	eugeneInv.Person, eugeneInv.Devices = "p-eugene", []string{"nAnnie"}
	review := sentInvite("i-rev", "App Review", "coach", "k-rev")
	review.Review, review.Reusable = true, true
	st := sharingState{
		Guests: []Guest{
			{DeviceID: "nAnnie", Person: "p-eugene", Name: "Eugene", App: "coach", DeviceName: "annie-pixel", InviteID: "i1"},
			{DeviceID: "nAnnie", Person: "p-eugene", Name: "Eugene", App: "notes", DeviceName: "annie-pixel", InviteID: "i2"},
			{DeviceID: "nAnnie", Person: "p-eugene", Name: "Eugene", App: "echo", DeviceName: "annie-pixel", InviteID: "i3", RemovedAt: &t0},
			{DeviceID: "nKim", Person: "p-kim", Name: "Kim", App: "coach", DeviceName: "kim-iphone", InviteID: "i5"},
			{DeviceID: "nReview", Person: "p-rev", Name: "App Review", App: "coach", DeviceName: "review-1", InviteID: review.ID},
		},
		Invites: []Invite{eugeneInv, sentInvite("i-kim", "Kim", "chores", "k-kim"), review},
		Feedback: []Feedback{
			{ID: "f1", App: "coach", From: "Eugene", UserID: "guest:p-eugene", Device: "annie-pixel", DeviceID: "nAnnie"},
			{ID: "f2", App: "coach", From: "Eugene", UserID: "guest:p-eugene", Device: "annie-pixel"}, // from before device IDs
			{ID: "f4", App: "coach", From: "Kim", UserID: "guest:p-kim", Device: "kim-iphone", DeviceID: "nKim"},
		},
	}
	st.Invites[1].Person = "p-kim"
	if eugenesPhone {
		st.Guests = append(st.Guests, Guest{DeviceID: "nEugene", Person: "p-eugene", Name: "Eugene", App: "coach", DeviceName: "eugene-iphone", InviteID: "i4"})
		st.Invites[0].Devices = []string{"nAnnie", "nEugene"}
		st.Feedback = append(st.Feedback, Feedback{ID: "f3", App: "coach", From: "Eugene", UserID: "guest:p-eugene", Device: "eugene-iphone", DeviceID: "nEugene"})
	}
	return st
}

// Eugene has a phone of his own, so Annie's takes another person's ID, with its feedback.
func TestMoveDevice(t *testing.T) {
	chores, echo := policy.GuestTag("chores"), policy.GuestTag("echo")
	notes := policy.GuestTag("notes")
	for _, c := range []struct {
		name   string
		ref    guestRef
		person string // "" for someone new
		to     string
		tags   []string
	}{
		{"someone new", guestRef{To: "Annie"}, "", "Annie", []string{guestTag, notes}},
		{"Kim by name", guestRef{To: "kim", Existing: true}, "p-kim", "Kim", []string{chores, guestTag, notes}},
		{"Kim by person ID", guestRef{Person: "p-kim"}, "p-kim", "Kim", []string{chores, guestTag, notes}},
	} {
		t.Run(c.name, func(t *testing.T) {
			st := moveScene(true)
			if got := st.guestTags("nAnnie"); !reflect.DeepEqual(got, []string{chores, guestTag, notes}) {
				t.Fatalf("tags before = %v", got)
			}
			m, err := st.moveDevice("nAnnie", c.ref)
			if err != nil || m.FromName != "Eugene" || m.FromPerson != "p-eugene" || len(m.Guests) != 2 || !m.rekeyed() {
				t.Fatalf("move: %+v %v", m, err)
			}
			person := m.Guests[0].Person
			if c.person != "" && person != c.person || person == "p-eugene" || person == "" {
				t.Fatalf("moved to %q", person)
			}
			for _, g := range m.Guests {
				if g.Person != person || g.Name != c.to || g.DeviceID != "nAnnie" || !g.Active() {
					t.Errorf("moved record %+v", g)
				}
			}
			if g := st.Guests[2]; g.Person != "p-eugene" || g.Name != "Eugene" {
				t.Errorf("the removed record moved: %+v", g)
			}
			if inv := st.Invites[0]; inv.Person != "p-eugene" || !reflect.DeepEqual(inv.Devices, []string{"nEugene"}) {
				t.Errorf("Eugene's invite: %+v", inv)
			}
			// Echo stays off: the device was taken off it, and Kim's chores invite reaches it.
			if got := st.guestTags("nAnnie"); !reflect.DeepEqual(got, c.tags) || slices.Contains(got, echo) {
				t.Errorf("tags after = %v", got)
			}
			for _, f := range st.Feedback {
				want := map[string]string{"f1": "guest:" + person, "f2": "guest:" + person, "f3": "guest:p-eugene", "f4": "guest:p-kim"}[f.ID]
				if f.UserID != want || (f.UserID == "guest:"+person) != (f.From == c.to) {
					t.Errorf("feedback %s: %+v", f.ID, f)
				}
			}
			if f := st.Feedback[1]; f.DeviceID != "nAnnie" {
				t.Errorf("feedback matched by name keeps no device ID: %+v", f)
			}
		})
	}
}

// Annie's phone is the only device Eugene's person ID has ever had, so everything it did
// was Annie's: to someone new, it keeps the ID under her name; to someone existing, it
// takes theirs. Either way, Eugene's open invite goes to a fresh person.
func TestMoveSoleDevice(t *testing.T) {
	notes := policy.GuestTag("notes")
	check := func(t *testing.T, st sharingState) string {
		t.Helper()
		inv := st.Invites[0]
		if inv.Person == "p-eugene" || inv.Person == "" || inv.To != "Eugene" || len(inv.Devices) != 0 {
			t.Errorf("Eugene's invite: %+v", inv)
		}
		if got := st.people()[inv.Person]; got != "Eugene" {
			t.Errorf("Eugene is %q", got)
		}
		return inv.Person
	}

	st := moveScene(false)
	m, err := st.moveDevice("nAnnie", guestRef{To: "Annie"})
	if err != nil || m.rekeyed() || m.FromName != "Eugene" || m.Guests[0].Person != "p-eugene" || m.Guests[0].Name != "Annie" {
		t.Fatalf("rename: %+v %v", m, err)
	}
	check(t, st)
	if got := st.people()["p-eugene"]; got != "Annie" || st.Guests[2].Name != "Annie" {
		t.Errorf("p-eugene is %q, and the record from echo %+v", got, st.Guests[2])
	}
	// Eugene's notes read his new name and stay his; Kim's are untouched.
	want := moveScene(false).Feedback
	for i := range want {
		if want[i].UserID == "guest:p-eugene" {
			want[i].From = "Annie"
		}
	}
	if !reflect.DeepEqual(st.Feedback, want) {
		t.Errorf("feedback after the rename: %+v", st.Feedback)
	}
	if got := st.guestTags("nAnnie"); !reflect.DeepEqual(got, []string{guestTag, notes}) {
		t.Errorf("tags after the rename = %v", got)
	}

	st = moveScene(false)
	if m, err = st.moveDevice("nAnnie", guestRef{Person: "p-kim"}); err != nil || !m.rekeyed() || m.Guests[0].Person != "p-kim" {
		t.Fatalf("to Kim: %+v %v", m, err)
	}
	check(t, st)
	if f := st.Feedback[0]; f.UserID != "guest:p-kim" || f.From != "Kim" {
		t.Errorf("feedback: %+v", f)
	}

	// A phone Eugene had once, removed since, makes it not the only one.
	st = moveScene(false)
	st.Guests = append(st.Guests, Guest{DeviceID: "nOld", Person: "p-eugene", Name: "Eugene", App: "coach", RemovedAt: &t0})
	if m, err = st.moveDevice("nAnnie", guestRef{To: "Annie"}); err != nil || !m.rekeyed() || st.Invites[0].Person != "p-eugene" {
		t.Errorf("with a removed phone: %+v %v, invite %+v", m, err, st.Invites[0])
	}
}

func TestMoveDeviceRefusals(t *testing.T) {
	for _, c := range []struct {
		device string
		ref    guestRef
		want   string
	}{
		{"nNobody", guestRef{To: "Annie"}, "no current guest device"},
		{"nGone", guestRef{To: "Annie"}, "no current guest device"},
		{"nAnnie", guestRef{Person: "p-eugene"}, "already Eugene's"},
		{"nAnnie", guestRef{To: "eugene", Existing: true}, "already Eugene's"},
		{"nAnnie", guestRef{To: "Kim"}, "already the name"},
		{"nAnnie", guestRef{To: "Lee", Existing: true}, "don't share with anyone called"},
		{"nAnnie", guestRef{Person: "p-nobody"}, "no one you share with"},
		{"nAnnie", guestRef{}, "say who"},
		{"nReview", guestRef{To: "Annie"}, "review invite can't be moved"},
		// Kim was taken off coach, which Annie's phone holds, and is still someone the
		// owner shares with through the open chores invite.
		{"nAnnie", guestRef{Person: "p-kim"}, "you took Kim off coach"},
	} {
		st := moveScene(true)
		st.Guests = append(st.Guests, Guest{DeviceID: "nGone", Person: "p-gone", Name: "Gone", App: "coach", RemovedAt: &t0})
		if c.ref.Person == "p-kim" {
			st.Guests[3].RemovedAt = &t0
		}
		before := moveScene(true)
		before.Guests = append(before.Guests, st.Guests[len(st.Guests)-1])
		before.Guests[3].RemovedAt = st.Guests[3].RemovedAt
		_, err := st.moveDevice(c.device, c.ref)
		if err == nil || !strings.Contains(err.Error(), c.want) {
			t.Errorf("%s to %+v: %v, want %q", c.device, c.ref, err, c.want)
		}
		if strings.HasPrefix(c.want, "no current") != errors.Is(err, errNoGuestDevice) {
			t.Errorf("%s to %+v: %v is the wrong kind", c.device, c.ref, err)
		}
		if !reflect.DeepEqual(st, before) {
			t.Errorf("%s to %+v changed the records", c.device, c.ref)
		}
	}
}

// parseInviteLink reads either form of the link, as Ovenlight does.
func parseInviteLink(s string) (InviteLink, error) {
	u, err := url.Parse(s)
	var raw string
	switch {
	case err != nil:
	case u.Scheme == "ovenlight" && u.Host == "join":
		raw = u.RawQuery
	case u.Scheme == "https" && u.Host == "ovenlight.app" && u.Path == "/join":
		raw = u.EscapedFragment()
	}
	if raw == "" {
		return InviteLink{}, errors.New("not an Ovenlight invite link")
	}
	q, err := url.ParseQuery(raw)
	if err != nil {
		return InviteLink{}, fmt.Errorf("invite link: %v", err)
	}
	group := q.Get("v") == "2" && q.Get("group") == "1"
	if q.Get("v") != "1" && !group {
		return InviteLink{}, fmt.Errorf("unsupported invite version %q", q.Get("v"))
	}
	l := InviteLink{Control: q.Get("control"), Key: q.Get("key"), Owner: q.Get("owner"), App: q.Get("app"),
		Invite: q.Get("invite"), Host: q.Get("host"), Name: q.Get("name"), To: q.Get("to"), Group: group}
	if l.Control == "" || l.Key == "" || l.App == "" || l.Invite == "" || l.Host == "" {
		return InviteLink{}, errors.New("invite link is missing a field")
	}
	return l, nil
}

// A group joiner's name is refused when it reads as a name or an ID already here: the
// comparison drops what doesn't show, composes, folds case and treats every space alike.
func TestGroupNamesThatReadAlike(t *testing.T) {
	st := sharingState{
		Guests: []Guest{
			{DeviceID: "nEu", Person: "p-eu", Name: "Eugene", App: "coach"},
			{DeviceID: "nZoe", Person: "p-zoe", Name: "Zoë", App: "coach"},
			{DeviceID: "nMa", Person: "p-ma", Name: "Mary Ann", App: "coach"},
		},
		Invites:   []Invite{sentInvite("i-kim", "Kim", "notes", "k-kim")},
		Groups:    []Invite{groupInvite()},
		OwnerName: "Alex Rivera",
	}
	dev := Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: "nNew", DeviceName: "new-phone"}
	for _, name := range []string{
		"Eugene️", "Eu͏gene", "Eugeneㅤ", "ᅟEugene", "Eugeᅠne", "Eugeneﾠ", "EUGENE",
		"Mary Ann", "Mary  Ann", " Mary Ann ", "Zoë", "zoË",
		"Eu\u200bgene", "Zoe\u200b\u0308",
		"alex", "alex rivera", "Alex Rivera",
		"g1", "i-kim", "p-eu", "P-ZOE", "nMa",
	} {
		var taken errJoinNameTaken
		if _, _, _, err := st.claimInvite(hashKey("key-group"), "coach", shareableApps, dev, t0, name, "Alex"); !errors.As(err, &taken) {
			t.Errorf("%q: %v", name, err)
		}
	}
	// What's kept is the name as typed.
	inv, g, _, err := st.claimInvite(hashKey("key-group"), "coach", shareableApps, dev, t0, "Zoë  Two", "Alex")
	if err != nil || g.Name != "Zoë  Two" || st.counted(*inv).Joined != 1 {
		t.Errorf("Zoë Two: %+v %v", g, err)
	}
}

// A group invite whose places are taken refuses another device, though a failed save
// left its state open.
func TestFullGroupInviteRefusesWhateverItsState(t *testing.T) {
	st := sharingState{Groups: []Invite{groupInvite()}}
	for i := range groupInviteDevices {
		st.Guests = append(st.Guests, Guest{DeviceID: fmt.Sprint("n", i), Person: fmt.Sprint("p", i), Name: fmt.Sprint("Guest ", i), App: "coach", InviteID: "g1"})
	}
	dev := Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: "nLate", DeviceName: "late"}
	if _, _, _, err := st.claimInvite(hashKey("key-group"), "coach", shareableApps, dev, t0, "Late", ""); !errors.Is(err, errInviteUsed) {
		t.Errorf("an eleventh device: %v", err)
	}
}

// Inviting someone under a name a group joiner typed says whose it is, and doesn't make
// choosing them the obvious fix.
func TestNameTakenThroughAGroupLink(t *testing.T) {
	st := sharingState{Groups: []Invite{groupInvite()}, Guests: []Guest{{DeviceID: "nMal", Person: "p-mal", Name: "Mom", App: "coach", InviteID: "g1"}},
		Invites: []Invite{sentInvite("i-kim", "Kim", "notes", "k-kim")}, SelfNamed: map[string]selfNaming{"p-mal": {Link: "g1", At: t0}}}
	_, _, err := st.resolvePerson(guestRef{To: "mom"})
	if err == nil || !strings.Contains(err.Error(), `group link "Family chat" (g1)`) || !strings.HasPrefix(err.Error(), `"Mom" is the name someone typed`) {
		t.Errorf("Mom: %v", err)
	}
	if _, _, err := st.resolvePerson(guestRef{To: "Kim"}); err == nil || !strings.Contains(err.Error(), "is already the name of someone you share with") {
		t.Errorf("Kim: %v", err)
	}
}

// Only someone a group claim made named themselves: not someone the owner named whose phone
// then joined through a group link, as them. The mark holds through a rename.
func TestNamedThemselves(t *testing.T) {
	st := sharingState{Groups: []Invite{groupInvite()}, Invites: []Invite{sentInvite("i-kim", "Kim", "notes", "k-kim")}}
	kim := Identity{Tagged: true, Tags: []string{guestTag, policy.GuestTag("notes")}, DeviceID: "nKim", DeviceName: "kim-iphone"}
	mom := Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: "nMal", DeviceName: "mal-iphone"}
	for _, c := range []struct {
		who            Identity
		key, via, name string
	}{{kim, "k-kim", "notes", ""}, {kim, "key-group", "coach", ""}, {mom, "key-group", "coach", "Mom"}} {
		if _, _, _, err := st.claimInvite(hashKey(c.key), c.via, shareableApps, c.who, t0.Add(time.Hour), c.name, "Alex"); err != nil {
			t.Fatalf("%s with %s: %v", c.who.DeviceID, c.key, err)
		}
	}
	if g := st.Guests[1]; g.Person != "p-kim" || g.InviteID != "g1" {
		t.Fatalf("Kim's phone on the group link: %+v", g)
	}
	momID := st.Guests[2].Person
	if link, at, ok := st.namedThemselves(momID); !ok || link == nil || link.ID != "g1" || !at.Equal(t0.Add(time.Hour)) {
		t.Errorf("Mom: %v %v %v", link, at, ok)
	}
	if _, _, ok := st.namedThemselves("p-kim"); ok {
		t.Error("Kim, whom the owner named, named themselves")
	}
	if err := st.nameTakenBy("kim"); err.group != nil {
		t.Errorf("Kim: %v", err)
	}
	if err := st.nameTakenBy("mom"); err.group == nil || err.group.ID != "g1" {
		t.Errorf("Mom: %v", err)
	}
	if _, err := st.moveDevice("nMal", guestRef{To: "Mother"}); err != nil {
		t.Fatal(err)
	}
	if _, _, ok := st.namedThemselves(momID); !ok || st.Guests[2].Person != momID {
		t.Error("renamed, Mom no longer named themselves")
	}
}

// A sharing.json written without the marks, as an older connector writes it, loads with
// them read from the records: Mom's first record is her group claim; Kim's and Quinn's
// are their invites, though a group link's records are theirs since.
func TestSelfNamedFilledInForOlderFiles(t *testing.T) {
	dir := t.TempDir()
	path := sharingPath(dir)
	st := sharingState{
		Invites: []Invite{sentInvite("i-kim", "Kim", "notes", "k-kim"), sentInvite("i-q", "Quinn", "notes", "k-q")},
		Guests: []Guest{
			{DeviceID: "nMal", Person: "p-mal", Name: "Mom", App: "coach", InviteID: "g1", ClaimedAt: t0},
			{DeviceID: "nKim", Person: "p-kim", Name: "Kim", App: "notes", InviteID: "i-kim", ClaimedAt: t0.Add(time.Hour)},
			{DeviceID: "nKim", Person: "p-kim", Name: "Kim", App: "coach", InviteID: "g1", ClaimedAt: t0.Add(2 * time.Hour)},
			{DeviceID: "nQ", Person: "p-q", Name: "Quinn", App: "notes", InviteID: "i-q", ClaimedAt: t0.Add(3 * time.Hour)},
			{DeviceID: "nStranger", Person: "p-q", Name: "Quinn", App: "coach", InviteID: "g1", ClaimedAt: t0.Add(4 * time.Hour)}, // moved onto Quinn
		},
	}
	data, err := json.Marshal(st)
	if err != nil {
		t.Fatal(err)
	}
	var file map[string]any
	json.Unmarshal(data, &file)
	delete(file, "selfNamed")
	data, _ = json.Marshal(file)
	groups, _ := json.Marshal(groupsFile{Groups: []Invite{groupInvite()}})
	if err := os.WriteFile(path, data, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(groupsPath(path), groups, 0o600); err != nil {
		t.Fatal(err)
	}
	loaded, err := loadSharingState(path)
	if want := map[string]selfNaming{"p-mal": {Link: "g1", At: t0}}; err != nil || !reflect.DeepEqual(loaded.SelfNamed, want) {
		t.Errorf("loaded %v %v, want %v", loaded.SelfNamed, err, want)
	}
}

// A device moved onto someone, as the owner confirmed, doesn't make them self-named after
// a restart, though their first record is now its group claim: the marks are filled in
// only for a file without them.
func TestMoveOntoSomeoneLeavesThemOwnerNamedAfterARestart(t *testing.T) {
	dir := t.TempDir()
	sh, err := openSharing(dir, stateRoot(t, dir))
	if err != nil {
		t.Fatal(err)
	}
	sh.st.Groups = []Invite{groupInvite()}
	sh.st.Invites = []Invite{sentInvite("i-q", "Quinn", "coach", "k-q")}
	mom := Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: "nMal", DeviceName: "mal-iphone"}
	quinn := Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: "nQ", DeviceName: "quinn-iphone"}
	if _, _, _, err := sh.st.claimInvite(hashKey("key-group"), "coach", shareableApps, mom, t0, "Mom", "Alex"); err != nil {
		t.Fatal(err)
	}
	if _, _, _, err := sh.st.claimInvite(hashKey("k-q"), "coach", shareableApps, quinn, t0.Add(time.Hour), "", "Alex"); err != nil {
		t.Fatal(err)
	}
	momID := sh.st.Guests[0].Person
	if _, err := sh.st.moveDevice("nMal", guestRef{Person: "p-quinn", Confirm: "p-quinn"}); err != nil {
		t.Fatal(err)
	}
	if err := sh.saveLocked(); err != nil {
		t.Fatal(err)
	}
	var saved struct {
		SelfNamed map[string]selfNaming `json:"selfNamed"`
	}
	if data, _ := os.ReadFile(sharingPath(dir)); json.Unmarshal(data, &saved) != nil || len(saved.SelfNamed) != 1 || saved.SelfNamed[momID].Link != "g1" {
		t.Errorf("saved without the marks: %s", data)
	}
	st, err := loadSharingState(sharingPath(dir))
	if err != nil || st.Guests[0].Person != "p-quinn" {
		t.Fatalf("%+v %v", st.Guests, err)
	}
	if _, _, ok := st.namedThemselves("p-quinn"); ok {
		t.Error("Quinn named themselves after a restart")
	}
	if _, _, ok := st.namedThemselves(momID); !ok {
		t.Error("Mom's ID lost its mark")
	}
}

// selfNamedScene has Mom, who named herself on the Family chat link, then Quinn and Annie,
// whom the owner invited, each with a phone.
func selfNamedScene(t *testing.T) (st sharingState, mom string) {
	t.Helper()
	st = sharingState{Groups: []Invite{groupInvite()}, Invites: []Invite{sentInvite("i-q", "Quinn", "coach", "k-q"), sentInvite("i-a", "Annie", "coach", "k-a")}}
	for _, c := range []struct{ device, key, name string }{{"nMal", "key-group", "Mom"}, {"nQ", "k-q", ""}, {"nA", "k-a", ""}} {
		who := Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: c.device, DeviceName: c.device}
		if _, _, _, err := st.claimInvite(hashKey(c.key), "coach", shareableApps, who, t0, c.name, "Alex"); err != nil {
			t.Fatal(err)
		}
	}
	return st, st.Guests[0].Person
}

// An invite for someone who named themselves on a group link, by ID or by name, goes ahead
// only with that ID in confirm.
func TestInviteForSelfNamedNeedsAConfirm(t *testing.T) {
	st, mom := selfNamedScene(t)
	for _, c := range []struct {
		ref     guestRef
		refused bool
	}{
		{guestRef{Person: mom}, true},
		{guestRef{To: "mom", Existing: true}, true},
		{guestRef{Person: mom, Confirm: "p-quinn"}, true},
		{guestRef{To: "mom", Existing: true, Confirm: "p-quinn"}, true},
		{guestRef{Person: mom, Confirm: mom}, false},
		{guestRef{To: "MOM", Existing: true, Confirm: mom}, false},
		{guestRef{Person: "p-quinn"}, false},
		{guestRef{To: "Ann Two"}, false},
	} {
		person, _, err := st.resolvePerson(c.ref)
		if err == nil {
			err = st.refuseSelfNamed(person, "", c.ref)
		}
		var self errSelfNamed
		if errors.As(err, &self) != c.refused || !c.refused && err != nil ||
			c.refused && (self.confirm != mom || self.name != "Mom" || self.link != "Family chat" || !self.at.Equal(t0) || self.move) {
			t.Errorf("%+v: %#v", c.ref, err)
		}
	}
}

// A move onto someone who named themselves, or of their device onto someone else, needs the
// owner to confirm by ID the person the device goes to, and is undone otherwise; a move to
// someone new, a rename for a device that is its person's only one, needs none.
func TestMoveWithSelfNamedNeedsAConfirm(t *testing.T) {
	for _, c := range []struct {
		device  string
		ref     func(mom string) guestRef
		refused string // "onto" or "from" Mom, or ""
	}{
		{"nA", func(mom string) guestRef { return guestRef{Person: mom} }, "onto"},
		{"nA", func(string) guestRef { return guestRef{To: "mom", Existing: true} }, "onto"},
		{"nA", func(mom string) guestRef { return guestRef{Person: mom, Confirm: "p-annie"} }, "onto"},
		{"nMal", func(string) guestRef { return guestRef{Person: "p-quinn"} }, "from"},
		{"nMal", func(string) guestRef { return guestRef{To: "quinn", Existing: true} }, "from"},
		{"nMal", func(mom string) guestRef { return guestRef{Person: "p-quinn", Confirm: mom} }, "from"},
		{"nA", func(mom string) guestRef { return guestRef{Person: mom, Confirm: mom} }, ""},
		{"nMal", func(string) guestRef { return guestRef{To: "Quinn", Existing: true, Confirm: "p-quinn"} }, ""},
		{"nMal", func(string) guestRef { return guestRef{To: "Mother"} }, ""},
		{"nA", func(string) guestRef { return guestRef{To: "Ann Two"} }, ""},
	} {
		st, mom := selfNamedScene(t)
		ref := c.ref(mom)
		before := st.clone()
		_, err := st.moveDevice(c.device, ref)
		var self errSelfNamed
		switch refused := errors.As(err, &self); {
		case refused != (c.refused != ""), !refused && err != nil:
			t.Errorf("%s to %+v: %v", c.device, ref, err)
		case !refused:
		case !self.move || self.from != (c.refused == "from") || self.name != "Mom" || self.confirm != map[string]string{"onto": mom, "from": "p-quinn"}[c.refused]:
			t.Errorf("%s to %+v: %#v", c.device, ref, err)
		case !reflect.DeepEqual(st, before):
			t.Errorf("%s to %+v changed the records", c.device, ref)
		}
		if _, _, ok := st.namedThemselves("p-quinn"); ok {
			t.Errorf("%s to %+v: Quinn named themselves", c.device, ref)
		}
	}
}

// The refusals a 1.1.0 phone shows as they are fit its 1000 bytes with the longest name
// there can be (64 characters, each 10 bytes quoted), as they leave the group label out.
func TestSelfNamedRefusalFitsAPhone(t *testing.T) {
	worst := strings.Repeat("\U000F0000", 64)
	if _, err := validGuestName(worst); err != nil || len(fmt.Sprintf("%q", worst)) != 642 || len(worst) != 256 {
		t.Fatalf("not the worst name: %v", err)
	}
	for _, e := range []errSelfNamed{{}, {move: true}, {move: true, from: true}} {
		e.name, e.link, e.confirm, e.at = worst, worst, "0123456789", time.Date(2026, 12, 30, 12, 0, 0, 0, time.UTC)
		if msg := e.Error(); len(msg) > 1000 {
			t.Errorf("%d bytes: %s", len(msg), msg)
		}
	}
}

// The refusals no other test reads whole, as the words were pinned: a terminal's names the
// group link by its label, or as a group link once its record is gone, and a phone's
// leaves the label out.
func TestSelfNamedRefusalsReadAsPinned(t *testing.T) {
	for _, c := range []struct {
		name string
		e    errSelfNamed
		want string
	}{
		{"the terminal's, of their device", errSelfNamed{link: "Family chat", terminal: true, move: true, from: true}, `"Mom" joined through the group link "Family chat" on 28 Sep 2026 and typed their own name there. This is their device, so it may not belong to the person you chose. Moving it makes its user that person, with their data, in every app. The person you chose has the ID p1`},
		{"the terminal's, once the link's record is gone", errSelfNamed{terminal: true}, `"Mom" joined through a group link on 28 Sep 2026 and typed their own name there. An invite for them makes whoever opens it that same person, with their data, in every app. To invite someone else, use --to with a name that tells them apart. Their person ID is p1`},
		{"the phone's, onto them", errSelfNamed{link: "Family chat", move: true}, `"Mom" joined through a group link on 28 Sep 2026 and typed their own name there. Moving this device onto them makes its user that same person, with their data, in every app. To move it to someone new, use a name that tells them apart. If it's who you mean, run the move in a terminal on your computer.`},
		{"the phone's, of their device", errSelfNamed{link: "Family chat", move: true, from: true}, `"Mom" joined through a group link on 28 Sep 2026 and typed their own name there. This is their device, so it may not belong to the person you chose. Moving it makes its user that person, with their data, in every app. If it's who you mean, run the move in a terminal on your computer.`},
	} {
		c.e.confirm, c.e.name, c.e.at = "p1", "Mom", time.Date(2026, 9, 28, 12, 0, 0, 0, time.Local)
		if got := c.e.Error(); got != c.want {
			t.Errorf("%s:\n got %s\nwant %s", c.name, got, c.want)
		}
	}
}

// The QR code draws only with the 256-color cube's black (16) and white (231), which a
// terminal theme leaves alone, and resets after each row: never with the sixteen basic
// colors a theme remaps, which can leave the code grey on grey.
func TestQRDrawsWithTheCubesBlackAndWhite(t *testing.T) {
	var buf bytes.Buffer
	if err := writeQR(&buf, joinPage+"#v=2&key=k"); err != nil {
		t.Fatal(err)
	}
	out := buf.String()
	seen := map[string]int{}
	for _, m := range regexp.MustCompile("\x1b\\[([0-9;]*)m").FindAllStringSubmatch(out, -1) {
		seen[m[1]]++
	}
	allowed := map[string]bool{"0": true}
	for _, fg := range []string{"38;5;16", "38;5;231"} {
		for _, bg := range []string{"48;5;16", "48;5;231"} {
			allowed[fg+";"+bg] = true
		}
	}
	for code := range seen {
		if !allowed[code] {
			t.Errorf("draws with \\x1b[%sm", code)
		}
	}
	if seen["0"] == 0 || seen["38;5;16;48;5;16"] == 0 || seen["38;5;231;48;5;231"] == 0 {
		t.Errorf("no reset, or no all-black or all-white cell: %v", seen)
	}
}
