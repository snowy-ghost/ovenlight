package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"os/signal"
	"path/filepath"
	"slices"
	"strings"
	"time"

	"golang.org/x/term"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
)

// cmdAuth handles `ovenlight auth set|status|remove`. The secret is only ever read from
// standard input, never from the command line, where it would land in shell history
// and the process list.
func cmdAuth(args []string) error {
	if len(args) == 0 {
		return usageError("usage: ovenlight auth set|status|remove")
	}
	switch sub, rest := args[0], args[1:]; sub {
	case "set":
		return cmdAuthSet(rest)
	case "status":
		return cmdAuthStatus(rest)
	case "remove":
		fs, p := newFlags("auth remove")
		if _, err := parseArgs(fs, rest, 0); err != nil {
			return err
		}
		err := jsonfile.Remove(credentialsPath(p.config))
		if errors.Is(err, os.ErrNotExist) {
			fmt.Println("No credential was set.")
			return nil
		}
		if err == nil {
			fmt.Println("Removed the Tailscale API credential. Revoke it in the admin console too if you're done with it.")
		}
		return err
	default:
		return fmt.Errorf("unknown auth command %q; use set, status or remove", sub)
	}
}

// loadCredentials reads the API credential beside the config, the one way every reader
// gets it. A config folder another account can write into is refused first, with each
// load's sentence: that account could put its own credential in place of the owner's,
// whatever the file's mode, and the connector would mint keys and manage devices on a
// tailnet it chose.
func loadCredentials(configPath string) (tsapi.Credentials, error) {
	missing, err := configFolderPrivate(configPath)
	if err != nil {
		return tsapi.Credentials{}, err
	}
	creds, err := tsapi.LoadCredentials(credentialsPath(configPath))
	if missing && !errors.Is(err, tsapi.ErrNoCredentials) {
		return tsapi.Credentials{}, madeAfterCheck(configPath)
	}
	if errors.As(err, new(*jsonfile.AccessListError)) {
		err = refused(err, "", filepath.Dir(configPath), "-RN") // the folder's list too, which a new credential would take
	}
	return creds, err
}

func cmdAuthSet(args []string) error {
	fs, p := newFlags("auth set")
	apiURL := fs.String("api-url", "", "development only: Tailscale API base URL (default "+tsapi.DefaultBaseURL+")")
	// The argument may be the secret, so it isn't repeated.
	if pos, _ := parseInterspersed(fs, args); len(pos) > 0 {
		return usageError("the secret is read from standard input, not the command line: pipe it in, or run the command and paste it. A flag's value with spaces goes in quotes")
	}
	if *apiURL != "" && os.Getenv("OVENLIGHT_DEV") != "1" {
		return errors.New("--api-url is for development against a local API server; set OVENLIGHT_DEV=1 to use it")
	}
	if err := storeToken(p, *apiURL, "Paste the API access token (create one at "+consoleKeys+"), which won't be shown: ", nil); err != nil {
		return err
	}
	fmt.Println(`Next: ovenlight share <app> --to "Name"`)
	return nil
}

// storeToken reads an API access token from standard input with prompt, checks it with
// the API at apiURL (empty for Tailscale's) and stores it: what auth set does, and the
// first share without one. Nothing is stored unless the check passes, and then fits, if
// given, for the tailnet's devices.
func storeToken(p *paths, apiURL, prompt string, fits func([]tsapi.Device) error) error {
	// Before the secret is asked for, since no reader would take what it saved there.
	if err := makeConfigFolder(p.config); err != nil {
		return err
	}

	secret, err := readSecret(os.Stdin, prompt)
	if errors.Is(err, errNoSecret) && fromTerminal() {
		return errors.New("Nothing was pasted, so nothing was saved. Copy the whole token and run this again.")
	}
	if err != nil {
		return err
	}
	if err := checkSecretShape(secret); err != nil {
		return err
	}
	creds := tsapi.Credentials{Type: tsapi.TypeToken, Token: secret, BaseURL: apiURL}
	fmt.Fprintln(os.Stderr, "Checking the credential with the Tailscale API...")
	devices, err := verifyCredentials(creds, p.state)
	if err == nil && fits != nil {
		err = fits(devices)
	}
	if tsapi.IsUnauthorized(err) {
		return errors.New("Not saved: Tailscale didn't accept that token. Copy the whole token, or make a new one, and run this again.")
	}
	if err != nil {
		return fmt.Errorf("not saved: %w", err)
	}
	path := credentialsPath(p.config)
	if err := tsapi.SaveCredentials(path, creds); err != nil {
		return err
	}
	fmt.Printf("Saved the API access token (fingerprint %s) to %s, readable only by you.\n", creds.Fingerprint(), path)
	fmt.Println("API access tokens expire (90 days at most); run `ovenlight auth set` again with a new one when it does.")
	return nil
}

// tokenDaysLeft is how many whole days the stored API access token has left, below zero
// once it expired; ok is false when its expiry is unknown.
func tokenDaysLeft(expires, now time.Time) (days int, ok bool) {
	if expires.IsZero() {
		return 0, false
	}
	return int(math.Floor(expires.Sub(now).Hours() / 24)), true
}

// tokenWarnDays is how many days before the stored API access token expires status and
// doctor start saying so: two weeks covers a person who opens a terminal weekly.
const tokenWarnDays = 14

// tokenEnds says, from tokenWarnDays before it, when the API access token ends and what
// that stops, for status and doctor, which add newTokenFix. It is "" before then, and when
// the end is unknown or past, as a refused token is said on its own.
func tokenEnds(expires, now time.Time) string {
	days, ok := tokenDaysLeft(expires, now)
	if !ok || days < 0 || days > tokenWarnDays {
		return ""
	}
	return fmt.Sprintf("Your Tailscale API access token ends in %s, on %s. Guests keep their apps, but inviting people and removing their phones from your tailnet need a new one",
		plural(days, "day"), expires.In(now.Location()).Format("2 Jan 2006"))
}

const newTokenFix = "Make it at " + consoleKeys + " and run `ovenlight auth set`"

var errNoSecret = errors.New("no secret on standard input")

// readSecret reads one secret: hidden from a terminal, or all of a pipe.
func readSecret(in *os.File, prompt string) (string, error) {
	var raw []byte
	var err error
	if term.IsTerminal(int(in.Fd())) {
		fmt.Fprint(os.Stderr, prompt)
		stop := restoreOnInterrupt(int(in.Fd()))
		raw, err = term.ReadPassword(int(in.Fd()))
		stop()
		fmt.Fprintln(os.Stderr)
	} else {
		raw, err = io.ReadAll(io.LimitReader(in, 4096))
	}
	if err != nil {
		return "", err
	}
	secret := strings.TrimSpace(string(raw))
	if secret == "" {
		return "", errNoSecret
	}
	if strings.ContainsAny(secret, " \t\r\n") {
		return "", errors.New("the secret has spaces or line breaks in it; paste just the key")
	}
	return secret, nil
}

// restoreOnInterrupt puts the terminal back as it is now if Ctrl-C comes before stop, so a
// hidden prompt doesn't leave what the person types next hidden, then exits as an
// interrupt does.
func restoreOnInterrupt(fd int) (stop func()) {
	state, err := term.GetState(fd)
	if err != nil {
		return func() {}
	}
	interrupt, done := make(chan os.Signal, 1), make(chan struct{})
	signal.Notify(interrupt, os.Interrupt)
	go func() {
		select {
		case <-interrupt:
			term.Restore(fd, state)
			fmt.Fprintln(os.Stderr)
			os.Exit(130)
		case <-done:
		}
	}()
	return func() { signal.Stop(interrupt); close(done) }
}

// checkSecretShape catches the common mix-ups without printing the secret.
func checkSecretShape(s string) error {
	switch {
	case strings.HasPrefix(s, "tskey-auth-"):
		return errors.New("that's an auth key, which logs a device in, not an API credential: create an API access token in the admin console under Settings, Keys")
	case strings.HasPrefix(s, "tskey-client-"):
		return fmt.Errorf("that's an OAuth client secret. %w", tsapi.ErrOAuthClient)
	}
	return nil
}

// verifyCredentials makes the read-only calls setup-sharing depends on, and says so. Its
// tailnet must hold one of the running connector's app nodes the guest sync goes by (see
// anchorNodes), once any knows its ID. It returns the tailnet's devices.
func verifyCredentials(c tsapi.Credentials, stateDir string) ([]tsapi.Device, error) {
	devices, _, err := credentialAccess(c)
	if err != nil {
		return nil, err
	}
	if reply, err := callDaemon(stateDir, "status", 10*time.Second); err == nil {
		anchors, what := anchorNodes(reply.Apps)
		if len(anchors) > 0 && !slices.ContainsFunc(devices, func(d tsapi.Device) bool {
			return slices.ContainsFunc(anchors, func(st NodeStatus) bool { return st.DeviceID == d.NodeID })
		}) {
			return nil, fmt.Errorf("the credential's tailnet has none of this computer's %s, so it's for another tailnet; make one in the tailnet this computer's %s are in", what, what)
		}
	}
	fmt.Fprintf(os.Stderr, "ok: it can list your %d devices and read the policy file.\n", len(devices))
	return devices, nil
}

// credentialAccess makes those calls quietly and returns the devices and policy it read.
func credentialAccess(c tsapi.Credentials) ([]tsapi.Device, tsapi.Policy, error) {
	client, err := tsapi.New(c, nil)
	if err != nil {
		return nil, tsapi.Policy{}, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	devices, err := client.Devices(ctx)
	if err != nil {
		return nil, tsapi.Policy{}, fmt.Errorf("listing devices failed: %w", err)
	}
	pol, err := client.GetPolicy(ctx)
	if err != nil {
		return nil, tsapi.Policy{}, fmt.Errorf("reading the policy file failed: %w", err)
	}
	return devices, pol, nil
}

func cmdAuthStatus(args []string) error {
	fs, p := newFlags("auth status")
	check := fs.Bool("check", false, "also check the credential against the API")
	if _, err := parseArgs(fs, args, 0); err != nil {
		return err
	}
	creds, err := loadCredentials(p.config)
	if err != nil && !errors.Is(err, tsapi.ErrNoCredentials) {
		return fmt.Errorf("the stored Tailscale API credential can't be used: %w", err)
	}
	if err != nil {
		return err
	}
	base := creds.BaseURL
	if base == "" {
		base = tsapi.DefaultBaseURL
	}
	tailnet := creds.Tailnet
	if tailnet == "" {
		tailnet = "-"
	}
	fmt.Printf("Tailscale API credential: API access token, fingerprint %s (tailnet %s, %s)\n", creds.Fingerprint(), tailnet, base)
	if *check {
		_, err := verifyCredentials(creds, p.state)
		return err
	}
	return nil
}
