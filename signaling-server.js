'use strict';

import { startCompatibilityProxy } from './wrapper-utils.js';

function startServer(options = {}) {
  const runtime = startCompatibilityProxy({
    ...options,
    port: Number(options.port ?? process.env.PORT ?? 8080),
    enableWebSocket: true,
    mapWebSocketPath(pathname) {
      if (!pathname || pathname === '/' || pathname === '/ws') {
        return '/ws';
      }
      return pathname;
    },
  });

  runtime.server.on('error', () => process.exit(1));

  const shutdown = () => {
    runtime.stop().finally(() => process.exit(0));
  };

  process.on('SIGTERM', shutdown);
  process.on('SIGINT', shutdown);

  return runtime;
}

export { startServer };

if (import.meta.url === `file://${process.argv[1]}`) {
  startServer();
}
