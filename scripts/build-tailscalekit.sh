#!/bin/bash
# Builds TailscaleKit.xcframework (device + simulator) from tailscale/libtailscale at a
# pinned commit into Frameworks/, which is gitignored. Cached: a second run with the
# same pin does nothing. Pass --force to rebuild.
set -euo pipefail

# Pinned upstream commit (libtailscale 0.2.0). Bump
# deliberately: rerun, then test the embedded node end to end before shipping.
LIBTAILSCALE_REPO=https://github.com/tailscale/libtailscale.git
LIBTAILSCALE_COMMIT=d1dc45d039edb7759ecbee6ba2aea0c4bca884b8
# -trimpath keeps the build machine's file paths, such as /Users/<name>/go, out of the binary.
GO_FLAGS=-trimpath
# ts_omit_debug drops the node's debug LocalAPI, pprof and debug HTTP handlers, which
# Ovenlight never calls. ts_omit_peerapiserver drops the server other nodes reach the phone
# through: nothing uses it, and its DNS endpoint answers any untagged node of the same user,
# which an inviter can arrange for a guest's node, from the phone's own networks.
# ts_omit_cachenetmap keeps a node from starting on a saved network map, which would hide a
# guest's removal from the tailnet. ts_omit_webclient leaves out Tailscale's web client,
# which Ovenlight never serves, and the font and JavaScript bundle it embeds, as the
# connector's release does. libtailscale's Makefile has no knob for tags, so it is edited.
BUILD_TAGS=ios,ts_omit_debug,ts_omit_peerapiserver,ts_omit_cachenetmap,ts_omit_webclient
# Every node would otherwise upload its logs to log.tailscale.com, guests' phones
# included. The knob is read in Go, so it is set from a Go init: a setenv from Swift
# comes after the Go runtime has copied the environment. logtail.Disable keeps tsnet from
# buffering the backend log, sign-in links included, in tailscaled.log*.txt in the node's folder.
NO_LOGS_FILE=ovenlight_nologs.go
# tsnet's loopback SOCKS5 proxy dials any address a page names, the phone's loopback and
# local network included. libtailscale/ holds the guarded proxy that stands in for it, by
# Android's rules, with its tests, which run against the pinned modules before each build.
PATCH_DIR=scripts/libtailscale
# The licenses of libtailscale and everything it links, in each framework slice, for the
# app's Acknowledgements screen.
NOTICES=THIRD_PARTY_NOTICES.txt

# No Go workspace, go env file or GOFLAGS of this computer's changes what's built, which
# the stamp below wouldn't show, as for the connector's release. Nor does the shell's module
# proxy or checksum database: every module and toolchain comes through Go's default proxy and
# is checked against sum.golang.org. Nor do its cgo flags, which the clang wrappers don't need.
# Only the caches stay where that file puts them, read with the local go so that nothing is
# fetched before these are set.
GOCACHE="$(GOTOOLCHAIN=local go env GOCACHE)"
GOMODCACHE="$(GOTOOLCHAIN=local go env GOMODCACHE)"
export GOCACHE GOMODCACHE GOENV=off GOWORK=off GOPROXY=https://proxy.golang.org,direct GOSUMDB=sum.golang.org
unset GOFLAGS GONOSUMDB GOPRIVATE GONOPROXY GOINSECURE CGO_CFLAGS CGO_CPPFLAGS CGO_CXXFLAGS CGO_LDFLAGS

root="$(cd "$(dirname "$0")/.." && pwd)"
# The proxy's dial rules are the same Go text on both phones, written twice: the iPhone's in
# libtailscale/, Android's in android/core. Each declaration below must read the same in both.
decl() { # prints the top-level declaration named $2 in the Go file $1
  awk -v name="$2" '
    !on && ($1 == "func" || $1 == "var" || $1 == "const" || $1 == "type") && index($2, name) == 1 &&
      substr($2, length(name) + 1, 1) ~ /^[ (]?$/ { on = 1; print; if ($0 !~ /[{(]$/) exit; next }
    on { print; if ($0 ~ /^[})]/) exit }' "$1"
}
differ=""
for name in randomHex dialFirst interleave isTailnetName lowerASCII internet notInternet wellKnownNAT64 upstream; do
  ios="$(decl "$root/$PATCH_DIR/ovenlight_loopback.go" "$name")"
  [ -n "$ios" ] && [ "$ios" = "$(decl "$root/android/core/proxy.go" "$name")" ] || differ="$differ $name"
done
[ -z "$differ" ] || { echo "the phones' proxy rules differ between $PATCH_DIR/ovenlight_loopback.go and android/core/proxy.go:$differ" >&2; exit 1; }
# The tailscale.com it builds against, in place of libtailscale's own: the one
# android/core/go.mod pins, so both phones move together.
TAILSCALE_VERSION="$(awk '$1 == "tailscale.com" { print $2 }' "$root/android/core/go.mod")"
[ -n "$TAILSCALE_VERSION" ] || { echo "no tailscale.com in android/core/go.mod" >&2; exit 1; }
# Go is the release on that go.mod's go line, as for the Android core
# (scripts/build-android-core.sh). libtailscale's go.mod asks for 1.27.1 or later.
GO_TOOLCHAIN="$(awk '$1 == "go" { print "go" $2 }' "$root/android/core/go.mod")"
[ -n "$GO_TOOLCHAIN" ] || { echo "no go line in android/core/go.mod" >&2; exit 1; }
out="$root/Frameworks/TailscaleKit.xcframework"
stamp="$root/Frameworks/.tailscalekit-pin"
src="$root/build/libtailscale"
# A change to this script, android/core's modules, the notices script or the patch rebuilds
# the framework.
inputs_sum="$(cat "$0" "$root/android/core/go.mod" "$root/scripts/third-party-notices.sh" "$root/$PATCH_DIR"/* | shasum -a 256 | cut -d' ' -f1)"
want="$LIBTAILSCALE_COMMIT $TAILSCALE_VERSION $GO_TOOLCHAIN $GO_FLAGS $BUILD_TAGS $NO_LOGS_FILE $NOTICES $inputs_sum"

if [ "${1:-}" != "--force" ] && [ -d "$out" ] && [ -f "$stamp" ] && [ "$(cat "$stamp")" = "$want" ]; then
  echo "TailscaleKit.xcframework is current ($LIBTAILSCALE_COMMIT)"
  exit 0
fi

if [ ! -d "$src/.git" ]; then
  git clone --quiet "$LIBTAILSCALE_REPO" "$src"
fi
if ! git -C "$src" cat-file -e "$LIBTAILSCALE_COMMIT^{commit}" 2>/dev/null; then
  git -C "$src" fetch --quiet origin
fi
git -C "$src" checkout --quiet --force "$LIBTAILSCALE_COMMIT"
git -C "$src" clean -fdxq
sed -i '' "s/-tags ios /-tags $BUILD_TAGS /" "$src/Makefile"
grep -q -- "-tags $BUILD_TAGS " "$src/Makefile" || { echo "couldn't set build tags in libtailscale's Makefile" >&2; exit 1; }
cat > "$src/$NO_LOGS_FILE" <<'EOF'
package main

import (
	"tailscale.com/envknob"
	"tailscale.com/logtail"
)

func init() {
	envknob.SetNoLogsNoSupport()
	logtail.Disable()
}
EOF
cp "$root/$PATCH_DIR"/*.go "$src/"
sed -i '' 's/:= s\.s\.Loopback()/:= guardedLoopback(s.s)/; s/:= s\.s\.Up(context\.Background())/:= upServer(s.s)/; s/:= s\.s\.Close();/:= closeServer(s.s);/' "$src/tailscale.go"
[ "$(grep -c -e 'guardedLoopback(s\.s)' -e 'upServer(s\.s)' -e 'closeServer(s\.s)' "$src/tailscale.go")" = 3 ] &&
  ! grep -q -e 's\.s\.Loopback()' -e 's\.s\.Up(' -e 's\.s\.Close()' "$src/tailscale.go" ||
  { echo "couldn't point libtailscale's loopback, up and close at the guarded proxy" >&2; exit 1; }
export GOTOOLCHAIN="$GO_TOOLCHAIN"
(cd "$src" && go get "tailscale.com@$TAILSCALE_VERSION" &&
  [ "$(go list -m tailscale.com)" = "tailscale.com $TAILSCALE_VERSION" ]) ||
  { echo "raising tailscale.com to $TAILSCALE_VERSION failed or left another tailscale.com; check the pin" >&2; exit 1; }
# Every module the iPhone links is at android/core's version, so a version raised there
# raises both phones. ship-testflight's govulncheck of the framework (.shipit.conf) finds what
# only the iPhone reaches. A module android/core lacks, or one libtailscale needs above
# android/core's version, stops the build until android/core requires it.
linked() {
  (cd "$src" && GOOS=ios GOARCH=arm64 CGO_ENABLED=1 go list -deps -tags "$BUILD_TAGS" \
    -f '{{with .Module}}{{if not .Main}}{{.Path}}@{{.Version}}{{end}}{{end}}' . | LC_ALL=C sort -u)
}
core_modules="$(cd "$root/android/core" && go list -m -f '{{.Path}}@{{with .Replace}}{{.Version}}{{else}}{{.Version}}{{end}}' all)"
at_core() { awk -F@ 'NR == FNR { v[$1] = $2; next } { print $1 "@" ($1 in v ? v[$1] : "none") }' <(echo "$core_modules") -; }
want_modules="$(linked | at_core)"
missing="$(sed -n 's/@none$//p' <<<"$want_modules")"
[ -z "$missing" ] || { printf 'the iPhone links modules outside the module graph of android/core, which no scan of android/core covers; make android/core import them (a require alone goes at the next go mod tidy):\n%s\n' "$missing" >&2; exit 1; }
# shellcheck disable=SC2086
got="$(cd "$src" && go get $want_modules 2>&1)" || { echo "$got" >&2; exit 1; }
[ -z "$got" ] || echo "$got" >&2
if grep -q '^go: downgraded' <<<"$got"; then
  echo "libtailscale needs these above android/core's versions: raise them in android/core/go.mod" >&2
  exit 1
fi
now="$(linked)"
[ "$now" = "$(at_core <<<"$now")" ] ||
  { echo "the iPhone still links modules at other versions than android/core's:" >&2; diff <(echo "$now") <(at_core <<<"$now") >&2; exit 1; }
# On this computer, so without the ios tag. The end-to-end test runs its own control
# server, and skips the public site when offline.
(cd "$src" && go test -count=1 -run '^TestOvenlight|^TestConn$' -tags "${BUILD_TAGS#ios,}" .) ||
  { echo "the guarded loopback proxy's tests failed" >&2; exit 1; }

# The device slice is arm64 and the simulator's arm64 and x86_64; they link the same modules.
for arch in arm64 amd64; do
  (cd "$src" && GOOS=ios GOARCH="$arch" CGO_ENABLED=1 \
    "$root/scripts/third-party-notices.sh" . -tags "$BUILD_TAGS") > "$src/notices-$arch.txt"
done
cmp -s "$src/notices-arm64.txt" "$src/notices-amd64.txt" ||
  { echo "arm64 and amd64 link different modules: merge their notices" >&2; exit 1; }
{
  title="github.com/tailscale/libtailscale $LIBTAILSCALE_COMMIT"
  printf '%s\n%s\n\n' "$title" "${title//?/=}"
  cat "$src/LICENSE"
  printf '\n\n'
  cat "$src/notices-arm64.txt"
} > "$src/$NOTICES"

echo "building TailscaleKit at $LIBTAILSCALE_COMMIT with $GO_TOOLCHAIN, tags $BUILD_TAGS (several minutes)"
# Apple's tools first: libtailscale's scripts expect Xcode's clang and rsync.
(cd "$src/swift" && PATH="/usr/bin:/bin:/usr/sbin:/sbin:$PATH" GOFLAGS="$GO_FLAGS" make ios-fat)

built="$src/swift/build/Build/Products/Release-iphonefat/TailscaleKit.xcframework"
[ -d "$built" ] || { echo "no xcframework at $built" >&2; exit 1; }
rm -rf "$out"
mkdir -p "$(dirname "$out")"
cp -R "$built" "$out"
# Apple wants a privacy manifest in each framework that calls a required-reason API; the
# app's own doesn't cover it. Go's runtime and os package use mach_absolute_time and the
# stat family.
for fw in "$out"/*/TailscaleKit.framework; do
  cp "$src/$NOTICES" "$fw/$NOTICES"
  cat > "$fw/PrivacyInfo.xcprivacy" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>NSPrivacyTracking</key>
	<false/>
	<key>NSPrivacyTrackingDomains</key>
	<array/>
	<key>NSPrivacyCollectedDataTypes</key>
	<array/>
	<key>NSPrivacyAccessedAPITypes</key>
	<array>
		<dict>
			<key>NSPrivacyAccessedAPIType</key>
			<string>NSPrivacyAccessedAPICategorySystemBootTime</string>
			<key>NSPrivacyAccessedAPITypeReasons</key>
			<array>
				<string>35F9.1</string>
			</array>
		</dict>
		<dict>
			<key>NSPrivacyAccessedAPIType</key>
			<string>NSPrivacyAccessedAPICategoryFileTimestamp</string>
			<key>NSPrivacyAccessedAPITypeReasons</key>
			<array>
				<string>C617.1</string>
			</array>
		</dict>
	</array>
</dict>
</plist>
EOF
done
echo "$want" > "$stamp"
echo "TailscaleKit.xcframework -> $out"
