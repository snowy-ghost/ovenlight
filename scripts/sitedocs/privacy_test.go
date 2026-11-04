package main

import (
	"os"
	"regexp"
	"strings"
	"testing"
)

// The privacy pages say what Cloudflare's record of each request holds, and promise none
// of what that record would make false.
func TestPrivacyPagesNameCloudflaresRecord(t *testing.T) {
	for _, page := range []string{"../../site/privacy.html", "../../site/privacy/android.html"} {
		b, err := os.ReadFile(page)
		if err != nil {
			t.Fatal(err)
		}
		text := string(b)
		if !strings.Contains(text, "Cloudflare keeps a record of each request") {
			t.Errorf("%s doesn't say Cloudflare keeps a record of each request", page)
		}
		for _, claim := range []string{"We keep no logs of our own", "keep no record of it"} {
			if strings.Contains(text, claim) {
				t.Errorf("%s still says %q", page, claim)
			}
		}
	}
}

// Every page that speaks for Ovenlight's privacy says "no analytics code", never a bare
// "no analytics", since App Privacy and Data safety declare Analytics for Cloudflare's
// record of the relay's requests.
var bareNoAnalytics = regexp.MustCompile(`(?i)\bno\b[^.<]{0,60}?\banalytics\b`)

func TestNoBareNoAnalyticsClaim(t *testing.T) {
	pages := []string{"../../site/privacy.html", "../../site/privacy/android.html", "../../site/index.html", "../../site/support.html", "../../README.md"}
	for _, page := range pages {
		b, err := os.ReadFile(page)
		if err != nil {
			t.Fatal(err)
		}
		text := string(b)
		for _, m := range bareNoAnalytics.FindAllStringIndex(text, -1) {
			if !strings.HasPrefix(text[m[1]:], " code") {
				t.Errorf("%s says %q", page, text[m[0]:m[1]])
			}
		}
	}
}
