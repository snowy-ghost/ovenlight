//go:build e2e

package e2e

import (
	"bytes"
	"context"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"time"
)

// TestUntaggedBuildRefusesToRun builds the connector as a plain go build does, without the
// tags in build-tags, and checks that run refuses it before it starts, even in dev mode.
func TestUntaggedBuildRefusesToRun(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("as root, run refuses a HOME that isn't root's before it gets this far")
	}
	dir := t.TempDir()
	bin := filepath.Join(dir, "ovenlight")
	caches, err := exec.Command("go", "env", "GOCACHE", "GOMODCACHE").Output()
	if err != nil {
		t.Fatalf("go env GOCACHE GOMODCACHE: %v", err)
	}
	cache, modcache, _ := strings.Cut(strings.TrimSpace(string(caches)), "\n")
	build := exec.Command("go", "build", "-o", bin, ".")
	build.Dir = ".."
	// GOENV=off keeps a go env -w GOFLAGS from adding the tags, so the caches come by hand.
	build.Env = append(os.Environ(), "GOFLAGS=", "GOENV=off", "GOCACHE="+cache, "GOMODCACHE="+modcache)
	if out, err := build.CombinedOutput(); err != nil {
		t.Fatalf("building %s: %v\n%s", bin, err, out)
	}

	home := t.TempDir()
	state, err := os.MkdirTemp("/tmp", "sv-untagged-") // unix socket paths must stay short
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })

	const bound = 30 * time.Second
	ctx, cancel := context.WithTimeout(context.Background(), bound)
	defer cancel()
	cmd := exec.CommandContext(ctx, bin, "run", "--config", filepath.Join(dir, "config.json"),
		"--state", state, "--control-url", "http://127.0.0.1:9")
	cmd.Env = append(os.Environ(), "HOME="+home, "OVENLIGHT_DEV=1", "TS_NO_LOGS_NO_SUPPORT=true")
	var stderr bytes.Buffer
	cmd.Stderr = &stderr
	start := time.Now()
	err = cmd.Run()
	took := time.Since(start)

	var exit *exec.ExitError
	if !errors.As(err, &exit) || exit.ExitCode() != 1 {
		t.Fatalf("run exited with %v after %v, want exit status 1\n%s", err, took, stderr.String())
	}
	if took > bound/2 {
		t.Errorf("run took %v to refuse", took)
	}
	// run logs its version first, then main prints the refusal.
	logged := regexp.MustCompile(`^\d{4}/\d{2}/\d{2} \d{2}:\d{2}:\d{2} ovenlight \S+$`)
	refusal := "ovenlight: this connector was built without the tags in connector/build-tags, so its app nodes would carry parts of Tailscale that Ovenlight leaves out (the peer API server and the saved network map): build it again in the connector folder, adding -tags \"$(cat build-tags)\" to the go build command"
	lines := strings.Split(strings.TrimSuffix(stderr.String(), "\n"), "\n")
	if len(lines) != 2 || !logged.MatchString(lines[0]) || lines[1] != refusal || !strings.HasSuffix(stderr.String(), "\n") {
		t.Errorf("run said\n%s\nwant the version line, then\n%s", stderr.String(), refusal)
	}
}
