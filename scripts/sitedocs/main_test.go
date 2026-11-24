package main

import "testing"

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
