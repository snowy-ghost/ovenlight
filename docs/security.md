# Security

What Ovenlight protects, how, and where its limits are.

This page describes Ovenlight 1.1.0 and connector 1.2.1 (Ovenlight's Settings and
`ovenlight version` show the versions you have). Earlier versions lack much of what it
describes, Keep Warm and Pilot Light included, and the protections that matter most say
which version brings them. On a phone with an earlier version, the gaps need a page that
sets out to use them, so open apps from people you trust, and share only apps whose code
and packages you trust.

## Threat model

Ovenlight is built so that:

- **A guest gets one app, not your computer.** A guest's phone joins your tailnet, but
  can reach only the nodes of the apps it was invited to, on port 443, and sees none of
  your devices unless one of your own rules lets a device reach guest devices.
- **Nobody else in your tailnet gets in.** The connector admits the owner and guests who
  claimed an invite to that app, and answers 403 to everyone else, including people you
  share a node with through Tailscale.
- **Websites can't act through an admitted device.** Identity comes from the device, not
  a cookie, so any page open on an admitted device could otherwise act as that device.
  The connector refuses such requests (see [The proxy](#the-proxy)), except top-level
  link navigations, which is why an app's GETs must
  [change nothing](app-contract.md#make-get-change-nothing).
- **The app can trust who is calling**, as long as it listens only on `127.0.0.1`, reads
  each request body in full, and guards requests that reach it straight: it checks their
  `Host`, sends no CORS headers, and gives a request without identity headers the owner's
  rights only from its own pages
  ([app-contract.md](app-contract.md#guard-requests-that-come-straight-to-the-port)).
- **The connector changes your tailnet policy only on your yes.** It edits the policy
  only when you make an app shareable, unpublish a shareable one or run `setup-sharing`,
  and only after it shows the exact change and you type `yes` in a terminal
  ([The policy change](#the-policy-change)).
- **Only a signed release updates the connector.** It installs only a release that an
  index signed with one of its built-in release keys names and checksums, so the download
  server can hold updates back but can't choose what runs. Whoever can sign a release,
  get code onto master, or take over a Mac that builds or signs it, can still run code on
  your computer ([The release keys](#the-release-keys)). `ovenlight update off` opts out
  ([Update](connector.md#update) has what that means).

Out of scope: anything running as you on the computer, a coding agent with a shell
included, can do what you can. On Windows, that includes administrator rights
([On the computer](#on-the-computer)). An app a sandboxed agent writes is no exception:
the connector runs an app's code as you, outside any sandbox. Run the connector as root
only from root's own login, such as `su -`, `sudo -i` or a service: a shell reached by
`sudo`, or by `su` without `-`, can keep another account's environment (a Mac's `sudo`
keeps its HOME), so that account may already control what runs there. A tailnet admin can
change the policy (from connector 1.2.0, the connector warns: [Later
changes](#later-changes)), and an app that
listens on a LAN address can be reached around the connector. The computer's other
accounts can reach an app on `127.0.0.1` directly too, and while an app is down, one can
listen on its port and get the requests the connector forwards there, identity headers
included. One that can change an app's folder, or a tool it runs, can change the code the
connector runs as you (on Windows, a folder made at a drive root, such as `C:\dev`, is
one every account can change). An app's folder is only as private as the folders above
it. From connector 1.2.0, `ovenlight new` refuses an app folder, or the nearest folder
above it, that another
account could change ([On the computer](#on-the-computer) has each check and what it
misses), but nothing checks a folder you publish with `ovenlight publish`, or a folder or
parent that changes later. So the computer's other accounts must belong to people you
trust, and any service running under an account of its own, such as a database server,
must be one you trust. And every device signed in to Tailscale as you, such as a server
you keep on or a NAS, reaches your apps as you, along with everything on it: its other
accounts and its containers included. Their other accounts must belong to people you
trust too, and run only containers you trust on those devices.

The connector's nodes send logs to Tailscale and may open a port mapping on your router:
[What goes to Tailscale](#what-goes-to-tailscale) has the details.

## Check it yourself

Each of these takes a few minutes and needs nothing from us.

- **Your invite never reaches ovenlight.app.** `curl -sI https://ovenlight.app/join`
  shows the join page's policy: `connect-src 'none'` and `form-action 'none'` in its
  Content-Security-Policy, and `Referrer-Policy: no-referrer`. The invite is in the part
  after the `#`, which a browser never sends.
- **The home, Support and Privacy pages run no script.** `curl -sI https://ovenlight.app/`
  shows `script-src 'none'`, so no analytics code can run there.
- **A download is ours.** [Check a download first](connector.md#check-a-download-first)
  checks it against the keys in [allowed_signers](allowed_signers).
- **No one else in your tailnet gets in.** Open one of your apps from a device signed in
  as someone else in your tailnet: the connector answers 403, "This app is private to its
  owner." A guest's device that hasn't joined with an invite gets "You're not invited to
  this app." ([identity.go](../connector/identity.go) decides,
  [proxy.go](../connector/proxy.go) answers.)
- **A guest reaches only the apps they're invited to.** In your tailnet policy,
  Ovenlight's rule for each app lets `tag:ovenlight-guest-<slug>` reach only
  `tag:ovenlight-app-<slug>`, on port 443
  ([policy.go](../connector/internal/policy/policy.go)). From connector 1.2.0, while any
  rule lets guests reach more, `doctor` warns and the connector stops inviting
  ([below](#later-changes)).
- **Pilot Light can't read what it delivers.** From Ovenlight 1.1.0 and connector 1.2.0,
  [connector/seal](../connector/seal/seal.go)
  encrypts each message and copy on your computer, so only the phones it's meant for can
  open it. A personal invite's starter copy opens for anyone with the invite link, until
  someone joins with it, or until an hour after the invite expires ([Starter
  copies](#in-the-mailbox)). The link carries its key, so whoever controls ovenlight.app
  could open a starter copy whose link opens in a browser ([Invites](#invites)).

## Questions people ask

**Why not `tailscale serve` and share the device?** That works when your friend uses
Tailscale: they make an account, install Tailscale, accept your share and open the
address in a browser. With Ovenlight they install one app and tap Join. Each app is its
own device in your tailnet, so they reach that one app, on port 443, and the app is told
who's calling.

**Is the store app this code?** We build it from this code, but no one outside can check
an App Store or Google Play build byte for byte, since the stores sign and repackage what
they ship. [development.md](development.md) shows how to build the phone apps yourself.
You can check the connector on your computer: its releases are signed, and
[Check a download first](connector.md#check-a-download-first) checks one.

**What if Snowy Ghost, the company behind Ovenlight, stops?** Your apps run on your
computer and reach phones over your own Tailscale network, not through us, so apps
you've shared keep opening on phones that have Ovenlight. Pilot Light would stop, and so would connector updates and the one-line
installers, though the connector still builds from GitHub. Invite links open through
ovenlight.app, so a guest would paste the link into Ovenlight instead. Everything of ours
that runs on your devices is under the Apache License 2.0. Pilot Light's relay runs on
our servers, and its code isn't public. Ovenlight does need Tailscale.

**When I stop sharing, is it gone?** The connector stops serving them at once, and
removes their phone from that app, and from your tailnet when it has no other app of
yours ([Revocation](#revocation)). Ovenlight on their phone removes the app and its data
the next time it connects, though a copy Pilot Light left there can stay for up to 30
days by the phone's clock. And no one can take back what they
already saw, saved or screenshotted.

**Isn't auto-update a backdoor?** An update installs only a release signed by one of the
two release keys built into the connector, one behind Touch ID and one kept on paper. A
new release waits two days, which guards against a taken-over download server, not
against us, and one we mark as fixing a security problem installs at once.
`ovenlight update off` stops installing, while it still checks daily and tells you when
the release you run has a known security problem. So, as with anything that updates
itself, you trust whoever has those keys, and you can
[check a download](connector.md#check-a-download-first) yourself.

## Two locks

Every guest request passes two independent checks:

1. **The tailnet policy.** Each shareable app has its own pair of tags. A guest device
   carries `tag:ovenlight-guest-<slug>` for each app it holds, and the policy lets that
   tag reach only `tag:ovenlight-app-<slug>` on port 443. So a guest's phone reaches only
   the apps it was invited to, whatever the connector does.
2. **The connector's WhoIs check.** For every request, the connector asks the tailnet who
   the calling device is. The owner is an untagged device of the owner's login: the one
   recorded when an app first became shareable, or else the user who owns the app's node.
   A guest is a device tagged as a guest of this app, with an active claim on it.
   Anything else, unknown included, fails closed.

The admin API on port 8443 is owner only by the same WhoIs check, and the policy closes
it to guests as well.

## The policy change

Making an app shareable edits your tailnet policy file. `ovenlight share` does it before
an app's first invite, and `ovenlight publish --shareable` does it alone. It first names
the local port guests will reach. While no owner is recorded, it then asks one line:

```
Owner: you@example.com, guests see you as "You". Type yes to record:
```

The owner is the login behind your app nodes, taken from the running connector. `--owner`
and `--owner-label` set it instead, on `share` or `publish --shareable`, and only while
no owner is recorded. `publish --shareable` needs `--owner` when the connector isn't
running. The label follows the [name rules](#invites) a guest's name does, whether you
type it or it comes from your Tailscale display name or login. `doctor` warns about a
label an earlier connector saved that breaks them, and says how to change it. The owner
is recorded only once the policy change is applied.

It then reads your policy file and devices, prints the exact diff and a safety report,
and changes nothing until you type `yes`. It asks in a terminal only, with no `--yes`,
and drops anything typed or pasted before the question showed. The safety report names
every rule that lets one of your devices reach guest devices. After your `yes` it reads
the device list again, and changes nothing if the plan would now be different.

Only one connector per tailnet can share apps. Each keeps its own guest records, while
tags and a guest's phone reach across the tailnet, so two would mix up each other's
guests. Making an app shareable is refused while a device in the tailnet carries an app
tag and isn't one of this connector's own app nodes, which it knows by the node ID in its
saved state. That includes another computer's node for an app with the same slug, and a
node this computer left behind when its saved state was lost. The refusal names the
device and says what to do: delete it in the admin console (Machines) if nothing runs it
any more, or make apps shareable on the connector it belongs to. The list of unclaimed
phones shows only guest devices of this connector's apps.

### What it adds

- `tagOwners` for `tag:ovenlight-app-<slug>` (the app's node) and
  `tag:ovenlight-guest-<slug>` (guests invited to it), owned by `autogroup:admin`.
- One rule letting `tag:ovenlight-guest-<slug>` reach only `tag:ovenlight-app-<slug>` on
  443.
- The app tag in your own rule letting you reach the app nodes on 443 and 8443 (a tagged
  node no longer counts as your own device). The first shareable app adds that rule.

Ovenlight writes new rules only to `grants`, next to your `acls` if your file uses those
(Tailscale applies both). It never deletes a guest rule you added a key to (such as
`srcPosture`).

Tag names are compared without regard to case, as Tailscale reads them in lowercase, so
a tag spelled in other case counts as the same tag.

### What it narrows

From connector 1.2.0, on a tailnet that still allows everything (`"*"` to `"*"`), it
narrows that rule to
`autogroup:member` and `autogroup:shared` reaching `autogroup:member`: your devices still
reach each other, the people you share devices with keep their access, and guests neither
inherit it nor see your devices (a device you can reach shows up as a peer to it). It
narrows no other rule on its own. Earlier connectors narrow it to `autogroup:member`
alone, so the people you share devices with lose their access, and the plan says so.

With that rule narrowed, an exit node, a subnet route or a tagged device you add later
needs its own place in the rule's destination: `autogroup:internet`, the route, or the
tag. The rule stays narrowed when you stop sharing your last app, and from connector
1.2.1 the plan says so once no guest device is left. You can then change it back yourself.

### What it refuses

It stops, and prints the edit to make by hand, when:

- from connector 1.2.0, the policy has neither `acls` nor `grants`, which Tailscale reads
  as every device
  reaching every other: the edit spells that default out as a rule
  (`"grants": [{"src": ["*"], "dst": ["*"], "ip": ["*"]}]`) for Ovenlight to narrow;
- narrowing the allow-all rule would cut off something you have: tagged devices, rules
  with tag sources, subnet routes or exit nodes;
- any other rule has a `"*"` source;
- a rule would let guest devices reach more than their apps;
- a source can't be classified (IP sets, unknown autogroups);
- `nodeAttrs` could give guest devices more than client-side settings (NextDNS, App
  Connector domains and the like);
- `autoApprovers` could approve a guest device, or App Connectors could run on one;
- a guest device could take on other tags;
- anyone but admins may apply an Ovenlight tag;
- a key in the file isn't plain ASCII, since a JSON reader may take it for another key.

A destination it can't classify counts as reaching guests in the report.

### How it writes

It edits the file in place, so comments and formatting stay, and running it again
changes nothing. It validates the new policy with Tailscale, writes with `If-Match` (a
concurrent edit makes it stop), keeps the old policy as a backup in the state directory
(`policy-backups/`), reads the policy back,
checks that your app nodes still see your devices, and rolls back to the backup if any of
that fails. Without the connector running, only the read-back is checked. A write whose
answer is lost counts as applied only if the policy reads back as written. The rollback
is conditional on its own write, so if someone edited the policy in between, it stops and
leaves their edit alone.

### Later changes

- A policy you keep in git needs Ovenlight's tags and rules copied there too, or the next
  push takes them out, and guests can't open your apps. From connector 1.2.1, `status` and
  `doctor` say when a shareable app's rules are gone, and no invite to that app is made
  until `ovenlight setup-sharing` puts them back.
- `setup-sharing --rollback` restores the last backup, unless, while a guest device or an
  open invite exists, the backup would let guest devices reach more than their apps or
  (from connector 1.2.0) has neither `acls` nor `grants`. From connector 1.2.0, it saves
  the policy it replaces in `policy-backups/` as `<time>.hujson.replaced`, and names that
  file.
- From connector 1.2.0, the connector rechecks the live policy on its first guest sync,
  then hourly while an
  app is shareable or a guest device or an invite key that may still join is in the
  tailnet, and before every new invite. `status`, `guests` and `doctor` warn, and it
  refuses new invites, while a rule lets guest devices reach more than their apps or the
  policy has neither `acls` nor `grants`. It never edits the policy for this: `doctor`
  says what to change (for a policy with no rules, the allow-all grant above, then
  `ovenlight setup-sharing`), and a refused invite on the phone points to it. Earlier
  connectors check the policy only when they change it, so check it yourself after you
  edit it.
- `setup-sharing --owner <login>` changes the recorded owner. The new owner gets a rule
  of their own letting them reach the app nodes, and the earlier owner's rule stays as
  it is, with a note in the plan; remove it in the admin console when they no longer
  need it. From connector 1.2.1, an app you stop sharing leaves that rule too, and any
  other of the same form for someone who isn't the owner. The connector's identity check
  turns away anyone but the recorded owner and guests, whatever such a rule allows. From
  connector 1.2.1, the connector also forgets a Pilot Light purchase the earlier owner's
  phone gave it. Pilot Light is on again once the new owner's own phone gives it one.
- `setup-sharing --remove <slug>` takes an unshared app's tags and rule out of the
  policy. Unpublishing a shareable app offers (after `yes`) to do the same, unless the
  connector didn't confirm the unpublish in time; it then says to run `--remove` later.
  That policy change is refused while a rule Ovenlight doesn't manage, such as a guest rule
  you added a key to, still uses the app's tags. From connector 1.2.1, an app whose tag is
  on a device that isn't this computer's keeps its tags and rule, since another computer
  may serve it now.
- `ovenlight unpublish` removes the app's guests and cancels its open invites, at once
  or when the connector next runs. From connector 1.2.1, an app that is only missing from
  `config.json`, because the file was lost, restored or edited, keeps its guests on
  record. They can't open it until you publish it again, and `ovenlight unpublish <slug>`
  removes them. If the app list is lost, put back a copy of `config.json` before you
  publish anything.
- Until the connector has removed an unpublished app's guests and open invites,
  publishing the same slug again is refused, from the terminal and the MCP server alike,
  and making it shareable is refused before any question about the owner or the policy:
  start the connector (or wait for it) and run the command again.
- Unpublishing a shareable app also deletes its node from the tailnet with the stored
  API credential, and its node state on the computer, even when the connector didn't
  confirm the unpublish. Without a working credential the node stays, offline, and
  `unpublish` says to delete it in the admin console (Machines): until then, no other app
  can be made shareable.

### Tagging the app's node

After the policy change, the connector turns the app's node into a
`tag:ovenlight-app-<slug>` node: it mints a short-lived tagged key, deletes the old node
from the tailnet (freeing its name) and logs a new one in under the same name. A new app
published with `--shareable` starts tagged. There is no command to undo it.

Until the node carries the tag, `share` refuses the app; if tagging failed, run
`publish --slug <slug> --shareable` again. The same goes for a shareable app whose node
loses its login: `status`, `doctor` and the log say to run it, rather than showing a
login link, which would sign the node in untagged.

## The API credential

`ovenlight auth set`, and the first `share` with none stored, read the secret from
standard input with input hidden, never from the command line. Each takes only a
Tailscale API access token and refuses an OAuth client's secret, since a client can't
share apps. Tailscale lets an OAuth client mint an auth key only for the
exact full set of tags the client holds, or for tags its own tags own
([Tailscale](https://tailscale.com/kb/1068/tags)). `autogroup:admin` alone owns each
app's two tags ([What it adds](#what-it-adds)), and Ovenlight mints each of sharing's
keys with one tag, the app's or its guests'. A client given both tags is refused each
key, and no client can mint both kinds.

The credential is checked against the API, and refused if its tailnet has none of the
running connector's shareable apps (with none shareable, none of its apps), then stored
in `credentials.json` beside the app list, readable only by you
([On the computer](#on-the-computer)). The connector refuses to use one anyone else can
read or write. `auth status` shows its type, a fingerprint, the tailnet and the API URL,
never the secret. `auth status --check` also tries it against the API. `auth remove`
deletes it. `auth set --api-url` works only in development (`OVENLIGHT_DEV=1`). A stored
credential the connector can't use, such as an OAuth client from an earlier connector or
a file anyone else can read or write, is refused wherever it's read, and `status`,
`auth status` and `doctor` say why (`sharing.credentialError` in `status --json`) until
you store a token or remove it.

With an API access token whose user is the owner, a new app that isn't shareable logs in
as you with a single-use, 10-minute key instead of the browser (the first app on a fresh
install still signs in through the browser). Its key expiry is then turned off; a failed
attempt is logged and tried again every hour until it works, so a new credential takes
effect without a restart. A node of yours that signed in through the browser gets the
same once it runs, while a credential is stored. `doctor` warns when a node's key expires
within 30 days.

## Invites

- `share` mints a single-use key tagged `tag:ovenlight-guest-<slug>` that expires in 7
  days. The key is preauthorized, whatever the tailnet's device approval setting, so a
  guest's phone never waits for your approval (with Tailnet Lock on, it waits for your
  signature: [connector.md](connector.md#if-your-tailnet-uses-tailnet-lock)). The
  connector refuses and deletes any key Tailscale
  returns, for an invite or an app node, that isn't tagged, reusable or preauthorized as
  asked, lasts longer than asked or never expires. If the delete fails, the refusal names
  the key to delete by hand. On Headscale, a key that never expires is refused and
  expired rather than deleted, and if expiring it fails, the refusal says so.
- A review invite, for an app store's review (`share --review`, terminal only;
  [development.md](development.md#app-review-invites)), has a reusable key instead, valid
  for 90 days, and up to 10 devices can claim it. Its key is deleted once the tenth has,
  so a leaked review link admits up to 10 devices to that app until it expires or you
  cancel it. While the key works, any number of devices can join your tailnet with it,
  but the connector refuses one that hasn't claimed, and `guests` lists it for you to
  remove. Removing one of its devices doesn't keep that phone out while places remain:
  it can join again and claim. To end it, revoke the person or the invite's ID.
- A group link (Ovenlight 1.1.0 or later and connector 1.2.0 or later), for a group chat
  (`share --group "Family chat"`, or from Ovenlight), has a reusable key too, valid for 3
  days, and up to 10 devices can claim it. A group
  link is a credential that admits up to 10 devices for 3 days, so anyone who sees the
  chat, or a message forwarded from it, can join until it's full, expires or you cancel
  it. A phone that already belongs to someone joins as that person, and any other as
  whoever types their name on it. From connector 1.2.1, the connector asks you to confirm
  the person by ID before it makes an invite for someone who named themselves this way,
  or moves a device onto them. It also asks before it moves their device onto someone
  you've already shared with. You confirm in a terminal with `--confirm`, and the refusal
  there gives the command. The connector refuses a name that's taken here or that it
  couldn't show safely, by the rules in [protocol.md](protocol.md#post-__ovenlightclaim).
  A name that merely looks like another isn't refused, so apps tell you apart from guests
  by role, never by name. The refusal tells whoever holds the link that a name is taken
  here, so each phone learns that at most 3 times per link, and is then refused it. The
  link as a whole tells that at most 30 times, 3 for each of its places, and then takes
  no one new, whatever name they type: only a phone that already belongs to someone you
  share with still joins, as that person, which tells no name. The counts live in the
  connector's memory, so a restart starts them again. When you remove someone who joined
  with a group link, from any phone or your computer, Ovenlight cancels the link: from a
  reset phone or any other, they could join with it again as someone new, and nothing
  they bring tells them apart. Deleting their device in the Tailscale admin console
  doesn't cancel it, since a device can leave the tailnet for reasons other than a
  removal. Everyone else who joined keeps the app, and the link stays listed as canceled,
  with the reason, until it would have expired. The invite itself belongs to no one: it
  never tags a phone ahead of its claim and has no starter copy. Its key is deleted once
  the tenth device has claimed, when it's canceled, or by the sync once it expires.
  Revoking the invite's ID removes every device that joined with it.
- A leaked group link is bounded twice. Its places cap who can join the app. And while
  its key works, any number of devices can join your tailnet with it without claiming,
  each a tagged device the connector refuses. So the sync cancels a group link, deleting
  its key, once more of the app's guest devices that joined after the link was made have
  stayed unclaimed than there are places left on the app's open invites, counting its
  other group links (before connector 1.2.1, on this link and the open invites that aren't
  group links). That can also happen when more people than you planned for join while this
  computer sleeps. A device counts only after 5 minutes unclaimed, timed while this
  computer is awake, since Ovenlight claims within seconds of joining and keeps trying
  for 25. The count spans all of the app's group links, so one link's strays also cancel
  the app's other group links made before they joined, and a restore from before some
  guests claimed makes their devices count too. `guests` and Ovenlight's People & Sharing
  show why it was canceled. The connector doesn't delete those devices: Tailscale doesn't
  say which key a device joined with, so it can't tell a stranger's from a phone that
  joined with another invite and hasn't claimed yet, or from the phone of a guest whose
  claim a restore lost. They stay listed as unclaimed for you to remove in the admin
  console, and reach nothing meanwhile. Each counts as a tagged device toward your
  Tailscale plan's allowance, which charges for more, until you remove it.
- The connector records the invite with the key's SHA-256, never the key.
- The link carries the key in its fragment, so it never reaches the website that hosts
  the join page ([protocol.md](protocol.md#invite-links)).
  The page's own script reads the key in the browser, though, so whoever controls
  ovenlight.app could take any invite opened in a browser: on a computer, in an app's
  own browser, from a pasted link, or on a phone where the link didn't open Ovenlight.
  They could also change the files that have phones open these links in Ovenlight, so
  that every invite opens in the browser.
- A device belongs to one person. A device already admitted to any of your apps can only
  claim that person's invites; any other invite stays unused. The exception is an invite
  for someone who has never had a device, opened on a phone that holds another of your
  apps: the invite becomes the phone's person's, and the phone gets the app. Ovenlight
  claims it through the other app's node when the phone can't reach this one yet. That
  covers inviting someone you already share with under a new name, and two people
  sharing one phone. Only that invite moves, and each key still opens only its own app,
  so holding one invite never grants another's app. A phone that already has the app
  gains nothing, so the invite stays open for whoever else it was meant for, unless it's
  a newer review invite for the phone's own person: the phone moves onto it from the
  older one and takes one of its places. A review invite never becomes another person's,
  and no invite settles onto a phone whose person the owner took off that app.
- Making an invite with `share` takes a terminal, and the MCP server can't share at all.
  That guards against accidents, not intent: it keeps the MCP server and any shell without
  a terminal from making an invite by mistake. An agent that means to share isn't stopped
  by it, since a program running as you can do whatever you can.
- `share --cancel <id>` withdraws an unused invite, or a review invite or group link with
  places left (devices that joined with it keep the app), and deletes its key. If the
  delete fails (an expired API token, say), the connector refuses the invite at once,
  retries the delete on each sync, and `--cancel` says the key still works until then.
- When the person already has a phone in your tailnet for another of your apps
  (`--existing` or `--person`, or chosen in Ovenlight), Ovenlight reuses it rather than
  joining again: `share` adds the new app's guest tag to that device, as does a claim
  from a phone that joins after the invite was made. Canceling the invite, or letting it
  expire, takes the tag back.
- **Another control server.** An invite can come from a control server other than
  Tailscale's, and Ovenlight warns before joining. From version 1.1.0, it refuses one that
  names a `ts.net`
  network, since only Tailscale's control server does, but that check covers only
  Tailscale's names: two custom control servers can still claim each other's app hosts,
  and the phone refuses the later invite as the same app. Earlier versions only warn.
- **The names on the join sheet** (who sent the invite, for which app, and for whom) come
  from the link, so whoever sends it can write anything there. From version 1.1.0, once a
  guest joins, Ovenlight shows the owner's, the app's and the guest's own names as the
  owner's
  computer gives them, so those are the ones to trust. An invite to an app the phone
  already has shows that app's own names instead, though a failed Join Again names the
  link's. When the owner's name is that of someone who already shares apps with this
  phone, and none of those apps are on the invite's network, the sheet also says the
  invite comes from a different network and shows the app's address. Earlier versions take
  the guest's own name from the link, show the link's names for an app the phone already
  has, and don't flag a different network.

Ovenlight never asks you to approve a guest's phone, though with Tailnet Lock on,
Tailscale needs you to sign it ([connector.md](connector.md#if-your-tailnet-uses-tailnet-lock)).
Guests join under random device
names, so you couldn't tell whose phone was waiting, and approving it would be a rubber
stamp. What protects you is the invite: it works once (a review invite or group link, on
up to 10 devices), for the days given above, and only for one app, since the policy lets
its guest tag reach that app alone. You can remove anyone at any time. If a stranger uses a forwarded
link first, a single-use invite doesn't work for the guest you invited, and your guest
list shows who has it, so you can remove them. An invite for someone you already share
with (`--existing` or `--person`, or chosen in Ovenlight) makes whoever claims it that
person: a stranger who claims it first gets that person's place in the app, with what
the app keeps for them, their Keep Warm copy and the app's notifications for them, and
your guest list shows the stranger's phone as one more of theirs.

When an invite was opened on someone else's phone, `guests --move` (in a terminal) or
"This is someone else" in Ovenlight's People & Sharing puts that phone, with every app it
holds, under another person. Apps see it as that person from its next request, since its
open connections end. When it is the only phone its person ever had, everything that
person did was done on it: moved to someone new, the person is just renamed, and moved to
someone you already share with, it takes their ID. Either way the old name's open invites
go to a new person under that name, so they still reach whoever they were for and not
this phone, and their starter copies are built again for that person. Whenever the phone
takes another person's ID, its feedback moves with it, its notification registrations
follow it, so the old person's notifications stop reaching it, and the old person's Keep
Warm copies and recorded paths for its apps are deleted from this computer before the
move is saved. So the old person's other phones lose their copy of each of those apps
until one of them next opens it with this computer reachable. The move keeps whether the
old person opened each app's start page and when the app began refusing it, so a refusal
that began before the move still ends their copy. If the deletion fails, the move is
refused, and `ovenlight guests --move` and the phone show
`nothing moved: <name>'s Keep Warm paths for <slug> can't be deleted on this computer: <error>`.
With Pilot Light the next mailbox round the relay takes wipes the copies this phone held
as the old person, whatever the pace or the clocks. The connector sends a wipe again
until the relay takes it. While the relay answers busy or not at all, it waits at least 5
minutes between tries, more when the relay asks for that. The holds after a refusal, or
once the day's room for revocations is spent, are under `GET /v1/pilot-light` in
[protocol.md](protocol.md#port-8443-the-admin-api). If this computer lost its mailbox
ledger after sending the copies, or this move takes the phone back to the person an
earlier move took it from and this computer restarted between the two while it couldn't
save to disk, the phone instead keeps them until the new person's copy reaches it, 30
days at most by its clock ([Keep Warm](#keep-warm)). In any case the phone deletes them
as soon as it next reaches this computer at the app's saved address and learns it's
someone else, even one on screen or while the app can't make the new person's. A phone
moved twice, or moved while the mailbox holds a wipe naming its last person (Keep Warm
turned off and on again, say), still holds a wipe naming someone else until the mailbox
takes the one naming the new person: usually seconds after the move, or about 20 minutes
when a large upload is already under way over a slow connection, or 5 minutes or more
while the relay is busy. After the restart above, it holds that wipe until the new
person's copy lands. If it
reaches this computer meanwhile as the new person and fetches that person's copy
directly, that wipe deletes the copy once. The move's own wipe can do the same if the
phone fetched the copy before the wipe was made, or within a minute after (longer while
the relay is busy), since that copy can be older than the wipe. Either way the copy comes
back at the phone's next fetch from this computer or with the mailbox's next copy. The
phone keeps, for each app, the person this computer last took it for, and opens or takes
only that person's copies: a mailbox copy for anyone else is refused and deletes the copy
held, since a copy made before a move can't be told from one made after a move back. Its
tags follow the new person's open invites. What it did inside an app as the old person
stays in that app's own data, which Ovenlight can't reach. A phone can't be moved to
someone you took off an app it holds, and one that joined through a review invite can't
be moved at all.

## Revocation

`ovenlight revoke` stops serving the guest at once, open requests and streams included.
It then takes this app's tag off the device if it still holds another of your apps, and
otherwise deletes it from the tailnet, even when an open invite to that person for
another app lists it. That invite still works: the phone joins again to claim it. If
Tailscale can't be reached or refuses the credential, the connector keeps the change on
record and makes it on a later sync, a restart in between included. When
the API doesn't find the device (it may be gone, or the credential may be another
tailnet's), `revoke` and a removal on the phone say so instead of reporting it deleted.

Every 3 minutes, and on `guests --sync`, the connector compares its guests with the
tailnet's devices:

- with a working API credential, a device deleted in the admin console removes that guest
  once two device lists in a row both lack it, the second fetched at least half a sync
  interval after the first (within about 6 minutes);
- with or without one, each running app's node reads its own network map, and a guest
  device the map lacks, or holds only with an expired key, on two reads at least 90
  seconds apart gets nothing more of that app: no new copy, no notification, and with
  Pilot Light its phone's copy is turned off. The guest stays listed, and `guests`,
  `status` and `doctor` name them, until a guest sync with a working credential removes
  them or you run `revoke`. Once a read holds the device again, its copies and
  notifications go again. A node that isn't running, or a read that fails, changes
  nothing. So a policy change that keeps a guest's device from an app turns their copy
  off too, usually within about 6 minutes (about half an hour when a large upload is
  already under way over a slow connection), until the policy lets it back;
- the guests of an app you unpublished are removed, and its open invites canceled;
- unused invites expire;
- a group link is canceled once more unclaimed guest devices joined after it was made
  than there are places left on the app's open invites, its other group links included
  ([Invites](#invites));
- a guest device whose tags don't match the apps it holds is put right. From connector
  1.2.1, it keeps a tag that nothing on record explains, as after an older backup is
  restored, and the connector still refuses it that app.

A guest device that never claimed an invite is listed as unclaimed (`unclaimed` in
`GET /v1/guests`, and in `guests --json`, which prints the same view with what others
chose fenced). The connector refuses it; remove it in the admin console if you don't
expect it. Keys of used, canceled and expired invites are deleted, retried until the
tailnet confirms it. When a sync fails, `status` and `guests` say why, and suggest
`ovenlight auth set` when the API turned the credential down (401). `status --json` has
the reason as `sharing.syncError`, and `sharing.stateError` when the guest records can't
be read.

A guest who leaves in Ovenlight stays in your guest list until you remove them
([development.md](development.md#guests)). Their phone's device can stay logged in to
your tailnet, holding no apps, data or keys, until your connector takes the phone's word
that it left, 30 days at most.

Connector 1.1.4 and earlier start an app's node on its last saved network map when your
tailnet policy grants the `cache-network-maps` node attribute, which Tailscale enables
only on request. Until Tailscale's servers answer (in moments, or for as long as they
can't be reached), such a node still lets in a guest whose device you deleted in the
admin console, or whose tag or access you took away there, while the computer was asleep
or off. Removing a guest in Ovenlight isn't affected. Connector 1.1.5 and later never
start on a saved map.

Connector 1.1.4 and earlier run Tailscale's peer API server on each app's node. Through
it, a guest's device could have the node look up names on your computer's own networks,
such as your router's DNS or a company's. It reached no app and no data. Connector 1.1.5
and later build Tailscale without that server, as the phones do ([On the
phone](#on-the-phone)).

## The proxy

- HTTPS on port 443 with the node's real `ts.net` certificate, to `127.0.0.1:<port>`
  only.
- **Target.** From connector 1.2.0, a request whose target's path doesn't start with
  exactly one `/` gets 400,
  such as a `CONNECT` request's `host:port` or `//other.example/x`. An opaque target, or
  a path starting `//`, would reach the app as another host's URL, which it may take for
  its Host.
- **Host.** The request must carry the node's own MagicDNS name; any other `Host` gets
  421. This blocks DNS rebinding.
- **Cross-site requests** get 403, except top-level link navigations
  ([app-contract.md](app-contract.md#cross-site-requests) has the exact rule).
- **Headers.** Every incoming identity and forwarding header (app-contract.md lists the
  [identity](app-contract.md#identity-headers) and
  [forwarding](app-contract.md#forwarding-headers) ones) is dropped, spelled with any
  punctuation for a hyphen too, because some frameworks map an underscore or a dot to the
  same variable as the hyphen. The connector then sets identity and forwarding headers
  itself.
- **Upgrades.** Only WebSocket upgrades pass; any other gets 400, since a protocol such
  as h2c would carry requests past these checks.
- **Bodies.** A request with a body goes to the app with `Connection: close`, so an app
  that answers without reading it can't take it for a request of its own, as long as the
  app honors that header ([app-contract.md](app-contract.md#read-each-request-body)).
- `/__ovenlight/` never reaches the app.
- **Admin API.** Owner only, after the same `Host` check (from connector 1.2.0, the target
  and cross-site checks too), and
  requests that change something need `X-Ovenlight-Request: 1`
  ([protocol.md](protocol.md#port-8443-the-admin-api)).

## Keep Warm

This needs Ovenlight 1.1.0 or later and connector 1.2.0 or later.

While an app's computer can't be reached, Ovenlight shows a read-only copy of it
([app-contract.md](app-contract.md#keep-warm-copies)). A copy holds app data, so it is
kept as carefully as the app's own:

- **Whose view.** The connector makes each person's copy from their own requests, asked
  again with their own identity headers, so a copy holds only what that person can open
  anyway. It hands a person only bodies their own copy names. Guests get copies only once
  the owner turns them on, in a terminal. With Pilot Light, a person invited by name also
  gets a starter copy until they join, unless Keep Warm is off (see
  [Starter copies](#in-the-mailbox)); a group link gets none.
- **What stays out.** Answers marked `Cache-Control: no-store`, every path whose query
  has a parameter that may hold a secret, and every redirect to one or to a `#` fragment
  are never kept. From connector 1.2.1, a file the app serves as a download and an answer
  carrying `Clear-Site-Data` aren't kept either. No cookie is sent or kept.
- **On the computer**, copies are in the state directory, as private as the rest of it
  ([On the computer](#on-the-computer)), and marked to stay out of backups: Time Machine
  leaves them out, and so do the Linux tools that honor a `CACHEDIR.TAG`. Windows has no
  such mark. A person's copy, and the paths recorded for it, are deleted when they're
  removed, when the app's setting no longer covers them, when the app is unpublished, and
  when the connector is uninstalled with a current release's uninstall script. After an
  update passes its trial, the connector usually replaces the script in
  `~/ovenlight-connector` (under Program Files on Windows) within a minute. An older
  script leaves the `copies` folder (see [connector.md](connector.md#uninstall)). Even
  when no phone of theirs asks again, a copy goes once it's 30 days old, and so does a
  path the person hasn't used for 30 days. Both go once the person hasn't opened the app
  for 30 days, however often their phone asks.
- **On the phone**, a copy lives with its app's data: kept out of backups, and deleted
  with the app, when its data is cleared, when sharing ends or the app is unpublished,
  when the connector says there's none, and once it has gone without a new one for its
  app's limit: 30 days, unless the owner set as few as 2
  ([connector.md](connector.md#keep-warm)). Each copy carries the limit its app had when
  it was made, so a change reaches a phone with its next copy. The phone counts those
  days on its own clock from when it fetched the copy. A copy from the mailbox counts
  from when the app's computer made it, if that's earlier, so that computer's clock
  running behind shortens the copy's time by as much, and running ahead can lengthen it
  by up to as much, but never by more than how old the copy was, from when its computer
  made it, when the phone took it. `ovenlight doctor` warns of either once the clock is
  more than a day off the relay's. The phone keeps a copy only while its clock reads
  between a day before the moment it counts from and its limit after that moment, so each
  time someone sets the clock back, the copy stays that much longer. One whose page is
  open as its time ends stays until that page closes or comes on screen again, or
  Ovenlight next comes to the front, so nothing is taken away mid-read. One whose time
  ends while the phone is locked can wait for it to be unlocked, then goes when a fetch
  ends or Ovenlight comes to the front. It still holds only what the app's computer
  already sent that phone. On iPhone it's readable only while the phone is unlocked. On
  Android, the copy and each of its bodies are sealed (AES-GCM, each under its own name)
  with a key in Android Keystore. From Android 15 that key works only while the phone is
  unlocked. Android advises against such a key on earlier versions, so on Android 10 to
  14 a copy is protected like its app's data: encrypted, and readable from the first
  unlock after a restart. After an update to Android 15, Ovenlight's first launch deletes
  the copies made before it and makes the new key. If that key stops working, the next
  fetch deletes every copy and makes a new key. Until a copy from the mailbox is kept,
  whether it's waiting on the relay or staged while the phone is locked, it opens with
  the phone's push key for the app, which works from the first unlock after a restart, on
  both phones. A guest keeps their copy until Ovenlight on their phone next goes online
  and learns of it, for its copy's limit at most, by its clock.

Showing a copy at the app's own address takes three things on the iPhone:

- **A front proxy.** Each node's web views reach the node through a SOCKS5 proxy of
  Ovenlight's own. It listens on loopback with a random credential, a new one each time
  it starts listening, so no other program on the iPhone can use it. Each app's data
  store presents that credential under a username of its own, so the proxy knows which
  app's view a connection comes from. While a copy shows, only its own app's view reaches
  the copy server, and every other connection goes to the node, other apps' connections
  to the same host included. As the copy opens or closes, the proxy closes that view's
  open connections to the app, because WebKit keeps using a connection after its proxy
  changes. It passes only TLS, so no page reaches a tailnet host in plain HTTP, on any
  port.
- **A copy server.** While the copy shows, a TLS server on a loopback port answers for
  the app's address. It serves only connections the front proxy opened and announced, and
  only that app's host.
- **A certificate made on the iPhone.** The copy server presents a certificate for the
  app's host, made when the copy opens with a key of its own. Both are in the Keychain
  only until Ovenlight has made the identity the copy server uses, since Keychain items
  outlive the app. Ovenlight's trust check accepts it only for the app's own host on
  port 443, only while that view shows the copy, and only those exact bytes. Any other
  certificate gets WebKit's usual check. WebKit remembers a certificate it accepted for
  the rest of its session, so the route is what keeps it away from the live app: the
  app's address reaches the copy server only from the view that shows the copy, only
  while it shows, and each switch waits until the page on screen has given way to an
  empty one.

WebKit takes that certificate only because Ovenlight's Info.plist excepts `ts.net` from
App Transport Security with `NSExceptionAllowsInsecureHTTPLoads`, Apple's documented key
for overriding a server's trust. The exception lets a web view's own trust handler decide
for `ts.net` (only Keep Warm's does). It would also let plain HTTP through, so Ovenlight
refuses any `http` load of a `ts.net` name, in its web views and in its own fetches of an
app's name and icon, and the front proxy passes only TLS. Apps on other domains get no
copies.

On Android, the app's own web view answers its copy, from `shouldInterceptRequest`, so
there's no server, port or certificate. It answers only the app's host, over HTTPS on
443. Anything else the page asks for, another host or port or a WebSocket, goes to the
node, and while the copy shows, the node refuses the view everything: the app's route is
cleared. Opening, the live page gives way to an empty one before the copy answers
anything, so it never runs at the copy's address. Going live, the copy's page is replaced
by an empty one before the route comes back, so nothing the copy's page sends reaches the
live app, and a view dropped while it showed its copy keeps the route cleared a second
longer.

## Pilot Light

This needs Ovenlight 1.1.0 or later and connector 1.2.0 or later.

Pilot Light's notifications, offline alert and mailbox pass through two services that
aren't the owner's: Snowy Ghost's relay, a Cloudflare Worker, and the phone's push
service (Apple's, or on Android, Google's Firebase Cloud Messaging). Neither can read
them. The relay's code isn't public. What keeps it from reading anything is in this
repository: the bullets below and
[connector/seal](../connector/seal/seal.go).

- **Sealed on the computer.** Each phone makes a key pair for each app and keeps the
  private keys on that phone only: an iPhone in its Keychain for this device only (under
  a hash of the app's host, since Keychain items outlive the app), an Android phone in
  Ovenlight's own storage, sealed with an Android Keystore key and left out of backups.
  It gives each app's connector only that app's public key, over the
  tailnet. The connector seals each message for each device
  with HPKE (RFC 9180: DHKEM(X25519, HKDF-SHA256), HKDF-SHA256 and ChaCha20-Poly1305),
  and only that device's key for that app opens it. A phone shows a message only as the
  app whose key opened it, and an offline alert only from one of the owner's own apps, so
  a message from someone who shares one app with you can't open, or sit in the
  notification group of, another app. Its words, the app name shown with them included,
  are the sending owner's own. No
  public key reaches the relay, so it can't seal a message of its own, and only a sealed
  message chooses what a tap opens. On an iPhone, though, the relay can still send an
  alert in words of its own under Ovenlight's name. The extension shows one it can't open
  quietly. One sent without `mutable-content` skips the extension, so iOS shows it as
  sent, with its sound and any level short of critical. One marked time sensitive comes
  through a Focus unless time-sensitive notifications are turned off for Ovenlight or for
  that Focus. Android drops any message it can't open.
- **What the relay, Apple and Google see:** device tokens, sizes and times. To Apple, a
  generic alert ("Ovenlight", "New notification") that the iPhone replaces once it opens
  the message. To Google, only the sealed message as data, which the Android phone opens
  and shows itself. Never an app's name or the text. The relay knows which computer sent
  it, by its random ID, the purchase that pays for it, and the push grant it carries
  (below), which tells a phone's apps apart without naming them. After a purchase, or a
  restore that finds one, the owner's phone itself sends the relay a test notification
  request, again until one reaches the phone, with the purchase and its push address,
  from the phone's own IP address. It also keeps, for 30 days, a hash of each address a
  connector sent alerts to, to hold its notifications to 15 phones, with 5 more places
  kept for the owner's offline alerts. A guest's device can use up the 15 by registering
  new addresses, but not the 5, and only addresses with a grant their phone allows take
  one. An address keeps its place for 30 days after its last alert, the owner's own
  phones included. The connector sends the owner's registrations first, and the relay
  frees an address that its push service answers is gone, or whose phone allows nothing
  (no binding, or no grant left). A phone that takes back one app's grant but still
  allows another keeps its place. Someone holding enough real addresses, each bound at
  the relay, can still fill the rest. Phones past the line get no alerts until a place
  frees, and `ovenlight pilot-light` counts the alerts not delivered.
- **Push grants.** A token alone gets nothing through the relay: it sends to an address
  only with a grant for an app the phone there allows, by a grant derived from the
  phone's private key for that app ([protocol.md](protocol.md#push-grants)). The phone
  hands a computer its address only with that grant, once the relay has confirmed it.
  Every phone that uses an app whose computer has Pilot Light, a guest's included, tells
  the relay its grants from its own IP address: it claims its address, answers the
  challenge the relay pushes there (at most one in each 10-minute window and six each UTC
  day), and sends its set under a secret it made, again whenever the set changes, once
  when a challenge reaches it while it's registered, and at least every 300 days while in
  use. An answer may also give back a ticket made from the address and that secret under
  a relay key, which the phone keeps with its secret and sends with its later sets, so
  that relay can keep a flood of made-up requests from holding back a registered phone's
  changes. It proves nothing the secret doesn't and is useless without it, and the relay
  keeps nothing for it. A phone with no Pilot Light computer and no purchase of its own
  never does. One whose computer's purchase was refused is still told for about a day
  after the first refusal that the computer has Pilot Light, so it keeps its row until it
  next reaches that computer after that. For each address, under a hash of it, the relay
  keeps a hash of that secret, a counter, a hash of each grant the phone allows (mixed
  with the secret's, so it matches no other row's), when it last pushed a challenge there
  and how many that day, and the day the address was last used: no token, key, computer
  or purchase. It deletes the row when the push service says the address is gone, when
  the phone unbinds it (as when its token changes), or 400 days after its last use. A row
  no phone bound holds only the challenge's time and count, until the end of the UTC day
  of the last challenge. Removing an app from Ovenlight and Sign Out take the app's grant
  away at the relay as soon as the phone reaches it, even with the computer off, and so
  does a removal by the app's owner once the phone learns of it. A computer that kept the
  address then gets `not_allowed`, and its connector drops the address. Someone who knows
  an address can spend that day's challenges, holding back a phone that lost its row
  until the next day. The relay may also push a challenge itself when a computer names an
  address with no row, or one whose phone allows nothing, so a phone that lost its row
  registers again once one of those challenges reaches it. Someone who knows a registered
  phone's address can make it send its set once for each challenge, at most six times a
  day, which tells them nothing and changes no grant. A grant doesn't tell the relay
  which app it's for, so a guest who also shares an app of their own can hand another
  owner's connector the address and grant of someone using the guest's app, as the
  guest's own. That owner's messages to the guest then reach that phone, which can't open
  them: an iPhone shows the relay's generic text quietly, and Android drops them.
- **The purchase.** The owner's phone gives each of the owner's connectors its Pilot
  Light purchase as the store that sold it proves it (`apple:` and the App Store's signed
  transaction, or `play:` and Google Play's purchase token), over the tailnet, and the
  connector keeps it in its state directory without reading it. The relay checks it,
  Apple's signature on every request or the purchase with Google Play, so no account is
  needed. Whoever holds the proof can use the relay as that purchase, so the phone gives
  it only to devices on the owner's tailnet that are signed in as the owner or tagged as
  app nodes (`tag:ovenlight-app-*`). Any admin of that tailnet can make an app node. So
  in a tailnet shared with other admins, any of them could collect the proof, along with
  the push address, grant and offline alert settings the phone sends with it. The relay
  limits each purchase to ten connectors, 100 messages a minute and 2,000 a day. Each
  phone a message reaches counts once, across all of the owner's apps and computers, a
  offline alert's all-clear included. So that no one app takes the whole day, each
  connector holds each of its apps to 1,000 phones in any 24 hours
  ([app-contract.md](app-contract.md#notifications)), counted in memory, so a restart
  starts the count again. Each connector names itself to the relay by a random ID, and
  anyone holding it and the proof can act as that computer at the relay, so the ID stays
  between the two: no output, log or agent tool result shows it. When support closes a
  purchase to the computers its owner names, it names each by its computer code, a
  one-way hash of the ID that `ovenlight pilot-light` prints. Closing is also how to free
  places someone took with a leaked proof: every place the close doesn't keep frees at
  once. Buying Pilot Light again isn't a sure way to free them, since a renewed purchase
  usually keeps its computers. The relay asks the store about a purchase that counts once
  a week, and again after the store notifies it of a change. So a refund ends Pilot Light
  within about an hour of the store's notice while a connector is in use, and within a
  week if no notice comes.
- **The offline alert** is sealed ahead of time: every five minutes the connector hands
  the relay an alert sealed for each of the owner's phones, and the relay sends it once
  when two check-ins go missing. A phone shows an offline alert older than 53 minutes
  (counted from the end of the quiet hours sealed with it, if any) or arriving more than
  5 minutes before those hours end, an app's message older than a day, or any message it
  has already shown, quietly, with no sound or banner, so a replay or an alert sent early
  interrupts nobody. The all-clear that follows the alert is sealed the same way. Both
  carry the relay's time, which the connector takes at most a day ahead of the computer's
  clock, so a relay that lies about the time can keep an alert news for about a day
  beyond when an honest one would have to send it (about two days after it was sealed,
  with the longest quiet hours).
- **What else the relay learns from the offline alert:** the end of the owner's quiet
  hours, as a time, on each check-in whose alert would land in them, and roughly when
  they start: a computer awake then starts sending that time about 11 minutes before they
  begin. It learns when the connector stops, from a last check-in that holds the alert
  15 minutes for a restart (so the alert of a stop that never comes back arrives about 26
  minutes after it, and after a Stop on Windows, which sends no last check-in, on the
  usual schedule), and when the watch ends for good (an uninstall, an update rolled back,
  or a stop with the alert no longer wanted), from the stop that ends it.
  It also learns that it sent this computer's alert, which it keeps to answer with
  `alertedAt` until the connector sends that back, for up to 30 days. Each computer has a
  random ID that the alert and its all-clear carry in the clear as their collapse key, so
  the relay and Apple can tell that two messages concern the same computer, but not which
  computer it is. Google never gets it.
- **Apps on the computer** notify through a server on `127.0.0.1` with a token of their
  own, which the connector puts in the environment of each app it runs. The token is
  made when the app first needs one and lasts for the connector's whole run, through the
  app's restarts, and is new each time the connector starts. A token reaches only its own
  app's people. The server checks `Host` and answers
  no CORS preflight, so a web page can't use it. `ovenlight notify` goes through the
  control socket, like every other command.
- **Who registers.** Only Ovenlight itself: the connector refuses a registration that
  carries `Origin` or `Sec-Fetch-Site`, so no web page, not even the app's own, can send
  someone's notifications to a device of its choosing.
- **Removal.** A device's registration goes once it no longer reaches the app: when a
  guest is removed, for every device of an unpublished app, and once the
  [sync](#revocation) finds the device deleted from the tailnet (within about 6 minutes).
  A guest's device needs a stored API credential for that.
  Yours goes with or without one, once the network maps of this computer's running app
  nodes show it gone.

### In the mailbox

With Pilot Light, the connector also leaves each person's Keep Warm copy with the relay
for each of their phones registered with this computer, so that phone can open it while
the computer is asleep, whether or not it takes pushes. That is app data kept for weeks
somewhere that isn't the owner's, so it is sealed like a message.

- **Sealed on the computer.** Each answer in a copy is encrypted with AES-256-GCM under a
  key of its own. The list of paths, with each answer's key and SHA-256, is sealed with
  HPKE, as messages are, to that device's key for the app, and stored under a name
  derived from that key. The relay keeps only ciphertext. A name is the only way to an
  object, and there is no listing.
- **What the relay sees:** sizes, times, how many objects each connector keeps, which
  answers are equal within one connector, and the IP address of each phone that fetches,
  which can tie one guest's phone to several owners, as its push token already can. A
  phone fetches only for apps whose computer has Pilot Light, as its connector last
  answered the phone's registration. Its requests name only `Ovenlight` as their user
  agent, with no build, OS version or language of the phone's. This computer fetches too,
  only to check whether a `removed`, an `off` or an empty starter of its own landed when
  its write was not confirmed (see Removal, below).
- **What the relay can do:** withhold or delete objects, and wake phones. It can't read,
  forge or roll back a copy: each list carries a sequence number the phone checks, and a
  404 never wipes anything. Only a sealed record wipes a copy, and one the relay holds
  back and serves late can wipe a copy the phone fetched directly since, once (see
  Removal, below). The relay paces wakes per phone token, two an hour across every
  computer, as Apple asks, and counts only wakes for apps the phone allows. When no wake
  reached the phone in the last hour, the next goes to whichever purchase asks. Otherwise
  the purchases waking it take turns: one woken there more recently than another that
  asked in the last 2 hours waits until that one is woken, so one purchase's computers
  asking all the time can't hold both wakes. For that it keeps a hash of each purchase
  that asked to wake a phone, beside a hash of its token, for 2 hours after its last ask.
  Another computer's copies and removals can still wait for a later wake, or until the
  phone next opens. Nothing is exposed.
- **Removal.** Removing a guest, or unpublishing an app, seals a `removed` record for
  each of that person's devices the mailbox holds a copy for, and turning copies off, or
  an app's node losing sight of a guest's device ([Revocation](#revocation)), seals an
  `off` record naming the person the phone reaches the app as. A phone with only a direct
  copy (of an app the mailbox leaves out, or before its first mailbox copy) drops it, 30
  days at most by its clock ([Keep Warm](#keep-warm)): after a removal, when Ovenlight
  next goes online, and after copies are turned off, when it next reaches this computer,
  whose 404 deletes it. A phone no `off` reaches keeps its copy until it next reaches
  this computer and takes its answer as things now stand, 30 days at most by its clock.
  That happens when this computer lost its mailbox ledger before the change and has sent
  that phone nothing through the mailbox since, or when a restore from an older backup,
  or a crash while this computer couldn't save to disk, took away what called for an
  `off` the relay hadn't yet taken, and the phone held no registration with this computer
  then. A restore from a backup taken before an app began refusing
  a person's start page has the connector find that refusal again, and the 10 minutes
  after which it ends their copy start over
  ([app-contract.md](app-contract.md#keep-warm-copies)). Until the `off` goes again, that
  person's phone can keep their own copy, or be sent it again over an `off` that landed
  after the backup, since the restored ledger says the phone holds it. Each record is
  kept for 30 days by this computer's clock, and the wake that tells a phone of it
  carries the record itself, so the phone can act on it with no network. A wake that
  carries a record differs from one that announces a copy, so the relay can tell that a
  computer revoked something on that phone, and Apple or Google that the phone had
  something revoked, though not what or for which app. A phone takes a `removed` or an
  `off` by its sequence number alone, however it's dated, so a computer clock set back
  can't keep either out. So an `off` the phone hadn't taken when it fetched a copy
  directly from this computer deletes that copy once, if the phone reads it before the
  mailbox's next copy for that phone takes its place on the relay. A mailbox copy that
  lacks the phone's start page, which the phone hadn't taken, deletes a copy fetched
  directly the same way, once. The copy comes back at the phone's next fetch from this
  computer or with the mailbox's next copy, so while the computer is asleep it stays gone
  until the computer wakes. A relay that holds back an `off` and everything after it for
  that phone, then serves the `off` later, can do the same, once for each `off` held
  back. When the write of a `removed`, an `off` or an empty starter isn't confirmed, the
  relay can refuse the resend, naming its sequence number as one it already holds. If
  this computer made that write since it last started, it reads back the object there and
  counts the write as landed only when the bytes are exactly what it sent. Otherwise this
  computer sends it again under a higher number, so an `off` that had landed lands again
  and can delete a copy fetched directly since, once. A removed guest keeps what their
  phone already had, at most 30 days by its clock,
  and can't open answers made later. Answers that are equal share a chunk name across
  people, so a removed guest can still ask the relay whether an answer their phone once
  held is still in someone's copy, and learn when a shared page changes, though nothing
  new about it. A relay that refuses or withholds the record can keep a removed guest's
  copy for those 30 days. While the purchase doesn't count, the relay takes no record or
  index, so a removal made then reaches it only if the purchase counts again. Otherwise
  the copy goes with the rest at Retention's 30 days, and the phone drops its own within
  30 days by its clock ([Keep Warm](#keep-warm)).
- **Starter copies.** An invite link carries the connector's signing key (`sign`) only
  where the connector writes that invite's starter itself (Pilot Light active, Keep Warm
  not off, and not a group link), and only once the relay holds the starter's name for
  this computer. The relay gives a name to the first connector that writes there, so
  before the link exists the connector writes an empty starter at it, which a phone opens
  as none. If the relay hasn't taken it about 10 seconds after the connector sends it,
  the link goes without `sign`. The name stays this computer's until its hold ends (see
  Retention). Once the invite closes or goes to someone else, or Keep Warm turns off, the
  connector puts an empty starter in the starter's place at the next mailbox round.
  Someone who relays a link carrying the connector's `sign` can replace it with a
  key of their own, but they can't write at its name, so that only keeps the starter
  away. A made-up `host` gets no starter either: a phone opens a starter only for a host
  among its tailnet peers, and a guest's tag reaches only the owner's app nodes. A guest
  who already has another of the owner's apps gets no starter for a new one while the
  owner's computer is off, since a phone opens a starter only for a claim that registered
  a new node. Three cases leave a name free while a phone may still look there. A link
  that went without `sign`, as a group link always does, may point at a name the
  connector doesn't hold. A claim can still be pending when the name's hold ends, with
  the owner's computer unreachable all that time. And a lost mailbox ledger forgets the
  names of invites already closed. Someone holding the link could then upload a starter
  signed with a key of their own: until the claim lands, the phone shows their pages at
  the app's real address, under the owner's name. A starter copy opens no other site or
  app on either phone (a link, `window.open` or a form to another site is refused, since
  the phone's browser would load it over the phone's own internet), but the pages can say
  anything. Their scripts can still send what the pages show, or what the person types,
  to a server the forger picks: on both phones through the WebRTC gap in a frame's first
  document (see [On the phone](#on-the-phone)), on iOS 26 also through WebTransport, and
  on Android also through DNS prefetch. That is no more than the same person gets by
  sending their own invite in its place. The claimed app then starts in a fresh data
  store. The phone derives the starter's name and key from the link's auth key, and opens
  a starter only when that key signed it and it names the link's host and invite, so a
  starter sealed again under another invite's key opens nowhere. A starter is built as
  the person invited, and the app is asked, as them, only for the start page, where it
  redirects, and the owner's paths without a query that the answers kept so far name, in
  full or relative to the file they appear in, and for a script or its data also relative
  to the page (a script the page loads, data the script fetches). It keeps those that
  aren't pages (HTML, or of no declared type) and answer the person invited exactly as
  they answer the owner, status and headers included. So the owner's searches and
  personal pages never reach them, nor the path of any page the owner opened, nor an
  owner's path that merely answers everyone alike, such as a search in a path segment or
  an upload's unguessable URL, unless the app's own answers to the person invited name
  it. A leaked link opens the starter until the invite is claimed or canceled, as it can
  already join, since either empties it in the same round. If an update's trial fails and
  a connector before 1.2.0 goes back, a claim or cancel made under that version empties
  the starter when the update is tried again the next night, even if that trial fails
  too. Past the invite's expiry Ovenlight no longer opens it, but other software holding
  the link still can, until the owner's computer next reaches the relay or the name's
  hold ends (see Retention). Once the subscription has ended, a claim or cancel no longer
  empties it, and the relay keeps it as Retention says. The connector builds no starter
  for a group link: it belongs to no one, so there's no one to build it as.
- **Retention.** A phone opens a starter only until the expiry the connector signs into
  it, by the phone's clock: the invite's, plus an hour's claim grace. The relay deletes a starter within an
  hour after its name's hold ends, which is 30 days after the invite expires and at most
  92 days after the link was made. It deletes everything a connector keeps 30 days, and
  up to an hour, after the connector last wrote with a purchase that counts. A starter
  whose name's hold hasn't ended by then loses its contents but keeps its name, empty,
  until the hold ends, so no one holding its link can take the name while the computer is
  away. For a guest's phone with no registration on this computer, as once Leave or
  Remove takes the app off it, the relay deletes the answers of the last copy sent to it
  when the connector next writes its list of copies, and keeps that copy's sealed list of
  paths, or an `off` or removal that took its place, until 30 days after the connector
  last sent to that phone, by this computer's clock. From connector 1.2.1, when
  `push.json` is lost or damaged, the connector registers your own phones again from its
  record of the copies it sent them. A guest's phone whose registration this computer
  lost keeps any copy it holds, 30 days at most ([Keep Warm](#keep-warm)), and is sent
  its current one after Ovenlight next comes to the front while this computer answers, as
  the mailbox's pace and the day's writes allow
  ([app-contract.md](app-contract.md#keep-warm-copies)).
- **On the phone**, a copy from the mailbox is checked against its hashes and kept like a
  direct one. A wake that comes while the iPhone is locked keeps the ciphertext until it
  is unlocked.

## Feedback

Only Ovenlight itself posts feedback: the connector refuses a post with `Origin` or
`Sec-Fetch-Site`, which a web page's requests carry, so an app's own page can't post in
its viewer's name. Owner and guests can post to `/__ovenlight/feedback`:

- a note of up to 4000 characters, with control characters other than newlines and
  tabs stripped;
- a whole PNG screenshot up to 5 MB, at most 8192 pixels a side, at most 32 times as tall
  as it is wide, and as many pixels as 4096 by 4096 (half that for a 16-bit PNG);
- 30 an hour and one at a time per person. An upload that fails or is rejected still
  counts toward the 30; one refused because the person's last upload is still running
  doesn't.

When the inbox is full (1000 items or 500 MB), a new item replaces its sender's oldest, or
the oldest overall if the sender has none there. From connector 1.2.1, a guest's item
never replaces one of yours, and past 500 MB only items with a screenshot go, never a
plain note. With only yours there, one guest's item is kept past the limit until the next
guest's. Each time the connector starts and reads the inbox, it deletes any file in the
feedback folder that no item names, so the limit covers the whole folder.
`ovenlight feedback` lists the inbox with the screenshot paths, and `status` shows the
count and when the latest three came, from the owner or a guest.

## On the computer

The connector keeps everything as you, in the places connector.md's
[table](connector.md#what-it-installs) lists for each system: the app list with the
API credential beside it, and the state directory, with each node's keys and
certificates, the guest and invite records, the feedback inbox, the Keep Warm copies, the
policy backups and the control socket. Other accounts on the computer, apart from
administrators, can't read them:

- **macOS and Linux:** the directories are mode 700 and the files 600, and the installed
  service runs the connector with umask 077. Every release creates these folders at 700
  (`bin`, which holds only the connector's binary, at your umask's mode), so only a
  folder someone changed has other access. From connector 1.2.0, each time the connector
  starts, and before an
  update swaps in a new release, it narrows its state directory and the apps' log folder
  to 700 when no other account can write into them but others can read or enter them,
  such as at 755, and logs `made <dir> yours alone (mode was <mode>)`. It does the same
  to the app list's default folder each time it loads the list. Run as root, it leaves
  all three modes as they are, so one others can read or enter is used as it is. A folder
  another account can write into is left as it is and refused (see below). Earlier
  connectors check only the API credential file's mode. The apps the
  connector starts inherit its umask, so the files they create are readable only by your
  account too, unless an app sets other permissions itself. A connector you start in a
  terminal, and its apps, keep that terminal's umask. The modes keep out the computer's
  other accounts, not programs running as you, and the control socket answers any process
  of yours. So only a coding agent's sandbox can keep its commands from reading the API
  credential and node keys or using the socket: its policy has to keep them out of the
  app list's folder and the state directory, where the socket is.
- **Windows:** the state folder is in `%LOCALAPPDATA%`, which only you, SYSTEM and the
  Administrators group can open, and what the connector writes there inherits that. A
  state folder the connector makes itself grants only you, and each file it saves
  atomically (the app list, the credential, the guest records) gets its own. Windows
  ignores Unix modes, so the check before using the credential reads its access list
  instead, and refuses one that grants reading (from connector 1.2.0, or writing) to
  anyone but you, SYSTEM or the Administrators group, the counterparts of root. From
  connector 1.1.6, the state folder also carries a mandatory label that keeps programs
  below medium integrity from reading what it holds, not only from writing to it, and
  from connector 1.2.0, `ovenlight doctor` warns when the state folder lacks that label.
  Windows' default label stops only the writes, so before 1.1.6, a sandboxed program
  running as you can read the connector's credential and node keys, as the
  [threat model](#threat-model) says of any program running as you. A sandbox that runs
  commands as you at medium integrity with a write-restricted token, as Codex's
  unelevated one does, can still read the state folder, like your other files, and can
  delete files in it and in `bin`: so it can stop the connector or keep it from starting,
  but it can't command it or stand in for it. That holds while the folders the sandbox
  can write to leave out your home folder itself, as they do when you start the agent in
  a project's folder. The `bin` folder, which holds only the connector's release
  binaries, and on Windows their license notices, gets Windows' default label, so a
  program below medium integrity can still find and run `ovenlight.exe`. A config file
  you name with `--config` keeps the label of the folder you put it in.
- **The control socket**, `ovenlight.sock` in the state directory, takes the commands
  `publish`, `share`, `revoke` and the rest. It is a Unix socket on every system, Windows
  included, and only you can use it. On macOS and Linux its mode is 600. On Windows,
  Windows itself checks the socket file's access list and label when a program connects,
  and the state folder's when one puts a socket there. So another account, a program
  below medium integrity, one in an AppContainer and one whose restricted token doesn't
  list your account can neither connect nor, while the state folder is yours alone, put
  a socket of its own in the connector's place. A restricted token that lists your
  account gets in, since it can already write to your folder. From connector 1.2.0, the
  connector, and every command that needs it, refuse a state directory another account
  owns or can write into, where a program could stand in for
  the connector. On macOS and Linux that check reads the folder's owner, its mode bits
  and its access list, as below. Coding agents' sandboxes can keep their commands from
  the socket too: on Windows with an AppContainer or a restricted token, and on macOS and
  Linux by refusing the connection, as Codex's does unless you change it. A command kept
  out says so and changes nothing, and `check` and `doctor` report that alone, since the
  sandbox would fail their other probes too. So the agent runs `ovenlight` commands
  outside its sandbox, with your approval, as it does for other commands that reach
  outside your project. Ovenlight's MCP server connects as usual where the agent starts
  it outside its sandbox, as Claude Code and Codex do. VS Code's agent sandbox, when it's
  on, starts local MCP servers inside it too, so there Ovenlight's tools are refused.
  Either turn off `chat.agent.sandbox.mcpServers` (which takes every local MCP server out
  of the sandbox) or run `ovenlight` in your own terminal.

The folder checks below come with connector 1.2.0. Earlier connectors don't make them.

Another account that can write into the app list's folder can change the commands the
connector runs as you. So each time the connector loads the list, at start and at each
reload, it checks that folder: the default one after narrowing it on macOS and Linux
where others can only read or enter it, as above, and any other you name with `--config`
without changing it. It refuses the folder when another account owns it or others can
write into it, and then reads nothing in it. On macOS and Linux, a folder your group can
write into passes only when that group is your primary group, named after you, as most
Linux systems make for each account (never a Mac's `staff`). On Windows it must be owned
by you, SYSTEM or the Administrators group, with no one else able to write into it. A
connector refused at start serves nothing, so `status` lists the apps as `not running`,
and one refused at a reload keeps the list it last loaded. `publish` and `unpublish`
still save into the folder where they can, then print the refusal. Once the folder is
yours alone, or removed as below, publish again or restart the connector so it loads the
list. The folders above it aren't checked. A folder that wasn't there when the connector
checked it, but holds the list or your API credential by the time it reads them, is
refused too (`appeared after the connector checked it`): another account that can write
into the folder above could move a folder of its own in at that moment. A folder a
command makes for the app list or the API credential is checked as soon as it's made,
before anything is saved in it.

Your API credential sits in that folder too, so nothing reads it from a refused folder,
and `auth set`, or a first `share`, refuses before it asks for the secret. While the
folder is refused, `status`, `auth status` and `doctor` name it, even with sharing not
set up, and a revoke still stops serving the guest at once. Its tailnet changes (taking
the app's tag off their device or deleting it, and deleting spent invite keys) wait for
the first [sync](#revocation) after the folder is yours alone, within 3 minutes. A
connector refused at start syncs only once it has loaded the list, after you publish
again or restart it as above. Until then a canceled invite's key can still add a device
to your tailnet (a review or group link's, several), though the connector refuses its
claim. `revoke` and `share --cancel` warn that they couldn't change the tailnet, and why.

`ovenlight new` also checks an app's folder before it writes a starter app. It refuses a
link at the app folder's name and an app folder another account owns or can write into.
It makes each missing folder on the way itself, and refuses one that another account made
first. It also checks the nearest existing folder above the app's:

- On macOS and Linux it refuses that folder when an account other than root owns it, or
  others can write into it without the sticky bit, so `/tmp` and `/Users/Shared` pass.
  That folder's access list counts too, as below, and on macOS even with the sticky bit.
  `ovenlight new` also refuses a link anywhere on the path that sits in a folder others
  can write into, by its mode or its access list, unless you or root own the link.
- On Windows it refuses that folder when another account owns it or can write into it,
  and checks no other links or junctions on the path.
- Above that folder, only the macOS and Linux link check applies, and on Windows nothing
  is checked. A folder another account owns there, or a link or folder of yours inside a
  folder others can write into without the sticky bit, passes, though another account
  could rename or replace it.

On macOS and Linux, the checks of the app list's folder, the state directory, an app's
folder and the nearest existing folder above it read access lists as well as owners and
modes, and on macOS so does the check of a folder holding a link on the app's path. On
macOS, an allow entry in a folder's access list (Finder's Sharing & Permissions writes
these) counts against the folder when it lets another account add, delete or rename what
the folder holds, delete the folder, or change its list or owner. The app list's folder
and the state directory, which hold secrets, are also refused when an entry lets another
account read them, and the API credential when its own list lets another account read,
write or delete it, or change its list or owner. An entry that names your own account
counts too, since the connector can't tell it's yours. Deny entries don't count, except
one that keeps you from reading a list: a list the connector is refused reading gets what
it guards refused, since the connector can't tell who else has access, and the refusal
names the `chmod -N` that removes the list (for a folder holding a link on the app's
path, it names the link instead). A list it can't read for any other reason counts as
none.

When the connector makes a folder yours alone it changes only the mode, so on macOS a
folder with an allow entry that counts is refused, not repaired, and the refusal names
the `ls -led` that shows the list and the `chmod` that removes it. A new folder can
inherit entries from the one above it, so a folder the connector makes to hold a secret,
the apps' log folder included, is checked as soon as it's made, before anything goes in.
The apps' log folder (`~/Library/Logs/ovenlight` on an installed Mac, `logs` in the state
directory otherwise) gets the state directory's checks at every start, and on macOS its
read entries too, since what apps print can include their secrets. While it fails them
the connector won't start, an update fails, and `ovenlight logs` and every command that
reaches the connector refuse.

On Linux, a folder your group can write into is refused when its POSIX access list gives
a named user or group write, and the refusal names `chmod g-w`, which takes write from
every named entry. NFSv4 access lists aren't read there, so a folder on an NFSv4 mount is
judged by its owner and mode alone. On macOS and Linux alike, the owner, mode and access
list checks mean nothing on a volume mounted to ignore ownership.

A folder refused because another account could write into it may hold files that account
put there or changed. Making it yours alone is enough only if you opened it up yourself
on a computer no one else uses. Otherwise remove it and set up again. For the apps' log
folder that is all. For the app list's folder, publish each app again in a terminal, with
its `--run` and `--keep-warm` settings, and store your API credential again with
`ovenlight auth set`. From connector 1.2.1, publishing asks before an app goes back to
its guests, and a yes keeps them. When the app list you named with `--config` sits in a
folder that holds other work of yours, leave the folder and give `--config` a file in a
new one instead. For the state directory, delete the apps' nodes in the admin console
(Machines), then run the install again: the nodes are made anew, and guests lose access
and need new invites, as in a move [without a
backup](connector.md#move-to-a-new-computer). On Windows one folder holds the app list
and the state directory, so both apply.

Where making the folder yours alone is enough, `chmod 700` on the folder the refusal
names does it on macOS and Linux. If the refusal also gives a `chmod` command for an
access list, run that too. `ovenlight status` names the folder. A connector refused its
state directory then starts by itself, and an update that went back because of it
installs on its next nightly try. While the folder stays refused, `ovenlight doctor` on
an earlier connector can say there's nothing to do for the first two nights, but `status`
gives the reason.

On Windows the connector runs as a scheduled task, as you, with logon type S4U: it runs
with nobody signed in, Windows stores no password for it, and it gets no network
credentials of yours (it needs none). Registering such a task takes an administrator,
so `install.ps1` must run elevated.

An S4U task gets the account's full administrator rights whatever its run level says, so
the connector has them. Your apps don't. The connector starts them with a standard token,
as a PowerShell window not run as administrator has: the administrator groups in it can
only deny access, and it has medium integrity and no administrator privileges. If Windows
won't make that token, the connector starts no app. This keeps an app from using
administrator rights by mistake, not one written to take them: anything running as you
can replace the connector's binary in `%LOCALAPPDATA%` without administrator rights, and
the task's next start runs the replacement with them.

On a work or school account (Microsoft Entra ID) or a domain account, the task runs in
your session from sign-in instead, so the connector runs only while you're signed in. It
has the same rights there, and your sign-in's network credentials, which your apps can
use too.

On Windows, from connector 1.2.0, publishing an app with `--run` or `--dir` runs only the
app's command. Earlier connectors can also start a program that another person or a
service with an account on the computer put in place. Where an app's folder is on a
network or removable drive, whoever can change that drive can do the same. That program
runs as you, with the rights of the terminal or agent that runs `publish`.
[Update](connector.md#update) says how a connector gets 1.2.0. If you think such a
program ran, follow "A stolen computer" in [If something goes
wrong](#if-something-goes-wrong).

## Logging

- The connector's log is readable only by you. At 20 MB it moves to `ovenlight.log.1`,
  replacing the one before, so there are two files at most. A crash lands in
  `ovenlight.stderr.log` beside it on macOS and Windows, and in the user journal on
  Linux. The [table](connector.md#what-it-installs) in connector.md has where the log is.
- It keeps each request's path, cut at 200 bytes, and never its query, which can carry
  OAuth codes and tokens.
- With the guest records, it keeps the day each guest's device last opened each app: a
  request from the app's own pages in Ovenlight, on screen or kept open in the
  background, which send Fetch Metadata headers, or a WebSocket handshake. Ovenlight's
  own checks and icon fetches are neither, and don't count, here or for
  [Keep Warm](#keep-warm). `ovenlight guests` and People & Sharing in Ovenlight show it
  to you.
- Each node's backend log is `nodes/<slug>/backend.log` in the state directory. At 10 MB
  it moves to `backend.log.1`, replacing the one before.
- An app the connector runs (`publish --run`) writes its output to `<slug>.log`, readable
  only by you, in `~/Library/Logs/ovenlight/` on macOS and in the state directory's
  `logs/` elsewhere. It moves to `<slug>.log.1` at 5 MB. What it holds is up to the app,
  and often includes what requests sent it, such as their paths. On macOS and Linux the
  app runs in your login shell's environment, so what your shell profile exports, API
  keys included, reaches it, and lands in this log if the app prints it. To read that
  environment the connector runs your login shell, and so your profile, each time it
  starts an app's command. When a command restarts on its own, it runs it only while no
  read has worked, at most once every five minutes. Each read ends whatever the profile
  left running in the shell's process group once it is done, and a profile that takes
  over 10 seconds is ended then. `publish` runs it too, to check a new command's programs
  are found. On Windows there is no login shell, and the app gets the connector's own
  environment, with your account's environment variables. Beside the log, `<slug>.pid`
  names the app's running process group, so a connector restarted after a crash can end
  what the last one left running. From connector 1.2.0, the connector acts on a record
  only when it is a
  regular file with no other name that its own account owns (on Windows, SYSTEM and the
  Administrators group count too), and removes any other. It reads records only from a
  log folder no other account owns or can write into, with the same two exceptions on
  Windows. From any other folder it reads none, and logs
  `ending no process group recorded in <dir>: <reason>`. It writes each record as a new
  file, removing whatever held the name first, so not through a link. It writes an app's
  output only to a log file that is its account's alone, opened without following a link
  and with no other name, so a link planted as the log, symbolic or hard, gets none of
  it, and the app runs with its output not kept. Earlier connectors make none of these
  checks.
- The apps' commands are kept in `commands.json` beside the config, and their Keep Warm
  settings in `keep-warm.json`. `unpublished.json`, beside them, holds when each app was
  unpublished. All three are readable only by you. The commands run as the connector's
  children. On macOS they have whatever access to a folder macOS protects (Desktop,
  Documents, iCloud Drive) you allowed the connector, wherever they run.
- The logs name guests, devices and your login. `uninstall.sh --purge` (or
  `uninstall.ps1 --purge`) deletes them,
  with node state, the config, the stored API access token, guest records, the feedback
  inbox and the policy backups.

## What goes to Tailscale

- **The connector's nodes** name the app as `ovenlight` in the device information they
  send, and otherwise keep tsnet's defaults. They send backend logs to Tailscale's log
  service, as the Tailscale app does. From connector 1.2.1, if the environment names a
  proxy with a sign-in, they stop sending them once started. tsnet may open a NAT-PMP or
  UPnP port mapping on your router for direct connections, and its peer and UDP listeners
  bind to all interfaces.
- **Ovenlight on the phone** doesn't upload logs: its embedded Tailscale library is built
  with log upload turned off, for the owner's node and every guest's, on iPhone
  ([development.md](development.md#tailscalekit)) and on Android
  ([development.md](development.md#the-android-tailscale-library)).
- `ovenlight run` clears the environment variables that would set tsnet's login, control
  server or log target, unless `OVENLIGHT_DEV=1`. The apps it runs never get them from
  your login shell. Without `OVENLIGHT_DEV=1` it also won't start while a Tailscale debug
  setting (`TS_DEBUG_`) has a value, since Tailscale's code reads those before the
  connector's own runs, so clearing them couldn't undo them, and some write every network
  map into the log. It names each one to unset.
- **App addresses** are publicly listed. Each app node's HTTPS certificate is recorded in
  public Certificate Transparency logs, so anyone can look up its
  `<slug>.<tailnet>.ts.net` name. Every invite link carries that name too. Choose app
  names and slugs you don't mind people seeing.

## Updates

The installed connector updates itself ([connector.md](connector.md#update) has when, and
how to turn it off). Only a release build started by its service (`run --service`), from
the connector's bin folder, does. A build from source, a pre-release and an
`ovenlight run` in a terminal never update themselves.

### What it trusts

One thing: a signature by one of the release keys built into the binary
(`connector/release_keys`). Not TLS, and not the download server. Whoever took over
downloads.ovenlight.app could hold updates and pulls back, but could install only a
release we signed as the latest, and couldn't skip the two-day wait or bring a pulled
release back to a computer that saw the pull. An index doesn't expire, so while the
server holds one back, `status` and `doctor` still show recent checks. The
[verified steps](connector.md#check-a-download-first) for installing by hand check the
same signed index, so they too take only a release once signed as the latest, though not
that it still is: an older index, with its release, passes them too. So `status` shows
the serial of the index your connector holds, `doctor` names it when it sends you to
them, and the steps take no index with a lower one. They trust this repository's
`allowed_signers`, so a change pushed to master changes what they accept: the connector
itself trusts only the keys built into it.

The Claude Code and Codex plugins aren't releases. Added from this repository's
marketplace, as the docs show, each plugin update brings what's on `master`, the skill's
text and the script that starts the MCP server included. So the plugins trust whoever can
push to `master`, with no release signature in between. GitHub refuses deleting `master`
or force pushing to it, but doesn't require signed or reviewed commits there. Installed
from Claude's plugin directory instead, the Claude Code plugin brings a version only once
we publish it there by hand. The connector's release tags, `connector-v*`, can't be
deleted, moved or force pushed.

The one-line installers, [install.sh](https://ovenlight.app/install.sh) and
[install.ps1](https://ovenlight.app/install.ps1), take those steps for you, with the keys
in `allowed_signers` written into them (a test keeps them the same). They compare no
serial, so on a computer the connector already runs on, they also take an older index and
its release. The verified steps, with the serial `status` shows, rule that out. On a new
computer there's no serial to compare, so `status` and `doctor` can't tell whether the
release it installed is the latest. After a first install, check that `ovenlight version`
prints the version of the
[latest Connector release](https://github.com/snowy-ghost/ovenlight/releases/latest) on
GitHub. That catches an older release and a pulled one. Where `ssh-keygen` can't read the
release keys, the installers say so. `install.sh` then installs nothing, while
`install.ps1` checks the download against an index whose signature went unchecked and
trusts our build computer's code signature in place of the release keys, so it takes any
release from 1.1.0 on that Snowy Ghost LLC signed, even a build never released. Releases
signed within the same few days share a certificate, so it may also take one's binary
with another's scripts. It checks that the release's `ovenlight.exe`, `install.ps1` and
`uninstall.ps1` carry valid code signatures under one certificate (one signing run leaves
them that way) and that the certificate carries the EKU naming our Microsoft Artifact
Signing profile. It also checks that the release holds nothing else but its notices, and
that the binary names 1.1.0 or later, the first release that updates itself. And a script
you pipe into a shell does whatever the site serving it says: whoever took over
ovenlight.app could change it. To check before you run anything, save a copy, read it and
run that copy ([connector.md](connector.md#read-the-script-first) shows how), or use the
[verified steps](connector.md#check-a-download-first).

Once a day the connector fetches the signed index,
`https://downloads.ovenlight.app/connector/latest.json`, and its signature,
`latest.json.sig`. The index names the latest release, the oldest without a known
security problem (`secure`), the oldest that may update by binary alone
(`reinstallBelow`), when it was signed (`serial`), and the SHA-256 of each of the latest
release's archives. The connector accepts it only when it is signed in the namespace
`ovenlight-latest` by a built-in key, and it is either the index the connector already
holds or one with a higher serial that lowers neither `secure` nor `reinstallBelow`.
[allowed_signers](allowed_signers) has the command to check it yourself.

It installs only the release the index names, never an older one. That release is due two
days after this computer first saw it named (or after the index was signed, if later), or
at once when the running release is below `secure`. Below `reinstallBelow` it installs
nothing, and `ovenlight status` and `ovenlight doctor` say to install that release with
its install script, since an update replaces the binary and, once its trial is over, the
uninstall script in `~/ovenlight-connector` (under Program Files on Windows): never the
install scripts, the service, the config or the state.

### How it installs

1. Right after a check that works, it downloads this system's archive from
   `connector/<version>/`, within 30 minutes and 128 MB, and opens it only once its
   SHA-256 matches the index.
2. It takes out one file, `ovenlight-connector-<version>/ovenlight` (`ovenlight.exe` on
   Windows), by its exact name, and nothing else (but see the uninstall script below).
3. When the update's moment comes, it fetches the index again, and goes on only if it
   still names that release. So a computer that gets the pull at any point in the two
   days doesn't install the pulled release.
4. It checks the state folder as a start does (with the apps' log folder), narrowing it
   first on macOS and Linux where others can only read or enter it, and the app list's
   folder as a load does. Then it runs the new binary's `version` and requires the
   version the index names. Any of these folders that a start or load would refuse fails
   the update there, with nothing swapped.
5. It records a trial, keeps the running binary as `ovenlight.prev` (`ovenlight.prev.exe`
   on Windows), puts the new one in its place and exits. The service starts the new one.
6. The new release has 10 minutes of time awake to serve every app that was serving
   before, with its node logged in, to verify the signed index that brought it with its
   own built-in keys, to have its own updater running, and, while the offline alert
   watches the computer, to send the relay a check-in it doesn't refuse as malformed. If
   it crashes, or misses any of these in that time, the previous binary goes back and the
   update is tried again at the start of the next night, busy or not. One that hangs so
   that its trial can't end goes back after 15 minutes awake. One whose start refuses any
   of the folders step 4 checks goes back at once, and `ovenlight status` shows that
   refusal, its fix included, as the update's failure. A restart starts the 10 minutes
   again, though on Windows some stops count as a crash
   ([connector.md](connector.md#update)).

Separately, only when an update swapped in the running release, and once per release, at
a check that names it as the latest, while updates are on and no trial runs, it downloads
that release's archive again, checked against the index in the same way, and takes out
`ovenlight-connector-<version>/uninstall.sh` (`uninstall.ps1` on Windows) by its exact
name. On a Mac and Linux, it writes the file as `uninstall.sh.next` in
`~/ovenlight-connector`, outside the state directory, and renames it over the script
there. A folder without the script is left alone. From connector 1.2.1, on Windows it
downloads the archive into the `Ovenlight Connector` folder under Program Files, writes
`uninstall.ps1.next` there and renames it over the script, making that folder first, as
the install script does, if it isn't there. On either, a script there that isn't a
regular file is left alone. A failed download is tried again at every check until one
succeeds, and is not counted. A script that can't be written is tried again at the next 2
checks, 3 in all, and then the release is settled with the script as it was, so that
archive is downloaded successfully at most 3 times. A fresh install brings its own
script, so it downloads nothing. The bytes are the release's own, so the Windows script
keeps its code signature, and it is the script you later run, as administrator on
Windows. A newer release named by the index leaves the script to that release.

A failure before the swap leaves the running connector as it was. `ovenlight status`
shows a failed update of the release it installs next, and `doctor` warns once one
release has failed three times in a row.

`ovenlight update now --index <file>` installs the release a canary index names, at once.
That is how we try a release on our own computer before publishing it
([development.md](development.md#releases)). A canary index is signed in its own
namespace, `ovenlight-canary`, by a built-in key, and can't lower `secure` or
`reinstallBelow` either. The connector never accepts one from `latest.json`, takes one
only over its control socket, and applies it once without keeping it as the index it
holds.

### The release keys

Two keys sign releases: one in a Mac's Secure Enclave, which signs only with Touch ID,
and a backup printed on paper, kept in two places and off every computer until it signs
the release that replaces it. Their public halves are built into the connector and listed
in [allowed_signers](allowed_signers), and the connector trusts no other key: not our
Apple Developer ID, and nothing fetched at update time.

A release is built on one Mac from a commit on this repository's master branch, and
signed on another. Touch ID approves a signature but doesn't show what is signed, so the
signing script prints the commit, the index and the checksums first. It signs only a
commit whose `connector/release_keys` lists exactly the keys that Mac keeps plus the key
signing it, so the keys a release trusts never come from the commit alone. It keeps its
own record of what it signed and which index went live, and checks the live index against
it before every signature. It also builds the commit itself, which must be the last
release's or one after it, and signs only when the building Mac's archives are that build
plus signatures, so the files that Mac hands over can't change the code a release runs.
Even so, a signature vouches for what is on master, for the toolchain both Macs build
with and for both Macs, and no more. Whoever can sign a release, get code onto master, or
take over either Mac can run code on your computer within a day (an index that raises
`secure` skips the two-day wait), as you, beside your Tailscale API credential, and on
Windows with administrator rights. `ovenlight update off` opts out.

When one key is lost, the next release, signed with the other, replaces it. The signing
script then waits six weeks, and two weeks after the last change to the index, before
signing with only the new key. A computer that stays off, or has updates off, for four
weeks after that release comes out can't verify the releases signed with only the new
key: its checks fail, `doctor` warns after seven days, and it needs one install by hand.
If both keys were lost, every computer would be in that position once we publish a
release signed with a new key.

### The files it keeps

In the state directory (connector.md's [table](connector.md#what-it-installs) has it for
each system):

- `update.json`: the index accepted last, the minute of the daily check, when this
  computer first saw its latest release named, the last check, the last update and the
  last failure, and `unpacked`, the release whose uninstall script in
  `~/ovenlight-connector` (under Program Files on Windows) it has settled, and
  `unpackTries`, the failed writes of it so far. One that can't be read is set aside as
  `update.json.bad`, and the updater starts afresh.
- `updates-off`: there while updates are off.
- `update-trial.json`: an update's trial, while the new release proves itself.

In its `bin` folder, beside the connector's binary:

- `ovenlight.download`: an archive while it downloads, deleted once the binary is out.
- `ovenlight.next` (`ovenlight.next.exe` on Windows): the new binary, waiting for its
  moment.
- `ovenlight.prev` (`ovenlight.prev.exe`): the binary before the last update, for a
  rollback.
- On Windows, `ovenlight.old-<number>.exe`: older binaries moved aside, deleted at the
  next update or install.
- On Windows, `LICENSE`, `NOTICE` and `THIRD_PARTY_NOTICES.txt`: the release's license
  notices, which the install command copies there. Uninstalling deletes them with the
  binary.

Only you can read them, as with the rest of the state directory. The install scripts
remove a trial and `ovenlight.prev` before they install, so the connector they install is
never rolled back. The uninstall scripts remove all but `update.json`, `update.json.bad`
and `updates-off`, which `--purge` deletes too.

Outside the state directory, `uninstall.sh.next` in `~/ovenlight-connector`, where the
install command unpacks a release on a Mac and Linux, is the uninstall script while it is
renamed into place. It holds the public release script, which other users on the computer
may be able to read. On Windows, `uninstall.ps1.next` and the downloaded archive,
`ovenlight.download`, are in the `Ovenlight Connector` folder under Program Files, which
only administrators can use. They hold the public release script and archive.

### What it sends

Only the installed service of a release checks: a build from source never contacts
downloads.ovenlight.app. The daily check is two GETs with no cookies, query or
identifiers. It comes at the same minute each day, picked at random when the updater
first runs. A failed check is tried again within the hour, and a new release, or one a
failed update went back to, checks as soon as it starts. The check runs with updates off
too, so the connector still knows when its release has a security problem. An update
fetches the archive, whose name and folder show this computer's system (on Linux and
Windows, its processor type too) and the version it installs. It fetches the index again
just before the download, unless it has just checked, and once more just before it
installs. After an update it also fetches the archive for the uninstall script, once for
a release, or up to 3 times if the script can't be written, plus once at each check that
a failed download repeats. Like any request, each shows downloads.ovenlight.app the
computer's IP address. Apart from that, the connector contacts ovenlight.app or its
subdomains only at relay.ovenlight.app, and only while a Pilot Light purchase is stored
on it, or once more to stop the offline alert after one is forgotten (see
[Pilot Light](#pilot-light)). `ovenlight doctor` fetches nothing from ovenlight.app, but
when sharing is set up it calls the Tailscale API to check your credential.

## The MCP server

`ovenlight mcp` serves `guide`, `status`, `doctor`, `check_app`, `publish`, `unpublish`,
`feedback_list`, `logs` and `restart_app` on stdio for coding agents. It can't run
commands, share an app or grant anyone access. A command runs as you, with your login
shell's environment, so one set through MCP would hand a client with no shell of its own,
such as a desktop chat app, everything you can do, sharing included. So `publish` keeps
the command the connector runs for an app and can't set one: you set it in a terminal,
`ovenlight publish --slug <slug> --run '<command>'`, or an agent does through its shell,
where you approve the command. Every tool refuses an argument it doesn't take, such as a
`run` or `command` passed to `publish`, rather than ignoring it. Invites are made in a
terminal or in Ovenlight. Unpublishing a shareable app, renaming it, moving it to another
port, or changing its command or folder needs a terminal too, since guests see its name
and reach what listens on its port. These terminal-only steps are what keep the MCP
server from sharing. MCP `publish` can still make an app only you reach, on any port from
1 to 65535, whether or not a web app listens there. Your devices then reach, through the
app's node, whatever answers HTTP on that port. `publish` and `check_app` name the
listening process and its pid, and the checks below quote a little of what it serves. So
a client with no shell can learn which local ports have a listener, and read a little of
what those that answer HTTP serve. An agent with a shell can do what you can, as the
[threat model](#threat-model) says. `restart_app` works for a shareable app too, since it
restarts the command you set and changes neither it nor the port. When the connector
doesn't confirm an `unpublish`, the tool still succeeds, since the app is out of the
config, and adds a `note` that the connector stops serving it once it confirms, or when
it next starts. `check_app` (like `check`, `doctor` and `status`) asks the app with its
tailnet name as `Host` and your identity headers, as the connector does for you, or with
none while your login isn't known. `doctor` and `status` ask only `GET /`. `restart` and
`restart_app`, once the app answers, also send the files and CORS requests below, to
`127.0.0.1` without identity headers. `check_app` and `check` ask only `GET` and
`OPTIONS`, to `/`, the pages, stylesheets, web manifest and icon the app itself names, a
few fixed paths (`/api/ovenlight-check`, `/ovenlight-check-missing`, `/console`), one
random path under `/ovenlight-check-`, which tells a route that answers every path from a
served file, and the app's own files, at most 40 requests (and one more each for the
files and the debug pages when the app refuses its tailnet name, which they then ask
without): the files at the top of the folder the connector runs the app in and the
database files (such as `*.db` and `*.sqlite`) a folder down, by their paths there under
`/`, under the folders of the assets the home page links, and under a few common prefixes
such as `/static/`. To tell a file served from a page, they read each file's first 16
bytes, and count a shorter file only when the answer is all of it; a file of blank space
is left out. They read nothing in a folder that holds more than an app's, such as the
home folder, or one macOS protects, and for an app without a folder they ask only `/.env`
and `/package.json`. The CORS and `/console` requests carry no identity headers, going to
`127.0.0.1` as a page in this computer's browser would. They read `/` a second time, and
the web manifest, from `127.0.0.1` without identity headers too, as the connector reads
them for the app's icon and color. The agent chooses none of them. What guests wrote in
feedback, and every feedback item's page address, which the page chose, reach the agent
fenced as untrusted data, over MCP and in the CLI alike. The MCP `logs` tool and
`ovenlight logs` fence the output of the apps the connector runs too, since it holds what
requests sent the app, which a guest, or any website open in this computer's browser, can
choose. The app chooses what it serves too, so `status`, `doctor`, `check`, `publish` and
`restart` fence what they quote from it, such as a status line, a path or the viewport,
and so do their MCP tools. A screenshot can't be fenced, so the agent is told that it is
an image its sender chose, and any text in it is data.

## On the phone

- The whole app locks behind the phone's own unlock (Face ID or the passcode on iPhone, a
  fingerprint, face or the screen lock on Android) once it keeps anything: an app, an
  invite or a node. It locks again after a set time in the background (a minute by
  default), or never once it's turned off in Settings, which asks for the unlock first.
  The unlock is asked for again before creating an invite and removing a guest. On a
  phone with no passcode or screen lock there is nothing to ask for: Ovenlight stays
  open, says so in Settings, and those confirmations pass. Ovenlight's lock doesn't cover
  notifications: one shows on the lock screen and with the phone's other notifications as
  the phone's own settings allow, whether or not Ovenlight is locked.
- A share from another app waits for the picker in one file that holds only the item's
  title, text and link. The file stays out of backups. On iPhone it sits in a folder the
  app and its share extension hold in common, and it's unreadable while the phone is
  locked. On Android it sits in the app's own storage, encrypted like the app's other
  data and unreadable after a restart until the first unlock. What takes the share runs
  outside the lock, so it names no app and holds no node. A new share replaces the file.
  It's deleted when the picker closes, sent or not, and otherwise the first time
  Ovenlight runs past 24 hours. The picker shows only past the lock. Only a tap sends,
  and a share to someone else's app asks first, since that person runs it and can read
  what's sent. A share goes only to the app's own address (its target is checked again as
  it's sent), only with its computer answering, and only as a load of the live page.
  Every way to a Keep Warm copy drops it first, and a failed one isn't tried again or
  kept. The connector records neither a GET share's address nor the page that GET's own
  load is redirected to for a copy, but the page a POST redirects to, a later load of a
  redirect's target, and an address the page puts the words in can be kept unless the app
  sends them `no-store` ([building-apps.md](building-apps.md#receive-a-share)). On
  iPhone, the local notification, when notifications are already allowed, says nothing of
  what was shared.
- Add App takes only an address on the owner's own tailnet, and none before the owner has
  signed in, so a new app comes from the owner's own computers or from an invite. An app
  of your own goes through the owner's node only when its host is on the owner's own
  tailnet (its MagicDNS suffix, remembered from the node's status). Any other address,
  such as an app from a tailnet the owner was signed in to before, is refused: it shows
  Can't Reach and sends nothing, not even a probe, and Ovenlight never looks its name up
  in public DNS or loads it outside the tailnet. Only the iPhone's debug builds load an
  app at `localhost` directly, for screenshots of a local demo. The owner's node only
  ever carries names on that known tailnet. Until the tailnet is known, a `*.ts.net` app
  is routed to the owner's node and waits behind Sign In, loading nothing. The route is
  checked before every probe and load, and a view whose route changed is made again
  through the right node, or refused. A change of the remembered tailnet closes every
  view whose route it changed. Sign Out and Stop Using My Own Computers forget it, close
  every view that went through the owner's node, kept in the background or not, and
  remove the apps found on the owner's computers with their data. An app added by its
  address and never found on the owner's computers stays, with its data, until the owner
  removes it. A Sign Out cut short by a quit finishes at the next launch. A closed view
  can't connect again, and neither can a refused app's (on iPhone, its data store is set
  to a proxy that refuses every connection, and on Android, its route is cleared). The
  closed view's app loads again through its route, at once if it's on screen. A shared
  app always goes through its owner's guest node.
- Through Ovenlight's proxy, pages reach only a node's peers and the internet. A name in
  a tailnet resolves only among that node's peers, never in public DNS. Any other address
  must be on the internet: the proxy refuses the phone itself, its local networks, the
  network's public address once the node has found it, other tailnets and the ranges that
  aren't globally reachable, NAT64 and IPv4-mapped forms included (on iPhone and on
  Android 10, NAT64 under the well-known prefix only, since neither gives Ovenlight the
  network's own), unless the address is one of the node's peers. So no page reaches the
  phone's own network, or the router in front of it at its local address, through
  Ovenlight. Until the node has found the public address, as on a network that blocks its
  UDP, a page can reach the router at that address as it can any address on the internet.
  On iPhone, WebKit sends a load to one of the phone's own addresses straight out, past
  the proxy. Content rules block loopback, private and link-local IP literals (outside
  Tailscale's fd7a:115c:a1e0::/48), but not the phone's other addresses, so a page can
  still reach the phone itself at one of those, such as a public address, a carrier's in
  100.64.0.0/10 or another VPN's.
- Ovenlight takes WebRTC away from pages. Its traffic wouldn't go through Ovenlight's
  proxy: through a TURN relay a page could reach any address it names, the phone's own
  network included. From version 1.1.0, on iPhone it takes WebTransport away too.
  On iOS 26, WebKit sends
  WebTransport straight to the address a page names, past the proxy and the content
  rules, so a page could reach the phone's own network and show a server of its own the
  phone's public IP address. On iOS 27, and in Android's WebView behind a proxy,
  WebTransport fails at once and sends nothing. A script at the start of every document
  removes them, in every frame's page. On iPhone, WebKit runs it in a frame's first
  `about:blank` document only when the frame is made without an address to load. On
  Android it doesn't run there: it strips a new `about:blank` frame as it's made. So a
  page that sets out to can still find WebRTC in a frame's first, empty document before
  the frame's own page loads, and on iOS 26 WebTransport there or in a worker it starts,
  and use them to reach the phone's own network and show a server the phone's public IP
  address. No page script can close this: it needs a way to run Ovenlight's script in
  those documents, which neither WebView offers. On Android the script hides more than
  WebRTC, and the same gap applies: a frame's first, empty document still has speech
  recognition and `BarcodeDetector` before its own page loads. A page that sets out to
  can send the microphone's audio to Google's recognizer (once the page may use the
  microphone), or run `BarcodeDetector` on Google's Vision library, which reports its
  use. From version 1.1.0, it can't register a service worker there, since Ovenlight
  refuses every request a
  service worker makes, its script included. One registered that way before 1.1.0 stays
  until the app's data is cleared or the app is removed, and can keep answering the app's
  pages from its own cache, so the Keep Warm copy doesn't show while its computer is
  away.
- A page's `<link rel=dns-prefetch>` hints have the phone's own DNS look up the names
  they give, outside the proxy, on iOS 26 and on Android. From version 1.1.0, on iPhone, a
  content rule drops
  every hint (with preconnects, which went through the proxy anyway, and `<a ping>`
  reports), and iOS 27 sends none. Earlier versions drop none on iOS 26. On Android nothing
  can stop them: a page can show the
  phone's DNS resolver (its network's, or its Private DNS server) names the page chooses,
  and the server that answers for those names sees which resolver asked. Only the lookup
  goes outside the proxy, never a connection.
- Passkeys (WebAuthn) send nothing outside the proxy. On iPhone, iOS 26 turns down every
  request before it fetches anything, since Ovenlight isn't associated with any app's
  domain, and iOS 27 fetches a related origin's list only through the proxy. Android's
  WebView doesn't offer them.
- From version 1.1.0, in a store build, only on Android can another app on the phone, a
  browser included, open an app in Ovenlight directly, and only by its ID, with the
  `ovenlight://open?id=<app ID>` link that home screen shortcuts use. Ovenlight asks
  nothing beyond its lock. No store build opens an app by its name from a link, and a
  page inside Ovenlight can't open an `ovenlight://` link itself. Earlier versions also
  open an app by its name from a link, on both phones, after the lock.
- While Ovenlight is locked, no page gets the microphone or camera, and on Android an app
  that an `ovenlight://open?id=` link asks for waits for the unlock. Locking also stops
  any microphone or camera stream already running in an open app, on screen or kept in
  the background. Nor does a page kept in the background get them: closing an app to the
  launcher stops its streams, and it can't start one until it's on screen again.
- On iPhone, WebKit's fraudulent website warning is off in app views. Their pages come
  only from apps on tailnets Ovenlight knows, but a page can still embed another site's
  frames, scripts and images, which load unchecked.
- A page that navigates to another site opens it in the phone's browser (on Android, only
  after asking unless the person tapped or keyed the page in the last 10 seconds and
  WebView counts the move as theirs, or for a redirect the move that started its chain,
  with one exception [below](#on-android)), but from version 1.1.0, Ovenlight refuses
  Tailscale's sign-in and
  admin hosts (`login.tailscale.com`, `controlplane.tailscale.com` and
  `console.tailscale.com`), a custom control host, loopback, private, link-local and
  tailnet IP addresses, `localhost` names, and local network names (under `local` or
  `home.arpa`). The browser would reach those addresses outside Ovenlight's proxy, and
  the sign-in hosts run in the same browser as the owner's own sign-in. The page's links
  to names under `ts.net` are refused too, other than the app's own origin, since the
  browser would look them up in public DNS (another port of the app's own host is another
  site). They are refused when the page itself goes there. A name that only resolves to a
  local address isn't refused, since the phone doesn't look names up first. A site opened
  in the Safari view or a Custom Tab can still send it elsewhere, by a redirect or a
  link, and on Android to another app too, with no question from Ovenlight. On iPhone the
  browser is the Safari view that also holds Ovenlight's own Tailscale sign-in, so from
  version 1.1.0, a page's Safari view opens only after a clear of the Safari view's data
  that began once
  every other Safari view of Ovenlight's had left the screen, and never while the sign-in
  or Machines page is up: that clearing, and not the refusal, is what keeps a Tailscale
  session from going along. On Android that is the ephemeral tab, where the browser has
  one ([below](#on-android)). Earlier versions refuse none of these addresses, and on
  iPhone they don't clear the Safari view. On both phones, a page can't open a browser
  view, dialog or another app over a sheet of Ovenlight's own, such as its Tailscale
  sign-in, or behind its privacy cover.
- Two of Claude's links open the Claude app instead of the browser, when the phone has
  it: a new chat (`claude.ai/new`), and Claude's Add custom connector screen for a
  connector named Ovenlight at an address on the tailnet of the page's app. A page's main
  frame can go to either by itself, with a click or a form, within 10 seconds of the
  person's touch on the page and with the page on top, and Ovenlight asks first only when
  it would be the fourth sheet or dialog in a row. On Android the touch must be a tap or
  a key, WebView must count the move as the person's, and a redirect needs a chain the
  person started. So a page can put words of its choosing in a new chat in the Claude app
  of whoever is using it, a guest included, or offer a connector at any address on that
  tailnet. It can also open Ovenlight's connect page (`ovenlight.app/connect`) in a
  browser sheet, whose Add to Claude button offers a connector at any `ts.net` host,
  including another tailnet's and a Funnel address. Claude's app waits for the person:
  the chat goes only when they send it, and the connector is added only when they tap
  Add.
- An app's downloads come only from its own origin (its scheme, host and port, or on
  iPhone before version 1.1.0, just its host) or a blob
  or data URL its pages made, none starting while Ovenlight is locked or the app is off
  screen, and leave Ovenlight only through the share sheet (on Android, Ovenlight's Save,
  Share and Open). A page can start one without a tap. The phone keeps 256 MB free (on
  iPhone, from version 1.1.0),
  ending any download that takes it below that, so above that floor the app's server
  decides how much space its files take. The files stay in Ovenlight's temporary folder
  until the next launch, since a share may still be sending. Files not yet offered go at
  once with their app or its data.
- The owner's admin calls go through the owner's own node to each connector's port 8443.
  The phone holds no API credentials. It asks only the owner's own devices: peers of
  the owner's own user, or tagged `tag:ovenlight-app-*`, on the owner's own tailnet (not
  devices shared in), and trusts a device's `/v1/apps` answer only for hosts that are
  themselves such peers.
- Each network the phone joins gets its own node, state and random device name
  (`ovenlight-` and six random characters), so no name or key ties its guest devices
  together. Two owners comparing notes could still match them: each sees when Ovenlight
  is open on the phone (its guest node comes online and checks in with their apps), and
  its public IP address and operating system (on iPhone, its iOS version too). Owners
  whose computers say they have Pilot Light can also match its push token, which goes
  only to computers that say so, as a modified connector can without a purchase.
- Ovenlight builds Tailscale without its peer API server. Through it, a device of the
  same user, which an invite's sender can arrange, could ask the phone to look up names
  on the phone's own networks: its router, Private DNS or a company's DNS.
- On iPhone, from 1.1.0, everything Ovenlight keeps but its preferences is excluded from
  backups, iCloud's and a computer's alike: node keys, the app list, each app's web data,
  copies and the mailbox. So node keys don't come back on another phone, and an iPhone
  restored from a backup 1.1.0 made starts with no apps. 1.0.2 and earlier leave out only
  the node state and the membership list, so their backups include the app list, icons and
  each app's web data, and an iPhone restored from one starts with its apps but no node
  keys. The preferences that are backed up hold settings,
  this phone's node name, the owner's tailnet suffix, and a few flags, counters, times
  and cached colors. Where one is filed under an ID, it's a random one that names no app.
  Apple calls its exclusion guidance to the system, not a guarantee. On Android, nothing
  of Ovenlight's is backed up or moved to a new phone.

### On Android

- **One proxy.** Android has one proxy setting for every web view in an app, so the
  embedded Tailscale library runs one HTTP CONNECT proxy on `127.0.0.1`, and every
  request of every app's pages, and of Ovenlight itself, goes through it, with no
  fallback to a direct connection. The exception is a [Keep Warm](#keep-warm) copy:
  while one shows, the requests to its app's own address, and a download's refetch, are
  answered on the phone from the copy, and the app's route is cleared, so the proxy
  refuses the rest. Other apps on the phone can reach its port, so it answers only a
  CONNECT, and only with the secret Ovenlight makes at each launch. A page's web view
  answers the proxy's challenge with its app's own route key, which names the node that
  carries it, and a key with no route is refused. The page itself never sees the
  secret. If the proxy ever stops, Ovenlight stops too, so no other app can take the
  port.
- **Each app apart.** Each app has its own WebView profile, with its own cookies,
  storage and cache. Data that ends (Leave, Remove, a revoke) is wiped at once, and its
  profile deleted by the next launch. Pages run in WebView's sandboxed renderer process,
  apart from Ovenlight's own, and a renderer that dies doesn't take Ovenlight with it:
  its pages are made again. WebView hands Ovenlight every message a page writes to its
  console, whole, so a page can run Ovenlight out of memory: a denial of service, nothing
  more. Safe Browsing is off in app views. Their pages come only from apps on tailnets
  Ovenlight knows, but a page can still embed another site's frames, scripts and images,
  which load unchecked. From version 1.1.0, a page that navigates to another site, unless
  the address is one refused above, has it open in an ephemeral Custom Tab where the browser
  offers one (recent Chrome does), which keeps its own Safe Browsing. Neither the site
  nor a redirect from it sees the person's browser logins, as with the Safari view on
  iPhone. Ovenlight's own Tailscale sign-in and Machines tabs keep the browser's normal
  session on purpose. Before 1.1.0, or where the browser has Custom Tabs but no ephemeral
  ones, the site's
  tab shares that session, and with no Custom Tabs at all the site opens in the person's
  normal browser. Either way, a redirect from the site can reach Tailscale's pages signed
  in, as any site the person visits in that browser could. To avoid that, use a browser
  with ephemeral Custom Tabs, or sign out of Tailscale in the browser after connecting.
- **The lock** is a window of its own above everything Ovenlight shows, pickers and
  menus a page opened included, and under it no page is in the window at all. Its clock
  runs from the moment Ovenlight's screen goes, even for a file picker or Tailscale's
  sign-in tab, unlike on iPhone, since Android can't tell someone still in a picker from
  someone who left. A file picked meanwhile reaches the page only after the unlock.
  Recents shows no picture of Ovenlight. On Android 10 to 12 that takes a secure window,
  so screenshots and screen recordings can't capture Ovenlight there, though a list or
  date picker a page has open may still show.
- **Microphone and camera.** WebView can't stop a stream it handed out. On lock and when
  an app closes to the launcher, Ovenlight's page script stops the tracks it saw, and if
  the phone still records or holds a camera two seconds later, Ovenlight closes any
  page granted either since it last loaded.
- **Downloads.** Android doesn't say which frame started a download, so one from an
  `http` or `https` address is checked by that address alone: a frame from another site
  can start a download from the app's own origin. Ovenlight fetches it again through the
  proxy with the app's cookies, following no redirect, and it ends up in that app's own
  Save, Share and Open sheet. Open hands another app only PDFs, images, audio, video and
  plain text, never HTML, SVG, XML or an app package.
- **Taps.** A page's trip to another site or to Claude's app counts as the person's after
  a tap or a key on the page (a finger lifted where it went down, or Enter, Space or the
  D-pad's center), never after a scroll, a fling or a touch under one of Ovenlight's own
  sheets, dialogs or menus. With any accessibility service on, a password manager's
  included, a page's own link that WebView counts as the person's opens another site
  without that tap, though Claude's hand-off still needs one. Below Android 12, Open on
  "Open in another app?", Allow on the capture question, Send on the share confirmation,
  the share picker's rows and Join drop a tap while another window, such as another app's
  or a toast, covers any part of the window that holds them, and say so in that window.
  On Android 12 and later, while one of them shows, Ovenlight hides other apps' overlays
  and drops a tap that passes through another app's window.
- **Home screen shortcuts.** Add to Home screen, in an app's touch-and-hold menu, pins a
  shortcut that carries only the app's ID and opens it through the lock. Removing the app
  disables its shortcut, which keeps its name and icon on the home screen until the
  person removes it, since Android gives apps no way to unpin one. Ovenlight publishes no
  dynamic shortcuts, which would list apps on its icon outside the lock.
- **Links.** On Android 12 and later, an invite link opens Ovenlight only when the site's
  `assetlinks.json` lists the key that signed it. On Android 10 and 11, an app that isn't
  listed can still be offered in the system's chooser. The join page's Open in Ovenlight
  names Ovenlight's package, since another app can claim the `ovenlight://` scheme. On
  iPhone the page never puts the key in a link another app can claim. Its Open in
  Ovenlight goes to the same page on `open.ovenlight.app`, a domain only Ovenlight claims
  (its association file names no other app), and Copy Invite copies the invite to paste
  into Ovenlight. A page can't hand Ovenlight an invite directly: an invite link opens
  the join page in the browser, where the person decides, and an `ovenlight://` link is
  refused. Nor can a page open `android-app:`, `file:` or `content:` links, or, from
  version 1.1.0, a browser's own links (`googlechrome:`, `firefox:`, `microsoft-edge:` and
  `samsunginternet:`). An `intent:` link to a web page opens as a plain link to it would,
  with the same refusals and the same tab. Any other `intent:` link is refused if it
  carries the phone's files, Ovenlight's own link or one of those schemes, and otherwise
  is stripped of its component, selector, flags and any extra that names an address, and
  asked about first. That holds for the page's own links: a site in the Custom Tab can
  send the person to another app by the browser's rules, as above.

## If something goes wrong

- **An invite link leaked.** If it's still open, `ovenlight share --cancel <id>`
  withdraws it (`ovenlight guests` lists open invites). If someone else used it,
  `ovenlight guests` lists who has the app now. When the invite was made out to someone
  you already share with, the phone that used it shows there as one more of that
  person's devices, with its name and when it joined, so look for one you don't
  recognize: `ovenlight revoke <device ID> --app <slug>` takes back only that app. Then
  send a new invite. A review link keeps admitting devices after one is removed
  ([Invites](#invites)), so for a leaked one, open or not, run
  `ovenlight revoke <invite ID>` (`ovenlight guests` lists the ID while the invite is
  open, and `--json` shows it on each device still on it). That removes every device
  still on it and cancels it if it's still open. Delete any device that joined
  without claiming, which `ovenlight guests --sync` lists, in the admin console
  (Machines), then make a new review invite.
- **An app's login link leaked.** Whoever opens a pending login link first and signs in
  gets that app's node, in their own tailnet. If it's still pending, sign in with it
  yourself at once. If someone beat you to it, `ovenlight status` shows the app at an
  address in another tailnet, or with another owner: run `ovenlight unpublish <slug>`,
  delete `nodes/<slug>` in the [state directory](connector.md#what-it-installs),
  delete the app's old node in the admin console (Machines) if it's still there, and
  publish the app again, which starts a new node. The node they got never comes back
  online, since its keys are gone. Until you remove it, what happens depends on whether
  an owner is recorded. With none, the other person counts as the owner on that app's
  node until you run `ovenlight unpublish <slug>`, so run it at once. When another of
  this computer's apps is still signed in as you, connector 1.2.0 or later also keeps the
  admin API and Pilot Light closed to both people, since the computer then has no one
  owner, and `ovenlight doctor` fails its one-owner check. With one recorded (once any
  app was made shareable), the other person's node turns them away and your phones keep
  working.
- **An API token or OAuth client secret leaked.** Revoke it in the Tailscale admin
  console (Settings, Keys; for an OAuth client, Trust credentials) and store a new one
  with `ovenlight auth set`. Then check your tailnet policy, devices and keys for changes
  you didn't make.
- **A lost or stolen phone.** Your own: delete its node, an untagged device of yours
  named `ovenlight-` and six random characters (not `ovenlight-welcome`), in the admin
  console (Machines), and the [sync](#revocation) forgets it within about 6 minutes while
  any of this computer's apps is connected to your tailnet, and with an API credential
  stored (`ovenlight auth set`) even when none is, once one has connected since the
  connector started (a shareable one, when you have any). Until then the computer keeps
  sending it your notifications, offline alerts and copies. Look in `ovenlight guests`
  too for invites and guests you didn't make. A guest's: `ovenlight revoke <device ID>`,
  then invite them again on their new phone. Either way, the phone keeps its Keep Warm
  copies until it learns of the removal, for 30 days at most: behind the phone's own
  lock, and Ovenlight's while it's on.
- **A stolen computer.** Revoke the API credential and delete the computer's app nodes in
  the admin console (Machines). If the computer ran Tailscale signed in as you, delete
  that Tailscale device there too. Until you do, or until its key expires (with key
  expiry off, it never does), whoever has the computer counts as you on every app, even
  once the apps run on another computer. They can also list your guests, make invites and
  read your Pilot Light purchase. Then check your tailnet policy, devices and keys, as
  for a leaked API credential above, since a device the credential made outlives its
  revocation, and a key it made may too. Once an app's node is gone from your tailnet,
  each phone holding a push key for the app deletes it and the app's Keep Warm copy and
  takes its push grant back from the relay, so the stolen computer can no longer send
  that phone notifications or copies. Its tile stays on your phones. Ovenlight checks
  your tailnet while it's open and connected, and does this at the first check an hour or
  more after the first one that missed the node: about an hour after you delete the node
  on a phone left open, within an hour plus two gaps between openings on one opened
  often, and within about two days on one opened once a day. Until a phone's check misses
  the node, a notification the stolen computer sends can still open its page there while
  that computer is online, and anyone using the app can stop its notifications sooner by
  removing the app from Ovenlight. Closing your Pilot Light purchase through support
  doesn't stop them: a close holds back only that purchase, and the computer can send
  under a purchase of its own to the phones it already reached. Deleting its app nodes is
  what cuts each phone off. Set up again on another computer, as for a move
  [without a backup](connector.md#move-to-a-new-computer). An app served again at the
  same address is a new node, so at its first check each phone that hasn't already
  deleted the old key and copy closes the app's pages and deletes them, with no hour's
  wait, along with what the old node's pages could replay without asking
  ([protocol.md](protocol.md#an-apps-node-on-the-phone)). A new key goes to whichever
  node holds the app's name at the phone's next registration, so revoking the credential
  and checking your policy, devices and keys is what keeps the stolen computer from
  taking the name back. A tap opens a notification's path only on the node its push key
  was made for, so one from the stolen computer never opens its path on the new one.
  Then, on each of your phones, remove each app that computer served and add it again by
  its address once the new computer serves it ([Unpublish](connector.md#unpublish) shows
  both), and ask each guest to remove those apps before they claim your new invite, since
  a claim keeps an app still listed, with its stored data. That clears what the stolen
  computer's pages left in the app's own storage on the phone (cookies, local storage and
  IndexedDB), which the new computer's pages would otherwise read and may trust, plus any
  service worker its pages registered before Ovenlight 1.1.0. FileVault keeps the node
  keys and the credential unreadable on a Mac that's off, but the automatic login that
  [connector.md](connector.md#what-the-computer-needs) suggests for a Mac without a
  display needs FileVault off.
- **An app that may be compromised.** `ovenlight unpublish <slug>`, which also stops the
  command the connector runs for it. It ran as you, with your login shell's environment
  (or your terminal's, if you started it): rotate the secrets there, and the API
  credential, which it could read too.
- **Ovenlight closes each time it opens.** From version 1.1.0, Ovenlight checks what it
  keeps for itself on
  the phone (your apps, the networks you joined, Keep Warm copies and its settings) when
  it saves it and again each time it reads it. A value that fails is reset or dropped, so
  it doesn't keep Ovenlight from opening. These checks leave out app icons, Tailscale's
  own saved state and the data each app's pages keep, which the phone's system or
  Tailscale reads. Until an update fixes the crash, deleting Ovenlight and installing it
  again clears everything it saved. That includes your own sign-in and each network you
  joined as a guest. Joining one again takes a new invite.

## Reporting a vulnerability

See [SECURITY.md](../SECURITY.md).
