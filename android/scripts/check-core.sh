#!/usr/bin/env bash
# The Go checks for android/core, as CI's "Go core" step runs them: gofmt, both vets, the race
# tests and govulncheck on the host and on android/arm64. Takes no arguments, runs from any
# directory, and exits non-zero on the first failure.
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/../core"
# The Go that builds the core (scripts/build-android-core.sh), not this computer's: govulncheck
# judges the standard library of the Go it runs with.
GOTOOLCHAIN="go$(awk '$1 == "go" { print $2 }' go.mod)"
export GOTOOLCHAIN

unformatted="$(gofmt -l .)"
if [ -n "$unformatted" ]; then
  echo "gofmt needed:"
  echo "$unformatted"
  exit 1
fi
go vet ./...
GOOS=android GOARCH=arm64 CGO_ENABLED=0 go vet ./...
go test -race -count=1 ./...
# govulncheck built with the same Go, in a folder of this run's own.
bin="$(mktemp -d)"
trap 'rm -r "$bin"' EXIT
GOBIN="$bin" go install golang.org/x/vuln/cmd/govulncheck@v1.8.0
# The release gate, which scans the core as built (cgo on), is android/scripts/verify-bundle.sh.
"$bin/govulncheck" ./...
GOOS=android GOARCH=arm64 CGO_ENABLED=0 "$bin/govulncheck" ./...
