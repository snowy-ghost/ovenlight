package main

import (
	"cmp"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
	"golang.org/x/text/unicode/norm"
)

// Invite states.
const (
	inviteSent     = "sent" // key minted, link handed to the owner
	inviteClaimed  = "claimed"
	inviteExpired  = "expired"
	inviteCanceled = "canceled"
)

const (
	inviteTTL           = 7 * 24 * time.Hour  // key lifetime
	reviewInviteTTL     = 90 * 24 * time.Hour // a review invite's key: a store's review may come weeks later; Tailscale's maximum
	reviewInviteDevices = 10                  // how many devices a review invite admits: a store may review on several
	groupInviteTTL      = 3 * 24 * time.Hour  // a group invite's key: a link in a group chat is seen by everyone in it
	groupInviteDevices  = 10                  // how many devices a group invite admits, each as whoever joins on it
	maxNameTaken        = 3                   // name_taken answers a device gets on a group invite before it is refused it
	claimGrace          = time.Hour           // a device that joined just before expiry may still claim
	reconcileEvery      = 3 * time.Minute
	relistAfter         = reconcileEvery / 2 // a list lacking a device counts again only this long after the first: lists seconds apart may show one glitch twice
	policyEvery         = time.Hour          // how often the guest sync rechecks the tailnet policy (see checkPolicy)
	appKeyTTL           = 10 * time.Minute
	defaultControl      = "https://controlplane.tailscale.com"
	sharingFileName     = "sharing.json"
	groupsFileName      = "groups.json"
	// strayAfter is how long a guest device may stay unclaimed, counted while this
	// computer is awake to answer, before it counts against an open group link: Ovenlight
	// claims within seconds of joining and retries for 25, so one silent for minutes
	// didn't join through it (see reconcile).
	strayAfter = 5 * time.Minute
)

// Invite is one offer to share one app with one person. The auth key itself is never
// stored, only its SHA-256, which the claim step matches.
type Invite struct {
	ID          string    `json:"id"`
	To          string    `json:"to"`
	Person      string    `json:"person"` // who the invite admits; see Guest.Person
	App         string    `json:"app"`
	State       string    `json:"state"`
	RequestedBy string    `json:"requestedBy"` // terminal or ovenlight
	Created     time.Time `json:"created"`
	Expires     time.Time `json:"expires"`
	KeyID       string    `json:"keyId,omitempty"` // cleared once the key is deleted in the tailnet (or found gone)
	KeyHash     string    `json:"keyHash,omitempty"`
	// Review marks an invite for an app store's review: its key lasts reviewInviteTTL.
	Review bool `json:"review,omitempty"`
	// Reusable is whether the key is, as review invites' keys are since 1.0.7: the invite
	// then admits up to reviewInviteDevices devices of its person. 1.0.6 minted review
	// invites with single-use keys, so those still close at their first claim.
	Reusable bool `json:"reusable,omitempty"`
	// Group marks an invite for a group chat, kept in groups.json apart from the personal
	// ones, so an older connector never takes it for one: To is the owner's label for the
	// group, it has no Person, and its reusable key admits up to groupInviteDevices
	// devices for groupInviteTTL, each as its own person (see claimInvite). Joined counts
	// them on a copy as it is shown (see counted), never in the files, where it could lag
	// the guests. CanceledWhy says why the connector canceled it itself (see reconcile and revoke).
	Group       bool   `json:"group,omitempty"`
	Joined      int    `json:"joined,omitempty"`
	CanceledWhy string `json:"canceledWhy,omitempty"`
	// ClaimedBy and ClaimedAt are the device and time of the claim that used the invite
	// up: its only one, or a review invite's last. Each device's claim is in its Guest.
	ClaimedBy string     `json:"claimedBy,omitempty"` // device ID
	ClaimedAt *time.Time `json:"claimedAt,omitempty"`
	// Devices are the person's devices in the tailnet for another app when the invite was
	// made, given this app's guest tag (even one the owner removed from this app) so
	// Ovenlight can reuse them to claim it, while they stay the person's. Devices of theirs
	// that join later reach it through guestTags.
	Devices []string `json:"devices,omitempty"`
	// Left are the devices moved to someone else since, whose tag from this invite goes
	// (see strayTags).
	Left []string `json:"left,omitempty"`
	// Signed is whether the invite's link carried the signing key (Link.Sign), so the phone
	// looks for a starter copy: the mailbox builds starters for these invites only. It is
	// saved by ID in groups.json, which an older connector never rewrites.
	Signed bool `json:"-"`
	// Host is the app node's name the link carries, as shareableApp read it for the link:
	// the only name a phone opens the invite's starter at, so the only one it's built at.
	Host string `json:"host,omitempty"`
}

// Guest is one person's device admitted to one app.
type Guest struct {
	DeviceID string `json:"deviceId"`
	// Person is who the device belongs to, assigned by the connector when the owner first
	// invites them: every device and app of theirs shares it, and apps see it as the
	// user's ID. The name is only a label.
	Person     string     `json:"person"`
	Name       string     `json:"name"`
	App        string     `json:"app"`
	DeviceName string     `json:"deviceName"`
	InviteID   string     `json:"inviteId"`
	ClaimedAt  time.Time  `json:"claimedAt"`
	RemovedAt  *time.Time `json:"removedAt,omitempty"`
	RemovedWhy string     `json:"removedWhy,omitempty"`
	DeviceGone bool       `json:"deviceGone,omitempty"` // no longer in the tailnet
	// MovedFrom are the older review invites the device claimed before a newer one took it
	// over (see claimInvite): it keeps its place on each, and may claim each again.
	MovedFrom []string `json:"movedFrom,omitempty"`
	// LastOpened is the day the device last used the app from Ovenlight, as 2006-01-02 on
	// this computer's calendar: a page of it loaded, or one already open made a request
	// (noteOpened). A date, not a time, so a phone in another time zone reads the same day.
	LastOpened string `json:"lastOpened,omitempty"`
	// Review is a device that joined through a review invite, which can't be moved: the
	// guest list sets it from the invite.
	Review bool `json:"-"`
}

func (g Guest) Active() bool { return g.RemovedAt == nil }

// UserID is the stable identifier apps see in Ovenlight-User-Id: one per person, on every
// device of theirs.
func (g Guest) UserID() string { return "guest:" + g.Person }

// Feedback is a note, and maybe a screenshot, sent from Ovenlight about an app.
type Feedback struct {
	ID              string    `json:"id"`
	At              time.Time `json:"at"`
	App             string    `json:"app"`
	From            string    `json:"from"`
	Role            string    `json:"role"`
	UserID          string    `json:"userId"`
	Device          string    `json:"device"`             // the device's name
	DeviceID        string    `json:"deviceId,omitempty"` // its tailnet ID, so a guest's moves with the device (moveDevice)
	PageURL         string    `json:"pageUrl,omitempty"`
	Note            string    `json:"note"`
	Screenshot      string    `json:"screenshot,omitempty"` // file name under <state>/feedback
	ScreenshotBytes int       `json:"screenshotBytes,omitempty"`
}

type sharingState struct {
	Invites  []Invite   `json:"invites"`
	Guests   []Guest    `json:"guests"`
	Feedback []Feedback `json:"feedback"`
	// OwnerName is the display name apps were last shown for the owner, from Tailscale,
	// which no one joining with a group invite may take (see noteOwnerName).
	OwnerName string `json:"ownerName,omitempty"`
	// OpenedSince is when the connector began noting when guests open apps. A guest who
	// joined before then and has no LastOpened hasn't opened the app since.
	OpenedSince time.Time `json:"openedSince,omitzero"`
	// Groups are the group invites, saved in groups.json.
	Groups []Invite `json:"-"`
	// SelfNamed are the people who named themselves: each person ID a group claim made for
	// a device that was no one's, under the name its user typed (see namedThemselves). It is
	// always saved, empty or not, so a file without it is one an older connector wrote,
	// which load fills in from the records once (see selfNamedFromRecords).
	SelfNamed map[string]selfNaming `json:"selfNamed"`
	// Strip is the devices taken off everything, each with when, whose tags in the tailnet
	// haven't followed yet: until they do (see retagIn), no tag of theirs is a stray.
	Strip map[string]time.Time `json:"strip,omitempty"`
	// unclaimedSince is when the sync first saw each unclaimed guest device, on the
	// monotonic clock, so time asleep doesn't count (see reconcile).
	unclaimedSince map[string]time.Time
	// missed is when the sync fetched the first of the lists in a row that lack each active
	// guest's device, kept in memory: a restart forgets it, which only waits for one more
	// list (see reconcile).
	missed map[string]time.Time
}

// selfNaming is how someone named themselves: on the group link with this ID, at this time.
type selfNaming struct {
	Link string    `json:"link"`
	At   time.Time `json:"at"`
}

// groupsFile is groups.json.
type groupsFile struct {
	Groups []Invite `json:"groups"`
	Signed []string `json:"signed,omitempty"` // the personal invites that are Signed
}

func groupsPath(sharingPath string) string {
	return filepath.Join(filepath.Dir(sharingPath), groupsFileName)
}

// sharing is the daemon's record of invites, guests and feedback, saved in
// <state>/sharing.json after every change.
type sharing struct {
	mu   sync.Mutex
	path string
	st   sharingState

	unclaimed []tsapi.Device // guest devices in the tailnet that claimed nothing, as of lastSync
	tagged    *taggedDevices // as of lastSync, nil before the first
	lastSync  time.Time
	syncErr   string
	// tokenExpires is when the stored API access token expires, as the last sync read it
	// (see tsapi.Client.TokenExpires), zero when unknown.
	tokenExpires time.Time
	unsaved      bool // the state changed since the last save, which failed or left it to the sync
	// nameTaken counts the name_taken answers each device had on each group invite,
	// keyed by invite ID and device ID, and each invite's in all under device ID "", so
	// a group link can't be asked about names without end. Memory is enough: a restart
	// lets a few more.
	nameTaken map[[2]string]int
	// pushMissed is when the sync fetched the first of the lists in a row that lack the
	// device of each registration, keyed by app and device, kept in memory: a restart
	// waits for one more list.
	pushMissed map[[2]string]time.Time
	// vouched is when the tailnet last vouched for each device as each app's guest since
	// this start, by app and device: a device list that held it with the app's guest tag,
	// the app node's network map that held it unexpired, or a request it made to the app's
	// node. lacked is when the latest list that lacked it so was fetched. The state files
	// may be restored from before a guest's removal from an app, so nothing of an app goes to
	// a guest device the tailnet hasn't vouched for as its guest since then (see doubted).
	// keyed is the open invites whose key the tailnet showed since this start, the only ones
	// a starter goes to.
	vouched, lacked map[[2]string]time.Time
	keyed           map[string]bool
	// mapMissed is when a read of each app node's map first lacked each of its guests'
	// devices, of the reads in a row that did, by the time since boot (see leftMaps), and
	// away the devices a read relistAfter or more later lacked too (see mapRead). Only a read
	// that holds the device again clears them, a removed guest's too, so a guest invited
	// again on the device is away, or away at the first read lacking it, until one holds it:
	// a list or a request vouches for it as before, but the map is what its phone reaches the
	// app through.
	mapMissed map[[2]string]time.Time
	away      map[[2]string]bool
	// policyRisks is what the last check of the tailnet policy that could read it found, and
	// policyErr why the last check couldn't (see checkPolicy). policyRead is when the policy
	// behind the answer held was fetched, zero when nothing was checked: an older answer is
	// ignored.
	policyRisks policyFindings
	policyRead  time.Time
	policyErr   string
	now         func() time.Time // the clock the guest list and the sync go by
}

func sharingPath(stateDir string) string { return filepath.Join(stateDir, sharingFileName) }

// feedbackFolder is the feedback folder's name in the state folder.
const feedbackFolder = "feedback"

func feedbackDir(stateDir string) string { return filepath.Join(stateDir, feedbackFolder) }

// loadSharingState reads the file at path and groups.json beside it. A missing file is
// empty; a damaged one is an error, never silently empty, because that would forget who
// was removed.
func loadSharingState(path string) (sharingState, error) {
	var st sharingState
	var groups groupsFile
	for _, f := range []struct {
		path string
		v    any
		lost string
	}{{path, &st, "your guests can't open your apps until you invite each of them again"},
		{groupsPath(path), &groups, "your group links are forgotten"}} {
		data, err := jsonfile.ReadFile(f.path)
		if errors.Is(err, fs.ErrNotExist) {
			continue
		}
		if err != nil {
			return st, err
		}
		if err := json.Unmarshal(data, f.v); err != nil {
			return st, fmt.Errorf("%s is damaged (%v). Put back a copy from a backup, then restart. If you move it aside instead, %s", f.path, err, f.lost)
		}
	}
	st.Groups = groups.Groups
	if st.SelfNamed == nil { // written without it, by an older connector or one put back since
		st.SelfNamed = st.selfNamedFromRecords()
	}
	st.closeRejoinable() // a crash between the two saves left a link a revoke closed open
	for i := range st.Invites {
		st.Invites[i].Signed = slices.Contains(groups.Signed, st.Invites[i].ID)
	}
	return st, nil
}

// openSharing reads the state in stateDir, which root is opened on.
func openSharing(stateDir string, root *os.Root) (*sharing, error) {
	st, err := loadSharingState(sharingPath(stateDir))
	if err != nil {
		return nil, err
	}
	if _, err := os.Stat(sharingPath(stateDir)); err == nil {
		sweepScreenshots(root, &st) // with no records read, nothing marks a screenshot stray
	}
	sh := &sharing{path: sharingPath(stateDir), st: st, now: time.Now}
	if st.OpenedSince.IsZero() {
		// Saved with the first sync when there are guests to note, else with the first change.
		sh.st.OpenedSince, sh.unsaved = time.Now(), len(st.Guests) > 0
	}
	return sh, nil
}

// saveSharing is jsonfile.Save, which tests replace to fail a write.
var saveSharing = jsonfile.Save

// saveLocked writes the state atomically, readable only by the owner: the guests first,
// whose records are what a group invite's places are counted from.
func (sh *sharing) saveLocked() error {
	err := saveSharing(sh.path, sh.st)
	if err == nil {
		f := groupsFile{Groups: append([]Invite{}, sh.st.Groups...)}
		for _, inv := range sh.st.Invites {
			if inv.Signed {
				f.Signed = append(f.Signed, inv.ID)
			}
		}
		err = saveSharing(groupsPath(sh.path), f)
	}
	sh.unsaved = err != nil // the next sync tries again (see saveUnsaved)
	return err
}

// noteOpened records that the device used the app, to the day: the owner sees no more.
// Only the sync saves it, or any other change, so a busy app doesn't rewrite the file on
// every request.
func (sh *sharing) noteOpened(deviceID, app string, now time.Time) {
	day := now.Format(time.DateOnly)
	sh.mu.Lock()
	defer sh.mu.Unlock()
	if g := sh.st.activeGuest(deviceID, app); g != nil && g.LastOpened < day {
		g.LastOpened, sh.unsaved = day, true
	}
}

// saveUnsaved saves what the last save missed: a change whose save failed, such as a
// removal, and the days noteOpened changed.
func (sh *sharing) saveUnsaved() error {
	sh.mu.Lock()
	defer sh.mu.Unlock()
	if !sh.unsaved {
		return nil
	}
	return sh.saveLocked()
}

// vouch notes that the tailnet vouched for each device as app's guest at at (see vouched).
func (sh *sharing) vouch(at time.Time, app string, devices ...string) (freed bool) {
	sh.mu.Lock()
	defer sh.mu.Unlock()
	return sh.vouchLocked(at, app, devices...)
}

// vouchLocked notes that the tailnet vouched for the devices as app's guests at, and
// reports whether one was doubted until now, for which the mailbox has work.
func (sh *sharing) vouchLocked(at time.Time, app string, devices ...string) (freed bool) {
	if sh.vouched == nil {
		sh.vouched = map[[2]string]time.Time{}
	}
	for _, id := range devices {
		key := [2]string{app, id}
		if was := sh.vouched[key]; id != "" && at.After(was) {
			freed = freed || !was.After(sh.lacked[key]) && at.After(sh.lacked[key])
			sh.vouched[key] = at
		}
	}
	return freed
}

// mapRead notes a read, at at, of app's node map, which held the devices in held unexpired:
// they're vouched for, and each other guest device of the app is absent once a read
// relistAfter or more after the first in a row that lacked it lacks it too. It reports
// whether a device was freed or newly absent, for which the mailbox has work.
func (sh *sharing) mapRead(at time.Time, app string, held []string) (changed bool) {
	sh.mu.Lock()
	defer sh.mu.Unlock()
	changed = sh.vouchLocked(sh.now(), app, held...)
	if sh.mapMissed == nil {
		sh.mapMissed, sh.away = map[[2]string]time.Time{}, map[[2]string]bool{}
	}
	for _, g := range sh.st.Guests {
		key := [2]string{app, g.DeviceID}
		first, missed := sh.mapMissed[key]
		switch {
		case g.App != app:
		case slices.Contains(held, g.DeviceID):
			changed = changed || sh.away[key]
			delete(sh.mapMissed, key)
			delete(sh.away, key)
		case !g.Active() || sh.away[key]:
		case !missed:
			sh.mapMissed[key] = at
		case at.Sub(first) >= relistAfter:
			sh.away[key], changed = true, true
		}
	}
	return changed
}

// absent is whether the app node's map found the device absent as app's guest (see mapRead).
func (sh *sharing) absent(app, device string) bool {
	sh.mu.Lock()
	defer sh.mu.Unlock()
	return sh.away[[2]string{app, device}]
}

// awayGuest is a guest whose device is absent from its app's node map (see mapRead).
type awayGuest struct {
	Name       string `json:"name"`
	DeviceName string `json:"deviceName"`
	App        string `json:"app"`
	DeviceID   string `json:"deviceId"`
}

// awayLocked is the guests whose devices are absent from their apps' node maps (see
// mapRead): they get nothing of the app, but stay guests until a guest sync or a revoke
// removes them. guests, status and doctor's guests-away check warn of them (see
// awayWarning).
func (sh *sharing) awayLocked() []awayGuest {
	var away []awayGuest
	for _, g := range sh.st.Guests {
		if g.Active() && sh.away[[2]string{g.App, g.DeviceID}] {
			away = append(away, awayGuest{g.Name, g.DeviceName, g.App, g.DeviceID})
		}
	}
	return away
}

// awayWarning tells the owner of the away guests, with each name a guest or their device
// chose put through name, which fences it.
func awayWarning(away []awayGuest, name func(string) string) string {
	items := make([]string, len(away))
	for i, g := range away {
		items[i] = fmt.Sprintf("%s (%s, %s, device ID %s)", name(g.Name), name(g.DeviceName), g.App, g.DeviceID)
	}
	return "these guests get nothing of their app while its node can't see their device: " + strings.Join(items, ", ") + ". Check each device in the Tailscale admin console (Machines). If it's gone, or its key expired (as when the guest leaves or signs out), run `ovenlight revoke <device ID>`, which takes back only that device. If your tailnet policy keeps it from the app, put that right and the guest gets the app again"
}

// keyLocked notes that the tailnet showed the invite's key since this start (see keyed).
func (sh *sharing) keyLocked(invite string) {
	if sh.keyed == nil {
		sh.keyed = map[string]bool{}
	}
	sh.keyed[invite] = true
}

// doubted is whether the tailnet hasn't vouched for the device as app's guest since this
// start, or not since the latest list that lacked it so, or the app node's map finds it
// absent: the guest's copies and notifications of the app wait, and revocations still go,
// until it vouches again or the next list removes the guest.
func (sh *sharing) doubted(app, device string) bool {
	sh.mu.Lock()
	defer sh.mu.Unlock()
	key := [2]string{app, device}
	at, ok := sh.vouched[key]
	return !ok || !at.After(sh.lacked[key]) || sh.away[key]
}

// guestFor returns a copy of the active guest record for this device and app.
func (sh *sharing) guestFor(deviceID, app string) *Guest {
	sh.mu.Lock()
	defer sh.mu.Unlock()
	if g := sh.st.activeGuest(deviceID, app); g != nil {
		c := *g
		return &c
	}
	return nil
}

// removedAt is when the device's latest guest record for the app was removed, zero if it
// has none or one is active.
func (sh *sharing) removedAt(deviceID, app string) time.Time {
	sh.mu.Lock()
	defer sh.mu.Unlock()
	var last time.Time
	for _, g := range sh.st.Guests {
		if g.DeviceID != deviceID || g.App != app {
			continue
		}
		if g.Active() {
			return time.Time{}
		}
		if g.RemovedAt.After(last) {
			last = *g.RemovedAt
		}
	}
	return last
}

// removalOnRecord is sharingState.removalOnRecord, taking sh.mu.
func (sh *sharing) removalOnRecord(deviceID, app string) bool {
	sh.mu.Lock()
	defer sh.mu.Unlock()
	return sh.st.removalOnRecord(deviceID, app)
}

// ---------- pure state changes (unit-tested) ----------

func hashKey(key string) string {
	sum := sha256.Sum256([]byte(key))
	return hex.EncodeToString(sum[:])
}

func newID() string {
	b := make([]byte, 5)
	rand.Read(b)
	return hex.EncodeToString(b)
}

func (st *sharingState) activeGuest(deviceID, app string) *Guest {
	for i := range st.Guests {
		g := &st.Guests[i]
		if g.Active() && g.DeviceID == deviceID && g.App == app {
			return g
		}
	}
	return nil
}

// removalOnRecord reports whether the device was the app's guest and was removed, for
// whatever reason. A device with no record at all is refused, but nothing says anyone took
// the app from it: the records may be lost, or restored from before it claimed.
func (st *sharingState) removalOnRecord(deviceID, app string) bool {
	return st.activeGuest(deviceID, app) == nil && slices.ContainsFunc(st.Guests, func(g Guest) bool {
		return g.DeviceID == deviceID && g.App == app
	})
}

// invite is the personal or group invite with this ID, or nil.
func (st *sharingState) invite(id string) *Invite {
	return st.findInvite(func(inv Invite) bool { return inv.ID == id })
}

func (st *sharingState) findInvite(match func(Invite) bool) *Invite {
	for _, list := range []*[]Invite{&st.Invites, &st.Groups} {
		if i := slices.IndexFunc(*list, match); i >= 0 {
			return &(*list)[i]
		}
	}
	return nil
}

var (
	errNotInvited = errors.New("not invited")
	errInviteUsed = errors.New("this invite was already used by another device")
	// Ovenlight reads "not invited" as a final refusal.
	errOtherPerson = errors.New("not invited: this device already belongs to another guest")
	// A group invite admits someone new only under the name they typed, and one no one
	// else has (errJoinNameTaken).
	errNeedName = errors.New(`a group invite needs the name of the person joining: send {"key", "name"}`)
)

// errJoinNameTaken refuses a group claim under the name of someone the owner shares with,
// the owner's, or an ID revoke would read first: the phone asks for another.
type errJoinNameTaken struct{ name string }

func (e errJoinNameTaken) Error() string {
	return fmt.Sprintf("%q is taken here; join under another name", e.name)
}

// inviteByKey is the personal or group invite whose key has this hash, or nil.
func (st *sharingState) inviteByKey(keyHash string) *Invite {
	return st.findInvite(func(inv Invite) bool { return inv.KeyHash != "" && inv.KeyHash == keyHash })
}

// claimInvite binds a guest device to the invite whose key it presents, through the node
// of the app via. Only the device that joined with the single-use key can have that key,
// so the key's hash is the proof. A reusable key (a review or group invite's) takes up to
// its places devices before it is used up. Claiming again from the same device is
// harmless; fresh reports a new claim. name is who the device's user says they are, which
// only a group invite reads, and owner the owner's label, which no one joining may take.
//
// The invite's app must be one of apps, the shareable ones. The claim may come through
// another of them that the device holds: Ovenlight reuses a phone's node for the owner's
// next invite, and when that invite names someone new, the node can't reach its app yet.
func (st *sharingState) claimInvite(keyHash, via string, apps []string, caller Identity, now time.Time, name, owner string) (inv *Invite, g *Guest, fresh bool, err error) {
	if caller.DeviceID == "" || !caller.Tagged || !slices.Contains(caller.Tags, policy.GuestTag(via)) {
		return nil, nil, false, errNotInvited
	}
	inv = st.inviteByKey(keyHash)
	if inv == nil || !slices.Contains(apps, inv.App) || (inv.App != via && st.activeGuest(caller.DeviceID, via) == nil) {
		return nil, nil, false, errNotInvited
	}
	app := inv.App
	// A device that claimed this invite and still holds the app may claim again, however
	// the invite ended since: a retry after an answer that never arrived.
	if g := st.activeGuest(caller.DeviceID, app); g != nil && (g.InviteID == inv.ID || slices.Contains(g.MovedFrom, inv.ID)) {
		return inv, g, false, nil
	}
	switch inv.State {
	case inviteClaimed:
		if !slices.Contains(st.claimants(inv.ID), caller.DeviceID) {
			return nil, nil, false, errInviteUsed
		}
		if g := st.activeGuest(caller.DeviceID, app); g != nil {
			return inv, g, false, nil
		}
		return nil, nil, false, errNotInvited // claimed, then removed
	case inviteSent:
		if now.After(inv.Expires.Add(claimGrace)) {
			return nil, nil, false, errNotInvited
		}
		// Full, whatever its state says: a group invite's state is saved in groups.json
		// after the guests, so a failed save could leave it open with its places taken.
		if len(st.claimants(inv.ID)) >= inv.places() {
			return nil, nil, false, errInviteUsed
		}
	default:
		return nil, nil, false, errNotInvited
	}
	// A device belongs to one person, so a device already admitted to any app may take
	// only that person's invites; otherwise it would spend someone else's. The invite
	// stays usable. An invite for someone who has never had a device, though, becomes the
	// device's person's, whichever app it comes through: the owner invited them under a new
	// name, or the person invited shares their phone. Only this invite moves. Each of that person's
	// other invites moves only when its own key is claimed this way. A review invite never
	// moves: it is for a store's reviewers, who join on fresh phones. A group invite is no
	// one's, so the device's person always wins there.
	person := st.personOfDevice(caller.DeviceID)
	settle := !inv.Group && person != "" && person != inv.Person
	if settle && (inv.Review || slices.ContainsFunc(st.Guests, func(o Guest) bool { return o.Person == inv.Person })) {
		return nil, nil, false, errOtherPerson
	}
	if st.removedFrom(caller.DeviceID, app) && !(person == inv.Person && slices.Contains(inv.Devices, caller.DeviceID)) {
		return nil, nil, false, errNotInvited // a device the owner took off the app needs its own invite
	}
	// A device that already holds the app gains nothing, so the invite stays for the
	// device it was meant for (Add a Device, with the link opened on the old one). A newer
	// review invite takes over a device on an older one, though, so revoking the older by
	// its ID, once the store has the new link, leaves the reviewers who opened that.
	if g = st.activeGuest(caller.DeviceID, app); g != nil {
		if old := st.invite(g.InviteID); !inv.Review || old == nil || !old.Review || !inv.Created.After(old.Created) {
			return inv, g, false, nil
		}
		g.InviteID, g.MovedFrom = inv.ID, append(g.MovedFrom, g.InviteID)
		st.useUp(inv, caller.DeviceID, now)
		return inv, g, true, nil
	}
	to := inv.To
	switch {
	case (inv.Group || settle) && person != "" && st.personRemovedFrom(person, app):
		return nil, nil, false, errNotInvited // the owner took them off the app: a group link or another's invite can't bring them back
	case inv.Group && person != "":
		to = st.people()[person]
	case inv.Group:
		// Someone new, under the name they typed, which no one here has.
		typed, err := validGuestName(name)
		switch {
		case strings.TrimSpace(name) == "":
			return nil, nil, false, errNeedName
		case err != nil:
			return nil, nil, false, fmt.Errorf("%w: %v", errNeedName, err)
		case len(st.peopleNamed(typed)) > 0 || slices.ContainsFunc([]string{owner, st.OwnerName}, func(o string) bool { return o != "" && sameName(typed, o) }) ||
			st.isID(typed):
			return nil, nil, false, errJoinNameTaken{typed}
		}
		person, to = newID(), typed
		if st.SelfNamed == nil {
			st.SelfNamed = map[string]selfNaming{}
		}
		st.SelfNamed[person] = selfNaming{Link: inv.ID, At: now}
	case settle:
		inv.Person, inv.To = person, st.people()[person]
		to = inv.To
	}
	st.Guests = append(st.Guests, Guest{DeviceID: caller.DeviceID, Person: cmp.Or(person, inv.Person), Name: to, App: app,
		DeviceName: caller.DeviceName, InviteID: inv.ID, ClaimedAt: now})
	st.useUp(inv, caller.DeviceID, now)
	return inv, &st.Guests[len(st.Guests)-1], true, nil
}

// useUp marks the invite claimed by deviceID's claim when that claim took its last place.
func (st *sharingState) useUp(inv *Invite, deviceID string, now time.Time) {
	if !inv.Reusable || len(st.claimants(inv.ID)) >= inv.places() {
		inv.State, inv.ClaimedBy, inv.ClaimedAt = inviteClaimed, deviceID, &now
	}
}

// counted is the invite as shown: a group invite with how many devices joined with it.
func (st *sharingState) counted(inv Invite) Invite {
	if inv.Group {
		inv.Joined = len(st.claimants(inv.ID))
	}
	return inv
}

// places is how many devices the invite admits.
func (inv Invite) places() int {
	switch {
	case inv.Group:
		return groupInviteDevices
	case inv.Reusable:
		return reviewInviteDevices
	}
	return 1
}

// claimants lists the devices that claimed the invite, removed ones and those a newer
// review invite took over too, so neither frees its place on a review or group invite.
func (st *sharingState) claimants(inviteID string) []string {
	var out []string
	for _, g := range st.Guests {
		if (g.InviteID == inviteID || slices.Contains(g.MovedFrom, inviteID)) && !slices.Contains(out, g.DeviceID) {
			out = append(out, g.DeviceID)
		}
	}
	return out
}

// activeOn counts the devices that claimed the invite and still have their app.
func (st *sharingState) activeOn(inviteID string) int {
	var devices []string
	for _, g := range st.Guests {
		if g.InviteID == inviteID && g.Active() && !slices.Contains(devices, g.DeviceID) {
			devices = append(devices, g.DeviceID)
		}
	}
	return len(devices)
}

// matchGuests finds active guest records, optionally for one app only: with byPerson,
// every device of that person; otherwise by device ID or invite ID, else person, else
// name (any case). An ID any device has had names only the devices that had it (several
// for a review invite's). A name that belongs to more than one current person is an
// error rather than all of them. person is who was named, unless it was one device; they
// may have only open invites, and no records to return.
func (st *sharingState) matchGuests(ref, app string, byPerson bool) (idx []int, person string, err error) {
	find := func(match func(Guest) bool) []int {
		var out []int
		for i, g := range st.Guests {
			if g.Active() && (app == "" || g.App == app) && match(g) {
				out = append(out, i)
			}
		}
		return out
	}
	isPerson := func(g Guest) bool { return g.Person == person }
	if byPerson {
		person = ref
		return find(isPerson), person, nil
	}
	isDevice := func(g Guest) bool { return g.DeviceID == ref || g.InviteID == ref }
	if slices.ContainsFunc(st.Guests, isDevice) {
		return find(isDevice), "", nil
	}
	if _, ok := st.people()[ref]; ok {
		person = ref
		return find(isPerson), person, nil
	}
	switch named := st.peopleNamed(ref); len(named) {
	case 0:
		return nil, "", nil
	case 1:
		person = named[0]
		return find(isPerson), person, nil
	default:
		return nil, "", errAmbiguousName{name: ref, people: named}
	}
}

// personRemovedFrom reports whether the person was taken off the app and holds it on no
// device.
func (st *sharingState) personRemovedFrom(person, app string) bool {
	removed := false
	for _, g := range st.Guests {
		if g.Person == person && g.App == app {
			if g.Active() {
				return false
			}
			removed = removed || g.takenOff()
		}
	}
	return removed
}

// removedFrom reports whether the device was taken off the app and holds it no more.
func (st *sharingState) removedFrom(deviceID, app string) bool {
	removed := false
	for _, g := range st.Guests {
		if g.DeviceID == deviceID && g.App == app {
			if g.Active() {
				return false
			}
			removed = removed || g.takenOff()
		}
	}
	return removed
}

// takenOff reports whether the guest was removed from the app by more than its unpublish:
// by the owner, or with their device deleted from the tailnet, which only an admin does.
// An unpublish ends sharing for everyone alike, so a later app under the slug starts anew.
func (g Guest) takenOff() bool { return !g.Active() && g.RemovedWhy != removedUnpublished }

// personOfDevice is the person an active guest device belongs to, or "".
func (st *sharingState) personOfDevice(deviceID string) string {
	for _, g := range st.Guests {
		if g.Active() && g.DeviceID == deviceID {
			return g.Person
		}
	}
	return ""
}

// people lists the current people, active guests or holders of an open invite, with the
// name each was last given.
func (st *sharingState) people() map[string]string {
	out := map[string]string{}
	for _, g := range st.Guests {
		if g.Active() {
			out[g.Person] = g.Name
		}
	}
	for _, inv := range st.Invites {
		if inv.open() {
			out[inv.Person] = inv.To
		}
	}
	return out
}

// nameTaken reports whether the invite makes someone new under a name another current
// person has. resolvePerson checks this too, but a key is minted without the lock, so
// the invite is checked again as it's recorded.
func (st *sharingState) nameTaken(inv Invite) bool {
	for _, g := range st.Guests {
		if g.Active() && g.Person == inv.Person {
			return false
		}
	}
	for _, o := range st.Invites {
		if o.ID != inv.ID && o.Person == inv.Person && o.open() {
			return false
		}
	}
	return slices.ContainsFunc(st.peopleNamed(inv.To), func(p string) bool { return p != inv.Person })
}

// errAmbiguousName says a name belongs to several people, by ID.
type errAmbiguousName struct {
	name   string
	people []string
}

func (e errAmbiguousName) Error() string {
	return fmt.Sprintf("%d people are called %q; in a terminal, choose one with --person <ID> (%s)", len(e.people), e.name, strings.Join(e.people, ", "))
}

// errNameTaken says a name belongs to someone else; how says how the caller picks them.
// group is set when they joined through a group link and typed the name themselves.
type errNameTaken struct {
	name, how string
	group     *Invite
}

func (e errNameTaken) Error() string {
	if e.group != nil {
		return fmt.Sprintf("%q is the name someone typed joining through the group link %q (%s), so it may not be who you mean. Invite them under a name that tells them apart, and see `ovenlight guests` for who joined; only if it is them, choose them as someone you already share with%s", e.name, e.group.To, e.group.ID, e.how)
	}
	return fmt.Sprintf("%q is already the name of someone you share with or invited. To invite them again, choose them as someone you already share with%s; for someone else, use a name that tells them apart", e.name, e.how)
}

// nameTakenBy is errNameTaken for name, saying when the person who has it named
// themselves on a group link.
func (st *sharingState) nameTakenBy(name string) errNameTaken {
	people := st.people()
	for _, person := range st.peopleNamed(name) {
		if link, _, ok := st.namedThemselves(person); ok && link != nil {
			return errNameTaken{name: people[person], group: link}
		}
	}
	return errNameTaken{name: name}
}

// namedThemselves reports whether the person ID was made by a group claim, under the name
// the device's user typed, and if so the group link (nil if its record is gone) and when.
// It stays with the ID, through a rename and after the link closes, and goes to no one
// else: a device moved onto someone, or given a fresh ID, doesn't carry it.
func (st *sharingState) namedThemselves(person string) (link *Invite, at time.Time, ok bool) {
	sn, ok := st.SelfNamed[person]
	if !ok {
		return nil, time.Time{}, false
	}
	return st.invite(sn.Link), sn.At, true
}

// selfNamedFromRecords is SelfNamed as the records tell it, for a file saved without it:
// each person whose first record, records being only appended, is a group link's. A group
// claim takes a device that is already someone's as them, so a person the owner named
// keeps their first record from an invite of theirs. A device an older connector moved
// took its records to its new person, so one that named itself and was then moved onto
// someone who joined after it, or given a fresh ID, makes them count too.
func (st *sharingState) selfNamedFromRecords() map[string]selfNaming {
	out := map[string]selfNaming{}
	seen := map[string]bool{}
	for _, g := range st.Guests {
		if seen[g.Person] {
			continue
		}
		seen[g.Person] = true
		if inv := st.invite(g.InviteID); inv != nil && inv.Group {
			out[g.Person] = selfNaming{Link: inv.ID, At: g.ClaimedAt}
		}
	}
	return out
}

// errSelfNamed refuses an invite for someone who named themselves on a group link, or a
// move of a device onto them or of theirs onto someone already shared with, unless the
// request confirms by ID the person it is for. An invite or a move for that person makes
// the device that person in every app, so it goes ahead only with their ID in confirm. A
// phone shows it as it is, up to 1000 bytes (see TestSelfNamedRefusalFitsAPhone).
type errSelfNamed struct {
	confirm  string    // the person the request is for, by ID: what confirms it
	name     string    // who named themselves, as they're called now: the joiner's text unless the owner renamed them
	link     string    // the group link's label, "" when its record is gone; a terminal's forms name it
	at       time.Time // when they named themselves
	move     bool      // a move rather than an invite
	from     bool      // of the device of the one who named themselves, onto someone already shared with
	terminal bool      // worded for a terminal (see forTerminal)
}

func (e errSelfNamed) Error() string {
	day := e.at.Local().Format("2 Jan 2006")
	link := "a group link"
	if e.link != "" {
		link = fmt.Sprintf("the group link %q", e.link)
	}
	switch {
	case e.terminal && e.from:
		return fmt.Sprintf("%q joined through %s on %s and typed their own name there. This is their device, so it may not belong to the person you chose. Moving it makes its user that person, with their data, in every app. The person you chose has the ID %s", e.name, link, day, e.confirm)
	case e.terminal && e.move:
		return fmt.Sprintf("%q joined through %s on %s and typed their own name there. Moving this device onto them makes its user that same person, with their data, in every app. To move it to someone new instead, use --to with a name that tells them apart. Their person ID is %s", e.name, link, day, e.confirm)
	case e.terminal:
		return fmt.Sprintf("%q joined through %s on %s and typed their own name there. An invite for them makes whoever opens it that same person, with their data, in every app. To invite someone else, use --to with a name that tells them apart. Their person ID is %s", e.name, link, day, e.confirm)
	case e.from: // a phone's forms leave the label out, to fit (see TestSelfNamedRefusalFitsAPhone)
		return fmt.Sprintf("%q joined through a group link on %s and typed their own name there. This is their device, so it may not belong to the person you chose. Moving it makes its user that person, with their data, in every app. If it's who you mean, run the move in a terminal on your computer.", e.name, day)
	case e.move:
		return fmt.Sprintf("%q joined through a group link on %s and typed their own name there. Moving this device onto them makes its user that same person, with their data, in every app. To move it to someone new, use a name that tells them apart. If it's who you mean, run the move in a terminal on your computer.", e.name, day)
	}
	return fmt.Sprintf("%q joined through a group link on %s and typed their own name there. An invite for them makes whoever opens it that same person, with their data, in every app. To invite someone else, use a name that tells them apart. If it's who you mean, run the share in a terminal on your computer.", e.name, day)
}

// refuseSelfNamed is errSelfNamed for a request that names target, someone already shared
// with, by ID or by name: an invite for them, or a move onto them of the device of from
// ("" for an invite), while either of the two named themselves, unless ref confirms target.
// A request for someone new makes no one else's device theirs, so it needs no confirm.
func (st *sharingState) refuseSelfNamed(target, from string, ref guestRef) error {
	if ref.Person == "" && !ref.Existing || ref.Confirm == target {
		return nil
	}
	people := st.people()
	for _, p := range []string{target, from} {
		if link, at, ok := st.namedThemselves(p); ok {
			e := errSelfNamed{confirm: target, name: people[p], at: at, move: from != "", from: p == from}
			if link != nil {
				e.link = link.To
			}
			return e
		}
	}
	return nil
}

// forTerminal fits a refusal to the terminal: how to pick or confirm the person there.
func forTerminal(err error) error {
	var taken errNameTaken
	var self errSelfNamed
	switch {
	case errors.As(err, &taken):
		taken.how = " (--existing)"
		return taken
	case errors.As(err, &self):
		self.terminal = true
		return self
	}
	return err
}

func (inv Invite) open() bool { return inv.State == inviteSent }

// openAt is whether the invite is open at now for its starter: sent, with now before the
// claim grace past its expiry. The plan and the recheck before a starter goes both read it.
func (inv Invite) openAt(now time.Time) bool {
	return inv.open() && now.Before(inv.Expires.Add(claimGrace))
}

// lifetime is how long the invite's key lasts, to the hour: 7 days, 3 for a group, or 90
// for review.
func (inv Invite) lifetime() time.Duration { return inv.Expires.Sub(inv.Created).Round(time.Hour) }

// sameName compares names as people read them (see nameKey), without case.
func sameName(a, b string) bool { return strings.EqualFold(nameKey(a), nameKey(b)) }

// nameKey is a name as it reads, for comparing only, never to keep: without the
// characters that don't show (format characters, variation selectors, the other
// default-ignorable ones, such as the Hangul fillers), every run of spaces of any kind,
// and U+2800 (Braille Pattern Blank), which shows as one, as one plain space, trimmed,
// with every apostrophe straight, as a terminal types it and a phone doesn't, and
// composed (NFC) last, so a mark kept apart by a dropped character composes too.
func nameKey(s string) string {
	s = strings.Map(func(r rune) rune {
		switch {
		case unicode.In(r, unicode.Cf, unicode.Variation_Selector, unicode.Other_Default_Ignorable_Code_Point):
			return -1
		case r == '\u2800':
			return ' ' // a Braille pattern, not a space, that shows as one
		case r == '\u2019' || r == '\u2018' || r == '\u02bc':
			return '\''
		}
		return r
	}, s)
	return norm.NFC.String(strings.Join(strings.Fields(s), " ")) // Fields splits on every Zs space
}

// isID reports whether s is, read as a name, the ID of a device, invite or person here,
// which revoke resolves before names.
func (st *sharingState) isID(s string) bool {
	for _, g := range st.Guests {
		if sameName(s, g.DeviceID) || sameName(s, g.Person) {
			return true
		}
	}
	return slices.ContainsFunc(slices.Concat(st.Invites, st.Groups), func(inv Invite) bool {
		return sameName(s, inv.ID) || inv.Person != "" && sameName(s, inv.Person)
	})
}

// peopleNamed lists the current people called name (see sameName).
func (st *sharingState) peopleNamed(name string) []string {
	var out []string
	for id, n := range st.people() {
		if sameName(n, name) {
			out = append(out, id)
		}
	}
	slices.Sort(out)
	return out
}

// guestTags are the tags a guest device should carry: one per app it holds, and one per
// open invite that tagged it or is for its person, so it can reach that app to claim.
func (st *sharingState) guestTags(deviceID string) []string {
	var tags []string
	for _, g := range st.Guests {
		if g.DeviceID == deviceID && g.Active() {
			tags = append(tags, policy.GuestTag(g.App))
		}
	}
	person := st.personOfDevice(deviceID)
	for _, inv := range st.Invites {
		if inv.State == inviteSent && person != "" && inv.Person == person &&
			(slices.Contains(inv.Devices, deviceID) || !st.removedFrom(deviceID, inv.App)) {
			tags = append(tags, policy.GuestTag(inv.App))
		}
	}
	return slices.Compact(slices.Sorted(slices.Values(tags)))
}

// unpublishedSince is Config.unpublished.
type unpublishedSince func(app string, since time.Time) bool

// strayTags are the guest tags among a device's tags that nothing on record explains: it
// never was the app's guest, and no invite to the app was its person's or tagged it. The
// records may be lost, or restored from before it claimed, so the tags stay on it, and the
// connector refuses it the app. A device taken off everything has none (see Strip), and an
// app unpublished since the device joined the tailnet explains its tag.
func (st *sharingState) strayTags(dev tsapi.Device, unpublished unpublishedSince) []string {
	if _, ok := st.Strip[dev.NodeID]; ok {
		return nil
	}
	joined, _ := time.Parse(time.RFC3339, dev.Created)
	apps, people := map[string]bool{}, map[string]bool{}
	for _, g := range st.Guests {
		if g.DeviceID == dev.NodeID {
			apps[policy.GuestTag(g.App)], people[g.Person] = true, true
		}
	}
	for _, inv := range st.Invites {
		if people[inv.Person] || slices.Contains(inv.Devices, dev.NodeID) || slices.Contains(inv.Left, dev.NodeID) {
			apps[policy.GuestTag(inv.App)] = true
		}
	}
	return slices.DeleteFunc(guestTagsOf(dev.Tags), func(tag string) bool {
		return apps[tag] || unpublished(strings.TrimPrefix(tag, policy.GuestTagPrefix), joined)
	})
}

// strip notes devices taken off everything at now (see Strip).
func (st *sharingState) strip(devices []string, now time.Time) {
	for _, id := range devices {
		if st.Strip == nil {
			st.Strip = map[string]time.Time{}
		}
		st.Strip[id] = now
	}
}

// stripped forgets the devices whose tags have followed what was noted then, not what was
// noted since, and reports whether there were any.
func (st *sharingState) stripped(devices []string, noted map[string]time.Time) bool {
	n := len(st.Strip)
	for _, id := range devices {
		if at, ok := noted[id]; ok && st.Strip[id].Equal(at) {
			delete(st.Strip, id)
		}
	}
	return len(st.Strip) < n
}

// tagsFor is what a device's tags should become: the ones its records call for (see
// guestTags), and its strays.
func (st *sharingState) tagsFor(dev tsapi.Device, unpublished unpublishedSince) []string {
	return slices.Compact(slices.Sorted(slices.Values(append(st.guestTags(dev.NodeID), st.strayTags(dev, unpublished)...))))
}

// guestTagsOf is the guest tags among a device's tags, sorted.
func guestTagsOf(tags []string) []string {
	var out []string
	for _, t := range tags {
		if policy.IsGuestTag(t) {
			out = append(out, t)
		}
	}
	return slices.Sorted(slices.Values(out))
}

// otherDevicesOf lists the devices of this person that hold other apps but not this one.
func (st *sharingState) otherDevicesOf(person, app string) []string {
	var out []string
	for _, g := range st.Guests {
		if g.Active() && g.Person == person && g.App != app && st.activeGuest(g.DeviceID, app) == nil && !slices.Contains(out, g.DeviceID) {
			out = append(out, g.DeviceID)
		}
	}
	return out
}

// cancelInvitesOf cancels the person's open invites, for one app or all, so removing
// them is final. It returns the canceled invites.
func (st *sharingState) cancelInvitesOf(person, app string) []Invite {
	var out []Invite
	for i := range st.Invites {
		inv := &st.Invites[i]
		if inv.open() && inv.Person == person && (app == "" || inv.App == app) {
			inv.State = inviteCanceled
			out = append(out, *inv)
		}
	}
	return out
}

// reachOf lists the devices an open invite gives its app's tag: its person's (see
// guestTags). A group invite has no person, so it reaches none.
func (st *sharingState) reachOf(inv Invite) []string {
	var out []string
	for _, g := range st.Guests {
		if g.Active() && g.Person == inv.Person {
			out = append(out, g.DeviceID)
		}
	}
	return out
}

var errNoGuestDevice = errors.New("no current guest device")

// errNotMoved is a move undone because the old person's Keep Warm paths couldn't be
// deleted first (see daemon.moveDevice).
var errNotMoved = errors.New("nothing moved")

// moved is what moveDevice did: whose the device was, its records now, and the old
// name's open invites it gave a fresh person, whose starters were built as the old one.
type moved struct {
	FromPerson, FromName string
	Guests               []Guest
	Rekeyed              []Invite
}

// clone is the state with its own copy of everything moveDevice changes, so a move can be
// undone.
func (st *sharingState) clone() sharingState {
	c := *st
	c.Guests, c.Invites, c.Feedback = slices.Clone(st.Guests), slices.Clone(st.Invites), slices.Clone(st.Feedback)
	for i := range c.Invites {
		c.Invites[i].Devices, c.Invites[i].Left = slices.Clone(c.Invites[i].Devices), slices.Clone(c.Invites[i].Left)
	}
	return c
}

// rekeyed reports whether the device took another person ID, rather than its person a
// new name.
func (m moved) rekeyed() bool { return m.Guests[0].Person != m.FromPerson }

// moveDevice puts a guest device, with every app it holds, under someone else: someone new,
// whose name must be free, or someone already shared with (see resolvePerson), which, when
// either named themselves, the request confirms (see refuseSelfNamed). Its active
// records take the person and name, and removed ones keep theirs unless the person is only
// renamed. A device that holds an app through a review invite is the reviewers' and stays
// so.
//
// A person no other device has ever been is the device's user: everything the person ID
// did came from it. Someone new is then that person renamed, keeping the ID and with it
// their data in the apps, and nothing else changes; someone existing gives the device
// their ID. Either way, the old name's open invites go to a fresh person, so whoever
// claims them later never inherits the device user's data.
//
// A person with other devices keeps their ID, and the device takes a fresh one or the
// existing person's, with its feedback, since its user wrote it. Open invites of the old
// person drop it from their Devices either way, so guestTags gives it the new person's
// open invites instead.
func (st *sharingState) moveDevice(deviceID string, ref guestRef) (moved, error) {
	var idx []int
	for i, g := range st.Guests {
		if g.Active() && g.DeviceID == deviceID {
			idx = append(idx, i)
		}
	}
	if len(idx) == 0 {
		return moved{}, fmt.Errorf("%w %q; see `ovenlight guests`", errNoGuestDevice, deviceID)
	}
	for _, i := range idx {
		if inv := st.invite(st.Guests[i].InviteID); inv != nil && inv.Review {
			return moved{}, errors.New("devices that joined through a review invite can't be moved")
		}
	}
	from := st.Guests[idx[0]].Person
	m := moved{FromPerson: from, FromName: st.people()[from]}
	person, name, err := st.resolvePerson(ref)
	if err != nil {
		return moved{}, err
	}
	if person == from {
		return moved{}, fmt.Errorf("this device is already %s's", name)
	}
	if err := st.refuseSelfNamed(person, from, ref); err != nil {
		return moved{}, err
	}
	// Someone the owner took off an app doesn't get it back by being given a phone.
	var removed []string
	for _, i := range idx {
		if app := st.Guests[i].App; st.personRemovedFrom(person, app) {
			removed = append(removed, app)
		}
	}
	if len(removed) > 0 {
		return moved{}, fmt.Errorf("you took %s off %s, which this device holds; invite them to it again first, or move the device to someone else", name, strings.Join(removed, ", "))
	}
	sole := !slices.ContainsFunc(st.Guests, func(g Guest) bool { return g.Person == from && g.DeviceID != deviceID })
	if sole && ref.Person == "" && !ref.Existing {
		person = from
	}
	names := map[string]bool{}
	for _, i := range idx {
		g := &st.Guests[i]
		names[g.DeviceName] = true
		g.Person, g.Name = person, name
		m.Guests = append(m.Guests, *g)
	}
	fresh := ""
	for i := range st.Invites {
		inv := &st.Invites[i]
		if inv.Person == from && !slices.Contains(inv.Left, deviceID) {
			inv.Left = append(inv.Left, deviceID)
		}
		if inv.open() && inv.Person == from {
			inv.Devices = slices.DeleteFunc(inv.Devices, func(d string) bool { return d == deviceID })
			if sole {
				fresh = cmp.Or(fresh, newID())
				inv.Person = fresh
				m.Rekeyed = append(m.Rekeyed, *inv)
			}
		}
	}
	if !m.rekeyed() {
		// A rename: the device's records from apps it was taken off are the person's too,
		// and so is their feedback.
		for i := range st.Guests {
			if g := &st.Guests[i]; g.Person == from {
				g.Name = name
			}
		}
		for i := range st.Feedback {
			if f := &st.Feedback[i]; f.UserID == "guest:"+from {
				f.From = name
			}
		}
		return m, nil
	}
	// Feedback sent before it recorded the device's ID is the device's by name.
	for i := range st.Feedback {
		if f := &st.Feedback[i]; f.UserID == "guest:"+from && (f.DeviceID == deviceID || f.DeviceID == "" && names[f.Device]) {
			f.UserID, f.From, f.DeviceID = "guest:"+person, name, deviceID
		}
	}
	return m, nil
}

// deviceChange is what should happen to a guest device in the tailnet: new tags, or,
// when it holds no app any more, deletion (Tags empty).
type deviceChange struct {
	DeviceID string
	Tags     []string
}

func (c deviceChange) delete() bool { return len(c.Tags) == 0 }

// changesFor lists what the devices' tags should become (see tagsFor), one entry per
// device, with list the tailnet's.
func (st *sharingState) changesFor(devices []string, list []tsapi.Device, unpublished unpublishedSince) []deviceChange {
	var out []deviceChange
	for _, id := range slices.Compact(slices.Sorted(slices.Values(devices))) {
		dev := tsapi.Device{NodeID: id}
		if i := slices.IndexFunc(list, func(d tsapi.Device) bool { return d.NodeID == id }); i >= 0 {
			dev = list[i]
		}
		out = append(out, deviceChange{DeviceID: id, Tags: st.tagsFor(dev, unpublished)})
	}
	return out
}

// removeGuests marks the records removed at once; the connector stops serving them on
// the next request. changesFor then says what happens to their devices: a device that
// still holds another app loses only this app's tag, the others are deleted.
func (st *sharingState) removeGuests(idx []int, why string, now time.Time) {
	for _, i := range idx {
		at := now
		st.Guests[i].RemovedAt, st.Guests[i].RemovedWhy = &at, why
	}
}

// Why a guest is gone: the owner removed them, the app was unpublished, or their device
// was deleted from the tailnet.
const (
	removedByOwner       = "removed by the owner"
	removedUnpublished   = "the app was unpublished"
	removedDeviceDeleted = "device deleted from the tailnet"
)

// closeRejoinable cancels each open group link that someone the owner removed joined
// with: from a reset phone or another, they would join with it again as someone new, and
// nothing tells them apart. Those who joined keep the app. It works from the records
// alone, so loading closes a link the revoke's save of groups.json didn't. It returns the
// links it closed.
func (st *sharingState) closeRejoinable() (closed []Invite) {
	for i := range st.Groups {
		inv := &st.Groups[i]
		if inv.open() && slices.ContainsFunc(st.Guests, func(g Guest) bool { return g.InviteID == inv.ID && g.RemovedWhy == removedByOwner }) {
			inv.State, inv.CanceledWhy = inviteCanceled, "you removed someone who joined with it"
			closed = append(closed, st.counted(*inv))
		}
	}
	return closed
}

// retireUnpublished ends sharing for every app unpublished says was, since the invite was
// made or the guest claimed (see Config.unpublished): its open invites are canceled and its
// guests removed, so a later app under the same slug starts with no guests. It works from
// the records alone, so an app unpublished while the connector was down is retired when it
// next loads the config. It returns the canceled invites and the removed guests.
func (st *sharingState) retireUnpublished(unpublished unpublishedSince, now time.Time) (canceled []Invite, removed []Guest) {
	for _, list := range []*[]Invite{&st.Invites, &st.Groups} {
		for i := range *list {
			if inv := &(*list)[i]; inv.open() && unpublished(inv.App, inv.Created) {
				inv.State = inviteCanceled
				canceled = append(canceled, *inv)
			}
		}
	}
	var idx []int
	for i, g := range st.Guests {
		if g.Active() && unpublished(g.App, g.ClaimedAt) {
			idx = append(idx, i)
		}
	}
	st.removeGuests(idx, removedUnpublished, now)
	for _, i := range idx {
		removed = append(removed, st.Guests[i])
	}
	return canceled, removed
}

// syncResult is what reconciling with the tailnet's device list changed or found.
type syncResult struct {
	Removed   []string       // guests whose device disappeared from the tailnet
	Expired   []string       // invites that ran out unused
	Leaked    []string       // group invites canceled as more devices joined than claimed
	Devices   []string       // guest devices whose tags are off: retag, or delete when they hold nothing
	Unclaimed []tsapi.Device // guest devices this connector has no record of
	Tagged    taggedDevices
}

// taggedDevices counts the tagged devices in the tailnet, which Tailscale's plans count
// apart from people's own devices: this connector's app nodes, its guest devices (claimed
// or not), and every tagged device, its own and others'.
type taggedDevices struct {
	Apps    int `json:"apps"`
	Guests  int `json:"guests"`
	Tailnet int `json:"tailnet"`
}

func (r syncResult) changed() bool { return len(r.Removed)+len(r.Expired)+len(r.Leaked) > 0 }

// reconcile brings the records in line with the tailnet: a guest whose device was
// deleted elsewhere (admin console, another tool) is removed, unused invites expire,
// and the guest devices this connector knows get exactly the tags of the apps they
// hold and those nothing on record explains (see strayTags), or are listed for deletion
// when they have none. Guest devices it doesn't know (joined with a key, never claimed),
// and those left with only such tags, are only listed: the owner decides.
// apps are this connector's apps whose node the list holds, and the list speaks only for
// them: a list without an app's node may be another tailnet's, so that app's guests stay.
// Only devices with a guest tag of apps are listed, so a second connector's guests never
// show up here.
// now is when the device list was fetched: a guest who claimed after that is missing
// from it, not gone. A guest is removed only when a list fetched relistAfter or more after
// the first that lacked the device lacks it too (see missed), since one list may be
// incomplete, and a device that reappears is kept.
func (st *sharingState) reconcile(devices []tsapi.Device, apps []string, now time.Time, unpublished unpublishedSince) syncResult {
	var r syncResult
	ours := func(tag string) bool {
		return slices.ContainsFunc(apps, func(slug string) bool { return tag == policy.GuestTag(slug) })
	}
	present := map[string]tsapi.Device{}
	for _, d := range devices {
		present[d.NodeID] = d
	}
	known := map[string]bool{}
	missed := map[string]time.Time{}
	for i := range st.Guests {
		g := &st.Guests[i]
		known[g.DeviceID] = true
		_, inTailnet := present[g.DeviceID]
		first, seen := st.missed[g.DeviceID]
		switch {
		case g.Active() && !inTailnet && !g.ClaimedAt.After(now) && slices.Contains(apps, g.App) && (!seen || now.Sub(first) < relistAfter):
			missed[g.DeviceID] = cmp.Or(first, now)
		case g.Active() && !inTailnet && !g.ClaimedAt.After(now) && slices.Contains(apps, g.App):
			at := now
			g.RemovedAt, g.RemovedWhy, g.DeviceGone = &at, removedDeviceDeleted, true
			r.Removed = append(r.Removed, fmt.Sprintf("%s (%s, %s)", g.Name, g.App, g.DeviceName))
		case !g.Active() && !inTailnet:
			g.DeviceGone = true
		}
	}
	st.missed = missed
	for _, list := range []*[]Invite{&st.Invites, &st.Groups} {
		for i := range *list {
			if inv := &(*list)[i]; inv.State == inviteSent && now.After(inv.Expires.Add(claimGrace)) {
				inv.State = inviteExpired
				r.Expired = append(r.Expired, fmt.Sprintf("%s for %s (%s)", inv.ID, inv.To, inv.App))
			}
		}
	}
	for _, d := range devices {
		if !known[d.NodeID] {
			continue
		}
		have := guestTagsOf(d.Tags)
		if len(have) == 0 {
			continue // not a guest device (any more); never touch it
		}
		want := st.tagsFor(d, unpublished)
		if _, strip := st.Strip[d.NodeID]; strip || !slices.Equal(have, want) || len(have) != len(d.Tags) {
			r.Devices = append(r.Devices, d.NodeID)
		}
	}
	since := map[string]time.Time{}
	for _, d := range devices {
		if known[d.NodeID] && len(st.guestTags(d.NodeID)) == 0 && slices.ContainsFunc(st.strayTags(d, unpublished), ours) {
			r.Unclaimed = append(r.Unclaimed, d)
		}
		// Unauthorized ones too (from a key minted before invites were always
		// preauthorized, or de-authorized in the admin console): they reach nothing, but
		// listing them lets the owner see and remove them.
		if !known[d.NodeID] && slices.ContainsFunc(d.Tags, ours) {
			r.Unclaimed = append(r.Unclaimed, d)
			since[d.NodeID] = cmp.Or(st.unclaimedSince[d.NodeID], now)
		}
	}
	st.unclaimedSince = since
	// A group link more devices joined with than can claim it has reached people beyond
	// the group, or will turn some of them away: it is canceled, so no more join. Which key
	// a device joined with isn't known, so this counts the app's guest devices that joined
	// after the link was made and stayed unclaimed for strayAfter, past the places left on
	// all the app's open invites and group links, whose people may not have claimed yet.
	for i := range st.Groups {
		inv := &st.Groups[i]
		if !inv.open() || !slices.Contains(apps, inv.App) {
			continue
		}
		strays := 0
		for _, d := range r.Unclaimed {
			if known[d.NodeID] {
				continue // it claimed something here, so it's no one the link brought
			}
			joined, err := time.Parse(time.RFC3339, d.Created)
			if err == nil && !joined.Before(inv.Created) && slices.Contains(d.Tags, policy.GuestTag(inv.App)) && now.Sub(since[d.NodeID]) >= strayAfter {
				strays++
			}
		}
		left := 0
		for _, other := range slices.Concat(st.Invites, st.Groups) {
			if other.open() && other.App == inv.App {
				left += other.places() - len(st.claimants(other.ID))
			}
		}
		if strays > left {
			inv.State = inviteCanceled
			inv.CanceledWhy = fmt.Sprintf("Since this link was made, %s joined for %s without claiming an invite, and its open invites and group links had %s left. "+
				"A link may have been passed on, more people than you planned for may have joined while this computer slept, or its sharing records came from an older backup. "+
				"ovenlight guests lists the devices as unclaimed", plural(strays, "device"), inv.App, plural(left, "place"))
			r.Leaked = append(r.Leaked, fmt.Sprintf("%s for %s (%s): %s", inv.ID, inv.To, inv.App, inv.CanceledWhy))
		}
	}
	app := func(tag string) bool {
		return slices.ContainsFunc(apps, func(slug string) bool { return tag == policy.AppTag(slug) })
	}
	for _, d := range devices {
		if !d.Tagged() {
			continue
		}
		r.Tagged.Tailnet++
		if slices.ContainsFunc(d.Tags, app) {
			r.Tagged.Apps++
		} else if slices.ContainsFunc(d.Tags, ours) {
			r.Tagged.Guests++
		}
	}
	return r
}

// prospectiveTags are the tags of the invite keys that may still join (every invite whose
// key hasn't been deleted, open or not) and the guest tag of each shareable app: the
// guests the next invite could add, which the policy check judges so that it never clears
// while an invite would still be refused.
func (st *sharingState) prospectiveTags(cfg Config) []string {
	var out []string
	for _, inv := range slices.Concat(st.Invites, st.Groups) {
		if inv.KeyID != "" {
			out = append(out, policy.GuestTag(inv.App))
		}
	}
	for _, app := range cfg.Apps {
		if app.Shareable {
			out = append(out, policy.GuestTag(app.Slug))
		}
	}
	return out
}

// openLinks are the open invites anyone holding the link can join with, several devices
// each: group links and review invites.
func (st *sharingState) openLinks() []Invite {
	var out []Invite
	for _, inv := range slices.Concat(st.Invites, st.Groups) {
		if inv.open() && (inv.Group || inv.Reusable) {
			out = append(out, inv)
		}
	}
	return out
}

// spentKeys lists the invites whose keys can't be used any more (claimed, canceled or
// expired) but are still in the tailnet.
func (st *sharingState) spentKeys() []Invite {
	var out []Invite
	for _, inv := range slices.Concat(st.Invites, st.Groups) {
		if inv.KeyID != "" && (inv.State == inviteClaimed || inv.State == inviteCanceled || inv.State == inviteExpired) {
			out = append(out, inv)
		}
	}
	return out
}
