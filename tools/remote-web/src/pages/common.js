// Page scaffolding and the environment/session presentation helpers that
// mirror environment/ui/EnvironmentIdentity.kt and EnvironmentHome.kt, so the
// web rows read exactly like the phone's.

import { h, appIcon, badge, centeredList, groupHeading, sectionHeading, actionRow, textButton, emptyPanel, unreadableNotice } from "../ui.js";
import { t, tp, relativeTime, durationText, facts, onNowTick } from "../i18n.js";
import { store } from "../store.js";
import { can } from "../backend.js";
import { navigate } from "../router.js";

export { t, tp, relativeTime, durationText, facts, onNowTick, navigate, store, can };

// Distribution accent colors, same values as Distribution.accent().
const ACCENTS = {
  debian: "#C70036", ubuntu: "#E95420", alpine: "#0D7FB0", kali: "#367BF0",
  arch: "#1793D1", fedora: "#51A2DA", rocky: "#10B981", opensuse: "#73BA25",
  openeuler: "#002FA7", void: "#478061",
};

const DIST_ICON = {
  debian: "logo_debian", ubuntu: "logo_ubuntu", alpine: "logo_alpine",
  kali: "logo_kali", arch: "logo_arch", fedora: "logo_fedora",
  rocky: "logo_rocky", opensuse: "logo_opensuse", openeuler: "logo_openeuler",
  void: "logo_void",
};

function distributionId(raw) {
  return String(raw ?? "").toLowerCase().replace(/[^a-z]/g, "");
}

/** DistributionIcon: logo in a white circle with accent ring, or tinted glyph. */
export function distributionIcon(distribution, { size = 40 } = {}) {
  const id = distributionId(distribution);
  const logo = DIST_ICON[id];
  const accent = ACCENTS[id] ?? "var(--primary)";
  const wrap = h("span", {
    class: "zt-dist-icon",
    style: { width: `${size}px`, height: `${size}px` },
  });
  if (logo) {
    wrap.classList.add("has-logo");
    wrap.style.borderColor = `color-mix(in srgb, ${accent} 55%, transparent)`;
    wrap.append(appIcon(logo, "zt-dist-logo"));
  } else {
    wrap.classList.add("is-glyph");
    wrap.style.background = `color-mix(in srgb, ${accent} 16%, transparent)`;
    wrap.append(appIcon(id === "termux" ? "ic_terminal" : "ic_layers", "zt-dist-glyph"));
    wrap.style.color = accent;
  }
  return wrap;
}

/** SshHostIcon: distribution logo when the host reported its system, else server glyph. */
export function sshHostIcon(host, { size = 40 } = {}) {
  const dist = host.systemDistribution ?? host.systemPrettyName;
  const id = distributionId(dist);
  if (DIST_ICON[id]) return distributionIcon(id, { size });
  const wrap = h("span", {
    class: "zt-dist-icon is-glyph zt-ssh-icon",
    style: { width: `${size}px`, height: `${size}px` },
  });
  wrap.append(appIcon("ic_server"));
  return wrap;
}

const RUNTIME_LABELS = {
  avf: ["runtime_avf", "runtime_avf_short"],
  proot: ["runtime_proot", "runtime_proot_short"],
  "chroot-ng": ["runtime_chroot_ng", "runtime_chroot_ng_short"],
  chroot: ["runtime_chroot", "runtime_chroot_short"],
  termux: ["runtime_termux", "runtime_termux"],
  plugin: ["runtime_plugin", "runtime_plugin_short"],
};

export function runtimeLabel(runtime, { short = false, pluginName } = {}) {
  if (runtime === "plugin" && pluginName) return pluginName;
  const pair = RUNTIME_LABELS[runtime] ?? RUNTIME_LABELS.proot;
  return t(short ? pair[1] : pair[0]);
}

const DISTRO_KEYS = {
  debian: "distro_debian", ubuntu: "distro_ubuntu", alpine: "distro_alpine",
  kali: "distro_kali", arch: "distro_arch", fedora: "distro_fedora",
  rocky: "distro_rocky", opensuse: "distro_opensuse", openeuler: "distro_openeuler",
  void: "distro_void", termux: "native_environment", other: "distro_other",
};

/** The distribution's display name, resolved like Distribution.label. */
export function distributionLabel(distribution) {
  const id = distributionId(distribution);
  const key = DISTRO_KEYS[id];
  if (!key) return String(distribution ?? "");
  const value = t(key);
  return value === key ? String(distribution ?? "") : value;
}

/** EnvironmentMetadata: "runtime · storage" (+ distribution for named envs, non-compact). */
export function environmentMetadata(env, { compact = true } = {}) {
  const method = runtimeLabel(env.runtime, { pluginName: env.runtimeName });
  const distribution = distributionLabel(env.distribution);
  const named = env.customName != null && env.name !== distribution;
  const parts = compact || !named ? [method, env.storage] : [distribution, method, env.storage];
  return facts(...parts.filter(Boolean));
}

/** EnvironmentState: dot + label + detail, only for states needing attention. */
export function environmentState(env, sessions, now = Date.now()) {
  const install = env.install;
  const installing = install?.state === "installing";
  const installFailed = install?.state === "failed";
  const status = env.status;
  const label = installing ? t("installing")
    : installFailed ? t("install_failed_title")
    : status === "running" ? t("running")
    : status === "starting" ? t("starting")
    : status === "failed" ? t("start_failed")
    : null;
  const detail = activitySummary(env, sessions?.length ?? env.sessionCount ?? 0, now);
  if (!label && !detail) return null;
  const tone = installFailed || status === "failed" ? "bad"
    : installing || status === "starting" ? "warn"
    : status === "running" ? "ok" : "neutral";
  return h("div", { class: "zt-env-state" },
    label ? h("span", { class: `zt-dot is-${tone}` }) : null,
    h("span", { class: "zt-env-state-text", text: facts(label, detail) }));
}

/** activitySummary(): session count · uptime, or last-used / not-used-yet. */
export function activitySummary(env, sessionCount, now = Date.now()) {
  if (env.status === "running" || env.status === "ready") {
    const parts = [];
    if (sessionCount > 0) parts.push(tp("session_count", sessionCount, sessionCount));
    if (env.startedAt) parts.push(t("running_for", durationText(now - env.startedAt)));
    const joined = facts(...parts);
    if (joined) return joined;
    return env.lastUsedAt ? t("last_used", relativeTime(env.lastUsedAt, now)) : null;
  }
  if (env.status === "stopped") {
    return env.lastUsedAt ? t("last_used", relativeTime(env.lastUsedAt, now)) : t("not_used_yet");
  }
  return null;
}

/** EnvironmentAction: the row's trailing button — start/resume/retry/continue-install. */
export function environmentAction(env, hasSession, onClick, { disabled = false } = {}) {
  const install = env.install;
  if (install?.state === "installing" || env.status === "starting") return null;
  let label;
  if (install?.state === "failed") label = t("retry");
  else if (install?.state === "interrupted" || install != null) label = t("continue_install");
  else if (env.status === "running" || env.status === "ready") {
    label = hasSession ? t("resume_session") : t("start");
  } else if (env.status === "stopped") label = t("start");
  else if (env.status === "failed") label = t("retry");
  else return null;
  const btn = textButton(label, onClick, { tone: "primary", disabled });
  btn.classList.add("zt-row-action");
  return btn;
}

/**
 * failureMessage(): the human sentence for env.failure, never an internal id.
 * The wire carries RemoteFailureKind names ("InstallNoNetwork") or, from the
 * ops layer, snake-case kinds; both map onto the phone's failure_* strings.
 * A plugin script's own message passes through when the backend sends one.
 */
const FAILURE_KEYS = {
  runtimecheck: "failure_plugin_script",
  installnonetwork: "failure_install_no_network",
  installdownload: "failure_install_download",
  installverify: "failure_install_verify",
  installspace: "failure_install_space",
  installfiles: "failure_install_files",
  pluginunavailable: "failure_plugin_unavailable",
  pluginscript: "failure_plugin_script",
  storage: "failure_storage",
  deletesessions: "failure_delete_sessions",
  deletemounts: "failure_delete_mounts",
  deletefiles: "failure_delete_files",
};

export function failureMessage(env) {
  const kind = env.failure;
  if (!kind) return t("start_failed");
  const normalized = String(kind).toLowerCase().replace(/[^a-z]/g, "");
  const key = FAILURE_KEYS[normalized];
  if (key) return t(key);
  // A plugin script's own error is free text; anything else stays generic so an
  // internal identifier never reaches the page.
  return String(kind).includes(" ") ? String(kind) : t("start_failed");
}

/**
 * EnvironmentRow: icon + name + metadata + state + trailing action, grouped in a
 * rounded surface like the phone's Surface(shape=20.dp) list.
 */
export function environmentRow(env, { sessions = 0, now = Date.now(), selected = null, onSelect, onDetails, onPrimary, busy = null, first = false, last = false, stacked = false } = {}) {
  const selectable = env.canDelete !== false && busy == null;
  const row = h("div", {
    class: `zt-env-row ${first ? "is-first" : ""} ${last ? "is-last" : ""} ${selected === true ? "is-selected" : ""} ${busy ? "is-busy" : ""}`,
    role: "button",
    tabindex: 0,
    attrs: { "aria-label": env.name },
  });

  const mark = h("span", { class: "zt-select-space" });
  if (selected !== null) {
    mark.className = `zt-select ${selected ? "is-checked" : ""}`;
    mark.setAttribute("role", "checkbox");
    mark.setAttribute("aria-checked", String(selected));
  }

  const body = h("div", { class: "zt-env-row-body" },
    distributionIcon(env.distribution),
    h("div", { class: "zt-env-row-main" },
      h("div", { class: "zt-env-row-name", text: env.name }),
      h("div", { class: "zt-env-row-meta", text: environmentMetadata(env) }),
      busy
        ? h("div", { class: "zt-env-busy" }, h("span", { class: "zt-spinner" }), h("span", { text: t(busy === "deleting" ? "deleting_environment" : "cloning_environment") }))
        : environmentState(env, sessions, now)),
    h("div", { class: "zt-env-row-trail" },
      stacked || selected !== null ? null : environmentAction(env, sessions > 0, onPrimary),
      mark));

  if (selected === null) {
    row.addEventListener("click", onDetails);
    row.addEventListener("keydown", (e) => {
      if (e.key === "Enter") onDetails?.(e);
    });
    if (selectable && onSelect) {
      row.addEventListener("contextmenu", (e) => { e.preventDefault(); onSelect(); });
      let timer = null;
      row.addEventListener("pointerdown", () => { timer = setTimeout(() => onSelect(), 550); });
      ["pointerup", "pointerleave", "pointercancel"].forEach((ev) =>
        row.addEventListener(ev, () => clearTimeout(timer)));
    }
  } else if (selectable) {
    row.addEventListener("click", onSelect);
  }

  const wrap = h("div", { class: "zt-env-row-wrap" }, row);
  if (env.status === "failed" && !busy) {
    wrap.append(h("div", { class: "zt-env-row-failure" },
      h("span", { class: "zt-env-failure-text", text: failureMessage(env) }),
      textButton(t("problem_report_entry"), () => navigate(`/settings/report?env=${env.id}`), { tone: "muted" })));
  }
  if (stacked && !busy && env.status !== "starting" && selected === null) {
    const action = environmentAction(env, sessions > 0, onPrimary);
    if (action) wrap.append(h("div", { class: "zt-env-row-stacked-action" }, action));
  }
  return wrap;
}

/** SshHostRow: same layout as an environment row; body edits, trailing connects. */
export function sshHostRow(host, { now = Date.now(), connecting = false, selected = null, onSelect, onEdit, onConnect, first = false, last = false } = {}) {
  const endpoint = host.port === 22 || !host.port
    ? `${host.username}@${host.address}`
    : `${host.username}@${host.address.includes(":") && !host.address.startsWith("[") ? `[${host.address}]` : host.address}:${host.port}`;
  const row = h("div", {
    class: `zt-env-row zt-ssh-row ${first ? "is-first" : ""} ${last ? "is-last" : ""} ${selected === true ? "is-selected" : ""}`,
    role: "button",
    tabindex: 0,
  });
  const mark = h("span", { class: "zt-select-space" });
  if (selected !== null) {
    mark.className = `zt-select ${selected ? "is-checked" : ""}`;
    mark.setAttribute("role", "checkbox");
    mark.setAttribute("aria-checked", String(selected));
  }
  row.append(
    sshHostIcon(host),
    h("div", { class: "zt-env-row-main" },
      h("div", { class: "zt-env-row-name", text: host.name || endpoint }),
      h("div", { class: "zt-env-row-meta zt-mono", text: endpoint }),
      host.systemPrettyName ? h("div", { class: "zt-env-row-meta", text: host.systemPrettyName }) : null,
      h("div", { class: "zt-env-row-meta", text: host.lastConnectedAt ? t("last_connected", relativeTime(host.lastConnectedAt, now)) : t("not_connected_yet") })),
    h("div", { class: "zt-env-row-trail" },
      selected === null
        ? h("button", { class: "zt-text-button zt-row-action", type: "button", disabled: connecting }, connecting ? h("span", { class: "zt-spinner" }) : t("connect"))
        : mark));
  const connectBtn = row.querySelector(".zt-row-action");
  if (connectBtn && selected === null) connectBtn.addEventListener("click", (e) => { e.stopPropagation(); onConnect?.(); });
  if (selected === null) {
    row.addEventListener("click", onEdit);
    if (onSelect) {
      row.addEventListener("contextmenu", (e) => { e.preventDefault(); onSelect(); });
      let timer = null;
      row.addEventListener("pointerdown", () => { timer = setTimeout(onSelect, 550); });
      ["pointerup", "pointerleave", "pointercancel"].forEach((ev) => row.addEventListener(ev, () => clearTimeout(timer)));
    }
  } else {
    row.addEventListener("click", onSelect);
  }
  return h("div", { class: "zt-env-row-wrap" }, row);
}

/** endpoint() for an SSH host — shared with the connect page. */
export function sshEndpoint(host) {
  if (host.port === 22 || !host.port) return `${host.username}@${host.address}`;
  const address = host.address.includes(":") && !host.address.startsWith("[") ? `[${host.address}]` : host.address;
  return `${host.username}@${address}:${host.port}`;
}

// --- page scaffolding ---------------------------------------------------------

/** Renders a page into #view with loading → content/error handling. */
export function mountPage(render) {
  const view = document.getElementById("view");
  view.replaceChildren(h("div", { class: "zt-page is-loading" }, h("span", { class: "zt-spinner is-large" })));
  Promise.resolve()
    .then(render)
    .then((node) => {
      view.replaceChildren(node ?? h("div"));
      view.scrollTop = 0;
    })
    .catch((error) => {
      console.error(error);
      view.replaceChildren(errorView(error, () => mountPage(render)));
    });
}

export function errorView(error, onRetry) {
  return centeredList([
    emptyPanel({
      iconName: "ic_info",
      title: t("web_error_title"),
      message: error?.message || t("err_generic"),
      action: onRetry ? textButton(t("retry"), onRetry, { tone: "primary" }) : null,
    }),
  ], "zt-page");
}

export function loadingView() {
  return h("div", { class: "zt-page is-loading" }, h("span", { class: "zt-spinner is-large" }));
}

export function emptyView({ iconName, title, message, action }) {
  return centeredList([emptyPanel({ iconName, title, message, action })], "zt-page");
}

export { centeredList, groupHeading, sectionHeading, actionRow, textButton, emptyPanel, unreadableNotice, badge, appIcon, h };
