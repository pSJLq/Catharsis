// Game transaction totals for the explorer header: all time, last 7 days, last 30 days.
//
// Source: the Shannon block explorer's address transaction lists for every game contract (current and legacy).
// Each contract is scanned newest first until the stored cursor (block, position) is reached, so a fresh start walks
// the whole history once (a few thousand rows) and later passes only read what is new. Counts are kept per UTC hour,
// so "last 7 days" and "last 30 days" are rolling windows. The state file is only a cache: if it is missing or
// cannot be written, the next start rebuilds the same numbers from the explorer.
import fs from 'fs';
import path from 'path';

const PAGE_DELAY_MS = 250;
const MAX_PAGES = 400;
const HOUR = 3600 * 1000;

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function before(a, b) {
  return a[0] < b[0] || (a[0] === b[0] && a[1] <= b[1]);
}

function hourKey(iso) {
  const at = Date.parse(iso);
  if (!Number.isFinite(at)) return null;
  return new Date(Math.floor(at / HOUR) * HOUR).toISOString().slice(0, 13);
}

export function createTxStats({ dir, apiBase, live, legacy }) {
  const file = path.join(dir, 'tx-stats.json');
  let state = { v: 1, contracts: {} };
  let cached = { all: 0, week: 0, month: 0, since: null, ready: false };

  try {
    const raw = JSON.parse(fs.readFileSync(file, 'utf8'));
    if (raw && raw.v === 1 && raw.contracts) state = raw;
  } catch {
    // No cache yet: the first pass builds it from the explorer.
  }

  function save() {
    try {
      fs.mkdirSync(dir, { recursive: true });
      const tmp = file + '.tmp';
      fs.writeFileSync(tmp, JSON.stringify(state));
      fs.renameSync(tmp, file);
    } catch (error) {
      console.error('txstats save', error.message);
    }
  }

  function recompute() {
    const now = Date.now();
    const weekFrom = new Date(Math.floor((now - 7 * 24 * HOUR) / HOUR) * HOUR).toISOString().slice(0, 13);
    const monthFrom = new Date(Math.floor((now - 30 * 24 * HOUR) / HOUR) * HOUR).toISOString().slice(0, 13);
    let all = 0;
    let week = 0;
    let month = 0;
    let first = null;
    for (const item of Object.values(state.contracts)) {
      for (const [key, n] of Object.entries(item.hours || {})) {
        all += n;
        if (key >= weekFrom) week += n;
        if (key >= monthFrom) month += n;
        if (!first || key < first) first = key;
      }
    }
    cached = { all, week, month, since: first ? first + ':00:00Z' : null, ready: live.every((a) => state.contracts[a.toLowerCase()]?.done) };
  }

  async function getJson(url) {
    const res = await fetch(url, {
      headers: { accept: 'application/json', 'user-agent': 'catharsis-explorer' },
      signal: AbortSignal.timeout(20000),
    });
    if (!res.ok) throw new Error('HTTP ' + res.status);
    return res.json();
  }

  async function scan(address) {
    const key = address.toLowerCase();
    const known = state.contracts[key] || { block: -1, pos: -1, hours: {}, done: false };
    const cursor = [known.block, known.pos];
    const add = {};
    let newest = null;
    let next = null;
    let pages = 0;
    let reached = false;
    while (pages < MAX_PAGES) {
      let url = apiBase + '/api/v2/addresses/' + address + '/transactions';
      if (next) url += '?' + new URLSearchParams(next).toString();
      const page = await getJson(url);
      for (const tx of page.items || []) {
        if (tx.block_number == null) continue;
        const at = [Number(tx.block_number), Number(tx.position ?? 0)];
        if (before(at, cursor)) {
          reached = true;
          break;
        }
        const hour = hourKey(tx.timestamp);
        if (hour) add[hour] = (add[hour] || 0) + 1;
        if (!newest || !before(at, newest)) newest = at;
      }
      if (reached || !page.next_page_params) break;
      next = page.next_page_params;
      pages += 1;
      await sleep(PAGE_DELAY_MS);
    }
    // Applied only after the whole walk, so a failed pass leaves the stored numbers untouched.
    const hours = known.hours || {};
    let added = 0;
    for (const [hour, n] of Object.entries(add)) {
      hours[hour] = (hours[hour] || 0) + n;
      added += n;
    }
    state.contracts[key] = {
      block: newest ? newest[0] : known.block,
      pos: newest ? newest[1] : known.pos,
      hours,
      done: true,
    };
    return added;
  }

  let busy = false;
  async function pass(list) {
    if (busy) return;
    busy = true;
    try {
      let changed = false;
      for (const address of list) {
        try {
          if ((await scan(address)) > 0) {
            changed = true;
            save();
          }
          recompute();
        } catch (error) {
          console.error('txstats', address.slice(0, 8), error.message);
        }
        await sleep(PAGE_DELAY_MS);
      }
      recompute();
      if (changed) save();
    } finally {
      busy = false;
    }
  }

  function start() {
    recompute();
    // Live contracts every 10 s; legacy ones (history only) every 15 min. The first pass also fills the history.
    pass([...live, ...legacy]).catch(() => {});
    setInterval(() => pass(live).catch(() => {}), 10 * 1000).unref?.();
    setInterval(() => pass(legacy).catch(() => {}), 15 * 60 * 1000).unref?.();
    setInterval(recompute, 60 * 1000).unref?.();
  }

  return { start, totals: () => cached };
}
