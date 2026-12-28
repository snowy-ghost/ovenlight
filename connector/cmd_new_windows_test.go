package main

import (
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"golang.org/x/sys/windows"
)

// new checks the parent before it makes anything, so there is no moment in which another
// account can swap the app's folder for a junction, and nothing is left on a refusal. A
// parent is refused when other accounts can write into what it will hold, as under a drive
// root, so the folder would take that, and when they can write or delete in the parent
// itself. A parent not made yet is judged by the nearest folder above it, and isn't made.
func TestWriteStarterRefusesAParentOthersCanWrite(t *testing.T) {
	me, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		t.Fatal(err)
	}
	for _, others := range []string{
		"(A;OICIIO;0x1301bf;;;BU)", // Modify on what it will hold, as under a drive root
		"(A;;0x1301bf;;;BU)",       // Modify on the parent alone, which passes on nothing
	} {
		parent := t.TempDir()
		sd, err := windows.SecurityDescriptorFromString("D:P(A;OICI;FA;;;" + me.User.Sid.String() + ")" + others)
		if err != nil {
			t.Fatal(err)
		}
		dacl, _, err := sd.DACL()
		if err != nil {
			t.Fatal(err)
		}
		if err := windows.SetNamedSecurityInfo(parent, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, dacl, nil); err != nil {
			t.Fatal(err)
		}
		want := parent + ` is a folder BUILTIN\Users can write into, so they could change the app's code: choose another folder with --dir`
		for _, dir := range []string{filepath.Join(parent, "list"), filepath.Join(parent, "apps", "list")} {
			err = writeStarter(dir, starterApp{Name: "List", Slug: "list", Port: 20001})
			if err == nil || err.Error() != want {
				t.Errorf("%s, %s: err = %v, want %s", others, dir, err, want)
			}
		}
		if entries, err := os.ReadDir(parent); err != nil || len(entries) != 0 {
			t.Errorf("%s: made %d entries in the parent (%v)", others, len(entries), err)
		}
	}
}

// A parent with no access list is refused as one anyone can write into, and one new can't
// read the access list of comes back as that error alone, not as a claim that other
// accounts could change the app's code.
func TestWriteStarterSaysWhyAParentIsRefused(t *testing.T) {
	parent := t.TempDir()
	if err := windows.SetNamedSecurityInfo(parent, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, nil, nil); err != nil {
		t.Fatal(err)
	}
	want := parent + " has no access list, so anyone can write into it, so they could change the app's code: choose another folder with --dir"
	if err := writeStarter(filepath.Join(parent, "list"), starterApp{Name: "List", Slug: "list", Port: 20001}); err == nil || err.Error() != want {
		t.Errorf("no access list: err = %v, want %s", err, want)
	}
	parent = t.TempDir()
	ownerCantRead(t, parent)
	err := writeStarter(filepath.Join(parent, "list"), starterApp{Name: "List", Slug: "list", Port: 20001})
	if !errors.Is(err, fs.ErrPermission) || strings.Contains(err.Error(), "could change") {
		t.Errorf("unreadable access list: err = %v, want access denied alone", err)
	}
}

// new refuses a symbolic link at the app's folder, as it refuses a junction there (see
// TestWriteStarterRefusesALink).
func TestWriteStarterRefusesASymbolicLink(t *testing.T) {
	target := t.TempDir()
	dir := filepath.Join(t.TempDir(), "list")
	if err := os.Symlink(target, dir); errors.Is(err, windows.ERROR_PRIVILEGE_NOT_HELD) {
		t.Skipf("making a symbolic link: %v", err)
	} else if err != nil {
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
}
