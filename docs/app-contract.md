# The app contract

What a web app behind Ovenlight must do, and what it may rely on. The connector sits in
front of the app as an HTTPS reverse proxy on the app's own tailnet node.

This page describes connector 1.2.1 and Ovenlight 1.1.0 (`ovenlight version` and
Ovenlight's Settings show yours). Earlier versions lack some of it, such as Keep Warm
copies and notifications.

## Must

### Serve plain HTTP on 127.0.0.1 only

The connector proxies to `http://127.0.0.1:<port>` and nowhere else, so the app speaks
plain HTTP (the connector does TLS) and binds to `127.0.0.1` itself. `localhost` can
resolve to `::1`, which the connector doesn't reach. Never bind to `0.0.0.0` or a LAN
address: anyone who can reach the port directly can send any identity headers they like.
That includes the computer's other accounts even on `127.0.0.1`
([security.md](security.md#threat-model)). `check` fails when the app listens on anything
other than loopback, and when another program listens on its port on an address the
network reaches, as a copy started with `--host 0.0.0.0` can on a Mac beside the app on
`127.0.0.1`. On a Mac it sees only your own programs, so one another account or root runs
(a copy started with `sudo`) goes unnoticed. On Linux it names another user's as
`another user's process`.

### Guard requests that come straight to the port

Loopback still lets in what runs on the computer, a web page in its browser included,
and those requests don't pass the connector. Trust identity headers only when `Host` is
the app's `ts.net` name with no port, as the connector always sends it, or
`127.0.0.1`/`localhost`, since a website that points its own name at `127.0.0.1` sends
its own `Host`. Send no CORS headers: they would let another website attach identity
headers of its own. Treat a request without identity headers as the owner, if at all,
only with a `127.0.0.1` or `localhost` `Host` and from the app's own pages or from no
page at all (`Sec-Fetch-Site` of `same-origin` or `none`, or, without it, no `Origin` or
the app's own). [building-apps.md](building-apps.md#who-is-calling) has the code, in Node
and Python.

### Read each request body

Read each request's body in full before answering. The connector forwards a body as the
caller sent it, and sends `Connection: close` with it so the app closes that connection
once it answers. Closing with the body unread can reset the connection and lose the
answer, so the caller gets the connector's 502 for a change the app made. A server that
ignores that header and leaves a body unread can still take it for a request of its own,
with any identity headers the caller wrote into it.

### Answer GET / with a page or a redirect

Ovenlight opens the app at `/`. `doctor` fails the app unless a plain `GET /` answers
with a 2xx or 3xx status, and `status` then shows it as not answering. Once the app's
node has a name, both send it as `Host`, as the phone's requests do, so a dev server
that refuses unknown hosts fails here too: allow `.ts.net` (in Vite,
`server.allowedHosts`). The connector also reads `/` and the web manifest without any
identity headers (see [Discovery](#discovery-name-icon-and-color)), so they must not
require a signed-in user. `ovenlight check <slug>` goes further: redirects, the
viewport, the icon and the color.

### Make GET change nothing

A GET or HEAD must never change state: no "delete on GET", no one-click actions behind a
link. The connector refuses most requests other websites make
([Cross-site requests](#cross-site-requests)), but a plain link from another site still
reaches the app as a top-level navigation. Keep Warm also repeats a person's GET
requests, as that person, each time it makes their copy
([Keep Warm copies](#keep-warm-copies)). With Pilot Light it also makes copies on the
mailbox's own schedule, and asks for a person invited, as that person, before they join,
so an app that records a visit on a GET checks for `Ovenlight-Copy: 1` first.

### Key user data by Ovenlight-User-Id

Use `Ovenlight-User-Id` as the key for anything that belongs to a person. It is stable
for the owner and for every device of one guest. The other headers are labels.

### Keep what people add in the data folder

Keep everything people add, the database and uploads included, in a `data` folder at the
top of the app's folder, as the starter does. Sending a new version to an always-on
computer copies everything else over the server's copy
([always-on.md](always-on.md#send-an-app)), so a database kept beside the code is
replaced by the laptop's.

## May rely on

### Identity headers

Every incoming `Tailscale-*`, `Ovenlight-*` and `X-Ovenlight-*` header is dropped,
spelled with any punctuation for a hyphen too, and then set by the connector from
Tailscale's WhoIs for the calling device. Only the owner and invited guests reach the
app. Everyone else gets 403 from the connector. The connector also removes every
`Ovenlight-*` and `X-Ovenlight-*` header, in the same spellings, from the app's answers
(WebSocket upgrades, informational answers and trailers included), since a phone reads
them as the connector's own. No app may send one.

| Header | Owner | Guest |
| --- | --- | --- |
| `Ovenlight-Role` | `owner` | `guest` |
| `Ovenlight-User-Id` | the owner's Tailscale login | `guest:<person ID>`, the same on every device of theirs |
| `Ovenlight-User` | the owner's display name, or login | the name the owner gave them when inviting, or the name they typed joining with a group link (a label) |
| `Tailscale-User-Login` | the owner's login | not sent |
| `Tailscale-User-Name` | the owner's display name | not sent |

The owner's headers mean the request came from a device signed in to Tailscale as the
owner, not that the owner is the one at its keyboard. Anything running on that device,
its containers included, gets them too.

Values that aren't plain ASCII are RFC 2047 encoded, as `tailscale serve` does, and so is
any value with `=?` in it, so decoding a value always gives back the name as it is.

Someone joining with a group link chooses their own `Ovenlight-User`. The connector
refuses a name that reads the same as another current guest's, one an open invite was
made out to, the owner's `Ovenlight-User` or the name invites show for the owner, or a
device, invite or person ID: it compares them composed (Unicode NFC), without case,
without invisible characters (format characters, variation selectors and the other
default-ignorable ones), with every run of spaces as one and trimmed. A name that merely
looks like another isn't refused, so tell the owner by `Ovenlight-Role`, never by name.
When the owner moves a phone that joined with someone else's invite to the right person,
its `Ovenlight-User` changes. Its `Ovenlight-User-Id` stays only when it was its person's
only device and moves to someone new, which renames that person; otherwise it changes
too.

### Forwarding headers

Incoming `X-Forwarded-*`, `Forwarded`, `X-Real-IP`, `True-Client-IP`, `Client-IP`,
`CF-Connecting-IP`, `X-Client-IP`, `X-Cluster-Client-IP` and `Fastly-Client-IP` are
dropped (spelled with any punctuation for a hyphen too), and the connector sets
`X-Forwarded-For`, `X-Forwarded-Host` and `X-Forwarded-Proto`. The request carries the
app's tailnet name as `Host` (`<slug>.<tailnet>.ts.net`), however the caller spelled it.
Its target always reaches the app as a path starting with exactly one `/`. A request for
a path starting with `//` gets 400 before it reaches the app, where connectors before
1.2.0 pass it on. A page that builds a URL as its origin plus a path already starting
with `/`, such as `${location.origin}/${path}` with a path of `/api`, asks for `//api`,
so build each URL with a single leading slash.

### HTTPS, streaming and WebSockets

The node serves HTTPS on port 443 with its real `ts.net` certificate. Responses stream,
and WebSocket upgrades are proxied. Any other protocol upgrade gets 400.

### Cross-site requests

From a browser, only these reach the app: requests from the app's own pages, URLs typed
into the address bar, and top-level navigations from another site (a link, GET or HEAD).
Anything else another site sends, reads, frames, WebSocket upgrades and preflights
included, gets 403. The connector decides by `Sec-Fetch-Site`, or by `Origin` when a
browser sends no fetch metadata.

### Paths the app never sees

The connector answers these itself:

- anything under `/__ovenlight/` (claims, feedback, whoami; see
  [protocol.md](protocol.md));
- `/.well-known/ovenlight.json`.

## Discovery: name, icon and color

Ovenlight finds the owner's published apps by fetching `/.well-known/ovenlight.json`
from each of the owner's online devices. The connector builds that answer from the
app's home page (`/`) and its web manifest:

- **Name and slug** come from `ovenlight publish`.
- **Icon**: the raster icon in the manifest's `icons` closest to 512 px (of two equally
  close, the larger), skipping SVG, which Ovenlight can't use. Without one, the page's
  `<link rel="apple-touch-icon">`.
- **Theme color**: the manifest's `theme_color` when it's a hex color (`#rgb` or
  `#rrggbb` in upper or lower case, with or without the `#`), else the page's first
  `<meta name="theme-color">`, else the manifest's value in any other form. The phones
  use only a hex color, and their own color otherwise.
- **Share target**: the manifest's `share_target`, when a phone can use it, so people can
  share links and text into the app
  ([building-apps.md](building-apps.md#receive-a-share)).

The manifest is found through `<link rel="manifest">` on the home page. The connector
fetches from `http://127.0.0.1:<port>` with `X-Forwarded-Proto: https`, as its proxy does
on every request, so the manifest and icon URLs must be relative (`/icon-512.png`,
`icons/app.png`) or name `127.0.0.1:<port>`, as a URL built from that request does. Any
other absolute URL, even one naming the app's `ts.net` host, is ignored.

The connector reads all this when the app's node starts and when its config reloads,
and again only after a failed read. After changing the icon or color, run
`ovenlight publish` again (on macOS and Linux, `kill -HUP` on the connector works too).

None of this is required: an app without it is still listed, by name.

## In the iPhone app

- Each app runs full screen in its own WKWebView with its own website data store.
- **User agent**: WebKit's own, ending in `OvenlightClaude/1 Ovenlight/<version>` (for
  example `... Mobile/15E148 OvenlightClaude/1 Ovenlight/1.1.0`), so a page can tell it
  runs in Ovenlight and still looks like mobile Safari. `OvenlightClaude/1` says Claude's
  links open the Claude app (Claude's links, below). Only the page's own requests carry
  it, not Ovenlight's reachability checks and icon fetches.
- **Downloads**: an `<a download>` link, a blob or data URL download, and a page load
  answered with `Content-Disposition: attachment` or a type WebKit can't show all open
  the share sheet, where the person can save the file to Files or send it on. An
  `<a download>` link works in the app's own frames too, but not in a frame from another
  origin. In a frame, an attachment or a type WebKit can't show loads as WebKit would,
  never raising the share sheet. Downloads come only from the app's own origin (scheme,
  host and port), and none starts while Ovenlight is locked or the app is off screen. A
  page needs no tap to start one. Up to three run at once, and ten in all counting the
  finished files waiting for their sheet: past that, a new one is refused. A download
  whose stated size would leave the phone less than 256 MB free doesn't start, and one
  that gets there anyway stops, deleting what it wrote. A copy doesn't keep an answer
  served as an attachment (`Content-Disposition` other than `inline`), so while the
  computer can't be reached, a link to one opens the copy's Not in the Copy page until
  the app is live again.
- **No service workers.** WebKit runs service workers in an app like Ovenlight only on
  domains it lists when it's built, and an owner's tailnet can't be known in advance.
  While the app's computer can't be reached, Ovenlight shows its Keep Warm copy instead,
  if it has one ([Keep Warm copies](#keep-warm-copies)).
- **Microphone**: the owner's own apps (discovered, or on one of the owner's devices), on
  their own origin, get it without a second prompt (iOS still asks once). The camera,
  shared apps and any other app get Ovenlight's own question. While Ovenlight is locked,
  no page gets either, and locking stops any stream already running.
- **Other websites**: a main-frame navigation to any other origin opens in a Safari
  sheet, not in the app's view. When it would be the fourth sheet or dialog in a row
  (Dialogs in a row, below), Ovenlight asks before opening it. `window.open` and
  `target=_blank` from the app's own pages to the app's own origin (scheme, host and
  port) load in the same view; no second window opens. So sign-in flows that redirect
  through another site, or rely on a popup and `window.opener`, don't return to the app.
  Tailscale's sign-in and admin hosts, a custom control host, loopback, private,
  link-local and tailnet IP addresses, `localhost` names, local network names (under
  `local` or `home.arpa`), and names under `ts.net` other than the app's own origin
  (another port of its host included) are refused
  ([What doesn't work](building-apps.md#what-doesnt-work)).
- **Claude's links**: two open the Claude app instead of a Safari sheet: a new chat
  (`https://claude.ai/new`, with any query and fragment the page writes) and Claude's Add
  custom connector screen for a connector named Ovenlight at an address on the app's
  tailnet (a host under the same `<tailnet>.ts.net` as the app's, so an app outside
  `ts.net` never hands it on). They do when the page's main frame activates the link or
  submits a form to it (a script's click counts), within 10 seconds of a touch on the
  page and with the page on top. Otherwise, or without the Claude app, they open in a
  Safari sheet like any other site. The person still sends the chat or taps Add.
- **Dialogs in a row**: the page's alerts, confirms and prompts count together with what
  it raises of Ovenlight's own (a camera or microphone question, a share sheet, a Safari
  sheet, another app a link opens), each within a second of the last one closing. Past
  three in a row, Ovenlight offers to stop the page's dialogs. Once stopped, the page
  gets no more dialogs, downloads, camera, microphone, Safari sheets or other apps until
  the app is reloaded or opened again.
- **Navigations**: a page's own (reloads, redirects, links it clicks itself) are capped
  at 200 in 10 seconds, and refused past that until the 10 seconds are up, so a redirect
  loop stops instead of freezing the app. Back and the app menu's Reload always go.
- **Other apps**: a page can't open `ovenlight://` links directly, nor another browser's
  own links, such as `x-safari-https:` or `googlechrome:`. Other apps open only from a
  link activated in the page's main frame (a script's click counts), and Ovenlight first
  asks "Open in Another App?" naming the link. A `tel:` link is the exception: iOS asks
  about it, and Ovenlight asks first only when it would be the fourth in a row. The
  question shows up to 80 characters of the link. A longer address keeps its site whole
  and cuts what follows it, and a site too long for that shows its right-hand end after
  "…", starting at a whole label unless only one would be left. A link with no site, such
  as `sms:` or `mailto:`, is cut at its end, and a `user@` before a site counts as part
  of the site.

## In the Android app

- Each app runs full screen in its own WebView with its own profile: cookies, storage and
  cache apart from every other app's.
- **User agent**: WebView's own in Chrome's reduced form (`Linux; Android 10; K; wv`, so
  no phone model or real Android version, and Chrome's major version only), ending in
  `OvenlightClaude/1 Ovenlight/<version>` (for example
  `... Chrome/145.0.0.0 Mobile Safari/537.36 OvenlightClaude/1 Ovenlight/1.1.0`), as on
  iPhone. Downloads, which Ovenlight fetches itself, carry it too, but its reachability
  checks and icon fetches don't. WebView also sends
  `X-Requested-With: com.snowyghost.ovenlight` with the page's requests.
- **Downloads**: the same links and answers as on iPhone open Ovenlight's Save, Share and
  Open sheet, and so does a PDF, which WebView can't show. Ovenlight fetches a file from
  the app's address again, through its own connection, as a GET with the page's cookies,
  and follows no redirect, so a file that a form's POST answers doesn't arrive. A `blob:`
  or `data:` download needs an `<a download>` click in a frame of the app's own origin,
  up to 32 MB for a blob and 2 MB for a data URL. Downloads come only from the app's own
  origin, and none starts while Ovenlight is locked or the app is off screen, though one
  already running goes on under the lock. As on iPhone, a page needs no tap, up to three
  run at once, and the phone keeps 256 MB free. Up to ten finished files wait for their
  sheet, which shows while the app is on screen, and one more fails. A download also
  fails when the app's server takes more than 10 minutes to start answering, or then goes
  30 seconds without sending anything, and a failed one deletes what it wrote. Leaving
  Ovenlight ends every download, and so does stopping the page's dialogs, which also
  drops the files waiting for their sheet.
- **No service workers.** WebView would run them, so Ovenlight's page script hides
  `navigator.serviceWorker`, as on iPhone, though a frame's first, empty document has
  them until its own page loads. A page that reaches them there registers none, since
  Ovenlight refuses every request a service worker makes, its script included. While the
  app's computer can't be reached, Ovenlight shows its Keep Warm copy instead
  ([Keep Warm copies](#keep-warm-copies)).
- **Microphone and camera**: the same rules as on iPhone, with Android's permission asked
  once. An Allow lasts for the page it was given to.
- **Other websites**: as on iPhone, except they open in a Custom Tab of the phone's
  browser, an ephemeral one where the browser offers it, and one that shares the
  browser's session where it doesn't. A form's POST to another site is already sent by
  the time Ovenlight sees it: the view goes back, and the address opens in the browser.
  The tab opens at once only when the person tapped or keyed the page in the last 10
  seconds (a finger lifted where it went down, or Enter, Space or the D-pad's center,
  never a scroll or a fling) and WebView counts the move as theirs. A redirect counts
  only in a chain the person started, and a form's answer only when WebView counts its
  submit as theirs after such a tap or key, so a sign-in through another site still
  opens. With an accessibility service on, the page's own link opens on WebView's count
  alone. Otherwise Ovenlight asks "Open in another app?" naming the address, cut as on
  iPhone (Other apps), and offers "Don't let this app show more dialogs" from the first
  one. Every trip counts in the run, as dialogs do, so even a tapped fourth asks. The tab
  opens in a task of its own, outside Ovenlight's. Once it's open, the site goes by the
  browser's rules: it can send the person on to another app, such as the dialer or
  Messages, or an `intent:` target. Ovenlight doesn't ask, and the browser may not.
- **Claude's links**: as on iPhone, except that Claude's app opens only when the move
  meets the rule for other websites above by a tap or a key (iPhone counts any touch, a
  scroll included), which an accessibility service never stands in for. Otherwise, or
  without the Claude app, the link opens in a Custom Tab, asked about first whenever a
  link to another site would be. When it asks only as the fourth in a row, Open goes to
  Claude's app while the tap is under 10 seconds old.
- **Navigations**: capped as on iPhone.
- **Dialogs in a row**: as on iPhone.
- **Other apps**: as on iPhone, with `tel:` the only scheme that opens without the
  question (until a fourth in a row), since the dialer waits for the person to call. An
  `intent:` link to a web page opens as a plain link to it would, with the same refusals
  and tab. Any other is stripped of its component, selector, the page's flags and any
  extra that names an address, then opened in a task of its own with Ovenlight's new-task
  flag, and never reaches Ovenlight itself. `android-app:`, `file:` and `content:` links
  are refused, and so are a browser's own (`googlechrome:`, `firefox:`, `microsoft-edge:`
  and `samsunginternet:`). Tailscale's console and every network's control server are
  refused as web addresses, as on iPhone. These rules cover the page's own links, never a
  site in the Custom Tab (Other websites, above).

## Keep Warm copies

While an app's computer can't be reached, Ovenlight opens a read-only copy of the app at
its own address, so the page finds the storage it left on the phone. The connector makes
each person's copy by sending the GET requests their devices made through it again, as
that person, so each copy is that person's own view. The owner gets one, and guests get
theirs once the owner allows it ([connector.md](connector.md#keep-warm)). With Pilot
Light, the connector also makes copies on the mailbox's own schedule, and a starter copy
for each open invite by name sent while Pilot Light is on, unless Keep Warm is off,
asked for as the person invited before they join, even when the app's copies are the
owner's alone: the start page, and the owner's paths without a query that its answers
name, such as its scripts and the data they load
([security.md](security.md#in-the-mailbox)). It asks the app for a person's pages again
when anyone writes to the app, when one of the person's phones asks this computer for
their copy, and otherwise within a day of the copy last going out, while the computer is
awake, its clock isn't set back and the relay takes its writes. A phone away from the
computer takes each change to its copy when it next hears from the relay.

What a copy keeps:

- **Answers to GET requests:** any 2xx but 206, and redirects that stay on the app's own
  address. A path the app fails to answer (a server error, 408, 429 or no answer) keeps
  its last answer, for 30 days at most. A path it now refuses with any other 4xx drops
  out. With Pilot Light, the copy the relay holds for the person loses a path that drops
  out usually within the mailbox's pace (about 15 minutes) of the connector asking the
  app for it. When a phone's fetch was what asked, the app failing its builds can stretch
  that, and a large upload already under way over a slow connection can take it to about
  40 minutes. Over a connection too slow to send what's waiting within a pace, the copy
  can take as many paces as the sending needs, and the owner's phones' copies go first.
  When the day's writes run low, each pace still sends a copy to one of the owner's
  phones and to one guest's phone, so a phone can wait as many paces as there are phones
  of its kind waiting, and two more. Once the writes are spent, that wait starts at the
  relay's next 00:00 UTC.
- **The start page (`/`):** once the person has opened it, it doesn't drop out when the
  app refuses it, as other paths do. Opened means the app answered it with a 2xx (but
  206), a redirect or a 304, even one marked `no-store`, served as a download or too
  large for any copy, so opening a start page the app refuses doesn't count. When the app
  refuses it, or answers it with something a copy can't keep or too large for any copy,
  and still does 10 minutes later, the person has no copy, and their phone deletes the
  one it has. Until then it keeps its last answer, and so does every path the app refuses
  meanwhile. With no last answer to keep, there's no new copy, and the last one stands.
  With Pilot Light, the relay's copy for the person usually ends within half an hour of
  the connector first finding the start page refused, while the computer is awake, its
  clock isn't set back and the relay takes its writes. The app failing its builds
  meanwhile, a large upload already under way over a slow connection, and other removals
  queued ahead each stretch that, past an hour at the worst.
- **An app that asks the person to sign in:** only the start page decides. A 401 there,
  or a redirect from it to a page with a password field, counts as a refused start page:
  once it's been so for 10 minutes the person has no copy, and a new one comes once the
  app shows them its page again. A field whose name, `id`, `placeholder`, `aria-label`
  or label says it's for a key or token doesn't count, unless the page's address holds
  `login`, `signin`, `sign-in` or `sign_in`. A 401 on any other path, such as a page
  behind a PIN, drops that path alone, as a 403 does. So an app that shows its page to
  everyone, and only its data after a sign-in, can leave a copy with no data in it:
  publish it with `--keep-warm off`.
- **After a new build of the app:** when the page a copy opens on names scripts, style
  sheets or `modulepreload` links it didn't name in the last copy, the new copy holds
  those too, even ones the person's devices haven't asked for yet. When a script or
  style sheet the last copy holds is missing, or its replacement is, the person keeps
  their last whole copy, for a day at most (less if phones keep the app's copies for
  less). A page that comes in place of such a file counts as missing. They don't keep it
  when the app answers any path with a 403, or refuses or redirects anything else that
  copy holds but a font. Files that a script loads aren't found this way, so a copy holds
  those once the person has opened the new build.
- **Never:** answers marked `Cache-Control: no-store`, streams (`text/event-stream`),
  range requests, WebSocket upgrades, paths over 2,048 bytes with their query, and paths
  whose query has a parameter that may hold a secret (any whose name holds `key`, `code`,
  `auth`, `sess`, `pass`, `signature`, `cred`, `token` or `secret`, so `invite_code` and
  `author` alike, and `state`, `sig`, `pin` and the like), or that redirect to one, or to
  a URL with a `#` fragment, which can carry a token too. Nor are answers served as a
  download (a `Content-Disposition` other than `inline`), answers carrying
  `Clear-Site-Data`, or answers left in an encoding the connector didn't ask for.
- **Headers:** only `Content-Type`, `Content-Language`, `Location` and the security
  headers (`Content-Security-Policy`, `X-Content-Type-Options`, `X-Frame-Options`,
  `Referrer-Policy`, `Permissions-Policy` and the `Cross-Origin-*` three). No cookie is
  sent or kept.
- **Limits:** each person's start page (`/`) and their 256 most recently used other
  paths, at most 8 queries of one path, or 64 for pictures, up to 8 MB an answer and 32
  MB a copy, its kept headers included, and about 1 MiB of paths and kept headers, the
  least recently used dropped first, pictures before anything else, with the start page
  kept first. An answer that takes longer than 10 seconds isn't kept. A path counts as
  used each time the person's devices ask for it. Since a browser takes cached answers
  without asking, a path the app answers for a new copy also counts as used when the
  person last opened the app. So a path stays while the person keeps opening the app and
  the app keeps answering it, and drops out 30 days after either stops. Once the person
  hasn't opened the app for 30 days, they have no copy at all, and their phone deletes
  the one it has. The computer saves an opening up to 30 seconds after it happens, or
  when the connector stops cleanly, so a crash or power loss in between forgets it. If
  that was the person's only opening in 30 days, such as a new guest's first, their
  phones get no copy until they next open the app with the computer reachable. The copy
  then comes as after any first opening, usually within a minute. A copy holds one
  answer for each path and query, asked with the `Accept` the person sent last, and
  answers only those. With Pilot Light, the mailbox also holds at most 64 MiB of one
  app's copies, and a computer's is full at 1 GiB or 155,000 files. The mailbox leaves
  out an app whose copies pass 64 MiB or would fill the 155,000 files, and
  `ovenlight status` says so.

The connector's requests for a copy carry the usual identity headers, the `Accept` the
person sent and `Ovenlight-Copy: 1`, so the app can leave them out of anything that
counts visits. They carry `User-Agent: Ovenlight` in place of the person's, none of the
person's cookies or `Accept-Language`, and `192.0.2.1`, an address that belongs to nobody,
in `X-Forwarded-For`. An app that lets in only the addresses on its list needs that one
there too, or it gets no copies.

In a copy, every answer carries `Ovenlight-Copy` with when the copy was made and
`Cache-Control: no-store`. A write (POST, PUT, PATCH, DELETE) gets 503 with the code
`read_only` in `Ovenlight-Error` and the JSON body, or, sent by a form, 204 with that
header, which leaves the page as it was. By default, a write made in a page loaded from
a copy is final: the app shows it as failed and doesn't queue it to send once live,
where it would land long after the person stopped expecting it. An app may queue one
when sending it late is still what the person wants, such as a note or a checklist item,
as long as it shows the write as waiting until it's sent. Never queue anything that only
makes sense now, such as an order, a message or a command to a device. A page knows it's
a copy from whoami's `copy` field as it starts, or from `Ovenlight-Copy` on its answers.
The app keeps writes queued while live in the page's storage rather than in memory,
since the copy can take a live page's place. A page loaded from a copy leaves them there
unsent, for the live page to send. Give each write its own ID, which the server saves
only once, since an answer can be lost after the change was saved. Take it off the queue
after a 2xx, or when the app itself refuses it for good, and then show the person it
wasn't saved: a 4xx other than 401, 408 and 429, with no `Ovenlight-Error` header, which
every error of the connector's own carries. After anything else, a 502 or 503 included,
the write stays in the queue. A WebSocket gets 503 `unavailable`, and a path the copy
doesn't hold gets 404 `not_in_copy`, as a short page for a navigation.
`GET /__ovenlight/whoami` answers as the connector did, with
`"copy": {"at": "<when it was made>"}` added.

On Android, WebView takes no redirect from Ovenlight's answers, doesn't say which of a
frame's requests are navigations and hands it no WebSocket, so three things differ. A
redirect the copy holds arrives, for a navigation, as a short page that goes on with
`location.replace`, and for a script's request as the answer it leads to, at the address
the script asked for. Inside a frame, a navigation is answered as a script's request: a
form's write gets the 503, and a path the copy doesn't hold the JSON 404. A WebSocket
fails to connect, as it does while the computer is away.

## Notifications

An app can notify the people who use it, and Pilot Light's servers deliver each
notification once the owner subscribes. The connector seals each message for each of
their phones, so the relay that carries it to Apple's or Google's push service reads none
of it ([security.md](security.md#pilot-light)).

- **From an app the connector runs** (`--run`): `POST $OVENLIGHT_NOTIFY_URL` with
  `Authorization: Bearer $OVENLIGHT_NOTIFY_TOKEN` and

  ```json
  {"to": ["guest:7c2e91a4d0"], "title": "Bins tonight", "body": "Green bin out by 8", "path": "/today"}
  ```

  `to` is a list of user IDs as `Ovenlight-User-Id` gives them, or `"everyone"`: the
  owner and every guest. The URL is on `127.0.0.1`, and the token is the app's own: it
  stays the same while the connector runs, the app's restarts included, and is new each
  time the connector itself starts.
- **From anything else:** `ovenlight notify <slug> --to <person> --title <text>`
  ([connector.md](connector.md#notifications)).
- **Answers:** 200 `{"devices": n}`, the phones it went to, which is 0 while nobody it's
  for has a phone that takes the app's notifications. Each time the connector starts, a
  guest's phone counts only once the tailnet shows it's still that app's guest, usually
  about 15 seconds after the start, or sooner if the guest uses the app. A message for a
  guest before then, in the first 30 seconds after a start, waits for that and then goes
  to every phone it can, so its answer can take up to 30 seconds. Messages sent then can
  reach phones out of order, since all that waited go at once when the wait ends, and
  one only for the owner never waits. Nothing is sent if the app stops waiting first and
  its request gave the body's length, as fetch, Python's requests and curl do for a JSON
  body. A body sent in chunks with no length can still go after the app stops waiting,
  so sending it again then can notify someone twice. After the wait, a phone the tailnet
  doesn't show is skipped and the message isn't sent to it later, as while the app's node
  can't see a guest's device ([security.md](security.md#revocation)). `phoneLimit`,
  present when any, is the phones it's for that Pilot Light's relay didn't deliver it to:
  it sends a computer's notifications to at most 15 phones in 30 days, with 5 more places
  kept for its offline alerts, and a phone's place frees up 30 days after its last one,
  so the owner makes room by removing guests who no longer use the app. `failed`, present
  when any, is the phones it's for whose push service didn't take it. Nothing sends it to
  them again, and sending the whole message again would notify the others twice. 400
  `bad_request`, 413 `too_large` for a request over 1 MB, 401 for another token, 402
  `not_subscribed` while Pilot Light's servers aren't delivering for this computer (the
  owner subscribes in Ovenlight on their phone),
  404 `not_found` for an app no longer published, 429 `rate_limited` with `Retry-After`,
  500 `internal` when the connector couldn't send it, and 503 `unavailable` when it can't
  send now. That's while Pilot Light's relay can't be reached or turns the request down
  for another reason, while the owner's purchase is already in use on its 10 computers,
  or just after the connector starts, before it knows its owner. A 503 with `Retry-After`
  means it went to none of the phones just now, at least one for a reason that may pass. A 503 because the relay didn't answer can come after the relay delivered the
  message, so an app that sends again may notify someone twice.
- **Limits:** a title of 120 characters and a body of 1,000, cut with an ellipsis past
  that, a line break in the title shown as a space, and a `path` on the app's own origin
  of up to 512 bytes, with no backslash and no space at either end. Each app sends at
  most 60 messages an hour to one person and 600 an hour in all, counting each person a
  message goes to, and reaches at most 1,000 phones in any 24 hours, counting each phone
  a message reaches, so a single message to more than 1,000 phones never goes. A message
  that would cross any of these is refused whole, with 429 `rate_limited` and the wait in
  `Retry-After`, rounded up to the minute and up to 24 hours for the day's limit. The
  hourly limits count every message they let through, whether or not the relay sends it.
  A send the relay refuses with a 4xx doesn't count toward the day's limit. One it never
  answers, or that fails with a 5xx, does. The connector counts each app's limits in
  memory, so they start again when it restarts. Pilot Light's relay also caps all of the
  owner's apps and computers together at 100 messages a minute and 2,000 a day, counting
  each phone a message reaches ([security.md](security.md#pilot-light)). Offline alerts
  and the test notification count against no app.
- **On the iPhone,** a notification shows the app's name under its title, and a tap opens
  the app at `path`, behind Ovenlight's lock. Ovenlight registers each iPhone with the
  connector of each app it has, and a person turns one app's notifications off in its
  menu.
- **On Android,** a notification shows under the app's name, in a channel of that app's
  own, and a tap opens the app at `path`, behind Ovenlight's lock. A person turns an
  app's notifications off in its menu or in Android's settings. Android 13 and later ask
  the person to allow notifications first, and Ovenlight registers each phone with the
  connector of each app it has.

## Feedback

The app needs to do nothing. Send Feedback in Ovenlight takes a snapshot of the page,
adds an optional note, and posts both to the connector, which keeps them in the owner's
inbox. The owner reads it with `ovenlight feedback`, in Ovenlight's People & Sharing,
or through the MCP server, and `ovenlight status` counts the notes and says when the
latest three came. Limits are in [security.md](security.md#feedback).
