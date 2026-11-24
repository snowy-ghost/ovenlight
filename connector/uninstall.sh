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

os="$(uname -s)"
case "$os" in
Darwin)
  label=com.snowyghost.ovenlight.connector
  support="$HOME/Library/Application Support/ovenlight"
  # The agent's plist names no config, so it runs with the default under its home.
  data=("$support" "$HOME/.config/ovenlight" "$HOME/Library/Logs/ovenlight.log" "$HOME/Library/Logs/ovenlight.log.1"
    "$HOME/Library/Logs/ovenlight.stderr.log" "$HOME/Library/Logs/ovenlight")
  agent="$(launchctl print "gui/$(id -u)/$label" 2>/dev/null || true)"
  refuse_foreign "$(sed -n 's/^[[:space:]]*program = //p' <<<"$agent" | head -n 1)" "$(sed -n 's/^[[:space:]]*path = //p' <<<"$agent" | head -n 1)"
  stop_sleep_watch
  launchctl bootout "gui/$(id -u)/$label" 2>/dev/null || true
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
  data=("$support" "${config:-${XDG_CONFIG_HOME:-$HOME/.config}/ovenlight}") # the logs are in $support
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
  "$support/update-trial.json" "$support/ovenlight.sock" "$support/ovenlight.lock"
# The copies hold the apps' pages and data as each person saw them, and only a running
# connector ages them out. A reinstall needs none of them.
rm -rf "$support/copies"
echo "removed $label and the Keep Warm copies"

if [ "${1:-}" = "--purge" ]; then
  # The logs name guests, devices and your login.
  rm -rf "${data[@]}"
  echo "deleted node state, config, the stored API access token, guest records, Pilot Light's records (your phones' notification registrations), the feedback inbox, policy backups, the updater's record and settings, and logs"
else
  echo "kept on this computer, so a reinstall needs no new logins: your apps' Tailscale logins, the app list, the stored API access token, guest records, Pilot Light's records, the feedback inbox, policy backups, the updater's record and settings, and logs. to delete them too, run this again with --purge"
fi
echo "your tailnet is unchanged: your apps' nodes and any guests' devices stay there until you remove them in the Tailscale admin console (Machines)"
