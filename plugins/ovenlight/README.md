# Ovenlight plugin

Bring the web apps on your computer to your phone, and share them with family and
friends. Send someone an invite link, and they install Ovenlight, tap Join and open your
app on their phone. Your app stays off the public internet and reaches them over a
private connection built into Ovenlight.

This plugin lets Claude Code build apps that feel at home in Ovenlight, put them on your
phone and check how they'll work there. It can also read the notes and screenshots people
send from their phones.

## What you need

- The Ovenlight connector, a small program you install on the computer where you run
  Claude Code: a Mac with macOS 13 or later, a Linux computer with systemd, or a Windows
  11 PC. That computer stays on and awake while anyone uses your apps, and a Mac stays
  logged in. [Install](#install) below has the two ways to set it up. The connector can
  instead go on an always-on Linux computer of yours that Claude Code reaches over `ssh`,
  as [always-on.md](https://github.com/snowy-ghost/ovenlight/blob/master/docs/always-on.md)
  describes.
- A Tailscale account, for the private connection between your computer and your phone.
  Its free Personal plan is for non-commercial use. With connector 1.2.0 or later, the
  first app you publish gives you a link that turns on HTTPS certificates, if they aren't
  on yet. Before that, turn on MagicDNS and HTTPS certificates in the Tailscale admin
  console, under DNS. Ovenlight works with Tailscale and is not affiliated with it.
- Ovenlight from the [App Store](https://apps.apple.com/app/id6817561066) or
  [Google Play](https://play.google.com/store/apps/details?id=com.snowyghost.ovenlight), on
  an iPhone with iOS 18.1 or later or a phone with Android 10 or later.

The people you share with only install Ovenlight on their phone.

The plugin works in Claude Code. In claude.ai chat, the skill loads but the MCP server
doesn't. In Codex, the plugin adds only the skill, which runs the connector's commands in
the shell, and you add the connector's MCP server by hand. Later,
`codex plugin marketplace upgrade snowy-ghost` brings a newer plugin. Another agent that
supports local MCP servers can use the connector's MCP server directly. The
[README](https://github.com/snowy-ghost/ovenlight#with-a-coding-agent) shows how to set
up each.

## Install

First, the connector, on the computer where you run Claude Code. There are two ways:

- **With your coding agent.** Paste the prompt from
  [With your coding agent](https://ovenlight.app/start#agent) into Claude Code or Codex on
  that computer. It adds this plugin too if you don't have it yet, and tells you if it
  couldn't.
- **By hand.** [Install](https://ovenlight.app/docs/connector#install) has the steps for a
  Mac, Linux and Windows. On Linux, if the installer prints a
  `sudo loginctl enable-linger` command, run that too, so the connector keeps serving with
  nobody logged in and after a restart.

If Claude Code on your laptop will send your apps to an always-on Linux computer over
`ssh`, set that computer up instead, connector included, as
[always-on.md](https://github.com/snowy-ghost/ovenlight/blob/master/docs/always-on.md#choose-your-setup)
shows. Then add the plugin on your laptop.

If your coding agent added the plugin, or you installed it from Claude's plugin directory,
you already have it, so skip the install command. Otherwise, open a new terminal window
and run:

```sh
claude plugin install ovenlight --marketplace snowy-ghost/ovenlight
```

If that says it doesn't know `--marketplace`, or there's no `claude` command, start
Claude Code and type `/plugin marketplace add snowy-ghost/ovenlight`, then
`/plugin install ovenlight@snowy-ghost`. In the Claude desktop app's Code tab, `/plugin`
says where to add plugins. Either way, once the plugin is installed, run
`claude mcp remove ovenlight` if you added Ovenlight's MCP server by hand before, so
Claude Code doesn't run two. Then start a new Claude Code session.

Added from Claude's plugin directory on claude.ai, the plugin updates when Claude Code
starts. Installed with the command above, it doesn't update by itself:
`claude plugin update ovenlight@snowy-ghost` brings a newer one, which takes effect when
Claude Code next starts.

If you install the connector on this computer after the plugin, reconnect Ovenlight's
server in `/mcp`.

When you send apps to an always-on computer, finish by pasting the note under
[Let your agent send your apps](https://github.com/snowy-ghost/ovenlight/blob/master/docs/always-on.md#let-your-agent-send-your-apps)
into Claude Code on your laptop. Only that note tells the skill where your server is and
how to send your apps there. The plugin's MCP server won't connect on your laptop, since
the connector isn't there. Leave it: the note has Claude Code run the connector on your
server over `ssh`.

## Try it

- "Make a recipe box for my family and put it on my phone."
- "Check whether Recipe Box is ready for my phone, and fix what isn't."
- "Recipe Box won't open on my phone. Find out why."

New apps start from Ovenlight's starter app, which needs Node 22.13 or later. When Claude
Code publishes a new app, sign in with your Tailscale account on the page that opens in
your browser. If no page opens, use the link `ovenlight status` shows. Once you've stored
a Tailscale API access token for sharing, every app after the first signs in without a
login link. The first time, also open Ovenlight on your phone, tap Connect My Computer
(before version 1.1.0, choose Use My Own Computers, then tap Connect) and sign in with the
same account. Your apps appear on their own, and if one doesn't, `ovenlight doctor` says
why.

## What it adds

- A skill that has Claude Code read Ovenlight's building guide before it builds or changes
  an app, then publish, check and fix the app with the tools below. It leaves signing in
  and sharing to you. The guide is part of the connector you installed, so it changes when
  the connector updates. Where it and the skill differ on a command or how the connector
  works, Claude Code goes by the guide.
- The connector's MCP server, with these tools:
  - `guide`: the guide to building an app that works and feels at home in Ovenlight.
  - `status`: your published apps, their addresses, whether each one answers, counts of
    your guests, invites and feedback, the connector's updates and Pilot Light.
  - `doctor`: checks the whole setup and gives a fix for anything wrong.
  - `check_app`: how one app will look and work on the phone, with fixes.
  - `publish`: makes an app its own device in your tailnet, with an HTTPS address, or
    updates one. Only you can open it until you share it.
  - `unpublish`: stops serving an app.
  - `logs` and `restart_app`: the output of an app the connector runs, and a restart
    after a change.
  - `feedback_list`: the notes and screenshots people send with Send Feedback.

The MCP server can't set the command an app runs, share an app or let anyone in.

## What it runs and connects to

- The plugin's MCP server entry runs `scripts/mcp`, or `scripts/mcp.cmd` on Windows. It
  starts `ovenlight mcp` from where the connector's install script put it, or stops with
  a message saying how to install the connector. Neither script downloads anything.
- The skill has Claude Code run the connector's own commands in its shell, under your
  permission settings: `ovenlight new` to start an app, and `ovenlight publish` with
  `--run` to set the command that keeps an app running. Without the MCP server, it also
  runs `ovenlight guide`, `status`, `doctor`, `check`, `logs`, `restart` and `feedback`
  there. If a sandbox blocks one of these, the skill has Claude Code ask you before running
  it outside.
- The skill has Claude Code read the environment variable `CLAUDE_CODE_REMOTE`, to tell
  whether the session is on your computer, and, to find the connector, `XDG_STATE_HOME` on
  Linux and `LOCALAPPDATA` on Windows. In a cloud session it may offer to save your work
  to a branch.
- When the connector isn't installed, the skill has Claude Code tell you what Ovenlight
  needs and give you https://ovenlight.app/start, where you choose how to set it up. If
  you paste that page's prompt, Claude Code follows
  [Ovenlight's setup steps](https://ovenlight.app/docs/agent-setup), because you asked it
  to. The plugin itself downloads and installs nothing to set up Ovenlight.
- When you send apps to an always-on computer of yours, the skill has Claude Code reach it
  over `ssh`, run the connector's commands there and copy each app to it, as
  [always-on.md](https://github.com/snowy-ghost/ovenlight/blob/master/docs/always-on.md)
  describes.
- `publish` has the connector bring the app's node into your tailnet through Tailscale's
  coordination server. With a stored Tailscale API credential, the connector also signs
  the node in and turns off its key expiry through Tailscale's API. The node sends
  Tailscale's usual diagnostic logs to Tailscale, as Tailscale's own app does, and may
  ask your router for a port mapping (NAT-PMP or UPnP) for direct connections.
- Your phone reaches each app's node over an encrypted connection: directly when
  possible, otherwise through Tailscale's relays, which pass the traffic along but can't
  read it.
- Each app's node gets its HTTPS certificate from Let's Encrypt, which lists the app's
  address in public Certificate Transparency logs. The address holds the app's name and
  your tailnet's name, so pick app names you don't mind people seeing.
- `doctor` checks each node's certificate, and a node without one gets it then. Once
  you've set up sharing, it also checks your stored Tailscale API credential with
  Tailscale's API.
- Checks of your apps go to them at `127.0.0.1`. Feedback, logs and the app list come from
  files on your computer.
- If you subscribe to Pilot Light, the connector also reaches
  `https://relay.ovenlight.app`: it checks in every five minutes while the offline alert
  is on, and sends the notifications and copies it has sealed for your phones and your
  guests', which the relay can't read. With these go the store's record of your purchase
  and a random ID for the computer. After the subscription ends, the connector goes on
  checking whether it's active again: often on the first day, then once each time it
  starts. From connector 1.2.1, it also checks about once a day for up to 100 days.
- The connector, which you install yourself, checks
  `https://downloads.ovenlight.app/connector/latest.json` once a day and installs a signed
  update on its own. `ovenlight update off` stops the installing, not the daily check. The
  plugin adds nothing to that.

Your apps and their data never pass through our servers. The one exception is what an
app's owner sends through Pilot Light, which is encrypted on their computer so only the
phones it's meant for can open it. With Pilot Light, a personal invite to an app that
keeps copies can come with a copy of the app. Anyone with the invite link can open that
copy until someone joins with it, or until an hour after the invite expires. Pilot Light's
relay is the one server of ours the connector reaches besides the downloads. The [privacy
policy](https://ovenlight.app/privacy) has the details, and [Pilot
Light](https://ovenlight.app/privacy#pilot-light) says what its relay keeps.

## Help

See [ovenlight.app/support](https://ovenlight.app/support), ask in
[Discussions](https://github.com/snowy-ghost/ovenlight/discussions), email
team@snowyghost.com, or open an [issue](https://github.com/snowy-ghost/ovenlight/issues).
The plugin is Apache-2.0, from Snowy Ghost. Ovenlight works with Tailscale and is not
affiliated with it.
