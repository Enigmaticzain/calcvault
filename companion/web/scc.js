/* CalcVault Security Command Center — desktop dashboard logic. */
const config = window.__CV_CONFIG__ || {};
const API_TOKEN = String(config.apiToken || "");
let stepUpToken = null;

async function api(method, path, body = null, extraHeaders = {}) {
  const response = await fetch(path, {
    method,
    headers: {
      "x-calcvault-ui-token": API_TOKEN,
      ...(body ? { "content-type": "application/json" } : {}),
      ...(stepUpToken ? { "x-cv-reauth": stepUpToken } : {}),
      ...extraHeaders,
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  const payload = await response.json().catch(() => ({}));
  if (!response.ok || payload.ok === false) {
    const err = new Error(payload.error || `http_${response.status}`);
    err.code = payload.error;
    throw err;
  }
  return payload;
}

function el(id) {
  return document.getElementById(id);
}

function fmtTime(ts) {
  return ts ? new Date(ts).toLocaleString() : "—";
}

function validationBadge(v) {
  return `<span class="validation ${v || ""}">${v || "—"}</span>`;
}

// ── Tabs ──────────────────────────────────────────────────────────────────

for (const tab of document.querySelectorAll(".tab")) {
  tab.addEventListener("click", () => {
    document.querySelectorAll(".tab").forEach((t) => t.classList.remove("active"));
    document.querySelectorAll(".tab-panel").forEach((p) => p.classList.remove("active"));
    tab.classList.add("active");
    el(`tab-${tab.dataset.tab}`).classList.add("active");
  });
}

// ── Step-up modal ─────────────────────────────────────────────────────────

function askStepUp() {
  return new Promise((resolve) => {
    const modal = el("stepUpModal");
    modal.classList.remove("hidden");
    el("stepUpPin").value = "";
    el("stepUpPin").focus();

    const done = (token) => {
      modal.classList.add("hidden");
      el("stepUpConfirm").removeEventListener("click", onConfirm);
      el("stepUpCancel").removeEventListener("click", onCancel);
      resolve(token);
    };
    async function onConfirm() {
      try {
        const result = await api("POST", "/api/scc/reauth", { pin: el("stepUpPin").value });
        stepUpToken = result.token;
        done(result.token);
      } catch (e) {
        el("stepUpPin").style.borderColor = "var(--bad)";
      }
    }
    function onCancel() {
      done(null);
    }
    el("stepUpConfirm").addEventListener("click", onConfirm);
    el("stepUpCancel").addEventListener("click", onCancel);
  });
}

async function sensitive(action, body) {
  try {
    await api("POST", `/api/scc/controls/${action}`, body);
    return true;
  } catch (e) {
    if (e.code === "step_up_required") {
      const token = await askStepUp();
      if (!token) return false;
      await api("POST", `/api/scc/controls/${action}`, body);
      return true;
    }
    alert(`Action failed: ${e.message}`);
    return false;
  }
}

// ── Overview ──────────────────────────────────────────────────────────────

async function refreshOverview() {
  const data = await api("GET", "/api/scc/overview");
  const v = data.verification;
  const badge = el("ledgerBadge");
  badge.textContent = v.ok ? `Ledger: verified (${v.eventCount})` : "Ledger: INCONSISTENT";
  badge.className = `badge ${v.ok ? "good" : "bad"}`;

  el("overviewCards").innerHTML = [
    ["Events mirrored", data.eventCount],
    ["Open alerts", data.alertCount],
    ["Live sessions", data.live.sessions.length],
    ["Devices", data.live.devices.length],
    ["Chain verified", v.ok ? "Yes" : "No"],
    ["Security PIN", data.hasPin ? "Set" : "Not set"],
  ]
    .map(([label, value]) => `<div class="card"><div class="label">${label}</div><div class="value">${value}</div></div>`)
    .join("");

  el("verificationBox").innerHTML = v.devices.length
    ? v.devices
        .map(
          (d) => `<p class="hint">${d.ok ? "✓" : "✗"} <strong>${d.deviceId}</strong> — ${d.eventCount} events` +
            `${d.missingSeqs.length ? `, missing seqs: ${d.missingSeqs.join(", ")}` : ""}` +
            `${d.unverifiedCount ? `, ${d.unverifiedCount} unverified` : ""}</p>`
        )
        .join("")
    : '<p class="hint">No ledger data mirrored yet. Pair a phone and sync.</p>';

  const tbody = el("overviewEvents").querySelector("tbody");
  tbody.innerHTML = "";
  const recent = await api("GET", "/api/scc/events?limit=15");
  for (const e of recent.events) {
    const tr = document.createElement("tr");
    if (e.validation === "UNVERIFIED") tr.className = "unverified";
    else if (e.validation === "CLIENT_REPORTED") tr.className = "client";
    tr.innerHTML = `
      <td>${fmtTime(e.timestamp)}</td>
      <td>${e.type}</td>
      <td class="mono">${(e.actorDeviceId || "").slice(0, 16)}</td>
      <td class="mono">${(e.sessionId || "—").slice(0, 12)}</td>
      <td>${validationBadge(e.validation)}</td>`;
    tbody.appendChild(tr);
  }
}

// ── Ledger ────────────────────────────────────────────────────────────────

function buildLedgerQuery() {
  const params = new URLSearchParams();
  const from = el("filterFrom").value;
  const to = el("filterTo").value;
  if (from) params.set("fromTs", String(new Date(from).getTime()));
  if (to) params.set("toTs", String(new Date(to).getTime()));
  if (el("filterDevice").value) params.set("deviceId", el("filterDevice").value);
  if (el("filterType").value) params.set("type", el("filterType").value);
  if (el("filterCapability").value) params.set("capability", el("filterCapability").value);
  if (el("filterValidation").value) params.set("validation", el("filterValidation").value);
  if (el("filterSeverity").value) params.set("severity", el("filterSeverity").value);
  params.set("limit", "300");
  return params.toString();
}

async function refreshLedger() {
  const data = await api("GET", `/api/scc/events?${buildLedgerQuery()}`);
  el("ledgerCount").textContent = `${data.total} matching events`;
  const tbody = el("ledgerTable").querySelector("tbody");
  tbody.innerHTML = "";
  for (const e of data.events) {
    const tr = document.createElement("tr");
    if (e.validation === "UNVERIFIED") tr.className = "unverified";
    else if (e.validation === "CLIENT_REPORTED") tr.className = "client";
    tr.innerHTML = `
      <td>${fmtTime(e.timestamp)}</td>
      <td>${e.seq}</td>
      <td>${e.type}</td>
      <td>${e.phase || "—"}</td>
      <td>${e.capability || "—"}</td>
      <td class="mono">${(e.actorDeviceId || "").slice(0, 14)}</td>
      <td class="mono">${(e.targetDeviceId || "—").slice(0, 14)}</td>
      <td class="mono">${(e.sessionId || "—").slice(0, 12)}</td>
      <td>${e.source || "—"}</td>
      <td>${validationBadge(e.validation)}</td>
      <td class="mono">${JSON.stringify(e.detail || {})}</td>`;
    tbody.appendChild(tr);
  }
}

// ── Live ──────────────────────────────────────────────────────────────────

async function refreshLive() {
  const data = await api("GET", "/api/scc/live");
  const tbody = el("liveSessions").querySelector("tbody");
  tbody.innerHTML = "";
  if (!data.sessions.length) {
    tbody.innerHTML = '<tr><td colspan="6" class="hint">No active live sessions reported.</td></tr>';
  }
  for (const s of data.sessions) {
    const tr = document.createElement("tr");
    tr.innerHTML = `
      <td class="mono">${(s.deviceId || "").slice(0, 16)}</td>
      <td class="mono">${(s.sessionId || "").slice(0, 12)}</td>
      <td>${s.type || "—"}</td>
      <td>${fmtTime(s.startedAt)}</td>
      <td>${(s.permissions || []).join(", ") || "—"}</td>
      <td><button class="btn danger small" data-terminate="${s.sessionId}" data-device="${s.deviceId || ""}">Terminate</button></td>`;
    tbody.appendChild(tr);
  }
  for (const btn of tbody.querySelectorAll("[data-terminate]")) {
    btn.addEventListener("click", async () => {
      await sensitive("terminate_session", {
        deviceId: btn.dataset.device,
        sessionId: btn.dataset.terminate,
      });
      refreshLive();
    });
  }
}

for (const btn of document.querySelectorAll("[data-control]")) {
  btn.addEventListener("click", async () => {
    const body = {
      deviceId: btn.dataset.device || "",
      capability: btn.dataset.capability || undefined,
    };
    const ok = await sensitive(btn.dataset.control, body);
    if (ok) {
      stepUpToken = null; // one token per sensitive action
      refreshAll();
    }
  });
}

// ── Alerts ────────────────────────────────────────────────────────────────

async function refreshAlerts() {
  const data = await api("GET", "/api/scc/alerts?includeAcknowledged=true");
  const box = el("alertsList");
  box.innerHTML = "";
  if (!data.alerts.length) {
    box.innerHTML = '<p class="hint">No security alerts. Everything looks calm.</p>';
    return;
  }
  for (const a of data.alerts) {
    const div = document.createElement("div");
    div.className = `alert sev-${a.severity}`;
    div.innerHTML = `
      <div class="title">${a.title} ${a.acknowledged ? "(acknowledged)" : ""}</div>
      <div>${a.message}</div>
      <div class="hint">→ ${a.actionHint}</div>
      <div class="meta">${fmtTime(a.timestamp)} · severity ${a.severity}` +
        `${a.relatedDeviceId ? ` · device ${a.relatedDeviceId}` : ""}</div>
      ${a.acknowledged ? "" : '<button class="btn small secondary" data-ack="' + a.id + '">Acknowledge</button>'}`;
    box.appendChild(div);
  }
  for (const btn of box.querySelectorAll("[data-ack]")) {
    btn.addEventListener("click", async () => {
      await api("POST", `/api/scc/alerts/${btn.dataset.ack}/ack`);
      refreshAlerts();
    });
  }
}

// ── Devices & desktop sessions ────────────────────────────────────────────

async function refreshDevices() {
  const data = await api("GET", "/api/scc/live");
  const tbody = el("devicesTable").querySelector("tbody");
  tbody.innerHTML = "";
  if (!data.devices.length) {
    tbody.innerHTML = '<tr><td colspan="4" class="hint">No devices registered.</td></tr>';
  }
  for (const d of data.devices) {
    const tr = document.createElement("tr");
    tr.innerHTML = `
      <td>${d.displayName || d.deviceId}</td>
      <td>${d.state || "—"}</td>
      <td>${fmtTime(d.lastSeenAt)}</td>
      <td><button class="btn danger small" data-revoke-device="${d.deviceId}">Revoke</button></td>`;
    tbody.appendChild(tr);
  }
  for (const btn of tbody.querySelectorAll("[data-revoke-device]")) {
    btn.addEventListener("click", async () => {
      if (!confirm("Revoke this device? All sessions end immediately.")) return;
      const ok = await sensitive("revoke_device", { deviceId: btn.dataset.revokeDevice });
      if (ok) refreshDevices();
    });
  }

  const sessions = await api("GET", "/api/scc/desktop-sessions");
  const dtbody = el("desktopSessions").querySelector("tbody");
  dtbody.innerHTML = "";
  for (const s of sessions.sessions) {
    const tr = document.createElement("tr");
    tr.innerHTML = `
      <td class="mono">${s.sessionId.slice(0, 16)}</td>
      <td>${fmtTime(s.createdAt)}</td>
      <td>${fmtTime(s.expiresAt)}</td>
      <td><button class="btn danger small" data-revoke-session="${s.sessionId}">Remote logout</button></td>`;
    dtbody.appendChild(tr);
  }
  for (const btn of dtbody.querySelectorAll("[data-revoke-session]")) {
    btn.addEventListener("click", async () => {
      try {
        await api("POST", "/api/scc/desktop-sessions/revoke", { sessionId: btn.dataset.revokeSession });
        refreshDevices();
      } catch (e) {
        if (e.code === "step_up_required") {
          const token = await askStepUp();
          if (token) {
            await api("POST", "/api/scc/desktop-sessions/revoke", { sessionId: btn.dataset.revokeSession });
            stepUpToken = null;
            refreshDevices();
          }
        }
      }
    });
  }

  el("loginHistory").innerHTML = (sessions.logins || [])
    .slice()
    .reverse()
    .slice(0, 15)
    .map((l) => `<div>${fmtTime(l.at)} — ${l.event} — ${l.ip || "local"}</div>`)
    .join("");
}

// ── Investigation ─────────────────────────────────────────────────────────

el("investigateBtn").addEventListener("click", async () => {
  const params = new URLSearchParams();
  const from = el("invFrom").value;
  const to = el("invTo").value;
  if (from) params.set("fromTs", String(new Date(from).getTime()));
  if (to) params.set("toTs", String(new Date(to).getTime()));
  if (el("invDevice").value) params.set("deviceId", el("invDevice").value);
  if (el("invSession").value) params.set("sessionId", el("invSession").value);

  const data = await api("GET", `/api/scc/investigate?${params.toString()}`);
  el("investigationSummary").innerHTML = `
    <p class="hint">
      ${data.summary.eventCount} events ·
      ${data.summary.verified} verified ·
      ${data.summary.clientReported} client-reported ·
      ${data.summary.unverified} UNVERIFIED
    </p>
    <p class="hint mono">${Object.entries(data.summary.byType)
      .map(([k, v]) => `${k}: ${v}`)
      .join(" · ")}</p>`;
  el("investigationTimeline").innerHTML = data.timeline
    .slice(0, 200)
    .map(
      (e) =>
        `<div class="timeline-item">${fmtTime(e.timestamp)} — <strong>${e.type}</strong>` +
        ` ${validationBadge(e.validation)} <span class="mono">${(e.sessionId || "").slice(0, 10)}</span>` +
        `<div class="hint">${JSON.stringify(e.detail || {})}</div></div>`
    )
    .join("");
});

// ── Settings ──────────────────────────────────────────────────────────────

el("setPinBtn").addEventListener("click", async () => {
  try {
    await api("POST", "/api/scc/pin", { pin: el("pinInput").value });
    el("pinStatus").textContent = "Security PIN updated.";
  } catch (e) {
    if (e.code === "step_up_required") {
      const token = await askStepUp();
      if (token) {
        await api("POST", "/api/scc/pin", { pin: el("pinInput").value });
        stepUpToken = null;
        el("pinStatus").textContent = "Security PIN updated.";
      }
    } else {
      el("pinStatus").textContent = `Failed: ${e.message}`;
    }
  }
});

// ── Refresh orchestration ─────────────────────────────────────────────────

async function refreshAll() {
  try {
    await refreshOverview();
    await refreshLedger();
    await refreshLive();
    await refreshAlerts();
    await refreshDevices();
    el("sessionBadge").textContent = "Desktop session active";
    el("sessionBadge").className = "badge good";
  } catch (e) {
    el("sessionBadge").textContent = `Error: ${e.message}`;
    el("sessionBadge").className = "badge bad";
  }
}

el("refreshBtn").addEventListener("click", refreshAll);
el("applyFiltersBtn").addEventListener("click", refreshLedger);
el("exportBtn").addEventListener("click", async () => {
  const data = await api("GET", "/api/scc/export");
  const blob = new Blob([JSON.stringify(data, null, 2)], { type: "application/json" });
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = "calcvault-scc-export.json";
  a.click();
  URL.revokeObjectURL(url);
});

// Populate the event-type filter from the server's data over time.
async function populateTypes() {
  const data = await api("GET", "/api/scc/events?limit=1000");
  const types = [...new Set(data.events.map((e) => e.type))].sort();
  const select = el("filterType");
  for (const t of types) {
    if (![...select.options].some((o) => o.value === t)) {
      const opt = document.createElement("option");
      opt.value = t;
      opt.textContent = t;
      select.appendChild(opt);
    }
  }
}

refreshAll().then(populateTypes);
setInterval(refreshAll, 10_000);
