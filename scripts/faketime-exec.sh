#!/bin/sh
# go test -exec wrapper for check.sh full: runs the test binary with its wall clock a year
# ahead under libfaketime, monotonic time left as it is.
lib="$(brew --prefix libfaketime 2>/dev/null)/lib/faketime/libfaketime.1.dylib"
[ -f "$lib" ] || { echo "error: the connector's tests a year ahead need libfaketime: brew install libfaketime" >&2; exit 1; }
export DYLD_INSERT_LIBRARIES="$lib" DYLD_FORCE_FLAT_NAMESPACE=1 FAKETIME=+365d FAKETIME_DONT_FAKE_MONOTONIC=1
exec "$@"
