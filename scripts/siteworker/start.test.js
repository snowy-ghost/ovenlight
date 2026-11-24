// Run with: node --test scripts/siteworker/*.test.js
// The setup page (/start) runs docs.js, for the Copy button on its prompt, and nothing else.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

const read = (path) => readFileSync(new URL(`../../${path}`, import.meta.url), "utf8");

test("start.html runs docs.js and nothing else", () => {
  const rule = /^\/start\n {2}Content-Security-Policy: (.*)$/m.exec(read("site/_headers"))?.[1];
  assert.ok(rule, "_headers has a /start rule");
  assert.match(rule, /script-src https:\/\/ovenlight\.app\/docs\.js;/);
  assert.match(rule, /connect-src 'none'/);
  const scripts = [...read("site/start.html").matchAll(/<script\b[^>]*>/g)].map((m) => m[0]);
  assert.deepEqual(scripts, ['<script src="/docs.js" defer>']);
});
