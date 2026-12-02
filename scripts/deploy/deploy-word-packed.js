// Deploy a new SkyWord2 (with writePacked) + Aotv2, copy bags/blades from the live pair, then close migration.
// The live SkyWord2 is not a proxy; a function cannot be added at the old address. Aotv2.hold is already
// fixed to that address, so blades move to a new Aotv2 with the same serials and bag words are rewritten.
//
// Never prints a private key. Keys stay in server/plugins/SomniaSkyblock/secrets.yml.
//   ROOT=/opt/catharsis node deploy-word-packed.js snapshot
//   ROOT=/opt/catharsis node deploy-word-packed.js deploy
//   ROOT=/opt/catharsis node deploy-word-packed.js migrate
//   ROOT=/opt/catharsis node deploy-word-packed.js verify
//   ROOT=/opt/catharsis node deploy-word-packed.js close
//
// Snapshot while Paper is stopped so no bag write can land after the copy. Do not point the plugin
// at the new addresses until verify has passed for every snapped wallet and blade.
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
const OUT = path.join(ROOT, "tmp/word-packed");
const STATE = path.join(OUT, "deploy.json");
const SNAP = path.join(OUT, "snapshot.json");
const ARTIFACT = path.join(__dirname, "word-packed.artifact.json");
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

function loadAbi(name) {
  if (fs.existsSync(ARTIFACT)) {
    const a = artifact();
    if (a[name] && a[name].abi) return a[name].abi;
  }
  const p = path.join(__dirname, "../../contracts", name + ".abi.json");
  return JSON.parse(fs.readFileSync(p, "utf8"));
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
    word: cfgAddr("word-contract") || "0x4611a06Fc96f7dF31D5363c1Cb6D300FA691D405",
    aotv: cfgAddr("aotv-contract") || "0x248a3A61F1227774D4fCeA15e1725CA95dAbF632",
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
    const res = await fetch(u, { headers: { accept: "application/json", "user-agent": "catharsis-word-packed" } });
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

async function snapshot() {
  fs.mkdirSync(OUT, { recursive: true });
  const old = oldContracts();
  const word = new ethers.Contract(old.word, loadAbi("SkyWord2"), provider);
  const aotv = new ethers.Contract(old.aotv, loadAbi("Aotv2"), provider);
  const wallets = new Set([
    ...walletsFromProfiles(),
    "0x9ebd5ed2bd30f943ff9ffee6443a4963aad966d6",
  ]);
  const seed = path.join(__dirname, "word-packed-senders.txt");
  if (fs.existsSync(seed)) {
    for (const line of fs.readFileSync(seed, "utf8").split(/\r?\n/)) {
      const w = line.trim().toLowerCase();
      if (/^0x[0-9a-f]{40}$/.test(w)) wallets.add(w);
    }
  }
  say("profile wallets " + wallets.size);
  const fromChain = await walletsFromExplorer(old.word);
  say("explorer senders " + fromChain.size);
  for (const w of fromChain) wallets.add(w);
  const bags = [];
  for (const w of [...wallets].sort()) {
    const words = (await word.wordsOf(w)).map((x) => x.toString());
    const combat = (await word.combat(w)).toString();
    const filled = words.filter((x) => x !== "0").length;
    bags.push({ wallet: w, words, combat, filled });
    say("bag " + w + " filled " + filled + " combat " + combat);
  }
  const nextId = Number(await aotv.nextId());
  const blades = [];
  for (let id = 1; id < nextId; id++) {
    const owner = await aotv.ownerOf(id);
    const locked = await aotv.locked(id);
    blades.push({ id, owner, locked });
    say("blade #" + id + " " + owner + " locked=" + locked);
  }
  const snap = {
    at: new Date().toISOString(),
    old,
    cobble: (await word.cobble()).toString(),
    signer: await word.signer(),
    keys: await word.keys(),
    bags,
    blades,
  };
  fs.writeFileSync(SNAP, JSON.stringify(snap, null, 2));
  say("snapshot " + SNAP + " wallets " + bags.length + " blades " + blades.length);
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
  if (!s.deployed.Aotv2) {
    const f = new ethers.ContractFactory(art.Aotv2.abi, art.Aotv2.bytecode, admin);
    const c = await f.deploy(fee);
    await c.waitForDeployment();
    s.deployed.Aotv2 = await c.getAddress();
    s.aotvTx = c.deploymentTransaction().hash;
    save(s);
    say("Aotv2 " + s.deployed.Aotv2 + " tx " + s.aotvTx);
  } else {
    say("Aotv2 already " + s.deployed.Aotv2);
  }
  if (!s.deployed.SkyWord2) {
    const f = new ethers.ContractFactory(art.SkyWord2.abi, art.SkyWord2.bytecode, admin);
    const c = await f.deploy(s.deployed.Aotv2, BigInt(snap.cobble), snap.signer, snap.keys, fee);
    await c.waitForDeployment();
    s.deployed.SkyWord2 = await c.getAddress();
    s.wordTx = c.deploymentTransaction().hash;
    save(s);
    say("SkyWord2 " + s.deployed.SkyWord2 + " tx " + s.wordTx);
  } else {
    say("SkyWord2 already " + s.deployed.SkyWord2);
  }
  s.old = snap.old;
  save(s);
}

function swapAotv(word, oldA, newA) {
  const w = BigInt(word);
  const mask = (1n << 160n) - 1n;
  const col = (w >> 64n) & mask;
  if (col === 0n) return w;
  if (col !== BigInt(oldA)) throw new Error("unexpected collection in word " + word);
  return (w & ~(mask << 64n)) | (BigInt(newA) << 64n);
}

async function migrate() {
  const snap = JSON.parse(fs.readFileSync(SNAP, "utf8"));
  const s = state();
  if (!s.deployed || !s.deployed.SkyWord2 || !s.deployed.Aotv2) throw new Error("run deploy first");
  const admin = adminWallet();
  const aotv = new ethers.Contract(s.deployed.Aotv2, loadAbi("Aotv2"), admin);
  const word = new ethers.Contract(s.deployed.SkyWord2, loadAbi("SkyWord2"), admin);
  const done = (k) => !!(s.done && s.done[k]);
  const mark = (k) => { s.done = s.done || {}; s.done[k] = true; save(s); };
  for (const t of snap.blades) {
    const key = "blade" + t.id;
    if (done(key)) continue;
    if (!t.locked) throw new Error("blade #" + t.id + " is unlocked; migrateMint would lock it. Abort.");
    await send(aotv, "migrateMint", [t.owner, t.id], "blade #" + t.id + " -> " + t.owner);
    mark(key);
  }
  if (!done("aotvHold")) {
    await send(aotv, "setHold", [s.deployed.SkyWord2], "blade hold = new SkyWord2");
    mark("aotvHold");
  }
  const oldA = snap.old.aotv;
  const newA = s.deployed.Aotv2;
  for (const bag of snap.bags) {
    const key = "word" + bag.wallet;
    if (done(key)) continue;
    const slots = [];
    const vals = [];
    for (let i = 0; i < bag.words.length; i++) {
      if (bag.words[i] === "0") continue;
      slots.push(i);
      vals.push(swapAotv(bag.words[i], oldA, newA));
    }
    if (slots.length === 0 && bag.combat === "0") {
      mark(key);
      continue;
    }
    await send(word, "migrate", [ethers.getAddress(bag.wallet), slots, vals, BigInt(bag.combat)], "bag " + bag.wallet + " slots " + slots.length);
    mark(key);
  }
  say("migrate finished");
}

async function verify() {
  const snap = JSON.parse(fs.readFileSync(SNAP, "utf8"));
  const s = state();
  const word = new ethers.Contract(s.deployed.SkyWord2, loadAbi("SkyWord2"), provider);
  const aotv = new ethers.Contract(s.deployed.Aotv2, loadAbi("Aotv2"), provider);
  const oldA = BigInt(snap.old.aotv);
  const newA = BigInt(s.deployed.Aotv2);
  let ok = true;
  const check = (cond, msg) => { if (!cond) { say("FAIL " + msg); ok = false; } else say("ok " + msg); };
  for (const t of snap.blades) {
    check((await aotv.ownerOf(t.id)).toLowerCase() === t.owner.toLowerCase() && (await aotv.locked(t.id)) === true, "blade #" + t.id);
  }
  check(Number(await aotv.nextId()) === snap.blades.length + 1, "nextId");
  check((await aotv.hold()).toLowerCase() === s.deployed.SkyWord2.toLowerCase(), "hold");
  for (const bag of snap.bags) {
    const have = (await word.wordsOf(bag.wallet)).map((x) => BigInt(x).toString());
    const want = bag.words.map((w) => swapAotv(w, oldA, newA).toString());
    check(have.join(",") === want.join(","), "bag " + bag.wallet);
    check((await word.combat(bag.wallet)).toString() === bag.combat, "combat " + bag.wallet);
  }
  if (!ok) throw new Error("verify failed; do not switch the plugin");
  say("verify passed");
}

async function close() {
  const s = state();
  const admin = adminWallet();
  const word = new ethers.Contract(s.deployed.SkyWord2, loadAbi("SkyWord2"), admin);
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
