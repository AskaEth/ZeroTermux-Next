// Home = the phone's Environments destination (EnvironmentHome.kt): continue
// row, first-run card, environment rows, SSH host rows, the topbar add button
// and the unified multi-select batch bar (environments and SSH hosts share one
// selection, like selectedIds + selectedHostIds on the phone).

import {
  h, appIcon, centeredList, groupHeading, actionRow, textButton,
  dialog, confirmDialog, toast, sectionHeading, field, textInput,
  segmented, choiceRow,
} from "../ui.js";
import { t, tp, facts, relativeTime, formatBytes } from "../i18n.js";
import { store } from "../store.js";
import { can, supports } from "../backend.js";
import { navigate } from "../router.js";
import { setTopbarActions, setTopbarTitle, renderShell } from "../shell.js";
import {
  mountPage, emptyView, environmentRow, sshHostRow, distributionIcon,
  loggedFallback, environmentActionAllowed,
} from "./common.js";
import { detailInto } from "./env-detail.js";
import { calm, transition, named } from "../motion.js";

const backend = () => store.backend;

// One selection for both lists, as on the phone: {envs:Set, hosts:Set} | null.
let selection = null;
let visibleEnvs = [];
let visibleHosts = [];

function toggle(kind, id) {
  const key = String(id);
  if (!selection) selection = { envs: new Set(), hosts: new Set() };
  const set = kind === "env" ? selection.envs : selection.hosts;
  if (set.has(key)) set.delete(key); else set.add(key);
  if (selection.envs.size + selection.hosts.size === 0) selection = null;
  render();
}

function exitSelection() {
  selection = null;
  render();
}

/** From 900 px wide the environments page shows the list and one environment's detail. */
export function splitLayout() {
  return matchMedia("(min-width: 900px)").matches;
}

// Crossing 900 px changes what the environments routes draw (split or single page), so the
// page on screen is drawn again for the new width.
matchMedia("(min-width: 900px)").addEventListener("change", () => {
  if (location.hash.startsWith("#/environments")) navigate(location.hash, { replace: true });
});

// The split view while it is on screen: {root, list, pane, glide, selected}.
let split = null;
const splitShown = () => Boolean(split?.root.isConnected);

function render(params = {}) {
  const wanted = params?.id != null ? Number(params.id) : null;
  // The list stays current while the selection moves, so it is "here" as long as it shows.
  const stillHere = () => splitShown() || location.hash.startsWith("#/environments");
  return mountPage(async () => {
    const [envs, sessions, hosts, settings, catalog] = await Promise.all([
      can(backend(), "environments") ? backend().listEnvironments() : Promise.resolve([]),
      can(backend(), "sessions") ? backend().listSessions() : Promise.resolve([]),
      can(backend(), "ssh") ? backend().listSshHosts().catch(loggedFallback([])) : Promise.resolve([]),
      backend().readSettings?.().catch(loggedFallback(null)) ?? Promise.resolve(null),
      can(backend(), "environments")
        ? backend().environmentCatalog?.().catch(loggedFallback(null)) ?? Promise.resolve(null)
        : Promise.resolve(null),
    ]);
    const page = homeView({ envs, sessions, hosts, settings, catalog });
    return splitLayout() ? splitView(page, wanted) : page;
  }, { stillHere }).then(() => {
    if (split && splitShown()) showDetail(split.selected, { instant: true });
  });
}

function splitView(page, wanted) {
  const first = visibleEnvs[0]?.id ?? null;
  const selected = wanted ?? split?.selected ?? first;
  // A refresh keeps the detail pane and its own state; only the list is rebuilt.
  const pane = splitShown() ? split.pane : h("section", { class: "zt-split-detail", attrs: { "aria-live": "polite" } });
  const glide = h("span", { class: "zt-glide", attrs: { "aria-hidden": "true" } });
  const list = h("div", { class: "zt-split-list" }, glide, page);
  const root = h("div", { class: "zt-split" }, list, pane);
  const keep = splitShown() && split.paneFor === selected;
  split = { root, list, pane, glide, selected, paneFor: keep ? selected : null };
  return root;
}

/** Moves the selection highlight to the selected row; `instant` places it without gliding. */
function placeGlide(instant) {
  if (!split) return;
  const { glide, list, selected } = split;
  const row = list.querySelector(`.zt-env-row[data-env="${selected}"]`);
  for (const r of list.querySelectorAll(".zt-env-row")) {
    r.classList.toggle("is-current", r === row);
    r.toggleAttribute("aria-current", r === row);
  }
  if (instant || calm()) glide.style.transition = "none";
  if (row) {
    const box = row.getBoundingClientRect();
    const host = list.getBoundingClientRect();
    glide.style.transform = `translateY(${box.top - host.top + list.scrollTop}px)`;
    glide.style.left = `${box.left - host.left}px`;
    glide.style.width = `${box.width}px`;
    glide.style.height = `${box.height}px`;
    glide.style.opacity = "1";
  } else {
    glide.style.opacity = "0";
  }
  if (instant || calm()) {
    void glide.offsetHeight;
    glide.style.transition = "";
  }
}

/** Shows the selected environment in the pane: the old detail leaves, the new one settles. */
function showDetail(id, { instant = false } = {}) {
  if (!split) return;
  split.selected = id;
  placeGlide(instant);
  if (id == null) {
    split.pane.replaceChildren(emptyView({ iconName: "ic_layers", title: t("home_empty_title"), message: t("home_empty_body") }));
    return;
  }
  if (split.paneFor === id) return;
  split.paneFor = id;
  const mount = () => detailInto(id, split.pane, { stillHere: () => splitShown() && split.paneFor === id });
  if (instant) {
    mount();
    return;
  }
  named(split.pane, "pane");
  const t = transition("detail", () => mount());
  if (t) t.finished.finally(() => named(split.pane, ""));
}

/**
 * Between environments in the split view only the selection and the detail change; the
 * list, its scroll and the glide stay. The router asks before painting the whole page.
 */
function inPlace(from, to) {
  if (!splitLayout() || !splitShown()) return false;
  const here = (r) => r?.pattern === "/environments" || r?.pattern === "/environments/:id";
  return here(from) && here(to);
}

function selectInPlace(params) {
  const id = params?.id != null ? Number(params.id) : visibleEnvs[0]?.id ?? null;
  showDetail(id);
}

function sessionCountOf(sessions, envId) {
  return sessions.filter((s) => s.environmentId === envId && s.kind === "environment").length;
}

function latestSession(sessions) {
  return sessions
    .filter((s) => s.kind === "environment" && s.environmentId != null)
    .sort((a, b) => (b.lastActiveAt ?? 0) - (a.lastActiveAt ?? 0))[0] ?? null;
}

async function primaryAction(env, sessions) {
  const hasSession = sessionCountOf(sessions, env.id) > 0;
  try {
    if (env.status === "running" || env.status === "ready") {
      const session = await backend().openSession(env.id, { fresh: !hasSession });
      navigate(`/terminal/${encodeURIComponent(session.key)}`);
      return;
    }
    if (env.install && env.install.state !== "installing") {
      await backend().installEnvironment(env.id);
    } else {
      await backend().startEnvironment(env.id);
    }
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
  }
}

function homeView({ envs, sessions, hosts, settings, catalog }) {
  const now = Date.now();
  const showLocal = settings?.homeShowLocal !== false;
  const showSsh = settings?.homeShowSsh !== false && can(backend(), "ssh");
  const sshFirst = settings?.homeSshFirst === true && showLocal && showSsh;

  const selecting = selection != null;
  const selectedEnvIds = selection?.envs ?? new Set();
  const selectedHostIds = selection?.hosts ?? new Set();

  // The phone's firstRun: no environments and no SSH hosts at all.
  const firstRun = !selecting && envs.length === 0 && hosts.length === 0;
  visibleEnvs = showLocal ? envs : [];
  visibleHosts = showSsh ? hosts : [];

  const children = [];

  // Continue row: back to the most recently used local session.
  const latest = latestSession(sessions);
  if (latest && !selecting) {
    const env = envs.find((e) => e.id === latest.environmentId);
    if (env) {
      const row = h("div", { class: "zt-continue", role: "button", tabindex: 0 },
        distributionIcon(env.distribution),
        h("span", { class: "zt-continue-label", text: t("continue_using", env.name) }),
        h("span", { class: "zt-continue-time", text: latest.lastActiveAt ? relativeTime(latest.lastActiveAt, now) : "" }),
        appIcon("ic_chevron", "zt-icon is-small"));
      row.addEventListener("click", () => navigate(`/terminal/${encodeURIComponent(latest.key)}`));
      children.push(row);
    }
  }

  if (firstRun) {
    children.push(firstRunCard(catalog, { showLocal, showSsh, sshFirst }));
  } else {
    const orderedEnvs = [...visibleEnvs].sort((a, b) => {
      const rank = (e) => (e.status === "running" ? 0 : e.status === "starting" ? 1 : 2);
      return rank(a) - rank(b) || (b.lastUsedAt ?? 0) - (a.lastUsedAt ?? 0);
    });
    const orderedHosts = [...visibleHosts];

    const envItems = () => orderedEnvs.map((env, index) =>
      environmentRow(env, {
        sessions: sessionCountOf(sessions, env.id),
        now,
        selected: selecting ? selectedEnvIds.has(String(env.id)) : null,
        onSelect: () => toggle("env", env.id),
        onDetails: () => navigate(`/environments/${env.id}`),
        onPrimary: environmentActionAllowed(env) ? () => primaryAction(env, sessions) : null,
        first: index === 0,
        last: index === orderedEnvs.length - 1,
      }));
    const hostItems = () => orderedHosts.map((host, index) =>
      sshHostRow(host, {
        now,
        selected: selecting ? selectedHostIds.has(String(host.id)) : null,
        onSelect: () => toggle("ssh", host.id),
        // Only what this user may do: editing saves the host, connecting opens a session.
        onEdit: can(backend(), "ssh", "operate") && supports(backend(), "ssh/save") ? () => sshHostDialog(host) : null,
        onConnect: can(backend(), "ssh", "operate") && supports(backend(), "ssh/connect") ? () => connectHost(host) : null,
        first: index === 0,
        last: index === orderedHosts.length - 1,
      }));

    const groups = sshFirst
      ? [[t("ssh_hosts"), hostItems], [t("my_environments"), envItems]]
      : [[t("my_environments"), envItems], [t("ssh_hosts"), hostItems]];
    for (const [heading, items] of groups) {
      const built = items();
      if (!built.length) continue;
      children.push(groupHeading(heading));
      // One rounded surface per group, like the phone's Surface(shape = 20.dp).
      children.push(h("div", { class: "zt-row-group" }, built));
    }

    if (!selecting && orderedEnvs.length === 0 && orderedHosts.length === 0) {
      children.push(emptyView({
        iconName: "ic_layers",
        title: t("home_empty_title"),
        message: t("home_empty_body"),
        action: canAdd() ? textButton(t("add"), openAdd, { tone: "primary" }) : null,
      }));
    }
  }

  const page = h("div", { class: "zt-page zt-home" }, centeredList(children));

  if (selecting) {
    page.append(batchBar(visibleEnvs, visibleHosts, sessions));
    // The top bar mirrors the phone: count as title, back becomes exit, select-all action.
    const count = selection.envs.size + selection.hosts.size;
    setTopbarTitle(tp("selection_count", count, count));
    setTopbarActions(selectAllButton());
  } else {
    setTopbarTitle(null);
    setTopbarActions(addButton(visibleEnvs.length + visibleHosts.length > 0));
  }
  renderShell();
  return page;
}

/** What Add may offer this user; Add itself appears only when there is something. */
function addChoices() {
  const b = backend();
  return {
    environment: can(b, "environments", "manage") && supports(b, "environments/create"),
    sshHost: can(b, "ssh", "operate") && supports(b, "ssh/save"),
  };
}

function canAdd() {
  const choices = addChoices();
  return choices.environment || choices.sshHost;
}

function addButton(enabled) {
  if (!enabled || !canAdd()) return null;
  // The page's main action sits right of the title with its text, as on the phone.
  return textButton(t("add"), openAdd, { tone: "primary", iconName: "ic_add" });
}

function openAdd() {
  const choices = addChoices();
  dialog({
    title: t("add"),
    wide: true,
    body: h("div", { class: "zt-dialog-body" },
      choices.environment
        ? actionRow({ label: t("add_environment"), iconName: "ic_layers", inPlace: true, onClick: () => { closeAllDialogs(); navigate("/environments/new"); } })
        : null,
      choices.sshHost
        ? actionRow({ label: t("add_ssh_host"), iconName: "ic_add", inPlace: true, onClick: () => { closeAllDialogs(); sshHostDialog(null); } })
        : null),
    actions: [{ label: t("cancel"), onClick: () => false }],
  });
}

function closeAllDialogs() {
  document.getElementById("dialogRegion")?.replaceChildren();
}

function selectAllButton() {
  if (!selection) return null;
  // The phone's select-all covers every visible entry; rows that cannot be
  // deleted still join it there, so the web matches.
  const envAll = visibleEnvs.map((e) => String(e.id));
  const hostAll = visibleHosts.map((host) => String(host.id));
  const everything =
    selection.envs.size === envAll.length && selection.hosts.size === hostAll.length &&
    envAll.length + hostAll.length > 0;
  const btn = textButton(
    everything ? t("clear_selection") : t("select_all"),
    () => {
      if (!selection) return;
      selection.envs = everything ? new Set() : new Set(envAll);
      selection.hosts = everything ? new Set() : new Set(hostAll);
      if (selection.envs.size + selection.hosts.size === 0) selection = null;
      render();
    },
    { tone: "muted" },
  );
  return btn;
}

async function connectHost(host) {
  try {
    const result = await backend().connectSsh(host.id);
    const key = result?.sessionKey ?? result?.key ?? result?.id;
    if (key) navigate(`/terminal/${encodeURIComponent(key)}`);
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
  }
}

// What the page lists decides what the first steps offer, as on the phone: a hidden group gets
// no entry, and with both shown the SSH entry follows the chosen order.
function firstRunCard(catalog, { showLocal, showSsh, sshFirst }) {
  const entries = catalog?.entries ?? (Array.isArray(catalog) ? catalog : []);
  const recommended = showLocal ? (entries.find?.((e) => e.recommended) ?? entries[0] ?? null) : null;
  const title = t(showLocal && showSsh
    ? (sshFirst ? "first_run_title_ssh_first" : "first_run_title")
    : (showSsh ? "first_run_title_ssh" : "first_run_title_local"));
  const card = h("div", { class: "zt-first-run" });
  const children = [];
  if (recommended) {
    card.append(
      distributionIcon(recommended.distribution ?? recommended.distro, { size: 56 }),
      sectionHeading(title, { className: "is-large" }),
      h("p", { class: "zt-first-run-body", text: t("first_run_body", recommended.name, formatBytes(recommended.sizeBytes)) }),
      h("div", { class: "zt-first-run-action" },
        textButton(t("install_distro", recommended.name), () => installRecommended(recommended), { tone: "primary", iconName: "ic_cloud_download" })));
  }
  children.push(card);
  children.push(groupHeading(recommended ? t("other_ways") : title));
  const rows = h("div", { class: "zt-row-group" });
  const sshRow = () => actionRow({
    label: t("add_ssh_host"),
    iconName: "ic_add",
    inPlace: true,
    onClick: () => sshHostDialog(null),
  });
  if (showSsh && sshFirst) rows.append(sshRow());
  if (showLocal && can(backend(), "environments")) {
    rows.append(actionRow({
      label: t(recommended ? "other_distributions" : "from_cloud"),
      supporting: t("from_cloud_body"),
      iconName: "ic_layers",
      onClick: () => navigate("/environments/new"),
    }));
    rows.append(actionRow({
      label: t("add_termux"),
      supporting: t("termux_default_body"),
      iconName: "ic_terminal",
      onClick: () => navigate("/environments/new?termux=1"),
    }));
  }
  // As on the phone: the row opens the add-host dialog, and its name says all it needs to.
  if (showSsh && !sshFirst) rows.append(sshRow());
  children.push(rows);
  return centeredList(children, "zt-first-run-page");
}

async function installRecommended(entry) {
  try {
    const id = await backend().createEnvironment({
      rootfsItemId: entry.id ?? entry.rootfsItemId,
      distribution: entry.distribution,
    });
    if (id != null) {
      try { await backend().installEnvironment(id); } catch (_) { /* install may auto-start */ }
    }
    navigate(id != null ? `/environments/${id}` : "/environments", { replace: true });
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
  }
}

function batchBar(visibleEnvs, visibleHosts, sessions) {
  const envIds = [...selection.envs].map(Number);
  const hostIds = [...selection.hosts];
  const selectedEnvs = visibleEnvs.filter((e) => selection.envs.has(String(e.id)));
  const count = selection.envs.size + selection.hosts.size;

  // The phone's gates: host entries turn off start/stop/export/clone; delete
  // covers both kinds.
  const envOnly = selection.hosts.size === 0;
  const canOperate = envOnly && can(backend(), "environments", "operate");
  // Delete covers environments and SSH hosts in one confirmed action; it only
  // appears when the transport can actually delete everything selected.
  const hostDeleteOk = hostIds.length === 0 ||
    (can(backend(), "ssh", "manage") && supports(backend(), "ssh/delete"));
  const envDeleteOk = envIds.length === 0 ||
    (can(backend(), "environments", "manage") &&
      (envIds.length === 1 ? supports(backend(), "environments/delete") : supports(backend(), "environments/delete-all")));
  const canDelete = count > 0 && hostDeleteOk && envDeleteOk;
  const startable = selectedEnvs.filter((e) =>
    (!e.install || e.install.state === "installed" || e.install == null) &&
    (e.status === "stopped" || e.status === "failed"));
  const stoppable = selectedEnvs.filter((e) => e.status === "running" || e.status === "ready");

  const bar = h("div", { class: "zt-batch-bar" },
    h("span", { class: "zt-batch-count", text: tp("selection_count", count, count) }),
    h("div", { class: "zt-batch-actions" }));
  const actions = bar.querySelector(".zt-batch-actions");

  if (canOperate) {
    const b = backend();
    if (startable.length && supports(b, "environments/start")) {
      actions.append(textButton(t("start"), () => batchStart(startable), { tone: "muted", iconName: "ic_play" }));
    }
    if (stoppable.length && supports(b, "environments/stop")) {
      actions.append(textButton(t("stop"), () => batchStop(stoppable, sessions), { tone: "muted", iconName: "ic_stop" }));
    }
    if (envOnly && supports(b, "environments/clone")) {
      actions.append(textButton(t("action_clone"), () => batchClone(envIds), { tone: "muted", iconName: "ic_copy" }));
    }
  }
  if (envOnly && can(backend(), "environments", "manage") && supports(backend(), "environments/export")) {
    actions.append(textButton(t("action_export"), () => batchExport(envIds), { tone: "muted", iconName: "ic_export" }));
  }
  if (canDelete) {
    actions.append(textButton(t("action_delete"), () => batchDelete(selectedEnvs, hostIds, sessions), { tone: "danger", iconName: "ic_delete" }));
  }
  actions.append(textButton(t("exit_selection"), exitSelection, { tone: "muted" }));
  return bar;
}

async function batchStart(envs) {
  const ids = envs.map((e) => e.id);
  exitSelection();
  try {
    for (const id of ids) await backend().startEnvironment(id);
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
  }
}

async function batchStop(envs, sessions) {
  const ids = envs.map((e) => e.id);
  const sessionCount = envs.reduce((n, e) => n + sessionCountOf(sessions, e.id), 0);
  const title = envs.length === 1
    ? t("stop_confirmation", envs[0].name)
    : tp("batch_stop_confirmation", envs.length, envs.length);
  const confirmed = await confirmDialog({
    title,
    body: sessionCount > 0 ? tp("stop_confirmation_sessions", sessionCount, sessionCount) : t("stop_confirmation_idle"),
    confirmLabel: t("stop"),
  });
  if (!confirmed) return;
  exitSelection();
  try {
    for (const id of ids) await backend().stopEnvironment(id);
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
  }
}

async function batchClone(ids) {
  exitSelection();
  try {
    for (const id of ids) await backend().cloneEnvironment(id);
    toast(t("clone_done_plain"));
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
  }
}

async function batchExport(ids) {
  exitSelection();
  try {
    let exported = 0;
    for (const id of ids) {
      const result = await backend().exportEnvironment(id);
      triggerDownload(result);
      exported += 1;
    }
    toast(exported === ids.length
      ? tp("batch_export_success", exported, exported)
      : t("batch_export_result", exported, ids.length));
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
  }
}

async function batchDelete(selectedEnvs, hostIds, sessions) {
  const hostNames = hostIds; // names resolve where the row data lives; ids suffice for the wire
  const affectedSessions = selectedEnvs.reduce((n, e) => n + sessionCountOf(sessions, e.id), 0);
  const count = selectedEnvs.length + hostIds.length;
  const title = count === 1
    ? t("delete_environment_confirmation", selectedEnvs[0]?.name ?? hostIds[0])
    : hostIds.length === 0
      ? tp("batch_delete_confirmation", count, count)
      : tp("batch_delete_items_confirmation", count, count);
  const bodyParts = [];
  if (selectedEnvs.length) bodyParts.push(t("batch_delete_configs_only"));
  if (affectedSessions > 0) bodyParts.push(tp("batch_delete_sessions", affectedSessions, affectedSessions));
  if (hostIds.length) bodyParts.push(t("batch_delete_ssh_hosts"));
  const confirmed = await confirmDialog({
    title,
    body: h("div", { class: "zt-dialog-body" }, bodyParts.map((p) => h("p", { class: "zt-dialog-text", text: p }))),
    confirmLabel: t("action_delete"),
    danger: true,
  });
  if (!confirmed) return;
  exitSelection();
  try {
    for (const id of hostIds) await backend().deleteSshHost(id);
    const envNumeric = selectedEnvs.map((e) => e.id);
    if (envNumeric.length === 1) await backend().deleteEnvironment(envNumeric[0]);
    else if (envNumeric.length > 1) await backend().deleteAllEnvironments(envNumeric);
    render();
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
    render();
  }
}

function triggerDownload(meta) {
  // environments/export returns {fileName,sizeBytes}; the backend ticket adds a
  // download endpoint. The mock carries an inline payload so previews exercise it.
  if (meta?.payload) {
    const blob = new Blob([meta.payload], { type: "application/octet-stream" });
    const url = URL.createObjectURL(blob);
    const a = h("a", { href: url, download: meta.fileName ?? "environment.ztbackup" });
    document.body.append(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 10_000);
  }
}

export const homePage = {
  title: () => t("my_environments"),
  parent: null,
  inPlace,
  render: (params, from) => (inPlace(from, { pattern: params?.id != null ? "/environments/:id" : "/environments" })
    ? selectInPlace(params)
    : render(params)),
};

/**
 * Adds or edits an SSH host with the phone's fields: address + port, username,
 * name (optional) and authentication method (password or existing SSH key).
 * Saving or deleting needs the transport's ssh/save and ssh/delete.
 */
function sshHostDialog(host) {
  const b = backend();
  const draft = {
    name: host?.name ?? "",
    address: host?.address ?? "",
    username: host?.username ?? "",
    port: String(host?.port ?? 22),
    authMethod: host?.authMethod === "key" ? "key" : "password",
    keyId: host?.authMethod === "key" ? (host?.keyId ?? null) : null,
  };
  let keys = [];
  let keysLoaded = !(can(b, "ssh") && supports(b, "ssh/keys"));
  const input = (key, label, attrs = {}) =>
    field({ label }, textInput({ value: draft[key], attrs, onInput: (v) => { draft[key] = v; syncSave(); } }));
  const portValid = () => /^\d+$/.test(draft.port) && Number(draft.port) >= 1 && Number(draft.port) <= 65535;
  const authValid = () => draft.authMethod !== "key"
    || Boolean(draft.keyId && (!keysLoaded || keys.some((k) => k.id === draft.keyId)));
  const valid = () => Boolean(draft.address.trim() && draft.username.trim() && portValid() && authValid());
  // Save follows the fields, like the phone: it is only enabled once the host can be saved.
  let saveButton = null;
  const syncSave = () => { if (saveButton) saveButton.disabled = !valid(); };

  const authSection = h("div", { class: "zt-auth-section" });
  const renderAuth = ({ animateDetail = true } = {}) => {
    const methods = ["password", "key"];
    const selectedIndex = methods.indexOf(draft.authMethod);
    const seg = segmented(
      [{ label: t("ssh_auth_password") }, { label: t("ssh_auth_key") }],
      selectedIndex,
      (index) => {
        const next = methods[index];
        if (next === draft.authMethod) return;
        draft.authMethod = next;
        draft.keyId = null;
        renderAuth();
        syncSave();
      },
    );
    const detail = h("div", { class: animateDetail ? "zt-auth-detail" : "zt-auth-detail is-static" });
    if (draft.authMethod === "password") {
      detail.append(h("p", { class: "field-help", text: t("ssh_password_preview") }));
    } else if (!keysLoaded) {
      detail.append(h("p", { class: "field-help", text: t("ssh_choose_key") }));
    } else if (!keys.length) {
      detail.append(h("p", { class: "field-help", text: t("ssh_keys_empty") }));
    } else {
      detail.append(h("div", { class: "zt-auth-keys zt-choice-list", role: "radiogroup" },
        keys.map((key) => choiceRow({
          label: key.name,
          supporting: facts(
            key.type ? key.type.toUpperCase() : null,
            key.hasPassphrase ? t("ssh_key_has_passphrase") : null,
            key.usedBy?.length ? tp("ssh_key_used_by", key.usedBy.length, key.usedBy.length) : null,
          ),
          selected: key.id === draft.keyId,
          onClick: () => {
            draft.keyId = key.id;
            renderAuth({ animateDetail: false });
            syncSave();
          },
        }))));
    }
    authSection.replaceChildren(
      h("span", { class: "field-label-text", text: t("ssh_authentication") }),
      seg,
      detail,
    );
  };
  renderAuth({ animateDetail: false });

  if (!keysLoaded) {
    b.listSshKeys().catch(loggedFallback([])).then((list) => {
      if (!authSection.isConnected) return;
      keys = list ?? [];
      keysLoaded = true;
      renderAuth({ animateDetail: false });
      syncSave();
    });
  }

  const actions = [{ label: t("cancel") }];
  if (host && supports(b, "ssh/delete")) {
    actions.unshift({
      label: t("ssh_host_delete"),
      danger: true,
      onClick: () => {
        confirmDialog({
          title: t("ssh_host_delete_title", host.name || host.address),
          body: t("ssh_host_delete_body"),
          confirmLabel: t("ssh_host_delete"),
          danger: true,
          onConfirm: () => b.deleteSshHost(host.id).then(() => render()).catch((e) => toast(e?.message || t("err_generic"), { error: true })),
        });
        return true;
      },
    });
  }
  if (supports(b, "ssh/save")) {
    actions.push({
      label: t("save"),
      primary: true,
      disabled: !valid(),
      onClick: () => {
        b.saveSshHost({
          ...(host ?? {}),
          name: draft.name.trim(),
          address: draft.address.trim(),
          username: draft.username.trim(),
          port: Number(draft.port),
          authMethod: draft.authMethod,
          keyId: draft.authMethod === "key" ? draft.keyId : null,
        }).then(() => render()).catch((e) => toast(e?.message || t("err_generic"), { error: true }));
        return true;
      },
    });
  }
  const portField = input("port", t("ssh_port"), { inputmode: "numeric" });
  portField.classList.add("is-narrow");
  dialog({
    title: host ? t("edit_ssh_host") : t("add_ssh_host"),
    body: [
      h("div", { class: "zt-field-row" },
        input("address", t("ssh_address"), { autocomplete: "off", spellcheck: "false" }),
        portField),
      input("username", t("ssh_username"), { autocomplete: "off", spellcheck: "false" }),
      input("name", t("ssh_host_name")),
      authSection,
    ],
    actions,
  });
  // The dialog is mounted synchronously; its primary button is Save.
  saveButton = document.getElementById("dialogRegion")?.lastElementChild?.querySelector(".dialog-actions .button-primary") ?? null;
}
