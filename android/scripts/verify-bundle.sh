#!/bin/bash
# Checks a release bundle against what Play and the plan require: the SDK level, the
# Go core's three ABIs aligned to 16 KB pages, built without its debug handlers, peerAPI
# server and saved netmap, and with no Go code govulncheck finds vulnerable and reachable that
# day, the license notices, no permission beyond those allowed here, the camera and
# microphone not required, WebView metrics and Safe Browsing off, Firebase asleep at launch
# and drawing no notification itself, and nothing backed up or transferred.
# ship-play runs it as VERIFY_CMD, against the exact file it then uploads.
#
#   android/scripts/verify-bundle.sh <app-release.aab>
set -euo pipefail

aab="${1:?usage: verify-bundle.sh <app-release.aab>}"
[ -f "$aab" ] || { echo "no bundle at $aab"; exit 1; }
android="$(cd "$(dirname "$0")/.." && pwd)"
sdk="${ANDROID_HOME:?set ANDROID_HOME}"
prop() { sed -n "s/^$1=//p" "$android/gradle.properties"; }

bundletool() { "$android/scripts/bundletool.sh" "$@"; }

work="$(mktemp -d)"
trap 'rm -r "$work"' EXIT
fail() { echo "FAILED: $*"; exit 1; }

manifest="$work/manifest.xml"
bundletool dump manifest --bundle="$aab" > "$manifest"
attr() { bundletool dump manifest --bundle="$aab" --xpath "$1"; }

target="$(attr /manifest/uses-sdk/@android:targetSdkVersion)"
[ "$target" = "$(prop ovenlight.targetSdk)" ] || fail "targetSdk is $target, not $(prop ovenlight.targetSdk)"
echo "targetSdk $target, versionCode $(attr /manifest/@android:versionCode), versionName $(attr /manifest/@android:versionName)"

abis="$(unzip -Z1 "$aab" 'base/lib/*' | cut -d/ -f3 | sort -u | tr '\n' ' ')"
[ "$abis" = "arm64-v8a armeabi-v7a x86_64 " ] || fail "the native libraries are for: $abis"

bundletool dump config --bundle="$aab" | grep -q PAGE_ALIGNMENT_16K || fail "the bundle doesn't ask Play for 16 KB alignment"
# The NDK gradle.properties pins, its tools for this computer as gomobile finds them.
ndk="$sdk/ndk/$(prop ovenlight.ndkVersion)"
[ -d "$ndk" ] || fail "no NDK $(prop ovenlight.ndkVersion) in $sdk/ndk"
ndkbin="$ndk/toolchains/llvm/prebuilt/$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64/bin"
readelf="$ndkbin/llvm-readelf"
[ -x "$readelf" ] || fail "no llvm-readelf in $ndkbin"
unzip -q "$aab" 'base/lib/*' -d "$work/libs"
for so in "$work"/libs/base/lib/*/*.so; do
  aligns="$("$readelf" -lW "$so" | awk '$1 == "LOAD" { print $NF }')"
  [ -n "$aligns" ] || fail "no LOAD segments in ${so#"$work"/libs/}"
  for align in $aligns; do
    [ $((align)) -ge 16384 ] || fail "${so#"$work"/libs/} has a LOAD segment aligned to $align"
  done
done
# The Go core's build tags, every one in android/core/build-tags (scripts/build-android-core.sh
# says why). Each ABI by name: AndroidX's own libraries fill all three folders even when the
# core is in one only. Then govulncheck on android/core as each ABI was built: the Go release,
# tags and build settings (GOOS, GOARCH, CGO_ENABLED and the rest) its build info names, and,
# with cgo on, the NDK's clang for that ABI at minSdk, the compiler gomobile builds it with. Not
# -mode=binary: the library's symbols are stripped (-s), so govulncheck would read only its
# module list and flag every advisory in any module it links. govulncheck itself is built with
# the Go on android/core's go line: one built with an older Go refuses packages that need a
# newer one. It and the scans take go's default proxy and checksum database, as the core's
# build does (scripts/build-android-core.sh), so no setting of the shell's swaps the checker.
GOCACHE="$(GOTOOLCHAIN=local go env GOCACHE)"
GOMODCACHE="$(GOTOOLCHAIN=local go env GOMODCACHE)"
export GOCACHE GOMODCACHE GOENV=off GOWORK=off GOPROXY=https://proxy.golang.org,direct GOSUMDB=sum.golang.org
unset GOFLAGS GONOSUMDB GOPRIVATE GONOPROXY GOINSECURE
core_tags="$(cat "$android/core/build-tags")"
[ -n "$core_tags" ] || fail "no tags in android/core/build-tags"
GOTOOLCHAIN="go$(awk '$1 == "go" { print $2 }' "$android/core/go.mod")" GOBIN="$work/bin" \
  go install golang.org/x/vuln/cmd/govulncheck@v1.8.0
for abi in arm64-v8a armeabi-v7a x86_64; do
  so="$work/libs/base/lib/$abi/libgojni.so"
  [ -f "$so" ] || fail "no Go core for $abi"
  info="$(go version -m "$so")"
  tags="$(awk '$1 == "build" && $2 ~ /^-tags=/ { print $2 }' <<<"$info")"
  for tag in ${core_tags//,/ }; do
    case ",${tags#-tags=}," in
      *,"$tag",*) ;;
      *) fail "${so#"$work"/libs/} was built without $tag (tags: ${tags:-none})" ;;
    esac
  done
  release="$(awk 'NR == 1 { print $2 }' <<<"$info")"
  settings=()
  while read -r setting; do settings+=("$setting"); done < <(
    awk '$1 == "build" && $2 ~ /^[A-Z][A-Z0-9_]*=/ { sub(/^[[:space:]]*build[[:space:]]+/, ""); print }' <<<"$info")
  if [[ " ${settings[*]} " == *" CGO_ENABLED=1 "* ]]; then
    case " ${settings[*]} " in
      *" GOARCH=arm64 "*) cc=aarch64-linux-android ;;
      *" GOARCH=arm "*) cc=armv7a-linux-androideabi ;;
      *" GOARCH=amd64 "*) cc=x86_64-linux-android ;;
      *) fail "no NDK clang for ${so#"$work"/libs/} (${settings[*]})" ;;
    esac
    cc="$ndkbin/$cc$(prop ovenlight.minSdk)-clang"
    [ -x "$cc" ] || fail "no $(basename "$cc") in $ndkbin to scan ${so#"$work"/libs/} with cgo"
    settings+=("CC=$cc")
  fi
  echo "govulncheck on ${so#"$work"/libs/}: $release ${settings[*]}"
  (cd "$android/core" && env GOTOOLCHAIN="$release" "${settings[@]}" \
    "$work/bin/govulncheck" -tags "${tags#-tags=}" ./...) ||
    fail "govulncheck refuses the Go core in ${so#"$work"/libs/} ($release, ${settings[*]})"
done
# The APKs Play makes from the bundle, as bundletool makes them (signed with the debug key).
bundletool build-apks --bundle="$aab" --output="$work/app.apks" > /dev/null
unzip -q "$work/app.apks" -d "$work/apks"
for apk in "$work"/apks/*/*.apk; do
  "$sdk/build-tools/$(prop ovenlight.buildTools)/zipalign" -c -P 16 4 "$apk" || fail "${apk#"$work"/apks/} isn't aligned for 16 KB pages"
done

# Every notice Acknowledgements lists (Support.kt).
notices="$(grep 'val files = listOf(' "$android/app/src/main/kotlin/com/snowyghost/ovenlight/Support.kt" | grep -o '"[^"]*"' | tr -d '"')"
[ -n "$notices" ] || fail "no notices listed in Support.kt"
for notice in $notices; do
  [ -n "$(unzip -p "$aab" "base/assets/licenses/$notice")" ] || fail "no $notice in the bundle's notices"
done

# AndroidManifest.xml's own, then those its libraries merge in: Firebase Messaging's, Play
# Billing's and AndroidX's for its own broadcasts.
allowed=(
  android.permission.INTERNET android.permission.ACCESS_NETWORK_STATE android.permission.CAMERA
  android.permission.RECORD_AUDIO android.permission.MODIFY_AUDIO_SETTINGS android.permission.USE_BIOMETRIC
  android.permission.HIDE_OVERLAY_WINDOWS android.permission.POST_NOTIFICATIONS android.permission.RECEIVE_BOOT_COMPLETED
  com.google.android.c2dm.permission.RECEIVE android.permission.WAKE_LOCK com.android.vending.BILLING
  com.snowyghost.ovenlight.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
)
asked="$(grep -oE '<uses-permission(-sdk-23)? [^>]*android:name="[^"]*"' "$manifest" | sed -E 's/.*android:name="([^"]*)"/\1/')" ||
  fail "no permissions read from the manifest"
for permission in $asked; do
  [[ " ${allowed[*]} " == *" $permission "* ]] || fail "the manifest asks for $permission"
done
for feature in android.hardware.camera android.hardware.camera.autofocus android.hardware.microphone; do
  [ "$(attr "/manifest/uses-feature[@android:name='$feature']/@android:required")" = false ] || fail "$feature isn't declared optional"
done
[ "$(attr "/manifest/application/meta-data[@android:name='android.webkit.WebView.MetricsOptOut']/@android:value")" = true ] ||
  fail "WebView metrics aren't opted out"
[ "$(attr "/manifest/application/meta-data[@android:name='android.webkit.WebView.EnableSafeBrowsing']/@android:value")" = false ] ||
  fail "Safe Browsing isn't off"
# Firebase sleeps until a computer has something to send (rule 6): nothing starts it at launch,
# and it never fetches a token by itself.
[ -z "$(attr "/manifest/application/provider[@android:name='com.google.firebase.provider.FirebaseInitProvider']/@android:name")" ] ||
  fail "FirebaseInitProvider would start Firebase at launch"
[ "$(attr "/manifest/application/meta-data[@android:name='firebase_messaging_auto_init_enabled']/@android:value")" = false ] ||
  fail "Firebase Messaging would fetch a token by itself"
# Nor does Play services draw a notification message Ovenlight's code never sees.
[ "$(attr "/manifest/application/meta-data[@android:name='firebase_messaging_notification_delegation_enabled']/@android:value")" = false ] ||
  fail "Play services would draw Firebase's notification messages itself"
[ "$(attr /manifest/application/@android:allowBackup)" = false ] && [ -n "$(attr /manifest/application/@android:dataExtractionRules)" ] ||
  fail "backups or device transfer could carry Ovenlight's data"

echo "the bundle passes"
