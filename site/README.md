# ovenlight.app

The Ovenlight website: the home, support, privacy, invite (`/join`), docs (`/docs`)
and not-found (`404.html`, served for any path with no file) pages, as a static site
served by Cloudflare (Workers static assets, configured in the repo root's
`wrangler.jsonc`, which also attaches the ovenlight.app domain).

`.assetsignore` keeps this README off the site. `llms.txt` tells coding agents what
Ovenlight is and how to use it, served as `text/plain`; it points to `ovenlight guide`
and the docs rather than repeating docs/building-apps.md.

The docs pages aren't committed: `scripts/sitedocs` renders them from the repo's `docs/`
into `docs.html` and `docs/`, with each doc's Markdown beside its page for coding agents, and
writes `sitemap.xml`, all of which git ignores. Wrangler runs it before each deploy and `wrangler dev` (`build` in
`wrangler.jsonc`), so it needs Go. It also fails on a link or `#anchor` in the docs that
goes nowhere, and CI runs it on every push. `docs.js` adds the Copy buttons on code.

The home, support, privacy, not-found and docs pages share `style.css`; the join page keeps its styles
inline, since its Content-Security-Policy loads nothing but `join.js` and images from
ovenlight.app. Screenshots in `images/` come in WebP with a JPEG fallback, at 480 and 960 px wide.
The repo's README uses the 480 px JPEGs, and `launcher-480.jpg` and `join-house-guide-480.jpg`
(with their dark versions) are there for it alone.
The launch clip's video goes through a small Worker, `scripts/siteworker`, which answers
range requests: static assets serve a file whole, and Safari needs ranges to play a video. The link
preview images, `og.jpg` for the site and `og-invite.jpg` for the join page's invite links,
are written by `design/og/generate.py`, and the icons, `icon.svg`, `favicon.svg` and `icon-180.png`, by
`design/icon/generate.py`.

`install.sh` and `install.ps1` are the connector's one-line installers
(`curl -fsSL https://ovenlight.app/install.sh | sh`, `irm https://ovenlight.app/install.ps1 | iex`),
served as plain text by `_headers`. They carry the release keys, which
`connector/keys_test.go` keeps equal to `docs/allowed_signers`.

`.well-known/apple-app-site-association` makes invite links open the app. iOS
accepts it only when it is served directly, with no redirect, as
`application/json`; `_headers` sets the content type. The join page and the association file
are also served at `open.ovenlight.app`, a second custom domain in `wrangler.jsonc`, which the
app claims too: the join page's Open in Ovenlight on iPhone links there, since iOS opens the app
for a tapped link only to another domain than the page's own. The Worker
(`scripts/siteworker`) marks them `X-Robots-Tag: noindex` and redirects every other path
there to the same path on `ovenlight.app`, so the join page names its images by full URL.
Every request runs the Worker (`run_worker_first`).
`node --test scripts/siteworker/*.test.js` tests it and the join page, and `scripts/sitetest`
runs the join and connect pages in Playwright's own headless Chromium.
`.well-known/assetlinks.json` does the same on Android, for builds signed with Google
Play's app signing key only (Play Console, Test and release, App integrity), never the upload
key, which a sideloaded build could carry. Android 14 and earlier read it only when the app is
installed or updated.

`.well-known/security.txt` points security reports at SECURITY.md (RFC 9116). Its `Expires`
date stays under a year away: `scripts/sitedocs` fails a month before it, so move it then.

## Deploying

Deploy origin/master from a worktree of its own, not from a checkout someone may be
editing. Use the pinned wrangler, which `npm ci` installs from the lockfile (signed in with
`node_modules/.bin/wrangler login`), and put the commit in the version's message:

    git fetch origin
    git worktree add --detach /tmp/ovenlight-site origin/master
    cd /tmp/ovenlight-site
    npm ci
    node --test scripts/siteworker/*.test.js
    (cd scripts/sitetest && npm ci && npx playwright-core install --only-shell chromium && npm test)
    node_modules/.bin/wrangler deploy --message "$(git rev-parse HEAD)"

Then fetch every file back and compare it with the commit and the docs pages the deploy
rendered from it, asking as a browser does (`Accept: text/html`), since Cloudflare can
inject scripts into the pages browsers get. Nothing should print:

    cd site
    { git ls-files; find docs.html docs sitemap.xml -type f; } | grep -vxF -e README.md -e _headers -e .assetsignore | while read -r f; do
      curl -fsSL -H 'Accept: text/html' "https://ovenlight.app/$f" | cmp -s - "$f" || echo "differs: $f"
    done

Then check the second host, open.ovenlight.app, whose association file Apple fetches for
iPhones that install or update Ovenlight. The first line should print
`200 application/json` (Apple follows no redirect), and the second nothing:

    curl -sS -o /dev/null -w '%{http_code} %{content_type}\n' https://open.ovenlight.app/.well-known/apple-app-site-association
    curl -fsS https://open.ovenlight.app/.well-known/apple-app-site-association | cmp -s - .well-known/apple-app-site-association || echo "differs: open.ovenlight.app"

A page that differs only by an added script means a Cloudflare feature, such as Web
Analytics, is injecting it: turn that off for the zone. Then, back in your own
checkout, run `git worktree remove /tmp/ovenlight-site`. `scripts/publish-connector.sh`
runs the same wrangler, pinned in `package.json`.

## Rolling back

Each deploy is a version of the Worker, with its own copy of the files. From the repo
root (after `npm ci`), list the recent versions, each with its commit as the message, and roll back to
the one you want:

    node_modules/.bin/wrangler versions list
    node_modules/.bin/wrangler rollback <version-id> --message "<why>"

Without a version ID, `rollback` goes back to the version deployed before the current
one. Check the files as above, from a worktree of the commit now live, once `go run .` in its
`scripts/sitedocs` has rendered the docs.
