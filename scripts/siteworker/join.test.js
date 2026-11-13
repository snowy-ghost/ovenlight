// Run with: node --test scripts/siteworker/*.test.js
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import vm from "node:vm";

const source = readFileSync(new URL("../../site/join.js", import.meta.url), "utf8");
const invite = "#v=1&control=https%3A%2F%2Fa.ts.net&key=k&app=a&invite=i&host=h&to=Sam";

// Runs join.js on a fake page and returns its elements by id.
function page(hostname, userAgent, hash = invite) {
  const elements = { about: { id: "about", hidden: false, textContent: "Ovenlight opens apps friends run on their own computers." } };
  const element = (id) => (elements[id] ??= { id, hidden: false, textContent: "", href: "#", addEventListener() {} });
  vm.runInNewContext(source, {
    URLSearchParams,
    document: { getElementById: element, title: "" },
    navigator: { userAgent, maxTouchPoints: 5 },
    location: { hostname, hash },
    window: { addEventListener() {} },
  });
  return element;
}

const iPhone = "Mozilla/5.0 (iPhone; CPU iPhone OS 26_5 like Mac OS X)";

test("on ovenlight.app an iPhone gets Open in Ovenlight, linked to open.ovenlight.app", () => {
  const el = page("ovenlight.app", iPhone);
  assert.equal(el("open").hidden, false);
  assert.match(el("open").href, /^https:\/\/open\.ovenlight\.app\/join#/);
  assert.equal(el("have").hidden, false);
  assert.equal(el("copy").hidden, false);
});

test("on open.ovenlight.app an iPhone gets the app and Copy Invite, without Open in Ovenlight or its question", () => {
  const el = page("open.ovenlight.app", iPhone);
  assert.equal(el("open").hidden, true);
  assert.equal(el("have").hidden, true);
  assert.equal(el("copy").hidden, false);
  assert.equal(el("ask").hidden, false);
  assert.equal(el("invite").hidden, false);
});

test("on open.ovenlight.app an Android phone gets Open in Ovenlight with its question", () => {
  const el = page("open.ovenlight.app", "Mozilla/5.0 (Linux; Android 15; Pixel 9)");
  assert.equal(el("open").hidden, false);
  assert.equal(el("have").hidden, false);
});

test("a name with no visible character is missing, so Someone, the slug or no name stands in", () => {
  const blank = "#app=echo-board&control=c&host=h&invite=i&key=k&name=%E2%A0%80&owner=%E3%85%A4&to=%E3%85%A4&v=1";
  const el = page("ovenlight.app", iPhone, blank);
  assert.equal(el("title").textContent, "Someone invited you to echo-board");
  assert.equal(el("for").hidden, true);
  const named = page("ovenlight.app", iPhone, "#app=echo-board&control=c&host=h&invite=i&key=k&name=Echo+Board&owner=%0ARi%07ley+&to=Sam+Lee&v=1");
  assert.equal(named("title").textContent, "Riley invited you to Echo Board");
  assert.equal(named("for").textContent, "This invite is for Sam Lee.");
});

test("a trial's link says the app runs on a 7-day trial server, and others keep the usual line", () => {
  const trial = "#app=notes&control=https%3A%2F%2Fa.ts.net&host=h&invite=i&key=k&name=Notes&owner=Riley&to=Kim&trial=1&v=1";
  assert.equal(page("ovenlight.app", iPhone, trial)("about").textContent,
    "Notes runs on a 7-day trial server. Ovenlight opens it full screen on your phone, behind its lock. There's no account to create.");
  assert.equal(page("ovenlight.app", iPhone)("about").textContent, "Ovenlight opens apps friends run on their own computers.");
  const group = "#app=a&control=c&group=1&host=h&invite=i&key=k&name=Notes&owner=Riley&trial=1&v=2";
  assert.equal(page("ovenlight.app", iPhone, group)("about").textContent, "Ovenlight opens apps friends run on their own computers.");
});
