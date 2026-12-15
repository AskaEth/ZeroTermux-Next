// Sessions destination — mirrors app/SessionsTab.kt: AI sessions first (they
// are the way back to a live conversation), then local sessions by last use,
// then SSH sessions. Rows close in place after the same confirmation the
// terminal page asks; long-press/right-click starts the shared selection whose
// one action closes every selected session.

import {
  h, appIcon, centeredList, groupHeading, textButton, confirmDialog, toast,
} from "../ui.js";
import { t, tp, relativeTime, facts } from "../i18n.js";
import { store } from "../store.js";
import { can, supports } from "../backend.js";
import { navigate } from "../router.js";
import { setTopbarTitle, setTopbarActions, renderShell } from "../shell.js";
import {
  mountPage, emptyView, distributionIcon, sshHostIcon, sshEndpoint,
  loggedFallback,
} from "./common.js";

const backend = () => store.backend;

let selection = null; // Set<"env:key"|"ssh:key"> | null
let unsubscribe = null;

function selKey(s) {
  return `${s.kind === "ssh" ? "ssh" : "env"}:${s.key}`;
}

function toggle(key) {
  if (!selection) selection = new Set();
  if (selection.has(key)) selection.delete(key); else selection.add(key);
  if (selection.size === 0) selection = null;
  render();
}

function wire() {
  unsubscribe?.();
  unsubscribe = null;
}

export function sessionsPage() {
  return mountPage(async () => {
    wire();
    const b = backend();
    const [sessions, envs, hosts] = await Promise.all([
      can(b, "sessions") ? b.listSessions() : Promise.resolve([]),
      can(b, "environments") ? b.listEnvironments().catch(loggedFallback([])) : Promise.resolve([]),
      can(b, "ssh") ? b.listSshHosts().catch(loggedFallback([])) : Promise.resolve([]),
    ]);
    // AI sessions: the phone partitions by chat state; the web asks the same
    // question through aiChatHistory when the transport offers it.
    let aiKeys = new Set();
    if (supports(b, "ai/chat")) {
      const checks = await Promise.all(sessions
        .filter((s) => s.kind === "environment")
        .map(async (s) => {
          try {
            const chat = await b.aiChatHistory(s.key);
            return chat?.entries?.length ? s.key : null;
          } catch (_) {
            return null;
          }
        }));
      aiKeys = new Set(checks.filter(Boolean));
    } else {
      aiKeys = new Set(sessions.filter((s) => s.connection === "ai").map((s) => s.key));
    }
    const local = sessions
      .filter((s) => s.kind === "environment")
      .sort((a, b2) => (b2.lastActiveAt ?? 0) - (a.lastActiveAt ?? 0));
    const sshSessions = sessions.filter((s) => s.kind === "ssh");
    const envById = new Map(envs.map((e) => [e.id, e]));
    const hostById = new Map(hosts.map((host) => [host.id, host]));
    return view({ local, sshSessions, aiKeys, envById, hostById });
  });
}

function view({ local, sshSessions, aiKeys, envById, hostById }) {
  const now = Date.now();
  const selecting = selection != null;

  if (local.length === 0 && sshSessions.length === 0) {
    setTopbarTitle(null);
    setTopbarActions(null);
    renderShell();
    return h("div", { class: "zt-page" }, emptyView({
      iconName: "ic_terminal",
      title: t("no_sessions"),
      message: t("no_sessions_body"),
      action: textButton(t("back_to_environments"), () => navigate("/environments"), { tone: "primary" }),
    }));
  }

  const aiGroup = local.filter((s) => aiKeys.has(s.key));
  const plainGroup = local.filter((s) => !aiKeys.has(s.key));
  const children = [];

  const localRow = (s) => {
    const env = envById.get(s.environmentId);
    if (!env) return null;
    const key = selKey(s);
    const selected = selecting ? selection.has(key) : null;
    const name = facts(env.name, t("session_number", s.number));
    const row = h("div", {
      class: `zt-session-row ${selected === true ? "is-selected" : ""}`,
      role: "button", tabindex: 0,
    });
    const mark = h("span", { class: "zt-select-space" });
    if (selected !== null) {
      mark.className = `zt-select ${selected ? "is-checked" : ""}`;
      mark.setAttribute("role", "checkbox");
      mark.setAttribute("aria-checked", String(selected));
    }
    row.append(
      distributionIcon(env.distribution, { size: 40 }),
      h("div", { class: "zt-env-row-main" },
        h("div", { class: "zt-env-row-name", text: name }),
        aiKeys.has(s.key) ? aiLine(s) : null,
        h("div", { class: "zt-env-row-meta zt-mono", text: s.directory ?? "" }),
        s.lastCommand ? h("div", { class: "zt-env-row-meta zt-mono", text: `$ ${s.lastCommand}` }) : null,
        h("div", { class: "zt-env-row-meta", text: relativeTime(s.lastActiveAt ?? s.openedAt, now) })),
      h("div", { class: "zt-env-row-trail" },
        selected === null ? closeButton(s) : mark));
    bindRow(row, key, selected, () => navigate(`/terminal/${encodeURIComponent(s.key)}`));
    return h("div", { class: "zt-session-row-wrap" }, row);
  };

  const groups = [
    [t("ai_sessions"), aiGroup],
    [t("local_sessions"), plainGroup],
  ];
  for (const [heading, group] of groups) {
    if (!group.length) continue;
    children.push(groupHeading(heading));
    children.push(h("div", { class: "zt-row-group" }, group.map(localRow).filter(Boolean)));
  }

  if (sshSessions.length) {
    children.push(groupHeading(t("my_ssh_sessions")));
    const sshGroup = h("div", { class: "zt-row-group" });
    children.push(sshGroup);
    for (const s of sshSessions) {
      const host = hostById.get(s.sshHostId);
      if (!host) continue;
      const key = selKey(s);
      const selected = selecting ? selection.has(key) : null;
      const name = facts(host.name || sshEndpoint(host), t("session_number", s.number));
      const row = h("div", {
        class: `zt-session-row zt-ssh-session ${selected === true ? "is-selected" : ""}`,
        role: "button", tabindex: 0,
      });
      const mark = h("span", { class: "zt-select-space" });
      if (selected !== null) {
        mark.className = `zt-select ${selected ? "is-checked" : ""}`;
        mark.setAttribute("role", "checkbox");
        mark.setAttribute("aria-checked", String(selected));
      }
      row.append(
        sshHostIcon(host, { size: 40 }),
        h("div", { class: "zt-env-row-main" },
          h("div", { class: "zt-env-row-name", text: name }),
          h("div", { class: "zt-env-row-meta zt-mono", text: sshEndpoint(host) }),
          h("div", { class: "zt-env-row-meta", text: relativeTime(s.lastActiveAt ?? s.openedAt, now) })),
        h("div", { class: "zt-env-row-trail" },
          selected === null ? closeButton(s) : mark));
      bindRow(row, key, selected, () => navigate(`/terminal/${encodeURIComponent(s.key)}`));
      sshGroup.append(h("div", { class: "zt-session-row-wrap" }, row));
    }
  }

  // Top bar and batch bar mirror the phone: count as title while selecting.
  if (selecting) {
    const count = selection.size;
    setTopbarTitle(tp("selection_count", count, count));
    setTopbarActions(textButton(t("exit_selection"), () => { selection = null; render(); }, { tone: "muted" }));
  } else {
    setTopbarTitle(null);
    setTopbarActions(null);
  }
  renderShell();

  const page = h("div", { class: "zt-page zt-sessions" }, centeredList(children));
  if (selecting) {
    page.append(batchBar());
  }
  return page;
}

function aiLine(s) {
  // The sessions page cannot see live chat status cheaply; the mock's chat state
  // is reflected through aiChatHistory on open. Show the generic AI mark.
  return h("div", { class: "zt-env-row-meta zt-ai-line" },
    appIcon("ic_ai", "zt-icon is-small"),
    h("span", { text: s.connection === "ai" ? t("ai_session_idle") : t("ai_sessions") }));
}

/** Closing a session needs operate rights on sessions and the transport's sessions/close. */
function canClose() {
  return can(backend(), "sessions", "operate") && supports(backend(), "sessions/close");
}

function bindRow(row, key, selected, onOpen) {
  if (selected === null) {
    row.addEventListener("click", onOpen);
    if (canClose()) {
      row.addEventListener("contextmenu", (e) => { e.preventDefault(); toggle(key); });
      let timer = null;
      row.addEventListener("pointerdown", () => { timer = setTimeout(() => toggle(key), 550); });
      ["pointerup", "pointerleave", "pointercancel"].forEach((ev) =>
        row.addEventListener(ev, () => clearTimeout(timer)));
    }
  } else {
    row.addEventListener("click", () => toggle(key));
  }
}

function closeButton(s) {
  if (!canClose()) return h("span", { class: "zt-select-space" });
  const btn = h("button", {
    class: "icon-button zt-row-close", type: "button",
    attrs: { "aria-label": t("close_session") },
  }, appIcon("ic_close"));
  btn.addEventListener("click", async (e) => {
    e.stopPropagation();
    await requestClose(s);
  });
  return btn;
}

async function requestClose(s) {
  const running = s.runningProgram;
  const aiActive = supports(backend(), "ai/chat") && s.kind === "environment"
    ? await backend().aiChatHistory(s.key).then((c) => c?.status === "awaiting" || c?.status === "thinking").catch(() => false)
    : false;
  const number = t("session_number", s.number);
  const confirmed = await confirmDialog({
    title: t("close_session_confirm", number),
    body: aiActive ? t("ai_close_session_body") : running ? t("close_session_running", running) : null,
    confirmLabel: t("close_session"),
    danger: true,
  });
  if (!confirmed) return;
  try {
    await backend().closeSession(s.key);
    render();
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
  }
}

function batchBar() {
  const keys = [...selection];
  const bar = h("div", { class: "zt-batch-bar" },
    h("span", { class: "zt-batch-count", text: tp("selection_count", keys.length, keys.length) }),
    h("div", { class: "zt-batch-actions" },
      textButton(t("close"), closeSelected, { tone: "danger", iconName: "ic_close" })));
  return bar;
}

async function closeSelected() {
  const keys = [...selection];
  selection = null;
  try {
    for (const key of keys) {
      await backend().closeSession(key.slice(key.indexOf(":") + 1));
    }
    render();
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
    render();
  }
}

export const sessionsRoute = {
  title: () => t("sessions"),
  parent: null,
  render: sessionsPage,
};
