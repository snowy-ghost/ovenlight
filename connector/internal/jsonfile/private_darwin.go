package jsonfile

import (
	"encoding/binary"
	"os"
	"syscall"
	"unsafe"

	"golang.org/x/sys/unix"
)

// An access list's rights and kinds, from XNU's sys/kauth.h. writeRights and readRights
// are Windows' (private_windows.go), right for right.
const (
	aceKind       = 0xf    // KAUTH_ACE_KINDMASK
	aceAllow      = 1      // KAUTH_ACE_PERMIT
	readData      = 1 << 1 // list, on a folder
	addFile       = 1 << 2
	deleteSelf    = 1 << 4
	addFolder     = 1 << 5
	deleteChild   = 1 << 6
	writeSecurity = 1 << 12
	changeOwner   = 1 << 13
	genericAll    = 1 << 21
	genericWrite  = 1 << 23
	genericRead   = 1 << 24
	writeRights   = addFile | addFolder | deleteSelf | deleteChild | writeSecurity | changeOwner | genericWrite | genericAll
	readRights    = readData | genericRead | genericAll | writeSecurity | changeOwner
	filesecMagic  = 0x012cc16d // KAUTH_FILESEC_MAGIC
)

// listRefusal is the AccessListError for path's access list, or f's when f isn't nil, or
// nil. It refuses for the first allow entry that grants anyone, whatever its inherit flags,
// a right in writeRights, or with read in readRights. It doesn't map an entry back to the
// owner, which no call short of the directory service does, so an entry naming them
// counts too. It refuses a list the connector is refused reading, as an entry denying
// the owner readsecurity hides it. Any other failure counts as no list, leaving the mode
// bits to decide, and so does a refused path that can't be looked up either, which a
// parent that denies searching causes.
func listRefusal(path string, f *os.File, read bool) error {
	buf := make([]byte, 4096) // a list holds 128 entries at most: 3116 bytes with its header
	errno := getattrlist(path, f, unix.ATTR_CMN_EXTENDED_SECURITY, buf)
	if (errno == syscall.EACCES || errno == syscall.EPERM) && (f != nil || getattrlist(path, nil, unix.ATTR_CMN_OBJTYPE, buf) == 0) {
		return &AccessListError{Path: path, Entry: -1, Hidden: true}
	} else if errno != 0 {
		return nil
	}
	rights, verb := uint32(writeRights), "write into"
	if read {
		rights, verb = readRights, "read"
	}
	if i := firstEntry(buf, rights); i >= 0 {
		return &AccessListError{Path: path, Entry: i, verb: verb}
	}
	return nil
}

// getattrlist reads the common attributes in want, and which it returned, into buf: of
// f when f isn't nil, else of path.
func getattrlist(path string, f *os.File, want uint32, buf []byte) (errno syscall.Errno) {
	attrs := unix.Attrlist{Bitmapcount: unix.ATTR_BIT_MAP_COUNT, Commonattr: unix.ATTR_CMN_RETURNED_ATTRS | want}
	if f != nil {
		conn, err := f.SyscallConn()
		if err == nil {
			err = conn.Control(func(fd uintptr) {
				_, _, errno = unix.Syscall6(unix.SYS_FGETATTRLIST, fd, uintptr(unsafe.Pointer(&attrs)),
					uintptr(unsafe.Pointer(&buf[0])), uintptr(len(buf)), unix.FSOPT_PACK_INVAL_ATTRS, 0)
			})
		}
		if err != nil {
			return syscall.EINVAL
		}
		return errno
	}
	p, err := unix.BytePtrFromString(path)
	if err != nil {
		return syscall.EINVAL
	}
	// Each pointer is converted in the call's arguments, which keeps what it points to alive.
	_, _, errno = unix.Syscall6(unix.SYS_GETATTRLIST, uintptr(unsafe.Pointer(p)), uintptr(unsafe.Pointer(&attrs)),
		uintptr(unsafe.Pointer(&buf[0])), uintptr(len(buf)), unix.FSOPT_PACK_INVAL_ATTRS, 0)
	return errno
}

// firstEntry reads getattrlist's answer in buf: its length, the attributes returned, then
// the list's place as an offset from itself and a length. The list is a kauth_filesec: its
// magic, the owner's and group's GUIDs, a count, flags, then 24-byte entries of a GUID,
// flags and rights, in the byte order the magic shows. Not returned, or not readable as
// one, is none.
func firstEntry(buf []byte, rights uint32) int {
	host := binary.LittleEndian // arm64 and amd64 alike
	if host.Uint32(buf[4:])&unix.ATTR_CMN_EXTENDED_SECURITY == 0 {
		return -1
	}
	start := 24 + int(int32(host.Uint32(buf[24:])))
	size := int(host.Uint32(buf[28:]))
	if start < 32 || size < 44 || start+size > min(len(buf), int(host.Uint32(buf))) {
		return -1
	}
	sec := buf[start : start+size]
	var order binary.ByteOrder = binary.LittleEndian
	if order.Uint32(sec) != filesecMagic {
		if order = binary.BigEndian; order.Uint32(sec) != filesecMagic {
			return -1
		}
	}
	count := int(order.Uint32(sec[36:])) // KAUTH_FILESEC_NOACL, all ones, is too many
	if 44+24*count > size {
		return -1
	}
	for i := range count {
		entry := sec[44+24*i:]
		if order.Uint32(entry[16:])&aceKind == aceAllow && order.Uint32(entry[20:])&rights != 0 {
			return i
		}
	}
	return -1
}
