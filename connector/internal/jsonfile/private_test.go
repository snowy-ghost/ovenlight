package jsonfile

import (
	"crypto/rand"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"testing"
	"testing/cryptotest"
)

func TestSaveIsPrivate(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "new")
	path := filepath.Join(dir, "state.json")
	for range 2 { // a new file, then one replaced
		if err := Save(path, map[string]string{"k": "v"}); err != nil {
			t.Fatal(err)
		}
		for _, p := range []string{dir, path} {
			if err := CheckPrivate(p); err != nil {
				t.Error(err)
			}
		}
	}
	shareWithEveryone(t, path)
	if err := CheckPrivate(path); err == nil {
		t.Error("a file everyone can read passed")
	}
}

// A save draws nothing from crypto/rand on any system, so a test that seeds it, as the
// mailbox simulator does, draws the same stream everywhere.
func TestSaveDrawsNoCryptoRandom(t *testing.T) {
	path := filepath.Join(t.TempDir(), "new", "state.json")
	cryptotest.SetGlobalRandom(t, 1)
	var want, got [8]byte
	rand.Read(want[:])
	cryptotest.SetGlobalRandom(t, 1)
	if err := Save(path, map[string]string{"k": "v"}); err != nil {
		t.Fatal(err)
	}
	rand.Read(got[:])
	if got != want {
		t.Error("a save drew from crypto/rand")
	}
}

// Unless a test binary skips it, WriteFile flushes the file to disk, and on Unix its
// folder too, which a power loss could otherwise undo the rename in.
func TestWriteFileSyncs(t *testing.T) {
	closed, err := os.CreateTemp(t.TempDir(), "closed")
	if err != nil {
		t.Fatal(err)
	}
	closed.Close()
	if err := syncFile(closed); err == nil {
		t.Fatal("syncFile is a no-op: SkipSyncForTests ran in jsonfile's tests")
	}
	defer func(sync func(*os.File) error) { syncFile = sync }(syncFile)
	var synced []string
	sync := syncFile
	syncFile = func(f *os.File) error {
		synced = append(synced, f.Name())
		return sync(f)
	}
	dir := t.TempDir()
	if err := WriteFile(filepath.Join(dir, "state.json"), []byte("{}\n")); err != nil {
		t.Fatal(err)
	}
	want := 2 // the file, then its folder
	if runtime.GOOS == "windows" {
		want = 1 // MOVEFILE_WRITE_THROUGH flushes the rename
	}
	if len(synced) != want || !strings.HasPrefix(synced[0], filepath.Join(dir, ".state.json-")) || want == 2 && !slices.Equal(synced[1:], []string{dir}) {
		t.Errorf("synced %q", synced)
	}
}
