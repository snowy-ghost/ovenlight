package jsonfile

import (
	"encoding/binary"
	"errors"
	"os"

	"golang.org/x/sys/unix"
)

// namedWriters is the AccessListError for path's POSIX access list, or f's when f isn't
// nil, when it has an entry for a named user or group that can write, or nil. The kernel
// masks those entries with the group bits, so they count only where the group bits let
// write. It refuses a list the connector is refused reading. No list, a file system
// without them, any other failure, or a list that doesn't parse, is none.
func namedWriters(path string, f *os.File) error {
	const name = "system.posix_acl_access"
	get := func(buf []byte) (int, error) {
		if f == nil {
			return unix.Getxattr(path, name, buf)
		}
		conn, err := f.SyscallConn()
		if err != nil {
			return 0, err
		}
		n, getErr := 0, error(nil)
		if err := conn.Control(func(fd uintptr) { n, getErr = unix.Fgetxattr(int(fd), name, buf) }); err != nil {
			return 0, err
		}
		return n, getErr
	}
	size, err := get(nil)
	if err == nil && size >= 4 {
		acl := make([]byte, size)
		if size, err = get(acl); err == nil && size >= 4 && size <= len(acl) {
			return writers(path, acl[:size])
		}
	}
	if errors.Is(err, unix.EACCES) || errors.Is(err, unix.EPERM) {
		return &AccessListError{Path: path, Entry: -1, Hidden: true}
	}
	return nil
}

// writers reads acl, a version, 2, then 8-byte entries of a tag, permissions and an id,
// little-endian.
func writers(path string, acl []byte) error {
	if binary.LittleEndian.Uint32(acl) != 2 || (len(acl)-4)%8 != 0 {
		return nil
	}
	for e := acl[4:]; len(e) >= 8; e = e[8:] {
		tag, perm := binary.LittleEndian.Uint16(e), binary.LittleEndian.Uint16(e[2:])
		if (tag == 0x02 || tag == 0x08) && perm&0x2 != 0 { // ACL_USER or ACL_GROUP, with ACL_WRITE
			return &AccessListError{Path: path, Entry: -1, verb: "write into"}
		}
	}
	return nil
}
