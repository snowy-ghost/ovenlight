#!/bin/zsh
# Ovenlight on an iPhone simulator, back from the background with the lock due: nothing typed
# on the way back reaches the page under the cover.
#
#   WT=<worktree> [APP=<Ovenlight.app>] [KEYBOARD=on|off] [KEEP=<events.jsonl>] [SIM_NAME="iPhone 17"] [SIM_OS=26.5] early-lock.zsh
#
# Installs the debug build from WT (APP, by default WT/build/dd's) with one saved app, a local
# page that reports its field's focus and every key to this script, and the lock at
# Immediately. It unlocks with Face ID, opens the app, gives the field the keyboard and types,
# goes Home to Settings, and comes back through the icon while it types the whole way back.
# Until the next Face ID nothing may reach the page: no key, no focus. iOS hands the page its
# focus, and the keys, as Ovenlight comes to the front, before it's active.
#
# KEYBOARD=on types on the hardware keyboard. KEYBOARD=off has this simulator show the whole
# software keyboard with the hardware one (and puts that back after), taps its keys, and taps
# where they were all the way back. A simulator with no Simulator app open keeps its hardware
# keyboard, so that's as near as it gets to one without.
#
# Refuses to replace an install already on the simulator, and uninstalls its own. KEEP keeps
# the page's events. Exits 0 when nothing reached the page, 1 when anything did, 2 when it
# can't start.
setopt err_exit pipe_fail no_unset
zmodload zsh/datetime

WT=${WT:?set WT to the worktree}
APP=${APP:-$WT/build/dd/Build/Products/Debug-iphonesimulator/Ovenlight.app}
KEYBOARD=${KEYBOARD:-on}
SIM_NAME=${SIM_NAME:-iPhone 17}
SIM_OS=${SIM_OS:-26.5}
BUNDLE=com.snowyghost.ovenlight
PY=/opt/homebrew/bin/python3.14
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

# The page: one field, and every focus, blur and key posted back with the time it arrived.
$PY - $PORT $EVENTS <<'PAGE' &
import http.server, json, sys, time
port, out = int(sys.argv[1]), sys.argv[2]
page = b"""<!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
<style>body{font:17px -apple-system;margin:24px}input{position:absolute;top:420px;left:24px;right:24px;font-size:28px;padding:10px}</style>
<h1>Early lock</h1><input id=f autocomplete=off autocorrect=off>
<script>
const f = document.getElementById('f')
const send = what => fetch('/e', {method: 'POST', body: JSON.stringify({what, active: document.activeElement?.id || '', value: f.value})}).catch(() => {})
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
        with open(out, 'a') as f: f.write(json.dumps({'t': time.time(), **body}) + '\n')
        self.send_response(204); self.end_headers()
http.server.ThreadingHTTPServer(('127.0.0.1', port), Page).serve_forever()
PAGE
pids+=($!)

if [[ $KEYBOARD == off ]]; then
  xcrun simctl spawn $SIM defaults write $KBD_PREFS AutomaticMinimizationEnabled -bool false
fi
xcrun simctl install $SIM $APP || refuse "the app didn't install on $SIM_NAME"
DATA=$(xcrun simctl get_app_container $SIM $BUNDLE data) || refuse "no data container"
mkdir -p "$DATA/Library/Application Support/Ovenlight" $DATA/Library/Preferences
print -r -- "[{\"id\":\"$(uuidgen)\",\"name\":\"Early Lock\",\"startURL\":\"http://localhost:$PORT/\",\"dataStoreID\":\"$(uuidgen)\",\"addedByAddress\":true}]" \
  > "$DATA/Library/Application Support/Ovenlight/apps.json" || refuse "apps.json wasn't written"
# Into the container's own defaults, which go with the uninstall: the lock at Immediately.
$PY -c 'import plistlib, sys; plistlib.dump({"lockAfterSeconds": 0}, open(sys.argv[1], "wb"), fmt=plistlib.FMT_BINARY)' \
  $DATA/Library/Preferences/$BUNDLE.plist || refuse "the defaults weren't written"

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

print "== Home, then back through the icon, typing all the way"
xcrun simctl launch $SIM com.apple.Preferences >/dev/null
sleep 3
back=$EPOCHREALTIME
{ until [[ -f $RUN/stop ]]; do press zzzzzzzz; done } &
typing=$!; pids+=($typing)
xcrun simctl launch $SIM $BUNDLE >/dev/null
sleep 3
touch $RUN/stop
wait $typing 2>/dev/null || true
sleep 1
unlock=$EPOCHREALTIME
reached=$(seen $back $unlock "key input focus")
print "== Face ID"
face_id
sleep 3

if [[ -n $reached ]]; then
  print -- "FAILED: the page under the cover got, after the tap on the icon:"$'\n'"$reached"
  print "early lock ($KEYBOARD keyboard): FAILED"
  exit 1
fi
blurs=$(seen $back $unlock blur)
[[ -z $blurs ]] || print -- "the field lost the focus it never showed, under the cover:"$'\n'"$blurs"
print "early lock ($KEYBOARD keyboard): passed"
