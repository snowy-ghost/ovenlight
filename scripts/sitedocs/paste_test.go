package main

import (
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"

	"github.com/yuin/goldmark/ast"
	"github.com/yuin/goldmark/text"
)

// command is where a command starts: a line or a separator, then any variables set for
// it and the words that run what follows.
const command = `(?:^|[|&;(]\s*)(?:(?:\w+=\S*|time|env|exec|nohup)\s+)*`

var (
	shells      = map[string]bool{"sh": true, "bash": true, "zsh": true, "shell": true, "console": true, "powershell": true}
	placeholder = regexp.MustCompile(`<[A-Za-z][A-Za-z0-9 _.:/-]*>`)
	heredoc     = regexp.MustCompile(`(^|[^<])<<-?\s*['"]?([A-Za-z_][A-Za-z0-9_]*)['"]?`)
	sudo        = regexp.MustCompile(command + `sudo\b`)
	ssh         = regexp.MustCompile(command + `ssh\s+(.*)`)
	signIn      = regexp.MustCompile(`\b(codex|claude) login\b|^/login\b|\btailscale up\b`)
)

// shellBlockProblems lists, by line, what breaks when a shell block in a Markdown file
// is pasted into a terminal (see pasteProblems).
func shellBlockProblems(src []byte) []string {
	var problems []string
	ast.Walk(md.Parser().Parse(text.NewReader(src)), func(n ast.Node, entering bool) (ast.WalkStatus, error) {
		if b, ok := n.(*ast.FencedCodeBlock); entering && ok && b.Lines().Len() > 0 && shells[string(b.Language(src))] {
			var lines []string
			for i := range b.Lines().Len() {
				seg := b.Lines().At(i)
				lines = append(lines, string(seg.Value(src)))
			}
			first := bytes.Count(src[:b.Lines().At(0).Start], []byte("\n")) + 1
			problems = append(problems, pasteProblems(lines, string(b.Language(src)), first)...)
		}
		return ast.WalkContinue, nil
	})
	return problems
}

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
		if end != "" { // a heredoc's body is the file it writes, and its delimiter ends the command
			if cur = append(cur, ""); t == end {
				cmds, cur, end = append(cmds, command{i + 1 - len(cur), len(cur)}), nil, ""
			}
			continue
		}
		if t == "" && len(cur) == 0 {
			continue
		}
		if lang != "powershell" && strings.HasPrefix(t, "#") {
			problems = append(problems, fmt.Sprintf("%d: a comment line", first+i))
		}
		if m := placeholder.FindString(t); m != "" {
			problems = append(problems, fmt.Sprintf("%d: the placeholder %s", first+i, m))
		}
		cur = append(cur, t)
		if m := heredoc.FindStringSubmatch(t); m != nil {
			end = m[2]
			continue
		}
		if t == "" || strings.HasSuffix(t, `\`) || strings.HasSuffix(t, "&&") || strings.HasSuffix(t, "||") ||
			strings.HasSuffix(t, "|") || openQuote(strings.Join(cur, "\n"), lang != "powershell") {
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
			switch l = strings.TrimSpace(l); {
			case sudo.MatchString(l):
				why = "sudo, whose password prompt eats the lines after it"
			case sshReadsInput(l):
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

// sshReadsInput reports whether line runs a command over ssh without -n, which reads
// what's pasted after it.
func sshReadsInput(line string) bool {
	m := ssh.FindStringSubmatch(line)
	if m == nil {
		return false
	}
	f, n := strings.Fields(m[1]), false
	for len(f) > 0 && strings.HasPrefix(f[0], "-") {
		flags := f[0][1:]
		f = f[1:]
		for j, r := range flags {
			n = n || r == 'n'
			if strings.ContainsRune("BbcDEeFIiJLlmOoPpQRSWw", r) { // takes a value
				if j == len(flags)-1 && len(f) > 0 {
					f = f[1:]
				}
				break
			}
		}
	}
	return !n && len(f) > 1 // a host, then a command
}

// openQuote reports whether s ends inside a quoted string, with backslash an escape
// character or, as in PowerShell, not.
func openQuote(s string, backslash bool) bool {
	var q rune
	escaped := false
	for _, r := range s {
		switch {
		case escaped:
			escaped = false
		case backslash && r == '\\' && q != '\'':
			escaped = true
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
		"# set up\nls":                          1,
		"ovenlight check <slug>":                1,
		"sudo apt-get update\nls":               1,
		"curl x | sudo bash\nls":                1,
		"ssh pi@oven 'mkdir a'\nls":             1,
		"ssh pi@oven mkdir a\nls":               1,
		"ssh -p 22 -o X=Y -i key pi@oven a\nls": 1,
		"X=1 ssh h 'ls'\nls":                    1,
		"time ssh h ls\nls":                     1,
		"codex login --device-auth\ncodex":      1,
		"tailscale up\nls":                      1,
		"sudo -v":                               0,
		"sudo a &&\n  sudo b &&\n  ls":          0,
		"ls\nsudo apt-get update":               0,
		"ls\nsudo apt-get update\n\n":           0,
		"ssh -n pi@oven 'mkdir a'\nls":          0,
		"ssh -tn pi@oven 'mkdir a'\nls":         0,
		"ssh -p 22 pi@oven\nls":                 0,
		"echo \"it's\"\nsudo a\nls":             1,
		"echo don\\'t\nsudo a\nls":              1,
		"cat > f <<'EOF'\n# conf\nEOF\nls":      0,
		"sudo tee f <<'EOF1'\nx\nEOF1\nls":      1,
		"sudo tee f <<< x\nls":                  1,
		"ssh pi@oven 'one\n  two'\nls":          1,
		"printf '%s\\n' a \\\n  b\ncodex":       0,
	} {
		if got := pasteProblems(strings.Split(block, "\n"), "sh", 1); len(got) != want {
			t.Errorf("%q: %q, want %d problems", block, got, want)
		}
	}
	// PowerShell takes a backslash as it is, so the quote ends and the sign-in has a line after it.
	if got := shellBlockProblems([]byte("```powershell\ncd \"C:\\x\\\"\ntailscale up\nls\n```\n")); len(got) != 1 {
		t.Errorf("powershell: %q", got)
	}
	for _, lang := range []string{"bash", "zsh", "shell", "console"} {
		if got := shellBlockProblems([]byte("```" + lang + "\nsudo a\nls\n```\n")); len(got) != 1 {
			t.Errorf("%s: %q", lang, got)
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
		for _, p := range shellBlockProblems(src) {
			t.Errorf("%s:%s", strings.TrimPrefix(filepath.ToSlash(f), root+"/"), p)
		}
	}
}
