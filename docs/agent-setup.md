# Set up Ovenlight with a coding agent

These steps are for a coding agent (Claude Code, Codex or another) that a person has asked
to set up Ovenlight. Ovenlight opens web apps that run on the person's own computer on
their phone, through their own Tailscale network. Do only what the person's message agreed
to, and ask before any step that goes past it.

## 1. Install the connector

On a Mac or Linux:

```sh
curl -fsSL https://ovenlight.app/install.sh | sh
```

It checks the download's signature, installs `ovenlight` (on a Mac at
`~/Library/Application Support/ovenlight/bin/ovenlight`, on Linux at
`~/.local/state/ovenlight/bin/ovenlight`), keeps the connector running as a launchd agent
on a Mac or a systemd user service on Linux, and links `~/.local/bin/ovenlight`. In this
shell, run it as `~/.local/bin/ovenlight` until a new terminal has it on the PATH. On
Linux, if it prints a `sudo loginctl enable-linger` command, give it to the person to run.

On Windows, the install needs an administrator PowerShell, which you can't open. Give the
person [the Windows install](connector.md#install) to run, signed in as the account that
will own the apps.

## 2. Node, for the starter app

The starter app needs Node 22.13 or later. If `node --version` is older or missing:

- With Homebrew: `brew install node`.
- Otherwise, without sudo: download the current LTS `.tar.gz` for this system (not the
  `.tar.xz`, since a minimal Linux may have no `xz`) from
  https://nodejs.org/dist/latest-v24.x/, check it against `SHASUMS256.txt` there, unpack
  it under `~/.local/share`, link its `node`, `npm` and `npx` into `~/.local/bin`, and add
  `export PATH="$HOME/.local/bin:$PATH"` to `~/.zprofile` on a Mac or `~/.profile` on
  Linux. The connector starts apps with the login shell's PATH, which `~/.zshrc` and
  `~/.bashrc` don't set.

On Windows, ask the person to install Node's LTS from https://nodejs.org.

## 3. Connect the MCP server

With the connector's path from step 1:

- Claude Code: `claude mcp add --scope user ovenlight -- "<path>" mcp`. The plugin is the
  other way, which the person types: `/plugin marketplace add snowy-ghost/ovenlight`, then
  `/plugin install ovenlight@snowy-ghost`.
- Codex: `codex mcp add ovenlight -- "<path>" mcp`.

The tools appear in a new session. Until then, use the `ovenlight` command.

## 4. The starter app

```sh
ovenlight new "Family List" --dir ~/src
```

Publish it with the `ovenlight publish` line it prints, then run `ovenlight doctor` and
`ovenlight check family-list` and fix what they report. Read `ovenlight guide` before you
change the app.

## Steps only the person can do

Ask for each in plain words when it comes up, one at a time, with its link, and don't
work around them.

1. **Sign in to Tailscale.** Publishing prints a login link, and `ovenlight status` shows
   it again. The person opens it and signs in to Tailscale, or signs up there.
2. **Turn on HTTPS certificates.** When doctor reports no HTTPS certificate, the person
   turns on MagicDNS and HTTPS certificates at https://console.tailscale.com/admin/dns.
   The certificate comes within a minute, so check again.
3. **The phone.** The person installs Ovenlight from the App Store or Google Play
   (https://ovenlight.app shows both), chooses Use My Own Computers, taps Connect and
   signs in with the same Tailscale account. Family List then appears.

[Steps only the person can do](building-apps.md#steps-only-the-person-can-do) has the
ones that come later, such as sharing.

## When it's done

Tell the person that Family List opens in Ovenlight on their phone, that the computer must
stay on and awake for it to open ([what the computer needs](connector.md#what-the-computer-needs)),
and that they can ask you to build and publish their own apps the same way. To remove
everything on a Mac or Linux, run `~/ovenlight-connector/uninstall.sh --purge`. On Windows,
[Uninstall](connector.md#uninstall) has the steps.
