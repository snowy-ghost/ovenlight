// Run with: node --test scripts/siteworker/*.test.js
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import vm from "node:vm";

const source = readFileSync(new URL("../../site/join.js", import.meta.url), "utf8");
const invite = "#v=1&control=https%3A%2F%2Fa.ts.net&key=k&app=a&invite=i&host=h&to=Sam";

// Runs join.js on a fake page and returns its elements by id.
function page(hostname, userAgent) {
  const elements = {};
  const element = (id) => (elements[id] ??= { id, hidden: false, textContent: "", href: "#", addEventListener() {} });
  vm.runInNewContext(source, {
    URLSearchParams,
    document: { getElementById: element, title: "" },
    navigator: { userAgent, maxTouchPoints: 5 },
    location: { hostname, hash: invite },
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
