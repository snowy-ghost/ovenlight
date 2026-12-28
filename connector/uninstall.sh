#!/bin/bash
# Stops and removes the ovenlight launchd agent (macOS) or systemd user service (Linux),
# its binaries (the updater's too), its ~/.local/bin link and the Keep Warm copies.
# Node state, the app list, the updater's state (update.json, updates-off) and the logs
# stay, so a reinstall needs no new logins; --purge deletes them too, with the stored API
# credential, the guest records, Pilot Light's records (your phones' notification
# registrations), the feedback inbox and the policy backups (the nodes then stay in your
# tailnet, offline, until you remove them in the admin console).
set -euo pipefail

# The connector runs as you, so under sudo this would look for root's. On a Mac it runs
# in your login session, which root has none of.
if [ "$(id -u)" = 0 ] && { [ -n "${SUDO_USER:-}" ] || [ "$(uname -s)" = Darwin ]; }; then
  echo "uninstall.sh: run it as your own user, without sudo: the connector runs as you" >&2
  exit 1
fi

# First the connector tells Pilot Light's relay to stop watching this computer, which a
# stop alone leaves watching, so no sleep alert follows. With none running, the command
# tells it itself. An older connector has nothing to say.
stop_sleep_watch() { "$support/bin/ovenlight" pilot-light uninstalling --state "$support" >/dev/null 2>&1 || true; }

# ours reports whether a path names this install's binary, as spelled or through a link.
ours() { [ "$1" = "$support/bin/ovenlight" ] || [ "$1" -ef "$support/bin/ovenlight" ]; }

# The service is one per login, but the binary's place comes from HOME (and XDG_STATE_HOME on
# Linux): a loaded service running another binary (not this one by a path through a link)
# is another install's, which this would stop and leave unable to start, so it changes
# nothing. It prints this run again with what places that binary, worked out from its path
# as install.sh's refusal does: HOME when the path is under a home's default folders, so
# --purge and the ~/.local/bin link follow that home too (with any XDG folder this login
# sets emptied), and XDG_STATE_HOME otherwise. For a binary where no install puts it, it
# names the file that starts the service instead.
# refuse_foreign <running binary> <the file that starts it>
again="$(printf %q "$(cd "$(dirname "$0")" && pwd)/$(basename "$0")")${1:+ $(printf %q "$1")}"
refuse_foreign() {
  if [ -n "$1" ] && ! ours "$1"; then
  local place
  case "$os:$1" in
  Darwin:*"/Library/Application Support/ovenlight/bin/ovenlight") place="HOME=$(printf %q "${1%"/Library/Application Support/ovenlight/bin/ovenlight"}")" ;;
  Linux:*/.local/state/ovenlight/bin/ovenlight)
    place="HOME=$(printf %q "${1%/.local/state/ovenlight/bin/ovenlight}")${XDG_STATE_HOME:+ XDG_STATE_HOME=}${XDG_CONFIG_HOME:+ XDG_CONFIG_HOME=}" ;;
  Linux:*/ovenlight/bin/ovenlight) place="XDG_STATE_HOME=$(printf %q "${1%/ovenlight/bin/ovenlight}")" ;;
  *)
    cat >&2 <<EOF
uninstall.sh: the connector for this login runs from $1, not $support/bin/ovenlight, so this changed nothing. No Ovenlight install puts the connector there, so this can't remove that one. Stop that service and delete the file that starts it${2:+, $2}, then run this again.
EOF
    exit 1
    ;;
  esac
    cat >&2 <<EOF
uninstall.sh: the connector for this login runs from $1, not $support/bin/ovenlight, so this changed nothing. That happens when HOME (or XDG_STATE_HOME on Linux) isn't what it was for the install that's running. To uninstall that one, run:
  $place $again
EOF
    exit 1
  fi
}

purge="run this again with --purge"
os="$(uname -s)"
case "$os" in
Darwin)
  label=com.snowyghost.ovenlight.connector
  support="$HOME/Library/Application Support/ovenlight"
  config="$HOME/.config/ovenlight" # the agent's plist names none, so it runs with the default
  agent="$(launchctl print "gui/$(id -u)/$label" 2>/dev/null || true)"
  refuse_foreign "$(sed -n 's/^[[:space:]]*program = //p' <<<"$agent" | head -n 1)" "$(sed -n 's/^[[:space:]]*path = //p' <<<"$agent" | head -n 1)"
  stop_sleep_watch
  launchctl bootout "gui/$(id -u)/$label" 2>/dev/null || true
  # bootout can return before the connector has ended, and it saves its last records as it
  # stops: deleted sooner, they would come back.
  loaded() { launchctl print "gui/$(id -u)/$label" >/dev/null 2>&1; }
  for ((i = 0; i < 50; i++)); do
    loaded || break
    sleep 0.2
  done
  if loaded; then
    echo "The connector is still stopping, so nothing was deleted. Run this again in a moment." >&2
    exit 1
  fi
  rm -f "$HOME/Library/LaunchAgents/$label.plist"
  ;;
Linux)
  label=ovenlight
  support="${XDG_STATE_HOME:-$HOME/.local/state}/ovenlight"
  if ! manager_env="$(systemctl --user show-environment 2>/dev/null)"; then
    echo "uninstall.sh can't reach your user's systemd to stop the connector: run it in a login of your own (a desktop or SSH login, not sudo or su)" >&2
    exit 1
  fi
  exec_start="$(systemctl --user show -p ExecStart --value "$label" 2>/dev/null || true)"
  refuse_foreign "$(sed -n 's/^{ path=\([^;]*[^; ]\) *;.*/\1/p' <<<"$exec_start" | head -n 1)" \
    "$(systemctl --user show -p FragmentPath --value "$label" 2>/dev/null || true)"
  # The config folder the service runs with: the --config install.sh gave it, which this
  # shell's XDG_CONFIG_HOME needn't match. systemctl joins the arguments unquoted.
  config="$(sed -n 's/^.* argv\[\]=.* --config \(.*\/ovenlight\)\/config\.json --state .*/\1/p' <<<"$exec_start" | head -n 1)"
  default="${XDG_CONFIG_HOME:-$HOME/.config}/ovenlight"
  config="${config:-$default}"
  # With the service gone, only this names that folder to a later --purge.
  [ "$config" = "$default" ] || purge="run XDG_CONFIG_HOME=$(printf %q "${config%/ovenlight}") $again --purge"
  stop_sleep_watch
  systemctl --user disable --now --quiet "$label" 2>/dev/null || true
  # Where install.sh put the unit: where your user's systemd looks, by its own environment.
  unit_config="$(sed -n 's/^XDG_CONFIG_HOME=//p' <<<"$manager_env")"
  rm -f "${unit_config:-$HOME/.config}/systemd/user/$label.service"
  systemctl --user daemon-reload
  ;;
*)
  echo "uninstall.sh supports macOS and Linux; on Windows, use uninstall.ps1" >&2
  exit 1
  ;;
esac

# The link install.sh made, only if it still points at our binary.
link="$HOME/.local/bin/ovenlight"
ours "$(readlink "$link" 2>/dev/null)" && rm "$link"
rm -f "$support/bin/ovenlight" "$support/bin/ovenlight.prev" "$support/bin/ovenlight.next" "$support/bin/ovenlight.download" \
  "$support/update-trial.json" "$support/ovenlight.sock" "$support/ovenlight.lock" || true # rm names what it can't delete

# The connector's folders can hold more than its own files, most easily when one is a link to
# a folder of yours: an app's project, say. So this deletes only what the connector writes,
# by name, and a folder only once that leaves it empty. A link at one of the names inside
# goes itself, never what it leads to. One in place of a folder inside stays, and is named
# when it may hold what the connector wrote. The lists name every file and folder it writes, as
# uninstall.ps1's do (TestPurgeKnowsWhatTheConnectorWrites).
config_files=(config.json credentials.json commands.json keep-warm.json unpublished.json)
state_files=(sharing.json groups.json mailbox.json push.json pilot-light.json pilot-counts.json update.json update-trial.json)
state_names=(updates-off ovenlight.sock ovenlight.lock ovenlight.log ovenlight.log.1 ovenlight.stderr.log)
bin_names=(ovenlight ovenlight.new ovenlight.prev ovenlight.next ovenlight.download)
app_logs=('[a-z0-9]*.log' '[a-z0-9]*.log.1' '[a-z0-9]*.pid')
backups=('[0-9]*T*Z.hujson' '[0-9]*T*Z.hujson.pending' '[0-9]*T*Z.hujson.replaced' '.[0-9]*T*Z.hujson.pending-*')
certs=('*.ts.net.crt*' '*.ts.net.key*' 'acme-account.key.pem*') # Tailscale's
screenshots=('[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f].png')

# is_folder <path>: whether it's a folder itself, not a link to one.
is_folder() { [ -d "$1" ] && [ ! -L "$1" ]; }
# delete_in <folder> <pattern>...: deletes the files there that a pattern names, setting left
# when one stays.
delete_in() {
  local dir="$1" pattern file
  shift
  for pattern in "$@"; do
    for file in "$dir"/$pattern; do
      is_folder "$file" || rm -f "$file" 2>/dev/null || left=1
    done
  done
}
# delete_saved <folder> <file>...: deletes files the connector saves, each with its lock, the
# copy put aside when it was damaged, and what a save cut short leaves.
delete_saved() {
  local dir="$1" file
  shift
  for file in "$@"; do delete_in "$dir" "$file" "$file.lock" "$file.damaged" "$file.bad" ".$file-*"; done
}
# delete_folder <folder> <pattern>...: delete_in, then the folder if that leaves it empty.
delete_folder() {
  is_folder "$1" || return 0
  delete_in "$@"
  rmdir "$1" 2>/dev/null || true
}
# kept_link <path> <what>: whether it's a link. Then it stays, and this says so, with what may
# still be in the folder it leads to, and sets linked.
kept_link() {
  [ -L "$1" ] || return 1
  linked=1
  echo "$1 is a link to another folder, so nothing in it was deleted. It may still hold $2. To finish, delete them yourself."
}
# delete_copies <state folder>: the Keep Warm copies.
delete_copies() {
  local app part
  ! kept_link "$1/copies" "the Keep Warm copies" || return 0
  is_folder "$1/copies" || return 0
  for app in "$1/copies"/*; do
    ! kept_link "$app" "the Keep Warm copies" || continue
    is_folder "$app" || continue
    # First, since left beside no copies it would say that each person's was taken away.
    delete_in "$app" made '.made-*'
    for part in "$app/bodies" "$app/members"; do
      kept_link "$part" "the Keep Warm copies" || rm -rf "$part" 2>/dev/null || left=1
    done
    rmdir "$app" 2>/dev/null || true
  done
  delete_folder "$1/copies" CACHEDIR.TAG '.CACHEDIR.TAG-*'
}
# delete_nodes <state folder>: the apps' Tailscale logins, in a folder for each.
delete_nodes() {
  local node
  ! kept_link "$1/nodes" "your apps' logins" || return 0
  is_folder "$1/nodes" || return 0
  for node in "$1/nodes"/*; do
    ! kept_link "$node" "your apps' logins" || continue
    is_folder "$node" || continue
    kept_link "$node/certs" "your apps' certificates" || true
    # Tailscale's own files are there too, under names of its choosing. An unpublished app
    # leaves only its certificates.
    if [ -e "$node/tailscaled.state" ] || [ -e "$node/backend.log" ]; then
      find "$node" -mindepth 1 -maxdepth 1 ! \( -name certs -type l \) -exec rm -rf {} + 2>/dev/null || left=1
    else
      delete_folder "$node/certs" "${certs[@]}"
    fi
    rmdir "$node" 2>/dev/null || true
  done
  delete_folder "$1/nodes"
}
delete_state() {
  delete_nodes "$1"
  delete_copies "$1" >/dev/null # what it says was said above
  delete_folder "$1/bin" "${bin_names[@]}"
  kept_link "$1/logs" "your apps' logs" || delete_folder "$1/logs" "${app_logs[@]}"
  kept_link "$1/policy-backups" "your policy backups" || delete_folder "$1/policy-backups" "${backups[@]}"
  kept_link "$1/feedback" "your feedback screenshots" || delete_folder "$1/feedback" "${screenshots[@]}"
  delete_saved "$1" "${state_files[@]}"
  delete_in "$1" "${state_names[@]}"
}
delete_config() { delete_saved "$1" "${config_files[@]}"; }
delete_app_logs() { delete_in "$1" "${app_logs[@]}"; }

# The copies hold the apps' pages and data as each person saw them, and only a running
# connector ages them out. A reinstall needs none of them.
left='' linked=''
delete_copies "$support"
if [ -z "$left$linked" ]; then echo "removed $label and the Keep Warm copies"; else
  echo "removed $label"
  [ -z "$left" ] || echo "couldn't delete all the Keep Warm copies, so $support/copies stays: delete it yourself to finish"
fi

# purge_folder <folder> <function>: has the function delete what the connector keeps in the folder,
# or in the one it leads to, then removes that folder if it's empty, and the link.
stays=
purge_folder() {
  local to via=
  [ -e "$1" ] || [ -L "$1" ] || return 0
  [ ! -L "$1" ] || via=", which $1 leads to"
  if ! to="$(cd "$1/" 2>/dev/null && pwd -P)"; then
    stays=1
    [ -z "$via" ] || to="$(readlink "$1")"
    echo "couldn't open ${to:-$1}$via, so nothing in it was deleted. It may still hold your access token and your apps' logins."
  else
    echo "deleting what the connector keeps in $to$via"
    left='' linked=''
    "$2" "$to"
    rmdir "$to" 2>/dev/null || true
    if [ -n "$left" ]; then
      stays=1
      echo "couldn't delete all of it, so $to stays. It may still hold your access token and your apps' logins."
    elif [ -n "$linked" ]; then
      stays=1 # with the link in it, named above
    elif [ -n "$(ls -A "$to" 2>/dev/null)" ]; then
      echo "other files stay in $to: the connector didn't write them"
    fi
  fi
  [ ! -L "$1" ] || rm -f "$1"
}

if [ "${1:-}" = "--purge" ]; then
  purge_folder "$support" delete_state
  purge_folder "$config" delete_config
  # The logs name guests, devices and your login. On Linux they're in the state folder.
  if [ "$os" = Darwin ]; then
    logs="$HOME/Library/Logs"
    purge_folder "$logs/ovenlight" delete_app_logs
    rm -f "$logs/ovenlight.log" "$logs/ovenlight.log.1" "$logs/ovenlight.stderr.log"
  fi
  [ -z "$stays" ] || echo "deleted the connector's other data on this computer"
  [ -n "$stays" ] || echo "deleted node state, config, the stored API access token, guest records, Pilot Light's records (your phones' notification registrations), the feedback inbox, policy backups, the updater's record and settings, and logs"
else
  echo "kept on this computer, so a reinstall needs no new logins: your apps' Tailscale logins, the app list, the stored API access token, guest records, Pilot Light's records, the feedback inbox, policy backups, the updater's record and settings, and logs. to delete them too, $purge"
fi
echo "your tailnet is unchanged: your apps' nodes and any guests' devices stay there until you remove them in the Tailscale admin console (Machines)"
echo "If you have Pilot Light, uninstalling doesn't cancel it. Cancel it in the store you bought it from."
# An app removed there wouldn't come back by itself with a reinstall.
if [ "${1:-}" = "--purge" ]; then echo "To take the apps off your phone too, touch and hold each one and choose Remove App."; fi
