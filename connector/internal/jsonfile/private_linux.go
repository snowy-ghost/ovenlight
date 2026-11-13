package jsonfile

import (
	"encoding/binary"
	"os"

	"golang.org/x/sys/unix"
)

// namedWriters says whether path's POSIX access list, or f's when f isn't nil, has an
// entry for a named user or group that can write. The kernel masks those entries with the
// group bits, so they count only where the group bits let write. No list, a file system
// without them, or a list that doesn't parse, is none.
func namedWriters(path string, f *os.File) bool {
	const name = "system.posix_acl_access"
	get := func(buf []byte) (n int, err error) {
		if f == nil {
			return unix.Getxattr(path, name, buf)
		}
		conn, err := f.SyscallConn()
		if err == nil {
			err = conn.Control(func(fd uintptr) { n, err = unix.Fgetxattr(int(fd), name, buf) })
		}
		return n, err
	}
	size, err := get(nil)
	if err != nil || size < 4 {
		return false
	}
	acl := make([]byte, size)
	if size, err = get(acl); err != nil {
		return false
	}
	// A version, 2, then 8-byte entries of a tag, permissions and an id, little-endian.
	acl = acl[:size]
	if binary.LittleEndian.Uint32(acl) != 2 || (len(acl)-4)%8 != 0 {
		return false
	}
	for e := acl[4:]; len(e) >= 8; e = e[8:] {
		tag, perm := binary.LittleEndian.Uint16(e), binary.LittleEndian.Uint16(e[2:])
		if (tag == 0x02 || tag == 0x08) && perm&0x2 != 0 { // ACL_USER or ACL_GROUP, with ACL_WRITE
			return true
		}
	}
	return false
}
