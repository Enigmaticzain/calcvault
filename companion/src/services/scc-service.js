import fs from "fs/promises";
import path from "path";
import { createHash, randomBytes, timingSafeEqual } from "crypto";

/**
 * SccService — CalcVault Security Command Center (desktop side).
 *
 * Maintains an independent mirror of the phone's security audit ledger and
 * validates it:
 *  - Each ingested event's chain linkage (prevHash vs. the hash of the previous
 *    event's canonical core) is recomputed here, server-side.
 *  - Events whose linkage is intact are marked `VERIFIED` (server-validated).
 *  - The first batch seen from a device is accepted as an anchor and marked
 *    `CLIENT_REPORTED` (we trust the phone's starting point but cannot prove it).
 *  - Events with broken links, missing sequence numbers or malformed records
 *    are marked `UNVERIFIED` and raised as security alerts.
 *
 * The desktop never receives conversation content — security metadata only.
 * All state is stored locally under dataRoot/scc (local-first, no cloud).
 */
export class SccService {
  constructor({ config, logger }) {
    this.config = config;
    this.logger = logger;
    this.dir = path.join(config.dataRoot, "scc");
    this.events = [];
    this.alerts = [];
    this.commands = [];
    this.liveSessions = new Map();
    this.devices = new Map();
    this.desktopLogins = [];
    this.settings = { pinSalt: null, pinHash: null };
    this.stepUpTokens = new Map();
    this.notifier = () => {};
    this.anchorSeqByDevice = new Map();
  }

  async init() {
    await fs.mkdir(this.dir, { recursive: true });
    await Promise.all([
      this.#loadJson("events.json", (data) => {
        this.events = Array.isArray(data) ? data : [];
      }),
      this.#loadJson("alerts.json", (data) => {
        this.alerts = Array.isArray(data) ? data : [];
      }),
      this.#loadJson("commands.json", (data) => {
        this.commands = Array.isArray(data) ? data : [];
      }),
      this.#loadJson("devices.json", (data) => {
        for (const d of Array.isArray(data) ? data : []) this.devices.set(d.deviceId, d);
      }),
      this.#loadJson("desktop-logins.json", (data) => {
        this.desktopLogins = Array.isArray(data) ? data : [];
      }),
      this.#loadJson("settings.json", (data) => {
        if (data && typeof data === "object") this.settings = { ...this.settings, ...data };
      }),
    ]);
    // Rebuild anchor set.
    for (const e of this.events) {
      if (e.validation === "CLIENT_REPORTED") {
        this.anchorSeqByDevice.set(e.actorDeviceId, e.seq);
      }
    }
    this.logger.info("SccService ready", { events: this.events.length, alerts: this.alerts.length });
  }

  setNotifier(fn) {
    this.notifier = typeof fn === "function" ? fn : () => {};
  }

  // ── Ledger ingestion & verification ─────────────────────────────────────

  /**
   * Ingest a batch of audit events from one device and validate them.
   * Returns per-event validation results.
   */
  ingestEvents(deviceId, events) {
    if (!Array.isArray(events)) throw new Error("events_must_be_array");
    const results = [];
    for (const raw of events) {
      const event = this.#sanitizeEvent(deviceId, raw);
      if (!event) {
        results.push({ seq: raw?.seq ?? null, validation: "UNVERIFIED", reason: "malformed_record" });
        this.#raiseAlert({
          severity: 4,
          title: "Malformed audit record received",
          message: `Device ${deviceId} sent a malformed audit record.`,
          actionHint: "Inspect the device and re-sync the audit ledger.",
          relatedDeviceId: deviceId,
        });
        continue;
      }

      const isAnchor = !this.anchorSeqByDevice.has(deviceId);
      if (isAnchor) {
        event.validation = "CLIENT_REPORTED";
        event.validationReason = "anchor_batch";
        this.anchorSeqByDevice.set(deviceId, event.seq);
        this.events.push(event);
        results.push({ seq: event.seq, validation: event.validation });
        continue;
      }

      // Find the previous event from the same device in our mirror.
      const previous = this.#previousEventFor(deviceId, event.seq);
      if (!previous) {
        if (event.seq <= (this.anchorSeqByDevice.get(deviceId) || 0)) {
          event.validation = "UNVERIFIED";
          event.validationReason = "seq_below_anchor_or_duplicate";
        } else {
          event.validation = "UNVERIFIED";
          event.validationReason = "missing_predecessor";
          this.#raiseAlert({
            severity: 3,
            title: "Audit sequence gap",
            message: `Missing audit events before seq ${event.seq} from device ${deviceId}.`,
            actionHint: "Run a full ledger sync from the phone and verify chain integrity.",
            relatedDeviceId: deviceId,
          });
        }
        this.events.push(event);
        results.push({ seq: event.seq, validation: event.validation });
        continue;
      }

      const expectedLink = this.#chainHash(previous);
      if (event.prevHash === expectedLink && previous.seq + 1 === event.seq) {
        event.validation = "VERIFIED";
        event.validationReason = "chain_linked";
        this.events.push(event);
        results.push({ seq: event.seq, validation: event.validation });
      } else {
        event.validation = "UNVERIFIED";
        event.validationReason =
          event.prevHash === expectedLink ? "sequence_mismatch" : "chain_link_broken";
        this.events.push(event);
        results.push({ seq: event.seq, validation: event.validation });
        this.#raiseAlert({
          severity: 5,
          title: "Audit chain inconsistency",
          message:
            `Audit event seq ${event.seq} from device ${deviceId} does not link to the ` +
            "previous record. Tampering or corruption is possible.",
          actionHint: "Compare both partners' ledger exports and rotate credentials.",
          relatedDeviceId: deviceId,
        });
      }
    }
    void this.#persist("events.json", this.events);
    this.notifier("scc_update", { kind: "events_ingested", count: results.length });
    return results;
  }

  verifyLedger(deviceId = null) {
    const relevant = this.events.filter((e) => !deviceId || e.actorDeviceId === deviceId);
    const byDevice = new Map();
    for (const e of relevant) {
      if (!byDevice.has(e.actorDeviceId)) byDevice.set(e.actorDeviceId, []);
      byDevice.get(e.actorDeviceId).push(e);
    }
    const report = { ok: true, devices: [], eventCount: relevant.length };
    for (const [dev, list] of byDevice.entries()) {
      list.sort((a, b) => a.seq - b.seq);
      const missing = [];
      let expected = list.length ? list[0].seq : 0;
      for (const e of list) {
        while (expected < e.seq) {
          missing.push(expected);
          expected += 1;
        }
        expected = e.seq + 1;
      }
      const unverified = list.filter((e) => e.validation === "UNVERIFIED");
      const devOk = missing.length === 0 && unverified.length === 0;
      if (!devOk) report.ok = false;
      report.devices.push({
        deviceId: dev,
        ok: devOk,
        eventCount: list.length,
        missingSeqs: missing,
        unverifiedCount: unverified.length,
        firstUnverifiedSeq: unverified.length ? unverified[0].seq : null,
      });
    }
    return report;
  }

  queryEvents(filters = {}) {
    const {
      fromTs = 0,
      toTs = Number.MAX_SAFE_INTEGER,
      deviceId = null,
      capability = null,
      type = null,
      sessionId = null,
      validation = null,
      severity = null,
      limit = 200,
      offset = 0,
    } = filters;

    let list = this.events.filter((e) => {
      if (e.timestamp < fromTs || e.timestamp > toTs) return false;
      if (deviceId && e.actorDeviceId !== deviceId && e.targetDeviceId !== deviceId) return false;
      if (capability && e.capability !== capability) return false;
      if (type && e.type !== type) return false;
      if (sessionId && e.sessionId !== sessionId) return false;
      if (validation && e.validation !== validation) return false;
      return true;
    });

    if (severity != null) {
      const minSeverity = Number(severity);
      list = list.filter((e) => (e.severity || 1) >= minSeverity);
    }

    list = list.slice().sort((a, b) => b.timestamp - a.timestamp || b.seq - a.seq);
    return {
      total: list.length,
      events: list.slice(offset, offset + limit),
    };
  }

  // ── Live monitoring ─────────────────────────────────────────────────────

  updateLiveSessions(deviceId, sessions) {
    if (!Array.isArray(sessions)) return;
    this.liveSessions.set(deviceId, sessions);
    this.notifier("scc_update", { kind: "live_sessions", deviceId });
  }

  registerDevice(device) {
    if (!device || !device.deviceId) return;
    this.devices.set(device.deviceId, {
      ...this.devices.get(device.deviceId),
      ...device,
      lastSeenAt: Date.now(),
    });
    void this.#persist("devices.json", [...this.devices.values()]);
    this.notifier("scc_update", { kind: "device_updated", deviceId: device.deviceId });
  }

  liveSnapshot() {
    const sessions = [];
    for (const [deviceId, list] of this.liveSessions.entries()) {
      for (const s of list) sessions.push({ ...s, deviceId });
    }
    return {
      sessions,
      devices: [...this.devices.values()],
      desktopLogins: this.desktopLogins.slice(-20),
    };
  }

  // ── Alerts ──────────────────────────────────────────────────────────────

  #raiseAlert({ severity, title, message, actionHint, relatedDeviceId = "", relatedSessionId = "" }) {
    const alert = {
      id: randomBytes(8).toString("hex"),
      severity,
      title,
      message,
      actionHint,
      relatedDeviceId,
      relatedSessionId,
      timestamp: Date.now(),
      acknowledged: false,
    };
    this.alerts.push(alert);
    if (this.alerts.length > 500) this.alerts = this.alerts.slice(-500);
    void this.#persist("alerts.json", this.alerts);
    this.notifier("scc_update", { kind: "alert", alert });
    return alert;
  }

  /**
   * Behavioural alert rules over the mirrored ledger. Runs after ingestion and
   * on demand from the overview endpoint.
   */
  refreshAlertRules() {
    const now = Date.now();
    const windowMs = 10 * 60_000;
    const recentAuthFailures = this.events.filter(
      (e) => e.type === "AUTH_FAILURE" && now - e.timestamp <= windowMs
    );
    if (recentAuthFailures.length >= 3) {
      this.#raiseAlert({
        severity: 4,
        title: "Repeated authentication failures",
        message: `${recentAuthFailures.length} authentication failures in the last 10 minutes.`,
        actionHint: "Review active devices and revoke anything unfamiliar.",
      });
    }
    const repairAttempts = this.events.filter((e) => e.type === "DEVICE_RE_PAIR_ATTEMPT");
    for (const e of repairAttempts.slice(-3)) {
      this.#raiseAlert({
        severity: 5,
        title: "Revoked device attempted to re-pair",
        message: "A previously revoked device attempted to pair again.",
        actionHint: "Do not approve. Keep the device revoked and verify physical control.",
        relatedDeviceId: e.targetDeviceId || e.actorDeviceId,
      });
    }
  }

  acknowledgeAlert(id) {
    const alert = this.alerts.find((a) => a.id === id);
    if (!alert) return false;
    alert.acknowledged = true;
    void this.#persist("alerts.json", this.alerts);
    return true;
  }

  listAlerts({ includeAcknowledged = false } = {}) {
    return this.alerts
      .filter((a) => includeAcknowledged || !a.acknowledged)
      .slice()
      .sort((a, b) => b.timestamp - a.timestamp);
  }

  // ── Emergency control commands (for the phone to consume) ───────────────

  queueCommand(deviceId, type, payload = {}) {
    const command = {
      id: randomBytes(8).toString("hex"),
      deviceId,
      type,
      payload,
      createdAt: Date.now(),
      status: "PENDING",
    };
    this.commands.push(command);
    void this.#persist("commands.json", this.commands);
    this.notifier("scc_update", { kind: "command_queued", command });
    return command;
  }

  pendingCommands(deviceId) {
    return this.commands.filter((c) => c.deviceId === deviceId && c.status === "PENDING");
  }

  ackCommand(id, status = "DONE") {
    const command = this.commands.find((c) => c.id === id);
    if (!command) return false;
    command.status = status;
    command.ackedAt = Date.now();
    void this.#persist("commands.json", this.commands);
    return true;
  }

  // ── Desktop sessions & step-up authentication ───────────────────────────

  recordDesktopLogin(sessionId, ip) {
    this.desktopLogins.push({ sessionId, ip, at: Date.now(), event: "login" });
    if (this.desktopLogins.length > 200) this.desktopLogins = this.desktopLogins.slice(-200);
    void this.#persist("desktop-logins.json", this.desktopLogins);
    this.#raiseAlert({
      severity: 2,
      title: "New desktop session",
      message: `Security Command Center opened from ${ip || "local"}.`,
      actionHint: "If this was not you, revoke the desktop session and rotate credentials.",
    });
  }

  recordDesktopLogout(sessionId, ip) {
    this.desktopLogins.push({ sessionId, ip, at: Date.now(), event: "logout" });
    void this.#persist("desktop-logins.json", this.desktopLogins);
  }

  hasPin() {
    return Boolean(this.settings.pinHash && this.settings.pinSalt);
  }

  setPin(pin) {
    if (!/^\d{4,12}$/.test(String(pin))) throw new Error("pin_must_be_4_to_12_digits");
    const salt = randomBytes(16).toString("hex");
    this.settings.pinSalt = salt;
    this.settings.pinHash = createHash("sha256").update(`${salt}:${pin}`).digest("hex");
    void this.#persist("settings.json", this.settings);
    return true;
  }

  verifyPin(pin) {
    if (!this.hasPin()) return false;
    const candidate = createHash("sha256")
      .update(`${this.settings.pinSalt}:${pin}`)
      .digest("hex");
    const a = Buffer.from(candidate, "hex");
    const b = Buffer.from(this.settings.pinHash, "hex");
    return a.length === b.length && timingSafeEqual(a, b);
  }

  /** Single-use, 2-minute step-up token for sensitive operations. */
  issueStepUpToken(pin) {
    if (!this.verifyPin(pin)) return null;
    const token = randomBytes(24).toString("hex");
    this.stepUpTokens.set(token, Date.now() + 2 * 60_000);
    return token;
  }

  consumeStepUpToken(token) {
    const expiry = this.stepUpTokens.get(token || "");
    if (!expiry) return false;
    this.stepUpTokens.delete(token);
    return Date.now() <= expiry;
  }

  // ── Export ──────────────────────────────────────────────────────────────

  exportLedger() {
    return {
      format: "calcvault-scc-export-v1",
      exportedAt: Date.now(),
      verification: this.verifyLedger(),
      events: this.events,
      alerts: this.listAlerts({ includeAcknowledged: true }),
    };
  }

  // ── Internals ───────────────────────────────────────────────────────────

  #sanitizeEvent(deviceId, raw) {
    try {
      if (!raw || typeof raw !== "object") return null;
      const seq = Number(raw.seq);
      const timestamp = Number(raw.timestamp);
      if (!Number.isFinite(seq) || !Number.isFinite(timestamp)) return null;
      if (typeof raw.type !== "string" || !raw.type) return null;
      return {
        seq,
        timestamp,
        type: String(raw.type),
        actorDeviceId: String(raw.actorDeviceId || deviceId),
        targetDeviceId: String(raw.targetDeviceId || ""),
        sessionId: String(raw.sessionId || ""),
        capability: raw.capability ? String(raw.capability) : null,
        phase: raw.phase ? String(raw.phase) : null,
        source: String(raw.source || "CLIENT_REPORTED"),
        detail: raw.detail && typeof raw.detail === "object" ? raw.detail : {},
        prevHash: String(raw.prevHash || ""),
        integrityMac: String(raw.integrityMac || ""),
        ingestedAt: Date.now(),
      };
    } catch {
      return null;
    }
  }

  #previousEventFor(deviceId, seq) {
    let best = null;
    for (const e of this.events) {
      if (e.actorDeviceId !== deviceId) continue;
      if (e.seq >= seq) continue;
      if (!best || e.seq > best.seq) best = e;
    }
    return best;
  }

  #chainHash(event) {
    // Mirrors AuditLedger.chainHashOf: sha256(prevHash + "|" + canonicalRecord)
    const detail = Object.keys(event.detail || {})
      .sort()
      .map((k) => `${k}=${event.detail[k]}`)
      .join(";");
    const core = [
      event.seq,
      event.timestamp,
      event.type,
      event.actorDeviceId,
      event.targetDeviceId || "",
      event.sessionId || "",
      event.capability || "",
      event.phase || "",
      event.source || "",
      detail,
      event.prevHash || "",
      "",
    ].join("|");
    return createHash("sha256")
      .update(`${event.prevHash || ""}|${core}`)
      .digest("hex");
  }

  async #loadJson(name, apply) {
    try {
      const raw = await fs.readFile(path.join(this.dir, name), "utf8");
      apply(JSON.parse(raw));
    } catch {
      // first run or corrupt file: start fresh
    }
  }

  async #persist(name, data) {
    try {
      const target = path.join(this.dir, name);
      const tmp = `${target}.tmp`;
      await fs.writeFile(tmp, JSON.stringify(data), "utf8");
      await fs.rename(tmp, target);
    } catch (error) {
      this.logger.warn("SccService persist failed", { name, error: error?.message });
    }
  }
}
