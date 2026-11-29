package main

import (
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"testing"
)

// A docs page's full address is checked as a link to its file is, in each form the site
// serves: the page, its Markdown copy, and the .html and trailing-slash forms it redirects.
func TestResolveFullAddresses(t *testing.T) {
	byName := map[string]*doc{
		"connector":    {Name: "connector", ids: map[string]bool{"install-by-hand": true}},
		"app-contract": {Name: "app-contract", ids: map[string]bool{"keep-warm-copies": true}},
	}
	for dest, resolves := range map[string]bool{
		"https://ovenlight.app/docs/connector.md#install-by-hand":   true,
		"https://ovenlight.app/docs/app-contract#keep-warm-copies":  true,
		"https://ovenlight.app/docs/connector.html#install-by-hand": true,
		"https://ovenlight.app/docs/connector/":                     true,
		"https://ovenlight.app/docs/nope":                           false,
		"https://ovenlight.app/docs/app-contract#nope":              false,
		"https://ovenlight.app/docs/connector.md/":                  false,
	} {
		href, err := byName["connector"].resolve(dest, byName)
		if resolves && (err != nil || href != dest) {
			t.Errorf("%s: %q, %v", dest, href, err)
		}
		if !resolves && err == nil {
			t.Errorf("%s resolved", dest)
		}
	}
}

// A path on the site is a docs page and its heading, or a file in site/, with or without .html.
func TestOnSite(t *testing.T) {
	byName := map[string]*doc{"connector": {Name: "connector", ids: map[string]bool{"install-by-hand": true}}}
	for link, resolves := range map[string]bool{
		"/":                               true,
		"/support":                        true,
		"/install.sh":                     true,
		"/join":                           true,
		"/support.html":                   true,
		"/privacy/":                       true,
		"/support#contact":                true,
		"/docs/connector.md":              true,
		"/docs/connector.html":            true,
		"/docs/connector/":                true,
		"/docs":                           true,
		"/docs/connector#install-by-hand": true,
		"/docs/connector#nope":            false,
		"/docs/nope":                      false,
		"/nope":                           false,
		"/privacy/nope":                   false,
		"/images":                         false,
	} {
		if err := onSite(link, byName); (err == nil) != resolves {
			t.Errorf("%s: %v", link, err)
		}
	}
	if err := onSite("/support#nope", byName); err == nil || err.Error() != `site/support.html has no id="nope"` {
		t.Errorf("/support#nope: %v", err)
	}
}

// siteLinks reports a site page's link to an id the page lacks, an app's link to a heading
// the docs page lacks, and a link that goes nowhere in any file of the apps or the
// connector that git doesn't ignore, leaving test code, a build's output and the join
// page's invite fields alone.
func TestSiteLinks(t *testing.T) {
	was := root
	root = t.TempDir()
	t.Cleanup(func() { root = was })
	git := func(args ...string) {
		if out, err := exec.Command("git", append([]string{"-C", root}, args...)...).CombinedOutput(); err != nil {
			t.Fatalf("git %v: %v\n%s", args, err, out)
		}
	}
	git("init", "-q")
	for name, src := range map[string]string{
		".gitignore":                        "build/\n",
		"site/support.html":                 `<h2 id="contact">Contact</h2> <a href="/support#contact">Contact</a> <a href="/support#nope">`,
		"site/privacy/android.html":         `<h2 id="data">Data</h2> <a href="#data">Data</a> <a href="#">Top</a>` + "\n" + `<a href="#gone">`,
		"site/join.html":                    `<p>Join</p>`,
		"Ovenlight/Sources/Links.swift":     `let docs = "https://ovenlight.app/docs/connector#no-such-heading"`,
		"OvenlightShare/Share.swift":        `let page = "https://ovenlight.app/nope"`,
		"connector/internal/sub/sub.go":     `const page = "https://ovenlight.app/gone"`,
		"android/app/src/main/Links.kt":     `val docs = "https://ovenlight.app/docs/connector#install"`,
		"connector/invite.go":               `const link = "https://ovenlight.app/join#v=1&key=..."`,
		"OvenlightTests/LinkTests.swift":    `let page = "https://ovenlight.app/nope"`,
		"android/app/src/test/LinkTests.kt": `val page = "https://ovenlight.app/nope"`,
		"connector/invite_test.go":          `const page = "https://ovenlight.app/nope"`,
		"android/app/build/tmp/Links.kt":    `val page = "https://ovenlight.app/nope"`,
		"Ovenlight/Sources/Gone.swift":      `let page = "https://ovenlight.app/nope"`,
	} {
		f := filepath.Join(root, filepath.FromSlash(name))
		if err := os.MkdirAll(filepath.Dir(f), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(f, []byte(src), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	// Some files tracked and some not, and a tracked one deleted with its deletion unstaged.
	git("add", "Ovenlight")
	if err := os.Remove(filepath.Join(root, "Ovenlight", "Sources", "Gone.swift")); err != nil {
		t.Fatal(err)
	}
	byName := map[string]*doc{"connector": {Name: "connector", ids: map[string]bool{"install": true}}}
	problems, err := siteLinks(byName)
	want := []string{
		`site/support.html:1: href="/support#nope": site/support.html has no id="nope"`,
		`site/privacy/android.html:2: href="#gone": site/privacy/android.html has no id="gone"`,
		`Ovenlight/Sources/Links.swift:1: https://ovenlight.app/docs/connector#no-such-heading: no such heading`,
		`OvenlightShare/Share.swift:1: https://ovenlight.app/nope: no such page`,
		`connector/internal/sub/sub.go:1: https://ovenlight.app/gone: no such page`,
	}
	if err != nil || !slices.Equal(problems, want) {
		t.Errorf("%v\n%q", err, problems)
	}
}
