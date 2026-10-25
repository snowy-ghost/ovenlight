package main

import (
	"golang.org/x/sys/unix"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
)

// timeMachineExclusion is the attribute tmutil addexclusion sets for a sticky exclusion,
// which needs no root and goes wherever the folder does. Its value is a binary property
// list of the string com.apple.backupd.
const timeMachineExclusion = "com.apple.metadata:com_apple_backup_excludeItem"

var timeMachineExcluded = []byte("bplist00_\x10\x11com.apple.backupd\x08" +
	"\x00\x00\x00\x00\x00\x00\x01\x01" + "\x00\x00\x00\x00\x00\x00\x00\x01" +
	"\x00\x00\x00\x00\x00\x00\x00\x00" + "\x00\x00\x00\x00\x00\x00\x00\x1c")

// keepOutOfBackups makes dir and marks it as tmutil addexclusion does, so Time Machine
// leaves it out.
func keepOutOfBackups(dir string) error {
	if err := jsonfile.MkdirPrivate(dir); err != nil {
		return err
	}
	return unix.Setxattr(dir, timeMachineExclusion, timeMachineExcluded, 0)
}
