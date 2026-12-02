// Deploy SkyItems (ERC-1155) + a new SkyGear2 + Aotv2 + SkyWord3, copy bags from the live
// SkyWord2, mint unique bag items as SkyGear tokens, mint ordinary stacks as ERC-1155, and
// recover locked Voidstep Blades that are owned but missing from a bag slot.
// The live SkyWord2 / Aotv2 / SkyGear2 are not proxies; methods cannot be added there, and
// setHold is already burned. A companion cannot write another contract's bag storage.
//
// Does not import stale SkyHold2 bags or the five leftover locked SkyGear2 tools (pre-wordMode).
// Never prints a private key. Keys stay in server/plugins/SomniaSkyblock/secrets.yml.
//   ROOT=/opt/catharsis node deploy-items.js snapshot
//   ROOT=/opt/catharsis node deploy-items.js deploy
//   ROOT=/opt/catharsis node deploy-items.js migrate
//   ROOT=/opt/catharsis node deploy-items.js verify
//   ROOT=/opt/catharsis node deploy-items.js close
//
// Snapshot while Paper is stopped so no bag write can land after the copy. Do not point the plugin
// at the new addresses until verify has passed for every snapped wallet, blade, gear token and 1155 balance.
"use strict";

const fs = require("fs");
const path = require("path");
const { ethers } = require("ethers");

const ROOT = process.env.ROOT || "/opt/catharsis";
const RPC = process.env.RPC || "https://api.infra.testnet.somnia.network";
const CHAIN = Number(process.env.CHAIN || 50312);
const EXPL = process.env.EXPL || "https://explorer.testnet.somnia.network/api/v2";
const SECRETS = path.join(ROOT, "server/plugins/SomniaSkyblock/secrets.yml");
const CONFIG = path.join(ROOT, "server/plugins/SomniaSkyblock/config.yml");
const PLAYERS = path.join(ROOT, "server/plugins/SomniaSkyblock/players");
const OUT = path.join(ROOT, "tmp/word-items");
const STATE = path.join(OUT, "deploy.json");
const SNAP = path.join(OUT, "snapshot.json");
const ARTIFACT = path.join(__dirname, "word-items.artifact.json");
const UNIQUE = path.join(__dirname, "unique-item-ids.json");
const STAR = 8;
const BAG = 41;
const fee = { maxFeePerGas: ethers.parseUnits("10", "gwei"), maxPriorityFeePerGas: ethers.parseUnits("1", "gwei") };
const provider = new ethers.JsonRpcProvider(RPC, CHAIN, { staticNetwork: true });
const say = (l) => process.stdout.write(l + "\n");
const blame = (e) => String((e && (e.shortMessage || e.reason || e.message)) || "failed").replace(/0x[0-9a-fA-F]{64}/g, "0x…").slice(0, 400);

function secret(name) {
  const m = fs.readFileSync(SECRETS, "utf8").match(new RegExp("^" + name + ":\\s*['\"]?(?:0x)?([0-9a-fA-F]{64})['\"]?", "m"));
  return m ? "0x" + m[1] : null;
}
function adminWallet() {
  const k = secret("admin-key");
  if (!k) throw new Error("admin-key missing in secrets.yml");
  return new ethers.NonceManager(new ethers.Wallet(k, provider));
}
function cfgAddr(key) {
  const m = fs.readFileSync(CONFIG, "utf8").match(new RegExp("^\\s*" + key + ":\\s*['\"]?(0x[0-9a-fA-F]{40})['\"]?", "m"));
  return m ? m[1] : "";
}
function state() { return fs.existsSync(STATE) ? JSON.parse(fs.readFileSync(STATE, "utf8")) : {}; }
function save(s) {
  fs.mkdirSync(OUT, { recursive: true });
  fs.writeFileSync(STATE, JSON.stringify(s, null, 2));
}
function artifact() { return JSON.parse(fs.readFileSync(ARTIFACT, "utf8")); }
function uniqueMap() { return JSON.parse(fs.readFileSync(UNIQUE, "utf8")); }

function loadAbi(name) {
  const candidates = [
    ARTIFACT,
    path.join(__dirname, "word-packed.artifact.json"),
    path.join(ROOT, "tmp/word-packed/word-packed.artifact.json"),
    path.join(__dirname, "../../contracts", name + ".abi.json"),
  ];
  for (const p of candidates) {
    if (!fs.existsSync(p)) continue;
    const raw = JSON.parse(fs.readFileSync(p, "utf8"));
    if (Array.isArray(raw)) return raw;
    if (raw[name] && raw[name].abi) return raw[name].abi;
  }
  throw new Error("abi not found for " + name);
}

async function send(contract, fn, args, label) {
  const tx = await contract[fn](...args, fee);
  const rec = await tx.wait();
  if (rec.status !== 1) throw new Error(label + " reverted");
  say(label + " " + rec.hash);
  return rec;
}

function oldContracts() {
  return {
    word: cfgAddr("word-contract") || "0x20261776b2b14b5eB5a86575fF2E6dfACf28C802",
    aotv: cfgAddr("aotv-contract") || "0x6dcD80C50dB0Ad9C52b674Ab37322B6032F66153",
    gear: cfgAddr("gear-contract") || "0x67e01A054Dbe23d45695F737a77768d4a842c4b0",
  };
}

function walletsFromProfiles() {
  const out = new Set();
  if (!fs.existsSync(PLAYERS)) return out;
  for (const name of fs.readdirSync(PLAYERS)) {
    if (!name.endsWith(".yml") && !name.endsWith(".yaml")) continue;
    const text = fs.readFileSync(path.join(PLAYERS, name), "utf8");
    const m = text.match(/^\s*wallet:\s*['\"]?(0x[0-9a-fA-F]{40})['\"]?/m);
    if (m) out.add(m[1].toLowerCase());
  }
  return out;
}

async function walletsFromExplorer(word) {
  const out = new Set();
  let url = EXPL + "/addresses/" + word + "/transactions";
  let nxt = null;
  let pages = 0;
  while (pages < 500) {
    const u = nxt ? url + "?" + new URLSearchParams(nxt).toString() : url;
    const res = await fetch(u, { headers: { accept: "application/json", "user-agent": "catharsis-word-items" } });
    if (!res.ok) throw new Error("explorer " + res.status);
    const data = await res.json();
    const items = data.items || [];
    pages++;
    for (const it of items) {
      const h = (it.from && it.from.hash) || "";
      if (/^0x[0-9a-fA-F]{40}$/.test(h)) out.add(h.toLowerCase());
    }
    process.stdout.write("\rexplorer page " + pages + " senders " + out.size + "   ");
    nxt = data.next_page_params;
    if (!nxt || !items.length) break;
  }
  process.stdout.write("\n");
  return out;
}

function decodeWord(word) {
  const w = BigInt(word);
  return {
    item: Number(w & 0xffffffffn),
    count: Number((w >> 32n) & 0xffffn),
    col: (w >> 64n) & ((1n << 160n) - 1n),
    serial: Number((w >> 224n) & 0xffffffffn),
  };
}

function stackWord(item, count) {
  return (BigInt(item) | (BigInt(count) << 32n)).toString();
}

function nftWord(collection, item, serial) {
  return (
    BigInt(item) |
    (1n << 32n) |
    (BigInt(collection) << 64n) |
    (BigInt(serial) << 224n)
  ).toString();
}

function keyLabel(key) {
  const texture = String(key || "").includes(":") ? String(key).split(":").pop() : String(key || "");
  const label = texture
    .split("_")
    .filter(Boolean)
    .map((w) => w.charAt(0).toUpperCase() + w.slice(1))
    .join(" ") || "Item";
  return { key: texture, label };
}

function firstEmpty(words) {
  for (let i = 0; i < BAG; i++) {
    if (i === STAR) continue;
    if (!words[i] || words[i] === "0") return i;
  }
  return -1;
}

async function snapshot() {
  fs.mkdirSync(OUT, { recursive: true });
  const old = oldContracts();
  const uniques = uniqueMap();
  const word = new ethers.Contract(old.word, loadAbi("SkyWord2"), provider);
  const aotv = new ethers.Contract(old.aotv, loadAbi("Aotv2"), provider);
  const wallets = new Set([
    ...walletsFromProfiles(),
    "0x9ebd5ed2bd30f943ff9ffee6443a4963aad966d6",
  ]);
  for (const seed of ["word-packed-senders.txt", "word-items-senders.txt"]) {
    const p = path.join(__dirname, seed);
    if (!fs.existsSync(p)) continue;
    for (const line of fs.readFileSync(p, "utf8").split(/\r?\n/)) {
      const w = line.trim().toLowerCase();
      if (/^0x[0-9a-f]{40}$/.test(w)) wallets.add(w);
    }
  }
  say("profile wallets " + wallets.size);
  const fromChain = await walletsFromExplorer(old.word);
  say("explorer senders " + fromChain.size);
  for (const w of fromChain) wallets.add(w);
  const bags = [];
  const classified = { unique: 0, fungible: 0, blades: 0, empty: 0 };
  for (const w of [...wallets].sort()) {
    const words = (await word.wordsOf(w)).map((x) => x.toString());
    const combat = (await word.combat(w)).toString();
    const kinds = [];
    for (let i = 0; i < words.length; i++) {
      if (words[i] === "0") continue;
      const d = decodeWord(words[i]);
      if (d.col !== 0n) {
        kinds.push({ slot: i, kind: "blade", item: d.item, count: d.count, serial: d.serial });
        classified.blades++;
      } else if (uniques[String(d.item)]) {
        kinds.push({ slot: i, kind: "unique", item: d.item, key: uniques[String(d.item)], count: d.count });
        classified.unique++;
      } else {
        kinds.push({ slot: i, kind: "fungible", item: d.item, count: d.count });
        classified.fungible++;
      }
    }
    const filled = kinds.length;
    if (filled === 0) classified.empty++;
    bags.push({ wallet: w, words, combat, filled, kinds });
    say("bag " + w + " filled " + filled + " unique " + kinds.filter((k) => k.kind === "unique").length + " stacks " + kinds.filter((k) => k.kind === "fungible").length + " blades " + kinds.filter((k) => k.kind === "blade").length);
  }
  const nextId = Number(await aotv.nextId());
  const blades = [];
  const placed = new Set();
  for (const bag of bags) {
    for (const k of bag.kinds) {
      if (k.kind === "blade") placed.add(bag.wallet.toLowerCase() + "#" + k.serial);
    }
  }
  const orphans = [];
  for (let id = 1; id < nextId; id++) {
    const owner = await aotv.ownerOf(id);
    const locked = await aotv.locked(id);
    const inBag = placed.has(owner.toLowerCase() + "#" + id);
    blades.push({ id, owner, locked, inBag });
    if (locked && !inBag) orphans.push({ id, owner });
    say("blade #" + id + " " + owner + " locked=" + locked + " inBag=" + inBag);
  }
  const snap = {
    at: new Date().toISOString(),
    old,
    cobble: (await word.cobble()).toString(),
    signer: await word.signer(),
    keys: await word.keys(),
    classified,
    bags,
    blades,
    orphans,
  };
  fs.writeFileSync(SNAP, JSON.stringify(snap, null, 2));
  say("snapshot " + SNAP + " wallets " + bags.length + " blades " + blades.length + " orphans " + orphans.length);
  say("classified unique-slots " + classified.unique + " fungible-slots " + classified.fungible + " blade-slots " + classified.blades);
}

async function deploy() {
  if (!fs.existsSync(SNAP)) throw new Error("run snapshot first");
  const snap = JSON.parse(fs.readFileSync(SNAP, "utf8"));
  const s = state();
  s.deployed = s.deployed || {};
  const art = artifact();
  const admin = adminWallet();
  const from = await admin.getAddress();
  say("admin " + from);
  const steps = [
    ["SkyItems", () => new ethers.ContractFactory(art.SkyItems.abi, art.SkyItems.bytecode, admin).deploy(fee)],
    ["SkyGear2", () => new ethers.ContractFactory(art.SkyGear2.abi, art.SkyGear2.bytecode, admin).deploy(fee)],
    ["Aotv2", () => new ethers.ContractFactory(art.Aotv2.abi, art.Aotv2.bytecode, admin).deploy(fee)],
  ];
  for (const [name, make] of steps) {
    if (s.deployed[name]) {
      say(name + " already " + s.deployed[name]);
      continue;
    }
    const c = await make();
    await c.waitForDeployment();
    s.deployed[name] = await c.getAddress();
    s[name + "Tx"] = c.deploymentTransaction().hash;
    save(s);
    say(name + " " + s.deployed[name] + " tx " + s[name + "Tx"]);
  }
  if (!s.deployed.SkyWord3) {
    const f = new ethers.ContractFactory(art.SkyWord3.abi, art.SkyWord3.bytecode, admin);
    const c = await f.deploy(
      s.deployed.Aotv2,
      s.deployed.SkyGear2,
      s.deployed.SkyItems,
      BigInt(snap.cobble),
      snap.signer,
      snap.keys,
      fee
    );
    await c.waitForDeployment();
    s.deployed.SkyWord3 = await c.getAddress();
    s.SkyWord3Tx = c.deploymentTransaction().hash;
    save(s);
    say("SkyWord3 " + s.deployed.SkyWord3 + " tx " + s.SkyWord3Tx);
  } else {
    say("SkyWord3 already " + s.deployed.SkyWord3);
  }
  s.old = snap.old;
  save(s);
}

function plan(snap, s) {
  const uniques = uniqueMap();
  const oldA = BigInt(snap.old.aotv);
  const newA = s.deployed.Aotv2;
  const gearA = s.deployed.SkyGear2;
  const bags = [];
  const gearMints = [];
  const itemMints = []; // {player, id, amount}
  let nextGear = 1;
  const orphanPlaced = [];
  const usedOrphans = new Set();

  for (const bag of snap.bags) {
    const words = bag.words.slice();
    const items = new Map();
    for (let i = 0; i < words.length; i++) {
      if (words[i] === "0") continue;
      const d = decodeWord(words[i]);
      if (d.col !== 0n) {
        if (d.col !== oldA) throw new Error("unexpected collection in " + bag.wallet + " slot " + i);
        words[i] = nftWord(newA, d.item, d.serial);
        continue;
      }
      if (uniques[String(d.item)]) {
        if (d.count !== 1) throw new Error("unique item count " + d.count + " in " + bag.wallet + " slot " + i + "; abort rather than mint one NFT for a stack");
        const key = uniques[String(d.item)];
        const { key: texture, label } = keyLabel(key);
        const serial = nextGear++;
        gearMints.push({ id: serial, to: bag.wallet, item: d.item, key: texture, label });
        words[i] = nftWord(gearA, d.item, serial);
        continue;
      }
      items.set(d.item, (items.get(d.item) || 0) + d.count);
    }
    for (const [item, amount] of items) {
      itemMints.push({ player: bag.wallet, id: item, amount });
    }
    bags.push({ wallet: bag.wallet, words, combat: bag.combat, items: Object.fromEntries([...items].map(([k, v]) => [String(k), v])) });
  }

  for (const o of snap.orphans || []) {
    const bag = bags.find((b) => b.wallet.toLowerCase() === o.owner.toLowerCase());
    if (!bag) throw new Error("orphan blade #" + o.id + " owner " + o.owner + " has no snapped bag");
    const slot = firstEmpty(bag.words);
    if (slot < 0) throw new Error("no empty slot to restore orphan blade #" + o.id + " for " + o.owner);
    bag.words[slot] = nftWord(newA, 0, o.id);
    orphanPlaced.push({ id: o.id, owner: o.owner, slot });
    usedOrphans.add(o.id);
    say("plan restore blade #" + o.id + " to " + o.owner + " slot " + slot);
  }
  return { bags, gearMints, itemMints, nextGear, orphanPlaced };
}

async function migrate() {
  const snap = JSON.parse(fs.readFileSync(SNAP, "utf8"));
  const s = state();
  if (!s.deployed || !s.deployed.SkyWord3 || !s.deployed.Aotv2 || !s.deployed.SkyItems || !s.deployed.SkyGear2) {
    throw new Error("run deploy first");
  }
  for (const t of snap.blades) {
    if (!t.locked) throw new Error("blade #" + t.id + " is unlocked; migrateMint would lock it. Abort.");
  }
  const planned = plan(snap, s);
  s.plan = {
    gearMints: planned.gearMints.length,
    itemMints: planned.itemMints.length,
    orphanPlaced: planned.orphanPlaced,
    nextGear: planned.nextGear,
  };
  save(s);
  const admin = adminWallet();
  const items = new ethers.Contract(s.deployed.SkyItems, loadAbi("SkyItems"), admin);
  const gears = new ethers.Contract(s.deployed.SkyGear2, loadAbi("SkyGear2"), admin);
  const aotv = new ethers.Contract(s.deployed.Aotv2, loadAbi("Aotv2"), admin);
  const word = new ethers.Contract(s.deployed.SkyWord3, loadAbi("SkyWord3"), admin);
  const done = (k) => !!(s.done && s.done[k]);
  const mark = (k) => { s.done = s.done || {}; s.done[k] = true; save(s); };

  for (const g of planned.gearMints) {
    const key = "gear" + g.id;
    if (done(key)) continue;
    await send(gears, "migrateMint", [g.id, ethers.getAddress(g.to), g.item, 0, g.key, g.label, "", ""], "gear #" + g.id + " " + g.key + " -> " + g.to);
    mark(key);
  }
  for (const it of planned.itemMints) {
    const key = "item" + it.player + ":" + it.id;
    if (done(key)) continue;
    await send(items, "migrateMint", [ethers.getAddress(it.player), it.id, it.amount], "1155 " + it.id + " x" + it.amount + " -> " + it.player);
    mark(key);
  }
  for (const t of snap.blades) {
    const key = "blade" + t.id;
    if (done(key)) continue;
    await send(aotv, "migrateMint", [t.owner, t.id], "blade #" + t.id + " -> " + t.owner);
    mark(key);
  }
  if (!done("itemsHold")) {
    await send(items, "setHold", [s.deployed.SkyWord3], "items hold = SkyWord3");
    mark("itemsHold");
  }
  if (!done("gearHold")) {
    await send(gears, "setHold", [s.deployed.SkyWord3], "gear hold = SkyWord3");
    mark("gearHold");
  }
  if (!done("aotvHold")) {
    await send(aotv, "setHold", [s.deployed.SkyWord3], "blade hold = SkyWord3");
    mark("aotvHold");
  }
  for (const bag of planned.bags) {
    const key = "word" + bag.wallet;
    if (done(key)) continue;
    const slots = [];
    const vals = [];
    for (let i = 0; i < bag.words.length; i++) {
      if (bag.words[i] === "0") continue;
      slots.push(i);
      vals.push(bag.words[i]);
    }
    if (slots.length === 0 && bag.combat === "0") {
      mark(key);
      continue;
    }
    await send(word, "migrate", [ethers.getAddress(bag.wallet), slots, vals, BigInt(bag.combat)], "bag " + bag.wallet + " slots " + slots.length);
    mark(key);
  }
  say("migrate finished gear " + planned.gearMints.length + " stacks " + planned.itemMints.length + " orphans restored " + planned.orphanPlaced.length);
}

async function verify() {
  const snap = JSON.parse(fs.readFileSync(SNAP, "utf8"));
  const s = state();
  const planned = plan(snap, s);
  const word = new ethers.Contract(s.deployed.SkyWord3, loadAbi("SkyWord3"), provider);
  const aotv = new ethers.Contract(s.deployed.Aotv2, loadAbi("Aotv2"), provider);
  const gears = new ethers.Contract(s.deployed.SkyGear2, loadAbi("SkyGear2"), provider);
  const items = new ethers.Contract(s.deployed.SkyItems, loadAbi("SkyItems"), provider);
  let ok = true;
  const check = (cond, msg) => { if (!cond) { say("FAIL " + msg); ok = false; } else say("ok " + msg); };

  for (const t of snap.blades) {
    check((await aotv.ownerOf(t.id)).toLowerCase() === t.owner.toLowerCase() && (await aotv.locked(t.id)) === true, "blade #" + t.id);
  }
  check(Number(await aotv.nextId()) === snap.blades.length + 1, "aotv nextId");
  check((await aotv.hold()).toLowerCase() === s.deployed.SkyWord3.toLowerCase(), "aotv hold");
  check((await gears.hold()).toLowerCase() === s.deployed.SkyWord3.toLowerCase(), "gear hold");
  check((await items.hold()).toLowerCase() === s.deployed.SkyWord3.toLowerCase(), "items hold");
  check(Number(await gears.nextId()) === planned.nextGear, "gear nextId");

  for (const g of planned.gearMints) {
    check((await gears.ownerOf(g.id)).toLowerCase() === g.to.toLowerCase() && (await gears.locked(g.id)) === true, "gear #" + g.id);
    check(Number(await gears.itemOf(g.id)) === g.item, "gear #" + g.id + " item");
  }
  for (const bag of planned.bags) {
    const have = (await word.wordsOf(bag.wallet)).map((x) => BigInt(x).toString());
    const want = bag.words.map((w) => BigInt(w).toString());
    check(have.join(",") === want.join(","), "bag " + bag.wallet);
    check((await word.combat(bag.wallet)).toString() === bag.combat, "combat " + bag.wallet);
    for (const [id, amount] of Object.entries(bag.items)) {
      const bal = await items.balanceOf(bag.wallet, id);
      const locked = await items.lockedOf(bag.wallet, id);
      check(bal === BigInt(amount) && locked === BigInt(amount), "1155 " + id + " " + bag.wallet + " " + amount);
    }
  }
  if (!ok) throw new Error("verify failed; do not switch the plugin");
  say("verify passed");
}

async function close() {
  const s = state();
  const admin = adminWallet();
  const word = new ethers.Contract(s.deployed.SkyWord3, loadAbi("SkyWord3"), admin);
  if (await word.migrating()) {
    await send(word, "closeMigration", [], "closeMigration");
  } else {
    say("already closed");
  }
}

const cmd = process.argv[2];
const run = { snapshot, deploy, migrate, verify, close };
if (!run[cmd]) {
  say("usage: snapshot|deploy|migrate|verify|close");
  process.exit(1);
}
run[cmd]().catch((e) => { say(blame(e)); process.exit(1); });
