// Page scaffolding and the environment/session presentation helpers that
// mirror environment/ui/EnvironmentIdentity.kt and EnvironmentHome.kt, so the
// web rows read exactly like the phone's.

import { h, appIcon, badge, centeredList, groupHeading, sectionHeading, actionRow, textButton, emptyPanel, unreadableNotice } from "../ui.js";
import { t, tp, relativeTime, durationText, facts, onNowTick } from "../i18n.js";
import { store, onInvalidate } from "../store.js";
import { onPageLeave } from "../lifecycle.js";
import { can, supports } from "../backend.js";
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
  const pair = RUNTIME_LABELS[runtime];
  // An unknown runtime is a contract mismatch with the app, not something to show as PRoot.
  if (!pair) throw new Error(`unknown runtime: ${runtime}`);
  return t(short ? pair[1] : pair[0]);
}

// Where a runtime is picked the phone drops the privilege in parentheses, since the
// support line under each option already says whether it needs root.
const RUNTIME_CHOICE_LABELS = {
  proot: "runtime_proot_choice", "chroot-ng": "runtime_chroot_ng_choice", chroot: "runtime_chroot_choice",
};
const RUNTIME_BODIES = {
  proot: "runtime_proot_body", "chroot-ng": "runtime_chroot_ng_body", chroot: "runtime_chroot_body",
};
const SUPPORT_TEXT = {
  checking: ["runtime_checking", "runtime_root_checking"],
  // Authorization can only be requested on the phone, so unasked reads as not yet granted.
  unasked: [null, "runtime_root_refused"],
  root_refused: [null, "runtime_root_refused"],
  root_failed: [null, "runtime_root_failed"],
  not_rooted: [null, "runtime_root_missing"],
  device_unsupported: ["runtime_no_root_device_unsupported", "runtime_root_device_unsupported"],
  environment_unsupported: ["runtime_no_root_environment_unsupported", "runtime_root_environment_unsupported"],
};

/** One runtime option of the create page, drawn as the phone's RuntimeChoice row. */
export function runtimeChoice(option) {
  if (option.runtime === "plugin") {
    return { label: option.name, supporting: t("runtime_plugin_provided", option.pluginName), available: true };
  }
  const needsRoot = option.runtime === "chroot";
  let support;
  if (option.support === "supported") support = t(needsRoot ? "runtime_root" : "runtime_no_root");
  else if (option.support === "grant_required") support = t("runtime_root_grant_in_manager", option.managerName ?? "");
  else {
    const key = SUPPORT_TEXT[option.support]?.[needsRoot ? 1 : 0];
    if (!key) throw new Error(`unknown runtime support: ${option.runtime} ${option.support}`);
    support = t(key);
  }
  return {
    label: t(RUNTIME_CHOICE_LABELS[option.runtime]),
    supporting: `${support}\n${t(RUNTIME_BODIES[option.runtime])}`,
    tag: option.runtime === "chroot-ng" ? t("runtime_experimental") : null,
    // Root can only be granted on the phone itself, so from here only a supported runtime is picked.
    available: option.support === "supported",
  };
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
    // As on the phone: a busy state (starting, installing) spins in amber; the others are dots.
    label ? h("span", { class: tone === "warn" ? "zt-spinner zt-state-spinner" : `zt-dot is-${tone}` }) : null,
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
/**
 * Whether this user may take an environment's main action (home row and detail page):
 * opening a session needs session rights, continuing an install needs manage, starting
 * or retrying needs operate.
 */
export function environmentActionAllowed(env) {
  const b = store.backend;
  if (env.install?.state === "failed" || (env.install && env.install.state !== "installing")) {
    return can(b, "environments", "manage") && supports(b, "environments/install");
  }
  if (env.status === "running" || env.status === "ready") {
    return can(b, "sessions", "operate") && supports(b, "sessions/open");
  }
  return can(b, "environments", "operate") && supports(b, "environments/start");
}

export function environmentAction(env, hasSession, onClick, { disabled = false } = {}) {
  // The caller passes no handler when this user may not take the row's action.
  if (!onClick) return null;
  const install = env.install;
  if (install?.state === "installing" || env.status === "starting") return null;
  // Same label and icon pairs as the phone's rowAction: retry carries no icon.
  let label;
  let iconName = null;
  if (install?.state === "failed") label = t("retry");
  else if (install?.state === "interrupted" || install != null) {
    label = t("continue_install");
    iconName = "ic_cloud_download";
  } else if (env.status === "running" || env.status === "ready") {
    label = hasSession ? t("resume_session") : t("start");
    iconName = hasSession ? "ic_terminal" : "ic_play";
  } else if (env.status === "stopped") {
    label = t("start");
    iconName = "ic_play";
  } else if (env.status === "failed") label = t("retry");
  else return null;
  const btn = textButton(label, onClick, { tone: "primary", disabled, iconName });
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
    dataset: { env: String(env.id) },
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
  row.append(body);

  if (selected === null) {
    row.addEventListener("click", onDetails);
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
        ? (onConnect
          ? h("button", { class: "zt-text-button zt-row-action", type: "button", disabled: connecting }, connecting ? h("span", { class: "zt-spinner" }) : t("connect"))
          : null)
        : mark));
  const connectBtn = row.querySelector(".zt-row-action");
  if (connectBtn && selected === null) connectBtn.addEventListener("click", (e) => { e.stopPropagation(); onConnect?.(); });
  if (selected === null) {
    if (onEdit) row.addEventListener("click", onEdit);
    else { row.removeAttribute("role"); row.removeAttribute("tabindex"); }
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

/**
 * Renders a page with loading → content/error handling, into #view or the given
 * container (the detail pane of the split view). While the page is shown, a server push
 * for any domain renders it again in place, keeping the scroll position, so what the
 * person sees follows the phone without a reload. Resolves once the first content is in.
 */
export function mountPage(render, { into = null, stillHere = null } = {}) {
  const view = into ?? document.getElementById("view");
  // A page that finishes loading after the person moved on must not paint over the
  // page they went to: only the route that started this load may show its result.
  const route = location.hash;
  const current = stillHere ?? (() => location.hash === route && view.isConnected);
  const scroller = into ?? view;
  view.replaceChildren(h("div", { class: "zt-page is-loading" }, h("span", { class: "zt-spinner is-large" })));
  let refreshing = false;
  const refresh = () => {
    if (!current() || refreshing) return;
    refreshing = true;
    const top = scroller.scrollTop;
    Promise.resolve()
      .then(render)
      .then((node) => {
        if (!current()) return;
        view.replaceChildren(node ?? h("div"));
        scroller.scrollTop = top;
      })
      .catch((error) => console.error(error))
      .finally(() => { refreshing = false; });
  };
  // Every domain a page can show; the AI transcript refreshes only its own panel.
  const off = onInvalidate(["environments", "sessions", "plugins", "settings", "sync", "profiles", "ssh", "access", "all"], refresh);
  onPageLeave(off);
  return Promise.resolve()
    .then(render)
    .then((node) => {
      if (!current()) return;
      view.replaceChildren(node ?? h("div"));
      scroller.scrollTop = 0;
    })
    .catch((error) => {
      console.error(error);
      if (!current()) return;
      view.replaceChildren(errorView(error, () => mountPage(render, { into, stillHere })));
    });
}

export function errorView(error, onRetry) {
  return centeredList([
    emptyPanel({
      iconName: "ic_info",
      title: t("web_error_title"),
      // Transport failures and the pages' own refusals (a plugin that is not there) carry a
      // kind and a sentence written for people; any other thrown error is a bug whose text
      // means nothing to them.
      message: (error?.kind || !(error instanceof Error)) && error?.message ? error.message : t("err_generic"),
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

/**
 * For data a page can still open without (a side list, a catalog): log the failure and
 * fall back, so a broken call is never silently read as "there is nothing".
 */
export function loggedFallback(fallback) {
  return (error) => {
    console.error(error);
    return fallback;
  };
}
