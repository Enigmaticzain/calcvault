'use strict';

/**
 * CalcVault relay + signaling v2.
 *
 * Design goals:
 *  - The relay is blind: it only routes opaque AES-256-GCM ciphertext plus the
 *    routing metadata it needs (from/to/session/nonce/ttl).
 *  - Every request is authenticated with an ES256 (EC P-256) signature from the
 *    device's long-term signing key. The server stores only public keys, and a
 *    device id must be the SHA-256 of that key (self-certifying id).
 *  - Replay protection: signed timestamp window + one-time request nonce cache.
 *  - Bounded queues per recipient, explicit expiry, and delivery/error status
 *    reporting so senders never have to guess whether a message was accepted.
 *  - TURN credentials are vended here as short-lived HMAC credentials derived
 *    from a server-side secret. The app never ships shared TURN secrets.
 */

const crypto = require('crypto');

const DEFAULTS = {
  timestampWindowMs: 120_000,
  nonceTtlMs: 10 * 60_000,
  relayTtlMs: 15 * 60_000,
  maxRelayTtlMs: 15 * 60_000,
  maxQueueDepth: 256,
  maxBodyBytes: 1024 * 1024,
  relayRateLimit: 600,
  relayRateWindowMs: 60_000,
  deliveryRetentionMs: 30 * 60_000,
  wsAuthTimeoutMs: 10_000,
  cleanupIntervalMs: 10_000,
  turnCredentialTtlSeconds: 3600,
};

const ERROR = {
  authRequired: 'auth_required',
  authFailed: 'auth_failed',
  staleTimestamp: 'stale_timestamp',
  nonceReused: 'nonce_reused',
  invalidDeviceId: 'invalid_device_id',
  invalidBody: 'invalid_body',
  duplicate: 'duplicate',
  queueFull: 'queue_full',
  rateLimited: 'rate_limited',
  notFound: 'not_found',
  turnNotConfigured: 'turn_not_configured',
  expired: 'expired',
};

function nowMs() {
  return Date.now();
}

/** Spread-with-undefined would clobber defaults; drop those keys. */
function pruneUndefined(source) {
  const clean = {};
  for (const [key, value] of Object.entries(source)) {
    if (value !== undefined && value !== null) clean[key] = value;
  }
  return clean;
}

function sha256Hex(value) {
  return crypto.createHash('sha256').update(value).digest('hex');
}

function canonicalRequest(method, path, timestamp, nonce, bodyHash) {
  return ['v2', String(method || 'GET').toUpperCase(), path, String(timestamp), nonce, bodyHash].join('\n');
}

function parseJson(text) {
  try {
    return JSON.parse(text);
  } catch (_) {
    return null;
  }
}

class RelayV2 {
  constructor(options = {}) {
    this.config = { ...DEFAULTS, ...pruneUndefined(options) };
    this.devices = new Map(); // deviceId -> { signingKey, encryptionKey, registeredAt, lastSeen }
    this.queues = new Map(); // deviceId -> [{ id, from, sessionId, nonce, sequence, ts, expiresAt, ciphertext }]
    this.seenNonces = new Map(); // nonce -> expiresAt, retained beyond delivery to catch replays
    this.delivery = new Map(); // nonce -> { status, updatedAt, to }
    this.usedNonces = new Map(); // nonce -> expiresAt (request replay cache)
    this.rate = new Map(); // deviceId -> { count, windowStart }
    this.enqueueListeners = new Set(); // notified when an envelope is accepted
    this.timer = setInterval(() => this.cleanup(), this.config.cleanupIntervalMs);
    this.timer.unref?.();
  }

  /**
   * Registers a callback fired after an envelope is queued.
   *
   * The push socket uses this so a message published over HTTP reaches a
   * connected recipient immediately instead of waiting for its next poll.
   * Listeners must never throw into the enqueue path; failures are contained.
   */
  onEnqueue(listener) {
    if (typeof listener !== 'function') return () => {};
    this.enqueueListeners.add(listener);
    return () => this.enqueueListeners.delete(listener);
  }

  notifyEnqueued(entry) {
    for (const listener of this.enqueueListeners) {
      try {
        listener(entry);
      } catch (_) {
        // A broken listener must not break delivery to the queue.
      }
    }
  }

  close() {
    clearInterval(this.timer);
    this.enqueueListeners.clear();
    this.seenNonces.clear();
    this.queues.clear();
    this.devices.clear();
    this.delivery.clear();
    this.usedNonces.clear();
    this.rate.clear();
  }

  cleanup(now = nowMs()) {
    for (const [deviceId, queue] of this.queues.entries()) {
      const kept = queue.filter((item) => item.expiresAt > now);
      for (const dropped of queue) {
        if (dropped.expiresAt <= now) this.markDelivery(dropped.nonce, 'expired', dropped.to, now);
      }
      if (kept.length === 0) this.queues.delete(deviceId);
      else this.queues.set(deviceId, kept);
    }

    for (const [nonce, expiresAt] of this.usedNonces.entries()) {
      if (expiresAt <= now) this.usedNonces.delete(nonce);
    }

    for (const [nonce, expiresAt] of this.seenNonces.entries()) {
      if (expiresAt <= now) this.seenNonces.delete(nonce);
    }

    for (const [nonce, record] of this.delivery.entries()) {
      const keepUntil = record.status === 'queued' ? this.config.maxRelayTtlMs : this.config.deliveryRetentionMs;
      if (now - record.updatedAt > keepUntil) this.delivery.delete(nonce);
    }
  }

  markDelivery(nonce, status, to, now = nowMs()) {
    if (!nonce) return;
    const previous = this.delivery.get(nonce);
    // Never downgrade a delivered message back to queued/expired.
    if (previous && previous.status === 'delivered') return;
    this.delivery.set(nonce, { status, updatedAt: now, to: to || previous?.to || '' });
  }

  deliveryStatus(nonce) {
    return this.delivery.get(nonce) || null;
  }

  /**
   * Authenticates one signed request.
   * Returns { ok: true, device } or { ok: false, status, code }.
   */
  authenticate(method, path, headers, rawBody, options = {}) {
    const deviceId = String(headers['x-device-id'] || '').trim().toLowerCase();
    const timestamp = String(headers['x-timestamp'] || '').trim();
    const nonce = String(headers['x-nonce'] || '').trim();
    const signature = String(headers['x-signature'] || '').trim();

    if (!deviceId || !timestamp || !nonce || !signature) {
      return { ok: false, status: 401, code: ERROR.authRequired };
    }

    const issuedAt = Number(timestamp);
    if (!Number.isFinite(issuedAt)) {
      return { ok: false, status: 401, code: ERROR.authFailed };
    }
    const now = nowMs();
    if (Math.abs(now - issuedAt) > this.config.timestampWindowMs) {
      return { ok: false, status: 401, code: ERROR.staleTimestamp };
    }

    const device = this.devices.get(deviceId);
    if (!device) {
      if (!options.allowUnregistered) return { ok: false, status: 401, code: ERROR.authFailed };
    }

    if (this.usedNonces.has(nonce)) {
      return { ok: false, status: 409, code: ERROR.nonceReused };
    }

    const bodyHash = sha256Hex(rawBody || '');
    const payload = canonicalRequest(method, path, timestamp, nonce, bodyHash);

    const signingKey = options.signingKeyBase64
      ? options.signingKeyBase64
      : device && device.signingKey;
    const verified = this.verifySignature(signingKey, payload, signature);
    if (!verified) {
      return { ok: false, status: 401, code: ERROR.authFailed };
    }

    this.usedNonces.set(nonce, now + this.config.nonceTtlMs);
    return { ok: true, deviceId, device: device || null };
  }

  verifySignature(signingKeyBase64, payload, signatureBase64) {
    if (!signingKeyBase64 || !signatureBase64) return false;
    try {
      const key = crypto.createPublicKey({
        key: Buffer.from(signingKeyBase64, 'base64'),
        format: 'der',
        type: 'spki',
      });
      return crypto.verify('sha256', Buffer.from(payload, 'utf8'), key, Buffer.from(signatureBase64, 'base64'));
    } catch (_) {
      return false;
    }
  }

  /** Self-certifying device id: sha256(SPKI signing key) in lowercase hex. */
  deriveDeviceId(signingKeyBase64) {
    try {
      const der = Buffer.from(signingKeyBase64, 'base64');
      if (der.length < 32) return '';
      return sha256Hex(der);
    } catch (_) {
      return '';
    }
  }

  isRateLimited(deviceId) {
    const now = nowMs();
    const entry = this.rate.get(deviceId) || { count: 0, windowStart: now };
    if (now - entry.windowStart > this.config.relayRateWindowMs) {
      entry.count = 1;
      entry.windowStart = now;
    } else {
      entry.count += 1;
    }
    this.rate.set(deviceId, entry);
    return entry.count > this.config.relayRateLimit;
  }

  register(body) {
    const deviceId = String(body.deviceId || '').trim().toLowerCase();
    const signingKey = String(body.signingKey || '').trim();
    const encryptionKey = String(body.encryptionKey || '').trim();
    if (!deviceId || !signingKey || !encryptionKey) {
      return { status: 400, code: ERROR.invalidBody };
    }
    const derived = this.deriveDeviceId(signingKey);
    if (!derived || derived !== deviceId) {
      return { status: 400, code: ERROR.invalidDeviceId };
    }
    const existing = this.devices.get(deviceId);
    if (existing && existing.signingKey !== signingKey) {
      // A device id is bound to its key forever; a different key is an attack.
      return { status: 409, code: ERROR.authFailed };
    }
    this.devices.set(deviceId, {
      signingKey,
      encryptionKey,
      registeredAt: existing ? existing.registeredAt : nowMs(),
      lastSeen: nowMs(),
    });
    return { status: 200, ok: true, deviceId, encryptionKey };
  }

  peerDirectory() {
    const peers = {};
    for (const [deviceId, device] of this.devices.entries()) {
      peers[deviceId] = { encryptionKey: device.encryptionKey, lastSeen: device.lastSeen };
    }
    return peers;
  }

  /**
   * Stores an encrypted relay message. The body is shape-checked only; its
   * `ct` field is never inspected or decrypted.
   */
  enqueue(body) {
    const from = String(body.from || '').trim();
    const to = String(body.to || '').trim();
    const nonce = String(body.n || '').trim();
    const ciphertext = String(body.ct || '').trim();
    if (!from || !to || !nonce || !ciphertext) {
      return { status: 400, code: ERROR.invalidBody };
    }

    const queue = this.queues.get(to) || [];
    if (queue.some((item) => item.nonce === nonce) || this.seenNonces.has(nonce)) {
      this.markDelivery(nonce, 'duplicate', to);
      return { status: 409, code: ERROR.duplicate, nonce };
    }
    if (queue.length >= this.config.maxQueueDepth) {
      this.markDelivery(nonce, 'rejected', to);
      return { status: 503, code: ERROR.queueFull, nonce };
    }

    const ttl = Math.max(1_000, Math.min(Number(body.ttl) || this.config.relayTtlMs, this.config.maxRelayTtlMs));
    const item = {
      id: `${from}-${nonce}`.slice(0, 160),
      from,
      to,
      sessionId: String(body.sid || '').slice(0, 128),
      nonce,
      sequence: Number(body.seq) || 0,
      ts: Number(body.ts) || nowMs(),
      expiresAt: nowMs() + ttl,
      ciphertext,
      // Routing metadata the recipient needs to rebuild the AEAD header. These
      // are opaque identifiers/labels, never payload content.
      messageId: String(body.mid || '').slice(0, 128),
      messageType: Number(body.typ) || 0,
    };
    queue.push(item);
    this.queues.set(to, queue);
    this.seenNonces.set(nonce, nowMs() + this.config.maxRelayTtlMs);
    this.markDelivery(nonce, 'queued', to);
    this.notifyEnqueued(item);
    return { status: 200, ok: true, id: item.id, nonce, expiresAt: item.expiresAt };
  }

  poll(deviceId, limit = 32) {
    const queue = this.queues.get(deviceId) || [];
    const now = nowMs();
    const fresh = [];
    for (const item of queue) {
      if (item.expiresAt > now) fresh.push(item);
      else this.markDelivery(item.nonce, 'expired', item.to, now);
    }
    const count = Math.max(1, Math.min(Number(limit) || 32, 128));
    const drained = fresh.splice(0, count);
    if (fresh.length === 0) this.queues.delete(deviceId);
    else this.queues.set(deviceId, fresh);
    for (const item of drained) this.markDelivery(item.nonce, 'delivered', item.to, now);
    return drained.map((item) => ({
      from: item.from,
      sid: item.sessionId,
      n: item.nonce,
      seq: item.sequence,
      ts: item.ts,
      expiresAt: item.expiresAt,
      ct: item.ciphertext,
      mid: item.messageId,
      typ: item.messageType,
    }));
  }

  pendingCount(deviceId) {
    const queue = this.queues.get(deviceId) || [];
    const now = nowMs();
    return queue.filter((item) => item.expiresAt > now).length;
  }

  /**
   * Time-limited TURN credentials (coturn `use-auth-secret` style):
   *   username = <expiryUnix>:<deviceId>
   *   credential = base64(HMAC-SHA1(secret, username))
   * Returns null when the deployment did not configure TURN.
   */
  turnCredentials(deviceId) {
    const urls = String(this.config.turnUrls || process.env.TURN_URLS || '')
      .split(/[\s,;]+/)
      .filter(Boolean);
    const secret = String(this.config.turnStaticSecret || process.env.TURN_STATIC_SECRET || '');
    if (urls.length === 0 || !secret) return null;
    const ttl = Number(this.config.turnCredentialTtlSeconds) || DEFAULTS.turnCredentialTtlSeconds;
    const expiry = Math.floor(nowMs() / 1000) + ttl;
    const username = `${expiry}:${deviceId}`;
    const credential = crypto.createHmac('sha1', secret).update(username).digest('base64');
    return { urls, username, credential, ttl, expiresAt: expiry * 1000 };
  }
}

function sendJson(res, status, payload) {
  if (res.headersSent) return;
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'X-Content-Type-Options': 'nosniff',
  });
  res.end(JSON.stringify(payload));
}

function readBody(req, maxBytes) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > maxBytes) {
        reject(new Error('too_large'));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
    req.on('error', reject);
  });
}

function createRelayV2(options = {}) {
  return new RelayV2(options);
}

/**
 * Handle a v2 HTTP request. Returns true when the path belongs to v2.
 * `relay` must be a RelayV2 instance.
 */
async function handleV2Request(relay, req, res, url, signedPath = null) {
  const path = url.pathname;
  // The device signs the request target exactly as sent (including any query).
  const canonicalPath = signedPath || `${url.pathname}${url.search || ''}`;
  if (!path.startsWith('/v2/')) return false;

  const method = String(req.method || 'GET').toUpperCase();

  if (method === 'GET' && path === '/v2/health') {
    sendJson(res, 200, { ok: true, version: 2 });
    return true;
  }

  // Read the body exactly once, before authentication, so the signed body hash
  // covers the bytes the handler will act on.
  let raw = '';
  if (method === 'POST') {
    try {
      raw = await readBody(req, relay.config.maxBodyBytes);
    } catch (_) {
      sendJson(res, 413, { ok: false, error: ERROR.invalidBody });
      return true;
    }
  }

  if (method === 'POST' && path === '/v2/register') {
    const body = parseJson(raw);
    if (!body || typeof body !== 'object') {
      sendJson(res, 400, { ok: false, error: ERROR.invalidBody });
      return true;
    }
    const auth = relay.authenticate(method, canonicalPath, req.headers, raw, {
      allowUnregistered: true,
      signingKeyBase64: String(body.signingKey || ''),
    });
    if (!auth.ok) {
      sendJson(res, auth.status, { ok: false, error: auth.code });
      return true;
    }
    if (String(body.deviceId || '').trim().toLowerCase() !== auth.deviceId) {
      sendJson(res, 400, { ok: false, error: ERROR.invalidDeviceId });
      return true;
    }
    const result = relay.register(body);
    sendJson(res, result.status, result.ok ? { ok: true, deviceId: result.deviceId } : { ok: false, error: result.code });
    return true;
  }

  const auth = relay.authenticate(method, canonicalPath, req.headers, raw);
  if (!auth.ok) {
    sendJson(res, auth.status, { ok: false, error: auth.code });
    return true;
  }

  if (method === 'POST' && path === '/v2/relay') {
    const body = parseJson(raw);
    if (!body || typeof body !== 'object') {
      sendJson(res, 400, { ok: false, error: ERROR.invalidBody });
      return true;
    }
    if (body.from && String(body.from).toLowerCase() !== auth.deviceId) {
      sendJson(res, 403, { ok: false, error: ERROR.authFailed });
      return true;
    }
    if (relay.isRateLimited(auth.deviceId)) {
      sendJson(res, 429, { ok: false, error: ERROR.rateLimited });
      return true;
    }
    const result = relay.enqueue({ ...body, from: auth.deviceId });
    if (result.ok) {
      sendJson(res, 200, { ok: true, id: result.id, n: result.nonce, expiresAt: result.expiresAt });
    } else {
      sendJson(res, result.status, { ok: false, error: result.code, n: result.nonce });
    }
    return true;
  }

  if (method === 'GET' && path.startsWith('/v2/poll/')) {
    const deviceId = path.slice('/v2/poll/'.length).toLowerCase();
    if (deviceId !== auth.deviceId) {
      sendJson(res, 403, { ok: false, error: ERROR.authFailed });
      return true;
    }
    const limit = Number(url.searchParams.get('limit') || 32);
    const messages = relay.poll(deviceId, limit);
    sendJson(res, 200, { ok: true, messages, pending: relay.pendingCount(deviceId) });
    return true;
  }

  if (method === 'GET' && path.startsWith('/v2/status/')) {
    const nonce = decodeURIComponent(path.slice('/v2/status/'.length));
    const record = relay.deliveryStatus(nonce);
    if (!record) {
      sendJson(res, 200, { ok: true, status: 'unknown' });
      return true;
    }
    sendJson(res, 200, { ok: true, status: record.status, updatedAt: record.updatedAt });
    return true;
  }

  if (method === 'GET' && path === '/v2/directory') {
    sendJson(res, 200, { ok: true, peers: relay.peerDirectory() });
    return true;
  }

  if (method === 'GET' && path === '/v2/ice') {
    const credentials = relay.turnCredentials(auth.deviceId);
    if (!credentials) {
      sendJson(res, 200, { ok: true, enabled: false, error: ERROR.turnNotConfigured });
      return true;
    }
    sendJson(res, 200, { ok: true, enabled: true, ...credentials });
    return true;
  }

  sendJson(res, 404, { ok: false, error: ERROR.notFound });
  return true;
}

/**
 * Authenticated push WebSocket on `/v2`.
 *
 * The client must authenticate within `wsAuthTimeoutMs`:
 *   { "type":"auth", "deviceId":"…", "ts":<ms>, "nonce":"…", "sig":"<b64>" }
 * where sig covers canonicalRequest('WS', '/v2', ts, nonce, sha256('')).
 *
 * Once authenticated the server drains the device's relay queue immediately and
 * pushes new messages as they are enqueued by the companion service.
 */
function attachRelayV2WebSocket(server, relay, options = {}) {
  let WebSocket;
  try {
    WebSocket = require('ws');
  } catch (_) {
    return null;
  }

  const path = options.path || '/v2';
  // Two `ws` servers bound to one HTTP server each abort upgrades they do not
  // own, which 400s the other endpoint — that silently broke `/v2` push because
  // the pairing socket claimed every upgrade first. When the caller provides an
  // upgrade router (server.js does), claim `/v2` explicitly; otherwise fall back
  // to `ws`'s own path matching for standalone use.
  const useRouter = server && typeof options.attachUpgrade === 'function';
  const wss = useRouter
    ? new WebSocket.Server({ noServer: true })
    : new WebSocket.Server(server ? { server, path } : { port: 0 });
  if (useRouter) {
    options.attachUpgrade(server, {
      acceptsPath: (requestPath) => requestPath === path || requestPath === `${path}/`,
      handle: (req, socket, head) => {
        wss.handleUpgrade(req, socket, head, (ws) => wss.emit('connection', ws, req));
      },
    });
  }
  const clientsByDevice = new Map();

  wss.on('connection', (ws) => {
    ws.deviceId = '';
    ws.isAlive = true;
    ws.on('pong', () => {
      ws.isAlive = true;
    });

    const authTimer = setTimeout(() => {
      if (!ws.deviceId) {
        try {
          ws.close(4401, 'auth_required');
        } catch (_) {
          // ignore
        }
      }
    }, relay.config.wsAuthTimeoutMs);
    authTimer.unref?.();

    ws.on('message', (message) => {
      const text = String(message);
      const parsed = parseJson(text) || {};

      if (!ws.deviceId) {
        if (parsed.type !== 'auth') {
          ws.send(JSON.stringify({ type: 'error', code: ERROR.authRequired }));
          return;
        }
        const headers = {
          'x-device-id': parsed.deviceId,
          'x-timestamp': String(parsed.ts || ''),
          'x-nonce': parsed.nonce,
          'x-signature': parsed.sig,
        };
        const auth = relay.authenticate('WS', '/v2', headers, '');
        if (!auth.ok) {
          ws.send(JSON.stringify({ type: 'error', code: auth.code }));
          try {
            ws.close(4401, auth.code);
          } catch (_) {
            // ignore
          }
          return;
        }
        ws.deviceId = auth.deviceId;
        clearTimeout(authTimer);
        const existing = clientsByDevice.get(ws.deviceId) || new Set();
        existing.add(ws);
        clientsByDevice.set(ws.deviceId, existing);
        ws.send(JSON.stringify({ type: 'auth_ok', deviceId: ws.deviceId }));
        drainTo(relay, ws, ws.deviceId);
        return;
      }

      if (parsed.type === 'ping') {
        ws.send(JSON.stringify({ type: 'pong', ts: nowMs() }));
        return;
      }

      if (parsed.type === 'relay') {
        if (relay.isRateLimited(ws.deviceId)) {
          ws.send(JSON.stringify({ type: 'error', code: ERROR.rateLimited }));
          return;
        }
        const result = relay.enqueue({ ...parsed, from: ws.deviceId });
        if (result.ok) {
          ws.send(JSON.stringify({ type: 'ack', n: result.nonce, id: result.id, expiresAt: result.expiresAt }));
          // Delivery is driven by the enqueue listener below, so this path is
          // identical to HTTP publishing.
        } else {
          ws.send(JSON.stringify({ type: 'nack', n: result.nonce, code: result.code }));
        }
      }
    });

    ws.on('close', () => {
      clearTimeout(authTimer);
      if (!ws.deviceId) return;
      const set = clientsByDevice.get(ws.deviceId);
      if (!set) return;
      set.delete(ws);
      if (set.size === 0) clientsByDevice.delete(ws.deviceId);
    });
  });

  // Every accepted envelope is offered to the recipient's live sockets, no
  // matter whether it arrived over HTTP or this WebSocket.
  const detachEnqueueListener = relay.onEnqueue((entry) => {
    broadcastTo(relay, clientsByDevice, entry);
  });

  const heartbeat = setInterval(() => {
    for (const ws of wss.clients) {
      if (ws.isAlive === false) {
        try {
          ws.terminate();
        } catch (_) {
          // ignore
        }
        continue;
      }
      ws.isAlive = false;
      try {
        ws.ping();
      } catch (_) {
        // ignore
      }
    }
  }, 30_000);
  heartbeat.unref?.();

  function drainTo(relayInstance, ws, deviceId) {
    const messages = relayInstance.poll(deviceId, 64);
    for (const message of messages) {
      send(ws, { type: 'relay', ...message });
    }
  }

  /**
   * Pushes one freshly queued envelope to every live socket of its recipient.
   *
   * Driving this from the enqueue notification (rather than from the publish
   * call site) means HTTP `/v2/relay` and WS `relay` behave identically — before
   * this, a message published over HTTP stayed in the queue until the recipient
   * polled, so "push" only worked for WS-published mail.
   */
  function broadcastTo(relayInstance, clients, entry) {
    if (!entry || !entry.to) return;
    const set = clients.get(entry.to);
    if (!set || set.size === 0) return;
    for (const ws of set) {
      if (ws.readyState !== 1) continue;
      send(ws, {
        type: 'relay',
        id: entry.id,
        from: entry.from,
        to: entry.to,
        sid: entry.sessionId,
        n: entry.nonce,
        seq: entry.sequence,
        ts: entry.ts,
        expiresAt: entry.expiresAt,
        ct: entry.ciphertext,
        mid: entry.messageId,
        typ: entry.messageType,
      });
    }
  }

  function send(ws, payload) {
    try {
      ws.send(JSON.stringify(payload));
    } catch (_) {
      // A socket that died mid-send is cleaned up by its close handler.
    }
  }

  return {
    wss,
    clients: clientsByDevice,
    close() {
      clearInterval(heartbeat);
      try {
        detachEnqueueListener();
      } catch (_) {
        // ignore
      }
      for (const ws of wss.clients) {
        try {
          ws.terminate();
        } catch (_) {
          // ignore
        }
      }
      try {
        wss.close();
      } catch (_) {
        // ignore
      }
    },
  };
}

module.exports = {
  DEFAULTS,
  ERROR,
  RelayV2,
  attachRelayV2WebSocket,
  canonicalRequest,
  createRelayV2,
  deriveDeviceId: (signingKeyBase64) => {
    try {
      return sha256Hex(Buffer.from(signingKeyBase64, 'base64'));
    } catch (_) {
      return '';
    }
  },
  handleV2Request,
  sha256Hex,
};
