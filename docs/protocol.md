# Protocol

How Ovenlight and the connector talk. With Pilot Light, both also talk to its relay over
the internet ([security.md](security.md#pilot-light)). This page documents only part of
the relay's interface for now. [Forking](development.md#forking) names the files that
call it. Between the phone and the connector, everything runs over the tailnet, through
the phone's embedded node, to an app's node:

- **Port 443**: the app, plus a few paths the connector answers itself.
- **Port 8443**: the owner's admin API.

Both ports check that `Host` is the node's own MagicDNS name and answer 421 otherwise,
and refuse cross-site requests with 403 `bad_request`
([app-contract.md](app-contract.md#cross-site-requests)). On 8443 both come before the
owner check.

This page describes connector 1.2.1 and Ovenlight 1.1.0. Earlier versions lack some of
it, such as Keep Warm, Pilot Light, group links and moving a phone to another person.

## Compatibility

Phones and connectors update on their own schedules. A new Ovenlight meets connectors
that are already out there, and a guest's phone may be older than the owner's
connector. Each side has to keep working with the other's older builds, in both
directions. So:

- Add fields; never rename or remove them. Readers ignore fields they don't know. The
  phone decodes each list one record at a time and requires only a few fields of each:
  an app's `slug` and `name`, an invite's `id`, `app`, `state` and `expires`, a guest's
  `deviceId`, `person`, `app` and `claimedAt`, a feedback item's `id`, `app` and `at`,
  and a copy entry's `path`, `status`, `headers`, `body` and `size`. A record it can't
  read costs only that record.
- Every answer is a view type, never a stored record (most views are in
  `connector/wire.go`), so key IDs, key hashes and other internal fields never go on the
  wire.
- The files in `connector/testdata/wire/` are the contract: the connector's tests compare
  its answers with them, and Ovenlight's tests decode every one. They cover `apps`,
  `guests`, `invite-created`, `invite-created-group`, `invite-canceled`, `guest-removed`,
  `guest-removed-with-errors`, `guest-moved`, `guest-moved-with-errors`, `feedback`,
  `feedback-sent`, `claim`, `whoami-owner`, `whoami-guest`, `site-manifest`
  (`/.well-known/ovenlight.json`), `copy`, `pilot-light` and an `error-<code>` file for
  each code the phone reads except `unavailable`, and `unknown_caller` and `other_node`,
  which come only as plain-text refusals ([Other refusals](#other-refusals)).
  `go -C connector test -run TestWireFiles -update` rewrites them, but refuses to drop a
  key a file already has unless `-allow-drop` is added, which is only for a key no
  shipped build of Ovenlight needs.
- The phone never acts on an error's text, only on its status and
  [error code](#errors). An answer without a code it knows is an unknown failure, which
  never ends access or deletes anything.
- The phone tells which owner features a connector has from `can` in `GET /v1/guests`,
  never from its version: it offers a feature only when its name is listed (`group`
  invites, `move`). A new owner feature adds its name there.
- Put other new owner-facing behavior behind the connector's version
  (`Ovenlight-Connector-Version`), so the phone can tell whether a connector has it.
  Guests never get that header, so a guest-facing change needs another signal, such as
  a new field.
- A Pilot Light mailbox manifest's `version` stays 1. Phones from 1.1.0 drop a manifest
  with any other version, so they'd stop taking that connector's copies, and its
  `removed` and `off` would never wipe what they name. New data goes in new fields under
  version 1.

Connector releases keep working with each other's files the same way. After an update, a
coding agent's `ovenlight mcp` runs the old binary until the agent restarts it, and a
rollback runs the old binary on files the new one wrote. So the control socket and every
file in the config and state folders follow these rules too: add fields and commands, and
never rename, move or reinterpret one. An older binary drops the fields it doesn't know
when it rewrites a file, so data whose loss matters goes in a file of its own, as
`commands.json`, `keep-warm.json` and `unpublished.json` sit beside `config.json` and
`updates-off` beside `update.json`. Group
invites are kept in `groups.json` beside `sharing.json`, so an older binary never sees
one, and can't take it for an invite to one person.
`ovenlight version` prints exactly the bare version, since every installed updater checks
a new binary with it.

## Errors

Every error the connector makes carries a code in the `Ovenlight-Error` header. JSON
errors also carry it in the body:

```json
{"error": "not invited", "code": "not_invited"}
```

The refusals a browser may show as a page ([Other refusals](#other-refusals)) are plain
text with the header only.

| Code | Meaning |
| --- | --- |
| `not_invited` | a guest device removed from this app, or a claim with an unknown, expired, canceled or removed invite |
| `used_elsewhere` | the invite was already used by another device (a review or group invite, by 10) |
| `other_person` | the device belongs to another guest |
| `other_node` | the request named, in `Ovenlight-Node`, an app node other than this one, or named none or more than one (a 409) |
| `name_taken` | a group invite claimed under a name taken here (see `POST /__ovenlight/claim`) |
| `self_named` | an invite for someone who named themselves on a group link, a move of a device onto them, or of theirs onto someone already shared with, without `confirm` holding the ID of the person it's for (a 409) |
| `owner_only` | the admin API refused someone other than the owner; on port 443, a caller who is neither the owner nor a guest of this app |
| `two_owners` | the admin API refused everyone: with no owner recorded, the apps' nodes are signed in to two Tailscale accounts, so the computer has no owner (`ovenlight doctor` names the app) |
| `unknown_caller` | the node doesn't know the calling device yet, or this computer has no record of its invite; worth another try |
| `not_found` | no such route, invite, guest, guest device or screenshot, or a guest name that matches several people |
| `bad_request` | a malformed body, the wrong method, the wrong `Host`, a missing `X-Ovenlight-Request`, a cross-site request, a web page's post to feedback, an upgrade other than WebSocket, a group invite claimed without a name, a refused move, or a refused invite, a failed Tailscale API call included |
| `rate_limited` | feedback over its rate limit, or sent while the person's last is still arriving (a 409) |
| `too_large` | a feedback note or upload over its size limit |
| `not_subscribed` | an app asked to notify while Pilot Light's servers aren't delivering for this computer (a 402, until the owner subscribes in Ovenlight on their phone) |
| `unavailable` | the app isn't answering on its computer (a 502), or the connector can't serve the request now |
| `internal` | the connector failed |

A newer connector may send a code the phone doesn't know; the phone then reads the
answer as it would without one.

## Port 443: connector paths

Anything under `/__ovenlight/` is the connector's and never reaches the app; an unknown
path there is 404 `not_found`, in plain text.

A request may carry `Ovenlight-Node`, the Tailscale stable node ID of the one app node it
is for, as a phone's notification tap does. When that isn't this node's ID, the connector
answers 409 `other_node` ([Other refusals](#other-refusals)) before the app sees the
request. Until the node has read its own ID, for a few seconds as the connector starts,
such a request gets 503 `unavailable` instead, which a phone reads as the app being down.
A request without the header isn't checked. Like every `Ovenlight-*` header, it never
reaches the app.

### `GET /.well-known/ovenlight.json`

Anyone the connector admits (the owner, a guest who claimed an invite) may read it. It
describes the app for the launcher:

```json
{"name": "Interview Coach", "slug": "interview-coach", "icon": "/icon-512.png", "themeColor": "#1b1b1f",
 "shareTarget": {"action": "/share", "method": "GET", "enctype": "application/x-www-form-urlencoded", "params": {"title": "title", "text": "text", "url": "url"}},
 "version": 1}
```

`icon` (a path on the app's own origin), `themeColor` and `shareTarget` may be `null`.
When the connector's read of the app fails, the answer leaves `shareTarget` out, and the
phone keeps the target it saved. In `shareTarget`, `action` is a path on the app's own
origin, `method` is `GET` or `POST`, and `params` holds `text`, `url` or both, and may
hold `title`. Phones drop a target whose `action`, `method`, `enctype` and `params` names
come to more than 2,048 UTF-16 units together, counted as this answer gives them. The
phone sends a share with `Ovenlight-Share: 1` where it can (Android's POST takes no
headers), which keeps the request out of the sender's copy and doesn't reach the app. The
phone cleans `name` as it does [a link's labels](#invite-links), and ignores an answer
with `version` below 1 or a `name` that comes out missing. How the connector fills it in:
[app-contract.md](app-contract.md#discovery-name-icon-and-color).

### `POST /__ovenlight/claim`

A guest device binds itself to an invite. Body:
`{"key": "<the invite's auth key>", "waited": 5400, "name": "Annie"}`. `waited` is
optional: how long, in seconds, the phone has waited to claim since it first found this
computer out of reach, with a network, where a starter copy would have opened. A phone sends
none when only its own missing network held the claim up. `name` is optional too, and read only for a group invite (below). A claim that
waited a minute or more shows among the app's `waits` in `GET /v1/pilot-light`, unless a
starter copy couldn't have helped (a group invite, an app whose Keep Warm is off, or a
device the claim must retag, whose phone opens a starter only after the retag) or the
invite's link carried `sign`, which sends the person to a starter copy while they wait. The
connector matches the key's SHA-256 against its open invites. The claim may arrive at any
of the connector's shareable app nodes:

- At the invite's own app, the calling device must already carry the app's guest tag:
  either it joined with that key, or the owner added the tag to a device the person
  already has.
- At another app, the device must already be a guest there, with a claim on that app.
  The invite is checked and claimed as at its own app. The connector then adds the
  invite's app's guest tag to the device, and the app's node appears among its peers
  once that reaches the network.

A device belongs to one person, so it may claim only that person's invites. One
exception settles who an invite is for when it's accepted, at whichever app: an invite
for someone who has never had a device (not even one since removed) becomes the
device's person's, and the device gets the app under that person's name. Only that
invite moves. The person invited keeps their other invites, each of which settles the
same way when claimed, and drops out of the owner's lists once they have no invites
left. Such an invite gives a device that already has its app nothing: the answer is 200
with the device's own claim, and the invite stays open. A review invite never settles,
but a newer one for the same person takes over a device that holds the older: the device
moves to it and takes one of its places, with the same answer.
If the owner took the device's person off that app, and they hold it on no device, the
claim is 403 `not_invited`.

A group invite belongs to no one. A device that already belongs to a person joins as that
person, and `name` goes unused, unless the owner took that person off the invite's app
and they hold it on no device: then the claim is 403 `not_invited`, so a group link never
brings back someone the owner removed. A device the owner took off the app is refused
too, as for any invite. A device of no one becomes a new person called `name`, the name
its user typed. It must be 1 to 64 characters with no control characters, no line or
paragraph separator, no character that changes the direction of text (U+061C, U+200E,
U+200F, U+202A to U+202E or U+2066 to U+2069) and at least one visible character. It also
can't contain `=?`, which apps would read as an encoded name, or start with `-`. A claim
with a name that breaks any of these is 400 `bad_request`. Every name the owner types
follows the same rules. A name that reads the same as one a current person goes by, the
owner's Tailscale display name (or login, without one) or the name invites show for the
owner, or a device, invite or person ID here is 409 `name_taken`, so the phone asks for
another. A device gets 3 of those on a group invite; after that, its claims on it are 403
`not_invited`. The invite as a whole gives 30, 3 for each place; after that, every claim
from a device of no one is 403 `not_invited`, whatever its `name`, while a device that
already belongs to a person still joins as them. So a link answers which names are taken
at most 30 times (the counts are kept in memory, so a restart starts them again). Names
are compared composed (Unicode NFC), without case, without invisible characters (Unicode
Cf such as a zero-width space, variation selectors and the other default-ignorable code
points, such as the Hangul fillers), with every run of spaces as one (U+2800, the blank
Braille pattern, counts as a space) and trimmed; the name is kept as typed. Nothing
checks names that only look alike, so apps tell the owner by `Ovenlight-Role`, never by
name ([app-contract.md](app-contract.md#identity-headers)).

Claiming again from the same device is harmless. A review or group invite admits up to
10 devices, and every other invite one.

| Status | Code | Error text | Meaning |
| --- | --- | --- | --- |
| 200 | | | claimed: `{"name", "userId", "app", "appName", "owner"}`, naming the invite's app |
| 400 | `bad_request` | | no key in the body, or a group invite claimed by a device of no one without a valid `name` |
| 403 | `not_invited` | not invited | unknown, expired, canceled or removed, or claimed through an app the device doesn't hold |
| 403 | `used_elsewhere` | this invite was already used by another device | |
| 403 | `other_person` | not invited: this device already belongs to another guest | the invite is for someone else |
| 409 | `name_taken` | "Annie" is taken here; join under another name | a group invite claimed under a name taken as above |
| 405 | `bad_request` | POST only | not a POST |
| 500 | `internal` | the connector couldn't record the claim; try again in a moment | always this text, whatever failed |

The owner can't claim (404). A claim is accepted up to an hour after the invite's key
expires, for a device that joined just before.

### `GET /__ovenlight/whoami`

```json
{"role": "owner", "user": "Riley", "userId": "riley@example.com", "app": "interview-coach", "appName": "Interview Coach", "owner": "Riley"}
```

`role` is `owner` or `guest`; `owner` is the label the owner chose. A device that still
carries the app's guest tag after the owner removed it gets 403 `not_invited`, "You're
not invited to this app." The phone probes this path to learn that a share has ended. One
with the tag and no record here (it never claimed, or this computer's records were lost)
gets 403 `unknown_caller`, which ends nothing. Once the device loses the tag, the policy
stops it reaching the node at all. A tagged device without this app's guest tag that
does reach it gets 403 `owner_only`, "This app is private to its owner. If it's yours,
sign in to Tailscale on this device with the account the app uses."

### `GET /__ovenlight/copy`

The caller's Keep Warm copy: the app's answers to the GET requests this person's devices
made through the connector, asked again now as this person. A copy made within the last
minute is handed out again instead. The owner gets one, and the app's guests do once the
owner runs `ovenlight publish --slug <slug> --keep-warm everyone`:

```json
{"version": 1, "made": "2026-10-11T14:02:07Z", "maxAge": 2592000, "whoami": {"role": "guest", "user": "Sam", "userId": "guest:7c2e91a4d0", "app": "interview-coach", "appName": "Interview Coach", "owner": "Riley"},
 "entries": [{"path": "/", "status": 200, "headers": {"Content-Type": "text/html; charset=utf-8"}, "body": "<sha256>", "size": 5120}]}
```

`maxAge` is how many seconds the phone may keep the copy, the app's Keep Warm limit (30
days, or fewer, as few as 2, if the owner set one), and a phone keeps it no longer than
30 days whatever it says. `whoami` is what `whoami` answers this person. Each entry is a
path with its query, the status (a 2xx or a redirect), the headers a copy keeps, and the
body's SHA-256 and size. [app-contract.md](app-contract.md#keep-warm-copies) says which
paths a copy keeps and how they age. If the app refuses this person a start page they
opened, or answers it with something a copy can't keep, and still does 10 minutes later,
the answer is 404 `not_found`, as it is once the person hasn't opened the app for 30
days.

| Status | Code | Meaning |
| --- | --- | --- |
| 200 | | the manifest |
| 404 | `not_found` | no copy for this person (Keep Warm is off for them, they haven't opened the app for 30 days, or the app refuses them its start page), or the connector predates Keep Warm |
| 405 | `bad_request` | neither GET nor HEAD |
| 500 | `internal` | the connector couldn't make the copy |
| 503 | `unavailable` | no new copy, and the phone keeps the one it has. Its message reads "\<app> is answering, but not with its start page right now" when the copy would have nothing for a start page the person has opened, not even its last answer, and the app answered another path with something a copy keeps or turned the start page away (a refusal, or an answer a copy can't keep). It reads "\<app> has no copy for you yet. Open the app and it makes one." when this computer's copies were lost, or are newer than 30 days, and it has never had one for this person, and "Keep Warm makes no new copies of this app for you right now" when it has lost the app's Keep Warm setting. Otherwise it reads "\<app> isn't responding on its computer right now" |

### `GET /__ovenlight/copy/<sha256>`

One body of the caller's current copy, as `application/octet-stream` with
`Cache-Control: no-store`. A hash the caller's copy doesn't name gets 404 `not_found`, so
nobody reads another person's copy by guessing a hash.

### `POST /__ovenlight/push`

The owner and guests, from Ovenlight itself: a request with `Origin` or `Sec-Fetch-Site`,
which a web page sends, gets 403 `bad_request`. Registers the calling phone's push key
for this app (Pilot Light):

```json
{"key": "<the phone's X25519 public key for this app, base64>", "to": {"apns": {"token": "<APNs device token, lowercase hex>", "sandbox": false}}, "grant": "<the phone's push grant for this app, base64url>", "alerts": true, "wakes": true, "sleep": true, "misses": {"none": 1, "old": 2}}
```

`to` is where the phone takes pushes, an object naming exactly one transport: `apns` for
an iPhone's APNs device token, or an Android phone's Firebase installation ID (FID),
`{"fcm": {"fid": "<FID>"}}`, 22 letters, digits, `_` and `-`, or on a phone whose Play
services predate FID registration `{"fcm": {"token": "<FCM registration token>"}}`, 32 to
4,096 letters, digits and `_:.-`: exactly one of the two, kept as given since its case
matters. `grant` is the phone's push grant for this app, 16 bytes in base64url without
padding ([Push grants](#push-grants)): a `to` without one is 400 `bad_request`, and one
without `to` isn't kept. A phone sends `to` and `grant` only once the relay has confirmed
a set of grants holding this one at that address, and only to a computer whose last
answer said `notifies` (an iPhone) or `push` (an Android phone), so they go only to a
computer that says it has Pilot Light (a modified connector can say so without a
purchase), and the phone registers again at once when an answer changes that. Without
`to`, as before such an answer or on an iPhone whose push registration failed, a phone
still gets mailbox copies. `alerts`
sends it this app's notifications, `wakes` a push when its mailbox copy changes, and
`sleep` the computer's offline alert, honored only from the owner. Each needs `to`. On
iPhone, `alerts` is notifications allowed and the app not muted, `sleep` is notifications
allowed, and `wakes` is always true, since a background push needs no permission.

`misses` is optional: the times since the last registration that the person opened the
app while its computer couldn't be reached and found no copy (`none`) or an old one
(`old`). They count toward the app's `missing` and `old` in `GET /v1/pilot-light`, or
its `copiesOff` when Keep Warm keeps no copy for that person, at most 100 a device a day.

A registration answers `{"push": bool, "notifies": bool}`. `notifies` is `true` when this
computer has Pilot Light, so Pilot Light's servers deliver this computer's notifications,
and the phone may ask for permission to show them. It stays `true` for a day and 15
minutes after the relay first turns the purchase down (`refused`), and neither a failure
nor a restart starts that count over, so through a refusal that clears within that day a
phone keeps its address and keeps reading the copies the relay already holds. The
connector sends neither notifications nor new copies under a refusal. `push` is `true`
when `notifies` is, and the registration as sent gets alerts (`alerts`, or `sleep` from
the owner while the computer's offline alert is on) or wakes (`wakes`, for an app that
keeps this person's copies in the mailbox), so its address would be used now. An Android
phone starts Firebase only once an answer says `push`, which the iPhone ignores. Each
phone remembers, across launches, which apps' computers last answered `notifies: true`,
and asks the relay's mailbox only for those apps' copies, with `User-Agent: Ovenlight`
exactly: the relay answers any other User-Agent, or none, with a missing object's 404
`not_found`. A change after the answer (Pilot Light starting or lapsing, the offline
alert, the app's Keep Warm) reaches the phone at its next registration, which comes each
time Ovenlight comes to the front, and for every app once the phone hands a computer the
purchase that turns its Pilot Light on.

`{"key": "...", "remove": true}` is for an app removed from Ovenlight, which deletes its
key there: the connector forgets the calling device's registration for the app, and the
same person's with that key. It answers `{}`. Both answer 400 `bad_request` for a
malformed body, key (one nothing can be sealed for included), `to` or `grant`, and 405
`bad_request` for a method other than POST. Ovenlight registers when the app's computer
answers, once each time Ovenlight comes to the front and again whenever it changes (a new
address, key or switch, or the phone's node coming back as a new tailnet device), at once
when the person turns the app's notifications on or off in its menu, and sends
`remove: true` when they remove the app, at each look until the connector takes it, for
30 days at most. A registration or removal that gets no answer, a 5xx or 403
`unknown_caller` (as just after a join or a sign-in) goes again at the next look, about a
minute on when that computer answered the last one, while Ovenlight runs. For a guest,
the phone keeps its device on the owner's tailnet logged in until then, even after Leave.
That device holds nothing else and logs out once no removal is owed through it. One the
owner removed owes none, since the connector forgot its registrations with it, and logs
out at once. The connector keeps one registration for each app and device, and for each
app and person's key, since one phone can reach it as two tailnet devices. Two phones
keep two, with or without an address. Every push to an address (an app's notification, a
offline alert or its all-clear, and a mailbox wake) carries its registration's `grant`.
The connector forgets a registration once the device no longer reaches the app (as once
its sync with the tailnet finds the device deleted). It forgets only the address and
`grant`, keeping the key for copies, from every registration at an address the push
service no longer takes, and from each registration still holding both the address and
the grant of a push the relay refuses because the phone there doesn't allow that grant
(`not_allowed` for a send or a wake, or an offline alert's index in a check-in answer's
`notAllowed`). For the owner's devices it also reads the network maps of the running app
nodes, and forgets a device's registration once the maps have shown it gone for 90
seconds or more. A device is gone when the maps lack it or hold it only with its key
expired, as a phone's Sign Out leaves it. An offline device stays in the maps and is
kept. How messages are sealed: [security.md](security.md#pilot-light).

### `POST /__ovenlight/feedback`

Owner and guests, from Ovenlight itself. Body:

```json
{"note": "The timer skips a second", "pageUrl": "https://interview-coach.example.ts.net/q/3", "screenshotPngBase64": "..."}
```

A note, a screenshot or both. Answers `{"id"}` on success, 400 (`bad_request`, or
`too_large` over a size limit) for a bad body, 405 `bad_request` for a method other than
POST, 403 `bad_request` for a request with `Origin` or `Sec-Fetch-Site`, which a web page
sends, 429 `rate_limited` over the rate limit, 409 `rate_limited` while the same person's
previous upload is still running (the phones show a 429 in words of their own, and any other
error in the connector's), and 500 `internal` when the feedback or its screenshot can't be
saved, and then none of it is kept. The same feedback from the same person within five
minutes, as after a lost answer, answers the first one's `id` and adds nothing. There is no
507: a full inbox makes room instead. Limits: [security.md](security.md#feedback).

### Other refusals

Before any of the above, the connector answers with plain text and the code in
`Ovenlight-Error`:

| Status | Code | Text | When |
| --- | --- | --- | --- |
| 421 | `bad_request` | Open this app at its full address, `https://<name>/`. | `Host` isn't the node's name |
| 403 | `bad_request` | Cross-site requests are refused. | see [app-contract.md](app-contract.md#cross-site-requests) |
| 403 | `unknown_caller` | Unknown caller. | WhoIs doesn't know the device yet |
| 403 | `unknown_caller` | This computer has no record of your invite. Ask the person who shared this app. | a device with the app's guest tag and no record here |
| 403 | `not_invited` | You're not invited to this app. | a device with the app's guest tag that was removed from the app |
| 403 | `owner_only` | This app is private to its owner. If it's yours, sign in to Tailscale on this device with the account the app uses. | anyone else |

Past them, a request whose `Ovenlight-Node` isn't this node's ID gets 409 `other_node`,
and an upgrade other than WebSocket 400 `bad_request`, both in plain text. When the app
isn't answering, a request gets 502 `unavailable` in plain text, but a page's event stream
(a GET that accepts `text/event-stream`) gets no answer: its connection ends, so the
browser opens the stream again by itself. A request the connector ends, as when it stops or
the app's owner changes, ends the same way.

## Port 8443: the admin API

JSON, for the owner's Ovenlight only: an untagged device of the computer's one owner (the
recorded one, or else the one user every app's node names), by WhoIs. Anyone else, a
second person's node included, gets 403 `owner_only`, and the tailnet policy closes the
port to guests as well. A wrong `Host` gets 421 and a cross-site request 403, both
`bad_request` and before the owner check. With no owner recorded, it answers 503
`unavailable` only until the connector has read its config, and 403 `two_owners` to both
people while the apps' nodes are signed in to two Tailscale accounts. Requests that
change something need the header `X-Ovenlight-Request: 1`, which a web page can't add to
a cross-site request without a CORS preflight the API never grants.

| Route | Does |
| --- | --- |
| `GET /v1/apps` | this connector's apps: `slug`, `name`, `url`, `state`, `online`, `shareable`, `guests`, `keepWarm` (`owner`, `everyone` or `off`), `node` (the stable ID of the app's node in the tailnet, once that node has one, and left out while the app has no node running). An app missing from the app list that was never unpublished is listed too, as `not running` and by its slug where its name isn't known, while guests, Keep Warm copies, phones registered for notifications or its command or Keep Warm setting are still on record for it |
| `POST /v1/invites` | `{"to": "Sam", "app": "<slug>"}` for someone new; for someone already shared with, `{"person": "<ID>", "app": "<slug>"}`, or `{"to": "Sam", "existing": true, "app": "<slug>"}` by name; `{"group": "Family chat", "app": "<slug>"}` for a group invite, labeled as the owner calls the group, under the [name rules](#post-__ovenlightclaim), with none of the others. With `person` or `existing`, 409 `self_named` refuses someone who named themselves on a group link unless `confirm` holds their ID |
| `DELETE /v1/invites/{id}` | cancel an open invite: an unused one, or a review or group invite with places left (devices that claimed it keep the app) |
| `GET /v1/guests` | `can` (what this connector does beyond the first release's sharing, which the phone offers only when listed: `group` invites, `move` and `selfNamed`), `guests` (removed ones too, with `removedAt`; `lastOpened`, the day the device last opened the app, as `2026-10-13` on the computer's calendar, from `openedSince` on. `review` marks a device that joined through a review invite: it can't be moved. `selfNamed`, `{"link", "at"}`, is on each record of a person who named themselves on a group link: the link's label ("" once its record is gone) and when), `invites` (open invites to one person each), `unclaimed`, `openedSince`, `taggedDevices` (`apps`, `guests` and every tagged device in the tailnet, `tailnet`, as of `lastSync`), `lastSync`, `syncError`, `policyWarning` (one sentence while the tailnet policy lets guest devices reach more than their apps), `groupInvites` (below); `ovenlight guests --json` prints the same view, but fences in `<untrusted-...>` tags each guest's `name` and `deviceName`, each unclaimed device's `name`, `hostname` and `os`, and the `to` of each invite in `invites`. This API sends them unfenced |
| `POST /v1/guests/{deviceId}/move` | puts a guest device, with every app it holds, under another person: someone new, `{"to": "Annie"}`, whose name must be free, or someone already shared with, `{"to": "Annie", "existing": true}` or `{"person": "<ID>"}`. Answers `{"from", "to", "person", "guests"}`: the old and new names, the person ID the device now has and its records, with `errors` too when the move was made but something after it failed (saving it, or the device's tags in the tailnet), each a sentence to show. See [Moving a phone](#moving-a-phone). 404 `not_found` for a device with no current app, 400 `bad_request` for a move to the device's own person, a name taken or unknown, someone the owner took off an app the device holds (naming the apps), or a device that joined through a review invite. 409 `self_named` refuses a move onto someone who named themselves on a group link, or of their device onto someone already shared with, unless `confirm` holds the ID of the person the device goes to |
| `DELETE /v1/guests/{ref}` | a device ID removes that one device; an invite ID removes the devices that claimed it (several, for a review or group invite) and cancels the invite if it is still open; a person ID or name removes every device and open invite of that person. `?app=<slug>` limits it to one app; `?by=person` reads `ref` only as a person ID. Each group invite still open that a removed device joined with is canceled too, with `canceledWhy` (see [security.md](security.md#invites)). The answer's `canceledInvites` lists every invite it canceled |
| `GET /v1/feedback` | the inbox, newest first; `?app=<slug>`, `?limit=<n>`. `ovenlight feedback --json` and the MCP server's `feedback_list` use the same view, but fence what guests wrote and every `pageUrl` in `<untrusted-...>` tags. This API sends them unfenced. `status` (MCP and `--json`, `sharing.latestFeedback`) gives only the `id`, `at`, `app`, `from`, `role` and `userId` of the latest three |
| `GET /v1/feedback/{id}/screenshot` | the PNG |
| `GET /v1/pilot-light` | `active` (a purchase is stored and the relay didn't turn it down at its last answer. Only the relay ends it: past `expires` it stays `true` while the relay asks the store whether it renewed, which the connector has it do once `expires` passes, or at once while there's no `expires`, and hourly after until an answer gives a later one, and a 402 from the relay turns it `false`, as does a 403 `too_many_connectors` or `closed`, until the relay takes a request under that purchase), `refused` (present and `true` when the relay turned the stored purchase down, the last time it was asked: for a day and 15 minutes from the first refusal, which neither a failure nor a restart starts over, the connector checks in every minute while the relay may hold this computer's sleep watch, or else asks the relay about the purchase hourly, and after that, for a 402, until one of the owner's phones hands a proof on, it sends nothing under it but the stop for a watch it holds, again hourly while that stop fails, and, once a day until 100 days after the first refusal and about once whenever the connector starts, an ask about the purchase, so a payment that goes through weeks after it failed ends the refusal by itself, while under a 403 a notification gets that refusal without asking the relay, its copies still go, it asks the relay about the purchase at least weekly, and the first request the relay takes ends the refusal; a restart forgets the refusal until the relay answers again; a 402 under an older purchase than the stored one leaves all of this as it is), `expires` (when the stored purchase stops counting, as Pilot Light's relay last answered, for any store, by the relay's clock; left out before its first answer), `alerts` (whether this computer's offline alert is on), `alertsDefault` (`true` while that's its default: on, unless the computer runs on a battery and sleeps when its lid closes, checked hourly; `false` once the owner set it), `quiet` (the alert's quiet hours, `{"from": "23:00", "to": "07:00"}` in the computer's local time, crossing midnight when `to` is earlier; absent when off), `utcOffset` (the computer's offset from UTC now, in minutes, so a phone elsewhere can label quiet hours as the computer's time), `computer` (the computer's name, as its offline alert names it), `devices` (devices registered for any app's notifications or copies), `sleepPhoneLimit` (how many of the owner's phones the offline alert can't reach, past the relay's 20 phones (15, and 5 more kept for the owner's, which the offline alert can take but a notification can't; the all-clear reaches the phones the alert did), as of the last check-in; present when any), `sleepWatchedElsewhere` (present and `true` while the relay answers the check-ins 403 `not_yours`: another purchase is watching this computer, so it takes none under this one, and the connector asks again hourly), `sleepNoPhone` (present and `true` while Pilot Light is active and the offline alert is on but none of the owner's phones takes the alert, registered with `sleep`, an address, and a key this computer can seal for, so the relay watches nothing for it. Never present with `twoOwners`, or before the computer knows its owner), `sleepPhones` (how many of the owner's phones take the alert, as `sleepNoPhone` counts them, while Pilot Light is active and the alert is on; left out when none) and `sleepPhonesSeen` (when each of them last registered for the alert, by this computer's clock, oldest first, rewritten at most once a day while its registration is unchanged), `refusedFor` (the relay's code for that refusal, `not_subscribed`, `too_many_connectors` or `closed`, present while `refused` is), `checkedIn` (when the relay last took a check-in that watches this computer for the offline alert, by this computer's clock, kept across restarts; present while `active` is, the alert is on and the relay watches, which is until the alert that check-in armed is due), `unheardSince` (since when the relay has taken no check-in from this computer, by this computer's clock; present while `active` is, the alert is on, a phone of the owner's takes it and `checkedIn` is absent, once it has neither taken a check-in nor turned one down with a 400, 402 or 403 for 30 minutes of the computer being awake. A sleep starts those 30 minutes over, a change of the clock doesn't count toward them, and the next check-in it takes, or turns down so, clears it, as does having none to send: the alert off, no phone that takes it, or every app signed out. `status`, `pilot-light` and `doctor` say it in words), `lastRefusal` and `lastRefusalAt` (the relay's last refusal, since the connector started, of a request from this computer under the stored purchase, by its code (up to 40 lowercase letters and underscores), or its HTTP status for an answer with no such code, and when, by this computer's clock, kept until a phone hands on another purchase, or until the relay takes a request or hands back a renewal once any `Retry-After` it gave has passed: `too_many_connectors` is a computer past its purchase's 10, and `closed` is a purchase support closed to all but the computers it named, each turning `active` `false` as above, the second until support adds this computer by the computer code `ovenlight pilot-light` prints or reopens the purchase), `lastRefusalReason` and `lastRefusalUntil` (of that refusal: `day` when it was a send past the purchase's 2,000 messages a day, each phone one reaches counting one, which the connector tells from a `rate_limited` answer to a send whose `Retry-After` is over a minute, since the relay's answer doesn't name its limit, and when its `Retry-After` ends, a day on at most, by this computer's clock; each absent when it doesn't apply), `relayAheadSeconds` (the relay's time minus this computer's, in whole seconds, as of the relay's last answer; absent until the relay first answers after a start, and while the clocks agree to within half a second. `ovenlight pilot-light` and `status` subtract it to show `expires` and `mailboxHeldUntil` on this computer's clock, and `doctor` to show `mailboxHeldUntil`, while `pilot-light --json`, `status --json` and the MCP server's `status` give them as they are. `doctor` also warns, while Pilot Light is active, when it puts this computer's clock more than a day off the relay's, either way (its `clock` check)), `mailboxHeldUntil`, `mailboxHeldFor`, `mailboxCopiesOnly` and `mailboxRemovalsHeld` (while the mailbox holds back, because the relay asked for a pause or refused this computer: until when, by the relay's clock, and the relay's code. A pause after an index's or a copy's 429 holds only copies and starters, while revocations go on, and sets `mailboxCopiesOnly` present and `true`. A day with none of the relay's writes left (`copies` is `waiting`) shows the same way, held until 00:00 UTC for `rate_limited`. One after a revocation's own 429, once the relay's room for revocations is spent, holds revocations too until its Retry-After, and sets `mailboxRemovalsHeld` present and `true`. A refusal holds back everything and sets neither. Each holds only under the purchase it came under), `copies` (`thinned` while a round of this 15-minute pace or the last held a copy back, the owner's or a guest's, to stay within the pace's share of the writes the relay says are left. The owner's copies go first, then guests' by the longest since their last copy or try, at least one a pace while the writes left outlast the room the share keeps back for the purchase's other computers that wrote that day, two writes a pace (a manifest and a start page) each for their owner's and guests' copies until 00:00 UTC. `waiting` once the relay said none of its day's writes are left, or answered a copy with a 429 whose wait ends at 00:00 UTC: no copy goes until then, the owner's included. Removals still go on the room the relay keeps for them, and a 429 once that's spent shows as `mailboxRemovalsHeld` instead. Absent otherwise, while the mailbox is held for another reason, before the relay answers a write of its day, and from the connector's start until its first answer from the relay), `twoOwners` (present while two people's untagged app nodes leave this computer no owner, so its notifications and offline alert reach no phone: `{"first": "<account>", "firstApps": ["<app>"], "others": [{"slug": "<app>", "login": "<account>"}]}`, `first` the account most apps are signed in as (the earliest in the config, of a tie), `firstApps` the apps signed in as `first`, and `others` the apps signed in as anyone else; the admin API's 403 `two_owners` is the same state). `proof` is the stored proof as kept, there for the owner's phones to hand on to another of the owner's computers that lacks one: it's a bearer credential, so it appears here and nowhere else, never in `ovenlight status`, `ovenlight pilot-light` (`--json` included), the logs or the MCP server. `apps` has each app's counts over the last 7 days: `slug`, `refused` (notifications no server delivered, since Pilot Light's servers deliver only while the owner subscribes, counted only where a phone of someone it's for takes the app's notifications), `phoneLimit` (notifications the relay didn't deliver, to phones past the 15 a computer may send notifications to in 30 days), `waits` (claims that waited for this computer, a minute or more, for an invite whose link carried no `sign` and that a starter copy could have helped, so never a group invite's, one to an app whose Keep Warm is off or one whose device the claim retags: `name`, `seconds`, `at`), `missing` and `old` (openings that found no copy, or one over a day old, while this computer couldn't be reached), `copiesOff` (openings that found none because Keep Warm keeps no copy for that person) and `tooLarge` (present and `true` for an app whose copies pass 64 MiB, or would take the mailbox past the 155,000 objects the relay holds for a computer, which the mailbox leaves out) |
| `PUT /v1/pilot-light` | `{"proof": "<store>:<proof>"}`, as `apple:<StoreKit signed transaction>` or `play:<Google Play purchase token>`, which the connector keeps as given and never reads. It takes the stored proof's place when that one isn't `active` (none, or one the relay turned down), and otherwise the stored one stays. Either way the connector asks the relay about the proof it then holds at once: one it took reads `active` until the relay says otherwise, and the turned-down one sent again (a Play subscription back from account hold keeps its token) stays turned down until the relay takes it. A newer proof in any relay answer, such as a renewal or a replaced Play token, takes the stored one's place. Answers as `GET` does, kept or not, or 400 `bad_request` for a proof that isn't `<store>:<proof>` |
| `PUT /v1/pilot-light/alerts` | any of `{"on": true}`, `false`, or `null` for the default, and `{"quiet": {"from": "23:00", "to": "07:00"}}`, or `null` for none, as `HH:MM` on a 24-hour clock. Answers as `GET` does, or 400 `bad_request` with neither, a time that isn't `HH:MM`, a window that starts as it ends or one over 23 hours, changing nothing |
| `DELETE /v1/pilot-light` | forgets the purchase |

Open invites are the `invites` of `GET /v1/guests`. A review invite stays among them,
`state` `sent`, while it has places left, even once devices have claimed it. Group
invites are the `groupInvites`, in the same view: `"group": true`, `joined` (the devices
that claimed it, removed ones too), `places` (10), `to` the owner's label for the group
and `person` always `""`. Each is listed while it has places left, and also once the
connector canceled it itself, `state` `canceled` with `canceledWhy` saying why, until it
would have expired ([security.md](security.md#invites)). Any other route
or method gets a JSON 404 `not_found`.

### Moving a phone

A guest's phone that joined with someone else's invite is moved to the right person.
Where the device goes depends on whether it is the only device its person has ever had
(no other device's record, removed ones included):

- **The only one, to someone new:** the person is renamed. The person ID stays, and so
  does everything keyed by it: feedback (whose `from` reads the new name), the phone's
  notification registration and its Keep Warm copy.
- **Otherwise** (the only one, to someone already shared with, or one of several): the
  device takes the other person's ID, or a new one for someone new, and the old person's
  Keep Warm copies and recorded requests for the apps the device held are deleted, since
  they were made on it. So the old person's other devices lose their copy of each of
  those apps until one of them next opens it with this computer reachable. The device's
  feedback and notification registration move with it. With Pilot Light the next mailbox
  round the relay takes, whatever the pace or the clocks, wipes the copy the phone holds,
  unless this computer lost its mailbox ledger since sending it
  ([security.md](security.md#invites)). The phone fetches its new person's when it next
  reaches this computer.

Each guest phone keeps, for each app, the person ID its computer last took it for: the
`userId` of the last `whoami` answer to reach it, a look's or an opening's. A copy never
changes it, except that with none yet the first copy taken that names a person sets it.
Only that person's copies come in or open. Each `off` names, as a copy's `whoami` does,
the person the computer takes the phone for, and wipes the copy held whomever it names,
without setting a person. The phone takes an `off`, as it does a `removed`, by its `seq`
alone and never by its `made`, so one it hadn't taken can wipe a copy it fetched directly
since, once ([security.md](security.md#in-the-mailbox)). A `whoami` naming someone else
closes any page showing the copy held, deletes it and fetches the new person's at once. A
mailbox copy for anyone else is refused and deletes the copy held, since without the
computer's clock a copy made before a move can't be told from one made after a move back.
Its `seq` isn't spent, so it comes in if the phone's person later agrees. Within one
person, a copy fetched directly replaces the one held, and a mailbox copy replaces it
only under a higher `seq` and when it wasn't made before it. The person ID is kept
outside the copies, so a relaunch, a 404 or an `off` leaves it, and it goes only with the
app. If writing a new person ID fails, a relaunch brings back the old one until the phone
next reaches the computer, so until then a mailbox copy for the old person can come in.

When the device was its person's only one, the old name's open invites go to a fresh
person ID under the old name, no longer listing the device, so that person is still
invited, and the next mailbox round builds their starter copies again as that person. The
starters built as the old person leave the mailbox in that round, whether or not the new
ones go. A move to someone the owner took off an app the device holds is refused: invite
them to it again first. A move ends the device's open connections, whose requests carry
the old name.

`POST /v1/invites` answers `{"invite": {...}, "link", "appLink", "appName", "owner",
"devices", "tagErrors", "message"}`: `link` is the universal link (an App Link on
Android) and `appLink` the same invite as `ovenlight://join?...`. `message` is the text
to send, with the link in it, as `ovenlight share` prints it. All three carry the key
and are shown once.
`message` is the only invite wording the phone sends: it composes none of its own, and
without `message` it sends just the link.
`devices` names the person's devices that can now reach the app, and `tagErrors` those
that couldn't be tagged yet, and is never set for a group invite. Review invites can only
be made in a terminal. A group invite's `message` says it works for several people: "I'm
sharing Echo Board with you all in Ovenlight, an app for your phone. Open this link on
your phone within 3 days and type your name to join. It works for up to 10 phones:",
followed by the link.

## The version header

The connector sends its build in `Ovenlight-Connector-Version` on admin API answers and
`whoami` answers to the owner. Guests never see it. `ovenlight status --json` reports it
as `daemonVersion` (its `version` is the command's own binary). The value is a release's
version (such as `1.0.0`), else the module version, else `devel-<commit>`, with
`-modified` when the tree had changes. Ovenlight 1.1.0 reads it only when a connector
answers `/v1/pilot-light` with 404 `not_found`: a plain release number from 1.1.0 on
means that connector updates itself to one with Pilot Light.

## The computer header

Admin API answers to the owner carry `Ovenlight-Computer`: the computer code `ovenlight
pilot-light` prints, a one-way code of the connector's ID, never the ID itself. A refused
caller gets none. Neither does the owner while the connector is still reading its config
(503 `unavailable`), nor any caller of a connector whose ID isn't valid. The code stays
the same through restarts, updates and a reinstall without `--purge`, and moves with a
copied state folder.

A phone keeps each computer's code, and the apps and nodes its last answer listed, until
Sign Out, and sends neither anywhere. It uses them for one thing. It takes an app of the
owner's off the phone only when the computer that listed it answers under that code
without it, no answer lists it, and a fresh read of the tailnet, made after the answers,
shows the app's name at the node that computer last stated for it, with that node
offline. Two answers under one code remove none of that computer's apps. An answer with
no code removes nothing, and neither does a name at a node that's online, at another node
or at none.

## Invite links

`ovenlight share` and `POST /v1/invites` produce the same invite in two forms:

```
https://ovenlight.app/join#v=1&control=&key=&owner=&app=&invite=&host=&name=&sign=&to=
ovenlight://join?v=1&control=&key=&owner=&app=&invite=&host=&name=&sign=&to=
```

A group invite's link is `v=2`, with the same fields but `to`, plus `group=1`. Ovenlight
1.0 refuses any version but 1 with "This invite needs a newer Ovenlight", the right
answer for a phone that can't ask a name.

The first is the one to send. Its fields ride in the fragment, which browsers never send
to a server, so the key never reaches the website. It opens Ovenlight when it's
installed. Otherwise the page offers a way to get the app and, to a guest who has it,
Open in Ovenlight: on Android the second form, and on iPhone the first, moved to
`open.ovenlight.app`, a domain only Ovenlight claims. On iPhone it also offers Copy
Invite, which copies the first to paste under Join with Invite. `ovenlight share` prints
only the first, since any app on the phone may claim the `ovenlight://` scheme.
`POST /v1/invites` answers both. On Android, Open in Ovenlight hands the fields over as
`intent://join#<fields>#Intent;scheme=ovenlight;package=com.snowyghost.ovenlight;end`,
which reaches Ovenlight as `ovenlight://join#<fields>`. Naming the package keeps any
other app from taking the invite, and the fragment keeps the key out of the system log,
which on Android 10 to 12 records a custom-scheme link's query. Ovenlight on Android
takes the fields from either part. The fields are form-encoded (`+` is a space) and may
come in any order: the connector sorts them by name.

| Field | Required | Meaning |
| --- | --- | --- |
| `v` | yes | `1`, or `2` for a group invite |
| `control` | yes | the owner's control server; must be `https` (debug builds also take `http` on loopback) |
| `key` | yes | an auth key tagged `tag:ovenlight-guest-<slug>`, single use (reusable for a review or group invite); ASCII, no whitespace, up to 1,024 characters (a Tailnet Lock wrapped key is about 335; Ovenlight 1.0 takes 256) |
| `app` | yes | the app's slug; letters, digits, `-` and `_`, up to 64 characters |
| `invite` | yes | the invite's ID on the connector; letters, digits and `-`, up to 64 characters |
| `host` | yes | the app node's MagicDNS name, a plain DNS name |
| `owner` | no | how the owner calls themself |
| `name` | no | the app's name |
| `sign` | no | the connector's Ed25519 public key, 32 bytes in unpadded base64url, there only while the connector writes the invite's starter copy itself (Pilot Light active, Keep Warm not off, not a group invite), and only once the relay holds the starter's name for this connector; without it the phone fetches no starter copy, and it ignores `sign` on a link with `v=2` and `group=1`. A link that went without `sign`, as a group link always does, may point at a name the connector doesn't hold ([Starter copies](#starter-copies)), so whoever relays it can add a key of their own, rewriting a group link as `v=1` first. |
| `to` | no | the name the owner gave the person invited; never on a group invite |
| `group` | with `v=2` | `1`: a group invite, where each person joining types their name |

The phone cleans the labels (`owner`, `name`, `to`). It drops control and format
characters, except the zero-width non-joiner and joiner (U+200C, U+200D) and the tag
characters in flags such as England's (U+E0020 to U+E007F). It turns line and paragraph
separators into spaces, trims the ends and keeps at most 64 characters as people see
them. A character of more than 16 code points keeps its first 16 and ends the label.
A label left with no visible character ([as for names](#post-__ovenlightclaim)) counts
as missing: the join sheet then calls the owner "Someone", names the app by `app` and
leaves out whom the invite is for. Names in the claim's answer and in `whoami` are
cleaned the same way, and one that comes out missing renames nothing.

The key is a credential until it is used up: by one device, or by 10 for a review or
group invite. It expires when its invite does ([security.md](security.md#invites)).

### Starter copies

A link with `sign` has a starter copy in Pilot Light's mailbox, under a name and key
derived from the SHA-256 of the link's `key` and its `host`, and sealed with the
signature first, then the manifest's JSON. The manifest is a copy's, `maxAge` included,
with `kind` `starter`, `expires` (the invite's expiry, claim grace included) and
`invite`, the ID of the invite it was made for. The phone opens a starter only when the
link's `host` is among its tailnet peers, the signature checks with `sign`, and `kind`,
`host` and `invite` are the link's. A guest's tag reaches only the owner's app nodes, so
a `host` made up by someone relaying the link gets no starter. Anyone holding two links
to one app could seal one's signed starter again under the other's key, and only `invite`
tells them apart. `connector/testdata/mailbox/vectors.json` has a starter, a forged one
and one sealed again under another invite's key, which the phone refuses.

Before the link exists, the connector writes an empty starter at the name, with no
entries or `maxAge`, which the phone opens as none. The relay gives a name to the first
connector that writes it, and the link gets `sign` only if the relay took this one. A
starter's `Ovenlight-Expires` is its name's hold: 30 days after the invite's expiry, and
at most 92 days after the name was taken. The hold runs by the relay's clock, so while
the relay hasn't answered the connector since it started, the connector first sends the
relay an empty batch of messages to learn that clock. That counts as one message against
the purchase's 100 a minute and 2,000 a day. Once the invite closes, goes to someone else
or loses Keep Warm, the connector writes the empty starter there at its next round, and
the name holds it until the hold ends.

## Joining, on the phone

1. Ovenlight checks the link (version 1, or 2 for a group link, an https control server,
   every required field, a plain DNS host, and Tailscale's own control server when the
   host is under `ts.net`) and asks "Join Riley's Echo Board?", warning when the control
   server isn't Tailscale's.
2. It starts a guest node with the key and waits for it to run. The key is
   preauthorized, so the node never waits for the owner.
3. It checks that the node is in the network the invite names (its MagicDNS suffix
   matches the part of `host` after the first label). A node this join registered
   elsewhere logs out; one that joined earlier just doesn't claim.
4. It posts the key to `https://<host>/__ovenlight/claim` through that node. An answer
   with the code `used_elsewhere`, `other_person`, `not_invited`, `bad_request` or
   `not_found` is final, and `name_taken` is too: the phone asks for another name.
   Anything else, `unknown_caller` while the connector doesn't know the new device yet
   and any answer without a known code among them, is retried for up to 25 seconds; the
   invite is then kept for Try Again.

The phone tells joins apart by the link's control server, network and invite ID together.
A link with the same invite ID from another control server or network is a separate join:
it shows none of this one's progress and can't open, retry or stop it.

A second invite from the same owner (same control server and network) reuses the node
and only claims. The node may not reach the invite's app yet: the invite's host is
absent when the node is connected and has a network map that doesn't list the host at
all (a host listed as offline is present). Ovenlight then claims through the hosts of
that owner's other apps on the phone instead, online ones first, one at a time until
one gives an answer other than a failure to connect, and reads that answer as above.
After a 200 it waits up to about 30 seconds for the invite's host to appear, as the
connector tags the device, then adds the app as any claim does. With no other host
reachable, it claims at the invite's host as before. Accepted invites are saved until
claimed, so a relaunch finishes an interrupted join.

A group link (`v=2`) asks "Your name" on every phone and won't join without one. The name
rides with the pending join to the claim's `name`, through a resumed join too, and the
connector uses it only for a device that belongs to no one: a device that already belongs
to a person joins as that person. A phone already in that tailnet claims through another
app as above, since a group invite tags no device ahead of its claim.

## Keep Warm, on the phone

From version 1.1.0, Ovenlight keeps a copy of an app it found on the owner's tailnet, or
one someone shared, when its host is a `ts.net` name:

- It asks for the copy 10 seconds after the app's page loads live, so the page's own
  requests are in it, and again when the live page comes back on screen, unless the copy
  it has, or its last try, is under 10 minutes old. Whenever Ovenlight looks at a
  network's computers (as it starts, and each time it comes to the front), it does the
  same, 10 seconds later, for every app it has a copy of whose computer answers, except
  an app that's open or opening, whose page asks for its own. Leaving Ovenlight ends any
  wait without asking, and none starts until Ovenlight is back. It fetches the bodies it
  lacks, checks each against its hash, and swaps the new manifest in only once it has
  them all and it holds the app's start page. It fetches a copy, from the computer or the
  mailbox, only when the phone would still have 256 MB free after the bodies it lacks,
  and otherwise keeps the one it has. An entry it can't read costs only that entry. The
  computer's 404 `not_found` deletes the copy it had, and any other failure (the
  mailbox's 404 included) keeps it.
- When the app opens, it shows the copy at once if the phone has no network, the node's
  network lists the computer as offline, the computer missed a look or a tap in the last
  90 seconds, or its node has failed. It shows it after 5 seconds if its node is still
  connecting, after the first probe the computer misses, and once the load's tries run
  out if the computer answers but the app on it is down or its pages won't load. An open
  carrying a share doesn't take its copy early on a recent miss, a failed node or a first
  missed probe. It waits 5 seconds for its node and the load gate's 10 seconds for the
  computer, since the copy would drop the share. A page already open gives way to its
  copy when a tapped link or Reload can't reach the computer, and when it comes back on
  screen, from the launcher or another app, and the computer hasn't answered 5 seconds of
  probes (one probe when it missed in the last 90 seconds, and 10 seconds for a page
  carrying a share), or its node or the phone hasn't been online for 30 seconds. One the
  person has touched since it came back, or with text they typed still in it, stays. When
  the owner's own node then needs a sign-in or the phone's approval in Tailscale, that
  screen shows over the copy. The copy opens on the page the person was on, or was going
  to, when it holds that page, and otherwise on the start page. A copy without the app's
  start page isn't shown. The copy is served on the phone at the app's own address: on
  iPhone by a copy server, on Android by the app's own web view
  ([security.md](security.md#keep-warm)). Ovenlight's capsule at the top says "Saved copy
  from 2:14 PM". Its handle says the same for 4 seconds as the copy first shows, then
  "Saved 2:14 PM", and VoiceOver and TalkBack hear when a copy opens and when a live page
  has loaded again. In the launcher, an app whose computer doesn't answer keeps its icon,
  with a clock badge, when it has a copy, and dims, with no badge, when it doesn't.
- While the copy shows because the computer can't be reached, it looks for the computer
  every few seconds for as long as it stays on screen (on Android, also after Ovenlight
  leaves, while its node is still up). A copy shown because the app is down, or its pages
  won't load, looks only as the app opens, after Ovenlight's lock and at Try Again, and
  asks the app itself each time (a `HEAD` of its start page through the connector). The
  app goes live once the computer answers (for that copy, once the app does), back on the
  page the copy replaced, or the one it opened on for a tapped link, unless the person
  moved on to a page the copy held. It waits while the person has touched the page in the
  last 10 seconds. While text they typed into the copy is still in a field, it waits for
  them instead: the label says "Recipe Box can go live", and tapping it says what they
  typed won't come along and offers Go Live. Reload, or Try Again from the copy's label,
  looks for 15 seconds, saying so on the label, and restarts a node that failed. If the
  look gets no answer, the copy stays as it was. A change the copy turns down makes the
  label say "Not saved" for a moment, and VoiceOver and TalkBack say it too, when it
  comes within 10 seconds of the person's touch on the page or of their typing in it, or
  while text they typed is still in a field. Any other is turned down without a word. A
  form that sends one stays as it was, with what the person typed. Send Feedback waits
  for the computer. A copy whose page ends shows again at once, and one that can't load
  gives way to an error with Try Again. On Android the copy shows again on the page it
  replaced, or the one it opened on for a tapped link, when it holds that page. One shown
  because the app is down or its pages won't load then looks for 15 seconds as it comes
  on screen, back from another app too.
- The copy is part of the app's data on the phone: it goes when the app does, when its
  data is cleared, when sharing ends, and once it has gone its `maxAge` (30 days at most)
  without a new one, by the phone's own clock ([security.md](security.md#keep-warm)). One
  whose page is open as that time ends stays until that page closes or comes on screen
  again, or Ovenlight next comes to the front. Then it goes, once no fetch is writing a
  new one, and an app on screen shows what it shows with no copy. On Android, if the key
  that seals copies stops working, the next fetch deletes every copy and makes a new key.

## Pilot Light, on the phone

- **Asking:** at launch Ovenlight takes provisional authorization, which asks nothing, so
  the first notifications arrive quietly in Notification Center, with Keep and Turn Off.
  The owner is asked for full authorization once Pilot Light first covers the phone,
  whether from a purchase or restore on it or from a computer that holds one. A guest is
  asked once, the first time Ovenlight comes to the front while a quiet notification from
  a shared app waits in Notification Center, after a line that names the app and who
  shared it.
- **The keys:** one for each app, made on first use and kept in the Keychain in a group
  the notification extension shares, readable after the first unlock, on this device
  only. Each key's Keychain account is the SHA-256 of its app's host, in hex, so the keys
  left once Ovenlight is deleted name no app. Each app's connector gets only that app's
  public key, and removing the app deletes it, with the app's notifications in
  Notification Center. A claim of an app already on the phone, as after the owner removed
  the person and invited them back, replaces its key, so nothing sealed to the old one
  opens.
- **Opening:** the notification extension tries each app's key. It shows an app's
  message, under the app's name and grouped by its host, only when the key that opened it
  is that host's, and an offline alert or its all-clear only when that key is one of the
  owner's own apps'. So a connector can't make a tap open another owner's app, though the
  words are its own. A message it can't open keeps the relay's generic text and comes
  quietly, as do one it has shown already, an app's older than a day, an offline alert
  older than 53 minutes (worked out under the offline alert, below, and counted from
  `until` when that's later than `at`) or one that arrives more than 5 minutes before its
  `until`, and every all-clear: no sound or banner. An offline alert or all-clear takes
  the place of the last one shown for the same computer (`key`): APNs replaces it by the
  collapse ID, and the extension also removes any left with that key. One that arrives
  after a newer one for the same computer shows the newer one's words instead.
- **A tap** opens the app at the message's `path` once Ovenlight is unlocked, if that's
  within 60 seconds of the tap and the app stayed on the phone throughout. One removed in
  that time opens nothing, even if it's added back. A path that isn't on the app's own
  origin opens the app where it was. The load asks only the app node the push key that
  opened the message was made for, not whichever node holds the app's name now: it
  carries that node's stable ID in `Ovenlight-Node`, skips the web cache, and keeps the
  header through its retries and reloads until the page loads. A 409 `other_node` counts
  only for a load that named a node. On one, the phone does what it does for a new node
  ([An app's node](#an-apps-node-on-the-phone)) and opens the start page without the
  header. So a notification from a stolen computer can't open its path on the owner's new
  one. A tap on a computer's offline alert or its all-clear opens the Pilot Light screen
  instead, once Ovenlight is unlocked. Only the sealed `kind` decides that, once one of
  the owner's own apps' keys opens the message. A tap on the test notification, or on one
  the phone can't open, opens only Ovenlight.
- **The offline alert:** each check-in the connector sends Pilot Light's relay
  (`POST /v1/heartbeat`) carries a `down` message sealed for each of the owner's phones,
  `{"v": 1, "kind": "down", "computer", "apps", "more", "key", "id", "at", "until",
  "quietFrom"}`,
  which the relay sends if the check-ins stop, as they do while every app's node is
  signed out. It sends the alert at worst just over 50 minutes after the last check-in
  (or the end of the quiet hours it was held to): 11 for two missed five-minute check-ins
  and a minute, just over 1 for an alarm late enough to wait, 5 for that one wait, 1 for
  the next alarm's lateness as a deploy begins, 30 for the relay's deploy hold, 1 for the
  minute its held retries are spread over and 1 for the last alarm's lateness. Delivery
  takes 2 more, and the 53 minutes after which a phone shows an alert quietly round that
  up. An alarm that throws on a storage fault adds up to 6 more each time, since the
  relay tries it again 5 minutes on. `key` is the computer's own random ID, also sent in
  the clear as the message's `collapse`. When the alert would land in the owner's quiet
  hours, the check-in adds `quietUntil`, their end in Unix seconds, also sealed as
  `until`, and the relay waits two check-ins and a minute past it. When they begin later,
  but within 53 minutes of `at`, only `until` carries their end, so the phones show the
  alert quietly when it lands more than 5 minutes before that end, whether before them or
  late into them. `quietFrom` is when the quiet hours that `until` ends begin, in Unix
  seconds, so a phone can tell an alert that lands before them from one that lands in
  them. It's absent when `until` isn't a quiet hours' end, as for a restart's, and from
  connectors up to 1.2.0, and Ovenlight up to 1.1.1 doesn't read it. The last check-in as
  the connector stops, for a restart or an update, sends a `quietUntil` at least 15
  minutes on, so a restart that comes back brings no
  alert. An uninstall, a rolled-back update, or a stop with the alert no longer wanted
  ends the watch (`POST /v1/heartbeat/stop`), so none follows. Unless the connector is
  being uninstalled, an empty check-in or a stop the relay took that ends the watch is
  followed by one more empty check-in 15 minutes after its answer, or as soon after that
  as the connector is running and awake, so an alert the relay was still sending as the
  first landed is heard of too. A 402 to the stop or that check-in under an older
  purchase than the stored one ends it there, since the relay sends nothing for a lapsed
  purchase's watch. A refusal settles only what was sent under its own purchase: a watch
  that a lost check-in under the stored purchase may have armed is still stopped. For a
  Play purchase, every check-in the relay takes answers `pass`, which the connector keeps
  with the purchase (the newer proof's, when the answer carries one) and sends on each
  later check-in and stop under it, so the relay counts them in that purchase's own lane,
  apart from whatever else the computer's address sends. Once the relay has sent the
  alert, every check-in, empty or not, and every stop it takes answers `alertedAt`, when
  it sent it in Unix seconds, until one sends that `alertedAt` back as the last the
  connector heard, or for 30 days. On each new `alertedAt` the connector saves an
  all-clear for each phone the alert went to (the ones the relay took in the last
  answered check-in that carried an alert, plus each phone a later check-in with no
  answer carried, since the relay may have taken that one) before it sends `alertedAt`
  back, and sends each one all-clear,
  `{"v": 1, "kind": "up", "computer", "key", "id", "at"}`, with the same `collapse`, so
  APNs and the phone put it in the alert's place, whether the alert is still on or not. A
  phone the relay's answer didn't reach, or whose send failed in a way that may pass,
  gets the same all-clear again 5 minutes on and doubling, for a day. So
  does a phone whose grant the relay refused (`not_allowed`), through another of its
  registrations once it has one. The tries wait while the relay refuses the stored
  purchase, and go at once when a phone hands one on. `at`, `until`, `quietFrom` and
  `quietUntil` go by the relay's time, as its answers' `Date` header puts it, at most a
  day ahead of the
  computer's clock (the computer's own clock until the first answer with one since the
  connector started), and each `at` comes after the last one the connector kept, unless
  that one is more than 5 minutes ahead (a day, before the relay's first dated answer).
  So once the computer's clock is more than a day behind the relay's, an alert can arrive
  older than 53 minutes, and the phones show it quietly, which `doctor` warns of. Past a
  day and 53 minutes behind, every one does. The all-clear takes the `at` of the alert
  its check-in carried, or one of its own after an empty check-in or a stop, so it
  outranks every alert the relay sent before, and a tie goes to the alert.
- **The purchase:** Ovenlight sends a proof (`PUT /v1/pilot-light`) only to the owner's
  computers whose Pilot Light isn't active: the phone's own purchase or, with none, one
  an active computer holds, whatever store sold it. It checks after a purchase or a
  renewal, whenever the owner's computers answer, and each time it comes to the front,
  and tries a computer again until it answers 200.

On Android:

- **Asking:** Android 13 and later start with notifications off. Once a computer's reply
  first says an app can send this phone notifications, Ovenlight shows a line naming the
  app, then Android's own `POST_NOTIFICATIONS` question, once. If notifications are still
  off after a purchase, or after a restore the owner starts that finds one, the owner's
  phone asks Android's question again before Pilot Light's test notification, once for
  each purchase.
- **The keys:** one for each app, made on first use, kept in Ovenlight's own storage
  sealed with an Android Keystore key, and left out of backups. Each app's connector gets
  only that app's public key.
- **Opening:** a message arrives as a Firebase data message, so Google draws nothing from
  it. Ovenlight tries each app's key, and shows an app's message only when the key that
  opened it is that host's, in that app's channel, with the same quiet cases as above. A
  computer's offline alert and its all-clear go up under one tag, the computer's `key`,
  so the all-clear takes the alert's place. One that arrives after a newer one for the
  same computer is dropped. A message it can't open is dropped.
- **Channels:** one for each app with a connector, named after the app, and on the
  owner's phone one for the offline alert and one for Pilot Light. A channel turned off
  in Android's settings, or all of Ovenlight's notifications turned off, sends `alerts`
  (or `sleep`) as false at the next registration.
- **A tap** opens the app at the message's `path`, under the same rules as on iPhone, the
  60 seconds included, and loads it from the node its push key was made for. An offline
  alert or its all-clear opens Settings, Pilot Light.

### Push grants

On both phones, the relay sends to an address only for an app the phone there allows. An
app's grant `g` is HKDF-SHA256 of the phone's push private key for the app as raw bytes,
with an empty salt and the info `ovenlight push grant v1`: 16 bytes, in base64url without
padding. Pilot Light's test notification uses the grant of the phone's own key for it.
The connector sends `g` with each push. The phone tells the relay only `gh`, the SHA-256
of the 64 raw bytes SHA-256(`g`) followed by SHA-256(`S`), in base64url without padding,
where `S` is the 32-byte secret the phone made for that address. A new `S` comes with
each claim, so no two of the relay's rows hold the same hash, even one phone's before and
after its address changes. For the key of bytes 0x01 to 0x20, `g` is
`EuthPyuOWDx37c7miVWazQ` and SHA-256(`g`) is
`ppvViaEq3gAX69a0dnhvq2snmSIRgJ_23hKYdtCQnN0`. With `S` of bytes 0x21 to 0x40,
SHA-256(`S`) is `fu5YAN3NOzzJ_QR4Mc2FNuPD9X9E10b1FdqT8EjunpE` and `gh` is
`yFER6D2F8h37TRCO9VCZV46XfixsGqwnzoA2Ev2CdNI`.

- **Claiming:** `POST /v1/phone/claim` with `{"to": <address>}`, `to` as in
  [`POST /__ovenlight/push`](#post-__ovenlightpush), answers 202 `{}` whether or not
  anything was pushed. The relay pushes the address a challenge `c` at most once in each
  10-minute window and 6 times a day, whoever claims it: to APNs a background push,
  `{"aps": {"content-available": 1}, "ovenlight-claim": "<c>"}`, and to FCM the data
  `{"ovenlight-claim": "<c>"}` at normal priority, each kept 10 minutes. `c` holds in its
  window and the next. The relay may also claim an address itself, under the same caps and
  in none of the claim route's other limits, when a computer's send, wake or check-in, or
  a phone's test, names one no phone has bound or whose phone allows nothing. Each such
  claim then counts as one of its purchase's 2,000 wakes a day before it's made: past
  them, nothing is claimed or pushed and the address answers `not_allowed` (a check-in's
  `notAllowed`), and when the purchase can't be checked it answers `{"status": "failed",
  "reason": "Unchecked", "passing": true}`. While a challenge holds, a send, wake or test
  answers `{"status": "failed", "reason": "Rebinding", "passing": true}`, and a check-in
  keeps watching the address. The window after, it's `not_allowed` (`notAllowed`), so
  the computer forgets it. A challenge the push service finds gone answers `gone`
  (`notAllowed`). A claim whose push fails as may pass, but not as `Unreachable` (which
  may have reached the phone) or as what may be a throttle on that address, may be given
  back, whoever made it, though one the relay made keeps its wake spent.
- **Binding:** the phone answers with `PUT /v1/phone`, `{"to", "c", "newSecret", "seq",
  "grants"}`, where `newSecret` is its new `S` in base64url without padding. That
  replaces any binding before. Later PUTs carry `"secret"`, the same value, in place of
  `c` and `newSecret`, each with a `seq` above the last. `grants` is the whole set, at
  most 64 `gh`. Any other shape, or more grants, is 400 `bad_request`. A PUT answers 200
  `{"seq"}`, and may also carry `ticket`: 22 base64url characters the relay derives from
  the address and the secret it now holds, under a key of its own. The phone keeps a ticket of that shape only, with its binding, and drops it
  with the binding. It sends it as `"ticket"` beside `"secret"` on later PUTs, never beside
  `c` or on a `DELETE`. A relay that gives tickets counts a PUT with the right one on limits
  kept for bound phones, so a flood of made-up requests can't hold back its grant changes,
  though other phones bound on its network can, past that network's share. The relay never refuses
  a PUT because of its ticket: one with none, an old or wrong one, or one past the ticket's
  own limits (one a minute for its address, then its network's and its shard's) counts with every other PUT, as before the
  ticket, and gets the answer it would have got then. When `c` or the secret doesn't match, it answers 401 `unauthorized`, and the
  phone answers a challenge it holds, or else claims again. When `seq` isn't above the relay's, it answers 409 `stale` with the
  relay's `seq`, and the phone sends again above that. A `seq` is a whole number from 0
  through 2^53 - 1 both ways: the relay answers 400 to any other, and a phone takes one
  outside that range in an answer as none. `DELETE /v1/phone` with `{"to", "secret"}`
  forgets the address, answering 204 either way.
- **When:** a phone claims only once it has an app whose computer says it has Pilot
  Light, or its own purchase makes the test notification's key, so a phone with no Pilot
  Light computer never sends the relay its address. Its set holds a grant for each such
  app, and the test notification's. It PUTs the set whenever that changes: an app added
  or removed (by the person, or by the owner removing them), Sign Out, and the test key
  made, before the test notification. A bound phone also PUTs at a return to the front
  once its last confirmed PUT is over 300 days old, since the relay deletes an address's
  row 400 days after its last use. A bound phone whose set isn't empty PUTs it once when a
  challenge reaches it. When its token or FID changes, it deletes the old
  address's row, keeping that address and its secret until the relay answers 204 (it
  tries at each return to the front), and claims the new one.

## An app's node, on the phone

From version 1.1.0, Ovenlight remembers the Tailscale stable node ID listed at each app's
host, for an app whose host is a name under the MagicDNS name of the tailnet the phone
reaches it through. It reads them while it's open and connected, once its node's network
map has loaded. An app at any other address isn't pinned, so none of this applies to it.

- **A node gone.** When an app with a push key is missing from the list, the phone acts
  at the first read an hour or more after the first one that missed it. It deletes the
  app's push key and takes its push grant back from the relay, and it closes the app's
  pages and deletes what it would for a new node (below), the Keep Warm copy included.
  The app stays listed. Listed again, it gets a new key at its next registration.
- **A new node.** When the app's host is listed under another stable ID, as after the app
  is set up again on another computer, the phone closes the app's pages and, before the
  next load, deletes its Keep Warm copy (the new node's comes the next time the phone
  asks for one) and what could replay without a page asking. On iPhone that is every kind
  of website data but cookies, session storage, local storage, IndexedDB, WebSQL and the
  file system, so the HTTP and memory caches, Cache Storage and service worker
  registrations go. On Android it is the app's HTTP cache, and a service worker its pages
  registered under Ovenlight 1.0.x stays until the app's data is cleared or the app is
  removed. What the page's own code reads (its cookies, local storage and IndexedDB)
  stays on both phones for the new node's pages to read as before. The phone also
  replaces the app's push key, if it has one, with a new one, which goes to whichever
  node holds the app's name at the next registration. This applies to every pinned app,
  with a push key or without.

## When sharing ends, on the phone

Ovenlight takes a shared app away when:

- the guest node loses its login (the owner deleted the device);
- `whoami` answers 403 `not_invited` (checked when the app opens, each time Ovenlight
  comes to the front, when the owner's app nodes come or go, a minute after a check an
  app didn't answer, and on a 403 page). Any other answer from `whoami`, even an error
  page that says "not invited" without the code, counts as reaching the app;
- the app's node has been missing from the guest node's peers for about 3 minutes while
  others are listed. When the owner stops sharing one app with a guest who keeps
  another, the device loses that app's tag and can no longer reach the node to hear
  `not_invited`.

Taking an app away closes it without loading it again, wipes its data store, logs the
node out and deletes its state once no app of that owner is left, and tells the guest
"No Longer Shared with You" once.
