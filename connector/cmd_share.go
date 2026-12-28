package main

import (
	"cmp"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"maps"
	"os"
	"regexp"
	"runtime"
	"slices"
	"strings"
	"text/tabwriter"
	"time"

	"golang.org/x/term"

	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
)

// parseInterspersed parses flags that may come after positional arguments
// (`share coach --to Sam`) and returns the positional ones, with where each is in args.
func parseInterspersed(fs *flag.FlagSet, args []string) (pos []string, at []int) {
	rest := args
	for {
		fs.Parse(rest)
		rest = fs.Args()
		if len(rest) == 0 {
			return pos, at
		}
		pos, at = append(pos, rest[0]), append(at, len(args)-len(rest))
		rest = rest[1:]
	}
}

// parseArgs parses flags anywhere in args and returns the positional arguments, refusing
// any past the first n before the command does anything. An unquoted value with a space,
// as in --name Brand New, leaves such a stray word, and the flag package would stop at it
// and drop the flags after it, such as --config.
func parseArgs(fs *flag.FlagSet, args []string, n int) ([]string, error) {
	pos, at := parseInterspersed(fs, args)
	if len(pos) > n {
		return nil, strayArgument(fs, args, at[n], n, pos)
	}
	return pos, nil
}

// usageError is an error in how a command was typed, as a flag error is, so the
// connector exits with 2 for it as the flag package does.
type usageError string

func (e usageError) Error() string { return string(e) }

// strayArgument refuses args[i], naming the flag whose value comes before it when there
// is one. n is how many positional arguments the command takes, and words are the ones
// typed, which a command with no --name quotes as its example. A command that takes no
// argument, or a slug, which never holds a space, shows its usage.
func strayArgument(fs *flag.FlagSet, args []string, i, n int, words []string) error {
	word, name, value := args[i], "", ""
	switch {
	case i >= 1 && strings.HasPrefix(args[i-1], "-") && strings.Contains(args[i-1], "="):
		name, value, _ = strings.Cut(args[i-1], "=") // --name=Brand New
	case afterValue(fs, args, i):
		name, value = args[i-2], args[i-1] // --name Brand New
	}
	if stringFlag(fs, name) {
		// Values as typed, in plain quotes: %q would double a Windows path's backslashes.
		return usageError(fmt.Sprintf(`unexpected argument %q after %s "%s": put a value with spaces in quotes, such as %s "%s"`, word, name, value, name, value+" "+word))
	}
	if n == 0 && fs.Lookup("name") == nil || n == 1 && strings.Contains(commandUsage(fs.Name()), "ovenlight "+fs.Name()+" <slug>") {
		return usageError(fmt.Sprintf("unexpected argument %q, which \"ovenlight %s\" doesn't take. Usage:\n%s", word, fs.Name(), strings.TrimRight(commandUsage(fs.Name()), "\n")))
	}
	if len(words) > 0 && fs.Lookup("name") == nil {
		return usageError(fmt.Sprintf(`unexpected argument %q: put a value with spaces in quotes, such as ovenlight %s "%s"`, word, fs.Name(), strings.Join(words, " ")))
	}
	return usageError(fmt.Sprintf(`unexpected argument %q: put a value with spaces in quotes, such as --name "Brand New" or --run 'npm start'`, word))
}

// afterValue reports whether args[i] directly follows a string flag's value given
// without =, as Projects does in --dir My Projects.
func afterValue(fs *flag.FlagSet, args []string, i int) bool {
	return i >= 2 && strings.HasPrefix(args[i-2], "-") && !strings.Contains(args[i-2], "=") && !strings.HasPrefix(args[i-1], "-") && stringFlag(fs, args[i-2])
}

// stringFlag reports whether the flag, such as --name, takes a string.
func stringFlag(fs *flag.FlagSet, name string) bool {
	f := fs.Lookup(strings.TrimLeft(name, "-"))
	if f == nil {
		return false
	}
	g, ok := f.Value.(flag.Getter)
	if !ok {
		return false
	}
	_, isString := g.Get().(string)
	return isString
}

// requireTerminal keeps access grants in a person's hands. It is a guard against
// accidents, not a sandbox. command is the line for the person to run (see
// terminalCommand).
func requireTerminal(what, command string) error {
	if !fromTerminal() {
		return fmt.Errorf("%s changes who can open your apps, so you run it yourself in a terminal window. %s and run:\n  %s", what, openTerminal(runtime.GOOS), command)
	}
	return nil
}

func openTerminal(goos string) string {
	if goos == "windows" {
		return "Open PowerShell"
	}
	return "Open one"
}

// terminalCommand is the command that was run, sub and its arguments as given, for a
// refusal to print for the person to run in a terminal: each argument quoted for this
// computer's shell (see shellQuote), unless every shell reads it as it is.
func terminalCommand(sub string, args []string) string {
	line := ovenlightCommand() + " " + sub
	for _, a := range args {
		if !plainArgument.MatchString(a) {
			a = shellQuote(a)
		}
		line += " " + a
	}
	return line
}

// plainArgument is an argument POSIX shells, PowerShell and cmd.exe all read as it is.
var plainArgument = regexp.MustCompile(`^[A-Za-z0-9_./:=+-]+$`)

func daemonRequired(p *paths, err error) error {
	if errors.Is(err, errDaemonDown) {
		return fmt.Errorf("%w. %s", err, startFix(p))
	}
	return err
}

func cmdShare(args []string) error {
	fs, p := newFlags("share")
	to := fs.String("to", "", "who the invite is for, as you'd call them")
	existing := fs.Bool("existing", false, "the invite is for someone you already share with, named by --to")
	person := fs.String("person", "", "the invite is for someone you already share with, by person `ID` (see ovenlight guests)")
	confirm := fs.String("confirm", "", "the person's `ID`, for someone who named themselves on a group link")
	cancelID := fs.String("cancel", "", "withdraw an unused invite, by its ID")
	review := fs.Bool("review", false, "an invite for an app store's review: valid 90 days, on up to 10 devices")
	group := fs.String("group", "", "a link for a group chat, labeled as you call the group: valid 3 days, for up to 10 phones, each joining under the name its person types")
	owner := fs.String("owner", "", "with no owner recorded: your Tailscale login (default: the user who owns the app nodes)")
	label := fs.String("owner-label", "", `with no owner recorded: how guests see you, for example "Sam"`)
	pos, err := parseArgs(fs, args, 1)
	if err != nil {
		return err
	}

	if *cancelID != "" {
		if len(pos) > 0 {
			return usageError("usage: ovenlight share --cancel <id>")
		}
		reply, err := callDaemonWith(p.state, controlRequest{Cmd: "share-cancel", ID: *cancelID}, time.Minute)
		if err != nil {
			return daemonRequired(p, err)
		}
		fence := newFence(othersChose) // as guests fences them, since agents reach this too
		defer fence.noticeTo(os.Stderr)
		fmt.Printf("Canceled invite %s for %s%s.\n", reply.Invite.ID, fence.invitee(*reply.Invite), keyFate(*reply.Invite))
		switch n := reply.StillJoined; {
		case n == 1:
			fmt.Printf("1 device that joined with it keeps the app. To remove it too: ovenlight revoke %s\n", reply.Invite.ID)
		case n > 1:
			fmt.Printf("%d devices that joined with it keep the app. To remove them too: ovenlight revoke %s\n", n, reply.Invite.ID)
		}
		for _, e := range reply.CancelErrors {
			fmt.Printf("Warning: %s\n", e)
		}
		return nil
	}

	if len(pos) != 1 || *person != "" && (*to != "" || *existing) || *group != "" && (*to != "" || *existing || *person != "" || *review || *confirm != "") {
		return usageError(`usage: ovenlight share <slug> [--to "Name" [--existing] | --person <id>] [--confirm <id>] [--review], or ovenlight share <slug> --group "Label"`)
	}
	if err := requireTerminal("share", terminalCommand("share", args)); err != nil {
		return err
	}
	if *to == "" && *person == "" && *group == "" {
		fmt.Print("Who is the invite for? Type their name: ")
		*to = readLine(os.Stdin)
	}
	for _, v := range []string{*to, *person, *group, *owner, *label} {
		// A token pasted at the wrong prompt or flag would be saved and shown as a name.
		if strings.HasPrefix(strings.TrimSpace(v), "tskey-") {
			return errors.New("that looks like a Tailscale key, not a name. It was shown on your screen, so revoke it on Tailscale's Keys page and make a new one.")
		}
	}
	if *person == "" && *group == "" && (*to == "" || !*existing) { // before any setup, which would be for nothing
		if _, err := validGuestName(*to); err != nil {
			return err
		}
	}
	stopped, failed, err := setUpSharing(p, pos[0], *owner, *label)
	if err != nil || stopped {
		return err
	}
	if cfg, err := LoadConfig(p.config); err == nil {
		// Of an app that isn't shareable, the connector's answer says what's wrong.
		if app, ok := cfg.Find(pos[0]); ok && app.Shareable && !inviteAnyway(p, cfg, app, failed) {
			return nil
		}
	}
	reply, err := callDaemonWith(p.state, controlRequest{Cmd: "share", Slug: pos[0], guestRef: guestRef{To: *to, Person: *person, Existing: *existing, Confirm: *confirm},
		Review: *review, Group: *group}, time.Minute)
	if err != nil {
		return daemonRequired(p, withConfirmRerun(reply, err, "share", args))
	}
	if *review {
		printReviewInvite(reply.Share)
		printLockLine(p, pos[0])
		return nil
	}
	printInvite(reply.Share)
	printLockLine(p, pos[0])
	if cfg, err := LoadConfig(p.config); err == nil {
		if app, ok := cfg.Find(pos[0]); ok {
			if line := keepWarmShareLine(app, reply.Share.Starter); line != "" {
				fmt.Printf("\n%s\n", line)
			}
		}
	}
	return nil
}

// readLine reads one line a byte at a time, leaving the rest for the next prompt.
func readLine(in io.Reader) string {
	var line []byte
	b := make([]byte, 1)
	for len(line) < 4096 {
		if n, err := in.Read(b); n == 0 || err != nil || b[0] == '\n' {
			break
		}
		line = append(line, b[0])
	}
	return strings.TrimSpace(string(line))
}

// shareSteps are the setup steps share runs, in a terminal, for an app whose sharing
// isn't set up: what auth set does, and what publish --slug <slug> --shareable does,
// without its Keep Warm question (the line after the invite says how). Tests replace them.
var shareSteps = struct {
	token     func(p *paths, fits func([]tsapi.Device) error) error
	shareable func(p *paths, slug, owner, label string) error
}{
	token: func(p *paths, fits func([]tsapi.Device) error) error {
		return storeToken(p, "", "Paste it here (it won't be shown): ", fits)
	},
	shareable: func(p *paths, slug, owner, label string) error {
		return publish([]string{"--config", p.config, "--state", p.state, "--slug", slug, "--shareable", "--owner", owner, "--owner-label", label}, false)
	},
}

// setUpSharing sets sharing up for a published app before its first invite: it stores an
// API access token when none is stored, then makes the app shareable when it isn't. It
// adds no step of its own, so stopping part-way leaves what the separate commands leave.
// owner and label record the first owner, as publish's --owner and --owner-label do. It
// reports whether the person said no part-way, and whether the app failed a check that
// publish --shareable made.
func setUpSharing(p *paths, slug, owner, label string) (stopped, failed bool, err error) {
	cfg, err := LoadConfig(p.config)
	if err != nil {
		return false, false, err
	}
	if (owner != "" || label != "") && cfg.Owner != "" { // publish's rule, before any question
		return false, false, errors.New("--owner and --owner-label record the first owner, and one is recorded already: `ovenlight setup-sharing --owner` changes it")
	}
	app, ok := cfg.Find(slug)
	_, credErr := loadCredentials(p.config)
	needToken := errors.Is(credErr, tsapi.ErrNoCredentials)
	if !ok || (!needToken && app.Shareable) {
		return false, false, nil // the connector's answer says what's wrong, as before
	}
	reply, err := callDaemon(p.state, "status", 10*time.Second)
	if err != nil {
		return false, false, daemonRequired(p, err) // before any question
	}
	if needToken = needToken && !reply.Dev; !needToken && app.Shareable { // a development server needs none
		return false, false, nil
	}
	stored := false
	if needToken {
		fmt.Println("Sharing needs a Tailscale API access token, so Ovenlight can make invites and change your tailnet policy for your guests. You need to be an owner or admin of your Tailscale network.")
		if cfg.Owner == "" { // the first setup
			fmt.Println("If you plan to rename your Tailscale network, do it before you share: a new name breaks the links guests already have.")
		}
		fmt.Printf("Make the token on this page:\n  %s\n", consoleKeys)
		if ownerWatching() { // as publish opens its links; auth set only prints this one
			openBrowser(consoleKeys)
		}
		var fits func([]tsapi.Device) error
		if !app.Shareable { // what making it shareable would refuse, before the token is kept
			fits = func(devices []tsapi.Device) error { return oneConnectorHere(p, cfg, devices) }
		}
		if err := shareSteps.token(p, fits); err != nil {
			return false, false, err
		}
		stored = true
	}
	kept := func() {
		if stored {
			fmt.Println("The API access token you pasted stays stored, so the next share skips that step.")
		}
	}
	if !app.Shareable {
		fmt.Println()
		if err := shareSteps.shareable(p, slug, owner, label); errors.Is(err, errFailsCheck) {
			failed = true
		} else if err != nil {
			kept()
			return false, false, err
		}
		if cfg, err = LoadConfig(p.config); err != nil {
			return false, false, err
		}
		if app, _ := cfg.Find(slug); !app.Shareable {
			fmt.Println("No invite made.")
			kept()
			return true, false, nil
		}
	}
	fmt.Println() // between the setup and the invite
	return false, failed, nil
}

// inviteAnyway asks, before an invite, whether to make it for an app that would hand its
// guests more than its pages (see exposure). It says when the app's files couldn't be
// checked, and warns of an app that failed publish's checks for another reason.
func inviteAnyway(p *paths, cfg *Config, app App, failed bool) bool {
	if !failed { // else publish has waited for it
		waitAnswering(app, func(line string) { fmt.Println(line) })
	}
	var shows []string
	unchecked := false
	for _, c := range exposure(p, cfg, app, func(s string) string { return s }) {
		switch {
		case c.Status == statusFail:
			shows = append(shows, app.Name+" "+c.shows)
		case c.ID == "served-files" && c.Status != statusOK:
			unchecked = true
			why := "refused every request"
			if c.unanswered != "" {
				why = "didn't answer"
			}
			fmt.Printf("%s %s, so its files weren't checked.\n", app.Name, why)
		}
	}
	switch {
	case len(shows) > 0:
		if !askYes(strings.Join(shows, " ") + " Make the invite anyway? Type yes, or press Return for no: ") {
			fmt.Printf("No invite made. To see what to change, run: ovenlight check %s\n"+
				"%s stays shareable, so an invite can still be made from your phone. To make it private again, run ovenlight unpublish %s%s, then publish it again.\n",
				app.Slug, app.Name, app.Slug, pathFlags(p))
			return false
		}
	case failed:
		fmt.Printf("Warning: %s fails a check above. Fix that before anyone opens the invite.\n", app.Name)
	case !unchecked:
		return true
	}
	fmt.Println() // before the invite
	return true
}

// exposure checks what an app gives whoever opens it beyond its pages: its own files, a
// framework's debug pages, or a way in from the network that skips Ovenlight. It asks for
// the app's tailnet name, as check and the guests' phones do.
func exposure(p *paths, cfg *Config, app App, quote func(string) string) []Check {
	host, status, _, _ := tailnetHost(p, app)
	app = withOwner(app, cfg, status)
	page, body, _, _, _ := fetchHome(app, host, quote)
	checks := []Check{servedFilesCheck(app, host, page, body, quote), bindCheck(app)}
	if checks[0].unanswered == "" {
		checks = append(checks, debugCheck(app, host, quote))
	}
	return checks
}

// oneConnectorHere is oneConnector for this connector's own apps, on its list or not (see
// changeAppPolicy).
func oneConnectorHere(p *paths, cfg *Config, devices []tsapi.Device) error {
	st, err := loadSharingState(sharingPath(p.state))
	if err != nil {
		return err
	}
	known := slices.Collect(maps.Keys(cfg.sharedUnlisted(&st)))
	for _, a := range cfg.Apps {
		known = append(known, a.Slug)
	}
	return oneConnector(devices, known, p.state)
}

// printLockLine says, when the app's node finds Tailnet Lock on, that each phone joining
// with the invite waits to be signed.
func printLockLine(p *paths, slug string) {
	reply, err := callDaemon(p.state, "status", 10*time.Second)
	if st := nodeStatus(slug, reply); err == nil && st != nil && st.Lock {
		fmt.Printf("\nYour tailnet has Tailnet Lock on: each phone that joins with this invite can open %s only once you sign it from one of your signing devices. It shows as Locked out on the admin console's Machines page.\n", st.Name)
	}
}

// printReviewInvite shows an invite for an app store's review: the link, how to take it
// back, and notes to paste into the submission.
func printReviewInvite(res *shareResult) {
	if res == nil {
		return
	}
	inv := res.Invite
	fence := newFence(othersChose) // as share --cancel fences them
	defer fence.noticeTo(os.Stderr)
	fmt.Printf("Review invite %s: %s can open %s on up to %d devices. Expires %s.\n",
		inv.ID, fence.invitee(inv), res.AppName, reviewInviteDevices, inv.Expires.Local().Format("Mon 2 Jan 15:04"))
	fmt.Printf("Revoke it once the review is done: ovenlight revoke %s (ovenlight share --cancel %s only stops more devices from joining).\n", inv.ID, inv.ID)
	for _, e := range res.TagErrors {
		fmt.Printf("Warning: %s\n", e)
	}
	fmt.Printf("\nLink (it's a credential until it expires):\n  %s\n", res.Link)
	fmt.Println(joinPageHint)
	fmt.Printf("\nInstructions for the reviewers, to paste into the submission:\n\n%s\n", reviewNotes(res))
}

// reviewNotes is the paste-ready text telling a store's reviewers how to open the shared app.
func reviewNotes(res *shareResult) string {
	app := res.AppName
	return fmt.Sprintf(`Ovenlight opens web apps that their owner runs on their own computer and shares by private invite. There is no account or sign-in.

To open a shared app:
1. Open Ovenlight and choose to join with an invite.
2. Copy the invite link below, then tap Paste (or type it into the field and tap Continue):
%s
3. Tap Join. Once %s is ready, tap Open %s.

The invite works on up to %d devices until %s. If it has run out, let us know and we'll send a new one.

To report a problem with a shared app or stop seeing it: open the app, tap its name at the top of the screen (tap the small handle there if the bar is hidden), and from that menu report a problem or leave %s's apps.`,
		res.Link, app, app, reviewInviteDevices, res.Invite.Expires.UTC().Format("Mon 2 Jan 2006 15:04 MST"), cmp.Or(res.Owner, "the owner"))
}

// printInvite shows a minted invite: link, QR code and a message to send.
func printInvite(res *shareResult) {
	if res == nil {
		return
	}
	inv := res.Invite
	fence := newFence(othersChose) // as share --cancel fences them
	defer fence.noticeTo(os.Stderr)
	if inv.Group {
		fmt.Printf("Group link %s (%s): up to %d phones can open %s, each under the name its person types. Expires %s.\n", inv.ID, inv.To,
			inv.places(), res.AppName, inv.Expires.Local().Format("Mon 2 Jan 15:04"))
		fmt.Printf("To stop more people joining: ovenlight share --cancel %s (those who joined keep the app).\n", inv.ID)
	} else {
		fmt.Printf("Invite %s: %s can open %s. Single use, expires %s.\n", inv.ID, fence.invitee(inv), res.AppName, inv.Expires.Local().Format("Mon 2 Jan 15:04"))
	}
	if len(res.Devices) > 0 {
		fmt.Printf("%s already has %s in your tailnet for another of your apps; it adds %s when the link is opened there.\n",
			fence.invitee(inv), strings.Join(views(res.Devices, fence.wrap), ", "), res.AppName)
	}
	for _, e := range res.TagErrors {
		fmt.Printf("Warning: %s\n", e)
	}
	if term.IsTerminal(int(os.Stdout.Fd())) {
		fmt.Printf("\nScan with the phone's camera:\n")
		if err := writeQR(os.Stdout, res.Link); err != nil {
			fmt.Printf("(no QR code: %v)\n", err)
		}
	}
	if inv.Group {
		fmt.Printf("\nLink (anyone who sees it can join until it's full, expires or you cancel it, so send it only to the group):\n  %s\n", res.Link)
	} else {
		fmt.Printf("\nThis link works like a key: send it only to the person it's for.\n  %s\n", res.Link)
	}
	fmt.Println(joinPageHint)
	if inv.Group {
		fmt.Println("Each phone joins once it reaches this computer, so keep it awake and online while people join.")
	} else {
		fmt.Printf("%s joins once their phone reaches this computer, so keep it awake and online until they have.\n", fence.invitee(inv))
	}
	printAwake("")
	fmt.Printf("\nTo send:\n  %s\n", inviteMessage(res))
}

// joinPageHint is for a phone where the link opens the join page instead of Ovenlight.
// On Android the page's button hands the invite over as an intent: link naming Ovenlight's
// package, and on iPhone it goes through open.ovenlight.app, with Copy Invite and a paste
// in Ovenlight as the fallback, so the terminal never prints the ovenlight:// form: any app
// on the phone may claim the scheme, and the link carries the key.
const joinPageHint = "If the link opens a web page instead of Ovenlight, install Ovenlight if it isn't yet, then open the link again. If the page still opens, tap Open in Ovenlight there. On iPhone, if that opens the page again, tap Copy Invite, then Paste in Ovenlight's Join with Invite."

// inviteMessage is what the owner sends, in a terminal or from Ovenlight's Send Invite.
func inviteMessage(res *shareResult) string {
	// The owner sends this from their own phone or computer, so it speaks as them: a
	// third-person template next to a long link reads like phishing.
	if res.Invite.Group {
		return fmt.Sprintf("I'm sharing %s with you all in Ovenlight, an app for your phone. Open this link on your phone within %s and type your name to join. It works for up to %d phones: %s",
			res.AppName, humanDuration(res.Invite.lifetime()), res.Invite.places(), res.Link)
	}
	return fmt.Sprintf("I'm sharing %s with you in Ovenlight, an app for your phone. Open this link on your phone within %s to join: %s",
		res.AppName, humanDuration(res.Invite.lifetime()), res.Link)
}

func cmdGuests(args []string) error {
	fs, p := newFlags("guests")
	asJSON := fs.Bool("json", false, "machine-readable output")
	all := fs.Bool("all", false, "include removed guests")
	sync := fs.Bool("sync", false, "check the tailnet's device list first instead of waiting for the next sync")
	move := fs.String("move", "", "put a guest device, with every app it holds, under another person, by device ID: someone new (--to), or someone you share with (--to with --existing, or --person)")
	to := fs.String("to", "", "with --move, who the device's user is")
	existing := fs.Bool("existing", false, "with --move, --to names someone you already share with")
	person := fs.String("person", "", "with --move, someone you already share with, by person ID")
	confirm := fs.String("confirm", "", "with --move: the `ID` of who gets the device, when either named themselves on a group link")
	if _, err := parseArgs(fs, args, 0); err != nil {
		return err
	}
	if *move != "" || *to != "" || *existing || *person != "" || *confirm != "" {
		if *move == "" || (*to == "") == (*person == "") || *existing && *person != "" {
			return usageError(`usage: ovenlight guests --move <device ID> (--to "Name" [--existing] | --person <ID>) [--confirm <ID>]`)
		}
		return moveGuestDevice(p, *move, guestRef{To: *to, Person: *person, Existing: *existing, Confirm: *confirm}, args)
	}
	if *sync {
		reply, err := callDaemonWith(p.state, controlRequest{Cmd: "sync"}, time.Minute)
		if err != nil {
			return daemonRequired(p, err)
		}
		fmt.Fprintln(os.Stderr, reply.Message)
	}
	var list guestList
	reply, err := callDaemonWith(p.state, controlRequest{Cmd: "guests"}, 30*time.Second)
	switch {
	case err == nil:
		list = *reply.Guests
	case errors.Is(err, errDaemonDown), errors.Is(err, errDaemonUnreachable):
		why := "the connector isn't running"
		if errors.Is(err, errDaemonUnreachable) {
			why = "this command isn't allowed to reach the connector"
		}
		st, err := loadSharingState(sharingPath(p.state))
		if err != nil {
			return err
		}
		list = buildGuestList(st, nil, nil, time.Time{}, why, time.Now())
	default:
		return err
	}
	// Fenced, since agents read it too: a guest's name, which someone joining with a group
	// invite typed, and each device's, which its phone chose. The notice goes to stderr.
	fence := newFence(othersChose)
	defer fence.noticeTo(os.Stderr)
	if *asJSON {
		v := list.view()
		v.fence(fence)
		return writeGuestsJSON(os.Stdout, v)
	}
	w := tabwriter.NewWriter(os.Stdout, 0, 0, 2, ' ', 0)
	shown := 0
	for _, g := range list.Guests {
		if !g.Active() && !*all {
			continue
		}
		if shown == 0 {
			fmt.Fprintln(w, "GUEST\tPERSON\tAPP\tDEVICE\tDEVICE ID\tSINCE\tOPENED\tSTATUS")
		}
		shown++
		status := "active"
		if !g.Active() {
			status = "removed: " + g.RemovedWhy
		}
		name := fence.wrap(g.Name)
		if _, ok := list.SelfNamed[g.Person]; ok {
			name += selfNamedMark
		}
		fmt.Fprintf(w, "%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n", name, g.Person, g.App, orDash(fence.wrap(g.DeviceName)), g.DeviceID, g.ClaimedAt.Local().Format("2 Jan 15:04"),
			lastOpened(g, list.OpenedSince), status)
	}
	w.Flush()
	if shown == 0 {
		fmt.Println("No guests yet.")
	}
	if len(list.Invites) > 0 {
		fmt.Println()
		w = tabwriter.NewWriter(os.Stdout, 0, 0, 2, ' ', 0)
		fmt.Fprintln(w, "INVITE\tFOR\tPERSON\tAPP\tSTATE\tEXPIRES\tASKED BY")
		for _, inv := range list.Invites {
			state := inv.State
			if inv.Review {
				state += " (review)"
			}
			fmt.Fprintf(w, "%s\t%s\t%s\t%s\t%s\t%s\t%s\n", inv.ID, fence.invitee(inv), inv.Person, inv.App, state, inv.Expires.Local().Format("2 Jan 15:04"), inv.RequestedBy)
		}
		w.Flush()
	}
	if len(list.GroupInvites) > 0 {
		fmt.Println()
		w = tabwriter.NewWriter(os.Stdout, 0, 0, 2, ' ', 0)
		fmt.Fprintln(w, "GROUP LINK\tLABEL\tAPP\tJOINED\tSTATE\tEXPIRES\tASKED BY")
		for _, inv := range list.GroupInvites {
			fmt.Fprintf(w, "%s\t%s\t%s\t%d of %d\t%s\t%s\t%s\n", inv.ID, inv.To, inv.App, inv.Joined, inv.places(), inv.State,
				inv.Expires.Local().Format("2 Jan 15:04"), inv.RequestedBy)
		}
		w.Flush()
		for _, inv := range list.GroupInvites {
			if inv.CanceledWhy != "" {
				fmt.Printf("Ovenlight canceled group link %s (%s): %s.\n", inv.ID, inv.To, inv.CanceledWhy)
			}
		}
	}
	if t := list.Tagged; t != nil && t.Apps+t.Guests > 0 {
		fmt.Printf("\nOvenlight uses %s: %d for shareable apps and %d for guests. Tailscale's plans include a set number of tagged devices and charge for more: https://tailscale.com/pricing\n",
			taggedShare(*t), t.Apps, t.Guests)
	}
	if len(list.Unclaimed) > 0 {
		fmt.Println("\nGuest devices in your tailnet that never claimed an invite (the connector refuses them; remove any you don't expect in the Tailscale admin console, Machines):")
		for _, d := range list.Unclaimed {
			fmt.Printf("  %s (%s, joined %s, tagged %s)\n", fence.wrap(d.Name), d.NodeID, orDash(d.Created), strings.Join(d.Tags, ", "))
		}
	}
	if list.SyncError != "" {
		fmt.Printf("\nNot synced with the tailnet: %s\n", list.SyncError)
	}
	if list.PolicyWarning != "" {
		fmt.Printf("\nWarning: %s (ovenlight doctor says what to change).\n", list.PolicyWarning)
	}
	if len(list.Away) > 0 {
		fmt.Printf("\nWarning: %s.\n", awayWarning(list.Away, fence.wrap))
	}
	return nil
}

// selfNamedMark follows, in the guests table, the name of each person who named
// themselves on a group link.
const selfNamedMark = " (self-named)"

// withConfirmRerun is a refusal for someone who named themselves (see errSelfNamed), with
// the command to run again to confirm them: the one that ran, sub with args, with
// --confirm and the ID the reply names in place of any --confirm it had. Any other error
// is as it is.
func withConfirmRerun(reply *controlReply, err error, sub string, args []string) error {
	if reply == nil || reply.Confirm == "" {
		return err
	}
	var again []string
	for i := 0; i < len(args); i++ {
		if name, _, valued := strings.Cut(strings.TrimLeft(args[i], "-"), "="); name == "confirm" && strings.HasPrefix(args[i], "-") {
			if !valued {
				i++ // its value
			}
			continue
		}
		again = append(again, args[i])
	}
	return fmt.Errorf("%w\nIf it's who you mean, run this:\n  %s", err, terminalCommand(sub, append(again, "--confirm", reply.Confirm)))
}

// moveGuestDevice puts a guest device under another person and says so, naming its apps.
// args are guests' as given, for its refusals.
func moveGuestDevice(p *paths, device string, ref guestRef, args []string) error {
	if err := requireTerminal("guests --move", terminalCommand("guests", args)); err != nil {
		return err
	}
	reply, err := callDaemonWith(p.state, controlRequest{Cmd: "guests-move", ID: device, guestRef: ref}, time.Minute)
	if err != nil {
		return daemonRequired(p, withConfirmRerun(reply, err, "guests", args))
	}
	printMoved(p, device, reply.Moved)
	return nil
}

// printMoved says what guests --move moved, with the names others chose fenced, as guests
// fences them.
func printMoved(p *paths, device string, res *moveResult) {
	f := newFence(othersChose)
	defer f.noticeTo(os.Stderr)
	cfg, _ := LoadConfig(p.config)
	var apps []string
	for _, g := range res.Guests {
		name := g.App
		if cfg != nil {
			if app, ok := cfg.Find(g.App); ok {
				name = app.Name
			}
		}
		apps = append(apps, name)
	}
	fmt.Printf("Moved %s (%s) from %s to %s: %s\n", orDash(f.wrap(res.Guests[0].DeviceName)), device, f.wrap(res.From), f.wrap(res.To), strings.Join(apps, ", "))
	for _, e := range res.Errors {
		fmt.Println("  " + e)
	}
}

// taggedShare is how much of the tailnet's tagged devices Ovenlight uses: "3 of your
// tailnet's 5 tagged devices", or all of them.
func taggedShare(t taggedDevices) string {
	switch used := t.Apps + t.Guests; {
	case used < t.Tailnet:
		return fmt.Sprintf("%d of your tailnet's %d tagged devices", used, t.Tailnet)
	case used == 1:
		return "your tailnet's only tagged device"
	default:
		return fmt.Sprintf("all %d of your tailnet's tagged devices", used)
	}
}

// lastOpened is the day the guest last opened the app, as the guests table shows it. The
// connector notes it only from openedSince on.
func lastOpened(g Guest, since time.Time) string {
	switch {
	case g.LastOpened != "":
		if day, err := time.Parse(time.DateOnly, g.LastOpened); err == nil {
			return day.Format("2 Jan")
		}
		return g.LastOpened
	case since.IsZero():
		return "-"
	case g.ClaimedAt.Before(since):
		return "not since " + since.Local().Format("2 Jan")
	}
	return "not yet"
}

// writeGuestsJSON writes the list as GET /v1/guests answers it, without the stored
// records' key hashes and tailnet details.
func writeGuestsJSON(w io.Writer, v guestListView) error {
	enc := json.NewEncoder(w)
	enc.SetIndent("", "  ")
	enc.SetEscapeHTML(false)
	return enc.Encode(v)
}

// keyFate ends the line about a canceled invite: whether its key was deleted.
func keyFate(inv Invite) string {
	if inv.KeyID != "" {
		return " here; the key stays usable until Ovenlight can delete it (it retries on each sync)"
	}
	return "; its key no longer works"
}

func cmdRevoke(args []string) error {
	fs, p := newFlags("revoke")
	app := fs.String("app", "", "remove the guest from this app only")
	person := fs.String("person", "", "remove every device and open invite of this person, by person `ID` (see ovenlight guests)")
	pos, err := parseArgs(fs, args, 1)
	if err != nil {
		return err
	}
	if len(pos)+min(len(*person), 1) != 1 {
		return usageError("usage: ovenlight revoke (<name | device ID | invite ID> | --person <ID>) [--app <slug>]")
	}
	req := controlRequest{Cmd: "revoke", App: *app, guestRef: guestRef{Person: *person}}
	if len(pos) == 1 {
		req.ID = pos[0]
	}
	reply, err := callDaemonWith(p.state, req, time.Minute)
	if err != nil {
		return daemonRequired(p, err)
	}
	cfg, _ := LoadConfig(p.config)
	fence := newFence(othersChose) // as guests fences them
	defer fence.noticeTo(os.Stderr)
	for _, g := range reply.Revoke.Removed {
		name := fence.wrap(g.Name)
		fmt.Printf("Removed %s from %s (device %s). The connector refuses them from now on.\n", name, g.App, orDash(fence.wrap(g.DeviceName)))
		if cfg == nil {
			continue
		}
		if app, ok := cfg.Find(g.App); ok && app.keepsCopiesFor(RoleGuest) {
			fmt.Println(removedGuestCopyLine(name, app.Name))
		}
	}
	for _, inv := range reply.Revoke.Canceled {
		fmt.Printf("Canceled invite %s for %s to %s%s.\n", inv.ID, fence.invitee(inv), inv.App, keyFate(inv))
		if inv.CanceledWhy != "" { // a group link canceled as someone who joined with it went
			fmt.Printf("Anyone who hasn't joined yet needs a new link, sent where the person you removed won't see it: ovenlight share %s --group %s\n",
				inv.App, shellQuote(inv.To))
		}
	}
	for _, d := range reply.Revoke.Deleted {
		fmt.Printf("Deleted device %s from your tailnet.\n", d)
	}
	for _, d := range reply.Revoke.Retagged {
		fmt.Printf("Device %s keeps your other apps; its tags now reach only those.\n", d)
	}
	for _, e := range reply.Revoke.Errors {
		fmt.Printf("Warning: %s\n", e)
	}
	return nil
}

func cmdFeedback(args []string) error {
	fs, p := newFlags("feedback")
	asJSON := fs.Bool("json", false, "machine-readable output")
	app := fs.String("app", "", "only this app")
	limit := fs.Int("n", 20, "how many, newest first (0 for all)")
	if _, err := parseArgs(fs, args, 0); err != nil {
		return err
	}
	items, err := readFeedback(p.state, *app, *limit)
	if err != nil {
		return err
	}
	// Both forms are fenced as feedback_list is, since agents read either, with the notice
	// on stderr so the JSON stays a list. The tags print as written, as the notice names them.
	fence := newFence(feedbackNotice)
	defer fence.noticeTo(os.Stderr)
	if *asJSON {
		enc := json.NewEncoder(os.Stdout)
		enc.SetIndent("", "  ")
		enc.SetEscapeHTML(false)
		return enc.Encode(fencedFeedback(p, items, fence))
	}
	if len(items) == 0 {
		fmt.Println("No feedback yet. People send it from an app's menu in Ovenlight: Send Feedback.")
		return nil
	}
	owner := recordedOwner(p)
	for _, f := range items {
		v := fence.guestText(f.view(), owner)
		fmt.Printf("%s  %s  %s (%s)  %s\n", v.At.Local().Format("2 Jan 15:04"), v.App, v.From, v.Role, v.ID)
		if v.Note != "" {
			for _, line := range strings.Split(v.Note, "\n") {
				fmt.Printf("    %s\n", line)
			}
		}
		if v.PageURL != "" {
			fmt.Printf("    page: %s\n", v.PageURL)
		}
		if path, ok := screenshotPath(p.state, f); ok {
			fmt.Printf("    screenshot: %s\n", path)
		}
	}
	return nil
}
