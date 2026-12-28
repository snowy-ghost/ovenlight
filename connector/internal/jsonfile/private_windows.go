package jsonfile

import (
	"errors"
	"fmt"
	"math/rand/v2"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"syscall"
	"testing"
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
// read only from medium integrity up. Windows keeps a label set on dir itself in place of
// the one it inherits, and what dir holds takes it. Like LabelPrivate it takes write-owner
// access and no privilege: protecting the label from inheritance instead would take
// SeSecurityPrivilege enabled, which the installed connector doesn't have.
func LabelReadable(dir string) error {
	return label(dir, "S:(ML;OICI;NW;;;ME)", windows.LABEL_SECURITY_INFORMATION)
}

// label gives dir the label sddl, unless dir has it already: Windows passes a label set on
// a directory on to everything it holds, so setting it again would walk the whole tree at
// each start.
func label(dir, sddl string, info windows.SECURITY_INFORMATION) error {
	sd, err := windows.SecurityDescriptorFromString(sddl)
	if err != nil {
		return err
	}
	if hasLabel(dir, sd) {
		return nil
	}
	sacl, _, err := sd.SACL()
	if err != nil {
		return err
	}
	return windows.SetNamedSecurityInfo(dir, windows.SE_FILE_OBJECT, info, nil, nil, nil, sacl)
}

// hasLabel says whether dir has the label in sd set on it. Windows reads back a label it
// set with the auto-inherited flag (AI), which it adds.
func hasLabel(dir string, sd *windows.SECURITY_DESCRIPTOR) bool {
	had, err := windows.GetNamedSecurityInfo(dir, windows.SE_FILE_OBJECT, windows.LABEL_SECURITY_INFORMATION)
	return err == nil && strings.Replace(had.String(), "AI(", "(", 1) == sd.String()
}

// LabeledPrivate says whether dir has the label LabelPrivate gives it.
func LabeledPrivate(dir string) bool {
	sd, err := windows.SecurityDescriptorFromString(noReadUp)
	return err == nil && hasLabel(dir, sd)
}

// DropPrivilegesForTests disables every privilege this process holds but
// SeChangeNotifyPrivilege, as a terminal not run as administrator has them, which every
// context the connector runs in holds at least. An elevated SSH session holds
// SeRestorePrivilege, SeSecurityPrivilege and others enabled, as a CI runner may, which
// pass access checks and set labels the installed connector, a scheduled task with them
// disabled, can't. Children the tests start inherit the state. It panics outside a test
// binary.
func DropPrivilegesForTests() error {
	if !testing.Testing() {
		panic("jsonfile.DropPrivilegesForTests called outside a test binary")
	}
	var token windows.Token
	if err := windows.OpenProcessToken(windows.CurrentProcess(), windows.TOKEN_ADJUST_PRIVILEGES|windows.TOKEN_QUERY, &token); err != nil {
		return err
	}
	defer token.Close()
	privileges, err := tokenPrivileges(token)
	if err != nil {
		return err
	}
	var changeNotify windows.LUID
	if err := windows.LookupPrivilegeValue(nil, windows.StringToUTF16Ptr("SeChangeNotifyPrivilege"), &changeNotify); err != nil {
		return err
	}
	for i, p := range privileges.AllPrivileges() {
		privileges.AllPrivileges()[i].Attributes = 0
		if p.Luid == changeNotify {
			privileges.AllPrivileges()[i].Attributes = windows.SE_PRIVILEGE_ENABLED
		}
	}
	return windows.AdjustTokenPrivileges(token, false, privileges, 0, nil, nil)
}

// tokenPrivileges is the privileges token holds, with their attributes.
func tokenPrivileges(token windows.Token) (*windows.Tokenprivileges, error) {
	var size uint32
	windows.GetTokenInformation(token, windows.TokenPrivileges, nil, 0, &size)
	if size == 0 {
		return nil, errors.New("no size for the token's privileges")
	}
	buf := make([]byte, size)
	if err := windows.GetTokenInformation(token, windows.TokenPrivileges, &buf[0], size, &size); err != nil {
		return nil, err
	}
	return (*windows.Tokenprivileges)(unsafe.Pointer(&buf[0])), nil
}

// PrivilegeEnabled says whether token holds the privilege name enabled.
func PrivilegeEnabled(token windows.Token, name string) (bool, error) {
	var luid windows.LUID
	if err := windows.LookupPrivilegeValue(nil, windows.StringToUTF16Ptr(name), &luid); err != nil {
		return false, err
	}
	privileges, err := tokenPrivileges(token)
	if err != nil {
		return false, err
	}
	for _, p := range privileges.AllPrivileges() {
		if p.Luid == luid {
			return p.Attributes&windows.SE_PRIVILEGE_ENABLED != 0, nil
		}
	}
	return false, nil
}

// WithPrivilegeForTests runs f on a locked thread acting as this process's account with
// the privilege name enabled on the thread's copy of the token alone, so nothing after f
// holds it, whatever f made the thread act as. It panics outside a test binary.
func WithPrivilegeForTests(name string, f func() error) error {
	if !testing.Testing() {
		panic("jsonfile.WithPrivilegeForTests called outside a test binary")
	}
	var luid windows.LUID
	if err := windows.LookupPrivilegeValue(nil, windows.StringToUTF16Ptr(name), &luid); err != nil {
		return err
	}
	runtime.LockOSThread()
	if err := windows.ImpersonateSelf(windows.SecurityImpersonation); err != nil {
		runtime.UnlockOSThread()
		return err
	}
	var token windows.Token
	err := windows.OpenThreadToken(windows.CurrentThread(), windows.TOKEN_ADJUST_PRIVILEGES|windows.TOKEN_QUERY, true, &token)
	if err == nil {
		privileges := windows.Tokenprivileges{PrivilegeCount: 1}
		privileges.Privileges[0] = windows.LUIDAndAttributes{Luid: luid, Attributes: windows.SE_PRIVILEGE_ENABLED}
		err = windows.AdjustTokenPrivileges(token, false, &privileges, 0, nil, nil)
		if err == nil { // which it is also for a privilege the token doesn't hold
			var on bool
			if on, err = PrivilegeEnabled(token, name); err == nil && !on {
				err = fmt.Errorf("this account doesn't hold %s", name)
			}
		}
		token.Close()
	}
	if err == nil {
		err = f()
	}
	if revertErr := windows.RevertToSelf(); revertErr != nil {
		return revertErr // the thread stays locked, so Go ends it with its goroutine
	}
	runtime.UnlockOSThread()
	return err
}

// writeRights are the access bits that let someone add, replace, delete or rename what a
// folder holds, or the folder itself, or give themselves that.
const writeRights = windows.FILE_WRITE_DATA | windows.FILE_APPEND_DATA | fileDeleteChild | windows.DELETE | windows.GENERIC_WRITE | windows.GENERIC_ALL | windows.WRITE_DAC | windows.WRITE_OWNER

// fileDeleteChild is FILE_DELETE_CHILD. x/sys doesn't name it.
const fileDeleteChild = 0x40

// CheckParentOf is CheckFolderOf on Windows, whose sticky bit and root have no twin.
func CheckParentOf(dir string, uid int) error { return CheckFolderOf(dir, uid) }

// OpenFolderOf refuses dir as CheckFolderOf does, and a link, junction or file there with
// ErrNotFolder, then opens it. It judges the name, not what it opens: on Windows another
// account can't swap a name in a parent CheckParentOf passed, which it can't write into.
func OpenFolderOf(dir string, uid int) (*os.File, error) {
	if info, err := os.Lstat(dir); err != nil {
		return nil, err
	} else if !info.IsDir() { // Go reports a junction as irregular, not a folder
		return nil, ErrNotFolder
	}
	if err := CheckFolderOf(dir, uid); err != nil {
		return nil, err
	}
	return os.Open(dir)
}

// CheckFolderOf refuses a folder the current user doesn't own, or that anyone but them,
// SYSTEM and the Administrators group can write into, now or in what it will hold. Windows
// has no uid, so it takes none.
func CheckFolderOf(dir string, _ int) error {
	sd, err := windows.GetNamedSecurityInfo(dir, windows.SE_FILE_OBJECT, windows.OWNER_SECURITY_INFORMATION|windows.DACL_SECURITY_INFORMATION)
	if err != nil {
		return err
	}
	return judgeFolder(dir, sd)
}

// judgeFolder is CheckFolderOf's judgment of a folder's owner and access list, read into
// sd. It names the folder path in a refusal.
func judgeFolder(path string, sd *windows.SECURITY_DESCRIPTOR) error {
	me, err := currentUser()
	if err != nil {
		return err
	}
	owner, _, err := sd.Owner()
	if err != nil {
		return err
	}
	if !trusted(owner, me) {
		return notPrivate(fmt.Sprintf("%s is another user's folder", path))
	}
	who, err := grantee(path, sd, me, writeRights, "write into")
	if err != nil || who == "" {
		return err
	}
	return notPrivate(fmt.Sprintf("%s is a folder %s can write into", path, who))
}

// OpenFolderFollowing opens dir, following any link or junction in it, and refuses what it
// opened as CheckFolderOf does, reading its owner and access list through the handle. A
// refusal names dir as given. It returns the folder and dir, the name to open it by again.
// Windows has no uid, so it takes none.
func OpenFolderFollowing(dir string, _ int) (*os.File, string, error) {
	f, err := os.Open(dir)
	if err != nil {
		return nil, "", err
	}
	info, err := f.Stat()
	if err == nil && !info.IsDir() {
		err = fmt.Errorf("%s is there but isn't a folder", dir)
	}
	if err == nil {
		var sd *windows.SECURITY_DESCRIPTOR
		sd, err = windows.GetSecurityInfo(windows.Handle(f.Fd()), windows.SE_FILE_OBJECT, windows.OWNER_SECURITY_INFORMATION|windows.DACL_SECURITY_INFORMATION)
		if err == nil {
			err = judgeFolder(dir, sd)
		}
	}
	if err != nil {
		f.Close()
		return nil, "", err
	}
	return f, dir, nil
}

// OwnsAlone reports whether f's owner is one CheckFolderOf trusts (the current user,
// SYSTEM or the Administrators group, which owns what a connector run with administrator
// rights makes) and f has no other name. It reads both through f's handle, not its name.
// Windows has no uid, so it takes none.
func OwnsAlone(f *os.File, _ int) (bool, error) {
	h := windows.Handle(f.Fd())
	var info windows.ByHandleFileInformation
	if err := windows.GetFileInformationByHandle(h, &info); err != nil {
		return false, err
	} else if info.NumberOfLinks != 1 {
		return false, nil
	}
	sd, err := windows.GetSecurityInfo(h, windows.SE_FILE_OBJECT, windows.OWNER_SECURITY_INFORMATION)
	if err != nil {
		return false, err
	}
	owner, _, err := sd.Owner()
	if err != nil {
		return false, err
	}
	me, err := currentUser()
	if err != nil {
		return false, err
	}
	return trusted(owner, me), nil
}

// CheckPrivate refuses a file anyone but the current user, SYSTEM and the
// Administrators group can read or write, the Windows counterparts of the owner and root.
// A writer could put a credential of their own in its place.
func CheckPrivate(path string) error {
	sd, err := windows.GetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION)
	if err != nil {
		return err
	}
	me, err := currentUser()
	if err != nil {
		return err
	}
	if who, err := grantee(path, sd, me, readRights, "read"); err != nil {
		return err
	} else if who != "" {
		return fmt.Errorf("%s is readable by %s", path, who)
	}
	who, err := grantee(path, sd, me, writeRights, "write into")
	if err != nil || who == "" {
		return err
	}
	return fmt.Errorf("%s is writable by %s", path, who)
}

// CheckUnreadable is for macOS, whose folders pass their access lists on to the files made
// in them whatever their modes. On Windows it judges no folder's readers.
func CheckUnreadable(string) error { return nil }

// trusted is the current user, SYSTEM or the Administrators group, or the creator of what a
// folder will hold, which is the owner when they write it.
func trusted(sid, me *windows.SID) bool {
	return sid.Equals(me) || sid.IsWellKnown(windows.WinLocalSystemSid) || sid.IsWellKnown(windows.WinBuiltinAdministratorsSid) || sid.IsWellKnown(windows.WinCreatorOwnerSid)
}

// grantee names the first account that sd's access list grants any of rights, to verb
// path, and that isn't trusted, or returns "". Writing counts entries that only pass on to
// what a folder will hold.
func grantee(path string, sd *windows.SECURITY_DESCRIPTOR, me *windows.SID, rights windows.ACCESS_MASK, verb string) (string, error) {
	dacl, _, err := sd.DACL()
	if errors.Is(err, windows.ERROR_OBJECT_NOT_FOUND) || (err == nil && dacl == nil) {
		return "", notPrivate(fmt.Sprintf("%s has no access list, so anyone can %s it", path, verb))
	}
	if err != nil {
		return "", err
	}
	for i := range uint32(dacl.AceCount) {
		var ace *windows.ACCESS_ALLOWED_ACE
		if err := windows.GetAce(dacl, i, &ace); err != nil {
			return "", err
		}
		if ace.Header.AceType != windows.ACCESS_ALLOWED_ACE_TYPE || (rights != writeRights && ace.Header.AceFlags&windows.INHERIT_ONLY_ACE != 0) || ace.Mask&rights == 0 {
			continue
		}
		sid := (*windows.SID)(unsafe.Pointer(&ace.SidStart))
		if trusted(sid, me) {
			continue
		}
		who := sid.String()
		if account, domain, _, err := sid.LookupAccount(""); err == nil {
			who = account
			if domain != "" {
				who = domain + `\` + account
			}
		}
		return who, nil
	}
	return "", nil
}

// createTemp makes a new file in dir, named by pattern from the runtime's random source as
// os.CreateTemp does, with a protected access list granting the current user alone from the
// moment it exists, not the one it would inherit from dir: a handle opened in the gap would
// keep its access.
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
		name := filepath.Join(dir, strings.Replace(pattern, "*", strconv.FormatUint(rand.Uint64(), 16), 1))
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
// instant, and to open a file while another process replaces it. A rename over a folder
// fails at once, as on Unix, since waiting won't move the folder. A rename is written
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
		err := windows.MoveFileEx(from16, to16, windows.MOVEFILE_REPLACE_EXISTING|windows.MOVEFILE_WRITE_THROUGH)
		if err == nil {
			return nil
		}
		if info, statErr := os.Lstat(to); statErr == nil && info.IsDir() {
			err = syscall.EISDIR
		}
		return &os.LinkError{Op: "rename", Old: from, New: to, Err: err}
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
