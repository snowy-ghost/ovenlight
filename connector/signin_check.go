package main

import (
	"fmt"
	"slices"
	"strings"
	"time"
)

// What status, publish, doctor and the MCP status say of the computer's connection to
// Tailscale and of each app's sign-in there, each in one place.

// offlineAfter is how long a running node is out of touch with Tailscale's servers, by the
// computer's time awake, before the connector says so: a network change or a wake takes
// less to get over.
const offlineAfter = time.Minute

const (
	offlineText = "This computer has lost its connection to Tailscale, so your phone may not be able to open your apps"
	offlineFix  = "If this lasts, check the network and any VPN, proxy or firewall"
	noWayOut    = "The connector can't reach Tailscale yet. It connects by itself once it can"
	clockFix    = "Set this computer's date and time to set themselves automatically"
)

// startingNowhere is whether the node, which isn't known to need a login, has waited
// loginLinkWait for Tailscale's servers.
func startingNowhere(st NodeStatus) bool { return st.State == "starting" && st.NoServer }

// offlineChecks warn of the running apps out of touch with Tailscale: once for the computer
// when that's all of several, or else each app by name. An app whose device was removed from
// the tailnet looks as one with no network does, and only a restart has it ask for a sign-in.
// In an outage the apps can pass offlineAfter at different times, so the restart waits a few
// minutes. Phones already connected can go on, so none fails.
func offlineChecks(apps []NodeStatus, p *paths) []Check {
	running, out := 0, []Check{}
	restart := restartFix(p) + ". Then ovenlight status shows how to sign it in again"
	for _, st := range apps {
		if st.Backend == "Running" {
			running++
		}
		if st.Offline {
			out = append(out, Check{ID: "connection", App: st.Slug, Status: statusWarn, Actor: actorPerson,
				Fix:     "If this lasts for a few minutes, " + strings.ToLower(restart[:1]) + restart[1:],
				Message: st.Name + " has lost its connection to Tailscale, while another app on this computer still has one. It may have been removed from the tailnet"})
		}
	}
	switch {
	case len(out) == 0 || len(out) < running:
		return out
	case running == 1:
		out[0].Message = offlineText
		out[0].Fix = offlineFix + ". If those are fine, the app may have been removed from the tailnet. " + restart
		return out
	}
	return []Check{{ID: "connection", Status: statusWarn, Message: offlineText + ". It reconnects by itself", Fix: offlineFix, Actor: actorPerson}}
}

// signInEnds is when the node's sign-in to Tailscale ends, while that's ahead and no
// further than keyExpiryWarning, else nil. Once it has ended, or the node waits for a login
// already, the sign-in check speaks.
func signInEnds(st NodeStatus, now time.Time) *time.Time {
	if st.KeyExpiry == nil || st.keyExpired(now) || st.State == "needs-login" || st.KeyExpiry.Sub(now) >= keyExpiryWarning {
		return nil
	}
	return st.KeyExpiry
}

// signInEndsLine is the line on a sign-in that ends at ends (see signInEnds).
func signInEndsLine(name string, ends, now time.Time) string {
	ends, now = ends.Local(), now.Local()
	day := func(t time.Time) time.Time { return time.Date(t.Year(), t.Month(), t.Day(), 0, 0, 0, 0, time.UTC) }
	in := "today"
	if days := int(day(ends).Sub(day(now)) / (24 * time.Hour)); days > 0 {
		in = "in " + plural(days, "day")
	}
	return fmt.Sprintf("%s's sign-in to Tailscale ends %s, on %s. ovenlight doctor says how to keep it on.", name, in, ends.Format("2 Jan 2006"))
}

// wrongAccount is whether the untagged node is signed in as someone other than the owner
// the config records, whose phone then can't find the app.
func wrongAccount(st NodeStatus) bool {
	return st.NodeUser != "" && len(st.Tags) == 0 && st.State != "needs-login" && !sameUser(st.NodeUser, st.Owner)
}

func wrongAccountText(st NodeStatus, quote func(string) string) string {
	return fmt.Sprintf("%s is signed in to Tailscale as %s, not as %s, so your phone can't find it", st.Name, quote(st.NodeUser), st.Owner)
}

// wrongAccountCheck says who the node is signed in as when that isn't the owner, and how
// the person signs it in again, or is nil.
func wrongAccountCheck(st NodeStatus, p *paths, quote func(string) string) *Check {
	if !wrongAccount(st) {
		return nil
	}
	return &Check{ID: "wrong-account", App: st.Slug, Status: statusWarn, Actor: actorPerson, URL: consoleMachines,
		Message: wrongAccountText(st, quote),
		Fix: fmt.Sprintf("In the Tailscale admin console signed in as %s, remove %s (Machines). %s: open it in a private browser window and sign in as %s",
			quote(st.NodeUser), st.Slug, restartLoginFix(p), st.Owner)}
}

// signInWarnings are status's lines on the computer's connection and its apps' sign-ins,
// each login fenced by quote unless it's the recorded owner's.
func signInWarnings(apps []NodeStatus, now time.Time, p *paths, quote func(string) string) []string {
	var lines []string
	for _, c := range offlineChecks(apps, p) {
		fix := c.Fix
		if c.App != "" { // it restarts the connector
			fix = "Fix (you, not an agent): " + fix
		}
		lines = append(lines, c.Message+". "+fix+".")
	}
	if len(lines) == 0 && slices.ContainsFunc(apps, startingNowhere) {
		lines = append(lines, noWayOut+". "+offlineFix+".")
	}
	for _, st := range apps {
		if ends := signInEnds(st, now); ends != nil {
			lines = append(lines, signInEndsLine(st.Name, *ends, now))
		}
		if wrongAccount(st) {
			lines = append(lines, wrongAccountText(st, quote)+".")
		}
	}
	return lines
}

// noServerFix is what the person does about a node that can't reach Tailscale's login
// server, whose last login error is loginErr. A clock far off makes a certificate look
// expired, or not yet valid, and Go words both alike on every system.
func noServerFix(loginErr string) string {
	if strings.Contains(loginErr, "certificate has expired or is not yet valid") {
		return clockFix
	}
	return "Check this computer's network connection, and any VPN, proxy or firewall that may block Tailscale"
}

// loginRefused is whether Tailscale refused the login of a shareable app's new node, which
// nobody signs in to, rather than not answering it.
func loginRefused(st NodeStatus) bool {
	return st.State == "needs-login" && st.LoginErr != "" && !unansweredLogin.MatchString(st.LoginErr)
}

// refusedText says that Tailscale refused a shareable app's new node, and why.
func refusedText(name, loginErr string) string {
	return fmt.Sprintf("Tailscale didn't accept %s's new device: %s", name, strings.TrimSuffix(loginErr, "."))
}

func refusedFix(slug string) string {
	return "Once that's settled, run `" + reshareCommand(slug) + "`"
}
