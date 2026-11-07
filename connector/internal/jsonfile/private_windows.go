package jsonfile

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

// Windows ignores Unix modes. A private file or directory here has a protected access
// list (none inherited from its parent) that grants the current user alone, and a private
// directory has the noReadUp label too.

// noReadUp is the mandatory label of a private directory, passed on to what it holds:
// medium integrity, neither read nor written from below it. Windows' default label stops
// only writes up, so without it a sandboxed program running as the owner, at low
// integrity, reads files that grant the owner alone.
const noReadUp = "S:(ML;OICI;NRNW;;;ME)"

// fileAllAccess is FILE_ALL_ACCESS.
const fileAllAccess = 0x1f01ff

// readRights are the access bits that let someone read a file's contents, or give
// themselves that.
const readRights = windows.FILE_READ_DATA | windows.GENERIC_READ | windows.GENERIC_ALL | windows.WRITE_DAC | windows.WRITE_OWNER

func currentUser() (*windows.SID, error) {
	u, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return nil, err
	}
	return u.User.Sid.Copy()
}

// ownerOnly replaces path's access list with one entry for the current user, inherited
// as given (a directory passes it on to what it holds).
func ownerOnly(path string, inheritance uint32) error {
	me, err := currentUser()
	if err != nil {
		return err
	}
	acl, err := windows.ACLFromEntries([]windows.EXPLICIT_ACCESS{{
		AccessPermissions: fileAllAccess,
		AccessMode:        windows.GRANT_ACCESS,
		Inheritance:       inheritance,
		Trustee: windows.TRUSTEE{
			TrusteeForm:  windows.TRUSTEE_IS_SID,
			TrusteeType:  windows.TRUSTEE_IS_USER,
			TrusteeValue: windows.TrusteeValueFromSID(me),
		},
	}}, nil)
	if err != nil {
		return err
	}
	return windows.SetNamedSecurityInfo(path, windows.SE_FILE_OBJECT,
		windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, acl, nil)
}

// MkdirPrivate makes dir and any missing parents. A directory it makes grants only the
// current user, and passes that on to what it holds; one that exists is left alone.
func MkdirPrivate(dir string) error {
	if _, err := os.Stat(dir); err == nil {
		return nil
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	if err := ownerOnly(dir, windows.SUB_CONTAINERS_AND_OBJECTS_INHERIT); err != nil {
		return err
	}
	return LabelPrivate(dir)
}

// LabelPrivate gives dir the noReadUp label, which Windows passes on to everything dir
// holds already. It takes write-owner access, which the owner has, and no administrator.
func LabelPrivate(dir string) error {
	return label(dir, noReadUp, windows.LABEL_SECURITY_INFORMATION)
}

// LabelReadable gives dir, inside a private one, back Windows' default: written but not
// read only from medium integrity up. The label is protected, so the private parent's,
// set again, doesn't pass over it, and what dir holds takes it.
func LabelReadable(dir string) error {
	return label(dir, "S:P(ML;OICI;NW;;;ME)", windows.LABEL_SECURITY_INFORMATION|windows.PROTECTED_SACL_SECURITY_INFORMATION)
}

// label gives dir the label sddl, unless dir has it already: Windows passes a label set on
// a directory on to everything it holds, so setting it again would walk the whole tree at
// each start.
func label(dir, sddl string, info windows.SECURITY_INFORMATION) error {
	sd, err := windows.SecurityDescriptorFromString(sddl)
	if err != nil {
		return err
	}
	// Windows reads back a label it set with the auto-inherited flag (AI), which it adds.
	if had, err := windows.GetNamedSecurityInfo(dir, windows.SE_FILE_OBJECT, windows.LABEL_SECURITY_INFORMATION); err == nil && strings.Replace(had.String(), "AI(", "(", 1) == sd.String() {
		return nil
	}
	sacl, _, err := sd.SACL()
	if err != nil {
		return err
	}
	return windows.SetNamedSecurityInfo(dir, windows.SE_FILE_OBJECT, info, nil, nil, nil, sacl)
}

// CheckOwnFolder goes ahead: Windows grants through access lists, not modes, and the
// folders under the user's profile grant the user alone, besides SYSTEM and the
// Administrators group.
func CheckOwnFolder(string) error { return nil }

// CheckFolderOf goes ahead, as CheckOwnFolder does.
func CheckFolderOf(string, int) error { return nil }

// CheckPrivate refuses a file anyone but the current user, SYSTEM and the
// Administrators group can read, the Windows counterparts of the owner and root.
func CheckPrivate(path string) error {
	sd, err := windows.GetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION)
	if err != nil {
		return err
	}
	dacl, _, err := sd.DACL()
	if errors.Is(err, windows.ERROR_OBJECT_NOT_FOUND) || (err == nil && dacl == nil) {
		return fmt.Errorf("%s has no access list, so anyone can read it", path)
	}
	if err != nil {
		return err
	}
	me, err := currentUser()
	if err != nil {
		return err
	}
	for i := range uint32(dacl.AceCount) {
		var ace *windows.ACCESS_ALLOWED_ACE
		if err := windows.GetAce(dacl, i, &ace); err != nil {
			return err
		}
		if ace.Header.AceType != windows.ACCESS_ALLOWED_ACE_TYPE || ace.Header.AceFlags&windows.INHERIT_ONLY_ACE != 0 || ace.Mask&readRights == 0 {
			continue
		}
		sid := (*windows.SID)(unsafe.Pointer(&ace.SidStart))
		if sid.Equals(me) || sid.IsWellKnown(windows.WinLocalSystemSid) || sid.IsWellKnown(windows.WinBuiltinAdministratorsSid) {
			continue
		}
		who := sid.String()
		if account, domain, _, err := sid.LookupAccount(""); err == nil {
			who = account
			if domain != "" {
				who = domain + `\` + account
			}
		}
		return fmt.Errorf("%s is readable by %s", path, who)
	}
	return nil
}

// createTemp makes a new file in dir, named by pattern as os.CreateTemp does, with a
// protected access list granting the current user alone from the moment it exists, not the
// one it would inherit from dir: a handle opened in the gap would keep its access.
func createTemp(dir, pattern string) (*os.File, error) {
	me, err := currentUser()
	if err != nil {
		return nil, err
	}
	sd, err := windows.SecurityDescriptorFromString("D:P(A;;FA;;;" + me.String() + ")")
	if err != nil {
		return nil, err
	}
	sa := &windows.SecurityAttributes{Length: uint32(unsafe.Sizeof(windows.SecurityAttributes{})), SecurityDescriptor: sd}
	for range 10 {
		var rnd [8]byte
		if _, err := rand.Read(rnd[:]); err != nil {
			return nil, err
		}
		name := filepath.Join(dir, strings.Replace(pattern, "*", hex.EncodeToString(rnd[:]), 1))
		name16, err := windows.UTF16PtrFromString(name)
		if err != nil {
			return nil, err
		}
		h, err := windows.CreateFile(name16, windows.GENERIC_READ|windows.GENERIC_WRITE, windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE,
			sa, windows.CREATE_NEW, windows.FILE_ATTRIBUTE_NORMAL, 0)
		if errors.Is(err, windows.ERROR_FILE_EXISTS) {
			continue
		}
		if err != nil {
			return nil, &os.PathError{Op: "open", Path: name, Err: err}
		}
		return os.NewFile(uintptr(h), name), nil
	}
	return nil, &os.PathError{Op: "open", Path: filepath.Join(dir, pattern), Err: windows.ERROR_FILE_EXISTS}
}

// rename, remove and readFile retry for a moment, since Windows refuses to replace or
// delete a file another process has open, as a reader or a virus scanner may for an
// instant, and to open a file while another process replaces it. A rename is written
// through to disk before it returns, so a power loss can't undo it.
func rename(from, to string) error {
	from16, err := windows.UTF16PtrFromString(from)
	if err != nil {
		return err
	}
	to16, err := windows.UTF16PtrFromString(to)
	if err != nil {
		return err
	}
	return retry(func() error {
		if err := windows.MoveFileEx(from16, to16, windows.MOVEFILE_REPLACE_EXISTING|windows.MOVEFILE_WRITE_THROUGH); err != nil {
			return &os.LinkError{Op: "rename", Old: from, New: to, Err: err}
		}
		return nil
	})
}

func remove(path string) error {
	return retry(func() error { return os.Remove(path) })
}

func readFile(path string) (data []byte, err error) {
	err = retry(func() (err error) {
		data, err = os.ReadFile(path)
		return err
	})
	return data, err
}

func retry(f func() error) error {
	var err error
	for range 20 {
		err = f()
		if !errors.Is(err, windows.ERROR_ACCESS_DENIED) && !errors.Is(err, windows.ERROR_SHARING_VIOLATION) {
			return err
		}
		time.Sleep(50 * time.Millisecond)
	}
	return err
}
