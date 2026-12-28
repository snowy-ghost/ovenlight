package main

import (
	"errors"
	"fmt"
	"go/ast"
	"go/parser"
	"go/token"
	"go/types"
	"io/fs"
	"os"
	"os/exec"
	"path"
	"path/filepath"
	"regexp"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"testing"
)

// elsewhere marks a place in the code that writes outside the state, config and log folders.
const elsewhere = "elsewhere"

// connectorWrites is what each place in the connector's code that makes a file or folder
// writes, by that call as the source has it: paths in the state folder, or the config
// folder's or a Mac's app logs' (see configFile and appLog). A call that isn't here fails
// TestPurgeKnowsWhatTheConnectorWrites: add its file to the lists in uninstall.sh and
// uninstall.ps1, which delete nothing else, and then here.
var connectorWrites = map[string][]string{
	"backups_darwin.go: jsonfile.MkdirPrivate(dir)":                                              {"copies/"},
	"backups_other.go: jsonfile.MkdirPrivate(dir)":                                               {"copies/"},
	`backups_other.go: jsonfile.WriteFile(filepath.Join(dir, "CACHEDIR.TAG"))`:                   {"copies/CACHEDIR.TAG"},
	"cmd_new.go: os.Mkdir(missing[i])":                                                           {elsewhere},
	"cmd_new.go: os.Mkdir(dir)":                                                                  {elsewhere},
	"cmd_new.go: os.MkdirAll(target)":                                                            {elsewhere},
	"cmd_new.go: os.WriteFile(target)":                                                           {elsewhere},
	`cmd_new.go: os.WriteFile(filepath.Join(dir, "public", file))`:                               {elsewhere},
	"cmd_update.go: jsonfile.MkdirPrivate(p.state)":                                              {"./"},
	"cmd_update.go: os.WriteFile(off)":                                                           {"updates-off"},
	"config.go: jsonfile.MkdirPrivate(filepath.Dir(configPath))":                                 {"./"},
	"config.go: saveFile(path)":                                                                  {"config.json", "commands.json", "keep-warm.json", "unpublished.json"},
	`config.go: os.OpenFile(path + ".lock")`:                                                     {"config.json.lock"},
	"daemon.go: jsonfile.MkdirPrivate(stateDir)":                                                 {"./"},
	`daemon.go: os.OpenFile(filepath.Join(stateDir, "ovenlight.lock"))`:                          {"ovenlight.lock"},
	"daemon.go: os.MkdirAll(logs)":                                                               {"logs/"},
	"feedback.go: jsonfile.MkdirPrivate(feedbackDir(d.stateDir))":                                {"feedback/"},
	"feedback.go: d.root.WriteFile(name)":                                                        {"feedback/0123456789.png"},
	"internal/copies/copies.go: jsonfile.WriteFile(path)":                                        {"copies/coach/made"},
	"internal/copies/copies.go: writeFile(path)":                                                 {"copies/coach/bodies/0a1b"},
	"internal/copies/copies.go: writeMember(s.memberPath(m.UserID))":                             {"copies/coach/members/0a1b.json"},
	`internal/mailbox/ledger.go: os.Rename(path + ".damaged")`:                                   {"mailbox.json.damaged"},
	"internal/mailbox/ledger.go: jsonfile.Save(l.path)":                                          {"mailbox.json"},
	`internal/push/registry.go: os.Rename(path + ".damaged")`:                                    {"push.json.damaged"},
	"internal/push/registry.go: jsonfile.Save(r.path)":                                           {"push.json"},
	"internal/tsapi/credentials.go: jsonfile.Save(path)":                                         {"credentials.json"},
	"main.go: restartingFile(*logFile)":                                                          {"ovenlight.log"}, // on a Mac, in ~/Library/Logs
	"node.go: jsonfile.MkdirPrivate(n.dir)":                                                      {"nodes/coach/"},
	"node.go: restartingFile(path)":                                                              {"nodes/coach/backend.log"},
	"node.go: os.OpenFile(r.path)":                                                               {"ovenlight.log", "nodes/coach/backend.log", "logs/coach.log"},
	`node.go: os.Rename(r.path + ".1")`:                                                          {"ovenlight.log.1", "nodes/coach/backend.log.1", "logs/coach.log.1"},
	`pilot.go: os.Rename(p.path + ".damaged")`:                                                   {"pilot-light.json.damaged"},
	"pilot.go: jsonfile.Save(p.path)":                                                            {"pilot-light.json"},
	"pilot_counts.go: jsonfile.Save(c.path)":                                                     {"pilot-counts.json"},
	"setup.go: jsonfile.MkdirPrivate(stateDir)":                                                  {"./"},
	"setup.go: jsonfile.MkdirPrivate(dir)":                                                       {"policy-backups/"},
	"setup.go: jsonfile.WriteFile(path)":                                                         {"policy-backups/20261224T110203.000Z.hujson.pending"},
	"setup.go: os.Rename(path)":                                                                  {"policy-backups/20261224T110203.000Z.hujson"},
	"setup.go: os.Rename(replaced)":                                                              {"policy-backups/20261224T110203.000Z.hujson.replaced"},
	"sharing.go: saveSharing(sh.path)":                                                           {"sharing.json"},
	"sharing.go: saveSharing(groupsPath(sh.path))":                                               {"groups.json"},
	"supervise.go: os.MkdirAll(s.logDir)":                                                        {"logs/"},
	`supervise.go: restartingFile(filepath.Join(s.logDir, app.Slug + ".log"))`:                   {"logs/coach.log"},
	"supervise.go: os.OpenFile(path)":                                                            {"logs/coach.pid"},
	"swap.go: jsonfile.Save(path)":                                                               {"update-trial.json"},
	"swap_other.go: os.Link(prev)":                                                               {"bin/ovenlight.prev"},
	"swap_other.go: os.Rename(installed)":                                                        {"bin/ovenlight"},
	"trial.go: os.OpenFile(os.Args[i + 1])":                                                      {"ovenlight.log"},
	`trial.go: os.OpenFile(filepath.Join(filepath.Dir(os.Args[i + 1]), "ovenlight.stderr.log"))`: {"ovenlight.stderr.log"},
	"trial.go: jsonfile.Save(path)":                                                              {"update-trial.json"},
	"trial.go: jsonfile.Save(filepath.Join(t.dir, updateTrialFile))":                             {"update-trial.json"},
	"trial.go: jsonfile.Save(filepath.Join(dir, updateStateFile))":                               {"update.json"},
	"update.go: createNew(path)":                                                                 {"bin/ovenlight.download"},
	"update.go: createNew(out)":                                                                  {"bin/ovenlight.next"},
	"update.go: os.OpenFile(path)":                                                               {"bin/ovenlight.download", "bin/ovenlight.next"},
	`updater.go: os.Rename(path + ".bad")`:                                                       {"update.json.bad"},
	"updater.go: os.Rename(script)":                                                              {elsewhere}, // the uninstall script
	"updater.go: jsonfile.Save(filepath.Join(u.d.stateDir, updateStateFile))":                    {"update.json"},
}

// alsoWritten is what the folders hold that no call above names: the control socket,
// Tailscale's files in a node's folder, and what the install scripts put in bin.
var alsoWritten = []string{"ovenlight.sock", "nodes/coach/tailscaled.state", "nodes/coach/certs/coach.tail1234.ts.net.crt", "nodes/recipes/certs/recipes.tail1234.ts.net.crt", "nodes/recipes/certs/recipes.tail1234.ts.net.key", "nodes/recipes/certs/recipes.tail1234.ts.net.key.tmp123", "nodes/recipes/certs/acme-account.key.pem", "bin/ovenlight.new"}

// configFile is whether a file the connector writes is in the config folder, which on
// Windows is the state folder.
func configFile(name string) bool {
	return regexp.MustCompile(`^\.?(config|credentials|commands|keep-warm|unpublished)\.json`).MatchString(name)
}

// written is every path the connector writes on goos, one ending in / a folder, with what a
// save cut short leaves beside each file it saves.
func written(goos string) []string {
	names := slices.Clone(alsoWritten)
	for call, paths := range connectorWrites {
		if paths[0] == elsewhere || goos == "darwin" && strings.HasPrefix(call, "backups_other.go") {
			continue
		}
		names = append(names, paths...)
		if regexp.MustCompile(`: (jsonfile\.(Save|WriteFile)|save\w+|write\w+)\(`).MatchString(call) {
			for _, p := range paths {
				names = append(names, path.Join(path.Dir(p), "."+path.Base(p)+"-123"))
			}
		}
	}
	if goos == "windows" {
		for i, name := range names {
			if n, ok := strings.CutPrefix(name, "bin/ovenlight"); ok && n != ".download" {
				names[i] += ".exe"
			}
		}
		names = append(names, "bin/ovenlight.old-1.exe", "bin/LICENSE", "bin/NOTICE", "bin/THIRD_PARTY_NOTICES.txt")
	}
	slices.Sort(names)
	return slices.Compact(names)
}

// writeAll writes everything the connector writes on Windows, which keeps it in one folder,
// in dir.
func writeAll(t *testing.T, dir string) {
	t.Helper()
	for _, name := range written("windows") {
		plant(t, filepath.Join(dir, name), strings.HasSuffix(name, "/"))
	}
}

// otherFiles are files of the person's that no uninstall may delete, wherever they are.
var otherFiles = []string{"apps/recipes/data/app.db", "bin/deploy", "config.yaml", "feedback/photo.png", "logs/notes.txt", "nodes/garden/app.db", "nodes/photos/certs/mine.crt", "nodes/photos/certs/mine.key", "server.json"}

func writeOthers(t *testing.T, dir string) {
	t.Helper()
	for _, name := range otherFiles {
		plant(t, filepath.Join(dir, name), false)
	}
}

func plant(t *testing.T, path string, folder bool) {
	t.Helper()
	dir := path
	if !folder {
		dir = filepath.Dir(path)
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	if !folder {
		if err := os.WriteFile(path, []byte("x"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
}

// filesIn lists the files under dir, with slashes, none when it isn't there.
func filesIn(t *testing.T, dir string) (names []string) {
	t.Helper()
	err := filepath.WalkDir(dir, func(p string, e fs.DirEntry, err error) error {
		if err != nil || e.IsDir() {
			return err
		}
		rel, err := filepath.Rel(dir, p)
		names = append(names, filepath.ToSlash(rel))
		return err
	})
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		t.Fatal(err)
	}
	return names
}

// The uninstall scripts' --purge deletes only the names they list, so each file the
// connector starts to write has to be in both lists, or --purge leaves it behind. This
// reads the connector's code for each call that makes a file and for each name it puts in
// the state folder, and checks uninstall.ps1's lists by their patterns. uninstall.sh's are
// run (see TestUninstallPurgesOnlyWhatTheConnectorWrites).
func TestPurgeKnowsWhatTheConnectorWrites(t *testing.T) {
	first := map[string]bool{} // the names at the top of the folder
	for _, name := range written("linux") {
		name, _, _ = strings.Cut(name, "/")
		first[name] = true
	}
	files, err := filepath.Glob("*.go")
	if err != nil {
		t.Fatal(err)
	}
	inner, err := filepath.Glob("internal/*/*.go")
	if err != nil {
		t.Fatal(err)
	}
	makes := regexp.MustCompile(`^(os|jsonfile|(\w+\.)*root)\.(Save|WriteFile|MkdirPrivate|Mkdir|MkdirAll|MkdirTemp|Create|CreateTemp|OpenFile|Rename|Link|Symlink)$|^(saveFile|saveSharing|writeFile|writeMember|createNew)$`)
	inState := regexp.MustCompile(`(?i)(^|\.)state(dir)?$|^t\.dir$|^filepath\.Dir\((configPath|sharingPath)\)$`)
	fset, seen, parsed, consts := token.NewFileSet(), map[string]bool{}, map[string]*ast.File{}, map[string]string{}
	for _, name := range append(files, inner...) {
		if name = filepath.ToSlash(name); strings.HasSuffix(name, "_test.go") || strings.HasPrefix(name, "internal/jsonfile/") {
			continue
		}
		f, err := parser.ParseFile(fset, name, nil, parser.SkipObjectResolution)
		if err != nil {
			t.Fatal(err)
		}
		parsed[name] = f
		ast.Inspect(f, func(n ast.Node) bool {
			if spec, ok := n.(*ast.ValueSpec); ok && len(spec.Names) == len(spec.Values) {
				for i, v := range spec.Values {
					if lit, ok := v.(*ast.BasicLit); ok && lit.Kind == token.STRING {
						consts[spec.Names[i].Name], _ = strconv.Unquote(lit.Value)
					}
				}
			}
			return true
		})
	}
	makesFile := func(name, call string, n ast.Node) {
		if seen[name+": "+call] = true; connectorWrites[name+": "+call] == nil {
			t.Errorf("%s makes a file or folder that uninstall.sh and uninstall.ps1 may not delete: add its name to their lists, then %q to connectorWrites", fset.Position(n.Pos()), name+": "+call)
		}
	}
	for name, f := range parsed {
		ast.Inspect(f, func(n ast.Node) bool {
			switch n := n.(type) {
			case *ast.CompositeLit:
				if n.Type == nil || types.ExprString(n.Type) != "restartingFile" {
					break
				}
				for _, e := range n.Elts {
					if kv, ok := e.(*ast.KeyValueExpr); ok && types.ExprString(kv.Key) == "path" {
						makesFile(name, "restartingFile("+types.ExprString(kv.Value)+")", n)
					}
				}
			case *ast.CallExpr:
				fun := types.ExprString(n.Fun)
				if makes.MatchString(fun) && len(n.Args) > 0 {
					to := n.Args[0]
					if strings.HasSuffix(fun, ".Rename") || strings.HasSuffix(fun, "ink") {
						to = n.Args[1]
					}
					if !strings.HasSuffix(fun, ".OpenFile") || strings.Contains(types.ExprString(n.Args[1]), "O_CREATE") {
						makesFile(name, fun+"("+types.ExprString(to)+")", n)
					}
				}
				at := -1
				if fun == "filepath.Join" && len(n.Args) > 1 && inState.MatchString(types.ExprString(n.Args[0])) || fun == "besideConfig" {
					at = 1
				}
				if at < 0 {
					break
				}
				file := consts[types.ExprString(n.Args[at])]
				if lit, ok := n.Args[at].(*ast.BasicLit); ok {
					file, _ = strconv.Unquote(lit.Value)
				}
				if file != "" && !first[file] {
					t.Errorf("%s puts %q in the connector's folders, which uninstall.sh and uninstall.ps1 may not delete: add it to their lists, then to connectorWrites or alsoWritten", fset.Position(n.Pos()), file)
				}
			}
			return true
		})
	}
	for call := range connectorWrites {
		if !seen[call] {
			t.Errorf("no code makes %s any more: take it out of connectorWrites, and keep its file in the scripts' lists for the installs that have it", call)
		}
	}

	b, err := os.ReadFile("uninstall.ps1")
	if err != nil {
		t.Fatal(err)
	}
	list := func(name string) (patterns []string) {
		found := regexp.MustCompile(`(?m)^\$` + name + ` = ((?:'[^']*',?\s*)+)$`).FindStringSubmatch(strings.ReplaceAll(string(b), "\r\n", "\n"))
		if found == nil {
			t.Fatalf("uninstall.ps1 has no list $%s", name)
		}
		for _, quoted := range regexp.MustCompile(`'([^']*)'`).FindAllStringSubmatch(found[1], -1) {
			patterns = append(patterns, quoted[1])
		}
		return patterns
	}
	lists := map[string][]string{".": list("stateNames"), "bin": list("binNames"), "logs": list("appLogs"), "policy-backups": list("backups"), "feedback": list("screenshots")}
	for _, file := range list("savedFiles") {
		lists["."] = append(lists["."], file, file+".lock", file+".damaged", file+".bad", "."+file+"-*")
	}
	for _, name := range written("windows") {
		dir, _, _ := strings.Cut(name, "/")
		if strings.HasSuffix(name, "/") || dir == "nodes" || dir == "copies" {
			continue // the Windows run has these
		}
		if !slices.ContainsFunc(lists[path.Dir(name)], func(p string) bool { ok, _ := path.Match(p, path.Base(name)); return ok }) {
			t.Errorf("uninstall.ps1's lists lack %s", name)
		}
	}
}

// uninstall.sh --purge deletes everything the connector writes and nothing else, in its
// folders or in those that links at their names lead to. It names each folder first, then
// removes it if that leaves it empty, and the link. What it can't open or delete it names,
// with what may still be there.
func TestUninstallPurgesOnlyWhatTheConnectorWrites(t *testing.T) {
	if _, err := exec.LookPath("bash"); err != nil || runtime.GOOS == "windows" {
		t.Skip("needs bash, and a Mac or Linux")
	}
	const secrets = "It may still hold your access token and your apps' logins.\n"
	for _, goos := range []string{"darwin", "linux"} {
		for _, tc := range []string{"no links", "links", "links to one folder", "other files", "links to other files", "links nowhere", "a link to a folder it can't change"} {
			t.Run(goos+"/"+tc, func(t *testing.T) {
				root, err := filepath.EvalSymlinks(t.TempDir())
				if err != nil {
					t.Fatal(err)
				}
				home, stubs := filepath.Join(root, "a home"), filepath.Join(root, "stubs")
				state, config := filepath.Join(home, ".local/state/ovenlight"), filepath.Join(home, ".config/ovenlight")
				logs, uname := filepath.Join(state, "logs"), "Linux"
				if goos == "darwin" {
					state, logs, uname = filepath.Join(home, "Library/Application Support/ovenlight"), filepath.Join(home, "Library/Logs/ovenlight"), "Darwin"
				}
				toState, toConfig := state, config
				if strings.Contains(tc, "link") && tc != "no links" {
					toState, toConfig = filepath.Join(root, "my disk/state"), filepath.Join(root, "my disk/config")
					if tc == "links to one folder" {
						toConfig = toState
					}
					for link, to := range map[string]string{state: toState, config: toConfig} {
						if err := errors.Join(os.MkdirAll(filepath.Dir(link), 0o700), os.Symlink(to, link)); err != nil {
							t.Fatal(err)
						}
					}
				}
				nowhere := tc == "links nowhere"
				if !nowhere {
					for _, name := range written(goos) {
						dir := toState
						if configFile(name) {
							dir = toConfig
						} else if goos == "darwin" && strings.HasPrefix(name, "logs/") {
							dir, name = filepath.Dir(logs), strings.Replace(name, "logs/", "ovenlight/", 1)
						} else if goos == "darwin" && strings.HasPrefix(name, "ovenlight.") && strings.Contains(name, ".log") {
							dir = filepath.Dir(logs)
						}
						plant(t, filepath.Join(dir, name), strings.HasSuffix(name, "/"))
					}
				}
				others := strings.HasSuffix(tc, "other files")
				if others {
					writeOthers(t, toState)
					writeOthers(t, toConfig)
					// A link at a name of the connector's own is deleted, and not what it leads to.
					away := filepath.Join(root, "away/app.db")
					plant(t, away, false)
					for _, link := range []string{filepath.Join(toConfig, "keep-warm.json"), filepath.Join(toState, "nodes/coach/away")} {
						os.Remove(link)
						if err := os.Symlink(filepath.Dir(away), link); err != nil {
							t.Fatal(err)
						}
					}
				}
				locked := tc == "a link to a folder it can't change"
				if locked {
					if os.Geteuid() == 0 {
						t.Skip("root can change any folder")
					}
					if err := os.Chmod(toState, 0o500); err != nil {
						t.Fatal(err)
					}
					t.Cleanup(func() { os.Chmod(toState, 0o700) })
				}
				if err := os.MkdirAll(stubs, 0o700); err != nil {
					t.Fatal(err)
				}
				writeExec(t, filepath.Join(stubs, "uname"), "#!/bin/sh\necho "+uname+"\n")
				writeExec(t, filepath.Join(stubs, "launchctl"), "#!/bin/sh\n[ \"$1\" = print ] && exit 113\nexit 0\n")
				writeExec(t, filepath.Join(stubs, "systemctl"), "#!/bin/sh\nexit 0\n")
				stubID(t, stubs, "1000")
				cmd := exec.Command("bash", "uninstall.sh", "--purge")
				cmd.Env = []string{"HOME=" + home, "PATH=" + stubs + ":/usr/bin:/bin", "LANG=C"}
				b, err := cmd.CombinedOutput()
				out := string(b)
				if err != nil {
					t.Fatalf("%v\n%s", err, out)
				}
				for _, link := range []string{state, config} {
					if info, err := os.Lstat(link); err == nil && (!others || info.Mode()&fs.ModeSymlink != 0) {
						t.Errorf("%s is still there\n%s", link, out)
					}
				}
				var want []string
				if others {
					want = otherFiles
					if got := filesIn(t, filepath.Join(root, "away")); len(got) != 1 {
						t.Errorf("what a link inside led to was deleted\n%s", out)
					}
				}
				for _, dir := range []string{toState, toConfig} {
					via := ""
					if link := map[string]string{toConfig: config, toState: state}[dir]; link != dir {
						via = ", which " + link + " leads to"
					}
					if nowhere {
						if !strings.Contains(out, "\ncouldn't open "+dir+via+", so nothing in it was deleted. "+secrets) {
							t.Errorf("it doesn't name %s as not opened\n%s", dir, out)
						}
						continue
					}
					if first := strings.Index(out, "\ndeleting what the connector keeps in "+dir+via+"\n"); first < 0 && tc != "links to one folder" {
						t.Errorf("it doesn't name %s first\n%s", dir, out)
					}
					if locked && dir == toState {
						if !strings.Contains(out, "\ncouldn't delete all of it, so "+dir+" stays. "+secrets) {
							t.Errorf("it doesn't name %s as staying\n%s", dir, out)
						}
						continue
					}
					if got := filesIn(t, dir); !slices.Equal(got, want) {
						t.Errorf("%s holds %q, want %q\n%s", dir, got, want, out)
					}
					if _, err := os.Stat(dir); (err == nil) != others {
						t.Errorf("%s is there: %v\n%s", dir, err == nil, out)
					}
					if said := strings.Contains(out, "\nother files stay in "+dir+": the connector didn't write them\n"); said != others && tc != "links to one folder" {
						t.Errorf("it says other files stay in %s: %v\n%s", dir, said, out)
					}
				}
				if got := filesIn(t, filepath.Join(home, "Library/Logs")); len(got) != 0 {
					t.Errorf("the logs stay: %q\n%s", got, out)
				}
				if all := strings.Contains(out, "\ndeleted node state, config, "); all == (nowhere || locked) {
					t.Errorf("it says it deleted everything: %v\n%s", all, out)
				}
			})
		}
	}
}

// A link in place of a folder that holds what the connector wrote stays, with what it leads
// to. uninstall.sh names it, with what it may still hold, and doesn't say that this is gone.
// The rest goes.
func TestUninstallNamesTheLinksThatStay(t *testing.T) {
	if _, err := exec.LookPath("bash"); err != nil || runtime.GOOS == "windows" {
		t.Skip("needs bash, and a Mac or Linux")
	}
	for _, tc := range []struct{ link, holds string }{
		{"nodes", "your apps' logins"}, {"nodes/coach", "your apps' logins"}, {"copies", "the Keep Warm copies"}, {"copies/coach", "the Keep Warm copies"},
		{"copies/coach/bodies", "the Keep Warm copies"}, {"copies/coach/members", "the Keep Warm copies"}, {"nodes/coach/certs", "your apps' certificates"}, {"nodes/recipes/certs", "your apps' certificates"},
		{"logs", "your apps' logs"}, {"policy-backups", "your policy backups"}, {"feedback", "your feedback screenshots"},
	} {
		for _, purge := range []bool{false, true} {
			t.Run(fmt.Sprintf("%s, purge %v", tc.link, purge), func(t *testing.T) {
				root, err := filepath.EvalSymlinks(t.TempDir())
				if err != nil {
					t.Fatal(err)
				}
				home, stubs, away := filepath.Join(root, "a home"), filepath.Join(root, "stubs"), filepath.Join(root, "away")
				state := filepath.Join(home, ".local/state/ovenlight")
				for _, name := range written("linux") {
					if !configFile(name) {
						plant(t, filepath.Join(state, name), strings.HasSuffix(name, "/"))
					}
				}
				link := filepath.Join(state, tc.link)
				if err := errors.Join(os.Rename(link, away), os.Symlink(away, link)); err != nil {
					t.Fatal(err)
				}
				before := filesIn(t, away)
				writeExec(t, filepath.Join(stubs, "uname"), "#!/bin/sh\necho Linux\n")
				writeExec(t, filepath.Join(stubs, "systemctl"), "#!/bin/sh\nexit 0\n")
				stubID(t, stubs, "1000")
				args := []string{"uninstall.sh"}
				if purge {
					args = append(args, "--purge")
				}
				cmd := exec.Command("bash", args...)
				cmd.Env = []string{"HOME=" + home, "PATH=" + stubs + ":/usr/bin:/bin", "LANG=C"}
				b, err := cmd.CombinedOutput()
				out := "\n" + string(b)
				if err != nil {
					t.Fatalf("%v%s", err, out)
				}
				if after := filesIn(t, away); len(before) == 0 || !slices.Equal(after, before) {
					t.Errorf("what the link leads to held %q, now %q\n%s", before, after, out)
				}
				copies := strings.HasPrefix(tc.link, "copies")
				named := 1
				if !purge && !copies {
					named = 0 // all but the copies stay anyway
				}
				if got := strings.Count(out, "\n"+link+" is a link to another folder, so nothing in it was deleted. It may still hold "+tc.holds+". To finish, delete them yourself.\n"); got != named {
					t.Errorf("it names the link %d times, want %d\n%s", got, named, out)
				}
				if said := strings.Contains(out, "and the Keep Warm copies\n"); said == copies {
					t.Errorf("it says it removed the copies: %v\n%s", said, out)
				}
				if !purge {
					return
				}
				if got := filesIn(t, state); !slices.Equal(got, []string{tc.link}) {
					t.Errorf("the state folder holds %q, want only the link\n%s", got, out)
				}
				if strings.Contains(out, "\ndeleted node state, ") || strings.Contains(out, "\nother files stay in ") || strings.Contains(out, "\ncouldn't delete ") || !strings.Contains(out, "\ndeleted the connector's other data on this computer\n") {
					t.Errorf("it doesn't say that the rest is gone, and only that:\n%s", out)
				}
			})
		}
	}
}
