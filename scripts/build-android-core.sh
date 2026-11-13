#!/bin/bash
# Builds the Android app's Go core (android/core, over tsnet) with gomobile into
# android/app/libs/ovenlight-core.aar, which is gitignored, with the licenses of what it
# links beside it. Cached: a second run with the same inputs does nothing. Gradle runs it
# before every build.
#
#   scripts/build-android-core.sh [--dev] [--force]
#
# --dev builds arm64-v8a only, for the mini's emulators; otherwise it builds the release
# set. --force rebuilds.
set -euo pipefail

# -trimpath keeps the build machine's file paths out of the compiled code (passed to gomobile
# below). The build info still names android/core's folder, which gomobile's module replaces it
# with, so a library built elsewhere differs in that one path.
GO_FLAGS=-trimpath
RELEASE_TARGETS=android/arm64,android/arm,android/amd64
DEV_TARGETS=android/arm64
# gomobile links with the NDK's clang. Ask for 16 KB pages whatever its default.
LDFLAGS="-s -w -extldflags=-Wl,-z,max-page-size=16384"
JAVA_PACKAGE=com.snowyghost.ovenlight

root="$(cd "$(dirname "$0")/.." && pwd)"
core="$root/android/core"
# The core's build tags, which android/scripts/verify-bundle.sh checks the bundle for. As iOS:
# no debug LocalAPI handlers, no peerAPI server (its DNS endpoint would answer an inviter from
# the phone's own networks) and no saved netmap (a removed guest would stay hidden by an old one).
BUILD_TAGS="$(cat "$core/build-tags")"
# Go is the release on core/go.mod's go line, which also pins tailscale.com, and iOS builds
# with both (scripts/build-tailscalekit.sh). Keep it at the latest 1.27 patch release: it
# carries the standard library's security fixes.
GO_TOOLCHAIN="$(awk '$1 == "go" { print "go" $2 }' "$core/go.mod")"
[ -n "$GO_TOOLCHAIN" ] || { echo "no go line in android/core/go.mod" >&2; exit 1; }
libs="$root/android/app/libs"
out="$libs/ovenlight-core.aar"
notices="$libs/THIRD_PARTY_NOTICES.txt"
stamp="$libs/.ovenlight-core-inputs"
work="$root/build/android-core"

targets=$RELEASE_TARGETS
force=
for arg in "$@"; do
  case $arg in
  --dev) targets=$DEV_TARGETS ;;
  --force) force=1 ;;
  *) echo "usage: build-android-core.sh [--dev] [--force]" >&2; exit 2 ;;
  esac
done

prop() { sed -n "s/^$1=//p" "$root/android/gradle.properties"; }
ndk_version="$(prop ovenlight.ndkVersion)"
min_sdk="$(prop ovenlight.minSdk)"
[ -n "$ndk_version" ] && [ -n "$min_sdk" ] || { echo "no NDK or minSdk in android/gradle.properties" >&2; exit 1; }
: "${ANDROID_HOME:?set ANDROID_HOME to the Android SDK}"
: "${JAVA_HOME:?set JAVA_HOME to JDK 21}"
ndk="$ANDROID_HOME/ndk/$ndk_version"
[ -d "$ndk" ] || { echo "no NDK $ndk_version in $ANDROID_HOME/ndk" >&2; exit 1; }

# Everything that goes into the library: the core's files, the connector's package seal
# and go.mod, which the core requires from its folder, the settings above, the NDK and the
# notices script.
inputs() {
  echo "$GO_TOOLCHAIN $GO_FLAGS $BUILD_TAGS $LDFLAGS $JAVA_PACKAGE $ndk_version $min_sdk $1"
  (cd "$core" && find . -type f \( -name '*.go' -o -name go.mod -o -name go.sum \) | LC_ALL=C sort | xargs shasum -a 256)
  (cd "$root/connector" && find seal go.mod -type f | LC_ALL=C sort | xargs shasum -a 256)
  cat "$root/scripts/third-party-notices.sh" "$0" | shasum -a 256
}
want="$(inputs "$targets" | shasum -a 256 | cut -d' ' -f1)"
release="$(inputs "$RELEASE_TARGETS" | shasum -a 256 | cut -d' ' -f1)"
if [ -z "$force" ] && [ -f "$out" ] && [ -f "$notices" ] && [ -f "$stamp" ]; then
  have="$(cat "$stamp")"
  # A release build serves a dev build too.
  if [ "$have" = "$want" ] || [ "$have" = "$release" ]; then
    echo "ovenlight-core.aar is current"
    exit 0
  fi
fi

# No Go workspace, go env file or GOFLAGS of this computer's changes what's built, which
# the stamp above wouldn't show, nor the shell's module proxy, checksum database or cgo
# flags, as for iOS (scripts/build-tailscalekit.sh). gomobile hands cgo the NDK's clang for
# each ABI, which needs no flags of the caller's, and a caller's CGO_LDFLAGS would be linked
# into the library. Only the caches stay where that file puts them.
GOCACHE="$(GOTOOLCHAIN=local go env GOCACHE)"
GOMODCACHE="$(GOTOOLCHAIN=local go env GOMODCACHE)"
export GOCACHE GOMODCACHE GOENV=off GOWORK=off GOPROXY=https://proxy.golang.org,direct GOSUMDB=sum.golang.org
unset GOFLAGS GONOSUMDB GOPRIVATE GONOPROXY GOINSECURE CGO_CFLAGS CGO_CPPFLAGS CGO_CXXFLAGS CGO_LDFLAGS

export GOTOOLCHAIN="$GO_TOOLCHAIN" ANDROID_NDK_HOME="$ndk"
mkdir -p "$work/bin" "$libs"
# gomobile and gobind at the versions core/go.mod's tool lines pin. gomobile finds gobind
# on PATH.
(cd "$core" && go build -o "$work/bin/" golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind)
export PATH="$work/bin:$PATH"

echo "building ovenlight-core.aar for $targets with $GO_TOOLCHAIN and NDK $ndk_version"
rm -f "$work/ovenlight-core.aar" "$work/ovenlight-core-sources.jar"
(cd "$core" && gomobile bind -target "$targets" -androidapi "$min_sdk" -javapkg "$JAVA_PACKAGE" \
  -tags "$BUILD_TAGS" $GO_FLAGS -ldflags "$LDFLAGS" -o "$work/ovenlight-core.aar" .)

# gomobile's R8 rule keeps everything under -javapkg, which would keep the whole app. Only
# the bound package and its glue are reached through JNI.
printf '%s\n' '-keep class go.** { *; }' '-keep class com.snowyghost.ovenlight.core.** { *; }' > "$work/proguard.txt"
# Dated like gomobile's own entries, so the library stays the same from build to build.
touch -t 198001010000 "$work/proguard.txt"
(cd "$work" && zip -q ovenlight-core.aar proguard.txt)

# The licenses of what each ABI links, for the app's Acknowledgements. The ABIs link the
# same modules, or the build stops.
first=
for t in ${targets//,/ }; do
  arch="${t#android/}"
  GOOS=android GOARCH="$arch" CGO_ENABLED=1 "$root/scripts/third-party-notices.sh" "$core" -tags "$BUILD_TAGS" > "$work/notices-$arch.txt"
  if [ -z "$first" ]; then
    first="$arch"
  else
    cmp -s "$work/notices-$first.txt" "$work/notices-$arch.txt" ||
      { echo "$first and $arch link different modules: merge their notices" >&2; exit 1; }
  fi
done

rm -f "$stamp"
mv "$work/ovenlight-core.aar" "$out"
cp "$work/notices-$first.txt" "$notices"
echo "$want" > "$stamp"
echo "ovenlight-core.aar -> $out"
