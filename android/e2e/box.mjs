// Pilot Light's mailbox as the connector's ledger records it, checked against the relay, for
// e2e.sh's pilotlight scenario (the iPhone e2e's box.mjs).
//
//   node box.mjs <ledger> <relay> find m|s [key ...]  the first manifest or starter sent, other than the keys given
//   node box.mjs <ledger> <relay> slot <key>          its kind, seq and when it was last sent, in Unix seconds
//   node box.mjs <ledger> <relay> sum <key>           the SHA-256 of the object the relay holds under it
//   node box.mjs <ledger> <relay> sealed <key> <re>   it and each body it names are on the relay, every body
//                                                     opens with the ledger's key to its SHA-256, nothing on
//                                                     the relay reads as the app, and some body matches <re>
import { readFileSync } from "node:fs";
import { createHash, webcrypto } from "node:crypto";

const [ledgerFile, relay, command, ...args] = process.argv.slice(2);
const ledger = JSON.parse(readFileSync(ledgerFile, "utf8"));
const slots = ledger.slots ?? {};
const sent = (key) => slots[key]?.sent !== undefined;
async function get(name) {
  // The relay serves box objects only to the User-Agent `Ovenlight`, as the phones send it.
  const response = await fetch(new URL(`v1/box/${name}`, relay), { headers: { "User-Agent": "Ovenlight" } });
  if (response.status !== 200) throw new Error(`${name}: HTTP ${response.status}`);
  return Buffer.from(await response.arrayBuffer());
}
// The page's own words, which only an opened body may hold.
const plainly = (bytes) => /Recipe Box|Soup at seven/.test(bytes.toString("latin1"));

if (command === "find") {
  // A slot's kind is set only when a manifest is written ahead of its PUT. `sent` alone is also
  // on a slot a ledger that started over keeps for a phone that registered before the
  // connector's first round, which holds no manifest yet.
  const key = Object.keys(slots).find((k) => k.startsWith(`${args[0]}/`) && sent(k) && slots[k].kind && !args.slice(1).includes(k));
  if (!key) process.exit(1);
  console.log(key);
} else if (command === "slot") {
  if (!sent(args[0])) process.exit(1);
  console.log(slots[args[0]].kind, slots[args[0]].seq, Math.floor(Date.parse(slots[args[0]].sent) / 1000));
} else if (command === "sum") {
  console.log(createHash("sha256").update(await get(args[0])).digest("hex"));
} else if (command === "sealed") {
  const [key, pattern] = args;
  if (!sent(key)) process.exit(1);
  if (plainly(await get(key))) throw new Error(`${key} reads as the app on the relay`);
  const plains = [];
  for (const hash of slots[key].bodies ?? []) {
    const chunk = ledger.bodies[hash];
    const sealed = await get(`c/${chunk.name}`);
    if (plainly(sealed)) throw new Error(`c/${chunk.name} reads as the app on the relay`);
    const aes = await webcrypto.subtle.importKey("raw", Buffer.from(chunk.key, "base64"), "AES-GCM", false, ["decrypt"]);
    const plain = Buffer.from(await webcrypto.subtle.decrypt({ name: "AES-GCM", iv: sealed.subarray(0, 12) }, aes, sealed.subarray(12)));
    if (createHash("sha256").update(plain).digest("hex") !== hash) throw new Error(`c/${chunk.name} isn't the body ${hash}`);
    plains.push(plain.toString());
  }
  const hit = plains.find((p) => new RegExp(pattern).test(p));
  if (!hit) process.exit(1);
  console.log(`${key}, ${slots[key].kind} at seq ${slots[key].seq}: ${plains.length} sealed bodies on the relay, one holding ${hit.match(new RegExp(pattern))[0]}`);
} else {
  throw new Error(`unknown command ${command}`);
}
