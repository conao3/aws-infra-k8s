import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { generateKeyPairSync } from 'node:crypto';
import { once } from 'node:events';
import http from 'node:http';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import jwt from 'jsonwebtoken';

const AUD = 'test-audience';
const script = fileURLToPath(new URL('./index.js', import.meta.url));
const { privateKey, publicKey } = generateKeyPairSync('rsa', { modulusLength: 2048 });
const otherKey = generateKeyPairSync('rsa', { modulusLength: 2048 }).privateKey;

let certs;
let issuer;
let validator;
let port;

async function freePort() {
  const server = http.createServer().listen(0, '127.0.0.1');
  await once(server, 'listening');
  const free = server.address().port;
  server.close();
  await once(server, 'close');
  return free;
}

before(async () => {
  const jwk = { ...publicKey.export({ format: 'jwk' }), kid: 'key-1', alg: 'RS256', use: 'sig' };
  certs = http.createServer((req, res) => {
    res.writeHead(req.url === '/cdn-cgi/access/certs' ? 200 : 404, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ keys: [jwk] }));
  }).listen(0, '127.0.0.1');
  await once(certs, 'listening');
  issuer = `http://127.0.0.1:${certs.address().port}`;

  port = await freePort();
  validator = spawn(process.execPath, [script], {
    env: { CLOUDFLARE_TEAM_DOMAIN: issuer, CLOUDFLARE_AUD: AUD, PORT: String(port) },
    stdio: ['ignore', 'pipe', 'ignore']
  });
  await once(validator.stdout, 'data');
});

after(() => {
  validator?.kill();
  certs?.close();
});

function sign(options = {}, key = privateKey) {
  return jwt.sign({}, key, {
    algorithm: 'RS256', keyid: 'key-1', audience: AUD, issuer, expiresIn: '1h', ...options
  });
}

async function status(token, path = '/validate', method = 'GET') {
  const headers = token ? { 'cf-access-jwt-assertion': token } : {};
  const response = await fetch(`http://127.0.0.1:${port}${path}`, { method, headers });
  return response.status;
}

test('accepts a token of the team and the application', async () => {
  assert.equal(await status(sign()), 200);
});

test('rejects a missing or malformed token', async () => {
  assert.equal(await status(), 401);
  assert.equal(await status('not-a-token'), 401);
});

test('rejects a token of another audience, issuer or key, and an expired one', async () => {
  assert.equal(await status(sign({ audience: 'other' })), 401);
  assert.equal(await status(sign({ issuer: 'https://other.example.com' })), 401);
  assert.equal(await status(sign({}, otherKey)), 401);
  assert.equal(await status(sign({ expiresIn: '-10m' })), 401);
});

test('rejects unsigned tokens', async () => {
  const unsigned = jwt.sign({}, null, { algorithm: 'none', keyid: 'key-1', audience: AUD, issuer });
  assert.equal(await status(unsigned), 401);
});

test('serves only GET /validate', async () => {
  assert.equal(await status(sign(), '/'), 404);
  assert.equal(await status(sign(), '/validate', 'POST'), 404);
});

test('exits when its configuration is missing', async () => {
  const child = spawn(process.execPath, [script], { env: {}, stdio: 'ignore' });
  const [code] = await once(child, 'exit');
  assert.equal(code, 1);
});
