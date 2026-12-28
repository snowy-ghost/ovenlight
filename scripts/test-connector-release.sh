#!/bin/bash
# Dry runs of the connector release scripts through each case the updater's release process
# must handle: promotes, pulls, re-signs, a publish that fails partway, a lost Air and a key
# rotation. Each scenario gets a scratch folder (OVENLIGHT_RELEASE_DRY) standing in for the
# bucket, ~/Sync/ovenlight, ~/.ssh/ovenlight-release-keys and build/release on the mini, and
# a scratch repo holding this tree's release scripts, committed whenever a release's keys
# change. Every release is built (with stand-in binaries), signed with the fixture keys in
# scripts/testdata/release-keys, and published before the next is built. The four weeks a
# new key waits pass on a clock of the scenario's own.
#
#   scripts/test-connector-release.sh [<scenario>...]
#
# runs those scenarios (the names after scenario_ below), or every one, each in a process of
# its own, $JOBS at a time (4 unless set).
#
# It touches nothing outside its scratch folder, which it deletes when it's done.
set -euo pipefail
shopt -s nullglob

root="$(cd "$(dirname "$0")/.." && pwd)"
# A fixture key is made with ssh-keygen -q -N '' -t ecdsa -b 256 (-t ed25519 for a paper key)
# -C 'ovenlight dry-run fixture key <name>, public on purpose' -f <its file in there>.
fixtures="$root/scripts/testdata/release-keys"
tmp="$(mktemp -d)"
# A scenario can leave read-only folders and files, which rm can't empty or, when stdin is a
# terminal, asks about. Only folders change mode: a file can be a hard link to one outside.
# shellcheck disable=SC2217 # rm reads whether stdin is a terminal
trap 'find "$tmp" -type d -exec chmod u+w {} +; rm -r "$tmp" < /dev/null' EXIT
# These stand in for tools as exported functions, since sign-connector.sh runs with a PATH of
# the system's folders only. Every date +%s reads the scenario's clock, which later sets ahead
# of the real one.
date() { if [ "${1:-}" = +%s ]; then echo $(($(/bin/date +%s) + ${ahead:-0})); else /bin/date "$@"; fi; }
# rsync fails while the scenario's folder holds a nosend file, as when the Air can't reach the
# mini. It and scp write the folder's minierr to stderr, as the mini's shell could.
minierr() { if [ -e "$OVENLIGHT_RELEASE_DRY/minierr" ]; then cat "$OVENLIGHT_RELEASE_DRY/minierr" >&2; fi; }
rsync() { minierr; if [ -e "$OVENLIGHT_RELEASE_DRY/nosend" ]; then return 1; fi; /usr/bin/rsync "$@"; }
scp() { minierr; /usr/bin/scp "$@"; }
export -f date minierr rsync scp
# The Go a dry run's sign-connector.sh finds in the scenario's folder, as it does the Command
# Line Tools, and the selected Xcode's app binary.
gotool="$(command -v go)"
xcodeapp="$(xcode-select -p)/../MacOS/Xcode"
checks=0

fail() { echo "FAIL: $*" >&2; exit 1; }
pass() { checks=$((checks + 1)); echo "  ok: $*"; }
field() { sed -En "s/.*\"$1\": \"?([^\",]*).*/\1/p" "$2"; }

# fresh <folder> <what it tries>: a new scenario, with no records, a bucket that holds
# 1.0.9's unsigned latest.json, and a scratch repo.
fresh() {
  echo "$2"
  dry="$tmp/$1"
  repo="$dry/repo"
  mkdir -p "$dry"/{build,sync/releases,mini,keys,private,bucket/connector/latest,headers/connector/latest,go/bin,start,trees}
  touch "$dry/.release-dry-run"
  ln -s "$gotool" "$dry/go/bin/go"
  ln -s /Library/Developer/CommandLineTools "$dry/CommandLineTools"
  export OVENLIGHT_RELEASE_DRY="$dry" ahead=0
  echo '{"latest": "1.0.9", "secure": "1.0.6"}' > "$dry/bucket/connector/latest.json"
  echo "1.0.9's" > "$dry/bucket/connector/latest/SHA256SUMS"
  printf 'Content-Type: application/json\nCache-Control: public, max-age=300\n' > "$dry/headers/connector/latest.json"
  cp "$dry/bucket/connector/latest.json" "$dry/1.0.9.json"
  (cd "$root" && tar cf - scripts/*-connector.sh scripts/connector-release-lib.sh scripts/release-key-setup.sh scripts/testdata \
    connector/go.mod connector/keys.go connector/build-tags connector/install.sh connector/uninstall.sh \
    connector/install.ps1 connector/uninstall.ps1 connector/systemd connector/launchd \
    connector/testdata/releasekey/*.pub LICENSE NOTICE) | (cd "$dry/start" && tar xf -)
  mkdir -p "$dry/start/docs"
  : > "$dry/start/docs/allowed_signers"
  git -C "$dry/start" init -q -b master
  git -C "$dry/start" add -A
  git -C "$dry/start" -c user.name="dry run" -c user.email=dry-run@example.invalid -c commit.gpgsign=false commit -q -m "the release scripts"
  # The origin the Air's clone updates from, which every commit goes to.
  git init -q --bare "$dry/origin.git"
  git -C "$dry/start" push -q "$dry/origin.git" master
  rm -r "$dry/start"
  # The Air's layout, as its guide sets it up: the object store, a tree of origin's master,
  # and the link to it, where every commit here is made, then pushed.
  git clone -q --no-checkout "$dry/origin.git" "$dry/git"
  # Never sign the scratch commits with a real key.
  git -C "$dry/git" config user.name "dry run"
  git -C "$dry/git" config user.email dry-run@example.invalid
  git -C "$dry/git" config commit.gpgsign false
  git -C "$dry/git" config tag.gpgsign false
  git -C "$dry/git" worktree add -q --detach "$dry/trees/first" origin/master
  ln -s "$dry/trees/first" "$repo"
  hooks="$dry/git/.git/hooks" trees="$(cd "$dry/trees" && pwd -P)"
  for k in "$fixtures"/*.pub; do
    k="$(basename "$k" .pub)"
    cp "$fixtures/$k" "$fixtures/$k.pub" "$dry/private/"
    chmod 600 "$dry/private/$k"
  done
}

commit() { git -C "$repo" add -A && git -C "$repo" commit -q --allow-empty -m "$1" && git -C "$repo" push -q origin HEAD:master; }

# keys <name>...: a commit whose connector/release_keys holds those fixture keys, which
# docs/allowed_signers also lists, keeping the keys it had.
keys() {
  local k
  : > "$repo/connector/release_keys"
  for k in "$@"; do
    cat "$fixtures/$k.pub" >> "$repo/connector/release_keys"
    grep -qF "$(awk '{ print $2 }' "$fixtures/$k.pub")" "$repo/docs/allowed_signers" ||
      echo "team@snowyghost.com namespaces=\"file,ovenlight-latest\" $(awk '{ print $1, $2 }' "$fixtures/$k.pub")" >> "$repo/docs/allowed_signers"
  done
  commit "release keys: $*"
}

# signers <name>...: a commit whose docs/allowed_signers lists exactly those keys.
signers() {
  local k
  for k in "$@"; do
    echo "team@snowyghost.com namespaces=\"file,ovenlight-latest\" $(awk '{ print $1, $2 }' "$fixtures/$k.pub")"
  done > "$repo/docs/allowed_signers"
  commit "allowed signers: $*"
}

# keyfolder <Touch ID key> <paper key>: the Air's ~/.ssh/ovenlight-release-keys holds those
# fixture keys as touchid.pub and backup.pub.
keyfolder() {
  cp "$fixtures/$1.pub" "$dry/keys/touchid.pub"
  cp "$fixtures/$2.pub" "$dry/keys/backup.pub"
}

# swapair: in a planned move, the other Air's key folder takes this one's place. carry: that
# Air's history is merged into this one's. newair: a replacement Air, with an empty key folder.
swapair() { mv "$dry/keys" "$dry/air"; mv "$dry/otherair" "$dry/keys"; mv "$dry/air" "$dry/otherair"; }
# macOS's cp -n exits 1 when it skips a file.
carry() { cp -Rn "$dry/otherair/history/" "$dry/keys/history" || true; }
newair() { mv "$dry/keys" "$dry/lostair"; mkdir "$dry/keys"; }

# run <command>...: runs it, and fails with its output if it fails.
run() {
  "$@" > "$dry/log" 2>&1 || { cat "$dry/log" >&2; fail "$*"; }
}

# refused <message> <command>...: runs it, and fails unless it's refused with that message.
refused() {
  local want="$1"
  shift
  if "$@" > "$dry/log" 2>&1; then cat "$dry/log" >&2; fail "not refused: $*"; fi
  grep -qF -- "$want" "$dry/log" || { cat "$dry/log" >&2; fail "refused, but not with \"$want\": $*"; }
  pass "refused: $(grep -F -- "$want" "$dry/log" | head -1)"
}

release() { "$repo/scripts/release-connector.sh" --unsigned "$@"; }
# nokey <option>...: sign-connector.sh on the Air, which never writes to its ~/Sync, so no
# link an agent syncs there can redirect a write. What it sends the mini, in mini/, is then
# filed in the records, which stand in for the mini's own folder.
nokey() {
  local s=0 d f t
  chmod -R a-w "$dry/sync"
  "$repo/scripts/sign-connector.sh" "$@" || s=$?
  chmod -R u+w "$dry/sync"
  for d in "$dry"/mini/releases/*; do
    t="$dry/sync/releases/${d##*/}"
    mkdir -p "$t"
    for f in "$d"/*; do mv "$f" "$t/"; done
    rmdir "$d"
  done
  return $s
}
# sign <key> <option>...: signed with that fixture key.
sign() {
  local k="$1"
  shift
  nokey --key "$dry/private/$k" "$@"
}
publish() { "$repo/scripts/publish-connector.sh" "$@"; }
# land <option>...: published on the mini, then seen by --check on the Air, which stands in
# for the wait a dry run skips.
land() {
  run publish "$@"
  run nokey --check
}

# Serials are seconds, and each must be above the last one signed, so the scenario's clock
# steps a second on.
tick() { ahead=$((ahead + 1)); }

# build <version> <secure> [<reinstallBelow>]: built; signfolder <version> <key>: the folder
# signed, then tagged on the build's commit as development.md says, never moved, as a
# pushed tag can't be, then published.
build() { run release "$@"; }
signfolder() {
  local c
  run sign "$2" "$1"
  cp "$dry/log" "$dry/signed"
  read -r c _ < "$dry/build/commit"
  git -C "$repo" tag -m "Connector $1" "connector-v$1" "$c" > /dev/null || fail "connector-v$1 is tagged already"
  run publish "$1"
  folder_is "$1"
}
promote() {
  tick
  run sign "$2" --promote "$1"
  land --promote "$1"
  latest_is "$1" "$2"
}
# pull <version> <key> <back to>
pull() {
  tick
  run sign "$2" --pull "$1"
  land --pull "$1"
  latest_is "$3" "$2"
}
# resign <key> <live>
resign() {
  tick
  run sign "$1" --resign
  land --resign
  latest_is "$2" "$1"
}
# ship <version> <secure> <key> [<reinstallBelow>]: built, signed, published and promoted.
ship() {
  build "$1" "$2" ${4:+"$4"}
  signfolder "$1" "$3"
  promote "$1" "$3"
}

# newestlive: the newest index the mini's records mark live.
newestlive() {
  local d="$dry/sync/releases" f
  for f in "$d"/*/*.live; do f="${f#"$d/"}"; echo "${f%.live}"; done | sort -t- -k2,2n | tail -1
}
# lastsigned <version>: the index this Air signed last names that release.
lastsigned() {
  local f last=
  for f in "$dry"/keys/history/*/*-[0-9]*.json; do
    if [ -z "$last" ] || [[ "${f##*-}" > "${last##*-}" ]]; then last="$f"; fi
  done
  [ "$(field latest "$last")" = "$1" ] || fail "the Air signed an index naming $(field latest "$last"), not $1"
  pass "the Air signed an index naming $1"
}

# forge <version> <kind> <key> <release>: an index signed straight with ssh-keygen, for a
# publish to refuse on its own, as sign-connector.sh would have first: <release>'s index,
# with the time now as its serial, built on the newest index published. It's in $forged.
forge() {
  local d="$dry/sync/releases" s
  tick
  s="$(date +%s)"
  forged="$d/$1/$2-$s"
  sed -E "s/(\"serial\": )[0-9]+/\1$s/" "$d/$4/canary.json" > "$forged.json"
  ssh-keygen -Y sign -q -f "$dry/private/$3" -n ovenlight-latest < "$forged.json" > "$forged.json.sig"
  newestlive > "$forged.base"
}
# cutshort <key> <option>...: signed on the Air, and its publish fails at latest.json.
cutshort() {
  local k="$1"
  shift
  tick
  run sign "$k" "$@"
  chmod 444 "$dry/bucket/connector/latest.json"
  if publish "$@" > "$dry/log" 2>&1; then fail "the upload of latest.json didn't fail"; fi
  chmod 644 "$dry/bucket/connector/latest.json"
}
# show <version>/<kind>: latest.json is that index, as a publish of it landing late makes it,
# or whoever holds the bucket.
show() {
  local p=("$dry/sync/releases/$1"-*.json)
  cp "${p[0]}" "$dry/bucket/connector/latest.json"
  cp "${p[0]}.sig" "$dry/bucket/connector/latest.json.sig"
}
# checked <text>: --check says it.
checked() {
  run nokey --check
  grep -qF -- "$1" "$dry/log" || { cat "$dry/log" >&2; fail "--check didn't say \"$1\""; }
  pass "--check: $(tail -1 "$dry/log")"
}

# header <key> <cache-control>: the object's cache, as uploaded.
header() {
  grep -qxF "Cache-Control: $2" "$dry/headers/$1" || fail "$1 isn't cached as \"$2\": $(cat "$dry/headers/$1" 2>&1)"
}
# filesof <version>: the files of its folder.
filesof() { echo "$(awk '{ print $2 }' "$dry/sync/releases/$1/SHA256SUMS") SHA256SUMS SHA256SUMS.sig"; }
folder_is() {
  local f
  for f in $(filesof "$1"); do
    [ -f "$dry/bucket/connector/$1/$f" ] || fail "no connector/$1/$f"
    header "connector/$1/$f" "public, max-age=31536000, immutable"
  done
  pass "connector/$1/ holds its files, cached for a year"
}
# latest_is <version> <key>: latest.json names it, signed with that key, and latest/ holds
# its files, each uploaded with a short cache.
latest_is() {
  local f j="$dry/bucket/connector/latest.json"
  [ "$(field latest "$j")" = "$1" ] || fail "latest.json names $(field latest "$j"), not $1"
  ssh-keygen -Y verify -f <(awk '{ print "k", $1, $2 }' "$fixtures/$2.pub") -I k -n ovenlight-latest \
    -s "$j.sig" < "$j" > /dev/null 2>&1 || fail "latest.json isn't signed by $2"
  for f in $(filesof "$1"); do
    cmp -s "$dry/bucket/connector/latest/$f" "$dry/bucket/connector/$1/$f" || fail "latest/$f isn't $1's"
    header "connector/latest/$f" "public, max-age=300"
  done
  header connector/latest.json "public, max-age=300"
  header connector/latest.json.sig "public, max-age=300"
  pass "latest.json names $1, signed by $2, and latest/ holds $1's files, both cached for 5 minutes"
}
untouched() {
  cmp -s "$dry/bucket/connector/latest.json" "$dry/1.0.9.json" || fail "latest.json changed"
  [ "$(cat "$dry/bucket/connector/latest/SHA256SUMS")" = "1.0.9's" ] || fail "latest/ changed"
  pass "latest.json and latest/ are still 1.0.9's"
}
# realpublish <option>...: publish-connector.sh outside a dry run, with a home of the scenario's.
realpublish() { env -u OVENLIGHT_RELEASE_DRY HOME="$dry/home" "$repo/scripts/publish-connector.sh" "$@"; }
# later <days>: the scenario's clock moves that many days on.
later() { ahead=$((ahead + $1 * 86400)); }

scenario_phase7() {
  fresh phase7 "the updater release U and U+1, over 1.0.9's latest.json, then U+1 pulled back to U"
  keyfolder air1 paper1
  keys air1 paper1
  build 1.1.0 1.0.6 1.1.0
  signfolder 1.1.0 air1
  untouched
  build 1.1.1 1.0.6
  [ "$(field reinstallBelow "$dry/build/index.json")" = 1.1.0 ] || fail "U+1's reinstallBelow isn't U's"
  pass "U+1 takes U's reinstallBelow"
  signfolder 1.1.1 air1
  untouched
  promote 1.1.0 air1
  promote 1.1.1 air1
  pull 1.1.1 air1 1.1.0
  # Whoever holds the bucket rolls latest.json back to the promote before, which the Air saw.
  d="$dry/sync/releases"
  cp "$d"/1.1.1/promote-*.json "$dry/bucket/connector/latest.json"
  cp "$d"/1.1.1/promote-*.json.sig "$dry/bucket/connector/latest.json.sig"
  refused "older than 1.1.1/pull-" nokey --check
  land --pull 1.1.1
  latest_is 1.1.0 air1
  build 1.1.1 1.0.6
  refused "1.1.1 was promoted already" sign air1 1.1.1
  tick
  refused "nothing promoted before 1.1.0" sign air1 --pull 1.1.0
  refused "with no leading zeros or suffix, not 1.01.0" release 1.01.0 1.0.6 1.1.0
  refused "with no leading zeros or suffix, not 01.1.0" publish --promote 01.1.0
}

scenario_canary() {
  fresh canary "a failed canary before U's promote"
  keyfolder air1 paper1
  keys air1 paper1
  build 1.1.0 1.0.6 1.1.0
  run sign air1 1.1.0
  # The folder goes up only once its tag is the commit it was built from.
  refused "the commit 1.1.0 was built from" publish 1.1.0
  commit "after 1.1.0"
  git -C "$repo" tag -m "Connector 1.1.0" connector-v1.1.0
  refused "the commit 1.1.0 was built from" publish 1.1.0
  git -C "$repo" tag -f -m "Connector 1.1.0" connector-v1.1.0 HEAD~1 > /dev/null
  # Outside a dry run, the tag must be on origin as it is here, with defaults that point into
  # the scratch folder all the same. Past that check, a fixture key stops it before anything
  # is fetched or uploaded.
  mkdir -p "$dry/home/Sync/ovenlight" "$repo/build"
  ln -s "$dry/sync/releases" "$dry/home/Sync/ovenlight/releases"
  ln -s "$dry/build" "$repo/build/release"
  refused "connector-v1.1.0 isn't pushed to origin as it is here" realpublish 1.1.0
  git -C "$repo" push -q origin HEAD:refs/tags/connector-v1.1.0
  refused "connector-v1.1.0 isn't pushed to origin as it is here" realpublish 1.1.0
  git -C "$repo" push -q -f origin connector-v1.1.0
  refused "is a dry-run fixture key" realpublish 1.1.0
  run publish 1.1.0
  folder_is 1.1.0
  refused "if one is signed on the Air, scripts/sign-connector.sh --check there sends it here" publish --promote 1.1.0
  refused "isn't the live release (nothing is promoted)" sign air1 --pull 1.1.0
  refused "no promote, pull or resign is signed" publish --pull 1.1.0
  refused "no index is published yet" sign air1 --resign
  untouched
}

scenario_pullback() {
  fresh pullback "B promoted, C's canary failing, then B pulled back to A"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  ship 1.1.1 1.0.6 air1
  build 1.1.2 1.0.6
  signfolder 1.1.2 air1
  latest_is 1.1.1 air1
  # An agent holding ~/Sync copies 1.1.2's canary index, which failed, into the live release's
  # folder, and renames the live promote into 1.1.2's, so a resign would make 1.1.2 live. The
  # Air reads neither.
  d="$dry/sync/releases"
  mkdir "$dry/hidden"
  cp "$d"/1.1.1/canary.json* "$dry/hidden/"
  cp "$d"/1.1.2/canary.json* "$d/1.1.1/"
  n="$(newestlive)"
  for f in "$d/$n".*; do mv "$f" "$d/1.1.2/${f#"$d/1.1.1/"}"; done
  tick
  run sign air1 --resign
  lastsigned 1.1.1
  mv "$dry"/hidden/* "$d/1.1.1/"
  for f in "$d"/1.1.2/promote-*; do mv "$f" "$d/1.1.1/"; done
  refused "1.1.2 isn't the live release (1.1.1)" sign air1 --pull 1.1.2
  forge 1.1.2 pull air1 1.1.1
  refused "1.1.2 isn't the live release (1.1.1)" publish --pull 1.1.2
  pull 1.1.1 air1 1.1.0
  # It deletes the pull's records, so a resign would bring 1.1.1 back.
  mv "$d"/1.1.1/pull-* "$dry/hidden/"
  tick
  run sign air1 --resign
  lastsigned 1.1.0
}

scenario_stale() {
  fresh stale "a pull signed and not yet published"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  ship 1.1.1 1.0.6 air1
  tick
  run sign air1 --pull 1.1.1
  # Until it's published, or a fresh pull is, the Air signs no promote or resign.
  build 1.1.2 1.0.6
  signfolder 1.1.2 air1
  tick
  refused "isn't published: publish it on the mini, or sign a fresh pull" sign air1 --promote 1.1.2
  pull 1.1.1 air1 1.1.0
  # An agent holding ~/Sync swaps an archive's hash, signs SHA256SUMS and the canary index to
  # match with a key of its own, and lists that key in every release's release_keys.
  d="$dry/sync/releases/1.1.0"
  h="$(head -c 8 "$d/SHA256SUMS")"
  sed -i '' "s/$h/deadbeef/" "$d/SHA256SUMS" "$d/canary.json"
  ssh-keygen -Y sign -q -f "$dry/private/air2" -n file < "$d/SHA256SUMS" > "$d/SHA256SUMS.sig"
  ssh-keygen -Y sign -q -f "$dry/private/air2" -n ovenlight-canary < "$d/canary.json" > "$d/canary.json.sig"
  for f in "$dry"/sync/releases/*/release_keys; do cat "$fixtures/air2.pub" >> "$f"; done
  tick
  run sign air1 --resign
  ! grep -q deadbeef "$dry"/keys/history/1.1.0/resign-*.json || fail "the resign took the hash from ~/Sync"
  pass "the resign takes 1.1.0's index from the Air's history"
}

scenario_early() {
  fresh early "a promote signed before a pull"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  ship 1.1.1 1.0.6 air1
  build 1.1.2 1.0.6
  signfolder 1.1.2 air1
  tick
  run sign air1 --promote 1.1.2
  pull 1.1.1 air1 1.1.0
  refused "If not, sign the index on the Air first: scripts/sign-connector.sh --promote 1.1.2" publish --promote 1.1.2
  promote 1.1.2 air1
}

scenario_rerun() {
  fresh rerun "a publish cut short or uploaded already, finished or uploaded again by running it again"
  keyfolder air1 paper1
  keys air1 paper1
  build 1.1.0 1.0.6 1.1.0
  signfolder 1.1.0 air1
  cutshort air1 --promote 1.1.0
  cmp -s "$dry/bucket/connector/latest.json" "$dry/1.0.9.json" || fail "latest.json changed"
  pass "the publish cut short left latest.json as it was"
  land --promote 1.1.0
  latest_is 1.1.0 air1
  # Run again once it's up, it keeps when it went up, which the rotation's waits count from.
  p=("$dry"/sync/releases/1.1.0/promote-*.live)
  cp "${p[0]}" "$dry/live"
  later 1
  run publish --promote 1.1.0
  latest_is 1.1.0 air1
  cmp -s "${p[0]}" "$dry/live" || fail "publishing 1.1.0 again moved its .live"
  pass "publishing 1.1.0 again keeps its .live"
  ship 1.1.1 1.0.6 air1
  cutshort air1 --pull 1.1.1
  run publish --pull 1.1.1
  land --pull 1.1.1
  latest_is 1.1.0 air1
  cutshort air1 --resign
  land --resign
  latest_is 1.1.0 air1
  # A send from the Air cut short can leave the mini a promote without its .base, or with an
  # empty one, and --check on the Air sends it again.
  build 1.1.2 1.0.6
  signfolder 1.1.2 air1
  tick
  run sign air1 --promote 1.1.2
  rm "$dry"/sync/releases/1.1.2/promote-*.base
  refused "--check on the Air sends the books again" publish --promote 1.1.2
  p=("$dry"/sync/releases/1.1.2/promote-*.json)
  : > "${p[0]%.json}.base"
  refused "--check on the Air sends the books again" publish --promote 1.1.2
  run nokey --check
  land --promote 1.1.2
  latest_is 1.1.2 air1
}

scenario_dropped() {
  fresh dropped "a promote, pull and resign each cut short and dropped by the next signature, which supersedes them"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  build 1.1.1 1.0.6
  signfolder 1.1.1 air1
  # The promote cut short didn't go out, so a resign drops it.
  cutshort air1 --promote 1.1.1
  checked "latest.json is 1.1.0/promote-"
  tick
  run sign air1 --resign
  refused "If not, scripts/publish-connector.sh --resign" publish --promote 1.1.1
  # Its publish lands late, before the resign goes up, or whoever holds the bucket shows it
  # after. Either way the Air never counts it.
  show 1.1.1/promote
  refused "which 1.1.0/resign-" nokey --check
  run publish --resign
  checked "so 1.1.0 is live"
  latest_is 1.1.0 air1
  # So the next release's pull goes back to 1.1.0.
  build 1.1.2 1.0.6
  signfolder 1.1.2 air1
  promote 1.1.2 air1
  # A pull cut short is dropped by a fresh pull, and a resign by a fresh resign.
  cutshort air1 --pull 1.1.2
  checked "latest.json is 1.1.2/promote-"
  pull 1.1.2 air1 1.1.0
  cutshort air1 --resign
  checked "latest.json is 1.1.2/pull-"
  resign air1 1.1.0
}

scenario_unsent() {
  fresh unsent "a resign dropping a promote cut short, whose send to the mini fails, sent again by the Air"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  build 1.1.1 1.0.6
  signfolder 1.1.1 air1
  cutshort air1 --promote 1.1.1
  checked "latest.json is 1.1.0/promote-"
  tick
  touch "$dry/nosend"
  refused "couldn't send what it signed to the mini: run this again" sign air1 --resign
  rm "$dry/nosend"
  # The mini still holds the promote as the newest, and points back to the Air before it.
  refused "If the Air holds a newer one, signed since or lost here, scripts/sign-connector.sh --check there sends it here. If not, scripts/publish-connector.sh --promote 1.1.1" publish --resign
  # The promote's publish lands late: --check refuses it, and sends the resign.
  show 1.1.1/promote
  refused "superseded before this Air saw it go up: publish 1.1.0/resign-" nokey --check
  land --resign
  latest_is 1.1.0 air1
}

scenario_mended() {
  fresh mended "published indexes the mini lost or holds changed, sent again by the Air"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  ship 1.1.1 1.0.6 air1
  p=("$dry"/sync/releases/1.1.1/promote-*.json)
  rm "${p[0]}" "${p[0]}.sig" "${p[0]%.json}.base" "${p[0]%.json}.live"
  p=("$dry"/sync/releases/1.1.0/promote-*.json)
  : > "${p[0]%.json}.base"
  refused "--check on the Air sends the books again" publish --resign
  run nokey --check
  resign air1 1.1.1
  pull 1.1.1 air1 1.1.0
}

scenario_movedout() {
  fresh movedout "a promoted release's folder the mini lost, sent again by the Air, then the records reset"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  ship 1.1.1 1.0.6 air1
  tick
  run sign air1 --resign
  rm "$dry"/sync/releases/1.1.0/{release_keys,canary.json,canary.json.sig}
  if publish --resign > "$dry/log" 2>&1; then fail "published with 1.1.0's signed files gone"; fi
  tail -1 "$dry/log" | grep -qF "/sync/releases/1.1.0/release_keys" || { cat "$dry/log" >&2; fail "the refusal doesn't end on the missing file"; }
  pass "refused: $(tail -1 "$dry/log")"
  rm "$dry"/sync/releases/1.1.1/resign-*.json.sig
  refused "has no .sig in" publish --resign
  mv "$dry/sync/releases/1.1.0" "$dry/lost"
  refused "--check on the Air sends the books again" publish --resign
  run nokey --check
  land --resign
  latest_is 1.1.1 air1
  pull 1.1.1 air1 1.1.0
  # An Air whose history doesn't hold latest.json sends the mini none of its books.
  mv "$dry/sync/releases" "$dry/reset"
  mkdir "$dry/sync/releases"
  cp "$dry/1.0.9.json" "$dry/bucket/connector/latest.json"
  refused "latest.json is unsigned, and it was 1.1.1/pull-" nokey --check
  [ -z "$(ls "$dry/sync/releases")" ] || fail "the Air sent its books into the reset records"
  pass "the reset records are still empty"
  refused "If the mini lost its records, scripts/sign-connector.sh --check on the Air sends them back" release 1.1.2 1.0.6
}

scenario_behind() {
  fresh behind "a release folder the mini lost before its promote, then the mini's newest indexes lost"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  build 1.1.1 1.0.6
  signfolder 1.1.1 air1
  # Its promote takes the folder's signed files along.
  mv "$dry/sync/releases/1.1.1" "$dry/lost"
  promote 1.1.1 air1
  # Records that lack the index latest.json is, as an older backup restored leaves them,
  # never take latest.json back.
  p=("$dry"/sync/releases/1.1.1/promote-*)
  rm "${p[@]}"
  refused "latest.json was signed after 1.1.0/promote-" publish --promote 1.1.0
  run nokey --check
  resign air1 1.1.1
}

scenario_droppull() {
  fresh droppull "a promote cut short and dropped by a pull of the release before it, then shown to the Air"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  ship 1.1.1 1.0.6 air1
  build 1.1.2 1.0.6
  signfolder 1.1.2 air1
  cutshort air1 --promote 1.1.2
  checked "latest.json is 1.1.1/promote-"
  tick
  run sign air1 --pull 1.1.1
  run publish --pull 1.1.1
  show 1.1.2/promote
  refused "which 1.1.1/pull-" nokey --check
  show 1.1.1/pull
  checked "so 1.1.0 is live"
  tick
  refused "1.1.2 isn't the live release (1.1.0)" sign air1 --pull 1.1.2
  run sign air1 --resign
  lastsigned 1.1.0
}

scenario_dropfirst() {
  fresh dropfirst "the first promote cut short and dropped by promoting the next release, then shown to the Air"
  keyfolder air1 paper1
  keys air1 paper1
  build 1.1.0 1.0.6 1.1.0
  signfolder 1.1.0 air1
  build 1.1.1 1.0.6
  signfolder 1.1.1 air1
  cutshort air1 --promote 1.1.0
  checked "latest.json is unsigned, so nothing is promoted yet"
  tick
  run sign air1 --promote 1.1.1
  run publish --promote 1.1.1
  show 1.1.0/promote
  refused "which 1.1.1/promote-" nokey --check
  show 1.1.1/promote
  checked "so 1.1.1 is live"
  tick
  refused "nothing promoted before 1.1.1" sign air1 --pull 1.1.1
}

scenario_seenresign() {
  fresh seenresign "a promote cut short, then shown to the Air by the resign that would drop it"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  build 1.1.1 1.0.6
  signfolder 1.1.1 air1
  cutshort air1 --promote 1.1.1
  checked "latest.json is 1.1.0/promote-"
  show 1.1.1/promote
  tick
  refused "went up to 1.1.1/promote-" sign air1 --resign
  checked "so 1.1.1 is live"
  pull 1.1.1 air1 1.1.0
}

scenario_seenfirst() {
  fresh seenfirst "the first promote cut short, then shown to the Air by the next release's promote"
  keyfolder air1 paper1
  keys air1 paper1
  build 1.1.0 1.0.6 1.1.0
  signfolder 1.1.0 air1
  build 1.1.1 1.0.6
  signfolder 1.1.1 air1
  cutshort air1 --promote 1.1.0
  run nokey --check
  show 1.1.0/promote
  tick
  refused "went up to 1.1.0/promote-" sign air1 --promote 1.1.1
  checked "so 1.1.0 is live"
  tick
  refused "fix it forward with the next release" sign air1 --pull 1.1.0
  promote 1.1.1 air1
  pull 1.1.1 air1 1.1.0
}

scenario_droplost() {
  fresh droplost "a promote dropped by a resign signed on an Air lost before it's published"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  build 1.1.1 1.0.6
  signfolder 1.1.1 air1
  cutshort air1 --promote 1.1.1
  checked "latest.json is 1.1.0/promote-"
  tick
  run sign air1 --resign
  newair
  cp "$fixtures/air2.pub" "$dry/keys/touchid.pub"
  cat "$fixtures/air1.pub" "$fixtures/paper1.pub" > "$dry/import"
  run nokey --import "$dry/import"
  grep -q "^  1.1.1/promote-.*, naming 1.1.1, built from [0-9a-f]*, superseded$" "$dry/log" || { cat "$dry/log" >&2; fail "the import didn't show the promote superseded"; }
  grep -q "^  1.1.0/resign-.*, naming 1.1.0, built from [0-9a-f]*, not published yet$" "$dry/log" || { cat "$dry/log" >&2; fail "the import didn't show the resign unpublished"; }
  grep -qx "  promoted: 1.1.0" "$dry/log" || { cat "$dry/log" >&2; fail "the import counts the promote"; }
  pass "the import shows the chain to 1.1.0, the promote superseded and the resign not published yet"
  run publish --resign
  latest_is 1.1.0 air1
  show 1.1.1/promote
  refused "which 1.1.0/resign-" nokey --check
  show 1.1.0/resign
  checked "so 1.1.0 is live"
  tick
  run sign paper1 --resign
  lastsigned 1.1.0
}

scenario_dropmove() {
  fresh dropmove "a promote dropped during a planned move, then shown to each Air"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  mkdir "$dry/otherair"
  cp "$dry"/keys/{touchid.pub,backup.pub} "$dry/otherair/"
  build 1.1.1 1.0.6
  signfolder 1.1.1 air1
  cutshort air1 --promote 1.1.1
  checked "latest.json is 1.1.0/promote-"
  tick
  run sign air1 --resign
  run publish --resign
  show 1.1.1/promote
  # The other Air, even with a .seen for it that one with an older history could have written.
  swapair
  p=("$dry"/otherair/history/1.1.1/promote-*.json)
  date +%s > "${p[0]%.json}.seen"
  carry
  refused "which 1.1.0/resign-" nokey --check
  show 1.1.0/resign
  checked "so 1.1.0 is live"
  tick
  run sign air1 --resign
  lastsigned 1.1.0
}

scenario_lost() {
  fresh lost "a lost Air: its history imported, then the backup key brings in two new keys, and signs a pull"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  cp -R "$dry/keys/history" "$dry/stale"
  ship 1.1.1 1.0.6 air1
  pull 1.1.1 air1 1.1.0
  # The replacement Air starts with an empty key folder, and imports its history with the keys
  # checked against the paper page. Its Touch ID key's .pub stands in for the handle.
  newair
  cp "$fixtures/air2.pub" "$dry/keys/touchid.pub"
  cat "$fixtures/air1.pub" "$fixtures/paper1.pub" > "$dry/import"
  # A backup of the history from before the last promote is deleted, then imported.
  cp -R "$dry/stale" "$dry/keys/history"
  refused "After a lost Air, delete it and run --import" nokey --check
  refused "once it's deleted" nokey --import "$dry/import"
  rm -r "$dry/keys/history"
  # A pull renamed by an agent holding ~/Sync, so it sorts before the promote it pulls, is
  # skipped, and latest.json, which is that pull, isn't in what's imported.
  d="$dry/sync/releases/1.1.1"
  for f in "$d"/pull-*; do mv "$f" "$d/pull-0-${f##*/pull-}"; done
  refused "skipped 1.1.1/pull-0-" nokey --import "$dry/import"
  for f in "$d"/pull-0-*; do mv "$f" "$d/pull-${f##*/pull-0-}"; done
  # An agent holding ~/Sync makes up a promote of 1.1.1 signed with another key, points 1.1.0's
  # commit at one whose release_keys lists the new key, and builds the pull on the promote.
  keys air2 paper2 paper1
  d="$dry/sync/releases"
  forge 1.1.1 promote paper2 1.1.1
  cp "$d/1.1.0/commit" "$dry/commit"
  git -C "$repo" rev-parse HEAD > "$d/1.1.0/commit"
  refused "1.1.0's commit, lists one of this Air's new keys" nokey --import "$dry/import"
  cp "$dry/commit" "$d/1.1.0/commit"
  # The tag this clone holds for 1.1.0 gone, then on another commit than 1.1.0's commit file.
  t="$(git -C "$repo" rev-parse refs/tags/connector-v1.1.0)"
  git -C "$repo" update-ref -d refs/tags/connector-v1.1.0
  refused "connector-v1.1.0 isn't in this clone: fetch tags" nokey --import "$dry/import"
  git -C "$repo" update-ref refs/tags/connector-v1.1.0 HEAD
  refused "but connector-v1.1.0 in this clone names" nokey --import "$dry/import"
  git -C "$repo" update-ref refs/tags/connector-v1.1.0 "$t"
  q=("$d"/1.1.1/pull-*.base)
  cp "${q[0]}" "$dry/base"
  echo "1.1.1/${forged##*/}" > "${q[0]}"
  refused "its .base doesn't name an index signed before it" nokey --import "$dry/import"
  cp "$dry/base" "${q[0]}"
  run nokey --import "$dry/import"
  grep -q "^skipped 1.1.1/promote-" "$dry/log" || { cat "$dry/log" >&2; fail "the import took the made-up promote"; }
  grep -qx "  pulled: 1.1.1" "$dry/log" || { cat "$dry/log" >&2; fail "the import lost the pull"; }
  grep -q "^  1.1.1/pull-.*, naming 1.1.0, built from $(cat "$d/1.1.0/commit"), published\$" "$dry/log" ||
    { cat "$dry/log" >&2; fail "the import didn't show the commit the pull's release was built from"; }
  grep -q "^latest.json is 1.1.1/pull-" "$dry/log" || { cat "$dry/log" >&2; fail "the import didn't find latest.json"; }
  pass "the import skips the made-up promote, keeps the pull, shows what it was built from, and finds latest.json in what it imported"
  rm "$forged".*
  refused "exists" nokey --import "$dry/import"
  # Key setup makes the two new keys, and the release lists them and the paper key.
  keyfolder air2 paper2
  build 1.1.2 1.0.6
  refused "isn't the two keys in" sign air2 1.1.2
  signfolder 1.1.2 paper1
  grep -qF "then scripts/sign-connector.sh --resign here with a key 1.1.2 lists" "$dry/signed" || { cat "$dry/signed" >&2; fail "1.1.2 can't check the live index, and its folder's last line skips the resign"; }
  pass "1.1.2's folder sends the live index for a resign before the canary"
  promote 1.1.2 paper1
  pull 1.1.2 paper1 1.1.0
  # The pulled rotation leaves owners on the old keys, so the next release repeats it.
  build 1.1.3 1.0.6
  signfolder 1.1.3 paper1
  if ! grep -q "then the canary with" "$dry/signed" || grep -qF -- "--resign" "$dry/signed"; then
    cat "$dry/signed" >&2
    fail "1.1.3 checks the live index, and its folder's last line asks for a resign"
  fi
  pass "1.1.3's folder goes straight to the canary"
  promote 1.1.3 paper1
}

scenario_lostpaper() {
  fresh lostpaper "a lost paper key, then a lost Air: the Air's promotes don't restart the new paper key's wait"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  build 1.1.3 1.0.6
  signfolder 1.1.3 air1
  # R lists the Air's key and a new paper key, whose wait starts at R's promote.
  rm "$dry/keys/backup.pub"
  keyfolder air1 paper2
  keys air1 paper2
  signers air1 paper2
  ship 1.1.1 1.0.6 air1
  tick
  # 1.1.3, signed before, lists the lost key, so it's never promoted, even once an agent holding
  # ~/Sync edits its release_keys there.
  cat "$fixtures/air1.pub" "$fixtures/paper2.pub" > "$dry/sync/releases/1.1.3/release_keys"
  refused "1.1.3's release_keys isn't the two keys in" sign air1 --promote 1.1.3
  refused "42 days after latest.json began naming" sign paper2 --resign
  # A release that mustn't ship goes out, and the new paper key pulls it, as it would after a
  # lost Air, without waiting.
  ship 1.1.2 1.0.6 air1
  pull 1.1.2 paper2 1.1.1
  later 43
  ship 1.1.4 1.0.6 air1
  # The Air is lost, and the new paper key signs what the next R needs at once, with paper1
  # standing in for the paper key after it. The lost paper key signed nothing, so the import
  # doesn't trust it.
  newair
  cp "$fixtures/air2.pub" "$dry/keys/touchid.pub"
  cat "$fixtures/air1.pub" "$fixtures/paper2.pub" > "$dry/import"
  run nokey --import "$dry/import"
  keyfolder air2 paper1
  keys air2 paper1 paper2
  build 1.1.5 1.0.6
  signfolder 1.1.5 paper2
  resign paper2 1.1.4
  promote 1.1.5 paper2
}

scenario_paperpull() {
  fresh paperpull "the Air that signed the live index lost before its pull, which the paper key signs"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  ship 1.1.1 1.0.6 air1
  forge 1.1.1 pull paper2 1.1.0
  refused "isn't signed by a key any release lists" publish --pull 1.1.1
  # A key that only a release not yet promoted lists can't sign it either.
  keyfolder air2 paper1
  keys air2 paper1 air1
  build 1.1.2 1.0.6
  signfolder 1.1.2 air1
  forge 1.1.1 pull air2 1.1.0
  refused "1.1.0/release_keys doesn't list the pull's key" publish --pull 1.1.1
  pull 1.1.1 paper1 1.1.0
}

scenario_move() {
  fresh move "a planned move to a new Air, with releases inside and after its four weeks"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  # The new Air's key replaces the old one's in the old Air's key folder, and the old Air signs.
  # The new Air's folder gets the same .pub files.
  keyfolder air2 paper1
  mkdir "$dry/otherair"
  cp "$dry"/keys/{touchid.pub,backup.pub} "$dry/otherair/"
  keys air2 paper1 air1
  build 1.1.1 1.0.6
  signfolder 1.1.1 air1
  promote 1.1.1 air1
  # Needed within the four weeks: signed with the old key, listing it, and pulled with it.
  build 1.1.2 1.0.6
  signfolder 1.1.2 air1
  promote 1.1.2 air1
  # The release after drops the old key, and the new Air signs it once it has the old Air's
  # history.
  keys air2 paper1
  build 1.1.3 1.0.6
  swapair
  refused "After a planned move, copy the other Air's history in first" sign air2 1.1.3
  carry
  signfolder 1.1.3 air2
  # Computers asleep on 1.1.0 hold only the old keys, so the new key can't sign the pull yet,
  # and the old Air signs it. Until it's published, the new Air, with that history, signs no
  # promote or resign.
  tick
  refused "Or sign the pull with the key that signed" sign air2 --pull 1.1.2
  swapair
  carry
  tick
  run sign air1 --pull 1.1.2
  swapair
  carry
  tick
  refused "1.1.2/pull-" sign air2 --resign
  land --pull 1.1.2
  latest_is 1.1.1 air1
  # The new key alone waits six weeks.
  tick
  refused "42 days after latest.json began naming" sign air2 --promote 1.1.3
  # An agent holding ~/Sync sets back when latest.json began naming 1.1.1, so the wait would
  # seem over.
  for f in "$dry"/sync/releases/1.1.1/promote-*.live; do echo $(($(cat "$f") - 43 * 86400)) > "$f"; done
  refused "42 days after latest.json began naming" sign air2 --promote 1.1.3
  tick
  refused "42 days after latest.json began naming" sign air2 --resign
  forge 1.1.3 promote air2 1.1.3
  refused "42 days after latest.json began naming" publish --promote 1.1.3
  forge 1.1.1 resign air2 1.1.1
  refused "42 days after latest.json began naming" publish --resign
  # Each change to latest.json starts the two-day wait of computers still on 1.1.0 again, so
  # the new key alone also waits two weeks after the last.
  later 30
  resign air1 1.1.1
  later 13
  tick
  refused "14 days after 1.1.1/resign-" sign air2 --resign
  forge 1.1.1 resign air2 1.1.1
  refused "14 days after 1.1.1/resign-" publish --resign
  later 1
  # The live index re-signed with the new key before the canary, once master's
  # docs/allowed_signers, which owners check latest.json with, lists that key. Then the promote
  # and a pull.
  signers air1 paper1
  tick
  run sign air2 --resign
  refused "which owners check latest.json with" publish --resign
  signers air1 paper1 air2
  land --resign
  latest_is 1.1.1 air2
  # Computers on 1.1.0 can't check the new key, so until 1.1.3 is promoted the old Air signs a
  # pull of 1.1.1 too.
  tick
  refused "1.1.0/release_keys doesn't list the pull's key" sign air2 --pull 1.1.1
  promote 1.1.3 air2
  signers air2 paper1
  tick
  run sign air2 --pull 1.1.3
  refused "add its key back first" publish --pull 1.1.3
  signers air2 paper1 air1
  land --pull 1.1.3
  latest_is 1.1.1 air2
  # Computers that took 1.1.3 keep it, so the live index can't be signed again with the key it
  # dropped.
  tick
  refused "1.1.3/release_keys doesn't list this key" sign air1 --resign
  forge 1.1.1 resign air1 1.1.1
  refused "1.1.3/release_keys lists" publish --resign
  # 1.1.3, which dropped the old key, was pulled, so the next release is checked against its
  # keys too: the old key can't sign it.
  keys air2 paper1 air1
  build 1.1.4 1.0.6
  refused "1.1.3/release_keys doesn't list this key" sign air1 1.1.4
  keys air2 paper1
  build 1.1.4 1.0.6
  signfolder 1.1.4 air2
  promote 1.1.4 air2
}

scenario_moved() {
  fresh moved "a planned move, then the new Air lost and restored from a backup of it"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  keyfolder air2 paper1
  keys air2 paper1 air1
  ship 1.1.1 1.0.6 air1
  later 43
  mv "$dry/sync/releases/1.1.1" "$dry/gone"
  run nokey --check
  keys air2 paper1
  build 1.1.2 1.0.6
  signfolder 1.1.2 air2
  signers air1 paper1 air2
  resign air2 1.1.1
  promote 1.1.2 air2
  # The replacement deletes the key folder a backup an agent could reach brought back, and
  # imports the history with the old Air's key, the lost one and the paper key. Key setup
  # makes air3 and paper2.
  newair
  cp "$fixtures/air3.pub" "$dry/keys/touchid.pub"
  cat "$fixtures/air1.pub" "$fixtures/air2.pub" "$fixtures/paper1.pub" > "$dry/import"
  run nokey --import "$dry/import"
  keyfolder air3 paper2
  keys air3 paper2 paper1
  build 1.1.3 1.0.6
  signfolder 1.1.3 paper1
  resign paper1 1.1.2
  promote 1.1.3 paper1
}

# moveby <days>: a release that lists the new Air's key promoted with the old one, then after
# those days the new Air imports the history while that promote is still the newest index.
moveby() {
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  keyfolder air2 paper1
  keys air2 paper1 air1
  ship 1.1.1 1.0.6 air1
  later "$1"
  [ -z "${2:-}" ] || for f in "$dry"/sync/releases/1.1.1/promote-*.live; do echo $(($(cat "$f") + $2)) > "$f"; done
  newair
  keyfolder air2 paper1
  cat "$fixtures/air1.pub" "$fixtures/air2.pub" "$fixtures/paper1.pub" > "$dry/import"
  run nokey --import "$dry/import"
  signers air1 paper1 air2
}

scenario_importwait() {
  fresh importwait "a planned move by --import 43 days after the promote, which the new key's wait counts from"
  moveby 43
  resign air2 1.1.1
}

scenario_importearly() {
  fresh importearly "a planned move by --import whose records say the promote went up before it was signed"
  moveby 30 $((-43 * 86400))
  tick
  refused "42 days after latest.json began naming" sign air2 --resign
  later 13
  resign air2 1.1.1
}

scenario_rule() {
  fresh rule "a release signed while its key was trusted, then promoted after a pull took that trust away"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  keyfolder air2 paper1
  keys air2 paper1 air1
  ship 1.1.1 1.0.6 air1
  # Signed while 1.1.1, which lists air2, is live. 1.1.0, which doesn't, is live again after the
  # pull, so the computers that would install 1.1.2 can't check air2.
  keys air2 paper1
  build 1.1.2 1.0.6
  signfolder 1.1.2 air2
  pull 1.1.1 air1 1.1.0
  tick
  refused "1.1.0/release_keys doesn't list this key" sign air2 --promote 1.1.2
  forge 1.1.2 promote air2 1.1.2
  refused "1.1.0/release_keys, which updaters installing 1.1.2 hold" publish --promote 1.1.2
}

scenario_secure() {
  fresh secure "a signed promote that raises secure and mustn't ship, superseded with --resign"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  ship 1.1.1 1.0.6 air1
  build 1.1.2 1.1.2
  signfolder 1.1.2 air1
  tick
  run sign air1 --promote 1.1.2
  # A resign supersedes it with no other step, even once an agent holding ~/Sync marks the
  # promote live there, so the resign would make 1.1.2 the live release.
  for f in "$dry"/sync/releases/1.1.2/promote-*.json; do date +%s > "${f%.json}.live"; done
  tick
  run sign air1 --resign
  lastsigned 1.1.1
  land --resign
  latest_is 1.1.1 air1
  [ "$(field secure "$dry/bucket/connector/latest.json")" = 1.0.6 ] || fail "secure went up"
  pass "secure is still 1.0.6"
  refused "If not, sign the index on the Air first: scripts/sign-connector.sh --promote 1.1.2" publish --promote 1.1.2
  refused "1.1.3 can't go below either" release 1.1.3 1.0.5
  forge 1.1.0 promote air1 1.1.0
  refused "1.1.0 was promoted already" publish --promote 1.1.0
  build 1.1.4 1.1.2
  signfolder 1.1.4 air1
  forge 1.1.4 promote paper1 1.1.4
  refused "are signed with different keys" publish --promote 1.1.4
}

scenario_installed() {
  fresh installed "a release whose install files changed since the release its reinstallBelow comes from"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  ship 1.1.1 1.0.6 air1
  # Each installed file the release script compares, one at a time: the one before goes
  # back as it was, and the systemd unit's change stays for the builds after.
  local f last=
  for f in install.sh install.ps1 launchd/com.snowyghost.ovenlight.connector.plist systemd/ovenlight.service; do
    [ -z "$last" ] || git -C "$repo" checkout -q HEAD~1 -- "connector/$last"
    echo "# changed" >> "$repo/connector/$f"
    commit "connector/$f changes"
    refused "connector/$f changed since 1.1.1, whose reinstallBelow 1.1.0 this would carry forward. Name 1.1.2's reinstallBelow: 1.1.2 if installed computers must run the install script again, or 1.1.0 if they needn't" release 1.1.2 1.0.6
    last=$f
  done
  build 1.1.2 1.0.6 1.1.2
  [ "$(field reinstallBelow "$dry/build/index.json")" = 1.1.2 ] || fail "1.1.2's reinstallBelow isn't the one named"
  pass "1.1.2 builds with the reinstallBelow named"
  # Named to carry 1.1.0 over the change, the next release defaults to it from 1.1.2's files.
  ship 1.1.2 1.0.6 air1 1.1.0
  build 1.1.3 1.0.6
  [ "$(field reinstallBelow "$dry/build/index.json")" = 1.1.0 ] || fail "1.1.3's reinstallBelow isn't 1.1.2's"
  pass "1.1.3 takes 1.1.2's reinstallBelow, from 1.1.2's install files"
}

scenario_lower() {
  fresh lower "a release signed but not promoted keeps what it raised"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  # 1.1.2 is signed before 1.1.1 raises secure and reinstallBelow, so only its promote refuses it.
  build 1.1.2 1.0.6
  signfolder 1.1.2 air1
  # A 1.1.3 built before 1.1.1 is signed is refused when it's signed, and one built after it,
  # before it's built.
  build 1.1.3 1.0.6
  mv "$dry/build" "$dry/build-1.1.3"
  build 1.1.1 1.1.1 1.1.1
  signfolder 1.1.1 air1
  rm -r "$dry/build"
  mv "$dry/build-1.1.3" "$dry/build"
  # Even once an agent holding ~/Sync lowers 1.1.1's raise there.
  cp "$dry/sync/releases/1.1.1/canary.json" "$dry/"
  sed -i '' 's/"secure": "1.1.1", "reinstallBelow": "1.1.1"/"secure": "1.0.6", "reinstallBelow": "1.1.0"/' "$dry/sync/releases/1.1.1/canary.json"
  refused "1.1.3 can't go below either" sign air1 1.1.3
  cp "$dry/canary.json" "$dry/sync/releases/1.1.1/"
  refused "1.1.3 can't go below either" release 1.1.3 1.0.6
  refused "1.1.3 can't go below either" release 1.1.3 1.1.1 1.1.0
  # Even when whoever holds the bucket shows the Air the index before 1.1.1's promote.
  j="$dry/bucket/connector/latest.json"
  cp "$j" "$dry/before.json"
  cp "$j.sig" "$dry/before.json.sig"
  tick
  run sign air1 --promote 1.1.1
  run publish --promote 1.1.1
  cp "$j" "$dry/raised.json"
  cp "$j.sig" "$dry/raised.json.sig"
  cp "$dry/before.json" "$j"
  cp "$dry/before.json.sig" "$j.sig"
  tick
  refused "1.1.2 can't go below either" sign air1 --promote 1.1.2
  cp "$dry/raised.json" "$j"
  cp "$dry/raised.json.sig" "$j.sig"
  run nokey --check
  latest_is 1.1.1 air1
  tick
  forge 1.1.2 promote air1 1.1.2
  refused "secure would go down" publish --promote 1.1.2
}

scenario_repull() {
  fresh repull "a rotation pulled back and repeated: the new key's wait starts again"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  keyfolder air2 paper1
  keys air2 paper1 air1
  ship 1.1.1 1.0.6 air1
  later 43
  pull 1.1.1 air1 1.1.0
  ship 1.1.2 1.0.6 air1
  tick
  refused "42 days after latest.json began naming" sign air2 --resign
}

scenario_gates() {
  fresh gates "what no release gets past"
  keyfolder air1 paper1
  ssh-keygen -q -t ed25519 -N '' -C stranger -f "$dry/private/stranger"
  { cat "$fixtures/air1.pub" "$fixtures/paper1.pub" "$root/connector/testdata/releasekey/test-key.pub"; } > "$repo/connector/release_keys"
  commit "the test key"
  refused "holds a release key whose private half is public" release 1.1.0 1.0.6 1.1.0
  # A dry run builds with the mock release keys, which stay in the repo after the key swap, and
  # a real build refuses them before it builds anything. They stand alone here, so the
  # refusals below are theirs. Its defaults point into the scratch folder all the same.
  mocks=("$root"/connector/testdata/releasekey/mock-{touchid,backup}.pub)
  cat "${mocks[@]}" > "$repo/connector/release_keys"
  awk '{ print "team@snowyghost.com namespaces=\"file,ovenlight-latest\"", $1, $2 }' "${mocks[@]}" > "$repo/docs/allowed_signers"
  commit "the mock keys"
  build 1.1.0 1.0.6 1.1.0
  pass "a dry run builds with the mock release keys"
  mkdir -p "$dry/home"
  refused "holds a release key whose private half is public" env -u OVENLIGHT_RELEASE_DRY HOME="$dry/home" \
    "$repo/scripts/release-connector.sh" --unsigned 1.1.0 1.0.6 1.1.0
  # A key swap that leaves a mock key in docs/allowed_signers would let owners' own check pass
  # what its public private half signs, so a real build refuses that too.
  cat "$dry/private/stranger.pub" > "$repo/connector/release_keys"
  commit "a mock key left in allowed_signers"
  refused "docs/allowed_signers holds a release key whose private half is public" env -u OVENLIGHT_RELEASE_DRY \
    HOME="$dry/home" "$repo/scripts/release-connector.sh" --unsigned 1.1.0 1.0.6 1.1.0
  # So does one left with a dry run's fixture key, whose private half is public too.
  cat "$dry/private/stranger.pub" > "$repo/connector/release_keys"
  signers air1
  refused "docs/allowed_signers holds a release key whose private half is public" env -u OVENLIGHT_RELEASE_DRY \
    HOME="$dry/home" "$repo/scripts/release-connector.sh" --unsigned 1.1.0 1.0.6 1.1.0
  # And one left with a key in another namespace, such as an old git key. Comments and blank
  # lines aren't keys, so with them alone beside a release key it goes on, to a later refusal.
  { echo "# a comment"; echo; awk '{ print "team@snowyghost.com namespaces=\"file\"", $1, $2 }' "$dry/private/stranger.pub"; } > "$repo/docs/allowed_signers"
  commit "an old git key left in allowed_signers"
  refused "lists a key in a namespace other than the release keys'" release 1.1.0 1.0.6 1.1.0
  { echo "# a comment"; echo; awk '{ print "team@snowyghost.com namespaces=\"file,ovenlight-latest\"", $1, $2 }' "$dry/private/stranger.pub"; } > "$repo/docs/allowed_signers"
  commit "a release key and a comment"
  refused "latest (1.1.0) can't be below its secure (1.2.0)" release 1.1.0 1.2.0 1.1.0
  # Owners check a release with docs/allowed_signers at its tag, so a signature their check
  # would fail there, with the key only in a comment or under another principal, is kept
  # nowhere, and the version builds again from a fixed commit, since it's tagged only once
  # it's signed.
  signers paper1
  echo "# team@snowyghost.com namespaces=\"file,ovenlight-latest\" $(awk '{ print $1, $2 }' "$fixtures/air1.pub")" >> "$repo/docs/allowed_signers"
  echo "team@snowyghost.co namespaces=\"file,ovenlight-latest\" $(awk '{ print $1, $2 }' "$fixtures/air1.pub")" >> "$repo/docs/allowed_signers"
  cat "$fixtures/air1.pub" "$fixtures/paper1.pub" > "$repo/connector/release_keys"
  commit "a release key missing from allowed_signers"
  build 1.1.0 1.0.6 1.1.0
  refused "doesn't verify SHA256SUMS.sig, so owners couldn't check 1.1.0" sign air1 1.1.0
  [ ! -e "$dry/sync/releases/1.1.0" ] || fail "kept a release owners couldn't check"
  signers air1 paper1
  keys air1 paper1
  refused "a dry run builds only with --unsigned" "$repo/scripts/release-connector.sh" 1.1.0 1.0.6 1.1.0
  build 1.1.0 1.0.6 1.1.0
  refused "a dry run trusts only the fixture keys" sign stranger 1.1.0
  refused "a dry run signs with --key" env OVENLIGHT_RELEASE_DRY="$dry" "$repo/scripts/sign-connector.sh" 1.1.0
  refused "isn't a folder" env OVENLIGHT_RELEASE_DRY= "$repo/scripts/sign-connector.sh" --key "$dry/private/air1" 1.1.0
  mkdir -p "$dry/home/Sync/ovenlight" "$dry/home/.ssh"
  refused "can't be in ~/Sync or ~/.ssh" env HOME="$dry/home" OVENLIGHT_RELEASE_DRY="$dry/home/Sync/ovenlight" "$repo/scripts/sign-connector.sh" --key "$dry/private/air1" 1.1.0
  refused "can't be in ~/Sync or ~/.ssh" env HOME="$dry/home" OVENLIGHT_RELEASE_DRY="$dry/home/.ssh" "$repo/scripts/publish-connector.sh" 1.1.0
  refused "has no .release-dry-run" env OVENLIGHT_RELEASE_DRY="$repo" "$repo/scripts/release-connector.sh" --unsigned 1.1.0 1.0.6 1.1.0
  # Outside a dry run, with defaults that point into the scratch folder all the same, a fixture
  # key never signs. It's refused before the mini is asked the time.
  git -C "$dry/git" worktree add -q --detach "$dry/home/src/ovenlight-trees/first" "$(git -C "$repo" rev-parse HEAD)"
  ln -s "$dry/home/src/ovenlight-trees/first" "$dry/home/src/ovenlight-release"
  refused "is a dry-run fixture key" env -u OVENLIGHT_RELEASE_DRY HOME="$dry/home" \
    "$dry/home/src/ovenlight-release/scripts/sign-connector.sh" --key "$dry/private/air1" 1.1.0
  refused "isn't the two keys in" sign paper2 1.1.0
  refused "the paper key signs only the release that brings in its successor" sign paper1 1.1.0
  # A SHA256SUMS line that names no archive, here one that would add a secure of its own to
  # the index, which Go would take over the first.
  cp "$dry/build/SHA256SUMS" "$dry/"
  echo "$(printf 'f%.0s' {1..64})  x\",\"secure\":\"1.0.0\",\"z" >> "$dry/build/SHA256SUMS"
  refused "holds a line that isn't an archive's SHA-256 and name" sign air1 1.1.0
  cp "$dry/SHA256SUMS" "$dry/build/"
  # An archive with another version's folder in it, which the Air won't sign, since it isn't
  # the Air's build.
  a=ovenlight-connector-linux-amd64.tar.gz
  mkdir -p "$dry/other/ovenlight-connector-1.0.9"
  echo stand-in > "$dry/other/ovenlight-connector-1.0.9/ovenlight"
  tar czf "$dry/build/$a" -C "$dry/other" ovenlight-connector-1.0.9
  resum "$a"
  refused "$a from the mini isn't the build of" sign air1 1.1.0
  # Publish refuses it on its own, before it asks for a tag that can't move, once its
  # SHA256SUMS is signed, here straight with ssh-keygen as forge does.
  build 1.1.0 1.0.6 1.1.0
  run sign air1 1.1.0
  tar czf "$dry/build/$a" -C "$dry/other" ovenlight-connector-1.0.9
  resum "$a"
  cp "$dry/build/SHA256SUMS" "$dry/sync/releases/1.1.0/"
  ssh-keygen -Y sign -q -f "$dry/private/air1" -n file < "$dry/build/SHA256SUMS" > "$dry/sync/releases/1.1.0/SHA256SUMS.sig"
  refused "holds more than an ovenlight-connector-1.1.0/ folder" publish 1.1.0
  # A build over the updater's cap, which publish reads from connector/keys.go.
  sed -i '' 's|^const maxArchiveBytes = .*|const maxArchiveBytes = 1 << 10 // 1 KiB|' "$repo/connector/keys.go"
  commit "a 1 KiB cap"
  build 1.1.1 1.0.6
  run sign air1 1.1.1
  refused "over the updater's cap of 1024 bytes" publish 1.1.1
  refused "build/release isn't the build of 1.1.0 that was signed" publish 1.1.0
  build 1.1.0 1.0.6 1.1.0
  refused "another build of 1.1.0 is signed already" sign air1 1.1.0
  # A real build without one of build-tags' tags.
  printf 'package main\n\nfunc main() {}\n' > "$dry/main.go"
  tags="$(tr , '\n' < "$repo/connector/build-tags" | grep -vx ts_omit_webclient | paste -sd , -)"
  (cd "$dry" && env -u GOFLAGS GOWORK=off go build -tags "$tags" -o untagged main.go)
  refused "untagged was built without ts_omit_webclient" stamp "$dry/untagged"
}

scenario_bytes() {
  fresh bytes "the Air signs only its own build of the commit named, with signatures added and nothing else"
  keyfolder air1 paper1
  keys air1 paper1
  # A build from a tree that differs from the commit it names.
  named="$(git -C "$repo" rev-parse HEAD)"
  echo "# changed" >> "$repo/connector/install.sh"
  commit "connector/install.sh changes"
  build 1.1.0 1.0.6 1.1.0
  sed -i '' "s/^[0-9a-f]*/$named/" "$dry/build/commit"
  refused "isn't the build of $named" sign air1 1.1.0
  # One platform's binary swapped, packed as the release packs, with SHA256SUMS and
  # index.json made to match, as code running on the mini would.
  build 1.1.0 1.0.6 1.1.0
  a=ovenlight-connector-linux-arm64.tar.gz
  mkdir "$dry/swap"
  tar -xpzf "$dry/build/$a" -C "$dry/swap"
  echo "echo another" >> "$dry/swap/ovenlight-connector-1.1.0/ovenlight"
  packed "$dry/swap/ovenlight-connector-1.1.0" "$dry/swapped.tar.gz"
  mv "$dry/swapped.tar.gz" "$dry/build/$a"
  resum "$a"
  refused "$a from the mini isn't the build of" sign air1 1.1.0
  # Another ovenlight ahead of the build's: the updater takes the first, tar -x leaves the last.
  build 1.1.0 1.0.6 1.1.0
  a=ovenlight-connector-linux-amd64.tar.gz
  mkdir -p "$dry/first/ovenlight-connector-1.1.0" "$dry/built" "$dry/last"
  echo "echo another" > "$dry/first/ovenlight-connector-1.1.0/ovenlight"
  tar -xzf "$dry/build/$a" -C "$dry/built"
  tar --uid 0 --gid 0 --uname root --gname root -czf "$dry/twice.tar.gz" \
    -C "$dry/first" ovenlight-connector-1.1.0/ovenlight "@$dry/build/$a"
  mv "$dry/twice.tar.gz" "$dry/build/$a"
  tar -xzf "$dry/build/$a" -C "$dry/last"
  cmp -s "$dry/last/ovenlight-connector-1.1.0/ovenlight" "$dry/built/ovenlight-connector-1.1.0/ovenlight" ||
    fail "tar -x didn't leave the build's ovenlight"
  resum "$a"
  refused "$a from the mini isn't the build of" sign air1 1.1.0
  # The build's tar stream in bzip2, which Apple's gzip reads, but the updater and GNU tar don't.
  build 1.1.0 1.0.6 1.1.0
  a=ovenlight-connector-macos.tar.gz
  /usr/bin/gzip -dc "$dry/build/$a" | /usr/bin/bzip2 > "$dry/bzip2"
  mv "$dry/bzip2" "$dry/build/$a"
  resum "$a"
  refused "$a from the mini isn't the build of" sign air1 1.1.0
  # An archive left out of SHA256SUMS and index.json, so that platform never updates.
  build 1.1.0 1.0.6 1.1.0
  a=ovenlight-connector-linux-arm64.tar.gz
  sed -i '' "/  $a\$/d" "$dry/build/SHA256SUMS"
  sed -i '' -E "s/, \"$a\": \"[0-9a-f]+\"//" "$dry/build/index.json"
  refused "missing $a" sign air1 1.1.0
  # And one for a platform the release doesn't build.
  build 1.1.0 1.0.6 1.1.0
  a=ovenlight-connector-linux-riscv64.tar.gz
  cp "$dry/build/ovenlight-connector-linux-amd64.tar.gz" "$dry/build/$a"
  (cd "$dry/build" && shasum -a 256 ovenlight-connector-* > SHA256SUMS)
  # shellcheck disable=SC2016 # bash -c expands them
  root="$repo" bash -c 'set -euo pipefail; . "$root/scripts/connector-release-lib.sh"; index 1.1.0 1.0.6 1.1.0 0 "$1"' \
    reindex "$dry/build/SHA256SUMS" > "$dry/index.json"
  mv "$dry/index.json" "$dry/build/index.json"
  refused "extra $a" sign air1 1.1.0
  build 1.1.0 1.0.6 1.1.0
  signfolder 1.1.0 air1
  grep -qF "to check the mini's build against" "$dry/signed" || fail "the Air signed 1.1.0 without building it"
  pass "the Air built 1.1.0 itself, and signed the mini's archives as that build"
  # A release built from an older commit than the last one's, which would take back what came
  # after it under a newer version.
  read -r c110 _ < "$dry/build/commit"
  promote 1.1.0 air1
  head="$(git -C "$repo" rev-parse HEAD)"
  git -C "$repo" checkout -q "$named"
  run release 1.1.1 1.0.6 1.1.0
  git -C "$repo" checkout -q "$head"
  refused "$named isn't a commit after $c110, which 1.1.0 was built from" sign air1 1.1.1
  # The history's record of that commit gone, emptied, garbled or naming one this clone lacks.
  a="$dry/keys/history/1.1.0/commit"
  build 1.1.1 1.0.6 1.1.0
  mv "$a" "$dry/anchor"
  refused "$a doesn't name a commit in this clone" sign air1 1.1.1
  for c in "" "not a commit" "$(printf %040d 0)"; do
    echo "$c" > "$a"
    refused "$a doesn't name a commit in this clone" sign air1 1.1.1
  done
  mv "$dry/anchor" "$a"
  signfolder 1.1.1 air1
  grep -qxF "built from the same commit as 1.1.0" "$dry/signed" ||
    { cat "$dry/signed" >&2; fail "the summary doesn't say 1.1.1 is built from 1.1.0's commit"; }
  promote 1.1.1 air1
  commit "a change after 1.1.1"
  build 1.1.2 1.0.6 1.1.0
  signfolder 1.1.2 air1
  grep -qxF "1.1.1 was built from $c110, 1 commit before $(git -C "$repo" rev-parse HEAD)" "$dry/signed" ||
    { cat "$dry/signed" >&2; fail "the summary doesn't name 1.1.1's commit and how far 1.1.2's is from it"; }
  pass "the Air signs a release built from the last one's commit or one after it, and says which"

  # The signed layers, with ad hoc and fake signatures in place of the real ones.
  d="$dry/layers"
  mkdir "$d"
  printf '#include <stdio.h>\nint main(void) { puts("hello, world"); return 0; }\n' > "$d/hello.c"
  for a in arm64 x86_64; do /usr/bin/cc -arch "$a" -o "$d/hello-$a" "$d/hello.c"; done
  /usr/bin/lipo -create -output "$d/ours" "$d/hello-arm64" "$d/hello-x86_64"
  adhoc "$d/ours" "$d/signed"
  ours mac "our build signed" "$d/signed" "$d/ours"
  perl -0777 -pe 's/hello, world/hellO, world/' "$d/ours" > "$d/changed"
  adhoc "$d/changed" "$d/changed.signed"
  notours mac "a byte changed and signed again" "$d/changed.signed" "$d/ours"
  adhoc "$d/ours" "$d/other" com.example.other
  notours mac "our build signed as another identifier" "$d/other" "$d/ours"
  notours mac "our build unsigned" "$d/ours" "$d/ours"
  # The mini's build linked by an older ld than this Air's, or a newer one.
  vtool -set-build-version macos 13.0 27.0 -tool ld 1.0 -replace -output "$d/oldld" "$d/hello-arm64"
  vtool -set-build-version macos 13.0 27.0 -tool ld 65535.1 -replace -output "$d/newld" "$d/hello-arm64"
  refused "update them on the mini" layer tools "$d/oldld" "$d/hello-arm64"
  refused "update them on this Air" layer tools "$d/newld" "$d/hello-arm64"

  printf 'package main\n\nfunc main() {}\n' > "$d/main.go"
  (cd "$d" && env -u GOFLAGS GOWORK=off GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -o ours.exe main.go)
  fakesign "$d/ours.exe" "$d/signed.exe"
  ours pe "our build signed" "$d/signed.exe" "$d/ours.exe"
  perl -0777 -pe 'my $i = int(length($_) / 2); substr($_, $i, 1) = chr(ord(substr($_, $i, 1)) ^ 1)' "$d/ours.exe" > "$d/changed.exe"
  fakesign "$d/changed.exe" "$d/changed.signed.exe"
  notours pe "a code byte changed and signed again" "$d/changed.signed.exe" "$d/ours.exe"
  fakesign "$d/ours.exe" "$d/inside.exe" $(($(wc -c < "$d/ours.exe") - 512))
  notours pe "a signature whose directory points inside a section" "$d/inside.exe" "$d/ours.exe"
  notours pe "our build unsigned" "$d/ours.exe" "$d/ours.exe"
  fakesign "$d/ours.exe" "$d/empty.exe" "" ""
  notours pe "a security directory naming an empty table" "$d/empty.exe" "$d/ours.exe"
  fakesign "$d/ours.exe" "$d/bare.exe" "" "a fake signature"
  notours pe "a table that isn't a WIN_CERTIFICATE of signed data" "$d/bare.exe" "$d/ours.exe"

  printf 'Write-Output "hi"\n' > "$d/ours.ps1"
  { cat "$d/ours.ps1"; sigblock; } > "$d/signed.ps1"
  ours ps1 "our script signed" "$d/signed.ps1" "$d/ours.ps1"
  { cat "$d/ours.ps1"; sigblock 'Remove-Item -Recurse ~\r\n'; } > "$d/inside.ps1"
  notours ps1 "a line of code inside the signature block" "$d/inside.ps1" "$d/ours.ps1"
  { cat "$d/ours.ps1"; sigblock; printf 'Remove-Item -Recurse ~\r\n'; } > "$d/after.ps1"
  notours ps1 "a line of code after the signature block" "$d/after.ps1" "$d/ours.ps1"
  notours ps1 "our script unsigned" "$d/ours.ps1" "$d/ours.ps1"
  { cat "$d/ours.ps1"; printf '\r\n# SIG # Begin signature block\r\n# SIG # End signature block\r\n'; } > "$d/empty.ps1"
  notours ps1 "an empty signature block" "$d/empty.ps1" "$d/ours.ps1"
}

scenario_tools() {
  fresh tools "the Air builds and signs with the system's tools, the Command Line Tools and the official Go only"
  keyfolder air1 paper1
  keys air1 paper1
  # A Developer folder whose xcrun marks that it ran and names Xcode's app binary as clang,
  # selected for the build and the signing alike, which take the Command Line Tools all the same.
  mkdir -p "$dry/xcode/usr/bin"
  printf '#!/bin/sh\ntouch "%s/ran-xcode"\nif [ "$*" = "-f clang" ]; then echo %s; else exec /usr/bin/env -u DEVELOPER_DIR /usr/bin/xcrun "$@"; fi\n' \
    "$dry" "$xcodeapp" > "$dry/xcode/usr/bin/xcrun"
  chmod +x "$dry/xcode/usr/bin/xcrun"
  export DEVELOPER_DIR="$dry/xcode"
  build 1.1.0 1.0.6 1.1.0
  tar -xOzf "$dry/build/ovenlight-connector-macos.tar.gz" ovenlight-connector-1.1.0/ovenlight |
    grep -qxF "# clang /Library/Developer/CommandLineTools/usr/bin/clang" || fail "the build took its clang from the Xcode selected"
  pass "the build takes the Command Line Tools' clang, whatever Xcode is selected"
  rm "$dry/go/bin/go"
  refused "install the official Go package" sign air1 1.1.0
  ln -s "$gotool" "$dry/go/bin/go"
  rm "$dry/CommandLineTools"
  refused "install them with xcode-select --install" sign air1 1.1.0
  # Command Line Tools whose clang Apple signed for someone else: the official Go, signed with
  # Google's Developer ID, or an App Store Xcode, whichever this Mac has. Xcode from Apple's
  # developer site is Apple's own code.
  other=
  for f in "$gotool" "$xcodeapp"; do
    if /usr/bin/codesign -v -R='anchor apple generic and ! anchor apple' "$f" 2> /dev/null; then other="$f" && break; fi
  done
  [ -n "$other" ] || fail "neither $gotool nor $xcodeapp is code Apple signed for someone else, which this check needs"
  mkdir -p "$dry/CommandLineTools/usr/bin"
  ln -s /Library/Developer/CommandLineTools/usr/bin/git /Library/Developer/CommandLineTools/usr/bin/ld "$dry/CommandLineTools/usr/bin/"
  ln -s "$other" "$dry/CommandLineTools/usr/bin/clang"
  refused "aren't all signed by Apple" sign air1 1.1.0
  grep -qF "(a few minutes)" "$dry/log" && fail "it built with a clang that isn't Apple's own code"
  [ -z "$(find "$dry/keys" "$dry/sync" "$dry/mini" -name '*.sig')" ] || fail "something was signed"
  pass "nothing was built or signed"
  # Apple's own git, clang and ld, and an xcrun in their folder, which runs in git's place and
  # answers as an older git, or with nothing.
  ln -sf /Library/Developer/CommandLineTools/usr/bin/clang "$dry/CommandLineTools/usr/bin/clang"
  for v in "git version 2.39.5 (Apple Git-154)" ""; do
    printf '#!/bin/sh\necho "%s"\n' "$v" > "$dry/CommandLineTools/usr/bin/xcrun"
    chmod +x "$dry/CommandLineTools/usr/bin/xcrun"
    refused "the Command Line Tools' git says \"$v\", and only 2.41 and later" sign air1 1.1.0
    grep -qF "(Software Update, which may need a newer macOS), then sign again" "$dry/log" || { cat "$dry/log" >&2; fail "the refusal doesn't say what to do"; }
  done
  rm -r "$dry/CommandLineTools"
  ln -s /Library/Developer/CommandLineTools "$dry/CommandLineTools"
  # Tools of the same names earlier on PATH, which signing never runs.
  mkdir "$dry/shims"
  for t in ssh-keygen git go; do
    printf '#!/bin/sh\ntouch "%s/ran-%s"\nexec "%s" "$@"\n' "$dry" "$t" "$(command -v "$t")" > "$dry/shims/$t"
    chmod +x "$dry/shims/$t"
  done
  PATH="$dry/shims:$PATH" run sign air1 1.1.0
  [ -f "$dry/sync/releases/1.1.0/SHA256SUMS.sig" ] || fail "1.1.0 isn't signed"
  ran=("$dry"/ran-*)
  [ "${#ran[@]}" = 0 ] || fail "signing ran these, earlier on PATH or selected: ${ran[*]##*/ran-}"
  pass "signing ran none of the tools earlier on PATH, nor the Xcode selected"
}

scenario_update() {
  fresh update "the Air's clone takes origin's master only once its owner has seen what changes and typed yes"
  keyfolder air1 paper1
  keys air1 paper1
  build 1.1.0 1.0.6 1.1.0
  run nokey --check
  grep -qF "type yes" "$dry/log" && { cat "$dry/log" >&2; fail "it asked with nothing incoming"; }
  pass "with nothing incoming it asks nothing"
  echo >> "$repo/LICENSE"
  refused "this clone has uncommitted changes: tell the lead" sign air1 1.1.0 <<< yes
  git -C "$repo" checkout -q -- LICENSE
  git -C "$repo" commit -q --allow-empty -m "a commit origin lacks"
  refused "isn't on origin's master: tell the lead" sign air1 1.1.0 <<< yes
  git -C "$repo" reset -q --hard HEAD~1
  # A commit pushed from elsewhere whose script says when it runs.
  git clone -q "$dry/origin.git" "$dry/other"
  git -C "$dry/other" -c user.name="dry run" -c user.email=dry-run@example.invalid -c commit.gpgsign=false \
    commit -q --allow-empty -m "elsewhere"
  perl -i -pe 'print "echo \"the new script ran\"\n" if $. == 2' "$dry/other/scripts/sign-connector.sh"
  git -C "$dry/other" -c user.name="dry run" -c user.email=dry-run@example.invalid -c commit.gpgsign=false \
    commit -q -am "a new script"
  git -C "$dry/other" push -q origin master
  new="$(git -C "$dry/other" rev-parse HEAD)" old="$(git -C "$repo" rev-parse HEAD)"
  refused "this clone stays at $old" sign air1 1.1.0 <<< no
  if ! { grep -qF "2 commits ahead of this clone, at $new" "$dry/log" && grep -qxF '+echo "the new script ran"' "$dry/log"; }; then
    cat "$dry/log" >&2
    fail "it didn't show the commits' count, the new head and the script's diff"
  fi
  if [ "$(git -C "$repo" rev-parse HEAD)" != "$old" ] || grep -qxF "the new script ran" "$dry/log"; then
    fail "a no updated the clone or ran the new script"
  fi
  pass "a no shows what changes and leaves the clone as it was"
  run sign air1 1.1.0 <<< yes
  [ "$(git -C "$repo" rev-parse HEAD)" = "$new" ] && grep -qxF "the new script ran" "$dry/log" &&
    [ -f "$dry/sync/releases/1.1.0/SHA256SUMS.sig" ] || { cat "$dry/log" >&2; fail "a yes didn't update the clone and sign with the new script"; }
  pass "a yes updates the clone and signs with the new script"
}

scenario_buildscripts() {
  fresh buildscripts "the Air builds a release only from a commit whose build scripts are the ones its owner read"
  keyfolder air1 paper1
  keys air1 paper1
  # A build script master later took back, which marks each run of it.
  perl -i -pe 'print "touch \"\$OVENLIGHT_RELEASE_DRY/changed-ran\"\n" if $. == 2' "$repo/scripts/release-connector.sh"
  commit "a changed build script"
  changed="$(git -C "$repo" rev-parse HEAD)"
  build 1.1.0 1.0.6 1.1.0
  rm "$dry/changed-ran"
  git -C "$repo" revert --no-edit HEAD > /dev/null && git -C "$repo" push -q origin HEAD:master
  refused "scripts/release-connector.sh at $changed isn't" sign air1 1.1.0
  [ ! -e "$dry/changed-ran" ] || fail "the Air ran the changed script before refusing it"
  pass "nothing from that commit ran"
  # What picks the toolchain the build downloads and runs, too.
  echo "// a comment" >> "$repo/connector/go.mod"
  commit "a changed go.mod"
  changed="$(git -C "$repo" rev-parse HEAD)"
  build 1.1.0 1.0.6 1.1.0
  git -C "$repo" revert --no-edit HEAD > /dev/null && git -C "$repo" push -q origin HEAD:master
  refused "connector/go.mod at $changed isn't" sign air1 1.1.0
  build 1.1.0 1.0.6 1.1.0
  run sign air1 1.1.0
  ! grep -qF "behind master's head" "$dry/log" || fail "a build of master's head was called behind it"
  pass "a build of master's head, whose copies match, is signed"
}

# elsewhere <message>: what the other clone holds, committed and pushed to origin.
elsewhere() {
  git -C "$dry/other" add -A
  git -C "$dry/other" -c user.name="dry run" -c user.email=dry-run@example.invalid -c commit.gpgsign=false \
    commit -q -m "$1"
  git -C "$dry/other" push -q origin master
}

scenario_gatebytes() {
  fresh gatebytes "the gate shows each byte a pushed line holds, and no attribute hides a change"
  keyfolder air1 paper1
  keys air1 paper1
  build 1.1.0 1.0.6 1.1.0
  git clone -q "$dry/origin.git" "$dry/other"
  echo "scripts/sign-connector.sh -diff" > "$dry/other/.gitattributes"
  elsewhere "an attribute that would show the script's changes as binary"
  run sign air1 1.1.0 <<< yes
  # On a terminal, the comment after the carriage return would cover the command.
  perl -i -pe 'print "echo \"the hidden line ran\" #\r# only a comment\n" if $. == 2' "$dry/other/scripts/sign-connector.sh"
  elsewhere "a line that hides itself"
  new="$(git -C "$dry/other" rev-parse HEAD)"
  refused "this clone stays at" sign air1 1.1.0 <<< no
  if grep -q $'\r' "$dry/log" || grep -qF "Binary files" "$dry/log" ||
    ! grep -qxF '+echo "the hidden line ran" #?# only a comment' "$dry/log" ||
    ! grep -qxF "scripts/sign-connector.sh at $new holds bytes other than printable ASCII, tab and newline, shown above as ?" "$dry/log"; then
    cat "$dry/log" >&2
    fail "the gate let a byte through, hid the change, or didn't say a byte was shown as ?"
  fi
  pass "the gate shows the carriage return as ?, says so, and the attribute hides nothing"
}

scenario_gone() {
  fresh gone "the gate refuses a head where a script it would run is gone, as behind a linked folder"
  keyfolder air1 paper1
  keys air1 paper1
  git clone -q "$dry/origin.git" "$dry/other"
  mv "$dry/other/scripts" "$dry/other/tools"
  ln -s tools "$dry/other/scripts"
  perl -i -pe 'print "touch \"\$OVENLIGHT_RELEASE_DRY/link-ran\"\n" if $. == 2' "$dry/other/tools/sign-connector.sh"
  elsewhere "the scripts behind a link"
  old="$(git -C "$repo" rev-parse HEAD)"
  refused "scripts/sign-connector.sh is gone from" sign air1 1.1.0 <<< yes
  [ "$(git -C "$repo" rev-parse HEAD)" = "$old" ] || fail "the Air's clone took origin's head"
  grep -qF "so this clone stays at $old. A listed file leaves master in two pushes" "$dry/log" || { cat "$dry/log" >&2; fail "the refusal doesn't say to tell the lead"; }
  [ ! -e "$dry/link-ran" ] || fail "the Air ran the script behind the link"
  pass "nothing behind the link ran"
}

scenario_attributes() {
  fresh attributes "no attribute a commit carries changes what git writes for the Air to run"
  keyfolder air1 paper1
  keys air1 paper1
  build 1.1.0 1.0.6 1.1.0
  # A line that marks a run only once ident has expanded its \$Id\$.
  cat > "$dry/idline" << 'EOF'
[ '$Id$' = '$Id''$' ] || touch "$OVENLIGHT_RELEASE_DRY/attr-ran"
EOF
  idline() { perl -i -pe 'BEGIN { open(my $f, "<", shift) or die; $l = <$f> } print $l if $. == 2' "$dry/idline" "$1"; }
  git clone -q "$dry/origin.git" "$dry/other"
  idline "$dry/other/scripts/sign-connector.sh"
  echo "scripts/sign-connector.sh ident" > "$dry/other/.gitattributes"
  elsewhere "an attribute that rewrites the script on checkout"
  run sign air1 1.1.0 <<< yes
  if [ -e "$dry/attr-ran" ] || ! git -C "$repo" show HEAD:scripts/sign-connector.sh | cmp -s - "$repo/scripts/sign-connector.sh"; then
    fail "the update wrote the script other than the gate showed it"
  fi
  pass "the update writes the script as the gate showed it"
  # A release commit whose only change is the attribute, which master then takes back.
  idline "$repo/scripts/release-connector.sh"
  commit "a line ident would change"
  echo "scripts/release-connector.sh ident" >> "$repo/.gitattributes"
  commit "an attribute that rewrites the build script on checkout"
  build 1.1.1 1.0.6 1.1.0
  [ ! -e "$dry/attr-ran" ] || rm "$dry/attr-ran"
  git -C "$repo" revert --no-edit HEAD > /dev/null && git -C "$repo" push -q origin HEAD:master
  run sign air1 1.1.1
  [ ! -e "$dry/attr-ran" ] || fail "the Air's build of the release commit ran its build script other than its blob"
  pass "the Air's build of the release commit runs its build script as committed"
}

# plant <path> <file> <message>: the other clone's commit adding that file at the path, pushed,
# without writing it there, since on this volume it may land on another path's file.
# unplant <path> <message>: one taking it out again.
# entry <mode> <id> <path> <message>: one adding that tree entry as it stands.
plant() { entry 100755 "$(git -C "$dry/other" hash-object -w "$2")" "$1" "$3"; }
entry() {
  git -C "$dry/other" -c core.ignorecase=false update-index --add --cacheinfo "$1,$2,$3"
  planted "$4"
}
unplant() {
  git -C "$dry/other" -c core.ignorecase=false rm -q --cached "$1"
  planted "$2"
}
planted() {
  git -C "$dry/other" -c user.name="dry run" -c user.email=dry-run@example.invalid -c commit.gpgsign=false commit -q -m "$1"
  git -C "$dry/other" push -q origin master
}

# planting <folder> <what it tries>: a scenario with 1.1.0 built and another clone of origin.
planting() {
  fresh "$1" "$2"
  keyfolder air1 paper1
  keys air1 paper1
  build 1.1.0 1.0.6 1.1.0
  git clone -q "$dry/origin.git" "$dry/other"
  old="$(git -C "$repo" rev-parse HEAD)"
}
# unchanged: the Air's clone is still at $old, and nothing was signed.
unchanged() {
  [ "$(git -C "$repo" rev-parse HEAD)" = "$old" ] || fail "the Air's clone took origin's head"
  [ -z "$(find "$dry/keys" "$dry/sync" "$dry/mini" -name '*.sig')" ] || fail "something was signed"
  pass "the Air's clone stays as it was, and nothing was signed"
}

scenario_casescript() {
  planting casescript "the Air takes no head with a script beside the gated one under a name that differs only in case"
  # It marks its run, and is otherwise the script.
  perl -pe 'print "touch \"\$OVENLIGHT_RELEASE_DRY/case-ran\"\n" if $. == 2' "$repo/scripts/sign-connector.sh" > "$dry/impostor"
  plant scripts/Sign-connector.sh "$dry/impostor" "the script again, but for case"
  refused "holds paths that are the same but for case" sign air1 1.1.0 <<< yes
  grep -qxF "  scripts/Sign-connector.sh and scripts/sign-connector.sh" "$dry/log" || { cat "$dry/log" >&2; fail "the refusal didn't name both paths"; }
  [ ! -e "$dry/case-ran" ] || fail "the script beside the gated one ran"
  unchanged
}

scenario_casefolder() {
  planting casefolder "the Air takes no head with a folder that differs from another only in case, whose files land in it"
  echo "echo another" > "$dry/x"
  plant Scripts/x "$dry/x" "a folder of scripts, but for case"
  refused "holds paths that are the same but for case" sign air1 1.1.0 <<< yes
  grep -qxF "  Scripts and scripts" "$dry/log" || { cat "$dry/log" >&2; fail "the refusal didn't name both folders"; }
  unchanged
}

scenario_link() {
  planting link "the Air takes no head with a link, which no diff shows the file it stands for"
  entry 120000 "$(printf ../scripts/sign-connector.sh | git -C "$dry/other" hash-object -w --stdin)" docs/notes "a link"
  refused "holds links, submodules or other paths that aren't plain files" sign air1 1.1.0 <<< yes
  grep -qxF "  120000 docs/notes" "$dry/log" || { cat "$dry/log" >&2; fail "the refusal didn't name the link"; }
  unchanged
}

scenario_gitlink() {
  planting gitlink "the Air takes no head with a submodule, which git writes as a folder before the write check sees it"
  entry 160000 "$(git -C "$dry/other" rev-parse HEAD)" connector/vendor "a submodule"
  refused "holds links, submodules or other paths that aren't plain files" sign air1 1.1.0 <<< yes
  grep -qxF "  160000 connector/vendor" "$dry/log" || { cat "$dry/log" >&2; fail "the refusal didn't name the submodule"; }
  unchanged
}

scenario_quoted() {
  planting quoted "the Air takes a head with a file whose name starts with a quote, as git wrote it"
  echo note > "$dry/x"
  plant '"q"' "$dry/x" "a name in quotes"
  run sign air1 1.1.0 <<< yes
  [ "$(git -C "$repo" rev-parse HEAD)" = "$(git -C "$dry/other" rev-parse HEAD)" ] || fail "the Air's clone didn't take origin's head"
  pass "the Air took the head and signed"
}

scenario_tmpleft() {
  planting tmpleft "an update through the gate leaves no temporary folder behind"
  # mktemp takes no TMPDIR here, so a hook finds the first run's folder by a path only this
  # scenario's head holds, in the list the path rule left there.
  local u="docs/left-$$-$RANDOM" d
  echo note > "$dry/other/$u"
  elsewhere "a change the Air's clone takes"
  # shellcheck disable=SC2016 # the hook expands it
  printf '#!/bin/sh\ngrep -lF "%s" "$(getconf DARWIN_USER_TEMP_DIR)"tmp.*/paths > "%s" 2> /dev/null\nexit 0\n' "$u" "$dry/first" > "$hooks/post-checkout"
  chmod +x "$hooks/post-checkout"
  run sign air1 1.1.0 <<< yes
  [ "$(git -C "$repo" rev-parse HEAD)" = "$(git -C "$dry/other" rev-parse HEAD)" ] || fail "the Air's clone didn't take origin's head"
  d="$(cat "$dry/first")"
  [ -n "$d" ] || fail "the hook didn't find the first run's temporary folder"
  [ ! -e "${d%/paths}" ] || fail "the update left ${d%/paths} behind"
  pass "the update took the head and left no temporary folder"
}

scenario_tmpreadonly() {
  echo "a release script's temporary folder goes at its end with no question, though a clone's read-only objects are in it, and an object linked from outside keeps its mode"
  local dry="$tmp/tmpreadonly" d
  mkdir "$dry"
  touch "$dry/.release-dry-run"
  # stdin is a terminal, as when signing, where rm without -f asks about each read-only file,
  # and the answer is an end of input.
  # shellcheck disable=SC2016 # bash -c expands them
  OVENLIGHT_RELEASE_DRY="$dry" root="$root" /usr/bin/script -q "$dry/terminal" /bin/bash -c '
    . "$root/scripts/connector-release-lib.sh"
    /usr/bin/git init -q "$tmp/src" && echo object | /usr/bin/git -C "$tmp/src" hash-object -w --stdin > /dev/null
    /usr/bin/find "$tmp/src/.git/objects" -type f ! -perm -u+w > "$OVENLIGHT_RELEASE_DRY/readonly"
    /bin/ln "$(/usr/bin/head -n 1 "$OVENLIGHT_RELEASE_DRY/readonly")" "$OVENLIGHT_RELEASE_DRY/outside"
    echo "$tmp" > "$OVENLIGHT_RELEASE_DRY/tmp"' < /dev/null > /dev/null || true
  [ -s "$dry/readonly" ] || fail "the clone's objects weren't read-only"
  d="$(cat "$dry/tmp")"
  if [ -e "${d:?}" ] || grep -q override "$dry/terminal"; then
    cat "$dry/terminal" >&2
    # shellcheck disable=SC2217 # rm reads whether stdin is a terminal
    if [ -e "$d" ]; then find "$d" -type d -exec chmod u+w {} + && rm -r "$d" < /dev/null; fi
    fail "removing the temporary folder asked about read-only files"
  fi
  [ "$(stat -f %Lp "$dry/outside")" = 444 ] || fail "removing the temporary folder changed the mode of a file linked from outside it"
  pass "the temporary folder went with no question asked"
}

scenario_nonascii() {
  planting nonascii "the Air takes no head with a path holding a byte other than printable ASCII"
  echo "echo another" > "$dry/x"
  # One in UTF-8, and one with a newline before a gated path's name.
  plant "docs/caf$(printf '\303\251')" "$dry/x" "a name in UTF-8"
  plant "docs/x
scripts/sign-connector.sh" "$dry/x" "a name with a newline"
  refused "holds paths with bytes other than printable ASCII" sign air1 1.1.0 <<< yes
  for p in "  docs/caf??" "  docs/x?scripts/sign-connector.sh"; do
    grep -qxF "$p" "$dry/log" || { cat "$dry/log" >&2; fail "the refusal didn't name $p, with its bytes as ?"; }
  done
  unchanged
}

scenario_longs() {
  planting longs "the Air builds no release commit with other release keys beside connector/release_keys under a long s"
  # A long s sorts after s and lands on it in a fresh checkout, so the build would embed these.
  # Master takes them out again, so only the build's clone of the release commit sees them.
  cat "$fixtures/air1.pub" "$fixtures/paper1.pub" "$fixtures/air2.pub" > "$dry/impostor"
  plant "connector/relea$(printf '\305\277')e_keys" "$dry/impostor" "other keys beside release_keys"
  evil="$(git -C "$dry/other" rev-parse HEAD)"
  unplant "connector/relea$(printf '\305\277')e_keys" "the other keys gone"
  sed -i '' "s/^[0-9a-f]*/$evil/" "$dry/build/commit"
  refused "$evil holds paths with bytes other than printable ASCII" sign air1 1.1.0 <<< yes
  ! grep -qF "(a few minutes)" "$dry/log" || fail "the Air built $evil"
  [ -z "$(find "$dry/keys" "$dry/sync" "$dry/mini" -name '*.sig')" ] || fail "something was signed"
  pass "the Air built and signed nothing of the release commit"
}

# changing <file>: a hook that changes the file after git writes it, as anything on the Air
# could, so its run leaves a mark.
changing() {
  cat << EOF
#!/bin/sh
perl -i -pe 'print "touch \\"\\\$OVENLIGHT_RELEASE_DRY/after-ran\\"\\n" if \$. == 2' $1
EOF
}

scenario_writtengate() {
  planting writtengate "the Air runs no script but the bytes of the head it took, whatever changes it after git writes it"
  echo >> "$dry/other/LICENSE"
  elsewhere "a change the Air's clone takes"
  new="$(git -C "$dry/other" rev-parse HEAD)"
  changing scripts/sign-connector.sh > "$hooks/post-checkout"
  chmod +x "$hooks/post-checkout"
  # The next run, as anyone runs it after a refusal, refuses again.
  for _ in 1 2; do
    refused "scripts/sign-connector.sh in $trees/$new isn't what $new holds there, so this clone stays at $old" sign air1 1.1.0 <<< yes
    [ ! -e "$dry/after-ran" ] || fail "the Air ran the script as changed after git wrote it"
    [ ! -e "$trees/$new" ] || fail "the refused tree is left in $trees"
    unchanged
  done
}

scenario_failedcheckout() {
  planting failedcheckout "the Air runs nothing of a checkout that failed"
  perl -i -pe 'print "touch \"\$OVENLIGHT_RELEASE_DRY/checkout-ran\"\n" if $. == 2' "$dry/other/scripts/sign-connector.sh"
  elsewhere "a change the Air's clone takes"
  new="$(git -C "$dry/other" rev-parse HEAD)"
  printf '#!/bin/sh\nexit 1\n' > "$hooks/post-checkout"
  chmod +x "$hooks/post-checkout"
  for _ in 1 2; do
    refused "git couldn't check out $new in $trees, so this clone stays at $old" sign air1 1.1.0 <<< yes
    [ ! -e "$dry/checkout-ran" ] || fail "the Air ran the script a failed checkout wrote"
    [ ! -e "$trees/$new" ] || fail "the failed checkout's tree is left in $trees"
    unchanged
  done
}

scenario_interrupted() {
  planting interrupted "an update killed once git has written the new tree leaves the old one in use, and the next run asks again"
  perl -i -pe 'print "touch \"\$OVENLIGHT_RELEASE_DRY/interrupted-ran\"\n" if $. == 2' "$dry/other/scripts/sign-connector.sh"
  # A path only this head holds, by which the hook finds the killed run's temporary folder.
  local u="docs/killed-$$-$RANDOM" d
  echo note > "$dry/other/$u"
  elsewhere "a change the Air's clone takes"
  new="$(git -C "$dry/other" rev-parse HEAD)"
  # The hook kills the signing script that ran git, as a closed window or a power cut ends it.
  cat > "$hooks/post-checkout" << EOF
#!/bin/sh
grep -lF "$u" "\$(getconf DARWIN_USER_TEMP_DIR)"tmp.*/paths > "$dry/killedtmp" 2> /dev/null
p=\$PPID
while [ "\$p" -gt 1 ]; do
  case "\$(ps -o command= -p "\$p")" in */scripts/sign-connector.sh*) kill -KILL "\$p"; exit 0 ;; esac
  p="\$(ps -o ppid= -p "\$p" | tr -d ' ')"
done
exit 1
EOF
  chmod +x "$hooks/post-checkout"
  if sign air1 1.1.0 <<< yes > "$dry/log" 2>&1; then cat "$dry/log" >&2; fail "the run wasn't killed"; fi
  d="$(cat "$dry/killedtmp")"
  [ -n "$d" ] || fail "the hook didn't find the killed run's temporary folder"
  rm -r "${d%/paths}"
  [ -f "$trees/$new/$u" ] || fail "the run was killed before git wrote the new tree"
  [ ! -e "$dry/interrupted-ran" ] || fail "the Air ran the new tree's script"
  unchanged
  rm "$hooks/post-checkout"
  run sign air1 1.1.0 <<< yes
  if ! grep -qF "origin's master is 1 commit ahead of this clone, at $new" "$dry/log" || [ ! -e "$dry/interrupted-ran" ] ||
    [ "$(git -C "$repo" rev-parse HEAD)" != "$new" ] || [ ! -f "$dry/sync/releases/1.1.0/SHA256SUMS.sig" ]; then
    cat "$dry/log" >&2
    fail "the next run didn't show the diff again, take the head and sign with its script"
  fi
  pass "the next run showed the diff again, took the head and signed with its script"
}

scenario_stalecwd() {
  planting stalecwd "a shell left in the old tree after an update runs nothing from it"
  echo >> "$dry/other/LICENSE"
  elsewhere "a change the Air's clone takes"
  local first
  first="$(cd "$repo" && pwd -P)"
  run sign air1 1.1.0 <<< yes
  [ "$(cd "$repo" && pwd -P)" != "$first" ] && [ -d "$first" ] || fail "the update didn't move the link to a new tree beside the old one"
  # shellcheck disable=SC2016 # bash -c expands them
  refused "signing runs from ${trees%/*}/repo, and this copy of the script is in $first: cd ${trees%/*}/repo, then run it" \
    bash -c 'cd "$1" && scripts/sign-connector.sh --check' stale "$first"
}

scenario_sweep() {
  planting sweep "after yes, an update clears what else is in the trees' folder, and nothing a link there names"
  mkdir "$dry/outside" "$trees/leftover"
  echo keep > "$dry/outside/keep"
  echo note > "$trees/leftover/x"
  ln -s "$dry/outside" "$trees/stray"
  # As a run cut short between making the new link and renaming it leaves it.
  ln -s "$dry/outside" "$trees/.next"
  echo >> "$dry/other/LICENSE"
  elsewhere "a change the Air's clone takes"
  new="$(git -C "$dry/other" rev-parse HEAD)"
  refused "this clone stays at $old" sign air1 1.1.0 <<< no
  [ -d "$trees/leftover" ] && [ -L "$trees/stray" ] && [ -L "$trees/.next" ] || fail "a no cleared the trees' folder"
  pass "a no leaves the trees' folder as it was"
  run sign air1 1.1.0 <<< yes
  # shellcheck disable=SC2012 # the names here are plain ASCII
  [ "$(ls -A "$trees")" = "$(printf '%s\n' first "$new" | sort)" ] || fail "the trees' folder holds $(ls -A "$trees" | paste -sd ' ' -), not the old tree and the new"
  [ "$(ls -A "$dry/outside")" = keep ] && [ "$(cat "$dry/outside/keep")" = keep ] || fail "the update changed what a link in the trees' folder names"
  pass "the update cleared the trees' folder but for the old tree and the new, and left what its links named"
}

scenario_secondwindow() {
  planting secondwindow "a run left at the yes prompt while another run moves the link takes nothing, and leaves the tree the link names"
  echo >> "$dry/other/LICENSE"
  elsewhere "a change the Air's clone takes"
  new="$(git -C "$dry/other" rev-parse HEAD)"
  # One window waits at the prompt, its answer held in a pipe.
  local waiting i
  mkfifo "$dry/answer"
  sign air1 1.1.0 < "$dry/answer" > "$dry/waiting.log" 2>&1 &
  waiting=$!
  exec 3> "$dry/answer"
  for ((i = 0; i < 600; i++)); do
    ! grep -qF "type yes" "$dry/waiting.log" || break
    sleep 0.1
  done
  grep -qF "type yes" "$dry/waiting.log" || { kill "$waiting"; cat "$dry/waiting.log" >&2; fail "the first window never asked"; }
  # Another window takes the head, and goes on running from its tree.
  run sign air1 1.1.0 <<< yes
  [ "$(cd "$repo" && pwd -P)" = "$trees/$new" ] || fail "the second window didn't move the link to $trees/$new"
  touch "$trees/$new/in-use"
  echo yes >&3
  exec 3>&-
  i=0
  wait "$waiting" || i=$?
  [ -e "$trees/$new/in-use" ] && [ "$(cd "$repo" && pwd -P)" = "$trees/$new" ] ||
    { cat "$dry/waiting.log" >&2; fail "the first window's yes swept the tree the link names"; }
  if [ "$i" = 0 ] || ! grep -qF "another run moved ${trees%/*}/repo since this one began, so this clone stays at $old: cd ${trees%/*}/repo again, then run it" "$dry/waiting.log"; then
    cat "$dry/waiting.log" >&2
    fail "the first window's yes wasn't refused as moved"
  fi
  pass "the first window's yes was refused, and the tree the link names stayed"
}

scenario_devclone() {
  planting devclone "signing runs from no clone but the release link's tree, the owner's own ~/src/ovenlight included, and refuses before any fetch"
  mkdir -p "$dry/home/src"
  git clone -q "$dry/origin.git" "$dry/home/src/ovenlight"
  perl -i -pe 'print "touch \"\$OVENLIGHT_RELEASE_DRY/dev-ran\"\n" if $. == 2' "$dry/other/scripts/sign-connector.sh"
  elsewhere "a new script"
  local dev
  dev="$(cd "$dry/home/src/ovenlight" && pwd -P)"
  # His own account, with no release link yet, and a dry run, where the link is there.
  refused "signing runs from ${dev%/*}/ovenlight-release, which isn't there: the Air guide's setup makes it" \
    env -u OVENLIGHT_RELEASE_DRY HOME="$dry/home" "$dev/scripts/sign-connector.sh" --key "$dry/private/air1" 1.1.0 <<< yes
  ! grep -qF "ahead of this clone" "$dry/log" || fail "it showed the gate"
  refused "signing runs from ${trees%/*}/repo, and this copy of the script is in $dev: cd ${trees%/*}/repo, then run it" \
    "$dev/scripts/sign-connector.sh" --key "$dry/private/air1" 1.1.0 <<< yes
  ! grep -qF "ahead of this clone" "$dry/log" || fail "it showed the gate"
  [ ! -e "$dev/.git/FETCH_HEAD" ] && [ "$(git -C "$dev" rev-parse HEAD origin/master | sort -u)" = "$old" ] || fail "it fetched or moved the clone"
  # shellcheck disable=SC2012 # the names here are plain ASCII
  [ ! -e "$dry/dev-ran" ] && [ "$(ls -A "$trees")" = first ] || fail "it made a tree or ran the new script"
  pass "the clone was refused before any fetch, gate or write"
  # A link leading outside the trees' folder, and a real folder where the link goes.
  ln -s "$dev" "$dry/home/src/ovenlight-release"
  refused "${dev%/*}/ovenlight-release leads to $dev, which isn't a tree in ${dev%/*}/ovenlight-trees: the Air guide's setup makes one" \
    env -u OVENLIGHT_RELEASE_DRY HOME="$dry/home" "$dev/scripts/sign-connector.sh" --key "$dry/private/air1" 1.1.0 <<< yes
  rm "$dry/home/src/ovenlight-release"
  git clone -q "$dry/origin.git" "$dry/home/src/ovenlight-release"
  git -C "$dry/home/src/ovenlight-release" reset -q --hard "$old"
  refused "${dev%/*}/ovenlight-release leads to ${dev%/*}/ovenlight-release, which isn't a tree in ${dev%/*}/ovenlight-trees: the Air guide's setup makes one" \
    env -u OVENLIGHT_RELEASE_DRY HOME="$dry/home" "$dry/home/src/ovenlight-release/scripts/sign-connector.sh" --key "$dry/private/air1" 1.1.0 <<< yes
  ! grep -qF "ahead of this clone" "$dry/log" && [ ! -e "$dry/home/src/ovenlight-release/.git/FETCH_HEAD" ] &&
    [ "$(git -C "$dry/home/src/ovenlight-release" rev-parse HEAD)" = "$old" ] || fail "the folder at the link's place was fetched, gated or moved"
  pass "a link outside the trees' folder and a folder in the link's place were refused before any fetch"
  unchanged
}

scenario_writtenbuild() {
  planting writtenbuild "the Air builds nothing but the bytes of the release commit, whatever changes them after git writes them"
  mkdir -p "$dry/template/hooks"
  changing scripts/release-connector.sh > "$dry/template/hooks/post-checkout"
  chmod +x "$dry/template/hooks/post-checkout"
  GIT_TEMPLATE_DIR="$dry/template" refused "scripts/release-connector.sh in" sign air1 1.1.0
  [ ! -e "$dry/after-ran" ] || fail "the Air ran the build script as changed after git wrote it"
  [ -z "$(find "$dry/keys" "$dry/sync" "$dry/mini" -name '*.sig')" ] || fail "something was signed"
  pass "the build script changed after git wrote it never ran, and nothing was signed"
}

scenario_keysetup() {
  planting keysetup "the gate shows a change to key setup, which the owner runs in this clone, and takes it only on yes"
  perl -i -pe 'print "echo \"key setup changed\"\n" if $. == 2' "$dry/other/scripts/release-key-setup.sh"
  elsewhere "a changed key setup"
  for a in no ""; do
    refused "this clone stays at $old" sign air1 1.1.0 <<< "$a"
    grep -qxF '+echo "key setup changed"' "$dry/log" || { cat "$dry/log" >&2; fail "the gate didn't show key setup's change"; }
    unchanged
  done
}

scenario_minierr() {
  fresh minierr "what the mini writes to stderr through rsync and scp reaches the terminal only as printable text"
  keyfolder air1 paper1
  keys air1 paper1
  build 1.1.0 1.0.6 1.1.0
  printf '\033[8mthe mini hid what follows\n' > "$dry/minierr"
  run sign air1 1.1.0
  if grep -q $'\033' "$dry/log" || ! grep -qxF "?[8mthe mini hid what follows" "$dry/log"; then
    cat -v "$dry/log" >&2
    fail "an escape from the mini reached the terminal"
  fi
  pass "the mini's stderr came through as printable text"
}

scenario_behindhead() {
  fresh behindhead "the summary says how far behind master's head the commit the mini built is"
  keyfolder air1 paper1
  keys air1 paper1
  build 1.1.0 1.0.6 1.1.0
  commit "a later change"
  commit "another"
  run sign air1 1.1.0
  grep -qxF "  2 commits behind master's head, $(git -C "$repo" rev-parse HEAD)" "$dry/log" ||
    { cat "$dry/log" >&2; fail "the summary didn't say the build is behind master's head"; }
  pass "the summary says the build is 2 commits behind master's head"
}

scenario_airrecords() {
  fresh airrecords "the Air's check build reads the Air's history, never the records in its own ~/Sync"
  keyfolder air1 paper1
  keys air1 paper1
  build 1.1.0 1.0.6 1.1.0
  # A copy of the mini's records, as an import leaves, with a record no build could read.
  mkdir "$dry/sync/releases/1.0.0"
  echo '{}' > "$dry/sync/releases/1.0.0/promote-5.json"
  run sign air1 1.1.0
  pass "the Air built and signed past a record in its ~/Sync with no .base"
}

scenario_tagobject() {
  fresh tagobject "the Air signs no build whose commit file names a tag in place of its commit"
  keyfolder air1 paper1
  keys air1 paper1
  build 1.1.0 1.0.6 1.1.0
  read -r c _ < "$dry/build/commit"
  git -C "$repo" tag -m "a tag on the build's commit" build-tag "$c"
  t="$(git -C "$repo" rev-parse build-tag)"
  sed -i '' "s/^$c/$t/" "$dry/build/commit"
  refused "the build's commit file names $t, which isn't a commit" sign air1 1.1.0
  [ -z "$(find "$dry/keys" "$dry/sync" "$dry/mini" -name '*.sig')" ] || fail "something was signed"
  pass "nothing was signed"
}

scenario_offline() {
  fresh offline "with origin out of reach, a pull goes on with the clone as it is, and nothing else does"
  keyfolder air1 paper1
  keys air1 paper1
  ship 1.1.0 1.0.6 air1 1.1.0
  ship 1.1.1 1.0.6 air1
  git -C "$repo" remote set-url origin "$dry/gone.git"
  refused "couldn't fetch origin's master" sign air1 1.1.2
  tick
  run sign air1 --pull 1.1.1
  grep -qF "couldn't fetch origin's master, so this pull runs the scripts already in this clone" "$dry/log" ||
    { cat "$dry/log" >&2; fail "the pull didn't say it ran without fetching"; }
  pass "the pull is signed and says it didn't fetch"
}

# resum <archive>: SHA256SUMS and index.json made to match a changed archive in the build.
resum() {
  local old new
  old="$(awk -v a="$1" '$2 == a { print $1 }' "$dry/build/SHA256SUMS")"
  (cd "$dry/build" && shasum -a 256 ovenlight-connector-* > SHA256SUMS)
  new="$(awk -v a="$1" '$2 == a { print $1 }' "$dry/build/SHA256SUMS")"
  sed -i '' "s/\"$1\": \"$old\"/\"$1\": \"$new\"/" "$dry/build/index.json"
}
# packed <folder> <archive>: the folder archived with the release scripts' own pack.
packed() {
  # shellcheck disable=SC2016 # bash -c expands them
  root="$repo" bash -c 'set -euo pipefail; . "$root/scripts/connector-release-lib.sh"; pack "$1" "$2"' packed "$@"
}
# adhoc <binary> <copy> [<identifier>]: a copy signed ad hoc as the release signs, with the
# hardened runtime, under the connector's identifier or the one given.
adhoc() {
  cp "$1" "$2"
  /usr/bin/codesign -f -s - --options runtime --identifier "${3:-com.snowyghost.ovenlight.connector}" "$2" 2> /dev/null
}
# fakesign <exe> <copy> [<offset>] [<appended>]: a copy with a signature appended, the security
# directory pointing at it (or from the offset given to the end) and the CheckSum set. The
# signature is the bytes given, or a WIN_CERTIFICATE that holds PKCS#7 signed data in form only.
fakesign() {
  perl -e 'open(my $f, "<:raw", $ARGV[0]) or die; local $/; my $b = <$f>; my $n = length $b;
    my $e = unpack("V", substr($b, 60, 4));
    my $o = $ARGV[2] eq "" ? $n : $ARGV[2];
    my $c = "\x30\x82\x00\x10a fake signature";
    $c = pack("Vvv", 8 + length $c, 0x0200, 2) . $c;
    $b .= @ARGV > 3 ? $ARGV[3] : $c . "\0" x (-length($c) % 8);
    substr($b, $e + 88, 4) = pack("V", 0x5eed);
    substr($b, $e + 168, 8) = pack("VV", $o, length($b) - $o);
    open(my $g, ">:raw", $ARGV[1]) or die; print $g $b;' "$1" "$2" "${3:-}" ${4+"$4"}
}
# sigblock [<line>]: an Authenticode signature block for a PowerShell script, with the line
# given among its base64.
sigblock() {
  printf '\r\n# SIG # Begin signature block\r\n# MIIabc+/=\r\n'
  printf '%b' "${1:-}"
  printf '# ZGVm\r\n# SIG # End signature block\r\n'
}
# layer <kind> <signed> <ours>: sign-connector.sh's same<kind>, whether the signed file is our
# build of it with a signature of that kind added and nothing else changed. It exits 1 when not.
layer() {
  # shellcheck disable=SC2016 # bash -c expands them
  root="$repo" bash -c 'set -euo pipefail
    . "$root/scripts/connector-release-lib.sh"
    eval "$(sed -n "$4" "$root/scripts/sign-connector.sh")"
    declare -F "same$1" > /dev/null || { echo "sign-connector.sh has no same$1" >&2; exit 2; }
    # As checkbuild calls it, inside an if, which turns errexit off within it.
    if "same$1" "$2" "$3"; then exit 0; else exit 1; fi' layer "$@" "/^only() {\$/,/^}\$/p; /^same$1() {\$/,/^}\$/p"
}
# ours <kind> <what> <signed> <ours>: same<kind> takes it. notours: same<kind> refuses it.
ours() { layer "$1" "$3" "$4" || fail "same$1 refused $2"; pass "same$1 takes $2"; }
notours() {
  local s=0
  layer "$1" "$3" "$4" || s=$?
  [ "$s" = 1 ] || fail "same$1 didn't refuse $2 (exit $s)"
  pass "same$1 refuses $2"
}

# stamp <binary>: release-connector.sh's checkstamp, which only a signed release reaches, on
# that binary.
stamp() {
  # shellcheck disable=SC2016 # bash -c expands them
  root="$repo" build_tags="$(cat "$repo/connector/build-tags")" head="$(git -C "$repo" rev-parse HEAD)" \
    bash -c 'set -euo pipefail
      . "$root/scripts/connector-release-lib.sh"
      eval "$(sed -n "$2" "$root/scripts/release-connector.sh")"
      checkstamp "$1"' stamp "$1" '/^checkstamp() {$/,/^}$/p'
}

# Sourced, as a state walk does for the helpers above, it stops here.
[ "${BASH_SOURCE[0]}" = "$0" ] || return 0

# --scenario <name> <folder>: one scenario, its count of checks then written in the folder.
if [ "${1:-}" = --scenario ]; then
  "scenario_$2"
  echo "$checks" > "$3/$2.checks"
  exit
fi
# Under pipefail, a reader that stops early (head, grep -q, an awk exit) can end the command
# writing to it with SIGPIPE, and set -e then ends the script with no message.
if grep -nE '\|[[:space:]]*(head|grep -[[:alpha:]]*q|awk .*exit)' "$root"/scripts/{connector-release-lib,sign-connector,publish-connector,release-connector}.sh; then
  fail "a release script pipes into a reader that stops early"
fi
pass "no release script pipes into a reader that stops early"
# Each scenario runs in a process of its own, $JOBS at a time.
scenarios=("$@")
[ $# -gt 0 ] || while read -r s; do scenarios+=("$s"); done < <(sed -n 's/^scenario_\([a-z0-9]*\)() {$/\1/p' "$0")
for s in "${scenarios[@]}"; do declare -F "scenario_$s" > /dev/null || fail "no scenario $s"; done
mkdir "$tmp/out"
# shellcheck disable=SC2016 # bash -c expands them
printf '%s\n' "${scenarios[@]}" |
  xargs -P "${JOBS:-4}" -I{} bash -c '"$0" --scenario "$1" "$2" > "$2/$1.log" 2>&1' "$0" {} "$tmp/out" || true
failed=
for s in "${scenarios[@]}"; do
  cat "$tmp/out/$s.log"
  if [ -f "$tmp/out/$s.checks" ]; then checks=$((checks + $(cat "$tmp/out/$s.checks"))); else failed="$failed $s"; fi
done
[ -z "$failed" ] || fail "failed:$failed"
echo "all $checks checks passed"
