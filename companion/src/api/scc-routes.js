/**
 * Security Command Center HTTP routes (mounted behind the companion's normal
 * UI authentication: session cookie + per-session API token + origin check).
 *
 * Sensitive operations additionally require a step-up re-authentication token
 * (X-CV-Reauth header) issued against the user's SCC security PIN.
 */

const SENSITIVE_ACTIONS = new Set([
  "terminate_session",
  "terminate_all",
  "revoke_device",
  "suspend",
  "resume",
  "disable_capability",
  "enable_capability",
  "rotate_credentials",
]);

export function registerSccRoutes(app, { sccService, sessionStore, jsonError, validateOrigin, config, bridgeManager }) {
  function requireStepUp(req, res, next) {
    const token = String(req.headers["x-cv-reauth"] || "");
    if (!sccService.consumeStepUpToken(token)) {
      jsonError(res, 401, "step_up_required");
      return;
    }
    next();
  }

  // ── Overview ────────────────────────────────────────────────────────────

  app.get("/api/scc/overview", (req, res) => {
    sccService.refreshAlertRules();
    res.json({
      ok: true,
      verification: sccService.verifyLedger(),
      alertCount: sccService.listAlerts().length,
      eventCount: sccService.events.length,
      hasPin: sccService.hasPin(),
      live: sccService.liveSnapshot(),
      now: Date.now(),
    });
  });

  // ── Access ledger ───────────────────────────────────────────────────────

  app.get("/api/scc/events", (req, res) => {
    const q = req.query || {};
    const result = sccService.queryEvents({
      fromTs: Number(q.fromTs || 0),
      toTs: Number(q.toTs || Number.MAX_SAFE_INTEGER),
      deviceId: q.deviceId ? String(q.deviceId) : null,
      capability: q.capability ? String(q.capability) : null,
      type: q.type ? String(q.type) : null,
      sessionId: q.sessionId ? String(q.sessionId) : null,
      validation: q.validation ? String(q.validation) : null,
      severity: q.severity != null ? Number(q.severity) : null,
      limit: Math.min(Number(q.limit || 200), 1000),
      offset: Number(q.offset || 0),
    });
    res.json({ ok: true, ...result });
  });

  app.post("/api/scc/events", (req, res) => {
    const body = req.body || {};
    const deviceId = String(body.deviceId || "");
    if (!deviceId || !Array.isArray(body.events)) {
      jsonError(res, 400, "device_id_and_events_required");
      return;
    }
    try {
      const results = sccService.ingestEvents(deviceId, body.events);
      res.json({ ok: true, results });
    } catch (error) {
      jsonError(res, 400, error?.message || "ingest_failed");
    }
  });

  app.get("/api/scc/verify", (req, res) => {
    res.json({ ok: true, verification: sccService.verifyLedger(req.query.deviceId ? String(req.query.deviceId) : null) });
  });

  // ── Alerts ──────────────────────────────────────────────────────────────

  app.get("/api/scc/alerts", (req, res) => {
    res.json({
      ok: true,
      alerts: sccService.listAlerts({
        includeAcknowledged: String(req.query.includeAcknowledged || "") === "true",
      }),
    });
  });

  app.post("/api/scc/alerts/:alertId/ack", (req, res) => {
    const done = sccService.acknowledgeAlert(String(req.params.alertId || ""));
    if (!done) {
      jsonError(res, 404, "alert_not_found");
      return;
    }
    res.json({ ok: true });
  });

  // ── Live monitoring ─────────────────────────────────────────────────────

  app.get("/api/scc/live", (req, res) => {
    res.json({ ok: true, ...sccService.liveSnapshot() });
  });

  app.post("/api/scc/live", (req, res) => {
    const body = req.body || {};
    const deviceId = String(body.deviceId || "");
    if (!deviceId) {
      jsonError(res, 400, "device_id_required");
      return;
    }
    sccService.updateLiveSessions(deviceId, body.sessions || []);
    if (body.device) sccService.registerDevice({ ...body.device, deviceId });
    res.json({ ok: true });
  });

  app.post("/api/scc/devices", (req, res) => {
    const device = req.body || {};
    if (!device.deviceId) {
      jsonError(res, 400, "device_id_required");
      return;
    }
    sccService.registerDevice(device);
    res.json({ ok: true });
  });

  // ── Phone sync over the encrypted companion bridge ──────────────────────

  app.post("/api/scc/sync", async (req, res) => {
    if (!bridgeManager) {
      jsonError(res, 503, "bridge_unavailable");
      return;
    }
    try {
      const result = await bridgeManager.requestSecuritySync(Number((req.body || {}).fromSeq || 1));
      const deviceId = String(result.deviceId || "phone");
      const ingest = sccService.ingestEvents(deviceId, result.events || []);
      sccService.updateLiveSessions(deviceId, result.liveSessions || []);
      res.json({ ok: true, deviceId, ingested: ingest.length, suspended: Boolean(result.suspended) });
    } catch (error) {
      jsonError(res, 400, error?.message || "phone_sync_failed");
    }
  });

  // ── Emergency controls (step-up protected) ──────────────────────────────

  app.post("/api/scc/controls/:action", requireStepUp, async (req, res) => {
    const action = String(req.params.action || "");
    if (!SENSITIVE_ACTIONS.has(action)) {
      jsonError(res, 400, "unknown_action");
      return;
    }
    const body = req.body || {};
    const deviceId = String(body.deviceId || "");
    const command = sccService.queueCommand(deviceId, action, body);

    // Attempt immediate delivery over the encrypted phone bridge. If the
    // phone is offline, the command stays PENDING and is delivered when the
    // device reconnects (documented offline behaviour).
    let delivered = false;
    if (bridgeManager) {
      try {
        await bridgeManager.sendSecurityCommand(action, body);
        sccService.ackCommand(command.id, "DELIVERED");
        delivered = true;
      } catch {
        // offline or bridge busy — command remains queued
      }
    }
    res.json({ ok: true, command, delivered });
  });

  app.get("/api/scc/commands", (req, res) => {
    const deviceId = String(req.query.deviceId || "");
    res.json({ ok: true, commands: sccService.pendingCommands(deviceId) });
  });

  app.post("/api/scc/commands/:commandId/ack", (req, res) => {
    const done = sccService.ackCommand(String(req.params.commandId || ""), String((req.body || {}).status || "DONE"));
    if (!done) {
      jsonError(res, 404, "command_not_found");
      return;
    }
    res.json({ ok: true });
  });

  // ── Step-up authentication & PIN management ─────────────────────────────

  app.post("/api/scc/reauth", (req, res) => {
    const pin = String((req.body || {}).pin || "");
    const token = sccService.issueStepUpToken(pin);
    if (!token) {
      jsonError(res, 401, "invalid_pin");
      return;
    }
    res.json({ ok: true, token });
  });

  app.post("/api/scc/pin", (req, res, next) => {
    // First-time setup is allowed with the authenticated desktop session alone;
    // changing an existing PIN requires step-up re-authentication.
    if (sccService.hasPin()) {
      requireStepUp(req, res, next);
      return;
    }
    next();
  }, (req, res) => {
    try {
      sccService.setPin(String((req.body || {}).pin || ""));
      res.json({ ok: true });
    } catch (error) {
      jsonError(res, 400, error?.message || "pin_set_failed");
    }
  });

  // ── Desktop sessions ────────────────────────────────────────────────────

  app.get("/api/scc/desktop-sessions", (req, res) => {
    res.json({
      ok: true,
      sessions: sessionStore.list(),
      logins: sccService.liveSnapshot().desktopLogins,
    });
  });

  app.post("/api/scc/desktop-sessions/revoke", requireStepUp, (req, res) => {
    const sessionId = String((req.body || {}).sessionId || "");
    const done = sessionStore.invalidate(sessionId);
    if (done) sccService.recordDesktopLogout(sessionId, "remote_logout");
    res.json({ ok: true, revoked: done });
  });

  // ── Export & incident investigation ─────────────────────────────────────

  app.get("/api/scc/export", (req, res) => {
    const exportData = sccService.exportLedger();
    res.setHeader("Content-Type", "application/json");
    res.setHeader("Content-Disposition", 'attachment; filename="calcvault-scc-export.json"');
    res.send(JSON.stringify(exportData, null, 2));
  });

  app.get("/api/scc/investigate", (req, res) => {
    const q = req.query || {};
    const events = sccService.queryEvents({
      fromTs: Number(q.fromTs || 0),
      toTs: Number(q.toTs || Number.MAX_SAFE_INTEGER),
      deviceId: q.deviceId ? String(q.deviceId) : null,
      capability: q.capability ? String(q.capability) : null,
      type: q.type ? String(q.type) : null,
      sessionId: q.sessionId ? String(q.sessionId) : null,
      severity: q.severity != null ? Number(q.severity) : null,
      limit: 1000,
    });
    const timeline = events.events.slice().reverse();
    const byType = {};
    for (const e of timeline) byType[e.type] = (byType[e.type] || 0) + 1;
    res.json({
      ok: true,
      window: { fromTs: Number(q.fromTs || 0), toTs: Number(q.toTs || Number.MAX_SAFE_INTEGER) },
      summary: {
        eventCount: events.total,
        byType,
        unverified: timeline.filter((e) => e.validation === "UNVERIFIED").length,
        clientReported: timeline.filter((e) => e.validation === "CLIENT_REPORTED").length,
        verified: timeline.filter((e) => e.validation === "VERIFIED").length,
      },
      timeline,
    });
  });

  // Origin check for state-changing SCC endpoints is covered by requireUiAuth
  // upstream; validateOrigin is exposed here for parity with the main server.
  void validateOrigin;
  void config;
}
