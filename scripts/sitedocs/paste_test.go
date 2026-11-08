package main

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"testing"

	"github.com/yuin/goldmark/ast"
	"github.com/yuin/goldmark/text"
)

var (
	placeholder = regexp.MustCompile(`<[A-Za-z][A-Za-z0-9 _.:/-]*>`)
	heredoc     = regexp.MustCompile(`<<-?\s*['"]?([A-Za-z_]+)['"]?`)
	sudo        = regexp.MustCompile(`(^|[|&;(]\s*)sudo\b`)
	sshCommand  = regexp.MustCompile(`\bssh((?:\s+-\S+)*)\s+\S+\s+['"]`)
	signIn      = regexp.MustCompile(`\b(codex|claude) login\b|^/login\b|\btailscale up\b`)
)

// pasteProblems lists what breaks when a shell block is pasted into a terminal, by the
// block's line numbers from first: a comment line (zsh doesn't take # as a comment when
// typed), a <placeholder>, and any command after one that reads the terminal (sudo's
// password, ssh without -n, a sign-in that waits), which that one would eat. A command
// continued onto more lines counts as one, so a single && chain pastes whole.
func pasteProblems(block []string, lang string, first int) []string {
	var problems []string
	type command struct{ line, lines int }
	var cmds []command
	var cur []string
	end := ""
	for i, l := range block {
		t := strings.TrimSpace(l)
		if end != "" { // a heredoc's body is the file it writes
			if t == end {
				end = ""
			}
			cur = append(cur, "")
			continue
		}
		if lang == "sh" && strings.HasPrefix(t, "#") {
			problems = append(problems, fmt.Sprintf("%d: a comment line", first+i))
		}
		if m := placeholder.FindString(t); m != "" {
			problems = append(problems, fmt.Sprintf("%d: the placeholder %s", first+i, m))
		}
		cur = append(cur, t)
		if m := heredoc.FindStringSubmatch(t); m != nil {
			end = m[1]
			continue
		}
		if t == "" || strings.HasSuffix(t, `\`) || strings.HasSuffix(t, "&&") || strings.HasSuffix(t, "||") ||
			strings.HasSuffix(t, "|") || openQuote(strings.Join(cur, "\n")) {
			continue
		}
		cmds = append(cmds, command{i + 1 - len(cur), len(cur)})
		cur = nil
	}
	if len(cur) > 0 {
		cmds = append(cmds, command{len(block) - len(cur), len(cur)})
	}
	for _, c := range cmds[:max(len(cmds)-1, 0)] {
		for _, l := range block[c.line : c.line+c.lines] {
			why := ""
			switch m := sshCommand.FindStringSubmatch(l); {
			case sudo.MatchString(l):
				why = "sudo, whose password prompt eats the lines after it"
			case m != nil && !slices.Contains(strings.Fields(m[1]), "-n"):
				why = "ssh without -n, which reads the lines after it"
			case signIn.MatchString(l):
				why = "a sign-in that waits on the terminal, with lines after it"
			}
			if why != "" {
				problems = append(problems, fmt.Sprintf("%d: %s", first+c.line, why))
				break
			}
		}
	}
	return problems
}

// openQuote reports whether s ends inside a quoted string.
func openQuote(s string) bool {
	var q rune
	for _, r := range s {
		switch {
		case q == 0 && (r == '\'' || r == '"'):
			q = r
		case r == q:
			q = 0
		}
	}
	return q != 0
}

func TestPasteProblems(t *testing.T) {
	for block, want := range map[string]int{
		"# set up\nls":                     1,
		"ovenlight check <slug>":           1,
		"sudo apt-get update\nls":          1,
		"curl x | sudo bash\nls":           1,
		"ssh pi@oven 'mkdir a'\nls":        1,
		"codex login --device-auth\ncodex": 1,
		"tailscale up\nls":                 1,
		"sudo -v":                          0,
		"sudo a &&\n  sudo b &&\n  ls":     0,
		"ls\nsudo apt-get update":          0,
		"ssh -n pi@oven 'mkdir a'\nls":     0,
		"echo \"it's\"\nsudo a\nls":        1,
		"cat > f <<'EOF'\n# conf\nEOF\nls": 0,
		"ssh pi@oven 'one\n  two'\nls":     1,
		"printf '%s\\n' a \\\n  b\ncodex":  0,
	} {
		if got := pasteProblems(strings.Split(block, "\n"), "sh", 1); len(got) != want {
			t.Errorf("%q: %q, want %d problems", block, got, want)
		}
	}
}

// Every shell block in the docs and the README pastes into a terminal and runs as it is.
func TestShellBlocksPaste(t *testing.T) {
	files, err := filepath.Glob(filepath.Join(root, "docs", "*.md"))
	if err != nil {
		t.Fatal(err)
	}
	for _, f := range append(files, filepath.Join(root, "README.md")) {
		src, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		ast.Walk(md.Parser().Parse(text.NewReader(src)), func(n ast.Node, entering bool) (ast.WalkStatus, error) {
			b, ok := n.(*ast.FencedCodeBlock)
			if lang := ""; entering && ok && b.Lines().Len() > 0 {
				if lang = string(b.Language(src)); lang == "sh" || lang == "powershell" {
					var lines []string
					for i := range b.Lines().Len() {
						seg := b.Lines().At(i)
						lines = append(lines, string(seg.Value(src)))
					}
					first := bytes.Count(src[:b.Lines().At(0).Start], []byte("\n")) + 1
					for _, p := range pasteProblems(lines, lang, first) {
						t.Errorf("%s:%s", strings.TrimPrefix(filepath.ToSlash(f), root+"/"), p)
					}
				}
			}
			return ast.WalkContinue, nil
		})
	}
}
