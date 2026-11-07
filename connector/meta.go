package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"unicode/utf16"

	"golang.org/x/net/html"
)

// SiteManifest is what the connector serves at /.well-known/ovenlight.json so Ovenlight
// can list the app with its name, icon and color.
type SiteManifest struct {
	Name        string       `json:"name"`
	Slug        string       `json:"slug"`
	Icon        *string      `json:"icon"`        // path on the app's own origin, or null
	ThemeColor  *string      `json:"themeColor"`  // CSS color, or null
	ShareTarget *ShareTarget `json:"shareTarget"` // where a phone's share goes, or null
	Version     int          `json:"version"`
	// targetUnread is a read that failed before it reached a share target. The answer
	// leaves shareTarget out then, so a phone keeps the one it saved, as it keeps an icon
	// and color for a null: a null target says the app has none.
	targetUnread bool
}

func (m SiteManifest) MarshalJSON() ([]byte, error) {
	type fields SiteManifest
	if !m.targetUnread {
		return json.Marshal(fields(m))
	}
	return json.Marshal(struct {
		fields
		ShareTarget *ShareTarget `json:"shareTarget,omitempty"`
	}{fields: fields(m)})
}

// ShareTarget is the web manifest's share_target, in the form a phone can use.
type ShareTarget struct {
	Action  string      `json:"action"` // path on the app's own origin
	Method  string      `json:"method"` // GET or POST
	Enctype string      `json:"enctype"`
	Params  ShareParams `json:"params"`
}

// formEnctype is the one enctype phones send a share as. filesEnctype, the one other the Web
// Share Target spec allows, is kept for the day they take files.
const (
	formEnctype  = "application/x-www-form-urlencoded"
	filesEnctype = "multipart/form-data"
)

// ShareParams names the fields the app reads a share from.
type ShareParams struct {
	Title string `json:"title,omitempty"`
	Text  string `json:"text,omitempty"`
	URL   string `json:"url,omitempty"`
}

const siteManifestPath = "/.well-known/ovenlight.json"

// pageInfo is what the app's home page says about itself.
type pageInfo struct {
	Manifest   string // href of <link rel="manifest">
	TouchIcon  string // href of <link rel="apple-touch-icon">
	ThemeColor string // first <meta name="theme-color">
}

func parsePage(r io.Reader) pageInfo {
	var info pageInfo
	z := html.NewTokenizer(r)
	for {
		switch z.Next() {
		case html.ErrorToken:
			return info
		case html.StartTagToken, html.SelfClosingTagToken:
			name, hasAttr := z.TagName()
			if !hasAttr {
				continue
			}
			attrs := tagAttrs(z)
			switch string(name) {
			case "link":
				rels := strings.Fields(strings.ToLower(attrs["rel"]))
				href := strings.TrimSpace(attrs["href"])
				if href == "" {
					continue
				}
				for _, rel := range rels {
					if rel == "manifest" && info.Manifest == "" {
						info.Manifest = href
					}
					if rel == "apple-touch-icon" && info.TouchIcon == "" {
						info.TouchIcon = href
					}
				}
			case "meta":
				if strings.EqualFold(attrs["name"], "theme-color") && info.ThemeColor == "" {
					info.ThemeColor = strings.TrimSpace(attrs["content"])
				}
			}
		}
	}
}

// tagAttrs reads the current tag's attributes; of a repeated one, the first counts.
func tagAttrs(z *html.Tokenizer) map[string]string {
	attrs := map[string]string{}
	for {
		k, v, more := z.TagAttr()
		key := string(k)
		if _, seen := attrs[key]; !seen {
			attrs[key] = string(v)
		}
		if !more {
			return attrs
		}
	}
}

type webManifest struct {
	ThemeColor string         `json:"theme_color"`
	Icons      []manifestIcon `json:"icons"`
	// Read apart from the rest, so a share_target of the wrong shape costs the app its
	// shares and not its icon, and by its exact name (see UnmarshalJSON).
	ShareTarget json.RawMessage `json:"-"`
}

// UnmarshalJSON reads share_target by its exact name, as phones and the spec do:
// encoding/json alone would also take SHARE_TARGET.
func (m *webManifest) UnmarshalJSON(data []byte) error {
	type fields webManifest
	var members map[string]json.RawMessage
	if err := json.Unmarshal(data, (*fields)(m)); err != nil {
		return err
	}
	if err := json.Unmarshal(data, &members); err != nil {
		return err
	}
	m.ShareTarget = members["share_target"]
	return nil
}

type manifestIcon struct {
	Src   string `json:"src"`
	Sizes string `json:"sizes"`
	Type  string `json:"type"`
}

// bestIcon picks the raster icon closest to 512 px, the larger of two as close (a
// smaller one looks blurry, a bigger one only costs download), and skips SVG, which
// Ovenlight can't use as an image.
func (m webManifest) bestIcon() string {
	best, bestScore := "", math.MinInt
	for _, icon := range m.Icons {
		src := strings.TrimSpace(icon.Src)
		if src == "" || strings.Contains(icon.Type, "svg") || strings.HasSuffix(strings.ToLower(strings.SplitN(src, "?", 2)[0]), ".svg") {
			continue
		}
		size := largestSize(icon.Sizes)
		score := -2 * max(size-512, 512-size)
		if size >= 512 {
			score++
		}
		if score > bestScore {
			best, bestScore = src, score
		}
	}
	return best
}

func largestSize(sizes string) int {
	largest := 0
	for _, token := range strings.Fields(strings.ToLower(sizes)) {
		w, _, ok := strings.Cut(token, "x")
		if !ok {
			continue
		}
		if n, err := strconv.Atoi(w); err == nil && n > largest {
			largest = n
		}
	}
	return largest
}

// sameOriginPath resolves ref against base and returns its path and query, but only
// when it stays on base's host, whatever its scheme, since only the path and query are
// used: a URL the app builds from a request with X-Forwarded-Proto: https says https.
// Ovenlight fetches the icon from the app's tailnet host, so an icon hosted elsewhere
// can't be proxied.
func sameOriginPath(base *url.URL, ref string) (string, bool) {
	u, err := base.Parse(ref)
	if err != nil || u.Host != base.Host {
		return "", false
	}
	p := u.EscapedPath()
	if p == "" {
		p = "/"
	}
	if strings.HasPrefix(p, "//") {
		return "", false // read as a link, //host/x names another host
	}
	if u.RawQuery != "" {
		p += "?" + u.RawQuery
	}
	return strictURI(p), true
}

// strictURI percent-encodes each byte RFC 3986 doesn't allow in a path or query, and a %
// that starts no escape. Go's parser keeps them as written, and Android's java.net.URI
// refuses them (a space or a brace), so the phone couldn't use the path.
func strictURI(s string) string {
	var b strings.Builder
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch {
		case c == '%' && i+2 < len(s) && ishex(s[i+1]) && ishex(s[i+2]),
			'a' <= c && c <= 'z', 'A' <= c && c <= 'Z', '0' <= c && c <= '9',
			strings.IndexByte("-._~!$&'()*+,;=:@/?", c) >= 0:
			b.WriteByte(c)
		default:
			fmt.Fprintf(&b, "%%%02X", c)
		}
	}
	return b.String()
}

func ishex(c byte) bool {
	return '0' <= c && c <= '9' || 'a' <= c && c <= 'f' || 'A' <= c && c <= 'F'
}

// maxShareTarget is the longest share target the phones keep from the connector's answer,
// counted as both phones' ShareTarget.size counts it: its action, method, enctype and params
// together, in UTF-16 units. They drop a longer one.
const maxShareTarget = 2048

// size is the share target's length as the phones count it, for maxShareTarget.
func (s ShareTarget) size() int {
	n := 0
	for _, field := range []string{s.Action, s.Method, s.Enctype, s.Params.Title, s.Params.Text, s.Params.URL} {
		for _, r := range field {
			n += utf16.RuneLen(r)
		}
	}
	return n
}

// shareTarget turns the manifest's share_target into what a phone can use. Without one
// it returns nil and no reason; with one it can't use, nil and why, for ovenlight check.
// Members are read by their exact names, as phones and the spec read them: a missing or
// null one takes its default, and one of another type makes the target unusable.
func (m webManifest) shareTarget(manifestURL *url.URL) (*ShareTarget, string) {
	if len(m.ShareTarget) == 0 || string(m.ShareTarget) == "null" {
		return nil, ""
	}
	var declared, params map[string]json.RawMessage
	if err := json.Unmarshal(m.ShareTarget, &declared); err != nil {
		return nil, "it isn't an object with action, method and params"
	}
	if raw, ok := declared["params"]; ok && json.Unmarshal(raw, &params) != nil {
		return nil, "its params aren't an object"
	}
	action, okAction := stringMember(declared, "action", "")
	method, okMethod := stringMember(declared, "method", "GET")
	enctype, okEnctype := stringMember(declared, "enctype", formEnctype)
	title, okTitle := stringMember(params, "title", "")
	text, okText := stringMember(params, "text", "")
	link, okURL := stringMember(params, "url", "")
	switch {
	case !okAction:
		return nil, "its action isn't a string"
	case !okMethod:
		return nil, "its method isn't a string"
	case !okEnctype:
		return nil, "its enctype isn't a string"
	case !okTitle:
		return nil, "its params' title isn't a string"
	case !okText:
		return nil, "its params' text isn't a string"
	case !okURL:
		return nil, "its params' url isn't a string"
	}
	if upper := strings.ToUpper(method); upper != "GET" && upper != "POST" {
		return nil, "its method is " + strconv.Quote(method) + ", and only GET and POST work"
	} else {
		method = upper
	}
	// The spec's two, each compared whole as the phones do, and files only with POST.
	switch lower := strings.ToLower(enctype); {
	case lower == filesEnctype && method != "POST":
		return nil, "its enctype is " + filesEnctype + ", which needs method POST"
	case lower != formEnctype && lower != filesEnctype:
		return nil, "its enctype is " + strconv.Quote(enctype) + ", and only " + formEnctype + " and " + filesEnctype + " are allowed"
	default:
		enctype = lower
	}
	// The phones send a title only beside a text or url.
	named := ShareParams{Title: title, Text: text, URL: link}
	if named.Text == "" && named.URL == "" {
		return nil, "its params name no text or url"
	}
	declaredAction := strings.TrimSpace(action)
	if declaredAction == "" {
		return nil, "it names no action"
	}
	action, ok := sameOriginPath(manifestURL, declaredAction)
	if !ok {
		return nil, "its action, " + declaredAction + ", isn't a path on the app's own origin"
	}
	// Measured as resolved and encoded, which is what the phones get.
	target := &ShareTarget{Action: action, Method: method, Enctype: enctype, Params: named}
	if n := target.size(); n > maxShareTarget {
		return nil, fmt.Sprintf("its action, method, enctype and param names come to %d UTF-16 units, and the phones keep at most %d", n, maxShareTarget)
	}
	return target, ""
}

// stringMember reads obj[key] as a string, or as or when it's missing or null. It isn't ok
// when the member is another type.
func stringMember(obj map[string]json.RawMessage, key, or string) (string, bool) {
	var v *string
	if raw, found := obj[key]; found && json.Unmarshal(raw, &v) != nil {
		return "", false
	}
	if v == nil {
		return or, true
	}
	return *v, true
}

// buildSiteManifest combines the page and its web manifest (nil when there is none).
func buildSiteManifest(app App, pageURL *url.URL, page pageInfo, manifestURL *url.URL, manifest *webManifest) SiteManifest {
	out := SiteManifest{Name: app.Name, Slug: app.Slug, Version: 1}
	theme := page.ThemeColor
	if manifest != nil {
		// The manifest's wins when it's a form the phones read, or the page has none.
		if m := manifest.ThemeColor; m != "" && (hexColor.MatchString(strings.TrimSpace(m)) || theme == "") {
			theme = m
		}
		if src := manifest.bestIcon(); src != "" {
			if p, ok := sameOriginPath(manifestURL, src); ok {
				out.Icon = &p
			}
		}
		out.ShareTarget, _ = manifest.shareTarget(manifestURL)
	}
	if out.Icon == nil && page.TouchIcon != "" {
		if p, ok := sameOriginPath(pageURL, page.TouchIcon); ok {
			out.Icon = &p
		}
	}
	if theme != "" {
		out.ThemeColor = &theme
	}
	return out
}

const maxMetaBody = 1 << 20

// fetchSiteManifest reads the app's home page and web manifest from upstream. It returns
// an error when the page failed to load, or the manifest it links failed in a way a later
// read may pass, and none for a manifest that reading again wouldn't change.
func fetchSiteManifest(ctx context.Context, client *http.Client, upstream *url.URL, app App) (SiteManifest, error) {
	d, err := discover(ctx, client, upstream)
	if err != nil {
		return SiteManifest{Name: app.Name, Slug: app.Slug, Version: 1, targetUnread: true}, err
	}
	site := buildSiteManifest(app, d.pageURL, d.page, d.manifestURL, d.manifest)
	if d.manifestFailed {
		site.targetUnread = true
		return site, d.manifestErr
	}
	return site, nil
}

// discovery is what the connector reads about an app: its home page, and the web
// manifest that page links when it can be used.
type discovery struct {
	pageURL        *url.URL
	page           pageInfo
	manifestURL    *url.URL // nil without a usable manifest
	manifest       *webManifest
	manifestErr    error // why a linked manifest went unused
	manifestFailed bool  // manifestErr is one a later read may pass: the network, a timeout, 5xx, 408 or 429
}

// discover reads the home page and its web manifest from upstream. It returns an error
// only when the home page itself can't be read. Each one's links resolve against where
// its redirects end, as a browser's do.
func discover(ctx context.Context, client *http.Client, upstream *url.URL) (*discovery, error) {
	d := &discovery{}
	body, page, err := fetch(ctx, client, upstream.ResolveReference(&url.URL{Path: "/"}))
	if err != nil {
		return nil, err
	}
	d.pageURL = page
	d.page = parsePage(bytes.NewReader(body))
	if d.page.Manifest == "" {
		return d, nil
	}
	u, err := d.pageURL.Parse(d.page.Manifest)
	if err != nil || u.Host != d.pageURL.Host {
		d.manifestErr = fmt.Errorf("its link, %s, isn't a relative URL", d.page.Manifest)
		return d, nil
	}
	data, u, err := fetch(ctx, client, u)
	if err != nil {
		// Another 4xx is the app's answer and a redirect off the app is like a bad link:
		// reading again wouldn't change either.
		var status statusError
		passing := !errors.Is(err, errLeavesApp) && (!errors.As(err, &status) || status.code >= 500 ||
			status.code == http.StatusRequestTimeout || status.code == http.StatusTooManyRequests)
		d.manifestErr, d.manifestFailed = err, passing
		return d, nil
	}
	var m webManifest
	if err := json.Unmarshal(data, &m); err != nil {
		d.manifestErr = fmt.Errorf("%s isn't JSON: %v", u.Path, err)
		return d, nil
	}
	d.manifest, d.manifestURL = &m, u
	return d, nil
}

// fetch returns u's body and the URL its redirects ended at. It asks as the proxy does,
// with X-Forwarded-Proto: https, over the plain http the app answers on 127.0.0.1, and the
// URL it returns is https, so links the app builds from that scheme stay on the app.
func fetch(ctx context.Context, client *http.Client, u *url.URL) ([]byte, *url.URL, error) {
	dial := *u
	dial.Scheme = "http"
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, dial.String(), nil)
	if err != nil {
		return nil, nil, err
	}
	req.Header.Set("X-Forwarded-Proto", "https")
	resp, err := client.Do(req)
	if err != nil {
		return nil, nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		return nil, nil, statusError{resp.Request.URL.Path, resp.Status, resp.StatusCode}
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, maxMetaBody))
	final := *resp.Request.URL
	final.Scheme = "https"
	return body, &final, err
}

// statusError is an answer outside 2xx.
type statusError struct {
	path, status string
	code         int
}

func (e statusError) Error() string { return "GET " + e.path + ": " + e.status }
