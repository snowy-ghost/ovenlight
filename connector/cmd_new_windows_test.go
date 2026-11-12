package main

import (
	"os"
	"path/filepath"
	"testing"

	"golang.org/x/sys/windows"
)

// A folder new makes inherits its parent's access list, which may let other accounts
// write into it, as folders under a drive root do. It is refused and removed again.
func TestWriteStarterRefusesAFolderItMadeThatOthersCanWrite(t *testing.T) {
	me, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		t.Fatal(err)
	}
	parent := t.TempDir()
	sd, err := windows.SecurityDescriptorFromString("D:P(A;OICI;FA;;;" + me.User.Sid.String() + ")(A;OICIIO;0x1301bf;;;BU)")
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
	dir := filepath.Join(parent, "list")
	err = writeStarter(dir, starterApp{Name: "List", Slug: "list", Port: 20001})
	want := dir + ` is a folder BUILTIN\Users can write into, so they could change the app's code: choose another name, or another folder with --dir`
	if err == nil || err.Error() != want {
		t.Errorf("err = %v, want %s", err, want)
	}
	if _, err := os.Lstat(dir); !os.IsNotExist(err) {
		t.Errorf("left the folder it made: %v", err)
	}
}
