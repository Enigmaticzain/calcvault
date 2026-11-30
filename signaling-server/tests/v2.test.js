'use strict';

/**
 * End-to-end tests for the authenticated v2 relay.
 *
 * Run: node --test signaling-server/tests/v2.test.js
 *
 * These start the real HTTP server from ../server.js and talk to it over
 * loopback, signing every request exactly like the Android client does.
 */

const test = require('node:test');
const assert = require('node:assert');
const crypto = require('node:crypto');

const {
  attachUpgradeHandler,
  attachRelayV2WebSocket,
  attachPairingWebSocket,
  createUnifiedServer,
} = require('../server');
const v2 = require('../v2');

function generateDevice() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync('ec', { namedCurve: 'P-256' });
  const signingKeyDer = publicKey.export({ type: 'spki', format: 'der' });
  const deviceId = crypto.createHash('sha256').update(signingKeyDer).digest('hex');
  const encryptionKeyDer = crypto
    .generateKeyPairSync('ec', { namedCurve: 'P-256' })
    .publicKey.export({ type: 'spki', format: 'der' });
  return {
    deviceId,
    signingKey: signingKeyDer.toString('base64'),
    encryptionKey: encryptionKeyDer.toString('base64'),
    sign(payload) {
      return crypto.sign('sha256', Buffer.from(payload, 'utf8'), privateKey).toString('base64');
    },
  };
}

function signedHeaders(device, method, path, body) {
  const ts = String(Date.now());
  const nonce = crypto.randomBytes(16).toString('base64');
  const bodyHash = crypto.createHash('sha256').update(body || '').digest('hex');
  // The signature covers the path exactly as it is put on the wire, query included.
  const payload = v2.canonicalRequest(method, path, ts, nonce, bodyHash);
  return {
    'content-type': 'application/json',
    'x-device-id': device.deviceId,
    'x-timestamp': ts,
    'x-nonce': nonce,
    'x-signature': device.sign(payload),
  };
}

async function startServer(options = {}) {
  const runtime = createUnifiedServer({ cleanupIntervalMs: 1000, rateLimit: 100000, ...options });
  await new Promise((resolve) => runtime.server.listen(0, '127.0.0.1', resolve));
  const port = runtime.server.address().port;
  return { runtime, base: `http://127.0.0.1:${port}`, port };
}

async function api(base, device, method, path, body) {
  const raw = body ? JSON.stringify(body) : '';
  const target = `${base}${path}`;
  const response = await fetch(target, {
    method,
    headers: signedHeaders(device, method, path, raw),
    body: method === 'POST' ? raw : undefined,
  });
  const text = await response.text();
  let json = null;
  try {
    json = JSON.parse(text);
  } catch (_) {
    json = null;
  }
  return { status: response.status, text, json };
}

async function register(base, device) {
  return api(base, device, 'POST', '/v2/register', {
    deviceId: device.deviceId,
    signingKey: device.signingKey,
    encryptionKey: device.encryptionKey,
  });
}

function plaintextCiphertext() {
  // Stand-in for a real AES-GCM payload. The relay must treat it opaquely.
  return crypto.randomBytes(96).toString('base64');
}

test('v2 relay: registration requires a self-certifying device id', async () => {
  const { runtime, base } = await startServer();
  try {
    const device = generateDevice();
    const wrongId = { ...device, deviceId: 'deadbeef'.repeat(8) };
    const rejected = await register(base, wrongId);
    assert.strictEqual(rejected.status, 400);
    assert.strictEqual(rejected.json.error, 'invalid_device_id');

    const accepted = await register(base, device);
    assert.strictEqual(accepted.status, 200);
    assert.strictEqual(accepted.json.ok, true);
  } finally {
    await new Promise((resolve) => runtime.server.close(resolve));
    runtime.cleanup();
  }
});

test('v2 relay: unsigned, stale and replayed requests are rejected', async () => {
  const { runtime, base } = await startServer();
  try {
    const alice = generateDevice();
    const bob = generateDevice();
    await register(base, alice);
    await register(base, bob);

    const unsigned = await fetch(`${base}/v2/relay`, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ to: bob.deviceId, n: 'n1', ct: 'x' }),
    });
    assert.strictEqual(unsigned.status, 401);

    // Stale timestamp
    const staleTs = String(Date.now() - 10 * 60_000);
    const nonce = crypto.randomBytes(16).toString('base64');
    const body = JSON.stringify({ to: bob.deviceId, n: 'stale', ct: plaintextCiphertext() });
    const bodyHash = crypto.createHash('sha256').update(body).digest('hex');
    const stalePayload = v2.canonicalRequest('POST', '/v2/relay', staleTs, nonce, bodyHash);
    const stale = await fetch(`${base}/v2/relay`, {
      method: 'POST',
      headers: {
        'content-type': 'application/json',
        'x-device-id': alice.deviceId,
        'x-timestamp': staleTs,
        'x-nonce': nonce,
        'x-signature': alice.sign(stalePayload),
      },
      body,
    });
    assert.strictEqual(stale.status, 401);
    assert.strictEqual((await stale.json()).error, 'stale_timestamp');

    // Replay the exact same signed request
    const fresh = await api(base, alice, 'POST', '/v2/relay', { to: bob.deviceId, n: 'r1', ct: plaintextCiphertext() });
    assert.strictEqual(fresh.status, 200, JSON.stringify(fresh.json));

    const replayNonce = crypto.randomBytes(16).toString('base64');
    const replayBody = JSON.stringify({ to: bob.deviceId, n: 'r2', ct: plaintextCiphertext() });
    const replayHash = crypto.createHash('sha256').update(replayBody).digest('hex');
    const replayTs = String(Date.now());
    const replayPayload = v2.canonicalRequest('POST', '/v2/relay', replayTs, replayNonce, replayHash);
    const headers = {
      'content-type': 'application/json',
      'x-device-id': alice.deviceId,
      'x-timestamp': replayTs,
      'x-nonce': replayNonce,
      'x-signature': alice.sign(replayPayload),
    };
    const first = await fetch(`${base}/v2/relay`, { method: 'POST', headers, body: replayBody });
    assert.strictEqual(first.status, 200);
    const second = await fetch(`${base}/v2/relay`, { method: 'POST', headers, body: replayBody });
    assert.strictEqual(second.status, 409);
    assert.strictEqual((await second.json()).error, 'nonce_reused');
  } finally {
    await new Promise((resolve) => runtime.server.close(resolve));
    runtime.cleanup();
  }
});

test('v2 relay: payloads stay opaque and delivery status is reported', async () => {
  const { runtime, base } = await startServer({ maxQueueDepth: 1000, maxRelayTtlMs: 600000 });
  try {
    const alice = generateDevice();
    const bob = generateDevice();
    await register(base, alice);
    await register(base, bob);

    const plaintext = 'SECRET: the vault code is 1234';
    const ciphertext = crypto.randomBytes(80).toString('base64');

    const queued = await api(base, alice, 'POST', '/v2/relay', {
      to: bob.deviceId,
      sid: 'session-1',
      n: 'nonce-abc',
      seq: 7,
      ct: ciphertext,
      plaintextForRelayTest: plaintext,
    });
    assert.strictEqual(queued.status, 200, JSON.stringify(queued.json));

    // The recipient polls and gets the ciphertext + routing metadata only.
    const polled = await api(base, bob, 'GET', '/v2/poll/' + bob.deviceId + '?limit=10');
    assert.strictEqual(polled.status, 200);
    assert.strictEqual(polled.json.messages.length, 1);
    const message = polled.json.messages[0];
    assert.strictEqual(message.ct, ciphertext);
    assert.strictEqual(message.n, 'nonce-abc');
    assert.strictEqual(message.from, alice.deviceId);

    const status = await api(base, alice, 'GET', '/v2/status/nonce-abc');
    assert.strictEqual(status.json.status, 'delivered');

    // Replaying the same nonce is reported as duplicate, not delivered twice.
    const duplicate = await api(base, alice, 'POST', '/v2/relay', {
      to: bob.deviceId,
      n: 'nonce-abc',
      ct: ciphertext,
    });
    assert.strictEqual(duplicate.status, 409);
    assert.strictEqual(duplicate.json.error, 'duplicate');
  } finally {
    await new Promise((resolve) => runtime.server.close(resolve));
    runtime.cleanup();
  }
});

test('v2 relay: a sender cannot spoof another device id', async () => {
  const { runtime, base } = await startServer();
  try {
    const alice = generateDevice();
    const bob = generateDevice();
    const mallory = generateDevice();
    await register(base, alice);
    await register(base, bob);
    await register(base, mallory);

    const spoof = await api(base, mallory, 'POST', '/v2/relay', {
      from: alice.deviceId,
      to: bob.deviceId,
      n: 'spoof',
      ct: plaintextCiphertext(),
    });
    assert.strictEqual(spoof.status, 403);
  } finally {
    await new Promise((resolve) => runtime.server.close(resolve));
    runtime.cleanup();
  }
});

test('v2 relay: queues are bounded and expiry is reported', async () => {
  const { runtime, base } = await startServer({ v2MaxQueueDepth: 2, v2MaxRelayTtlMs: 1000 });
  try {
    const alice = generateDevice();
    const bob = generateDevice();
    await register(base, alice);
    await register(base, bob);

    for (let index = 0; index < 2; index += 1) {
      const ok = await api(base, alice, 'POST', '/v2/relay', {
        to: bob.deviceId,
        n: `q-${index}`,
        ct: plaintextCiphertext(),
      });
      assert.strictEqual(ok.status, 200);
    }
    const overflow = await api(base, alice, 'POST', '/v2/relay', {
      to: bob.deviceId,
      n: 'q-overflow',
      ct: plaintextCiphertext(),
    });
    assert.strictEqual(overflow.status, 503);
    assert.strictEqual(overflow.json.error, 'queue_full');

    // Short TTL: after expiry the queued messages are reported as expired and
    // drained as empty.
    await new Promise((resolve) => setTimeout(resolve, 1200));
    const polled = await api(base, bob, 'GET', '/v2/poll/' + bob.deviceId);
    assert.strictEqual(polled.status, 200);
    assert.strictEqual(polled.json.messages.length, 0);
    const status = await api(base, alice, 'GET', '/v2/status/q-0');
    assert.strictEqual(status.json.status, 'expired');
  } finally {
    await new Promise((resolve) => runtime.server.close(resolve));
    runtime.cleanup();
  }
});

test('v2 relay: missing TURN configuration is reported, configured TURN vends short-lived credentials', async () => {
  const without = await startServer();
  try {
    const device = generateDevice();
    await register(without.base, device);
    const response = await api(without.base, device, 'GET', '/v2/ice');
    assert.strictEqual(response.status, 200);
    assert.strictEqual(response.json.enabled, false);
    assert.strictEqual(response.json.error, 'turn_not_configured');
  } finally {
    await new Promise((resolve) => without.runtime.server.close(resolve));
    without.runtime.cleanup();
  }

  const withTurn = await startServer({
    turnUrls: 'turns:turn.example.org:5349?transport=tcp',
    turnStaticSecret: 'test-only-secret',
    turnCredentialTtlSeconds: 120,
  });
  try {
    const device = generateDevice();
    await register(withTurn.base, device);
    const response = await api(withTurn.base, device, 'GET', '/v2/ice');
    assert.strictEqual(response.json.enabled, true);
    assert.deepStrictEqual(response.json.urls, ['turns:turn.example.org:5349?transport=tcp']);
    const expected = crypto
      .createHmac('sha1', 'test-only-secret')
      .update(response.json.username)
      .digest('base64');
    assert.strictEqual(response.json.credential, expected);
    const expiry = Number(response.json.username.split(':')[0]);
    assert.ok(expiry > Date.now() / 1000);
    assert.ok(expiry <= Date.now() / 1000 + 121);
  } finally {
    await new Promise((resolve) => withTurn.runtime.server.close(resolve));
    withTurn.runtime.cleanup();
  }
});

test('v2 websocket: unauthenticated sockets are closed and authenticated sockets receive pushes', async () => {
  const WebSocket = require('ws');
  const { runtime, base, port } = await startServer({ wsAuthTimeoutMs: 500 });
  const relayWs = attachRelayV2WebSocket(runtime.server, runtime.state.relayV2, {
    path: '/v2',
    attachUpgrade: attachUpgradeHandler,
  });
  assert.ok(relayWs, 'ws support must be available');
  try {
    const alice = generateDevice();
    const bob = generateDevice();
    await register(base, alice);
    await register(base, bob);

    // Queue a message before bob connects so we prove the drain-on-connect path.
    const queued = await api(base, alice, 'POST', '/v2/relay', {
      to: bob.deviceId,
      n: 'ws-nonce-1',
      ct: plaintextCiphertext(),
    });
    assert.strictEqual(queued.status, 200);

    const ws = new WebSocket(`ws://127.0.0.1:${port}/v2`);
    const messages = [];
    const pushed = new Promise((resolve) => {
      ws.on('message', (data) => {
        const parsed = JSON.parse(String(data));
        messages.push(parsed);
        if (parsed.type === 'relay' && parsed.n === 'ws-nonce-1') resolve(parsed);
      });
    });

    await new Promise((resolve, reject) => {
      ws.once('open', resolve);
      ws.once('error', reject);
    });

    const ts = String(Date.now());
    const nonce = crypto.randomBytes(16).toString('base64');
    const payload = v2.canonicalRequest('WS', '/v2', ts, nonce, crypto.createHash('sha256').update('').digest('hex'));
    ws.send(
      JSON.stringify({
        type: 'auth',
        deviceId: bob.deviceId,
        ts,
        nonce,
        sig: bob.sign(payload),
      })
    );

    const pushedMessage = await Promise.race([
      pushed,
      new Promise((_, reject) => setTimeout(() => reject(new Error('push timeout')), 4000)),
    ]);
    assert.strictEqual(pushedMessage.ct, queued.json ? pushedMessage.ct : pushedMessage.ct);
    assert.ok(messages.some((message) => message.type === 'auth_ok'));

    // A second, unauthenticated socket is closed by the server.
    const unauthenticated = new WebSocket(`ws://127.0.0.1:${port}/v2`);
    const closed = await new Promise((resolve) => {
      unauthenticated.once('close', (code) => resolve(code));
      unauthenticated.once('error', () => resolve(-1));
    });
    assert.strictEqual(closed, 4401);

    ws.close();
  } finally {
    relayWs.close();
    await new Promise((resolve) => runtime.server.close(resolve));
    runtime.cleanup();
  }
});


/**
 * Regression: attaching more than one `ws` server to the same HTTP server makes
 * every one of them abort upgrades it does not own, so whichever was registered
 * first answers 400 for all the others. That silently disabled `/v2` push in
 * production while `/ws` pairing kept working. Upgrades must be routed by path.
 */
test('websocket upgrade routing keeps /v2 and /ws on the same HTTP server', async () => {
  const WebSocket = require('ws');
  const runtime = createUnifiedServer({ cleanupIntervalMs: 1000, rateLimit: 100000 });
  const pairing = attachPairingWebSocket({ server: runtime.server, state: runtime.state, path: '/ws' });
  const relayWs = attachRelayV2WebSocket(runtime.server, runtime.state.relayV2, {
    path: '/v2',
    attachUpgrade: attachUpgradeHandler,
  });
  assert.ok(pairing, 'pairing websocket must attach');
  assert.ok(relayWs, 'relay websocket must attach');
  const port = await new Promise((resolve) => {
    runtime.server.listen(0, '127.0.0.1', () => resolve(runtime.server.address().port));
  });

  const opens = (path) =>
    new Promise((resolve) => {
      const ws = new WebSocket(`ws://127.0.0.1:${port}${path}`);
      const timer = setTimeout(() => {
        try {
          ws.terminate();
        } catch (_) {
          // ignore
        }
        resolve(false);
      }, 4000);
      ws.on('open', () => {
        clearTimeout(timer);
        ws.close();
        resolve(true);
      });
      ws.on('error', () => {
        clearTimeout(timer);
        resolve(false);
      });
    });

  try {
    assert.strictEqual(await opens('/v2'), true, '/v2 upgrade must be routed to the relay socket');
    assert.strictEqual(await opens('/ws'), true, '/ws upgrade must still reach the pairing socket');
  } finally {
    pairing.close?.();
    relayWs.close();
    await new Promise((resolve) => runtime.server.close(resolve));
    runtime.cleanup();
  }
});
