package jsonfile

import (
	"cmp"
	"encoding/binary"
	"errors"
	"os"
	"slices"
	"syscall"
	"testing"

	"golang.org/x/sys/unix"
)

// A folder its private group may write into passes, but not when its POSIX access list
// has a named user or group entry that can write, since the group bits are then those
// entries' mask. A named entry that only reads and searches passes. The list names uid or
// gid 65534, so no second account is needed.
func TestCheckFolderOfNamedEntries(t *testing.T) {
	for _, c := range []struct {
		tag, perm uint32
		refused   bool
	}{{0x02, 7, true}, {0x08, 7, true}, {0x02, 5, false}} {
		dir := t.TempDir()
		// Tag, permissions and id, in order of tag as the kernel takes them: the owner, the
		// owning group, the mask, others, and the named entry.
		entries := [][3]uint32{{0x01, 7, ^uint32(0)}, {0x04, 7, ^uint32(0)}, {0x10, 7, ^uint32(0)}, {0x20, 5, ^uint32(0)}, {c.tag, c.perm, 65534}}
		slices.SortFunc(entries, func(a, b [3]uint32) int { return cmp.Compare(a[0], b[0]) })
		acl := binary.LittleEndian.AppendUint32(nil, 2)
		for _, e := range entries {
			acl = binary.LittleEndian.AppendUint16(acl, uint16(e[0]))
			acl = binary.LittleEndian.AppendUint16(acl, uint16(e[1]))
			acl = binary.LittleEndian.AppendUint32(acl, e[2])
		}
		if err := unix.Setxattr(dir, "system.posix_acl_access", acl, 0); errors.Is(err, unix.EOPNOTSUPP) {
			t.Skip("this file system keeps no POSIX access lists")
		} else if err != nil {
			t.Fatal(err)
		}
		info, err := os.Stat(dir)
		if err != nil {
			t.Fatal(err)
		}
		if info.Mode().Perm() != 0o775 || !privateGroup(os.Getuid(), info.Sys().(*syscall.Stat_t).Gid) {
			t.Skipf("the folder is mode %v in a group that isn't the account's private one, so it doesn't pass by the group's write", info.Mode().Perm())
		}
		f, openErr := OpenFolderOf(dir, os.Getuid())
		if openErr == nil {
			f.Close()
		}
		for name, err := range map[string]error{"CheckFolderOf": CheckFolderOf(dir, os.Getuid()), "OpenFolderOf": openErr} {
			var listErr *AccessListError
			if !c.refused && err != nil || c.refused && (!errors.As(err, &listErr) || listErr.Entry != -1 || !errors.Is(err, ErrNotPrivate) ||
				err.Error() != dir+" has an access list that lets other accounts write into it") {
				t.Errorf("%s, a named entry with tag %#x and permissions %o: %v", name, c.tag, c.perm, err)
			}
		}
	}
}
