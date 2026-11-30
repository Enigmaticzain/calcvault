import server from './signaling-server/server.js';

export default server;
export const { DEFAULTS, createUnifiedServer, createHttpHandler, startServer } = server;
