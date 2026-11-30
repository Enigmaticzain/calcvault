'use strict';

/**
 * Proof that the CalcVault relay never sees plaintext.
 *
 * This process is the "relay": it receives whatever the transport layer sends
 * and prints it. The test harness runs the real `TransportRelayCodec` /
 * `TransportSecurityManager` against it and then asserts on this output.
 *
 * Usage:
 *   node scripts/relay-capture.js --port 0
 *
 * On start it prints a single JSON line:
 *   {"ready":true,"port":<port>}
 * Every POST body is echoed back to stdout as one line:
 *   {"captured":"<raw body>"}
 *
 * It also implements the two relay endpoints used by the v2 protocol so the
 * harness can exercise ACK/expiry behaviour:
 *   POST /v2/relay   -> {"ok":true,"id":"...","expiresAt":<ms>}
 *   POST /v2/register-> {"ok":true}
 */

import http from 'node:http';

function parseArgs(argv) {
  const args = { port: 0 };
  for (let index = 0; index < argv.length; index += 1) {
    if (argv[index] === '--port') {
      args.port = Number(argv[index + 1] || 0);
      index += 1;
    }
  }
  return args;
}

const args = parseArgs(process.argv.slice(2));
let sequence = 0;

const server = http.createServer((req, res) => {
  const chunks = [];
  req.on('data', (chunk) => chunks.push(chunk));
  req.on('end', () => {
    const body = Buffer.concat(chunks).toString('utf8');
    process.stdout.write(`${JSON.stringify({ captured: body, path: req.url })}\n`);

    res.writeHead(200, { 'Content-Type': 'application/json' });
    if (req.url && req.url.startsWith('/v2/relay')) {
      sequence += 1;
      res.end(
        JSON.stringify({
          ok: true,
          id: `relay-${sequence}`,
          expiresAt: Date.now() + 15 * 60 * 1000,
        })
      );
      return;
    }

    res.end(JSON.stringify({ ok: true }));
  });
});

server.listen(args.port, '127.0.0.1', () => {
  process.stdout.write(`${JSON.stringify({ ready: true, port: server.address().port })}\n`);
});

process.on('SIGTERM', () => server.close(() => process.exit(0)));
process.on('SIGINT', () => server.close(() => process.exit(0)));
