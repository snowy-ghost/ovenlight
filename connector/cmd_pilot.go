package main

import (
	"cmp"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"slices"
	"strings"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/mailbox"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
)

// notifyRequest is the notify control command's message, and whom it's for: everyone
// who uses the app, or people by user ID, guest name, or the owner's login or label.
type notifyRequest struct {
	To       []string `json:"to,omitempty"`
	Everyone bool     `json:"everyone,omitempty"`
	Title    string   `json:"title"`
	Body     string   `json:"body,omitempty"`
	Path     string   `json:"path,omitempty"`
}

// handlePilotControl answers the notify, pilot-light and uninstalling control commands.
func (d *daemon) handlePilotControl(req controlRequest, reply controlReply) controlReply {
	switch req.Cmd {
	case "notify":
		if req.Notify == nil {
			return controlReply{Error: "nothing to send"}
		}
		n := d.node(req.Slug)
		if n == nil {
			return controlReply{Error: fmt.Sprintf("no app %q is published here; see ovenlight status", req.Slug)}
		}
		to, err := d.resolvePeople(n.App(), n.ownerLogin(), req.Notify.To)
		if err != nil {
			return controlReply{Error: err.Error()}
		}
		ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
		defer cancel()
		sent, err := d.notify(ctx, req.Slug, to, req.Notify.Everyone, req.Notify.Title, req.Notify.Body, req.Notify.Path)
		if err != nil {
			return controlReply{Error: err.Error()}
		}
		reply.Notified = &sent
	case "uninstalling":
		d.uninstalling()
	case "pilot-light":
		if req.Alerts != nil {
			change, err := parseAlertSettings(req.Alerts)
			if err == nil {
				err = d.pilot.setAlertSettings(change)
			}
			if err != nil {
				return controlReply{Error: err.Error()}
			}
		}
	}
	v := d.pilotView()
	reply.PilotLight = &v
	return reply
}

// resolvePeople turns what the owner typed into user IDs as apps see them: a user ID, a
// guest's name or person ID (as ovenlight guests prints it), or the owner's login or label.
func (d *daemon) resolvePeople(app App, owner string, refs []string) ([]string, error) {
	cfg := d.config()
	var ids []string
	for _, ref := range refs {
		ref = strings.TrimSpace(ref)
		switch {
		case ref == "":
			continue
		case strings.HasPrefix(ref, "guest:"):
			ids = append(ids, ref)
			continue
		case owner != "" && (sameUser(ref, owner) || cfg.OwnerLabel != "" && sameName(ref, cfg.OwnerLabel)):
			ids = append(ids, owner)
			continue
		}
		var people []string
		d.sh.mu.Lock()
		for _, g := range d.sh.st.Guests {
			if g.Active() && g.App == app.Slug && (sameName(g.Name, ref) || g.Person == ref) && !slices.Contains(people, g.UserID()) {
				people = append(people, g.UserID())
			}
		}
		d.sh.mu.Unlock()
		switch len(people) {
		case 0:
			return nil, fmt.Errorf("nobody called %q uses %s: give a guest's name or ID (see ovenlight guests), or your login", ref, app.Name)
		case 1:
			ids = append(ids, people[0])
		default:
			return nil, fmt.Errorf("more than one guest of %s is called %q; use their ID from ovenlight guests", app.Name, ref)
		}
	}
	return ids, nil
}

// listFlag is a flag that may be given more than once.
type listFlag []string

func (l *listFlag) String() string { return strings.Join(*l, ", ") }

func (l *listFlag) Set(v string) error {
	*l = append(*l, v)
	return nil
}

func cmdNotify(args []string) error {
	fs, p := newFlags("notify")
	var to listFlag
	fs.Var(&to, "to", "who it's for: a guest's name or ID, or your login (again for more)")
	everyone := fs.Bool("everyone", false, "everyone who uses the app")
	title := fs.String("title", "", "the notification's title")
	body := fs.String("body", "", "its text")
	path := fs.String("path", "", "where a tap opens the app, such as /today")
	asJSON := fs.Bool("json", false, "machine-readable output")
	pos, err := parseArgs(fs, args, 1)
	if err != nil {
		return err
	}
	switch {
	case len(pos) != 1:
		return errors.New("name the app: ovenlight notify <slug> --to <person> --title <text>")
	case *everyone == (len(to) > 0):
		return errors.New("say who it's for: --to <person> (again for more), or --everyone")
	}
	reply, err := callDaemonWith(p.state, controlRequest{Cmd: "notify", Slug: pos[0],
		Notify: &notifyRequest{To: to, Everyone: *everyone, Title: *title, Body: *body, Path: *path}}, 90*time.Second)
	if err != nil {
		return daemonRequired(p, err)
	}
	sent := *reply.Notified
	if *asJSON {
		return json.NewEncoder(os.Stdout).Encode(sent)
	}
	fmt.Println(notifiedLine(sent, reply.PilotLight != nil && reply.PilotLight.TwoOwners != nil))
	return nil
}

// phoneLineHelp says what the relay's line of push.LinePhones is and how the owner makes
// room.
var phoneLineHelp = fmt.Sprintf("Pilot Light's relay sends this computer's notifications to at most %d phones in 30 days, "+
	"with %d more places kept for its offline alerts, and a phone's place frees up 30 days after its last one. "+
	"To make room, remove guests who no longer use your apps: "+
	"ovenlight guests shows when each last opened them, and ovenlight revoke <name> removes one.", push.LinePhones, push.SleepPlaces)

// notifiedLine says where a notify went, for notify, and for none whether that's since
// the computer's apps are signed in to two Tailscale accounts (pilotView.TwoOwners).
func notifiedLine(sent notified, twoOwners bool) string {
	failed := ""
	switch {
	case sent.Failed == 1:
		failed = " It didn't get through to 1 other."
	case sent.Failed > 1:
		failed = fmt.Sprintf(" It didn't get through to %d others.", sent.Failed)
	}
	switch {
	case sent.Devices == 0 && sent.PhoneLimit > 0:
		return fmt.Sprintf("Sent to no phone: Pilot Light's limit of %d phones for this computer is reached, and the phones it's for are past it. %s",
			push.LinePhones, phoneLineHelp)
	case sent.Devices == 0 && twoOwners:
		return "Sent to no phone: this computer's apps are signed in to two Tailscale accounts, so no one owns it, " +
			"and neither account's phones get notifications from it. Run ovenlight doctor to see which app to sign in again."
	case sent.Devices == 0 && sent.Failed > 0:
		return fmt.Sprintf("Sent to no phone. It didn't get through to %s.", plural(sent.Failed, "phone"))
	case sent.Devices == 0:
		return "Sent to no phone. Whoever it's for needs to open the app in Ovenlight once, with Notifications on in the app's menu and in the phone's settings."
	case sent.PhoneLimit > 0:
		return fmt.Sprintf("Sent to %s.%s Pilot Light's limit of %d phones for this computer is reached, so %s didn't get it. %s",
			plural(sent.Devices, "phone"), failed, push.LinePhones, plural(sent.PhoneLimit, "more phone"), phoneLineHelp)
	}
	return fmt.Sprintf("Sent to %s.%s", plural(sent.Devices, "phone"), failed)
}

func cmdPilotLight(args []string) error {
	fs, p := newFlags("pilot-light")
	asJSON := fs.Bool("json", false, "machine-readable output")
	pos, _ := parseInterspersed(fs, args) // pilotLightRequest says what's wrong with any
	req, err := pilotLightRequest(pos)
	if err != nil {
		return err
	}
	reply, err := callDaemonWith(p.state, req, 15*time.Second)
	switch {
	// A refused folder is taken as one with no connector, since the connector refuses it
	// at its start too, and so is a refused connection. stopWatchHere's lock still finds
	// one that runs there.
	case (errors.Is(err, errDaemonDown) || errors.Is(err, errDaemonUnreachable) || errors.As(err, new(stateFolderError))) && req.Cmd == "uninstalling":
		return stopWatchHere(p.state)
	case err != nil:
		return daemonRequired(p, err)
	}
	if *asJSON {
		// Fenced as status --json is, with the notice on stderr.
		f := newFence(othersChose)
		fencePilot(reply.PilotLight, f)
		f.noticeTo(os.Stderr)
		enc := json.NewEncoder(os.Stdout)
		enc.SetIndent("", "  ")
		enc.SetEscapeHTML(false)
		return enc.Encode(reply.PilotLight)
	}
	if v := reply.PilotLight; v != nil && v.TwoOwners != nil {
		f := newFence(othersChose)
		defer f.noticeTo(os.Stderr)
		fmt.Println(twoOwnersLine(v.TwoOwners.fenced(f)))
	}
	now := time.Now()
	fmt.Println(pilotLine(reply.PilotLight, now))
	lines := pilotRelayLines(reply.PilotLight, now, p.state)
	for _, line := range lines {
		fmt.Println(line)
	}
	// Once the owner has had Pilot Light, as status decides, and not again after a closed
	// purchase's words gave it.
	if v := reply.PilotLight; v != nil && (v.Active || v.Refused) {
		if code := savedCode(p.state); code != "" && !strings.Contains(strings.Join(lines, "\n"), code) {
			fmt.Printf("Computer code: %s. Support asks for it to add this computer to a purchase.\n", code)
		}
	}
	return nil
}

// stopWatchHere stops the relay's watch for a connector that isn't running, as its own
// stop would, so uninstalling one that stopped or broke brings no Offline Alert.
func stopWatchHere(stateDir string) error {
	lock, err := lockStateDir(stateDir)
	if err != nil {
		return err
	}
	defer lock.Close()
	proofs, connector, relay, err := savedWatch(stateDir)
	if err != nil {
		return err
	}
	var errs []error
	for _, proof := range proofs {
		_, _, err := sendStop(relay, proof, connector, 0)
		errs = append(errs, err)
	}
	return errors.Join(errs...)
}

// savedWatch is the purchases the Pilot Light state saved in stateDir may have the relay
// watching for the Offline Alert under (see mayWatch), each to be stopped, the connector
// it's for, and the relay to stop them at, with the stored purchase's pass as pilot.pass
// gives it: the one it took a watch under, and another's check-in with no answer. It
// reads the state and writes none, and takes no lock: openPilot would make a state where
// none was, or move a damaged one away.
func savedWatch(stateDir string) (proofs []string, connector string, relay *push.Relay, err error) {
	relay = &push.Relay{Base: relayURL()}
	data, err := jsonfile.ReadFile(pilotPath(stateDir))
	if errors.Is(err, fs.ErrNotExist) {
		return nil, "", relay, nil
	}
	if err != nil {
		return nil, "", relay, err
	}
	var st pilotState
	if json.Unmarshal(data, &st) != nil {
		st = salvagePilot(data) // what reads of it, as openPilot keeps
	}
	if st.Watched != "" {
		proofs = append(proofs, st.Watched)
	}
	if u := st.Unanswered; u != nil && u.Proof != st.Watched {
		proofs = append(proofs, u.Proof)
	}
	relay.Pass = st.passFor
	return proofs, st.Connector, relay, nil
}

// pilotLightUsage is the pilot-light command's.
const pilotLightUsage = "usage: ovenlight pilot-light [alerts on|off|default | alerts quiet HH:MM-HH:MM|off]"

// pilotLightRequest is the request for the pilot-light command's arguments: none, alerts
// on, off or default, or alerts quiet with a window or off. The daemon checks the window.
func pilotLightRequest(pos []string) (controlRequest, error) {
	req := controlRequest{Cmd: "pilot-light"}
	var change any
	switch {
	case len(pos) == 0:
		return req, nil
	case len(pos) == 1 && pos[0] == "uninstalling":
		// What the uninstall scripts run before they remove the service, so the relay stops
		// watching this computer and no Offline Alert follows. It isn't in the usage.
		return controlRequest{Cmd: "uninstalling"}, nil
	case len(pos) == 2 && pos[0] == "alerts" && (pos[1] == "on" || pos[1] == "off"):
		change = map[string]bool{"on": pos[1] == "on"}
	case len(pos) == 2 && pos[0] == "alerts" && pos[1] == "default":
		change = map[string]*bool{"on": nil}
	case len(pos) == 3 && pos[0] == "alerts" && pos[1] == "quiet" && pos[2] == "off":
		change = map[string]*quietHours{"quiet": nil}
	case len(pos) == 3 && pos[0] == "alerts" && pos[1] == "quiet" && strings.Contains(pos[2], "-"):
		from, to, _ := strings.Cut(pos[2], "-")
		change = map[string]quietHours{"quiet": {From: from, To: to}}
	default:
		return req, usageError(pilotLightUsage)
	}
	req.Alerts, _ = json.Marshal(change)
	return req, nil
}

func upperFirst(s string) string {
	if s == "" {
		return s
	}
	return strings.ToUpper(s[:1]) + s[1:]
}

// thousands writes n with a comma between each three digits, as 155,000.
func thousands(n int) string {
	s := fmt.Sprint(n)
	for i := len(s) - 3; i > 0; i -= 3 {
		s = s[:i] + "," + s[i:]
	}
	return s
}

// relayReasons are what the relay's refusal codes mean for this computer, for status's
// lines. relayRefusal words its errors from the same facts.
var relayReasons = map[string]string{
	push.CodeTooManyConnectors: "this purchase is " + connectorLimit,
	push.CodeClosed:            "support closed this purchase to all but the computers it named",
	push.CodeNotSubscribed:     "it didn't accept this computer's purchase",
	push.CodeRateLimited:       "it asked for a pause",
	push.CodeOverQuota:         "this computer's mailbox is full (1 GiB or " + thousands(maxBoxObjects) + " files)",
}

// deliversMore is when the relay delivers notifications again after its day's are used, at
// now: until, its Retry-After's end.
func deliversMore(until, now time.Time) string {
	return "It delivers more from " + clockAt(until, now) + "."
}

// connectorLimit is the relay's limit on the computers one purchase covers, how a place
// frees, and the way to free one sooner. Each caller ends it with a period: status and the
// last-refusal line put it after "this purchase is " (relayReasons) in a sentence of
// theirs, and notify's refusal (relayRefusal) puts it after "This Pilot Light purchase
// is " as sentences of its own. The connector can't tell whose the other computers are, so
// the words carry the "if".
const connectorLimit = "in use on the 10 computers it allows. A place frees 30 days after its computer last reached the relay. If some of them aren't yours, write to " +
	supportEmail + " with the codes that ovenlight pilot-light shows on the computers to keep"

// supportEmail is where owners write to Ovenlight's support, as the phones' Support says.
const supportEmail = "team@snowyghost.com"

// computerCode is what support names a computer by when it closes a purchase to the rest
// (push.CodeClosed): a one-way code of its connector ID, which stays between the computer
// and the relay, and which the relay derives the same way. "" for an ID that isn't one: a
// connector ID has a push grant's shape.
func computerCode(id string) string {
	if !push.ValidGrant(id) {
		return ""
	}
	sum := sha256.Sum256([]byte("ovenlight computer code v1:" + id))
	h := hex.EncodeToString(sum[:10])
	return h[:4] + "-" + h[4:8] + "-" + h[8:12] + "-" + h[12:16] + "-" + h[16:]
}

// computerCode is this computer's code, from the connector ID Pilot Light keeps, "" with
// none.
func (d *daemon) computerCode() string {
	if d.pilot == nil {
		return ""
	}
	return computerCode(d.pilot.connectorID())
}

// savedCode is the computer code of the connector ID saved in stateDir, "" when none reads.
func savedCode(stateDir string) string {
	_, id, _, err := savedWatch(stateDir)
	if err != nil {
		return ""
	}
	return computerCode(id)
}

// closedFix is what the owner does about a purchase support closed (push.CodeClosed):
// support finds the purchase by the receipt's order number and adds this computer by its
// code.
func closedFix(stateDir string) string {
	const ask, again = "To add this computer, write to " + supportEmail + " with the order number on your Pilot Light receipt",
		" Pilot Light starts again on its own once support adds it."
	if code := savedCode(stateDir); code != "" {
		return ask + " and this computer's code, " + code + "." + again
	}
	return ask + ", and say this computer shows no code." + again
}

// clockAt is a time as the pilot lines show it, "3:04 PM", with its date when it isn't
// today at now.
func clockAt(t, now time.Time) string {
	t, now = t.Local(), now.Local()
	if y, m, d := t.Date(); y == now.Year() && m == now.Month() && d == now.Day() {
		return t.Format("3:04 PM")
	}
	return t.Format("3:04 PM on 2 Jan 2006")
}

// onComputer is the view with the times it carries on the relay's clock on this
// computer's, to show them (see pilotView.RelayAheadSeconds).
func (v pilotView) onComputer() *pilotView {
	for _, t := range []**time.Time{&v.Expires, &v.MailboxHeldUntil} {
		if *t != nil {
			u := (*t).Add(-time.Duration(v.RelayAheadSeconds) * time.Second)
			*t = &u
		}
	}
	return &v
}

// mailboxLine is what holds Pilot Light's mailbox back at now, for status and doctor: a
// hold, or copies waiting for the relay's next day or thinned to last this one, and fix,
// what the owner can do when the purchase's spending brought it. Empty while nothing
// holds it back.
func mailboxLine(v *pilotView, now time.Time, stateDir string) (line, fix string) {
	const fewer = "Keep fewer apps warm for everyone, on this computer or your others (ovenlight publish --slug <slug> --keep-warm owner), to use fewer of the relay's writes each day."
	relayNow := mailbox.RelayDate(now.Add(time.Duration(v.RelayAheadSeconds) * time.Second)) // as the relay's last answer put it
	day := clockAt(mailbox.WireOnComputer(now, relayNow, mailbox.Wire(dayEnd(relayNow))), now)
	v = v.onComputer()
	switch {
	case v.MailboxHeldUntil != nil && v.MailboxRemovalsHeld:
		return fmt.Sprintf("Pilot Light's mailbox sends nothing until %s, removals included: the relay's daily room for them is spent.", clockAt(*v.MailboxHeldUntil, now)), ""
	case v.Copies == copiesWaiting:
		return fmt.Sprintf("Saved copies stop updating until 00:00 UTC (%s), when Pilot Light's daily limit resets. Removals still reach phones while the relay's daily room for them lasts.", day), fewer
	case v.MailboxHeldUntil != nil && v.MailboxCopiesOnly:
		return fmt.Sprintf("Pilot Light sends no new copies to its mailbox until %s: the relay asked for a pause. Removals still reach phones while the relay's daily room for them lasts.", clockAt(*v.MailboxHeldUntil, now)), fewer
	case v.MailboxHeldUntil != nil && v.MailboxHeldFor == push.CodeClosed:
		return fmt.Sprintf("Pilot Light's mailbox is paused until %s: %s.", clockAt(*v.MailboxHeldUntil, now), relayReasons[push.CodeClosed]), closedFix(stateDir)
	case v.MailboxHeldUntil != nil:
		return fmt.Sprintf("Pilot Light's mailbox is paused until %s: the relay refused it (%s).", clockAt(*v.MailboxHeldUntil, now), v.MailboxHeldFor), ""
	case v.Copies == copiesThinned:
		return fmt.Sprintf("Copies update less often so the relay's daily writes last until 00:00 UTC (%s). Yours go first.", day), fewer
	}
	return "", ""
}

// pilotRelayLines are the relay's last answers that pilotLine leaves out, at now: a
// paused mailbox, or copies waiting or thinned (see mailboxLine), the last refusal, since
// when it has taken no check-in from this computer and the last one it took. None for a
// field that isn't set.
func pilotRelayLines(v *pilotView, now time.Time, stateDir string) []string {
	if v == nil {
		return nil
	}
	var lines []string
	line, fix := mailboxLine(v, now, stateDir)
	if line != "" {
		lines = append(lines, strings.TrimSpace(line+" "+fix))
	}
	if v.LastRefusal != "" && v.LastRefusalAt != nil {
		why := fmt.Sprintf(" (%s)", v.LastRefusal)
		if r, ok := relayReasons[v.LastRefusal]; ok {
			why = ": " + r
		}
		if v.LastRefusal == v.RefusedFor {
			why = "" // pilotLine says it
		}
		day := v.LastRefusalReason == push.ReasonDay && v.LastRefusalUntil != nil
		if day {
			why = ": your apps, on all your computers, had used the 2,000 notifications a day it delivers, counting each phone one reaches"
		}
		refused := fmt.Sprintf("Pilot Light's relay last refused this computer at %s%s.", clockAt(*v.LastRefusalAt, now), why)
		if day {
			refused += " " + deliversMore(*v.LastRefusalUntil, now)
		}
		if v.LastRefusal == push.CodeClosed && (v.MailboxHeldUntil == nil || v.MailboxHeldFor != push.CodeClosed) {
			refused += " " + closedFix(stateDir) // said once, by the mailbox's line when it holds for the same
		}
		lines = append(lines, refused)
	}
	if line := unheardLine(v, now); line != "" {
		lines = append(lines, line)
	}
	if v.CheckedIn != nil {
		lines = append(lines, fmt.Sprintf("Pilot Light's relay last accepted an offline-alert check-in at %s.", clockAt(*v.CheckedIn, now)))
	}
	return lines
}

// unheardLine says since when the relay has taken no check-in from this computer, so that it
// isn't watching for the Offline Alert, for status, pilot-light and doctor: "" while it has.
func unheardLine(v *pilotView, now time.Time) string {
	if v == nil || v.UnheardSince == nil {
		return ""
	}
	return fmt.Sprintf("Pilot Light hasn't had a check-in from this computer since %s, so no Offline Alert would come now. This computer keeps trying by itself.", clockAt(*v.UnheardSince, now))
}

// twoOwnersLine says, for status and pilot-light, that two people's nodes leave the
// computer no owner, whether or not Pilot Light is on.
func twoOwnersLine(two *twoOwners) string {
	return "No one owns this computer: its apps are signed in to two Tailscale accounts (" + two.String() + "), so the admin API turns both away, " +
		"and notifications and offline alerts reach neither account's phones. `ovenlight doctor` says which app to sign in again."
}

// pilotLine is Pilot Light at now, for status and pilot-light: a line, and while it's on, a
// line each for the Offline Alert and any quiet hours.
func pilotLine(v *pilotView, now time.Time) string {
	if v == nil {
		return "Pilot Light: restart the connector to use it."
	}
	v = v.onComputer()
	devices := plural(v.Devices, "phone") + " registered in all"
	switch {
	case v.Refused && (v.RefusedFor == push.CodeTooManyConnectors || v.RefusedFor == push.CodeClosed):
		return fmt.Sprintf("Pilot Light: off on this computer, since %s. %s.", relayReasons[v.RefusedFor], upperFirst(devices))
	case v.Active:
		on := "Pilot Light: on"
		switch {
		case v.Expires == nil:
		case v.Expires.After(now):
			on += ", this period runs to " + v.Expires.Local().Format("2 Jan 2006")
		default:
			on += fmt.Sprintf(", renewing: the purchase this computer holds ran to %s, and Pilot Light's relay checks its renewal with the store that sold it", v.Expires.Local().Format("2 Jan 2006"))
		}
		on += "\n  Offline Alert: " + offlineAlert(v, now)
		if v.Quiet != nil {
			on += fmt.Sprintf("\n  Quiet hours: %s to %s, this computer's time", v.Quiet.From, v.Quiet.To)
		}
		return on
	case v.Refused:
		// A refund leaves the period's end ahead, which the purchase never ran to.
		ran := ""
		if v.Expires != nil && !v.Expires.After(now) {
			ran = ", which ran to " + v.Expires.Local().Format("2 Jan 2006")
		}
		return fmt.Sprintf("Pilot Light: Pilot Light's relay no longer accepts the purchase this computer holds%s. "+
			"Once the subscription is active again, or you subscribe again, open Ovenlight on the phone with the subscription. %s.", ran, upperFirst(devices))
	}
	// The settings apply once it's on.
	alert := alertOff(v)
	switch {
	case v.Alerts && v.AlertsDefault:
		alert = "on (the default, since this computer isn't a laptop that sleeps when closed)"
	case v.Alerts:
		alert = "on"
	}
	if v.Quiet != nil {
		alert += fmt.Sprintf(", quiet hours %s to %s (this computer's time)", v.Quiet.From, v.Quiet.To)
	}
	return "Pilot Light: off on this computer. If you already have it, open Ovenlight on your phone while this computer is awake. " +
		"Otherwise, it's a subscription you can start in Ovenlight under Settings > Pilot Light. With Pilot Light, the offline alert will be " + alert + "."
}

// alertOff says the Offline Alert is off, and how to turn it on.
func alertOff(v *pilotView) string {
	if v.AlertsDefault {
		return "off (the default for a laptop that sleeps when closed, and `ovenlight pilot-light alerts on` turns it on)"
	}
	return "off (`ovenlight pilot-light alerts on` turns it on)"
}

// offlineAlert says, while Pilot Light is on, whether the Offline Alert is and which of the
// owner's phones it's for.
func offlineAlert(v *pilotView, now time.Time) string {
	switch {
	case !v.Alerts:
		return alertOff(v)
	case v.SleepWatchedElsewhere:
		return "on, but another Pilot Light purchase is watching this computer, so the relay accepts no check-in under this one (asked again hourly)"
	case v.SleepNoPhone:
		return "on, but none of your phones gets it now. Open Ovenlight on your phone, signed in to Tailscale, while this computer is on."
	}
	alert := "on"
	switch {
	case v.SleepPhones == 1:
		alert += " for your phone"
	case v.SleepPhones > 1:
		alert += fmt.Sprintf(" for %d of your phones", v.SleepPhones)
	}
	if v.SleepPhoneLimit > 0 {
		alert += fmt.Sprintf(", though the relay can't reach %s of yours, past Pilot Light's limit of %d phones", plural(v.SleepPhoneLimit, "phone"), push.SleepLinePhones)
	}
	if stale := phonesQuiet(v, now); stale != "" {
		alert += ". " + stale
	}
	return alert
}

// quietPhone is how long one of the owner's phones goes without saying it takes the offline
// alert before pilot-light asks for Ovenlight to be opened on it.
const quietPhone = 60 * 24 * time.Hour

// phonesQuiet asks for Ovenlight to be opened on any of the owner's phones that has been
// quiet past quietPhone, "" for none. A phone counts as quiet only a day past it, since a
// registration that changed nothing is written again only daily. A phone with no time
// recorded leaves the ask out.
func phonesQuiet(v *pilotView, now time.Time) string {
	const day = 24 * time.Hour
	if len(v.SleepPhonesSeen) != v.SleepPhones {
		return ""
	}
	quiet := 0
	for _, t := range v.SleepPhonesSeen {
		if now.Sub(t) > quietPhone+day {
			quiet++
		}
	}
	over := fmt.Sprintf(" in over %d days: opening Ovenlight on ", quietPhone/day)
	switch {
	case quiet == 0:
		return ""
	case v.SleepPhones == 1:
		return "It hasn't said so" + over + "it checks it still gets the alert."
	case quiet == 1:
		return "One hasn't said so" + over + "each checks it still gets the alert."
	}
	return fmt.Sprintf("%d of them haven't said so", quiet) + over + "each checks it still gets the alert."
}

// countLines say, for each app with any, what Pilot Light's counts saw over the last
// week, with or without a purchase.
func countLines(v *pilotView, apps []appStatus) []string {
	if v == nil {
		return nil
	}
	var lines []string
	for _, a := range v.Apps {
		i := slices.IndexFunc(apps, func(s appStatus) bool { return s.Slug == a.Slug })
		if i < 0 {
			continue
		}
		var said []string
		if a.Refused > 0 {
			them := "them"
			if a.Refused == 1 {
				them = "it"
			}
			said = append(said, fmt.Sprintf("%s had no server to deliver %s", plural(a.Refused, "notification"), them))
		}
		if a.PhoneLimit > 0 {
			said = append(said, fmt.Sprintf("Pilot Light's relay didn't deliver %s to phones past the %d a computer may notify", plural(a.PhoneLimit, "notification"), push.LinePhones))
		}
		if len(a.Waits) > 0 {
			longest := slices.MaxFunc(a.Waits, func(x, y claimWait) int { return cmp.Compare(x.Seconds, y.Seconds) })
			said = append(said, fmt.Sprintf("%s waited for this computer to accept an invite, the longest %s",
				plural(len(a.Waits), "person"), humanDuration(roughly(time.Duration(longest.Seconds)*time.Second))))
		}
		if a.Missing+a.Old > 0 {
			said = append(said, fmt.Sprintf("while this computer couldn't be reached, phones opened it %s with no copy and %s with an old one",
				plural(a.Missing, "time"), plural(a.Old, "time")))
		}
		if a.CopiesOff > 0 {
			why := fmt.Sprintf("Keep Warm keeps none for those people (free to change: ovenlight publish --slug %s --keep-warm everyone)", a.Slug)
			if apps[i].KeepWarm == keepWarmOff {
				why = "Keep Warm is off for it (free to change: --keep-warm owner for your phones, everyone for guests' too)"
			}
			said = append(said, fmt.Sprintf("phones opened it %s with no copy, since %s", plural(a.CopiesOff, "time"), why))
		}
		if a.TooLarge {
			said = append(said, fmt.Sprintf("Pilot Light's mailbox leaves it out, since its copies pass %d MiB or would fill the mailbox past the %s files it can hold",
				maxBoxApp>>20, thousands(maxBoxObjects)))
		}
		for j := 1; j < len(said); j++ {
			said[j] = upperFirst(said[j])
		}
		if len(said) > 0 {
			lines = append(lines, fmt.Sprintf("%s, the last %d days: %s.", apps[i].Name, countsShown, strings.Join(said, ". ")))
		}
	}
	return lines
}

func plural(n int, noun string) string {
	if n == 1 {
		return "1 " + noun
	}
	if noun == "person" {
		return fmt.Sprintf("%d people", n)
	}
	return fmt.Sprintf("%d %ss", n, noun)
}

// roughly rounds a wait to what a person would say: whole hours from two hours, else
// whole minutes.
func roughly(d time.Duration) time.Duration {
	if d >= 2*time.Hour {
		return d.Round(time.Hour)
	}
	return max(time.Minute, d.Round(time.Minute))
}
