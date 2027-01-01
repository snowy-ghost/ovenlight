# The connector

The connector, the `ovenlight` command, runs on the computer with your apps. It publishes
each app as its own node (a device in your tailnet) with HTTPS, and manages guests.
[Support's setup steps](https://ovenlight.app/support#own-computer) are the short
version. This page has the full one, from installing to uninstalling, then
[Troubleshooting](#troubleshooting), [every command](#commands), and for reference,
[installing by hand](#install-by-hand) and [what it installs](#what-it-installs).

This page describes connector 1.2.1, and `ovenlight version` shows yours. Before 1.2.0
there's no `welcome`, `notify` or `pilot-light`, no Keep Warm, no `share --group`,
`guests --move` or `new --slug`, and sharing starts differently
([Share an app](#share-an-app)).

## What the computer needs

The computer must stay on and awake while anyone uses your apps. A laptop can keep
serving with its lid closed once you change one setting
([how](#a-laptop-with-its-lid-closed)). It must be one of these:

- **A Mac with macOS 13 or later**, logged in to its desktop and kept awake: in System
  Settings, under Energy (Battery, Options on a laptop), turn on Prevent automatic
  sleeping when the display is off. The connector runs only while you're logged in, so a
  Mac without a display needs automatic login (Users & Groups, Automatically log in as).
  FileVault turns automatic login off, so after any restart, such as a power cut or a
  macOS update, the connector waits until someone logs in at the Mac. `ovenlight doctor`
  checks that the Mac won't sleep.
- **A Linux computer with systemd**, such as Ubuntu. The connector is a systemd user
  service, and with linger on, it runs from startup with nobody logged in. `install.sh`
  turns linger on, or prints the `sudo` command for it when it can't. The computer must
  not suspend ([how](#a-laptop-with-its-lid-closed)).
- **A Windows 11 PC** that never sleeps: in Settings, under System > Power (Power &
  battery on a laptop), set sleep to Never, which `ovenlight doctor` checks. The
  connector runs as you from startup, with nobody signed in. On a work or school account
  (Microsoft Entra ID) or a domain account, it runs only while you're signed in.

You also need a Tailscale account, with HTTPS certificates on for your tailnet. The first
app you publish gives you a link that turns them on, if they aren't on yet, and
`ovenlight doctor` checks them. The computer doesn't need the Tailscale app. Tailscale's
free Personal plan is for non-commercial use, so a business needs one of
[Tailscale's paid plans](https://tailscale.com/pricing). The people you share with only
install Ovenlight on their phone.

### A laptop with its lid closed

Closing a laptop's lid puts it to sleep and takes your apps offline, until you change one
setting. Then it stays fully awake with the lid closed, so keep it plugged in, and never
put it in a bag while it's on, where it can overheat. `ovenlight doctor` says so while
closing the lid would still put the computer to sleep (on Windows and Linux, from 1.2.1).

- **On a Mac,** turn off sleep in Terminal:

  ```sh
  sudo pmset -a disablesleep 1
  ```

  The Mac then never sleeps, lid open or closed, even on battery. The same command with
  `0` in place of `1` turns sleep back on. On an Apple Silicon laptop, the Amphetamine
  app's Power Protect add-on can turn this setting on for a session and off again when it
  ends.
- **On Windows 11,** set what closing the lid does to Do nothing when plugged in. It's in
  Control Panel, under Power Options > Choose what closing the lid does, and on Windows
  11 24H2 or later also in Settings, under System > Power & battery.
- **On Linux,** the commands under
  [A computer you have](always-on.md#a-computer-you-have) turn suspend off, so the
  computer stays awake, lid open or closed.

## Install

On a Mac or Linux, in a terminal:

```sh
curl -fsSL https://ovenlight.app/install.sh | sh
```

On Windows, sign in as the account that will own the apps, which must be an
administrator: elevating with another account's password installs the connector for that
account. Open PowerShell with Run as administrator and run:

```powershell
irm https://ovenlight.app/install.ps1 | iex
```

Never used a terminal? [Here's how to open one](#open-a-terminal).

The script checks the download before it installs anything, and stops with nothing
installed if a check fails ([Read the script first](#read-the-script-first) has what it
checks and changes). [Install by hand](#install-by-hand) covers checking a download
yourself, installing without the script and building from source.

### Open a terminal

The command goes in a terminal, a window where you type commands:

- **Mac:** press Command-Space, type `Terminal` and press Return.
- **Linux:** on Ubuntu, press Ctrl-Alt-T. Elsewhere, open Terminal from your apps. If the
  command then says `curl` isn't found, install it with `sudo apt install curl` (or your
  system's package manager) and run the command again.
- **Windows:** open Start and type `PowerShell`. For the install, choose Run as
  administrator, and choose Yes when Windows asks. Other steps on this page say when they
  need an administrator PowerShell.

Copy the command, paste it into the terminal (Command-V on a Mac, Ctrl-Shift-V on Linux,
Ctrl-V on Windows) and press Return (Enter on a PC). The script says what it does as it
goes. When it's done, open a new terminal window for the next steps it lists.

### Let your coding agent do it

Claude Code or Codex can set up Ovenlight for you and put a web app from your computer on
your phone, or a welcome app to start with. Open your agent on the computer that will run
your apps. In Codex, first choose Ask for approval or Approve for me in `/permissions`,
since it starts in a mode that can't reach the internet unless you open it in a project
folder you've trusted. Then paste in this prompt:

```text
Set up Ovenlight on this computer and put a web app on my phone,
following https://ovenlight.app/docs/agent-setup.md. Ovenlight opens web
apps that run on my own computer in the Ovenlight app on my phone,
through my own Tailscale network.

You have my OK to:
- install the Ovenlight connector with
  `curl -fsSL https://ovenlight.app/install.sh | sh`, which keeps it
  running in the background and, if my PATH doesn't have ~/.local/bin
  yet, adds it in my shell profile
- add Ovenlight's GitHub marketplace, its plugin and the connector's
  MCP server to your settings for every folder
- look for web apps already running on this computer, and publish the
  one I pick when you ask me, and no other
- if I pick none, run `ovenlight welcome`, which adds one device to my
  Tailscale network and puts a ready-made Welcome app on my phone
- if I ask for a new app of my own, create it from Ovenlight's starter
  in ~/src and publish it
- install Node without sudo if that new app needs it, adding
  ~/.local/bin to my login shell's profile too

Some steps only I can do, so ask me for each one when it comes up:
signing in to Tailscale and agreeing to turn on HTTPS at the links
you're given, installing Ovenlight on my phone and signing in there,
and any other step the page leaves to me.

If you can't reach the internet, ask me to change your permissions so
you can (in Codex, that's Ask for approval in /permissions), then
continue.
```

On Windows, it asks you to run [the Windows install](#install) in an administrator
PowerShell instead, and, for a new app, to install Node if yours is missing or too old.
[Set up Ovenlight with a coding agent](agent-setup.md) is the page it follows.

### Read the script first

To read the script before it runs, save a copy, read it, and run that copy. On a Mac or
Linux, `curl -fsSLO https://ovenlight.app/install.sh` saves it and `sh install.sh` runs
it. On Windows, in an administrator PowerShell,
`irm https://ovenlight.app/install.ps1 -OutFile $HOME\install.ps1` saves it and
`powershell -ExecutionPolicy Bypass -File $HOME\install.ps1` runs it. Reading it at its
address in a browser isn't the same: the site could send your terminal another one.

The script takes the [verified steps](#check-a-download-first) for you, all but comparing
the index's serial with the one your connector holds. Then it unpacks the archive, into
`~/ovenlight-connector` on a Mac or Linux and into a temporary folder it deletes
afterwards on Windows, and runs its install script. On Windows, it then copies the
release's license notices beside the connector, in `%LOCALAPPDATA%\ovenlight\bin`. On a
Mac or Linux, when `~/.local/bin` isn't on your `PATH`, it adds the line that puts it
there to your zsh or bash profile and names the file, or prints the line for another
shell. Running it again installs the latest release over yours, keeping your apps, node
state and update settings.

Checking the signature needs an `ssh-keygen` that can read the release key: macOS 14 or
later, or OpenSSH 8.2 or later on Linux and 8.9 or later on Windows. Without one, the
script says so. On a Mac it then installs nothing: [install by hand](#install-by-hand)
instead. On Linux it installs nothing: [check a download by hand](#check-a-download-first)
instead. On Windows it checks the download against the
index alone, trusting HTTPS as installing by hand without the check does, and that Snowy
Ghost LLC signed `ovenlight.exe`, `install.ps1` and `uninstall.ps1`.
[What it trusts](security.md#what-it-trusts) has the rest.

## Publish an app

Run your app on the computer with the connector. It must serve plain HTTP on `127.0.0.1`,
and serve static files only from a public folder, never from the project's folder with
its data and code. Give it a port nothing else uses (on a Mac, avoid 5000 and 7000, where
AirPlay Receiver listens). No app yet? `ovenlight new "Family List" --dir ~/src` makes a
starter app that suits Ovenlight and says how to publish it.

Choose a name you don't mind people seeing: once the app has its HTTPS certificate,
public Certificate Transparency logs list its full address, which includes your tailnet's
name. Then:

```sh
ovenlight publish --port 4317 --name "Recipe Box"
```

Recipe Box becomes its own node, at `https://recipe-box.<your-tailnet>.ts.net/`. The
hostname comes from the name, and `--slug` chooses another. For each new app, `publish`
prints a login link: open it and sign in with your Tailscale account. If your tailnet
doesn't have HTTPS certificates on yet, `publish` then gives a second link, to
Tailscale's "Start using Serve" page, and opens it in your browser when it can. Agree
there to HTTPS certificates, the part Ovenlight needs. The page also offers Tailscale
Funnel, which starts on. Ovenlight never uses it, so you can turn it off, and your apps
stay off the public internet either way. If no link comes and `doctor` reports no
certificate, turn on MagicDNS and HTTPS certificates in the admin console, under
[DNS](https://console.tailscale.com/admin/dns). The node then gets its HTTPS certificate,
which can take up to a minute the first time (`publish` waits for it when the node is
already signed in), and the connector renews it before it runs out.

With connector 1.2.0 or later, run `ovenlight welcome` to see it work before you build
anything. It publishes Welcome,
a one-page app built into the connector, with the same login link, and on your phone it
greets you by name. It adds one device to your tailnet.
`ovenlight unpublish ovenlight-welcome` stops it and leaves that device in the tailnet,
offline, until you remove it in the admin console (Machines).

An app's sign-in expires on your tailnet's key expiry schedule (180 days by default), and
`status` and `doctor` warn 30 days ahead. Once it has expired, `status` shows a new login
link within a few minutes. If you removed an app's device in the admin console, restart the
connector first ([Start and stop](#start-and-stop)): only then does `status` show the link.
A stored API access token ([Share an app](#share-an-app)) turns key expiry off and lets
later apps sign in as you without the browser (the first still needs its login link).

These commands help along the way, and [Commands](#commands) lists every one:

- `ovenlight status`: apps, node state, URL, owner, whether each app answers, any login
  link, and whether this computer has lost its connection to Tailscale.
- `ovenlight doctor`: checks, each with its fix. It exits 1 on any failure.
- `ovenlight check recipe-box`: how the app will look and work on the phone, with fixes.
- `ovenlight unpublish recipe-box`: stops serving it (see [Unpublish](#unpublish)).

### Open it on your phone

On your phone, open Ovenlight, tap Connect My Computer (Use My Own Computers in Ovenlight
before 1.1.0), and sign in with the same Tailscale account. If you've already joined
someone else's app, choose Use My Own Computers in Settings, under the More button, then
tap Connect and sign in. If your tailnet has device approval on, approve the phone in the
admin console. An app you signed in with a login link waits there for approval too,
listed by its slug. Ovenlight then finds your published apps by itself. Add App, under
the More button, also takes an app's address, but only one on your own tailnet; apps on
other people's computers come by invite.

### Keep Warm

Ovenlight 1.1.0 or later keeps a copy of each of your apps on your phone, and opens it,
read-only, while this computer is asleep or offline. That needs connector 1.2.0 or
later, which arrives by
itself while [updates](#update) are on. The copy holds the pages and data you opened, as
the app answered them for you. [app-contract.md](app-contract.md#keep-warm-copies) says
what goes in it, and `--keep-warm` says whose phones keep one:

```sh
ovenlight publish --slug recipe-box --keep-warm everyone
```

- `owner`: yours, the default. A person you invite by name while Pilot Light is on can
  still open a starter copy until they join (not through a group link), as
  [Starter copies](security.md#in-the-mailbox) describes.
- `everyone`: your guests' too, each with their own view. Only a terminal can set it.
  `publish --shareable` asks when it makes an app shareable, and `share` names this
  command when it does.
- `off`: none.

Each app also has a limit on how long a phone keeps its copy: 30 days, or as few as 2 if
you choose. Every new copy starts the days again. A phone gets one each time it reaches
the app, and with Pilot Light usually at least daily while your computer is awake and the
app answers, so the days run out on a phone that has gone that long without one:

```sh
ovenlight publish --slug recipe-box --keep-warm-days 7
```

Publishing again without it keeps the limit, and `--keep-warm-days 30` sets the default
back. Only a terminal can lengthen it unless Keep Warm is `off`, since guests' phones keep
copies under `owner` too: the starter copy each personal invite leaves while Pilot Light
is active. A phone takes a new limit with its next copy, and until then keeps the one its
current copy came with.

`status` shows any app that isn't on the default setting or limit, and `share` says with
each invite whose phones keep a copy. `check` warns, and says why, when no phone can keep
a copy of the app's start page ([app-contract.md](app-contract.md#keep-warm-copies) lists
what a copy never keeps), and when the app has its own login: Keep Warm keeps no copy
while the app's start page answers 401 or leads to a page that asks for a password. The
connector keeps each person's copy, and the paths they used, in the `copies` folder of its
state directory. It deletes both when the person is removed, when the setting no longer
covers them, when you unpublish the app, or when you uninstall the connector (see
[Uninstall](#uninstall)). A
copy also goes once it's 30 days old, a path once the person hasn't used it for 30 days,
and both once the person hasn't opened the app for 30 days. Each phone keeps its copy,
yours as well as a guest's, until Ovenlight there next goes online and learns of it, and
never past the limit that copy came with, by that phone's own clock
([security.md](security.md#keep-warm)). So a guest you remove while their phone is
offline can keep their copy that long, and shortening the limit first doesn't change
that.

### Keep an app running

An app started in a terminal stops with that terminal, and doesn't come back after a
restart. To have the connector run it instead, stop your copy (Ctrl-C in its terminal,
never `pkill` by name) and, in the app's folder, give `publish` the command that starts
it:

```sh
ovenlight publish --port 4317 --name "Recipe Box" --run 'npm start'
```

`ovenlight logs recipe-box -f` follows its output (`-n <lines>` shows more of it), and
`ovenlight restart recipe-box` stops the command and starts it again.

The connector runs the command in the app's folder, with `PORT` set to the app's port and
`HOST` to `127.0.0.1`. That folder is the one `--dir` names. Without `--dir`, an app
given a command when it has none (a new app, or one after `--run=`) takes the current
directory, and keeps it until `--dir` changes it. Keep projects out of `/tmp`, which a
restart empties, and out of Desktop, Documents, Downloads, iCloud Drive, cloud storage
folders and external drives: macOS asks on the Mac's screen before the connector may use
those, and the app waits until you click Allow. An app kept elsewhere that uses an
external drive while it runs gets the same question, so publish it and open it once while
you're at the Mac. On Windows, keep projects in a folder on the PC's own drive, such as
`~\src`, not in OneDrive or in a network or WSL folder, even one with a letter of its own.

A project's own tools aren't on the command's `PATH`: run them through `npx` (`npx vite`)
or an npm script, and a Python virtual environment's tools by path (`.venv/bin/uvicorn`,
or `.venv\Scripts\uvicorn` on Windows) or through `uv run`.

On macOS and Linux, the command runs with `/bin/sh` in your login shell's environment,
without what only a terminal's shell sets up, plus `~/.local/bin` at the end of its
`PATH` when that folder exists. So a tool set up only in `~/.zshrc` or `~/.bashrc` (nvm,
pyenv) isn't found, and `ovenlight logs <slug>` says command not found. Put its directory
first on `PATH` in the command, such as `--run 'PATH=/path/to/node/bin:$PATH npm start'`,
with the directory from `command -v node`. A variable exported only in those files is
missing too, and nothing warns about it: keep settings the app needs in a file in its
folder, outside the public one. On Windows, the command runs with `cmd`, without the
connector's administrator rights. [Keep it running](building-apps.md#keep-it-running) in
the building guide has the rest: quoting, virtual environments and Windows.

Whenever the command exits, the connector starts it again, waiting longer each time, up
to a minute, or up to as long as the app took to serve if that's longer. Once a run has
served on the app's port for a minute, the wait starts over. After a run that took long
and never served, such as a build that failed, it waits five times as long as the run, up
to 15 minutes, or up to 5 when something else answered on the port, such as a container
the command started. `ovenlight restart` starts it at once.

A command can also outlive its app, as `node --watch` does when the app crashes. Once the
app has served, the connector starts the command again after three minutes in which
nothing listened on the port and the command printed nothing.

Output goes to `<slug>.log` in `~/Library/Logs/ovenlight` on macOS, and in the `logs`
folder of the [state directory](#what-it-installs) on Linux and Windows. The connector
sets `PYTHONUNBUFFERED=1`, so a Python app's output gets there as it prints, and on
Windows `PYTHONIOENCODING=:backslashreplace`, unless your own environment sets them.
`status` shows whether the command runs, and names a folder that has moved. Publishing
the app again keeps the command and folder, and leaves a running copy running, so use
`ovenlight restart` for new code. `--run=` or `unpublish` stops running it.

### Unpublish

`unpublish` stops serving an app. Its node stays in your tailnet, offline, so publishing
it again needs no new login. A shareable app's node is deleted instead, and its guests
are removed, so each needs a new invite to open it again ([Share an app](#share-an-app)).
With Ovenlight 1.1.0 or later, an app that wasn't shareable leaves your phone, with
everything it stored there and its copy, once Ovenlight on it next hears from the
computer through another of its apps (usually when you next open Ovenlight), and
Ovenlight says so. On an earlier version, it stays until you remove it: touch and hold
it, then choose Remove App. Publishing it again brings the app back, but not what it
stored on the phone. To forget its node, delete it in the admin console (Machines) only
after the app has left your phone: deleted first, the app stays on your phone until you
remove it. A shareable app stays on your phone once its node is deleted, since the phone
then can't tell it from an app that moved to another computer. So does the computer's
only app, with nothing left to tell the phone. Remove either yourself: touch and hold it,
then choose Remove App. If you're moving the app to another computer, see
[Move to a new computer](#move-to-a-new-computer). Its copy still goes as
[Keep Warm](#keep-warm) says, and with Pilot Light the removal reaches the phone through our
servers and deletes the copy. An app you added by its address with Ovenlight 1.1.0 or
later also stays until you remove it, and one you removed doesn't come back on its own,
even when you publish it again: add it with Add App, under the More button.

## Connect a coding agent

The connector is also an MCP server, `ovenlight mcp`, which speaks over stdio. Through
it, your coding agent (Claude Code, Codex and others that support local MCP servers)
reads the building guide, publishes your app, checks it, restarts it, and reads its logs
and the feedback people send. [Install the connector](#install) first, then connect the
agent on the same computer. If you build on your laptop and run your apps on a Linux
server of your own, [set up the server](always-on.md#choose-your-setup) and give your
agent the note in
[Let your agent send your apps](always-on.md#let-your-agent-send-your-apps) instead.

In Claude Code, install Ovenlight's plugin from Claude's plugin directory. It adds the MCP
server and a skill that reads the guide whenever you ask to put an app on your phone. The
plugin needs git. On a Mac, `xcode-select --install` adds it. On Linux, install it with
your package manager, and on Windows, get it from https://git-scm.com. If you already have
the plugin, whether your coding agent added it, you added it on claude.ai or you installed
it from our GitHub marketplace, skip the install command. Otherwise, in a terminal, run:

```sh
claude plugin install ovenlight@anthropic-plugin-directory
```

If Claude Code can't find the plugin there, or there's no `claude` command, type
`/plugin marketplace add snowy-ghost/ovenlight` in Claude Code, then
`/plugin install ovenlight@snowy-ghost`. In the Claude desktop app's Code tab, `/plugin`
says where to add plugins. Either way, once the plugin is installed, run
`claude mcp remove ovenlight` if you added its MCP server by hand before, so Claude Code
doesn't run two. Then start a new Claude Code session.

Added on claude.ai, the plugin updates in the background when Claude Code starts, if
you're signed in with that account (Claude Code 2.1.273 or later). Otherwise,
`claude plugin list` shows which copy you have, and one of these brings a newer one:

- `ovenlight@anthropic-plugin-directory`: run
  `claude plugin update ovenlight@anthropic-plugin-directory`.
- `ovenlight@snowy-ghost`: run `claude plugin update ovenlight@snowy-ghost`.

The newer one takes effect when Claude Code next starts.

If you install the connector on this computer after the plugin, reconnect Ovenlight's
server in `/mcp`.

In Codex, Ovenlight's plugin adds the same skill, which runs the connector's commands in
your shell. In a terminal, run:

```sh
codex plugin marketplace add snowy-ghost/ovenlight
codex plugin add ovenlight@snowy-ghost
```

Later, `codex plugin marketplace upgrade snowy-ghost` brings a newer plugin.

To give Codex the MCP server too, on a Mac:

```sh
codex mcp add ovenlight -- \
  ~/Library/Application\ Support/ovenlight/bin/ovenlight mcp
```

On Linux, the path is `~/.local/state/ovenlight/bin/ovenlight` (under `$XDG_STATE_HOME`
when that's set). On Windows, in PowerShell:

```powershell
codex mcp add ovenlight -- "$env:LOCALAPPDATA\ovenlight\bin\ovenlight.exe" mcp
```

To add only the MCP server to Claude Code, without the plugin's skill, on a Mac (on
Linux, with the path above):

```sh
claude mcp add --scope user ovenlight -- \
  ~/Library/Application\ Support/ovenlight/bin/ovenlight mcp
```

On Windows, in PowerShell:

```powershell
claude mcp add --scope user ovenlight -- "$env:LOCALAPPDATA\ovenlight\bin\ovenlight.exe" mcp
```

For another agent, add a local MCP server whose command is the connector's binary and
whose one argument is `mcp`. Write the binary's path out in full, with no `~` or
`%LOCALAPPDATA%`, such as
`/Users/you/Library/Application Support/ovenlight/bin/ovenlight` on a Mac
([What it installs](#what-it-installs) has the path on each system).

Then ask your agent to put your app on your phone. It publishes and checks the app, and
asks you for what only you can do, such as signing in to Tailscale and connecting your
phone.

### The MCP tools

| Tool | Arguments | What it does |
|---|---|---|
| `guide` | none | The building guide, as `ovenlight guide` prints it |
| `status` | none | Your apps, their addresses, whether each answers, sharing, feedback, updates, Keep Warm and Pilot Light, as `ovenlight status --json` shows them, except who waited for this computer to accept their invite, and when |
| `doctor` | none | The checks `ovenlight doctor` runs, each problem with its fix |
| `check_app` | `slug` | The checks `ovenlight check` runs: how one app will look and work on the phone |
| `publish` | `name`, with `port` for a new app, and an existing app's `slug` to update it or change its name | Publishes an app or updates one, keeping the command the connector runs for it |
| `unpublish` | `slug` | Stops serving an app that isn't shareable, and stops its command |
| `restart_app` | `slug` | Restarts an app the connector runs, then lists the checks that fail or warn once it's back |
| `logs` | `slug`, and `lines` (100 unless you say, up to 1000) | The last lines of an app's output, for an app the connector runs |
| `feedback_list` | `app` (a slug) and `limit` (20 unless you say, up to 200), both optional | The notes and screenshots people sent from Ovenlight, newest first, each screenshot as the path of a PNG on the computer |

The MCP server has no tool to share an app or invite anyone, or to set the command that
runs an app. An agent with a shell sets an app's command with
`ovenlight publish --slug <slug> --dir '<folder>' --run '<command>'`, which you approve.
Once the app is shareable, you change its command yourself, in a terminal.
[The MCP server](security.md#the-mcp-server) lists what else takes a terminal, and why.

An agent with a shell can run the commands too. `ovenlight doctor --json` and
`ovenlight check <slug> --json` print an object with `ok`, false when a check fails, and
a list of `checks`. Each check has an `id`, the `app` it's about when there is one, a
`status` of `ok`, `warn` or `fail`, and a `message`. Most problems also have a `fix` and
an `actor`, which says who applies it: `agent` or `person`. A fix the person makes on a
web page, such as the Tailscale admin console, comes with its `url`. A sign-in to
Tailscale doesn't: its fix says to run `ovenlight status` in a terminal, which shows the
link. Both commands exit 1 when a check fails. Like the other answers an agent reads,
they fence what the app served in `<untrusted-...>` tags wherever a message quotes it,
such as a status line, a path or the viewport. `doctor` fences Tailscale logins other
than yours the same way. A notice on stderr names the tag whenever they fence anything,
so stdout stays the JSON object.

## Share an app

Your friend needs only Ovenlight. Their phone joins your tailnet as a guest device that
can reach only the apps you invited them to, and none of your other devices.

Sharing uses tagged devices, which Tailscale's plans count: each shareable app is one,
and so is each guest's phone, however many of your apps it holds. Three shared apps and
ten guests use 13, for example. [Tailscale's pricing](https://tailscale.com/pricing) says
how many each plan includes. Removing a guest from all your apps deletes their device, so
it stops counting. `ovenlight guests` says how many tagged
devices your tailnet has and how many are Ovenlight's, and when each guest last opened
each app.

To invite someone, run this in your own terminal (it refuses to run without one, and no
MCP tool invites):

```sh
ovenlight share recipe-box --to "Sam"
```

Without `--to`, it asks who the invite is for. It prints a link, a QR code and a message
to send.

The first share sets sharing up, which takes an owner or admin of your Tailscale network.
With no API access token stored, it asks for one, and opens the Tailscale admin console's
[Settings, Keys](https://console.tailscale.com/admin/settings/keys) page in your browser
when it can: create one there and paste it, with input hidden. It stays stored for later
shares. Tokens expire after at most 90 days. From two weeks before, `ovenlight status`
and `ovenlight doctor` say how many days are left, and `ovenlight auth set` stores a new
one. An OAuth client can't take its place ([why](security.md#the-api-credential)).

Then, for an app that isn't shareable yet, it asks you to confirm the owner (on a tailnet
with several users, `--owner <login>` names you), shows the exact change it will make to
your tailnet policy, and changes nothing until you type `yes`. Only one connector per
tailnet can share apps, so it refuses while a node in the tailnet is tagged for an app
and isn't one of this connector's own, and says what to do.
[security.md](security.md#the-policy-change) explains what it changes and what it refuses
to touch. Before you share it, run `ovenlight check recipe-box` and fix what it reports.
From 1.2.1, `share` looks too. If the app shows its own files (such as `.env`) or a debug
page, or listens beyond `127.0.0.1`, `share` says so and makes the invite only when you
type `yes`. If the app doesn't answer, or fails another check while `share` sets it up,
`share` warns you and makes the invite all the same. Your guests' phones keep no copy of
the app until you choose [Keep Warm](#keep-warm)'s `everyone`, apart from the starter
copy an invite can carry while Pilot Light is on, and `share` names the command after the
invite. `ovenlight publish --slug recipe-box --shareable` makes an app shareable without
inviting anyone, and asks about guests' copies as it does.

Before connector 1.2.0, `share` sets nothing up and needs `--to`. Store the token with
`ovenlight auth set`, make the app shareable with
`ovenlight publish --slug recipe-box --shareable`, which confirms the owner and the policy
change as above, then run `ovenlight share recipe-box --to "Sam"`.

The other sharing commands:

- `ovenlight share garden-log --to "Sam" --existing`: the same Sam, for another app or
  another device.
- `ovenlight guests`: guests, the day each last opened each app, open invites, and group
  invites, with why when the connector canceled one itself.
- `ovenlight revoke Sam`: removes Sam from every app; add `--app <slug>` to remove just
  one.
- `ovenlight share --cancel <id>`: withdraws an invite that hasn't been used, or a review
  or group link with places left (devices that joined with it keep the app).
- `ovenlight share recipe-box --to "App Review" --review`: an invite for an app store's
  review, which lasts 90 days and works on up to 10 devices
  ([development.md](development.md#app-review-invites)).
- `ovenlight share recipe-box --group "Family chat"`: one link for a group chat, which
  works on up to 10 phones with Ovenlight 1.1.0 or later, for 3 days. Each person types
  their name as they join and becomes their own guest, under a name no one here goes by
  yet; a phone that already holds another of your apps joins as the person it belongs to.
  Anyone who sees the link can join until it's full, so cancel it once everyone's in.
  Removing someone who joined with it cancels it, and `revoke` says how to make a new one
  for whoever hasn't joined yet. If more strangers' phones join your tailnet with it than
  there's room for on it and on the app's open invites, the connector cancels it for you
  ([security.md](security.md#invites)).
- `ovenlight guests --move <device ID> --to "Annie"`: when an invite was opened on
  someone else's phone (a link for Eugene that Annie tapped first), puts that phone, with
  every app it holds, under someone new, or with `--existing` (or `--person <ID>`
  instead of `--to`) under someone you already share with. Apps then see it as that
  person. When it's the only phone Eugene ever had, moving it to someone new just renames
  him, and his open invites go to a new Eugene. A phone that joined through a review
  invite can't be moved.

Apart from review invites and group links, an invite works once and expires after 7 days.
Your friend's phone joins without waiting for your approval, even if your tailnet has
device approval on ([security.md](security.md#invites) says why). You can also share apps
and remove guests in Ovenlight on your phone: touch and hold one of your apps, or open
People & Sharing under the More button.

Revoking takes effect at once on the connector. As soon as the guest's phone notices it's
no longer in your tailnet, it removes the app and its data. If the guest still has
another of your apps, the phone stays in your tailnet and removes the revoked one about 3
minutes later.

With Send Feedback, in an app's menu, guests can send you a note and, unless they turn it
off, a screenshot of the page. `ovenlight feedback` lists what arrives, and so does
People & Sharing in Ovenlight; [security.md](security.md#feedback) has the limits.

Unpublishing a shareable app removes its guests, cancels its open invites, deletes its
node from the tailnet (so publishing it again logs in a new node, which serves the app's
existing HTTPS certificate) and offers to take its tags and guest rule out of your
policy. When any of that fails or has to wait, `unpublish` says what's left and what to
run, and [security.md](security.md#later-changes) has the details.

Renaming your tailnet changes every app's address. Guests' phones keep the old ones, so
every shared app stops opening live for them with nothing to say why. A phone that holds
a copy of one may open that copy instead, read-only and never updated, until the app's
Keep Warm limit runs out, since the app at its new address is never asked for it again.
Invites sent before the rename name the old addresses too, so send each guest a new one.
Your own phone adds each app at its new address, and its tiles for the old ones stop
opening live, so remove those.

### If your tailnet uses Tailnet Lock

With Tailnet Lock on, Tailscale lets a new device reach nothing until one of your signing
devices signs it. Ovenlight adds a few: each app's node when you first publish it (and
its new node when you make it shareable), your phone when you sign in, and each guest's
phone when it joins. Until it's signed, the [Machines
page](https://console.tailscale.com/admin/machines) of the admin console shows it as
Locked out. Select it there and sign it from one of your signing devices, or run its
`tailscale lock sign` command on a signing computer. Sign only devices you expect, such
as the phone of someone you just invited, since a device's name doesn't show whose it is.

`ovenlight publish`, `status` and `doctor` say when an app's node waits to be signed,
with the command that signs it. `status` and `doctor` also name the unsigned devices the
node can see, up to 10. Each device needs signing only once, not again when its key
renews. Ovenlight never signs a device for you and never uses pre-signed keys, which
Tailscale advises against because each one carries a signing key. Device approval doesn't
apply, since Tailscale doesn't allow both on one tailnet.

## Notifications

Your apps can notify the people who use them. Pilot Light, a subscription you buy in
Ovenlight 1.1.0 or later on your phone (Settings, Pilot Light), pays for the servers that
deliver each
notification and that tell your phone when this computer can't be reached. Like Keep
Warm, it needs connector 1.2.0 or later.

```sh
ovenlight notify recipe-box --to Sam --title "Soup's on" --body "Dinner at 7" --path /tonight
```

`--to` takes a guest's name or ID, or your login, and again for each other person.
`--everyone` is you and every guest. Right after the connector starts, a message for a
guest can take up to half a minute to answer, and stopping the command doesn't stop the
message, so wait for its answer rather than running it again. An app the connector runs
sends its own ([app-contract.md](app-contract.md#notifications)).

To hear from a script or an agent's hook on this computer, such as when a long build
finishes, send it to yourself with your Tailscale login, the one `ovenlight doctor` says
the apps are logged in as:

```sh
ovenlight notify recipe-box --to you@example.com --title "Build done" --body "All tests pass"
```

It shows on your phone under the app's name, and a tap opens that app (at `--path`, when
you give one). From a hook or a script, send it only to yourself, never `--everyone`,
which reaches every guest too. Like the rest, our servers deliver it with Pilot Light.

While Pilot Light is lapsed, our servers deliver none of this computer's notifications.
A lapse of more than about a day also reaches the phones: any phone that opens Ovenlight
with this computer reachable after that, a guest's included, gets this computer's
notifications (and on yours, the offline alert) again only once Ovenlight opens on it
with this computer reachable after Pilot Light is back.

A phone of yours that you delete from the tailnet, such as a lost one, stops getting this
computer's notifications, alerts and copies within about 6 minutes while any of this
computer's apps is connected to your tailnet. With an API access token stored
([Share an app](#share-an-app)), that can also happen when none is.

### The offline alert

```sh
ovenlight pilot-light
```

says whether Pilot Light covers this computer. While it does and the offline alert is on,
the connector checks in with Pilot Light's relay every five minutes, and when two
check-ins go missing (the computer asleep or offline, or every app signed out: its
sign-in expired, or it lost its login or its device approval), your phone gets an alert.
An app still waiting for its first approval counts as signed out after the connector
restarts, since its saved login can't tell that wait from a lost approval. An app whose
node can't start counts as signed out too, so when no app here has a node that can start,
your phone gets the alert. The alert watches the apps' nodes, not their programs: an app
that crashes or stops while its node runs brings no alert. Once the computer is back,
your phone gets an all-clear that takes the alert's place, even if you turned the alert
off meanwhile. After a sleep, while the alert is on, that waits until the computer has
been awake for 10 minutes, so a Mac's short wakes while it sleeps (Power Nap) bring no
more alerts. When the connector stops for a restart or an update, its last check-in has
the relay hold the alert for 15 minutes, or until quiet hours end, and then wait for two
check-ins and a minute, so a restart that comes back brings none. One that doesn't, such
as a Mac waiting at its login window, brings the alert about 26 minutes after it stopped.
On Windows, a computer restart or shutdown sends that last check-in too, but a Stop ends
the connector with none, so after a Stop the alert comes on the usual schedule.
Uninstalling the connector ends the watch, so no alert follows, and so does an update
that fails its trial and goes back, until a release with Pilot Light checks in again.
`ovenlight pilot-light` says when the relay turns this computer away. When the computer
has been awake for half an hour and the relay has taken no check-in from it, as behind a
firewall or while the relay has trouble of its own, `ovenlight pilot-light`, `status` and
`ovenlight doctor` say since when the alert isn't watching. The connector keeps trying by
itself. `doctor` also warns when this computer's clock is more than a day behind the
relay's, since the alert can then reach your phone with no sound or banner.

`ovenlight pilot-light` also says how many of your phones take the alert, which a phone
tells the computer each time Ovenlight opens there with this computer reachable. A phone
can stop showing alerts without telling it: Ovenlight's notifications turned off in the
phone's settings, the app force stopped, or the phone's system pausing or offloading it.
Opening Ovenlight on that phone tells the computer again, and once one has been quiet for
over two months, `ovenlight pilot-light` suggests it. A phone whose Tailscale sign-in
ends (after 180 days, unless your tailnet sets another time) gets no notifications and no
alert until you sign in again in Ovenlight on it. To keep a phone signed in, choose
Disable key expiry for it on the Machines page of the Tailscale admin console.

The alert is on unless the computer runs on a battery and sleeps when its lid closes, as
a laptop does. The connector checks this hourly:

- **Mac:** an internal battery, unless sleep is turned off
  (`sudo pmset -a disablesleep 1`).
- **Windows:** a battery that isn't a UPS, unless the lid action when plugged in is Do
  nothing.
- **Linux:** any battery that isn't a device's, such as a mouse's, unless logind is set
  to ignore the lid, or only lock the screen, while plugged in, or systemd is set never
  to sleep: `sleep.target` or the lid action's own target (such as `suspend.target`)
  masked, or the sleep.conf setting for the lid's action set to `no`, as
  [a home server](always-on.md#a-computer-you-have) has it (suspend reads `AllowSuspend`
  and hibernate `AllowHibernation`, while hybrid-sleep and suspend-then-hibernate read
  `AllowHybridSleep` and `AllowSuspendThenHibernate` when set, or else need both). A lid
  set to `sleep` counts unless every operation logind's `SleepOperation` lists (by
  default suspend-then-hibernate, suspend and hibernate) is ruled out that way. A lid set
  to power off or reboot counts whatever those say.

Change the alert in Ovenlight 1.1.0 or later on your phone (Settings, Pilot Light, then
this computer's Offline Alert), or here:

```sh
ovenlight pilot-light alerts off
```

An off usually reaches the relay at once, and within two minutes when the last check-in
just failed.

Quiet hours are one daily window, in this computer's own time, when it can sleep without
an alert, as overnight. If it still can't be reached when they end, the alert comes
within about 11 minutes, after two missed check-ins. An alert due less than about 40
minutes before they begin comes quietly, with no sound or banner. While Pilot Light's
relay is updated, an alert can arrive up to about 40 minutes late, long enough to land in
them. They can cross midnight and last up to 23 hours. A change of time zone, for them
and for the UTC offset your phone shows, takes effect at the connector's next restart:

```sh
ovenlight pilot-light alerts quiet 23:00-07:00
```

`ovenlight pilot-light alerts quiet off` ends them. Both settings change only while the
connector runs, and from your phone only while the computer is online.

### Computers a purchase covers

One Pilot Light purchase covers 10 computers. A phone with your purchase hands it to the
computers on the Tailscale account it's signed in to. Sign that phone in to another
account, and that account's computers get it too, for as long as your subscription lasts.
A computer takes a place the first time it uses the purchase, and the place frees 30 days
after that computer last reached the relay. A computer you uninstall the connector from
frees its place a month later. To free places sooner, send support the codes `ovenlight
pilot-light` shows on the computers to keep. Support closes the purchase to those
computers, and every other place frees at once. Buying Pilot Light again isn't a sure way
to free them, since a renewed purchase usually keeps its computers. A reinstall that keeps
the connector's data keeps its place, and one after `--purge` takes a new one. When the
relay turns a computer away for this, Pilot Light is off on that computer: `ovenlight
pilot-light` says why, and your phones show it as off. Its apps' notifications get the
same answer. The connector keeps asking the relay, at least weekly, and at most hourly
when one of your phones opens Ovenlight, and its first request the relay takes after a
place frees turns Pilot Light back on. A phone
that stopped taking its notifications, which happens about a day after the first
refusal, takes them again once Ovenlight next opens on it.

While a purchase is stored, on or turned down, `ovenlight pilot-light` shows this
computer's code, such as `ae2a-bc68-ccda-3440-9116`, which support needs to add the
computer to a purchase. `--json` leaves it out. When support has closed your purchase to
the computers it named and the relay turns another computer away, `status` and
`ovenlight pilot-light` say so and what to send to add it, as `doctor` does while the
close holds that computer's mailbox back.

## Update

The connector updates itself. Releases up to 1.0.9 don't: run the
[install command](#install) once, and from then on it does.

It checks once a day and installs a new release two days after it first sees it, at a
quiet moment in the night: once neither you nor your guests have used your apps or the
connector for 10 minutes. Each computer's night starts at its own time between 02:00 and
04:00 and ends at 05:00, local time.

- A release that fixes a security problem in yours goes in at the first quiet 10 minutes,
  day or night.
- On a computer that's never quiet, or asleep every night, updates go in busy or not: a
  security fix from the start of the next night, and any other update from the start of
  the first night a day after it was due. Each waits until the connector has been running
  and awake for 10 minutes.

Installing restarts the connector, so the apps it runs stop and open connections drop for
a few seconds (about 10 on Linux, up to a minute on Windows). If the new release doesn't
serve your apps again within 10 minutes, the connector goes back to the one before.
Unpublishing an app before the new release serves it again also makes the connector go
back. On Windows, so does running Stop or Restart from [Start and stop](#start-and-stop)
in those 10 minutes. A restart or shutdown of your computer in those 10 minutes starts
the 10 minutes over, and so does signing out of a work, school or domain account and in
again. A release before group links (any before 1.2.0) doesn't know a group link made in
those 10 minutes: it can't be claimed or stopped until the update comes back the next
night, and anyone who opens it meanwhile is turned away. Share group links after the
update has settled. A failed update, whether it went back or its download broke off, is
tried again at the start of the next night, busy or not.

On Windows the connector's file is missing for an instant while an update, or going back
to the release before, swaps it in. A power cut just then leaves the scheduled task
nothing to start and no `ovenlight` command: run the [install command](#install) again.

`ovenlight status` shows the last check, a release waiting its turn and when it installs,
the last update, one that failed, and whether yours has a known security problem.
[security.md](security.md#updates) has what the connector checks before it installs
anything. Only a release updates itself: from source, pull and run the install script
again.

- `ovenlight update off` stops installing updates. The connector still checks daily.
  `ovenlight doctor` warns while updates are off, says so when no check has worked for
  seven days, and still fails when your release has a known security problem. Turn
  updates back on at least once every four weeks, and leave them on until
  `ovenlight status` shows no release waiting: a connector that misses a change of
  release keys can't verify updates after that.
- `ovenlight update on` turns them back on. A release already overdue then installs
  within the hour, busy or not.

When `status` or `doctor` says your release needs its install script, run the
[install command](#install) again.

The connector won't start while a Tailscale debug setting has a value in its environment,
a variable whose name starts with `TS_DEBUG_` (on Windows, in any letter case), since
Tailscale's code reads those as the connector starts, before it could clear them. It
names each one and stops: unset them and start it again. Where the service's environment
sets one, an update from an earlier release goes back at once, `status` and `doctor` give
the reason, and it tries again each night. The service takes its environment from your
account's saved environment variables on Windows, and on a Mac or Linux from launchd's or
systemd's own for your user, not from your shell. Other commands run as before.
[Install a release by hand](#install-a-release-by-hand) covers checking a release
yourself and staying on an older one.

## Move to a new computer

The connector keeps everything in two folders: its config (the app list, the commands it
runs for apps, and the API access token) and its state (node state, guests and invites).
On a Mac they are `~/.config/ovenlight` and `~/Library/Application Support/ovenlight`; on
Linux, `~/.config/ovenlight` and `~/.local/state/ovenlight`, or under `$XDG_CONFIG_HOME`
and `$XDG_STATE_HOME` when those are set; on Windows, one folder holds both:
`%LOCALAPPDATA%\ovenlight`. Back them up. Time Machine leaves out the Keep Warm copies,
in the state folder's `copies`, and so does a Linux tool that honors its `CACHEDIR.TAG`,
such as borg, restic or tar run with `--exclude-caches`. With any other tool, and on
Windows, leave `copies` out yourself, so no backup keeps a person's pages past their 30
days.

To move, if the old computer still has the connector, run its
[uninstall script](#uninstall) there without `--purge`, which stops it for good and keeps
its data, all but the Keep Warm copies. Skip that section's first step, which unpublishes
shareable apps. Copy both folders, the app list and the state folder, and start the
connector only when both are in place. Then install the connector there: every
app and guest carries over. Phones keep the Keep Warm copies they have, and each is
replaced once its person next opens the app. An app the connector runs needs its project
folder at the same path on the new computer, and the tools its command uses; otherwise
publish it again from its new folder with `--dir`.

To move one app, run `ovenlight unpublish <slug>` on the old computer. If it says the
app's node stays in your tailnet, delete the node in the admin console (Machines) before
you next open Ovenlight. Otherwise the app gets a new address on the new computer, and
your phone may remove the old one with what it stored there. Then publish the app on the
new computer with the same slug, and leave it on your phone, which opens it from there.
Guests of a shareable app need new invites.

After you restore from a backup, run `ovenlight guests`: someone you removed since that
backup is listed again, so remove them again. Cancel any invite you had canceled since
the backup, too. Anyone who joined after it needs a new invite.

Each time it starts, the connector sends a guest's device nothing of an app (its Keep
Warm copies or notifications) until the tailnet shows the device is still that app's
guest. So after you restore an older backup, a guest you removed since then gets nothing
back if the removal deleted their device: within a few minutes the app's node finds the
device gone ([Revocation](security.md#revocation)). One who is still a guest of another
of this computer's apps gets the app you removed them from back, at the first guest sync
with a working API access token. One whose device the removal never deleted keeps the
app. A phone of yours that you deleted from the tailnet since the backup can get this
computer's notifications, alerts and copies again until the connector finds it gone once
more, within a few minutes of starting.

With Pilot Light, a phone that hadn't yet taken its newest Keep Warm copy keeps the one
before until this computer's next copy reaches it. While the relay answers and the
connector can save to disk, that's usually within about 20 minutes of the restore, and
longer with many phones waiting or over a slow connection. If the relay holds back the
push that tells the phone a copy is there, the phone can wait until Ovenlight on it next
opens. On a day whose writes run low it can wait longer
([app-contract.md](app-contract.md#keep-warm-copies)), and once they run out, until the
relay's next 00:00 UTC. With Pilot Light, if the connector's record of your phones is
lost and it then restarts while it can't save to disk, your own phone can be without its
copy for up to 18 hours after Ovenlight on it next reaches this computer, and for as long
after that as the connector still can't save. On a day whose writes ran out, that can
last until the relay's next 00:00 UTC.

Without a backup, first delete the old computer's app nodes in the admin console
(Machines). Otherwise the new nodes come up named `<slug>-1`, and every saved tile and
invite points at the old name. Then publish each app again and send new invites; existing
guests lose access. Don't unpublish the apps on the old computer while its connector still
runs. If your phone hears from its other apps in between, Ovenlight takes an app that
wasn't shareable off the phone, with what it stored there, and it comes back from the new
computer without it.

On a new or restored phone, your own apps come back once you sign in again with the same
Tailscale account. Apps shared with you don't move: ask for a new invite.

## Uninstall

Uninstalling changes nothing in your tailnet. So first, with the connector still running,
run `ovenlight unpublish <slug>` for each shareable app, which [takes it out of your
tailnet](#share-an-app). If another computer serves these apps now, skip `unpublish`.
Other app nodes stay in your tailnet, offline, until you remove them in the admin console,
and the API access token works until you revoke it there.

Then, if you connected a coding agent, remove Ovenlight from it, or the agent reports the
server as failed each time it starts. In Claude Code, `claude plugin list` shows which
copy of the plugin you have. For `ovenlight@anthropic-plugin-directory`, run
`claude plugin uninstall ovenlight@anthropic-plugin-directory`. For
`ovenlight@snowy-ghost`, run `claude plugin uninstall ovenlight@snowy-ghost`. With no
`claude` command, type `/plugin uninstall ovenlight@snowy-ghost` in Claude Code. If you
added it on claude.ai, turn it off there. If you added only the server, run
`claude mcp remove --scope user ovenlight`. In Codex, run
`codex plugin remove ovenlight@snowy-ghost`, and `codex mcp remove ovenlight` if you added
the server. Then quit the agent, since Windows can't remove the connector while the agent
uses it.

On a Mac or Linux, run:

```sh
~/ovenlight-connector/uninstall.sh
```

Add `--purge` to delete the connector's data too, but first move any files of your own
out of its folders ([What it installs](#what-it-installs)). Without it, the script says
how to delete the data later. From 1.2.1, on a Mac and on Windows the script waits for
the connector to stop, and if it's still stopping after 10 seconds, it says so and
deletes nothing: run it again in a moment. If a Windows PC says it again, restart the
PC, then run it again.

If you have Pilot Light, uninstalling doesn't cancel it. Cancel it in the store you bought
it from. The apps stay on your phone, and work again if you install the connector again
without having used `--purge`. If you're done with them, on your phone, touch and hold each
app and choose Remove App.

On Windows, run this in an administrator PowerShell (not the one marked x86), adding
`--purge` at the end to delete the data too:

```powershell
powershell -ExecutionPolicy Bypass -File "$env:ProgramFiles\Ovenlight Connector\uninstall.ps1"
```

From 1.2.1, the connector keeps that script under Program Files and keeps it current. The
`uninstall.ps1` in `$HOME\ovenlight-connector`, left by an install before 1.2.1 or by
Install by hand, isn't kept current, so use the one above. If you don't have it, run the
one in your home folder instead:

```powershell
cd $HOME\ovenlight-connector
powershell -ExecutionPolicy Bypass -File .\uninstall.ps1
```

On a Mac or Linux, if you installed from another folder, run the uninstall script beside
the install script you ran (`connector/uninstall.sh` in a clone). On Windows, the command
above serves any install from 1.2.1, a clone's included. Before 1.2.1, run
`connector\uninstall.ps1` in the clone you installed from.

`uninstall.ps1` also takes the bin folder out of your `PATH`. On Linux, linger stays on,
since other services of yours may need it: `sudo loginctl disable-linger "$USER"` turns
it off.

`--purge` deletes node state, the config, the stored API access token, guest records, the
feedback inbox, the policy backups, Pilot Light's records (your phones' notification
registrations), the updater's record and settings, the logs, and on Windows the uninstall
script under Program Files.

From 1.2.1, the script deletes only files the connector writes, and says which folder it
clears first. Any other file you keep in the connector's folders stays, and so does its
folder. Two places are different, so move your own files out of them too: an app's
folder under `nodes` or `copies`, where any file can go, and the folder of your apps'
logs (`~/Library/Logs/ovenlight` on a Mac, `logs` in the state directory on Linux and
Windows), where any `.log` or `.pid` file can. If one of the connector's folders is a
link you made, the same goes for the folder it leads to, and the link itself is deleted.
A link you made inside one, in place of a folder such as `nodes`, `copies` or `logs`,
stays with what it leads to, and the script names it, with what may still be there.

Without `--purge`, all of that stays, so a reinstall needs no new logins and keeps updates
off if you turned them off. Either way, the Keep Warm copies on this computer go, since
only a running connector deletes them as they age, and a reinstall needs none of them. The
connector replaces the uninstall script (in `~/ovenlight-connector` on a Mac or Linux,
under Program Files on Windows) with its release's own, within a minute of the update's
10-minute trial passing (with updates off, the old script may still be there), so after
that it deletes the copies. An uninstall script older than the running connector also
brings the offline alert, so turn the offline alert off first
([Notifications](#notifications)), or use the current release's script. If you install the
connector again, `ovenlight pilot-light alerts default` puts the alert back on its default
(or `alerts on` turns it on). If you ran the script from another folder, or from a clone,
and it is older than the current release, use the current release's, or delete the
`copies` folder yourself: in
`~/Library/Application Support/ovenlight` on a Mac, in
`${XDG_STATE_HOME:-~/.local/state}/ovenlight` on Linux, and in `%LOCALAPPDATA%\ovenlight`
on Windows. Neither deletes `~/ovenlight-connector`, the unpacked release the uninstall
script runs from on a Mac or Linux, and afterwards `rm -r ~/ovenlight-connector` deletes
it. On Windows, a `$HOME\ovenlight-connector` left by an install before 1.2.1 or by
Install by hand stays too: `cd ~` and then
`Remove-Item -Recurse -Force $HOME\ovenlight-connector` deletes it. The `PATH` line the
one-line installer added stays in the profile it named, since other tools may use
`~/.local/bin` too.

## Troubleshooting

Start with `ovenlight doctor`. It checks the computer's side and gives a fix for each
problem it finds, such as an app on the wrong address or a node waiting for its login.
`ovenlight check <slug>` looks at one app the way your phone will. When `ovenlight` isn't
found, or neither finds the problem, look here.

- **Your terminal says command not found for `ovenlight`** (on Windows, that it isn't
  recognized). Open a new terminal window: the install puts it on your `PATH` only for
  windows opened after it. If it's still not found on a Mac or Linux, add
  `export PATH="$HOME/.local/bin:$PATH"` to your shell's profile and open a new window.
  The profile is `~/.zshrc` for zsh, and for bash, `~/.bashrc` on Linux or
  `~/.bash_profile` on a Mac (or the `~/.bash_login` or `~/.profile` bash reads in its
  place). Until then, run `~/.local/bin/ovenlight`. On Windows, run
  `& "$env:LOCALAPPDATA\ovenlight\bin\ovenlight.exe"`.
- **The connector isn't running.** `ovenlight status` gives the command that starts it,
  the same as in [Start and stop](#start-and-stop). If it starts and then stops again,
  the end of its log says why, or after a crash the stderr log beside it (the user
  journal on Linux). [What it installs](#what-it-installs) says where each is. On a Mac,
  also open System Settings and look under General > Login Items (the name can differ
  between macOS versions) for "Snowy Ghost LLC", which is how macOS lists the connector.
  If it's off, switch it on and the connector starts by itself. Until you do, starting
  or installing it again lasts only until the next restart.
- **A command isn't allowed to reach the connector.** The system kept it from the
  connector, as a coding agent's sandbox does, so the command changed nothing. The
  connector may well be running, so there's nothing to start: let the agent run the
  command outside its sandbox, or run it in your own terminal. Ovenlight's MCP server
  says the same when the agent started it in a sandbox. Have the agent start it outside
  (in VS Code, turn off `chat.agent.sandbox.mcpServers`), or run `ovenlight` in your own
  terminal.
- **Your coding agent doesn't have Ovenlight's tools.** If your laptop sends apps to a
  Linux server of your own, that's expected: the agent runs the connector over `ssh`
  ([Let your agent send your apps](always-on.md#let-your-agent-send-your-apps)), so
  don't install the connector on the laptop. Otherwise, install it and
  [connect the agent](#connect-a-coding-agent), then start a new session (or in Claude
  Code, reconnect Ovenlight's server in `/mcp`). A setting you added by hand must name
  the binary at its [installed path](#what-it-installs). `claude mcp list` checks Claude
  Code's servers, and `/mcp` in Codex lists its tools.
- **Your app doesn't appear on your phone.** The phone must be signed in to the same
  Tailscale account as the computer. To check, tap the More button in Ovenlight, then
  Settings, then Your Computers, which shows the phone's account and tailnet. If it's
  another account, choose Sign Out there and connect again with the right one. With
  device approval on in your tailnet, the phone and any app that signed in with a login
  link wait for you to approve them ([Open it on your phone](#open-it-on-your-phone)).
  An app you removed from the phone stays removed until you add it back
  ([Unpublish](#unpublish)).
- **Ovenlight says it can't reach one of your apps.** The computer has to be on, awake
  and online ([What the computer needs](#what-the-computer-needs) covers a Mac's login
  and a laptop's lid). Once it is, `ovenlight status` says whether the connector is
  running, and whether the computer has lost its connection to Tailscale. If the
  connector is running and `doctor` finds nothing wrong, tap the More button in Ovenlight
  on the phone, then Settings, then Your Computers, and tap Reconnect (Ovenlight 1.1.0 or
  later).
- **The phone shows an error page from the app, such as 400, 403 or Vite's "Blocked
  request", though it works at `127.0.0.1`.** Usually the app turns away its tailnet
  name, which the phone sends as `Host` with every request and as `Origin` with a form.
  Servers that check hosts need to allow `.ts.net`, as
  [the building guide](building-apps.md#serve-plain-http-on-127001) shows for Vite's dev
  server and Django. `ovenlight check <slug>` tests `Host` but sends no form. An app you
  already self-host may need more: Home Assistant answers 400 until it trusts the
  connector as a proxy, and an app that answers 403 to addresses not on its list needs
  your tailnet's there. `check` names both. Follow the app's recipe in
  [Apps you already run](apps-you-run.md), or [Any app](apps-you-run.md#any-app) for one
  without a recipe.
- **An app's output in `ovenlight logs <slug>` says command not found.** A project's own
  tools, such as `vite`, aren't on the command's `PATH`. On a Mac or Linux, neither are
  tools set up only in `~/.zshrc` or `~/.bashrc`, such as nvm and pyenv. On Windows, a
  tool installed after you published the app is found once you run
  `ovenlight restart <slug>`. [Keep an app running](#keep-an-app-running) has the fixes.
- **A change doesn't show on the phone.** Choose Reload in the app's menu on the phone,
  after `ovenlight restart <slug>` if the app's command doesn't reload when files change.
  For a new icon or color, run `ovenlight publish --slug <slug>` again, then touch and
  hold the app in Ovenlight and choose Refresh Icon
  ([the building guide](building-apps.md#make-it-feel-native) has the details).
- **Ovenlight says your Tailscale API access token expired or was revoked, or `doctor`
  says the API credential doesn't work.** `ovenlight auth status --check` tests the one
  you stored, and `ovenlight auth set` replaces it ([Share an app](#share-an-app)).
- **`status`, `guests` or `doctor` says the tailnet policy lets guest devices reach more
  than their apps.** A rule or setting in your policy, such as a rule whose source is
  `"*"` or `autogroup:tagged`, includes guest devices, so anyone holding an invite link
  could join with Tailscale's own app and reach what it allows. The connector checks on
  its first guest sync, then hourly, and before each new invite, and makes no new invites
  until the policy changes. `doctor` names each finding and the edit to make in the admin
  console (Access controls).
- **`status` or `doctor` says your tailnet policy no longer has Ovenlight's rules for an
  app.** An edit, or a push of a policy you keep in git, took them out, so guests can't open
  the app and no new invite to it is made. Run `ovenlight setup-sharing` in a terminal, and
  copy the new policy to git if you keep it there.
- **`doctor` says an app's device is still set up for sharing, but your app list says it's
  private.** The app was shareable before the list was lost or edited, so its guests can't
  open it, and you may not be able to either. `doctor` gives a command for each way out:
  publish it with `--shareable`, which gives it back to the guests still on record once you
  say yes, or `unpublish` it to stop sharing it. After that you can publish it again for
  yourself.
- **A guest stopped getting an app's notifications or copies.** `ovenlight guests` warns
  when the app's node can't see their device, and says what to check.
- **A friend can't open an app you shared.** See
  [Support](https://ovenlight.app/support#friend-cant-open).
- **A notification or the offline alert never arrived.** Run `ovenlight pilot-light` on
  the computer. It says whether Pilot Light covers this computer, why the relay turns it
  away if it does, and how many of your phones take the alert. On the phone, Ovenlight's
  notifications must be allowed in its settings, and opening Ovenlight there while this
  computer is reachable tells the computer again. The alert is off on a computer that runs
  on a battery and sleeps when its lid closes, and it waits out quiet hours ([The offline
  alert](#the-offline-alert)). Each computer's notifications reach up to 15 different
  phones in any 30 days.

For apps on your own server, [Your own server](always-on.md#troubleshooting) has more,
for `ssh` and reaching the server.

## Commands

`ovenlight help` lists these. To see a command's flags, add `-h` after it, as in
`ovenlight share -h`. For `auth` and `update`, add it after both words:
`ovenlight auth set -h`. Every command except `version` and `help` also takes
`--config <file>` and `--state <dir>`, to use an app list and state directory other than
the installed connector's ([What it installs](#what-it-installs)). The connector, and
every command that needs it, refuse a state directory another account owns or can write
into, and the connector refuses such a folder for the app list too
([On the computer](security.md#on-the-computer)).

### Apps

- `ovenlight welcome`: publishes Welcome, a ready-made first app built into the
  connector ([Publish an app](#publish-an-app)).
- `ovenlight new "<App Name>" [--dir <parent>] [--port <n>] [--slug <slug>]`: writes a
  starter app in a new folder under `<parent>`, on a free port from 20000 to 29999 unless
  `--port` picks one, with a hostname made from the name unless `--slug` gives one, and
  prints how to run and publish it.
- `ovenlight publish --port <n> --name "<App>" [--slug <slug>]`: publishes an app, or
  updates the one with that slug ([Publish an app](#publish-an-app)).
- `ovenlight publish ... --run '<command>' [--dir <path>]`: has the connector run the app
  and keep it running, and `--run=` stops that
  ([Keep an app running](#keep-an-app-running)).
- `ovenlight publish --slug <slug> --keep-warm owner|everyone|off`: whose phones keep a
  copy of the app for when this computer can't be reached ([Keep Warm](#keep-warm)).
- `ovenlight publish --slug <slug> --keep-warm-days <2-30>`: how many days phones keep
  their copy of the app without a new one, 30 unless you set fewer
  ([Keep Warm](#keep-warm)).
- `ovenlight notify <slug> (--to <person> | --everyone) --title <text> [--body <text>]
  [--path <path>] [--json]`: sends a notification, which Pilot Light's servers deliver,
  to the people who use an app. Give `--to` again for each other person
  ([Notifications](#notifications)).
- `ovenlight logs <slug> [-n <lines>] [-f]`: the last 100 lines of output of an app the
  connector runs, or the last `-n`, fenced in `<untrusted-...>` tags for coding agents.
  With `-f`, it keeps printing new lines, fenced too, until Ctrl-C.
- `ovenlight restart <slug>`: stops an app the connector runs and starts it again.
- `ovenlight unpublish <slug>`: stops serving an app ([Unpublish](#unpublish)).
- `ovenlight status [--json]`: whether the connector runs, each app's address and
  whether it answers, any login link (not with `--json`), sharing, feedback, updates,
  Keep Warm and Pilot Light, with a warning when this computer or an app has lost its
  connection to Tailscale, or an app's sign-in there ends soon or is another account's.
- `ovenlight doctor [--json]`: checks the whole setup, with a fix for each problem.
- `ovenlight check <slug> [--json]`: checks how one app will look and work on the phone,
  with a fix for each problem.
- `ovenlight guide`: prints [the building guide](building-apps.md) for the installed
  release.
- `ovenlight mcp`: the MCP server for coding agents
  ([Connect a coding agent](#connect-a-coding-agent)).

### Sharing

- `ovenlight auth set`: stores a Tailscale API access token, asking for it with input
  hidden, as the first `share` does. Run it to replace one that expired
  ([Share an app](#share-an-app)).
- `ovenlight auth status [--check]`: which credential is stored, and with `--check`,
  whether Tailscale's API still accepts it.
- `ovenlight auth remove`: deletes the stored credential. Revoke it in the admin console
  too.
- `ovenlight publish --slug <slug> --shareable [--owner <login>] [--owner-label <name>]`:
  makes an app shareable without inviting anyone, once you've confirmed the owner and
  typed `yes` to the policy change it shows ([Share an app](#share-an-app)).
- `ovenlight share <slug> [--to "<Name>"]`: an invite link, a QR code and a message to
  send, setting sharing up first if it isn't. Without `--to`, it asks who it's for. For
  someone you already share with, add `--existing`, or give `--person <ID>` in place of
  `--to`. `--review` makes one for an app store's review. `--owner <login>` and
  `--owner-label <name>` name the owner on a first share that can't tell who it is.
  For someone you share with who named themselves on a group link, it also needs
  `--confirm <ID>`, their person ID. Its refusal gives the command with it, to run if
  it's who you mean.
- `ovenlight share <slug> --group "<Label>"`: one link for a group chat, where each
  person types their name as they join ([Share an app](#share-an-app)).
- `ovenlight share --cancel <id>`: withdraws an open invite.
- `ovenlight guests [--all] [--sync] [--json]`: your guests, when each last opened each
  app, and open invites. `--all` adds removed guests, and `--sync` checks the tailnet's
  device list first. It warns while your tailnet policy lets guest devices reach more
  than their apps ([Troubleshooting](#troubleshooting)).
- `ovenlight guests --move <device ID> --to "<Name>"`: puts a phone that opened someone
  else's invite under the right person. `--existing`, or `--person <ID>` in place of
  `--to`, names someone you already share with ([Share an app](#share-an-app)).
  A move onto someone who named themselves on a group link, or of their device onto
  someone already shared with, also needs `--confirm <ID>`, the ID of the person the
  device goes to. Its refusal gives the command with it, and `ovenlight guests` marks
  each person who named themselves (self-named).
- `ovenlight revoke <name | device ID | invite ID> [--app <slug>]`: removes a guest from
  every app, or from one with `--app`
  ([If something goes wrong](security.md#if-something-goes-wrong) says when to use a
  device or invite ID). `--person <ID>`, from `ovenlight guests`, in place of a name
  removes every device and open invite of that person.
- `ovenlight feedback [--app <slug>] [-n <count>] [--json]`: the last 20 notes and
  screenshots people sent, or the last `-n` (0 for all), with what guests wrote and every
  page address fenced in `<untrusted-...>` tags for coding agents.
- `ovenlight setup-sharing --owner <login> [--owner-label <name>]`: changes the recorded
  owner and how guests see you. `--rollback` in their place restores the policy saved
  before the last change, and `--remove <slug>` takes an app you no longer share out of
  the policy ([Later changes](security.md#later-changes)).

### The connector itself

- `ovenlight version`: the connector's version.
- `ovenlight update off` and `ovenlight update on`: stop installing updates, and start
  again ([Update](#update)).
- `ovenlight update now --index <file>`: installs the release a canary index names right
  away. It's for testing a release ([development.md](development.md#releases)).
- `ovenlight pilot-light [alerts on|off|default] [--json]`: whether Pilot Light covers
  this computer, and turns its alert for when the computer can't be reached on or off,
  or back to its default ([Notifications](#notifications)).
- `ovenlight pilot-light alerts quiet 23:00-07:00` and `ovenlight pilot-light alerts
  quiet off`: sets the alert's quiet hours, in this computer's time, and ends them.
- `ovenlight run`: runs the connector. Its background service does this, so use the
  commands in [Start and stop](#start-and-stop) instead.

## Install by hand

Without the one-line installer, download your computer's archive, unpack it and run its
install script. Unlike the one-line installer, these steps check no signature. To check a
download yourself first, follow [Check a download first](#check-a-download-first), which
needs macOS 14 or later on a Mac, or OpenSSH 8.2 or later on Linux and 8.9 or later on
Windows.

On a Mac, in Terminal:

```sh
mkdir -p ~/ovenlight-connector && cd ~/ovenlight-connector
curl -fsSL https://downloads.ovenlight.app/connector/latest/ovenlight-connector-macos.tar.gz |
  tar xz --strip-components 1
./install.sh
```

On Linux, use `linux-amd64` or `linux-arm64` in place of `macos`. If `install.sh` prints
an `export PATH` line, add that line to the profile `install.sh` names and open a new
terminal window. On Linux, if it prints a `sudo loginctl enable-linger` command, run that
too, so the connector keeps serving with nobody logged in and after a restart.

On Windows, signed in as the account that will own the apps, open PowerShell with Run as
administrator and run:

```powershell
mkdir $HOME\ovenlight-connector -Force | Out-Null; cd $HOME\ovenlight-connector
curl.exe -fsSL https://downloads.ovenlight.app/connector/latest/ovenlight-connector-windows-amd64.zip -o connector.zip
tar -xf connector.zip --strip-components 1
powershell -ExecutionPolicy Bypass -File .\install.ps1
```

On an Arm PC, use `windows-arm64` in place of `windows-amd64`. The `ovenlight` command
works in PowerShell windows opened after the install. `ovenlight.exe`, `install.ps1` and
`uninstall.ps1` are signed by Snowy Ghost LLC. To check one, open its Properties and look
under Digital Signatures.

To download in a browser instead, use these links:
[macOS](https://downloads.ovenlight.app/connector/latest/ovenlight-connector-macos.tar.gz)
(its binary is notarized), Linux
[amd64](https://downloads.ovenlight.app/connector/latest/ovenlight-connector-linux-amd64.tar.gz)
and
[arm64](https://downloads.ovenlight.app/connector/latest/ovenlight-connector-linux-arm64.tar.gz),
and Windows
[x64](https://downloads.ovenlight.app/connector/latest/ovenlight-connector-windows-amd64.zip)
and
[Arm](https://downloads.ovenlight.app/connector/latest/ovenlight-connector-windows-arm64.zip).
These links always point to the latest release. Unpack the archive if your browser
hasn't, then run `./install.sh` in its `ovenlight-connector-<version>` folder. On
Windows, right-click that folder in File Explorer and choose Copy as path. Then, in
PowerShell opened with Run as administrator, type `cd` and a space, paste the path, press
Enter, and run `powershell -ExecutionPolicy Bypass -File .\install.ps1`.

### Check a download first

To check a download before installing it, fetch it with the index the connector updates
from (`latest.json`), the index's signature (`latest.json.sig`) and the release keys from
this repository ([allowed_signers](allowed_signers)). Then check that a release key
signed the index, and that the index names the archive's SHA-256. On a Mac or Linux:

```sh
mkdir -p ~/ovenlight-connector && cd ~/ovenlight-connector
archive=ovenlight-connector-macos.tar.gz
base=https://downloads.ovenlight.app/connector
curl -fsSL --remote-name-all "$base/latest.json" "$base/latest.json.sig" "$base/latest/$archive"
curl -fsSLO https://raw.githubusercontent.com/snowy-ghost/ovenlight/master/docs/allowed_signers
ssh-keygen -Y verify -f allowed_signers -I team@snowyghost.com -n ovenlight-latest \
  -s latest.json.sig < latest.json
grep -F "\"$archive\": \"$(shasum -a 256 "$archive" | cut -d ' ' -f 1)\"" latest.json
```

On Linux, put `linux-amd64` or `linux-arm64` in place of `macos`, and if `shasum` is
missing, `sha256sum` in place of `shasum -a 256`. The first check prints
`Good "ovenlight-latest" signature`. On macOS 13, or Linux with OpenSSH before 8.2, it
says `unknown or unsupported key type` instead: check the download on a Mac with macOS 14
or later, or Linux with OpenSSH 8.2 or later. The second check prints the index, which
names the release after `"latest"` and its serial after `"serial"`. If both checks pass,
and the serial is no lower than the one `ovenlight status` shows for the index your
connector holds, unpack the archive and run its install script, in the same window:

```sh
tar xzf "$archive" --strip-components 1
./install.sh
```

On Windows, in PowerShell opened with Run as administrator:

```powershell
mkdir $HOME\ovenlight-connector -Force | Out-Null; cd $HOME\ovenlight-connector
$archive = 'ovenlight-connector-windows-amd64.zip'
$base = 'https://downloads.ovenlight.app/connector'
curl.exe -fsSL --remote-name-all "$base/latest.json" "$base/latest.json.sig" "$base/latest/$archive"
curl.exe -fsSLO https://raw.githubusercontent.com/snowy-ghost/ovenlight/master/docs/allowed_signers
cmd /c 'ssh-keygen -Y verify -f allowed_signers -I team@snowyghost.com -n ovenlight-latest -s latest.json.sig < latest.json'
(Get-Content latest.json -Raw | ConvertFrom-Json).archives.$archive -eq (Get-FileHash $archive).Hash
(Get-Content latest.json -Raw | ConvertFrom-Json).serial
```

On an Arm PC, use `windows-arm64` in place of `windows-amd64`. The first check needs
OpenSSH 8.9 or later (`ssh -V` shows yours): an older one can't read the release key that
signs with Touch ID, and says `unknown or unsupported key type`. If yours is older, check
the download on a Mac with macOS 14 or later, or Linux with OpenSSH 8.2 or later. If the
first check prints `Good "ovenlight-latest" signature`, the second `True`, and the last
the index's serial, no lower than the one `ovenlight status` shows, unpack the archive
and run its install script, in the same window:

```powershell
tar -xf $archive --strip-components 1
powershell -ExecutionPolicy Bypass -File .\install.ps1
```

If a check fails, don't install the download. For five minutes after a release comes out,
the server may still hand out some of the last release's files, so a check that fails
then is worth trying again. A serial that stays lower than the one `ovenlight status`
shows means the server is sending an older index than your connector holds, which the
other checks pass too: report it to team@snowyghost.com.

### Install a release by hand

A release that changes what the install script sets up can't come as an update: `status`
and `doctor` say when yours needs its install script. To install it, or the latest
release at any time, run the [install command](#install) again. To also check that the
index is no older than the one your connector holds, take the
[verified steps](#check-a-download-first) yourself instead. Either unpacks the release
and runs its install script, which reinstalls the connector.

Each release from 1.0.1 on also stays in its own folder, such as
`https://downloads.ovenlight.app/connector/1.0.9/`, with its checksums signed by the keys
in `allowed_signers` as it was at that release's tag. The release you updated from is in
`ovenlight status`'s Last update line. To install an older release and stay on it, first
run `ovenlight update off`, or the connector may move to the newest again. To go back to
a release before Pilot Light, also turn the offline alert off first
([Notifications](#notifications)), or it stays armed. Once you're back on a current
release, `ovenlight pilot-light alerts default` puts the alert back on its default (or
`alerts on` turns it on). Check the download on a Mac or Linux with its version in place
of `1.0.9`, and the Linux changes above:

```sh
mkdir -p ~/ovenlight-connector && cd ~/ovenlight-connector
release=1.0.9
archive=ovenlight-connector-macos.tar.gz
base="https://downloads.ovenlight.app/connector/$release"
curl -fsSL --remote-name-all "$base/$archive" "$base/SHA256SUMS" "$base/SHA256SUMS.sig"
curl -fsSL -o allowed_signers "https://raw.githubusercontent.com/snowy-ghost/ovenlight/connector-v$release/docs/allowed_signers"
ssh-keygen -Y verify -f allowed_signers -I team@snowyghost.com -n file \
  -s SHA256SUMS.sig < SHA256SUMS
shasum -a 256 -c --ignore-missing SHA256SUMS
tar tzf "$archive" | cut -d / -f 1 | sort -u
```

On Windows, check it in an administrator PowerShell, with its version in place of `1.0.9`
(a release after 1.0.9 needs OpenSSH 8.9 or later, as [above](#check-a-download-first)):

```powershell
mkdir $HOME\ovenlight-connector -Force | Out-Null; cd $HOME\ovenlight-connector
$release = '1.0.9'
$archive = 'ovenlight-connector-windows-amd64.zip'
$base = "https://downloads.ovenlight.app/connector/$release"
curl.exe -fsSL --remote-name-all "$base/$archive" "$base/SHA256SUMS" "$base/SHA256SUMS.sig"
curl.exe -fsSL -o allowed_signers "https://raw.githubusercontent.com/snowy-ghost/ovenlight/connector-v$release/docs/allowed_signers"
cmd /c 'ssh-keygen -Y verify -f allowed_signers -I team@snowyghost.com -n file -s SHA256SUMS.sig < SHA256SUMS'
[bool](Select-String -SimpleMatch "$((Get-FileHash $archive).Hash.ToLower())  $archive" SHA256SUMS)
tar -tf $archive | ForEach-Object { ($_ -split '/')[0] } | Sort-Object -Unique
```

If the first check prints `Good "file" signature`, the second the archive's name with
`OK` (`True` on Windows), and the third only the release's own folder, such as
`ovenlight-connector-1.0.9` (an archive's name carries no version), unpack and install it
as the [verified steps](#check-a-download-first) do, in the same window.

### From source

This needs Git and Go 1.21 or later (`brew install go`, your package manager's `golang`,
or [go.dev/dl](https://go.dev/dl/)); the `go` command fetches the version
`connector/go.mod` asks for when yours is older. Master can be ahead of the latest
release: to build a released connector, add `--branch connector-v<version>` to
`git clone`. On macOS and Linux, clone this repository and run its install script:

```sh
git clone https://github.com/snowy-ghost/ovenlight ~/src/ovenlight
cd ~/src/ovenlight
connector/install.sh
```

If `go env GOTOOLCHAIN` says `local`, as on Fedora and Red Hat Enterprise Linux, `go`
won't fetch a newer one: run `GOTOOLCHAIN=auto connector/install.sh` instead.

On Windows, signed in as the account that will own the apps, install Git and Go with
`winget install Git.Git` and `winget install GoLang.Go`, open a new PowerShell window so
it finds them, and run
`git clone https://github.com/snowy-ghost/ovenlight $HOME\src\ovenlight`. Then open an
administrator PowerShell (right-click it and choose Run as administrator) and run:

```powershell
cd $HOME\src\ovenlight
powershell -ExecutionPolicy Bypass -File connector\install.ps1
```

A binary you build isn't code-signed, so Smart App Control, when it's on, may refuse to
run it; `install.ps1` says so when the connector doesn't start.

## What it installs

Running the install script again installs the connector it came with, even an older one,
and restarts it, keeping your apps, node state and update settings. It installs:

| | macOS | Linux | Windows |
|---|---|---|---|
| Runs as | launchd agent `com.snowyghost.ovenlight.connector` | systemd user service `ovenlight` | scheduled task `ovenlight` |
| Binary | `~/Library/Application Support/ovenlight/bin/ovenlight` | `~/.local/state/ovenlight/bin/ovenlight` | `%LOCALAPPDATA%\ovenlight\bin\ovenlight.exe` |
| App list | `~/.config/ovenlight/config.json` | `~/.config/ovenlight/config.json` | `%LOCALAPPDATA%\ovenlight\config.json` |
| State directory | `~/Library/Application Support/ovenlight/` | `~/.local/state/ovenlight/` | `%LOCALAPPDATA%\ovenlight\` |
| Log | `~/Library/Logs/ovenlight.log` | `~/.local/state/ovenlight/ovenlight.log` | `%LOCALAPPDATA%\ovenlight\ovenlight.log` |

On Linux, `$XDG_CONFIG_HOME` and `$XDG_STATE_HOME` take the place of `~/.config` and
`~/.local/state` when set. At 20 MB the log moves to `ovenlight.log.1` beside it,
replacing the one before. What bypasses the log, such as a crash, goes to
`ovenlight.stderr.log` beside the log on macOS and Windows, and to the user journal on
Linux (`journalctl --user -eu ovenlight`).

The updater keeps a few files of its own in the state directory and the bin folder
([security.md](security.md#the-files-it-keeps)).

On most Linux computers, an app that runs out of memory doesn't take the connector or your
other apps down with it. An install from before 1.2.1 gets this once you run the install
script again.

On macOS and Linux, `install.sh` links `ovenlight` in `~/.local/bin`, never replacing a
file it didn't make. When `~/.local/bin` isn't on your `PATH`, it prints the
`export PATH` line to add to your shell profile, which the one-line installer adds for
you. On Windows, `install.ps1` adds the bin folder to your `PATH`. Either way,
`ovenlight` works in terminal windows opened after that.

### Start and stop

`ovenlight status` says whether the connector runs. On macOS:

- Start:
  `launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.snowyghost.ovenlight.connector.plist || launchctl kickstart gui/$(id -u)/com.snowyghost.ovenlight.connector`
  (when the connector is loaded already, `bootstrap` says it failed, and `kickstart`
  starts it)
- Stop, until you next log in:
  `launchctl bootout gui/$(id -u)/com.snowyghost.ovenlight.connector`
- Restart: `launchctl kickstart -k gui/$(id -u)/com.snowyghost.ovenlight.connector`

On Linux:

- Start: `systemctl --user enable --now ovenlight`
- Stop: `systemctl --user disable --now ovenlight`
- Restart: `systemctl --user restart ovenlight`

On Windows, in an administrator PowerShell. Stopping disables the task too, since a task
that's only stopped starts again within a minute.

- Start: `Enable-ScheduledTask ovenlight; Start-ScheduledTask ovenlight`
- Stop: `Disable-ScheduledTask ovenlight; Stop-ScheduledTask ovenlight`
- Restart: `Stop-ScheduledTask ovenlight; Start-ScheduledTask ovenlight`

Leaving the connector stopped while the [offline alert](#notifications) is on brings the
alert, as a computer that sleeps does. To stop it without one, first turn the offline
alert off ([Notifications](#notifications)). Once it's running again,
`ovenlight pilot-light alerts default` puts the alert back on its default (or `alerts on`
turns it on).
