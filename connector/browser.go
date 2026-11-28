package main

import (
	"fmt"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
)

// startBrowser starts the program that opens a link in the browser; tests stub it.
var startBrowser = func(name string, args ...string) error {
	cmd := exec.Command(name, args...)
	if err := cmd.Start(); err != nil {
		return err
	}
	go cmd.Wait()
	return nil
}

// openBrowser opens an https link in this computer's browser, and reports whether it
// could. A session over SSH, or a Linux one with no display, has no browser to open: the
// link is printed for those. Only an https link opens, since the programs that open one
// open a file too.
func openBrowser(link string) bool {
	u, err := url.Parse(link)
	if err != nil || u.Scheme != "https" || u.Host == "" || os.Getenv("SSH_CONNECTION") != "" || os.Getenv("SSH_TTY") != "" {
		return false
	}
	switch runtime.GOOS {
	case "darwin":
		return startBrowser("/usr/bin/open", u.String()) == nil
	case "windows":
		return startBrowser(filepath.Join(systemDir, "rundll32.exe"), "url.dll,FileProtocolHandler", u.String()) == nil
	}
	if os.Getenv("DISPLAY") == "" && os.Getenv("WAYLAND_DISPLAY") == "" {
		return false
	}
	return startBrowser("xdg-open", u.String()) == nil
}

// showHTTPSLink gives the owner Tailscale's link that turns HTTPS on, printed, and opened
// in the browser when one opens, saying publish waits when it does.
func showHTTPSLink(link string, wait bool) {
	fmt.Printf("\nTurn on HTTPS for your Tailscale network (once), so your phone can open your apps:\n  %s\nThe page also offers Tailscale Funnel, which starts on. Ovenlight never uses it, so you can turn it off.\n", link)
	if wait {
		fmt.Println("Waiting for HTTPS to turn on...")
	}
	openBrowser(link)
}
