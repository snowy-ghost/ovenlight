package main

import (
	"bufio"
	"cmp"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"log"
	"maps"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"slices"
	"strings"
	"time"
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
	// keepWarmUnread is that the Keep Warm file can't be read, so KeepWarm is off, which
	// no one set.
	keepWarmUnread bool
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
	// Unpublished is when the owner unpublished each app that isn't listed since. An app
	// missing with no time here is only missing from the list, as from one lost, put back
	// from a backup or edited: it's refused to everyone and keeps all its people have. It's
	// kept in a file of its own (see unpublishedPath).
	Unpublished map[string]time.Time `json:"-"`
	// left is what the files beside the config still hold of apps missing from it.
	left map[string]leftSettings
}

// leftSettings are an app's entries beside the config, where it isn't listed.
type leftSettings struct {
	appCommand
	keepWarmEntry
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

// unpublishedPath keeps when apps were unpublished beside the config, as commandsPath
// does: unpublished.json beside config.json, where the save of a connector that doesn't
// know the records leaves them.
func unpublishedPath(configPath string) string { return besideConfig(configPath, "unpublished.json") }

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
	refuse := refusedKept
	if filepath.Clean(configPath) != filepath.Clean(defaultConfigPath()) {
		// One named with --config may be kept open to others on purpose (see
		// readyConfigFolder), so its refusal names no chmod go-w, and for an access list
		// only the removal of the entry it refused, leaving the rest of the list and the
		// lists of what the folder holds as they are.
		refuse = func(err error, advice, dir string) error { return refused(err, advice, dir, "") }
	}
	err = jsonfile.CheckFolderOf(dir, os.Geteuid())
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return false, configFolderError{refuse(err, configFolderAdvice(configPath), dir)}
	} else if err == nil {
		if err := jsonfile.CheckUnreadable(dir); err != nil {
			return false, configFolderError{refuse(err, ", so another account could read your API credential: make the folder yours alone, or choose another with --config", dir)}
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
	return configFolderError{fmt.Errorf("%s appeared after the connector checked it%s", filepath.Dir(configPath), configFolderAdvice(configPath))}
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

// configFolderAdvice says nothing of removing a folder named with --config, which may hold
// other work.
func configFolderAdvice(configPath string) string {
	changed := ". Another account may have changed its files"
	if filepath.Clean(configPath) == filepath.Clean(defaultConfigPath()) {
		changed = changedAdvice
	}
	return ", so another program could change the commands the connector runs: make the folder yours alone, or choose another with --config" + changed
}

// changedAdvice follows the advice in each refusal of a folder others can write into: the
// connector leaves such a folder as found, and making it private keeps what was put there.
const changedAdvice = ". Before you use or remove what's in it, see Security in the docs"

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

// refusedKept is refused for a folder the connector keeps, the state, app log or config
// folder, which CheckFolderOf requires its owner to own. One refused for its mode (see
// jsonfile.ModeError) ends with modeFix, the command for it.
func refusedKept(err error, advice, dir string) error {
	r := refused(err, advice, dir, "-RN")
	if m, ok := errors.AsType[*jsonfile.ModeError](err); ok {
		return fmt.Errorf("%w%s", r, modeFix(m.Path))
	}
	return r
}

// modeFix is what refusedKept adds for a folder whose mode gives its group or everyone
// write: chmod go-w takes that write away, which is all the folder check asks, and leaves
// the rest of its mode as it is.
func modeFix(dir string) string {
	return ". To make it yours alone: chmod go-w " + shellQuote(dir)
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
// config, its apps' commands and Keep Warm settings, and the unpublishes on record, which
// it reads last: Save writes one before the list that lacks its app.
func loadConfigFile(path string) (c *Config, found bool, err error) {
	data, err := jsonfile.ReadFile(path)
	if errors.Is(err, fs.ErrNotExist) {
		c = &Config{}
		c.readUnpublished(path)
		commands, keepWarm := map[string]appCommand{}, map[string]keepWarmEntry{}
		if err := errors.Join(readBeside(commandsPath(path), &commands), readBeside(keepWarmPath(path), &keepWarm)); err != nil {
			log.Printf("%v: %s", err, besideAdvice)
		}
		c.setLeft(commands, keepWarm)
		return c, false, nil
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
		return nil, true, fmt.Errorf("%w: %s", err, besideAdvice)
	}
	unread := readBeside(keepWarmPath(path), &keepWarm)
	if unread != nil {
		keepWarm = nil
		log.Printf("%v: Keep Warm is off for every app, and phones keep the copies they have: %s", unread, besideAdvice)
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
			return nil, true, fmt.Errorf("%s: %w: %s", commandsPath(path), err, besideAdvice)
		}
		if kw, ok := keepWarm[app.Slug]; ok {
			app = kw.applyTo(app, path)
		}
		if unread != nil {
			app.KeepWarm, app.keepWarmUnread = keepWarmOff, true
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
	c.readUnpublished(path)
	c.setLeft(commands, keepWarm)
	return c, true, nil
}

// readUnpublished reads the unpublishes on record. A damaged file says nothing was
// unpublished, so it takes nothing away. The record of a listed app is out of date, from a
// save cut short or an older connector's publish, so it's dropped here, and from the file
// at the next save. If the list is lost before that, it counts again, for what is older.
func (c *Config) readUnpublished(path string) {
	if err := readBeside(unpublishedPath(path), &c.Unpublished); err != nil {
		c.Unpublished = nil
		log.Printf("%v: what unpublished apps left behind stays: %s", err, besideAdvice)
	}
	for _, app := range c.Apps {
		delete(c.Unpublished, app.Slug)
	}
}

// applyTo is app with the entry's setting, or, where that doesn't apply, the default, as a
// hand edit gone wrong must not stop every app. path is the config's, for the log.
func (kw keepWarmEntry) applyTo(app App, path string) App {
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
		return set
	default:
		// A limit stays, as an off does, so an entry that holds only a limit ignores nothing.
		app.KeepWarmDays = kw.Days
		if kw.KeepWarm != "" || kw.Days == 0 {
			log.Printf("%s: %s: ignoring the Keep Warm setting, which was set for an app with another name or port", keepWarmPath(path), app.Slug)
		}
	}
	return app
}

// setLeft notes the entries of apps neither listed nor unpublished: only an app that was
// published has one, so it's missing from the list. One in the old shape says nothing.
func (c *Config) setLeft(commands map[string]appCommand, keepWarm map[string]keepWarmEntry) {
	left := map[string]leftSettings{}
	for slug, cmd := range commands {
		left[slug] = leftSettings{appCommand: cmd}
	}
	for slug, kw := range keepWarm {
		if validName(kw.Name, "") != nil {
			kw.Name = ""
		}
		left[slug] = leftSettings{commands[slug], kw}
	}
	maps.DeleteFunc(left, func(slug string, l leftSettings) bool {
		return l == (leftSettings{}) || !slugPattern.MatchString(slug) || !c.missing(slug)
	})
	c.left = left
}

// lost is the command and Keep Warm setting an app that isn't listed had, the setting where
// it applies to app, which is about to be published there.
func (c *Config) lost(app App, path string) App {
	left := c.left[app.Slug]
	was := App{Run: left.Run, Dir: left.Dir}
	if left.keepWarmEntry != (keepWarmEntry{}) {
		app.KeepWarm, app.KeepWarmDays = "", 0
		app = left.applyTo(app, path)
		was.KeepWarm, was.KeepWarmDays = app.KeepWarm, app.KeepWarmDays
	}
	return was
}

// missing is whether the app is neither listed nor unpublished.
func (c *Config) missing(slug string) bool {
	_, listed := c.Find(slug)
	_, gone := c.Unpublished[slug]
	return !listed && !gone
}

// besideAdvice ends an error in a file beside the config. One in the commands file stops the
// load: without it the connector would stop every app it runs.
const besideAdvice = "fix the file or put back a copy"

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

// Save writes the config and the files beside it, each atomically and readable only by the
// owner. The loader applies the files beside the config only to the apps the
// config lists, so writing the config commits the save: entries for apps it doesn't list
// yet are set before it, and put back if it can't be written, and the others change after
// it. A save that fails partway loads as the old config or the new one, except that one
// changing both an app's name or port and its command or Keep Warm setting can load the
// new name or port with the old command or setting. An unpublish goes on record before the
// config, where the loader skips it while the app is listed, and off it after.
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
	saveCommands, err := planBeside(commandsPath(path), commands, c, &saved)
	if err != nil {
		return err
	}
	saveKeepWarm, err := planBeside(keepWarmPath(path), keepWarm, c, &saved)
	if err != nil {
		return err
	}
	saveUnpublished := besideSave[time.Time]{path: unpublishedPath(path), then: map[string]time.Time{}}
	if err := readBeside(saveUnpublished.path, &saveUnpublished.was); err != nil {
		return fmt.Errorf("%w: %s", err, besideAdvice)
	}
	for slug, when := range c.Unpublished {
		if _, listed := c.Find(slug); !listed {
			saveUnpublished.then[slug] = when
		}
	}
	saveUnpublished.mid = maps.Clone(saveUnpublished.then)
	for slug, when := range saveUnpublished.was {
		if _, ok := saveUnpublished.mid[slug]; !ok {
			saveUnpublished.mid[slug] = when
		}
	}
	err = cmp.Or(saveCommands.before(), saveKeepWarm.before(), saveUnpublished.before())
	if err == nil {
		err = saveFile(path, c)
	}
	if err != nil {
		saveCommands.undo()
		saveKeepWarm.undo()
		saveUnpublished.undo()
		return err
	}
	return cmp.Or(saveCommands.after(), saveKeepWarm.after(), saveUnpublished.after())
}

// besideSave is a file beside the config as it was, as it is while the config is written,
// and as it is after.
type besideSave[T comparable] struct {
	path           string
	was, mid, then map[string]T
}

// planBeside has the file at path hold byApp for the apps c lists, with the entries of
// apps missing from the list, which say what was published until an unpublish does. saved
// is the config as it was: the loader skips an app's entry until that lists it.
func planBeside[T comparable](path string, byApp map[string]T, c, saved *Config) (besideSave[T], error) {
	b := besideSave[T]{path: path, was: map[string]T{}, then: byApp}
	if err := readBeside(path, &b.was); err != nil {
		return b, fmt.Errorf("%w: %s", err, besideAdvice)
	}
	b.mid = maps.Clone(b.was)
	for _, app := range c.Apps {
		if _, listed := saved.Find(app.Slug); listed {
			continue
		}
		if entry, ok := byApp[app.Slug]; ok {
			b.mid[app.Slug] = entry
		} else {
			delete(b.mid, app.Slug)
		}
	}
	for slug, entry := range b.was {
		if entry != *new(T) && c.missing(slug) {
			b.then[slug] = entry
		}
	}
	return b, nil
}

func (b besideSave[T]) before() error {
	if maps.Equal(b.mid, b.was) {
		return nil
	}
	return saveBeside(b.path, b.mid)
}

func (b besideSave[T]) undo() {
	if !maps.Equal(b.mid, b.was) {
		saveBeside(b.path, b.was) // what fails here is an entry of an app that isn't listed
	}
}

func (b besideSave[T]) after() error { return saveBeside(b.path, b.then) }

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

// Upsert adds the app, or replaces the one with the same slug, and its unpublish is
// forgotten. It reports whether an existing app was replaced.
func (c *Config) Upsert(app App) bool {
	delete(c.Unpublished, app.Slug)
	for i := range c.Apps {
		if c.Apps[i].Slug == app.Slug {
			c.Apps[i] = app
			return true
		}
	}
	c.Apps = append(c.Apps, app)
	return false
}

// Remove unpublishes the app with this slug, on record, and reports whether it was listed.
func (c *Config) Remove(slug string) bool {
	if c.Unpublished == nil {
		c.Unpublished = map[string]time.Time{}
	}
	c.Unpublished[slug] = time.Now()
	for i := range c.Apps {
		if c.Apps[i].Slug == slug {
			c.Apps = append(c.Apps[:i], c.Apps[i+1:]...)
			return true
		}
	}
	return false
}

// unpublished reports whether the owner unpublished the app since at, when what it's asked
// about was made: a guest's claim, say, or a copy. It's the one test for taking anything
// away because an app isn't listed. What is newer than the record is of a later app under
// the slug, which a list put back from before it doesn't know.
func (c *Config) unpublished(slug string, at time.Time) bool {
	_, listed := c.Find(slug)
	when, ok := c.Unpublished[slug]
	return !listed && ok && !at.After(when)
}

// always is a time after anything an app has, for one unpublished while the connector ran.
var always = time.Date(9999, 1, 1, 0, 0, 0, 0, time.UTC)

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
	KeepWarmDays   int    `json:"keepWarmDays,omitempty"`
	Run            string `json:"run,omitempty"`
	Dir            string `json:"dir,omitempty"`
	keepWarmUnread bool
}

func (a App) view() appInfo {
	v := appInfo{Name: a.Name, Slug: a.Slug, Port: a.Port, Shareable: a.Shareable, KeepWarm: a.KeepWarm, keepWarmUnread: a.keepWarmUnread, Run: a.Run, Dir: a.Dir}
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
// node's MagicDNS name), the port is a real TCP port, and a directory comes with a
// command. A directory that isn't one on this computer stops only its own app's command
// (see noFolder).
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
