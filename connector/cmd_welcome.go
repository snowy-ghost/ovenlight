package main

import (
	"bytes"
	"embed"
	"errors"
	"fmt"
	"image/png"
	"io/fs"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"time"
)

// welcomeFiles is the page of the welcome app, which `ovenlight welcome` publishes and
// `ovenlight welcome --serve` serves, so a first app needs no Node and no starter.
//
//go:embed all:welcome
var welcomeFiles embed.FS

const (
	welcomeName = "Welcome"
	welcomeSlug = "ovenlight-welcome"
	// welcomeServe ends the welcome app's command, after this binary's path.
	welcomeServe = " welcome --serve"
	welcomeCSP   = "default-src 'self'; form-action 'none'"
)

// The lines `ovenlight welcome` adds to publish's own: before them when the app is
// published already, and after them how to remove it, with the command to run (see
// welcomeRemove).
const (
	welcomeAgainLine  = "Welcome is already published. Running this again is safe, and shows where it stands:"
	welcomeRemoveLine = "\nDone with it? Run %s, then touch and hold Welcome in Ovenlight and remove it. " +
		"Tailscale's Machines page lists %s as offline until you remove it there.\n"
)

// welcomeAccent is the welcome app's icon color: the starter's orange, the color of an
// oven light.
var welcomeAccent = starterAccents[5]

// welcomePaths are the embedded files the welcome app serves, by path, besides its icons.
var welcomePaths = map[string]bool{"/": true, "/welcome.css": true, "/welcome.js": true, "/manifest.webmanifest": true}

func cmdWelcome(args []string) error {
	flags, p := newFlags("welcome")
	serve := flags.Bool("serve", false, "serve the welcome app on 127.0.0.1:$PORT, as the connector runs it")
	if _, err := parseArgs(flags, args, 0); err != nil {
		return err
	}
	if *serve {
		return serveWelcome()
	}
	if _, err := os.Stat(p.state); errors.Is(err, fs.ErrNotExist) {
		return noConnectorYet(p) // and leaves the folder to the connector, which makes it private
	}
	cfg, err := LoadConfig(p.config)
	if err != nil {
		return err
	}
	existing, found := cfg.Find(welcomeSlug)
	if found && !strings.HasSuffix(existing.Run, welcomeServe) {
		return fmt.Errorf("%s is published already as %s, which isn't the welcome app: run ovenlight unpublish %s first. Ask the person before unpublishing it, since their phone then deletes what it stored there", welcomeSlug, existing.Name, welcomeSlug)
	}
	exe, err := welcomeBinary(p.state)
	if err != nil {
		return err
	}
	run, err := runLine(runtime.GOOS, exe)
	if err != nil {
		return err
	}
	state, err := filepath.Abs(p.state)
	if err != nil {
		return err
	}
	port := existing.Port
	if found {
		fmt.Println(welcomeAgainLine)
	} else {
		taken := map[int]bool{}
		for _, a := range cfg.Apps {
			taken[a.Port] = true
		}
		port = starterPort(welcomeSlug, taken)
	}
	err = publish([]string{"--config", p.config, "--state", p.state, "--name", welcomeName, "--slug", welcomeSlug,
		"--port", strconv.Itoa(port), "--run", run, "--dir", state}, false) // no Keep Warm line in the person's first minute
	if cfg, cfgErr := LoadConfig(p.config); cfgErr == nil {
		if _, ok := cfg.Find(welcomeSlug); ok {
			fmt.Print(welcomeRemove(p))
		}
	}
	return err
}

// noConnectorYet says what to do when no connector has run with these paths, so their state
// folder doesn't exist: install one, or, for other paths than the installed one's, what
// startFix says.
func noConnectorYet(p *paths) error {
	if !p.installed() {
		return fmt.Errorf("%s doesn't exist yet. %s", p.state, startFix(p))
	}
	install := "install it with `curl -fsSL https://ovenlight.app/install.sh | sh`"
	if runtime.GOOS == "windows" {
		install = "install it in PowerShell with `irm https://ovenlight.app/install.ps1 | iex`"
	}
	return fmt.Errorf("the Ovenlight connector isn't installed on this computer yet: %s, then run ovenlight welcome again", install)
}

// welcomeRemove is the line on removing the welcome app, with the unpublish command to paste,
// its path flags after the subcommand as every command takes them.
func welcomeRemove(p *paths) string {
	return fmt.Sprintf(welcomeRemoveLine, ovenlightCommand()+" unpublish "+welcomeSlug+pathFlags(p), welcomeSlug)
}

// welcomeBinary is the binary the welcome app's command runs: this one, by the path the
// service runs it at when it is the installed one, which an update replaces in place.
func welcomeBinary(stateDir string) (string, error) {
	exe, err := os.Executable()
	if err != nil {
		return "", err
	}
	installed := installedBinary(stateDir)
	a, errA := os.Stat(exe)
	b, errB := os.Stat(installed)
	if errA == nil && errB == nil && os.SameFile(a, b) {
		exe = installed
	}
	return filepath.Abs(exe)
}

// cmdVars matches what cmd.exe, or the connector before it (see shVars), would replace in
// a Windows command line: a %, and $PORT or $HOST.
var cmdVars = regexp.MustCompile(`%|\$\{?(?:PORT|HOST)`)

// runLine is the welcome app's command on goos: exe, quoted for the shell the connector
// runs commands with (/bin/sh, or cmd.exe on Windows), then welcome --serve.
func runLine(goos, exe string) (string, error) {
	if goos != "windows" {
		return quoteFor(goos, exe) + welcomeServe, nil
	}
	// cmd.exe takes what's inside double quotes as it is, but for its %variables%, and a
	// Windows path can't hold a double quote.
	if cmdVars.MatchString(exe) {
		return "", fmt.Errorf("the welcome app can't run from %s, since Windows would read the %% or $ in its path as a variable: run ovenlight from a folder without one", exe)
	}
	return `"` + exe + `"` + welcomeServe, nil
}

// serveWelcome serves the welcome app on 127.0.0.1 at the port the connector gives it in
// PORT.
func serveWelcome() error {
	port, err := strconv.Atoi(os.Getenv("PORT"))
	if err != nil || port < 1 || port > 65535 {
		return errors.New("welcome --serve is what the connector runs for the welcome app, with PORT set; to put it on your phone, run ovenlight welcome")
	}
	handler, err := welcomeHandler()
	if err != nil {
		return err
	}
	ln, err := net.Listen("tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)))
	if err != nil {
		return err
	}
	srv := &http.Server{Handler: handler, ReadHeaderTimeout: 10 * time.Second}
	return srv.Serve(ln)
}

// welcomeHandler serves the welcome app's files and icons and answers anything else with
// 404, each answer with welcomeCSP. It sets no cookie.
func welcomeHandler() (http.Handler, error) {
	page, err := fs.Sub(welcomeFiles, "welcome")
	if err != nil {
		return nil, err
	}
	files := http.FileServerFS(page)
	icons := map[string][]byte{}
	for name, size := range map[string]int{"/icon-512.png": 512, "/apple-touch-icon.png": 180} {
		var b bytes.Buffer
		if err := png.Encode(&b, starterIcon(size, welcomeAccent[0])); err != nil {
			return nil, err
		}
		icons[name] = b.Bytes()
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h := w.Header()
		h.Set("Content-Security-Policy", welcomeCSP)
		h.Set("X-Content-Type-Options", "nosniff")
		icon, isIcon := icons[r.URL.Path]
		switch {
		case !isIcon && !welcomePaths[r.URL.Path]:
			http.NotFound(w, r)
		case r.Method != http.MethodGet && r.Method != http.MethodHead:
			h.Set("Allow", "GET, HEAD")
			http.Error(w, "405 method not allowed", http.StatusMethodNotAllowed)
		case isIcon:
			http.ServeContent(w, r, r.URL.Path, time.Time{}, bytes.NewReader(icon))
		default:
			if r.URL.Path == "/manifest.webmanifest" {
				h.Set("Content-Type", "application/manifest+json") // Go's own table doesn't know .webmanifest
			}
			files.ServeHTTP(w, r)
		}
	}), nil
}
