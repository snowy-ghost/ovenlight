#!/bin/bash
# Installs the Ovenlight connector and runs it in the background: a launchd agent
# (com.snowyghost.ovenlight.connector) on macOS, a systemd user service (ovenlight) on
# Linux. From a release, it installs the `ovenlight` binary next to this script; in the
# source tree, it builds one.
# Safe to run again: it rebuilds, reinstalls and restarts. Node state, the app list and
# the updater's state are kept.
set -euo pipefail

# The connector runs as you, so sudo would install it for root. On a Mac it runs in your
# login session, which root has none of.
if [ "$(id -u)" = 0 ] && { [ -n "${SUDO_USER:-}" ] || [ "$(uname -s)" = Darwin ]; }; then
  echo "install.sh: run it as your own user, without sudo: the connector runs as you" >&2
  exit 1
fi

here="$(cd "$(dirname "$0")" && pwd)"
link="$HOME/.local/bin/ovenlight"
os="$(uname -s)"
# The service's unit or plist names its paths as HOME (and on Linux the XDG folders) spell
# them, so a character that sed, systemd or the plist's XML reads as its own is refused
# before anything is written.
bad='[|&\\%$"<>]'
vars=HOME
if [ "$os" = Linux ]; then vars="HOME XDG_STATE_HOME XDG_CONFIG_HOME"; fi
for v in $vars; do
  case "${!v:-}" in
  *$bad* | *$'\n'*)
    echo "install.sh: $v holds one of | & \\ % \$ \" < > or a line break, which the connector's service can't name in its paths. This install changed nothing. Set $v to a folder without them and run it again." >&2
    exit 1
    ;;
  esac
done
# Printed for the reader, so ~ stays literal.
# shellcheck disable=SC2088
case "$os" in
Darwin)
  label=com.snowyghost.ovenlight.connector
  support="$HOME/Library/Application Support/ovenlight"
  plist="$HOME/Library/LaunchAgents/$label.plist"
  log="$HOME/Library/Logs/ovenlight.log"
  # launchd's standard output and error: what bypasses the log, such as a panic.
  stderr_log="$HOME/Library/Logs/ovenlight.stderr.log"
  domain="gui/$(id -u)"
  profile="~/.zshrc"
  ;;
Linux)
  label=ovenlight
  # The connector's own defaults. The service is given them explicitly, so it and your
  # shell agree even when the service manager's environment differs from your shell's.
  support="${XDG_STATE_HOME:-$HOME/.local/state}/ovenlight"
  config="${XDG_CONFIG_HOME:-$HOME/.config}/ovenlight/config.json"
  log="$support/ovenlight.log"
  profile="~/.profile or ~/.bashrc"
  if ! manager_env="$(systemctl --user show-environment 2>/dev/null)"; then
    cat >&2 <<'EOF'
install.sh runs the connector as a systemd user service, and can't reach your user's
systemd. Run it in a login of your own (a desktop or SSH login, not sudo or su), on a
Linux with systemd. On WSL, turn systemd on first: add [boot] systemd=true to
/etc/wsl.conf, then restart the distribution (wsl --terminate <name>).
EOF
    exit 1
  fi
  # Where your user's systemd looks for units, by its own environment, not this shell's.
  unit_config="$(sed -n 's/^XDG_CONFIG_HOME=//p' <<<"$manager_env")"
  unit="${unit_config:-$HOME/.config}/systemd/user/$label.service"
  ;;
*)
  echo "install.sh supports macOS and Linux; on Windows, use install.ps1" >&2
  exit 1
  ;;
esac
bin="$support/bin/ovenlight"
# ours reports whether a path names this install's binary, as spelled or through a link.
ours() { [ "$1" = "$bin" ] || [ "$1" -ef "$bin" ]; }

# The service is one per login, but the binary's place comes from HOME (and XDG_STATE_HOME
# on Linux). If the loaded one runs another binary (not this one by a path through a
# link), this install would stop that connector and leave it unable to start, so it
# changes nothing.
# The refusal prints the uninstall that works: uninstall.sh with what places the running
# binary, worked out from its path as uninstall.sh's refuse_foreign does, or, for a binary
# where no install puts it, the definition to remove.
# With no service loaded, launchctl print fails, which pipefail would turn into an exit.
if [ "$os" = Darwin ]; then
  agent="$(launchctl print "$domain/$label" 2>/dev/null || true)"
  running="$(sed -n 's/^[[:space:]]*program = //p' <<<"$agent" | head -n 1)"
else
  exec_start="$(systemctl --user show -p ExecStart --value "$label" 2>/dev/null || true)"
  running="$(sed -n 's/^{ path=\([^;]*[^; ]\) *;.*/\1/p' <<<"$exec_start" | head -n 1)"
fi
if [ -n "$running" ] && ! ours "$running"; then
  case "$os:$running" in
  Darwin:*"/Library/Application Support/ovenlight/bin/ovenlight") place="HOME=$(printf %q "${running%"/Library/Application Support/ovenlight/bin/ovenlight"}")" ;;
  Linux:*/.local/state/ovenlight/bin/ovenlight)
    place="HOME=$(printf %q "${running%/.local/state/ovenlight/bin/ovenlight}")${XDG_STATE_HOME:+ XDG_STATE_HOME=}${XDG_CONFIG_HOME:+ XDG_CONFIG_HOME=}" ;;
  Linux:*/ovenlight/bin/ovenlight) place="XDG_STATE_HOME=$(printf %q "${running%/ovenlight/bin/ovenlight}")" ;;
  *)
    if [ "$os" = Darwin ]; then
      definition="$(sed -n 's/^[[:space:]]*path = //p' <<<"$agent" | head -n 1)"
    else
      definition="$(systemctl --user show -p FragmentPath --value "$label" 2>/dev/null || true)"
    fi
    cat >&2 <<EOF
install.sh: the connector for this login already runs from $running, and this install
would replace it with $bin, so it changed nothing. No Ovenlight install puts the
connector there, so uninstall.sh can't remove that one. Stop that service and delete
the file that starts it${definition:+, $definition}, then run this install again.
EOF
    exit 1
    ;;
  esac
  cat >&2 <<EOF
install.sh: the connector for this login already runs from $running, and this install
would replace it with $bin, so it changed nothing. That happens when HOME
(or XDG_STATE_HOME on Linux) isn't what it was for the install that's running. To move
the connector, uninstall that one with this command, then run this install again:
  $place $(printf %q "$here/uninstall.sh")
EOF
  exit 1
fi

# A release ships the binary next to this script; the source tree has go.mod instead.
prebuilt="$here/ovenlight"
# go itself enforces go.mod's version, fetching a newer toolchain when it needs one.
if [ ! -f "$prebuilt" ] && ! command -v go >/dev/null; then
  echo "install.sh needs Go to build the connector: brew install go, your package manager's golang, or https://go.dev/dl/" >&2
  exit 1
fi

# The binary this installs, judged where it is: the release's own, or one built next to
# this script.
if [ -f "$prebuilt" ]; then
  new="$prebuilt"
  # A browser download leaves Gatekeeper's quarantine on everything unpacked from it, which
  # makes the connector's first start wait on an "Are you sure?" prompt. Running this script
  # already trusted the download.
  if [ "$os" = Darwin ]; then xattr -d com.apple.quarantine "$new" 2>/dev/null || true; fi
else
  echo "building $bin"
  new="$here/ovenlight.new"
  # The release's tags, from connector/build-tags.
  tags="$(cat "$here/build-tags")"
  (cd "$here" && go build -trimpath -tags "$tags" -o "$new" .)
fi
# A state folder this makes is yours alone, and made before the check, which then judges
# it as made: a new folder takes its parent's inheritable access list entries whatever
# its mode. One it finds is judged with nothing written into it.
[ -d "$support" ] || { mkdir -p "$support" && chmod 700 "$support"; }
# The binary judges the state folder as its start will. Over a folder it refuses, it exits
# 1 with the refusal on stderr: the connector couldn't start there, so the one installed
# and its service stay as they were, and so does a folder it found. Any other failure,
# such as a binary this computer can't run, carries on as it did before this check.
checked=0
"$new" __state-folder "$support" || checked=$?
if [ "$checked" -eq 1 ]; then
  [ "$new" = "$prebuilt" ] || rm -f "$new"
  echo "install.sh: nothing was installed, so any connector already here runs as before. Fix the folder as the line above says, then run this install again." >&2
  exit 1
fi

mkdir -p "$support/bin" "$(dirname "$log")"
# The logs name guests and devices; only you read them.
(umask 077 && touch "$log")
chmod 600 "$log"

if [ "$new" = "$prebuilt" ]; then
  echo "installing $bin"
  cp "$prebuilt" "$bin.new"
else
  mv "$new" "$bin.new"
fi
chmod 755 "$bin.new"
# An update's trial and the binary it would roll back to go first, so the connector this
# installs is never rolled back to it. update.json stays.
rm -f "$support/update-trial.json" "$bin.prev"
mv "$bin.new" "$bin"

tmp="$(mktemp)"
if [ "$os" = Linux ]; then
  mkdir -p "$(dirname "$unit")"
  sed -e "s|__BIN__|$bin|" -e "s|__LOG__|$log|" -e "s|__CONFIG__|$config|" -e "s|__STATE__|$support|" "$here/systemd/$label.service" > "$tmp"
  mv "$tmp" "$unit"
  systemctl --user daemon-reload
  systemctl --user enable --quiet "$label"
  # Starts a stopped service, and puts a running one on the new binary.
  systemctl --user restart "$label"
  # Linger starts your user's services at boot and keeps them running with nobody logged in.
  user="$(id -un)" starts="It starts by itself." login_only=""
  if [ "$(loginctl show-user "$user" -p Linger --value 2>/dev/null)" != yes ] && ! loginctl --no-ask-password enable-linger "$user" 2>/dev/null; then
    starts="It starts by itself when you sign in."
    login_only="It runs only while you're logged in. To keep it serving with nobody logged in, and after a restart, run: sudo loginctl enable-linger $user"
  fi
  echo "Ovenlight's connector is installed. $starts Log: $log (what bypasses it, such as a panic: journalctl --user -eu $label)"
  [ -z "$login_only" ] || echo "$login_only"
  if [ -n "${WSL_DISTRO_NAME:-}" ]; then
    echo "This is WSL, which Windows starts and stops, so the connector serves only while $WSL_DISTRO_NAME runs. To serve from startup with nobody signed in, install the Windows connector (install.ps1) instead."
  fi
else
  (umask 077 && touch "$stderr_log")
  chmod 600 "$stderr_log"
  mkdir -p "$(dirname "$plist")"
  sed -e "s|__BIN__|$bin|" -e "s|__LOG__|$log|" -e "s|__STDERR_LOG__|$stderr_log|" "$here/launchd/$label.plist" > "$tmp"
  plutil -lint "$tmp" >/dev/null

  if launchctl print "$domain/$label" >/dev/null 2>&1 && cmp -s "$tmp" "$plist"; then
    # Same agent definition: restart it on the new binary.
    rm "$tmp"
    launchctl kickstart -k "$domain/$label"
  else
    mv "$tmp" "$plist"
    launchctl bootout "$domain/$label" 2>/dev/null || true
    # bootstrap can fail for a moment right after bootout while launchd tears down, so only
    # the last try's error shows: launchctl's own says to try again as root.
    for attempt in 1 2 3 4 5; do
      err="$(launchctl bootstrap "$domain" "$plist" 2>&1)" && break
      if [ "$attempt" = 5 ]; then
        echo "$err" >&2
        cat >&2 <<'EOF'
launchctl bootstrap failed. The connector is a launchd agent of your login session, so it
runs only while you're logged in to this Mac's desktop: log in there (not only over SSH)
and run install.sh again. A Mac without a display needs automatic login (System Settings >
Users & Groups).
EOF
        exit 1
      fi
      sleep 1
    done
  fi
  echo "Ovenlight's connector is installed. It starts by itself when you sign in to this Mac. Log: $log"
fi

# Put `ovenlight` on PATH with a link in ~/.local/bin, never over a file this didn't make.
cmd="$(printf %q "$bin")"
if { [ ! -e "$link" ] && [ ! -L "$link" ]; } || ours "$(readlink "$link")"; then
  if mkdir -p "$(dirname "$link")" && ln -sfn "$bin" "$link"; then
    echo "linked $link"
  else
    echo "couldn't link $link; run ovenlight as $cmd"
  fi
  case ":$PATH:" in
  *":$HOME/.local/bin:"*) [ -L "$link" ] && cmd=ovenlight ;;
  *)
    # Printed for the reader to copy, so ~ and $HOME stay literal.
    # shellcheck disable=SC2088
    echo "~/.local/bin isn't on your PATH yet. Add this line to your shell profile ($profile), then open a new terminal window to run ovenlight (until then, it's ~/.local/bin/ovenlight):"
    # shellcheck disable=SC2016
    echo '  export PATH="$HOME/.local/bin:$PATH"'
    ;;
  esac
else
  echo "left $link alone (it isn't this install's link); run this one as $cmd"
fi
# Only a release updates itself, not a pre-release or a build from source (semver in
# update.go), and not while updates-off, which a reinstall keeps, is there.
if [[ "$("$bin" version 2>/dev/null || true)" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] &&
  [ ! -e "$support/updates-off" ] && [ ! -L "$support/updates-off" ]; then
  echo "the connector updates itself, at night, and sooner for a security fix. to turn that off: $cmd update off"
fi
echo "next, try a welcome app on your phone (it adds one device to your Tailscale network):"
echo "  $cmd welcome"
echo "or start your own app:"
echo "  $cmd new \"My App\" --dir ~/src"
echo "or, if this computer already runs a web app, put it on your phone (with its port in place of 3000, and a name you don't mind people seeing):"
echo "  $cmd publish --port 3000 --name \"My App\""
echo "  more on this: https://ovenlight.app/docs/apps-you-run"
