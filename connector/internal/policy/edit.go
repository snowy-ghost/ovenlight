package policy

import (
	"bytes"
	"slices"
	"sort"
	"strconv"
	"strings"

	"github.com/tailscale/hujson"
)

// ---------- text edits ----------

type edit struct {
	pos, del int
	text     string
}

func applyEdits(src []byte, edits []edit) []byte {
	sort.SliceStable(edits, func(i, j int) bool { return edits[i].pos > edits[j].pos })
	out := slices.Clone(src)
	for _, e := range edits {
		out = slices.Concat(out[:e.pos], []byte(e.text), out[e.pos+e.del:])
	}
	return out
}

// item is one array element or object member to add, with an optional comment line.
type item struct {
	comment string
	text    string
}

// layout is how the file is written, so additions look like the rest of it.
type layout struct {
	src       []byte
	unit      string // one level of indentation
	multiline bool   // false for a policy written on one line
	trailing  bool   // lists end with a trailing comma
}

func newLayout(src []byte, root *hujson.Value) layout {
	obj, _ := root.Value.(*hujson.Object)
	// A policy on one line stays on one line; an empty one gets the usual layout.
	multiline := strings.Contains(strings.TrimSpace(string(src)), "\n") || obj == nil || len(obj.Members) == 0
	l := layout{src: src, unit: "\t", multiline: multiline, trailing: true}
	if obj != nil && len(obj.Members) > 0 {
		if ind, ok := lineIndent(src, obj.Members[0].Name.StartOffset); ok && ind != "" {
			l.unit = ind
		}
	}
	// Follow the file's own habit; a file without multi-line lists gets HuJSON's.
	with, without := 0, 0
	for v := range root.All() {
		var last *hujson.Value
		switch c := v.Value.(type) {
		case *hujson.Object:
			if len(c.Members) > 0 {
				last = &c.Members[len(c.Members)-1].Value
			}
		case *hujson.Array:
			if len(c.Elements) > 0 {
				last = &c.Elements[len(c.Elements)-1]
			}
		}
		if last == nil || !strings.Contains(string(src[v.StartOffset:v.EndOffset]), "\n") {
			continue
		}
		if j := skipExtra(src, last.EndOffset); j < len(src) && src[j] == ',' {
			with++
		} else {
			without++
		}
	}
	l.trailing = with > 0 || without == 0
	return l
}

// lines writes items one per line at indentation ind, each preceded by its comment,
// with commas between them and a trailing one when the file uses them.
func (l layout) lines(items []item, ind string, trailing bool) string {
	var b strings.Builder
	for i, it := range items {
		if it.comment != "" {
			b.WriteString("\n" + ind + it.comment)
		}
		b.WriteString("\n" + ind + it.text)
		if trailing || i < len(items)-1 {
			b.WriteString(",")
		}
	}
	return b.String()
}

// commentAbove writes comment on a line of its own above the value at start, at its
// indentation, as lines does for an item it adds. A value that shares its line, or a
// policy on one line, gets none, as inline writes no comments. Nor does a value with the
// comment already on the line directly above, as one narrowed, then put back by hand.
func (l layout) commentAbove(start int, comment string) []edit {
	ind, ownLine := lineIndent(l.src, start)
	if !ownLine || !l.multiline {
		return nil
	}
	above := strings.TrimSuffix(strings.TrimSuffix(string(l.src[:start-len(ind)]), "\n"), "\r")
	if strings.TrimSpace(above[strings.LastIndex(above, "\n")+1:]) == comment {
		return nil
	}
	return []edit{{pos: start, text: comment + "\n" + ind}}
}

func inline(items []item) string {
	texts := make([]string, len(items))
	for i, it := range items {
		t := strings.Join(strings.Fields(stripComments(it.text)), " ")
		texts[i] = strings.NewReplacer(", }", " }", ", ]", " ]").Replace(t)
	}
	return strings.Join(texts, ", ")
}

// tagOwnersMember and sectionMember are new top-level members, written for the
// indentation of the root object's members.
func (l layout) tagOwnersMember(entries []item) item {
	return item{
		comment: "// Ovenlight: tags for shared app nodes and the guests invited to them.",
		text:    `"tagOwners": {` + l.lines(entries, l.unit+l.unit, l.trailing) + "\n" + l.unit + "}",
	}
}

func (l layout) sectionMember(section string, rules []item) item {
	return item{text: strconv.Quote(section) + ": [" + l.lines(rules, l.unit+l.unit, l.trailing) + "\n" + l.unit + "]"}
}

// appendTo adds items after the last member or element of an object or array,
// matching its layout: one per line with the same indentation, or inline.
func (l layout) appendTo(v *hujson.Value, items []item) []edit {
	src := l.src
	var lastStart, lastEnd, count int
	switch c := v.Value.(type) {
	case *hujson.Array:
		count = len(c.Elements)
		if count > 0 {
			lastStart, lastEnd = c.Elements[count-1].StartOffset, c.Elements[count-1].EndOffset
		}
	case *hujson.Object:
		count = len(c.Members)
		if count > 0 {
			lastStart, lastEnd = c.Members[count-1].Name.StartOffset, c.Members[count-1].Value.EndOffset
		}
	}
	open, closing := v.StartOffset, v.EndOffset-1 // the bracket or brace bytes

	if count == 0 {
		inner := src[open+1 : closing]
		if !l.multiline {
			return []edit{{pos: open + 1, del: len(inner), text: inline(items)}}
		}
		parentIndent := lineLeadingBlanks(src, open)
		text := l.lines(items, parentIndent+l.unit, l.trailing)
		if len(strings.TrimSpace(string(inner))) == 0 {
			return []edit{{pos: open + 1, del: len(inner), text: text + "\n" + parentIndent}}
		}
		// Keep comments already inside the empty list: add the items after them.
		end := closing
		for end > open+1 && isSpace(src[end-1]) {
			end--
		}
		return []edit{{pos: end, text: text}}
	}

	j := skipExtra(src, lastEnd)
	hadComma := j < len(src) && src[j] == ','
	at := lastEnd
	if hadComma {
		at = j + 1
	}
	ind, ownLine := lineIndent(src, lastStart)
	if !ownLine || !l.multiline {
		text := ", " + inline(items)
		if hadComma {
			text = " " + inline(items) + ","
		}
		return []edit{{pos: at, text: text}}
	}
	at = afterTrailingComment(src, at)
	var edits []edit
	prefix := ""
	if !hadComma {
		// The old last item now needs a comma: right after it, not after a comment
		// that follows it.
		if at == lastEnd {
			prefix = ","
		} else {
			edits = append(edits, edit{pos: lastEnd, text: ","})
		}
	}
	return append(edits, edit{pos: at, text: prefix + l.lines(items, ind, hadComma)})
}

// insertRootMembers adds new members at the top of the root object.
func (l layout) insertRootMembers(root *hujson.Value, members []item) []edit {
	src := l.src
	obj := root.Value.(*hujson.Object)
	open := root.StartOffset
	if !l.multiline {
		text := inline(members)
		if len(obj.Members) > 0 {
			text += ", "
		}
		return []edit{{pos: open + 1, text: text}}
	}
	if len(obj.Members) == 0 {
		inner := src[open+1 : root.EndOffset-1]
		text := l.lines(members, l.unit, l.trailing) + "\n"
		if len(strings.TrimSpace(string(inner))) == 0 {
			return []edit{{pos: open + 1, del: len(inner), text: text}}
		}
		return []edit{{pos: root.EndOffset - 1, text: text}}
	}
	ind, ownLine := lineIndent(src, obj.Members[0].Name.StartOffset)
	if !ownLine {
		return []edit{{pos: open + 1, text: inline(members) + ", "}}
	}
	at := afterTrailingComment(src, open+1)
	// Members are followed by the old first member, so each gets a comma; then a blank
	// line before what was the first member.
	return []edit{{pos: at, text: l.lines(members, ind, true) + "\n"}}
}

func stripComments(s string) string {
	var out []string
	for _, line := range strings.Split(s, "\n") {
		if t := strings.TrimSpace(line); !strings.HasPrefix(t, "//") {
			out = append(out, line)
		}
	}
	return strings.Join(out, "\n")
}

// isSpace reports JSON whitespace.
func isSpace(c byte) bool { return c == ' ' || c == '\t' || c == '\n' || c == '\r' }

// skipExtra returns the offset of the first byte at or after i that isn't whitespace
// or part of a comment.
func skipExtra(b []byte, i int) int {
	for i < len(b) {
		switch {
		case isSpace(b[i]):
			i++
		case i+1 < len(b) && b[i] == '/' && (b[i+1] == '/' || b[i+1] == '*'):
			i = commentEnd(b, i)
		default:
			return i
		}
	}
	return i
}

// commentEnd returns the end of the comment at i: before the line break that ends a line
// comment, after the "*/" that ends a block comment, or the end of b.
func commentEnd(b []byte, i int) int {
	if b[i+1] == '/' {
		if j := bytes.IndexByte(b[i:], '\n'); j >= 0 {
			return i + j
		}
		return len(b)
	}
	if j := bytes.Index(b[i+2:], []byte("*/")); j >= 0 {
		return i + 2 + j + 2
	}
	return len(b)
}

// afterTrailingComment returns the end of the line starting at i when the rest of the
// line is only blanks and one comment, so an insertion doesn't steal that comment from
// the value it follows. Otherwise it returns i.
func afterTrailingComment(b []byte, i int) int {
	j := i
	for j < len(b) && (b[j] == ' ' || b[j] == '\t') {
		j++
	}
	if j+1 < len(b) && b[j] == '/' && b[j+1] == '/' {
		for j < len(b) && b[j] != '\n' {
			j++
		}
		return j
	}
	if j+1 < len(b) && b[j] == '/' && b[j+1] == '*' {
		end := strings.Index(string(b[j+2:]), "*/")
		if end >= 0 && !strings.Contains(string(b[j:j+2+end]), "\n") {
			k := j + 2 + end + 2
			for k < len(b) && (b[k] == ' ' || b[k] == '\t') {
				k++
			}
			if k == len(b) || b[k] == '\n' || b[k] == '\r' {
				return k
			}
		}
	}
	return i
}

// lineIndent returns the blanks before offset on its line, and whether only blanks
// precede it (the value starts its own line).
func lineIndent(b []byte, offset int) (string, bool) {
	lead := lineLeadingBlanks(b, offset)
	start := offset
	for start > 0 && b[start-1] != '\n' {
		start--
	}
	return lead, start+len(lead) == offset
}

// lineLeadingBlanks returns the indentation of the line that contains offset.
func lineLeadingBlanks(b []byte, offset int) string {
	start := offset
	for start > 0 && b[start-1] != '\n' {
		start--
	}
	end := start
	for end < offset && (b[end] == ' ' || b[end] == '\t') {
		end++
	}
	return string(b[start:end])
}

// deleteElements removes the array elements or object members at the given indexes, each
// with one comma and the "// Ovenlight:" line of its own directly above it, and keeps every
// other byte but the blanks that belonged to what went.
//
// A removed element takes the comma after it. A last element without one takes the comma
// after the last element kept, so the list keeps its trailing comma or its lack of one.
//
// Between two kept neighbours, the blanks that belonged to them stay. On one line that is
// the run touching a kept comment or the closing bracket, or else the run after the left
// neighbour. Across lines it is the left line's end and line break, one blank line unless
// a bracket is beside it, and the right line's indentation: a line left with nothing kept
// goes whole. A bracket whose own line held only what went meets the next kept content on
// that line instead.
func (l layout) deleteElements(v *hujson.Value, del map[int]bool) []edit {
	src := l.src
	toks := []listTok{{start: v.StartOffset, end: v.StartOffset + 1, kind: '['}}
	var elems []int              // the index in toks of each element
	scan := func(from, to int) { // the commas and comments between elements
		for i := from; i < to; {
			switch {
			case isSpace(src[i]):
				i++
			case src[i] == ',':
				toks = append(toks, listTok{start: i, end: i + 1, kind: ','})
				i++
			default:
				j, kind := commentEnd(src, i), byte('*')
				if src[i+1] == '/' {
					kind = '/'
				}
				toks = append(toks, listTok{start: i, end: j, kind: kind})
				i = j
			}
		}
	}
	at := v.StartOffset + 1
	add := func(i, start, end int) {
		scan(at, start)
		elems = append(elems, len(toks))
		toks = append(toks, listTok{start: start, end: end, kind: 'e', gone: del[i]})
		at = end
	}
	switch c := v.Value.(type) {
	case *hujson.Array:
		for i, e := range c.Elements {
			add(i, e.StartOffset, e.EndOffset)
		}
	case *hujson.Object:
		for i, m := range c.Members {
			add(i, m.Name.StartOffset, m.Value.EndOffset)
		}
	}
	scan(at, v.EndOffset-1)
	toks = append(toks, listTok{start: v.EndOffset - 1, end: v.EndOffset, kind: ']'})

	commaAfter := func(i int) int {
		for t := elems[i] + 1; toks[t].kind != 'e' && toks[t].kind != ']'; t++ {
			if toks[t].kind == ',' {
				return t
			}
		}
		return -1
	}
	lastKept := -1
	for i := range elems {
		if !del[i] {
			lastKept = i
		}
	}
	for i := range elems {
		if !del[i] {
			continue
		}
		c := commaAfter(i)
		if c < 0 && lastKept >= 0 {
			c = commaAfter(lastKept)
		}
		if c >= 0 {
			toks[c].gone = true
		}
	}
	for t, k := range toks {
		if k.kind == '/' && strings.HasPrefix(string(src[k.start:k.end]), "// Ovenlight:") && toks[t+1].gone && toks[t+1].kind == 'e' &&
			strings.Count(string(src[k.end:toks[t+1].start]), "\n") == 1 && strings.Contains(string(src[toks[t-1].end:k.start]), "\n") {
			toks[t].gone = true
		}
	}

	var edits []edit
	for a, b := 0, 1; b < len(toks); b++ {
		if toks[b].gone {
			continue
		}
		if b > a+1 {
			edits = append(edits, closeGap(src, toks[a:b+1])...)
		}
		a = b
	}
	return edits
}

// listTok is a bracket ('[' or ']', for an object's braces too), an element ('e'), a comma
// (','), or a line ('/') or block ('*') comment of a list.
type listTok struct {
	start, end int
	kind       byte
	gone       bool
}

// closeGap deletes the removed tokens between two kept ones, g[0] and g[len(g)-1], with
// the blanks that belonged to them.
func closeGap(src []byte, g []listTok) []edit {
	n := len(g) - 1 // run i is the blanks between g[i] and g[i+1]
	run := func(i int) []byte { return src[g[i].end:g[i+1].start] }
	first, last := -1, -1 // the runs that hold the first and the last line break
	for i := range n {
		if bytes.IndexByte(run(i), '\n') >= 0 {
			if first < 0 {
				first = i
			}
			last = i
		}
	}
	left, right := g[0], g[n]
	var keep [][2]int
	if first < 0 || left.kind != '/' && (left.kind == '[' && first > 0 || right.kind == ']' && last < n-1) {
		i := 0
		if left.kind != '/' && left.kind != '*' && (right.kind == '/' || right.kind == '*' || right.kind == ']') {
			i = n - 1
		}
		keep = append(keep, [2]int{g[i].end, g[i+1].start})
	} else {
		f := g[first].end + bytes.IndexByte(run(first), '\n')
		lst := g[last].end + bytes.LastIndexByte(run(last), '\n')
		keep = append(keep, [2]int{g[first].end, f + 1}) // the left line's end and its line break
		if left.kind != '[' && right.kind != ']' {
			for i := first; i <= last; i++ { // the first blank line
				r := run(i)
				if j := bytes.IndexByte(r, '\n'); j >= 0 {
					if k := bytes.IndexByte(r[j+1:], '\n'); k >= 0 {
						keep = append(keep, [2]int{g[i].end + j + 1, g[i].end + j + k + 2})
						break
					}
				}
			}
		}
		keep = append(keep, [2]int{lst + 1, g[last+1].start}) // the right line's indentation
	}
	var edits []edit
	at := left.end
	for _, k := range keep {
		if k[0] > at {
			edits = append(edits, edit{pos: at, del: k[0] - at})
		}
		at = max(at, k[1])
	}
	if right.start > at {
		edits = append(edits, edit{pos: at, del: right.start - at})
	}
	return edits
}

// memberIndex is the index of the member of the root object whose value is v.
func memberIndex(root, v *hujson.Value) int {
	return slices.IndexFunc(root.Value.(*hujson.Object).Members, func(m hujson.ObjectMember) bool {
		return m.Value.StartOffset == v.StartOffset
	})
}

// onlyOvenlightComments reports whether the only comments between an array's elements,
// or an object's members, are the "// Ovenlight:" lines Ovenlight wrote.
func onlyOvenlightComments(src []byte, v *hujson.Value) bool {
	var between []byte
	at := v.StartOffset + 1
	skip := func(start, end int) {
		between = append(between, src[at:start]...)
		at = end
	}
	switch c := v.Value.(type) {
	case *hujson.Array:
		for _, el := range c.Elements {
			skip(el.StartOffset, el.EndOffset)
		}
	case *hujson.Object:
		for _, m := range c.Members {
			skip(m.Name.StartOffset, m.Value.EndOffset)
		}
	}
	between = append(between, src[at:v.EndOffset-1]...)
	return ovenlightLinesOnly(string(between))
}

// ovenlightLinesOnly reports whether text holds nothing but blanks, commas and the
// "// Ovenlight:" lines Ovenlight wrote.
func ovenlightLinesOnly(text string) bool {
	for _, line := range strings.Split(text, "\n") {
		if t := strings.Trim(line, " \t\r,"); t != "" && !strings.HasPrefix(t, "// Ovenlight:") {
			return false
		}
	}
	return true
}
