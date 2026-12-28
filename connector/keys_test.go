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

// Windows PowerShell's compiler for Add-Type puts some of its files directly in the
// person's %TEMP%, so the release's scripts compile nothing.
func TestWindowsScriptsCompileNothing(t *testing.T) {
	for _, name := range []string{"install.ps1", "uninstall.ps1"} {
		script, err := os.ReadFile(name)
		if err != nil {
			t.Fatal(err)
		}
		if line := regexp.MustCompile(`(?im)^[^#\n]*\bAdd-Type\b.*$`).FindString(string(script)); line != "" {
			t.Errorf("%s compiles code: %s", name, strings.TrimSpace(line))
		}
		if line := regexp.MustCompile(`(?im)^[^#\n]*SetEnvironmentVariable\(.*\$null.*$`).FindString(string(script)); line != "" {
			t.Errorf("%s passes $null for an environment variable, which newer .NET writes as an empty one: %s", name, strings.TrimSpace(line))
		}
	}
}

// uninstall.ps1 removes the release's license and notices from the bin folder with the
// binary, without --purge (TestWindowsNoticesGoWithTheBinary holds where that folder is).
func TestUninstallPS1RemovesTheWindowsNotices(t *testing.T) {
	b, err := os.ReadFile("uninstall.ps1")
	if err != nil {
		t.Fatal(err)
	}
	uninstall := strings.ReplaceAll(string(b), "\r\n", "\n")
	purge := strings.Index(uninstall, "if ($args -contains '--purge')")
	for _, notice := range []string{"LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.txt"} {
		if i := strings.Index(uninstall, "(Join-Path $binDir '"+notice+"')"); i < 0 || i > purge {
			t.Errorf("uninstall.ps1 doesn't remove %s from the bin folder without --purge", notice)
		}
	}
}

// The site's Windows installer's code names no folder under the home folder but the
// connector's bin folder, where it puts the release's notices beside the binary
// (TestWindowsNoticesGoWithTheBinary), so its own steps leave nothing else there: the
// release's install.ps1 keeps the uninstall script under Program Files. It names the
// home folder by none of the variables, environment variables, providers or temp folder
// calls that lead there, and asks GetFolderPath only for folders outside it. The temp
// folder variables it names point at its own working folder while it runs, and get back
// the values it saved.
func TestSiteInstallerWritesNothingUnderHome(t *testing.T) {
	site, err := os.ReadFile("../site/install.ps1")
	if err != nil {
		t.Fatal(err)
	}
	home := regexp.MustCompile(`(?i)\bHOME\b|HOME(?:DRIVE|PATH|SHARE)|USERPROFILE|\$PROFILE\b|\bOneDrive|\bAPPDATA\b|LOCALAPPDATA|PSProvider|~|GetTemp\w*`)
	folders := regexp.MustCompile(`(?i)GetFolderPath\s*\(([^),]*)`)
	outside := regexp.MustCompile(`(?i)^['"]?(?:\[(?:System\.)?Environment\+SpecialFolder\]::)?(?:Windows|System|SystemX86|ProgramFiles|ProgramFilesX86|CommonApplicationData)['"]?$`)
	const notices = "$binDir = Join-Path $env:LOCALAPPDATA 'ovenlight\\bin'"
	for i, line := range strings.Split(strings.ReplaceAll(string(site), "\r\n", "\n"), "\n") {
		code := strings.TrimSpace(line)
		if strings.HasPrefix(code, "#") || code == notices {
			continue
		}
		if found := home.FindString(code); found != "" {
			t.Errorf("site/install.ps1:%d names a folder under the home folder by %q", i+1, found)
		}
		for _, m := range folders.FindAllStringSubmatch(code, -1) {
			if !outside.MatchString(strings.TrimSpace(m[1])) {
				t.Errorf("site/install.ps1:%d asks GetFolderPath for %q, not a folder outside the home folder", i+1, m[1])
			}
		}
	}
	if strings.Count(string(site), notices) != 1 {
		t.Errorf("site/install.ps1 names the bin folder by %%LOCALAPPDATA%% other than once, as %s", notices)
	}
}

// On Windows the release's license and notices live beside the binary: the site's
// install.ps1 copies them from the checked release into the bin folder install.ps1 puts
// the binary in, and uninstall.ps1 uses, once install.ps1 has succeeded, and uses that
// folder for nothing else.
func TestWindowsNoticesGoWithTheBinary(t *testing.T) {
	read := func(name string) string {
		b, err := os.ReadFile(name)
		if err != nil {
			t.Fatal(err)
		}
		return strings.ReplaceAll(string(b), "\r\n", "\n")
	}
	site, install, uninstall := read("../site/install.ps1"), read("install.ps1"), read("uninstall.ps1")
	for name, src := range map[string]string{"install.ps1": install, "uninstall.ps1": uninstall} {
		if !strings.Contains(src, "$support = Join-Path $env:LOCALAPPDATA 'ovenlight'\n$binDir = Join-Path $support 'bin'\n") {
			t.Errorf("%s doesn't keep the binary in %%LOCALAPPDATA%%\\ovenlight\\bin, where the site's install.ps1 puts the notices", name)
		}
	}
	ran := strings.Index(site, "-File (Join-Path $release 'install.ps1')\n    if ($LASTEXITCODE) { throw 'the install script stopped")
	bin := strings.Index(site, "$binDir = Join-Path $env:LOCALAPPDATA 'ovenlight\\bin'\n")
	copied := strings.Index(site, "Copy-Item -Force -LiteralPath (Join-Path $release $notice) -Destination (Join-Path $binDir $notice)")
	if ran < 0 || bin < ran || copied < bin {
		t.Error("site/install.ps1 doesn't copy the notices from the checked release into the bin folder once install.ps1 has succeeded")
	}
	var code strings.Builder
	for _, line := range strings.Split(site, "\n") {
		if !strings.HasPrefix(strings.TrimSpace(line), "#") {
			code.WriteString(line + "\n")
		}
	}
	if n := len(regexp.MustCompile(`(?i)\$\{?binDir\b`).FindAllString(code.String(), -1)); n != 2 {
		t.Errorf("site/install.ps1 uses $binDir %d times, want 2: where it's set and where the notices are copied", n)
	}
	copies := regexp.MustCompile(`foreach \(\$notice in ([^)]*)\)`).FindStringSubmatch(site)
	shipped := regexp.MustCompile(`\$shipped = (.*)`).FindStringSubmatch(site)
	if copies == nil || shipped == nil {
		t.Fatal("site/install.ps1 has no list of notices to copy, or of a release's files")
	}
	for _, notice := range []string{"LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.txt"} {
		if !strings.Contains(copies[1], "'"+notice+"'") || !strings.Contains(shipped[1], "'"+notice+"'") {
			t.Errorf("site/install.ps1 doesn't copy %s, one of the release's files", notice)
		}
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
