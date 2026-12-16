// Environment detail — mirrors environment/ui/EnvironmentDetailsScreen.kt:
// identity + main action, live activity, sessions, plugins, manage.

import {
  h, appIcon, centeredList, groupHeading, actionRow, textButton,
  dialog, confirmDialog, toast, choiceRow, field, textInput,
} from "../ui.js";
import { t, tp, relativeTime, durationText, facts, formatBytes } from "../i18n.js";
import { store } from "../store.js";
import { can, supports } from "../backend.js";
import { navigate } from "../router.js";
import {
  mountPage, environmentState, environmentMetadata,
  runtimeLabel, runtimeChoice, distributionIcon, failureMessage, environmentActionAllowed,
  loggedFallback,
} from "./common.js";
import { pluginAppliesToEnv } from "./plugins.js";
import { homePage, splitLayout } from "./home.js";

const backend = () => store.backend;

export function envDetailPage(params, from) {
  // From 900 px the list and the detail share the screen; home draws both.
  if (splitLayout()) return homePage.render(params, from);
  return detailInto(Number(params.id), null);
}

/** Mounts one environment's detail into `into` (the split view's pane), or as the page. */
export function detailInto(id, into, options = {}) {
  return mountPage(async () => {
    const [env, sessions, plugins] = await Promise.all([
      backend().environmentDetails(id),
      can(backend(), "sessions") ? backend().listSessions().catch(loggedFallback([])) : Promise.resolve([]),
      can(backend(), "plugins") ? backend().listPlugins().catch(loggedFallback([])) : Promise.resolve([]),
    ]);
    if (!env) {
      const err = new Error(t("err_not_found"));
      err.status = 404;
      err.kind = "not_found";
      throw err;
    }
    return view(env, sessions.filter((s) => s.environmentId === env.id && s.kind === "environment"), plugins);
  }, { into, ...options });
}

function view(env, sessions, allPlugins) {
  const now = Date.now();
  const children = [];

  // --- identity ---
  const name = env.name;
  const identity = h("div", { class: "zt-detail-identity" },
    distributionIcon(env.distribution, { size: 56 }),
    h("div", { class: "zt-detail-id-main" },
      h("div", { class: "zt-detail-name-row" },
        h("h2", { class: "zt-detail-name", text: name }),
        can(backend(), "environments", "operate") && supports(backend(), "environments/edit")
          ? (() => {
              const btn = h("button", {
                class: "icon-button", type: "button",
                attrs: { "aria-label": t("edit_environment_for", name) },
              }, appIcon("ic_edit"));
              btn.addEventListener("click", () => editDialog(env));
              return btn;
            })()
          : null),
      h("div", { class: "zt-detail-meta", text: environmentMetadata(env, { compact: false }) }),
      environmentState(env, sessions.length, now)));

  // failure line + report entry, same as the phone's failed state.
  if (env.status === "failed") {
    identity.append(h("div", { class: "zt-detail-failure" },
      h("span", { class: "zt-env-failure-text", text: failureMessage(env) }),
      textButton(t("problem_report_entry"), () => navigate(`/settings/report?env=${env.id}`), { tone: "muted" })));
  }

  // action row: primary + stop, hidden while starting.
  if (env.status !== "starting") {
    const actions = h("div", { class: "zt-detail-actions" });
    const primary = primaryButton(env, sessions.length);
    if (primary) actions.append(primary);
    if (env.status === "running" && can(backend(), "environments", "operate") && supports(backend(), "environments/stop")) {
      const stop = h("button", { class: "zt-text-button", type: "button" }, appIcon("ic_stop"), t("stop"));
      stop.addEventListener("click", () => stopDialog(env));
      actions.append(stop);
    }
    if (actions.childElementCount) identity.append(actions);
  }
  children.push(identity);

  // --- activity (only while running with real readings) ---
  if (env.status === "running" && env.activity) {
    children.push(groupHeading(t("details_activity")));
    children.push(activityPanel(env, now));
  }

  // --- sessions ---
  const running = env.status === "running" || env.status === "ready";
  if (running && sessions.length > 0) {
    children.push(groupHeading(t("details_sessions")));
    const group = h("div", { class: "zt-row-group zt-detail-sessions" },
      sessions.sort((a, b) => a.number - b.number).map((s, i, arr) => sessionRow(s, env, i === arr.length - 1)));
    if (can(backend(), "sessions", "operate") && supports(backend(), "sessions/new")) {
      const add = h("div", { class: "zt-row zt-row-link is-last" },
        h("span", { class: "zt-row-icon" }, appIcon("ic_add")),
        h("span", { class: "zt-row-main" }, h("span", { class: "zt-row-label", text: t("new_session") })));
      add.addEventListener("click", () => newSession(env));
      group.append(add);
    }
    children.push(group);
  }

  // --- plugins targeting this environment ---
  // Same rule as pluginsInstalledFor(): the entry's declarations cover the
  // environment and the user's install scope includes it.
  const envPlugins = allPlugins.filter((p) => {
    const install = p.installed ?? null;
    if (!install) return false;
    if (!pluginAppliesToEnv({ ...p, installed: install }, env)) return false;
    return install.environments == null || install.environments.includes(env.id);
  });
  if (envPlugins.length > 0) {
    children.push(groupHeading(t("details_plugins")));
    children.push(h("div", { class: "zt-row-group" },
      envPlugins.map((p, i) => {
        const install = p.installed ?? {};
        const row = h("div", {
          class: `zt-row zt-row-link ${i === envPlugins.length - 1 ? "is-last" : ""}`,
          role: "button", tabindex: 0,
        },
          h("span", { class: "zt-row-main" },
            h("span", { class: "zt-row-label", text: p.name }),
            h("span", { class: "zt-row-support", text: t(install.enabled === false ? "plugin_disabled" : "plugin_installed") })),
          h("span", { class: "zt-row-chevron" }, appIcon("ic_chevron")));
        row.addEventListener("click", () => navigate(`/plugins/${encodeURIComponent(p.id)}`));
        return row;
      })));
  }

  // --- manage ---
  const manage = h("div", { class: "zt-row-group" });
  const b = backend();
  const envOperate = can(b, "environments", "operate");
  const envManage = can(b, "environments", "manage");

  // runtime switch: the phone offers it for rootfs environments with declared
  // alternatives; chroot transitions confirm first.
  const switchable = ["proot", "chroot-ng", "chroot"].includes(env.runtime);
  if (switchable && env.status !== "starting" && envOperate &&
      supports(b, "environments/edit") && supports(b, "environments/runtimes")) {
    manage.append(actionRow({
      label: t("runtime_method"),
      value: runtimeLabel(env.runtime, { pluginName: env.runtimeName }),
      iconName: "ic_layers",
      inPlace: true,
      onClick: () => runtimeDialog(env),
    }));
  }
  // runtime profile
  if (["proot", "chroot-ng", "chroot", "avf", "termux"].includes(env.runtime) && envOperate && supports(b, "profiles/list")) {
    manage.append(actionRow({
      label: t("runtime_profile"),
      value: env.profileName ?? t("runtime_profile_default"),
      iconName: "ic_settings",
      inPlace: true,
      onClick: () => profileDialog(env),
    }));
  }
  // export = browser download of the staged backup
  if (env.exportable !== false && envManage && supports(b, "environments/export")) {
    manage.append(actionRow({
      label: t("export_environment"),
      iconName: "ic_export",
      inPlace: true,
      onClick: () => exportEnv(env),
    }));
  }
  // clone + delete
  if (envOperate && supports(b, "environments/clone")) {
    manage.append(actionRow({
      label: t("action_clone"), iconName: "ic_copy", inPlace: true,
      onClick: () => cloneEnv(env),
    }));
  }
  if (env.canDelete !== false && envManage && supports(b, "environments/delete")) {
    manage.append(actionRow({
      label: t("delete_environment"), iconName: "ic_delete", danger: true, inPlace: true,
      onClick: () => deleteEnv(env),
    }));
  }
  // A permission without any of these actions leaves no section, not an empty heading.
  if (manage.childElementCount) children.push(groupHeading(t("details_manage")), manage);

  return h("div", { class: "zt-page zt-detail" }, centeredList(children));
}

function primaryButton(env, sessionCount) {
  const hasSession = sessionCount > 0;
  const install = env.install;
  let label = null;
  let action = null;
  const b = backend();
  if (install?.state === "installing" || env.status === "starting") return null;
  if (!environmentActionAllowed(env)) return null;
  if (install?.state === "failed") {
    label = t("retry");
    action = () => run(() => b.installEnvironment(env.id));
  } else if (install && install.state !== "installing") {
    label = t("continue_install");
    action = () => run(() => b.installEnvironment(env.id));
  } else if (env.status === "running" || env.status === "ready") {
    label = hasSession ? t("resume_session") : t("start");
    action = async () => {
      try {
        const session = await b.openSession(env.id, { fresh: false });
        navigate(`/terminal/${encodeURIComponent(session.key)}`);
      } catch (error) {
        toast(error?.message || t("err_generic"), { error: true });
      }
    };
  } else if (env.status === "stopped") {
    label = t("start");
    action = () => run(() => b.startEnvironment(env.id));
  } else if (env.status === "failed") {
    label = t("retry");
    action = () => run(() => b.startEnvironment(env.id));
  }
  if (!label) return null;
  // The phone's FilledTonalButton with the same icon its home row uses for this label.
  const iconName = {
    [t("start")]: "ic_play",
    [t("resume_session")]: "ic_terminal",
    [t("continue_install")]: "ic_cloud_download",
  }[label];
  const btn = h("button", { class: "zt-tonal-button", type: "button" }, iconName ? appIcon(iconName) : null, label);
  btn.addEventListener("click", action);
  return btn;
}

async function run(fn) {
  try {
    await fn();
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
  }
}

async function stopDialog(env) {
  const sessions = await backend().listSessions().catch(loggedFallback([]));
  const count = sessions.filter((s) => s.environmentId === env.id).length;
  await confirmDialog({
    title: t("stop_confirmation", env.name),
    body: count > 0 ? tp("stop_confirmation_sessions", count, count) : t("stop_confirmation_idle"),
    confirmLabel: t("stop_environment"),
    danger: true,
    onConfirm: () => run(() => backend().stopEnvironment(env.id)),
  });
}

async function deleteEnv(env) {
  await confirmDialog({
    title: t("delete_environment_confirmation", env.name),
    body: env.status === "running" || env.status === "ready"
      ? t("delete_environment_active")
      : t("delete_environment_idle"),
    confirmLabel: t("action_delete"),
    danger: true,
    onConfirm: async () => {
      try {
        await backend().deleteEnvironment(env.id);
        navigate("/environments", { replace: true });
      } catch (error) {
        toast(error?.message || t("err_generic"), { error: true });
      }
    },
  });
}

async function cloneEnv(env) {
  try {
    await backend().cloneEnvironment(env.id);
    toast(t("clone_done_plain"));
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
  }
}

async function exportEnv(env) {
  try {
    if (env.status === "running" || env.status === "starting") {
      const ok = await confirmDialog({
        title: t("export_environment"),
        body: t("export_stop_running"),
        confirmLabel: t("stop_environment"),
      });
      if (!ok) return;
      await backend().stopEnvironment(env.id);
    }
    const meta = await backend().exportEnvironment(env.id);
    if (meta?.payload) {
      const blob = new Blob([meta.payload], { type: "application/octet-stream" });
      const url = URL.createObjectURL(blob);
      const a = h("a", { href: url, download: meta.fileName ?? `${env.name}.ztbackup` });
      document.body.append(a); a.click(); a.remove();
      setTimeout(() => URL.revokeObjectURL(url), 10_000);
    } else {
      // The op staged the file on the device; retrieval needs the download
      // endpoint the backend ticket adds — say so instead of pretending.
      toast(t("export_config_saved"));
    }
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
  }
}

async function newSession(env) {
  try {
    const session = await backend().openSession(env.id, { fresh: true });
    navigate(`/terminal/${encodeURIComponent(session.key)}`);
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
  }
}

function sessionRow(s, env, isLast) {
  const row = h("div", { class: `zt-row zt-row-link ${isLast ? "is-last" : ""}`, role: "button", tabindex: 0, dataset: { termKey: s.key } },
    h("span", { class: "zt-row-main" },
      h("span", { class: "zt-row-label", text: facts(t("session_number", s.number), relativeTime(s.lastActiveAt ?? s.openedAt)) }),
      h("span", { class: "zt-row-support zt-mono", text: s.directory ?? "" }),
      s.lastCommand ? h("span", { class: "zt-row-support zt-mono", text: `$ ${s.lastCommand}` }) : null),
    h("span", { class: "zt-row-trail" },
      s.runningProgram ? h("span", { class: "zt-badge neutral", text: s.runningProgram }) : null,
      can(backend(), "sessions", "operate") && supports(backend(), "sessions/close")
        ? h("button", { class: "icon-button zt-row-close", type: "button", attrs: { "aria-label": t("close_session") } }, appIcon("ic_close"))
        : null));
  row.addEventListener("click", (e) => {
    if (e.target.closest(".zt-row-close")) return;
    navigate(`/terminal/${encodeURIComponent(s.key)}`);
  });
  const closeBtn = row.querySelector(".zt-row-close");
  if (closeBtn) closeBtn.addEventListener("click", async (e) => {
    e.stopPropagation();
    await confirmDialog({
      title: t("close_session_confirm", t("session_number", s.number)),
      body: s.runningProgram ? t("close_session_running", s.runningProgram) : null,
      confirmLabel: t("close_session"),
      danger: true,
      onConfirm: () => run(() => backend().closeSession(s.key)),
    });
  });
  return row;
}

function activityPanel(env, now) {
  const a = env.activity;
  const metrics = h("div", { class: "zt-activity-metrics" },
    metric(t("metric_uptime"), env.startedAt ? durationText(now - env.startedAt) : "—"),
    metric(t("metric_memory"), a?.memoryBytes != null ? `${formatBytes(a.memoryBytes)} / ${formatBytes(a.memoryTotalBytes)}` : "—"),
    metric(t("metric_cpu"), a?.cpuPercent != null ? `${Math.round(a.cpuPercent)}%` : "—"));
  return h("div", { class: "zt-row-group zt-activity" }, metrics);
}

function metric(label, value) {
  return h("div", { class: "zt-activity-metric" },
    h("span", { class: "zt-activity-label", text: label }),
    h("span", { class: "zt-activity-value", text: value }));
}

async function editDialog(env) {
  const previous = env.name;
  let name = previous;
  await dialog({
    title: t("edit_environment"),
    body: () => {
      const input = textInput({ value: previous, attrs: { "aria-label": t("environment_name") } });
      input.addEventListener("input", () => { name = input.value; });
      return h("div", { class: "zt-dialog-body" }, field({ label: t("environment_name") }, input));
    },
    actions: [
      { label: t("cancel"), onClick: () => false },
      {
        label: t("save"), primary: true,
        onClick: async () => {
          const trimmed = name.trim();
          if (!trimmed || trimmed === previous) return false;
          try {
            await backend().editEnvironment(env.id, { name: trimmed });
          } catch (error) {
            toast(error?.message || t("err_generic"), { error: true });
          }
        },
      },
    ],
  });
}

async function runtimeDialog(env) {
  const b = backend();
  // Same rows as the create page: the device's checks, minus runtimes the environment's
  // package leaves out (the phone shows those as not supported for this environment).
  // Plugin runtimes are chosen when creating, not switched to.
  const declared = (env.declaredRuntimes ?? []).map((rt) => (rt === "chrootNg" ? "chroot-ng" : rt));
  const options = (await b.environmentRuntimes())
    .filter((o) => o.runtime !== "plugin")
    .map((o) => (declared.length && !declared.includes(o.runtime) ? { ...o, support: "environment_unsupported" } : o));
  let selected = env.runtime;
  const chrootInvolved = (rt) => rt === "chroot" || env.runtime === "chroot";
  const stopsFirst = env.status === "running";

  const confirmSwitch = async (rt) => {
    if (chrootInvolved(rt)) {
      const ok = await confirmDialog({
        title: t("runtime_switch_title", runtimeLabel(rt, { short: true })),
        body: t(rt !== "chroot" ? "runtime_from_chroot_body" : "runtime_to_chroot_body"),
        confirmLabel: stopsFirst ? t("runtime_switch_stop_confirm") : t("runtime_switch_confirm"),
      });
      if (!ok) return;
    }
    try {
      if (stopsFirst) await b.stopEnvironment(env.id);
      await b.editEnvironment(env.id, { runtime: rt });
    } catch (error) {
      toast(error?.message || t("err_generic"), { error: true });
    }
  };

  const list = h("div", { class: "zt-choice-list", role: "radiogroup" });
  let saveButton = null;
  const drawList = () => {
    list.replaceChildren(...options.map((o) => {
      const c = runtimeChoice(o);
      return choiceRow({
        label: c.label,
        supporting: c.supporting,
        tag: c.tag,
        selected: selected === o.runtime,
        // The environment's current runtime stays shown as chosen even where the device check fails.
        disabled: !c.available && o.runtime !== env.runtime,
        onClick: () => { selected = o.runtime; drawList(); syncSave(); },
      });
    }));
  };
  const syncSave = () => {
    if (!saveButton) return;
    saveButton.disabled = selected === env.runtime;
    saveButton.textContent = stopsFirst ? t("stop_and_save") : t("save");
  };
  drawList();

  const shown = dialog({
    title: t("runtime_method"),
    wide: true,
    body: list,
    actions: [
      { label: t("cancel") },
      {
        label: t(stopsFirst ? "stop_and_save" : "save"),
        primary: true,
        disabled: true,
        onClick: () => {
          confirmSwitch(selected);
          return true;
        },
      },
    ],
  });
  saveButton = document.getElementById("dialogRegion")?.lastElementChild?.querySelector(".dialog-actions .button-primary") ?? null;
  await shown;
}

async function profileDialog(env) {
  const b = backend();
  try {
    const profiles = await b.listProfiles();
    let selected = env.profileId ?? "default";
    await dialog({
      title: t("runtime_profile"),
      wide: true,
      body: (close) => h("div", { class: "zt-dialog-body zt-choice-list", role: "radiogroup" },
        profiles.map((p) => choiceRow({
          label: p.name ?? t("runtime_profile_default"),
          supporting: runtimeLabel(p.runtime, { pluginName: p.runtimeName }),
          selected: selected === p.id,
          onClick: () => { selected = p.id; },
        }))),
      actions: [
        { label: t("cancel"), onClick: () => false },
        {
          label: t("save"), primary: true,
          onClick: async () => {
            try {
              await b.editEnvironment(env.id, { profileId: selected });
            } catch (error) {
              toast(error?.message || t("err_generic"), { error: true });
            }
          },
        },
      ],
    });
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
  }
}

export const envDetailRoute = {
  // In the split view this is the environments page with one selected.
  title: () => (splitLayout() ? t("environments") : t("environment_details")),
  get parent() { return splitLayout() ? null : "/environments"; },
  inPlace: (from, to) => homePage.inPlace(from, to),
  render: envDetailPage,
};
