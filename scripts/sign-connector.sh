#!/bin/bash
# Signs a connector release on the Air, with the release key behind Touch ID:
#
#   scripts/sign-connector.sh [--key <file>] <version>
#       the build scripts/release-connector.sh left in build/release on the mini: its
#       SHA256SUMS (namespace file), and its index as a canary index, canary.json (namespace
#       ovenlight-canary), which only ovenlight update now --index takes
#   scripts/sign-connector.sh [--key <file>] --promote <version>
#       its index for latest.json (namespace ovenlight-latest), with the same key
#   scripts/sign-connector.sh [--key <file>] --pull <version>
#       the live release's pull: the index of the newest promoted release before it that
#       wasn't pulled, with the key that signed the live index if that release lists it, or
#       one every release a computer it reaches may run lists: the paper key, or a new Touch
#       ID key once its wait is over
#   scripts/sign-connector.sh [--key <file>] --resign
#       the live index again, with a key the live release lists, as does every pulled
#       release above it
#   scripts/sign-connector.sh --check
#       checks latest.json, as each of the others does first
#   scripts/sign-connector.sh --import <keys>
#       after a lost Air, rebuilds its history from what those keys signed in the mini's
#       records
#
# Each index gets the time now as its serial. What it signs goes in this Air's history,
# ~/.ssh/ovenlight-release-keys/history/, the only record it reads, and is sent with rsync
# to the release's folder in the mini's ~/Sync/ovenlight/releases/, which
# scripts/publish-connector.sh publishes from. Each run sends the books again, every index
# published and the newest signed with their releases' signed files, so one the mini lacks
# or holds changed is put right on the next run. Touch ID shows a prompt and not what it
# signs, so this prints that first, and refuses before it whatever publish-connector.sh
# would refuse of the files it signs. A release is signed and promoted only when its
# connector/release_keys is exactly the two keys in ~/.ssh/ovenlight-release-keys/ plus the
# key signing it, so the keys a release trusts never come from the commit alone, and its
# SHA256SUMS.sig is kept only once docs/allowed_signers at that commit verifies it, as
# owners do. The paper key signs only a release that replaces it, so its .pub has left
# that folder.
#
# Each run first fetches latest.json, which must be the head of the history, as
# connector-release-lib.sh names it (1.0.9's unsigned index while nothing is published).
# --check and --import also take the newest index signed, and mark it seen, but a run that
# signs refuses it, since a signature is built only on the head the owner was last shown.
# One below the head is a rollback, and one between them was superseded by the newest before
# this Air saw it go up. A pull signed after the head and never seen blocks promotes and
# resigns until it's published or a fresh pull is signed. After signing an index for
# latest.json, it waits for latest.json to be it, and marks it seen.
#
# --key signs with a key other than this Air's Touch ID handle, such as the paper backup or
# another Touch ID key's handle, with its public half beside it as <file>.pub.
set -euo pipefail
# Only the system's tools and the official Go run here, never one of the same name earlier on
# the caller's PATH, and the system's git, clang, ld, lipo and vtool run from the Command Line
# Tools, which only root can change, never from an Xcode an admin can replace.
system=/usr/bin:/bin:/usr/sbin:/sbin gobin=/usr/local/go/bin clt=/Library/Developer/CommandLineTools
PATH="$system:$gobin"
export DEVELOPER_DIR="$clt"
# The empty tree's attributes, so none a commit carries rewrites what git writes or hides what it shows
# (git 2.41 and later, which the Command Line Tools' git must be).
export GIT_ATTR_SOURCE=4b825dc642cb6eb9a060e54bf8d69288fbee4904

HANDLE="$HOME/.ssh/id_ecdsa_sk_rk_ovenlight-release"

usage="usage: sign-connector.sh [--key <file>] [--promote | --pull] <version>, [--key <file>] --resign, --check or --import <keys>"
mode=release
key=
args=("$@")
while [[ "${1:-}" == --* ]]; do
  case "$1" in
  --key) key="${2:?$usage}"; shift ;;
  --import) mode=import importkeys="${2:?$usage}"; shift ;;
  --promote | --pull | --resign | --check) mode="${1#--}" ;;
  *) echo "unknown option $1" >&2; exit 1 ;;
  esac
  shift
done
version=
case "$mode" in release | promote | pull) version="${1:?$usage}" ;; esac

root="$(cd "$(dirname "$0")/.." && pwd -P)"
# The lib reads it, here and in the check build's release-connector.sh, so both read this
# Air's history.
export air=1
# shellcheck source=connector-release-lib.sh
. "$root/scripts/connector-release-lib.sh"
# shown: only printable ASCII, tab and newline reach the terminal, so no byte from a commit or the mini moves its cursor.
shown() { LC_ALL=C /usr/bin/tr -c '\n\t -~' '?'; }
refuse() { echo "$*" | shown >&2; exit 1; }
# frommini <command>...: runs a command that reaches the mini, whose stderr, which the mini's
# shell can write anything to, reaches the terminal only as printable text.
frommini() {
  local s=0
  "$@" 2> "$tmp/mini.err" || s=$?
  shown < "$tmp/mini.err" >&2
  return $s
}
# A dry run's Go is in its folder, after the system's, so it stands in for none of their tools,
# and so are its Command Line Tools, which xcrun knows by their folder's name.
if [ -n "$dry" ]; then PATH="${PATH%"$gobin"}$dry/go/bin" gobin="$dry/go/bin" clt="$dry/${clt##*/}" DEVELOPER_DIR="$dry/${DEVELOPER_DIR##*/}"; fi
[ -x "$clt/usr/bin/clang" ] || refuse "no Command Line Tools in $clt, which this Air runs git and builds the release with: install them with xcode-select --install"
/usr/bin/codesign -v -R='anchor apple' "$clt"/usr/bin/{git,clang,ld} 2> "$tmp/clt" ||
  refuse "$(/bin/cat "$tmp/clt")
the Command Line Tools' git, clang and ld aren't all signed by Apple, so this Air won't run them"
gv="$(/usr/bin/git --version)" re='^git version ([0-9]+)\.([0-9]+)'
[[ "$gv" =~ $re ]] && [ $((10#${BASH_REMATCH[1]} * 1000 + 10#${BASH_REMATCH[2]})) -ge 2041 ] ||
  refuse "the Command Line Tools' git says \"$gv\", and only 2.41 and later take attributes from GIT_ATTR_SOURCE in place of a commit's .gitattributes, which could change what git shows and writes here: update them on this Air (Software Update, which may need a newer macOS), then sign again"
[ -z "$version" ] || canonical "$version" || refuse "versions look like 1.2.3, with no leading zeros or suffix, not $version"

# paths <commit> <what to do>: refuses a commit whose tree git would write here other than its
# paths say. This Air's volume ignores case and folds Unicode in names, and git's trees don't, so
# two paths that differ only so land on one file, the last written, which no diff shows. So
# every path is printable ASCII, where case is all the volume folds, and no two paths, or
# folders along them, are the same but for case. The list is NUL-separated, so a newline in a
# name hides no path. And each is a plain file, as every path here is: a link or a submodule
# would put on disk what no diff shows.
paths() {
  /usr/bin/git -C "$root" ls-tree -r -z --name-only "$1" > "$tmp/paths"
  if [ "$(LC_ALL=C /usr/bin/tr -d '\0 -~' < "$tmp/paths" | /usr/bin/wc -c)" -ne 0 ]; then
    refuse "$1 holds paths with bytes other than printable ASCII, shown as ?, which this Air's volume may write over another path's file: $2
$(LC_ALL=C /usr/bin/tr '\n\0' '\001\n' < "$tmp/paths" | LC_ALL=C /usr/bin/grep '[^ -~]' | /usr/bin/sed 's/^/  /')"
  fi
  /usr/bin/git -C "$root" ls-tree -r -z "$1" | LC_ALL=C /usr/bin/tr '\0' '\n' |
    LC_ALL=C /usr/bin/awk '!/^100644 / && !/^100755 / { sub(/ [^\t]*\t/, " "); print "  " $0 }' > "$tmp/modes"
  [ ! -s "$tmp/modes" ] || refuse "$1 holds links, submodules or other paths that aren't plain files, which no diff shows as what lands on disk: $2
$(/bin/cat "$tmp/modes")"
  LC_ALL=C /usr/bin/tr '\0' '\n' < "$tmp/paths" | LC_ALL=C /usr/bin/awk '{
      n = split($0, p, "/"); s = ""
      for (i = 1; i <= n; i++) {
        s = s (i > 1 ? "/" : "") p[i]; k = tolower(s)
        if (!(k in seen)) seen[k] = s; else if (seen[k] != s) print "  " seen[k] " and " s
      }
    }' | /usr/bin/sort -u > "$tmp/same"
  [ ! -s "$tmp/same" ] || refuse "$1 holds paths that are the same but for case, which this Air's volume writes as one file, so what lands there shows in no diff: $2
$(/bin/cat "$tmp/same")"
}

# written <clone> <commit>: whether the clone's files are the blobs of the commit it's at and
# it's clean, so whatever wrote them, nothing runs here but what was shown. Each file's raw
# bytes, through no filter, hash to its blob's id, the id every check here already trusts, in
# one git for the whole tree, each path after ./, since it unquotes a line starting with ".
# When not, $wrong says what isn't.
written() {
  local e m o f
  wrong="couldn't list $2 in $1"
  /usr/bin/git -C "$1" ls-tree -r -z "$2" > "$tmp/tree" || return 1
  : > "$tmp/want"
  : > "$tmp/files"
  while IFS= read -r -d '' e; do
    m="${e%% *}" o="${e%%$'\t'*}" f="${e#*$'\t'}"
    o="${o##* }"
    wrong="$f in $1 isn't what $2 holds there"
    case "$m" in 100644 | 100755) ;; *) return 1 ;; esac
    if [ ! -f "$1/$f" ] || [ -L "$1/$f" ]; then return 1; fi
    printf '%s\n' "$o" >> "$tmp/want"
    printf './%s\n' "$f" >> "$tmp/files"
  done < "$tmp/tree"
  wrong="couldn't read the files in $1"
  /usr/bin/git -C "$1" hash-object --no-filters --stdin-paths < "$tmp/files" > "$tmp/got" || return 1
  if ! /usr/bin/cmp -s "$tmp/want" "$tmp/got"; then
    f="$(/usr/bin/paste -d ' ' "$tmp/want" "$tmp/got" "$tmp/files" | LC_ALL=C /usr/bin/awk '$1 != $2 { sub(/^[^ ]* [^ ]* \.\//, ""); print }')"
    wrong="${f%%$'\n'*} in $1 isn't what $2 holds there"
    return 1
  fi
  wrong="$1 has changes git didn't make from $2"
  [ -z "$(/usr/bin/git -C "$1" status --porcelain --untracked-files=no)" ]
}

# This clone runs only what its owner has seen: origin's master, once he has read what changes
# in what runs or is trusted here and typed yes. Only a pull that can't reach origin skips the
# question, and it runs the scripts already here. In every account, $clone is a link to a
# tree in $trees, and a yes checks the commit out into a new tree, checks it, and moves the
# link there in one rename, so the link names only a tree checked whole.
c="$(cd "$clone" 2> /dev/null && pwd -P)" || refuse "signing runs from $clone, which isn't there: the Air guide's setup makes it"
[ "$root" = "$c" ] || refuse "signing runs from $clone, and this copy of the script is in $root: cd $clone, then run it"
[ "${root%/*}" = "$trees" ] || refuse "$clone leads to $root, which isn't a tree in $trees: the Air guide's setup makes one"
here="$(/usr/bin/git -C "$root" rev-parse HEAD)"
if /usr/bin/git -C "$root" fetch -q origin master; then
  there="$(/usr/bin/git -C "$root" rev-parse FETCH_HEAD)"
elif [ "$mode" = pull ]; then
  # A pull of a bad release never waits for GitHub.
  there="$here"
  echo "couldn't fetch origin's master, so this pull runs the scripts already in this clone, which you read when it last updated"
else
  refuse "couldn't fetch origin's master"
fi
[ -z "$(/usr/bin/git -C "$root" status --porcelain --untracked-files=no)" ] || refuse "this clone has uncommitted changes: put it right by hand"
gated=(scripts/sign-connector.sh scripts/connector-release-lib.sh scripts/release-connector.sh scripts/third-party-notices.sh
  scripts/release-key-setup.sh connector/go.mod docs/allowed_signers connector/release_keys)
if [ "$here" != "$there" ]; then
  /usr/bin/git -C "$root" merge-base --is-ancestor "$here" "$there" ||
    refuse "this clone's HEAD, $here, isn't on origin's master: put it right by hand"
  f="$(/usr/bin/git -C "$root" ls-tree "$there" -- "${gated[@]}" | /usr/bin/awk '$1 != "100644" && $1 != "100755" { print $4; exit }')"
  [ -z "$f" ] || refuse "$f at $there isn't a regular file, so no diff shows what it runs: put it right on master"
  for f in "${gated[@]}"; do
    if /usr/bin/git -C "$root" cat-file -e "$here:$f" 2> /dev/null && ! /usr/bin/git -C "$root" cat-file -e "$there:$f" 2> /dev/null; then
      refuse "$f is gone from $there, and whatever this clone would run in its place shows in no diff, so this clone stays at $here. A listed file leaves master in two pushes (a commit taking it off this script's list, which a signing run shows and takes, then the one deleting it): tell the lead"
    fi
  done
  paths "$there" "put it right on master"
  n="$(/usr/bin/git -C "$root" rev-list --count "$here..$there")"
  echo "origin's master is $n commit$([ "$n" = 1 ] || echo s) ahead of this clone, at $there. What runs or is trusted here changes by:"
  /usr/bin/git -C "$root" --no-pager diff --text --no-ext-diff --no-textconv "$here" "$there" -- "${gated[@]}" | shown
  for f in "${gated[@]}"; do
    [ "$(/usr/bin/git -C "$root" cat-file -p "$there:$f" 2> /dev/null | LC_ALL=C /usr/bin/tr -d '\n\t -~' | /usr/bin/wc -c)" -eq 0 ] ||
      echo "$f at $there holds bytes other than printable ASCII, tab and newline, shown above as ?"
  done
  echo "and the whole tree by$(/usr/bin/git -C "$root" diff --shortstat "$here" "$there")" | shown
  echo "type yes to update this clone to it and run it:"
  a=
  read -r a || true
  [ "$a" = yes ] || refuse "this clone stays at $here"
  # A run that moved the link while this one waited may be running from the tree it names.
  [ "$root" = "$(cd "$clone" 2> /dev/null && pwd -P)" ] ||
    refuse "another run moved $clone since this one began, so this clone stays at $here: cd $clone again, then run it"
  # Every other entry in $trees goes, a link as itself and never what it names.
  for f in "${trees:?}"/* "$trees"/.[!.]*; do
    [ "$f" = "$root" ] || /bin/rm -r "$f" || refuse "couldn't remove $f, so this clone stays at $here"
  done
  /usr/bin/git -C "$root" worktree prune
  wrong="git couldn't check out $there in $trees"
  if ! /usr/bin/git -C "$root" worktree add -q --detach "$trees/$there" "$there" || ! written "$trees/$there" "$there"; then
    [ "$trees/$there" = "$root" ] || [ ! -e "$trees/$there" ] || /bin/rm -r "${trees:?}/$there"
    refuse "$wrong, so this clone stays at $here: find out why on this Air, then sign again"
  fi
  # mv -h renames the new link over the old in one rename(2), so the link names one whole tree
  # or the other. exec skips the EXIT trap, so this run's folder goes first.
  /bin/ln -s "$trees/$there" "$trees/.next"
  /bin/mv -h "$trees/.next" "$clone"
  /bin/rm -r "${tmp:?}"
  exec /bin/bash "$clone/scripts/sign-connector.sh" "${args[@]}"
fi

# fetchlive: latest.json, in $tmp/live.json.
fetchlive() {
  if [ -n "$dry" ]; then cp "$dry/bucket/connector/latest.json" "$tmp/live.json"
  else curl -fsS --max-filesize 4096 -o "$tmp/live.json" "https://downloads.ovenlight.app/connector/latest.json?$(date +%s)"; fi
}

# send <file>...: sends files of the history to their release's folder in the mini's records.
# rsync leaves a file the mini holds the same untouched and puts a changed one in place
# whole, so a send cut short never spoils a good copy.
send() {
  local s f v
  s="$(mktemp -d "$tmp/send.XXXXXX")"
  for f in "$@"; do
    v="${f#"$records/"}"
    v="${v%%/*}"
    mkdir -p "$s/releases/$v"
    cp -f "$f" "$s/releases/$v/"
  done
  frommini "$rsync" -rcq "$s/releases/" "$minisync/releases/"
}

# books: in files, the books the mini needs: every index published and the newest signed,
# with the signed files of each release they name, and when this Air saw each go up.
books() {
  local id v ids="$published"
  files=()
  [ "$top" = "$newest" ] || ids+=$'\n'"$top"
  for id in $ids; do
    files+=("$records/$id".{base,json.sig,json})
    if [ -f "$records/$id.seen" ]; then files+=("$records/$id.seen"); fi
  done
  for v in $(for id in $ids; do echo "${id%%/*}"; done | sort -u); do
    files+=("$records/$v"/{SHA256SUMS,SHA256SUMS.sig,canary.json,canary.json.sig,release_keys,commit})
  done
}

# observe: the header's check of latest.json. pending is a pull signed after it and never seen.
observe() {
  local id files=() found=
  fetchlive || refuse "couldn't fetch latest.json"
  if [ -z "$(field serial "$tmp/live.json")" ]; then
    [ -z "$newest" ] || refuse "latest.json is unsigned, and it was $newest: publish $top on the mini"
  else
    for id in $signed; do
      if cmp -s "$tmp/live.json" "$records/$id.json"; then found="$id"; fi
    done
    [ -n "$found" ] || refuse "latest.json isn't an index in $records. After a planned move, copy the other Air's history in first. After a lost Air, delete it and run --import."
  fi
  # Only a history latest.json is in sends its books, so a stale one never refills the mini's.
  if [ -n "$top" ] && [ "$mode" != import ]; then
    books
    send "${files[@]}" || echo "couldn't send the books to the mini again: run this again once it can reach the mini" >&2
  fi
  if [ -z "$found" ]; then
    echo "latest.json is unsigned, so nothing is promoted yet"
    pending=
    return
  fi
  if [ -n "$newest" ] && [ "$(serialof "$found")" -lt "$(serialof "$newest")" ]; then
    refuse "latest.json is $found, older than $newest, which the history marks seen: publish $top on the mini"
  fi
  [ "$found" = "$newest" ] || [ "$found" = "$top" ] ||
    refuse "latest.json is $found, which $top superseded before this Air saw it go up: publish $top on the mini. Computers that took $found in between keep its release, as after a pull."
  if [ "$found" != "$newest" ] && [ "$mode" != check ] && [ "$mode" != import ]; then
    refuse "latest.json went up to $found since this Air last looked: run --check, which marks it seen, before signing anything"
  fi
  [ -f "$records/$found.seen" ] || date +%s > "$records/$found.seen"
  readrecords
  pending=
  case "$top" in */pull-*) [ "$top" = "$newest" ] || pending="$top" ;; esac
  echo "latest.json is $newest, so $live is live"
}

# import: rebuilds the history from the mini's records: each release whose SHA256SUMS and
# canary index the keys signed, with connector/release_keys at its commit on master and its
# tag in this clone on that commit, and each index they signed that fits its name and was
# built on one signed before it. Those the newest was built on, back through their bases,
# count as seen, as does the newest once the mini's records say it went up. Then latest.json
# must be in it.
import() {
  local h="$tmp/history" d v c id f s t b
  [ ! -e "$records" ] || refuse "$records exists: --import rebuilds it once it's deleted, on an Air whose --check doesn't find latest.json in it"
  # This Air's keys made since the loss, which no release before it lists.
  { cat /dev/null "$keydir"/*.pub; [ -n "$dry" ] || cat "$HANDLE.pub"; } |
    awk 'NR == FNR { old[$2] = 1; next } NF >= 2 && !old[$2]' "$importkeys" - > "$tmp/new"
  for d in "$sync"/*; do
    v="${d##*/}"
    canonical "$v" || continue
    if ! { verify "$d/SHA256SUMS" "$d/SHA256SUMS.sig" file "$importkeys" &&
      verify "$d/canary.json" "$d/canary.json.sig" ovenlight-canary "$importkeys" &&
      [ "$(field latest "$d/canary.json")" = "$v" ]; }; then
      echo "skipped $v: not signed by those keys"
      continue
    fi
    read -r c _ < "$d/commit"
    [[ "$c" =~ ^[0-9a-f]{40}$ ]] || refuse "$v's commit file names $c, not a commit's full hash"
    git -C "$root" merge-base --is-ancestor "$c" "$master" || refuse "$v was built from $c, which isn't on $master"
    mkdir -p "$h/$v"
    git -C "$root" show "$c:connector/release_keys" > "$h/$v/release_keys"
    while read -r _ f _; do
      if haskey "$f" "$h/$v/release_keys"; then refuse "connector/release_keys at $c, $v's commit, lists one of this Air's new keys"; fi
    done < "$tmp/new"
    # The tag this Air's clone already holds, which a fetch never moves, names the commit too.
    t="$(git -C "$root" rev-parse -q --verify "refs/tags/connector-v$v^{commit}")" ||
      refuse "connector-v$v isn't in this clone: fetch tags (git fetch --tags origin) and run --import again"
    [ "$t" = "$c" ] || refuse "$v's commit file names $c, but connector-v$v in this clone names $t"
    echo "$c" > "$h/$v/commit"
    cp "$d"/{SHA256SUMS,SHA256SUMS.sig,canary.json,canary.json.sig} "$h/$v/"
    for f in "$d"/promote-*.json "$d"/pull-*.json "$d"/resign-*.json; do
      id="${f%.json}"
      s="$(serialof "$id")"
      if ! { [[ "${id##*/}" =~ ^(promote|pull|resign)-[0-9]+$ ]] && verify "$f" "$f.sig" ovenlight-latest "$importkeys" &&
        [ "$(field serial "$f")" = "$s" ] &&
        case "$id" in */pull-*) below "$(field latest "$f")" "$v" ;; *) [ "$(field latest "$f")" = "$v" ] ;; esac; }; then
        echo "skipped $v/${id##*/}: not signed by those keys for $v" | shown
        continue
      fi
      # The index it was built on, which readrecords checks is one imported.
      { [ -s "$id.base" ] && b="$(cat "$id.base")"; } || b=-
      if [ -n "$b" ] && ! { [[ "$b" =~ /(promote|pull|resign)-([0-9]+)$ ]] && [ "${BASH_REMATCH[2]}" -lt "$s" ]; }; then
        echo "skipped $v/${id##*/}: its .base doesn't name an index signed before it" | shown
        continue
      fi
      cp "$f" "$f.sig" "$h/$v/"
      echo "$b" > "$h/$v/${id##*/}.base"
    done
  done
  records="$h"
  readrecords
  # The newest too, which readrecords leaves out while it has no .seen, so an import never
  # restarts the waits counted from it.
  for id in $published $top; do
    # When latest.json began naming it, which marked never takes as before it was signed.
    t="$(cat "$sync/$id.live" 2> /dev/null || cat "$sync/$id.seen" 2> /dev/null || true)"
    if ! [[ "$t" =~ ^[1-9][0-9]{9}$ ]]; then
      # Nothing says the newest went up: observe marks it now if latest.json is it.
      [ "$id" != "$top" ] || continue
      t="$(serialof "$id")"
    fi
    echo "$t" > "$h/$id.seen"
  done
  observe
  echo "the history, from $sync:"
  for id in $signed; do
    v="$(field latest "$h/$id.json")"
    if grep -qxF "$id" <<< "$published"; then s=published; elif [ "$id" = "$top" ]; then s="not published yet"; else s=superseded; fi
    echo "  $id, signed $(date -r "$(serialof "$id")" '+%Y-%m-%d %H:%M'), naming $v, built from $(cat "$h/$v/commit"), $s"
  done
  echo "  promoted: ${promoted//$'\n'/ }"
  echo "  pulled: ${pulled//$'\n'/ }"
  mkdir -p "$keydir"
  mv "$h" "$keydir/history"
  echo "imported: check that list against the releases you published before signing anything"
}

case "$mode" in
check) observe; exit ;;
import) import; exit ;;
esac

if [ -z "$key" ]; then
  [ -z "$dry" ] || refuse "a dry run signs with --key and a fixture key, never the Touch ID key"
  key="$HANDLE"
fi
# A Touch ID handle, the default one or another given with --key, signs through macOS's
# ssh-keychain.dylib.
if [ -e /usr/lib/ssh-keychain.dylib ]; then export SSH_SK_PROVIDER=/usr/lib/ssh-keychain.dylib; fi
[ -f "$key" ] && [ -f "$key.pub" ] || refuse "no $key, or no $key.pub beside it"
awk 'NF >= 2 { print $1, $2; exit }' "$key.pub" > "$tmp/signer"
kblob="$(awk '{ print $2 }' "$tmp/signer")"
trusted "$tmp/signer"

# One serial from the future would block every later index, so the clock that sets it is
# checked against the mini's. The mini's answer must be a number before any arithmetic,
# since bash runs commands in an array subscript there.
now="$(date +%s)"
if [ -n "$dry" ]; then mini="$now"; else mini="$(frommini ssh mini date +%s)"; fi
[[ "$mini" =~ ^[0-9]+$ ]] || refuse "the mini's clock answered \"$mini\", not a number of seconds"
[ "$now" -le $((mini + 3600)) ] || refuse "this clock is more than an hour ahead of the mini's"

# sign <namespace> <file>: writes <file>.sig with the key, and checks it.
sign() {
  ssh-keygen -Y sign -q -f "$key" -n "$1" < "$2" > "$2.sig"
  verify "$2" "$2.sig" "$1" "$tmp/signer" || refuse "the signature of $2 doesn't verify with $key.pub"
}

# rulehas <version> [<own release_keys>]: refuses a key the one rule won't accept for it.
rulehas() {
  local k
  for k in $(rulekeys "$@"); do
    [ -f "$k" ] || refuse "no $k"
    haskey "$kblob" "$k" || refuse "$k doesn't list this key, and updaters installing $1 hold those keys"
  done
}

# folderkeys <release_keys> <what they are>: refuses keys that aren't the two in the key
# folder plus the one signing.
folderkeys() {
  local f n=0
  for f in "$keydir"/*.pub; do n=$((n + 1)); done
  [ "$n" -eq 2 ] || refuse "$keydir holds $n .pub files, not the two release keys"
  cat "$keydir"/*.pub > "$tmp/folder"
  trusted "$tmp/folder"
  cat "$tmp/folder" "$tmp/signer" | awk 'NF >= 2 { print $2 }' | sort -u > "$tmp/want"
  awk 'NF >= 2 { print $2 }' "$1" | sort -u > "$tmp/have"
  if ! cmp -s "$tmp/want" "$tmp/have"; then
    refuse "$2 isn't the two keys in $keydir plus the one signing:
$(diff "$tmp/want" "$tmp/have" | sed -n 's/^</  missing/p; s/^>/  extra/p')"
  fi
}

# keep <version> <file>...: puts the signed files in the release's folder of the history,
# and sends them to the mini's records with the books they're now part of. An index's .json
# goes last, so a keep cut short leaves none listed without its .base.
keep() {
  local v="$1" f new=() files=()
  shift
  mkdir -p "$records/$v"
  for f in "$@"; do
    cp "$f" "$records/$v/"
    new+=("$records/$v/${f##*/}")
  done
  readrecords
  books
  send "${new[@]}" ${files[@]+"${files[@]}"} || refuse "couldn't send what it signed to the mini: run this again"
}

# only <a> <b> [<offset> <length>]...: whether the two files, of one size, differ only in
# those byte ranges.
only() {
  [ -f "$1" ] && [ -f "$2" ] && [ $(($(/usr/bin/wc -c < "$1"))) -eq $(($(/usr/bin/wc -c < "$2"))) ] || return 1
  { /usr/bin/cmp -l "$1" "$2" || true; } > "$tmp/diff"
  /usr/bin/awk -v r="${*:3}" 'BEGIN { n = split(r, x, " ") }
    { ok = 0; for (i = 1; i < n; i += 2) if ($1 > x[i] && $1 <= x[i] + x[i + 1]) ok = 1; if (!ok) bad = 1 }
    END { exit bad }' "$tmp/diff"
}

# samemac <signed> <ours>: whether the mini's macOS binary is ours plus a Developer ID
# signature: the same slices, a valid signature with the hardened runtime and no
# entitlements, the only code-relevant data it carries, and each slice with its signature
# removed the same as ours (which ld signs ad hoc), but for __LINKEDIT's size, which removing
# a signature leaves as it was. A dry run's tests sign ad hoc, so it pins the identifier alone.
samemac() {
  local req='identifier "com.snowyghost.ovenlight.connector" and anchor apple generic and certificate leaf[subject.OU] = "A84T8TANK8"'
  local flags='0x10000(runtime)' archs a s o l
  if [ -n "$dry" ]; then req='identifier "com.snowyghost.ovenlight.connector"' flags='0x10002(adhoc,runtime)'; fi
  archs="$(/usr/bin/lipo -archs "$2")" && [ -n "$archs" ] && [ "$(/usr/bin/lipo -archs "$1")" = "$archs" ] || return 1
  /usr/bin/codesign --verify --strict -R="$req" "$1" 2> /dev/null || return 1
  for a in $archs; do
    s="$tmp/mac-$a" o="$tmp/ours-$a"
    /usr/bin/lipo -thin "$a" -output "$s" "$1" && /usr/bin/lipo -thin "$a" -output "$o" "$2" || return 1
    /usr/bin/codesign -d -v "$s" > "$tmp/codesign" 2>&1 && /usr/bin/grep -qF "flags=$flags " "$tmp/codesign" || return 1
    /usr/bin/codesign -d --entitlements - --xml "$s" > "$tmp/entitlements" 2> /dev/null && [ ! -s "$tmp/entitlements" ] || return 1
    /usr/bin/codesign --remove-signature "$s" "$o" && l="$(LC_ALL=C /usr/bin/grep -m1 -obUa __LINKEDIT "$o")" || return 1
    only "$s" "$o" $((${l%%:*} + 24)) 8 || return 1
  done
}

# sametools <mini's> <ours>: refuses two macOS builds whose linker or SDK differ, which come
# with the Command Line Tools, naming the Mac whose are older.
sametools() {
  local m a x
  { read -r m; read -r a; } < <(for x in "$1" "$2"; do
    { /usr/bin/vtool -show-build "$x" 2> /dev/null || true; } | /usr/bin/awk '$1 == "version" { v = $2 } $1 == "sdk" { s = $2 } END { print v, s }'
  done)
  [ "$m" != "$a" ] || return 0
  set -- "the mini built it with ld ${m% *} and the ${m#* } SDK, and this Air with ld ${a% *} and the ${a#* } SDK, from their Command Line Tools"
  [ "$(printf '%s\n' "$m" "$a" | /usr/bin/sort -V | /usr/bin/head -1)" = "$a" ] || refuse "$1: update them on the mini (Software Update), then build again there"
  refuse "$1: update them on this Air (Software Update), then sign again"
}

# samepe <signed> <ours>: whether the mini's Windows binary is ours plus an Authenticode
# signature: ours to its end, but for the CheckSum and the security directory, which must
# point at exactly what follows, in no section, so the loader never maps it. What follows must
# be a WIN_CERTIFICATE (revision 2.0, PKCS#7 signed data) filling it but for padding to 8
# bytes. Whether that signature is valid, a Mac can't tell. The code is this Air's build
# whatever the signature holds, so a bad one costs availability, never integrity: where
# Smart App Control or an App Control policy enforces signatures, Windows won't run it and the
# update's trial fails and rolls back. The Smart App Control trial, on the mini's signed files
# before this Air signs, is where it shows first.
samepe() {
  local n e off len w
  [ -f "$1" ] && n=$(($(/usr/bin/wc -c < "$2"))) && e=$(($(/usr/bin/od -An -t u4 -j 60 -N 4 "$2"))) || return 1
  [ $(($(/usr/bin/od -An -t u2 -j $((e + 24)) -N 2 "$2"))) -eq $((0x20b)) ] || return 1 # PE32+
  read -r off len < <(/usr/bin/od -An -t u4 -j $((e + 168)) -N 8 "$1") || return 1
  [ "$off" = "$n" ] && [ "$len" = $(($(/usr/bin/wc -c < "$1") - n)) ] || return 1
  w=$(($(/usr/bin/od -An -t u4 -j "$n" -N 4 "$1"))) && [ "$w" -le "$len" ] && [ $((w + 8)) -gt "$len" ] &&
    [ "$(/usr/bin/od -An -t x1 -j $((n + 4)) -N 5 "$1" | /usr/bin/tr -d ' \n')" = 0002020030 ] || return 1
  /usr/bin/head -c "$n" "$1" > "$tmp/pe" && only "$tmp/pe" "$2" $((e + 88)) 4 $((e + 168)) 8
}

# sameps1 <signed> <ours>: whether the mini's PowerShell script is ours plus a signature
# block: ours, then the block, holding lines of base64 comments alone, to the end, the first
# of them starting as PKCS#7 signed data does (MI). Its validity is as samepe says.
sameps1() {
  local n
  [ -f "$1" ] && n=$(($(/usr/bin/wc -c < "$2"))) && /usr/bin/head -c "$n" "$1" > "$tmp/ps1" && /usr/bin/cmp -s "$tmp/ps1" "$2" &&
    /usr/bin/tail -c +$((n + 1)) "$1" > "$tmp/block" || return 1
  LC_ALL=C /usr/bin/awk -v size=$(($(/usr/bin/wc -c < "$tmp/block"))) '{ bytes += length($0) + 1 }
    NR == 1 { ok = $0 == "\r"; next }
    NR == 2 { ok = ok && $0 == "# SIG # Begin signature block\r"; next }
    NR == 3 && !/^# MI/ { ok = 0 }
    end || !/^# ([A-Za-z0-9+\/=]+|SIG # End signature block)\r$/ { ok = 0 }
    /^# SIG # End signature block\r$/ { end = 1 }
    END { exit !(ok && end && bytes == size) }' "$tmp/block"
}

# checkbuild: refuses the mini's archives unless each is this Air's own build of the commit,
# with only signatures added. It builds the commit in a clone (go stamps no commit in a
# worktree) with that commit's release-connector.sh, checks that each file a release signs
# is its own build's plus a signature (samemac, samepe, sameps1), and repacks its own archive
# with those files in, which must give the mini's entry for entry, so a duplicate, an extra
# entry or a changed mode, owner or file shows. Only then does SHA256SUMS hold the sums it
# took of the archives it checked.
checkbuild() {
  local s="$tmp/src" own="$tmp/own" c="$tmp/check" name="ovenlight-connector-$version" names=() got=() list a f k m o
  [ -x "$gobin/go" ] || refuse "no Go in $gobin, which this Air builds the release with: install the official Go package from go.dev/dl"
  # The build runs these from the commit, so they must be the copies the owner read at the gate.
  for f in scripts/release-connector.sh scripts/connector-release-lib.sh scripts/third-party-notices.sh connector/go.mod; do
    [ "$(/usr/bin/git -C "$root" rev-parse -q --verify "$commit:$f")" = "$(/usr/bin/git -C "$root" rev-parse -q --verify "HEAD:$f")" ] ||
      refuse "$f at $commit isn't the copy at this clone's HEAD: a release is cut from a commit carrying master's current copies of what builds it"
  done
  paths "$commit" "take them out in a new commit and build again"
  echo "building $commit to check the mini's build against (a few minutes)"
  (umask 022 && /usr/bin/git clone -q --no-checkout "$root" "$s" && /usr/bin/git -C "$s" fetch -q origin "$master" &&
    /usr/bin/git -C "$s" -c advice.detachedHead=false checkout -q "$commit")
  written "$s" "$commit" || refuse "$wrong: find what changed it on this Air, then sign again"
  "$s/scripts/release-connector.sh" --unsigned --out "$own" "$version" "$secure" "$reinstall" > "$tmp/build.log" 2>&1 ||
    refuse "$(/bin/cat "$tmp/build.log")
couldn't build $commit to check the mini's build against"
  while read -r _ a; do names+=("$a") got+=("$minirelease/$a"); done < "$b/SHA256SUMS"
  # The archives are those this Air built, no more and no fewer.
  printf '%s\n' "${names[@]}" > "$tmp/named"
  /usr/bin/awk '{ print $2 }' "$own/SHA256SUMS" > "$tmp/built"
  /usr/bin/cmp -s "$tmp/built" "$tmp/named" || refuse "the mini's SHA256SUMS doesn't name the archives this Air built of $commit:
$(/usr/bin/diff "$tmp/built" "$tmp/named" | /usr/bin/sed -n 's/^</  missing/p; s/^>/  extra/p')"
  frommini /usr/bin/scp -q "${got[@]}" "$b/"
  (cd "$b" && /usr/bin/shasum -a 256 "${names[@]}") > "$tmp/SHA256SUMS"
  /usr/bin/cmp -s "$tmp/SHA256SUMS" "$b/SHA256SUMS" || refuse "the archives copied from the mini don't match its SHA256SUMS"
  /bin/mkdir "$c"
  for a in "${names[@]}"; do
    /bin/mkdir "$c/$a"
    case "$a" in
    *.zip) /usr/bin/unzip -q "$own/$a" -d "$c/$a"; list="ovenlight.exe:pe install.ps1:ps1 uninstall.ps1:ps1" ;;
    *-macos.tar.gz) /usr/bin/tar -xpzf "$own/$a" -C "$c/$a"; list=ovenlight:mac ;;
    *) /usr/bin/tar -xpzf "$own/$a" -C "$c/$a"; list= ;;
    esac
    for k in $list; do
      f="${k%:*}" k="${k#*:}" m="$c/signed"
      o="$c/$a/$name/$f"
      if [[ "$a" == *.zip ]]; then /usr/bin/unzip -p "$b/$a" "$name/$f" > "$m"; else /usr/bin/tar -xOzf "$b/$a" "$name/$f" > "$m"; fi ||
        refuse "$a from the mini isn't the build of $commit: it has no $name/$f"
      # A release always carries its signatures, so only a dry run's stand-ins pass unsigned.
      if ! { [ -n "$dry" ] && /usr/bin/cmp -s "$m" "$o"; } && ! "same$k" "$m" "$o"; then
        [ "$k" != mac ] || sametools "$m" "$o"
        refuse "$a from the mini isn't the build of $commit: its $f isn't this Air's build of it plus a signature"
      fi
      /bin/cp "$m" "$o"
    done
    pack "$c/$a/$name" "$c/re-$a"
    if [[ "$a" == *.zip ]]; then
      /usr/bin/cmp -s "$c/re-$a" "$b/$a"
    else
      # gzip's own header, since Apple's gzip also reads bzip2, which the updater can't. After
      # one gzip member, it reads only gzip members.
      [ "$(/usr/bin/od -An -t x1 -N 3 "$b/$a" | /usr/bin/tr -d ' \n')" = 1f8b08 ] ||
        refuse "$a from the mini isn't the build of $commit: it isn't gzip"
      /usr/bin/gzip -dc "$b/$a" > "$c/mini.tar" && /usr/bin/gzip -dc "$c/re-$a" > "$c/air.tar" && /usr/bin/cmp -s "$c/mini.tar" "$c/air.tar"
    fi || refuse "$a from the mini isn't the build of $commit: it holds more or other than this Air's build, with the signatures checked"
  done
  # What's signed is the sums this Air took of the archives it checked.
  /bin/mv "$tmp/SHA256SUMS" "$b/SHA256SUMS"
}

# await <id>: waits for latest.json to be the index, and marks it seen. A dry run leaves that
# to --check, as Ctrl-C does.
await() {
  [ -z "$dry" ] || return 0
  echo "waiting for latest.json to be it (Ctrl-C stops waiting)"
  until fetchlive 2> /dev/null && cmp -s "$tmp/live.json" "$records/$1.json"; do sleep 10; done
  date +%s > "$records/$1.seen"
  echo "latest.json is $1"
}

echo "signing with $(ssh-keygen -lf "$key.pub")"
observe
if [ -n "$pending" ] && [ "$mode" != release ] && [ "$mode" != pull ]; then
  refuse "$pending, a pull signed after the live index, isn't published: publish it on the mini, or sign a fresh pull"
fi
case "$mode" in
release)
  b="$tmp/build"
  mkdir "$b"
  frommini scp -q "$minirelease/SHA256SUMS" "$minirelease/index.json" "$minirelease/commit" "$b/"
  read -r commit tag < "$b/commit"
  [[ "$commit" =~ ^[0-9a-f]{40}$ ]] || refuse "the build's commit file names $commit, not a commit's full hash"
  if [ -n "$dry" ]; then
    [ "$tag" = dry-run ] || refuse "a dry run signs only a dry run's build"
  else
    [ -z "$tag" ] || refuse "build/release on the mini is a dry run's"
  fi
  [ "$(field latest "$b/index.json")" = "$version" ] ||
    refuse "build/release on the mini holds $(field latest "$b/index.json"), not $version"
  secure="$(field secure "$b/index.json")"
  reinstall="$(field reinstallBelow "$b/index.json")"
  index "$version" "$secure" "$reinstall" 0 "$b/SHA256SUMS" | cmp -s - "$b/index.json" ||
    refuse "build/release's index.json doesn't match its SHA256SUMS"
  abovereleased "$version"
  keepsraised "$version" "$secure" "$reinstall"
  if [ -f "$records/$version/SHA256SUMS" ] && ! cmp -s "$records/$version/SHA256SUMS" "$b/SHA256SUMS"; then
    refuse "another build of $version is signed already: a new build takes a new version"
  fi

  git -C "$root" merge-base --is-ancestor "$commit" "$master" || refuse "$commit isn't on $master"
  # A tag's id passes every check above, and the history and the tag would carry it.
  [ "$(git -C "$root" rev-parse -q --verify "$commit^{commit}")" = "$commit" ] ||
    refuse "the build's commit file names $commit, which isn't a commit: build again on the mini"
  git -C "$root" show "$commit:connector/release_keys" > "$b/release_keys"
  folderkeys "$b/release_keys" "connector/release_keys at $commit"
  # The paper key, the one ssh-ed25519 key, signs only the release that replaces it.
  if [ "$(awk '{ print $1 }' "$tmp/signer")" = ssh-ed25519 ] && haskey "$kblob" "$tmp/folder"; then
    refuse "$keydir still holds this key: the paper key signs only the release that brings in its successor"
  fi
  rulehas "$version" "$b/release_keys"
  # abovereleased put every promoted release below this one. The commit the newest was built
  # from is in this Air's history, which it wrote when it signed that release, so an older
  # commit's build never goes out as a newer version and takes back what came after it.
  prev="$(echo "$promoted" | tail -1)"
  if [ -n "$prev" ]; then
    prevc="$(/bin/cat "$records/$prev/commit" 2> /dev/null)" || prevc=
    if ! { [[ "$prevc" =~ ^[0-9a-f]{40}$ ]] && /usr/bin/git -C "$root" cat-file -e "$prevc^{commit}" 2> /dev/null; }; then
      refuse "$records/$prev/commit doesn't name a commit in this clone: fetch origin, and if it still doesn't, delete $records and run --import"
    fi
    /usr/bin/git -C "$root" merge-base --is-ancestor "$prevc" "$commit" ||
      refuse "$commit isn't a commit after $prevc, which $prev was built from: a release builds on the last one"
  fi
  checkbuild

  echo "connector $version, built from $commit"
  # The mini picks the commit, so one behind the head approved at the gate says so.
  n="$(/usr/bin/git -C "$root" rev-list --count "$commit..HEAD")"
  [ "$n" = 0 ] || echo "  $n commit$([ "$n" = 1 ] || echo s) behind master's head, $(/usr/bin/git -C "$root" rev-parse HEAD)"
  echo "  latest $version, secure $secure, reinstallBelow $reinstall"
  echo "release_keys:"
  ssh-keygen -lf "$b/release_keys" | sed 's/^/  /' | shown
  if [ -z "$prev" ]; then
    echo "no release promoted before $version"
  elif [ "$commit" = "$prevc" ]; then
    echo "built from the same commit as $prev"
  else
    n="$(/usr/bin/git -C "$root" rev-list --count "$prevc..$commit")"
    echo "$prev was built from $prevc, $n commit$([ "$n" = 1 ] || echo s) before $commit"
    # This Air's build of the commit is the release, so these are what it builds from.
    echo "changes to what the release is built from since $prev, with the files each changed:"
    git -C "$root" log --oneline --name-only "$prevc..$commit" -- connector LICENSE NOTICE \
      scripts/release-connector.sh scripts/connector-release-lib.sh scripts/third-party-notices.sh | sed 's/^/  /' | shown
  fi
  echo "SHA256SUMS:"
  sed 's/^/  /' "$b/SHA256SUMS"

  sign file "$b/SHA256SUMS"
  # Owners check a release with docs/allowed_signers at its tag, which is this commit, so
  # it's checked their way before anything is kept.
  git -C "$root" show "$commit:docs/allowed_signers" > "$tmp/tagsigners"
  ssh-keygen -Y verify -f "$tmp/tagsigners" -I team@snowyghost.com -n file -s "$b/SHA256SUMS.sig" < "$b/SHA256SUMS" > /dev/null 2>&1 ||
    refuse "docs/allowed_signers at $commit doesn't verify SHA256SUMS.sig, so owners couldn't check $version: list this key there in a new commit and build again"
  index "$version" "$secure" "$reinstall" "$now" "$b/SHA256SUMS" > "$b/canary.json"
  sign ovenlight-canary "$b/canary.json"
  echo "$commit" > "$b/commit"
  keep "$version" "$b"/{SHA256SUMS,SHA256SUMS.sig,commit,release_keys,canary.json,canary.json.sig}
  next="the canary with $sync/$version/canary.json"
  # After a key change, the canary's release may not check the live index until it's re-signed.
  if [ -n "$newest" ] && ! verify "$records/$newest.json" "$records/$newest.json.sig" ovenlight-latest "$b/release_keys"; then
    next="scripts/sign-connector.sh --resign here with a key $version lists and scripts/publish-connector.sh --resign on the mini, since $version can't check the live index's signature, then $next"
  fi
  echo "signed: on the mini, tag $commit as connector-v$version and push the tag, then scripts/publish-connector.sh $version, then $next"
  ;;

promote)
  d="$records/$version"
  [ -f "$d/SHA256SUMS.sig" ] || refuse "$version isn't signed: scripts/sign-connector.sh $version first"
  verify "$d/SHA256SUMS" "$d/SHA256SUMS.sig" file "$tmp/signer" ||
    refuse "$version's SHA256SUMS was signed with another key, which signs its promote too"
  abovereleased "$version"
  ordered "$now"
  folderkeys "$d/release_keys" "$version's release_keys"
  rulehas "$version"
  releaseindex "$version" "$now" > "$tmp/promote-$now.json"
  keepsraised "$version" "$(field secure "$d/canary.json")" "$(field reinstallBelow "$d/canary.json")"
  newkeywait "$kblob" "$now"
  echo "promoting $version: latest.json becomes"
  echo "  $(cat "$tmp/promote-$now.json")"
  sign ovenlight-latest "$tmp/promote-$now.json"
  echo "$newest" > "$tmp/promote-$now.base"
  keep "$version" "$tmp/promote-$now".{base,json.sig,json}
  echo "signed: on the mini, scripts/publish-connector.sh --promote $version"
  await "$version/promote-$now"
  ;;

pull)
  [ "$version" = "$live" ] ||
    refuse "$version isn't the live release (${live:-nothing is promoted}): only the live one is pulled, and one that's no longer the latest is fixed forward"
  target="$(keptbelow "$version")"
  [ -n "$target" ] || refuse "nothing promoted before $version to go back to: fix it forward with the next release"
  pullsigned "$tmp/signer" "$newest" "$version"
  verifyrule "$target" "$records/$target/SHA256SUMS" "$records/$target/SHA256SUMS.sig" file
  ordered "$now"
  releaseindex "$target" "$now" > "$tmp/pull-$now.json"
  nodrop "$tmp/pull-$now.json"
  echo "pulling $version: latest.json goes back to $target, built on $newest"
  echo "  $(cat "$tmp/pull-$now.json")"
  sign ovenlight-latest "$tmp/pull-$now.json"
  echo "$newest" > "$tmp/pull-$now.base"
  keep "$version" "$tmp/pull-$now".{base,json.sig,json}
  echo "signed: on the mini, scripts/publish-connector.sh --pull $version"
  await "$version/pull-$now"
  ;;

resign)
  [ -n "$newest" ] || refuse "no index is published yet"
  for k in $(livekeys); do
    haskey "$kblob" "$k" || refuse "$k doesn't list this key, so computers on that release can't check the index"
  done
  newkeywait "$kblob" "$now"
  ordered "$now"
  releaseindex "$live" "$now" > "$tmp/resign-$now.json"
  echo "re-signing the live index, $newest, for $live:"
  echo "  $(cat "$tmp/resign-$now.json")"
  sign ovenlight-latest "$tmp/resign-$now.json"
  echo "$newest" > "$tmp/resign-$now.base"
  keep "$live" "$tmp/resign-$now".{base,json.sig,json}
  echo "signed: on the mini, scripts/publish-connector.sh --resign"
  await "$live/resign-$now"
  ;;
esac
