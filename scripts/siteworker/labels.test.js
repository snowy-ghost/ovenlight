// Run with: node --test scripts/siteworker/*.test.js
// The pages show a name from a link as the iPhone does: these are the cases of the iPhone's
// InviteLink.label tests (OvenlightTests/SharingTests.swift), run on join.js's and connect.js's label.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import vm from "node:vm";

const scalars = (text) => Array.from(text).length;
const characters = (text) => Array.from(new Intl.Segmenter().segment(text), (part) => part.segment);

for (const file of ["join.js", "connect.js"]) {
  const source = readFileSync(new URL(`../../site/${file}`, import.meta.url), "utf8");
  const body = /^ {2}function label\(text\) \{\n[\s\S]*?\n {2}\}$/m.exec(source)?.[0];
  const label = body && vm.runInNewContext(body + "; label");

  test(`${file}: labels are cleaned and bounded`, () => {
    assert.ok(label, "label is found");
    assert.equal(label("\nRi\u0007ley "), "Riley");
    assert.equal(label("x".repeat(100)).length, 64);
    assert.equal(label(""), "");
    assert.equal(label(null), "");
  });

  test(`${file}: labels keep the joiners emoji and scripts need`, () => {
    const family = "\u{1F468}\u{200D}\u{1F469}\u{200D}\u{1F467} Family";
    assert.equal(label(family), family);
    assert.equal(label("می\u{200C}خواهم"), "می\u{200C}خواهم", "Persian keeps its zero-width non-joiner");
    const england = "\u{1F3F4}\u{E0067}\u{E0062}\u{E0065}\u{E006E}\u{E0067}\u{E007F} Club";
    assert.equal(label(england), england);
    assert.equal(label("Bank\u{202E}nigoL\u{202C} \u{2066}Pay\u{2069}\u{200F}\u{200B}\u{FEFF}"), "BanknigoL Pay", "bidi controls and invisible characters go");
    assert.equal(characters(label(family.repeat(30))).length, 64, "counted as people see them");
    assert.equal(scalars(label("G" + "\u{301}".repeat(100_000) + "arden")), 16, "a character's marks are read only so far");
    assert.equal(label("G" + "\u{301}".repeat(1_000) + "arden"), "G" + "\u{301}".repeat(15), "each character keeps 16 scalars, and one cut ends the label");
    const joined = "\u{1F44D}" + "\u{301}".repeat(14) + "\u{200D}\u{1F44D}";
    const cut = label(joined + "\u{1F44D}".repeat(10));
    assert.ok(cut);
    assert.ok(characters(cut).every((character) => scalars(character) <= 16), "a cut character ending in a joiner took in the next");
  });

  test(`${file}: a label with no visible character is missing`, () => {
    for (const invisible of ["\u{3164}", "\u{2800}", "\u{115F}", "\u{FE0F}", "\u{200D}", "\u{E0067}\u{E007F}", "\u{200B} \u{3164}"]) {
      assert.equal(label(invisible), "", "no visible character: " + Array.from(invisible, (c) => c.codePointAt(0).toString(16)));
    }
  });

  test(`${file}: line and paragraph separators read as spaces`, () => {
    assert.equal(label("Sam\u{2028}Lee"), "Sam Lee");
    assert.equal(label("Book\u{2029}Club"), "Book Club");
    assert.equal(label("\u{2028}Sam\u{2029}Lee\u{2029}"), "Sam Lee", "trimmed at the ends");
  });
}
