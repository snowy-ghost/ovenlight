//go:build unix && !darwin

package main

import (
	"path/filepath"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
)

// cacheDirTag is a cache directory tag (https://bford.info/cachedir/): its first line
// is what the tools read.
const cacheDirTag = "Signature: 8a477f597d28d172789f06886806bc55\n" +
	"# Ovenlight's Keep Warm copies, which stay out of backups.\n"

// keepOutOfBackups makes dir and tags it, so borg, restic or tar run with
// --exclude-caches leaves it out.
func keepOutOfBackups(dir string) error {
	if err := jsonfile.MkdirPrivate(dir); err != nil {
		return err
	}
	return jsonfile.WriteFile(filepath.Join(dir, "CACHEDIR.TAG"), []byte(cacheDirTag))
}
