#!/bin/bash
# Ovenlight for Android over the worst saved values: it launches and stays up, and so does a
# start by a background job with no screen.
#
#   android/e2e/seeded-launch.sh <serial>
#
# Installs the debug build (app/build/outputs/apk/debug/app-debug.apk, from
# `./gradlew :app:assembleDebug`) on the emulator or phone <serial>, writes the worst value for
# each store the launch reads through run-as, and launches it. 20 s later its process must be
# the one launched, its first screen must have drawn, and the lock must have taken back the
# time it went to the background, which needs a screen lock (the project's AVDs carry PIN 1111:
# without one Ovenlight opens by itself and saves the time again at Home). Then it goes Home, its
# process ends, and the Pilot Light job (SETTLE, which the saved purchase asks for at each
# start) starts it again with no screen: 20 s later that process must still be up, with
# nothing in the crash log. Then every file under its data folder, and every key in the prefs
# files the census names, must be in app/src/test/resources/launch-sweep-census.txt. The push
# binding and copies are sealed, so only LaunchSweepTests sweeps them. Refuses to replace an
# install already there, and uninstalls its own. Exits 0 when all of it holds, 1 when any
# fails, 2 when it can't start.
set -euo pipefail

android="$(cd "$(dirname "$0")/.." && pwd)"
APK="$android/app/build/outputs/apk/debug/app-debug.apk"
CENSUS="$android/app/src/test/resources/launch-sweep-census.txt"
PKG=com.snowyghost.ovenlight
S=${1:-}

refuse() { echo "REFUSED: $*"; exit 2; }
a() { adb -s "$S" "$@"; }
[[ -n $S ]] || refuse "usage: android/e2e/seeded-launch.sh <serial>"
[[ -f $APK ]] || refuse "no debug build at $APK"
[[ -f $CENSUS ]] || refuse "no census at $CENSUS"
[[ -z $(a shell pm path $PKG 2>/dev/null | tr -d '\r') ]] || refuse "Ovenlight is already on $S; this run would replace it"

failures=()
fail() { echo "FAILED: $*"; failures+=("$*"); }
trap 'a uninstall $PKG >/dev/null 2>&1 || true' EXIT
trap 'exit 130' INT TERM HUP

a install -t "$APK" >/dev/null || refuse "the debug build didn't install on $S"

echo "== seeding the worst saved values"
copy=$(uuidgen | tr 'A-Z' 'a-z')
# Writes stdin to a file in Ovenlight's data folder, as Ovenlight.
put() { a exec-in "run-as $PKG sh -c 'cat > $1'"; }
a shell "run-as $PKG mkdir -p files/Ovenlight no_backup/Ovenlight/copies/$copy no_backup/Ovenlight/people shared_prefs" ||
  refuse "run-as can't write Ovenlight's data folder"
# Saved lists with an entry this build can't read, holding a number no JSON writer writes back.
echo '[{"name":"Chores","startURL":"https://chores.example.ts.net/","discovered":true},{"kind":"future","n":-1e999}]' | put files/Ovenlight/apps.json || refuse "apps.json wasn't written"
echo '[{"kind":"future","n":-1e999}]' | put files/Ovenlight/memberships.json || refuse "memberships.json wasn't written"
echo '["guide.t.ts.net",-1e999]' | put files/Ovenlight/dismissed-hosts.json || refuse "dismissed-hosts.json wasn't written"
echo '{"kept":{"seq":5},"hostile":{"seq":-1e999,"etag":{},"store":"x"}}' | put no_backup/Ovenlight/mailbox.json || refuse "mailbox.json wasn't written"
# A copy that won't open, a made time that isn't one, and a person record that isn't text.
echo '{"fetched":"+10000-01-01T00:00:00Z"}' | put no_backup/Ovenlight/copies/$copy/copy.json || refuse "the copy wasn't written"
echo nan | put no_backup/Ovenlight/copies/$copy/made || refuse "the made time wasn't written"
printf '\xc3\x28' | put no_backup/Ovenlight/people/$copy || refuse "the person record wasn't written"
# Left the front at the earliest instant there is, in this boot, a Pilot Light expiry past any
# date, a node gone since before any clock, and a purchase that asks for the Pilot Light job.
boot=$(a shell settings get global boot_count | tr -d '\r' || true)
[[ $boot =~ ^[0-9]+$ ]] || refuse "no boot count on $S"
put shared_prefs/settings.xml <<EOF || refuse "the prefs weren't written"
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="lockBackgroundedAt">$boot -9223372036854775808</string>
    <int name="lockAfterSeconds" value="-2147483648" />
    <string name="pilotLight.activeComputers">chores.example.ts.net=9223372036854775807=q</string>
    <string name="pilotLight.nodePins">{"chores.example.ts.net":{"id":"n1","absentSince":-9223372036854775808}}</string>
    <boolean name="pilotLight.playBought" value="true" />
</map>
EOF
# exec-in passes on no exit status, so each file is looked for.
a shell "run-as $PKG ls files/Ovenlight/apps.json files/Ovenlight/memberships.json files/Ovenlight/dismissed-hosts.json \
  no_backup/Ovenlight/mailbox.json no_backup/Ovenlight/copies/$copy/copy.json no_backup/Ovenlight/copies/$copy/made \
  no_backup/Ovenlight/people/$copy shared_prefs/settings.xml" >/dev/null || refuse "a seeded file isn't there"

phone_now() { a shell "date '+%m-%d %H:%M:%S.000'" | tr -d '\r'; }
crashes() { a logcat -d -b crash -T "$1" 2>/dev/null | grep -F "$PKG" || true; }
since=$(phone_now)

echo "== launching"
a shell am start -W -n $PKG/.MainActivity >/dev/null
launched=$(a shell pidof $PKG | tr -d '\r' || true)
sleep 20
running=$(a shell pidof $PKG | tr -d '\r' || true)
[[ -n $launched && $running == "$launched" ]] || fail "the process launched as ${launched:-none} is ${running:-gone} 20 s later"
a logcat -d -T "$since" -s ActivityTaskManager 2>/dev/null | grep -qF "Displayed $PKG/.MainActivity" || fail "the first screen didn't draw"

echo "== starting from the job, with no screen"
a shell input keyevent KEYCODE_HOME
sleep 2
a shell am kill $PKG
for _ in $(seq 10); do [[ -z $(a shell pidof $PKG | tr -d '\r' || true) ]] && break; sleep 1; done
if [[ -n $(a shell pidof $PKG | tr -d '\r' || true) ]]; then
  fail "the process didn't end at Home, so the job can't start a new one"
else
  ran=$(a shell cmd jobscheduler run -f $PKG 1 2>&1 | tr -d '\r' || true)
  [[ $ran == *Running* ]] || fail "the Pilot Light job wasn't there to run: $ran"
  sleep 20
  [[ -n $(a shell pidof $PKG | tr -d '\r' || true) ]] || fail "the process the job started is gone 20 s later"
fi
crashed=$(crashes "$since")
[[ -z $crashed ]] || fail "Ovenlight crashed:"$'\n'"$crashed"

echo "== listing against the census"
a shell am force-stop $PKG
files=$(a shell "run-as $PKG find . -type f" | tr -d '\r')
prefs=""
for name in $(grep -oE '^pref [^/]+' "$CENSUS" | cut -d' ' -f2 | sort -u); do
  prefs+=$(a shell "run-as $PKG cat shared_prefs/$name.xml 2>/dev/null" | tr -d '\r' | grep -oE ' name="[^"]*"' | sed "s|^ name=\"|$name/|; s|\"\$||" || true)$'\n'
done
unlisted=$(python3 - "$CENSUS" <(printf '%s\n' "$files") <(printf '%s' "$prefs") <<'EOF'
import re, sys
census, files, prefs = sys.argv[1:]
patterns = {}
for line in open(census):
    if line.strip() and not line.startswith("#"):
        kind, name = line.split(" ", 2)[:2]
        star = "[^/]*" if kind == "file" else ".*"
        regex = "".join(".*" if part == "**" else star if part == "*" else re.escape(part) for part in re.split(r"(\*\*|\*)", name))
        patterns.setdefault(kind, []).append(re.compile(regex + r"\Z"))
found = [("file", line.strip().removeprefix("./")) for line in open(files) if line.strip()]
found += [("pref", line.strip()) for line in open(prefs) if line.strip()]
for kind, name in found:
    if not any(p.match(name) for p in patterns.get(kind, [])): print(kind, name)
EOF
)
grep -qx settings/lockBackgroundedAt <<< "$prefs" && fail "the lock didn't take back the time it went to the background"
[[ -z $unlisted ]] || fail "not in the census:"$'\n'"$unlisted"

if (( ${#failures[@]} )); then
  echo "seeded launch: FAILED (${#failures[@]})"
  exit 1
fi
echo "seeded launch: passed"
