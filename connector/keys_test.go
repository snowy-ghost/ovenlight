package main

import (
	"os"
	"regexp"
	"slices"
	"strings"
	"testing"

	"golang.org/x/crypto/ssh"
)

// Each release key is in docs/allowed_signers, under the principal owners check with and
// for both namespaces a release's signatures use, so an owner can check what the updater
// checks.
func TestReleaseKeysAreAllowedSigners(t *testing.T) {
	signers, err := os.ReadFile("../docs/allowed_signers")
	if err != nil {
		t.Fatal(err)
	}
	for _, k := range mustParseKeys(releaseKeysFile) {
		key := strings.TrimSpace(string(ssh.MarshalAuthorizedKey(k)))
		found := false
		for _, line := range strings.Split(string(signers), "\n") {
			line = strings.TrimSpace(line) // a Windows checkout has CRLF
			if line == `team@snowyghost.com namespaces="file,ovenlight-latest" `+key {
				found = true
			}
		}
		if !found {
			t.Errorf("%s isn't in docs/allowed_signers as team@snowyghost.com with namespaces \"file,ovenlight-latest\"", key)
		}
	}
}

// The one-line installers on the site check latest.json with the keys in
// docs/allowed_signers, as the verified steps do, so they list those keys exactly.
func TestInstallersListAllowedSigners(t *testing.T) {
	signers, err := os.ReadFile("../docs/allowed_signers")
	if err != nil {
		t.Fatal(err)
	}
	signer := regexp.MustCompile(`team@snowyghost\.com namespaces="[^"]*" \S+ [A-Za-z0-9+/]+=*`)
	want := signer.FindAllString(string(signers), -1)
	if len(want) == 0 {
		t.Fatal("no keys in docs/allowed_signers")
	}
	for _, name := range []string{"../site/install.sh", "../site/install.ps1"} {
		script, err := os.ReadFile(name)
		if err != nil {
			t.Fatal(err)
		}
		if got := signer.FindAllString(string(script), -1); !slices.Equal(got, want) {
			t.Errorf("%s lists %q, not docs/allowed_signers' %q", name, got, want)
		}
	}
}

// The site's Windows installer, when it can't check the release index's signature, knows
// each signed script by its first line, so those lines stay as it has them.
func TestSiteInstallerKnowsScriptsFirstLines(t *testing.T) {
	site, err := os.ReadFile("../site/install.ps1")
	if err != nil {
		t.Fatal(err)
	}
	entry := regexp.MustCompile(`(?m)^\s*'([a-z]+\.ps1)' = '((?:[^']|'')*)'\s*$`)
	found := entry.FindAllStringSubmatch(string(site), -1)
	if len(found) != 2 {
		t.Fatalf("site/install.ps1 has %d first lines, want install.ps1's and uninstall.ps1's", len(found))
	}
	for _, m := range found {
		script, err := os.ReadFile(m[1])
		if err != nil {
			t.Fatal(err)
		}
		first, _, _ := strings.Cut(strings.ReplaceAll(string(script), "\r\n", "\n"), "\n")
		if want := strings.ReplaceAll(m[2], "''", "'"); first != want {
			t.Errorf("%s starts %q, but site/install.ps1 expects %q", m[1], first, want)
		}
	}
}

// The site's Windows installer makes its working folder in Windows' own Temp folder, and
// checks its owner and entries by identifier, since Windows in another language names the
// groups otherwise.
func TestSiteInstallerChecksItsFolderByIdentifier(t *testing.T) {
	site, err := os.ReadFile("../site/install.ps1")
	if err != nil {
		t.Fatal(err)
	}
	for _, read := range []string{"GetOwner([Security.Principal.SecurityIdentifier])", "GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier])"} {
		if !strings.Contains(string(site), read) {
			t.Errorf("site/install.ps1 doesn't read its working folder with %s", read)
		}
	}
	if name := regexp.MustCompile(`(?i)BUILTIN\\|NT AUTHORITY\\|NTAccount|\.Owner\b`).FindString(string(site)); name != "" {
		t.Errorf("site/install.ps1 goes by the name %q, not an identifier", name)
	}
	if regexp.MustCompile(`(?i)GetTempPath`).MatchString(string(site)) {
		t.Error("site/install.ps1 makes its working folder in the person's temp folder, not in Windows' own Temp folder")
	}
}

func TestParseKeys(t *testing.T) {
	pub, err := os.ReadFile("testdata/releasekey/test-key.pub")
	if err != nil {
		t.Fatal(err)
	}
	if keys, err := parseKeys("\n" + string(pub) + "\n\n" + string(pub)); err != nil || len(keys) != 2 {
		t.Errorf("two keys and blank lines: %d keys, %v", len(keys), err)
	}
	for _, bad := range []string{"not a key", `no-pty ` + string(pub), strings.TrimSpace(string(pub)) + "\nssh-ed25519 AAAA"} {
		if _, err := parseKeys(bad); err == nil {
			t.Errorf("%q parsed", bad)
		}
	}
}
