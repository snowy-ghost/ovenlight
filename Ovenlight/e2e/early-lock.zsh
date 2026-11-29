#!/bin/zsh
# Ovenlight on an iPhone simulator, back from the background with the lock due: nothing typed
# on the way back reaches the page under the cover.
#
#   WT=<worktree> [APP=<Ovenlight.app>] [KEYBOARD=on|off] [DELAY=<seconds> [AWAY="<seconds> ..."]]
#     [KEEP=<events.jsonl>] [SIM_NAME="iPhone 17"] [SIM_OS=26.5] [PY=python3] early-lock.zsh
#
# Build the app first, in WT:
#   xcodebuild build -scheme Ovenlight -destination "platform=iOS Simulator,name=iPhone 17,OS=26.5" -derivedDataPath build/dd
# It taps and types with axe (brew install cameroncooke/axe/axe). The simulator needs Face ID
# enrolled (Features > Face ID > Enrolled in the Simulator app): without it Ovenlight unlocks by
# itself as it comes back, and a good build reports FAILED.
#
# Installs the debug build from WT (APP, by default WT/build/dd's) with one saved app, a local
# page that reports its loads, its field's focus and every key to this script, and the lock at
# Immediately. It unlocks with Face ID, opens the app, gives the field the keyboard and types,
# goes Home to Settings, and comes back with simctl launch, as a tap on its icon does, typing the
# whole way back. Until the next Face ID nothing may reach the page: no key, no focus. iOS hands
# the page its focus, and the keys, as Ovenlight comes to the front, before it's active. After
# Face ID, a tap on the field and one key must reach the same page, not one loaded again.
#
# DELAY sets the lock delay in whole seconds instead, and comes back once for each time away in
# AWAY, from Ovenlight going to the background to the launch. The launch takes about a third of
# a second to reach willEnterForeground, and as long again to make Ovenlight active, so the
# default, DELAY - 1 to DELAY + 0.3 in tenths, has returns that don't lock, returns due only as
# Ovenlight becomes active, and returns due at willEnterForeground. Each return either locks,
# and nothing reaches the page from the time the lock was due until Face ID, or doesn't, and the
# keys reach it. It prints which returns locked and, by the times in Ovenlight's log, whether
# each was due at willEnterForeground or only as Ovenlight became active.
#
# A return locked when Ovenlight's log shows it asking for Face ID.
#
# KEYBOARD=on types on the hardware keyboard. KEYBOARD=off has this simulator show the whole
# software keyboard with the hardware one (and puts that back after), taps its keys, and taps
# where they were all the way back. A simulator with no Simulator app open keeps its hardware
# keyboard, so that's as near as it gets to one without.
#
# Refuses to replace an install already on the simulator, and uninstalls its own. KEEP keeps
# the page's events. Exits 0 when every return passed, 1 when one didn't, 2 when it can't
# start or can't show the page was still there to reach.
setopt err_exit pipe_fail no_unset
zmodload zsh/datetime

WT=${WT:?set WT to the worktree}
APP=${APP:-$WT/build/dd/Build/Products/Debug-iphonesimulator/Ovenlight.app}
KEYBOARD=${KEYBOARD:-on}
SIM_NAME=${SIM_NAME:-iPhone 17}
SIM_OS=${SIM_OS:-26.5}
BUNDLE=com.snowyghost.ovenlight
PY=${PY:-python3}
DELAY=${DELAY:-}
[[ -z $DELAY || $DELAY == <-> ]] || { print -- "REFUSED: DELAY is whole seconds"; exit 2 }
if [[ -n $DELAY ]]; then
  AWAY=${AWAY:-$(for i in {-10..3}; do printf '%.1f ' $(( DELAY + i / 10.0 )); done)}
else
  AWAY=3
fi
PORT=24977
# The field, below the app's first-run tip, and the keys typed with the software keyboard (z,
# then m i l k), in points on an iPhone 17.
FIELD=(200 530)
typeset -A KEY=(z "82 720" m "319 720" i "300 612" l "359 666" k "319 666")

refuse() { print -- "REFUSED: $*"; exit 2 }
[[ $KEYBOARD == (on|off) ]] || refuse "KEYBOARD is on or off"
SIM=$(xcrun simctl list devices "iOS $SIM_OS" | grep -F "    $SIM_NAME (" | grep -oE '[0-9A-F-]{36}' | head -1 || true)
[[ -n $SIM ]] || refuse "no $SIM_NAME on iOS $SIM_OS"
[[ -d $APP ]] || refuse "no app build at $APP"
command -v axe >/dev/null || refuse "no axe to tap and type"
xcrun simctl list devices booted | grep -q $SIM || xcrun simctl boot $SIM || refuse "$SIM_NAME didn't boot"
xcrun simctl bootstatus $SIM -b >/dev/null || refuse "$SIM_NAME didn't finish booting"
[[ -z $(xcrun simctl get_app_container $SIM $BUNDLE data 2>/dev/null || true) ]] || refuse "Ovenlight is already on $SIM_NAME; this run would replace it"

RUN=$(mktemp -d)
EVENTS=$RUN/events.jsonl
: > $EVENTS
pids=()
KBD_PREFS=com.apple.keyboard.preferences
kbd_was=$(xcrun simctl spawn $SIM defaults read $KBD_PREFS AutomaticMinimizationEnabled 2>/dev/null || print none)
cleanup() {
  [[ -z ${KEEP:-} ]] || cp $EVENTS $KEEP
  for pid in $pids; do kill $pid 2>/dev/null || true; done
  xcrun simctl terminate $SIM $BUNDLE 2>/dev/null || true
  xcrun simctl terminate $SIM com.apple.Preferences 2>/dev/null || true
  xcrun simctl uninstall $SIM $BUNDLE 2>/dev/null || true
  if [[ $KEYBOARD == off ]]; then
    if [[ $kbd_was == none ]]; then xcrun simctl spawn $SIM defaults delete $KBD_PREFS AutomaticMinimizationEnabled 2>/dev/null || true
    else xcrun simctl spawn $SIM defaults write $KBD_PREFS AutomaticMinimizationEnabled -bool $([[ $kbd_was == 0 ]] && print false || print true); fi
  fi
  rm -r $RUN
}
trap cleanup EXIT
trap 'exit 130' INT TERM HUP

# The page: one field, and its load, every focus, blur and key posted back with the page's own
# time, which the simulator shares with this Mac.
$PY - $PORT $EVENTS <<'PAGE' &
import http.server, json, sys
port, out = int(sys.argv[1]), sys.argv[2]
page = b"""<!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
<style>body{font:17px -apple-system;margin:24px}input{position:absolute;top:420px;left:24px;right:24px;font-size:28px;padding:10px}</style>
<h1>Early lock</h1><input id=f autocomplete=off autocorrect=off>
<script>
const f = document.getElementById('f')
const send = what => fetch('/e', {method: 'POST', body: JSON.stringify({t: Date.now() / 1000, what, active: document.activeElement?.id || '', value: f.value})}).catch(() => {})
send('load')
f.addEventListener('focus', () => send('focus'))
f.addEventListener('blur', () => send('blur'))
addEventListener('keydown', e => send('key ' + e.key), true)
f.addEventListener('input', () => send('input'))
</script>"""
class Page(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args): pass
    def do_GET(self):
        self.send_response(200); self.send_header('Content-Type', 'text/html'); self.send_header('Cache-Control', 'no-store')
        self.end_headers(); self.wfile.write(page)
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers.get('Content-Length', 0))))
        with open(out, 'a') as f: f.write(json.dumps(body) + '\n')
        self.send_response(204); self.end_headers()
http.server.ThreadingHTTPServer(('127.0.0.1', port), Page).serve_forever()
PAGE
pids+=($!)
# Ovenlight's log, for when it went to the background and came back, and Face ID's prompt.
xcrun simctl spawn $SIM log stream --predicate 'process == "Ovenlight"' --style compact > $RUN/log 2>/dev/null &
pids+=($!)

if [[ $KEYBOARD == off ]]; then
  xcrun simctl spawn $SIM defaults write $KBD_PREFS AutomaticMinimizationEnabled -bool false
fi
xcrun simctl install $SIM $APP || refuse "the app didn't install on $SIM_NAME"
DATA=$(xcrun simctl get_app_container $SIM $BUNDLE data) || refuse "no data container"
mkdir -p "$DATA/Library/Application Support/Ovenlight" $DATA/Library/Preferences
print -r -- "[{\"id\":\"$(uuidgen)\",\"name\":\"Early Lock\",\"startURL\":\"http://localhost:$PORT/\",\"dataStoreID\":\"$(uuidgen)\",\"addedByAddress\":true}]" \
  > "$DATA/Library/Application Support/Ovenlight/apps.json" || refuse "apps.json wasn't written"
# Into the container's own defaults, which go with the uninstall: the lock at Immediately, or DELAY.
$PY -c 'import plistlib, sys; plistlib.dump({"lockAfterSeconds": int(sys.argv[2])}, open(sys.argv[1], "wb"), fmt=plistlib.FMT_BINARY)' \
  $DATA/Library/Preferences/$BUNDLE.plist ${DELAY:-0} || refuse "the defaults weren't written"

face_id() { xcrun simctl spawn $SIM notifyutil -p com.apple.BiometricKit_Sim.pearl.match >/dev/null }
# Types the keys on the hardware keyboard, or taps the first one's place on the software keyboard.
press() {
  if [[ $KEYBOARD == on ]]; then axe type $1 --udid $SIM >/dev/null
  else axe tap -x ${${=KEY[${1[1]}]}[1]} -y ${${=KEY[${1[1]}]}[2]} --udid $SIM >/dev/null; fi
}
seen() { $PY - $EVENTS $1 $2 "$3" <<'EOF'
import json, sys
path, start, end, kinds = sys.argv[1], float(sys.argv[2]), float(sys.argv[3]), sys.argv[4].split()
for line in open(path):
    e = json.loads(line)
    if start <= e['t'] < end and e['what'].split()[0] in kinds: print(f"{e['t'] - start:+.3f}s {e['what']} (focus on {e['active'] or 'nothing'}, field {e['value']!r})")
EOF
}
# From Ovenlight's log since $1: when the page's view heard it go to the background, then start
# back to the foreground, when it was active again, and when it asked for Face ID. 0 for each
# not logged yet.
times() { $PY - $RUN/log $1 <<'EOF'
import re, sys, time
path, since = sys.argv[1], float(sys.argv[2])
# Each mark counts only after the one it follows.
marks = [('UISceneDidEnterBackground', None), ('UISceneWillEnterForeground', 0), (r'deactivation reasons: \d+ -> 0;', 1), ('evaluatePolicy:', 1)]
found = [0.0] * len(marks)
for line in open(path, errors='replace'):
    m = re.match(r'(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d)(\.\d+)', line)
    if not m or (t := time.mktime(time.strptime(m[1], '%Y-%m-%d %H:%M:%S')) + float(m[2])) < since: continue
    for i, (mark, after) in enumerate(marks):
        if not found[i] and (after is None or found[after]) and re.search(mark, line): found[i] = t
print(*(f'{t:.3f}' for t in found))
EOF
}

print "== launching locked, and unlocking"
xcrun simctl launch $SIM $BUNDLE -openApp "Early Lock" >/dev/null || refuse "Ovenlight didn't launch"
sleep 6
face_id
sleep 6
print "== the field takes the keyboard"
# The first tap can land on the app's one-time tip.
for _ in 1 2; do axe tap -x $FIELD[1] -y $FIELD[2] --udid $SIM >/dev/null; sleep 1.5; done
start=$EPOCHREALTIME
for k in m i l k; do press $k; done
sleep 1.5
[[ -n $(seen $start $EPOCHREALTIME input) ]] || refuse "the page's field never took a key ($KEYBOARD keyboard)"

failed=0 locked=()
# A failure already found outranks a refusal.
stop() { (( ! failed )) || { print "early lock ($KEYBOARD keyboard): FAILED"; exit 1 }; refuse "$@" }
for away in ${=AWAY}; do
  print "== Home to Settings, then back with simctl launch ${away}s after Ovenlight goes to the background, typing all the way"
  going=$EPOCHREALTIME
  xcrun simctl launch $SIM com.apple.Preferences >/dev/null || stop "Settings didn't launch"
  for _ in {1..100}; do read left _ <<<$(times $going); (( left )) && break; sleep 0.1; done
  (( left )) || stop "Ovenlight's log never showed it going to the background"
  (( (rest = left + away - 0.2 - EPOCHREALTIME) <= 0 )) || sleep $rest
  { until [[ -f $RUN/stop ]]; do press zzzzzzzz; done } &
  typing=$!; pids+=($typing)
  (( (rest = left + away - EPOCHREALTIME) <= 0 )) || sleep $rest
  back=$EPOCHREALTIME
  xcrun simctl launch $SIM $BUNDLE >/dev/null || stop "Ovenlight didn't come back"
  sleep 3
  touch $RUN/stop
  wait $typing 2>/dev/null || true
  rm $RUN/stop
  sleep 1
  unlock=$EPOCHREALTIME
  read background foreground active asked <<<$(times $going)
  (( active )) || stop "Ovenlight's log never showed it active again"
  (( asked )) && lock=locked || lock="not locked"
  print "== Face ID"
  face_id
  sleep 3
  # Every return ends with the field taking a key, in the page that was there before. On the
  # hardware keyboard either way: back from Settings, this simulator shows the software one
  # minimized.
  axe tap -x $FIELD[1] -y $FIELD[2] --udid $SIM >/dev/null
  sleep 1.5
  axe type k --udid $SIM >/dev/null
  sleep 1.5
  [[ -n $(seen $unlock $EPOCHREALTIME input) ]] || stop "the page's field took no key after the unlock"
  (( $(grep -c '"what": "load"' $EVENTS) == 1 )) || stop "the page loaded again on the return"

  printf '%s: %.2fs in the background to willEnterForeground, %.2fs to active' $lock \
    $(( foreground - background )) $(( active - background ))
  if [[ -n $DELAY && $lock == locked ]]; then
    (( foreground - background >= DELAY )) && due="due at willEnterForeground" || due="due only as it became active"
    (( active - background >= DELAY )) || due="due by neither time"
    print -n ", $due (from the log's times)"
  fi
  print
  # The keys typed before the launch went to Settings, and none may reach the page from there
  # either. With DELAY, Ovenlight is open until the lock is due: a return due only as it becomes
  # active hands the page its focus first, at willEnterForeground, and nothing may reach it after.
  (( due_at = DELAY ? background + DELAY : going ))
  reached=$(seen $due_at $unlock "key input focus")
  if [[ $lock == locked ]]; then
    locked+=(${away}s)
    if [[ -n $DELAY ]]; then
      early=$(seen $going $due_at "key input focus")
      [[ -z $early ]] || print -- "before the lock was due, the page got:"$'\n'"$early"
    fi
    [[ -z $reached ]] || { print -- "FAILED: the page under the cover got, after the lock was due:"$'\n'"$reached"; failed=1 }
  elif [[ -z $DELAY ]]; then
    print -- "FAILED: the return didn't lock"; failed=1
  elif [[ -z $(seen $back $unlock input) ]]; then
    print -- "FAILED: the return didn't lock, and the keys didn't reach the page"; failed=1
  fi
done

(( ! failed )) || { print "early lock ($KEYBOARD keyboard): FAILED"; exit 1 }
if [[ -n $DELAY ]]; then
  print "locked at a lock delay of ${DELAY}s: ${locked:-none} of $AWAY"
else
  blurs=$(seen $going $unlock blur)
  [[ -z $blurs ]] || print -- "the field lost the focus it never showed, under the cover:"$'\n'"$blurs"
fi
print "early lock ($KEYBOARD keyboard): passed"
