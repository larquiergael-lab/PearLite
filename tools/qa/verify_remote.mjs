#!/usr/bin/env node
// Pear Lite phone-remote protocol v1 verifier (independent QA).
//
// Tests a RUNNING Pear Lite desktop instance against docs/phone-remote.md (v1 frozen).
// It never starts/stops the app; point it at a host/port and a config.json that holds
// remote_pin / remote_token.
//
// Usage:
//   node tools/qa/verify_remote.mjs --config .qa-data\AppData\PearLite\config.json
//   node tools/qa/verify_remote.mjs --host 192.168.1.10 --port 8765 --udp-host 192.168.1.10
//        --config ... [--skip-rate-limit] [--skip-udp] [--json-out out.json]
//
// Exit code 0 only when nothing FAILed (WARN/SKIP do not fail).
// NOTE: unless --skip-rate-limit is given, the LAST test locks PIN pairing for ~30 s.
//
// Only Node builtins are used (no npm).

import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import http from 'node:http';
import net from 'node:net';
import dgram from 'node:dgram';
import process from 'node:process';

const DISCOVERY_PAYLOAD = 'PEARLITE_DISCOVER/1';
const API_VERSION = 1;
const APP_NAME = 'Pear Lite';
const EXPECTED_TOKEN_RE = /^[0-9a-f]{64}$/;
const PIN_RE = /^[0-9]{6}$/;

// --------------------------------------------------------------------------- CLI

function usage() {
  console.log(`Pear Lite phone-remote verifier

Options:
  --host <ip>            HTTP host to test (default 127.0.0.1)
  --port <n>             HTTP port (default 8765)
  --udp-port <n>         UDP discovery port (default 8766)
  --udp-host <ip>        UDP target/unexpected address (default: --host)
  --config <path>        desktop config.json (default: %APPDATA%\\PearLite\\config.json)
  --expect-device <s>    expected "device" field (default: COMPUTERNAME env)
  --skip-rate-limit      do not run the PIN lockout test (leaves pairing usable)
  --skip-udp             do not run UDP discovery tests
  --timeout <ms>         per-request timeout (default 5000)
  --json-out <path>      write machine-readable results JSON
  --help                 show this help
`);
}

function parseArgs(argv) {
  const o = {
    host: '127.0.0.1',
    port: 8765,
    udpPort: 8766,
    udpHost: null,
    config: null,
    expectDevice: process.env.COMPUTERNAME || os.hostname() || null,
    skipRateLimit: false,
    skipUdp: false,
    timeoutMs: 5000,
    jsonOut: null,
  };
  const need = (i, flag) => {
    if (i + 1 >= argv.length) {
      console.error(`missing value for ${flag}`);
      process.exit(2);
    }
    return argv[i + 1];
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    switch (a) {
      case '--host': o.host = need(i, a); i++; break;
      case '--port': o.port = Number(need(i, a)); i++; break;
      case '--udp-port': o.udpPort = Number(need(i, a)); i++; break;
      case '--udp-host': o.udpHost = need(i, a); i++; break;
      case '--config': o.config = need(i, a); i++; break;
      case '--expect-device': o.expectDevice = need(i, a); i++; break;
      case '--timeout': o.timeoutMs = Number(need(i, a)); i++; break;
      case '--json-out': o.jsonOut = need(i, a); i++; break;
      case '--skip-rate-limit': o.skipRateLimit = true; break;
      case '--skip-udp': o.skipUdp = true; break;
      case '--help': case '-h': usage(); process.exit(0); break;
      default:
        console.error(`unknown argument: ${a}`);
        usage();
        process.exit(2);
    }
  }
  if (!Number.isInteger(o.port) || o.port <= 0 || o.port > 65535) {
    console.error('invalid --port');
    process.exit(2);
  }
  if (!Number.isInteger(o.udpPort) || o.udpPort <= 0 || o.udpPort > 65535) {
    console.error('invalid --udp-port');
    process.exit(2);
  }
  if (!o.udpHost) o.udpHost = o.host;
  if (!o.config) o.config = path.join(process.env.APPDATA || '.', 'PearLite', 'config.json');
  o.timeoutMs = Math.max(200, o.timeoutMs);
  return o;
}

const opts = parseArgs(process.argv.slice(2));

// ------------------------------------------------------------------------ report

const results = [];
const counts = { PASS: 0, FAIL: 0, WARN: 0, SKIP: 0, INFO: 0 };

function emit(status, id, detail) {
  const msg = detail ? `${id} - ${detail}` : id;
  console.log(`[${status}] ${msg}`);
  counts[status] = (counts[status] || 0) + 1;
  results.push({ status, id, detail: detail || '' });
}
const pass = (id, d) => emit('PASS', id, d);
const fail = (id, d) => emit('FAIL', id, d);
const warn = (id, d) => emit('WARN', id, d);
const skip = (id, d) => emit('SKIP', id, d);
const info = (id, d) => emit('INFO', id, d);

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const nowMs = () => Number(process.hrtime.bigint() / 1000000n);

function isPlainObject(v) {
  return typeof v === 'object' && v !== null && !Array.isArray(v);
}
function describe(v) {
  if (typeof v === 'string') return v.length > 80 ? JSON.stringify(v.slice(0, 80)) + '...' : JSON.stringify(v);
  try { return JSON.stringify(v); } catch { return String(v); }
}

// -------------------------------------------------------------------- HTTP client

function httpRequest({ method = 'GET', reqPath = '/', body = null, token = null, headers = {}, timeoutMs = opts.timeoutMs }) {
  return new Promise((resolve) => {
    const hdrs = { Connection: 'close', Accept: 'application/json', ...headers };
    if (token !== null) hdrs['X-Pear-Token'] = token;
    let payload = null;
    if (body !== null) {
      payload = Buffer.isBuffer(body) ? body : Buffer.from(String(body), 'utf8');
      hdrs['Content-Type'] = hdrs['Content-Type'] || 'application/json';
      hdrs['Content-Length'] = String(payload.length);
    }
    const started = nowMs();
    let settled = false;
    let req;
    const done = (r) => {
      if (settled) return;
      settled = true;
      resolve({ elapsedMs: nowMs() - started, ...r });
    };
    try {
      req = http.request(
        { host: opts.host, port: opts.port, method, path: reqPath, headers: hdrs, agent: false },
        (res) => {
          const chunks = [];
          res.on('data', (c) => chunks.push(c));
          res.on('end', () => {
            const raw = Buffer.concat(chunks);
            let json = null;
            let jsonError = null;
            try { json = JSON.parse(raw.toString('utf8')); } catch (e) { jsonError = e.message; }
            done({
              status: res.statusCode,
              headers: res.headers,
              bodyText: raw.toString('utf8'),
              json,
              jsonError,
              error: null,
              timedOut: false,
            });
          });
          res.on('error', (e) => done({ status: 0, headers: {}, bodyText: '', json: null, jsonError: null, error: e.message, timedOut: false }));
        },
      );
    } catch (e) {
      done({ status: 0, headers: {}, bodyText: '', json: null, jsonError: null, error: e.message, timedOut: false });
      return;
    }
    req.setTimeout(timeoutMs, () => {
      done({ status: 0, headers: {}, bodyText: '', json: null, jsonError: null, error: 'timeout', timedOut: true });
      req.destroy();
    });
    req.on('error', (e) => done({ status: 0, headers: {}, bodyText: '', json: null, jsonError: null, error: e.code || e.message, timedOut: false }));
    if (payload !== null) req.write(payload);
    req.end();
  });
}

// Raw socket request for malformed-HTTP cases the Node client would correct.
function rawRequest(text, { timeoutMs = Math.min(opts.timeoutMs, 4000), label = 'raw' } = {}) {
  return new Promise((resolve) => {
    const started = nowMs();
    const sock = net.connect({ host: opts.host, port: opts.port });
    let data = Buffer.alloc(0);
    let settled = false;
    const finish = (why, error) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      try { sock.destroy(); } catch {}
      resolve({ raw: data.toString('utf8'), closed: why === 'closed', timedOut: why === 'timeout', error: error || null, elapsedMs: nowMs() - started, label });
    };
    const timer = setTimeout(() => finish('timeout'), timeoutMs);
    sock.setNoDelay(true);
    sock.on('connect', () => sock.write(text));
    sock.on('data', (c) => { data = Buffer.concat([data, c]); });
    sock.on('end', () => finish('closed'));
    sock.on('close', () => finish('closed'));
    sock.on('error', (e) => finish('error', e.code || e.message));
  });
}

function parseRawResponse(raw) {
  const idx = raw.indexOf('\r\n\r\n');
  const head = idx >= 0 ? raw.slice(0, idx) : raw;
  const body = idx >= 0 ? raw.slice(idx + 4) : '';
  const lines = head.split('\r\n');
  const statusMatch = /^HTTP\/1\.[01] (\d{3})/.exec(lines[0] || '');
  const headers = {};
  for (const line of lines.slice(1)) {
    const m = /^([^:]+):\s*(.*)$/.exec(line);
    if (m) headers[m[1].trim().toLowerCase()] = m[2].trim();
  }
  let json = null;
  try { json = JSON.parse(body); } catch {}
  return { status: statusMatch ? Number(statusMatch[1]) : 0, headers, body, json };
}

function contentLength(text) {
  const m = /^Content-Length:\s*(\d+)/im.exec(text);
  return m ? Number(m[1]) : null;
}

// JSON body from a normal request.
function bodyJson(res) {
  if (res.json !== null) return res.json;
  return null;
}
function bodyIsJson(res) {
  return isPlainObject(res.json);
}
function jsonProblem(res) {
  return res.jsonError ? `body is not JSON (${res.jsonError}); body=${describe(res.bodyText.slice(0, 200))}` : '';
}

// ------------------------------------------------------------------- spec checks

function checkBool(obj, key, idPrefix, failures) {
  if (obj && typeof obj[key] !== 'boolean') failures.push(`${idPrefix}.${key} should be boolean, got ${typeof obj[key]} (${describe(obj[key])})`);
}
function checkString(obj, key, idPrefix, failures, allowEmpty = true) {
  if (obj && typeof obj[key] !== 'string') failures.push(`${idPrefix}.${key} should be string, got ${typeof obj[key]} (${describe(obj[key])})`);
  else if (obj && !allowEmpty && obj[key].length === 0) failures.push(`${idPrefix}.${key} should be a non-empty string`);
}
function checkNumber(obj, key, idPrefix, failures, { finite = true, min = -Infinity, max = Infinity } = {}) {
  const v = obj ? obj[key] : undefined;
  if (typeof v !== 'number') { failures.push(`${idPrefix}.${key} should be number, got ${typeof v} (${describe(v)})`); return; }
  if (finite && !Number.isFinite(v)) failures.push(`${idPrefix}.${key} should be finite, got ${v}`);
  if (v < min) failures.push(`${idPrefix}.${key} should be >= ${min}, got ${v}`);
  if (v > max) failures.push(`${idPrefix}.${key} should be <= ${max}, got ${v}`);
}

const discovered = {}; // populated by /api/info for cross-checks

function checkDeviceField(value, where) {
  if (typeof value !== 'string' || value.length === 0) { fail(`${where}.device_type`, `device should be a non-empty string, got ${describe(value)}`); return; }
  if (!opts.expectDevice) { warn(`${where}.device`, `device=${describe(value)} (expected device unknown on this OS)`); return; }
  if (value === opts.expectDevice) pass(`${where}.device`, `device=${describe(value)}`);
  else fail(`${where}.device`, `device should equal COMPUTERNAME ${describe(opts.expectDevice)}, got ${describe(value)}`);
}

function checkVersionField(value, where) {
  if (typeof value !== 'string' || value.length === 0) { fail(`${where}.version_type`, `version should be a non-empty string, got ${describe(value)}`); return; }
  if (!/^\d+\.\d+\.\d+/.test(value)) warn(`${where}.version_format`, `version=${describe(value)} is not semver-like`);
  else pass(`${where}.version`, `version=${value}`);
  if (value !== '0.2.0') warn(`${where}.version_expected`, `expected 0.2.0 per task-1 bump, got ${describe(value)}`);
}

// ----------------------------------------------------------------- config loading

async function loadConfig() {
  const cfgPath = opts.config;
  let text = null;
  try {
    text = fs.readFileSync(cfgPath, 'utf8');
  } catch (e) {
    fail('config.read', `cannot read ${cfgPath}: ${e.code || e.message}`);
    return { pin: null, token: null, path: cfgPath };
  }
  let json = null;
  try { json = JSON.parse(text.replace(/^\uFEFF/, '')); } catch (e) {
    fail('config.json', `${cfgPath} is not valid JSON: ${e.message}`);
    return { pin: null, token: null, path: cfgPath };
  }
  const pin = json && typeof json.remote_pin === 'string' ? json.remote_pin : null;
  const token = json && typeof json.remote_token === 'string' ? json.remote_token : null;

  if (pin && PIN_RE.test(pin)) pass('config.remote_pin', `PIN is a 6-digit string (value hidden)`);
  else if (pin === null || pin === '') fail('config.remote_pin', `remote_pin missing from ${cfgPath} (expected generated 6-digit PIN)`);
  else warn('config.remote_pin_format', `remote_pin=${describe(pin)} is not exactly 6 digits`);

  if (token && EXPECTED_TOKEN_RE.test(token)) pass('config.remote_token', `token is 64 lowercase hex chars`);
  else if (token === null || token === '') fail('config.remote_token', `remote_token missing from ${cfgPath} (expected generated 64-hex token)`);
  else warn('config.remote_token_format', `remote_token=${describe(token)} is not 64 lowercase hex chars`);

  const extra = [];
  for (const k of ['remote_enabled', 'remote_port']) {
    if (!(k in json)) extra.push(`${k} missing`);
    else if (k === 'remote_enabled' && typeof json[k] !== 'boolean') extra.push(`${k} is not boolean`);
    else if (k === 'remote_port' && json[k] !== opts.port) extra.push(`${k}=${json[k]} but testing port ${opts.port}`);
  }
  if (extra.length) warn('config.remote_keys', extra.join('; '));

  return { pin, token, path: cfgPath, raw: json };
}

// ------------------------------------------------------------------- 1. /api/info

async function testInfo() {
  const res = await httpRequest({ reqPath: '/api/info' });
  if (res.error) {
    fail('info.request', `no response: ${res.error}${res.timedOut ? ' (timeout)' : ''} (elapsed ${res.elapsedMs} ms)`);
    return null;
  }
  if (res.status !== 200) {
    fail('info.status', `expected 200, got ${res.status}; body=${describe(res.bodyText.slice(0, 200))}`);
    return res.json;
  }
  const j = bodyJson(res);
  if (!bodyIsJson(res)) { fail('info.json', jsonProblem(res)); return null; }
  pass('info.status', `200 in ${res.elapsedMs} ms`);

  const problems = [];
  checkBool(j, 'ok', 'info', problems);
  checkString(j, 'app', 'info', problems, false);
  checkNumber(j, 'api', 'info', problems);
  checkString(j, 'version', 'info', problems, false);
  checkString(j, 'device', 'info', problems, false);
  checkNumber(j, 'port', 'info', problems);
  checkBool(j, 'pairing', 'info', problems);
  if (problems.length) fail('info.fields', problems.join('; '));
  else pass('info.fields', 'ok/app/api/version/device/port/pairing present with expected types');

  if (j.ok === true) pass('info.ok_true'); else fail('info.ok', `ok=${describe(j.ok)}, expected true`);
  if (j.app === APP_NAME) pass('info.app', `app=${describe(j.app)}`); else fail('info.app', `expected ${describe(APP_NAME)}, got ${describe(j.app)}`);
  if (j.api === API_VERSION) pass('info.api', `api=${j.api}`); else fail('info.api', `expected ${API_VERSION}, got ${describe(j.api)}`);
  if (j.port === opts.port) pass('info.port', `port=${j.port}`); else fail('info.port', `expected ${opts.port}, got ${describe(j.port)}`);
  if (j.pairing === true) pass('info.pairing', 'pairing=true'); else fail('info.pairing', `pairing=${describe(j.pairing)}, expected true`);

  checkDeviceField(j.device, 'info');
  checkVersionField(j.version, 'info');

  const ct = String(res.headers['content-type'] || '');
  if (ct.toLowerCase().includes('application/json')) pass('info.content_type', ct);
  else warn('info.content_type', `Content-Type=${describe(ct)} (expected application/json; docs say JSON bodies)`);

  discovered.app = j.app;
  discovered.version = j.version;
  discovered.device = j.device;
  discovered.port = j.port;
  discovered.infoLatencyMs = res.elapsedMs;
  return j;
}

// ------------------------------------------------------------------- 2. /api/pair

function wrongPin(realPin, salt = 0) {
  let n = (Number(realPin || '000000') + 13579 + salt * 2753) % 1000000;
  let s = String(n).padStart(6, '0');
  if (realPin && s === realPin) s = String((n + 1) % 1000000).padStart(6, '0');
  return s;
}

async function pair(body, { token = null } = {}) {
  return httpRequest({ method: 'POST', reqPath: '/api/pair', body: JSON.stringify(body), token });
}

function checkPairError(res, id, expectedStatus, expectedError) {
  if (res.error) return fail(id, `no response: ${res.error}${res.timedOut ? ' (timeout)' : ''}`);
  if (res.status !== expectedStatus) {
    return fail(id, `expected HTTP ${expectedStatus}${expectedError ? ` ${expectedError}` : ''}, got ${res.status}; body=${describe(res.bodyText.slice(0, 200))}`);
  }
  if (!bodyIsJson(res)) return fail(id, jsonProblem(res));
  const j = res.json;
  const problems = [];
  if (j.ok !== false) problems.push(`ok=${describe(j.ok)} (expected false)`);
  if (expectedError && j.error !== expectedError) problems.push(`error=${describe(j.error)} (expected ${expectedError})`);
  else if (!expectedError && typeof j.error !== 'string') problems.push('missing machine-readable error string');
  if (problems.length) fail(id, problems.join('; '));
  else pass(id, `${res.status} ${j.error}`);
}

async function testPairing(cfg) {
  const out = { lockedAtStart: false, pairedToken: null };
  if (!cfg.pin) {
    skip('pair.*', 'remote_pin unavailable - cannot test pairing');
    for (const id of ['pair.malformed_json', 'pair.non_digit_pin', 'pair.wrong_pin', 'pair.ok', 'pair.repeat', 'pair.token_length']) skip(id, 'no PIN');
    return out;
  }
  const realPin = cfg.pin;

  // malformed JSON -> 400 bad_request
  {
    const res = await pairRaw('{');
    checkPairError(res, 'pair.malformed_json', 400, 'bad_request');
  }
  // non-6-digit PIN -> 400 bad_request
  {
    const res = await pair({ pin: '12345', name: 'QA' });
    checkPairError(res, 'pair.non_digit_pin', 400, 'bad_request');
  }
  // wrong PIN -> 401 invalid_pin
  {
    const res = await pair({ pin: wrongPin(realPin, 1), name: 'QA' });
    if (res.status === 429) {
      out.lockedAtStart = true;
      fail('pair.wrong_pin', 'pairing already rate-limited (429) - a previous run locked it; wait ~30 s and rerun');
    } else {
      checkPairError(res, 'pair.wrong_pin', 401, 'invalid_pin');
    }
  }
  if (out.lockedAtStart) {
    for (const id of ['pair.ok', 'pair.repeat', 'pair.token_length', 'pair.device', 'pair.api']) skip(id, 'pairing locked at start');
    return out;
  }

  // correct PIN -> 200, token
  {
    const res = await pair({ pin: realPin, name: 'QA Verifier' });
    if (res.error) { fail('pair.ok', `no response: ${res.error}${res.timedOut ? ' (timeout)' : ''}`); return out; }
    if (res.status !== 200) {
      fail('pair.ok', `expected 200 with correct PIN, got ${res.status}; body=${describe(res.bodyText.slice(0, 200))}`);
      return out;
    }
    if (!bodyIsJson(res)) { fail('pair.ok', jsonProblem(res)); return out; }
    const j = res.json;
    const ok = j.ok === true;
    const tokenOk = typeof j.token === 'string' && EXPECTED_TOKEN_RE.test(j.token);
    if (ok && tokenOk) pass('pair.ok', `200, 64-hex token in ${res.elapsedMs} ms`);
    else if (!ok) fail('pair.ok', `ok=${describe(j.ok)} (expected true)`);
    else fail('pair.token_length', `token=${describe(j.token)} is not 64 lowercase hex chars`);

    if (tokenOk) {
      out.pairedToken = j.token;
      if (!cfg.token) {
        warn('pair.token_matches_config', 'config has no remote_token to compare against');
      } else if (j.token === cfg.token) {
        pass('pair.token_matches_config', 'pair token equals config remote_token (persistent token contract)');
      } else {
        fail('pair.token_matches_config', `pair returned token ${j.token.slice(0, 8)}... but config remote_token is ${cfg.token.slice(0, 8)}... (docs: token is persistent and stored in config)`);
      }
    }
    checkDeviceField(j.device, 'pair');
    if (j.api === API_VERSION) pass('pair.api', `api=${j.api}`); else fail('pair.api', `expected ${API_VERSION}, got ${describe(j.api)}`);

    // repeat pairing must stay valid + stable
    const again = await pair({ pin: realPin, name: 'QA Verifier 2' });
    if (again.error || again.status !== 200 || !bodyIsJson(again)) {
      fail('pair.repeat', `repeat pair failed: status=${again.status} error=${again.error || ''}; body=${describe(again.bodyText.slice(0, 120))}`);
    } else if (out.pairedToken && again.json.token === out.pairedToken) {
      pass('pair.repeat', 'repeat pairing returns the same persistent token');
    } else {
      fail('pair.repeat', `repeat pairing returned a different token (${describe(String(again.json.token).slice(0, 8))}... vs ${describe(String(out.pairedToken).slice(0, 8))}...)`);
    }
  }
  return out;
}

// Pair with a raw body (needed for malformed JSON; httpRequest stringifies anyway).
async function pairRaw(rawBody) {
  return httpRequest({ method: 'POST', reqPath: '/api/pair', body: rawBody });
}

// ---------------------------------------------------------------- 3. auth / state

async function testAuth(cfg) {
  const tok = cfg.token;
  if (!tok) { skip('auth.*', 'no config token - cannot test token auth'); return; }
  const wrong = 'f'.repeat(64) === tok ? 'e'.repeat(64) : 'f'.repeat(64);
  {
    const res = await httpRequest({ reqPath: '/api/state' });
    checkAuthError(res, 'auth.state_no_token');
  }
  {
    const res = await httpRequest({ reqPath: '/api/state', token: wrong });
    checkAuthError(res, 'auth.state_wrong_token');
  }
  {
    const res = await httpRequest({ reqPath: '/api/state', token: '' });
    checkAuthError(res, 'auth.state_empty_token');
  }
  {
    const res = await httpRequest({ reqPath: '/api/ping' });
    checkAuthError(res, 'auth.ping_no_token');
  }
  {
    const res = await httpRequest({ method: 'POST', reqPath: '/api/command', body: JSON.stringify({ cmd: 'toggle' }) });
    checkAuthError(res, 'auth.command_no_token');
  }
  // lowercase header name must work (HTTP headers are case-insensitive)
  {
    const res = await httpRequest({ reqPath: '/api/ping', headers: { 'x-pear-token': tok } });
    if (res.status === 200 && bodyIsJson(res) && res.json.ok === true) pass('auth.lowercase_header', 'X-Pear-Token name is case-insensitive');
    else warn('auth.lowercase_header', `lowercase x-pear-token got status ${res.status} (header names should be case-insensitive; Android sends the canonical case)`);
  }
}

function checkAuthError(res, id) {
  if (res.error) return fail(id, `no response: ${res.error}${res.timedOut ? ' (timeout)' : ''}`);
  if (res.status !== 401) {
    return fail(id, `expected 401 unauthorized, got ${res.status}; body=${describe(res.bodyText.slice(0, 200))}`);
  }
  if (!bodyIsJson(res)) return fail(id, jsonProblem(res));
  if (res.json.ok !== false) return fail(id, `ok=${describe(res.json.ok)} (expected false)`);
  if (res.json.error !== 'unauthorized') return warn(id, `401 but error=${describe(res.json.error)} (docs specify "unauthorized")`);
  pass(id, '401 unauthorized');
}

async function testState(cfg) {
  if (!cfg.token) { skip('state.*', 'no config token'); return null; }
  const res = await httpRequest({ reqPath: '/api/state', token: cfg.token });
  if (res.error) { fail('state.request', `no response: ${res.error}${res.timedOut ? ' (timeout)' : ''}`); return null; }
  if (res.status !== 200) { fail('state.status', `expected 200, got ${res.status}; body=${describe(res.bodyText.slice(0, 200))}`); return null; }
  if (!bodyIsJson(res)) { fail('state.json', jsonProblem(res)); return null; }
  pass('state.status', `200 in ${res.elapsedMs} ms`);

  const j = res.json;
  const core = [];
  if (j.ok !== true) core.push(`ok=${describe(j.ok)} (expected true)`);
  for (const k of ['hasTrack', 'playing', 'muted']) checkBool(j, k, 'state', core);
  if (j.api !== API_VERSION) core.push(`api should be ${API_VERSION}, got ${describe(j.api)}`);
  for (const k of ['device', 'version']) checkString(j, k, 'state', core, false);
  if (core.length) fail('state.core_fields', core.join('; '));
  else pass('state.core_fields', 'ok/hasTrack/playing/muted/api/device/version present with expected types');

  const track = [];
  if (!isPlainObject(j.track)) track.push(`track should be an object, got ${typeof j.track}`);
  else for (const k of ['title', 'artist', 'album', 'art']) checkString(j.track, k, 'state.track', track);
  if (track.length) fail('state.track_fields', track.join('; '));
  else pass('state.track_fields', 'track.title/artist/album/art are strings');

  const nums = [];
  checkNumber(j, 'position', 'state', nums, { min: 0 });
  checkNumber(j, 'duration', 'state', nums, { min: 0 });
  if (typeof j.volume === 'number') {
    if (!Number.isInteger(j.volume)) nums.push(`volume should be an integer 0..100, got ${j.volume}`);
    else if (j.volume < 0 || j.volume > 100) nums.push(`volume should be 0..100, got ${j.volume}`);
  } else nums.push(`volume should be an integer 0..100, got ${typeof j.volume} (${describe(j.volume)})`);
  if (nums.length) fail('state.numbers', nums.join('; '));
  else pass('state.numbers', `position=${j.position} duration=${j.duration} volume=${j.volume} (types/ranges ok)`);

  if (typeof j.position === 'number' && typeof j.duration === 'number' && j.duration > 0 && j.position > j.duration + 5) {
    fail('state.position_sanity', `position=${j.position} exceeds duration=${j.duration} by more than 5 s`);
  } else if (typeof j.position === 'number' && typeof j.duration === 'number' && j.duration > 0) {
    pass('state.position_sanity', `position ${j.position} within duration ${j.duration}`);
  } else {
    warn('state.position_sanity', `duration=${describe(j.duration)} (0/unknown) - position upper bound not applicable`);
  }

  if (isPlainObject(j.track) && typeof j.track.art === 'string') {
    if (j.track.art === '' || /^https:\/\//i.test(j.track.art)) pass('state.art_scheme', j.track.art === '' ? 'empty art allowed' : 'https artwork URL');
    else fail('state.art_scheme', `art must be https:// or empty, got ${describe(j.track.art)}`);
  }
  if (j.hasTrack === false) {
    if (j.track && j.track.title === '') pass('state.no_track_shape', 'hasTrack=false and title="" (docs "Nothing playing")');
    else warn('state.no_track_shape', `hasTrack=false but title=${describe(j.track && j.track.title)} (docs: empty title)`);
    if (j.track && (j.track.artist !== '' || j.track.album !== '')) warn('state.no_track_strings', 'hasTrack=false but artist/album not empty (docs: empty strings)');
  } else if (j.hasTrack === true) {
    if (j.track && j.track.title === '') warn('state.track_title', 'hasTrack=true but title is empty (expected metadata)');
  }
  checkDeviceField(j.device, 'state');
  if (discovered.version !== undefined && j.version !== discovered.version) {
    fail('state.version_consistent', `/api/info version=${discovered.version} but /api/state version=${j.version}`);
  }
  if (discovered.device !== undefined && j.device !== discovered.device) {
    fail('state.device_consistent', `/api/info device=${discovered.device} but /api/state device=${j.device}`);
  }

  // second poll: no state flapping / auth stays valid
  const res2 = await httpRequest({ reqPath: '/api/state', token: cfg.token });
  if (res2.status === 200 && bodyIsJson(res2) && res2.json.ok === true) {
    pass('state.second_poll', `second poll 200 in ${res2.elapsedMs} ms`);
    const a = j, b = res2.json;
    if (a.volume !== b.volume || a.muted !== b.muted || a.device !== b.device) {
      warn('state.stable', `volume/muted/device changed between polls (${a.volume}/${a.muted} -> ${b.volume}/${b.muted}) without a command`);
    } else if (typeof a.position === 'number' && typeof b.position === 'number' && b.position < a.position - 2.5 && a.playing && b.playing) {
      warn('state.monotonic', `position went backwards while playing (${a.position} -> ${b.position})`);
    } else {
      pass('state.stable', 'volume/muted/device stable across polls');
    }
  } else {
    fail('state.second_poll', `second poll failed: status=${res2.status} error=${res2.error || ''}`);
  }
  return j;
}

async function testPing(cfg) {
  if (!cfg.token) { skip('ping.ok', 'no config token'); return; }
  const res = await httpRequest({ reqPath: '/api/ping', token: cfg.token });
  if (res.error) { fail('ping.ok', `no response: ${res.error}${res.timedOut ? ' (timeout)' : ''}`); return; }
  if (res.status !== 200) { fail('ping.ok', `expected 200, got ${res.status}; body=${describe(res.bodyText.slice(0, 120))}`); return; }
  if (!bodyIsJson(res) || res.json.ok !== true) { fail('ping.ok', `expected {"ok":true}, got ${describe(res.bodyText.slice(0, 120))}`); return; }
  pass('ping.ok', `200 {"ok":true} in ${res.elapsedMs} ms`);
}

// ------------------------------------------------------------------- 4. commands

const COMMANDS = [
  { cmd: 'play' },
  { cmd: 'pause' },
  { cmd: 'toggle' },
  { cmd: 'next' },
  { cmd: 'prev' },
  { cmd: 'seek', arg: 120 },
  { cmd: 'back' },
  { cmd: 'forward' },
  { cmd: 'volume', arg: 50 },
  { cmd: 'volume', arg: 0 },
  { cmd: 'mute', arg: 1 },
  { cmd: 'mute', arg: 0 },
  { cmd: 'mute' },
  { cmd: 'show' },
];

async function testCommands(cfg) {
  if (!cfg.token) { skip('command.*', 'no config token'); return; }
  const latencies = [];
  let allOk = true;
  const lines = [];
  for (const c of COMMANDS) {
    const body = c.arg === undefined ? { cmd: c.cmd } : { cmd: c.cmd, arg: c.arg };
    const res = await httpRequest({ method: 'POST', reqPath: '/api/command', body: JSON.stringify(body), token: cfg.token });
    latencies.push(res.elapsedMs);
    const label = c.arg === undefined ? c.cmd : `${c.cmd}(${c.arg})`;
    if (res.error) { fail(`command.${label}`, `no response: ${res.error}${res.timedOut ? ' (timeout)' : ''}`); allOk = false; continue; }
    if (res.status !== 200) { fail(`command.${label}`, `expected 200, got ${res.status}; body=${describe(res.bodyText.slice(0, 160))}`); allOk = false; continue; }
    if (!bodyIsJson(res)) { fail(`command.${label}`, jsonProblem(res)); allOk = false; continue; }
    if (res.json.ok !== true) { fail(`command.${label}`, `ok=${describe(res.json.ok)} (expected true); body=${describe(res.bodyText.slice(0, 160))}`); allOk = false; continue; }
    if (res.json.cmd !== c.cmd) { fail(`command.${label}`, `echoed cmd=${describe(res.json.cmd)} (expected ${describe(c.cmd)}); body=${describe(res.bodyText.slice(0, 160))}`); allOk = false; continue; }
    lines.push(`${label}=${res.elapsedMs}ms`);
  }
  if (allOk) pass('command.all', `all ${COMMANDS.length} protocol commands returned 200 {"ok":true,"cmd":...}`);
  const max = latencies.length ? Math.max(...latencies) : 0;
  const total = latencies.reduce((a, b) => a + b, 0);
  const avg = latencies.length ? total / latencies.length : 0;
  if (max > 1500) fail('command.latency', `slowest command round-trip ${max} ms (max avg ${avg.toFixed(1)} ms) - docs target <300 ms on LAN`);
  else if (max > 300) warn('command.latency', `slowest command round-trip ${max} ms (avg ${avg.toFixed(1)} ms) - docs target <300 ms on LAN`);
  else pass('command.latency', `slowest command ${max} ms, avg ${avg.toFixed(1)} ms (target <300 ms)`);
  info('command.transcript', lines.join(' '));

  // malformed command bodies
  const bad = [
    { id: 'command.unknown_cmd', body: JSON.stringify({ cmd: 'definitely_not_a_command' }), expect: 400, errorIn: ['bad_command'] },
    { id: 'command.missing_cmd', body: JSON.stringify({ arg: 1 }), expect: 400, errorIn: ['bad_command', 'bad_request'] },
    { id: 'command.malformed_json', body: '{', expect: 400, errorIn: ['bad_command', 'bad_request'] },
    { id: 'command.arg_wrong_type', body: JSON.stringify({ cmd: 'seek', arg: 'not-a-number' }), expect: 400, errorIn: ['bad_command', 'bad_request'] },
  ];
  for (const t of bad) {
    const res = await httpRequest({ method: 'POST', reqPath: '/api/command', body: t.body, token: cfg.token });
    if (res.error) { fail(t.id, `no response: ${res.error}${res.timedOut ? ' (timeout)' : ''}`); continue; }
    if (res.status !== t.expect) { fail(t.id, `expected ${t.expect}, got ${res.status}; body=${describe(res.bodyText.slice(0, 160))}`); continue; }
    if (!bodyIsJson(res)) { fail(t.id, jsonProblem(res)); continue; }
    if (res.json.ok !== false) { fail(t.id, `ok=${describe(res.json.ok)} (expected false)`); continue; }
    if (typeof res.json.error !== 'string') { warn(t.id, `400 but no machine-readable error string; body=${describe(res.bodyText.slice(0, 160))}`); continue; }
    if (!t.errorIn.includes(res.json.error)) { warn(t.id, `400 but error=${describe(res.json.error)} (expected ${t.errorIn.join('/')})`); continue; }
    pass(t.id, `400 ${res.json.error}`);
  }

  // out-of-range volume: docs table says 0..100; behaviour for 150 is unspecified.
  {
    const res = await httpRequest({ method: 'POST', reqPath: '/api/command', body: JSON.stringify({ cmd: 'volume', arg: 150 }), token: cfg.token });
    if (res.error) warn('command.volume_out_of_range', `no response: ${res.error}`);
    else if (res.status === 200 && bodyIsJson(res) && res.json.ok === true) warn('command.volume_out_of_range', 'volume=150 accepted (200) - docs scope it 0..100; clamping is acceptable, note behavior');
    else if (res.status === 400) pass('command.volume_out_of_range', 'volume=150 rejected with 400');
    else warn('command.volume_out_of_range', `unexpected status ${res.status} for volume=150`);
  }
}

// ------------------------------------------------------- 5. HTTP edge / robustness

async function testHttpEdges(cfg) {
  const tok = cfg.token;

  // unknown path -> 404 + JSON error
  {
    const res = await httpRequest({ reqPath: '/api/definitely-not-a-route', token: tok });
    if (res.error) fail('http.unknown_path', `no response: ${res.error}${res.timedOut ? ' (timeout)' : ''}`);
    else if (res.status !== 404) fail('http.unknown_path', `expected 404, got ${res.status}; body=${describe(res.bodyText.slice(0, 160))}`);
    else if (!bodyIsJson(res) || typeof res.json.error !== 'string') warn('http.unknown_path', `404 but no JSON error string; body=${describe(res.bodyText.slice(0, 160))}`);
    else pass('http.unknown_path', `404 {"error":${describe(res.json.error)}}`);
  }

  // unknown methods on known routes -> 4xx (405 preferred), never 2xx/5xx/hang
  const methodCases = [
    { id: 'http.method_put_state', method: 'PUT', reqPath: '/api/state', token: tok },
    { id: 'http.method_delete_command', method: 'DELETE', reqPath: '/api/command', token: tok },
    { id: 'http.method_post_info', method: 'POST', reqPath: '/api/info', token: null, body: '{}' },
    { id: 'http.method_get_pair', method: 'GET', reqPath: '/api/pair', token: null },
  ];
  for (const m of methodCases) {
    const res = await httpRequest({ method: m.method, reqPath: m.reqPath, token: m.token, body: m.body ?? null });
    if (res.error) { fail(m.id, `no response: ${res.error}${res.timedOut ? ' (timeout)' : ''}`); continue; }
    if (res.status >= 200 && res.status < 300) { fail(m.id, `${m.method} ${m.reqPath} unexpectedly succeeded (${res.status}); body=${describe(res.bodyText.slice(0, 160))}`); continue; }
    if (res.status >= 500) { fail(m.id, `${m.method} ${m.reqPath} returned ${res.status} (server error); body=${describe(res.bodyText.slice(0, 160))}`); continue; }
    if (res.status < 400) { fail(m.id, `${m.method} ${m.reqPath} returned ${res.status} (expected 4xx)`); continue; }
    if (bodyIsJson(res) && typeof res.json.error === 'string') pass(m.id, `${res.status} ${res.json.error}`);
    else warn(m.id, `${res.status} but no machine-readable JSON error; body=${describe(res.bodyText.slice(0, 160))}`);
  }

  // malformed request line (no method/target/version): must be answered 4xx or the
  // connection closed, never hang
  {
    const r = await rawRequest('NOT A VALID REQUEST LINE\r\n\r\n');
    if (r.timedOut) fail('http.malformed_request_line', `server hung for ${r.elapsedMs} ms on a garbage request line (thread leak / no write timeout)`);
    else if (r.closed && !r.raw) pass('http.malformed_request_line', 'server closed connection on garbage request line');
    else {
      const parsed = parseRawResponse(r.raw);
      if (parsed.status >= 400 && parsed.status < 500) pass('http.malformed_request_line', `HTTP ${parsed.status}`);
      else if (parsed.status >= 200 && parsed.status < 300) warn('http.malformed_request_line', `garbage request line answered HTTP ${parsed.status}`);
      else warn('http.malformed_request_line', `unexpected response: ${describe(r.raw.slice(0, 160))}`);
    }
  }

  // wrong Content-Length (declared larger than sent): must 4xx or close, never hang.
  // The thread-per-connection design gives the server a bounded read timeout; a correct
  // implementation may answer only after that timeout (remote.rs uses 5 s), so allow 7 s
  // here and flag a slow-but-bounded rejection as a WARN.
  {
    const reqText =
      'POST /api/pair HTTP/1.1\r\n' +
      `Host: ${opts.host}:${opts.port}\r\n` +
      'Content-Type: application/json\r\n' +
      'Content-Length: 500\r\n' +
      'Connection: close\r\n\r\n' +
      '{"pin":"000000"}';
    const r = await rawRequest(reqText, { timeoutMs: 7000 });
    if (r.timedOut) {
      fail('http.wrong_content_length_large', `server did not answer within ${r.elapsedMs} ms when Content-Length exceeded the body (expected 400/close; connection or thread hangs)`);
    } else if (r.closed && !r.raw) {
      pass('http.wrong_content_length_large', `server closed the connection after ${r.elapsedMs} ms`);
    } else {
      const parsed = parseRawResponse(r.raw);
      if (parsed.status >= 400 && parsed.status < 500) {
        pass('http.wrong_content_length_large', `HTTP ${parsed.status} in ${r.elapsedMs} ms`);
        if (r.elapsedMs > 3500) {
          warn('http.wrong_content_length_large_slow', `rejection took ${r.elapsedMs} ms (bounded by the server read timeout; acceptable but slow for a phone)`);
        }
      } else {
        fail('http.wrong_content_length_large', `unexpected response HTTP ${parsed.status}: ${describe(r.raw.slice(0, 160))}`);
      }
    }
  }

  // wrong Content-Length (declared smaller than sent): trailing bytes must not wedge the server
  {
    const body = JSON.stringify({ pin: '000000', name: 'x' });
    const reqText =
      'POST /api/pair HTTP/1.1\r\n' +
      `Host: ${opts.host}:${opts.port}\r\n` +
      'Content-Type: application/json\r\n' +
      'Content-Length: 5\r\n' +
      'Connection: close\r\n\r\n' +
      body;
    const r = await rawRequest(reqText, { timeoutMs: 7000 });
    if (r.timedOut) fail('http.wrong_content_length_small', `server hung ${r.elapsedMs} ms (expected 400/close)`);
    else pass('http.wrong_content_length_small', `server answered/closed in ${r.elapsedMs} ms without hanging`);
  }

  // Connection: close contract + JSON content type, observed on a raw response
  {
    const r = await rawRequest(
      `GET /api/info HTTP/1.1\r\nHost: ${opts.host}:${opts.port}\r\nConnection: close\r\n\r\n`,
    );
    if (r.timedOut) { fail('http.connection_close', 'no response'); return; }
    const parsed = parseRawResponse(r.raw);
    if (parsed.status !== 200) { warn('http.connection_close', `expected 200, got ${parsed.status}`); return; }
    const conn = parsed.headers['connection'] || '';
    if (conn.toLowerCase().includes('close')) pass('http.connection_close', `Connection: ${conn}`);
    else if (r.closed) warn('http.connection_close', 'server closed the socket but sent no "Connection: close" header (docs transport table)');
    else warn('http.connection_close', `no Connection: close header and socket stayed open (header=${describe(conn)})`);

    const ct = parsed.headers['content-type'] || '';
    if (ct.toLowerCase().includes('application/json')) pass('http.json_content_type', `Content-Type: ${ct}`);
    else warn('http.json_content_type', `Content-Type is ${describe(ct)} (docs: JSON bodies)`);
    // body must be valid UTF-8 JSON
    try { JSON.parse(parsed.body); pass('http.body_utf8_json', 'raw body parses as JSON'); }
    catch (e) { fail('http.body_utf8_json', `raw body is not valid JSON: ${e.message}`); }
  }
}

// --------------------------------------------------------------- 6. concurrency

async function testConcurrency(cfg) {
  if (!cfg.token) { skip('concurrency.*', 'no config token'); return; }
  const n = 20;
  const started = nowMs();
  const responses = await Promise.all(
    Array.from({ length: n }, () => httpRequest({ reqPath: '/api/state', token: cfg.token, timeoutMs: 4000 })),
  );
  const elapsed = nowMs() - started;
  const bad = responses.filter((r) => r.status !== 200 || !bodyIsJson(r) || r.json.ok !== true);
  if (bad.length) {
    fail('concurrency.20_state', `${bad.length}/${n} concurrent /api/state requests failed (statuses: ${responses.map((r) => r.status).join(',')}) in ${elapsed} ms`);
  } else if (elapsed >= 2000) {
    fail('concurrency.20_state', `${n} concurrent /api/state requests all 200 but took ${elapsed} ms (target <2000 ms)`);
  } else {
    pass('concurrency.20_state', `${n} concurrent /api/state requests all 200 in ${elapsed} ms (<2000 ms)`);
  }
  const maxOne = Math.max(...responses.map((r) => r.elapsedMs));
  info('concurrency.latency', `max single-request latency ${maxOne} ms, total ${elapsed} ms`);
}

// ------------------------------------------------------------ 7. UDP discovery

function udpSend({ targetHost, targetPort, payload, timeoutMs = 2500, collectMs = 1000, broadcast = false }) {
  return new Promise((resolve) => {
    const sock = dgram.createSocket('udp4');
    const received = [];
    const started = nowMs();
    let firstWait = null;
    let collectTimer = null;
    let poll = null;
    let closed = false;
    const finish = () => {
      if (closed) return;
      closed = true;
      if (firstWait) clearTimeout(firstWait);
      if (collectTimer) clearTimeout(collectTimer);
      if (poll) clearInterval(poll);
      try { sock.close(); } catch {}
      resolve({ received, elapsedMs: nowMs() - started });
    };
    sock.on('message', (msg, rinfo) => {
      received.push({ text: msg.toString('utf8'), bytes: msg.length, address: rinfo.address, port: rinfo.port, at: nowMs() - started });
    });
    sock.on('error', (e) => { received.push({ error: e.code || e.message }); finish(); });
    sock.bind(0, '0.0.0.0', () => {
      try { if (broadcast) sock.setBroadcast(true); } catch {}
      // Wait for the first datagram up to timeoutMs, then a short window to catch duplicates.
      firstWait = setTimeout(finish, timeoutMs);
      poll = setInterval(() => {
        if (received.some((r) => r.text) || received.some((r) => r.sendError || r.error)) {
          clearInterval(poll);
          poll = null;
          clearTimeout(firstWait);
          firstWait = null;
          collectTimer = setTimeout(finish, collectMs);
        }
      }, 20);
      sock.send(payload, targetPort, targetHost, (err) => {
        if (err) { received.push({ sendError: err.code || err.message }); finish(); }
      });
    });
  });
}

function checkDiscoveryMessage(r, where, expectedPort) {
  const problems = [];
  const warnings = [];
  let j = null;
  try { j = JSON.parse(r.text); } catch (e) { problems.push(`datagram is not JSON (${e.message}): ${describe(r.text.slice(0, 200))}`); }
  if (j && !isPlainObject(j)) problems.push('datagram JSON is not an object');
  if (j) {
    if (j.app !== APP_NAME) problems.push(`app=${describe(j.app)} (expected ${describe(APP_NAME)})`);
    if (j.api !== API_VERSION) problems.push(`api=${describe(j.api)} (expected ${API_VERSION})`);
    if (typeof j.version !== 'string' || j.version.length === 0) problems.push(`version missing/not string: ${describe(j.version)}`);
    if (typeof j.device !== 'string' || j.device.length === 0) problems.push(`device missing/not string: ${describe(j.device)}`);
    else if (opts.expectDevice && j.device !== opts.expectDevice) problems.push(`device=${describe(j.device)} (expected COMPUTERNAME ${describe(opts.expectDevice)})`);
    if (j.port !== expectedPort) problems.push(`port=${describe(j.port)} (expected HTTP port ${expectedPort})`);
    if (j.pairing !== true) problems.push(`pairing=${describe(j.pairing)} (expected true in v1)`);
  }
  if (problems.length) fail(where, problems.join('; '));
  else pass(where, `well-formed discovery answer from ${r.address}:${r.port} (${r.bytes} bytes)`);
  return { j, problems, warnings };
}

async function testDiscovery() {
  if (opts.skipUdp) {
    skip('udp.discovery', '--skip-udp given');
    return;
  }
  const targetHost = opts.udpHost;
  const payload = Buffer.from(DISCOVERY_PAYLOAD, 'ascii');

  // Unicast to the host: the responder binds 0.0.0.0:8766, so this must work even when
  // broadcast loopback is blocked by the OS/firewall.
  const uni = await udpSend({ targetHost, targetPort: opts.udpPort, payload, timeoutMs: 2500, collectMs: 1000 });
  const answers = uni.received.filter((r) => typeof r.text === 'string');
  const errors = uni.received.filter((r) => r.error || r.sendError);
  if (errors.length) info('udp.send_notes', errors.map((e) => e.error || e.sendError).join(', '));
  if (answers.length === 0) {
    fail('udp.discovery', `no discovery datagram from ${targetHost}:${opts.udpPort} within ~2.5 s (sent ${payload.length}-byte "${DISCOVERY_PAYLOAD}"${errors.length ? `; socket notes: ${errors.map((e) => e.error || e.sendError).join(',')}` : ''})`);
  } else {
    if (answers.length === 1) pass('udp.answers_once', 'exactly one answer to one discovery packet');
    else fail('udp.answers_once', `got ${answers.length} answers to one discovery packet (docs: answers once)`);
    checkDiscoveryMessage(answers[0], 'udp.discovery', opts.port);
    if (answers[0].port !== opts.udpPort) {
      warn('udp.reply_source_port', `reply came from source port ${answers[0].port}, not ${opts.udpPort} (phone derives IP only, so harmless; docs imply the responder answers from 8766)`);
    }
    const expectedAddr = opts.host === 'localhost' ? null : opts.host;
    if (expectedAddr && answers[0].address !== expectedAddr) {
      warn('udp.reply_source_ip', `reply source IP ${answers[0].address} differs from target ${expectedAddr} (phone derives the PC address from this)`);
    } else if (expectedAddr) {
      pass('udp.reply_source_ip', `reply source IP ${answers[0].address}`);
    }
  }

  // Broadcast: the documented phone behaviour is 255.255.255.255:8766. Some Windows
  // configurations do not loop broadcast back to a local listener, so this is advisory.
  const bcast = await udpSend({ targetHost: '255.255.255.255', targetPort: opts.udpPort, payload, timeoutMs: 1800, collectMs: 600, broadcast: true });
  const banswers = bcast.received.filter((r) => typeof r.text === 'string');
  if (banswers.length) {
    const r = banswers[0];
    let ok = true;
    try {
      const j = JSON.parse(r.text);
      ok = isPlainObject(j) && j.app === APP_NAME && j.api === API_VERSION && j.port === opts.port;
    } catch { ok = false; }
    if (ok) pass('udp.broadcast', `255.255.255.255 answered (${r.bytes} bytes from ${r.address}:${r.port})`);
    else warn('udp.broadcast', `broadcast got a malformed answer: ${describe(r.text.slice(0, 200))}`);
  } else {
    warn('udp.broadcast', 'no answer to 255.255.255.255 from this machine (advisory: many Windows stacks do not loop broadcast back; phones broadcast from another host and are unaffected)');
  }

  // Wrong payload must be ignored by a v1 responder.
  const wrongPayload = Buffer.from('PEARLITE_DISCOVER/2', 'ascii');
  const wrong = await udpSend({ targetHost, targetPort: opts.udpPort, payload: wrongPayload, timeoutMs: 1200, collectMs: 300 });
  const wrongAnswers = wrong.received.filter((r) => typeof r.text === 'string');
  if (wrongAnswers.length === 0) pass('udp.wrong_payload', 'wrong discovery payload ignored');
  else warn('udp.wrong_payload', `responded to "PEARLITE_DISCOVER/2" (${wrongAnswers.length} datagram(s)); harmless but not v1 behaviour`);
}

// --------------------------------------------------------- 8. PIN rate limit (last)

async function testRateLimit(cfg) {
  if (opts.skipRateLimit) { skip('rate_limit.*', '--skip-rate-limit given (pairing left usable)'); return; }
  if (!cfg.pin) { skip('rate_limit.*', 'no PIN'); return; }
  console.log('');
  info('rate_limit.note', 'testing PIN lockout LAST: pairing will stay locked for ~30 s after this');
  const statuses = [];
  let locked = null;
  for (let i = 1; i <= 8; i++) {
    const res = await pair({ pin: wrongPin(cfg.pin, 100 + i), name: 'QA brute force' });
    if (res.error) { fail('rate_limit.request', `request ${i} failed: ${res.error}${res.timedOut ? ' (timeout)' : ''}`); return; }
    statuses.push(res.status);
    if (res.status === 429) {
      locked = res;
      break;
    }
    if (res.status !== 401) { fail('rate_limit.progression', `attempt ${i}: expected 401 invalid_pin or 429, got ${res.status}; body=${describe(res.bodyText.slice(0, 160))}`); return; }
  }
  if (!locked) {
    fail('rate_limit.lockout', `no 429 after 8 consecutive wrong PINs (statuses ${statuses.join(',')}); brute-force protection missing`);
    return;
  }
  const before = statuses.length - 1;
  pass('rate_limit.lockout', `429 after ${before} wrong PIN(s)`);

  if (!bodyIsJson(locked)) fail('rate_limit.body', jsonProblem(locked));
  else if (locked.json.ok !== false) fail('rate_limit.body', `ok=${describe(locked.json.ok)} (expected false)`);
  else if (locked.json.error !== 'too_many_attempts') fail('rate_limit.error', `error=${describe(locked.json.error)} (expected too_many_attempts)`);
  else pass('rate_limit.error', 'error=too_many_attempts');
  if (bodyIsJson(locked)) {
    if (typeof locked.json.retry_after !== 'number') fail('rate_limit.retry_after', `retry_after=${describe(locked.json.retry_after)} (expected number 30)`);
    else if (locked.json.retry_after !== 30) warn('rate_limit.retry_after', `retry_after=${locked.json.retry_after} (docs specify 30)`);
    else pass('rate_limit.retry_after', 'retry_after=30');
  }

  // Docs: "5 wrong PINs in a row". Allow the 429 on the 5th or 6th attempt; earlier lockout
  // can indicate the counter was not reset by a successful pairing earlier in this run.
  if (before >= 4) pass('rate_limit.threshold', `lockout after ${before} consecutive wrong attempts (docs: 5)`);
  else warn('rate_limit.threshold', `lockout after only ${before} wrong attempts - earlier successful pairing may not have reset the counter`);

  // While locked, what happens? Record behavior (docs imply further pairing waits).
  const during = await pair({ pin: cfg.pin, name: 'QA locked correct pin' });
  if (during.status === 429) pass('rate_limit.correct_pin_blocked', 'correct PIN also gets 429 while locked (docs: wait retry_after)');
  else if (during.status === 200) warn('rate_limit.correct_pin_blocked', 'correct PIN still pairs while locked: rate limit only delays wrong guesses (brute force still bounded; docs error table implies 429)');
  else warn('rate_limit.correct_pin_blocked', `correct PIN during lockout returned ${during.status}; body=${describe(during.bodyText.slice(0, 160))}`);

  // An existing phone token must keep working while pairing is locked.
  if (cfg.token) {
    const st = await httpRequest({ reqPath: '/api/state', token: cfg.token });
    if (st.status === 200) pass('rate_limit.state_unaffected', 'token-authenticated /api/state still works while pairing is locked');
    else warn('rate_limit.state_unaffected', `token /api/state got ${st.status} while pairing locked (paired phones would be disrupted; docs rate-limit only pairing)`);
  }
}

// ------------------------------------------------------------------------- main

async function main() {
  console.log('=== Pear Lite phone-remote protocol v1 verifier ===');
  console.log(`HTTP  : http://${opts.host}:${opts.port}`);
  console.log(`UDP   : ${opts.udpHost}:${opts.udpPort}`);
  console.log(`config: ${opts.config}`);
  console.log(`expect: device=${describe(opts.expectDevice)} api=${API_VERSION}`);
  console.log('');

  // Fast reachability probe so a stopped app produces one clear failure, not 20 timeouts.
  const probe = await httpRequest({ reqPath: '/api/info', timeoutMs: Math.min(2500, opts.timeoutMs) });
  if (probe.error) {
    fail('target.reachable', `cannot reach http://${opts.host}:${opts.port}/api/info (${probe.error}${probe.timedOut ? ', timeout' : ''}); is Pear Lite running with the remote enabled?`);
    finish();
    return;
  }

  const cfg = await loadConfig();
  await testInfo();
  const pairResult = await testPairing(cfg);
  if (pairResult.pairedToken && !cfg.token) {
    cfg.token = pairResult.pairedToken;
    warn('auth.using_pair_token', 'no config remote_token; continuing with the token returned by /api/pair');
  }
  // If the config token was not accepted by the endpoint (e.g. pair returned a different
  // token), keep testing with the working token but record the config/persistence defect.
  if (cfg.token && pairResult.pairedToken && cfg.token !== pairResult.pairedToken) {
    const probe = await httpRequest({ reqPath: '/api/ping', token: cfg.token });
    if (probe.status === 401) {
      fail('auth.config_token_rejected', 'config remote_token is rejected while the pairing token works (persisted token is wrong; phone re-pair needed after restart)');
      cfg.token = pairResult.pairedToken;
    }
  }

  await testAuth(cfg);
  const state = await testState(cfg);
  await testPing(cfg);
  await testCommands(cfg);
  await testHttpEdges(cfg);
  await testConcurrency(cfg);
  await testDiscovery();
  await testRateLimit(cfg);

  // Latency summary for phone UX target.
  if (state) {
    info('state.latency', `first state poll ${state ? 'ok' : ''} - see per-check timings`);
  }

  finish();
}

function finish() {
  const fails = results.filter((r) => r.status === 'FAIL');
  console.log('');
  console.log(`=== Summary: ${counts.PASS} PASS, ${counts.FAIL} FAIL, ${counts.WARN} WARN, ${counts.SKIP} SKIP ===`);
  if (fails.length) {
    console.log('');
    console.log('FAILURES:');
    for (const f of fails) console.log(`  - ${f.id}: ${f.detail}`);
  }
  if (!opts.skipRateLimit && results.some((r) => r.id.startsWith('rate_limit') && r.status !== 'SKIP')) {
    console.log('');
    console.log('NOTE: PIN pairing is now rate-limited for ~30 s. Wait before rerunning.');
  }
  if (opts.jsonOut) {
    try {
      fs.mkdirSync(path.dirname(path.resolve(opts.jsonOut)), { recursive: true });
      fs.writeFileSync(
        opts.jsonOut,
        JSON.stringify(
          {
            target: { host: opts.host, port: opts.port, udpHost: opts.udpHost, udpPort: opts.udpPort },
            config: opts.config,
            expectDevice: opts.expectDevice,
            finishedAt: new Date().toISOString(),
            counts,
            results,
          },
          null,
          2,
        ),
        'utf8',
      );
      console.log(`results JSON: ${opts.jsonOut}`);
    } catch (e) {
      console.log(`could not write --json-out ${opts.jsonOut}: ${e.message}`);
    }
  }
  process.exit(counts.FAIL > 0 ? 1 : 0);
}

main().catch((e) => {
  console.error('verifier crashed:', e && e.stack ? e.stack : e);
  process.exit(3);
});
