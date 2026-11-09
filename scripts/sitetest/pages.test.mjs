// The trial's script pages, /try and /connect, in Playwright's own headless Chromium (never
// an installed Chrome). /try's tests run only where site/try.html is. Every request the page makes is answered here: the site's files
// with the headers site/_headers gives them, a stand-in for the pool's /try/ answers, and a
// stand-in for Turnstile. Nothing reaches the network. The clipboard checks use the
// computer's own clipboard, which headless Chromium shares.
import { after, before, describe, test } from "node:test";
import assert from "node:assert/strict";
import { existsSync } from "node:fs";
import { readFile } from "node:fs/promises";
import { extname, join } from "node:path";
import { chromium, devices } from "playwright-core";

const ROOT = join(import.meta.dirname, "..", "..");
const SITE = join(ROOT, "site");
const NO_TRY = !existsSync(join(SITE, "try.html")) && "no site/try.html here";
const IPHONE = devices["iPhone 15"];
const ANDROID = devices["Pixel 7"];
const COMPUTER = { userAgent: devices["Desktop Chrome"].userAgent, viewport: { width: 1280, height: 800 } };

const KEY = "tskey-auth-kSECRETkey0123456789";
const INVITE = "https://ovenlight.app/join#" + new URLSearchParams({
  v: "1", control: "https://controlplane.tailscale.com", key: KEY, owner: "Ovenlight",
  app: "abcdefgh", invite: "inv0123456789abc", host: "app1.tail1234.ts.net", name: "Trial Box",
});
const MCP = "https://claude1.tail1234.ts.net/mcp/k7q2abc";
const CODE = "482917";
const MCP_WITH_CODE = "https://claude1.tail1234.ts.net/mcp/" + CODE; // the code replaces the path's last part

// site/_headers, as Cloudflare applies it: every rule whose path matches, exactly or by a
// trailing *, adds its headers.
async function headerRules() {
  const rules = [];
  for (const line of (await readFile(join(SITE, "_headers"), "utf8")).split("\n")) {
    if (!line.trim() || line.startsWith("#")) continue;
    if (!/^\s/.test(line)) rules.push({ path: line.trim(), headers: {} });
    else {
      const i = line.indexOf(":");
      rules.at(-1).headers[line.slice(0, i).trim()] = line.slice(i + 1).trim();
    }
  }
  return rules;
}
function headersFor(rules, path) {
  const out = {};
  for (const r of rules) {
    const hit = r.path.endsWith("*") ? path.startsWith(r.path.slice(0, -1)) : path === r.path;
    if (hit) Object.assign(out, r.headers);
  }
  return out;
}

const TYPES = { ".html": "text/html; charset=utf-8", ".js": "text/javascript", ".svg": "image/svg+xml", ".png": "image/png" };

// Turnstile's stand-in: a token on render and after each reset, unless told to fail.
const FAKE_TURNSTILE = `
  (function () {
    var n = 0, opts;
    function issue() { setTimeout(function () { window.__turnstileFails ? opts["error-callback"]() : opts.callback("tok-" + (++n)); }, 10); }
    window.turnstile = {
      render: function (el, o) { opts = o; issue(); return "w1"; },
      reset: function () { issue(); },
    };
  })();`;

let browser;
let rules;
before(async () => {
  browser = await chromium.launch();
  rules = await headerRules();
});
after(async () => { await browser.close(); });

// A page on a fresh context. pool(path, body) answers /try/* as { status, body }.
async function open(device, url, pool = () => ({ status: 404, body: {} }), init) {
  const context = await browser.newContext({ ...device });
  if (init) await context.addInitScript(init);
  await context.grantPermissions(["clipboard-read", "clipboard-write"], { origin: "https://ovenlight.app" });
  const seen = { requests: [], posts: [] };
  context.on("request", (r) => seen.requests.push(r.url()));
  await context.route("**/*", async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    if (url.host === "challenges.cloudflare.com") {
      return route.fulfill({ contentType: "text/javascript", body: FAKE_TURNSTILE });
    }
    if (url.host !== "ovenlight.app") return route.abort();
    if (url.pathname.startsWith("/try/")) {
      const body = req.postData() ? JSON.parse(req.postData()) : null;
      if (body) seen.posts.push({ path: url.pathname, body, cookie: req.headers().cookie });
      const r = pool(url.pathname, body);
      return route.fulfill({ status: r.status, contentType: "application/json", body: JSON.stringify(r.body) });
    }
    const file = url.pathname === "/" ? "index.html" : extname(url.pathname) ? url.pathname.slice(1) : url.pathname.slice(1) + ".html";
    try {
      const body = await readFile(join(SITE, file));
      return route.fulfill({ status: 200, headers: { "Content-Type": TYPES[extname(file)] ?? "application/octet-stream", ...headersFor(rules, url.pathname) }, body });
    } catch {
      return route.fulfill({ status: 404, body: "" });
    }
  });
  const page = await context.newPage();
  await page.goto(url);
  return { page, context, seen };
}

// Everything a script or a later visitor could read the key back from: the DOM (every
// attribute and all text), the address, history, cookies and storage.
async function leaks(page, secret) {
  return page.evaluate(async (s) => {
    const found = [];
    if (document.documentElement.outerHTML.includes(s)) found.push("DOM");
    for (const el of document.querySelectorAll("*")) {
      for (const a of el.attributes) if (a.value.includes(s)) found.push(`attribute ${a.name}`);
      if ("value" in el && String(el.value).includes(s)) found.push("form value");
    }
    if (location.href.includes(s)) found.push("address");
    if (document.cookie.includes(s)) found.push("cookie");
    for (const store of [localStorage, sessionStorage]) {
      for (let i = 0; i < store.length; i++) if ((store.key(i) + store.getItem(store.key(i))).includes(s)) found.push("storage");
    }
    if ((await indexedDB.databases()).length) found.push("IndexedDB");
    if ((await caches.keys()).length) found.push("Cache Storage");
    return found;
  }, secret);
}

const visible = (page, selector) => page.locator(selector).isVisible();

describe("_headers", () => {
  test("/connect runs connect.js only and makes no request", () => {
    const connect = headersFor(rules, "/connect");
    assert.equal(
      connect["Content-Security-Policy"],
      "default-src 'none'; script-src https://ovenlight.app/connect.js; style-src 'unsafe-inline'; img-src 'self'; connect-src 'none'; form-action 'none'; base-uri 'none'; frame-src 'none'; frame-ancestors 'none'",
    );
    assert.equal(connect["Referrer-Policy"], "no-referrer");
  });

  test("/try runs try.js and Turnstile, and calls only /try/", { skip: NO_TRY }, () => {
    const h = headersFor(rules, "/try");
    assert.equal(
      h["Content-Security-Policy"],
      "default-src 'none'; script-src https://ovenlight.app/try.js https://challenges.cloudflare.com; style-src 'unsafe-inline'; img-src 'self'; connect-src https://ovenlight.app/try/; frame-src https://challenges.cloudflare.com; form-action 'none'; base-uri 'none'; frame-ancestors 'none'",
    );
    assert.equal(h["Referrer-Policy"], "no-referrer");
  });

  test("each page's meta policy is its header's, less frame-ancestors", async () => {
    for (const page of NO_TRY ? ["connect", "join"] : ["try", "connect", "join"]) {
      const html = await readFile(join(SITE, `${page}.html`), "utf8");
      const meta = /http-equiv="Content-Security-Policy" content="([^"]+)"/.exec(html)[1];
      assert.equal(meta, headersFor(rules, `/${page}`)["Content-Security-Policy"].replace("; frame-ancestors 'none'", ""), page);
    }
  });
});

// connect.js's BOX_URL is character for character the phones' pattern and the box's
// (connector/box_signin.go's boxConnectorURL), and takes exactly what the box's table does.
describe("box addresses", () => {
  const pattern = async (file, re) => re.exec(await readFile(join(ROOT, file), "utf8"))?.[1];

  test("connect.js's BOX_URL is the iPhone's and Android's pattern", async () => {
    const site = await pattern("site/connect.js", /^\s*var BOX_URL = \/(.+)\/;$/m);
    assert.ok(site);
    assert.equal(await pattern("Ovenlight/Sources/WebApp.swift", /static let boxConnectorURLPattern = #"(.+)"#/), site);
    assert.equal(await pattern("android/app/src/main/kotlin/com/snowyghost/ovenlight/WebApp.kt", /val boxConnectorURL = Regex\("""(.+)"""\)/), site);
  });

  test("BOX_URL takes what the box takes", async () => {
    const BOX_URL = new RegExp(await pattern("site/connect.js", /^\s*var BOX_URL = \/(.+)\/;$/m));
    const table = {
      "https://claude1.tail1234.ts.net/mcp": true,
      "https://claude1.tail1234.ts.net/mcp/123456": true,
      "https://box.example.ts.net/mcp/k7q2_ab-c": true,
      "https://Claude1.Tail1234.TS.NET/mcp/123456": true,

      "HTTPS://claude1.tail1234.ts.net/mcp": false,
      "Https://claude1.tail1234.ts.net/mcp": false,
      "http://claude1.tail1234.ts.net/mcp": false,
      "https:claude1.tail1234.ts.net/mcp": false,
      "https:///mcp": false,
      "https://claude1.tail1234.ts.net:443/mcp": false,
      "https://claude1.tail1234.ts.net:8443/mcp": false,
      "https://claude1.tail1234.ts.net:/mcp": false,
      "https://user@claude1.tail1234.ts.net/mcp": false,
      "https://u:p@claude1.tail1234.ts.net/mcp": false,
      "https://ts.net/mcp": false,
      "https://.ts.net/mcp": false,
      "https://-x.tail1234.ts.net/mcp": false,
      "https://x-.tail1234.ts.net/mcp": false,
      "https://a..ts.net/mcp": false,
      "https://claude1.tail1234.ts.net.evil.com/mcp": false,
      "https://evil.example/mcp": false,
      "https://claude1.tail1234.ts.net": false,
      "https://claude1.tail1234.ts.net/": false,
      "https://claude1.tail1234.ts.net/mcpx": false,
      "https://claude1.tail1234.ts.net/MCP": false,
      "https://claude1.tail1234.ts.net/mcp/": false,
      "https://claude1.tail1234.ts.net/mcp/123456/": false,
      "https://claude1.tail1234.ts.net/mcp/a/b": false,
      "https://claude1.tail1234.ts.net/mcp/%31%32": false,
      "https://claude1.tail1234.ts.net/mcp/%2e%2e": false,
      "https://claude1.tail1234.ts.net/mcp/.": false,
      "https://claude1.tail1234.ts.net/mcp/..": false,
      "https://claude1.tail1234.ts.net/mcp/../x": false,
      "https://claude1.tail1234.ts.net/mcp?x=1": false,
      "https://claude1.tail1234.ts.net/mcp?": false,
      "https://claude1.tail1234.ts.net/mcp#x": false,
      "https://claude1.tail1234.ts.net/mcp#": false,
      " https://claude1.tail1234.ts.net/mcp": false,
      "https://claude1.tail1234.ts.net/mcp\n": false,
      "": false,
    };
    for (const [raw, want] of Object.entries(table)) assert.equal(BOX_URL.test(raw), want, JSON.stringify(raw));
  });
});

describe("/connect", () => {
  const fragment = "#" + new URLSearchParams({ u: MCP, k: CODE });

  test("reads the fragment, clears it, and makes no request of its own", async () => {
    const { page, context, seen } = await open(IPHONE, "https://ovenlight.app/connect" + fragment);
    assert.equal(await page.evaluate(() => location.href), "https://ovenlight.app/connect");
    // Only the page and its own files, and none of them carries the box or the code.
    assert.deepEqual([...new Set(seen.requests)].sort(), ["https://ovenlight.app/connect", "https://ovenlight.app/connect.js", "https://ovenlight.app/icon.svg"]);
    // The policy itself refuses a fetch and a beacon: neither request goes out.
    const fetched = await page.evaluate(async () => {
      navigator.sendBeacon("/x", "y");
      try { await fetch("/x"); return "fetch allowed"; } catch { return "fetch refused"; }
    });
    assert.equal(fetched, "fetch refused");
    await page.waitForTimeout(100);
    assert.deepEqual([...new Set(seen.requests)].length, 3);
    assert.deepEqual(await page.evaluate(() => [localStorage.length, sessionStorage.length, document.cookie]), [0, 0, ""]);
    await context.close();
  });

  test("on iPhone, Add to Claude is claude.ai's install link and the ideas are /new links", async () => {
    const { page, context } = await open(IPHONE, "https://ovenlight.app/connect" + fragment);
    assert.equal(
      await page.locator("#add").getAttribute("href"),
      "https://claude.ai/customize/connectors?modal=add-custom-connector&connectorName=Ovenlight&connectorUrl=" + encodeURIComponent(MCP_WITH_CODE),
    );
    const ideas = await page.locator("[data-idea]").evaluateAll((links) => links.map((a) => a.href));
    assert.equal(ideas.length, 4);
    for (const href of ideas) {
      assert.ok(href.startsWith("https://claude.ai/new?q="), href);
      assert.ok(/my Ovenlight trial server.*read its guide first/.test(decodeURIComponent(href)), href);
      assert.ok(!href.includes("+"), "spaces are %20");
    }
    assert.equal(decodeURIComponent(ideas[3].split("?q=")[1]), "Make an app for my friend and me on my Ovenlight trial server (read its guide first) that ");
    assert.ok(await visible(page, "#connect"));
    assert.ok(!(await visible(page, "#broken")));
    await context.close();
  });

  test("on Android, the links are intents naming Claude's package", async () => {
    const { page, context } = await open(ANDROID, "https://ovenlight.app/connect" + fragment);
    assert.equal(
      await page.locator("#add").getAttribute("href"),
      "intent://claude.ai/customize/connectors?modal=add-custom-connector&connectorName=Ovenlight&connectorUrl=" + encodeURIComponent(MCP_WITH_CODE) + "#Intent;scheme=https;package=com.anthropic.claude;end",
    );
    const idea = await page.locator('[data-idea="pick"]').getAttribute("href");
    assert.match(idea, /^intent:\/\/claude\.ai\/new\?q=Make%20an.*#Intent;scheme=https;package=com\.anthropic\.claude;end$/);
    await context.close();
  });

  test("the code gives way after 5 minutes", async () => {
    const context = await browser.newContext({ ...IPHONE });
    await context.route("**/*", async (route) => {
      const url = new URL(route.request().url());
      const file = url.pathname === "/connect" ? "connect.html" : url.pathname.slice(1);
      try { await route.fulfill({ body: await readFile(join(SITE, file)), contentType: TYPES[extname(file) || ".html"] }); } catch { await route.fulfill({ status: 404 }); }
    });
    const page = await context.newPage();
    await page.clock.install();
    await page.goto("https://ovenlight.app/connect" + fragment);
    await page.clock.fastForward("04:50");
    assert.ok(await visible(page, "#add"));
    assert.ok(!(await visible(page, "#time-gone")));
    await page.clock.fastForward("00:20");
    assert.ok(!(await visible(page, "#add")));
    assert.ok(!(await visible(page, "#added")));
    assert.ok(await visible(page, "#time-gone"));
    await context.close();
  });

  test("back from Claude, step 1 folds to one line, and Show Add to Claude unfolds it", async () => {
    const { page, context } = await open(IPHONE, "https://ovenlight.app/connect" + fragment);
    assert.ok(await visible(page, "#add"));
    assert.ok(!(await visible(page, "#added")));
    // The tap, Claude's app in front, then this page again.
    await page.evaluate(() => {
      const add = document.getElementById("add");
      add.addEventListener("click", (e) => e.preventDefault());
      add.click();
      for (const state of ["hidden", "visible"]) {
        Object.defineProperty(document, "visibilityState", { value: state, configurable: true });
        document.dispatchEvent(new Event("visibilitychange"));
      }
    });
    assert.ok(await visible(page, "#added"));
    assert.ok(!(await visible(page, "#add")));
    assert.ok(await visible(page, "#back"));
    assert.equal(await page.evaluate(() => document.activeElement.id), "step-2");
    await page.locator("#show-add").click();
    assert.ok(await visible(page, "#add"));
    assert.ok(!(await visible(page, "#added")));
    await context.close();
  });

  test("back from Claude after an idea, the top says to close the page, naming no button", async () => {
    for (const device of [IPHONE, ANDROID]) {
      const { page, context } = await open(device, "https://ovenlight.app/connect" + fragment);
      assert.ok(!(await visible(page, "#back")));
      // Leaving and coming back without a tap shows nothing.
      const away = () => {
        for (const state of ["hidden", "visible"]) {
          Object.defineProperty(document, "visibilityState", { value: state, configurable: true });
          document.dispatchEvent(new Event("visibilitychange"));
        }
      };
      await page.evaluate(away);
      assert.ok(!(await visible(page, "#back")));
      await page.evaluate((away) => {
        const idea = document.querySelector("[data-idea=pick]");
        idea.addEventListener("click", (e) => e.preventDefault());
        idea.click();
        new Function(away)();
      }, "(" + away.toString() + ")()");
      assert.ok(await visible(page, "#back"));
      assert.equal(await page.locator("#back").textContent(), "When Claude says your app is ready, close this page to see it in Ovenlight.");
      assert.equal(await page.evaluate(() => document.activeElement.id), "back");
      assert.ok(await visible(page, "#add"), "an idea leaves step 1 as it was");
      await context.close();
    }
  });

  test("the ideas carry /try's names and words, in the same order", { skip: NO_TRY }, async () => {
    const { page, context } = await open(IPHONE, "https://ovenlight.app/connect" + fragment);
    const ideas = await page.locator("[data-idea]").evaluateAll((links) => links.map((a) => [a.textContent, decodeURIComponent(a.href.split("?q=")[1])]));
    const r = await open(IPHONE, "https://ovenlight.app/try", () => ({ status: 200, body: { total: 9, left: 4, paused: false } }));
    const cards = await r.page.locator(".idea").evaluateAll((els) => els.map((el) => [el.querySelector("strong").textContent, el.querySelector("p").textContent.replace(/^\u201c|\u201d$/g, "")]));
    assert.ok(cards.length >= 3);
    cards.forEach(([name, words], i) => {
      assert.equal(ideas[i][0], name);
      assert.ok(ideas[i][1].startsWith(words + " "), name);
    });
    await r.context.close();
    await context.close();
  });

  test("a missing, partial or foreign link shows the broken line", async () => {
    for (const hash of ["", "#k=482917", "#u=" + encodeURIComponent(MCP) + "&k=48291", "#" + new URLSearchParams({ u: "https://evil.example/mcp", k: CODE }), "#" + new URLSearchParams({ u: "http://claude1.tail1234.ts.net/mcp", k: CODE })]) {
      const { page, context } = await open(IPHONE, "https://ovenlight.app/connect" + hash);
      assert.ok(await visible(page, "#broken"), hash);
      assert.ok(!(await visible(page, "#connect")), hash);
      assert.equal(await page.locator("#add").getAttribute("href"), "https://claude.ai/", hash);
      await context.close();
    }
  });

  test("Add to Claude takes a box address only as the phones take it", async () => {
    for (const u of ["HTTPS://claude1.tail1234.ts.net/mcp", "https://claude1.tail1234.ts.net:443/mcp", "https://claude1.tail1234.ts.net/mcp?x=1",
      "https://claude1.tail1234.ts.net/mcp#x", "https://claude1.tail1234.ts.net/mcp/%2e%2e", "https://claude1.tail1234.ts.net/mcp/a/b", "https://ts.net/mcp"]) {
      const { page, context } = await open(IPHONE, "https://ovenlight.app/connect#" + new URLSearchParams({ u, k: CODE }));
      assert.ok(await visible(page, "#broken"), u);
      assert.ok(!(await visible(page, "#connect")), u);
      await context.close();
    }
    const { page, context } = await open(IPHONE, "https://ovenlight.app/connect#" + new URLSearchParams({ u: "https://Claude1.Tail1234.TS.NET/mcp", k: CODE }));
    assert.equal(await page.locator("#add").getAttribute("href"),
      "https://claude.ai/customize/connectors?modal=add-custom-connector&connectorName=Ovenlight&connectorUrl=" + encodeURIComponent(MCP_WITH_CODE));
    await context.close();
  });

  test("Trouble connecting? says Claude Free takes one custom connector", async () => {
    const { page, context } = await open(IPHONE, "https://ovenlight.app/connect#" + new URLSearchParams({ u: MCP, k: CODE }));
    assert.match(await page.locator("#trouble").textContent(), /Claude Free takes one custom connector, so remove any other in Claude first\./);
    await context.close();
  });

  test("Fix with Claude names the app and writes its message", async () => {
    const { page, context } = await open(IPHONE, "https://ovenlight.app/connect#fix=Pick%20for%20Us");
    assert.equal(await page.locator("h1").textContent(), "Fix Pick for Us with Claude");
    assert.ok(await visible(page, "#fix"));
    assert.ok(!(await visible(page, "#connect")));
    const href = await page.locator("#open-claude").getAttribute("href");
    assert.equal(decodeURIComponent(href.split("?q=")[1]), "Read the Ovenlight guide first. My Ovenlight app Pick for Us isn't working right. Run status and read the app's logs, then find the problem and fix it. Here's what I see: ");
    assert.equal(await page.evaluate(() => location.hash), "");
    await context.close();
  });
});

describe("/try", { skip: NO_TRY }, () => {
  const status = (left, extra = {}) => ({ status: 200, body: { total: 9, left, paused: false, next_ready_at: null, ...extra } });
  const box = { status: 200, body: { status: "box", invite: INVITE, mcp: "https://claude1.tail1234.ts.net/mcp", reserved_until: new Date(Date.now() + 3600000).toISOString() } };
  const pool = (answers) => (path, body) => (path === "/try/status" ? answers.status ?? status(4) : path === "/try/box" ? answers.box ?? box : answers.notify ?? { status: 200, body: { status: "queued" } });

  test("on iPhone, one tap copies the invite, which never lands in the page or storage", async () => {
    const { page, context, seen } = await open(IPHONE, "https://ovenlight.app/try", pool({ status: status(2) }));
    await page.locator("#count").waitFor();
    assert.equal(await page.locator("#count").textContent(), "2 trials left");
    assert.ok(!(await visible(page, "#needs-android")));
    await page.locator("#get-box").click();
    await page.locator("#got-ios").waitFor();
    assert.equal(await page.evaluate(() => navigator.clipboard.readText()), INVITE);
    assert.ok(await visible(page, "#copied"));
    assert.ok(!(await visible(page, "#not-copied")));
    assert.ok(await visible(page, "#reminder"));
    // The box's steps are the whole page, read from the top.
    for (const id of ["#hero", "#about", "#get"]) assert.ok(!(await visible(page, id)), id);
    assert.equal(await page.evaluate(() => [window.scrollY, document.activeElement.id].join()), "0,copied");
    assert.equal(seen.posts[0].path, "/try/box");
    assert.match(seen.posts[0].body.turnstile, /^tok-/);
    assert.ok(!(await visible(page, "#got-android")));
    assert.deepEqual(await leaks(page, KEY), []);

    // Copy again, after the clipboard changed.
    await page.evaluate(() => navigator.clipboard.writeText("something else"));
    await page.locator("#copy-again").click();
    await page.waitForFunction(() => document.getElementById("copy-again").textContent === "Copied");
    assert.equal(await page.evaluate(() => navigator.clipboard.readText()), INVITE);

    // The reminder email, with the phone's time zone and a fresh Turnstile token.
    await page.locator('#got form input').fill("riley@example.com");
    await page.locator('#got form button').click();
    await page.locator("#reminder-done").waitFor();
    const notify = seen.posts.find((p) => p.path === "/try/notify");
    assert.equal(notify.body.email, "riley@example.com");
    assert.equal(notify.body.kind, "reminder");
    assert.equal(notify.body.tz, IPHONE.timezoneId ?? (await page.evaluate(() => Intl.DateTimeFormat().resolvedOptions().timeZone)));
    assert.notEqual(notify.body.turnstile, seen.posts[0].body.turnstile);
    assert.deepEqual(await leaks(page, KEY), []);
    // Nothing went anywhere but the page's own files, the pool and Turnstile.
    for (const url of seen.requests) assert.match(url, /^https:\/\/(ovenlight\.app|challenges\.cloudflare\.com)\//);
    assert.ok(!seen.requests.some((u) => u.includes(KEY)));
    await context.close();
  });

  test("a copy that fails both ways says so, until Copy again works", async () => {
    // Both of Safari's ways to write refuse while __clipFails is set.
    const refuse = () => {
      window.__clipFails = true;
      for (const name of ["write", "writeText"]) {
        const real = Clipboard.prototype[name];
        Clipboard.prototype[name] = function (...args) {
          return window.__clipFails ? Promise.reject(new DOMException("refused", "NotAllowedError")) : real.apply(this, args);
        };
      }
    };
    const { page, context } = await open(IPHONE, "https://ovenlight.app/try", pool({}), refuse);
    await page.evaluate(() => { window.__clipFails = false; return navigator.clipboard.writeText("before").then(() => { window.__clipFails = true; }); });
    await page.locator("#get-box").click();
    await page.locator("#got-ios").waitFor();
    assert.ok(await visible(page, "#not-copied"));
    assert.equal(await page.locator("#not-copied").textContent(), "We couldn't copy your invite. Tap Copy again.");
    assert.ok(!(await visible(page, "#copied")));
    assert.equal(await page.evaluate(() => { window.__clipFails = false; return navigator.clipboard.readText(); }), "before");

    await page.locator("#copy-again").click();
    await page.waitForFunction(() => document.getElementById("copy-again").textContent === "Copied");
    assert.equal(await page.evaluate(() => navigator.clipboard.readText()), INVITE);
    assert.ok(await visible(page, "#copied"));
    assert.ok(!(await visible(page, "#not-copied")));
    await context.close();
  });

  test("the reminder is offered only while the box's cookie lives", async () => {
    const soon = { status: 200, body: { ...box.body, reserved_until: new Date(Date.now() + 1500).toISOString() } };
    const { page, context } = await open(IPHONE, "https://ovenlight.app/try", pool({ box: soon }));
    await page.locator("#get-box").click();
    await page.locator("#got-ios").waitFor();
    assert.ok(await visible(page, "#reminder"));
    await page.locator("#reminder").waitFor({ state: "hidden", timeout: 5000 });
    await context.close();
  });

  test("a reminder from a browser holding no box gets the no_box line", async () => {
    const { page, context, seen } = await open(IPHONE, "https://ovenlight.app/try", pool({ notify: { status: 400, body: { status: "no_box" } } }));
    await page.locator("#get-box").click();
    await page.locator("#got-ios").waitFor();
    await page.locator("#got form input").fill("riley@example.com");
    await page.locator("#got form button").click();
    await page.locator("#got .alert").waitFor();
    assert.equal(await page.locator("#got .alert").textContent(), "We couldn't find your trial. Reminders work only within the hour your trial is kept on this page, in the browser you started it in.");
    assert.equal(seen.posts.at(-1).body.kind, "reminder");
    assert.ok(!(await visible(page, "#reminder-done")));
    await context.close();
  });

  test("every email field has its visible label", async () => {
    const { page, context } = await open(IPHONE, "https://ovenlight.app/try", pool({}));
    const fields = await page.locator("form.notify input").evaluateAll((inputs) => inputs.map((i) => [i.id, i.labels.length, i.labels[0]?.textContent]));
    assert.equal(fields.length, 4);
    for (const [id, n, text] of fields) {
      assert.equal(n, 1, id);
      assert.equal(text, "Your email", id);
    }
    await context.close();
  });

  test("on Android, Open in Ovenlight hands over the invite in an intent", async () => {
    const { page, context } = await open(ANDROID, "https://ovenlight.app/try", pool({}));
    await page.locator("#get-box").click();
    await page.locator("#got-android").waitFor();
    assert.ok(!(await visible(page, "#got-ios")));
    assert.deepEqual(await leaks(page, KEY), []);
    // A desktop Chromium can't follow an intent: link, but DevTools sees it asked for.
    const cdp = await context.newCDPSession(page);
    await cdp.send("Page.enable");
    const target = new Promise((resolve) => cdp.on("Page.frameRequestedNavigation", (e) => resolve(e.url)));
    await page.locator("#open-ovenlight").click();
    const fields = new URLSearchParams(INVITE.split("#")[1]).toString();
    assert.equal(await target, "intent://join#" + fields + "#Intent;scheme=ovenlight;package=com.snowyghost.ovenlight;end");
    await context.close();
  });

  test("All taken shows the wait and takes an email", async () => {
    const soon = new Date(Date.now() + 9 * 3600000 + 60000).toISOString();
    const { page, context, seen } = await open(IPHONE, "https://ovenlight.app/try", pool({ status: status(0, { next_ready_at: soon }) }));
    await page.locator("#taken").waitFor();
    assert.equal(await page.locator("#taken h2").textContent(), "All trial servers are in use right now");
    assert.equal(await page.locator("#taken-when").textContent(), "The next one is ready in about 9 hours.");
    assert.ok(!(await visible(page, "#get-box")));
    await page.locator("#taken input").fill("riley@example.com");
    await page.locator("#taken button").click();
    await page.locator("#taken-done").waitFor();
    assert.equal(seen.posts[0].body.kind, "ready");
    assert.ok(seen.posts[0].body.tz);
    await context.close();
  });

  test("the wait reads under an hour, hours, then days", async () => {
    const H = 3600000;
    for (const [ms, words] of [[20 * 60000, "in under an hour"], [70 * 60000, "in about an hour"], [3 * H, "in about 3 hours"], [26 * H, "in about a day"], [50 * H, "in about 2 days"]]) {
      const at = new Date(Date.now() + ms).toISOString();
      const { page, context } = await open(IPHONE, "https://ovenlight.app/try", pool({ status: status(0, { next_ready_at: at }) }));
      await page.locator("#taken").waitFor();
      assert.equal(await page.locator("#when").textContent(), words);
      await context.close();
    }
  });

  test("a tap that finds every box gone shows All taken", async () => {
    const { page, context } = await open(IPHONE, "https://ovenlight.app/try", pool({ box: { status: 200, body: { status: "all_taken", next_ready_at: null } } }));
    await page.evaluate(() => navigator.clipboard.writeText("before"));
    await page.locator("#get-box").click();
    await page.locator("#taken").waitFor();
    assert.ok(!(await visible(page, "#taken-when")));
    // The refused promise wrote nothing.
    assert.equal(await page.evaluate(() => navigator.clipboard.readText()), "before");
    await context.close();
  });

  test("the per-network refusal and the pause", async () => {
    let r = await open(IPHONE, "https://ovenlight.app/try", pool({ box: { status: 429, body: { status: "limited" } } }));
    await r.page.locator("#get-box").click();
    await r.page.locator("#limited").waitFor();
    await r.page.locator("#limited input").fill("riley@example.com");
    await r.page.locator("#limited button").click();
    await r.page.locator("#limited-done").waitFor();
    assert.equal(r.seen.posts.at(-1).body.kind, "ready");
    await r.context.close();

    r = await open(ANDROID, "https://ovenlight.app/try", pool({ status: status(3, { paused: true }) }));
    await r.page.locator("#paused").waitFor();
    assert.ok(!(await visible(r.page, "#get-box")));
    // An address the field refuses never goes out.
    await r.page.locator("#paused input").fill("nope");
    await r.page.locator("#paused button").click();
    assert.equal(await r.page.locator("#paused .alert").textContent(), "That email doesn't look right. Check it and try again.");
    assert.equal(r.seen.posts.length, 0);
    await r.page.locator("#paused input").fill("riley@example.com");
    await r.page.locator("#paused button").click();
    await r.page.locator("#paused-done").waitFor();
    assert.equal(await r.page.locator("#paused-done").textContent(), "You're on the list. We'll email you when trials are back.");
    assert.equal(r.seen.posts[0].body.kind, "paused");
    assert.ok(!(await visible(r.page, "#paused .alert")));
    await r.context.close();

    // The pool's own bad_email, then origin, bad_kind and a failure, which take the catch-all.
    const other = "Something went wrong, and no trial was taken. Try again.";
    for (const [answer, words] of [
      [{ status: 400, body: { status: "bad_email" } }, "That email doesn't look right. Check it and try again."],
      [{ status: 403, body: { status: "origin" } }, other],
      [{ status: 400, body: { status: "bad_kind" } }, other],
      [{ status: 502, body: {} }, other],
    ]) {
      r = await open(IPHONE, "https://ovenlight.app/try", pool({ status: status(0), notify: answer }));
      await r.page.locator("#taken input").fill("riley@example.com");
      await r.page.locator("#taken button").click();
      await r.page.locator("#taken .alert").waitFor();
      assert.equal(await r.page.locator("#taken .alert").textContent(), words);
      assert.ok(await r.page.locator("#taken button").isEnabled());
      await r.context.close();
    }

    r = await open(IPHONE, "https://ovenlight.app/try", pool({ box: { status: 503, body: { status: "paused" } } }));
    await r.page.locator("#get-box").click();
    await r.page.locator("#paused").waitFor();
    await r.context.close();
  });

  test("a failed check and any other failure keep the button", async () => {
    let r = await open(IPHONE, "https://ovenlight.app/try", pool({ box: { status: 403, body: { status: "turnstile" } } }));
    await r.page.locator("#get-box").click();
    await r.page.locator("#fail-turnstile").waitFor();
    assert.ok(await r.page.locator("#get-box").isEnabled());
    await r.context.close();

    // Turnstile's own error, before any request.
    r = await open(IPHONE, "https://ovenlight.app/try", pool({}), () => { window.__turnstileFails = true; });
    await r.page.locator("#get-box").click();
    await r.page.locator("#fail-turnstile").waitFor();
    assert.equal(r.seen.posts.length, 0);
    await r.context.close();

    for (const answer of [{ status: 500, body: {} }, { status: 403, body: { status: "origin" } }]) {
      r = await open(IPHONE, "https://ovenlight.app/try", pool({ box: answer }));
      await r.page.locator("#get-box").click();
      await r.page.locator("#fail-other").waitFor();
      assert.ok(!(await visible(r.page, "#fail-turnstile")));
      await r.context.close();
    }
  });

  test("a saved box's link shows its time, sends its code and clears the address", async () => {
    const until = new Date(Date.now() + 2 * 3600000);
    const { page, context, seen } = await open(IPHONE, "https://ovenlight.app/try#" + new URLSearchParams({ save: "savecode123", until: until.toISOString() }), pool({ status: status(0, { next_ready_at: until.toISOString() }) }));
    await page.locator("#saved").waitFor();
    assert.match(await page.locator("#saved").textContent(), /^A trial is saved for you until (tomorrow at )?\d{1,2}(:\d\d)? (am|pm)\.$/);
    assert.equal(await page.evaluate(() => location.href), "https://ovenlight.app/try");
    // Its box is reserved, so the count reads 0, but the button stays.
    assert.ok(await visible(page, "#get-box"));
    await page.locator("#get-box").click();
    await page.locator("#got-ios").waitFor();
    assert.equal(seen.posts[0].body.save, "savecode123");
    await context.close();
  });

  test("a saved box's link held past today names the day", async () => {
    const until = new Date(Date.now() + 48 * 3600000);
    const { page, context } = await open(IPHONE, "https://ovenlight.app/try#" + new URLSearchParams({ save: "s", until: until.toISOString() }), pool({}));
    await page.locator("#saved").waitFor();
    assert.match(await page.locator("#saved").textContent(), /^A trial is saved for you until (Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday) at \d{1,2}(:\d\d)? (am|pm)\.$/);
    await context.close();
  });

  test("the pool's save_lapsed puts the line above what the tap got", async () => {
    const until = new Date(Date.now() + 3600000).toISOString();
    for (const [answer, panel] of [
      [{ status: 200, body: { status: "all_taken", next_ready_at: null, save_lapsed: true } }, "#taken"],
      [{ status: 429, body: { status: "limited", save_lapsed: true } }, "#limited"],
      [{ status: 200, body: { ...box.body, save_lapsed: true } }, "#got"],
    ]) {
      const { page, context } = await open(IPHONE, "https://ovenlight.app/try#" + new URLSearchParams({ save: "s", until }), pool({ box: answer }));
      await page.locator("#get-box").click();
      await page.locator(panel).waitFor();
      // With a box in hand, its panel is the whole page, so the line goes with the rest.
      assert.equal(await visible(page, "#saved-gone"), panel !== "#got", panel);
      assert.ok(!(await visible(page, "#saved")), panel);
      await context.close();
    }
  });

  test("the Agree button sits under a visible summary of the terms, and no term hides behind a details element", async () => {
    const { page, context } = await open(IPHONE, "https://ovenlight.app/try", pool({ status: status(5) }));
    await page.locator("#get-box").waitFor();
    const summary = page.locator(".summary");
    assert.ok(await summary.isVisible());
    const text = await summary.textContent();
    for (const term of ["7 days", "goes back early and is wiped", "what your friend enters", "We can end a trial", "18 or older"]) assert.ok(text.includes(term), term);
    const above = await page.evaluate(() => document.querySelector(".summary").getBoundingClientRect().bottom <= document.querySelector("#get-box").getBoundingClientRect().top);
    assert.ok(above, "the summary is above the button");
    assert.equal(await page.locator("details").count(), 0);
    await context.close();
  });

  test("on a 390 by 844 iPhone screen, the summary and the Agree button land in the first view", async () => {
    const { page, context } = await open({ ...IPHONE, viewport: { width: 390, height: 844 } }, "https://ovenlight.app/try", pool({ status: status(5) }));
    await page.locator("#get-box").waitFor();
    const bottom = await page.evaluate(() => document.querySelector("#get-box").getBoundingClientRect().bottom);
    assert.ok(bottom <= 844, `the button ends at ${bottom}px`);
    // The pill sits under the notes in the drawn phone, never over one.
    const overlap = await page.evaluate(() => {
      const pill = document.querySelector(".mock-pill").getBoundingClientRect();
      return [...document.querySelectorAll(".mock-note")].some((n) => n.getBoundingClientRect().bottom > pill.top);
    });
    assert.ok(!overlap);
    await context.close();
  });

  test("a saved link whose servers were all just opened in another browser says so, and hands out nothing", async () => {
    const until = new Date(Date.now() + 3600000).toISOString();
    const { page, context } = await open(IPHONE, "https://ovenlight.app/try#" + new URLSearchParams({ save: "s", until }), pool({ box: { status: 200, body: { status: "saved_elsewhere" } } }));
    await page.locator("#get-box").click();
    await page.locator("#saved-elsewhere").waitFor();
    assert.equal(await page.locator("#saved-elsewhere").textContent(), "This trial was already opened in another browser. Open the link in the first browser you used.");
    assert.ok(!(await visible(page, "#saved")), "the saved line goes");
    assert.ok(!(await visible(page, "#saved-gone")));
    assert.ok(!(await visible(page, "#fail-other")));
    assert.ok(!(await visible(page, "#got")));
    await context.close();
  });

  test("a saved link that ends at midnight names the day before it", async () => {
    const at = (days) => { const d = new Date(); d.setDate(d.getDate() + days); d.setHours(0, 0, 0, 0); return d; };
    const weekday = new Intl.DateTimeFormat("en-US", { weekday: "long" }).format(at(2));
    for (const [until, words] of [[at(1), "tonight at midnight"], [new Date(at(1).getTime() + 30000), "tonight at midnight"], [at(2), "tomorrow at midnight"], [at(3), weekday + " at midnight"]]) {
      const { page, context } = await open(IPHONE, "https://ovenlight.app/try#" + new URLSearchParams({ save: "s", until: until.toISOString() }), pool({}));
      await page.locator("#saved").waitFor();
      assert.equal(await page.locator("#saved").textContent(), `A trial is saved for you until ${words}.`);
      await context.close();
    }
  });

  test("the count shows only when 2 or fewer are left", async () => {
    for (const [left, shown] of [[3, false], [2, true], [1, true]]) {
      const { page, context } = await open(IPHONE, "https://ovenlight.app/try", pool({ status: status(left) }));
      await page.waitForTimeout(200);
      assert.equal(await visible(page, "#count"), shown, String(left));
      await context.close();
    }
  });

  test("a saved box's link past its time says so", async () => {
    const { page, context, seen } = await open(IPHONE, "https://ovenlight.app/try#save=old&until=" + encodeURIComponent(new Date(Date.now() - 60000).toISOString()), pool({}));
    await page.locator("#saved-gone").waitFor();
    assert.ok(!(await visible(page, "#saved")));
    await page.locator("#get-box").click();
    await page.locator("#got-ios").waitFor();
    assert.equal(seen.posts[0].body.save, undefined);
    await context.close();
  });

  test("a saved box's link on a computer or in an app's browser keeps its code in the address, with no QR code to drop it", async () => {
    const instagram = { ...IPHONE, userAgent: IPHONE.userAgent.replace("Safari/604.1", "Instagram 300.0.0 (iPhone15,2; iOS 18_1)") };
    const link = "https://ovenlight.app/try#" + new URLSearchParams({ save: "savecode123", until: new Date(Date.now() + 3600000).toISOString() });
    for (const [device, panel] of [[COMPUTER, "#computer"], [instagram, "#in-app-ios"]]) {
      const { page, context } = await open(device, link, pool({}));
      await page.locator(panel).waitFor();
      assert.equal(await page.evaluate(() => location.href), link, panel);
      assert.ok(await visible(page, "#saved"), panel);
      if (panel === "#computer") {
        assert.ok(await visible(page, "#computer-saved"));
        assert.ok(!(await visible(page, "#computer-qr")));
        assert.ok(!(await visible(page, "#computer-try")));
      }
      await context.close();
    }
    const { page, context } = await open(COMPUTER, "https://ovenlight.app/try", pool({}));
    await page.locator("#computer").waitFor();
    assert.ok(await visible(page, "#computer-qr"));
    assert.ok(!(await visible(page, "#computer-saved")));
    await context.close();
  });

  test("on a computer and in an app's browser, no box is handed out", async () => {
    const instagram = { ...IPHONE, userAgent: IPHONE.userAgent.replace("Safari/604.1", "Instagram 300.0.0 (iPhone15,2; iOS 18_1)") };
    const webview = { ...ANDROID, userAgent: ANDROID.userAgent.replace(")", "; wv)") };
    for (const [device, panel] of [[COMPUTER, "#computer"], [instagram, "#in-app-ios"], [webview, "#in-app-android"]]) {
      const { page, context, seen } = await open(device, "https://ovenlight.app/try", pool({}));
      await page.locator(panel).waitFor();
      await page.waitForTimeout(100);
      assert.ok(!(await visible(page, "#get-box")), panel);
      assert.ok(!seen.requests.some((u) => u.includes("challenges.cloudflare.com")), panel);
      assert.equal(seen.posts.length, 0, panel);
      await context.close();
    }
  });
});
