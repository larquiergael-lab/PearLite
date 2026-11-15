#!/usr/bin/env node
// Mock Pear Lite desktop remote endpoint for self-testing tools/qa/verify_remote.mjs.
// Implements docs/phone-remote.md v1. NOT part of the app; QA harness only.
//
// Usage:
//   node tools/qa/mock_remote.mjs [--port 18765] [--udp-port 18766]
//        [--pin 123456] [--token <64hex>] [--device <name>] [--bad a,b,c]
//
// --bad modes (deliberate protocol violations to prove the verifier catches them):
//   device      report a wrong device name in /api/info, /api/state and discovery
//   noauth      accept any token on /api/state (auth bypass)
//   badcmd200   unknown commands get 200 {"ok":true}
//   dupudp      answer each discovery packet twice
//   hangcl      never answer an incomplete Content-Length request (hang)
//   no429       never rate-limit wrong PINs
//   pairtoken   /api/pair returns a different (valid) token than --token
//   nojson      /api/info returns text/plain, not JSON
//   baddiscovery wrong UDP discovery response (missing version/pairing)

import http from 'node:http';
import dgram from 'node:dgram';
import process from 'node:process';

function parseArgs(argv) {
  const o = {
    port: 18765,
    udpPort: 18766,
    pin: '123456',
    token: 'a'.repeat(64),
    device: process.env.COMPUTERNAME || 'QA-MOCK-PC',
    version: '0.2.0',
    bad: new Set(),
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    const val = () => argv[++i];
    switch (a) {
      case '--port': o.port = Number(val()); break;
      case '--udp-port': o.udpPort = Number(val()); break;
      case '--pin': o.pin = val(); break;
      case '--token': o.token = val(); break;
      case '--device': o.device = val(); break;
      case '--version': o.version = val(); break;
      case '--bad': for (const m of val().split(',').filter(Boolean)) o.bad.add(m); break;
      default: console.error(`unknown arg ${a}`); process.exit(2);
    }
  }
  return o;
}
const o = parseArgs(process.argv.slice(2));

const COMMANDS = new Set(['play', 'pause', 'toggle', 'next', 'prev', 'seek', 'back', 'forward', 'volume', 'mute', 'show']);
let wrongPinCount = 0;

const nowIso = () => new Date().toISOString();
const logReq = (label, status) => console.error(`${nowIso()} ${label} -> ${status}`);

function device() {
  return o.bad.has('device') ? 'WRONG-DEVICE' : o.device;
}
function apiInfo() {
  return { ok: true, app: 'Pear Lite', api: 1, version: o.version, device: device(), port: o.port, pairing: true };
}
function discoveryBody() {
  if (o.bad.has('baddiscovery')) return { app: 'Pear Lite', api: 1, device: device(), port: o.port };
  return { app: 'Pear Lite', api: 1, version: o.version, device: device(), port: o.port, pairing: true };
}
function stateBody() {
  return {
    ok: true,
    hasTrack: true,
    track: { title: 'QA Mock Song', artist: 'QA Mock Artist', album: 'QA Mock Album', art: 'https://lh3.googleusercontent.com/mock-art' },
    playing: false,
    position: 42.5,
    duration: 210.0,
    volume: 80,
    muted: false,
    device: device(),
    version: o.version,
    api: 1,
  };
}

function readBody(req, timeoutMs, cb) {
  const chunks = [];
  let done = false;
  const finish = (outcome) => {
    if (done) return;
    done = true;
    clearTimeout(timer);
    cb(outcome);
  };
  // A well-behaved server must not block a worker forever on a truncated body.
  const timer = setTimeout(() => {
    if (o.bad.has('hangcl')) return; // deliberate violation: never answer inconsistent Content-Length
    finish({ error: 'timeout', body: null });
  }, timeoutMs);
  req.on('data', (c) => chunks.push(c));
  req.on('end', () => {
    const text = Buffer.concat(chunks).toString('utf8');
    try { finish({ json: JSON.parse(text), body: text }); }
    catch { finish({ body: text, jsonError: true }); }
  });
  req.on('aborted', () => finish({ error: 'aborted', body: null }));
  req.on('error', () => finish({ error: 'error', body: null }));
}

function sendJson(res, status, body) {
  const text = JSON.stringify(body);
  try {
    res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Content-Length': Buffer.byteLength(text), Connection: 'close' });
    res.end(text);
  } catch {}
}

function authOk(req) {
  if (req.headers['x-pear-token'] === o.token) return true;
  // Sloppy implementations might accept extra header spellings; mock stays strict by default.
  return false;
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
  const route = `${req.method} ${url.pathname}`;
  const started = Date.now();

  // Global truncated-body guard (skip when hangcl is intentionally enabled).
  if (!o.bad.has('hangcl')) {
    const guardTimer = setTimeout(() => {
      if (!res.writableEnded) {
        logReq(route, 400);
        sendJson(res, 400, { ok: false, error: 'bad_request' });
      }
    }, 1200);
    res.on('finish', () => clearTimeout(guardTimer));
    res.on('close', () => clearTimeout(guardTimer));
  }

  if (req.method === 'GET' && url.pathname === '/api/info') {
    logReq(route, 200);
    if (o.bad.has('nojson')) {
      res.writeHead(200, { 'Content-Type': 'text/plain', Connection: 'close' });
      res.end('hello');
      return;
    }
    return sendJson(res, 200, apiInfo());
  }

  if (req.method === 'POST' && url.pathname === '/api/pair') {
    return readBody(req, 1000, ({ json, jsonError, error }) => {
      if (error) {
        logReq(route, 400);
        return sendJson(res, 400, { ok: false, error: 'bad_request' });
      }
      if (jsonError || typeof json !== 'object' || json === null) {
        logReq(route, 400);
        return sendJson(res, 400, { ok: false, error: 'bad_request' });
      }
      const pin = typeof json.pin === 'string' ? json.pin : json.pin === undefined ? null : String(json.pin);
      if (pin === null || !/^[0-9]{6}$/.test(pin)) {
        logReq(route, 400);
        return sendJson(res, 400, { ok: false, error: 'bad_request' });
      }
      if (!o.bad.has('no429') && wrongPinCount >= 5) {
        logReq(route, 429);
        return sendJson(res, 429, { ok: false, error: 'too_many_attempts', retry_after: 30 });
      }
      if (pin === o.pin) {
        wrongPinCount = 0;
        const token = o.bad.has('pairtoken') ? 'b'.repeat(64) : o.token;
        logReq(route, 200);
        return sendJson(res, 200, { ok: true, token, device: device(), api: 1 });
      }
      wrongPinCount += 1;
      logReq(route, 401);
      return sendJson(res, 401, { ok: false, error: 'invalid_pin' });
    });
  }

  if (req.method === 'GET' && url.pathname === '/api/state') {
    if (!o.bad.has('noauth') && !authOk(req)) {
      logReq(route, 401);
      return sendJson(res, 401, { ok: false, error: 'unauthorized' });
    }
    logReq(route, 200);
    return sendJson(res, 200, stateBody());
  }

  if (req.method === 'GET' && url.pathname === '/api/ping') {
    if (!authOk(req)) {
      logReq(route, 401);
      return sendJson(res, 401, { ok: false, error: 'unauthorized' });
    }
    logReq(route, 200);
    return sendJson(res, 200, { ok: true });
  }

  if (req.method === 'POST' && url.pathname === '/api/command') {
    if (!authOk(req)) {
      logReq(route, 401);
      return sendJson(res, 401, { ok: false, error: 'unauthorized' });
    }
    return readBody(req, 1000, ({ json, jsonError, error }) => {
      if (error) {
        logReq(route, 400);
        return sendJson(res, 400, { ok: false, error: 'bad_command' });
      }
      if (jsonError || typeof json !== 'object' || json === null || typeof json.cmd !== 'string') {
        logReq(route, 400);
        return sendJson(res, 400, { ok: false, error: 'bad_command' });
      }
      const { cmd } = json;
      if (!COMMANDS.has(cmd)) {
        if (o.bad.has('badcmd200')) {
          logReq(route, 200);
          return sendJson(res, 200, { ok: true, cmd });
        }
        logReq(route, 400);
        return sendJson(res, 400, { ok: false, error: 'bad_command' });
      }
      if (json.arg !== undefined && typeof json.arg !== 'number') {
        logReq(route, 400);
        return sendJson(res, 400, { ok: false, error: 'bad_command' });
      }
      if (cmd === 'volume' && json.arg !== undefined && (json.arg < 0 || json.arg > 100)) {
        logReq(route, 400);
        return sendJson(res, 400, { ok: false, error: 'bad_command' });
      }
      logReq(route, 200);
      return sendJson(res, 200, { ok: true, cmd });
    });
  }

  const knownPaths = new Set(['/api/info', '/api/pair', '/api/state', '/api/ping', '/api/command']);
  if (knownPaths.has(url.pathname)) {
    logReq(route, 405);
    return sendJson(res, 405, { ok: false, error: 'method_not_allowed' });
  }
  logReq(route, 404);
  return sendJson(res, 404, { ok: false, error: 'not_found' });
});

// ------------------------------------------------------------- UDP discovery
const udp = dgram.createSocket('udp4');
udp.on('message', (msg, rinfo) => {
  const text = msg.toString('ascii');
  if (text !== 'PEARLITE_DISCOVER/1') return;
  const payload = Buffer.from(JSON.stringify(discoveryBody()), 'utf8');
  const replies = o.bad.has('dupudp') ? 2 : 1;
  for (let i = 0; i < replies; i++) {
    udp.send(payload, rinfo.port, rinfo.address, (err) => {
      if (err) console.error('udp send error', err.message);
    });
  }
});
udp.on('error', (e) => console.error('udp error', e.message));
udp.bind(o.udpPort, '0.0.0.0', () => console.error(`UDP listening on 0.0.0.0:${o.udpPort}`));

server.on('error', (e) => { console.error('http error', e.message); process.exit(1); });
server.listen(o.port, '0.0.0.0', () => {
  console.log(`MOCK READY http=127.0.0.1:${o.port} udp=127.0.0.1:${o.udpPort} device=${device()} pin=${o.pin} token=${o.token} bad=${[...o.bad].join(',') || 'none'}`);
});

const shutdown = () => {
  try { server.close(); } catch {}
  try { udp.close(); } catch {}
  setTimeout(() => process.exit(0), 100);
};
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
