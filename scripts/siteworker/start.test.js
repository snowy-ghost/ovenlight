// Run with: node --test scripts/siteworker/*.test.js
// The setup page (/start) runs docs.js, for the Copy button on its prompt, and nothing else.
// Its prompt is the one docs/connector.md keeps, word for word, and so is docs/agent-setup.md's
// copy, which an agent shows the person when they didn't paste it.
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

const prompt = () => /### Let your coding agent do it\n[\s\S]*?```text\n([\s\S]*?)\n```/.exec(read("docs/connector.md"))?.[1];

test("start.html shows connector.md's setup prompt word for word", () => {
  const doc = prompt();
  assert.ok(doc, "connector.md has the prompt");
  const page = /<pre><code>([\s\S]*?)<\/code><\/pre>/.exec(read("site/start.html"))?.[1];
  assert.ok(page, "start.html has the prompt");
  const text = page.replaceAll("&lt;", "<").replaceAll("&gt;", ">").replaceAll("&amp;", "&");
  assert.equal(text, doc);
});

test("agent-setup.md shows connector.md's setup prompt word for word", () => {
  const doc = prompt();
  assert.ok(doc, "connector.md has the prompt");
  const page = /```text\n([\s\S]*?)\n```/.exec(read("docs/agent-setup.md"))?.[1];
  assert.ok(page, "agent-setup.md has the prompt");
  assert.equal(page, doc);
});
