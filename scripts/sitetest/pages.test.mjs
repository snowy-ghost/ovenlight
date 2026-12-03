// The join page and the trial's /connect page in Playwright's own headless Chromium (never
// an installed Chrome). Every request a page makes is answered here with the site's files
// and the headers site/_headers gives them. Nothing reaches the network.
import { after, before, describe, test } from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { extname, join } from "node:path";
import { chromium, devices } from "playwright-core";

const ROOT = join(import.meta.dirname, "..", "..");
const SITE = join(ROOT, "site");
const IPHONE = devices["iPhone 15"];
const ANDROID = devices["Pixel 7"];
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

let browser;
let rules;
before(async () => {
  browser = await chromium.launch();
  rules = await headerRules();
});
after(async () => { await browser.close(); });

// A page on a fresh context, and every request it made.
async function open(device, url) {
  const context = await browser.newContext({ ...device });
  const seen = { requests: [] };
  context.on("request", (r) => seen.requests.push(r.url()));
  await context.route("**/*", async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    if (url.host !== "ovenlight.app") return route.abort();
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

  test("the headers docs/security.md's Check it yourself has curl show", () => {
    const policy = (path) => headersFor(rules, path)["Content-Security-Policy"].split("; ");
    for (const want of ["connect-src 'none'", "form-action 'none'"]) assert.ok(policy("/join").includes(want), want);
    assert.equal(headersFor(rules, "/join")["Referrer-Policy"], "no-referrer");
    for (const path of ["/", "/support", "/privacy"]) assert.ok(policy(path).includes("script-src 'none'"), path);
  });

  test("each page's meta policy is its header's, less frame-ancestors", async () => {
    for (const page of ["connect", "join", "404"]) {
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
    for (const [file, re] of [["Ovenlight/Sources/WebApp.swift", /static let boxConnectorURLPattern = #"(.+)"#/],
      ["android/app/src/main/kotlin/com/snowyghost/ovenlight/WebApp.kt", /val boxConnectorURL = Regex\("""(.+)"""\)/]]) {
      assert.equal(await pattern(file, re), site, file);
    }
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
    assert.deepEqual([...new Set(seen.requests)].sort(), ["https://ovenlight.app/connect", "https://ovenlight.app/connect.js", "https://ovenlight.app/favicon.svg"]);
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

  test("Trouble connecting? says Claude Free allows one custom connector", async () => {
    const { page, context } = await open(IPHONE, "https://ovenlight.app/connect#" + new URLSearchParams({ u: MCP, k: CODE }));
    assert.match(await page.locator("#trouble").textContent(), /Claude Free allows one custom connector, so remove any other in Claude first\./);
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

  test("Fix with Claude's message carries no tag characters, which never show", async () => {
    const tags = Array.from({ length: 2000 }, (_, i) => String.fromCodePoint(0xE0020 + (i % 0x60))).join("");
    const { page, context } = await open(IPHONE, "https://ovenlight.app/connect#fix=" + encodeURIComponent("Notes" + tags));
    const href = await page.locator("#open-claude").getAttribute("href");
    assert.equal(decodeURIComponent(href.split("?q=")[1]), "Read the Ovenlight guide first. My Ovenlight app Notes isn't working right. Run status and read the app's logs, then find the problem and fix it. Here's what I see: ");
    await context.close();
  });
});

describe("/join", () => {
  // An invite link is a credential, so this one is plainly fake.
  const fake = { v: "1", control: "https://control.example.invalid", key: "fake-key-not-real", owner: "Test Owner", app: "test-app",
    name: "Test App", invite: "fake-invite-not-real", host: "test-host", to: "Sam" };
  const fragment = "#" + new URLSearchParams(fake);
  const files = ["join", "join.js", "favicon.svg", "icon.svg", "images/app-store-badge-black.svg", "images/google-play-badge.png"].map((f) => "https://ovenlight.app/" + f);

  // Another app's WebView on Android, which puts "; wv)" in the user agent.
  const WEBVIEW = { ...ANDROID, userAgent: ANDROID.userAgent.replace("Pixel 7)", "Pixel 7; wv)").replace(") Chrome/", ") Version/4.0 Chrome/") };
  const intent = "intent://join" + fragment + "#Intent;scheme=ovenlight;package=com.snowyghost.ovenlight;end";

  test("Open in Ovenlight and Copy Invite show, and nothing leaves the page", async () => {
    for (const [device, href, copies, browser] of [[IPHONE, "https://open.ovenlight.app/join" + fragment, true, false],
      [ANDROID, intent, false, false], [WEBVIEW, intent, false, true]]) {
      const { page, context, seen } = await open(device, "https://ovenlight.app/join" + fragment);
      assert.equal(await page.locator("#title").textContent(), "Test Owner invited you to Test App");
      assert.ok(await visible(page, "#open"));
      assert.equal(await page.locator("#open").getAttribute("href"), href);
      assert.equal(await visible(page, "#copy"), copies);
      // Only in a WebView, which may ignore the intent: link, does the page say to open it in the browser.
      assert.equal(await visible(page, "#browser"), browser, device.userAgent);
      if (copies) await page.locator("#copy").click();
      // The policy refuses a fetch and a beacon, and the page's own requests are its files only.
      const fetched = await page.evaluate(async () => {
        navigator.sendBeacon("/x", "y");
        try { await fetch("/x"); return "fetch allowed"; } catch { return "fetch refused"; }
      });
      assert.equal(fetched, "fetch refused");
      await page.waitForTimeout(100);
      for (const r of seen.requests) assert.ok(files.includes(r), r);
      assert.deepEqual(await page.evaluate(() => [localStorage.length, sessionStorage.length, document.cookie]), [0, 0, ""]);
      await context.close();
    }
  });
});
