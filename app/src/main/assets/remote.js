/* Vijana BaruBaru — phone-remote SPA */

const $  = (s) => document.querySelector(s);
const $$ = (s) => document.querySelectorAll(s);
const TOKEN_KEY = "vbtv.token";
const THEME_KEY = "vbtv.theme";

let token = localStorage.getItem(TOKEN_KEY) || "";
let me = null;            // { token, role, label }
let prefs = { networks: [], genres: [], denyLanguages: [] };
let lastDetails = null;
let searchTimer = null;
let recoverTimer = null;  // re-auth poll when locked out
let active = "browse";    // active tab — Browse is the discovery default
let browseLoaded = false;
// Live TV state — populated on first open and refreshed when the channels
// cache on the TV finishes loading.
let liveLoaded = false;
let liveChannelsAll = [];
let liveSelectedGroup = "";
let liveQuery = "";
let liveQueryTimer = null;
let livePollTimer = null;

/* ---------- icon helper ---------- */
const ic = (id, cls = "") => `<svg class="icon ${cls}"><use href="#i-${id}"/></svg>`;

/* ---------- theme ---------- */
function applyTheme(t) {
  document.documentElement.dataset.theme = t;
  const use = document.getElementById("themeIcon");
  if (use) use.setAttribute("href", t === "light" ? "#i-moon" : "#i-sun");
}
function initTheme() {
  let t = localStorage.getItem(THEME_KEY);
  if (!t) t = matchMedia("(prefers-color-scheme: light)").matches ? "light" : "dark";
  applyTheme(t);
}
initTheme();

/* ---------- fetch wrapper ---------- */
async function api(path, opts = {}) {
  const headers = Object.assign(
    { "Authorization": token ? "Bearer " + token : "" },
    opts.headers || {},
  );
  let res;
  try {
    res = await fetch(path, Object.assign({}, opts, { headers }));
  } catch (e) {
    showBanner("Network unreachable — retrying…", "error");
    throw e;
  }
  hideBanner();
  if (res.status === 403) {
    // Token rejected — start a quiet recovery poll instead of nuking immediately.
    startRecoveryPoll();
    throw new Error("forbidden");
  }
  return res;
}
const get  = (p)        => api(p).then(r => r.json());
const post = (p, body) => api(p, { method: "POST", body: body || null })
  .then(r => r.json());

/* ---------- toast ---------- */
let toastTimer;
function toast(msg) {
  const t = $("#toast"); t.textContent = msg; t.classList.remove("hidden");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => t.classList.add("hidden"), 1800);
}
// Several handlers call showToast(), which was never defined: their
// messages ("Report copied", "Logs cleared") threw instead of showing.
const showToast = toast;

/* ---------- banner (offline / re-auth) ---------- */
function showBanner(text, kind) {
  const b = $("#banner");
  b.textContent = ""; b.appendChild(svgInline("i-bulb"));
  const span = document.createElement("span"); span.textContent = " " + text;
  b.appendChild(span);
  b.className = "banner" + (kind === "error" ? " error" : "");
}
function svgInline(id) {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  svg.setAttribute("class", "icon sm");
  const use = document.createElementNS("http://www.w3.org/2000/svg", "use");
  use.setAttribute("href", "#" + id); svg.appendChild(use); return svg;
}
function hideBanner() { $("#banner").classList.add("hidden"); }

/* ---------- pair gate ---------- */
function showGate(opts = {}) {
  $("#gate").classList.remove("hidden");
  $("#app").classList.add("hidden");
  const err = $("#gateError"), wait = $("#gateWait");
  err.classList.toggle("hidden", !opts.error);
  if (opts.error) err.textContent = opts.error;
  wait.classList.toggle("hidden", !opts.waiting);
  if (opts.waiting) $("#gateWaitText").textContent = opts.waiting;
  $("#gateTitle").textContent = opts.title || "Pair this phone";
  $("#gateBody").textContent  = opts.body  ||
    "Enter the 6-character code shown on the TV — Settings → Remotes.";
}
function hideGate() {
  $("#gate").classList.add("hidden");
  $("#app").classList.remove("hidden");
}

async function pair(code) {
  const p = new URLSearchParams(); if (code) p.set("code", code);
  const res = await fetch("/api/pair?" + p.toString(), { method: "POST" });
  const j = await res.json();
  if (!j.token) throw new Error(j.error || "Pair failed");
  token = j.token; me = j;
  localStorage.setItem(TOKEN_KEY, token);
  return j;
}

$("#codeBtn").onclick = async () => {
  const code = $("#codeInput").value.trim().toUpperCase();
  if (code.length < 4) {
    showGate({ error: "Enter the code from the TV." }); return;
  }
  try {
    await pair(code);
    await afterPair();
  } catch (e) {
    showGate({ error: "Could not pair — check the code and try again." });
  }
};

$("#themeBtn").onclick = () => {
  const next = (document.documentElement.dataset.theme === "light") ? "dark" : "light";
  localStorage.setItem(THEME_KEY, next); applyTheme(next);
};

async function afterPair() {
  hideGate();
  await loadMe();
  if (!me) return;
  if (me.role === "PENDING") {
    showGate({
      title: "Waiting for approval",
      body: "Ask the TV owner to approve this phone in Settings → Remotes.",
      waiting: "Listening for approval…",
    });
    startRecoveryPoll();
    return;
  }
  try { prefs = await get("/api/me/prefs"); } catch (e) {}
  await loadHistory();
  selectTab(active === "details" ? "browse" : active);
  toast("Connected as " + me.label);
  // Non-blocking: ask the TV whether a newer release is on GitHub. Banner
  // hides itself if the user already dismissed this exact version.
  checkUpdate();
  // Network status banner — also handles the "phone can't reach TV" case
  // (we treat that the same as "TV is offline" from a UX perspective).
  startNetworkPoll();
}

async function loadMe() {
  try {
    const r = await api("/api/me");
    if (r.status !== 200) { me = null; return; }
    me = await r.json();
  } catch (e) { me = null; return; }
  $("#meLabel").textContent = me.label;
  const role = $("#meRole");
  role.textContent = me.role; role.className = "role " + me.role;
  // Devices view: managing other phones' permissions is genuinely
  // superuser-only. Debug pane is read-only and the data is already
  // token-gated, so make it available to any paired device — otherwise
  // a single misconfigured pair (reinstall, lost SUPERUSER) hides the
  // most useful diagnostic surface.
  if (me.role === "SUPERUSER") {
    $("#devicesBtn").classList.remove("hidden"); loadDevices();
  } else {
    $("#devicesBtn").classList.add("hidden");
  }
  if (me.role === "SUPERUSER" || me.role === "USER") {
    $("#debugBtn").classList.remove("hidden");
  } else {
    $("#debugBtn").classList.add("hidden");
  }
}

/* ---------- recovery: 403 or PENDING → poll until usable ---------- */
function startRecoveryPoll() {
  if (recoverTimer) return;
  recoverTimer = setInterval(async () => {
    if (!token) { stopRecoveryPoll(); return; }
    try {
      const r = await fetch("/api/me",
        { headers: { "Authorization": "Bearer " + token } });
      if (r.status === 200) {
        const j = await r.json();
        me = j;
        if (j.role === "PENDING") {
          showGate({
            title: "Waiting for approval",
            body: "Ask the TV owner to approve this phone in Settings → Remotes.",
            waiting: "Listening for approval…",
          });
          return;
        }
        stopRecoveryPoll();
        hideGate(); await afterRecover();
      } else if (r.status === 403) {
        // Token removed or device blocked — clear and ask for a new pair.
        token = ""; localStorage.removeItem(TOKEN_KEY);
        stopRecoveryPoll();
        showGate({ error: "This phone was removed — pair again." });
      }
    } catch (e) { /* keep polling */ }
  }, 3000);
}
function stopRecoveryPoll() {
  if (recoverTimer) { clearInterval(recoverTimer); recoverTimer = null; }
}
async function afterRecover() {
  await loadMe(); await loadHistory();
  selectTab(active === "details" ? "search" : active);
  toast("Reconnected");
}

/* ---------- bootstrap ---------- */
async function boot() {
  const params = new URLSearchParams(location.search);
  const urlCode = params.get("pair");
  if (urlCode && !token) {
    try { await pair(urlCode); history.replaceState(null, "", "/"); }
    catch (e) { showGate({ error: "Could not pair — open the QR on the TV again." }); return; }
  }
  if (!token) { showGate(); return; }
  try {
    const r = await fetch("/api/me",
      { headers: { "Authorization": "Bearer " + token } });
    if (r.status !== 200) {
      // Maybe the device was removed; offer to re-pair, but keep polling.
      showGate({ error: "Pairing expired — pair again or wait for re-approval." });
      startRecoveryPoll(); return;
    }
    me = await r.json();
  } catch (e) { showGate(); return; }
  await afterPair();
}

/* ---------- navigation stack ----------
   The six bottom tabs are "roots": switching between them replaces the
   single history entry so they never pile up. "details" and "episodes" are
   pushed FRAMES (history.pushState) so the phone's hardware/gesture Back pops
   them instead of reloading or exiting the whole SPA — that reload was what
   made navigation "reset" and feel broken. popstate re-renders whatever view
   the browser hands back, so Back/Forward Just Work. */
// Five tabs, each one job: Home, Live, Search, Library, Remote. Settings
// (with Devices and Debug under it) opens from the header.
const ROOT_TABS = ["browse", "live", "search", "library", "np", "debug", "devices", "settings", "logs", "about"];
let originTab = "browse";   // last root tab — pushed frames highlight it + Back falls back to it

function showPane(name) {
  active = name;
  $$(".pane").forEach(p => p.classList.remove("active"));
  $$(".tab").forEach(b => b.classList.remove("active"));
  const pane = $("#pane-" + name); if (pane) pane.classList.add("active");
  // Keep a bottom tab lit even on a pushed frame so the user keeps their
  // bearings: details highlights the tab it was opened from; the episode
  // picker highlights Now-playing.
  const tabFor = (name === "details") ? originTab
               : (name === "episodes") ? "np" : name;
  const btn = document.querySelector(`.tab[data-pane="${tabFor}"]`);
  if (btn) btn.classList.add("active");
  if (name === "np") refresh();
  if (name === "library") { loadDownloads(); loadHistory(); }
  if (name === "devices") loadDevices();
  if (name === "debug") openDebug();
  else closeDebug();
  if (name === "logs") openLogs();
  else closeLogs();
  if (name === "about") loadAbout();
  if (name === "browse") { if (!browseLoaded) loadBrowse(); loadHistory(); }
  if (name === "live" && !liveLoaded) loadLive();
}

function renderView(view) {
  showPane(view.pane);
  if (view.pane === "settings") { loadSettings(); loadPrefs(); }
  if (view.pane === "details"  && view.ctx) renderDetailsContent(view.ctx);
  if (view.pane === "episodes" && view.ctx) renderEpisodes(view.ctx);
  // A search frame can carry its query, so going back to it (or forward into
  // it from a cast tap) restores the results rather than a blank box.
  // Back affordance on Search: present only when we arrived here from
  // another frame (a cast tap), absent when Search is the root tab.
  const sBack = $("#searchBack");
  if (sBack) sBack.classList.toggle("hidden", !(view.pane === "search" && view.ctx && view.ctx.q));
  if (view.pane === "search" && view.ctx && view.ctx.q) {
    const q = $("#q");
    if (q && q.value !== view.ctx.q) {
      q.value = view.ctx.q;
      q.dispatchEvent(new Event("input", { bubbles: true }));
    }
  }
}

/** Navigate to a root tab — collapses back to a single history entry. */
function selectTab(name) {
  if (ROOT_TABS.includes(name)) originTab = name;
  history.replaceState({ pane: name, ctx: null }, "");
  renderView({ pane: name, ctx: null });
}

/** Push a back-able frame (details / episode picker). */
function pushView(pane, ctx) {
  history.pushState({ pane, ctx }, "");
  renderView({ pane, ctx });
}

window.addEventListener("popstate", (e) => {
  const st = e.state;
  if (st && st.pane) renderView({ pane: st.pane, ctx: st.ctx || null });
  else renderView({ pane: originTab || "browse", ctx: null });
});

$$(".tab").forEach(b => b.onclick = () => selectTab(b.dataset.pane));
$("#searchBack") && ($("#searchBack").onclick = () => history.back());

// Settings opens from the header; Devices and Debug (superuser only —
// visibility from fetchMe()) open from inside Settings and come back to it.
$("#settingsBtn") && ($("#settingsBtn").onclick = () => selectTab("settings"));
const devicesBtn = $("#devicesBtn");
if (devicesBtn) devicesBtn.onclick = () => selectTab("devices");
const debugBtn = $("#debugBtn");
if (debugBtn) debugBtn.onclick = () => selectTab("debug");
$("#logsBtn") && ($("#logsBtn").onclick = () => selectTab("logs"));
$("#aboutBtn") && ($("#aboutBtn").onclick = () => selectTab("about"));
$$(".sub-back").forEach(b => b.onclick = () => selectTab(b.dataset.back));
$("#homeCwAll") && ($("#homeCwAll").onclick = () => selectTab("library"));

/* ---------- Update banner ---------- */
async function checkUpdate() {
  let r;
  try { r = await get("/api/update"); } catch { return; }
  if (!r || !r.tag) return;   // device says "available:false" → no tag field
  // The user might have dismissed THIS specific version already; honour that.
  if (localStorage.getItem("vbtv.dismissedUpdate") === r.tag) return;
  $("#ubVersion").textContent = "Update available — " + (r.name || ("v" + r.tag));
  const body = String(r.notes || "")
    .replace(/[#*`]+/g, "").split("\n").map(l => l.trim()).filter(Boolean).slice(0, 2).join(" · ");
  $("#ubBody").textContent = body || "Download the latest APK.";
  $("#ubDownload").href = r.apkUrl || r.htmlUrl || "#";
  $("#updateBanner").classList.remove("hidden");
  $("#ubDismiss").onclick = () => {
    localStorage.setItem("vbtv.dismissedUpdate", r.tag);
    $("#updateBanner").classList.add("hidden");
  };
}

/* ---------- Debug pane ---------- */
let debugTimer = null;
function openDebug() {
  if (debugTimer) return;
  refreshSources();
  refreshDebug();
  debugTimer = setInterval(refreshDebug, 2500);
}
function closeDebug() {
  if (debugTimer) { clearInterval(debugTimer); debugTimer = null; }
}
async function refreshDebug() {
  let d;
  try { d = await get("/api/debug"); } catch { return; }
  if (!d) return;

  const session = d.session || {};
  const cur = d.current || {};
  const channels = Array.isArray(d.channels) ? d.channels : [];
  const events = Array.isArray(d.events) ? d.events : [];
  const today = d.today || {};
  const week = d.week || {};
  const providers = Array.isArray(d.providers) ? d.providers : [];

  // Summary stat grid (this session)
  $("#debugSummary").innerHTML = [
    statHtml("Uptime", fmtUptime(session.uptimeMs), null),
    statHtml("Plays started", session.playsStarted ?? 0, null),
    statHtml("Failures", session.playsFailed ?? 0,
      `${session.httpErrors ?? 0} HTTP errors`),
    statHtml("Rebuffers", session.rebuffers ?? 0,
      `${session.freezes ?? 0} freezes`),
  ].join("");

  // Today + 7-day rollups
  $("#debugRollups").innerHTML = [
    rollupHtml("Today", today),
    rollupHtml("Last 7 days", week),
  ].join("");

  // Providers
  $("#debugProviders").innerHTML = providers.length === 0
    ? `<div class="muted small">No provider activity yet.</div>`
    : providers.map(p => {
        const cls = p.status === "down" ? "err"
                  : p.status === "degraded" ? "warn" : "ok";
        const label = p.status[0].toUpperCase() + p.status.slice(1);
        const lastFail = p.lastFailure
          ? `<div class="muted small">${escapeHtml(p.lastFailure)}</div>` : "";
        return `
          <div class="ch-row">
            <div>
              <div class="name">${escapeHtml(p.name)}</div>
              ${lastFail}
            </div>
            <div class="badges">
              ${badge(cls, label)}
              ${badge("ok", `${p.ok} ok`)}
              ${p.err > 0 ? badge("warn", `${p.err} err`) : ""}
            </div>
          </div>`;
      }).join("");

  // Current stream
  const ratingClass = "rating-" + (cur.rating || "excellent");
  const ratingPct = ({excellent:100, good:75, fair:45, poor:20})[cur.rating || "excellent"];
  const droppedPct = ((cur.droppedRatio || 0) * 100).toFixed(1);
  const bitrateMbps = ((cur.bitrateBps || 0) / 1e6).toFixed(2);
  $("#debugStream").innerHTML = cur.kind === "none" || !cur.title
    ? `<div class="muted small">Nothing playing.</div>`
    : `
      <div class="row"><span>Title</span><span>${escapeHtml(cur.title)}</span></div>
      <div class="row"><span>Kind</span><span>${escapeHtml(cur.kind)}</span></div>
      <div class="row"><span>Resolution</span><span>${escapeHtml(cur.resolution || "—")}</span></div>
      <div class="row"><span>Bitrate</span><span>${bitrateMbps} Mbps</span></div>
      <div class="row"><span>Buffer</span><span>${((cur.bufferMs||0)/1000).toFixed(1)}s</span></div>
      <div class="row"><span>Dropped frames</span><span>${droppedPct}%</span></div>
      <div class="row"><span>Quality</span><span>${escapeHtml(cur.rating || "—")}</span></div>
      <div class="rating-bar"><div class="${ratingClass}" style="width:${ratingPct}%"></div></div>
    `;

  // Channels list — show troublesome ones first (server already sorted by
  // failures*10 + freezes*5 + rebuffers). Limit to 15 to keep the page short.
  $("#debugScope").textContent = channels.length
    ? `(${channels.length} channel${channels.length === 1 ? "" : "s"} touched)`
    : "";
  $("#debugChannels").innerHTML = channels.length === 0
    ? `<div class="muted small">No channels played yet.</div>`
    : channels.slice(0, 15).map(ch => {
        const badges = [];
        if (ch.failures > 0) badges.push(badge("err", `${ch.failures} fail`));
        if (ch.freezes > 0)  badges.push(badge("err", `${ch.freezes} froze`));
        if (ch.rebuffers > 0) badges.push(badge("warn", `${ch.rebuffers} reb`));
        badges.push(badge("ok", `${ch.plays} play${ch.plays === 1 ? "" : "s"}`));
        const lastFail = ch.lastFailure ? `<div class="muted small">${escapeHtml(ch.lastFailure)}</div>` : "";
        return `
          <div class="ch-row">
            <div>
              <div class="name">${escapeHtml(ch.name || ch.id)}</div>
              ${lastFail}
            </div>
            <div class="badges">${badges.join("")}</div>
          </div>`;
      }).join("");

  // Events
  $("#debugEvents").innerHTML = events.length === 0
    ? `<div class="muted small">No events logged yet.</div>`
    : events.slice(0, 25).map(e => `
        <div class="ev severity-${escapeHtml(e.severity || "info")}">
          <span class="ts">${fmtTs(e.atMs)}</span>
          <span class="body">${escapeHtml(e.message || "")}</span>
        </div>`).join("");
}

function statHtml(label, value, sub) {
  return `
    <div class="stat">
      <span class="label">${escapeHtml(label)}</span>
      <span class="value">${escapeHtml(String(value))}</span>
      ${sub ? `<span class="sub">${escapeHtml(sub)}</span>` : ""}
    </div>`;
}
function rollupHtml(label, bucket) {
  const b = bucket || {};
  return `
    <div class="roll">
      <span class="label">${escapeHtml(label)}</span>
      <div class="nums">
        <span>Plays</span>     <span>${b.plays    ?? 0}</span>
        <span>Failed</span>    <span>${b.failed   ?? 0}</span>
        <span>Freezes</span>   <span>${b.freezes  ?? 0}</span>
        <span>Rebuffers</span> <span>${b.rebuffers?? 0}</span>
        <span>HTTP errs</span> <span>${b.httpErrors ?? 0}</span>
      </div>
    </div>`;
}

/* ---------- Bandwidth probe ---------- */
// Film & show sources: the TV's daily source check (SourceWatch).
async function refreshSources() {
  const host = $("#srcHealth");
  if (!host) return;
  let d;
  try { d = await get("/api/sources/health"); } catch { return; }
  if (!d || !d.at) {
    host.innerHTML = `<div class="muted small">No check has run yet. It runs once a day while nothing plays, or tap Check now.</div>`;
    return;
  }
  const when = new Date(d.at).toLocaleString();
  const down = new Set(d.newlyDown || []);
  const off = new Set(d.switchedOff || []);
  const rows = Object.entries(d.bySource || {}).map(([name, frac]) => {
    const [ok, all] = String(frac).split("/").map(Number);
    let cls = ok === 0 ? "err" : ok < all ? "warn" : "ok";
    let note = "";
    if (off.has(name)) {
      cls = ok > 0 ? "warn" : "muted";
      note = ok > 0
        ? `<div class="muted small">Switched off, but serving again: it can be switched back on</div>`
        : `<div class="muted small">Switched off for everyone</div>`;
    } else if (down.has(name)) {
      note = `<div class="muted small">Stopped serving since the check before</div>`;
    }
    return `
      <div class="ch-row">
        <div><div class="name">${escapeHtml(name)}</div>${note}</div>
        <div class="badges">${badge(cls, `${ok} of ${all} titles`)}</div>
      </div>`;
  });
  const v = d.verdicts;
  if (v && v.done) {
    const list = Array.isArray(v.rows) ? v.rows : [];
    const own = list.filter(r => r.ok && !r.best).length;
    const wrong = list.filter(r => !r.ok && r.heard);
    const unclear = list.filter(r => !r.ok && !r.heard);
    const parts = [`${v.best} in English`];
    if (own) parts.push(`${own} in the film's own language (no copy has English)`);
    if (wrong.length) parts.push(`wrong language: ` +
      wrong.map(r => `${escapeHtml(r.title)} (${escapeHtml(r.heard)})`).join(", "));
    if (unclear.length) parts.push(`couldn't tell or not playable: ` +
      unclear.map(r => escapeHtml(r.title)).join(", "));
    const cls = v.right === v.done ? "ok" : "warn";
    rows.push(`
      <div class="ch-row">
        <div>
          <div class="name">Language viewers hear</div>
          <div class="muted small">${parts.join("; ")}</div>
        </div>
        <div class="badges">${badge(cls, `${v.right} of ${v.done} right`)}</div>
      </div>`);
  }
  rows.push(`<div class="muted small" style="padding-top:6px">Last checked ${escapeHtml(when)}</div>`);
  host.innerHTML = rows.join("");
}

const srcCheckBtn = $("#srcCheckBtn");
if (srcCheckBtn) {
  srcCheckBtn.onclick = async () => {
    srcCheckBtn.disabled = true;
    srcCheckBtn.textContent = "Starting…";
    let r;
    try { r = await post("/api/sources/health/run"); } catch { r = null; }
    srcCheckBtn.textContent = r && r.started ? "Running, about 10 min" : "Not now";
    if (r && !r.started && r.why) toast("Check waits: " + r.why);
    setTimeout(() => { srcCheckBtn.disabled = false; srcCheckBtn.textContent = "Check now"; refreshSources(); }, 600000);
  };
}

const bwTestBtn = $("#bwTestBtn");
if (bwTestBtn) {
  bwTestBtn.onclick = async () => {
    const result = $("#bwResult");
    bwTestBtn.disabled = true;
    bwTestBtn.textContent = "Testing…";
    result.innerHTML = `<span class="muted small">Downloading 2 MB from the TV's egress…</span>`;
    let r;
    try {
      r = await post("/api/debug/bandwidth");
    } catch (e) {
      result.innerHTML = `<span class="muted small">Couldn't reach the TV.</span>`;
      bwTestBtn.disabled = false; bwTestBtn.textContent = "Test now";
      return;
    }
    bwTestBtn.disabled = false; bwTestBtn.textContent = "Test now";
    renderBandwidthResult(r);
  };
}

function renderBandwidthResult(r) {
  const result = $("#bwResult");
  if (!r || r.verdict === "error") {
    result.innerHTML = `
      <div class="row">
        <span>Verdict</span>
        <span class="verdict-pill error">Error</span>
      </div>
      <div class="hint">${escapeHtml(r && r.error || "Test failed.")}</div>`;
    return;
  }
  const v = String(r.verdict || "fair");
  const mbps = Number(r.mbps || 0);
  // Compare against the currently-playing channel's bitrate (if any) and
  // give the user a one-line verdict that's actionable.
  let hint = "";
  if (v === "excellent") hint = "Plenty of headroom for any live channel.";
  else if (v === "good") hint = "1080p HD live channels should play smoothly.";
  else if (v === "fair") hint = "720p live channels OK; 1080p HD will rebuffer.";
  else hint = "Even SD channels will rebuffer. Move closer to your router or switch to wired.";

  result.innerHTML = `
    <div class="row">
      <span>Throughput</span>
      <span>${mbps.toFixed(2)} Mbps</span>
    </div>
    <div class="row">
      <span>Sample</span>
      <span>${Math.round((r.bytes || 0)/1024)} KB in ${Math.round(r.elapsedMs || 0)} ms</span>
    </div>
    <div class="row">
      <span>Verdict</span>
      <span class="verdict-pill ${escapeHtml(v)}">${escapeHtml(v.toUpperCase())}</span>
    </div>
    <div class="hint">${escapeHtml(hint)}</div>`;
}

// Clear button — POST /api/debug/clear, refresh once so the user sees the reset.
const debugClearBtn = $("#debugClearBtn");
if (debugClearBtn) {
  debugClearBtn.onclick = async () => {
    debugClearBtn.disabled = true;
    debugClearBtn.textContent = "Clearing…";
    try {
      await post("/api/debug/clear");
      await refreshDebug();
      showToast("Logs cleared");
    } catch (e) { showToast("Couldn't clear"); }
    debugClearBtn.disabled = false;
    debugClearBtn.textContent = "Clear";
  };
}

/* ---------- Network status banner ----------
 * Polls /api/network every 8s — light, doesn't need to be precise. State
 * comes from the TV's NetworkMonitor (Online / Checking / OfflineLong).
 * Banner is hidden when "online", quiet when "checking", severe when
 * offline >3 min OR when we can't reach the TV at all. */
let netBannerTimer = null;
async function pollNetwork() {
  let r = null;
  let phoneCanReachTv = true;
  try { r = await get("/api/network"); }
  catch { phoneCanReachTv = false; }
  const banner = $("#netBanner");
  const text = $("#netBannerText");
  if (!phoneCanReachTv) {
    banner.classList.remove("hidden");
    banner.classList.add("severe");
    text.textContent = "Phone can't reach the TV. Are you on the same Wi-Fi?";
    return;
  }
  const state = r && r.state;
  if (!state || state === "online") {
    banner.classList.add("hidden");
    banner.classList.remove("severe");
    return;
  }
  banner.classList.remove("hidden");
  if (state === "checking") {
    banner.classList.remove("severe");
    text.textContent = "Checking the TV's connection…";
  } else { // offlinelong
    banner.classList.add("severe");
    const mins = Math.floor((r.sinceMs || 0) / 60000);
    text.textContent = mins > 60
      ? "TV's been offline over an hour. Try moving closer to the router."
      : "TV is offline. We'll keep watching for it.";
  }
}
function startNetworkPoll() {
  if (netBannerTimer) return;
  pollNetwork();
  netBannerTimer = setInterval(pollNetwork, 8000);
}
function badge(severity, text) {
  return `<span class="badge ${severity}">${escapeHtml(text)}</span>`;
}
function fmtUptime(ms) {
  if (!ms) return "0s";
  const s = Math.floor(ms / 1000);
  const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), r = s % 60;
  if (h > 0) return `${h}h ${m}m`;
  if (m > 0) return `${m}m ${r}s`;
  return `${r}s`;
}
function fmtTs(elapsedMs) {
  const s = Math.floor(elapsedMs / 1000);
  const m = Math.floor(s / 60), r = s % 60;
  return `${m}:${String(r).padStart(2, "0")}`;
}

/* ---------- search ---------- */
$("#q").addEventListener("input", (e) => {
  clearTimeout(searchTimer);
  searchTimer = setTimeout(() => doSearch(e.target.value), 320);
});
async function doSearch(q) {
  const grid = $("#results");
  if (q.trim().length < 2) {
    grid.innerHTML = ""; $("#searchEmpty").classList.remove("hidden");
    renderHistory();   // show recent searches when the field is empty
    return;
  }
  $("#searchEmpty").classList.add("hidden");
  $("#histWrap")?.classList.add("hidden");
  grid.innerHTML = skeletonGrid(6);
  let items = [], person = null;
  try {
    const res = await get("/api/search?q=" + encodeURIComponent(q));
    // The endpoint returns a bare array normally, or {results, person} when
    // the query matched an actor/director/producer. Handle both so an older
    // shape never breaks search.
    if (Array.isArray(res)) { items = res; }
    else { items = res.results || []; person = res.person || null; }
  }
  catch (e) { grid.innerHTML = `<div class="muted small">Search failed.</div>`; return; }
  if (!items.length) {
    grid.innerHTML = `<div class="muted small">No matches.</div>`; return;
  }
  grid.innerHTML = "";
  // Head a filmography with who it belongs to, so it reads as "their work"
  // rather than as odd title matches.
  if (person && person.name) {
    const head = document.createElement("div");
    head.className = "person-head";
    const role = person.department === "Directing" ? "Directed by"
      : person.department === "Production" ? "Produced by"
      : "Starring";
    head.innerHTML = `
      ${person.profile ? `<img class="person-pic" src="${person.profile}" />` : ""}
      <div>
        <div class="person-name">${escapeHtml(person.name)}</div>
        <div class="person-role">${role} · ${items.length} titles</div>
      </div>`;
    grid.appendChild(head);
  }
  // Split into Series and Movies so it's obvious what you're looking at,
  // instead of one mixed wall of posters. A person's filmography keeps its
  // header above the groups.
  const series = items.filter(it => it.isSeries || it.type === 2);
  const movies = items.filter(it => !(it.isSeries || it.type === 2));
  const section = (label, rows) => {
    if (!rows.length) return;
    const h = document.createElement("div");
    h.className = "res-head";
    h.innerHTML = `${label} <span class="res-count">${rows.length}</span>`;
    grid.appendChild(h);
    rows.forEach(it => grid.appendChild(searchCard(it)));
  };
  // Lead with whichever group is larger — searching a series name shouldn't
  // put three loose films above the season run you actually wanted.
  if (series.length > movies.length) { section("Series", series); section("Movies", movies); }
  else { section("Movies", movies); section("Series", series); }
  histAddWhenSettled(q); // keep only the term typing settled on
}
function skeletonGrid(n) {
  let out = ""; for (let i = 0; i < n; i++) {
    out += `<div class="card-item">
      <div class="poster"></div>
      <div class="meta"><div class="t" style="background:var(--surface-2);height:1.2em;border-radius:6px"></div></div>
    </div>`;
  } return out;
}
function searchCard(it) {
  const el = document.createElement("div");
  el.className = "card-item";
  const badge = it.isSeries
    ? `<span class="badge tv">TV</span>`
    : `<span class="badge movie">Movie</span>`;
  // Source badge — the APK shows this; the remote used to render 4KHDHub and
  // MovieBox rows identically, so you could not tell where a title came from.
  const prov = it.provider && it.provider !== "MovieBox"
    ? `<span class="badge src">${it.provider}</span>` : "";
  const rating = it.rating
    ? `<span class="rating">${ic("star","sm")}${it.rating.toFixed(1)}</span>` : "";
  el.innerHTML = `
    <img class="poster" loading="lazy" src="${it.cover}" onerror="this.style.opacity=.3" />
    <div class="meta">
      <div class="t">${escapeHtml(it.title)}</div>
      <div class="s">${badge}${prov}${it.year ? `<span>${it.year}</span>` : ""}${rating}</div>
    </div>`;
  el.onclick = () => openDetails(it);
  return el;
}
function escapeHtml(s) {
  return (s || "").replace(/[&<>"]/g, c => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;",
  }[c]));
}

// Colored initials tile for a channel with no (or a broken) logo. Hue is
// hashed from the name so the same channel always gets the same color, and
// distinct channels spread across the wheel. Up to 3 letters from the
// significant words (e.g. "SuperSport 2" -> "SS2", "beIN Sports" -> "BS").
function channelMonogram(name) {
  const raw = (name || "").trim();
  const words = raw.replace(/[^a-zA-Z0-9 ]/g, "").split(/\s+/).filter(Boolean);
  let letters;
  if (words.length >= 2) {
    letters = words.slice(0, 3).map(w => w[0]).join("");
  } else {
    letters = (words[0] || raw || "?").slice(0, 3);
  }
  letters = (letters || "?").toUpperCase();
  let h = 0;
  for (const c of raw) h = (h * 31 + c.charCodeAt(0)) >>> 0;
  const hue = h % 360;
  return `<span class="ph-mono" style="background:linear-gradient(135deg,` +
    `hsl(${hue} 52% 34%),hsl(${(hue + 40) % 360} 52% 22%))">` +
    `${escapeHtml(letters)}</span>`;
}

/* ---------- details ---------- */
function openDetails(it) {
  pushView("details", it);
}
async function renderDetailsContent(it) {
  lastDetails = { item: it, seasons: [] };
  $("#dCover").src = it.cover || "";
  $("#dTitle").textContent = it.title;
  setDetailsMeta(it.isSeries, it.year, it.rating);
  $("#dEpisodes").classList.toggle("hidden", !it.isSeries);

  // Reset per-open UI state (trailer + cast re-appear below if present).
  $("#dTrailer").classList.add("hidden");
  renderCast([]);

  const isTmdb = it.subjectId && it.subjectId.startsWith("tmdb:");
  $("#dDesc").textContent = it.overview || (isTmdb ? "" : "Loading…");

  // Rich details — accurate poster/backdrop/rating/trailer/cast from TMDB
  // (matched by title, so it works for tmdb:, aoneroom and 4k: items alike).
  try {
    const d = await get("/api/details?subjectId=" +
      encodeURIComponent(it.subjectId) +
      "&title=" + encodeURIComponent(it.title || ""));
    if (d.description) $("#dDesc").textContent = d.description;
    else if (!it.overview) $("#dDesc").textContent = "";
    if (d.poster || d.backdrop) $("#dCover").src = d.poster || d.backdrop;
    setDetailsMeta(it.isSeries, it.year, d.rating || it.rating);
    if (d.trailer) showTrailerButton(d.trailer);
    renderCast(d.cast || []);
  } catch (e) { if (!it.overview) $("#dDesc").textContent = ""; }

  // Real seasons + episodes — /api/episodes bridges TMDB→aoneroom and returns
  // only what actually exists, so no hardcoded Seasons 1-8 and no typing an
  // episode number that resolves to nothing.
  if (it.isSeries) {
    $("#dEpStatus").textContent = "Loading episodes…";
    $("#dSeason").innerHTML = ""; $("#dEpisode").innerHTML = "";
    const seasons = await fetchEpisodeMap(it);
    if (!seasons.length) {
      $("#dEpStatus").textContent = "Episodes unavailable for this title.";
      return;
    }
    lastDetails.seasons = seasons;
    const sel = $("#dSeason");
    seasons.forEach(s => {
      const o = document.createElement("option");
      o.value = s.season; o.textContent = "Season " + s.season;
      sel.appendChild(o);
    });
    fillDetailEpisodes(seasons[0].season);
    sel.onchange = () => fillDetailEpisodes(Number(sel.value));
    $("#dEpStatus").textContent = "";
  }
}
/** "Series · 2024 · (star) 6.8" — the star is an icon, so this is markup; every
 *  text part is escaped. (Written with textContent before, which printed
 *  the icon's <svg> tag on the page.) */
function setDetailsMeta(isSeries, year, rating) {
  const parts = [isSeries ? "Series" : "Movie"];
  if (year) parts.push(escapeHtml(String(year)));
  if (rating) parts.push(`<span class="rating">${ic("star", "sm")} ${Number(rating).toFixed(1)}</span>`);
  $("#dSub").innerHTML = parts.join(" · ");
}
// ---- Trailer ----
// For TMDB picks (no aoneroom details fetch), still resolve a trailer via
// the details endpoint keyed by title.
async function loadTrailerButton(it) {
  try {
    const d = await get("/api/details?subjectId=" +
      encodeURIComponent(it.subjectId) +
      "&title=" + encodeURIComponent(it.title || ""));
    if (d.trailer) showTrailerButton(d.trailer);
  } catch (e) { /* no trailer, no button */ }
}
function showTrailerButton(ytId) {
  const btn = $("#dTrailer");
  btn.classList.remove("hidden");
  btn.onclick = () => openTrailer(ytId);
}
// Cast row (TMDB credits from /api/details): photo + name + character.
function renderCast(list) {
  const wrap = $("#dCast");
  if (!wrap) return;
  if (!list || !list.length) { wrap.innerHTML = ""; wrap.classList.add("hidden"); return; }
  wrap.classList.remove("hidden");
  wrap.innerHTML = '<h3>Cast</h3><div class="cast-row">' + list.map((c, i) =>
    '<div class="cast-item" role="button" tabindex="0" data-actor="' + i + '">' +
      '<div class="cast-pic"' +
        (c.profile ? ' style="background-image:url(\'' + c.profile + '\')"' : '') + '></div>' +
      '<div class="cast-name">' + escapeHtml(c.name || '') + '</div>' +
      (c.character ? '<div class="cast-char">' + escapeHtml(c.character) + '</div>' : '') +
    '</div>').join('') + '</div>';
  // Tapping a cast member searches for them, which surfaces their whole
  // filmography (the person search added in v0.1.193) — so you can go from
  // "who is that?" to "what else are they in?" in one tap.
  wrap.querySelectorAll('.cast-item').forEach(el => {
    const name = list[+el.dataset.actor] && list[+el.dataset.actor].name;
    if (!name) return;
    const go = () => showActor(name);
    el.onclick = go;
    el.onkeydown = (e) => {
      if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); go(); }
    };
  });
}

/** Jump to Search and look up [name] — used by the cast list. */
function showActor(name) {
  const q = $("#q");
  if (!q) return;
  // pushView, NOT selectTab: selectTab uses history.replaceState, which drops
  // the frame you came from — tapping a cast member from a film left you with
  // no way back to that film. Pushing keeps the details page behind this one.
  pushView("search", { q: name });
  toast("Showing " + name);
}
function openTrailer(ytId) {
  const wrap = $("#trailerFrameWrap");
  wrap.innerHTML =
    '<iframe src="https://www.youtube.com/embed/' + ytId +
    '?autoplay=1&playsinline=1&rel=0&modestbranding=1" ' +
    'frameborder="0" allow="autoplay; encrypted-media" allowfullscreen></iframe>';
  $("#trailerModal").classList.remove("hidden");
}
function closeTrailer() {
  $("#trailerModal").classList.add("hidden");
  $("#trailerFrameWrap").innerHTML = "";  // stop playback
}
$("#trailerClose").onclick = closeTrailer;
$(".trailer-backdrop").onclick = closeTrailer;

// Back returns to wherever you came from (Browse / Search / History / …)
// via the history stack, not a hardcoded tab.
$("#detailsBack").onclick = () => history.back();

/* ---------- real episode map (shared by details + the picker) ---------- */
async function fetchEpisodeMap(it) {
  const params = new URLSearchParams({ subjectId: it.subjectId || "" });
  if (it.title) params.set("title", it.title);
  if (it.year)  params.set("year", it.year);
  params.set("type", it.type != null ? it.type : 2);
  try {
    const d = await get("/api/episodes?" + params.toString());
    return (d && d.seasons) || [];
  } catch (e) { return []; }
}
function fillDetailEpisodes(se) {
  const season = (lastDetails.seasons || []).find(s => Number(s.season) === Number(se));
  const sel = $("#dEpisode"); sel.innerHTML = "";
  (season ? season.episodes : []).forEach(n => {
    const o = document.createElement("option");
    o.value = n; o.textContent = "Episode " + n;
    sel.appendChild(o);
  });
}

/* ---------- episode picker (jump to any season/episode, incl. while playing) ---------- */
let epPick = null;   // { subjectId, title, year, type, cover, se, ep, seasons }

function openEpisodePicker(ctx) { pushView("episodes", ctx); }
$("#epBack").onclick = () => history.back();

async function renderEpisodes(ctx) {
  epPick = Object.assign({}, ctx);
  $("#epPickTitle").textContent = cleanShow(ctx.title) || "Episodes";
  $("#epSeasonChips").innerHTML = "";
  $("#epGrid").innerHTML = "";
  $("#epPickStatus").textContent = "Loading episodes…";
  const seasons = await fetchEpisodeMap(ctx);
  if (!seasons.length) {
    $("#epPickStatus").textContent = "No episodes found for this title.";
    return;
  }
  epPick.seasons = seasons;
  let activeSe = Number(ctx.se);
  if (!seasons.some(s => Number(s.season) === activeSe)) activeSe = Number(seasons[0].season);
  drawEpSeasons(activeSe);
  drawEpGrid(activeSe);
  $("#epPickStatus").textContent = "";
}
function drawEpSeasons(activeSe) {
  const host = $("#epSeasonChips"); host.innerHTML = "";
  epPick.seasons.forEach(s => {
    const chip = document.createElement("button");
    const on = Number(s.season) === Number(activeSe);
    chip.className = "ep-season" + (on ? " on" : "");
    chip.setAttribute("role", "tab");
    chip.setAttribute("aria-selected", String(on));
    chip.textContent = "Season " + s.season;
    chip.onclick = () => { drawEpSeasons(s.season); drawEpGrid(s.season); };
    host.appendChild(chip);
    if (on) requestAnimationFrame(() =>
      chip.scrollIntoView({ block: "nearest", inline: "center" }));
  });
}
function drawEpGrid(se) {
  const host = $("#epGrid"); host.innerHTML = "";
  const season = epPick.seasons.find(s => Number(s.season) === Number(se));
  if (!season) return;
  const play = async (n) => {
    const pp = new URLSearchParams({
      subjectId: epPick.subjectId, title: epPick.title || "",
      cover: epPick.cover || "", type: epPick.type != null ? epPick.type : 2,
      se: se, ep: n,
    });
    if (epPick.year) pp.set("year", epPick.year);
    await post("/api/play?" + pp.toString());
    toast(`Playing season ${se}, episode ${n}…`);
    selectTab("np");
  };
  const rows = {};
  season.episodes.forEach(n => {
    const isCur = Number(epPick.se) === Number(se) && Number(epPick.ep) === Number(n);
    const row = document.createElement("button");
    row.className = "ep-item" + (isCur ? " current" : "");
    row.innerHTML = `
      <span class="ep-thumb"><span class="ep-thumb-n">${n}</span></span>
      <span class="ep-body">
        <span class="ep-title">Episode ${n}</span>
        <span class="ep-meta">${isCur ? '<span class="ep-now">Playing</span>' : ""}</span>
        <span class="ep-ov"></span>
      </span>`;
    row.onclick = () => play(n);
    host.appendChild(row);
    rows[n] = row;
    if (isCur) requestAnimationFrame(() => row.scrollIntoView({ block: "center" }));
  });
  // Names, stills and runtimes arrive a moment later.
  fetchSeasonMeta(epPick.subjectId, epPick.title, epPick.year, se).then(eps => {
    if (Number($("#epSeasonChips .ep-season.on")?.textContent.replace(/\D/g, "")) !== Number(se)) return;
    (eps || []).forEach(e => {
      const row = rows[e.number];
      if (!row) return;
      if (e.still) {
        const th = row.querySelector(".ep-thumb");
        const im = document.createElement("img");
        im.loading = "lazy"; im.alt = ""; im.src = e.still;
        im.onerror = () => im.remove();
        th.prepend(im);
      }
      row.querySelector(".ep-title").textContent = e.name ? `${e.number}. ${e.name}` : `Episode ${e.number}`;
      const meta = row.querySelector(".ep-meta");
      if (e.runtime) meta.insertAdjacentHTML("beforeend", `<span>${e.runtime} min</span>`);
      row.querySelector(".ep-ov").textContent = e.overview || "";
    });
  });
}

$("#dPlay").onclick = async () => {
  if (!lastDetails) return;
  const it = lastDetails.item;
  const p = new URLSearchParams({
    subjectId: it.subjectId, title: it.title, cover: it.cover || "", type: it.type,
  });
  if (it.year)     p.set("year", it.year);
  if (it.isSeries) {
    p.set("se", $("#dSeason").value || "1");
    p.set("ep", $("#dEpisode").value || "1");
  }
  await post("/api/play?" + p.toString());
  toast("Playing on TV…"); selectTab("np");
};
$("#dDl").onclick = async () => {
  if (!lastDetails) return;
  const it = lastDetails.item;
  const p = new URLSearchParams({
    subjectId: it.subjectId, title: it.title, cover: it.cover || "", type: it.type,
  });
  if (it.year)     p.set("year", it.year);
  if (it.isSeries) {
    p.set("se", $("#dSeason").value || "1");
    p.set("ep", $("#dEpisode").value || "1");
  }
  await post("/api/downloads/start?" + p.toString());
  toast("Queued for download"); selectTab("library");
};

/* ---------- now playing ---------- */
const fmt = (ms) => { const s = Math.floor(ms / 1000);
  const m = Math.floor(s / 60); return m + ":" + String(s % 60).padStart(2, "0"); };

/** True while the user is actively dragging the volume slider — we want to
 *  pause the refresh→update→snap-back loop until they let go. */
let volSliding = false;
/** Same idea for the position scrubber. */
let posSliding = false;
let lastDurationMs = 0;

let lastState = null;   // most recent /api/state — used by the "All episodes" button
async function refresh() {
  try {
    const s = await get("/api/state");
    lastState = s;
    // Empty vs playing: when the TV isn't playing anything, show the clean
    // "Nothing playing" state and hide the transport/volume cards so the
    // page isn't a stack of dead controls. Continue Watching stays visible.
    const active = !!(s.title && s.title.trim());
    $("#npEmpty").hidden = active;
    $("#npCard").hidden = !active;
    $("#volCard").hidden = !active;
    // Artwork, titles and synopsis (see renderNpHero).
    renderNpHero(s);
    const skipBtn = $("#npSkip");
    if (skipBtn) {
      skipBtn.hidden = !s.skip;
      if (s.skip) $("#npSkipLabel").textContent = s.skip;
    }
    // Remember what's playing so the hero can open its details on tap.
    nowPlayingItem = s.subjectId && !s.live ? {
      subjectId: s.subjectId,
      title: cleanShow(s.showTitle || s.title),
      cover: s.cover || "",
      type: s.type || 0,
      year: s.year || 0,
    } : null;
    if (!active) loadNpEmptyCw();
    // If the Details page selectors are open for the same series the TV
    // is auto-advancing through, mirror the live episode into the picker
    // so the user doesn't see a stale S1E1 while the TV plays S1E4.
    if (lastDetails?.item?.isSeries && s.season != null && s.episode != null) {
      const dSe = $("#dSeason"); const dEp = $("#dEpisode");
      if (dSe && Number(dSe.value) !== s.season) dSe.value = String(s.season);
      if (dEp && Number(dEp.value) !== s.episode) dEp.value = String(s.episode);
    }
    // Position display — skip while the user is dragging; their drag is
    // already updating the time text via the slider's `input` handler.
    if (!posSliding) {
      $("#npPos").textContent = fmt(s.position || 0);
    }
    // Time left, not the runtime: what the viewer actually wants to know.
    const left = Math.max(0, (s.duration || 0) - (s.position || 0));
    setText($("#npDur"), s.duration ? "-" + fmt(left) : "0:00");
    lastDurationMs = s.duration || 0;
    // Position scrubber: range is 0..1000 (thousandths of duration). Avoid
    // the snap-back fight by skipping the write while the user is dragging.
    if (!posSliding) {
      const pct = s.duration ? Math.round(s.position / s.duration * 1000) : 0;
      const scrub = $("#npScrub");
      if (Number(scrub.value) !== pct) scrub.value = pct;
      // Disable the scrubber for live streams (duration is 0/unknown) and
      // for movies that haven't started loading yet.
      scrub.disabled = !s.duration;
    }
    // Skip the play/pause icon swap if it's already correct — every textContent
    // / innerHTML write is a layout invalidation, which is what made tapping
    // feel like the page "jumped" each second when the poll fired.
    const wantPlay = s.playing ? "pause" : "play";
    if ($("#pp").dataset.icon !== wantPlay) {
      $("#pp").innerHTML = ic(wantPlay, "lg");
      $("#pp").dataset.icon = wantPlay;
    }
    // Toggle the episode controls row visibility based on series state.
    // CSS hides the row when data-show-eps="false" — we flip the attr so
    // the user only sees Prev/Next/Stop while a series is playing.
    // Show whenever a SERIES is playing (type==1), even if the current
    // episode isn't tracked. For HBO-tier titles (House of the Dragon,
    // Wednesday, etc.) the play uses aoneroom's subject-level resource —
    // state.episode comes back null, but the show IS a series and the
    // user should still be able to open the picker to switch episodes.
    // Previously the picker was gated on s.episode != null and stayed
    // hidden for those titles, locking the user into whatever the
    // subject-level resource happened to be.
    // SubjectType codes are MOVIE(1) and TV_SERIES(2), so `type === 1` was
    // backwards: every FILM showed "All episodes" and the Prev/Next episode
    // row, which do nothing on a movie. The TV now states isSeries outright;
    // the type check stays as a fallback for an older TV build, fixed to 2.
    const playingSeries = !!s.subjectId &&
      (s.isSeries === true || s.type === 2 ||
       s.season != null || s.episode != null);
    const showEps = playingSeries ? "true" : "false";
    document.querySelectorAll(".np-eps").forEach(el => { el.dataset.showEps = showEps; });
    // Cache the title for the Live channel grid render so the
    // currently-playing tile shows a "NOW PLAYING" badge instead of
    // being clickable. Re-render the grid only when the title actually
    // changed — otherwise every 1 s poll thrashes the DOM.
    if (s.title !== lastNowPlayingTitle) {
      lastNowPlayingTitle = s.title || "";
      if (liveChannelsAll.length) renderLiveChannels();
    }
    const volStr = (s.volume ?? "—") + (s.volume != null ? "%" : "");
    if ($("#volPct").textContent !== volStr) $("#volPct").textContent = volStr;
    if (typeof s.volume === "number") {
      // The TV has caught up with what we asked for — stop shadowing it.
      if (volPending !== null &&
          (s.volume === volPending || Date.now() > volPendingUntil)) {
        volPending = null;
      }
      const shadowing = volSliding || volPending !== null;
      if (!shadowing && Number($("#volSlider").value) !== s.volume) {
        $("#volSlider").value = s.volume;
      }
    }
    syncTracks(s);
  } catch (e) { /* ignore */ }
}

/* ---------- Now playing: artwork, titles, synopsis ----------
   The TV's state carries the player's label ("S12E12 · Family Guy") and
   whatever cover the title was started with. The card wants the show's
   name once, the episode's own name, still and synopsis, and for live TV
   the channel and the match on now. Details and episode lists are fetched
   once per title / season and cached here. */
const npMeta = { details: {}, seasons: {} };

/** "S12E12 · Family Guy S1-S23" -> "Family Guy". */
function cleanShow(t) {
  return (t || "").replace(/^S\d+E\d+\s*[·-]\s*/i, "")
    .replace(/\s+S\d+\s*-\s*S?\d+\s*$/i, "").trim();
}
function setText(el, text) { if (el && el.textContent !== text) el.textContent = text; }
/** An <img> for [url] that turns into the title's initials if it fails;
 *  just the initials when there is no url. */
function artHtml(url, name) {
  const mark = initials(name);
  if (!url) return `<span class="art-mark">${mark}</span>`;
  return `<img loading="lazy" src="${escapeHtml(url)}" alt=""
    onerror="this.replaceWith(Object.assign(document.createElement('span'),{className:'art-mark',textContent:'${mark}'}))"/>`;
}
/** Up to two initials, for a tile with no artwork. */
function initials(name) {
  return (name || "").split(/\s+/).filter(w => /^[A-Za-z0-9]/.test(w))
    .slice(0, 2).map(w => w[0].toUpperCase()).join("") || "?";
}
/** "SPORTS (DADDY LIVE)" -> "Sports". */
function groupLabel(g) {
  const t = (g || "").replace(/\(.*?\)/g, "").trim().toLowerCase();
  return t ? t.charAt(0).toUpperCase() + t.slice(1) : "";
}
function clockOf(unix) {
  return new Date(unix * 1000).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
}
function npFetchDetails(s) {
  const key = s.subjectId;
  if (!key || key in npMeta.details) return;
  npMeta.details[key] = null;   // in flight
  get("/api/details?subjectId=" + encodeURIComponent(key) +
      "&title=" + encodeURIComponent(cleanShow(s.showTitle || s.title)))
    .then(d => { npMeta.details[key] = d || {}; if (lastState) renderNpHero(lastState); })
    .catch(() => { npMeta.details[key] = {}; });
}
/** Episode names/stills for a season (cached by title + season). */
function fetchSeasonMeta(subjectId, title, year, se) {
  const key = subjectId + "|" + se;
  if (key in npMeta.seasons) {
    const v = npMeta.seasons[key];
    return v instanceof Promise ? v : Promise.resolve(v);
  }
  const p = new URLSearchParams({ subjectId, title: cleanShow(title), se });
  if (year) p.set("year", year);
  const req = get("/api/episodes/meta?" + p.toString())
    .then(d => (npMeta.seasons[key] = (d && d.episodes) || []))
    .catch(() => (npMeta.seasons[key] = []));
  npMeta.seasons[key] = req;
  return req;
}
function npEpisodeMeta(s) {
  const eps = npMeta.seasons[s.subjectId + "|" + s.season];
  return Array.isArray(eps) ? eps.find(e => Number(e.number) === Number(s.episode)) : null;
}

function renderNpHero(s) {
  const live = s.live || null;
  const series = !live && !!s.subjectId &&
    (s.isSeries === true || s.type === 2 || s.season != null);
  if (!live && s.subjectId) {
    npFetchDetails(s);
    if (series && s.season != null) {
      const key = s.subjectId + "|" + s.season;
      if (!(key in npMeta.seasons)) {
        fetchSeasonMeta(s.subjectId, s.showTitle || s.title, s.year, s.season)
          .then(() => { if (lastState) renderNpHero(lastState); });
      }
    }
  }
  const det = (s.subjectId && npMeta.details[s.subjectId]) || {};
  const ep = series ? npEpisodeMeta(s) : null;
  const showName = live ? (live.name || s.title) : cleanShow(s.showTitle || s.title);

  // Artwork: episode still > backdrop > the cover it was started with.
  const art = $("#npArt"), img = $("#npArtImg"), mark = $("#npArtMark");
  art.classList.toggle("is-live", !!live);
  const src = live ? (live.logo || "")
    : ((ep && ep.still) || det.backdrop || s.cover || det.poster || "");
  if (!img.dataset.bound) {
    img.dataset.bound = "1";
    img.onerror = () => { img.hidden = true; mark.hidden = false; };
  }
  setText(mark, initials(showName));
  if (src) {
    if (img.getAttribute("src") !== src) { img.hidden = false; mark.hidden = true; img.src = src; }
  } else {
    img.removeAttribute("src"); img.hidden = true; mark.hidden = false;
  }
  $("#npLivePill").hidden = !live;

  let eyebrow = "", sub = "";
  if (live) {
    eyebrow = groupLabel(live.group) || "Live TV";
    if (live.event) {
      sub = "On now: " + live.event + (live.eventStart ? " · " + clockOf(live.eventStart) : "");
    }
  } else if (series) {
    eyebrow = s.season != null ? `Season ${s.season} · Episode ${s.episode}` : "Series";
    sub = (ep && ep.name) || "";
  } else {
    eyebrow = ["Movie", s.year || null].filter(Boolean).join(" · ");
  }
  setText($("#npEyebrow"), eyebrow);
  setText($("#npTitle"), showName);
  const subEl = $("#npSub");
  setText(subEl, sub); subEl.hidden = !sub;

  // Synopsis: the episode's own, else the title's (TMDB), else the TV's.
  const desc = $("#npDesc");
  const text = live ? ""
    : ((ep && ep.overview) || det.description || s.description || "").trim();
  if (desc.dataset.text !== text) {
    desc.dataset.text = text; desc.textContent = text; desc.classList.remove("expanded");
  }
  desc.hidden = !text;
  if (!desc.dataset.bound) {
    desc.dataset.bound = "1";
    desc.onclick = () => desc.classList.toggle("expanded");
  }

  // Live TV: no timeline to scrub, nothing to skip 10 s through.
  $("#npProgress").hidden = !!live;
  document.querySelectorAll(".np-seek").forEach(b => { b.hidden = !!live; });
  // An <svg>: no `hidden` property, so use display.
  $("#npInfoHint").style.display = (live || !s.subjectId) ? "none" : "";
}

/** Nothing playing: the last few titles, one tap to resume. */
let npEmptyCwAt = 0;
async function loadNpEmptyCw() {
  if (Date.now() - npEmptyCwAt < 60_000) return;
  npEmptyCwAt = Date.now();
  let items = []; try { items = await get("/api/history"); } catch (e) { return; }
  const box = $("#npEmptyCw");
  if (!box) return;
  const recent = items.filter(it => it.kind !== "channel").slice(0, 3);
  box.innerHTML = recent.length ? '<div class="np-empty-h">Continue watching</div>' : "";
  recent.forEach(it => {
    const pct = Math.round((it.progress || 0) * 100);
    const b = document.createElement("button");
    b.className = "np-cw";
    b.innerHTML = `
      <span class="np-cw-art">${artHtml(it.cover, cleanShow(it.title))}${pct > 0
        ? `<span class="cw-bar"><span style="width:${pct}%"></span></span>` : ""}</span>
      <span class="np-cw-text">
        <span class="np-cw-t">${escapeHtml(cleanShow(it.title))}</span>
        <span class="np-cw-s">${it.season > 0 ? `Season ${it.season} · Episode ${it.episode}` : "Movie"}</span>
      </span>
      ${ic("play", "sm")}`;
    b.onclick = async () => {
      await post("/api/play?" + new URLSearchParams({
        subjectId: it.subjectId, title: it.title, cover: it.cover, type: it.type,
        se: it.season || "", ep: it.episode || "",
      }));
      toast("Playing on TV…");
      npEmptyCwAt = 0;
    };
    box.appendChild(b);
  });
}
document.querySelectorAll("#npEmpty [data-go]").forEach(b => {
  b.onclick = () => selectTab(b.dataset.go);
});

/** Poster failed to load (dead URL): fall back to the placeholder tile. */
function npCoverFallback() {
  const img = document.getElementById("npCover");
  const ph = document.getElementById("npCoverPh");
  if (img) img.hidden = true;
  if (ph) ph.hidden = false;
}

/** Render the quality + audio + subtitle pickers when there's an active
 *  stream. */
function syncTracks(s) {
  const qs = s.qualities || [], ds = s.dubs || [];
  const subs = s.subtitles || [];
  const card = $("#trackCard");
  // Use the `hidden` attribute (boolean) rather than toggling style.display.
  // Together with the layout-stability rules in CSS, this avoids the brief
  // reflow the user saw every time playback state ticked.
  const hasQa = qs.length > 0 || ds.length > 0;
  const hasCc = subs.length > 0;
  const show = hasQa || hasCc;
  card.hidden = !show;
  if (!show) return;
  // Quality/Audio row only when those exist.
  $("#qaLabels").hidden = !hasQa;
  $("#qaRow").hidden = !hasQa;
  // Each picker only when it has something to pick: an empty Audio box
  // next to Quality was the usual sight (most sources have one audio track).
  const qaLabels = $("#qaLabels").children;
  if (qaLabels[0]) qaLabels[0].hidden = qs.length === 0;
  if (qaLabels[1]) qaLabels[1].hidden = ds.length === 0;
  $("#qualitySel").hidden = qs.length === 0;
  $("#dubSel").hidden = ds.length === 0;
  if (hasQa) {
    fillSelect($("#qualitySel"), qs, s.quality, async (v) => {
      await post("/api/quality?label=" + encodeURIComponent(v));
      toast("Quality: " + v);
    });
    fillSelect($("#dubSel"), ds, s.dub, async (v) => {
      await post("/api/dub?name=" + encodeURIComponent(v));
      toast("Audio: " + v);
    });
  }
  // Resolve progress ("Checking VixSrc…") — the phone used to show nothing
  // while the TV worked through providers, so a slow start looked like a hang.
  const loadEl = $("#npLoading");
  if (loadEl) {
    const msg = s.loading || "";
    loadEl.textContent = msg;
    loadEl.classList.toggle("hidden", !msg);
  }
  // Source picker: switch the playing title to another provider. Shown only
  // when the TV reported more than one selectable source.
  const provs = s.providers || [];
  const hasSrc = show && provs.length > 1;
  $("#srcLabels").hidden = !hasSrc;
  $("#srcRow").hidden = !hasSrc;
  if (hasSrc) {
    fillSelect($("#srcSel"), provs, s.provider || provs[0], async (v) => {
      await post("/api/provider?label=" + encodeURIComponent(v));
      toast("Source: " + v);
    });
  }
  // Subtitles (CC): "Off" + one option per available language. Value is the
  // language code; label is the display name. Sets the track on the TV.
  $("#ccRow").hidden = !hasCc;
  if (hasCc) {
    const ccSel = $("#ccSel");
    const sig = "OFF|" + subs.map(x => x.code + "=" + x.name).join("|") + "::" + (s.subtitle || "");
    if (ccSel.dataset.sig !== sig) {
      ccSel.dataset.sig = sig;
      ccSel.innerHTML = "";
      const off = document.createElement("option");
      off.value = ""; off.textContent = "Off"; ccSel.appendChild(off);
      subs.forEach(x => {
        const o = document.createElement("option");
        o.value = x.code; o.textContent = x.name; ccSel.appendChild(o);
      });
      ccSel.value = s.subtitle || "";
      ccSel.onchange = async () => {
        await post("/api/subtitle?lang=" + encodeURIComponent(ccSel.value));
        toast(ccSel.value ? "Subtitles: " + (ccSel.selectedOptions[0]?.textContent || ccSel.value) : "Subtitles off");
      };
    }
    // Timing: shown while subtitles are on. Positive = later.
    const on = !!s.subtitle;
    $("#ccSyncRow").hidden = !on || !!s.subtitleMismatch;
    $("#ccMismatch").hidden = !(on && s.subtitleMismatch);
    if (on) {
      const sync = $("#ccSync");
      if (!sync.options.length) {
        SUB_OFFSETS.forEach(ms => {
          const o = document.createElement("option");
          o.value = String(ms); o.textContent = offsetLabel(ms); sync.appendChild(o);
        });
        sync.onchange = async () => {
          await post("/api/subtitle/offset?ms=" + encodeURIComponent(sync.value));
          toast("Subtitles: " + offsetLabel(Number(sync.value)));
        };
      }
      const cur = Number(s.subtitleOffsetMs || 0);
      if (!SUB_OFFSETS.includes(cur) && !sync.querySelector(`option[value="${cur}"]`)) {
        const o = document.createElement("option");
        o.value = String(cur); o.textContent = offsetLabel(cur); sync.appendChild(o);
      }
      if (document.activeElement !== sync) sync.value = String(cur);
      $("#ccSyncNote").textContent = s.subtitleAuto ? "set automatically" : "";
    }
  }
}

// Same steps as the TV's Sync menu. Positive = subtitles later.
const SUB_OFFSETS = [-5000, -3000, -2000, -1500, -1000, -500, 0, 500, 1000, 1500, 2000, 3000, 5000];
function offsetLabel(ms) {
  if (!ms) return "In sync";
  const sec = (Math.abs(ms) / 1000).toFixed(1);
  return ms < 0 ? `${sec} s earlier` : `${sec} s later`;
}

function fillSelect(sel, options, current, onPick) {
  // Skip a rebuild if the option set hasn't changed (avoids dropping focus).
  const sig = options.join("|") + "::" + (current || "");
  if (sel.dataset.sig === sig) return;
  sel.dataset.sig = sig;
  sel.innerHTML = "";
  options.forEach(o => {
    const opt = document.createElement("option");
    opt.value = o; opt.textContent = o;
    if (o === current) opt.selected = true;
    sel.appendChild(opt);
  });
  sel.onchange = () => onPick(sel.value);
}
// Transport / volume buttons — fire-and-forget + optimistic UI. The previous
// version `await`-ed each POST and then called refresh(), so the user saw two
// network round trips per tap (~250-500ms over home Wi-Fi). Now we update the
// local UI immediately and let the existing 1s state poll reconcile if our
// guess was wrong. Feels snappy like Netflix's mobile control.
$("#pp").onclick = () => {
  // Optimistic icon swap so the button feels responsive even before the TV
  // acknowledges. The next /api/state poll will overwrite if we're wrong.
  const swap = $("#pp").dataset.icon === "play" ? "pause" : "play";
  $("#pp").innerHTML = ic(swap, "lg");
  $("#pp").dataset.icon = swap;
  post("/api/playpause");
};
// Episode + close controls. Fire-and-forget POSTs — the next /api/state
// poll refreshes the Now Playing card with the new episode title within
// 1 s, so we don't bother waiting on the response.
$("#epNext")?.addEventListener("click", () => post("/api/episode/next"));
$("#epPrev")?.addEventListener("click", () => post("/api/episode/prev"));
$("#npClose")?.addEventListener("click", () => post("/api/player/close"));
$("#npSkip")?.addEventListener("click", async () => {
  await post("/api/skip");
  $("#npSkip").hidden = true;
  refresh();
});
// "All episodes" → open the real season/episode picker for the playing series.
$("#epList")?.addEventListener("click", () => {
  const s = lastState;
  if (!s || !s.subjectId) { toast("Episode list not available yet"); return; }
  // For HBO-tier titles the play uses the subject-level resource and the
  // state doesn't carry season/episode. Fall through to the picker with
  // se=1 ep=1 so it can fetch the season list from /api/details — the
  // picker has its own "show came back empty" handling.
  openEpisodePicker({
    // The show's name, not the player's "S13E5 · Family Guy" label: sent back
    // as the title, the label stopped the TV finding the show anywhere but
    // MovieBox (its Spanish copy).
    subjectId: s.subjectId,
    title: s.showTitle || (s.title || "").replace(/^S\d+E\d+\s*[·-]\s*/i, ""),
    year: s.year,
    type: s.type != null ? s.type : 1, cover: "",
    se: s.season ?? 1, ep: s.episode ?? 1,
  });
});
$("#back10").onclick = () => {
  post("/api/seekby?ms=-10000");
  // Pull the displayed position back optimistically so the time text and
  // scrubber don't lag a second behind the user's tap.
  if (lastDurationMs) {
    const cur = Math.max(0, parseTime($("#npPos").textContent) - 10_000);
    $("#npPos").textContent = fmt(cur);
    $("#npScrub").value = Math.round(cur / lastDurationMs * 1000);
  }
};
$("#fwd10").onclick = () => {
  post("/api/seekby?ms=10000");
  if (lastDurationMs) {
    const cur = Math.min(lastDurationMs, parseTime($("#npPos").textContent) + 10_000);
    $("#npPos").textContent = fmt(cur);
    $("#npScrub").value = Math.round(cur / lastDurationMs * 1000);
  }
};
$("#volUp").onclick = () => {
  // Bump the displayed volume by one step so the user gets immediate feedback
  // — Android's AudioManager steps in ~6.7% chunks on STREAM_MUSIC.
  const cur = Number($("#volSlider").value) || 0;
  const next = Math.min(100, cur + 7);
  $("#volSlider").value = next;
  $("#volPct").textContent = next + "%";
  markVolumePending(next);   // same shadow as the slider, or the poll undoes it
  post("/api/volume?up=1");
};
$("#volDown").onclick = () => {
  const cur = Number($("#volSlider").value) || 0;
  const next = Math.max(0, cur - 7);
  $("#volSlider").value = next;
  $("#volPct").textContent = next + "%";
  markVolumePending(next);
  post("/api/volume?down=1");
};

/** "m:ss" -> ms. Round-trip-safe for the optimistic seek logic above. */
function parseTime(s) {
  const parts = (s || "0:00").split(":").map(n => Number(n) || 0);
  if (parts.length === 3) return ((parts[0] * 60 + parts[1]) * 60 + parts[2]) * 1000;
  return (parts[0] * 60 + parts[1]) * 1000;
}

/* ---------- volume slider ---------- */
let volSendTimer = null;
// What we last asked the TV for, and how long to trust it over /api/state.
// Without this the slider fights the poller: the send is debounced and the TV
// takes a moment to apply it, but `volSliding` clears the instant you lift
// your finger — so the next poll writes the OLD volume back, and the one after
// writes the new one. That is the slider jumping backward then forward while
// you try to set it.
let volPending = null;
let volPendingUntil = 0;
function markVolumePending(v) {
  volPending = v;
  volPendingUntil = Date.now() + 2500;
}
$("#volSlider").addEventListener("pointerdown", () => { volSliding = true; });
$("#volSlider").addEventListener("pointerup",   () => { volSliding = false; });
$("#volSlider").addEventListener("pointercancel",() => { volSliding = false; });
$("#volSlider").addEventListener("input", (e) => {
  const v = Number(e.target.value);
  $("#volPct").textContent = v + "%";
  clearTimeout(volSendTimer);
  // Debounce the network call — sliding fires `input` many times per second.
  // 60ms is below the perceptible threshold but still drops 90%+ of redundant
  // POSTs on a typical 5-second slide. Lower had glitchier feel on slow Wi-Fi.
  markVolumePending(v);
  volSendTimer = setTimeout(() => {
    post("/api/volume?set=" + v);
  }, 60);
});

/* ---------- position scrubber ---------- */
// `input` fires continuously while the user drags — we only update the
// preview time text. `change` fires once when they let go — that's when we
// actually tell the TV to seek. This matches how every native scrubber UX
// behaves (vs the volume slider where a debounced network call during drag
// is fine because each step is independent).
$("#npScrub").addEventListener("pointerdown",   () => { posSliding = true; });
$("#npScrub").addEventListener("pointerup",     () => { posSliding = false; });
$("#npScrub").addEventListener("pointercancel", () => { posSliding = false; });
$("#npScrub").addEventListener("input", (e) => {
  // Live preview of the target time while dragging. lastDurationMs is the
  // duration as of the most recent /api/state poll, refreshed each second.
  if (!lastDurationMs) return;
  const targetMs = Math.round(Number(e.target.value) / 1000 * lastDurationMs);
  $("#npPos").textContent = fmt(targetMs);
});
$("#npScrub").addEventListener("change", async (e) => {
  if (!lastDurationMs) return;
  const targetMs = Math.round(Number(e.target.value) / 1000 * lastDurationMs);
  await post("/api/seek?ms=" + targetMs);
  // Force the next poll to pick up the new position promptly.
  refresh();
});

/* ---------- history ---------- */
$("#cwClear")?.addEventListener("click", async () => {
  if (!confirm("Clear all continue-watching history?")) return;
  try { await post("/api/history/clear"); } catch (e) {}
  loadHistory();
  toast("History cleared");
});
async function loadHistory() {
  let items = []; try { items = await get("/api/history"); } catch (e) {}
  renderHomeCw(items);
  const el = $("#history"); el.innerHTML = "";
  if (!items.length) {
    el.innerHTML = `<div class="muted small">Nothing watched yet.</div>`; return;
  }
  // Group into Movies / Series / TV stations. Previously everything was one
  // undifferentiated list, so a channel, a film and an episode all looked the
  // same. `kind` comes from the server (derived from season/episode, since the
  // stored type is unreliable).
  const groups = [
    ["series",  "Series"],
    ["movie",   "Movies"],
    ["channel", "TV stations"],
  ];
  groups.forEach(([kind, heading]) => {
    const rows = items.filter(it => (it.kind || "movie") === kind);
    if (!rows.length) return;
    const h = document.createElement("div");
    h.className = "hist-head";
    h.innerHTML = `${escapeHtml(heading)} <span class="hist-count">${rows.length}</span>`;
    el.appendChild(h);
    if (kind === "channel") {
      // Channels are not "continue watching": a compact row of tiles.
      const strip = document.createElement("div");
      strip.className = "chan-strip";
      rows.forEach(it => strip.appendChild(channelTile(it)));
      el.appendChild(strip);
    } else {
      rows.forEach(it => el.appendChild(historyRow(it)));
    }
  });
}

/** Home's Continue watching: the last few titles as cards, tap to resume on
 *  the TV. The full list (and removing rows) is in Library. */
function renderHomeCw(items) {
  const wrap = $("#homeCw"), row = $("#homeCwRow");
  if (!wrap || !row) return;
  const recent = items.filter(it => it.kind !== "channel").slice(0, 12);
  wrap.classList.toggle("hidden", recent.length === 0);
  row.innerHTML = "";
  recent.forEach(it => {
    const pct = Math.round((it.progress || 0) * 100);
    const label = it.season > 0 ? `S${it.season} · E${it.episode}` : "Movie";
    const card = document.createElement("button");
    card.className = "home-cw";
    card.innerHTML = `
      <span class="home-cw-art">
        <img loading="lazy" src="${it.cover}" alt="" onerror="this.style.opacity=.25" />
        <span class="cw-bar"><span style="width:${pct}%"></span></span>
      </span>
      <span class="home-cw-t">${escapeHtml(it.title)}</span>
      <span class="home-cw-s">${label}</span>`;
    card.onclick = async () => {
      await post("/api/play?" + new URLSearchParams({
        subjectId: it.subjectId, title: it.title, cover: it.cover, type: it.type,
        se: it.season || "", ep: it.episode || "",
      }));
      toast("Playing on TV…");
      selectTab("np");
    };
    row.appendChild(card);
  });
}

/** A recently watched channel: logo (or its initials), name, remove. */
function channelTile(it) {
  const tile = document.createElement("div");
  tile.className = "chan-tile";
  const logo = artHtml(it.cover, it.title);
  tile.innerHTML = `
    <button class="chan-play" aria-label="Play ${escapeHtml(it.title)}">
      <span class="chan-logo">${logo}</span>
      <span class="chan-name">${escapeHtml(it.title)}</span>
    </button>
    <button class="chan-x" aria-label="Remove ${escapeHtml(it.title)}">${ic("close", "sm")}</button>`;
  tile.querySelector(".chan-play").onclick = async () => {
    await post("/api/live/play?id=" + encodeURIComponent(it.channelId));
    toast("Playing " + it.title);
    selectTab("np");
  };
  tile.querySelector(".chan-x").onclick = async () => {
    await post("/api/history/delete?key=" + encodeURIComponent(it.key));
    loadHistory();
  };
  return tile;
}

function historyRow(it) {
  const isChannel = it.kind === "channel";
  const pct = Math.round((it.progress || 0) * 100);
  const sub = isChannel
    ? (groupLabel(it.group) || "Live TV")
    : (it.season > 0 ? `Season ${it.season} · Episode ${it.episode}` : "Movie") +
      // The label comes from the title's catalogue id, so "MovieBox" just
      // means "found in the catalogue" — not where it actually played.
      (it.provider && it.provider !== "MovieBox" ? ` · ${escapeHtml(it.provider)}` : "");
  const row = document.createElement("div");
  row.className = "lib-row";
  row.innerHTML = `
    <button class="lib-main">
      <span class="lib-art">${artHtml(it.cover, cleanShow(it.title))}</span>
      <span class="lib-text">
        <span class="lib-t">${escapeHtml(cleanShow(it.title))}</span>
        <span class="lib-s">${sub}</span>
        ${!isChannel && pct > 0
          ? `<span class="lib-bar" aria-label="${pct}% watched"><span style="width:${pct}%"></span></span>` : ""}
      </span>
    </button>
    <button class="lib-x" aria-label="Remove ${escapeHtml(cleanShow(it.title))}">${ic("close", "sm")}</button>`;
  row.querySelector(".lib-main").onclick = async () => {
    if (isChannel) {
      await post("/api/live/play?id=" + encodeURIComponent(it.channelId));
      toast("Playing " + it.title);
    } else {
      await post("/api/play?" + new URLSearchParams({
        subjectId: it.subjectId, title: it.title, cover: it.cover, type: it.type,
        se: it.season || "", ep: it.episode || "",
      }));
      toast("Playing on TV…");
    }
    selectTab("np");
  };
  row.querySelector(".lib-x").onclick = async (e) => {
    e.stopPropagation();
    await post("/api/history/delete?key=" + encodeURIComponent(it.key));
    loadHistory();
  };
  return row;
}

/* ---------- downloads ---------- */
async function loadDownloads() {
  let items = []; try { items = await get("/api/downloads"); } catch (e) {}
  const el = $("#downloads"); el.innerHTML = "";
  $("#dlEmpty").classList.toggle("hidden", items.length > 0);
  items.forEach(it => {
    const label = it.season > 0 ? `S${it.season}E${it.episode}` : "Movie";
    const ready = it.status === "COMPLETE";
    const status = ready ? "Ready"
      : it.status === "DOWNLOADING" ? `${it.percent}% · downloading`
      : it.status === "FAILED" ? "Failed" : "Queued";
    const row = document.createElement("div"); row.className = "row-item";
    row.innerHTML = `
      <img loading="lazy" src="${it.cover}" onerror="this.style.opacity=.3" />
      <div class="body">
        <div class="t">${escapeHtml(it.title)}</div>
        <div class="s">
          ${ready ? ic("check","sm") : ""}
          <span>${label} · ${status}</span>
        </div>
        <div class="minibar"><div style="width:${it.percent}%"></div></div>
      </div>
      <div class="x" title="Remove">${ic("trash","sm")}</div>`;
    row.querySelector(".x").onclick = async () => {
      await post("/api/downloads/delete?key=" + encodeURIComponent(it.key));
      loadDownloads();
    };
    el.appendChild(row);
  });
}

/* ---------- devices (superuser) ---------- */
async function loadDevices() {
  if (!me || me.role !== "SUPERUSER") return;
  let items = []; try { items = await get("/api/devices"); } catch (e) {}
  const el = $("#devices"); el.innerHTML = "";
  try {
    const code = await get("/api/pair_code"); $("#pairCode").textContent = code.code;
  } catch (e) {}
  items.forEach(d => {
    const card = document.createElement("div"); card.className = "card dev-card";
    card.innerHTML = `
      <div class="dev-row">
        <div>
          <div class="name">${escapeHtml(d.label)} ${d.isMe ? '<span class="badge">this phone</span>' : ''}</div>
          <div class="ip">${d.ip} · last seen ${ago(d.lastSeen)}</div>
        </div>
        <div class="actions">
          <select ${d.isMe ? "disabled" : ""}>
            <option value="SUPERUSER" ${d.role === "SUPERUSER" ? "selected" : ""}>Superuser</option>
            <option value="USER"      ${d.role === "USER" ? "selected" : ""}>User</option>
            <option value="PENDING"   ${d.role === "PENDING" ? "selected" : ""}>Pending</option>
            <option value="BLOCKED"   ${d.role === "BLOCKED" ? "selected" : ""}>Blocked</option>
          </select>
          <button class="icon-btn ghost" ${d.isMe ? "disabled" : ""} aria-label="Remove">
            ${ic("trash","sm")}
          </button>
        </div>
      </div>`;
    const sel = card.querySelector("select");
    const rm  = card.querySelector(".icon-btn");
    sel.onchange = async () => {
      await post("/api/devices/role?token=" + encodeURIComponent(d.token) + "&role=" + sel.value);
      toast("Updated"); loadDevices();
    };
    rm.onclick = async () => {
      await post("/api/devices/remove?token=" + encodeURIComponent(d.token));
      toast("Removed"); loadDevices();
    };
    el.appendChild(card);
  });
}
$("#regenCode").onclick = async () => {
  const j = await post("/api/pair_code/regen");
  $("#pairCode").textContent = j.code; toast("Pair code regenerated");
};
function ago(ms) {
  const s = Math.max(0, Math.floor((Date.now() - ms) / 1000));
  if (s < 60) return s + "s ago";
  if (s < 3600) return Math.floor(s / 60) + "m ago";
  if (s < 86400) return Math.floor(s / 3600) + "h ago";
  return Math.floor(s / 86400) + "d ago";
}

/* ---------- browse ---------- */
const BROWSE_ROWS = [
  { id: "trending",        title: "Trending today" },
  { id: "popular_movies",  title: "Popular movies" },
  { id: "popular_tv",      title: "Popular TV" },
  { id: "netflix", title: "Netflix",      net: "Netflix" },
  { id: "hbo",     title: "HBO",          net: "HBO" },
  { id: "disney",  title: "Disney+",      net: "Disney+" },
  { id: "prime",   title: "Prime Video",  net: "Prime" },
  { id: "apple",   title: "Apple TV+",    net: "Apple" },
  { id: "hulu",    title: "Hulu",         net: "Hulu" },
];

async function loadBrowse() {
  browseLoaded = true;
  const host = $("#browseRows"); host.innerHTML = "";

  // Float user's favourite networks to the top of the order.
  const favSet = new Set(prefs.networks || []);
  const ordered = [
    ...BROWSE_ROWS.filter(r => favSet.has(r.id)),
    ...BROWSE_ROWS.filter(r => !favSet.has(r.id)),
  ];

  ordered.forEach(r => {
    const row = document.createElement("div"); row.className = "row-h";
    row.innerHTML = `
      <h3>${escapeHtml(r.title)}
        ${r.net ? `<span class="net">${r.net}</span>` : ""}
      </h3>
      <div class="scroller" id="row-${r.id}">
        ${skeletonGrid(4)}
      </div>`;
    host.appendChild(row);
  });

  // Fetch each row independently — first ones paint fast, slow rows fill later.
  ordered.forEach(async (r) => {
    let items = [];
    try { items = await get("/api/browse?slice=" + encodeURIComponent(r.id)); }
    catch (e) { items = []; }
    const el = document.getElementById("row-" + r.id);
    if (!el) return;
    el.innerHTML = "";
    if (!items.length) {
      el.innerHTML = `<div class="muted small" style="padding:6px 0">Nothing here.</div>`;
      return;
    }
    items.forEach(it => el.appendChild(searchCard(it)));
  });
}

/* ---------- live TV ---------- */
async function loadLive() {
  liveLoaded = true;
  await refreshLive(/*showSkeleton*/ true);
  // If the TV didn't have channels cached yet, the first response will say
  // loaded=false. Poll every 1.5s until populated, then stop.
  if (livePollTimer) clearTimeout(livePollTimer);
  const poll = async () => {
    if (active !== "live") return;
    const resp = await fetchLiveChannels();
    if (resp && resp.loaded) {
      liveChannelsAll = resp.channels;
      renderLiveChannels();
      renderLiveGroups();
      return;
    }
    livePollTimer = setTimeout(poll, 1500);
  };
  if (!liveChannelsAll.length) livePollTimer = setTimeout(poll, 1500);
}

async function fetchLiveChannels() {
  const params = new URLSearchParams();
  if (liveSelectedGroup) params.set("group", liveSelectedGroup);
  if (liveQuery) params.set("q", liveQuery);
  try {
    return await get("/api/live/channels?" + params.toString());
  } catch (e) { return null; }
}

async function refreshLive(showSkeleton) {
  const grid = $("#liveChannels");
  const status = $("#liveStatus");
  if (showSkeleton) {
    grid.innerHTML = skeletonGrid(6);
    status.textContent = "Loading channels…";
  }
  const resp = await fetchLiveChannels();
  if (!resp) {
    status.textContent = "Could not reach the TV.";
    return;
  }
  liveChannelsAll = resp.channels;
  if (!resp.loaded && !liveChannelsAll.length) {
    status.textContent = "The TV is fetching the catalog — this takes a moment on first use.";
  } else {
    status.textContent = `${liveChannelsAll.length} live channel${liveChannelsAll.length === 1 ? "" : "s"}.`;
  }
  renderLiveChannels();
  renderLiveGroups();
}

function renderLiveChannels() {
  const grid = $("#liveChannels");
  if (!liveChannelsAll.length) {
    grid.innerHTML = `<div class="muted small" style="grid-column:1/-1">No channels match.</div>`;
    return;
  }
  // Compare against the title in /api/state (case-insensitive, ignoring
  // dlhd's group suffixes) so the currently-playing channel is marked
  // visually and tapping it is a no-op — answers the user request
  // "prevent users from clicking or picking the same channel that's
  // already playing".
  const nowPlaying = (lastNowPlayingTitle || "").trim().toLowerCase();
  grid.innerHTML = "";
  liveChannelsAll.forEach(ch => {
    const card = document.createElement("div");
    card.className = "livecard";
    // Monogram fallback for channels with no logo — 505 of 752 channels
    // don't match the tv-logos repo the scraper pulls from. A colored
    // initials tile (deterministic hue per channel name) so the grid
    // never shows empty boxes, matching the APK's ChannelCard. Also used
    // when a logo URL is present but 404s (onerror swaps in the mono).
    const mono = channelMonogram(ch.name);
    const logoHtml = ch.logo
      ? `<img src="${escapeHtml(ch.logo)}" alt="" data-mono="${encodeURIComponent(mono)}"` +
        ` onerror="this.outerHTML=decodeURIComponent(this.dataset.mono)"/>`
      : mono;
    const isCurrent = nowPlaying && (ch.name || "").trim().toLowerCase() === nowPlaying;
    if (isCurrent) card.classList.add("now-playing");
    // ch.sweep === "down" means the CI deep-probe (data/health.json) saw
    // this channel fail its full playback chain on the most recent sweep.
    // Advisory only — we still let the user tap it, because the sweep
    // runs from a different network than the user's device and false
    // positives are common.
    const oftenOffline = ch.sweep === "down";
    if (oftenOffline) card.classList.add("often-offline");
    card.innerHTML = `
      <div class="logo-wrap">
        ${logoHtml}
        <span class="live-pill">${isCurrent ? "NOW PLAYING" : "LIVE"}</span>
        ${oftenOffline ? `<span class="offline-pill">OFFLINE?</span>` : ""}
      </div>
      <div class="name">${escapeHtml(ch.name)}</div>`;
    if (!isCurrent) {
      card.addEventListener("click", async () => {
        try {
          // Server reads params from the query string only (NanoHTTPD doesn't
          // auto-parse form bodies). Match the /api/play VOD pattern.
          await post("/api/live/play?id=" + encodeURIComponent(ch.id));
          showToast(`Playing ${ch.name}`);
        } catch (e) {
          showToast("Couldn't play");
        }
      });
    }
    grid.appendChild(card);
  });
}

// Updated by the /api/state poll. The render loop compares this against
// each channel's name to mark the now-playing tile.
let lastNowPlayingTitle = "";

async function renderLiveGroups() {
  // Distinct groups from the currently-loaded channel set (cheap, no extra fetch).
  // For the "All" chip we keep it always present.
  let groups;
  try {
    groups = await get("/api/live/groups");
  } catch (e) {
    groups = Array.from(new Set(liveChannelsAll.map(c => c.group).filter(Boolean)));
  }
  const bar = $("#liveGroups");
  bar.innerHTML = "";
  const mk = (label, value, active) => {
    const b = document.createElement("button");
    b.className = "chip" + (active ? " active" : "");
    b.textContent = label;
    b.onclick = () => {
      liveSelectedGroup = value;
      refreshLive(true);
    };
    return b;
  };
  bar.appendChild(mk("All", "", liveSelectedGroup === ""));
  groups.forEach(g => bar.appendChild(mk(shortGroup(g), g, liveSelectedGroup === g)));
}

function shortGroup(g) {
  const i = g.indexOf(" (");
  return i > 0 ? g.slice(0, i) : g;
}

// Search box (debounced).
const liveSearchEl = document.getElementById("liveQ");
if (liveSearchEl) {
  liveSearchEl.addEventListener("input", (e) => {
    clearTimeout(liveQueryTimer);
    liveQueryTimer = setTimeout(() => {
      liveQuery = e.target.value || "";
      refreshLive(false);
    }, 300);
  });
}

/* ---------- Live sub-tab switching (Channels / Schedule) ---------- */
let liveScheduleLoaded = false;
function selectLiveSubtab(which) {
  // Toggle pill state + pane visibility. The Live tab now mirrors the TV's
  // Live structure (Channels grid vs Schedule by category).
  document.querySelectorAll("#pane-live .subtab").forEach(b => {
    b.classList.toggle("active", b.dataset.sub === which);
  });
  $("#liveChannelsPane").classList.toggle("hidden", which !== "channels");
  $("#liveSchedulePane").classList.toggle("hidden", which !== "schedule");
  $("#liveFollowingPane").classList.toggle("hidden", which !== "following");
  if (which === "schedule" && !liveScheduleLoaded) loadLiveSchedule();
  if (which === "following") loadFollows();
}
document.querySelectorAll("#pane-live .subtab").forEach(b => {
  b.onclick = () => selectLiveSubtab(b.dataset.sub);
});

/* ---------- Settings ----------
   The remote had no settings surface at all: every control lived on the TV,
   which is exactly the wrong place when the thing you want to report is
   that the TV is misbehaving. */
async function loadSettings() {
  const box = $("#setInfo");
  box.innerHTML = "";
  const rows = [];
  try {
    const d = await get("/api/diagnostics");
    rows.push(["App version", d.app?.version || "?"]);
    rows.push(["Device", `${d.device?.manufacturer || ""} ${d.device?.model || ""}`.trim()]);
    rows.push(["Android", `${d.device?.android || "?"} (SDK ${d.device?.sdk || "?"})`]);
    rows.push(["Memory", `${d.memory?.avail_mb ?? "?"} MB free of ${d.memory?.total_mb ?? "?"} MB`]);
    const t = d.telemetry?.session || {};
    rows.push(["This session", `${t.rebuffers ?? 0} rebuffers, ${t.freezes ?? 0} freezes, ${t.httpErrors ?? 0} errors`]);
    const feeds = d.feeds || [];
    if (feeds.length) {
      const ok = feeds.filter(f => f.ok && !f.broken).length;
      rows.push(["Feeds measured", `${ok} usable of ${feeds.length}`]);
    }
  } catch (e) {
    rows.push(["Status", "Could not reach the TV"]);
  }
  rows.forEach(([k, v]) => {
    const r = document.createElement("div");
    r.className = "set-row";
    r.innerHTML = `<span class="sr-k">${escapeHtml(k)}</span>` +
                  `<span class="sr-v">${escapeHtml(String(v))}</span>`;
    box.appendChild(r);
  });
}

async function fetchDiagText() {
  const d = await get("/api/diagnostics");
  return JSON.stringify(d, null, 2);
}

const diagCopyEl = document.getElementById("diagCopy");
if (diagCopyEl) diagCopyEl.onclick = async () => {
  try {
    const text = await fetchDiagText();
    // navigator.clipboard needs a secure context; the remote is plain
    // http on the LAN, so fall back to a hidden textarea + execCommand.
    let done = false;
    if (navigator.clipboard && window.isSecureContext) {
      try { await navigator.clipboard.writeText(text); done = true; } catch (e) {}
    }
    if (!done) {
      const ta = document.createElement("textarea");
      ta.value = text;
      ta.style.position = "fixed"; ta.style.opacity = "0";
      document.body.appendChild(ta); ta.select();
      try { done = document.execCommand("copy"); } catch (e) {}
      ta.remove();
    }
    showToast(done ? "Report copied — paste it to us" : "Couldn't copy; use Download");
  } catch (e) { showToast("Couldn't build report"); }
};

const diagDlEl = document.getElementById("diagDownload");
if (diagDlEl) diagDlEl.onclick = async () => {
  try {
    const text = await fetchDiagText();
    const blob = new Blob([text], { type: "application/json" });
    const a = document.createElement("a");
    a.href = URL.createObjectURL(blob);
    a.download = "vijanabarubaru-report.json";
    document.body.appendChild(a); a.click();
    setTimeout(() => { URL.revokeObjectURL(a.href); a.remove(); }, 1000);
  } catch (e) { showToast("Couldn't build report"); }
};

const diagViewEl = document.getElementById("diagView");
if (diagViewEl) diagViewEl.onclick = async () => {
  const out = $("#diagOut");
  if (!out.classList.contains("hidden")) { out.classList.add("hidden"); return; }
  out.textContent = "Building…";
  out.classList.remove("hidden");
  try { out.textContent = await fetchDiagText(); }
  catch (e) { out.textContent = "Could not build the report."; }
};

/* ---------- App logs ----------
   The TV's own log, cleaned on the TV before it is stored (see AppLog.kt).
   Viewers send it when something breaks. The remote is plain http on the
   LAN, where browsers won't hand a file to another app, so "Send on
   WhatsApp" saves the file and opens WhatsApp with a short summary; the
   viewer attaches the saved file there. */
let logProblemsOnly = true;
let logTimer = null;

async function loadLogs() {
  const out = $("#logOut");
  if (!out) return;
  try {
    const d = await get("/api/logs?lines=600" + (logProblemsOnly ? "&problems=1" : ""));
    const lines = d.lines || [];
    const atBottom = out.scrollTop + out.clientHeight >= out.scrollHeight - 24;
    out.textContent = lines.length ? lines.join("\n")
      : (logProblemsOnly ? "No problems logged recently." : "Nothing logged yet.");
    $("#logCount").textContent = lines.length
      ? `${lines.length} line${lines.length === 1 ? "" : "s"}` : "";
    if (atBottom || !out.dataset.seen) {
      out.scrollTop = out.scrollHeight;
      out.dataset.seen = "1";
    }
  } catch (e) {
    out.textContent = "Could not reach the TV.";
  }
}
function openLogs() {
  const out = $("#logOut");
  if (out) delete out.dataset.seen;
  loadLogs();
  clearInterval(logTimer);
  logTimer = setInterval(loadLogs, 5000);
}
function closeLogs() {
  clearInterval(logTimer);
  logTimer = null;
}

function setLogFilter(problems) {
  logProblemsOnly = problems;
  const p = $("#logFilterProblems"), a = $("#logFilterAll");
  p.classList.toggle("on", problems); p.setAttribute("aria-pressed", String(problems));
  a.classList.toggle("on", !problems); a.setAttribute("aria-pressed", String(!problems));
  const out = $("#logOut");
  if (out) delete out.dataset.seen;
  loadLogs();
}
$("#logFilterProblems") && ($("#logFilterProblems").onclick = () => setLogFilter(true));
$("#logFilterAll") && ($("#logFilterAll").onclick = () => setLogFilter(false));

async function fetchLogFile() {
  const r = await api("/api/logs/file");
  const text = await r.text();
  const m = (r.headers.get("Content-Disposition") || "").match(/filename="([^"]+)"/);
  return { text, name: m ? m[1] : "vijanabarubaru-log.txt" };
}

function saveTextFile(text, name) {
  const blob = new Blob([text], { type: "text/plain" });
  const a = document.createElement("a");
  a.href = URL.createObjectURL(blob);
  a.download = name;
  document.body.appendChild(a); a.click();
  setTimeout(() => { URL.revokeObjectURL(a.href); a.remove(); }, 1000);
}

function logHint(text) {
  const h = $("#logHint");
  if (!h) return;
  h.textContent = text;
  h.classList.toggle("hidden", !text);
}

// The last few lines the TV counts as problems (its own system noise left
// out), shortened so a chat message stays readable.
async function lastProblems(n) {
  try {
    const lines = (await get("/api/logs?lines=" + n + "&problems=1")).lines || [];
    return lines.map(l => l.replace(/\(\s*\d+\): /, ": ").slice(0, 160));
  } catch (e) { return []; }
}

const logShareEl = $("#logShare");
if (logShareEl) logShareEl.onclick = async () => {
  logShareEl.disabled = true;
  try {
    // A secure (https) page can hand WhatsApp the file itself. The remote is
    // normally plain http on the home network, where browsers don't allow it.
    if (navigator.canShare && window.isSecureContext) {
      const { text, name } = await fetchLogFile();
      try {
        const file = new File([text], name, { type: "text/plain" });
        if (navigator.canShare({ files: [file] })) {
          await navigator.share({ files: [file], title: "Vijana BaruBaru log" });
          logHint("");
          return;
        }
      } catch (e) {
        if (e && e.name === "AbortError") return;
      }
    }
    // Otherwise the TV puts the log online for 3 days and the message
    // carries the link: a file can't be attached from here, and people
    // ended up sending the summary alone.
    logHint("Getting the log ready…");
    let up = null;
    try {
      const r = await api("/api/logs/upload", { method: "POST" });
      if (r.ok) up = await r.json();
    } catch (e) {}
    const problems = await lastProblems(8);
    let msg = "Vijana BaruBaru log from my TV";
    if (up && up.url) {
      msg += "\n" + (up.header || []).join("\n") +
        "\n\nFull log (deleted after 3 days): " + up.url;
      logHint("");
    } else {
      // The upload didn't work: save the file to attach by hand.
      const { text, name } = await fetchLogFile();
      saveTextFile(text, name);
      msg += "\n" + text.split("\n").slice(2, 4).join("\n") +
        "\n\nThe full log is attached: " + name;
      logHint("Couldn't put the log online, so it was saved to your Downloads " +
        "as " + name + ". In WhatsApp, tap the paperclip, then Document, " +
        "and pick that file.");
    }
    if (problems.length) msg += "\n\nLast problems:\n" + problems.join("\n");
    if (msg.length > 2400) msg = msg.slice(0, 2400) + "…";
    const url = "https://wa.me/?text=" + encodeURIComponent(msg);
    if (!window.open(url, "_blank")) location.href = url;
  } catch (e) {
    showToast("Couldn't get the log from the TV");
  } finally {
    logShareEl.disabled = false;
  }
};

const logDlEl = $("#logDownload");
if (logDlEl) logDlEl.onclick = async () => {
  try {
    const { text, name } = await fetchLogFile();
    saveTextFile(text, name);
    logHint("Saved " + name + " to your Downloads.");
  } catch (e) { showToast("Couldn't get the log from the TV"); }
};

const logCopyEl = $("#logCopy");
if (logCopyEl) logCopyEl.onclick = async () => {
  // What is on screen, not the whole file: a chat message has a size limit.
  const text = ($("#logOut") || {}).textContent || "";
  let done = false;
  if (navigator.clipboard && window.isSecureContext) {
    try { await navigator.clipboard.writeText(text); done = true; } catch (e) {}
  }
  if (!done) {
    const ta = document.createElement("textarea");
    ta.value = text;
    ta.style.position = "fixed"; ta.style.opacity = "0";
    document.body.appendChild(ta); ta.select();
    try { done = document.execCommand("copy"); } catch (e) {}
    ta.remove();
  }
  showToast(done ? "Log copied" : "Couldn't copy; use Save file");
};

/* ---------- About ---------- */
async function loadAbout() {
  const v = $("#aboutVersion");
  if (!v || v.dataset.done) return;
  try {
    const d = await get("/api/diagnostics");
    v.textContent = "Version " + (d.app?.version || "?") + " on " +
      `${d.device?.manufacturer || ""} ${d.device?.model || ""}`.trim() + ".";
    v.dataset.done = "1";
  } catch (e) { /* the page reads fine without it */ }
}

/** How many channel pills to show before collapsing the rest behind a
 *  "+N more" control. Fixtures routinely carry 40-60 mirrors; rendering
 *  them all turns every row into a wall. */
const FEED_PILLS_INLINE = 3;

/* ---------- Following (teams / leagues / shows) ----------
   A follow is a standing query against the live schedule, not a saved
   channel: "Manchester United" has no channel id — they turn up on
   whichever feed carries the match that night. The TV owns the matching
   (FixtureParser + FollowMatcher); this pane only renders it. */
let followedKeys = new Set();
let followsData = [];

/** Trim "Manchester United" to something that fits a chip on a phone. */
function shortSide(name) {
  const n = String(name || "").trim();
  return n.length <= 14 ? n : n.slice(0, 13).trimEnd() + "…";
}

/** "in 25 min" / "in 3h 10m" / "started 40 min ago". */
function untilText(startUnix) {
  if (!startUnix) return "";
  const diff = Math.round(startUnix - Date.now() / 1000);
  const mins = Math.round(Math.abs(diff) / 60);
  const body = mins < 60
    ? mins + " min"
    : Math.floor(mins / 60) + "h " + (mins % 60) + "m";
  return diff >= 0 ? "in " + body : body + " ago";
}

async function loadFollows() {
  const list = $("#followList");
  const up = $("#followUpcoming");
  try {
    followsData = await get("/api/follows");
  } catch (e) {
    list.innerHTML = '<div class="empty">Could not reach the TV.</div>';
    return;
  }
  followedKeys = new Set(followsData.map(f => f.key));

  if (followsData.length === 0) {
    list.innerHTML = '<div class="empty">Nothing followed yet. Add your team ' +
      'above, or tap the star next to a fixture in Schedule.</div>';
  } else {
    list.innerHTML = "";
    followsData.forEach(f => {
      const row = document.createElement("div");
      row.className = "follow-row";
      const next = f.next_start
        ? `${untilText(f.next_start)}${f.next_opponent ? " · vs " + escapeHtml(f.next_opponent) : ""}`
        : "nothing scheduled today";
      row.innerHTML = `
        <div class="fr-main">
          <div class="fr-label">${escapeHtml(f.label)}</div>
          <div class="fr-next muted small">${next}</div>
        </div>
        <button class="fr-bell${f.remind ? " on" : ""}" data-key="${escapeHtml(f.key)}"
                title="${f.remind ? "Reminders on" : "Reminders off"}">
          <svg class="icon sm"><use href="#${f.remind ? "i-bell" : "i-bell-off"}"/></svg>
        </button>
        <button class="fr-del ghost icon-only" data-key="${escapeHtml(f.key)}"
                aria-label="Remove">
          <svg class="icon sm"><use href="#i-trash"/></svg>
        </button>`;
      // Channels carrying the match. Showing ALL of them looked right until
      // a real fixture turned up on 62 feeds and buried the row — so show a
      // few and put the rest behind one control. The first-listed feed is
      // not reliably the best, so the rest stay one tap away rather than
      // hidden entirely.
      const chs = f.next_channels || [];
      if (chs.length > 0) {
        const pills = document.createElement("div");
        pills.className = "fr-channels";
        const mkPill = (ch) => {
          const b = document.createElement("button");
          b.className = "fr-ch";
          b.textContent = ch.name || ch.id;
          b.title = "Watch on " + (ch.name || ch.id);
          b.onclick = async () => {
            try {
              await post("/api/live/play?id=" + encodeURIComponent(ch.id));
              showToast("Playing " + (ch.name || ch.id));
            } catch (e) { showToast("Couldn't play"); }
          };
          return b;
        };
        chs.slice(0, FEED_PILLS_INLINE).forEach(ch => pills.appendChild(mkPill(ch)));
        const rest = chs.slice(FEED_PILLS_INLINE);
        if (rest.length > 0) {
          const more = document.createElement("button");
          more.className = "fr-ch more";
          more.textContent = "+" + rest.length + " more";
          more.onclick = () => {
            more.remove();
            rest.forEach(ch => pills.appendChild(mkPill(ch)));
          };
          pills.appendChild(more);
        }
        row.querySelector(".fr-main").appendChild(pills);
      }
      row.querySelector(".fr-bell").onclick = async (e) => {
        const btn = e.currentTarget;
        const on = !btn.classList.contains("on");
        try {
          await post("/api/follows/remind?on=" + on + "&key=" +
                     encodeURIComponent(btn.dataset.key));
          loadFollows();
        } catch (err) { showToast("Couldn't save"); }
      };
      row.querySelector(".fr-del").onclick = async (e) => {
        try {
          await post("/api/follows/delete?key=" +
                     encodeURIComponent(e.currentTarget.dataset.key));
          loadFollows();
          if (liveScheduleData) renderLiveSchedule(liveScheduleData);
        } catch (err) { showToast("Couldn't remove"); }
      };
      list.appendChild(row);
    });
  }

  // Everything coming up across all follows, soonest first.
  try {
    const items = await get("/api/follows/upcoming");
    if (!items.length) {
      up.innerHTML = '<div class="empty">Nothing coming up for your follows.</div>';
    } else {
      up.innerHTML = "";
      items.forEach(it => {
        const el = document.createElement("div");
        el.className = "fu-row" + (it.live ? " is-live" : "");
        const ch = (it.channels || [])[0];
        el.innerHTML = `
          <span class="ev-status ${it.live ? "live" : "next"}">${it.live ? "Live" : "Next"}</span>
          <div class="fu-main">
            <div class="fu-title">${escapeHtml(it.follow)}${
              it.opponent ? " <span class=\'muted\'>vs</span> " + escapeHtml(it.opponent) : ""}</div>
            <div class="fu-sub muted small">${escapeHtml(it.time || "")} · ${untilText(it.start_unix)}${
              ch ? " · " + escapeHtml(ch.name || ch.id) : ""}</div>
          </div>`;
        if (ch) {
          const b = document.createElement("button");
          b.className = "fu-play";
          b.innerHTML = '<svg class="icon sm"><use href="#i-play"/></svg>';
          b.onclick = async () => {
            try {
              await post("/api/live/play?id=" + encodeURIComponent(ch.id));
              showToast("Playing " + (ch.name || ch.id));
            } catch (e) { showToast("Couldn't play"); }
          };
          el.appendChild(b);
        }
        up.appendChild(el);
      });
    }
  } catch (e) { up.innerHTML = ""; }
}

const followAddBtn = document.getElementById("followAdd");
const followQEl = document.getElementById("followQ");
async function addFollowFromInput() {
  const label = (followQEl.value || "").trim();
  if (!label) return;
  try {
    // No kind= — the TV decides whether this is a team, a competition or
    // a show by looking at how the name actually appears in the schedule.
    const r = await post("/api/follows?label=" + encodeURIComponent(label));
    followQEl.value = "";
    // AUTO deliberately has no label — the TV resolves it per event, so
  // there is no single word that would be honest here.
  const what = { TEAM: "team", COMPETITION: "league", SHOW: "show" }[r && r.kind] || "";
    showToast("Following " + label + (what ? " (" + what + ")" : ""));
    loadFollows();
    if (liveScheduleData) renderLiveSchedule(liveScheduleData);
  } catch (e) { showToast("Couldn't add"); }
}
if (followAddBtn) followAddBtn.onclick = addFollowFromInput;
if (followQEl) {
  followQEl.addEventListener("keydown", (e) => {
    if (e.key === "Enter") { e.preventDefault(); addFollowFromInput(); }
  });
}

/* ---------- Fired reminder banner ----------
   Polled rather than pushed: the remote already polls /api/state on a
   timer, and a reminder that shows up a few seconds late is still a
   reminder. Not worth a websocket. */
let lastReminderKey = null;
async function pollReminder() {
  let r;
  try { r = await get("/api/reminders/pending"); } catch (e) { return; }
  const banner = $("#reminderBanner");
  if (!r || !r.key) { banner.classList.add("hidden"); return; }
  if (r.key === lastReminderKey && !banner.classList.contains("hidden")) return;
  lastReminderKey = r.key;
  $("#rbTitle").textContent = r.headline || "Starting soon";
  const mins = Math.round((r.start_unix - Date.now() / 1000) / 60);
  $("#rbSub").textContent =
    (mins > 0 ? "starts in " + mins + " min" : "starting now") +
    (r.channel_name ? " · " + r.channel_name : "");
  $("#rbWatch").style.display = r.channel_id ? "" : "none";
  $("#rbWatch").onclick = async () => {
    try {
      await post("/api/live/play?id=" + encodeURIComponent(r.channel_id));
      showToast("Playing " + (r.channel_name || ""));
    } catch (e) { showToast("Couldn't play"); }
    dismissReminder();
  };
  banner.classList.remove("hidden");
}
async function dismissReminder() {
  $("#reminderBanner").classList.add("hidden");
  try { await post("/api/reminders/dismiss"); } catch (e) {}
}
const rbCloseEl = document.getElementById("rbClose");
if (rbCloseEl) rbCloseEl.onclick = dismissReminder;
// Poll immediately as well as on the interval — a reminder that fired
// while the phone was asleep should be on screen the moment the remote
// is opened, not up to 20 seconds later.
pollReminder();
setInterval(pollReminder, 20000);

/* ---------- Live Schedule ---------- */
let liveScheduleData = null;
let liveScheduleQuery = "";
let liveScheduleCategory = "all";
let liveScheduleQueryTimer = null;

// Meta-categories the user asked for, mapped from the raw category strings the
// catalog publishes (which look like "Soccer", "NBA", "Cricket Test Match", …).
// First match wins; "Other" catches anything not classified.
const SCHED_CATEGORIES = [
  { id: "all",       label: "All",      match: () => true },
  { id: "sports",    label: "Sports",   match: s => /\b(soccer|football|nfl|nba|mlb|nhl|cricket|tennis|rugby|hockey|boxing|mma|wrestl|racing|f1|formula|gp|golf|baseball|basketball|sports?|league|cup|liga|premier|champion|olympic)\b/i.test(s) },
  { id: "news",      label: "News",     match: s => /\b(news|breaking|world|politics?|press)\b/i.test(s) },
  { id: "movies",    label: "Movies",   match: s => /\b(movies?|film|cinema)\b/i.test(s) },
  { id: "shows",     label: "TV Shows", match: s => /\b(shows?|series|drama|talk|sitcom|reality|episodes?)\b/i.test(s) },
  { id: "other",     label: "Other",    match: () => true },
];

function classifyScheduleCategory(name, kind) {
  // A football league is sport by definition. The regex below matches on
  // words in the heading ("league", "liga", "cup"), which "EFL", "Serie A",
  // "Ligue 1" and "Bundesliga" do not contain as whole words — so without
  // this they'd be filed under "Other" the moment grouping moved to leagues.
  if (kind === "league" || kind === "sport") return "sports";
  const s = String(name || "");
  for (const cat of SCHED_CATEGORIES) {
    if (cat.id === "all" || cat.id === "other") continue;
    if (cat.match(s)) return cat.id;
  }
  return "other";
}

async function loadLiveSchedule() {
  liveScheduleLoaded = true;
  // Know what's already followed before the first render, otherwise every
  // star draws empty until the user happens to open the Following pane.
  try {
    followedKeys = new Set((await get("/api/follows")).map(f => f.key));
  } catch (e) { /* non-fatal — stars just start empty */ }
  const status = $("#liveScheduleStatus");
  const list = $("#liveScheduleList");
  status.textContent = "Loading schedule…";
  list.innerHTML = "";
  let data;
  try {
    data = await get("/api/live/schedule");
  } catch (e) { status.textContent = "Could not reach the TV."; return; }
  if (!Array.isArray(data) || data.length === 0) {
    status.textContent = "No schedule available right now.";
    renderScheduleChips([]);
    return;
  }
  liveScheduleData = data;
  renderScheduleChips(data);
  renderLiveSchedule(data);
}

/** Load the viewer's leagues into Settings. Built-ins are shown too, so
 *  it's clear what already exists before someone adds a duplicate. */
async function loadLeagues() {
  const wrap = document.getElementById("leagueList");
  if (!wrap) return;
  let data;
  try { data = await get("/api/leagues"); }
  catch (e) { wrap.textContent = "Could not reach the TV."; return; }
  const leagues = (data && data.leagues) || [];
  wrap.innerHTML = "";
  leagues.forEach(l => {
    const chip = document.createElement("div");
    chip.className = "chip" + (l.custom ? " active" : "");
    chip.textContent = l.name;
    if (l.custom) {
      // A drawn icon, not the multiplication-sign glyph: same sprite as
      // every other close button.
      chip.insertAdjacentHTML("beforeend",
        ' <svg class="icon sm" aria-hidden="true"><use href="#i-close"/></svg>');
    }
    if (l.custom) {
      chip.title = "Remove " + l.name;
      chip.onclick = async () => {
        await post("/api/leagues/delete?key=" + encodeURIComponent(l.key));
        toast("Removed " + l.name);
        loadLeagues();
        // The schedule is grouped server-side, so it has to be refetched
        // for the change to show.
        liveScheduleLoaded = false;
        if (!$("#liveSchedulePane").classList.contains("hidden")) loadLiveSchedule();
      };
    }
    wrap.appendChild(chip);
  });
  const custom = leagues.filter(l => l.custom).length;
  const st = document.getElementById("leagueStatus");
  if (st) {
    st.textContent = custom
      ? custom + " of your own — tap one to remove it"
      : "Built-in leagues shown; yours will appear here.";
  }
}

const leagueAddEl = document.getElementById("leagueAdd");
if (leagueAddEl) {
  leagueAddEl.onclick = async () => {
    const nameEl = document.getElementById("leagueName");
    const patEl = document.getElementById("leaguePatterns");
    const name = (nameEl.value || "").trim();
    if (!name) { toast("Give the league a name"); return; }
    const qs = "?name=" + encodeURIComponent(name) +
      "&patterns=" + encodeURIComponent((patEl.value || "").trim());
    const r = await post("/api/leagues" + qs);
    if (r && r.ok === false) { toast("Couldn't add that"); return; }
    nameEl.value = ""; patEl.value = "";
    toast("Added " + name);
    loadLeagues();
    liveScheduleLoaded = false;
    if (!$("#liveSchedulePane").classList.contains("hidden")) loadLiveSchedule();
  };
}

function renderScheduleChips(data) {
  // Always show the same meta-category set regardless of which categories the
  // current payload happens to populate — keeps the filter row stable so
  // tapping a chip doesn't shift other chips around (the original
  // "page moves on tap" complaint from much earlier).
  const bar = $("#schedChips");
  bar.innerHTML = "";
  SCHED_CATEGORIES.forEach(cat => {
    const chip = document.createElement("div");
    chip.className = "chip" + (cat.id === liveScheduleCategory ? " active" : "");
    chip.textContent = cat.label;
    chip.onclick = () => {
      liveScheduleCategory = cat.id;
      renderScheduleChips(liveScheduleData || []);
      renderLiveSchedule(liveScheduleData || []);
    };
    bar.appendChild(chip);
  });
}

const schedQEl = document.getElementById("schedQ");
if (schedQEl) {
  schedQEl.addEventListener("input", (e) => {
    clearTimeout(liveScheduleQueryTimer);
    liveScheduleQueryTimer = setTimeout(() => {
      liveScheduleQuery = (e.target.value || "").trim().toLowerCase();
      if (liveScheduleData) renderLiveSchedule(liveScheduleData);
    }, 200);
  });
}

function renderLiveSchedule(data) {
  // Filter to events that either haven't started yet or are still
  // reasonably likely to be on the air. Prefer the authoritative
  // start_unix (POSIX seconds) sent by the RemoteServer — sports
  // events run 2-3h, so hiding them after 60 minutes (the old bug)
  // dropped ongoing matches while they were still going. When
  // start_unix is missing (older builds), fall back to the raw HH:MM
  // time-of-day comparison with the same 3h grace.
  const now = new Date();
  const nowUnix = Math.floor(now.getTime() / 1000);
  const nowMinutes = now.getUTCHours() * 60 + now.getUTCMinutes();
  const todayUtc = now.toLocaleDateString(undefined, {
    weekday: "long", month: "short", day: "numeric", timeZone: "UTC",
  });
  const list = $("#liveScheduleList");
  const status = $("#liveScheduleStatus");
  let liveCount = 0;
  let upcomingCount = 0;

  // Rough duration estimate for events without a real endUnix — 3h
  // covers soccer, cricket-innings, basketball games with overtime,
  // longer-than-average matches with stoppage. Talk shows are shorter
  // but the over-inclusion is fine (an "over" show gone off-air just
  // fails to play; it doesn't push a real live show out of view).
  const EVENT_DURATION_SEC = 3 * 60 * 60;

  const q = liveScheduleQuery;
  const cat = liveScheduleCategory;
  // Prep: keep each category, filter its events, drop empty categories.
  const filtered = data.map(g => {
    const groupMeta = classifyScheduleCategory(g.category, g.kind);
    if (cat !== "all" && groupMeta !== cat) return { ...g, events: [] };
    const events = (g.events || []).filter(e => {
      let stillOnAir;
      let isLiveNow;
      let startSort;
      if (typeof e.start_unix === "number" && e.start_unix > 0) {
        // Preferred path — real timestamps, timezone-free.
        stillOnAir = nowUnix < e.start_unix + EVENT_DURATION_SEC;
        isLiveNow = nowUnix >= e.start_unix;
        startSort = e.start_unix;
      } else {
        // Legacy fallback: raw HH:MM time-of-day. Same 3h grace so a
        // match that started 2h ago still shows.
        const m = /^(\d{1,2}):(\d{2})$/.exec(e.time || "");
        if (!m) {
          // Don't drop unparseable — better safe. No usable clock, so
          // treat it as upcoming and sort it to the end of its block.
          e._live = false;
          e._sort = Number.MAX_SAFE_INTEGER;
          upcomingCount++;
          return true;
        }
        const evMinutes = parseInt(m[1], 10) * 60 + parseInt(m[2], 10);
        stillOnAir = evMinutes >= nowMinutes - EVENT_DURATION_SEC / 60;
        isLiveNow = evMinutes <= nowMinutes;
        startSort = evMinutes * 60;
      }
      if (!stillOnAir) return false;
      if (q) {
        const hay = ((e.title || "") + " " + (g.category || "") + " " +
          (e.channels || []).map(c => c.name).join(" ")).toLowerCase();
        if (!hay.includes(q)) return false;
      }
      if (isLiveNow) liveCount++;
      else upcomingCount++;
      // Stashed on the event so the sort below and the LIVE/NEXT badge
      // don't each have to redo the clock arithmetic.
      e._live = isLiveNow;
      e._sort = startSort;
      return true;
    });
    // What's on air now, then what's coming — the pane's whole job is
    // answering "what can I watch right now". Inside the live block the
    // newest start comes first (it has the most time left to run);
    // upcoming is soonest-first so the next thing to air tops that half.
    events.sort((a, b) => {
      if (a._live !== b._live) return a._live ? -1 : 1;
      return a._live ? b._sort - a._sort : a._sort - b._sort;
    });
    return { ...g, events };
  }).filter(g => g.events.length > 0);

  // Same rule one level up: a category with something on air outranks a
  // category that's entirely upcoming, so a live match is never buried
  // under three blocks that don't start for hours.
  //
  // Beyond that, KEEP THE SERVER'S ORDER (Array#sort is stable). It used to
  // rank by how many live events a group had, which quietly defeated the
  // whole point of grouping by league: "Other leagues" carries ~300 of a
  // day's ~800 fixtures, so it always had the most live ones and sat pinned
  // above every named league. A Premier League match — the thing someone
  // opened the pane to find — rendered below hundreds of rows of Hungarian
  // NB1 and Croatian 1. HNL. The server already orders leagues first, then
  // the other sports; respect it.
  filtered.sort((a, b) => {
    const aLive = a.events.some(e => e._live);
    const bLive = b.events.some(e => e._live);
    if (aLive !== bLive) return aLive ? -1 : 1;
    return 0;
  });

  status.textContent = filtered.length
    ? `${todayUtc} (UTC) — ${liveCount} on now, ${upcomingCount} upcoming`
    : `No upcoming events for ${todayUtc} (UTC).`;

  list.innerHTML = "";
  filtered.forEach(cat => {
    const block = document.createElement("div");
    block.className = "schedule-category";
    const head = document.createElement("h3");
    head.textContent = cat.category || "Other";
    block.appendChild(head);
    cat.events.forEach(ev => {
      const row = document.createElement("div");
      row.className = "schedule-event" + (ev._live ? " is-live" : "");
      // Channel chips clickable — playing a channel from the schedule
      // does the same as tapping it in the grid. For FIFA World Cup-style
      // events that list 50-100+ mirror feeds, slicing to a few inline
      // pills hid the rest. Show 4 inline; if there are more, render a
      // <select> dropdown listing them all so the user can pick by name
      // without scrolling a wall of pills.
      const channels = ev.channels || [];
      const INLINE_CHIPS = FEED_PILLS_INLINE;
      const inline = channels.slice(0, INLINE_CHIPS);
      const overflow = channels.slice(INLINE_CHIPS);
      const chsHtml = inline.map(ch => {
        const safe = (ch.name || ch.id).replace(/['"<>&]/g, "");
        return `<span class="ch-pill" data-cid="${ch.id}">${escapeHtml(safe)}</span>`;
      }).join("");
      const moreHtml = overflow.length === 0 ? "" : `
        <select class="ch-more" data-eid="${escapeHtml(ev.title || '')}">
          <option value="">+${overflow.length} more…</option>
          ${overflow.map(ch =>
            `<option value="${ch.id}">${escapeHtml(ch.name || ch.id)}</option>`,
          ).join("")}
        </select>`;
      // Same LIVE (green) / NEXT (grey) language the TV's own schedule
      // uses, so the two surfaces read identically.
      const statusHtml = ev._live
        ? `<span class="ev-status live">Live</span>`
        : `<span class="ev-status next">Next</span>`;
      // One star per parsed side. `sides` comes from the TV (FixtureParser)
      // so the phone never has to guess where "A vs B" splits, and both
      // surfaces agree on the canonical key a follow is stored under.
      const sides = ev.sides || [];
      const followHtml = sides.length === 0 ? "" : sides.map(sd => {
        const on = followedKeys.has(sd.key);
        return `<button class="ev-follow${on ? " on" : ""}" data-key="${escapeHtml(sd.key)}"
                  data-label="${escapeHtml(sd.name)}"
                  title="${on ? "Following" : "Follow"} ${escapeHtml(sd.name)}">
                  <svg class="icon sm"><use href="#i-star"/></svg>
                  <span>${escapeHtml(shortSide(sd.name))}</span>
                </button>`;
      }).join("");
      // Two lines, not one. Time + status + title share the top line so the
      // title actually gets the width to be readable; follow stars and
      // channel pills share a wrapping second line. Cramming all five onto
      // one row overflowed a 375px phone by ~145px and squashed the title
      // to 50px, which made the whole schedule unusable.
      const actionsHtml = (followHtml || chsHtml || moreHtml)
        ? `<div class="se-actions">
             ${followHtml ? `<span class="ev-follows">${followHtml}</span>` : ""}
             ${(chsHtml || moreHtml) ? `<span class="chs">${chsHtml}${moreHtml}</span>` : ""}
           </div>`
        : "";
      row.innerHTML = `
        <div class="se-head">
          <span class="when">${escapeHtml(ev.time || "")}</span>
          ${statusHtml}
          <span class="what">${escapeHtml(ev.title || "")}</span>
        </div>
        ${actionsHtml}`;
      row.querySelectorAll(".ev-follow").forEach(btn => {
        btn.addEventListener("click", async (e) => {
          e.stopPropagation();
          const key = btn.dataset.key, label = btn.dataset.label;
          try {
            if (followedKeys.has(key)) {
              await post("/api/follows/delete?key=" + encodeURIComponent(key));
              followedKeys.delete(key);
              btn.classList.remove("on");
              showToast("Unfollowed " + label);
            } else {
              await post("/api/follows?kind=TEAM&label=" + encodeURIComponent(label));
              followedKeys.add(key);
              btn.classList.add("on");
              showToast("Following " + label + " — reminder 20 min before kickoff");
            }
          } catch (err) { showToast("Couldn't save"); }
        });
      });
      row.querySelectorAll(".ch-pill").forEach(pill => {
        pill.addEventListener("click", async () => {
          try {
            await post("/api/live/play?id=" + encodeURIComponent(pill.dataset.cid));
            showToast(`Playing ${pill.textContent}`);
          } catch (e) { showToast("Couldn't play"); }
        });
      });
      // Overflow dropdown — same play action as a pill.
      const moreSel = row.querySelector(".ch-more");
      if (moreSel) {
        moreSel.addEventListener("change", async (e) => {
          const id = e.target.value;
          if (!id) return;
          const label = e.target.options[e.target.selectedIndex].textContent;
          try {
            await post("/api/live/play?id=" + encodeURIComponent(id));
            showToast(`Playing ${label}`);
          } catch (err) { showToast("Couldn't play"); }
          e.target.selectedIndex = 0;   // reset back to "+N more…"
        });
      }
      block.appendChild(row);
    });
    list.appendChild(block);
  });
}

/* ---------- preferences ---------- */
const NETWORK_CHIPS = [
  { id: "netflix", label: "Netflix" },
  { id: "hbo",     label: "HBO"     },
  { id: "disney",  label: "Disney+" },
  { id: "prime",   label: "Prime"   },
  { id: "apple",   label: "Apple TV+" },
  { id: "hulu",    label: "Hulu"    },
];
const LANG_CHIPS = [
  { id: "hi", label: "Hindi" },  { id: "ta", label: "Tamil" },
  { id: "te", label: "Telugu" }, { id: "ml", label: "Malayalam" },
  { id: "ko", label: "Korean" }, { id: "ja", label: "Japanese" },
  { id: "es", label: "Spanish" },{ id: "fr", label: "French" },
  { id: "de", label: "German" }, { id: "zh", label: "Chinese" },
];
let movieGenresCached = null;

async function loadPrefs() {
  try { prefs = await get("/api/me/prefs"); }
  catch (e) { prefs = { networks: [], genres: [], denyLanguages: [] }; }
  renderChipSet($("#prefNetworks"), NETWORK_CHIPS, prefs.networks, (set) =>
    savePrefs({ networks: Array.from(set) }));
  if (!movieGenresCached) {
    try { movieGenresCached = await get("/api/genres"); }
    catch (e) { movieGenresCached = []; }
  }
  renderChipSet(
    $("#prefGenres"),
    movieGenresCached.map(g => ({ id: g.id, label: g.name })),
    prefs.genres,
    (set) => savePrefs({ genres: Array.from(set).map(Number) }),
  );
  renderChipSet($("#prefLangs"), LANG_CHIPS, prefs.denyLanguages, (set) =>
    savePrefs({ denyLanguages: Array.from(set) }), /*deny=*/true);
}

function renderChipSet(host, items, selected, onChange, deny) {
  host.innerHTML = "";
  const sel = new Set((selected || []).map(String));
  items.forEach(it => {
    const chip = document.createElement("div");
    const isOn = sel.has(String(it.id));
    chip.className = "chip" + (deny ? " deny" : "") + (isOn ? " on" : "");
    chip.textContent = it.label;
    chip.onclick = () => {
      if (sel.has(String(it.id))) sel.delete(String(it.id));
      else sel.add(String(it.id));
      chip.classList.toggle("on");
      onChange(sel);
    };
    host.appendChild(chip);
  });
}

let saveTimer;
function savePrefs(patch) {
  Object.assign(prefs, patch);
  clearTimeout(saveTimer);
  saveTimer = setTimeout(async () => {
    const body = new URLSearchParams();
    if (patch.networks)      body.set("networks", patch.networks.join(","));
    if (patch.genres)        body.set("genres", patch.genres.join(","));
    if (patch.denyLanguages) body.set("denyLanguages", patch.denyLanguages.join(","));
    try {
      await post("/api/me/prefs?" + body.toString());
      browseLoaded = false; // re-order favourites on next Browse visit
      toast("Preferences saved");
    } catch (e) {}
  }, 400);
}

/* ---------- polling ---------- */
setInterval(() => {
  if (active === "np")     refresh();
  if (active === "library") loadDownloads();
  if (active === "devices") loadDevices();
}, 1500);

boot();

/* ---------- sticky header geometry ---------- */
// The search bar pins under the top bar, whose height varies with the device
// safe-area inset — so measure it rather than hard-coding an offset.
function syncTopbarHeight() {
  const tb = document.querySelector(".topbar");
  if (!tb) return;
  const h = tb.offsetHeight;
  // Guard against a 0 measurement (called before first layout): writing 0px
  // would override the CSS fallback and let the search bar pin UNDER the
  // header instead of below it.
  if (h > 0) document.documentElement.style.setProperty("--topbar-h", h + "px");
  // The person header pins below the search bar, so it needs that height too.
  const sb = document.querySelector(".searchbar");
  const sh = sb ? sb.offsetHeight : 0;
  if (sh > 0) document.documentElement.style.setProperty("--searchbar-h", sh + "px");
}
window.addEventListener("resize", syncTopbarHeight);
window.addEventListener("orientationchange", syncTopbarHeight);
window.addEventListener("load", syncTopbarHeight);
document.addEventListener("DOMContentLoaded", () => {
  // The header lives inside #app, which stays hidden behind the pairing gate
  // until a token is accepted — so it measures 0 at first paint and the
  // search bar falls back to a guessed offset (it overlapped the header by a
  // few px). Re-measure across the first couple of seconds AND whenever the
  // header actually resizes, so the pin lands exactly under it.
  [0, 150, 600, 1500, 3000].forEach(d => setTimeout(syncTopbarHeight, d));
  requestAnimationFrame(syncTopbarHeight);
  const tb = document.querySelector(".topbar");
  if (tb && window.ResizeObserver) new ResizeObserver(syncTopbarHeight).observe(tb);
  // The search bar sits inside a pane that is display:none until the Search
  // tab is opened, so it measures 0 during the startup retries — observe it
  // so the actor header's pin offset is right the moment the pane appears.
  const sbEl = document.querySelector(".searchbar");
  if (sbEl && window.ResizeObserver) new ResizeObserver(syncTopbarHeight).observe(sbEl);
  const app = document.querySelector("#app");
  if (app && window.MutationObserver) {
    new MutationObserver(() => requestAnimationFrame(syncTopbarHeight))
      .observe(app, {attributes: true, attributeFilter: ["class"]});
  }
});
syncTopbarHeight();

/* ---------- search history ---------- */
const HIST_KEY = "vbb_search_history";
const HIST_MAX = 12;
function histAll() {
  try { return JSON.parse(localStorage.getItem(HIST_KEY) || "[]"); }
  catch (e) { return []; }
}
function histSave(list) {
  try { localStorage.setItem(HIST_KEY, JSON.stringify(list.slice(0, HIST_MAX))); }
  catch (e) {}
}
function histAdd(q) {
  const term = (q || "").trim();
  if (term.length < 2) return;
  const lower = term.toLowerCase();
  // Search fires on every keystroke, so typing "tom holland" used to store
  // "to", "tom", "tom h" … and the history filled with fragments. Drop any
  // stored term that this one extends (and skip storing a fragment of one we
  // already have), so only the full term the user actually settled on stays.
  const list = histAll().filter(t => {
    const tl = t.toLowerCase();
    return tl !== lower && !lower.startsWith(tl);
  });
  if (list.some(t => t.toLowerCase().startsWith(lower))) return;
  list.unshift(term);
  histSave(list);
}

// Only remember a term once typing has SETTLED — mid-word states are not
// searches the user meant to keep.
let histSettleTimer = null;
function histAddWhenSettled(q) {
  clearTimeout(histSettleTimer);
  histSettleTimer = setTimeout(() => { histAdd(q); renderHistory(); }, 1400);
}
function histRemove(q) {
  histSave(histAll().filter(t => t !== q));
  renderHistory();
}
function renderHistory() {
  const wrap = $("#histWrap"), chips = $("#histChips");
  if (!wrap || !chips) return;
  const list = histAll();
  const queryEmpty = ($("#q")?.value || "").trim().length < 2;
  // Only shown when the field is empty — otherwise it competes with results.
  wrap.classList.toggle("hidden", !(queryEmpty && list.length));
  chips.innerHTML = "";
  list.forEach(term => {
    const c = document.createElement("div");
    c.className = "chip";
    c.innerHTML = `<span class="term"></span><span class="x">&times;</span>`;
    c.querySelector(".term").textContent = term;
    c.querySelector(".term").onclick = () => {
      const q = $("#q");
      q.value = term;
      q.dispatchEvent(new Event("input", {bubbles: true}));
    };
    c.querySelector(".x").onclick = (e) => { e.stopPropagation(); histRemove(term); };
    chips.appendChild(c);
  });
}
document.addEventListener("DOMContentLoaded", () => {
  $("#histClear")?.addEventListener("click", () => { histSave([]); renderHistory(); });
  renderHistory();
});

/* ---------- bottom bar vs the mobile URL bar ---------- */
// A position:fixed element is anchored to the LAYOUT viewport. On Android and
// iOS the browser's toolbar shrinks the VISUAL viewport without changing the
// layout one, so the tab bar ends up below the visible area and appears to
// drift with the scroll. Track the difference and shift the bar up by it.
(function pinBottomBar() {
  const vv = window.visualViewport;
  if (!vv) return;                        // desktop / older webviews: fine as-is
  let queued = false;
  const apply = () => {
    queued = false;
    const gap = Math.max(0, Math.round(window.innerHeight - (vv.height + vv.offsetTop)));
    document.documentElement.style.setProperty("--vv-offset", gap + "px");
  };
  const schedule = () => { if (!queued) { queued = true; requestAnimationFrame(apply); } };
  vv.addEventListener("resize", schedule);
  vv.addEventListener("scroll", schedule);
  window.addEventListener("orientationchange", schedule);
  apply();
})();

/* ---------- now playing -> details ---------- */
// What the TV is currently playing, captured from /api/state so the Now
// Playing hero can open its info page. Tapping does NOT touch playback.
let nowPlayingItem = null;
document.addEventListener("DOMContentLoaded", () => {
  const hero = $("#npHero");
  if (!hero) return;
  const open = () => {
    if (!nowPlayingItem) return;
    // pushView, so Back returns to Now Playing rather than dumping you on a tab.
    pushView("details", nowPlayingItem);
  };
  hero.onclick = open;
  hero.onkeydown = (e) => {
    if (e.key === "Enter" || e.key === " ") { e.preventDefault(); open(); }
  };
});
