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
	metaContent     = regexp.MustCompile(`<meta [^>]*content="([^"]*)"[^>]*>`)
	tags            = regexp.MustCompile(`<[^>]*>`)
	spaces          = regexp.MustCompile(`(\s|&nbsp;)+`)
	bareNoAnalytics = regexp.MustCompile(`(?i)\bno\b[^.]{0,60}?\banalytics\b( code\b)?`)
)

// readable is text as a browser or a link preview shows it: meta descriptions kept, other
// tags dropped, whitespace and &nbsp; one space.
func readable(text string) string {
	text = metaContent.ReplaceAllString(text, "$1. ")
	return spaces.ReplaceAllString(tags.ReplaceAllString(text, ""), " ")
}

// bareNoAnalyticsClaims finds each "no ... analytics" in text not followed by "code".
func bareNoAnalyticsClaims(text string) (claims []string) {
	text = readable(text)
	for _, m := range bareNoAnalytics.FindAllStringSubmatchIndex(text, -1) {
		if m[2] < 0 {
			claims = append(claims, text[m[0]:m[1]])
		}
	}
	return claims
}

// No page that speaks for Ovenlight's privacy says a bare "no analytics", since App Privacy
// and Data safety declare Analytics for Cloudflare's record of the relay's requests. Only
// the iPhone's page promises "no analytics code": on Android, Play Billing's own logger
// sends Google logs, which Data safety shares for Analytics.
func TestNoBareNoAnalyticsClaim(t *testing.T) {
	for text, want := range map[string]int{
		"no ads or <a href=x>analytics</a>.":                       1,
		"no analytics\n  code and no ads.":                         0,
		"no ads, tracking or analytics&nbsp;code":                  0,
		`<meta name="description" content="No ads or analytics.">`: 1,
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
		if page == "../../site/privacy.html" {
			for _, claim := range bareNoAnalyticsClaims(string(b)) {
				t.Errorf("%s says %q", page, claim)
			}
		} else {
			for _, claim := range bareNoAnalytics.FindAllString(readable(string(b)), -1) {
				t.Errorf("%s says %q, which Android's billing logs make untrue", page, claim)
			}
		}
	}
}

// No page calls Pilot Light a paid feature: it is a subscription that pays for our servers,
// which also deliver notifications, and guideline 4.10 is about selling those as a feature.
func TestPilotLightIsNeverAPaidFeature(t *testing.T) {
	paidFeature := regexp.MustCompile(`(?i)paid feature`)
	for _, page := range []string{"../../site/support.html", "../../site/index.html", "../../site/privacy.html",
		"../../site/privacy/android.html", "../../site/llms.txt", "../../README.md", "../../docs/connector.md"} {
		b, err := os.ReadFile(page)
		if err != nil {
			t.Fatal(err)
		}
		for _, claim := range paidFeature.FindAllString(readable(string(b)), -1) {
			t.Errorf("%s says %q", page, claim)
		}
	}
}
