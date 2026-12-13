import "./styles/foundation.css";
import "./styles/surfaces.css";
import "./styles/overrides.css";
import "@xterm/xterm/css/xterm.css";
import "./styles/remote.css";

import { Terminal } from "@xterm/xterm";
import { FitAddon } from "@xterm/addon-fit";
import { initI18n, relTime, t } from "./i18n.js";

// --- 状态 -------------------------------------------------------------------

const state = {
  paired: null, // null=未知, false=未配对, true=已配对
  environments: [],
  sessions: [],
  perms: {
    envRead: true,
    envOperate: true,
    sessionRead: true,
    sessionOperate: true,
  },
  busyAction: false,
  pairNotice: "",
  pairNoticeTone: "error",
  activeRoute: "",
};

let refreshTimer = null;
let pairingPollTimer = null;
let activeTerminalCleanup = null;

// --- DOM 引用 ---------------------------------------------------------------

const viewEl = document.getElementById("view");
const navEl = document.getElementById("nav");
const sidebarEl = document.getElementById("sidebar");
const backdropEl = document.getElementById("sidebarBackdrop");
const menuToggleEl = document.getElementById("menuToggle");
const brandSubtitleEl = document.getElementById("brandSubtitle");
const connectionLabelEl = document.getElementById("connectionLabel");
const footerEl = document.getElementById("pageFooter");
const toastRegionEl = document.getElementById("toastRegion");
const errorToastRegionEl = document.getElementById("errorToastRegion");
const dialogRegionEl = document.getElementById("dialogRegion");

// --- 工具函数 ---------------------------------------------------------------

function escapeHtml(value) {
  return String(value ?? "")
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;")
    .replaceAll("'", "&#39;");
}

function showToast(message, isError = false) {
  const region = isError ? errorToastRegionEl : toastRegionEl;
  if (!region) return;
  const item = document.createElement("div");
  item.className = isError ? "toast toast-error" : "toast";
  item.textContent = message;
  region.appendChild(item);
  setTimeout(() => {
    item.remove();
  }, 4200);
}

function errorMessageFromKind(kind, status) {
  if (!kind) {
    if (status >= 500) return t("err.server");
    return t("err.generic");
  }
  const key = `err.${kind}`;
  const translated = t(key);
  return translated === key ? t("err.generic") : translated;
}

function toBase64Utf8(str) {
  const bytes = new TextEncoder().encode(str);
  let bin = "";
  for (let i = 0; i < bytes.length; i++) {
    bin += String.fromCharCode(bytes[i]);
  }
  return btoa(bin);
}

async function apiRequest(path, options = {}) {
  let response;
  try {
    response = await fetch(path, {
      credentials: "same-origin",
      headers: {
        ...(options.body ? { "Content-Type": "application/json" } : {}),
        ...(options.headers || {}),
      },
      ...options,
    });
  } catch (_) {
    throw { network: true, message: t("err.network") };
  }

  let payload = null;
  const text = await response.text();
  if (text) {
    try {
      payload = JSON.parse(text);
    } catch (_) {
      payload = null;
    }
  }

  if (!response.ok) {
    const err = payload?.error || {};
    throw {
      status: response.status,
      kind: err.kind || null,
      detail: err,
      message: errorMessageFromKind(err.kind, response.status),
    };
  }
  return payload;
}

// --- 导航与布局 -------------------------------------------------------------

function setAuthScreen(isAuth) {
  document.documentElement.classList.toggle("auth-screen", isAuth);
}

function closeDrawer() {
  sidebarEl?.classList.remove("is-open");
  backdropEl?.classList.remove("is-open");
  menuToggleEl?.setAttribute("aria-expanded", "false");
}

function toggleDrawer() {
  const open = !sidebarEl?.classList.contains("is-open");
  sidebarEl?.classList.toggle("is-open", open);
  backdropEl?.classList.toggle("is-open", open);
  menuToggleEl?.setAttribute("aria-expanded", open ? "true" : "false");
}

function renderChrome() {
  if (brandSubtitleEl) brandSubtitleEl.textContent = t("brand.subtitle");
  if (connectionLabelEl) {
    connectionLabelEl.textContent = window.location.host || "";
  }
  if (footerEl) {
    footerEl.innerHTML = `
      <span>${escapeHtml(t("footer.credit"))}</span>
      <a href="#/licenses">${escapeHtml(t("footer.licenses"))}</a>
    `;
  }
  renderNav();
}

function renderNav() {
  if (!navEl) return;
  const current = getRoute().name;
  const items = [];
  if (state.perms.envRead) {
    items.push({ id: "environments", href: "#/environments", label: t("nav.environments"), icon: "server" });
  }
  if (state.perms.sessionRead) {
    items.push({ id: "sessions", href: "#/sessions", label: t("nav.sessions"), icon: "terminal" });
  }
  items.push({ id: "licenses", href: "#/licenses", label: t("nav.licenses"), icon: "file" });

  navEl.innerHTML = items
    .map((item) => {
      const active = current === item.id || (current === "terminal" && item.id === "sessions");
      return `
        <a href="${item.href}" class="${active ? "active" : ""}">
          ${navIcon(item.icon)}
          <span>${escapeHtml(item.label)}</span>
        </a>
      `;
    })
    .join("");
}

function navIcon(name) {
  if (name === "server") {
    return `<svg class="nav-icon" viewBox="0 0 24 24" aria-hidden="true"><rect x="3" y="4" width="18" height="6" rx="2"/><rect x="3" y="14" width="18" height="6" rx="2"/><path d="M7 7h.01M7 17h.01"/></svg>`;
  }
  if (name === "terminal") {
    return `<svg class="nav-icon" viewBox="0 0 24 24" aria-hidden="true"><polyline points="4 17 10 11 4 5"/><line x1="12" y1="19" x2="20" y2="19"/></svg>`;
  }
  return `<svg class="nav-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/></svg>`;
}

function clearTimers() {
  if (refreshTimer) {
    clearTimeout(refreshTimer);
    refreshTimer = null;
  }
  if (pairingPollTimer) {
    clearInterval(pairingPollTimer);
    pairingPollTimer = null;
  }
}

function cleanupTerminal() {
  if (activeTerminalCleanup) {
    activeTerminalCleanup();
    activeTerminalCleanup = null;
  }
}

// --- 路由解析 ---------------------------------------------------------------

function getRoute() {
  const hash = window.location.hash || "#/environments";
  if (hash.startsWith("#/pair")) return { name: "pair" };
  if (hash.startsWith("#/sessions")) return { name: "sessions" };
  if (hash.startsWith("#/licenses")) return { name: "licenses" };
  const termMatch = hash.match(/^#\/terminal\/(\d+)$/);
  if (termMatch) return { name: "terminal", sessionId: Number(termMatch[1]) };
  return { name: "environments" };
}

function navigate(hash) {
  if (window.location.hash === hash) {
    renderRoute();
  } else {
    window.location.hash = hash;
  }
}

// --- 数据加载 ---------------------------------------------------------------

async function refreshData({ silent = false } = {}) {
  let authFailed = false;

  const envPromise = apiRequest("/api/environments").then(
    (res) => {
      state.paired = true;
      state.perms.envRead = true;
      state.environments = Array.isArray(res?.environments) ? res.environments : [];
    },
    (err) => {
      if (err.kind === "auth.required" || err.status === 401) {
        authFailed = true;
      } else if (err.kind === "permission.denied" || err.status === 403) {
        state.paired = true;
        state.perms.envRead = false;
        state.environments = [];
      } else if (!silent) {
        showToast(err.message, true);
      }
    }
  );

  const sessPromise = apiRequest("/api/sessions").then(
    (res) => {
      state.paired = true;
      state.perms.sessionRead = true;
      state.sessions = Array.isArray(res?.sessions) ? res.sessions : [];
    },
    (err) => {
      if (err.kind === "auth.required" || err.status === 401) {
        authFailed = true;
      } else if (err.kind === "permission.denied" || err.status === 403) {
        state.paired = true;
        state.perms.sessionRead = false;
        state.sessions = [];
      } else if (!silent) {
        showToast(err.message, true);
      }
    }
  );

  await Promise.all([envPromise, sessPromise]);

  if (authFailed) {
    state.paired = false;
    return false;
  }
  return true;
}

// --- 页面渲染：配对页 -------------------------------------------------------

function renderPairing() {
  clearTimers();
  cleanupTerminal();
  setAuthScreen(true);

  const noticeHtml = state.pairNotice
    ? `<div class="zt-alert is-${state.pairNoticeTone}" role="alert">${escapeHtml(state.pairNotice)}</div>`
    : "";

  viewEl.innerHTML = `
    <div class="login-shell zt-pair-shell">
      <section class="login-panel-form">
        <div class="login-form-header">
          <h1>${escapeHtml(t("pairing.title"))}</h1>
          <p>${escapeHtml(t("pairing.lead"))}</p>
        </div>
        <form id="pairForm" class="zt-pair-form">
          <div class="field">
            <label class="field-label-text" for="pairCode">${escapeHtml(t("pairing.code"))}</label>
            <input
              id="pairCode"
              class="zt-pair-code-input"
              inputmode="numeric"
              autocomplete="one-time-code"
              maxlength="6"
              pattern="[0-9]{6}"
              placeholder="000000"
              required
            >
            <span class="field-help">${escapeHtml(t("pairing.hint"))}</span>
          </div>
          ${noticeHtml}
          <button class="button button-primary" type="submit">${escapeHtml(t("pairing.submit"))}</button>
        </form>
      </section>
    </div>
  `;

  const formEl = document.getElementById("pairForm");
  const codeEl = document.getElementById("pairCode");
  codeEl?.focus();

  formEl?.addEventListener("submit", async (event) => {
    event.preventDefault();
    const code = codeEl.value.trim();
    if (!code) return;
    state.pairNotice = "";
    try {
      await apiRequest("/api/pairing", {
        method: "POST",
        body: JSON.stringify({ code }),
      });
      state.paired = true;
      clearTimers();
      navigate("#/environments");
    } catch (err) {
      if (err.kind === "pairing.already_paired") {
        state.paired = true;
        clearTimers();
        navigate("#/environments");
        return;
      }
      if (err.kind === "pairing.wrong_code") {
        const left = Number(err.detail?.attemptsLeft ?? 0);
        state.pairNotice = left > 0
          ? t("pairing.wrong_code", { count: left })
          : t("pairing.wrong_code_locked");
      } else if (err.kind === "pairing.expired") {
        state.pairNotice = t("pairing.expired");
      } else if (err.kind === "pairing.unavailable") {
        state.pairNotice = t("pairing.unavailable");
      } else {
        state.pairNotice = t("pairing.failed");
      }
      state.pairNoticeTone = "error";
      renderPairing();
    }
  });

  // 按配对接口轮询：若手机端或另一处已完成配对并签发凭据，自动进入首页
  pairingPollTimer = setInterval(async () => {
    try {
      await apiRequest("/api/environments");
      state.paired = true;
      clearTimers();
      navigate("#/environments");
    } catch (err) {
      if (err.kind === "permission.denied" || err.status === 403) {
        state.paired = true;
        clearTimers();
        navigate("#/sessions");
      }
    }
  }, 2500);
}

// --- 页面渲染：环境列表 -----------------------------------------------------

function statusTone(status) {
  if (status === "Running") return "ok";
  if (status === "Starting") return "warn";
  if (status === "Failed") return "bad";
  return "neutral";
}

function statusLabel(status) {
  const key = `status.${status}`;
  const label = t(key);
  return label === key ? status : label;
}

function renderEnvironmentCard(env) {
  const tone = statusTone(env.status);
  const canOperate = state.perms.envOperate;
  const isRunning = env.status === "Running";
  const isStarting = env.status === "Starting";

  const actions = [];
  if (canOperate) {
    if ((isRunning || isStarting)) {
      actions.push(`<button class="button button-danger" type="button" data-env-stop="${env.id}">${escapeHtml(t("env.stop"))}</button>`);
    } else if (env.filesReady) {
      actions.push(`<button class="button button-primary" type="button" data-env-start="${env.id}">${escapeHtml(t("env.start"))}</button>`);
    }
  }
  if (isRunning && env.filesReady && state.perms.sessionRead && state.perms.sessionOperate) {
    actions.push(`<button class="button" type="button" data-env-terminal="${env.id}">${escapeHtml(t("sess.open"))}</button>`);
  }

  let installHtml = "";
  if (env.install) {
    const stateText = t(`env.install.${env.install.state}`);
    const phaseText = env.install.phase ? t(`env.installPhase.${env.install.phase}`) : "";
    const detail = phaseText
      ? t("env.installWithPhase", { state: stateText, phase: phaseText })
      : stateText;
    const alertTone = env.install.state === "Failed" ? "is-error" : "is-info";
    installHtml = `<div class="zt-alert ${alertTone}">${escapeHtml(detail)}</div>`;
  }

  let failureHtml = "";
  if (env.failure) {
    const fKey = `env.failure.${env.failure}`;
    const fText = t(fKey);
    failureHtml = `<div class="zt-alert is-error">${escapeHtml(fText === fKey ? t("err.generic") : fText)}</div>`;
  }

  const metaParts = [
    `<span class="zt-meta-item">${escapeHtml(t("common.labelValue", { label: t("env.colDistribution"), value: env.distribution }))}</span>`,
    `<span class="zt-meta-item">${escapeHtml(t("common.labelValue", { label: t("env.colRuntime"), value: env.runtime }))}</span>`,
    `<span class="zt-meta-item">${escapeHtml(t("common.labelValue", { label: t("env.colStorage"), value: env.storage }))}</span>`,
  ];
  if (env.startedAt) {
    metaParts.push(`<span class="zt-meta-item">${escapeHtml(t("env.lastStarted", { time: relTime(env.startedAt) }))}</span>`);
  } else if (env.lastUsedAt) {
    metaParts.push(`<span class="zt-meta-item">${escapeHtml(t("env.lastUsed", { time: relTime(env.lastUsedAt) }))}</span>`);
  }

  return `
    <article class="zt-card">
      <div class="zt-card-head">
        <div class="zt-card-title">
          <h2>${escapeHtml(env.name)}</h2>
          <span class="badge ${tone}">${escapeHtml(statusLabel(env.status))}</span>
        </div>
        ${actions.length ? `<div class="zt-actions">${actions.join("")}</div>` : ""}
      </div>
      <div class="zt-meta-row">${metaParts.join("")}</div>
      ${installHtml}
      ${failureHtml}
    </article>
  `;
}

function renderEnvironmentsView() {
  setAuthScreen(false);
  renderNav();

  if (!state.perms.envRead) {
    viewEl.innerHTML = `
      <section class="page-shell">
        <div class="page-heading"><h1>${escapeHtml(t("env.title"))}</h1></div>
        <div class="zt-alert is-warn">${escapeHtml(t("err.permission.denied"))}</div>
      </section>
    `;
    return;
  }

  const bodyHtml = state.environments.length === 0
    ? `<div class="empty" style="padding: 28px; text-align: center;"><p>${escapeHtml(t("env.empty"))}</p></div>`
    : `<div class="zt-grid">${state.environments.map(renderEnvironmentCard).join("")}</div>`;

  viewEl.innerHTML = `
    <section class="page-shell">
      <div class="page-heading">
        <h1>${escapeHtml(t("env.title"))}</h1>
      </div>
      ${bodyHtml}
    </section>
  `;

  viewEl.querySelectorAll("[data-env-start]").forEach((btn) => {
    btn.addEventListener("click", () => handleEnvironmentAction(Number(btn.dataset.envStart), "start"));
  });
  viewEl.querySelectorAll("[data-env-stop]").forEach((btn) => {
    btn.addEventListener("click", () => handleEnvironmentAction(Number(btn.dataset.envStop), "stop"));
  });
  viewEl.querySelectorAll("[data-env-terminal]").forEach((btn) => {
    btn.addEventListener("click", () => handleOpenEnvTerminal(Number(btn.dataset.envTerminal)));
  });

  scheduleEnvironmentsRefresh();
}

function scheduleEnvironmentsRefresh() {
  clearTimers();
  const hasTransient = state.environments.some(
    (e) => e.status === "Starting" || e.install?.state === "Installing"
  );
  refreshTimer = setTimeout(async () => {
    if (getRoute().name !== "environments") return;
    const ok = await refreshData({ silent: true });
    if (!ok) {
      navigate("#/pair");
      return;
    }
    if (getRoute().name === "environments") {
      renderEnvironmentsView();
    }
  }, hasTransient ? 2000 : 5000);
}

async function handleEnvironmentAction(envId, action) {
  try {
    await apiRequest(`/api/environments/${envId}/${action}`, { method: "POST" });
    await refreshData({ silent: true });
    renderEnvironmentsView();
  } catch (err) {
    if (err.kind === "auth.required" || err.status === 401) {
      navigate("#/pair");
      return;
    }
    if (err.kind === "permission.denied" || err.status === 403) {
      state.perms.envOperate = false;
      renderEnvironmentsView();
    }
    showToast(err.message, true);
  }
}

async function handleOpenEnvTerminal(envId) {
  try {
    const res = await apiRequest("/api/sessions", {
      method: "POST",
      body: JSON.stringify({ environmentId: envId, new: false }),
    });
    const session = res?.session;
    if (session?.id) {
      navigate(`#/terminal/${session.id}`);
    }
  } catch (err) {
    if (err.kind === "auth.required" || err.status === 401) {
      navigate("#/pair");
      return;
    }
    if (err.kind === "permission.denied" || err.status === 403) {
      state.perms.sessionOperate = false;
      renderEnvironmentsView();
    }
    showToast(err.message, true);
  }
}

// --- 页面渲染：会话列表 -----------------------------------------------------

function renderSessionsView() {
  setAuthScreen(false);
  renderNav();

  if (!state.perms.sessionRead) {
    viewEl.innerHTML = `
      <section class="page-shell">
        <div class="page-heading"><h1>${escapeHtml(t("sess.title"))}</h1></div>
        <div class="zt-alert is-warn">${escapeHtml(t("err.permission.denied"))}</div>
      </section>
    `;
    return;
  }

  const envMap = new Map(state.environments.map((e) => [e.id, e]));
  const grouped = new Map();
  for (const env of state.environments) {
    grouped.set(env.id, []);
  }
  for (const sess of state.sessions) {
    if (!grouped.has(sess.environmentId)) {
      grouped.set(sess.environmentId, []);
    }
    grouped.get(sess.environmentId).push(sess);
  }

  const groupCards = [];
  for (const [envId, sessions] of grouped.entries()) {
    const env = envMap.get(envId);
    const isRunning = env?.status === "Running" && env?.filesReady;
    if (sessions.length === 0 && !isRunning) continue;

    const envName = env ? env.name : t("sess.noEnvironment", { id: envId });
    const canNew = Boolean(isRunning && state.perms.sessionOperate);

    const sessionRows = sessions.length === 0
      ? `<p class="muted">${escapeHtml(t("sess.empty"))}</p>`
      : `<div class="zt-session-list">${sessions.map((s) => renderSessionItem(s)).join("")}</div>`;

    groupCards.push(`
      <article class="zt-card">
        <div class="zt-card-head">
          <div class="zt-card-title">
            <h2>${escapeHtml(envName)}</h2>
            ${env ? `<span class="badge ${statusTone(env.status)}">${escapeHtml(statusLabel(env.status))}</span>` : ""}
          </div>
          ${canNew ? `<div class="zt-actions"><button class="button button-primary" type="button" data-new-session="${envId}">${escapeHtml(t("sess.new"))}</button></div>` : ""}
        </div>
        ${sessionRows}
      </article>
    `);
  }

  const bodyHtml = groupCards.length === 0
    ? `<div class="empty" style="padding: 28px; text-align: center;"><p>${escapeHtml(t("sess.empty"))}</p></div>`
    : `<div class="zt-grid">${groupCards.join("")}</div>`;

  viewEl.innerHTML = `
    <section class="page-shell">
      <div class="page-heading">
        <h1>${escapeHtml(t("sess.title"))}</h1>
      </div>
      ${bodyHtml}
    </section>
  `;

  viewEl.querySelectorAll("[data-new-session]").forEach((btn) => {
    btn.addEventListener("click", () => handleNewSession(Number(btn.dataset.newSession)));
  });
  viewEl.querySelectorAll("[data-open-terminal]").forEach((btn) => {
    btn.addEventListener("click", () => navigate(`#/terminal/${btn.dataset.openTerminal}`));
  });

  clearTimers();
  refreshTimer = setTimeout(async () => {
    if (getRoute().name !== "sessions") return;
    const ok = await refreshData({ silent: true });
    if (!ok) {
      navigate("#/pair");
      return;
    }
    if (getRoute().name === "sessions") {
      renderSessionsView();
    }
  }, 5000);
}

function renderSessionItem(sess) {
  const titleText = sess.title ? `#${sess.number} · ${sess.title}` : `#${sess.number}`;
  let stateBadge = `<span class="badge ok">${escapeHtml(t("sess.idle"))}</span>`;
  if (sess.exitCode != null) {
    stateBadge = `<span class="badge neutral">${escapeHtml(t("sess.exited", { code: sess.exitCode }))}</span>`;
  } else if (sess.runningProgram) {
    stateBadge = `<span class="badge warn">${escapeHtml(t("sess.running", { program: sess.runningProgram }))}</span>`;
  }

  const meta = [`<span class="zt-meta-item zt-mono">${escapeHtml(sess.directory || "/")}</span>`];
  if (sess.lastCommand) {
    meta.push(`<span class="zt-meta-item zt-mono">${escapeHtml(sess.lastCommand)}</span>`);
  }
  if (sess.lastActiveAt) {
    meta.push(`<span class="zt-meta-item">${escapeHtml(relTime(sess.lastActiveAt))}</span>`);
  }

  const canOpen = sess.exitCode == null && state.perms.sessionOperate;

  return `
    <div class="zt-session-item">
      <div class="zt-session-info">
        <div class="zt-session-title">
          <span>${escapeHtml(titleText)}</span>
          ${stateBadge}
        </div>
        <div class="zt-meta-row">${meta.join("")}</div>
      </div>
      ${canOpen ? `<button class="button button-primary" type="button" data-open-terminal="${sess.id}">${escapeHtml(t("sess.open"))}</button>` : ""}
    </div>
  `;
}

async function handleNewSession(envId) {
  try {
    const res = await apiRequest("/api/sessions", {
      method: "POST",
      body: JSON.stringify({ environmentId: envId, new: true }),
    });
    const session = res?.session;
    if (session?.id) {
      navigate(`#/terminal/${session.id}`);
    }
  } catch (err) {
    if (err.kind === "auth.required" || err.status === 401) {
      navigate("#/pair");
      return;
    }
    if (err.kind === "permission.denied" || err.status === 403) {
      state.perms.sessionOperate = false;
      renderSessionsView();
    }
    showToast(err.message, true);
  }
}

// --- 页面渲染：网页终端 -----------------------------------------------------

async function renderTerminalView(sessionId) {
  clearTimers();
  cleanupTerminal();
  setAuthScreen(false);
  renderNav();

  let session = state.sessions.find((s) => s.id === sessionId) || null;
  try {
    session = await apiRequest(`/api/sessions/${sessionId}`);
  } catch (err) {
    if (err.kind === "auth.required" || err.status === 401) {
      navigate("#/pair");
      return;
    }
    if (err.kind === "permission.denied" || err.status === 403) {
      state.perms.sessionOperate = false;
    }
    viewEl.innerHTML = `
      <section class="page-shell">
        <div class="page-heading">
          <h1>${escapeHtml(t("term.openFailed"))}</h1>
          <a class="button button-ghost" href="#/sessions">${escapeHtml(t("term.back"))}</a>
        </div>
        <div class="zt-alert is-error">${escapeHtml(err.message)}</div>
      </section>
    `;
    return;
  }

  const env = state.environments.find((e) => e.id === session.environmentId);
  const headingTitle = env
    ? `${env.name} · #${session.number}`
    : `#${session.number}`;

  viewEl.innerHTML = `
    <section class="page-shell zt-terminal-page">
      <div class="page-heading" style="margin-bottom: 0;">
        <div>
          <h1>${escapeHtml(headingTitle)}</h1>
          <p class="zt-mono">${escapeHtml(session.directory || "/")}</p>
        </div>
        <div class="zt-actions">
          <span class="webssh-state" data-term-state>${escapeHtml(t("term.connecting"))}</span>
          <button class="button button-primary hidden" type="button" data-term-reconnect>${escapeHtml(t("term.reconnect"))}</button>
          <a class="button button-ghost" href="#/sessions">${escapeHtml(t("term.back"))}</a>
        </div>
      </div>
      <div class="zt-terminal-screen" data-term-screen aria-label="${escapeHtml(headingTitle)}"></div>
    </section>
  `;

  const screenEl = viewEl.querySelector("[data-term-screen]");
  const stateEl = viewEl.querySelector("[data-term-state]");
  const reconnectBtn = viewEl.querySelector("[data-term-reconnect]");

  const terminal = new Terminal({
    cursorBlink: true,
    convertEol: false,
    fontFamily: "ui-monospace, SFMono-Regular, Consolas, 'Liberation Mono', monospace",
    fontSize: 14,
    theme: {
      background: "#0b1020",
      foreground: "#e5e7eb",
      cursor: "#60a5fa",
      selectionBackground: "#334155",
    },
  });
  const fit = new FitAddon();
  terminal.loadAddon(fit);
  terminal.open(screenEl);
  fit.fit();
  terminal.focus();

  let socket = null;
  let disposed = false;

  const sendResize = () => {
    if (!socket || socket.readyState !== window.WebSocket.OPEN) return;
    const columns = Math.min(500, Math.max(20, terminal.cols || 80));
    const rows = Math.min(300, Math.max(5, terminal.rows || 24));
    socket.send(JSON.stringify({ type: "resize", columns, rows }));
  };

  const resizeObserver = new window.ResizeObserver(() => {
    fit.fit();
    sendResize();
  });
  resizeObserver.observe(screenEl);

  const inputDisposable = terminal.onData((data) => {
    if (!socket || socket.readyState !== window.WebSocket.OPEN) return;
    socket.send(JSON.stringify({ type: "input", data: toBase64Utf8(data) }));
  });

  function setStatus(text, connected = false, canReconnect = false) {
    if (!stateEl) return;
    stateEl.textContent = text;
    stateEl.classList.toggle("is-connected", connected);
    reconnectBtn?.classList.toggle("hidden", !canReconnect);
  }

  function connect() {
    if (disposed) return;
    if (socket && (socket.readyState === window.WebSocket.OPEN || socket.readyState === window.WebSocket.CONNECTING)) {
      socket.close(1000, "reconnect");
    }
    setStatus(t("term.connecting"), false, false);
    const scheme = window.location.protocol === "https:" ? "wss:" : "ws:";
    const wsUrl = `${scheme}//${window.location.host}/api/terminal/${encodeURIComponent(sessionId)}`;
    const ws = new window.WebSocket(wsUrl);
    ws.binaryType = "arraybuffer";
    socket = ws;

    ws.addEventListener("open", () => {
      if (ws !== socket || disposed) return;
      setStatus(t("term.connected"), true, false);
      sendResize();
      terminal.focus();
    });

    ws.addEventListener("message", (event) => {
      if (ws !== socket || disposed) return;
      if (typeof event.data !== "string") {
        terminal.write(new Uint8Array(event.data));
        return;
      }
      try {
        const msg = JSON.parse(event.data);
        if (msg.type === "attached") {
          setStatus(
            msg.snapshotComplete === false ? t("term.snapshotIncomplete") : t("term.connected"),
            true,
            false
          );
        } else if (msg.type === "exit") {
          const text = t("term.exit", { code: msg.status });
          setStatus(text, false, false);
          terminal.writeln(`\r\n\x1b[33m[${text}]\x1b[0m`);
        } else if (msg.type === "end") {
          const key = msg.reason === "overflowed" ? "term.end.overflowed" : "term.end.session_ended";
          const text = t(key);
          setStatus(text, false, msg.reason === "overflowed");
          terminal.writeln(`\r\n\x1b[33m[${text}]\x1b[0m`);
        }
      } catch (_) {
        // Ignore non-JSON control messages.
      }
    });

    ws.addEventListener("close", () => {
      if (ws !== socket || disposed) return;
      setStatus(t("term.disconnected"), false, true);
    });

    ws.addEventListener("error", () => {
      if (ws !== socket || disposed) return;
      setStatus(t("term.disconnected"), false, true);
    });
  }

  reconnectBtn?.addEventListener("click", connect);

  const cleanup = () => {
    if (disposed) return;
    disposed = true;
    resizeObserver.disconnect();
    inputDisposable.dispose();
    if (socket && (socket.readyState === window.WebSocket.OPEN || socket.readyState === window.WebSocket.CONNECTING)) {
      socket.close(1000, "page closed");
    }
    terminal.dispose();
  };
  activeTerminalCleanup = cleanup;

  connect();
}

// --- 页面渲染：开源许可证 ---------------------------------------------------

function renderLicensesView() {
  clearTimers();
  cleanupTerminal();
  setAuthScreen(false);
  renderNav();

  viewEl.innerHTML = `
    <section class="page-shell">
      <div class="page-heading">
        <div>
          <h1>${escapeHtml(t("lic.title"))}</h1>
          <p>${escapeHtml(t("lic.note"))}</p>
        </div>
      </div>
      <div class="zt-license-list">
        <div class="zt-license-item">
          <div class="zt-license-copy">
            <strong>${escapeHtml(t("lic.app"))}</strong>
            <span class="muted">${escapeHtml(t("lic.appLicense"))}</span>
          </div>
        </div>
        <div class="zt-license-item">
          <div class="zt-license-copy">
            <strong>${escapeHtml(t("lic.xterm"))}</strong>
            <span class="muted">${escapeHtml(t("lic.xtermPurpose"))} · ${escapeHtml(t("lic.xtermLicense"))}</span>
          </div>
          <button class="button" type="button" data-license-file="./licenses/xterm-MIT.txt" data-license-title="${escapeHtml(t("lic.xtermDialogTitle"))}">${escapeHtml(t("lic.view"))}</button>
        </div>
        <div class="zt-license-item">
          <div class="zt-license-copy">
            <strong>${escapeHtml(t("lic.purelxc"))}</strong>
            <span class="muted">${escapeHtml(t("lic.purelxcPurpose"))} · ${escapeHtml(t("lic.purelxcLicense"))}</span>
          </div>
          <button class="button" type="button" data-license-file="./licenses/purelxc-MPL-2.0.txt" data-license-title="${escapeHtml(t("lic.purelxcDialogTitle"))}">${escapeHtml(t("lic.view"))}</button>
        </div>
      </div>
    </section>
  `;

  viewEl.querySelectorAll("[data-license-file]").forEach((btn) => {
    btn.addEventListener("click", () => openLicenseDialog(btn.dataset.licenseTitle, btn.dataset.licenseFile));
  });
}

async function openLicenseDialog(title, url) {
  let content = "";
  try {
    const res = await fetch(url);
    content = res.ok ? await res.text() : t("err.not_found");
  } catch (_) {
    content = t("err.network");
  }
  dialogRegionEl.innerHTML = `
    <div class="zt-dialog-backdrop" role="dialog" aria-modal="true" aria-label="${escapeHtml(title)}">
      <div class="zt-dialog">
        <div class="zt-card-head">
          <h2 style="margin:0;">${escapeHtml(title)}</h2>
          <button class="button" type="button" data-dialog-close>${escapeHtml(t("common.close"))}</button>
        </div>
        <pre>${escapeHtml(content)}</pre>
      </div>
    </div>
  `;
  const close = () => {
    dialogRegionEl.innerHTML = "";
  };
  dialogRegionEl.querySelector("[data-dialog-close]")?.addEventListener("click", close);
  dialogRegionEl.querySelector(".zt-dialog-backdrop")?.addEventListener("click", (e) => {
    if (e.target === e.currentTarget) close();
  });
}

// --- 路由调度 ---------------------------------------------------------------

async function renderRoute() {
  closeDrawer();
  const route = getRoute();
  if (route.name !== "terminal") {
    cleanupTerminal();
  }

  if (route.name === "licenses") {
    renderChrome();
    renderLicensesView();
    return;
  }

  if (route.name === "pair") {
    renderChrome();
    renderPairing();
    return;
  }

  const ok = await refreshData({ silent: true });
  renderChrome();

  if (!ok) {
    navigate("#/pair");
    return;
  }

  if (route.name === "terminal") {
    await renderTerminalView(route.sessionId);
    return;
  }

  if (route.name === "sessions") {
    renderSessionsView();
    return;
  }

  if (!state.perms.envRead && state.perms.sessionRead) {
    navigate("#/sessions");
    return;
  }
  renderEnvironmentsView();
}

// --- 启动 -------------------------------------------------------------------

initI18n();
renderChrome();

menuToggleEl?.addEventListener("click", toggleDrawer);
backdropEl?.addEventListener("click", closeDrawer);
window.addEventListener("hashchange", renderRoute);

renderRoute();
