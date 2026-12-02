import fs from 'fs';
import http from 'http';
import net from 'net';
import path from 'path';
import { fileURLToPath } from 'url';
import zlib from 'zlib';
import { pipeline } from 'stream/promises';
import { applyLayout } from './layout.js';
import { handleExplorer } from '../explorer/server.js';
import { handleWard, authed, originOk, readBody } from './ward.js';
import { handleEvent } from './event.js';
import { handleTip } from './tip.js';
import { HOST, PORT, PUBLIC_URL, JOIN_URL, PAPER_HOST, PAPER_PORT, REWRITES, publicize } from './config.js';

const root = path.join(path.dirname(fileURLToPath(import.meta.url)), 'public');
const port = PORT;

const types = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.txt': 'text/plain; charset=utf-8',
  '.xml': 'application/xml; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.ttf': 'font/ttf',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
  '.ico': 'image/x-icon',
  '.webmanifest': 'application/manifest+json',
  '.wasm': 'application/wasm',
};

// One probe per 5 seconds at most, shared by all callers, so /api/join floods do not become connection floods on Paper.
let paperProbe = null;
let paperProbeAt = 0;
function paperOpen() {
  if (paperProbe && Date.now() - paperProbeAt < 5000) return paperProbe;
  paperProbeAt = Date.now();
  paperProbe = paperProbeOnce();
  return paperProbe;
}

function paperProbeOnce() {
  return new Promise((resolve) => {
    const socket = net.connect({ host: PAPER_HOST, port: PAPER_PORT, timeout: 800 });
    let done = false;
    const finish = (ok) => {
      if (done) return;
      done = true;
      socket.destroy();
      resolve(ok);
    };
    socket.on('connect', () => finish(true));
    socket.on('timeout', () => finish(false));
    socket.on('error', () => finish(false));
  });
}

// ---- static files ---------------------------------------------------------------------------------------
// Pages with the shared header/footer stay as before (read, layout applied, no-store). Every other file, and
// any HTML of BIG bytes or more (the 72.8 MB browser client has no layout markers), is streamed from disk
// untouched: ETag / Last-Modified with 304 revalidation, single Range requests, and gzip/brotli copies built
// once in the background (site/.cache, rebuilt when the file's size or mtime changes) served by Accept-Encoding.
// Decompressed, the .gz/.br copies are exactly the bytes on disk.
const BIG = 1024 * 1024;
const PRECOMPRESS_MIN = 256 * 1024;
const compressible = new Set(['.html', '.css', '.js', '.txt', '.xml', '.svg', '.json', '.webmanifest', '.epk', '.wasm', '.map']);
const cacheDir = path.join(path.dirname(root), '.cache');
const variants = new Map(); // file -> { key, gz, br, building }

function statKey(st) {
  return st.size + '-' + Math.floor(st.mtimeMs);
}

function cachePath(file, key, ext) {
  const rel = path.relative(root, file).replace(/[\\/:]/g, '_');
  return path.join(cacheDir, rel + '.' + key + ext);
}

async function buildVariant(file, key, ext, makeStream) {
  const out = cachePath(file, key, ext);
  try {
    await fs.promises.access(out);
    return out; // already built for this exact size+mtime
  } catch (e) {}
  const tmp = out + '.tmp' + process.pid;
  await pipeline(fs.createReadStream(file, { highWaterMark: 1 << 20 }), makeStream(), fs.createWriteStream(tmp));
  await fs.promises.rename(tmp, out);
  return out;
}

async function removeStale(file, key) {
  const prefix = path.basename(cachePath(file, 'X', '')).replace(/\.X$/, '') + '.';
  try {
    for (const name of await fs.promises.readdir(cacheDir)) {
      if (name.startsWith(prefix) && !name.includes('.' + key + '.') ) {
        await fs.promises.unlink(path.join(cacheDir, name)).catch(() => {});
      }
    }
  } catch (e) {}
}

// Starts (once per size+mtime) the background build of the .gz and .br copies; requests meanwhile get identity.
function ensureVariants(file, st) {
  const key = statKey(st);
  let v = variants.get(file);
  if (v && v.key === key) return v;
  v = { key, gz: null, br: null, building: true };
  variants.set(file, v);
  (async () => {
    await fs.promises.mkdir(cacheDir, { recursive: true });
    const t0 = Date.now();
    const gz = await buildVariant(file, key, '.gz', () => zlib.createGzip({ level: 9 }));
    if (variants.get(file) === v) v.gz = gz;
    const br = await buildVariant(file, key, '.br', () => zlib.createBrotliCompress({
      params: { [zlib.constants.BROTLI_PARAM_QUALITY]: 9, [zlib.constants.BROTLI_PARAM_SIZE_HINT]: st.size },
    }));
    if (variants.get(file) === v) v.br = br;
    v.building = false;
    await removeStale(file, key);
    const [g, b] = await Promise.all([fs.promises.stat(gz), fs.promises.stat(br)]);
    console.log('static: compressed ' + path.relative(root, file) + ' ' + st.size + ' -> gzip ' + g.size + ', br ' + b.size + ' in ' + (Date.now() - t0) + ' ms');
  })().catch((error) => {
    v.building = false;
    console.error('static: compress failed for ' + file, error && error.message);
  });
  return v;
}

function pickEncoding(req) {
  const accept = String(req.headers['accept-encoding'] || '').toLowerCase();
  const ok = (name) => new RegExp('(^|,)\\s*' + name + '\\s*(;\\s*q\\s*=\\s*(1(\\.0*)?|0?\\.\\d*[1-9]\\d*))?\\s*(,|$)').test(accept);
  if (ok('br')) return 'br';
  if (ok('gzip')) return 'gzip';
  return null;
}

function etagMatches(req, etag) {
  const inm = req.headers['if-none-match'];
  if (!inm) return false;
  const base = etag.replace(/^W\//, '');
  return inm.split(',').some((t) => {
    const x = t.trim().replace(/^W\//, '');
    return x === '*' || x === base || x.replace(/-(gz|br)"$/, '"') === base;
  });
}

const CLIENT_INDEX = path.join(root, 'client', 'index.html');
const EARLY_HOOK_SRC = '/js/catharsis-early.js?v=20261202-faucet2';
const EARLY_HOOK_TAG = Buffer.from('<script src="' + EARLY_HOOK_SRC + '"></script>');

function isClientIndex(file) {
  return path.resolve(file) === path.resolve(CLIENT_INDEX);
}

// Prefix /client/index.html with a tiny hook script so it wraps WebSocket before the game captures it.
// The 76 MB client itself is never modified on disk or committed; a derived copy lives in site/.cache.
async function ensureHookedClient(file, st) {
  const key = statKey(st) + '-fh2';
  const out = cachePath(file, key, '.hooked.html');
  try {
    const hs = await fs.promises.stat(out);
    if (hs.isFile() && hs.size === st.size + EARLY_HOOK_TAG.length) return { file: out, st: hs };
  } catch (e) {}
  await fs.promises.mkdir(cacheDir, { recursive: true });
  const tmp = out + '.tmp' + process.pid;
  const fd = await fs.promises.open(file, 'r');
  const nread = Math.min(65536, st.size);
  const head = Buffer.alloc(nread);
  const { bytesRead } = await fd.read(head, 0, nread, 0);
  await fd.close();
  const slice = head.subarray(0, bytesRead);
  const html = slice.toString('latin1');
  const m = /<head[^>]*>/i.exec(html);
  const insertAt = m ? m.index + m[0].length : 0;
  const ws = fs.createWriteStream(tmp);
  await new Promise((resolve, reject) => {
    ws.on('error', reject);
    ws.on('finish', resolve);
    ws.write(Buffer.concat([slice.subarray(0, insertAt), EARLY_HOOK_TAG, slice.subarray(insertAt)]));
    if (st.size > bytesRead) {
      fs.createReadStream(file, { start: bytesRead, highWaterMark: 1 << 20 }).on('error', reject).pipe(ws);
    } else {
      ws.end();
    }
  });
  await fs.promises.rename(tmp, out);
  const hs = await fs.promises.stat(out);
  return { file: out, st: hs };
}

async function sendStatic(req, res, status, file, st) {
  // MIME and compression follow the original path. The hooked client copy is a
  // .hooked.html cache file; using path.extname(file) after the swap used to
  // send application/octet-stream and Firefox downloaded the game instead of playing it.
  const sourceFile = file;
  if (isClientIndex(file) && status === 200) {
    try {
      const hooked = await ensureHookedClient(file, st);
      file = hooked.file;
      st = hooked.st;
    } catch (e) {
      console.error('static: could not inject the client hook', e && e.message);
    }
  }
  const ext = path.extname(sourceFile).toLowerCase();
  const head = req.method === 'HEAD';
  const etag = '"' + statKey(st) + '"';
  const headers = {
    'Content-Type': types[ext] || 'application/octet-stream',
    'X-Content-Type-Options': 'nosniff',
    'Last-Modified': new Date(Math.floor(st.mtimeMs / 1000) * 1000).toUTCString(),
    // Big files (the client) revalidate every time (cheap 304); other assets keep the old 1-day cache.
    'Cache-Control': ext === '.xml' || ext === '.txt' ? 'no-store' : st.size >= BIG ? 'public, no-cache' : 'public, max-age=86400',
    'Accept-Ranges': 'bytes',
  };
  const canCompress = status === 200 && compressible.has(ext) && st.size >= PRECOMPRESS_MIN;
  if (canCompress) headers['Vary'] = 'Accept-Encoding';
  if (status === 200) {
    const ims = Date.parse(req.headers['if-modified-since'] || '');
    if (etagMatches(req, etag) || (!req.headers['if-none-match'] && Number.isFinite(ims) && Math.floor(st.mtimeMs / 1000) * 1000 <= ims)) {
      res.writeHead(304, { ETag: etag, 'Last-Modified': headers['Last-Modified'], 'Cache-Control': headers['Cache-Control'], Vary: headers['Vary'] || 'Accept-Encoding' });
      res.end();
      return;
    }
  }
  const range = status === 200 ? String(req.headers.range || '') : '';
  if (canCompress && !range) {
    const v = ensureVariants(file, st);
    const enc = pickEncoding(req);
    const variant = enc === 'br' ? v.br : enc === 'gzip' ? v.gz : null;
    if (variant) {
      try {
        const vs = await fs.promises.stat(variant);
        headers['Content-Encoding'] = enc;
        headers['Content-Length'] = vs.size;
        headers['ETag'] = etag.replace(/"$/, enc === 'br' ? '-br"' : '-gz"');
        res.writeHead(status, headers);
        if (head) return res.end();
        pipeline(fs.createReadStream(variant, { highWaterMark: 1 << 20 }), res).catch(() => {});
        return;
      } catch (e) {
        // copy vanished: fall through to the plain file
      }
    }
  }
  headers['ETag'] = etag;
  const m = /^bytes=(\d*)-(\d*)$/.exec(range.trim());
  if (m && (m[1] !== '' || m[2] !== '')) {
    let start = m[1] === '' ? Math.max(0, st.size - Number(m[2])) : Number(m[1]);
    let end = m[1] === '' || m[2] === '' ? st.size - 1 : Math.min(Number(m[2]), st.size - 1);
    const ifRange = req.headers['if-range'];
    if (!ifRange || ifRange === etag) {
      if (start > end || start >= st.size) {
        res.writeHead(416, { 'Content-Range': 'bytes */' + st.size, 'Content-Type': 'text/plain; charset=utf-8' });
        res.end();
        return;
      }
      headers['Content-Range'] = 'bytes ' + start + '-' + end + '/' + st.size;
      headers['Content-Length'] = end - start + 1;
      res.writeHead(206, headers);
      if (head) return res.end();
      pipeline(fs.createReadStream(file, { start, end, highWaterMark: 1 << 20 }), res).catch(() => {});
      return;
    }
  }
  headers['Content-Length'] = st.size;
  res.writeHead(status, headers);
  if (head) return res.end();
  pipeline(fs.createReadStream(file, { highWaterMark: 1 << 20 }), res).catch(() => {});
}

async function send(res, status, file, req) {
  const ext = path.extname(file).toLowerCase();
  const st = await fs.promises.stat(file);
  if (ext === '.html' && st.size < BIG) {
    const headers = {
      'Content-Type': types[ext] || 'application/octet-stream',
      'X-Content-Type-Options': 'nosniff',
      // Pages may only be framed by this site (the play page frames the client); stops clickjacking of /admin.
      'X-Frame-Options': 'SAMEORIGIN',
      'Referrer-Policy': 'strict-origin-when-cross-origin',
    };
    const body = Buffer.from(publicize(applyLayout(await fs.promises.readFile(file, 'utf8'))));
    headers['Content-Length'] = body.length;
    headers['Cache-Control'] = 'no-store';
    res.writeHead(status, headers);
    res.end(req && req.method === 'HEAD' ? undefined : body);
    return;
  }
  if (REWRITES && (ext === '.xml' || ext === '.txt') && st.size < BIG && path.dirname(file) === root) {
    // robots.txt / sitemap.xml list the public address; rewritten only when PUBLIC_URL is not the local default.
    const body = Buffer.from(publicize(await fs.promises.readFile(file, 'utf8')));
    res.writeHead(status, { 'Content-Type': types[ext], 'X-Content-Type-Options': 'nosniff', 'Content-Length': body.length, 'Cache-Control': 'no-store' });
    res.end(req && req.method === 'HEAD' ? undefined : body);
    return;
  }
  await sendStatic(req || { method: 'GET', headers: {} }, res, status, file, st);
}

async function isFile(file) {
  try {
    return (await fs.promises.stat(file)).isFile();
  } catch (e) {
    return false;
  }
}

function notFound(res, req) {
  return send(res, 404, path.join(root, '404.html'), req);
}

function safeFile(pathname) {
  const rel = pathname.replace(/^\/+/, '');
  const file = path.resolve(root, rel);
  const fromRoot = path.relative(root, file);
  if (fromRoot.startsWith('..') || path.isAbsolute(fromRoot)) return null;
  return file;
}

const server = http.createServer(async (req, res) => {
  try {
    const url = new URL(req.url || '/', 'http://127.0.0.1');
    if (url.pathname === '/play' || url.pathname === '/play.html') {
      res.writeHead(302, { Location: '/#play', 'Cache-Control': 'no-store' });
      res.end();
      return;
    }
    if (await handleEvent(req, res, url.pathname, { authed, originOk, readBody })) return;
    if (await handleTip(req, res, url.pathname, readBody)) return;
    if (await handleWard(req, res, url.pathname)) return;
    if (await handleExplorer(req, res, url.pathname)) return;
    if (url.pathname === '/api/join') {
      const body = JSON.stringify({
        join: JOIN_URL,
        online: await paperOpen(),
      });
      res.writeHead(200, {
        'Content-Type': 'application/json; charset=utf-8',
        'Cache-Control': 'no-store',
      });
      res.end(body);
      return;
    }

    let pathname = decodeURIComponent(url.pathname);
    if (pathname === '/') pathname = '/index.html';
    const file = safeFile(pathname);
    if (!file) {
      await notFound(res, req);
      return;
    }
    if (await isFile(file)) {
      await send(res, 200, file, req);
      return;
    }
    if (await isFile(file + '.html')) {
      await send(res, 200, file + '.html', req);
      return;
    }
    await notFound(res, req);
  } catch (error) {
    if (!res.headersSent) res.writeHead(500, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('error');
    console.error(error);
  }
});

server.listen(port, HOST, () => {
  console.log('Catharsis http://' + HOST + ':' + port + (PUBLIC_URL !== 'http://' + HOST + ':' + port ? ' (public ' + PUBLIC_URL + ', join ' + JOIN_URL + ')' : ''));
  // Build the compressed copies of the big client files right away instead of on the first visit.
  for (const rel of ['client/index.html', 'client/assets.epk', 'client/sounds.epk']) {
    const file = path.join(root, rel);
    fs.promises.stat(file).then(async (st) => {
      if (!st.isFile() || st.size < PRECOMPRESS_MIN) return;
      if (rel === 'client/index.html') {
        const hooked = await ensureHookedClient(file, st);
        ensureVariants(hooked.file, hooked.st);
        return;
      }
      ensureVariants(file, st);
    }).catch(() => {});
  }
});
