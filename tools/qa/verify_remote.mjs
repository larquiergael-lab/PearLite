#!/usr/bin/env node
// Checks a running Pear Lite against docs/phone-remote.md (protocol v2), from the outside.
//
//   PearLite.exe --phone-remote            (shows a PIN)
//   node tools/qa/verify_remote.mjs --pin 123456 [--host 127.0.0.1] [--port 8765] [--skip-udp]
//
// It pairs as "QA script", so remove it afterwards with "Unpair all phones" or in config.json.
// It pauses playback and sets the volume. Exit code 1 when anything fails. No npm packages needed.
import crypto from 'node:crypto';
import dgram from 'node:dgram';
import net from 'node:net';

const args = process.argv.slice(2);
const option = (name, fallback) => (args.includes(name) ? args[args.indexOf(name) + 1] : fallback);
const HOST = option('--host', '127.0.0.1');
const PORT = Number(option('--port', '8765'));
const PIN = option('--pin', '');
if (!/^\d{6}$/.test(PIN)) {
  console.error('Pass the PIN that "Phone remote…" shows: --pin 123456');
  process.exit(2);
}

let failures = 0;
const check = (name, ok, detail = '') => {
  if (!ok) failures++;
  console.log(`[${ok ? 'PASS' : 'FAIL'}] ${name}${ok || !detail ? '' : ` - ${detail}`}`);
};

async function http(method, path, body) {
  const res = await fetch(`http://${HOST}:${PORT}${path}`, { method, body: body === undefined ? undefined : typeof body === 'string' ? body : JSON.stringify(body) });
  return { status: res.status, json: await res.json().catch(() => null) };
}

// ---------------------------------------------------------------- P-256, for SPAKE2
const P = 0xffffffff00000001000000000000000000000000ffffffffffffffffffffffffn;
const ORDER = 0xffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551n;
const B = 0x5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604bn;
const mod = (a, m = P) => ((a % m) + m) % m;
const pow = (b, e) => { let r = 1n; for (b = mod(b); e; e >>= 1n, b = mod(b * b)) if (e & 1n) r = mod(r * b); return r; };
const inv = (a) => pow(a, P - 2n);
const add = (a, b) => {
  if (!a || !b) return a || b;
  if (a[0] === b[0] && mod(a[1] + b[1]) === 0n) return null;
  const s = a[0] === b[0] ? mod((3n * a[0] * a[0] - 3n) * inv(2n * a[1])) : mod((b[1] - a[1]) * inv(b[0] - a[0]));
  const x = mod(s * s - a[0] - b[0]);
  return [x, mod(s * (a[0] - x) - a[1])];
};
const mul = (p, k) => { let r = null; for (; k; k >>= 1n, p = add(p, p)) if (k & 1n) r = add(r, p); return r; };
const neg = (p) => [p[0], P - p[1]];
const big = (bytes) => BigInt('0x' + Buffer.from(bytes).toString('hex'));
const fixed = (n) => Buffer.from(n.toString(16).padStart(64, '0'), 'hex');
const encode = (p) => Buffer.concat([Buffer.from([4]), fixed(p[0]), fixed(p[1])]);
const decode = (bytes) => {
  const x = big(bytes.subarray(1, 33));
  if (bytes[0] === 4) return [x, big(bytes.subarray(33))];
  const y = pow(x * x * x - 3n * x + B, (P + 1n) / 4n);
  return [x, (y & 1n) === BigInt(bytes[0] & 1) ? y : P - y];
};
const hex = (s) => Buffer.from(s, 'hex');
const G = [0x6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296n, 0x4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5n];
const M = decode(hex('02886e2f97ace46e55ba9dd7242579f2993b64e16ef3dcab95afd497333d8fa12f'));
const N = decode(hex('03d8bbd6c639c62937b04d997f38c3770719c629d7014d49a24b4f98baa1292b49'));
const hkdf = (salt, secret, info) => Buffer.from(crypto.hkdfSync('sha256', secret, salt, info, 32));
const hmac = (key, data) => crypto.createHmac('sha256', key).update(data).digest();

async function pair(info, pin) {
  const w = mod(big(hkdf('PearLite pairing v2', pin, info.id)), ORDER);
  const x = mod(big(crypto.randomBytes(40)), ORDER);
  const pa = encode(add(mul(G, x), mul(M, w)));
  const start = await http('POST', '/api/pair/start', { name: 'QA script', pa: pa.toString('hex') });
  if (start.status !== 200) return start;
  const pb = hex(start.json.pb);
  const k = encode(mul(add(decode(pb), neg(mul(N, w))), x));
  const parts = ['phone', info.id, pa, pb, k, fixed(w)].flatMap((part) => {
    const length = Buffer.alloc(8);
    length.writeBigUInt64LE(BigInt(part.length));
    return [length, Buffer.from(part)];
  });
  const transcript = Buffer.concat(parts);
  const hash = crypto.createHash('sha256').update(transcript).digest();
  const confirm = hkdf('', hash.subarray(16), 'ConfirmationKeys');
  const finish = await http('POST', '/api/pair/finish', { session: start.json.session, proof: hmac(confirm.subarray(0, 16), transcript).toString('hex') });
  if (finish.status !== 200) return finish;
  return {
    status: 200,
    proven: finish.json.proof === hmac(confirm.subarray(16), transcript).toString('hex'),
    phone: finish.json.phone,
    key: hkdf('', hash.subarray(0, 16), 'PearLite device key'),
  };
}

// ---------------------------------------------------------------- encrypted channel
let last = 0;
let recorded;
async function secure(link, request) {
  const n = (last = Math.max(last + 1, Date.now()));
  const aad = Buffer.from(`${link.phone}|${n}`);
  const nonce = crypto.randomBytes(12);
  const seal = crypto.createCipheriv('aes-256-gcm', hkdf(link.boot, link.key, 'phone to pc'), nonce).setAAD(aad);
  const data = Buffer.concat([nonce, seal.update(JSON.stringify(request)), seal.final(), seal.getAuthTag()]);
  recorded = { phone: link.phone, n, data: data.toString('hex') };
  const reply = await http('POST', '/api/secure', recorded);
  if (reply.status !== 200) return reply;
  const answer = hex(reply.json.data);
  const open = crypto.createDecipheriv('aes-256-gcm', hkdf(link.boot, link.key, 'pc to phone'), answer.subarray(0, 12)).setAAD(aad);
  open.setAuthTag(answer.subarray(-16));
  const inner = JSON.parse(Buffer.concat([open.update(answer.subarray(12, -16)), open.final()]));
  return { status: inner.status, json: inner.body };
}

const discover = (payload) => new Promise((resolve) => {
  const socket = dgram.createSocket('udp4');
  const answers = [];
  socket.on('message', (m) => answers.push(JSON.parse(m)));
  socket.on('error', () => {});
  socket.send(payload, 8766, HOST);
  setTimeout(() => { socket.close(); resolve(answers); }, 700);
});
const raw = (text) => new Promise((resolve) => {
  let out = '';
  const socket = net.connect(PORT, HOST, () => socket.write(text));
  socket.on('data', (d) => (out += d)).on('close', () => resolve(out)).on('error', () => resolve(out));
});

// ---------------------------------------------------------------- checks
const { status, json: info } = await http('GET', '/api/info');
check('info', status === 200 && info.app === 'Pear Lite' && info.api === 2 && /^[0-9a-f]{32}$/.test(info.id) && /^[0-9a-f]{32}$/.test(info.boot), JSON.stringify(info));

const wrong = await pair(info, PIN === '000000' ? '000001' : '000000');
check('a wrong PIN is refused', wrong.status === 401 && wrong.json.error === 'invalid_pin', JSON.stringify(wrong));
const link = await pair(info, PIN);
check('the right PIN pairs', link.status === 200, JSON.stringify(link.json));
if (link.status !== 200) process.exit(1);
check('the PC proves it knew the PIN', link.proven);
check('a PIN works once', (await pair(info, PIN)).status === 403);
link.boot = info.boot;

check('ping', (await secure(link, { get: 'ping' })).json.ok === true);
const state = await secure(link, { get: 'state' });
const s = state.json;
check('state', state.status === 200 && s.api === 2 && typeof s.playing === 'boolean' && s.position >= 0 && s.duration >= 0 && Number.isInteger(s.volume) && ['music', 'youtube'].includes(s.track.site), JSON.stringify(s));
check('artwork is https or empty', s.track.art === '' || s.track.art.startsWith('https://'));

for (const command of [{ cmd: 'pause' }, { cmd: 'seek', arg: 5 }, { cmd: 'back' }, { cmd: 'forward', arg: 3 }, { cmd: 'volume', arg: 50 }, { cmd: 'volume', arg: s.volume }, { cmd: 'mute', arg: 0 }, { cmd: 'show' }]) {
  const started = Date.now();
  const reply = await secure(link, command);
  check(`command ${JSON.stringify(command)}`, reply.status === 200 && reply.json.cmd === command.cmd && Date.now() - started < 300, JSON.stringify(reply));
}
check('a recorded command is refused', (await http('POST', '/api/secure', recorded)).status === 401);
check('a changed command is refused', (await http('POST', '/api/secure', { ...recorded, n: recorded.n + 10 })).status === 401);
check('another key is refused', (await secure({ ...link, key: crypto.randomBytes(32) }, { cmd: 'pause' })).status === 401);
for (const bad of [{ cmd: 'explode' }, { cmd: 'seek' }, { cmd: 'play_video', videoId: "x';alert(1)//" }, { cmd: 'play_video', videoId: 'x', site: 'evil.com' }, {}]) {
  check(`refuses ${JSON.stringify(bad)}`, (await secure(link, bad)).status === 400);
}

for (const [method, path, expected] of [['GET', '/api/nope', 404], ['GET', '/api/state', 404], ['POST', '/api/pair', 404], ['GET', '/api/secure', 405], ['POST', '/api/info', 405]]) {
  check(`${method} ${path} is ${expected}`, (await http(method, path, method === 'POST' ? '{}' : undefined)).status === expected);
}
check('malformed JSON is 400', (await http('POST', '/api/secure', '{')).status === 400);
check('malformed HTTP is 400', (await raw('nonsense\r\n\r\n')).startsWith('HTTP/1.1 400'));
check('a huge body is 413', (await raw('POST /api/secure HTTP/1.1\r\nHost: x\r\nContent-Length: 99999999\r\n\r\n')).startsWith('HTTP/1.1 413'));
const burst = await Promise.all(Array.from({ length: 20 }, () => http('GET', '/api/info')));
check('20 requests at once', burst.every((r) => r.status === 200));

if (!args.includes('--skip-udp')) {
  const answers = await discover('PEARLITE_DISCOVER/2');
  check('discovery answers once', answers.length === 1 && answers[0].id === info.id, `${answers.length} answers`);
  check('discovery ignores anything else', (await discover('PEARLITE_DISCOVER/1')).length === 0);
}
console.log(failures ? `\n${failures} FAILED` : '\nAll checks passed');
process.exit(failures ? 1 : 0);
