package jsonfile

import (
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

// TestMain runs the tests with the privileges the installed connector holds enabled.
func TestMain(m *testing.M) {
	if err := DropPrivilegesForTests(); err != nil {
		fmt.Fprintln(os.Stderr, "disabling privileges:", err)
		os.Exit(1)
	}
	os.Exit(m.Run())
}

// A program running as the owner at low integrity reads no file in a private directory:
// one MkdirPrivate made, or one that held the file before LabelPrivate labeled it.
func TestPrivateDirKeepsOutLowIntegrity(t *testing.T) {
	if path := os.Getenv("OVENLIGHT_TEST_LOW_READ"); path != "" {
		if err := lowerIntegrity(); err != nil {
			fmt.Println("lowering the token:", err)
			return
		}
		_, err := os.ReadFile(path)
		fmt.Println("read:", err)
		return
	}
	made := filepath.Join(t.TempDir(), "made")
	if err := MkdirPrivate(made); err != nil {
		t.Fatal(err)
	}
	existing := t.TempDir()
	before := filepath.Join(existing, "before.json")
	if err := WriteFile(before, []byte("{}")); err != nil {
		t.Fatal(err)
	}
	if err := LabelPrivate(existing); err != nil {
		t.Fatal(err)
	}
	after := filepath.Join(made, "after.json")
	if err := WriteFile(after, []byte("{}")); err != nil {
		t.Fatal(err)
	}
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{before, after} {
		cmd := exec.Command(exe, "-test.run=^TestPrivateDirKeepsOutLowIntegrity$")
		cmd.Env = append(os.Environ(), "OVENLIGHT_TEST_LOW_READ="+path)
		out, _ := cmd.CombinedOutput()
		if !strings.Contains(string(out), "read: open "+path+": Access is denied.") {
			t.Errorf("a low-integrity reader of %s: %s", path, out)
		}
	}
}

// A directory that has its label already isn't labeled again, since setting one walks
// everything the directory holds: a file whose label was taken away keeps it off.
func TestLabelPrivateSkipsWhenSet(t *testing.T) {
	dir := t.TempDir()
	if err := LabelPrivate(dir); err != nil {
		t.Fatal(err)
	}
	file := filepath.Join(dir, "copy.json")
	if err := WriteFile(file, []byte("{}")); err != nil {
		t.Fatal(err)
	}
	path, err := windows.UTF16PtrFromString(file)
	if err != nil {
		t.Fatal(err)
	}
	h, err := windows.CreateFile(path, windows.READ_CONTROL|windows.WRITE_OWNER, 0, nil, windows.OPEN_EXISTING, 0, 0)
	if err != nil {
		t.Fatal(err)
	}
	none, err := windows.SecurityDescriptorFromString("S:")
	if err != nil {
		t.Fatal(err)
	}
	// Set on the handle, which passes nothing on and takes nothing from the directory.
	err = windows.SetKernelObjectSecurity(h, windows.LABEL_SECURITY_INFORMATION, none)
	windows.CloseHandle(h)
	if err != nil {
		t.Fatal(err)
	}
	labelOf := func(path string) string {
		sd, err := windows.GetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.LABEL_SECURITY_INFORMATION)
		if err != nil {
			t.Fatal(err)
		}
		return sd.String()
	}
	// Else labeling the directory again wouldn't show on the file.
	if l := labelOf(dir); !strings.Contains(l, "(ML;") {
		t.Fatalf("the directory has no label: %q", l)
	}
	before := labelOf(file)
	if strings.Contains(before, "(ML;") {
		t.Fatalf("the file kept a label: %q", before)
	}
	if err := LabelPrivate(dir); err != nil {
		t.Fatal(err)
	}
	if after := labelOf(file); after != before {
		t.Errorf("the file's label went from %q to %q: the directory was labeled again", before, after)
	}
}

// lowerIntegrity drops this process's token to low integrity, as a sandbox runs it.
func lowerIntegrity() error {
	var token windows.Token
	if err := windows.OpenProcessToken(windows.CurrentProcess(), windows.TOKEN_ADJUST_DEFAULT|windows.TOKEN_QUERY, &token); err != nil {
		return err
	}
	defer token.Close()
	sid, err := windows.StringToSid("S-1-16-4096")
	if err != nil {
		return err
	}
	tml := windows.Tokenmandatorylabel{Label: windows.SIDAndAttributes{Sid: sid, Attributes: windows.SE_GROUP_INTEGRITY}}
	return windows.SetTokenInformation(token, windows.TokenIntegrityLevel, (*byte)(unsafe.Pointer(&tml)), tml.Size())
}

// shareWithEveryone adds an entry that lets Everyone read path.
func shareWithEveryone(t *testing.T, path string) {
	everyone, err := windows.CreateWellKnownSid(windows.WinWorldSid)
	if err != nil {
		t.Fatal(err)
	}
	sd, err := windows.GetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION)
	if err != nil {
		t.Fatal(err)
	}
	old, _, err := sd.DACL()
	if err != nil {
		t.Fatal(err)
	}
	acl, err := windows.ACLFromEntries([]windows.EXPLICIT_ACCESS{{
		AccessPermissions: windows.GENERIC_READ,
		AccessMode:        windows.GRANT_ACCESS,
		Trustee: windows.TRUSTEE{
			TrusteeForm:  windows.TRUSTEE_IS_SID,
			TrusteeType:  windows.TRUSTEE_IS_WELL_KNOWN_GROUP,
			TrusteeValue: windows.TrusteeValueFromSID(everyone),
		},
	}}, old)
	if err != nil {
		t.Fatal(err)
	}
	if err := windows.SetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION, nil, nil, acl, nil); err != nil {
		t.Fatal(err)
	}
}

// While another process replaces a file, Windows refuses to open it; ReadFile waits.
// A replace holds the file with delete access, which a plain open doesn't share.
func TestReadFileWaitsForAReplace(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	if err := Save(path, map[string]string{"k": "v"}); err != nil {
		t.Fatal(err)
	}
	name, err := windows.UTF16PtrFromString(path)
	if err != nil {
		t.Fatal(err)
	}
	h, err := windows.CreateFile(name, windows.DELETE, windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE|windows.FILE_SHARE_DELETE, nil, windows.OPEN_EXISTING, windows.FILE_ATTRIBUTE_NORMAL, 0)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := os.ReadFile(path); !errors.Is(err, windows.ERROR_SHARING_VIOLATION) {
		windows.CloseHandle(h)
		t.Fatalf("a plain read of a file being replaced: %v", err)
	}
	time.AfterFunc(200*time.Millisecond, func() { windows.CloseHandle(h) })
	if data, err := ReadFile(path); err != nil || string(data) != "{\n  \"k\": \"v\"\n}\n" {
		t.Fatalf("ReadFile: %q, %v", data, err)
	}
}

// While another process reads a file, Windows refuses to delete it; Remove waits.
func TestRemoveWaitsForAReader(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	if err := Save(path, map[string]string{"k": "v"}); err != nil {
		t.Fatal(err)
	}
	f, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(path); !errors.Is(err, windows.ERROR_SHARING_VIOLATION) {
		f.Close()
		t.Fatalf("a plain remove of an open file: %v", err)
	}
	time.AfterFunc(200*time.Millisecond, func() { f.Close() })
	if err := Remove(path); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("after Remove: %v", err)
	}
}

// A save over a folder fails at once, as on Unix, rather than waiting as for a file
// another process holds, since no wait moves the folder.
func TestWriteFileOverAFolder(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	if err := os.MkdirAll(filepath.Join(path, "x"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := WriteFile(path, []byte("{}\n")); !errors.Is(err, syscall.EISDIR) {
		t.Errorf("WriteFile over a folder: %v, want EISDIR", err)
	}
}

// A temp file is owner-only from the moment it exists, though the directory it is made in
// passes Everyone read access on to what it holds.
func TestCreateTempIsPrivateFromTheStart(t *testing.T) {
	dir := t.TempDir()
	everyone, err := windows.CreateWellKnownSid(windows.WinWorldSid)
	if err != nil {
		t.Fatal(err)
	}
	acl, err := windows.ACLFromEntries([]windows.EXPLICIT_ACCESS{{
		AccessPermissions: windows.GENERIC_READ,
		AccessMode:        windows.GRANT_ACCESS,
		Inheritance:       windows.SUB_CONTAINERS_AND_OBJECTS_INHERIT,
		Trustee: windows.TRUSTEE{
			TrusteeForm:  windows.TRUSTEE_IS_SID,
			TrusteeType:  windows.TRUSTEE_IS_WELL_KNOWN_GROUP,
			TrusteeValue: windows.TrusteeValueFromSID(everyone),
		},
	}}, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := windows.SetNamedSecurityInfo(dir, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION, nil, nil, acl, nil); err != nil {
		t.Fatal(err)
	}
	f, err := createTemp(dir, ".state-*")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	if err := CheckPrivate(f.Name()); err != nil {
		t.Error(err)
	}
}

// A file is private when no one else, apart from SYSTEM and the Administrators group, can
// read it or write it: a writer could put a credential of their own in its place.
func TestCheckPrivate(t *testing.T) {
	path := filepath.Join(t.TempDir(), "credentials.json")
	if err := os.WriteFile(path, []byte("secret"), 0o600); err != nil {
		t.Fatal(err)
	}
	me, err := currentUser()
	if err != nil {
		t.Fatal(err)
	}
	for sddl, want := range map[string]string{
		"D:P(A;;FA;;;" + me.String() + ")":                   "",
		"D:P(A;;FA;;;" + me.String() + ")(A;;0x100080;;;WD)": "",                                     // read its attributes only
		"D:P(A;;FA;;;" + me.String() + ")(A;;FR;;;WD)":       path + " is readable by Everyone",      // read
		"D:P(A;;FA;;;" + me.String() + ")(A;;0x120116;;;BU)": path + ` is writable by BUILTIN\Users`, // write, append and its attributes
		"D:P(A;;FA;;;" + me.String() + ")(A;;0x110000;;;WD)": path + " is writable by Everyone",      // delete, so rename
	} {
		sd, err := windows.SecurityDescriptorFromString(sddl)
		if err != nil {
			t.Fatal(err)
		}
		dacl, _, err := sd.DACL()
		if err != nil {
			t.Fatal(err)
		}
		if err := windows.SetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, dacl, nil); err != nil {
			t.Fatal(err)
		}
		if err := CheckPrivate(path); want == "" && err != nil || want != "" && (err == nil || err.Error() != want) {
			t.Errorf("%s: %v, want %q", sddl, err, want)
		}
	}
}

// A folder is the owner's when they own it and no one else, apart from SYSTEM and the
// Administrators group, can write into it or what it will hold.
func TestCheckFolderOf(t *testing.T) {
	dir := t.TempDir()
	if err := CheckFolderOf(dir, -1); err != nil {
		t.Errorf("own folder: %v", err)
	}
	me, err := currentUser()
	if err != nil {
		t.Fatal(err)
	}
	for sddl, who := range map[string]string{
		"D:P(A;OICI;FA;;;" + me.String() + ")(A;OICI;0x1301bf;;;BU)": `BUILTIN\Users`, // Modify, as under a drive's root
		"D:P(A;OICI;FA;;;" + me.String() + ")(A;OICIIO;FA;;;WD)":     "Everyone",      // what the folder will hold
		"D:P(A;OICI;FA;;;" + me.String() + ")(A;OICI;0x1200a9;;;WD)": "",              // read and run only
		"D:P(A;OICI;FA;;;" + me.String() + ")(A;OICIIO;FA;;;CO)":     "",              // its files' creator, the owner
	} {
		sd, err := windows.SecurityDescriptorFromString(sddl)
		if err != nil {
			t.Fatal(err)
		}
		dacl, _, err := sd.DACL()
		if err != nil {
			t.Fatal(err)
		}
		if err := windows.SetNamedSecurityInfo(dir, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, dacl, nil); err != nil {
			t.Fatal(err)
		}
		err = CheckFolderOf(dir, -1)
		if who == "" && err != nil {
			t.Errorf("%s: %v", sddl, err)
		}
		if want := dir + " is a folder " + who + " can write into"; who != "" && (err == nil || err.Error() != want) {
			t.Errorf("%s: %v, want %s", sddl, err, want)
		}
	}
	// No access list at all lets anyone do anything.
	if err := windows.SetNamedSecurityInfo(dir, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, nil, nil); err != nil {
		t.Fatal(err)
	}
	if err := CheckFolderOf(dir, -1); err == nil || err.Error() != dir+" has no access list, so anyone can write into it" || !errors.Is(err, ErrNotPrivate) {
		t.Errorf("no access list: %v", err)
	}
	// Its owner can give themselves write at any time, so a folder another account owns is
	// refused whatever its access list says.
	t.Run("another account's", func(t *testing.T) {
		if !windows.GetCurrentProcessToken().IsElevated() {
			t.Skip("giving a folder another owner takes SeRestorePrivilege, which an elevated test holds")
		}
		dir := t.TempDir()
		users, err := windows.CreateWellKnownSid(windows.WinBuiltinUsersSid)
		if err != nil {
			t.Fatal(err)
		}
		// SeRestorePrivilege lets the set name any account as the owner.
		if err := WithPrivilegeForTests("SeRestorePrivilege", func() error {
			return windows.SetNamedSecurityInfo(dir, windows.SE_FILE_OBJECT, windows.OWNER_SECURITY_INFORMATION, users, nil, nil, nil)
		}); err != nil {
			t.Fatalf("with SeRestorePrivilege: %v", err)
		}
		if err := CheckFolderOf(dir, -1); err == nil || err.Error() != dir+" is another user's folder" {
			t.Errorf("%v, want %s is another user's folder", err, dir)
		}
	})
}
