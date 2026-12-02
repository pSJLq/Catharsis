// Donate easter egg. A visitor who sent at least 5 SOMI to the donate address on Somnia mainnet pastes the
// transaction hash; the site checks that transfer on the mainnet RPC (chain 5031, not Shannon) and, once per hash,
// unlocks a small joke in the footer: throwing an axe or a tomato at the avatar. Nothing is signed or sent from here.
// Used hashes are kept in site/data/tips.json so one transfer unlocks one browser (that browser keeps a token).
// Throws scale with the amount: floor(SOMI / 5), so 5 SOMI is one throw, 10 is two, and so on.
import fs from 'fs';
import path from 'path';
import crypto from 'crypto';
import { fileURLToPath } from 'url';
import { allow, clientIp } from './config.js';

const here = path.dirname(fileURLToPath(import.meta.url));
const dataFile = path.join(here, 'data', 'tips.json');

export const DONATE = '0x85b7D75cf35efC7E636FbDf3E82C92c6ceB5AC9D';
const DONATE_LC = DONATE.toLowerCase();
const MIN_WEI = 5n * 10n ** 18n;
const MAINNET_ID = '0x13a7'; // 5031
const RPC = process.env.SOMNIA_MAINNET_RPC || 'https://api.infra.mainnet.somnia.network/';
// Only transfers made after the joke went live count, so the older donations listed on the explorer cannot be
// replayed by anyone who copies their hash. 2026-12-02 12:00 UTC.
const SINCE_MS = Number.isFinite(Number(process.env.TIP_SINCE_MS)) && process.env.TIP_SINCE_MS !== undefined ? Number(process.env.TIP_SINCE_MS) : Date.UTC(2026, 11, 2, 12, 0, 0);

let used = load();

function load() {
  try {
    const j = JSON.parse(fs.readFileSync(dataFile, 'utf8'));
    return j && typeof j.hashes === 'object' && j.hashes ? j : { hashes: {} };
  } catch (error) {
    return { hashes: {} };
  }
}

function save() {
  fs.writeFileSync(dataFile + '.tmp', JSON.stringify(used));
  fs.renameSync(dataFile + '.tmp', dataFile);
}

function json(res, status, body) {
  const raw = Buffer.from(JSON.stringify(body));
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'Content-Length': raw.length,
    'X-Content-Type-Options': 'nosniff',
  });
  res.end(raw);
}

async function rpc(method, params) {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), 8000);
  try {
    const r = await fetch(RPC, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params }),
      signal: ctrl.signal,
    });
    const j = await r.json();
    if (j.error) throw new Error(String(j.error.message || 'rpc error'));
    return j.result;
  } finally {
    clearTimeout(timer);
  }
}

let chainOk = false;

// floor(wei / 5 SOMI), at least 1 when the transfer already passed the 5 SOMI check.
export function throwsOf(wei) {
  const n = Number(wei / MIN_WEI);
  if (!Number.isFinite(n) || n < 1) return 1;
  return n > 200 ? 200 : Math.floor(n);
}

// Checks one transfer. Returns { ok } or { status, error } for the visitor.
export async function checkTransfer(hash) {
  if (!chainOk) {
    if ((await rpc('eth_chainId', [])) !== MAINNET_ID) return { status: 502, error: 'The Somnia mainnet check is not answering. Try again later.' };
    chainOk = true;
  }
  const tx = await rpc('eth_getTransactionByHash', [hash]);
  if (!tx) return { status: 404, error: 'Not on Somnia mainnet yet. Wait a few seconds and try again.' };
  if (String(tx.to || '').toLowerCase() !== DONATE_LC) return { status: 422, error: 'That transfer did not go to the donate address.' };
  const value = BigInt(tx.value || '0x0');
  if (value < MIN_WEI) return { status: 422, error: 'That transfer is under 5 SOMI.' };
  if (!tx.blockNumber) return { status: 404, error: 'Still pending. Try again in a few seconds.' };
  const block = await rpc('eth_getBlockByNumber', [tx.blockNumber, false]);
  if (!block || Number(BigInt(block.timestamp || '0x0')) * 1000 < SINCE_MS) return { status: 422, error: 'That transfer is older than this joke. Send a new one.' };
  const receipt = await rpc('eth_getTransactionReceipt', [hash]);
  if (!receipt || receipt.status !== '0x1') return { status: 422, error: 'That transfer did not go through.' };
  return { ok: true, throws: throwsOf(value) };
}

export async function handleTip(req, res, pathname, readBody) {
  if (pathname !== '/api/tip') return false;
  if (req.method !== 'POST') {
    json(res, 405, { error: 'POST only.' });
    return true;
  }
  if (!allow('tip:' + clientIp(req), 12, 10 * 60 * 1000)) {
    json(res, 429, { error: 'Too many tries. Wait a few minutes.' });
    return true;
  }
  let body;
  try {
    body = await readBody(req);
  } catch (error) {
    json(res, 400, { error: 'Could not read that.' });
    return true;
  }
  const hash = String((body && body.hash) || '').trim().toLowerCase();
  const token = String((body && body.token) || '');
  if (!/^0x[0-9a-f]{64}$/.test(hash)) {
    json(res, 400, { error: 'Paste the transaction hash: 0x and 64 characters.' });
    return true;
  }
  const seen = used.hashes[hash];
  if (seen) {
    if (token && seen.token && crypto.timingSafeEqual(Buffer.from(token.padEnd(32).slice(0, 32)), Buffer.from(seen.token.padEnd(32).slice(0, 32)))) {
      json(res, 200, { ok: true, token: seen.token, throws: seen.throws || 1 });
    } else {
      json(res, 409, { error: 'That transfer already unlocked its throws.' });
    }
    return true;
  }
  let checked;
  try {
    checked = await checkTransfer(hash);
    if (!checked.ok) {
      json(res, checked.status, { error: checked.error });
      return true;
    }
  } catch (error) {
    json(res, 502, { error: 'The Somnia mainnet check is not answering. Try again later.' });
    return true;
  }
  const fresh = crypto.randomBytes(16).toString('hex');
  const throws = checked.throws || 1;
  used.hashes[hash] = { at: Date.now(), token: fresh, throws };
  try {
    save();
  } catch (error) {
    // still unlock this browser; the hash just is not remembered across a restart
  }
  json(res, 200, { ok: true, token: fresh, throws });
  return true;
}
