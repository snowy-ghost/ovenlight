package main

import (
	"net/http"
	"slices"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
)

// What Ovenlight reads from the connector: the admin API's answers, the claim's,
// feedback's and whoami's, and errors. Storage types (Invite, Guest, Feedback, tsapi.Device) change
// freely; these views are the contract, pinned by the files in testdata/wire.

// Error codes, sent as "code" next to the error text and in the Ovenlight-Error header,
// so Ovenlight can tell refusals apart without matching words.
const (
	codeNotInvited    = "not_invited"
	codeUsedElsewhere = "used_elsewhere" // the invite's key was used on another device
	codeOtherPerson   = "other_person"   // the device belongs to another guest
	codeNameTaken     = "name_taken"     // a group invite's joiner typed the name of someone here
	codeOwnerOnly     = "owner_only"
	codeTwoOwners     = "two_owners" // with no owner recorded, the apps' nodes are signed in to two Tailscale accounts
	codeNotFound      = "not_found"
	codeBadRequest    = "bad_request"
	codeRateLimited   = "rate_limited"
	codeTooLarge      = "too_large"
	codeUnknownCaller = "unknown_caller" // the node doesn't know the device yet; worth another try
	codeInternal      = "internal"
	codeUnavailable   = "unavailable"
	codeNotSubscribed = "not_subscribed" // no server delivers notifications for this computer without Pilot Light
	codeOtherNode     = "other_node"     // the request names another app node (nodeHeader)
	codeSelfNamed     = "self_named"     // an invite or move for someone who named themselves, or of their device onto someone already shared with; "confirm" with the ID of who it's for overrides
)

const errorHeader = "Ovenlight-Error"

type errorView struct {
	Error string `json:"error"`
	Code  string `json:"code"`
}

// writeError answers {"error": msg, "code": code}.
func writeError(w http.ResponseWriter, status int, code, msg string) {
	w.Header().Set(errorHeader, code)
	writeJSON(w, status, errorView{Error: msg, Code: code})
}

// textError is http.Error with the code in the Ovenlight-Error header, for refusals a
// browser shows as a page.
func textError(w http.ResponseWriter, status int, code, msg string) {
	w.Header().Set(errorHeader, code)
	http.Error(w, msg, status)
}

type inviteView struct {
	ID          string    `json:"id"`
	To          string    `json:"to"`
	Person      string    `json:"person"`
	App         string    `json:"app"`
	State       string    `json:"state"`
	RequestedBy string    `json:"requestedBy"`
	Created     time.Time `json:"created"`
	Expires     time.Time `json:"expires"`
	Review      bool      `json:"review,omitempty"`
	// Group marks an invite for a group chat: To is the owner's label for it and Person is
	// empty. Joined is how many devices joined with it, of Places. CanceledWhy says why the
	// connector canceled it itself.
	Group       bool       `json:"group,omitempty"`
	Joined      *int       `json:"joined,omitempty"`
	Places      int        `json:"places,omitempty"`
	CanceledWhy string     `json:"canceledWhy,omitempty"`
	ClaimedBy   string     `json:"claimedBy,omitempty"`
	ClaimedAt   *time.Time `json:"claimedAt,omitempty"`
}

func (inv Invite) view() inviteView {
	v := inviteView{ID: inv.ID, To: inv.To, Person: inv.Person, App: inv.App, State: inv.State, RequestedBy: inv.RequestedBy,
		Created: inv.Created, Expires: inv.Expires, Review: inv.Review,
		ClaimedBy: inv.ClaimedBy, ClaimedAt: inv.ClaimedAt}
	if inv.Group {
		v.Group, v.Joined, v.Places, v.CanceledWhy = true, &inv.Joined, inv.places(), inv.CanceledWhy
	}
	return v
}

type guestView struct {
	DeviceID   string     `json:"deviceId"`
	Person     string     `json:"person"`
	Name       string     `json:"name"`
	App        string     `json:"app"`
	DeviceName string     `json:"deviceName"`
	InviteID   string     `json:"inviteId"`
	ClaimedAt  time.Time  `json:"claimedAt"`
	RemovedAt  *time.Time `json:"removedAt,omitempty"`
	RemovedWhy string     `json:"removedWhy,omitempty"`
	DeviceGone bool       `json:"deviceGone,omitempty"`
	// LastOpened is the day (2006-01-02) the device last used the app, if it has since openedSince.
	LastOpened string `json:"lastOpened,omitempty"`
	Review     bool   `json:"review,omitempty"` // joined through a review invite, so it can't be moved
	// SelfNamed is set on each record of a person who named themselves on a group link.
	SelfNamed *selfNamedView `json:"selfNamed,omitempty"`
}

// selfNamedView is how someone named themselves: on the group link the owner labeled Link
// ("" when its record is gone), at At.
type selfNamedView struct {
	Link string    `json:"link"`
	At   time.Time `json:"at"`
}

func (g Guest) view() guestView {
	return guestView{DeviceID: g.DeviceID, Person: g.Person, Name: g.Name, App: g.App, DeviceName: g.DeviceName, InviteID: g.InviteID,
		ClaimedAt: g.ClaimedAt, RemovedAt: g.RemovedAt, RemovedWhy: g.RemovedWhy, DeviceGone: g.DeviceGone, LastOpened: g.LastOpened, Review: g.Review}
}

// deviceView is a guest device in the tailnet that claimed no invite.
type deviceView struct {
	ID         string   `json:"id"`
	NodeID     string   `json:"nodeId"`
	Name       string   `json:"name"`
	Hostname   string   `json:"hostname"`
	Authorized bool     `json:"authorized"`
	Created    string   `json:"created"`
	OS         string   `json:"os"`
	Tags       []string `json:"tags"`
}

type guestListView struct {
	// Can lists what this connector does beyond the first release's sharing, for the owner's
	// phone to offer only then: "group" invites, "move" (a guest device to another person)
	// and "selfNamed" (the guests' selfNamed, so one without it named no one, and the
	// confirm a self_named refusal asks for).
	Can     []string     `json:"can"`
	Guests  []guestView  `json:"guests"`
	Invites []inviteView `json:"invites"` // waiting for the guest
	// GroupInvites are apart from Invites, so a phone that predates them never lists one.
	GroupInvites []inviteView   `json:"groupInvites"`
	Unclaimed    []deviceView   `json:"unclaimed"`
	OpenedSince  time.Time      `json:"openedSince,omitzero"`
	Tagged       *taggedDevices `json:"taggedDevices,omitempty"` // as of lastSync
	LastSync     time.Time      `json:"lastSync,omitzero"`
	SyncError    string         `json:"syncError,omitempty"`
	// PolicyWarning, one sentence, says the tailnet policy lets guest devices reach more
	// than their apps. Phones before it ignore it.
	PolicyWarning string `json:"policyWarning,omitempty"`
}

type shareView struct {
	Invite    inviteView `json:"invite"`
	Link      string     `json:"link,omitempty"`
	AppLink   string     `json:"appLink,omitempty"`
	AppName   string     `json:"appName,omitempty"`
	Owner     string     `json:"owner,omitempty"`
	Devices   []string   `json:"devices,omitempty"`
	TagErrors []string   `json:"tagErrors,omitempty"`
	Message   string     `json:"message,omitempty"` // what the owner sends: inviteMessage
}

// moveView answers POST /v1/guests/{deviceId}/move: the names the device had and has,
// the new person's ID, and its records, now theirs.
type moveView struct {
	From   string      `json:"from"`
	To     string      `json:"to"`
	Person string      `json:"person"`
	Guests []guestView `json:"guests"`
	Errors []string    `json:"errors,omitempty"`
}

func (r moveResult) view() moveView {
	return moveView{From: r.From, To: r.To, Person: r.Person, Guests: views(r.Guests, Guest.view), Errors: r.Errors}
}

type revokeView struct {
	Removed  []guestView  `json:"removed"`
	Deleted  []string     `json:"deletedDevices"`
	Retagged []string     `json:"retaggedDevices,omitempty"`
	Canceled []inviteView `json:"canceledInvites,omitempty"`
	Errors   []string     `json:"errors,omitempty"`
}

type feedbackView struct {
	ID              string    `json:"id"`
	At              time.Time `json:"at"`
	App             string    `json:"app"`
	From            string    `json:"from"`
	Role            string    `json:"role"`
	UserID          string    `json:"userId"`
	Device          string    `json:"device"`
	PageURL         string    `json:"pageUrl,omitempty"`
	Note            string    `json:"note"`
	Screenshot      string    `json:"screenshot,omitempty"` // set when there is one: GET /v1/feedback/{id}/screenshot
	ScreenshotBytes int       `json:"screenshotBytes,omitempty"`
}

func (f Feedback) view() feedbackView {
	return feedbackView{ID: f.ID, At: f.At, App: f.App, From: f.From, Role: f.Role, UserID: f.UserID, Device: f.Device,
		PageURL: pageAddress(f.PageURL), Note: f.Note, Screenshot: f.Screenshot, ScreenshotBytes: f.ScreenshotBytes}
}

// latestFeedbackView is feedback as status shows it: who sent it, when and about which app.
// What they wrote, the page and their device are for ovenlight feedback and feedback_list.
type latestFeedbackView struct {
	ID     string    `json:"id"`
	At     time.Time `json:"at"`
	App    string    `json:"app"`
	From   string    `json:"from"`
	Role   string    `json:"role"`
	UserID string    `json:"userId"`
}

// feedbackSentView answers feedback sent to feedbackPath.
type feedbackSentView struct {
	ID string `json:"id"`
}

// claimView answers a guest's claim.
type claimView struct {
	Name    string `json:"name"`
	UserID  string `json:"userId"`
	App     string `json:"app"`
	AppName string `json:"appName"`
	Owner   string `json:"owner"`
}

type whoamiView struct {
	Role    Role   `json:"role"`
	User    string `json:"user"`
	UserID  string `json:"userId"`
	App     string `json:"app"`
	AppName string `json:"appName"`
	Owner   string `json:"owner"`
}

// views maps a slice, never to null.
func views[T, V any](in []T, view func(T) V) []V {
	out := make([]V, 0, len(in))
	for _, v := range in {
		out = append(out, view(v))
	}
	return out
}

func deviceViewOf(d tsapi.Device) deviceView {
	return deviceView{ID: d.ID, NodeID: d.NodeID, Name: d.Name, Hostname: d.Hostname, Authorized: d.Authorized, Created: d.Created,
		OS: d.OS, Tags: slices.Clone(d.Tags)}
}

func (l guestList) view() guestListView {
	v := guestListView{Can: []string{"group", "move", "selfNamed"}, Guests: views(l.Guests, Guest.view), Invites: views(l.Invites, Invite.view), GroupInvites: views(l.GroupInvites, Invite.view),
		Unclaimed: views(l.Unclaimed, deviceViewOf), OpenedSince: l.OpenedSince, Tagged: l.Tagged, LastSync: l.LastSync, SyncError: l.SyncError}
	if l.PolicyWarning != "" {
		v.PolicyWarning = phonePolicyWarning
	}
	for i := range v.Guests {
		if sn, ok := l.SelfNamed[v.Guests[i].Person]; ok {
			v.Guests[i].SelfNamed = &sn
		}
	}
	return v
}

// fence fences what others chose in the list: each guest's name and device's, who an
// invite to one person is for, and the names and OS of the tailnet's unclaimed devices.
func (v *guestListView) fence(f *fence) {
	for i := range v.Invites {
		v.Invites[i].To = f.wrap(v.Invites[i].To)
	}
	for i := range v.Guests {
		g := &v.Guests[i]
		g.Name, g.DeviceName = f.wrap(g.Name), f.wrap(g.DeviceName)
	}
	for i := range v.Unclaimed {
		d := &v.Unclaimed[i]
		d.Name, d.Hostname, d.OS = f.wrap(d.Name), f.wrap(d.Hostname), f.wrap(d.OS)
	}
}

func (r shareResult) view() shareView {
	return shareView{Invite: r.Invite.view(), Link: r.Link, AppLink: r.AppLink, AppName: r.AppName, Owner: r.Owner,
		Devices: r.Devices, TagErrors: r.TagErrors, Message: r.Message}
}

func (r revokeResult) view() revokeView {
	v := revokeView{Removed: views(r.Removed, Guest.view), Deleted: r.Deleted, Retagged: r.Retagged, Errors: r.Errors}
	if v.Deleted == nil {
		v.Deleted = []string{}
	}
	if len(r.Canceled) > 0 {
		v.Canceled = views(r.Canceled, Invite.view)
	}
	return v
}
