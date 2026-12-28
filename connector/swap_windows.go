package main

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

// sinceBoot is how long ago Windows started, sleep included. A Fast Startup shutdown
// hibernates Windows rather than ending it, so this counts on through one.
// DurationSinceBoot is GetTickCount64, which counts sleep and hibernation, as Microsoft's
// Interrupt Time page says: https://learn.microsoft.com/en-us/windows/win32/sysinfo/interrupt-time
var sinceBoot = windows.DurationSinceBoot

// signedIn is when the connector's session signed in, or zero in session 0, where the
// task that runs with nobody signed in runs.
var signedIn = sessionLogon

// restartedSince reports whether Windows started, or the connector's session signed in,
// since at, the release's last counted start. Windows ends the connector at a restart or
// sign-out with no signal to mark a clean stop, so a boot or sign-in after that start
// stands in for one. A Fast Startup shutdown keeps Windows' boot time but signs every
// session out, so for the task that runs while you're signed in, the sign-in catches it.
// A sign-in later than now, from a clock pulled back since, doesn't count.
func restartedSince(at, now time.Time) bool {
	if now.Add(-sinceBoot()).After(at) {
		return true
	}
	in := signedIn()
	return in.After(at) && !in.After(now)
}

var procWTSQuerySessionInformation = windows.NewLazySystemDLL("wtsapi32.dll").NewProc("WTSQuerySessionInformationW")

// sessionLogon is when this process's session signed in, or zero when Windows can't say,
// as in session 0.
func sessionLogon() time.Time {
	// WTSINFOW, which WTSSessionInfo (24) returns for WTS_CURRENT_SESSION.
	type wtsInfo struct {
		State, SessionID uint32
		_                [6]uint32            // byte and frame counts
		_                [32 + 17 + 21]uint16 // station, domain and user names

		ConnectTime, DisconnectTime, LastInputTime, LogonTime, CurrentTime int64
	}
	var info *wtsInfo
	var n uint32
	if r, _, _ := procWTSQuerySessionInformation.Call(0, 0xFFFFFFFF, 24, uintptr(unsafe.Pointer(&info)), uintptr(unsafe.Pointer(&n))); r == 0 {
		return time.Time{}
	}
	defer windows.WTSFreeMemory(uintptr(unsafe.Pointer(info)))
	if n < uint32(unsafe.Sizeof(*info)) || info.LogonTime == 0 {
		return time.Time{}
	}
	ft := windows.Filetime{LowDateTime: uint32(info.LogonTime), HighDateTime: uint32(info.LogonTime >> 32)}
	return time.Unix(0, ft.Nanoseconds())
}

// replaceBinary puts next in place of installed, the running binary, which Windows renames
// but won't replace or delete. The old binaries nothing runs go first, as
// install.ps1 removes them, and an older .prev moves aside (an older ovenlight mcp may
// still run it). Then moveIn makes the running binary .prev and puts next in its place.
func replaceBinary(installed, next string) error {
	bin, prev := filepath.Dir(installed), prevBinary(installed)
	old, _ := filepath.Glob(filepath.Join(bin, "ovenlight.old*.exe"))
	for _, f := range old {
		os.Remove(f) // still running, or held: it goes next time
	}
	if exists(prev) {
		r, err := holdForRename(prev)
		if err != nil {
			return err
		}
		defer r.Close()
		if err := r.rename(oldBinary(bin)); err != nil {
			return err
		}
	}
	return moveIn(installed, next, prev)
}

// restorePrev puts .prev back in place of installed, the running binary, for a rollback,
// moving the running binary aside.
func restorePrev(installed string) error {
	return moveIn(installed, prevBinary(installed), oldBinary(filepath.Dir(installed)))
}

// moveIn puts from in place of installed, the running binary, which moves to aside, all
// in one folder: Windows renames a running .exe but won't replace one. installed is
// missing between those two renames, so whatever waits comes before them: both files are
// opened for renaming, each tried again while something such as antivirus holds it, and
// held, so the renames follow each other directly. When the second fails, the running
// binary goes back through its handle, tried every second until something is at the
// service's path again, since until then there's nothing there for the service to start.
func moveIn(installed, from, aside string) error {
	src, err := holdForRename(from)
	if err != nil {
		return err
	}
	defer src.Close()
	cur, err := holdForRename(installed)
	if err != nil {
		return err
	}
	defer cur.Close()
	if err := cur.rename(aside); err != nil {
		return err
	}
	betweenRenames()
	if err := src.rename(installed); err != nil {
		for cur.rename(installed) != nil && !exists(installed) {
			time.Sleep(time.Second)
		}
		return err
	}
	return nil
}

// betweenRenames runs between moveIn's renames, with nothing at the service's path, for
// a test to hold a rollback there.
var betweenRenames = func() {}

// oldBinary is a new name for a binary moved aside on Windows, as install.ps1 names them.
func oldBinary(bin string) string {
	return filepath.Join(bin, fmt.Sprintf("ovenlight.old-%d.exe", time.Now().UnixNano()))
}

// renameWait is how long a rename is tried while something such as antivirus
// holds a file. Nothing has moved yet while it waits.
const renameWait = 30 * time.Second

// renamer is a file held open for renaming, with DELETE access. It shares every access,
// so the running binary's own handles keep working, and anything that opens the file
// later without sharing a rename, such as antivirus, is kept out. A rename through it
// needs no new open, so nothing can make it wait.
type renamer struct{ h windows.Handle }

// holdForRename opens path for renaming, trying again for up to renameWait while something
// holds it.
func holdForRename(path string) (*renamer, error) {
	p, err := windows.UTF16PtrFromString(path)
	if err != nil {
		return nil, err
	}
	for end := time.Now().Add(renameWait); ; time.Sleep(100 * time.Millisecond) {
		h, err := windows.CreateFile(p, windows.DELETE, windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE|windows.FILE_SHARE_DELETE,
			nil, windows.OPEN_EXISTING, 0, 0)
		if err == nil {
			return &renamer{h}, nil
		}
		if errors.Is(err, os.ErrNotExist) || time.Now().After(end) {
			return nil, &os.PathError{Op: "open", Path: path, Err: err}
		}
	}
}

// rename moves the file to to. A name without its folder would be read against the
// current directory, so it's made absolute.
func (r *renamer) rename(to string) error {
	abs, err := filepath.Abs(to)
	if err != nil {
		return err
	}
	name, err := windows.UTF16FromString(abs)
	if err != nil {
		return err
	}
	// FILE_RENAME_INFO, its name ending in a NUL that FileNameLength leaves out.
	type renameInfo struct {
		Flags          uint32
		RootDirectory  windows.Handle
		FileNameLength uint32
		FileName       [1]uint16
	}
	var info renameInfo
	buf := make([]byte, unsafe.Offsetof(info.FileName)+uintptr(len(name))*2)
	in := (*renameInfo)(unsafe.Pointer(&buf[0]))
	in.FileNameLength = uint32(len(name)-1) * 2
	copy(unsafe.Slice(&in.FileName[0], len(name)), name)
	if err := windows.SetFileInformationByHandle(r.h, windows.FileRenameInfo, &buf[0], uint32(len(buf))); err != nil {
		return &os.LinkError{Op: "rename", New: to, Err: err}
	}
	return nil
}

func (r *renamer) Close() error { return windows.CloseHandle(r.h) }

// uninstallFolder is the folder under Program Files where install.ps1 keeps the uninstall
// script, with Program Files read from the system rather than an environment variable,
// and makeLockedFolder to make it, for an install from before that folder.
func uninstallFolder() (string, func(string) error) {
	programFiles, err := windows.KnownFolderPath(windows.FOLDERID_ProgramFiles, windows.KF_FLAG_DEFAULT)
	if err != nil {
		return "", nil
	}
	return filepath.Join(programFiles, uninstallFolderName), makeLockedFolder
}

// makeLockedFolder makes dir with the access list install.ps1 gives it, from the moment it
// exists: SYSTEM and Administrators have full control, Administrators own it, and it takes
// nothing from the folder it's in. A folder already there is kept as it is: under Program
// Files, only an administrator can have made it.
func makeLockedFolder(dir string) error {
	sd, err := windows.SecurityDescriptorFromString("O:BAD:P(A;OICI;FA;;;SY)(A;OICI;FA;;;BA)")
	if err != nil {
		return err
	}
	sa := &windows.SecurityAttributes{Length: uint32(unsafe.Sizeof(windows.SecurityAttributes{})), SecurityDescriptor: sd}
	name, err := windows.UTF16PtrFromString(dir)
	if err != nil {
		return err
	}
	if err := windows.CreateDirectory(name, sa); err != nil && !errors.Is(err, windows.ERROR_ALREADY_EXISTS) {
		return &os.PathError{Op: "mkdir", Path: dir, Err: err}
	}
	return nil
}
