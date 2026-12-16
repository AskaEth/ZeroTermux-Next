// Settings tree, mirroring the phone's settings page row for row. Only what the web may
// do appears: phone permissions, language and debug tools stay on the phone (design
// doc "只留在手机上"), and a row shows only when its page exists and the backend offers it.

import { t, tp, facts, relativeTime } from "../i18n.js";
import { h, centeredList, groupHeading, actionRow, segmented, switchRow, choiceRow, dialog, confirmDialog, toast, textButton, textInput, field, emptyPanel } from "../ui.js";
import { navigate } from "../router.js";
import { store } from "../store.js";
import { can, supports } from "../backend.js";
import { mountPage, runtimeLabel, loggedFallback } from "./common.js";
import { APPEARANCE_MODES, appearance, setAppearance } from "../theme.js";
import { setTopbarTitle, setTopbarActions, renderShell } from "../shell.js";

const COLORS = [
  ["blue", "blue_theme"],
  ["green", "green_theme"],
  ["terracotta", "terracotta_theme"],
];

// The phone offers its built-in light and dark schemes on this page; plugin and custom
// schemes live under "advanced" there and are not offered on the web yet.
const TERMINAL_SCHEMES = [
  ["builtin/light", "light_theme"],
  ["dark", "dark_theme"],
];

const SCROLLBACK = [500, 1000, 2000, 5000, 10000];
const FONT_MIN = 10;
const FONT_MAX = 24;

/** Font size as a slider like the phone's, the size shown beside it; only stored in this browser. */
function fontSizeRow(size, onChange) {
  const slider = h("input", {
    class: "zt-slider",
    type: "range",
    min: FONT_MIN,
    max: FONT_MAX,
    step: 1,
    value: size,
    attrs: { "aria-label": t("terminal_font_size") },
  });
  const value = h("span", { class: "zt-stepper-value", text: String(size) });
  slider.addEventListener("input", () => { value.textContent = slider.value; });
  slider.addEventListener("change", () => onChange(Number(slider.value)));
  return h("div", { class: "zt-row zt-stepper-row" },
    h("span", { class: "zt-row-main" }, h("span", { class: "zt-row-label", text: t("terminal_font_size") })),
    slider, value);
}

function frame(children) {
  setTopbarTitle(null);
  setTopbarActions(null);
  renderShell();
  return h("div", { class: "zt-page zt-settings" }, centeredList(children));
}

function render(node) {
  document.getElementById("view")?.replaceChildren(node);
}

/** The values the phone shows at the row's end, here for the web's own appearance. */
function appearanceSummary() {
  const current = appearance();
  const mode = APPEARANCE_MODES.find((m) => m.mode === current.mode) ?? APPEARANCE_MODES[0];
  const color = COLORS.find(([id]) => id === current.color) ?? COLORS[0];
  return facts(t(mode.label), t(color[1]));
}

const backend = () => store.backend;
let sshKeysSummary = null;
let syncSummary = null;
let profilesSummary = null;
let aiSummary = null;
let mcpSummary = null;
let templatesSummary = null;

function settingsIndex() {
  return mountPage(async () => {
    // Row values come from the phone; a zone the transport cannot read shows no value.
    sshKeysSummary = syncSummary = profilesSummary = aiSummary = mcpSummary = templatesSummary = null;
    const b = backend();
    const [keys, sync, profiles, ai, services, templates] = await Promise.all([
      can(b, "ssh") && supports(b, "ssh/keys") ? b.listSshKeys() : null,
      can(b, "sync") && supports(b, "sync/status") ? b.syncStatus() : null,
      can(b, "profiles") && supports(b, "profiles/list") ? b.listProfiles() : null,
      supports(b, "ai/read") ? b.aiRead() : null,
      can(b, "settings") && supports(b, "access/services") ? b.listServices() : null,
      can(b, "settings") && supports(b, "access/templates") ? b.listTemplates() : null,
    ]);
    if (keys) sshKeysSummary = keys.length ? tp("ssh_keys_count", keys.length, keys.length) : t("ssh_keys_none");
    if (sync) syncSummary = sync.configured ? syncOutcomeText(sync) : t("sync_not_configured");
    if (profiles) profilesSummary = tp("runtime_profiles_count", profiles.length, profiles.length);
    if (ai) aiSummary = ai.enabled ? (ai.connection?.model ?? t("ai_no_connection")) : t("ai_off");
    if (services) mcpSummary = tp("mcp_services_count", services.length, services.length);
    if (templates) templatesSummary = tp("access_templates_count", templates.length, templates.length);
    return settingsIndexView();
  });
}

function settingsIndexView() {
  return frame([
    h("div", { class: "zt-flat-list" },
      actionRow({
        label: t("appearance_settings"),
        value: appearanceSummary(),
        onClick: () => navigate("/settings/appearance"),
      }),
      syncSummary != null ? actionRow({ label: t("sync"), value: syncSummary, onClick: () => navigate("/settings/sync") }) : null,
      profilesSummary != null ? actionRow({ label: t("runtime_profiles"), value: profilesSummary, onClick: () => navigate("/settings/profiles") }) : null,
      sshKeysSummary != null ? actionRow({ label: t("ssh_keys"), value: sshKeysSummary, onClick: () => navigate("/settings/ssh-keys") }) : null,
      aiSummary != null ? actionRow({ label: t("ai_assistant"), value: aiSummary, onClick: () => navigate("/settings/ai") }) : null,
      mcpSummary != null ? actionRow({ label: t("mcp"), value: mcpSummary, onClick: () => navigate("/settings/mcp") }) : null,
      templatesSummary != null ? actionRow({ label: t("access_templates"), value: templatesSummary, onClick: () => navigate("/settings/templates") }) : null,
      actionRow({ label: t("about"), onClick: () => navigate("/settings/about") })),
  ]);
}

const SOURCE_URL = "https://github.com/hanxinhao000/ZeroTermux-Next";

// What the web page ships besides its own code; the texts are copied into the build
// (build.mjs copies licenses/), so each entry opens its full text.
const WEB_LICENSES = [
  { name: "xterm.js", license: "MIT", file: "licenses/xterm-MIT.txt" },
];

function linkRow(label, value, href) {
  const row = actionRow({ label, value, onClick: () => window.open(href, "_blank", "noopener") });
  row.classList.add("is-external");
  return row;
}

function aboutPage() {
  render(frame([
    h("div", { class: "zt-about-hero" },
      h("img", { class: "zt-about-icon", src: "./favicon.svg", alt: "" }),
      h("h2", { class: "zt-about-name", text: "ZeroTermux" }),
      h("p", { class: "zt-about-summary", text: t("about_summary") })),
    h("div", { class: "zt-flat-list" },
      linkRow(t("source_code"), "github.com/hanxinhao000/ZeroTermux-Next", SOURCE_URL),
      actionRow({ label: t("open_source_licenses"), onClick: () => navigate("/settings/licenses") })),
  ]));
}

function licensesPage() {
  render(frame([
    h("div", { class: "zt-flat-list" },
      WEB_LICENSES.map((entry) => actionRow({
        label: entry.name,
        value: entry.license,
        onClick: () => openLicense(entry),
      }))),
  ]));
}

async function openLicense(entry) {
  let text;
  try {
    const response = await fetch(entry.file);
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    text = await response.text();
  } catch (error) {
    console.error(error);
    toast(t("err_generic"), { error: true });
    return;
  }
  dialog({
    title: entry.name,
    wide: true,
    body: h("div", { class: "zt-dialog-body" },
      h("pre", { class: "zt-license-text", text })),
    actions: [{ label: t("close") }],
  });
}

export const aboutRoute = { title: () => t("about"), parent: "/settings", render: aboutPage };
export const licensesRoute = { title: () => t("open_source_licenses"), parent: "/settings/about", render: licensesPage };

function appearancePage() {
  const draw = () => {
    const current = appearance();
    render(frame([
      groupHeading(t("appearance")),
      h("div", { class: "zt-settings-block" },
        segmented(
          APPEARANCE_MODES.map(({ label, icon }) => ({ label: t(label), icon })),
          Math.max(0, APPEARANCE_MODES.findIndex((m) => m.mode === current.mode)),
          (index) => { setAppearance({ mode: APPEARANCE_MODES[index].mode }); draw(); },
        )),
      groupHeading(t("theme_color")),
      h("div", { class: "zt-settings-block" },
        h("div", { class: "zt-swatches", role: "radiogroup", attrs: { "aria-label": t("theme_color") } },
          COLORS.map(([id, label]) => {
            const selected = current.color === id;
            const swatch = h("button", {
              class: `zt-swatch ${selected ? "is-selected" : ""}`,
              type: "button",
              role: "radio",
              dataset: { color: id },
              attrs: { "aria-checked": String(selected) },
            }, h("span", { class: "zt-swatch-dot" }), h("span", { text: t(label) }));
            swatch.addEventListener("click", () => { setAppearance({ color: id }); draw(); });
            return swatch;
          }))),
      groupHeading(t("terminal")),
      h("div", { class: "zt-settings-block" },
        h("div", { class: "zt-field-label", text: t("terminal_color_scheme") }),
        segmented(
          TERMINAL_SCHEMES.map(([, label]) => ({ label: t(label) })),
          TERMINAL_SCHEMES.findIndex(([key]) => key === current.terminalScheme),
          (index) => { setAppearance({ terminalScheme: TERMINAL_SCHEMES[index][0] }); draw(); },
        )),
      h("div", { class: "zt-row-group" },
        fontSizeRow(current.fontSize, (size) => { setAppearance({ fontSize: size }); draw(); }),
        switchRow({
          label: t("terminal_cursor_blink"),
          supporting: t("terminal_cursor_blink_body"),
          checked: current.cursorBlink,
          onChange: (on) => { setAppearance({ cursorBlink: on }); draw(); },
        })),
      groupHeading(t("terminal_scrollback")),
      h("div", { class: "zt-row-group" },
        SCROLLBACK.map((lines) => choiceRow({
          label: tp("terminal_scrollback_value", lines, lines),
          selected: current.scrollback === lines,
          onClick: () => { setAppearance({ scrollback: lines }); draw(); },
        }))),
    ]));
  };
  draw();
}

export const settingsRoute = {
  title: () => t("settings"),
  parent: null,
  render: settingsIndex,
};

export const appearanceRoute = {
  title: () => t("appearance_settings"),
  parent: "/settings",
  render: appearancePage,
};

// --- SSH keys: listed, inspected, renamed and deleted from the web; generating and
// importing private keys stays on the phone, where the key material lives.

function keyFacts(key) {
  return facts(
    key.type ? key.type.toUpperCase() : null,
    key.hasPassphrase ? t("ssh_key_has_passphrase") : null,
    key.usedBy?.length ? tp("ssh_key_used_by", key.usedBy.length, key.usedBy.length) : null,
  );
}

function sshKeysPage() {
  return mountPage(async () => {
    const keys = await backend().listSshKeys();
    setTopbarTitle(null);
    setTopbarActions(null);
    renderShell();
    const body = keys.length
      ? h("div", { class: "zt-row-group" }, keys.map((key) => actionRow({
          label: key.name,
          value: keyFacts(key),
          iconName: "ic_key",
          onClick: () => navigate(`/settings/ssh-keys/${encodeURIComponent(key.id)}`),
        })))
      : emptyPanel({ iconName: "ic_key", title: t("ssh_keys"), message: t("ssh_keys_empty") });
    return h("div", { class: "zt-page zt-settings" }, centeredList([body]));
  });
}

function sshKeyDetailPage(params) {
  const id = decodeURIComponent(params.id);
  return mountPage(async () => {
    const [keys, hosts] = await Promise.all([
      backend().listSshKeys(),
      backend().listSshHosts().catch(loggedFallback([])),
    ]);
    const key = keys.find((k) => k.id === id);
    if (!key) {
      navigate("/settings/ssh-keys", { replace: true });
      return null;
    }
    setTopbarTitle(key.name);
    setTopbarActions(null);
    renderShell();
    const hostNames = (key.usedBy ?? [])
      .map((hostId) => hosts.find((host) => host.id === hostId))
      .filter(Boolean)
      .map((host) => host.name || `${host.username}@${host.address}`);
    const children = [];
    if (key.publicKey) {
      const copy = textButton(t("ssh_copy_public_key"), async () => {
        try {
          await navigator.clipboard.writeText(key.publicKey);
          toast(t("copied"));
        } catch (error) {
          console.error(error);
          toast(t("err_generic"), { error: true });
        }
      }, { tone: "primary", iconName: "ic_copy" });
      children.push(
        groupHeading(t("ssh_public_key")),
        h("div", { class: "zt-settings-block" },
          h("pre", { class: "zt-key-text", text: key.publicKey }),
          h("p", { class: "zt-dialog-text", text: t("ssh_public_key_purpose") }),
          h("div", {}, copy)));
    }
    children.push(h("div", { class: "zt-row-group" },
      key.fingerprint ? actionRow({ label: t("ssh_fingerprint"), value: key.fingerprint, trailing: h("span"), className: "is-code" }) : null,
      actionRow({ label: t("ssh_key_type"), value: (key.type ?? "").toUpperCase(), trailing: h("span") })));
    children.push(groupHeading(t("ssh_key_hosts")),
      hostNames.length
        ? h("div", { class: "zt-row-group" }, hostNames.map((name) => actionRow({ label: name, iconName: "ic_server", trailing: h("span") })))
        : h("p", { class: "zt-dialog-text zt-settings-block", text: t("ssh_key_hosts_none") }));
    if (can(backend(), "ssh", "operate")) {
      children.push(h("div", { class: "zt-row-group zt-manage" },
        supports(backend(), "ssh/keys/save") ? actionRow({ label: t("rename"), iconName: "ic_edit", inPlace: true, onClick: () => renameKey(key) }) : null,
        supports(backend(), "ssh/keys/delete") ? actionRow({ label: t("ssh_key_delete"), iconName: "ic_delete", danger: true, inPlace: true, onClick: () => deleteKey(key, hostNames) }) : null));
    }
    return h("div", { class: "zt-page zt-settings" }, centeredList(children));
  });
}

function renameKey(key) {
  let name = key.name;
  dialog({
    title: t("rename"),
    body: h("div", { class: "zt-dialog-body" },
      field({ label: t("ssh_key_name") }, textInput({ value: name, onInput: (v) => { name = v; } }))),
    actions: [
      { label: t("cancel") },
      {
        label: t("save"),
        primary: true,
        onClick: () => {
          const next = name.trim();
          if (!next) return false;
          backend().saveSshKey({ ...key, name: next })
            .then(() => sshKeyDetailPage({ id: encodeURIComponent(key.id) }))
            .catch((error) => toast(error?.message || t("err_generic"), { error: true }));
          return true;
        },
      },
    ],
  });
}

async function deleteKey(key, hostNames) {
  const confirmed = await confirmDialog({
    title: t("ssh_key_delete_title", key.name),
    body: hostNames.length
      ? t("ssh_key_delete_body_hosts", hostNames.join(t("list_separator")))
      : t("ssh_key_delete_body"),
    confirmLabel: t("ssh_key_delete"),
    danger: true,
  });
  if (!confirmed) return;
  try {
    await backend().deleteSshKey(key.id);
    navigate("/settings/ssh-keys", { replace: true });
  } catch (error) {
    toast(error?.message || t("err_generic"), { error: true });
  }
}

export const sshKeysRoute = { title: () => t("ssh_keys"), parent: "/settings", render: sshKeysPage };
export const sshKeyDetailRoute = { title: () => t("ssh_key_details"), parent: "/settings/ssh-keys", render: sshKeyDetailPage };

// --- Sync: status and "sync now" from the web; the connection and its password or token
// are set on the phone, where the secrets are sealed.

const SYNC_OUTCOMES = {
  synced: "sync_result_synced",
  restored: "sync_result_restored",
  up_to_date: "sync_result_up_to_date",
  canceled: "sync_result_canceled",
  remote_newer: "sync_result_remote_newer",
  conflicts: "sync_result_conflicts",
  network: "sync_fail_network",
  auth: "sync_fail_auth",
  passphrase: "sync_fail_passphrase",
  format: "sync_fail_format",
  remote: "sync_fail_remote",
  missing: "sync_fail_missing",
  local: "sync_fail_local",
};

function syncOutcomeText(sync) {
  if (sync.running) return t("sync_running");
  if (!sync.at) return t("sync_last_never");
  const key = SYNC_OUTCOMES[String(sync.outcome ?? "").toLowerCase()] ?? "sync_fail_local";
  return facts(relativeTime(sync.at), t(key));
}

function syncPage() {
  return mountPage(async () => {
    const sync = await backend().syncStatus();
    frameTop();
    const failed = sync.at && !String(sync.outcome ?? "").match(/^(synced|restored|up_to_date|canceled|remote_newer|conflicts)$/i);
    const children = [groupHeading(t("sync_group_status"))];
    if (!sync.configured) {
      children.push(h("p", { class: "zt-dialog-text zt-settings-block", text: t("sync_not_configured") }));
    } else {
      const status = actionRow({ label: t("sync_last_sync"), value: syncOutcomeText(sync), trailing: h("span") });
      if (failed) status.querySelector(".zt-row-value")?.classList.add("is-error");
      children.push(h("div", { class: "zt-row-group" }, status));
      if (can(backend(), "sync", "operate") && supports(backend(), "sync/run")) {
        const run = h("button", { class: "zt-tonal-button", type: "button", disabled: sync.running }, t("sync_now"));
        run.addEventListener("click", async () => {
          run.disabled = true;
          try {
            await backend().runSync();
          } catch (error) {
            toast(error?.message || t("err_generic"), { error: true });
          }
          syncPage();
        });
        children.push(h("div", { class: "zt-settings-block" }, h("div", {}, run)));
      }
    }
    return h("div", { class: "zt-page zt-settings" }, centeredList(children));
  });
}

function frameTop() {
  setTopbarTitle(null);
  setTopbarActions(null);
  renderShell();
}

// --- Runtime profiles: listed with their runtime; editing the binds, limits and the rest
// stays on the phone until the web has its editor.

function profilesPage() {
  return mountPage(async () => {
    const profiles = await backend().listProfiles();
    frameTop();
    return h("div", { class: "zt-page zt-settings" }, centeredList([
      h("div", { class: "zt-row-group" }, profiles.map((profile) => actionRow({
        label: profile.builtIn ? t("runtime_profile_default") : (profile.name ?? t("runtime_profile")),
        value: runtimeLabel(profile.runtime),
        trailing: h("span"),
      }))),
    ]));
  });
}

// --- AI assistant: switch it on or off and choose when to confirm; the connection and its
// API key are set on the phone.

const APPROVALS = [
  ["read-only", "ai_approval_read_only"],
  ["every", "ai_approval_every"],
  ["none", "ai_approval_none"],
];

function aiPage() {
  return mountPage(async () => {
    const ai = await backend().aiRead();
    frameTop();
    const editable = supports(backend(), "ai/modify");
    const update = async (patch) => {
      try {
        await backend().aiModify(patch);
      } catch (error) {
        toast(error?.message || t("err_generic"), { error: true });
      }
      aiPage();
    };
    const children = [
      h("div", { class: "zt-row-group" },
        switchRow({ label: t("ai_enable"), supporting: t("ai_enable_body"), checked: ai.enabled, disabled: !editable, onChange: (on) => update({ enabled: on }) })),
    ];
    if (ai.connection) {
      children.push(groupHeading(t("ai_connection")), h("div", { class: "zt-row-group" },
        actionRow({ label: t("ai_model"), value: ai.connection.model ?? "", trailing: h("span") }),
        actionRow({ label: t("ai_address"), value: ai.connection.address ?? "", trailing: h("span") })));
    }
    if (ai.enabled) {
      children.push(groupHeading(t("ai_approval")), h("div", { class: "zt-row-group" },
        APPROVALS.map(([id, label]) => choiceRow({
          label: t(label),
          selected: ai.approval === id,
          disabled: !editable,
          onClick: () => update({ approval: id }),
        }))),
        h("div", { class: "zt-row-group" },
          switchRow({ label: t("ai_send_context"), supporting: t("ai_send_context_body"), checked: ai.sendContext, disabled: !editable, onChange: (on) => update({ sendContext: on }) })));
    }
    return h("div", { class: "zt-page zt-settings" }, centeredList(children));
  });
}

export const syncRoute = { title: () => t("sync"), parent: "/settings", render: syncPage };
export const profilesRoute = { title: () => t("runtime_profiles"), parent: "/settings", render: profilesPage };
export const aiRoute = { title: () => t("ai_assistant"), parent: "/settings", render: aiPage };
