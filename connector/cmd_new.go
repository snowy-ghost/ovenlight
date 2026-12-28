package main

import (
	"bytes"
	"cmp"
	"embed"
	"encoding/json"
	"errors"
	"fmt"
	"hash/fnv"
	"html"
	"image"
	"image/color"
	"image/png"
	"io"
	"io/fs"
	"math"
	"net"
	"os"
	"os/exec"
	"path"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
)

// starterFiles is the app `ovenlight new` writes, with placeholders such as {{name}} that
// writeStarter fills in.
//
//go:embed all:starter
var starterFiles embed.FS

// starterTree is what writeStarter writes: starterFiles, but a test's own tree too.
var starterTree fs.FS = starterFiles

// starterApp is what a new starter app is made from.
type starterApp struct {
	Name string
	Slug string
	Port int
}

// starterAccents are the accent colors a starter app can get, for light and dark, picked
// by its slug so that two starters don't look alike. Each passes WCAG AA for white text on
// the light one and black text on the dark one.
var starterAccents = [][2]string{
	{"#0b7a75", "#5fd1c6"}, // teal
	{"#1f63c6", "#7ab4ff"}, // blue
	{"#4f46c8", "#a9a4ff"}, // indigo
	{"#8034a8", "#d29cf5"}, // purple
	{"#b8306a", "#ff8fbd"}, // pink
	{"#b5471a", "#ff9f6e"}, // orange
	{"#2e7d32", "#7fd88a"}, // green
	{"#3f5b75", "#9fc1df"}, // slate
}

func cmdNew(args []string) error {
	flags, p := newFlags("new")
	parent := flags.String("dir", ".", "folder to create the app's folder in")
	port := flags.Int("port", 0, "port the app listens on (default: a free one from 20000 to 29999, chosen by the name)")
	slug := flags.String("slug", "", "tailnet hostname (default: derived from the name)") // publish's own words
	pos, at := parseInterspersed(flags, args)
	if len(pos) == 0 {
		return usageError(`usage: ovenlight new "<App Name>" [--dir <parent>] [--port <n>] [--slug <slug>]`)
	}
	// The name's words may go unquoted, but a word after a flag's value, as in
	// --dir My Projects, may belong to that value. It is the name when it is the only one
	// and is clearly whole: it holds a space, so it was quoted, or the value is a folder
	// that exists.
	if i := at[0]; afterValue(flags, args, i) && !(len(pos) == 1 && (strings.Contains(pos[0], " ") || isDir(expandHome(args[i-1])))) {
		// Values as typed, in plain quotes: %q would double a Windows path's backslashes.
		return fmt.Errorf(`unexpected argument %q after %s "%s": give the name first: ovenlight new "<App Name>" --dir <parent>, and put a value with spaces in quotes, such as %s "%s"`,
			pos[0], args[i-2], args[i-1], args[i-2], args[i-1]+" "+pos[0])
	}
	for i := 1; i < len(at); i++ {
		if at[i] != at[i-1]+1 {
			return strayArgument(flags, args, at[i], 1, pos)
		}
	}
	app := starterApp{Name: strings.TrimSpace(strings.Join(pos, " "))}
	app.Slug = cmp.Or(*slug, Slugify(app.Name)) // Validate below checks it as publish does
	if app.Slug == "" {
		return fmt.Errorf("%q has no letters a to z or digits to make its hostname from: pass --slug <hostname>, such as --slug ledger", app.Name)
	}
	cfg, cfgErr := LoadConfig(p.config)
	if cfgErr == nil {
		if a, found := cfg.Find(app.Slug); found { // its publish line would move that app to the starter
			return fmt.Errorf("%s is already published as %s: choose another name", a.Name, a.Slug)
		}
	}
	if v := oldNode(); v != "" {
		return fmt.Errorf("Node %s is too old: the starter needs Node 22.13 or later, from https://nodejs.org (a distribution's own package may be older)", v)
	}
	taken := map[int]bool{}
	if cfgErr == nil {
		for _, a := range cfg.Apps {
			taken[a.Port] = true
		}
	}
	chosen := ""
	switch {
	case *port != 0:
		app.Port = *port
		if taken[app.Port] || !portFree(app.Port) {
			fmt.Printf("Note: port %d is in use already, by a published app or something on this computer.\n", app.Port)
		}
	default:
		app.Port = starterPort(app.Slug, taken)
		chosen = " (chosen by its name; --port picks another)"
	}
	if err := cmp.Or((App{Name: app.Name, Slug: app.Slug, Port: app.Port}).Validate(), validName(app.Name, "")); err != nil {
		return err
	}
	dir, err := filepath.Abs(filepath.Join(expandHome(*parent), app.Slug))
	if err != nil {
		return err
	}
	if err := writeStarter(dir, app); err != nil {
		return err
	}

	fmt.Printf("Created %s in %s, on port %d%s.\n\n", app.Name, dir, app.Port, chosen)
	npm := "npm"
	if runtime.GOOS == "windows" {
		npm = "npm.cmd" // Windows PowerShell's npm is npm.ps1, which its default policy refuses to run
	}
	fmt.Printf("Try it on this computer (a person in a terminal; a coding agent publishes it below instead):\n  cd %s\n  %s start\nthen open http://127.0.0.1:%d/ (Ctrl-C stops it).\n\n", shellQuote(dir), npm, app.Port)
	fmt.Printf("Put it on your phone. If you started it above, stop it first (Ctrl-C), since the connector runs its own copy on the same port and keeps it running:\n  %s --dir %s\n  %s check%s %s\n\n",
		publishCommand(ovenlightCommand(), app, pathFlags(p)), shellQuote(dir), ovenlightCommand(), pathFlags(p), app.Slug)
	starter := App{Name: app.Name, Slug: app.Slug, Run: "npm start", Dir: dir}
	for _, c := range []*Check{protectedFolderCheck(starter), temporaryFolderCheck(starter)} {
		if c != nil {
			printChecks([]Check{*c}, false)
			fmt.Println()
		}
	}
	if _, err := exec.LookPath("node"); err != nil {
		fmt.Println("Node isn't on your PATH: the app needs Node 22.13 or later, from https://nodejs.org or your package manager.")
	}
	fmt.Println("The guide to building apps for Ovenlight: ovenlight guide")
	return nil
}

// oldNode is the version of the Node on PATH, such as 22.12.0, when it is older than the
// 22.13 the starter needs (its package.json's engines), and "" when it is new enough,
// isn't found or doesn't say.
func oldNode() string {
	out, err := exec.Command("node", "--version").Output()
	if err != nil {
		return ""
	}
	v := strings.TrimPrefix(strings.TrimSpace(string(out)), "v")
	var major, minor int
	if n, _ := fmt.Sscanf(v, "%d.%d", &major, &minor); n == 2 && (major < 22 || major == 22 && minor < 13) {
		return v
	}
	return ""
}

func isDir(path string) bool {
	info, err := os.Stat(path)
	return err == nil && info.IsDir()
}

// publishCommand is the command that publishes a starter app and has the connector run
// it, with ovenlight as the binary, such as ovenlightCommand. flags are publish's first,
// such as pathFlags. It names the slug when publish wouldn't derive it from the name. The
// double quotes around npm start work in Windows' cmd too.
func publishCommand(ovenlight string, app starterApp, flags string) string {
	if app.Slug != Slugify(app.Name) {
		flags += " --slug " + app.Slug
	}
	return fmt.Sprintf(`%s publish%s --port %d --name %s --run "npm start"`, ovenlight, flags, app.Port, shellQuote(app.Name))
}

// shellQuote quotes s for the shell a fix names: PowerShell on Windows, a POSIX shell
// elsewhere.
func shellQuote(s string) string { return quoteFor(runtime.GOOS, s) }

// quoteFor is shellQuote for goos. A POSIX shell gets double quotes, unless s holds a
// character they don't protect. On Windows the command may be pasted into PowerShell or
// Git Bash, so s gets double quotes, which both read alike and keep an apostrophe, unless
// it holds what either reads inside them: a quote (straight or curly), $, a backtick or !
// (Git Bash's history), or a backslash that comes before another or ends s (Git Bash reads
// it as an escape, as in a UNC path or a drive root). Then it gets PowerShell's single
// quotes, doubling the quote and each curly one.
// Residual: a value with an apostrophe and anything that forces single quotes ($, a
// backtick, a straight or curly double quote, !, or a doubled or trailing backslash) has
// no form that reads alike in PowerShell and Git Bash: Git Bash reads the single-quoted
// one without its straight apostrophe, and with a curly one doubled.
// Windows PowerShell 5.1 mangles a double quote in a value passed to a program,
// whatever the quoting, so a name with one is not fully pasteable there.
func quoteFor(goos, s string) string {
	if goos == "windows" {
		if !strings.ContainsAny(s, "\"$`!\u201c\u201d\u201e") && !escapedBackslash(s) {
			return `"` + s + `"`
		}
		return "'" + powerShellQuotes.Replace(s) + "'"
	}
	if strings.ContainsAny(s, "\"\\$`!") {
		return "'" + strings.ReplaceAll(s, "'", `'\''`) + "'"
	}
	return `"` + s + `"`
}

// escapedBackslash is whether s has a backslash before another one or at its end, which
// Git Bash reads as an escape inside double quotes.
func escapedBackslash(s string) bool {
	for i := range len(s) {
		if s[i] == '\\' && (i == len(s)-1 || s[i+1] == '\\') {
			return true
		}
	}
	return false
}

var powerShellQuotes = strings.NewReplacer("'", "''", "\u2018", "\u2018\u2018", "\u2019", "\u2019\u2019", "\u201a", "\u201a\u201a", "\u201b", "\u201b\u201b")

// starterPort picks the port for a new app: one from 20000 to 29999, starting from where
// the slug hashes to, so a name always gets the same one, and moving past any port a
// published app has or something on this computer answers on. The range is clear of the
// usual development ports (3000, 5173, 8000, 8080) and below the ports systems hand out
// for outgoing connections (32768 and up on Linux, 49152 and up on macOS and Windows).
func starterPort(slug string, taken map[int]bool) int {
	const first, count = 20000, 10000
	h := fnv.New32a()
	h.Write([]byte(slug))
	start := int(h.Sum32() % count)
	for i := range count {
		port := first + (start+i)%count
		if !taken[port] && portFree(port) {
			return port
		}
	}
	return first + start
}

// portFree reports whether nothing answers on 127.0.0.1:port, where the connector would
// reach the app.
func portFree(port int) bool {
	conn, err := net.DialTimeout("tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)), 500*time.Millisecond)
	if err != nil {
		return true
	}
	conn.Close()
	return false
}

// starterFolderPrivate refuses a folder for the starter that another account owns or can
// write into.
func starterFolderPrivate(dir string) error {
	if err := jsonfile.CheckFolderOf(dir, os.Geteuid()); err != nil {
		return starterFolderRefused(err, dir)
	}
	return nil
}

// starterFolderRefused is the refusal of the starter's folder dir for err, a folder
// check's refusal (see jsonfile.ErrNotPrivate). Any other error, such as a folder that
// can't be opened, comes back as it is.
func starterFolderRefused(err error, dir string) error {
	if !errors.Is(err, jsonfile.ErrNotPrivate) {
		return err
	}
	return refused(err, ", so they could change the app's code: choose another name, or another folder with --dir", dir, "-N")
}

// makeStarterParent makes the starter's parent folder and any missing above it, after
// refusing the nearest one that exists where another account could swap what's made in it
// for its own (see CheckParentOf). On Windows that is a folder another account owns or can
// write into, now or in what it will hold, since a folder made in it takes its access list.
// Each folder it makes must be new: one another account made first, as it could in /tmp,
// would be theirs to change.
func makeStarterParent(parent string) error {
	var missing []string
	for {
		_, err := os.Stat(parent)
		if err == nil {
			break
		}
		up := filepath.Dir(parent)
		if !errors.Is(err, fs.ErrNotExist) || up == parent {
			return err
		}
		missing, parent = append(missing, parent), up
	}
	if err := jsonfile.CheckParentOf(parent, os.Geteuid()); errors.Is(err, jsonfile.ErrNotPrivate) {
		return refused(err, ", so they could change the app's code: choose another folder with --dir", parent, "")
	} else if err != nil {
		return err
	}
	afterParentCheck()
	for i := len(missing) - 1; i >= 0; i-- {
		if err := os.Mkdir(missing[i], 0o755); errors.Is(err, fs.ErrExist) {
			return fmt.Errorf("%s appeared before new could make it, so another account could change the app's code: choose another folder with --dir", missing[i])
		} else if err != nil {
			return err
		}
	}
	return nil
}

// afterParentCheck runs between makeStarterParent's check and its first make, for a test to
// make a folder there as another account could.
var afterParentCheck = func() {}

// writeStarter writes the starter app into dir, which must be missing, or empty and the
// owner's alone: another account that can write into it could change the app's code, which
// the connector runs as the owner. When it fails, it removes what it wrote, so the same
// command can run again. It makes dir before it looks at what's there, so what it removes
// is only ever what it made: a name something else holds, or takes meanwhile, is that
// thing's. It checks the parent before it makes anything.
func writeStarter(dir string, app starterApp) (err error) {
	if err := makeStarterParent(filepath.Dir(dir)); err != nil {
		return err
	}
	made := true
	if err := os.Mkdir(dir, 0o755); errors.Is(err, fs.ErrExist) {
		made = false
		// Not a link, which could lead to the owner's folder now and another's later, and
		// every check of the one folder opened.
		f, err := jsonfile.OpenFolderOf(dir, os.Geteuid())
		if errors.Is(err, jsonfile.ErrNotFolder) {
			return fmt.Errorf("%s already exists as a link or a file, not a folder: choose another name, or another folder with --dir", dir)
		} else if err != nil {
			return starterFolderRefused(err, dir)
		}
		names, err := f.Readdirnames(1)
		f.Close()
		switch {
		case len(names) > 0:
			return fmt.Errorf("%s already exists and isn't empty: choose another name, or another folder with --dir", dir)
		case err != io.EOF:
			return err
		}
	} else if err != nil {
		return err
	}
	defer func() {
		if err == nil {
			return
		}
		if made {
			os.RemoveAll(dir)
			return
		}
		written, _ := os.ReadDir(dir)
		for _, e := range written {
			os.RemoveAll(filepath.Join(dir, e.Name()))
		}
	}()
	// On macOS and Linux a folder made here is checked as an existing one is. On Windows
	// the parent's check covers it.
	if made && runtime.GOOS != "windows" {
		if err = starterFolderPrivate(dir); err != nil {
			return err
		}
	}
	h := fnv.New32a()
	h.Write([]byte(app.Slug))
	accent := starterAccents[h.Sum32()%uint32(len(starterAccents))]
	jsonName, _ := json.Marshal(app.Name)
	values := []string{"{{slug}}", app.Slug, "{{port}}", strconv.Itoa(app.Port),
		"{{accent}}", accent[0], "{{accentDark}}", accent[1], "{{publish}}", publishCommand("ovenlight", app, "")}
	// The name goes into each kind of file escaped for it.
	names := map[string]string{".html": html.EscapeString(app.Name), ".md": app.Name,
		".json": string(jsonName[1 : len(jsonName)-1]), ".webmanifest": string(jsonName[1 : len(jsonName)-1])}

	err = fs.WalkDir(starterTree, "starter", func(name string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		target := filepath.Join(dir, filepath.FromSlash(strings.TrimPrefix(name, "starter")))
		if d.IsDir() {
			return os.MkdirAll(target, 0o755)
		}
		data, err := fs.ReadFile(starterTree, name)
		if err != nil {
			return err
		}
		pairs := values
		if n, ok := names[path.Ext(name)]; ok {
			pairs = append([]string{"{{name}}", n}, values...)
		}
		return os.WriteFile(target, []byte(strings.NewReplacer(pairs...).Replace(string(data))), 0o644)
	})
	if err != nil {
		return err
	}
	for file, size := range map[string]int{"icon-512.png": 512, "apple-touch-icon.png": 180} {
		var b bytes.Buffer
		if err := png.Encode(&b, starterIcon(size, accent[0])); err != nil {
			return err
		}
		if err := os.WriteFile(filepath.Join(dir, "public", file), b.Bytes(), 0o644); err != nil {
			return err
		}
	}
	return nil
}

// starterIcon draws a placeholder icon: a checklist in white on the accent color, full
// bleed, since iOS rounds the corners itself.
func starterIcon(size int, accent string) image.Image {
	var bg color.RGBA
	fmt.Sscanf(accent, "#%02x%02x%02x", &bg.R, &bg.G, &bg.B)
	// In units of the icon's side: three rows of a dot (filled on the first) and a bar.
	rows := []float64{0.33, 0.5, 0.67}
	inGlyph := func(x, y float64) bool {
		for i, ry := range rows {
			d := math.Hypot(x-0.315, y-ry)
			if d <= 0.056 && (i == 0 || d >= 0.034) {
				return true
			}
			bx := math.Max(0.43, math.Min(0.73, x))
			if math.Hypot(x-bx, y-ry) <= 0.03 {
				return true
			}
		}
		return false
	}
	img := image.NewRGBA(image.Rect(0, 0, size, size))
	const samples = 4 // per side, for smooth edges
	for py := range size {
		for px := range size {
			hits := 0
			for sy := range samples {
				for sx := range samples {
					x := (float64(px) + (float64(sx)+0.5)/samples) / float64(size)
					y := (float64(py) + (float64(sy)+0.5)/samples) / float64(size)
					if inGlyph(x, y) {
						hits++
					}
				}
			}
			a := float64(hits) / samples / samples
			mix := func(c uint8) uint8 { return uint8(math.Round(float64(c) + (255-float64(c))*a)) }
			img.SetRGBA(px, py, color.RGBA{mix(bg.R), mix(bg.G), mix(bg.B), 255})
		}
	}
	return img
}
