package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"image/png"
	"io"
	"io/fs"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"testing"
	"testing/fstest"
	"time"
)

func TestWriteStarterFillsInTheApp(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "zoes-list")
	app := starterApp{Name: `Zoë's <List> "Q"`, Slug: "zoes-list", Port: 23456}
	if err := writeStarter(dir, app); err != nil {
		t.Fatal(err)
	}
	read := func(name string) string {
		data, err := os.ReadFile(filepath.Join(dir, name))
		if err != nil {
			t.Fatal(err)
		}
		return string(data)
	}

	filepath.WalkDir(dir, func(name string, d fs.DirEntry, err error) error {
		if err != nil {
			t.Fatal(err)
		}
		if data, _ := os.ReadFile(name); filepath.Ext(name) != ".png" && strings.Contains(string(data), "{{") {
			t.Errorf("%s keeps a placeholder", name)
		}
		return nil
	})
	if got := read(".gitignore"); !strings.Contains(got, "data/") {
		t.Errorf(".gitignore = %q", got)
	}
	if got := read("public/index.html"); !strings.Contains(got, "<title>Zoë&#39;s &lt;List&gt; &#34;Q&#34;</title>") {
		t.Errorf("index.html title not escaped:\n%s", got)
	}
	var manifest struct {
		Name  string `json:"name"`
		Icons []struct {
			Src string `json:"src"`
		} `json:"icons"`
	}
	if err := json.Unmarshal([]byte(read("public/manifest.webmanifest")), &manifest); err != nil || manifest.Name != app.Name {
		t.Errorf("manifest name = %q, %v", manifest.Name, err)
	}
	var pkg struct {
		Name    string            `json:"name"`
		Scripts map[string]string `json:"scripts"`
	}
	if err := json.Unmarshal([]byte(read("package.json")), &pkg); err != nil || pkg.Name != "zoes-list" || pkg.Scripts["start"] != "node server.js" {
		t.Errorf("package.json = %+v, %v", pkg, err)
	}
	if got := read("server.js"); !strings.Contains(got, "Number(process.env.PORT) || 23456;") {
		t.Errorf("server.js lacks the port")
	}
	// The name is quoted for this OS's shell, as quoteFor's own test checks.
	if got := read("README.md"); !strings.Contains(got, `ovenlight publish --slug zoes-list --port 23456 --name `+shellQuote(app.Name)+` --run "npm start"`) {
		t.Errorf("README lacks the publish command:\n%s", got)
	}

	// The manifest's icon and the apple-touch-icon exist, at their sizes.
	for name, size := range map[string]int{manifest.Icons[0].Src: 512, "apple-touch-icon.png": 180} {
		f, err := os.Open(filepath.Join(dir, "public", name))
		if err != nil {
			t.Fatal(err)
		}
		cfg, err := png.DecodeConfig(f)
		f.Close()
		if err != nil || cfg.Width != size || cfg.Height != size {
			t.Errorf("%s is %dx%d (%v), want %d", name, cfg.Width, cfg.Height, err, size)
		}
	}
}

func TestWriteStarterRefusesANonEmptyFolder(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "notes.txt"), []byte("mine"), 0o644); err != nil {
		t.Fatal(err)
	}
	err := writeStarter(dir, starterApp{Name: "List", Slug: "list", Port: 20001})
	if err == nil || !strings.Contains(err.Error(), "isn't empty") {
		t.Fatalf("err = %v", err)
	}
	if entries, _ := os.ReadDir(dir); len(entries) != 1 {
		t.Errorf("wrote into it: %d entries", len(entries))
	}
	// An empty folder is fine.
	if err := writeStarter(t.TempDir(), starterApp{Name: "List", Slug: "list", Port: 20001}); err != nil {
		t.Errorf("empty folder: %v", err)
	}
}

// An existing folder another account can write into, as one made in /tmp may be, isn't
// the owner's to fill: that account could change the app's code, which the connector runs
// as the owner. It is refused and left as it was.
func TestWriteStarterRefusesAFolderOthersCanWrite(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "list")
	if err := os.Mkdir(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	want := openToOthers(t, dir) + ", so they could change the app's code: choose another name, or another folder with --dir"
	err := writeStarter(dir, starterApp{Name: "List", Slug: "list", Port: 20001})
	if err == nil || err.Error() != want {
		t.Errorf("err = %v, want %s", err, want)
	}
	if entries, _ := os.ReadDir(dir); len(entries) != 0 {
		t.Errorf("wrote into it: %d entries", len(entries))
	}
}

// On macOS and Linux a parent others can write into without the sticky bit is refused
// before anything is made, since another account could rename the app's folder away and
// put its own in its place. A parent not made yet is judged by the nearest folder above
// it, and isn't made. Windows' side is cmd_new_windows_test.go.
func TestWriteStarterRefusesAParentOthersCanWriteUnix(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("Windows ignores modes")
	}
	parent := t.TempDir()
	if err := os.Chmod(parent, 0o777); err != nil {
		t.Fatal(err)
	}
	want := parent + " is a folder other users can write into (mode -rwxrwxrwx), so they could change the app's code: choose another folder with --dir"
	for _, dir := range []string{filepath.Join(parent, "list"), filepath.Join(parent, "apps", "list")} {
		if err := writeStarter(dir, starterApp{Name: "List", Slug: "list", Port: 20001}); err == nil || err.Error() != want {
			t.Errorf("%s: err = %v, want %s", dir, err, want)
		}
	}
	if entries, err := os.ReadDir(parent); err != nil || len(entries) != 0 {
		t.Errorf("made %d entries in the parent (%v)", len(entries), err)
	}
}

// A sticky parent passes, as /tmp does though root owns it: others can't rename what the
// owner makes there, including the folders new makes on the way to the app's.
func TestWriteStarterTakesAStickyParent(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("Windows ignores modes")
	}
	parent := t.TempDir()
	if err := os.Chmod(parent, 0o777|fs.ModeSticky); err != nil {
		t.Fatal(err)
	}
	for _, dir := range []string{filepath.Join(parent, "list"), filepath.Join(parent, "apps", "list")} {
		if err := writeStarter(dir, starterApp{Name: "List", Slug: "list", Port: 20001}); err != nil {
			t.Errorf("%s in a sticky parent: %v", dir, err)
		}
	}
	if info, err := os.Stat("/tmp"); err != nil || info.Mode()&fs.ModeSticky == 0 {
		return
	}
	dir, err := os.MkdirTemp("/tmp", "ol-new-")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(dir) })
	if err := writeStarter(dir, starterApp{Name: "List", Slug: "list", Port: 20001}); err != nil {
		t.Errorf("a folder in /tmp: %v", err)
	}
}

// A folder that appears where new was about to make one, as another account could make it
// in a sticky parent once new has checked that, is refused and gets nothing written: it
// would be theirs to change.
func TestWriteStarterRefusesAFolderMadeAfterTheCheck(t *testing.T) {
	parent := t.TempDir()
	if runtime.GOOS != "windows" {
		if err := os.Chmod(parent, 0o777|fs.ModeSticky); err != nil {
			t.Fatal(err)
		}
	}
	apps := filepath.Join(parent, "apps")
	defer func(f func()) { afterParentCheck = f }(afterParentCheck)
	afterParentCheck = func() {
		if err := os.Mkdir(apps, 0o777); err != nil {
			t.Error(err)
		}
		os.Chmod(apps, 0o777)
	}
	want := apps + " appeared before new could make it, so another account could change the app's code: choose another folder with --dir"
	if err := writeStarter(filepath.Join(apps, "list"), starterApp{Name: "List", Slug: "list", Port: 20001}); err == nil || err.Error() != want {
		t.Errorf("err = %v, want %s", err, want)
	}
	if entries, err := os.ReadDir(apps); err != nil || len(entries) != 0 {
		t.Errorf("made %d entries in the folder (%v)", len(entries), err)
	}
}

// plantLink makes name a link to target: on Windows a junction, which any account can make,
// and elsewhere a symbolic link.
func plantLink(target, name string) error {
	if runtime.GOOS == "windows" {
		if out, err := exec.Command("cmd", "/c", "mklink", "/J", name, target).CombinedOutput(); err != nil {
			return fmt.Errorf("mklink /J: %v: %s", err, out)
		}
		return nil
	}
	return os.Symlink(target, name)
}

// A link, which another account may have planted and can repoint later, is refused even
// when it leads to an empty folder of the owner's.
func TestWriteStarterRefusesALink(t *testing.T) {
	target := t.TempDir()
	dir := filepath.Join(t.TempDir(), "list")
	if err := plantLink(target, dir); err != nil {
		t.Fatal(err)
	}
	err := writeStarter(dir, starterApp{Name: "List", Slug: "list", Port: 20001})
	want := dir + " already exists as a link or a file, not a folder: choose another name, or another folder with --dir"
	if err == nil || err.Error() != want {
		t.Errorf("err = %v, want %s", err, want)
	}
	if entries, _ := os.ReadDir(target); len(entries) != 0 {
		t.Errorf("wrote through the link: %d entries", len(entries))
	}
	if _, err := os.Lstat(dir); err != nil {
		t.Errorf("removed the link: %v", err)
	}
}

// A folder of the owner's that can't be opened is refused with why, not as one other
// accounts could change.
func TestWriteStarterSaysWhyAFolderWontOpen(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "list")
	if err := os.Mkdir(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	ownerCantRead(t, dir)
	err := writeStarter(dir, starterApp{Name: "List", Slug: "list", Port: 20001})
	if !errors.Is(err, fs.ErrPermission) || strings.Contains(err.Error(), "could change") {
		t.Errorf("err = %v, want permission denied as it is", err)
	}
}

// A name that something already holds, which reading it as a folder can take for a
// missing one, as a link to nothing, is refused and left as it is.
func TestNewLeavesALinkToNothing(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "list")
	if err := plantLink(filepath.Join(t.TempDir(), "missing"), dir); err != nil {
		t.Fatal(err)
	}
	if err := writeStarter(dir, starterApp{Name: "List", Slug: "list", Port: 20001}); err == nil {
		t.Error("wrote through the link")
	}
	if _, err := os.Lstat(dir); err != nil {
		t.Errorf("removed the link: %v", err)
	}
}

func TestWriteStarterCleansUpOnError(t *testing.T) {
	app := starterApp{Name: "List", Slug: "list", Port: 20001}
	for _, existed := range []bool{false, true} {
		dir := filepath.Join(t.TempDir(), "list")
		if existed {
			if err := os.Mkdir(dir, 0o755); err != nil {
				t.Fatal(err)
			}
		}
		// A starter with no public folder fails at the icons, after its README landed.
		starterTree = fstest.MapFS{"starter/README.md": {Data: []byte("# {{name}}")}}
		err := writeStarter(dir, app)
		starterTree = starterFiles
		if err == nil {
			t.Fatalf("existed %v: no error", existed)
		}
		// The cleanup removes the folder it made, and keeps one that was there, empty, and
		// what holds either.
		entries, err := os.ReadDir(dir)
		if existed && (err != nil || len(entries) > 0) || !existed && !errors.Is(err, fs.ErrNotExist) {
			t.Errorf("existed %v: after the cleanup the folder holds %d, %v", existed, len(entries), err)
		}
		if _, err := os.Stat(filepath.Dir(dir)); err != nil {
			t.Errorf("existed %v: the folder that holds it: %v", existed, err)
		}
		if err := writeStarter(dir, app); err != nil {
			t.Errorf("existed %v: the retry: %v", existed, err)
		}
	}
}

// runStarter writes a starter app and runs it with node, with env added, until the test
// ends, and returns its port. Without node the test is skipped.
func runStarter(t *testing.T, env ...string) int {
	t.Helper()
	node, err := exec.LookPath("node")
	if err != nil {
		t.Skip("no node")
	}
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := l.Addr().(*net.TCPAddr).Port
	l.Close()
	dir := filepath.Join(t.TempDir(), "list")
	if err := writeStarter(dir, starterApp{Name: "List", Slug: "list", Port: port}); err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command(node, "server.js")
	cmd.Dir, cmd.Env = dir, append(os.Environ(), env...)
	out, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { cmd.Process.Kill(); cmd.Wait() })
	ready := make(chan bool, 1)
	go func() {
		line, _ := bufio.NewReader(out).ReadString('\n')
		ready <- strings.HasPrefix(line, "Listening on ")
		io.Copy(io.Discard, out)
	}()
	select {
	case ok := <-ready:
		if !ok {
			t.Fatal("the starter didn't start")
		}
	// A minute, since node's first start on a fresh Windows runner can take more than ten seconds.
	case <-time.After(time.Minute):
		t.Fatal("the starter didn't start in a minute")
	}
	return port
}

// The starter listens on 127.0.0.1 only, whatever HOST the shell it starts in exports:
// anyone reaching it another way could send the identity headers it trusts.
func TestStarterListensOnlyOnLoopback(t *testing.T) {
	port := runStarter(t, "HOST=0.0.0.0", "PORT=")
	found, err := listeners(port)
	if err != nil {
		t.Fatal(err)
	}
	if len(found) == 0 {
		t.Fatal("nothing listens")
	}
	for _, l := range found {
		if l.host() != "127.0.0.1" {
			t.Errorf("the starter listens on %s", l.addr)
		}
	}
}

// The starter believes identity headers only under the name the connector sends, which
// carries no port.
func TestStarterTakesTheConnectorsHostOnly(t *testing.T) {
	port := runStarter(t)
	for host, want := range map[string]int{
		"list.example.ts.net":      http.StatusOK,
		"list.example.ts.net:4317": http.StatusForbidden,
		"list.example.com":         http.StatusForbidden,
	} {
		req, err := http.NewRequest("GET", fmt.Sprintf("http://127.0.0.1:%d/api/items", port), nil)
		if err != nil {
			t.Fatal(err)
		}
		req.Host = host
		req.Header.Set("Ovenlight-User-Id", "guest:sam")
		req.Header.Set("Ovenlight-Role", "guest")
		res, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		res.Body.Close()
		if res.StatusCode != want {
			t.Errorf("Host %s: %d, want %d", host, res.StatusCode, want)
		}
	}
}

// A character the request body splits between two chunks reaches the starter's list whole.
func TestStarterKeepsACharacterSplitBetweenChunks(t *testing.T) {
	port := runStarter(t)
	conn, err := net.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", port))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	body := `{"text": "🍞 bread"}`
	cut := strings.Index(body, "🍞") + 2
	fmt.Fprintf(conn, "POST /api/items HTTP/1.1\r\nHost: 127.0.0.1:%d\r\nContent-Type: application/json\r\nContent-Length: %d\r\n\r\n%s", port, len(body), body[:cut])
	time.Sleep(200 * time.Millisecond) // so the rest comes as a chunk of its own
	io.WriteString(conn, body[cut:])
	res, err := http.ReadResponse(bufio.NewReader(conn), nil)
	if err != nil {
		t.Fatal(err)
	}
	b, _ := io.ReadAll(res.Body)
	if res.StatusCode != http.StatusOK || !strings.Contains(string(b), `"🍞 bread"`) {
		t.Errorf("%d %s", res.StatusCode, b)
	}
}

// The starter reads a body it refuses to the end before answering, so a client that
// sends all of it, as the connector's proxy does, then reads gets the answer, not a reset:
// one too long for the API, and one it refuses before reading. The body is bigger than
// the sockets' buffers, so an unread one stops the sending.
func TestStarterReadsARefusedBodyBeforeAnswering(t *testing.T) {
	port := runStarter(t)
	body := `{"text": "` + strings.Repeat("a", 4<<20) + `"}`
	for contentType, want := range map[string]int{"application/json": http.StatusRequestEntityTooLarge, "text/plain": http.StatusUnsupportedMediaType} {
		conn, err := net.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", port))
		if err != nil {
			t.Fatal(err)
		}
		fmt.Fprintf(conn, "POST /api/items HTTP/1.1\r\nHost: 127.0.0.1:%d\r\nContent-Type: %s\r\nContent-Length: %d\r\nConnection: close\r\n\r\n", port, contentType, len(body))
		// What a proxy does: send the whole body, then read the answer.
		conn.SetDeadline(time.Now().Add(30 * time.Second))
		_, werr := io.WriteString(conn, body)
		res, err := http.ReadResponse(bufio.NewReader(conn), nil)
		if werr != nil {
			t.Errorf("%s: sending the body: %v", contentType, werr)
		}
		if err != nil {
			t.Errorf("%s: %v", contentType, err)
		} else if res.StatusCode != want {
			t.Errorf("%s: %d, want %d", contentType, res.StatusCode, want)
		}
		conn.Close()
	}
}

// The starter takes shares from other apps on the phone: its manifest declares a
// share_target a phone can use, and the page a share lands on, which holds the shared
// words in its address, is never cached, while its other screens stay keepable.
func TestStarterTakesShares(t *testing.T) {
	port := runStarter(t)
	base := fmt.Sprintf("http://127.0.0.1:%d", port)
	get := func(path string) (*http.Response, []byte) {
		t.Helper()
		res, err := http.Get(base + path)
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		b, _ := io.ReadAll(res.Body)
		return res, b
	}
	res, b := get("/manifest.webmanifest")
	var m webManifest
	if err := json.Unmarshal(b, &m); err != nil {
		t.Fatalf("%d %v\n%s", res.StatusCode, err, b)
	}
	manifestURL, _ := url.Parse(base + "/manifest.webmanifest")
	target, why := m.shareTarget(manifestURL)
	if target == nil || target.Action != "/share" || target.Method != http.MethodGet || target.Params != (ShareParams{Text: "text", URL: "url"}) {
		t.Errorf("share target %+v, %q", target, why)
	}
	for path, cache := range map[string]string{"/share?text=bread&url=https%3A%2F%2Fexample.com%2F": "no-store", "/": "no-cache", "/people": "no-cache"} {
		res, b := get(path)
		if res.StatusCode != http.StatusOK || res.Header.Get("Cache-Control") != cache || !strings.Contains(string(b), `src="/app.js"`) {
			t.Errorf("%s: %d, Cache-Control %q\n%s", path, res.StatusCode, res.Header.Get("Cache-Control"), b)
		}
	}
}

func TestStarterPortSkipsTakenPorts(t *testing.T) {
	port := starterPort("family-list", nil)
	if port < 20000 || port > 29999 {
		t.Fatalf("port %d is out of range", port)
	}
	if again := starterPort("family-list", map[int]bool{port: true}); again == port {
		t.Errorf("chose taken port %d", port)
	}
}

func TestShellQuote(t *testing.T) {
	for in, want := range map[string]string{
		"Family List": `"Family List"`,
		`Say "hi"`:    `'Say "hi"'`,
		"It's $5!":    `'It'\''s $5!'`,
	} {
		if got := quoteFor("linux", in); got != want {
			t.Errorf("quoteFor(linux, %q) = %s, want %s", in, got, want)
		}
	}
	// Double quotes work in PowerShell and in Git Bash, where an apostrophe stays and a
	// backslash before another character is literal, until the value holds what they read:
	// a quote, $, a backtick, !, or a backslash before another or at the end. Then the
	// single-quoted form is PowerShell's, which reads those literally and a doubled quote
	// as one.
	for in, want := range map[string]string{
		"Family List":      `"Family List"`,
		"It's!":            `'It''s!'`,
		`\\srv\share`:      `'\\srv\share'`,
		`C:\`:              `'C:\'`,
		`C:\a\b c`:         `"C:\a\b c"`,
		`C:\Users\O'Brien`: `"C:\Users\O'Brien"`,
		"Sam\u2019s":       "\"Sam\u2019s\"",
		`Say "hi"`:         `'Say "hi"'`,
		"It's $5!":         `'It''s $5!'`,
		"a`b":              "'a`b'",
		"\u201chi\u201d":   "'\u201chi\u201d'",
		"$5 Sam\u2019s":    "'$5 Sam\u2019\u2019s'",
	} {
		if got := quoteFor("windows", in); got != want {
			t.Errorf("quoteFor(windows, %q) = %s, want %s", in, got, want)
		}
	}
}

// A shell that leaves ~ as typed, such as Windows PowerShell 5.1, still gets the home folder.
func TestExpandHome(t *testing.T) {
	home, err := os.UserHomeDir()
	if err != nil {
		t.Skip(err)
	}
	for in, want := range map[string]string{"~": home, "~/src": filepath.Join(home, "src"), "src": "src", "~src": "~src"} {
		if got := expandHome(in); got != want {
			t.Errorf("expandHome(%q) = %q, want %q", in, got, want)
		}
	}
}

// A name after --dir's value is taken when it is clearly whole: quoted, with a space, or
// after a folder that exists.
func TestNewTakesTheNameAfterAFolder(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	fakeNode(t, "v22.13.0") // the oldest it takes
	dir := t.TempDir()
	paths := []string{"--config", filepath.Join(dir, "config.json"), "--state", filepath.Join(dir, "state")}
	src := filepath.Join(dir, "src")
	os.Mkdir(src, 0o700)
	for name, slug := range map[string]string{"Family Notes": "family-notes", "Todo": "todo"} {
		stdout := os.Stdout
		f, _ := os.Create(filepath.Join(dir, "out"))
		os.Stdout = f
		err := cmdNew(slices.Concat([]string{"--dir", src, name}, paths))
		os.Stdout = stdout
		f.Close()
		if err != nil {
			t.Errorf("new --dir %s %q: %v", src, name, err)
		}
		if _, err := os.Stat(filepath.Join(src, slug, "package.json")); err != nil {
			t.Errorf("%q: %v", name, err)
		}
		// The commands it prints are for the same config and state, and this binary.
		flags := " --config " + shellQuote(paths[1]) + " --state " + shellQuote(paths[3]) + " "
		if out, _ := os.ReadFile(f.Name()); !strings.Contains(string(out), ovenlightCommand()+" publish"+flags+"--port ") || !strings.Contains(string(out), ovenlightCommand()+" check"+flags+slug+"\n") {
			t.Errorf("%q printed:\n%s", name, out)
		}
	}
}

// A name with no letters a to z takes its hostname from --slug, checked as publish checks
// one, and keeps its own words. The publish line new prints names the slug only when
// publish wouldn't derive it from the name.
func TestNewNonLatinName(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	fakeNode(t, "v22.13.0")
	dir := t.TempDir()
	flags := []string{"--config", filepath.Join(dir, "config.json"), "--state", filepath.Join(dir, "state"), "--dir", dir}
	for name, slug := range map[string]string{"记账本": "ledger", "Family Notes": "family-notes"} {
		out, _, err := captureOutput(t, func() error { return cmdNew(append([]string{name, "--slug", slug}, flags...)) })
		if err != nil {
			t.Fatalf("new %q --slug %s: %v", name, slug, err)
		}
		if _, err := os.Stat(filepath.Join(dir, slug, "package.json")); err != nil {
			t.Errorf("%q: %v", name, err)
		}
		named := slug != Slugify(name)
		if !strings.Contains(out, "Created "+name+" in ") || !strings.Contains(out, " --name "+shellQuote(name)+" --run ") ||
			strings.Contains(out, " --slug "+slug+" --port ") != named || strings.Contains(out, "--slug") != named {
			t.Errorf("%q printed:\n%s", name, out)
		}
	}
	err := cmdNew(append([]string{"记账本"}, flags...))
	if err == nil || err.Error() != `"记账本" has no letters a to z or digits to make its hostname from: pass --slug <hostname>, such as --slug ledger` {
		t.Errorf("no --slug: %v", err)
	}
	err = cmdNew(append([]string{"Notes", "--slug", "Bad_Slug"}, flags...))
	if err == nil || err.Error() != `slug "Bad_Slug" must be lowercase letters, digits and dashes (a DNS label, at most 63 characters)` {
		t.Errorf("--slug Bad_Slug: %v", err)
	}
	if _, err := os.Stat(filepath.Join(dir, "Bad_Slug")); err == nil {
		t.Error("new wrote the app at a bad slug")
	}
}

// fakeNode puts a node on PATH, alone, that prints version for --version.
func fakeNode(t *testing.T, version string) {
	t.Helper()
	dir := t.TempDir()
	name, script := "node", "#!/bin/sh\necho "+version+"\n"
	if runtime.GOOS == "windows" {
		name, script = "node.bat", "@echo "+version+"\r\n"
	}
	if err := os.WriteFile(filepath.Join(dir, name), []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir)
}

// The starter needs Node 22.13, so new refuses an older one and writes nothing.
func TestNewRefusesAnOldNode(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	for version, want := range map[string]string{"v22.12.0": "22.12.0", "v20.19.5": "20.19.5", "v8.17.0": "8.17.0",
		"v22.13.0": "", "v23.0.0": "", "v100.1.0": "", "not a version": ""} {
		fakeNode(t, version)
		if got := oldNode(); got != want {
			t.Errorf("node %s: oldNode() = %q, want %q", version, got, want)
		}
	}
	t.Setenv("PATH", t.TempDir()) // without one, new writes the app and says it needs Node
	if got := oldNode(); got != "" {
		t.Errorf("no node: oldNode() = %q", got)
	}

	dir := t.TempDir()
	fakeNode(t, "v22.12.0")
	err := cmdNew([]string{"Todo", "--config", filepath.Join(dir, "config.json"), "--state", filepath.Join(dir, "state"), "--dir", dir})
	if err == nil || err.Error() != "Node 22.12.0 is too old: the starter needs Node 22.13 or later, from https://nodejs.org (a distribution's own package may be older)" {
		t.Errorf("new with Node 22.12.0: %v", err)
	}
	if _, err := os.Stat(filepath.Join(dir, "todo")); err == nil {
		t.Error("new with Node 22.12.0 wrote the app")
	}
}

// A name whose hostname is published already is refused, so the publish line new prints
// can't move that app to the starter.
func TestNewRefusesAPublishedName(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	t.Setenv("PATH", t.TempDir())
	dir := t.TempDir()
	cfg := &Config{Apps: []App{{Name: "Recipes", Slug: "recipes", Port: 4317}}}
	if err := cfg.Save(filepath.Join(dir, "config.json")); err != nil {
		t.Fatal(err)
	}
	err := cmdNew([]string{"Recipes!", "--config", filepath.Join(dir, "config.json"), "--state", filepath.Join(dir, "state"), "--dir", dir})
	if err == nil || err.Error() != "Recipes is already published as recipes: choose another name" {
		t.Errorf("new: %v", err)
	}
	if _, err := os.Stat(filepath.Join(dir, "recipes")); err == nil {
		t.Error("new wrote the app")
	}
}
