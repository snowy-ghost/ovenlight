<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="design/icon/lockup-dark.svg">
    <img src="design/icon/lockup-light.svg" width="447" alt="Ovenlight">
  </picture>
</p>

<p align="center">
  <strong>Cooking up apps with AI? Serve them to the people you made them for, and no one else.</strong><br>
  Bring the web apps on your computer to your phone, and share them with family and friends. Send someone an invite link, and they install Ovenlight, tap Join and open your app on their phone. Your app stays off the public internet and reaches them over a private connection built into Ovenlight.
</p>

<p align="center">
  <a href="https://apps.apple.com/app/id6817561066"><img align="absmiddle" src="site/images/app-store-badge-black.svg" width="150" height="50" alt="Download on the App Store"></a>
  <a href="https://play.google.com/store/apps/details?id=com.snowyghost.ovenlight"><img align="absmiddle" src="site/images/google-play-badge.png" width="194" height="75" alt="Get it on Google Play"></a><br>
  <sub>Got an invite? Install Ovenlight first, then open your invite link again and tap Join. Here's
  <a href="https://ovenlight.app/privacy#inviter">what the person who invited you sees</a>.</sub>
</p>

<p align="center">
  <a href="#get-started">Get&nbsp;started</a> ·
  <a href="#with-a-coding-agent">With&nbsp;your&nbsp;coding&nbsp;agent</a> ·
  <a href="#share-an-app">Share&nbsp;an&nbsp;app</a> ·
  <a href="#security">Security</a> ·
  <a href="https://ovenlight.app">ovenlight.app</a>
</p>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="site/images/launcher-dark-480.jpg">
    <img src="site/images/launcher-480.jpg" width="30%" alt="Ovenlight on an iPhone: apps such as Recipe Box, Trip Planner, Book Club and House Guide, laid out like a Home Screen in warm light falling from the Dynamic Island.">
  </picture>&nbsp;
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="site/images/join-house-guide-dark-480.jpg">
    <img src="site/images/join-house-guide-480.jpg" width="30%" alt="An invite in Ovenlight asking: Join Riley's House Guide? It says Riley invited you as Sam, that House Guide runs on Riley's computer and that you don't need an account, and offers Join and Not Now buttons.">
  </picture>&nbsp;
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="site/images/house-guide-dark-480.jpg">
    <img src="site/images/house-guide-480.jpg" width="30%" alt="House Guide on Sam's iPhone, open in Ovenlight: a greeting to Sam, a search field, a drawing of the house at dusk, a welcome note from Riley, what's next for Biscuit the dog and the Wi-Fi password.">
  </picture><br>
  <a href="https://ovenlight.app">Watch how it works in 85 seconds on ovenlight.app</a>
</p>

I've seen people use coding agents to build incredible things that make life better and
work easier. Maybe yours is a small web app for your family, your garden or your book club.
I made Ovenlight so you'd have an easy way to share it with the people who'd benefit. It
puts the app on your phone and on the phone of anyone you invite, and it opens wherever
the phone is online, at home or away.

Your computer is the server. The app and its data stay on it and off the public internet.
The one exception is what you send through [Pilot
Light](https://ovenlight.app/support#pilot-light), our optional subscription, which is
encrypted on your computer before it leaves, so the relay can't read it.

Your apps open live while the computer is on and awake. Even while it's asleep or off,
your phone opens a read-only copy of each app as you last saw it (Ovenlight 1.1.0 or later
with connector 1.2.0 or later), and your guests' phones can too once you allow it. The
computer can be your laptop
or one at home that stays on. If you can't keep one at home, [a cloud server you
rent](#where-your-apps-run) works too. You install Ovenlight's connector on it and sign up
for a Tailscale account, which is free for personal use. The people you share with only
install Ovenlight on their phone. They don't need a computer, the connector or a Tailscale
account.

Once your computer is [set up](#get-started) and your agent
[connected](#with-a-coding-agent), ask it to put the app on your phone:

> **You:** Make a chore chart for the kids and put it on my phone.
>
> *Your agent reads Ovenlight's building guide, builds Chore Chart on your computer and
> puts it on your phone.*
>
> **Your agent:** Chore Chart is ready. Sign in with your Tailscale account on the page
> that opened in your browser. Then connect your computer in Ovenlight on your phone, and
> it shows up.
>
> **You:** Can Sam have it too?
>
> **Your agent:** That part's yours. In a terminal, run `ovenlight share chore-chart` and
> answer its questions. It gives you a link to send Sam.

With a connector before 1.2.0, sharing takes a few more steps:
[Share an app](#share-an-app).

## What you get

- **Friends join with a link and a tap.** A friend installs Ovenlight, opens your invite
  and taps Join, with no Tailscale account and no VPN to set up. From a group link
  (Ovenlight 1.1.0 or later with connector 1.2.0 or later), they type their name first.
  The app arrives marked with your name. An app with its own login,
  such as Home Assistant, still asks them to sign in to it.
- **Share one app, not your computer.** A friend's phone reaches only the apps you shared
  with it, and none of your other devices. When you stop sharing, their access to the live
  app ends at once. The next time Ovenlight on their phone goes online, it deletes the app
  there, along with any saved copy and everything the app stored.
- **There's nothing to deploy and no login to build.** The app stays on your computer and
  off the public internet. Ovenlight's connector, a program that runs beside the app, gives
  it an HTTPS address in your Tailscale network and tells it who is calling. Any web app
  that serves plain HTTP on `127.0.0.1` works, whether AI built it or not.
- **Your coding agent puts it on your phone.** Through the connector's MCP server, your
  agent can put the app on your phone, check it and restart it. No MCP tool shares an app
  or makes an invite, so you invite people yourself. An agent with a shell can still run
  any `ovenlight` command you can ([Security](#security)).
- **It opens like an app.** Each app opens from its own icon in Ovenlight, laid out like
  your phone's home screen, and has its own storage.
  Unlock Ovenlight once, with Face&nbsp;ID or your fingerprint, and they all open.
- **It's private, and the phone apps and connector are open source.** There's no
  Ovenlight account, and no ads or tracking code. Phones reach your computer over a
  Tailscale connection built into Ovenlight, so neither you nor your friends need a VPN or
  the Tailscale app. The iPhone and Android apps and the connector are under the Apache
  License 2.0. It's made by [Dimitri Cole Restaino](https://www.dimitricole.com) at
  [Snowy Ghost](https://snowyghost.com).
- **Pilot Light is optional.** From Ovenlight 1.1.0 and connector 1.2.0, it's a
  subscription for the one service your apps use on our servers: a relay that delivers
  their notifications, brings phones the latest copy of your apps while your computer
  sleeps, and can tell your phone when your computer stops answering.
  The people you share with don't need it. Your computer encrypts what it sends so only
  the phones it's meant for can open it ([how](docs/security.md#pilot-light)). The relay's
  code isn't public, and a fork can run a relay of its own
  ([Forking](docs/development.md#forking)). With Pilot Light, a personal invite comes with
  a copy of the app, which anyone with the invite link can open until someone joins with
  it, or until an hour after the invite expires.

## Why not a VPN, a tunnel or a hosting service?

- **A VPN and a bookmark** work for you. A friend would need a VPN app and an account, and
  unless you write access rules for them, they'd reach your computer, not just one app.
  With Ovenlight they install one app, with no Tailscale account or VPN to set up, and get
  only the app you share. Ovenlight drafts the rules for you to approve.
- **A tunnel or an open port** works in any browser, on any phone, but puts the app on the
  public internet, where the app or the tunnel has to keep strangers out. With Ovenlight,
  only devices in your Tailscale network can reach the app, and the connector turns away
  anyone you didn't invite.
- **A hosting service** keeps the app up while your computer is off, but puts the app on
  the public internet. Ovenlight keeps it off the public internet, whether it runs on your
  own computer or a [cloud server you rent](#where-your-apps-run). Either way, that
  computer has to be on and awake while people use the app live.

## How it works

```mermaid
%%{init: {"flowchart": {"wrappingWidth": 400}}}%%
flowchart LR
  you["Your phone"] --> rb & cc
  sam["Sam's phone"] -- "invited to Recipe Box" --> rb
  subgraph computer["Your computer, running the connector"]
    rb["Recipe Box<br>recipe-box.your-tailnet.ts.net"]
    cc["Chore Chart<br>chore-chart.your-tailnet.ts.net"]
  end
```

- **The connector** (the `ovenlight` command, in [`connector/`](connector)) runs on the
  computer with your apps. Built on Tailscale's tsnet, it makes each app its own device in
  your Tailscale network (your tailnet), with an HTTPS address, and passes each request on
  to the app at `127.0.0.1` with headers that say who is calling. It also manages your
  guests and serves the MCP tools your coding agent uses.
- **The iPhone app** (in [`Ovenlight/`](Ovenlight)) has its own Tailscale node, built
  with TailscaleKit. It finds the apps you publish and opens them.
- **The Android app** (in [`android/`](android)) does the same, with a Tailscale node built
  from Tailscale's tsnet.

When you share an app, your friend's phone joins your tailnet as a guest device.
[Security](#security) says what it can reach and how that's enforced.

## Where your apps run

- **Your laptop** is where to start. Your apps work while it's plugged in and awake, and
  once you change [one setting](docs/connector.md#a-laptop-with-its-lid-closed), they stay
  up with the lid closed. To set it up, follow [Get started](#get-started).
- **A computer at home,** such as a Mac mini, a spare PC or an old laptop, can stay on so
  your apps open any time. Your data stays in your house.
  To set one up, see [docs/always-on.md](docs/always-on.md#at-home).
- **A cloud server you rent** works if you can't keep one at home. It's the provider's
  computer, so your apps and their data are stored on its disk, and its terms apply. To
  set one up, see [docs/always-on.md](docs/always-on.md#rented-in-the-cloud).

## What you need

The people you share with only install Ovenlight on their phone. Everything else here is
for you, since you run the apps.

- **A computer that stays on and awake** while anyone uses your apps: a Mac with macOS 13
  or later, logged in to its desktop; a Linux computer with systemd, such as Ubuntu; or a
  Windows 11 PC. Out of the box, a laptop sleeps when you close its lid, and a Mac or a
  Windows PC sleeps when it's idle. You can
  [change that](docs/connector.md#what-the-computer-needs).
- **Ovenlight on your phone,** from the [App Store](https://apps.apple.com/app/id6817561066)
  or [Google Play](https://play.google.com/store/apps/details?id=com.snowyghost.ovenlight).
  It runs on an iPhone with iOS 18.1 or later, or on a phone with Android 10 or later. Your
  friends need the same to join.
- **A Tailscale account.** You sign up for one, but you don't need the Tailscale app on
  your phone or your computer. Tailscale's free Personal plan is for non-commercial use,
  so a business needs one of [Tailscale's paid plans](https://tailscale.com/pricing). Each
  shareable app and each guest's phone is a tagged device, which Tailscale's plans count
  ([pricing](https://tailscale.com/pricing), [details](docs/connector.md#share-an-app)).

[docs/connector.md](docs/connector.md#what-the-computer-needs) says how the connector runs
on each system, including on a Mac without a display. To build either app yourself, see
docs/development.md ([iPhone](docs/development.md#the-iphone-app),
[Android](docs/development.md#the-android-app)). Headscale is supported for
[development](docs/development.md#local-headscale) only.

## Get started

You can start on the computer you have, even a laptop. For apps that open any time, run
them on [a computer that stays on](docs/always-on.md).

Claude Code or Codex can do these steps for you and put a web app from your computer on
your phone, or a welcome app to start with. Paste
[the setup prompt](docs/connector.md#let-your-coding-agent-do-it) into your agent, and it
asks you which app to use, and for the steps that need you, such as signing in to Tailscale.

### 1. Install the connector

On a Mac or Linux, run this in a terminal:

```sh
curl -fsSL https://ovenlight.app/install.sh | sh
```

On Windows, sign in as the account that will own the apps, which must be an administrator.
Open PowerShell with Run as administrator, then run:

```powershell
irm https://ovenlight.app/install.ps1 | iex
```

Never used a terminal? [Here's how to open one](docs/connector.md#open-a-terminal).

The script picks the release for your computer and checks the download, then installs the
`ovenlight` command and keeps the connector running
([what it checks and changes](docs/connector.md#install)). When it's done, open a new
terminal window, so the commands below work as written. On Linux, if it prints a
`sudo loginctl enable-linger` command, run that too, so the connector keeps serving with
nobody logged in and after a restart.

#### Or install by hand

To see each step before it runs, follow these for your computer's system, or
[read the installer first](docs/connector.md#read-the-script-first). On each, the
archive's script installs the `ovenlight` command and keeps the connector running. To
check a download's signature by hand too, follow
[check a download first](docs/connector.md#check-a-download-first).

##### Mac

In Terminal:

```sh
mkdir -p ~/ovenlight-connector && cd ~/ovenlight-connector
curl -fsSL https://downloads.ovenlight.app/connector/latest/ovenlight-connector-macos.tar.gz |
  tar xz --strip-components 1
./install.sh
```

If the script prints a line for your shell profile, as it does on a new Mac, add it:

```sh
echo >> ~/.zshrc
echo 'export PATH="$HOME/.local/bin:$PATH"' >> ~/.zshrc
```

Then open a new Terminal window, so the commands below work as written.

##### Linux

In a terminal:

```sh
mkdir -p ~/ovenlight-connector && cd ~/ovenlight-connector
curl -fsSL https://downloads.ovenlight.app/connector/latest/ovenlight-connector-linux-amd64.tar.gz |
  tar xz --strip-components 1
./install.sh
```

On an Arm computer, use `linux-arm64` in place of `linux-amd64`. If the script prints a
line for your shell profile, add it to `~/.bashrc` and open a new terminal. If it prints a
`sudo loginctl enable-linger` command, run it, so the connector keeps serving with nobody
logged in and after a restart.

##### Windows

Sign in as the account that will own the apps, which must be an administrator. Open
PowerShell with Run as administrator, then run:

```powershell
mkdir $HOME\ovenlight-connector -Force | Out-Null; cd $HOME\ovenlight-connector
curl.exe -fsSL https://downloads.ovenlight.app/connector/latest/ovenlight-connector-windows-amd64.zip -o connector.zip
tar -xf connector.zip --strip-components 1
powershell -ExecutionPolicy Bypass -File .\install.ps1
```

On an Arm PC, use `windows-arm64` in place of `windows-amd64`. The `ovenlight` command
works in PowerShell windows opened after the install.

#### Updating

The connector updates itself, at a quiet moment in the night two days after it first sees
a new release, and sooner for a security fix. `ovenlight update off` stops it. Releases up
to 1.0.9 don't update themselves: run the install command above once.
[docs/connector.md](docs/connector.md#update) has the details, and how to install a
release by hand with its signature checked.

### 2. Publish an app

Public certificate logs list each app's address with your tailnet's name in it, so pick
app names you don't mind people seeing. Settle your tailnet's DNS name before you share
anything: renaming it later stops every shared app opening live for your guests, until you
send each a new invite.

With a coding agent, [connect it](#with-a-coding-agent) and ask it to put your app on your
phone. It puts the app on your phone and asks you for the steps only you can do, such as
signing in to Tailscale.

To publish it yourself, run your app on the same computer, on a port nothing else uses. It
must serve plain HTTP on `127.0.0.1`, and serve static files only from a public folder,
never from the project's folder with its data and code. Then publish it with its port:

```sh
ovenlight publish --port 4317 --name "Recipe Box"
```

Recipe Box becomes its own device in your tailnet, at
`https://recipe-box.<your-tailnet>.ts.net/`. For each new app, `publish` prints a login
link: open it and sign in with your Tailscale account. Ovenlight opens apps only over
HTTPS, so if your tailnet doesn't have HTTPS certificates on yet, `publish` then gives you
a second link, to Tailscale's "Start using Serve" page. Agree there to HTTPS certificates,
the part Ovenlight needs. The page also has a switch for Tailscale Funnel, which starts
on. Ovenlight never uses Funnel, so you can switch it off. Your apps stay off the public
internet either way. If no link comes and `ovenlight doctor` reports no certificate, turn
on MagicDNS and HTTPS certificates in the admin console, under
[DNS](https://console.tailscale.com/admin/dns). Once you store an API access token (see
[Share an app](#share-an-app)), later apps sign in without a login link.
`ovenlight doctor` checks the setup and gives a fix for each problem it finds, and
`ovenlight help` lists every command ([docs/connector.md](docs/connector.md#commands)
explains each).

To have the connector start the app and keep it running, stop your own copy (Ctrl-C in its
terminal). Then, in the app's folder, give `publish` the command
that starts it:

```sh
ovenlight publish --port 4317 --name "Recipe Box" --run 'npm start'
```

No app yet? `ovenlight new "Family List" --dir ~/src` writes a starter app (a shared list
everyone can add to) and says how to run and publish it. To see it work first,
`ovenlight welcome` publishes a ready-made app that greets you by name on your phone. It
adds one device to your tailnet, and `ovenlight unpublish ovenlight-welcome` stops it.

### 3. Open it on your phone

In Ovenlight, tap Connect My Computer (before version 1.1.0, choose Use My Own Computers,
then tap Connect) and sign in with the same Tailscale account. If you've already joined
someone else's app, choose Use My Own Computers in Settings, under the More button, then
tap Connect. If your tailnet has device approval on, approve the
phone and the app (listed as `recipe-box`) in the
[admin console](https://console.tailscale.com/admin/machines). Your apps then appear on
their own. If one doesn't, run `ovenlight doctor` on the computer, and see
[Troubleshooting](docs/connector.md#troubleshooting).

## With a coding agent

The connector is also an MCP server, so your coding agent (Claude Code, Codex and others
that support local MCP servers) can follow Ovenlight's building guide, publish your app,
check it, restart it, read its logs and read the feedback people send. The MCP tools and
the CLI mark as untrusted text what guests write in feedback, the page it was sent from,
and what apps print. Connect the agent on the computer that runs the connector, then ask
it to put an app on your phone. If you build on your laptop and run your apps on a Linux
server of your own, [set up the server](docs/always-on.md#choose-your-setup) and give your
agent the note in [Let your agent send your
apps](docs/always-on.md#let-your-agent-send-your-apps) instead.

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

Any agent connected to the MCP server gets the same tools and the guide. To add only the
MCP server to Claude Code, on a Mac:

```sh
claude mcp add --scope user ovenlight -- \
  ~/Library/Application\ Support/ovenlight/bin/ovenlight mcp
```

On Linux, the path is `~/.local/state/ovenlight/bin/ovenlight` (under `$XDG_STATE_HOME`
when that's set). On Windows, in PowerShell:

```powershell
claude mcp add --scope user ovenlight -- "$env:LOCALAPPDATA\ovenlight\bin\ovenlight.exe" mcp
```

In Codex, Ovenlight's plugin adds the same skill, which runs the connector's commands in
your shell. In a terminal, run:

```sh
codex plugin marketplace add snowy-ghost/ovenlight
codex plugin add ovenlight@snowy-ghost
```

Later, `codex plugin marketplace upgrade snowy-ghost` brings a newer plugin.

To give Codex the MCP server too, on a Mac (on Linux, with the path above):

```sh
codex mcp add ovenlight -- \
  ~/Library/Application\ Support/ovenlight/bin/ovenlight mcp
```

On Windows, in PowerShell:

```powershell
codex mcp add ovenlight -- "$env:LOCALAPPDATA\ovenlight\bin\ovenlight.exe" mcp
```

For another agent, add a local MCP server whose command is the connector's full path, such
as `/Users/you/Library/Application Support/ovenlight/bin/ovenlight` on a Mac, and whose
argument is `mcp`. An agent with a shell can also run `ovenlight doctor --json` and
`ovenlight check <slug> --json`. [docs/connector.md](docs/connector.md#the-mcp-tools)
lists each MCP tool and its arguments.

[![snowy-ghost/ovenlight MCP server](https://glama.ai/mcp/servers/snowy-ghost/ovenlight/badges/score.svg)](https://glama.ai/mcp/servers/snowy-ghost/ovenlight)

## Share an app

Your friend only installs Ovenlight on their phone. To invite someone, run this in your
own terminal:

```sh
ovenlight share recipe-box --to "Sam"
```

The first share sets sharing up. It asks for an API access token, which you create in the
Tailscale admin console under [Settings,
Keys](https://console.tailscale.com/admin/settings/keys) and paste with input hidden.
Create it as your tailnet's Owner or an Admin. A token like that can change your whole
tailnet policy and delete any device, and it's stored on this computer, where your apps
and agents can read it. It lasts at most 90 days. Then `share` asks you to confirm the
owner, shows the exact change it will make to your tailnet policy, and changes nothing
until you type `yes`.

It prints a link, a QR code and a message to send. Sam installs Ovenlight, opens the link
on their phone and taps Join. An invite works once, on one phone, and expires after 7
days. A group link (Ovenlight 1.1.0 or later and connector 1.2.0 or later) works for up to
10 phones for 3 days, and
each person types their name as they join:
`ovenlight share recipe-box --group "Book Club"` makes one. Anyone who has it can join
while it lasts, so share it only in a chat you trust. Once an app is shareable, you can
also share it from your phone: touch and hold it, then choose Share.

Before connector 1.2.0 (`ovenlight version` shows yours), `share` sets nothing up. Store
the token with `ovenlight auth set`, make the app shareable with
`ovenlight publish --slug recipe-box --shareable`, then run
`ovenlight share recipe-box --to "Sam"`.

`ovenlight guests` lists who has access, when each guest last opened your apps, and the
open invites. `ovenlight revoke Sam` removes Sam from every app at once. From inside the app, Sam can send you a note and a
screenshot with Send Feedback, and `ovenlight feedback` lists what arrives.
[docs/connector.md](docs/connector.md#share-an-app) covers the rest, such as token expiry,
removing someone from one app and unpublishing a shareable app, and
[docs/security.md](docs/security.md#the-policy-change) explains the policy change.

## At work

Ovenlight can serve a team's internal apps. Put them on one computer the team controls,
which stays on and awake, and share each with the colleagues who need it. Each app is told
who's calling, so it doesn't need a login of its own. Removing someone ends their access
to the live app at once, and the next time Ovenlight on their phone goes online, it
deletes the app there, along with any saved copy. Know the limits first:

- **It's for phones.** Colleagues open shared apps in Ovenlight on their phone, not in a
  laptop browser. Each phone joins your tailnet as a guest device that reaches only its
  apps, without waiting for device approval.
- **One computer does the sharing.** Only one connector per tailnet can share apps, and
  one person's login owns every app it shares.
- **A Mac or work PC has to stay logged in.** A Mac runs the connector only while you're
  logged in, and so does a Windows PC on a work, school or domain account
  ([details](docs/connector.md#what-the-computer-needs)).
- **Sharing needs a Tailscale admin's credential.** It edits your tailnet's access rules and
  deletes devices, so its API access token must come from the tailnet's
  [Owner or an Admin](https://tailscale.com/kb/1138/user-roles). A token lasts at most 90
  days. An OAuth client doesn't work for this ([why](docs/security.md#the-api-credential)).
- **Everything on that computer is trusted.** Anything that runs as you there, including
  your apps and coding agents, can read every app's data and that admin credential. The
  computer's other accounts can reach every app directly and claim to be anyone.
- **You need a paid Tailscale plan.** Tailscale's free Personal plan is for non-commercial
  use.

Colleagues don't sign in. Each is known by the invite they opened, under the name you gave
them or, from a group link, the one they typed, so removing someone from your company's
identity provider doesn't remove them here. An app can't add your identity provider's
sign-in either, since that [doesn't work](docs/building-apps.md#dont-build-these) inside
Ovenlight. Tailscale's admin console lists each app as a device, but only the sharing
computer knows who can open it. If your team needs more, write to team@snowyghost.com.

## Security

- **Every guest request passes two locks.** Your tailnet policy lets a guest's phone reach
  only the apps you shared with it, on port 443. The connector then checks which device is
  calling and refuses anyone you didn't invite to that app, including other people in your
  tailnet.
- **You approve the policy change.** Sharing shows it to you first. It narrows an
  allow-everything rule so guests don't inherit it, and stops when it can't change the
  policy safely. If the saved policy doesn't match what it wrote, or your app
  nodes stop seeing your devices, it rolls the change back.
- **Invite keys never reach ovenlight.app's server.** The key is in the part of the link
  after `#`, which browsers never send to a server, and the connector stores only its
  hash. The join page's script does read it in the browser
  ([details](docs/security.md#invites)).
- **Apps can trust who is calling**, as long as they follow the
  [app contract](docs/app-contract.md): the connector removes any identity headers a
  caller sends and sets its own from Tailscale.
- **Releases are signed.** The connector installs only updates signed with a release key
  built into it ([how updates work](docs/security.md#updates)). You can check a download
  against the same signed index, with the keys listed in this repository
  ([how to verify](docs/connector.md#check-a-download-first)). Its Windows program and
  scripts are signed by Snowy Ghost LLC.

Ovenlight can't protect you from anything running as you on the computer, such as a coding
agent with a shell or one of your apps. It can do what you can, including reading the
Tailscale API credential that sharing stores there. The computer's other accounts can
reach an app on `127.0.0.1` directly too, so they must belong to people you trust.
[docs/security.md](docs/security.md) has the full threat model, and
[what to do](docs/security.md#if-something-goes-wrong) about a leaked link or credential,
a lost phone, a stolen computer or a compromised app. To report a vulnerability, see
[SECURITY.md](SECURITY.md).

[Questions people ask about security](docs/security.md#questions-people-ask)

## Build apps for Ovenlight

Any web app that serves plain HTTP on `127.0.0.1` works, whatever it's written in, and it
doesn't need a login of its own: the connector tells the app who is calling with headers such as
`Ovenlight-User-Id` and `Ovenlight-Role`. A web manifest gives the app its icon and color
in Ovenlight. Two features need Ovenlight 1.1.0 or later and connector 1.2.0 or later
([it updates itself](docs/connector.md#update)). While the app's computer is asleep or
offline, Ovenlight opens a read-only copy of what you last saw, and guests get copies too
once you allow it ([Keep Warm](docs/app-contract.md#keep-warm-copies)). An app can also
accept links and text that people share into it from other apps on their phone
([Receive a share](docs/building-apps.md#receive-a-share)). Signing in through Google or
another OAuth provider doesn't work inside Ovenlight
([why](docs/building-apps.md#dont-build-these)), and neither do
[a few web features](docs/building-apps.md#what-doesnt-work) such as Web Push.

`ovenlight check <slug>` tests a published app, from the address it listens on to the
files it serves, and says how to fix what it finds.
[docs/building-apps.md](docs/building-apps.md) is the building guide, written for coding
agents first, and `ovenlight guide` prints it. The starter app from `ovenlight new` already
follows it. [docs/app-contract.md](docs/app-contract.md) is the contract itself, including
what an app must do to stay safe.

## Documentation

- [docs/connector.md](docs/connector.md): installing and updating the connector,
  publishing apps, connecting a coding agent, sharing apps, moving to a new computer,
  uninstalling, troubleshooting and every command.
- [docs/agent-setup.md](docs/agent-setup.md): setting up Ovenlight with a coding agent,
  the steps it runs and the ones only you can do.
- [docs/always-on.md](docs/always-on.md): your own server for your apps, at home (a Mac
  mini, a Raspberry Pi or a spare PC) or rented.
- [docs/apps-you-run.md](docs/apps-you-run.md): apps you already self-host, such as
  Grafana or Home Assistant, behind Ovenlight.
- [docs/building-apps.md](docs/building-apps.md): building an app that works and feels
  native in Ovenlight, for coding agents and people.
- [docs/app-contract.md](docs/app-contract.md): what an app behind Ovenlight must do and
  may rely on.
- [docs/security.md](docs/security.md): the threat model, the tailnet policy change,
  logging and privacy.
- [docs/protocol.md](docs/protocol.md): how Ovenlight and the connector talk.
- [docs/development.md](docs/development.md): building the iPhone and Android apps, tests,
  local development, shipping and forking.

## License

Snowy Ghost LLC licenses Ovenlight, this version and every earlier one, under the [Apache
License 2.0](LICENSE); see also [NOTICE](NOTICE). As sections 7 and 8 of the license say,
the iPhone and Android apps and the connector come as is, without warranties, and our
liability for them is limited. They include third-party code under their own licenses,
listed in each release's `THIRD_PARTY_NOTICES.txt` and in the app under Settings,
Acknowledgements. The Android app also includes two Google libraries that aren't open
source. It uses Google Play services for Pilot Light's notifications (through Firebase
Cloud Messaging) and Google Play Billing for its purchases.

Snowy Ghost LLC also licenses two things under [MIT-0](https://spdx.org/licenses/MIT-0.html),
in every version, so you can build apps from them with no conditions from us: the starter
app that `ovenlight new` writes (`connector/starter`), and the code samples in
[docs/building-apps.md](docs/building-apps.md), which `ovenlight guide` prints. The App
Store badge in `site/images` is Apple's artwork, used under Apple's terms, and the Google
Play badge is Google's, used under Google's. The GitHub mark there is GitHub's, used under
GitHub's logo guidelines.

Ovenlight and the Ovenlight icon are trademarks of Snowy Ghost LLC. The licenses above give
no right to use them except to say where the software comes from, so a changed version you
distribute needs its own name and icon.

## Contributing

Ask questions and show what you've built in
[Discussions](https://github.com/snowy-ghost/ovenlight/discussions). Bug reports and ideas
are welcome as issues. We don't accept code contributions yet, so please don't open pull
requests: describe the change you'd like in an issue.

<sub>Apple, the Apple logo, App Store, Face ID, iPhone, Mac and macOS are trademarks of
Apple Inc., registered in the U.S. and other countries and regions. IOS is a trademark or
registered trademark of Cisco in the U.S. and other countries and is used under
license. Android, Google Play and the Google Play logo are trademarks of Google LLC.
Tailscale is a trademark of Tailscale Inc. Ovenlight works with Tailscale and is not
affiliated with it.</sub>
