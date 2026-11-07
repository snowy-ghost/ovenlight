package policy

import (
	"bytes"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	"github.com/tailscale/hujson"
)

// Whatever policy the tailnet holds, planning the change doesn't fail badly, and a plan
// applied is one planning leaves alone.
func FuzzPlan(f *testing.F) {
	seeds, _ := filepath.Glob("testdata/*.hujson")
	for _, s := range seeds {
		if data, err := os.ReadFile(s); err == nil {
			f.Add(data)
		}
	}
	f.Add([]byte(`{"acls": [{"action": "accept", "src": ["*"], "dst": ["*:*"]}]}`))
	// The allow-all rule with something Ovenlight doesn't write beside it (isAllowAll).
	f.Add([]byte(`{"acls": [{"action": "accept", "src": ["*"], "dst": ["*:*"], "srcPosture": ["posture:latest"]}]}`))
	f.Add([]byte(`{"grants": [{"src": ["*"], "dst": ["*"], "ip": ["*"], "app": {"tailscale.com/cap/drive": [{"shares": ["*"], "access": "rw"}]}}]}`))
	f.Add([]byte(`{"grants": [{"src": ["*"], "dst": ["*"], "ip": ["*"]}], "acls": [{"action": "accept", "src": ["*"], "dst": ["*:*"]}]}`))
	cfg := Config{Owner: "alex@example.com", Apps: []string{"coach"}}
	f.Fuzz(func(t *testing.T, current []byte) {
		planned, _, _, err := Plan(current, nil, cfg)
		if err != nil {
			return
		}
		again, _, _, err := Plan(planned, nil, cfg)
		if err != nil {
			t.Fatalf("planning its own plan failed: %v\n%s", err, planned)
		}
		if same, err := Equivalent(planned, again); err != nil || !same {
			t.Errorf("a plan applied changed again:\n%s\n---\n%s", planned, again)
		}
	})
}

// Removing any set of a list's elements leaves a list that parses to the original minus
// exactly those elements, and keeps every comment but those inside the removed elements
// and the "// Ovenlight:" line directly above one, in order. The edits only delete: those
// elements and lines, blanks, and one of the list's commas for each element, or one fewer
// when the list is emptied and had no trailing comma, which it keeps or goes on lacking.
func FuzzDeleteElements(f *testing.F) {
	// Each list in the golden inputs, with its first, last, every other or every element going.
	seeds, _ := filepath.Glob("testdata/*.hujson")
	for _, s := range seeds {
		data, err := os.ReadFile(s)
		if err != nil {
			continue
		}
		root, err := hujson.Parse(data)
		if err != nil {
			continue
		}
		for v := range root.All() {
			if n := listLen(v); n > 0 {
				for _, mask := range []uint64{1, 1 << (n - 1), 0x5555555555555555, 1<<n - 1} {
					f.Add(data[v.StartOffset:v.EndOffset], mask)
				}
			}
		}
	}
	// The removals beside an owner's comment that each needed a fix of their own.
	f.Add([]byte(`[{"src": ["autogroup:member"]}, /* coach for the kids */ {"src": ["tag:ovenlight-guest-coach"]}]`), uint64(0b10))
	f.Add([]byte(`[{"a": 1}, {"b": 2}, /*owner*/ {"c": 3}]`), uint64(0b110))
	f.Add([]byte("[\n\t\t{\"a\": 1},\n\t\t// Ovenlight: b\n\t\t{\"b\": 2}, // owner note\n\t\t// Ovenlight: c\n\t\t{\"c\": 3}/* end */\n\t]"), uint64(0b110))
	f.Add([]byte("[\n\t\t// Ovenlight: b\n\t\t{\"b\": 2}, // owner note\n\t\t// Ovenlight: c\n\t\t{\"c\": 3}\n\t]"), uint64(0b11))
	f.Add([]byte("[\n\t\t{\"a\": 1},\n\t\t// Ovenlight: b\n\t\t{\"b\": 2},\n\t\t// keep these together\n\t\t// Ovenlight: c\n\t\t{\"c\": 3},\n\t]"), uint64(0b110))
	f.Add([]byte("[\n\t1,\n\t2,\n]"), uint64(0b10))
	f.Add([]byte("{\n\t\t\"a\": 1,\n\t\t\"b\": 2,\n\t\t// the a goes above this line\n\t\t\"c\": 3\n\t}"), uint64(0b110))
	f.Fuzz(func(t *testing.T, src []byte, mask uint64) {
		v, err := hujson.Parse(src)
		if err != nil || listLen(&v) < 0 {
			return
		}
		del := map[int]bool{}
		var gone [][2]int // the removed elements' spans
		spans := listSpans(&v)
		for i, s := range spans {
			if mask>>(i%64)&1 == 1 {
				del[i] = true
				gone = append(gone, s)
			}
		}
		edits := newLayout(src, &v).deleteElements(&v, del)
		in := make([]byte, len(src)) // 'g' in what goes, 'k' in a kept element
		for i, s := range spans {
			for j := s[0]; j < s[1]; j++ {
				in[j] = "kg"[mask>>(i%64)&1]
			}
		}
		for _, c := range commentSpans(src) {
			for i := c[0]; i < c[1] && ovenlightLineAbove(src, c, gone); i++ {
				in[i] = 'g'
			}
		}
		commas := 0
		for _, e := range edits {
			for i := e.pos; i < e.pos+e.del; i++ {
				switch {
				case in[i] == 'g' || in[i] == 0 && isSpace(src[i]):
				case in[i] == 0 && src[i] == ',':
					commas++
				default:
					t.Fatalf("an edit deletes %q at %d of\n%s", src[i], i, src)
				}
			}
			if e.text != "" {
				t.Fatalf("an edit inserts %q into\n%s", e.text, src)
			}
		}
		trailing := len(spans) > 0 && src[skipExtra(src, spans[len(spans)-1][1])] == ','
		if want := len(del); commas != want && (want != len(spans) || trailing || commas != want-1) {
			t.Fatalf("the edits delete %d of the list's commas for %d elements of\n%s", commas, want, src)
		}
		got := applyEdits(src, edits)
		gv, err := hujson.Parse(got)
		if err != nil {
			t.Fatalf("the result doesn't parse: %v\n%s", err, got)
		}
		if left := listSpans(&gv); len(left) > 0 && (got[skipExtra(got, left[len(left)-1][1])] == ',') != trailing {
			t.Fatalf("the trailing comma changed from\n%s\nto\n%s", src, got)
		}

		want := v.Clone()
		switch c := want.Value.(type) {
		case *hujson.Array:
			c.Elements = keepUnmarked(c.Elements, del)
		case *hujson.Object:
			c.Members = keepUnmarked(c.Members, del)
		}
		want.Minimize()
		gv.Minimize()
		if !bytes.Equal(want.Pack(), gv.Pack()) {
			t.Fatalf("the result means\n%s\nnot\n%s\nfrom\n%s\ngot\n%s", gv.Pack(), want.Pack(), src, got)
		}

		var wantComments []string
		for _, c := range commentSpans(src) {
			inside := slices.ContainsFunc(gone, func(g [2]int) bool { return g[0] <= c[0] && c[1] <= g[1] })
			if !inside && !ovenlightLineAbove(src, c, gone) {
				wantComments = append(wantComments, string(src[c[0]:c[1]]))
			}
		}
		var gotComments []string
		for _, c := range commentSpans(got) {
			gotComments = append(gotComments, string(got[c[0]:c[1]]))
		}
		if !slices.Equal(gotComments, wantComments) {
			t.Fatalf("comments %q, want %q, from\n%s\ngot\n%s", gotComments, wantComments, src, got)
		}
	})
}

// listLen is the number of elements or members of an array or object, or -1.
func listLen(v *hujson.Value) int {
	switch c := v.Value.(type) {
	case *hujson.Array:
		return len(c.Elements)
	case *hujson.Object:
		return len(c.Members)
	}
	return -1
}

func listSpans(v *hujson.Value) [][2]int {
	var sp [][2]int
	switch c := v.Value.(type) {
	case *hujson.Array:
		for _, e := range c.Elements {
			sp = append(sp, [2]int{e.StartOffset, e.EndOffset})
		}
	case *hujson.Object:
		for _, m := range c.Members {
			sp = append(sp, [2]int{m.Name.StartOffset, m.Value.EndOffset})
		}
	}
	return sp
}

func keepUnmarked[T any](s []T, del map[int]bool) []T {
	var out []T
	for i, x := range s {
		if !del[i] {
			out = append(out, x)
		}
	}
	return out
}

// commentSpans finds the comments in HuJSON text that parses.
func commentSpans(b []byte) [][2]int {
	var out [][2]int
	for i := 0; i < len(b); i++ {
		switch {
		case b[i] == '"':
			for i++; b[i] != '"'; i++ {
				if b[i] == '\\' {
					i++
				}
			}
		case b[i] == '/' && b[i+1] == '/':
			j := bytes.IndexByte(b[i:], '\n')
			if j < 0 {
				j = len(b) - i
			}
			out = append(out, [2]int{i, i + j})
			i += j - 1
		case b[i] == '/' && b[i+1] == '*':
			j := bytes.Index(b[i+2:], []byte("*/")) + 4
			out = append(out, [2]int{i, i + j})
			i += j - 1
		}
	}
	return out
}

// ovenlightLineAbove reports whether comment c is an "// Ovenlight:" line of its own
// directly above a removed element.
func ovenlightLineAbove(b []byte, c [2]int, gone [][2]int) bool {
	if !bytes.HasPrefix(b[c[0]:], []byte("// Ovenlight:")) || strings.TrimLeft(string(b[bytes.LastIndexByte(b[:c[0]], '\n')+1:c[0]]), " \t\r") != "" {
		return false
	}
	next := c[1] + len(b[c[1]:]) - len(bytes.TrimLeft(b[c[1]:], " \t\r\n"))
	return strings.Count(string(b[c[1]:next]), "\n") == 1 && slices.ContainsFunc(gone, func(g [2]int) bool { return g[0] == next })
}
