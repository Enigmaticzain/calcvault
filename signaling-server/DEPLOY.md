# CalcVault Signaling Server — Deployment Guide

## What it does

Two things, on one port:

1. **Signaling** — WebRTC SDP/ICE exchange and the transport handshake
   (under 1KB per session). After the P2P connection is established, data flows
   directly device-to-device.
2. **Authenticated blind relay (v2)** — when a direct path is impossible
   (symmetric NAT, Tor-only mode), the server queues *already encrypted*
   envelopes and delivers them on poll/WebSocket push.

The server **never sees plaintext**: relay payloads are AES-256-GCM ciphertext
sealed on the sending device. Every v2 request is signed with the device's
P-256 key, so the server can attribute and rate-limit traffic without holding
any shared secret.

See `../NETWORKING.md` for the full protocol and threat model.

---

## Deploy on a $5/month VPS (Ubuntu 22.04)

### 1. Get a server
- DigitalOcean Droplet: $5/month, Ubuntu 22.04
- Hetzner CX11: €4/month (cheaper in EU)
- Vultr: $6/month

### 2. Point a domain
Get a domain (or use a free subdomain from afraid.org).
Point an A record to your VPS IP:
```
A   signal.yourdomain.com   →   YOUR_VPS_IP
```

### 3. Install on server
```bash
# SSH into your VPS
ssh root@YOUR_VPS_IP

# Install Node.js 20
curl -fsSL https://deb.nodesource.com/setup_20.x | bash -
apt-get install -y nodejs

# Install nginx + certbot
apt install -y nginx certbot python3-certbot-nginx

# Clone/upload your signaling-server folder
mkdir /opt/calcvault
# Upload via scp:
# scp -r ./signaling-server root@YOUR_VPS_IP:/opt/calcvault/

cd /opt/calcvault/signaling-server
npm install
```

### 4. Configure nginx with SSL
```bash
# /etc/nginx/sites-available/calcvault
server {
    listen 80;
    server_name signal.yourdomain.com;

    location / {
        proxy_pass http://localhost:3000;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection 'upgrade';
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_cache_bypass $http_upgrade;
    }
}

# Enable
ln -s /etc/nginx/sites-available/calcvault /etc/nginx/sites-enabled/
nginx -t && systemctl reload nginx

# Get SSL cert (free)
certbot --nginx -d signal.yourdomain.com
```

### 4b. Configure TURN (required for calls across symmetric NATs)

Calls use WebRTC with STUN only by default, which fails behind symmetric NAT and
many mobile carriers. Configure coturn and let the relay vendor short-lived
credentials — the app never ships a TURN secret.

```bash
apt install -y coturn

# /etc/default/coturn
TURNSERVER_ENABLED=1

# /etc/turnserver.conf
listening-port=3478
tls-listening-port=5349
fingerprint
lt-cred-mech
use-auth-secret
static-auth-secret=<GENERATE: openssl rand -hex 32>
realm=turn.yourdomain.com
cert=/etc/letsencrypt/live/turn.yourdomain.com/fullchain.pem
pkey=/etc/letsencrypt/live/turn.yourdomain.com/privkey.pem

systemctl enable --now coturn
ufw allow 3478
ufw allow 5349
```

Then give the signaling server the **same** secret plus the URLs to hand out:

```
TURN_URLS=turns:turn.yourdomain.com:5349?transport=tcp,turn:turn.yourdomain.com:3478?transport=udp
TURN_STATIC_SECRET=<the same static-auth-secret>
TURN_CREDENTIAL_TTL_SECONDS=3600
```

`GET /v2/ice` then returns per-device credentials of the form
`username = <expiryUnix>:<deviceId>`,
`credential = base64(HMAC-SHA1(secret, username))` — coturn's `use-auth-secret`
scheme. If `TURN_URLS` or the secret is missing, the endpoint answers
`{"ok":true,"enabled":false,"error":"turn_not_configured"}` and the app reports
that instead of placing a call that cannot traverse the network.

**Never commit the static secret.** Keep it in the systemd unit's
`EnvironmentFile`, not in the repository.

### 5. Run as system service
```bash
# /etc/systemd/system/calcvault-signal.service
[Unit]
Description=CalcVault Signaling Server
After=network.target

[Service]
Type=simple
User=www-data
WorkingDirectory=/opt/calcvault/signaling-server
ExecStart=/usr/bin/node server.js
Restart=on-failure
RestartSec=5
Environment=PORT=3000
EnvironmentFile=/etc/calcvault/relay.env   # TURN_URLS, TURN_STATIC_SECRET, TURN_CREDENTIAL_TTL_SECONDS

[Install]
WantedBy=multi-user.target

# Enable + start
systemctl enable calcvault-signal
systemctl start  calcvault-signal
systemctl status calcvault-signal
```

### 6. Point the app at your server

In the app: **Settings → Connectivity → Signaling Server URL** set
`https://signal.yourdomain.com`.

The transport layer uses the same URL for the relay (`/v2/*`) and its WebSocket
(`wss://…/v2`); Settings → Private Networking → Relay URL overrides it if you
host them separately.

Verify before shipping:

```bash
curl -s https://signal.yourdomain.com/v2/health
# {"ok":true,...}

curl -s https://signal.yourdomain.com/v2/ice
# 401 auth_required  -> expected for unsigned requests
```

---

## API Endpoints

### v1 (legacy, still supported)

| Method | Path | Purpose |
|--------|------|---------|
| GET | /ping | Health check |
| POST | /signal | Send SDP offer/answer/ICE |
| GET | /poll/:userId | Receive pending signals |
| POST | /relay | Encrypted blob fallback |
| GET | /heartbeat/:userId | Presence update |

### v2 (authenticated relay)

Every request carries `x-device-id`, `x-timestamp`, `x-nonce`, `x-signature`.
The signature covers
`"v2\n" + METHOD + "\n" + pathWithQuery + "\n" + timestamp + "\n" + nonce + "\n" + sha256hex(body)`.

| Method | Path | Purpose |
|--------|------|---------|
| GET | /v2/health | Liveness |
| POST | /v2/register | Bind device id to signing + encryption public keys |
| POST | /v2/relay | Enqueue an opaque sealed envelope |
| GET | /v2/poll/:deviceId | Drain queued envelopes |
| GET | /v2/status/:nonce | Delivery status (queued/delivered/expired/duplicate) |
| GET | /v2/ice | TURN credentials (registered devices only) |
| WS | /v2 | Authenticated push (`{type:"auth",...}` within 10s) |

---

## Security Notes
- Relay payloads are **ciphertext only**; the server stores routing metadata and
  an opaque `ct` blob. It cannot read messages.
- v2 request signature window: ±2 minutes; nonces are single-use for 10 minutes.
- Queues are bounded (256/device) and messages expire (15 minutes max).
- Stale timestamps, replayed requests, and device-id spoofing are rejected (401/409).
- No database, no accounts. Signals keep 60s; relay envelopes keep until expiry.
- Rate limited: 600 v2 requests/minute per device, 100/minute per IP on v1.
- Run behind nginx with HTTPS/WSS — never plaintext HTTP.
- **TURN credentials are never committed**; they come from the environment.

---

## Verifying the deployment

```bash
cd /opt/calcvault/signaling-server
npm install
npm test                          # 7 relay security tests over loopback
node ../validate-signaling-wrappers.js   # legacy contract
```

Then, from a device on a different network: make a call and watch logcat for
`AndroidWebRtcTransport` — `iceConnectionState` must reach `CONNECTED` before the
UI shows the call as active.

## Firewall
```bash
ufw allow 22    # SSH
ufw allow 80    # HTTP (redirect to HTTPS)
ufw allow 443   # HTTPS
ufw deny 3000   # Block direct Node port — nginx only
ufw enable
```
