package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"log"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"golang.org/x/term"
	"golang.org/x/text/unicode/norm"
)

// App is one published local web app: a tailnet node named Slug that proxies to
// 127.0.0.1:Port. A shareable app's node is tagged tag:ovenlight-app-<slug>, so guests can
// reach it; the others belong to the owner and only the owner reaches them.
type App struct {
	Name      string `json:"name"`
	Slug      string `json:"slug"`
	Port      int    `json:"port"`
	Shareable bool   `json:"shareable,omitempty"`
	// KeepWarm says whose devices keep a copy of the app for when this computer can't be
	// reached: the owner's (unset, or "owner"), "everyone" invited too, or "off". It's kept
	// in the Keep Warm file beside the config (see keepWarmPath), not in it, so a connector
	// that rewrites the config without knowing it keeps it.
	KeepWarm string `json:"-"`
	// KeepWarmDays is how many days phones keep a copy of the app without a new one, 0 for
	// the default, keepWarmMaxDays. It's kept beside KeepWarm.
	KeepWarmDays int `json:"-"`
	// Run is a shell command the connector keeps running in Dir, with PORT and HOST set
	// (see supervise.go). An app without one is started some other way. They are kept in
	// the commands file beside the config (see commandsPath), not in it.
	Run string `json:"-"`
	Dir string `json:"-"`

	// owner and ownerName are who check's requests through the app's tailnet name come
	// from (see withOwner). They aren't saved.
	owner, ownerName string
}

// Config is the list of published apps, stored as JSON. The daemon reads it on start
// and on every reload; publish and unpublish edit it. The first publish --shareable
// records the owner.
type Config struct {
	Apps []App `json:"apps"`
	// Owner is the login allowed to use the apps and their admin API. Tagged app nodes
	// have no user of their own, so sharing needs it written down.
	Owner string `json:"owner,omitempty"`
	// OwnerLabel is how invites and guests see the owner, for example "Sam".
	OwnerLabel string `json:"ownerLabel,omitempty"`
}

// defaultConfigPath is the app list: under ~/.config on macOS and Linux (or
// $XDG_CONFIG_HOME), and in the state directory on Windows, which stays on this computer
// when a profile roams.
func defaultConfigPath() string {
	switch runtime.GOOS {
	case "windows":
		return filepath.Join(defaultStateDir(), "config.json")
	case "linux":
		if dir := os.Getenv("XDG_CONFIG_HOME"); dir != "" {
			return filepath.Join(dir, "ovenlight", "config.json")
		}
	}
	home, _ := os.UserHomeDir()
	return filepath.Join(home, ".config", "ovenlight", "config.json")
}

// credentialsPath keeps the API credential next to the config, so a test config gets
// its own.
func credentialsPath(configPath string) string {
	return filepath.Join(filepath.Dir(configPath), "credentials.json")
}

// commandsPath keeps the apps' commands beside the config: commands.json beside
// config.json, <name>.commands.json beside any other <name>.json.
func commandsPath(configPath string) string { return besideConfig(configPath, "commands.json") }

// keepWarmPath keeps the apps' Keep Warm settings beside the config, as commandsPath
// does: keep-warm.json beside config.json.
func keepWarmPath(configPath string) string { return besideConfig(configPath, "keep-warm.json") }

// keepWarmEntry is an app's Keep Warm setting, as the Keep Warm file keeps it by slug,
// with the name and port of the app it was set for. A connector rolled back to 1.1.4
// leaves the file alone while apps are unpublished and others published under their slug,
// so a setting applies only to the app it was set for, but for an off or a limit, neither
// of which ever keeps more.
type keepWarmEntry struct {
	KeepWarm string `json:"keepWarm"`
	Days     int    `json:"days,omitempty"` // App.KeepWarmDays
	Name     string `json:"name"`
	Port     int    `json:"port"`
}

// UnmarshalJSON reads an entry in the old shape, a bare setting, as no entry, which
// matches no app.
func (e *keepWarmEntry) UnmarshalJSON(data []byte) error {
	if len(data) == 0 || data[0] != '{' {
		return nil
	}
	type plain keepWarmEntry
	return json.Unmarshal(data, (*plain)(e))
}

func besideConfig(configPath, file string) string {
	name := strings.TrimSuffix(filepath.Base(configPath), ".json")
	if name == "config" {
		name = ""
	} else {
		name += "."
	}
	return filepath.Join(filepath.Dir(configPath), name+file)
}

// configFolderPrivate refuses a config folder that anyone but the owner (and on Windows,
// SYSTEM and the Administrators) can write into, as stateFolderPrivate refuses the state
// folder: they could rename commands.json away and put their own in its place, which the
// connector runs as the owner. Like the state folder, it also refuses one whose access
// list lets others read the API credential saved there (see jsonfile.CheckUnreadable). A
// folder not made yet holds nothing to run, so it passes with missing set, and the caller
// refuses whatever it then reads there (madeAfterCheck).
func configFolderPrivate(configPath string) (missing bool, err error) {
	dir := filepath.Dir(configPath)
	err = jsonfile.CheckFolderOf(dir, os.Geteuid())
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return false, configFolderError{refused(err, configFolderAdvice, dir, "-RN")}
	} else if err == nil {
		if err := jsonfile.CheckUnreadable(dir); err != nil {
			return false, configFolderError{refused(err, ", so another account could read your API credential: make the folder yours alone, or choose another with --config", dir, "-RN")}
		}
	}
	afterConfigCheck()
	return err != nil, nil
}

// makeConfigFolder makes the config folder, then judges it before anything is saved there:
// a new folder takes its parent's inheritable access list entries whatever its mode.
func makeConfigFolder(configPath string) error {
	if err := jsonfile.MkdirPrivate(filepath.Dir(configPath)); err != nil {
		return err
	}
	_, err := configFolderPrivate(configPath)
	return err
}

// afterConfigCheck runs once configFolderPrivate has passed a folder, for a test to make
// the folder then as another account could.
var afterConfigCheck = func() {}

// madeAfterCheck is the refusal of a file read from a config folder configFolderPrivate
// found missing: whoever made the folder in between chose what is in it, perhaps another
// account that can write into its parent. A folder the connector makes is there before
// the load that reads it.
func madeAfterCheck(configPath string) error {
	return configFolderError{fmt.Errorf("%s appeared after the connector checked it%s", filepath.Dir(configPath), configFolderAdvice)}
}

// readyConfigFolder is each load's check of the config folder. The default one is made the
// owner's alone first where only reading is open, as the state folder is (see ownFolder). One named with --config may be a folder the person keeps open to others on
// purpose, such as a project's, so it is only checked.
func readyConfigFolder(configPath string) (missing bool, err error) {
	if filepath.Clean(configPath) == filepath.Clean(defaultConfigPath()) {
		ownFolder(filepath.Dir(configPath))
	}
	return configFolderPrivate(configPath)
}

// configFolderError is configFolderPrivate's refusal, which a release on trial rolls back on.
type configFolderError struct{ error }

func (e configFolderError) Unwrap() error { return e.error }

const configFolderAdvice = ", so another program could change the commands the connector runs: make the folder yours alone, or choose another with --config" + changedAdvice

// changedAdvice follows the advice in each refusal of a folder others can write into: the
// connector leaves such a folder as found, and making it private keeps what was put there.
const changedAdvice = ". If you didn't open it up, another account may have changed its files: remove it and set up again"

// refused ends err, a folder check's refusal, with advice, which starts ", so", and for
// an access list (see jsonfile.AccessListError) the command that shows the list and the
// one that removes what err refused from dir. chmod's flags are -RN for dir's list and
// every one in it, since files made there keep what they inherited, -N for dir's alone, or
// "" for the one entry err names. Linux takes chmod g-w alone, since the group bits mask
// every named entry and the tools that show a list aren't always installed. A list the
// connector is refused reading takes no advice, since what it lets others do is unknown,
// only, on macOS, the command that removes it, which its owner can run.
func refused(err error, advice, dir, flags string) error {
	var e *jsonfile.AccessListError
	switch {
	case !errors.As(err, &e):
		return fmt.Errorf("%w%s", err, advice)
	case e.Hidden && runtime.GOOS == "darwin":
		return fmt.Errorf("%w. chmod -N %s removes the list", err, shellQuote(e.Path))
	case e.Hidden:
		return err
	case runtime.GOOS == "linux": // only a named entry the group bits let write
		return fmt.Errorf("%w%s. chmod g-w %s takes write from every named entry", err, advice, shellQuote(e.Path))
	}
	fix := fmt.Sprintf("chmod %s %s removes the folder's list", flags, shellQuote(dir))
	switch flags {
	case "-RN":
		fix += " and every list in it"
	case "":
		fix = fmt.Sprintf("chmod '-a#' %d %s removes entry %d", e.Entry, shellQuote(dir), e.Entry)
	}
	return fmt.Errorf("%w%s. ls -led %s shows the list, and %s", err, advice, shellQuote(e.Path), fix)
}

// appCommand is an app's command and the directory it runs in, as the commands file
// keeps them by slug.
type appCommand struct {
	Run string `json:"run"`
	Dir string `json:"dir"`
}

// defaultStateDir holds node state, the control socket and the installed binary.
func defaultStateDir() string {
	home, _ := os.UserHomeDir()
	switch runtime.GOOS {
	case "darwin":
		return filepath.Join(home, "Library", "Application Support", "ovenlight")
	case "windows":
		if dir := os.Getenv("LOCALAPPDATA"); dir != "" {
			return filepath.Join(dir, "ovenlight")
		}
		return filepath.Join(home, "AppData", "Local", "ovenlight")
	}
	if dir := os.Getenv("XDG_STATE_HOME"); dir != "" {
		return filepath.Join(dir, "ovenlight")
	}
	return filepath.Join(home, ".local", "state", "ovenlight")
}

// defaultLogPath is the log the installed connector writes (install.sh and install.ps1
// pass it to run --log).
func defaultLogPath() string {
	if runtime.GOOS == "darwin" {
		home, _ := os.UserHomeDir()
		return filepath.Join(home, "Library", "Logs", "ovenlight.log")
	}
	return filepath.Join(defaultStateDir(), "ovenlight.log")
}

// LoadConfig reads the config. A missing file is an empty config, not an error.
func LoadConfig(path string) (*Config, error) {
	c, _, err := loadConfigFile(path)
	return c, err
}

// loadConfigFile is LoadConfig, also reporting whether the file exists. It reads the
// config and its apps' commands and Keep Warm settings.
func loadConfigFile(path string) (c *Config, found bool, err error) {
	data, err := jsonfile.ReadFile(path)
	if errors.Is(err, fs.ErrNotExist) {
		return &Config{}, false, nil
	}
	if err != nil {
		return nil, false, err
	}
	c = &Config{}
	if err := json.Unmarshal(data, c); err != nil {
		return nil, true, fmt.Errorf("%s: %w", path, err)
	}
	commands, keepWarm := map[string]appCommand{}, map[string]keepWarmEntry{}
	if err := readBeside(commandsPath(path), &commands); err != nil {
		return nil, true, err
	}
	if err := readBeside(keepWarmPath(path), &keepWarm); err != nil {
		return nil, true, err
	}
	apps := c.Apps[:0]
	for _, app := range c.Apps {
		// Each file's settings are checked as they're added, so an error names its file.
		if err := app.Validate(); err != nil {
			return nil, true, fmt.Errorf("%s: %w", path, err)
		}
		cmd := commands[app.Slug]
		app.Run, app.Dir = cmd.Run, cmd.Dir
		if err := app.Validate(); err != nil {
			return nil, true, fmt.Errorf("%s: %w", commandsPath(path), err)
		}
		// A setting that doesn't apply leaves the default, as a hand edit gone wrong must
		// not stop every app.
		if kw, ok := keepWarm[app.Slug]; ok {
			set := app
			set.KeepWarm, set.KeepWarmDays = kw.KeepWarm, kw.Days
			switch {
			case set.Validate() != nil:
				app.KeepWarm = keepWarmOff
				what := fmt.Sprintf("setting %q, which isn't %s, %s or %s", kw.KeepWarm, keepWarmOwner, keepWarmEveryone, keepWarmOff)
				if keepWarmSetting(kw.KeepWarm) {
					what = fmt.Sprintf("limit of %d days, which isn't %d to %d", kw.Days, keepWarmMinDays, keepWarmMaxDays)
				}
				log.Printf("%s: %s: ignoring the Keep Warm %s, so Keep Warm is off for %s until publish --keep-warm sets it", keepWarmPath(path), app.Slug, what, app.Slug)
			case kw.Name == app.Name && kw.Port == app.Port || kw.KeepWarm == keepWarmOff:
				app = set
			default:
				// A limit stays, as an off does, so an entry that holds only a limit ignores nothing.
				app.KeepWarmDays = kw.Days
				if kw.KeepWarm != "" || kw.Days == 0 {
					log.Printf("%s: %s: ignoring the Keep Warm setting, which was set for an app with another name or port", keepWarmPath(path), app.Slug)
				}
			}
		}
		// Only a hand edit lists a slug twice, since every write replaces an app by its
		// slug. 1.1.2 served such a config with the last of them, so it still loads, and
		// keeps that one.
		if j := slices.IndexFunc(apps, func(a App) bool { return a.Slug == app.Slug }); j >= 0 {
			log.Printf("%s: %q and %q both have the slug %s: serving %q", path, apps[j].Name, app.Name, app.Slug, app.Name)
			apps[j] = app
			continue
		}
		apps = append(apps, app)
	}
	c.Apps = apps
	return c, true, nil
}

// readBeside reads a file beside the config into v. A missing one leaves v as it is.
func readBeside(path string, v any) error {
	data, err := jsonfile.ReadFile(path)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	if err := json.Unmarshal(data, v); err != nil {
		return fmt.Errorf("%s: %w", path, err)
	}
	return nil
}

// Save writes the config, the commands file and the Keep Warm file atomically, readable
// only by the owner. The loader reads the files beside the config only for the apps the
// config lists, so writing the config commits the save: entries for apps it doesn't list
// yet are set before it, and the others change after it. A save that fails partway loads
// as the old config or the new one, except that one changing both an app's name or port
// and its command or Keep Warm setting can load the new name or port with the old command
// or setting.
func (c *Config) Save(path string) error {
	if c.Apps == nil {
		c.Apps = []App{}
	}
	commands, keepWarm := map[string]appCommand{}, map[string]keepWarmEntry{}
	for _, app := range c.Apps {
		if app.Run != "" {
			commands[app.Slug] = appCommand{app.Run, app.Dir}
		}
		if app.KeepWarm != "" || app.KeepWarmDays != 0 {
			keepWarm[app.Slug] = keepWarmEntry{KeepWarm: app.KeepWarm, Days: app.KeepWarmDays, Name: app.Name, Port: app.Port}
		}
	}
	var saved Config
	if err := readBeside(path, &saved); err != nil {
		return err
	}
	listed := map[string]bool{}
	for _, app := range saved.Apps {
		listed[app.Slug] = true
	}
	if err := addBeside(commandsPath(path), commands, listed); err != nil {
		return err
	}
	if err := addBeside(keepWarmPath(path), keepWarm, listed); err != nil {
		return err
	}
	if err := saveFile(path, c); err != nil {
		return err
	}
	if err := saveBeside(commandsPath(path), commands); err != nil {
		return err
	}
	return saveBeside(keepWarmPath(path), keepWarm)
}

// addBeside sets, in a file beside the config, the entries of apps the saved config doesn't
// list, which the loader skips until it does: it adds the new ones and deletes the others,
// which only a save that failed can have left.
func addBeside[T comparable](path string, byApp map[string]T, listed map[string]bool) error {
	saved := map[string]T{}
	if err := readBeside(path, &saved); err != nil {
		return err
	}
	changed := false
	for slug, entry := range byApp {
		if !listed[slug] && saved[slug] != entry {
			saved[slug], changed = entry, true
		}
	}
	for slug := range saved {
		if _, ok := byApp[slug]; !ok && !listed[slug] {
			delete(saved, slug)
			changed = true
		}
	}
	if !changed {
		return nil
	}
	return saveBeside(path, saved)
}

// saveFile saves the config's files: jsonfile.Save, which tests replace to fail a write.
var saveFile = jsonfile.Save

// saveBeside writes a file beside the config, or removes it when no app has an entry.
func saveBeside[T any](path string, byApp map[string]T) error {
	if len(byApp) > 0 {
		return saveFile(path, byApp)
	}
	if err := jsonfile.Remove(path); err != nil && !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	return nil
}

// UpdateConfig loads the config, changes it and saves it under a lock, so two commands
// at once (a terminal and an agent, say) can't save over each other's change.
func UpdateConfig(path string, change func(*Config) error) error {
	return lockConfig(path, func() error {
		c, _, err := loadConfigFile(path)
		if err != nil {
			return err
		}
		if err := change(c); err != nil {
			return err
		}
		return c.Save(path)
	})
}

// lockConfig runs f holding the config's lock. A config folder it makes is judged first
// (see makeConfigFolder). One already there is judged at the next load, so publish still
// saves into it.
func lockConfig(path string, f func() error) error {
	if _, err := os.Stat(filepath.Dir(path)); errors.Is(err, fs.ErrNotExist) {
		if err := makeConfigFolder(path); err != nil {
			return err
		}
	}
	lock, err := os.OpenFile(path+".lock", os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return err
	}
	defer lock.Close() // releases the lock
	if err := lockFile(lock, true); err != nil {
		return err
	}
	return f()
}

// fromTerminal reports whether a person runs this command: an agent's shell has no
// terminal on standard input. It guards against accidents, an agent changing what only
// the owner should, and is no security boundary, since any program can run a command in
// a terminal it makes. A variable, so tests can run what a person runs.
var fromTerminal = func() bool { return term.IsTerminal(int(os.Stdin.Fd())) }

// discardTypedAhead drops terminal input typed or pasted before a yes prompt showed, so
// only an answer to the prompt answers it. A variable, so tests can see it called.
var discardTypedAhead = func() {
	if term.IsTerminal(int(os.Stdin.Fd())) {
		flushTerminalInput(os.Stdin.Fd())
	}
}

// askYes asks the person at the terminal for the word yes. Anything else, or the end of
// the input, is a no.
func askYes(prompt string) bool {
	fmt.Print(prompt)
	discardTypedAhead()
	line, _ := bufio.NewReader(os.Stdin).ReadString('\n')
	return strings.EqualFold(strings.TrimSpace(line), "yes")
}

// Upsert adds the app, or replaces the one with the same slug. It reports whether an
// existing app was replaced.
func (c *Config) Upsert(app App) bool {
	for i := range c.Apps {
		if c.Apps[i].Slug == app.Slug {
			c.Apps[i] = app
			return true
		}
	}
	c.Apps = append(c.Apps, app)
	return false
}

// Remove deletes the app with this slug and reports whether it was there.
func (c *Config) Remove(slug string) bool {
	for i := range c.Apps {
		if c.Apps[i].Slug == slug {
			c.Apps = append(c.Apps[:i], c.Apps[i+1:]...)
			return true
		}
	}
	return false
}

// appInfo is an app as outputs show it, so a field added to the config record never
// reaches them unasked.
type appInfo struct {
	Name      string `json:"name"`
	Slug      string `json:"slug"`
	Port      int    `json:"port"`
	Shareable bool   `json:"shareable,omitempty"`
	KeepWarm  string `json:"keepWarm,omitempty"`
	// KeepWarmDays is the app's Keep Warm limit in days, shown only when it isn't the
	// default, keepWarmMaxDays.
	KeepWarmDays int    `json:"keepWarmDays,omitempty"`
	Run          string `json:"run,omitempty"`
	Dir          string `json:"dir,omitempty"`
}

func (a App) view() appInfo {
	v := appInfo{Name: a.Name, Slug: a.Slug, Port: a.Port, Shareable: a.Shareable, KeepWarm: a.KeepWarm, Run: a.Run, Dir: a.Dir}
	if d := a.keepWarmDays(); d != keepWarmMaxDays {
		v.KeepWarmDays = d
	}
	return v
}

func (c *Config) Find(slug string) (App, bool) {
	for _, app := range c.Apps {
		if app.Slug == slug {
			return app, true
		}
	}
	return App{}, false
}

// Published finds the app with the slug, or else returns an error that names the app the
// slug probably meant: one whose name it matches, ignoring case, as after a rename.
func (c *Config) Published(slug string) (App, error) {
	if app, ok := c.Find(slug); ok {
		return app, nil
	}
	err := fmt.Sprintf("no published app has the slug %q", slug)
	if hint := c.publishedAs(slug); hint != "" {
		err += "; " + hint
	}
	return App{}, errors.New(err)
}

// publishedAs says which slug the app s names is published under, such as
// `"Dinner Poll" is published as dinner-vote`, when s is its name or its slug in other
// case, and "" otherwise.
func (c *Config) publishedAs(s string) string {
	want := Slugify(s)
	if want == "" {
		return ""
	}
	for _, app := range c.Apps {
		if app.Slug != s && (Slugify(app.Name) == want || app.Slug == want) {
			return fmt.Sprintf("%q is published as %s", app.Name, app.Slug)
		}
	}
	return ""
}

// slugLetters are the Latin letters NFKD leaves whole, as Slugify spells them.
var slugLetters = map[rune]string{'ß': "ss", 'æ': "ae", 'ø': "o", 'đ': "d", 'ı': "i"}

var slugPattern = regexp.MustCompile(`^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$`)

// validName checks a name being written in place of was, the stored one, is plain text of
// at most 100 characters. Loading doesn't, and a name kept as it was isn't checked, so a
// name an earlier version saved keeps its app served until the owner renames it.
func validName(name, was string) error {
	switch {
	case name == was:
	case strings.ContainsFunc(name, unicode.IsControl):
		return errors.New("the app name can't contain control characters")
	case utf8.RuneCountInString(name) > 100:
		return errors.New("the app name is longer than 100 characters")
	}
	return nil
}

// slugRule is what an app's slug must be.
const slugRule = "must be lowercase letters, digits and dashes (a DNS label, at most 63 characters)"

// Validate checks the name isn't blank, the slug is a usable DNS label (it becomes the
// node's MagicDNS name), the port is a real TCP port, and a command comes with an
// absolute directory.
func (a App) Validate() error {
	if strings.TrimSpace(a.Name) == "" {
		return errors.New("app name is empty")
	}
	if !slugPattern.MatchString(a.Slug) {
		hint := ""
		if a.Slug == "" { // a name with no letters a to z or digits
			hint = ": pass --slug <hostname> to choose one"
		}
		return fmt.Errorf("slug %q %s%s", a.Slug, slugRule, hint)
	}
	if a.Port < 1 || a.Port > 65535 {
		return fmt.Errorf("port %d is out of range", a.Port)
	}
	if a.Run != "" && !filepath.IsAbs(a.Dir) {
		return fmt.Errorf("%s runs a command, so it needs an absolute directory to run it in, not %q", a.Slug, a.Dir)
	}
	if a.Run == "" && a.Dir != "" {
		return fmt.Errorf("%s has a directory but no command to run in it", a.Slug)
	}
	if !keepWarmSetting(a.KeepWarm) {
		return fmt.Errorf("--keep-warm is %s, %s or %s, not %q", keepWarmOwner, keepWarmEveryone, keepWarmOff, a.KeepWarm)
	}
	if a.KeepWarmDays != 0 {
		return validKeepWarmDays(a.KeepWarmDays)
	}
	return nil
}

// keepWarmSetting reports whether s is a Keep Warm setting, unset included.
func keepWarmSetting(s string) bool {
	return s == "" || s == keepWarmOwner || s == keepWarmEveryone || s == keepWarmOff
}

// validKeepWarmDays checks a Keep Warm limit given in days.
func validKeepWarmDays(days int) error {
	if days < keepWarmMinDays || days > keepWarmMaxDays {
		return fmt.Errorf("--keep-warm-days is %d to %d, not %d", keepWarmMinDays, keepWarmMaxDays, days)
	}
	return nil
}

// Slugify turns an app name into a hostname: "Interview Coach" becomes "interview-coach",
// and "Crème brûlée" "creme-brulee", its letters' accents dropped.
func Slugify(name string) string {
	var b strings.Builder
	dash := false
	for _, r := range norm.NFKD.String(strings.ToLower(name)) {
		switch {
		case unicode.Is(unicode.Mn, r): // an accent NFKD took off its letter
		case r >= 'a' && r <= 'z', r >= '0' && r <= '9':
			b.WriteRune(r)
			dash = false
		case slugLetters[r] != "":
			b.WriteString(slugLetters[r])
			dash = false
		default:
			if b.Len() > 0 && !dash {
				b.WriteByte('-')
				dash = true
			}
		}
	}
	s := strings.TrimRight(b.String(), "-")
	if len(s) > 63 {
		s = strings.TrimRight(s[:63], "-")
	}
	return s
}
