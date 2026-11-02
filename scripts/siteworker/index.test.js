// Run with: node --test scripts/siteworker/index.test.js
import assert from "node:assert/strict";
import test from "node:test";
import worker from "./index.js";

const env = {
  ASSETS: { fetch: async (request) => new Response(`served ${new URL(request.url).pathname}`, { headers: { "Content-Type": "text/html" } }) },
};
const get = (url) => worker.fetch(new Request(url), env);

test("open.ovenlight.app redirects the docs to the same path on ovenlight.app", async () => {
  const response = await get("https://open.ovenlight.app/docs/protocol?x=1");
  assert.equal(response.status, 308);
  assert.equal(response.headers.get("Location"), "https://ovenlight.app/docs/protocol?x=1");
});

test("open.ovenlight.app redirects the home page and the other files too", async () => {
  for (const path of ["/", "/support", "/docs.js", "/robots.txt", "/images/launch-clip.mp4", "/.well-known"]) {
    const response = await get(`https://open.ovenlight.app${path}`);
    assert.equal(response.status, 308, path);
    assert.equal(response.headers.get("Location"), `https://ovenlight.app${path}`, path);
  }
});

test("open.ovenlight.app serves the join page and the association file, marked noindex", async () => {
  for (const path of ["/join", "/join.html", "/join.js", "/.well-known/apple-app-site-association"]) {
    const response = await get(`https://open.ovenlight.app${path}`);
    assert.equal(response.status, 200, path);
    assert.equal(await response.text(), `served ${path}`);
    assert.equal(response.headers.get("X-Robots-Tag"), "noindex", path);
  }
});

test("ovenlight.app serves every page as it was, indexable", async () => {
  for (const path of ["/", "/docs/protocol", "/join", "/.well-known/apple-app-site-association"]) {
    const response = await get(`https://ovenlight.app${path}`);
    assert.equal(response.status, 200, path);
    assert.equal(response.headers.get("X-Robots-Tag"), null, path);
  }
});
