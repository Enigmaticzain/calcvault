import assert from "assert";
import os from "os";
import path from "path";
import fs from "fs/promises";
import { createHash } from "crypto";
import { fileURLToPath } from "url";
import { createCompanionApp } from "../src/main.js";

const __dirname = path.dirname(fileURLToPath(import.meta.url));

function randomPort(start = 44000, span = 1200) {
  return start + Math.floor(Math.random() * span);
}

function parseApiToken(html) {
  const match = String(html || "").match(/apiToken:\s*"([a-f0-9]+)"/i);
  if (!match) throw new Error("api_token_not_found");
  return match[1];
}

async function bootstrapUiSession(launchUrl) {
  const first = await fetch(launchUrl, { redirect: "manual" });
  assert.ok([302, 303].includes(first.status), `expected redirect, got ${first.status}`);
  const cookieHeader = first.headers.get("set-cookie");
  assert.ok(cookieHeader, "session cookie missing");
  const cookie = cookieHeader.split(";")[0];

  const target = new URL(launchUrl);
  const second = await fetch(`${target.origin}/`, { headers: { cookie } });
  const html = await second.text();
  return {
    origin: target.origin,
    cookie,
    apiToken: parseApiToken(html),
  };
}

async function api(session, method, route, body = null, extraHeaders = {}) {
  const response = await fetch(`${session.origin}${route}`, {
    method,
    headers: {
      cookie: session.cookie,
      "x-calcvault-ui-token": session.apiToken,
      ...(body ? { "content-type": "application/json" } : {}),
      ...extraHeaders,
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  const payload = await response.json().catch(() => ({}));
  return { status: response.status, payload };
}

async function apiOk(session, method, route, body = null, extraHeaders = {}) {
  const { status, payload } = await api(session, method, route, body, extraHeaders);
  assert.ok(status < 400 && payload.ok !== false, `api ${method} ${route} failed: ${payload.error || status}`);
  return payload;
}

// ── Chain helpers mirroring the canonical form of AuditLedger.kt ──────────

function canonicalRecord(e) {
  const detail = Object.keys(e.detail || {})
    .sort()
    .map((k) => `${k}=${e.detail[k]}`)
    .join(";");
  return [
    String(e.seq),
    String(e.timestamp),
    e.type,
    e.actorDeviceId || "",
    e.targetDeviceId || "",
    e.sessionId || "",
    e.capability || "",
    e.phase || "",
    e.source || "",
    detail,
    e.prevHash || "",
    "",
  ].join("|");
}

function chainHashOf(e) {
  return createHash("sha256")
    .update(`${e.prevHash || ""}|${canonicalRecord(e)}`)
    .digest("hex");
}

function buildChain(deviceId, startSeq, count, startPrev, overrides = {}) {
  const events = [];
  let prevHash = startPrev;
  for (let i = 0; i < count; i += 1) {
    const event = {
      seq: startSeq + i,
      timestamp: 1_700_000_000_000 + i * 1000,
      type: i % 2 === 0 ? "SESSION_STARTED" : "SENSOR_ACTIVE",
      actorDeviceId: deviceId,
      targetDeviceId: "partner-device",
      sessionId: `sess-${startSeq + i}`,
      capability: i % 2 === 0 ? "" : "MICROPHONE",
      phase: i % 2 === 0 ? "" : "ACTIVE",
      source: "VERIFIED",
      detail: { k: `v${startSeq + i}` },
      prevHash,
      integrityMac: "test-mac",
    };
    Object.assign(event, overrides);
    prevHash = chainHashOf(event);
    events.push(event);
  }
  return events;
}

const tests = [];
function test(name, fn) {
  tests.push({ name, fn });
}

test("rejects unauthenticated access to scc endpoints", async (ctx) => {
  const response = await fetch(`${ctx.session.origin}/api/scc/overview`);
  assert.strictEqual(response.status, 401, "scc endpoint must require session auth");
});

test("mirrors ledger and verifies linked chains as VERIFIED", async (ctx) => {
  const events = buildChain("device-alpha", 1, 5, "0".repeat(64));
  const ingest = await apiOk(ctx.session, "POST", "/api/scc/events", {
    deviceId: "device-alpha",
    events,
  });

  assert.strictEqual(ingest.results.length, 5);
  assert.strictEqual(ingest.results[0].validation, "CLIENT_REPORTED", "first event is the anchor");
  for (let i = 1; i < 5; i += 1) {
    assert.strictEqual(ingest.results[i].validation, "VERIFIED", `event ${i + 1} should chain-verify`);
  }

  const verify = await apiOk(ctx.session, "GET", "/api/scc/verify");
  assert.ok(verify.verification.ok, "ledger should verify");
  const deviceReport = verify.verification.devices.find((d) => d.deviceId === "device-alpha");
  assert.ok(deviceReport, "device report missing");
  assert.strictEqual(deviceReport.missingSeqs.length, 0);
});

test("detects broken chain links as UNVERIFIED and raises an alert", async (ctx) => {
  const events = buildChain("device-beta", 1, 3, "0".repeat(64));
  // Tamper: break the link of the third event.
  events[2].prevHash = "f".repeat(64);
  const ingest = await apiOk(ctx.session, "POST", "/api/scc/events", {
    deviceId: "device-beta",
    events,
  });
  assert.strictEqual(ingest.results[2].validation, "UNVERIFIED");

  const alerts = await apiOk(ctx.session, "GET", "/api/scc/alerts");
  assert.ok(
    alerts.alerts.some((a) => a.title.includes("Audit chain inconsistency")),
    "chain inconsistency alert missing"
  );

  const verify = await apiOk(ctx.session, "GET", "/api/scc/verify");
  const deviceReport = verify.verification.devices.find((d) => d.deviceId === "device-beta");
  assert.strictEqual(deviceReport.ok, false);
  assert.ok(deviceReport.unverifiedCount >= 1);
});

test("detects missing sequences in the mirrored ledger", async (ctx) => {
  const all = buildChain("device-gamma", 1, 6, "0".repeat(64));
  const withoutMiddle = [all[0], all[1], all[3], all[4], all[5]];
  const ingest = await apiOk(ctx.session, "POST", "/api/scc/events", {
    deviceId: "device-gamma",
    events: withoutMiddle,
  });
  assert.strictEqual(ingest.results[2].validation, "UNVERIFIED", "event after gap must not verify");

  const verify = await apiOk(ctx.session, "GET", "/api/scc/verify?deviceId=device-gamma");
  assert.strictEqual(verify.verification.devices[0].ok, false);
  assert.ok(
    verify.verification.devices[0].missingSeqs.includes(3),
    "gap sequence must be reported as missing"
  );
});

test("filters the access ledger by type, capability and validation", async (ctx) => {
  const filtered = await apiOk(
    ctx.session,
    "GET",
    "/api/scc/events?type=SENSOR_ACTIVE&capability=MICROPHONE&validation=VERIFIED"
  );
  assert.ok(filtered.events.length >= 1);
  for (const e of filtered.events) {
    assert.strictEqual(e.type, "SENSOR_ACTIVE");
    assert.strictEqual(e.capability, "MICROPHONE");
    assert.strictEqual(e.validation, "VERIFIED");
  }
});

test("distinguishes provenance: source vs server validation", async (ctx) => {
  const events = buildChain("device-delta", 1, 2, "0".repeat(64), { source: "CLIENT_REPORTED" });
  const ingest = await apiOk(ctx.session, "POST", "/api/scc/events", {
    deviceId: "device-delta",
    events,
  });
  assert.strictEqual(ingest.results[0].validation, "CLIENT_REPORTED");
  assert.strictEqual(ingest.results[1].validation, "VERIFIED");
  const listing = await apiOk(ctx.session, "GET", "/api/scc/events?deviceId=device-delta&limit=10");
  for (const e of listing.events) {
    assert.strictEqual(e.source, "CLIENT_REPORTED", "phone-reported provenance preserved");
  }
});

test("sensitive controls require step-up re-authentication", async (ctx) => {
  const denied = await api(ctx.session, "POST", "/api/scc/controls/terminate_all", { deviceId: "device-alpha" });
  assert.strictEqual(denied.status, 401);
  assert.strictEqual(denied.payload.error, "step_up_required");

  // Without a PIN set, step-up cannot be issued — verify invalid pin is rejected.
  const badAuth = await api(ctx.session, "POST", "/api/scc/reauth", { pin: "1234" });
  assert.strictEqual(badAuth.status, 401);

  // Set PIN (first time does not require step-up), then authorize.
  await apiOk(ctx.session, "POST", "/api/scc/pin", { pin: "424242" });
  const reauth = await apiOk(ctx.session, "POST", "/api/scc/reauth", { pin: "424242" });
  assert.ok(reauth.token, "step-up token missing");

  const allowed = await apiOk(
    ctx.session,
    "POST",
    "/api/scc/controls/terminate_all",
    { deviceId: "device-alpha" },
    { "x-cv-reauth": reauth.token }
  );
  assert.ok(allowed.command, "command not queued");
  assert.strictEqual(allowed.command.status, "PENDING");

  // Token is single-use.
  const reused = await api(ctx.session, "POST", "/api/scc/controls/terminate_all", { deviceId: "device-alpha" }, {
    "x-cv-reauth": reauth.token,
  });
  assert.strictEqual(reused.payload.error, "step_up_required", "step-up token must be single-use");
});

test("wrong PIN is rejected for step-up", async (ctx) => {
  const bad = await api(ctx.session, "POST", "/api/scc/reauth", { pin: "000000" });
  assert.strictEqual(bad.status, 401);
});

test("control commands are delivered to devices and can be acked", async (ctx) => {
  const reauth = await apiOk(ctx.session, "POST", "/api/scc/reauth", { pin: "424242" });
  const queued = await apiOk(
    ctx.session,
    "POST",
    "/api/scc/controls/disable_capability",
    { deviceId: "device-alpha", capability: "MICROPHONE" },
    { "x-cv-reauth": reauth.token }
  );
  const pending = await apiOk(ctx.session, "GET", "/api/scc/commands?deviceId=device-alpha");
  assert.ok(pending.commands.some((c) => c.id === queued.command.id));

  await apiOk(ctx.session, "POST", `/api/scc/commands/${queued.command.id}/ack`, { status: "DONE" });
  const after = await apiOk(ctx.session, "GET", "/api/scc/commands?deviceId=device-alpha");
  assert.ok(!after.commands.some((c) => c.id === queued.command.id), "acked command should not be pending");
});

test("live sessions are tracked and reflected in the overview", async (ctx) => {
  await apiOk(ctx.session, "POST", "/api/scc/live", {
    deviceId: "device-alpha",
    sessions: [
      { sessionId: "sess-live-1", type: "AUDIO", startedAt: Date.now(), permissions: ["MICROPHONE"] },
    ],
    device: { deviceId: "device-alpha", displayName: "Alpha Phone", state: "ACTIVE" },
  });
  const live = await apiOk(ctx.session, "GET", "/api/scc/live");
  assert.strictEqual(live.sessions.length, 1);
  assert.ok(live.devices.some((d) => d.deviceId === "device-alpha"));

  const overview = await apiOk(ctx.session, "GET", "/api/scc/overview");
  assert.strictEqual(overview.live.sessions.length, 1);
});

test("desktop logins are recorded and surfaced", async (ctx) => {
  const sessions = await apiOk(ctx.session, "GET", "/api/scc/desktop-sessions");
  assert.ok(sessions.sessions.length >= 1, "active desktop session missing");
  assert.ok(sessions.logins.some((l) => l.event === "login"), "desktop login not recorded");
});

test("remote desktop logout invalidates a session", async (ctx) => {
  // Open a second desktop session via the launch token.
  const app = ctx.app;
  const second = await bootstrapUiSession(app.launchUrl);
  assert.notStrictEqual(second.cookie, ctx.session.cookie);

  const reauth = await apiOk(ctx.session, "POST", "/api/scc/reauth", { pin: "424242" });
  const targetSessionId = second.cookie.split("=")[1];
  const revoke = await apiOk(
    ctx.session,
    "POST",
    "/api/scc/desktop-sessions/revoke",
    { sessionId: decodeURIComponent(targetSessionId) },
    { "x-cv-reauth": reauth.token }
  );
  assert.ok(revoke.revoked);

  const after = await fetch(`${second.origin}/api/scc/overview`, {
    headers: { cookie: second.cookie, "x-calcvault-ui-token": second.apiToken },
  });
  assert.strictEqual(after.status, 401, "revoked desktop session must stop working");
});

test("export contains the mirrored ledger and verification report", async (ctx) => {
  const exportData = await apiOk(ctx.session, "GET", "/api/scc/export");
  assert.strictEqual(exportData.format, "calcvault-scc-export-v1");
  assert.ok(Array.isArray(exportData.events) && exportData.events.length >= 5);
  assert.ok(exportData.verification, "export must include verification");
});

test("incident investigation summarizes an interval without unrelated data", async (ctx) => {
  const inv = await apiOk(
    ctx.session,
    "GET",
    "/api/scc/investigate?deviceId=device-alpha&fromTs=1699999999000&toTs=1700000005000"
  );
  assert.ok(inv.summary.eventCount >= 1);
  for (const e of inv.timeline) {
    assert.ok(
      e.actorDeviceId === "device-alpha" || e.targetDeviceId === "device-alpha",
      "investigation leaked unrelated device data"
    );
  }
});

test("security overview reports pin state and ledger verification", async (ctx) => {
  const overview = await apiOk(ctx.session, "GET", "/api/scc/overview");
  assert.strictEqual(overview.hasPin, true);
  assert.ok(overview.verification);
  assert.ok(typeof overview.verification.ok === "boolean");
});

test("malformed ingest payloads are rejected", async (ctx) => {
  const bad = await api(ctx.session, "POST", "/api/scc/events", { deviceId: "device-x", events: "nope" });
  assert.strictEqual(bad.status, 400);
  const bad2 = await api(ctx.session, "POST", "/api/scc/events", { events: [] });
  assert.strictEqual(bad2.status, 400);
});

test("malformed events are marked UNVERIFIED and alerting", async (ctx) => {
  const ingest = await apiOk(ctx.session, "POST", "/api/scc/events", {
    deviceId: "device-epsilon",
    events: [{ seq: "NaN", timestamp: "bad", type: "" }],
  });
  assert.strictEqual(ingest.results[0].validation, "UNVERIFIED");
  const alerts = await apiOk(ctx.session, "GET", "/api/scc/alerts");
  assert.ok(alerts.alerts.some((a) => a.title.includes("Malformed audit record")));
});

async function run() {
  const companionPort = randomPort();
  const tmpRoot = await fs.mkdtemp(path.join(os.tmpdir(), "cv-scc-test-"));

  const app = await createCompanionApp({
    port: companionPort,
    bindHost: "127.0.0.1",
    allowNetworkTransport: true,
    disableUsbTransport: true,
    backupRoot: path.join(tmpRoot, "backups"),
    dataRoot: tmpRoot,
    webRoot: path.resolve(__dirname, "..", "web"),
    phoneBridgePort: randomPort(38000, 500),
  });

  await app.start();
  let failures = 0;
  try {
    const session = await bootstrapUiSession(app.launchUrl);
    const ctx = { session, app };

    for (const t of tests) {
      try {
        await t.fn(ctx);
        console.log(`PASS ${t.name}`);
      } catch (error) {
        failures += 1;
        console.error(`FAIL ${t.name}: ${error?.stack || error?.message || error}`);
      }
    }
  } finally {
    await app.stop();
    await fs.rm(tmpRoot, { recursive: true, force: true });
  }

  if (failures > 0) {
    console.error(`\n${failures} SCC test(s) failed`);
    process.exit(1);
  }
  console.log(`\nAll ${tests.length} SCC tests passed`);
}

run().catch((error) => {
  console.error(error);
  process.exit(1);
});
