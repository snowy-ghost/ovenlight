---
name: ovenlight
description: Put a web app on someone's phone with Ovenlight, from their own computer, and share it with family or friends. Use when the person wants an app they made (or are about to make) on their phone, wants to share an app with their family, or is building or changing an app published with Ovenlight (the ovenlight connector, an app at a ts.net address, Ovenlight-User-Id headers, feedback from the Ovenlight app).
---

# Ovenlight

Ovenlight opens web apps that run on the person's computer, full screen on their phone.
The `ovenlight` connector on that computer publishes each app and tells it who is calling.

1. **Read the guide before building or changing anything.** Call the `guide` tool of the
   `ovenlight` MCP server, or run `ovenlight guide`. It matches the installed connector.
   Follow it over anything here.
2. **If the person sends apps to an always-on computer** (their notes or instructions name
   one, such as `oven`, reached with `ssh`), build on this computer and publish there, not
   here: read the guide with `ssh <user>@oven '~/.local/bin/ovenlight guide'` (quoted, so
   `~` is the server's), start a new app there with
   `ssh <user>@oven '~/.local/bin/ovenlight new "<App Name>" --dir ~/apps'` and copy it
   here, and send each app the way their note says (on Windows, where Git Bash has no
   rsync, in the tar forms it points to), never copying over the server's data. Keep
   everything people add, the database included, in the app's top-level `data` folder,
   which the copy leaves out. The connector's commands run there as
   `~/.local/bin/ovenlight` inside single quotes, over `ssh`. If an ssh command hangs, or
   prints that Tailscale SSH requires an additional check, give the person the link it
   printed (or ask them to run `ssh <user>@oven true` in their own terminal and open its
   link), then try again.
3. **If the connector isn't installed** (the MCP tools don't answer, and there's no
   `~/Library/Application Support/ovenlight/bin/ovenlight` on a Mac,
   `%LOCALAPPDATA%\ovenlight\bin\ovenlight.exe` on Windows, or
   `~/.local/state/ovenlight/bin/ovenlight` on Linux, with `$XDG_STATE_HOME` in place of
   `~/.local/state` when that's set), tell the person what Ovenlight needs, in plain
   words: a computer that stays on and awake (a laptop needs one setting to stay awake
   with its lid closed), a Tailscale account (the computer doesn't need the Tailscale
   app) and the Ovenlight app on their phone. The people they share with only install
   Ovenlight on their phone. With their OK, set it up by following
   https://ovenlight.app/docs/agent-setup.md, which says what you run and which steps are
   only theirs. If it is installed but not running, the person starts it with the command
   `ovenlight status` gives. A command that says it isn't allowed to reach the connector
   met your sandbox, not a stopped connector: run it outside the sandbox, as in step 4.
   Don't run `ovenlight run` yourself.
4. **Use the tools for the loop**: publish, restart the app after changing the server,
   check it, read its logs, and read the feedback the person sends from their phone. The
   command that keeps the app running is set only in a terminal: with a shell, publish
   with `ovenlight publish --port <n> --name "<Name>" --run '<command>' --dir '<folder>'`
   (for an app already published, `ovenlight publish --slug <slug> --dir '<folder>' --run '<command>'`),
   where the person approves it, after stopping any copy you started by its process ID
   (never `pkill` by name); without one, publish with the `publish` tool and ask the
   person to stop their own copy and run the `--slug` command from the app's folder. A
   new app starts from `ovenlight new "<App Name>" --dir ~/src`, also in a shell. If you
   can't edit files (only the MCP tools work), tell the person to build the app with a
   coding agent that can, Claude Code for example, and publish it from there. When you
   give the person an app's address, tell them it opens in Ovenlight on their phone, and
   in a browser only on a device running the Tailscale app signed in to their own
   Tailscale account. Without the MCP server, the other tools are commands in the shell:
   `ovenlight status --json`, `ovenlight doctor --json`, `ovenlight check <slug> --json`,
   `ovenlight logs <slug>`, `ovenlight restart <slug>` and
   `ovenlight feedback --app <slug> --json`, with the connector's full path from step 3
   when `ovenlight` isn't on the PATH. When your shell runs commands in a sandbox, as
   Codex does unless the person changes it, run the `ovenlight` commands outside it, with
   the person's approval: inside it they can't reach the connector.
5. **The build ends with the share.** Once the app opens on the person's phone, ask who
   it's for. When it's for someone else, give the person the one step, in plain words: run
   `ovenlight share <slug>` in their own terminal and answer its questions. The first
   time, it asks for a Tailscale API access token, which they paste there, never to you.
   Before connector 1.2.0 (`ovenlight version` shows it), `share` sets nothing up and
   needs `--to`: they store the token with `ovenlight auth set`, run
   `ovenlight publish --slug <slug> --shareable`, then
   `ovenlight share <slug> --to "<Name>"`. Once the app is shareable, they can also touch
   and hold it in Ovenlight and choose Share. Ovenlight gives you no tool to share an app
   or let anyone in, so leave this to them.
6. **The connector updates itself.** When `status` shows a failed update, tell the
   person what failed, in plain words. With updates on, it tries again the next night, and
   a release waiting its turn needs nothing from either of you. When `doctor`'s `update`
   check gives a fix, pass it on. For a release to install by hand, give the person the
   link to the verified steps, never a bare download: those at
   https://github.com/snowy-ghost/ovenlight/blob/master/docs/connector.md#check-a-download-first
   for the latest, including one an older connector's `doctor` names with a download
   link, and those at
   https://github.com/snowy-ghost/ovenlight/blob/master/docs/connector.md#install-a-release-by-hand
   for an older one. With the steps for the latest, pass on the serial `status` shows
   (`update.serial`): the index they fetch must have one at least as high.
