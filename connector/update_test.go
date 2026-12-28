package main

import (
	"archive/tar"
	"archive/zip"
	"bytes"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"testing/iotest"
	"time"
)

// testIndex is an index's JSON, with this system's archive hashed as sum.
func testIndex(latest, secure, below string, serial int64, sum string) []byte {
	b, _ := json.Marshal(map[string]any{"latest": latest, "secure": secure, "reinstallBelow": below,
		"serial": serial, "archives": map[string]string{archiveName(): sum}})
	return b
}

func mustIndex(t *testing.T, data []byte) *updateIndex {
	t.Helper()
	idx, err := parseIndex(data)
	if err != nil {
		t.Fatalf("%s: %v", data, err)
	}
	return idx
}

func TestParseIndex(t *testing.T) {
	data, err := os.ReadFile("testdata/update/index.json")
	if err != nil {
		t.Fatal(err)
	}
	idx := mustIndex(t, data)
	if idx.Latest != "1.1.1" || idx.Secure != "1.0.6" || idx.ReinstallBelow != "1.1.0" || idx.Serial != 1793000000 || len(idx.Archives) != 5 {
		t.Errorf("%+v", idx)
	}
	mustIndex(t, []byte(`{"latest": "1.1.1", "secure": "1.1.1", "reinstallBelow": "1.1.1", "serial": 1, "added": [1]}`))
	for _, bad := range []string{
		`not json`,
		`{"latest": "1.1.1", "secure": "1.0.6", "serial": 1}`,
		`{"latest": "1.1", "secure": "1.0.6", "reinstallBelow": "1.0.0", "serial": 1}`,
		`{"latest": "01.1.1", "secure": "1.0.6", "reinstallBelow": "1.0.0", "serial": 1}`,
		`{"latest": "+1.1.1", "secure": "1.0.6", "reinstallBelow": "1.0.0", "serial": 1}`,
		`{"latest": "1.1.1-rc1", "secure": "1.0.6", "reinstallBelow": "1.0.0", "serial": 1}`,
		`{"latest": "1.1.1", "secure": "1.0.6", "reinstallBelow": "1.0.0", "serial": 0}`,
		`{"latest": "1.1.1", "secure": "1.0.6", "reinstallBelow": "1.0.0"}`,
		`{"latest": "1.1.1", "secure": "1.2.0", "reinstallBelow": "1.0.0", "serial": 1}`,
		`{"latest": "1.1.1", "secure": "1.0.6", "reinstallBelow": "1.2.0", "serial": 1}`,
	} {
		if _, err := parseIndex([]byte(bad)); err == nil {
			t.Errorf("%s parsed", bad)
		}
	}
}

// useTestKey trusts only the test key until the test ends.
func useTestKey(t *testing.T) {
	pub, err := os.ReadFile("testdata/releasekey/test-key.pub")
	if err != nil {
		t.Fatal(err)
	}
	k := releaseKeys
	t.Cleanup(func() { releaseKeys = k })
	releaseKeys = mustParseKeys(string(pub))
}

func TestReadIndex(t *testing.T) {
	useTestKey(t)
	data, _ := os.ReadFile("testdata/update/index.json")
	sig, _ := os.ReadFile("testdata/update/index.json.ovenlight-latest.sig")
	if _, err := readIndex(data, sig, nsLatest); err != nil {
		t.Error(err)
	}
	if _, err := readIndex(append(data, bytes.Repeat([]byte(" "), maxIndexBytes)...), sig, nsLatest); err == nil {
		t.Error("an index over 4 KB was read")
	}
	if _, err := readIndex(data, sig, nsCanary); err == nil {
		t.Error("a published index was read as a canary")
	}

	if _, _, err := checkIndex(nil, data, nil); err == nil {
		t.Error("an unsigned index was taken")
	}
}

func TestCheckIndex(t *testing.T) {
	useTestKey(t)
	held := testIndex("1.2.0", "1.1.3", "1.1.0", 100, "")
	check := func(held, data []byte) (bool, error) {
		_, fresh, err := checkIndex(held, data, signIndex(t, data, nsLatest))
		return fresh, err
	}
	for name, c := range map[string]struct {
		data  []byte
		fresh bool
		ok    bool
	}{
		"same bytes":                   {held, false, true},
		"higher serial":                {testIndex("1.2.1", "1.1.3", "1.1.0", 101, ""), true, true},
		"higher secure":                {testIndex("1.2.1", "1.2.1", "1.2.0", 101, ""), true, true},
		"a pull, to an older latest":   {testIndex("1.1.9", "1.1.3", "1.1.0", 101, ""), true, true},
		"same serial, different bytes": {testIndex("1.2.1", "1.1.3", "1.1.0", 100, ""), false, false},
		"lower serial":                 {testIndex("1.2.1", "1.1.3", "1.1.0", 99, ""), false, false},
		"lower secure":                 {testIndex("1.2.1", "1.1.2", "1.1.0", 101, ""), false, false},
		"lower reinstallBelow":         {testIndex("1.2.1", "1.1.3", "1.0.9", 101, ""), false, false},
	} {
		fresh, err := check(held, c.data)
		if (err == nil) != c.ok || (c.ok && fresh != c.fresh) {
			t.Errorf("%s: fresh %v, %v", name, fresh, err)
		}
	}
	if fresh, err := check(nil, held); err != nil || !fresh {
		t.Errorf("nothing held: %v %v", fresh, err)
	}
	if _, err := check([]byte("{}"), held); err == nil {
		t.Error("judged against an unreadable index")
	}
}

// A canary index takes every check but the serial, and only in its own namespace.
func TestCanaryIndex(t *testing.T) {
	useTestKey(t)
	data, _ := os.ReadFile("testdata/update/index.json")
	sig, _ := os.ReadFile("testdata/update/index.json.ovenlight-canary.sig")
	for _, c := range []struct {
		held []byte
		ok   bool
	}{
		{nil, true},
		{testIndex("1.1.0", "1.0.6", "1.1.0", 1, ""), true},
		{testIndex("1.1.0", "1.0.6", "1.1.0", 2e9, ""), true}, // a higher serial
		{testIndex("1.1.0", "1.0.7", "1.1.0", 1, ""), false},
		{testIndex("1.1.1", "1.0.6", "1.1.1", 1, ""), false},
	} {
		if _, _, err := readAgainst(c.held, data, sig, nsCanary); (err == nil) != c.ok {
			t.Errorf("held %s: %v", c.held, err)
		}
	}
	latest, _ := os.ReadFile("testdata/update/index.json.ovenlight-latest.sig")
	if _, _, err := readAgainst(nil, data, latest, nsCanary); err == nil {
		t.Error("a published index was taken as a canary")
	}
}

func TestUpdateTarget(t *testing.T) {
	idx := mustIndex(t, testIndex("1.2.0", "1.1.3", "1.1.0", 1, ""))
	seen := time.Date(2026, 10, 21, 9, 0, 0, 0, time.UTC)
	for v, want := range map[string]struct {
		target string
		due    time.Time
		script bool
	}{
		"1.1.5":     {"1.2.0", seen.Add(48 * updateHour), false},
		"1.1.3":     {"1.2.0", seen.Add(48 * updateHour), false},
		"1.1.2":     {"1.2.0", seen, false}, // below secure: at once
		"1.1.0":     {"1.2.0", seen, false},
		"1.0.9":     {"", time.Time{}, true}, // below reinstallBelow
		"1.2.0":     {},
		"1.3.0":     {}, // never a downgrade
		"":          {},
		"1.2.0-rc1": {},
	} {
		target, due, script := updateTarget(v, idx, seen)
		if target != want.target || !due.Equal(want.due) || script != want.script {
			t.Errorf("%q: %q %v %v", v, target, due, script)
		}
	}
}

// A time read back from update.json keeps the offset it was saved in: its time of day is
// the one where the computer is now.
func TestDayTimeIsLocal(t *testing.T) {
	here := time.Date(2026, 10, 21, 2, 30, 0, 0, time.Local)
	_, offset := here.Zone()
	saved := here.In(time.FixedZone("", offset-5*60*60)) // 21:30 the evening before
	if dayTime(saved) != dayTime(here) {
		t.Errorf("%v: %v, not %v", saved, dayTime(saved), dayTime(here))
	}
}

func TestDownloadArchive(t *testing.T) {
	body := []byte("an archive")
	sum := sha256.Sum256(body)
	good := mustIndex(t, testIndex("1.2.0", "1.1.0", "1.1.0", 1, hex.EncodeToString(sum[:])))
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/1.2.0/" + archiveName():
			w.Write(body)
		case "/redirect/1.2.0/" + archiveName():
			http.Redirect(w, r, "/1.2.0/"+archiveName(), http.StatusFound)
		case "/longer/1.2.0/" + archiveName():
			io.CopyN(w, zeros{}, maxArchiveBytes+1)
		case "/slow/1.2.0/" + archiveName():
			<-r.Context().Done()
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()
	bin := t.TempDir()
	path := filepath.Join(bin, "ovenlight.download")

	// An old download is deleted, not written into.
	old := filepath.Join(t.TempDir(), "old")
	os.WriteFile(path, []byte("old"), 0o600)
	if err := os.Link(path, old); err != nil {
		t.Fatal(err)
	}
	got, err := downloadArchive(context.Background(), srv.URL, bin, good)
	if b, _ := os.ReadFile(got); err != nil || got != path || !bytes.Equal(b, body) {
		t.Fatalf("%s: %q, %v", got, b, err)
	}
	oldInfo, _ := os.Stat(old)
	newInfo, _ := os.Stat(path)
	if b, _ := os.ReadFile(old); string(b) != "old" || os.SameFile(oldInfo, newInfo) {
		t.Errorf("the old download was written into: %q", b)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancel()
	for name, c := range map[string]struct {
		ctx  context.Context
		base string
		idx  *updateIndex
	}{
		"another hash":    {context.Background(), srv.URL, mustIndex(t, testIndex("1.2.0", "1.1.0", "1.1.0", 1, strings.Repeat("0", 64)))},
		"no archive":      {context.Background(), srv.URL, mustIndex(t, []byte(`{"latest": "1.2.0", "secure": "1.1.0", "reinstallBelow": "1.1.0", "serial": 1}`))},
		"not there":       {context.Background(), srv.URL, mustIndex(t, testIndex("1.2.1", "1.1.0", "1.1.0", 1, hex.EncodeToString(sum[:])))},
		"a redirect":      {context.Background(), srv.URL + "/redirect", good},
		"too long":        {context.Background(), srv.URL + "/longer", good},
		"past a deadline": {ctx, srv.URL + "/slow", good},
	} {
		if _, err := downloadArchive(c.ctx, c.base, bin, c.idx); err == nil {
			t.Errorf("%s: downloaded", name)
		}
		if _, err := os.Lstat(path); !errors.Is(err, os.ErrNotExist) {
			t.Errorf("%s: left %v", name, err)
		}
	}
}

// A host that takes the connection and goes silent, before its headers or partway through
// the body, fails the download once nothing has arrived for stallTimeout, long before the
// download's own deadline, over HTTP/1.1 and HTTP/2. A slow download whose data keeps
// arriving goes on for longer.
func TestDownloadStalls(t *testing.T) {
	was := stallTimeout
	stallTimeout = 2 * time.Second
	t.Cleanup(func() { stallTimeout = was })
	const chunk, chunks = 100, 24 // the slow download: a chunk each 250ms, 6s in all
	body := bytes.Repeat([]byte("a"), chunk*chunks)
	sum := sha256.Sum256(body)
	idx := mustIndex(t, testIndex("1.2.0", "1.1.0", "1.1.0", 1, hex.EncodeToString(sum[:])))
	release := make(chan struct{})
	var sawH2 atomic.Bool
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.ProtoMajor == 2 {
			sawH2.Store(true)
		}
		silent := func() {
			select {
			case <-r.Context().Done():
			case <-release:
			}
		}
		switch r.URL.Path {
		case "/headers/1.2.0/" + archiveName():
			silent()
		case "/body/1.2.0/" + archiveName():
			w.Header().Set("Content-Length", strconv.Itoa(len(body)))
			w.Write(body[:chunk])
			w.(http.Flusher).Flush()
			silent()
		case "/slow/1.2.0/" + archiveName():
			w.Header().Set("Content-Length", strconv.Itoa(len(body)))
			for i := 0; i < chunks; i++ {
				time.Sleep(250 * time.Millisecond)
				w.Write(body[i*chunk : (i+1)*chunk])
				w.(http.Flusher).Flush()
			}
		}
	})
	srv := httptest.NewServer(handler)
	defer srv.Close()
	h2 := httptest.NewUnstartedServer(handler)
	h2.EnableHTTP2 = true
	h2.StartTLS()
	defer h2.Close()
	defer close(release)
	bin := t.TempDir()

	old := updateClient
	defer func() { updateClient = old }()
	tr := old.Transport.(*http.Transport).Clone()
	tr.TLSClientConfig, tr.ForceAttemptHTTP2 = h2.Client().Transport.(*http.Transport).TLSClientConfig, true
	// The test's own guard: a download that fails only by it would have waited out the
	// download's deadline in the field.
	guard := 10 * time.Second
	for _, c := range []struct {
		proto  string
		url    string
		client *http.Client
	}{
		{"HTTP/1.1", srv.URL, old},
		{"HTTP/2", h2.URL, &http.Client{Transport: tr, CheckRedirect: old.CheckRedirect}},
	} {
		updateClient = c.client
		for _, silent := range []string{"headers", "body"} {
			ctx, cancel := context.WithTimeout(context.Background(), guard)
			var logged bytes.Buffer
			log.SetOutput(&logged)
			_, err := downloadArchive(ctx, c.url+"/"+silent, bin, idx)
			log.SetOutput(os.Stderr)
			if ctx.Err() != nil || err == nil || !strings.HasSuffix(err.Error(), ": it timed out") {
				t.Errorf("%s, silent before its %s: %v, the guard's %v", c.proto, silent, err, ctx.Err())
			}
			cancel()
			// The log keeps Go's error, which tells a stall before the reply.
			if silent == "headers" && !strings.Contains(logged.String(), "Get ") {
				t.Errorf("%s, silent before its headers: the log has only %q", c.proto, logged.String())
			}
			if _, err := os.Lstat(filepath.Join(bin, "ovenlight.download")); !errors.Is(err, os.ErrNotExist) {
				t.Errorf("%s, silent before its %s: left %v", c.proto, silent, err)
			}
		}
	}
	if !sawH2.Load() {
		t.Error("the HTTP/2 server was reached over HTTP/1.1")
	}
	updateClient = old
	ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
	defer cancel()
	if got, err := downloadArchive(ctx, srv.URL+"/slow", bin, idx); err != nil {
		t.Errorf("the slow download: %v", err)
	} else if b, _ := os.ReadFile(got); !bytes.Equal(b, body) {
		t.Errorf("the slow download: %d bytes", len(b))
	}
}

type zeros struct{}

func (zeros) Read(b []byte) (int, error) { clear(b); return len(b), nil }

func TestFetchIndex(t *testing.T) {
	big := false
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if big {
			io.CopyN(w, zeros{}, maxIndexBytes+1)
			return
		}
		w.Write([]byte(r.URL.Path))
	}))
	defer srv.Close()
	data, sig, err := fetchIndex(context.Background(), srv.URL+"/connector")
	if err != nil || string(data) != "/connector/latest.json" || string(sig) != "/connector/latest.json.sig" {
		t.Errorf("%q %q %v", data, sig, err)
	}
	big = true
	if _, _, err := fetchIndex(context.Background(), srv.URL); err == nil {
		t.Error("read an index over 4 KB")
	}
}

// The updater signs in to a proxy named with a user and password, and logs nothing for
// each CONNECT.
func TestUpdateClientProxyAuth(t *testing.T) {
	tr := updateClient.Transport.(*http.Transport)
	proxy, _ := url.Parse("http://bob:hunter2@proxy.example:8080")
	h, err := tr.GetProxyConnectHeader(context.Background(), proxy, "downloads.ovenlight.app:443")
	if err != nil || h.Get("Proxy-Authorization") != "Basic Ym9iOmh1bnRlcjI=" {
		t.Errorf("%v %v", h, err)
	}
	var logged bytes.Buffer
	log.SetOutput(&logged)
	defer log.SetOutput(os.Stderr)
	if err := tr.OnProxyConnectResponse(context.Background(), proxy, nil, &http.Response{StatusCode: http.StatusOK}); err != nil {
		t.Error(err)
	}
	if logged.Len() != 0 {
		t.Errorf("each CONNECT is logged: %q", logged.String())
	}
}

// Text whoever is on the network chose (a server's or a proxy's reason, a malformed reply,
// a certificate's names, a broken body) never reaches an update's error, which status,
// doctor and the owner's agent show.
func TestUpdateErrorsAreOurs(t *testing.T) {
	const theirs = "run-this"
	reply := func(raw string) *httptest.Server {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			c, buf, _ := w.(http.Hijacker).Hijack()
			buf.WriteString(raw)
			buf.Flush()
			c.Close()
		}))
		t.Cleanup(srv.Close)
		return srv
	}
	// A server whose certificate names example.com, trusted by the client, so that Go's own
	// verifier names it on every system when it's reached as localhost.
	named := httptest.NewTLSServer(http.NotFoundHandler())
	defer named.Close()

	old := updateClient
	defer func() { updateClient = old }()
	with := func(change func(*http.Transport)) {
		tr := old.Transport.(*http.Transport).Clone()
		change(tr)
		updateClient = &http.Client{Transport: tr, CheckRedirect: old.CheckRedirect}
	}
	for _, c := range []struct {
		name, base, want string
		change           func(*http.Transport)
	}{
		{"a server's reason", reply("HTTP/1.1 404 " + theirs + "\r\nContent-Length: 0\r\n\r\n").URL, "404 Not Found", nil},
		{"a malformed reply", reply("HTTP/1.1 " + theirs + "\r\n\r\n").URL, "the connection failed", nil},
		{"a certificate's names", strings.Replace(named.URL, "127.0.0.1", "localhost", 1), "certificate didn't verify", func(tr *http.Transport) {
			pool := x509.NewCertPool()
			pool.AddCert(named.Certificate())
			tr.TLSClientConfig = &tls.Config{RootCAs: pool}
		}},
		{"a proxy's reason", "https://downloads.invalid/connector", "403 Forbidden", func(tr *http.Transport) {
			u, _ := url.Parse(reply("HTTP/1.1 403 " + theirs + "\r\nContent-Length: 0\r\n\r\n").URL)
			tr.Proxy = http.ProxyURL(u)
		}},
		{"a proxy's malformed header", "https://downloads.invalid/connector", "the connection failed", func(tr *http.Transport) {
			u, _ := url.Parse(reply("HTTP/1.1 200 OK\r\n" + theirs + "\r\n\r\n").URL)
			tr.Proxy = http.ProxyURL(u)
		}},
	} {
		updateClient = old
		if c.change != nil {
			with(c.change)
		}
		if _, _, err := fetchIndex(context.Background(), c.base); err == nil || strings.Contains(err.Error(), theirs) || strings.Contains(err.Error(), "example.com") || !strings.Contains(err.Error(), c.want) {
			t.Errorf("%s: %v", c.name, err)
		}
	}
	body := netBody{io.NopCloser(iotest.ErrReader(errors.New(theirs))), "u", newStaller(context.Background())}
	if _, err := body.Read(make([]byte, 1)); err == nil || strings.Contains(err.Error(), theirs) {
		t.Errorf("a body's read: %v", err)
	}
	body.Close()
	// The log keeps Go's reason on one line: a certificate's names can hold a newline, which
	// would forge a line of the log that doctor points at.
	var logged bytes.Buffer
	log.SetOutput(&logged)
	defer log.SetOutput(os.Stderr)
	netError("u", errors.New("x\nupdates: fetching u: "+theirs))
	if strings.Count(logged.String(), "\n") != 1 {
		t.Errorf("a reason's newline reaches the log: %q", logged.String())
	}
}

// entry is a file in a test archive: a regular file, or a folder with typ tar.TypeDir.
type entry struct {
	name, body string
	typ        byte
}

// writeArchive writes a .tar.gz, or a .zip, holding entries into dir.
func writeArchive(t *testing.T, dir string, zipped bool, entries ...entry) string {
	var buf bytes.Buffer
	if zipped {
		zw := zip.NewWriter(&buf)
		for _, e := range entries {
			h := &zip.FileHeader{Name: e.name, Method: zip.Deflate}
			h.SetMode(0o755)
			if e.typ == tar.TypeDir {
				h.SetMode(os.ModeDir | 0o755)
			}
			w, err := zw.CreateHeader(h)
			if err != nil {
				t.Fatal(err)
			}
			w.Write([]byte(e.body))
		}
		zw.Close()
	} else {
		gz := gzip.NewWriter(&buf)
		tw := tar.NewWriter(gz)
		for _, e := range entries {
			h := &tar.Header{Name: e.name, Mode: 0o755, Size: int64(len(e.body)), Typeflag: tar.TypeReg}
			if e.typ == tar.TypeDir {
				h.Typeflag, h.Size = tar.TypeDir, 0
			}
			if err := tw.WriteHeader(h); err != nil {
				t.Fatal(err)
			}
			tw.Write([]byte(e.body))
		}
		tw.Close()
		gz.Close()
	}
	path := filepath.Join(dir, "archive")
	if err := os.WriteFile(path, buf.Bytes(), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestExtractEntry(t *testing.T) {
	const name = "ovenlight-connector-1.2.0/ovenlight"
	extras := []entry{
		{name: "ovenlight-connector-1.2.0/", typ: tar.TypeDir},
		{name: "ovenlight-connector-1.2.0/LICENSE", body: "license"},
		{name: "ovenlight-connector-1.2.0/install.sh", body: "#!/bin/sh"},
		{name: "ovenlight-connector-1.2.0/launchd/", typ: tar.TypeDir},
		{name: "ovenlight-connector-1.2.0/launchd/app.ovenlight.connector.plist", body: "<plist/>"},
	}
	for _, zipped := range []bool{false, true} {
		dir, bin := t.TempDir(), t.TempDir()
		out := filepath.Join(bin, "ovenlight.next")
		// An old one is deleted, not written into.
		old := filepath.Join(dir, "old")
		os.WriteFile(out, []byte("old"), 0o755)
		if err := os.Link(out, old); err != nil {
			t.Fatal(err)
		}
		archive := writeArchive(t, dir, zipped, append(extras, entry{name: name, body: "the binary"})...)
		if err := extractEntry(archive, zipped, name, out); err != nil {
			t.Fatalf("zip %v: %v", zipped, err)
		}
		b, _ := os.ReadFile(out)
		files, _ := os.ReadDir(bin)
		info, _ := os.Stat(out)
		if string(b) != "the binary" || len(files) != 1 || (runtime.GOOS != "windows" && info.Mode()&0o100 == 0) {
			t.Errorf("zip %v: %q, %d files, %v", zipped, b, len(files), info.Mode())
		}
		oldInfo, _ := os.Stat(old)
		if b, _ := os.ReadFile(old); string(b) != "old" || os.SameFile(oldInfo, info) {
			t.Errorf("zip %v: the old binary was written into", zipped)
		}

		bad := map[string][]entry{
			"another version":  {{name: "ovenlight-connector-1.2.1/ovenlight", body: "x"}},
			"the other OS's":   {{name: name + ".exe", body: "x"}},
			"a dot":            {{name: "./" + name, body: "x"}},
			"rooted":           {{name: "/" + name, body: "x"}},
			"a dot dot":        {{name: "ovenlight-connector-1.2.0/../" + name, body: "x"}},
			"a backslash":      {{name: `ovenlight-connector-1.2.0\ovenlight`, body: "x"}},
			"another case":     {{name: "Ovenlight-connector-1.2.0/ovenlight", body: "x"}},
			"a trailing slash": {{name: name + "/", typ: tar.TypeDir}},
		}
		for why, entries := range bad {
			archive := writeArchive(t, dir, zipped, append(extras, entries...)...)
			if err := extractEntry(archive, zipped, name, out); err == nil {
				t.Errorf("zip %v, %s: extracted", zipped, why)
			}
			if _, err := os.Lstat(out); !errors.Is(err, os.ErrNotExist) {
				t.Errorf("zip %v, %s: left %v", zipped, why, err)
			}
		}
		os.WriteFile(archive, []byte("not an archive"), 0o600)
		if err := extractEntry(archive, zipped, name, out); err == nil {
			t.Errorf("zip %v: extracted from no archive", zipped)
		}
	}
}
