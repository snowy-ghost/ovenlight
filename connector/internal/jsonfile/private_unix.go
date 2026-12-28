//go:build !windows

package jsonfile

import (
	"errors"
	"fmt"
	"os"
	"os/user"
	"path/filepath"
	"strconv"
	"syscall"
)

// OwnsAlone reports whether uid owns f and f has no other name, judged by the file opened
// rather than by a name looked up again. A second name is a hard link, which another
// account can make to a file it doesn't own.
func OwnsAlone(f *os.File, uid int) (bool, error) {
	info, err := f.Stat()
	if err != nil {
		return false, err
	}
	st, ok := info.Sys().(*syscall.Stat_t)
	return ok && int64(st.Uid) == int64(uid) && st.Nlink == 1, nil
}

// MkdirPrivate makes dir and any missing parents, enterable only by the owner.
func MkdirPrivate(dir string) error { return os.MkdirAll(dir, 0o700) }

// LabelPrivate is for Windows, whose sandboxed programs can otherwise read the owner's files.
func LabelPrivate(string) error { return nil }

// LabelReadable undoes LabelPrivate for a folder inside a private one, on Windows.
func LabelReadable(string) error { return nil }

// LabeledPrivate is for Windows, where a folder can lack LabelPrivate's label.
func LabeledPrivate(string) bool { return true }

// CheckPrivate refuses a file other users can read, by its mode or as CheckUnreadable does,
// or, on macOS, one whose own access list lets them write it.
func CheckPrivate(path string) error {
	info, err := os.Stat(path)
	if err != nil {
		return hiddenOr(path, err)
	}
	if info.Mode().Perm()&0o077 != 0 {
		return fmt.Errorf("%s is readable by other users (mode %v)", path, info.Mode().Perm())
	}
	if err := CheckUnreadable(path); err != nil {
		return err
	}
	return listRefusal(path, nil, false) // writers, who could put a credential of their own in its place
}

// CheckUnreadable refuses, on macOS, a file or folder whose access list lets other
// accounts read it, or the files a folder will hold, which take its inheritable entries
// whatever their modes, or one whose list it is refused reading. It judges no mode, and
// elsewhere refuses nothing.
func CheckUnreadable(path string) error { return listRefusal(path, nil, true) }

// hiddenOr is the refusal of path for a list it hides, which on macOS refuses the owner
// a stat too, if that's what err, a stat's failure, is from, and otherwise err.
func hiddenOr(path string, err error) error {
	if errors.Is(err, os.ErrPermission) {
		if hidden := listRefusal(path, nil, false); hidden != nil {
			return hidden
		}
	}
	return err
}

// OpenFolderFollowing follows any link in dir, then opens the folder it leads to as
// OpenFolderOf does. It returns the folder and the name it was opened by.
func OpenFolderFollowing(dir string, uid int) (*os.File, string, error) {
	resolved, err := filepath.EvalSymlinks(dir)
	if err != nil {
		return nil, "", err
	}
	f, err := OpenFolderOf(resolved, uid)
	if err != nil {
		return nil, "", err
	}
	return f, resolved, nil
}

// CheckFolderOf refuses a folder uid doesn't own or other users can write into, by its
// mode (a ModeError) or its access list (an AccessListError). Its group may write when that's
// uid's private group: their primary group, named after them, as Linux makes for each
// account, while a Mac's staff is shared.
func CheckFolderOf(dir string, uid int) error { return checkFolder(dir, uid, false) }

// CheckParentOf refuses a folder where another account could rename what uid makes in it:
// as CheckFolderOf, but root may own it, and its mode may let others write into it with
// the sticky bit set, as in /tmp, where only an entry's owner can rename it. On the path
// of an absolute dir, it also refuses a link in a folder others can write into, by its
// mode or its access list, unless uid or root owns the link, as in a sticky folder, where
// only the link's owner can replace it. Linux's fs.protected_symlinks, where it's on,
// stops uid following such a link there, and macOS has no such guard. It doesn't catch a
// link or folder of uid's inside a folder others can write into without the sticky bit,
// or inside another account's folder, where that account could replace it: refusing those
// would refuse honest layouts, such as a volume mounted to ignore ownership.
func CheckParentOf(dir string, uid int) error {
	for p := dir; p != filepath.Dir(p); p = filepath.Dir(p) {
		info, err := os.Lstat(p)
		if err != nil || info.Mode()&os.ModeSymlink == 0 {
			continue
		}
		up, err := os.Stat(filepath.Dir(p))
		if st, ok := info.Sys().(*syscall.Stat_t); ok && int(st.Uid) != uid && st.Uid != 0 &&
			(err != nil || up.Mode().Perm()&0o022 != 0 || listRefusal(filepath.Dir(p), nil, false) != nil) {
			return notPrivate(fmt.Sprintf("%s is a link another account could point somewhere else", p))
		}
	}
	return checkFolder(dir, uid, true)
}

// OpenFolderOf opens dir and refuses it as CheckFolderOf does, judging the folder it
// opened rather than the name, and refuses a link or a file there with ErrNotFolder. Read
// the folder through what it returns: a name another account swaps meanwhile, as it can
// its own entry in a sticky parent, then gets past no check.
func OpenFolderOf(dir string, uid int) (*os.File, error) {
	f, err := os.OpenFile(dir, os.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_DIRECTORY, 0)
	if errors.Is(err, syscall.ENOTDIR) || errors.Is(err, syscall.ELOOP) { // macOS says ENOTDIR for a link
		return nil, ErrNotFolder
	} else if err != nil {
		return nil, err
	}
	info, err := f.Stat()
	if err == nil {
		err = checkFolderInfo(dir, f, info, uid, false)
	}
	if err != nil {
		f.Close()
		return nil, err
	}
	return f, nil
}

func checkFolder(dir string, uid int, parent bool) error {
	info, err := os.Stat(dir)
	if err != nil {
		return hiddenOr(dir, err)
	}
	return checkFolderInfo(dir, nil, info, uid, parent)
}

// checkFolderInfo judges dir, opened as f when f isn't nil, by info. On macOS an access
// list entry that lets another account write into the folder counts whatever the mode
// says, and before the sticky bit, which such an entry overrides. On Linux the group's
// write that a private group may have also lets named entries write, so it doesn't pass
// when one can.
func checkFolderInfo(dir string, f *os.File, info os.FileInfo, uid int, parent bool) error {
	st, ok := info.Sys().(*syscall.Stat_t)
	if ok && int(st.Uid) != uid && !(parent && st.Uid == 0) {
		return notPrivate(fmt.Sprintf("%s is another user's folder", dir))
	}
	if err := listRefusal(dir, f, false); err != nil {
		return err
	}
	if parent && info.Mode()&os.ModeSticky != 0 {
		return nil
	}
	if perm := info.Mode().Perm(); perm&0o002 != 0 || perm&0o020 != 0 && !(ok && privateGroup(uid, st.Gid)) {
		return &ModeError{Path: dir, Mode: perm}
	} else if perm&0o020 != 0 {
		return namedWriters(dir, f)
	}
	return nil
}

// privateGroup says whether gid is uid's primary group and has their name.
func privateGroup(uid int, gid uint32) bool {
	u, err := user.LookupId(strconv.Itoa(uid))
	if err != nil || u.Gid != strconv.FormatUint(uint64(gid), 10) {
		return false
	}
	group, err := user.LookupGroupId(u.Gid)
	return err == nil && group.Name == u.Username
}

// createTemp is os.CreateTemp, which makes the file mode 0600.
func createTemp(dir, pattern string) (*os.File, error) { return os.CreateTemp(dir, pattern) }

// rename renames from over to, then syncs the directory so a power loss can't undo the
// rename. That sync is best effort, since some file systems refuse it: the file is saved
// either way.
func rename(from, to string) error {
	if err := os.Rename(from, to); err != nil {
		return err
	}
	if dir, err := os.Open(filepath.Dir(to)); err == nil {
		syncFile(dir)
		dir.Close()
	}
	return nil
}

func remove(path string) error { return os.Remove(path) }

func readFile(path string) ([]byte, error) { return os.ReadFile(path) }
