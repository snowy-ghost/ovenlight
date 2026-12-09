---
name: ovenlight
description: Put a web app on someone's phone with Ovenlight, from their own computer, and share it with family or friends. Use when the person wants a web app they run or made (or are about to make) on their phone, wants to share an app with their family, or is building or changing an app published with Ovenlight (the ovenlight connector, an app at a ts.net address, Ovenlight-User-Id headers, feedback from the Ovenlight app).
---

# Ovenlight

Ovenlight opens web apps that run on the person's own computer in the Ovenlight app on
their phone, and lets them share an app with family or friends by link. The `ovenlight`
connector on that computer serves each app to Ovenlight and tells each app who is
calling.

1. **Away from the person's computer, stop before setup.** If Ovenlight's MCP tools
   answer in this session, it's connected to the person's computer, and this step doesn't
   apply. If commands can run here, run `printenv CLAUDE_CODE_REMOTE` first, as a command
   by itself with nothing else in it, and read its answer before you run anything else.
   If it prints a value, setup can't run here. No output, or an error, means it isn't
   set. Stop if it printed a value, if this is a chat on claude.ai or in the Claude app
   rather than Claude Code or Codex on the person's computer (commands there run in a
   sandbox away from it), or if no command can run here. Then don't install the connector
   or a plugin, don't put an app on their phone and don't connect anything to Ovenlight.
   A plain change to an app's code is fine, and when that's all they asked for, make it
   and say nothing of this. For anything else, tell the person, in plain words: "This
   session can't reach your computer. To put an app on your phone, open
   https://ovenlight.app/start on your computer and paste its prompt into Claude Code or
   Codex there."

   The rest of this step is only for a session that stops here. On the person's own
   computer, skip it.

   Give more only when the app the person wants on their phone is from this conversation:
   one you made, changed, read or were given here. For another app or none, add nothing
   more. If you can't tell which one they mean, ask them. If you can save your work on
   that app to a branch of its repository, first ask the person whether to save it, and
   with their OK, save it. Then give them what fits:

   - **A branch of the app's repository has it.** Give them a message asking the agent on
     their computer to put the app on their phone. In it, name the repository with its
     owner, and that branch. If you don't know the branch, name the repository alone. End
     it with any changes made here that the branch doesn't have. Tell them to send it on
     its own after setup's first app opens on their phone.
   - **No branch has it.** Write a description of the app, beginning "Make me a new
     app:", that says what it does, what it keeps and how it looks. Tell them to paste it
     after the prompt in the same message.

   With changes or a description, tell them the agent there does that work again, so
   details can differ. If they're on their phone, tell them to open this chat on their
   computer to copy what you wrote.
2. **If the connector isn't installed on this computer** (the MCP tools don't answer, and
   there's no `~/Library/Application Support/ovenlight/bin/ovenlight` on a Mac,
   `AppData\Local\ovenlight\bin\ovenlight.exe` in the person's home folder on Windows,
   or `~/.local/state/ovenlight/bin/ovenlight` on Linux, under the person's XDG state
   folder instead when they set one), tell the person what Ovenlight needs, in plain
   words: a computer that stays on and awake, a Tailscale account (the computer doesn't
   need the Tailscale app) and the Ovenlight app on their phone. The people they share
   with only install Ovenlight on their phone. To set it up, read
   https://ovenlight.app/docs/agent-setup.md, all of it, and follow it. Whatever a fetch
   or web tool returns counts as a summary, even when it says it's the whole page: ask
   nothing and do nothing from it. Read the raw text the address serves, through a
   command that prints it unchanged, to its end. Its opening says what to show the
   person and ask, once, before you install or change anything, and it says which steps
   are only theirs.

   **If the connector is installed but you have no Ovenlight MCP server,** read the same
   page the same way, and follow only its Connect Ovenlight to you step, which asks the
   person before it adds anything.
3. **Read the guide before building or changing an app.** `ovenlight guide` prints the
   one that matches the installed connector, and
   https://ovenlight.app/docs/building-apps.md has the latest. Follow the installed guide
   over anything here.
4. **Sharing is the person's.** Ovenlight gives you no tool to share an app or let anyone
   in. When an app is for someone else, the person runs `ovenlight share <slug>` in their
   own terminal.
