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

var (
	tags            = regexp.MustCompile(`<[^>]*>`)
	spaces          = regexp.MustCompile(`(\s|&nbsp;)+`)
	bareNoAnalytics = regexp.MustCompile(`(?i)\bno\b[^.]{0,60}?\banalytics\b( code\b)?`)
)

// bareNoAnalyticsClaims finds each "no ... analytics" in text not followed by "code", read
// as a browser shows it: tags dropped, whitespace and &nbsp; one space.
func bareNoAnalyticsClaims(text string) (claims []string) {
	text = spaces.ReplaceAllString(tags.ReplaceAllString(text, ""), " ")
	for _, m := range bareNoAnalytics.FindAllStringSubmatchIndex(text, -1) {
		if m[2] < 0 {
			claims = append(claims, text[m[0]:m[1]])
		}
	}
	return claims
}

// Every page that speaks for Ovenlight's privacy says "no analytics code", never a bare
// "no analytics", since App Privacy and Data safety declare Analytics for Cloudflare's
// record of the relay's requests.
func TestNoBareNoAnalyticsClaim(t *testing.T) {
	for text, want := range map[string]int{
		"no ads or <a href=x>analytics</a>.":      1,
		"no analytics\n  code and no ads.":        0,
		"no ads, tracking or analytics&nbsp;code": 0,
	} {
		if got := len(bareNoAnalyticsClaims(text)); got != want {
			t.Errorf("%q: %d bare claims, want %d", text, got, want)
		}
	}
	pages := []string{"../../site/privacy.html", "../../site/privacy/android.html", "../../site/index.html", "../../site/support.html", "../../README.md"}
	for _, page := range pages {
		b, err := os.ReadFile(page)
		if err != nil {
			t.Fatal(err)
		}
		for _, claim := range bareNoAnalyticsClaims(string(b)) {
			t.Errorf("%s says %q", page, claim)
		}
	}
}
