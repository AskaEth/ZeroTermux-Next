// Settings tree, mirroring the phone's settings page row for row. Only what the web may
// do appears: phone permissions, language and debug tools stay on the phone (design
// doc "只留在手机上"), and a row shows only when its page exists and the backend offers it.

import { t, tp, facts, relativeTime } from "../i18n.js";
import { h, centeredList, groupHeading, actionRow, infoRow, segmented, switchRow, choiceRow, dialog, confirmDialog, toast, filledButton, textButton, textInput, field, emptyPanel, appIcon } from "../ui.js";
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

/** Scrollback lines as a 5-step discrete slider, matching the phone's TerminalSettingsPage. */
function scrollbackRow(lines, onChange) {
  const initialIndex = Math.max(0, SCROLLBACK.indexOf(lines));
  const format = (n) => tp("terminal_scrollback_value", n, n);
  const initialText = format(SCROLLBACK[initialIndex]);
  const valueEl = h("span", { class: "zt-row-value", text: initialText });
  const slider = h("input", {
    class: "zt-slider",
    type: "range",
    min: 0,
    max: SCROLLBACK.length - 1,
    step: 1,
    value: initialIndex,
    attrs: {
      "aria-label": t("terminal_scrollback"),
      "aria-valuetext": initialText,
    },
  });
  const syncText = () => {
    const chosen = SCROLLBACK[Number(slider.value)] ?? SCROLLBACK[0];
    const text = format(chosen);
    valueEl.textContent = text;
    slider.setAttribute("aria-valuetext", text);
    return chosen;
  };
  slider.addEventListener("input", syncText);
  slider.addEventListener("change", () => onChange(syncText()));
  return h("div", { class: "zt-row zt-slider-row" },
    h("div", { class: "zt-slider-header" },
      h("span", { class: "zt-row-label", text: t("terminal_scrollback") }),
      valueEl),
    slider,
    h("span", { class: "zt-row-support", text: t("terminal_scrollback_body") }));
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

const SOURCE_URL = "https://github.com/ZeroTermuxDev/ZeroTermux-Next";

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
      linkRow(t("source_code"), "github.com/ZeroTermuxDev/ZeroTermux-Next", SOURCE_URL),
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
  let keyLayouts = [];
  const build = () => {
    const current = appearance();
    const activeKeyLayout = current.keyLayout && current.keyLayout !== "builtin" ? current.keyLayout : null;
    const showKeyLayouts = keyLayouts.length > 0 || activeKeyLayout !== null;
    return frame([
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
        }),
        scrollbackRow(current.scrollback, (lines) => { setAppearance({ scrollback: lines }); })),
      showKeyLayouts ? groupHeading(t("terminal_key_layout")) : null,
      showKeyLayouts
        ? h("div", { class: "zt-row-group", role: "radiogroup", attrs: { "aria-label": t("terminal_key_layout") } },
            choiceRow({
              label: t("option_default"),
              selected: activeKeyLayout === null,
              onClick: () => { setAppearance({ keyLayout: "builtin" }); draw(); },
            }),
            ...keyLayouts.map((entry) => {
              const value = entry.key ?? entry.name;
              const preview = Array.isArray(entry.rows?.[0]) ? entry.rows[0].map(String).join(" ") : "";
              return choiceRow({
                label: entry.name || entry.key,
                supporting: preview || null,
                selected: activeKeyLayout === value,
                onClick: () => { setAppearance({ keyLayout: value }); draw(); },
              });
            }))
        : null,
    ]);
  };
  const draw = () => render(build());
  return mountPage(async () => {
    const b = backend();
    if (supports(b, "plugins/ui") && typeof b.pluginContributions === "function") {
      const contrib = await Promise.resolve().then(() => b.pluginContributions()).catch(loggedFallback(null));
      keyLayouts = contrib?.keyLayouts ?? [];
    } else {
      keyLayouts = [];
    }
    return build();
  });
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

// --- SSH keys: listed, inspected, generated, imported, renamed and deleted from the
// web; private key material and passphrases are write-only and stay on the phone.

const SSH_KEY_TYPES = [
  { value: "ecdsa-p384", label: "ECDSA P-384" },
  { value: "ed25519", label: "Ed25519" },
  { value: "rsa", label: "RSA 4096" },
];

function keyFacts(key) {
  return facts(
    key.type ? key.type.toUpperCase() : null,
    key.hasPassphrase ? t("ssh_key_has_passphrase") : null,
    key.usedBy?.length ? tp("ssh_key_used_by", key.usedBy.length, key.usedBy.length) : null,
  );
}

function sshKeysPage() {
  return mountPage(async () => {
    const b = backend();
    const keys = await b.listSshKeys();
    setTopbarTitle(null);
    const canAdd = can(b, "ssh", "operate") && supports(b, "ssh/save-key");
    setTopbarActions(canAdd ? textButton(t("add"), openAddKey, { tone: "primary", iconName: "ic_add" }) : null);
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

function closeAllDialogs() {
  document.getElementById("dialogRegion")?.replaceChildren();
}

function openAddKey() {
  dialog({
    title: t("add"),
    wide: true,
    body: h("div", { class: "zt-dialog-body" },
      actionRow({
        label: t("ssh_key_generate"),
        iconName: "ic_add",
        inPlace: true,
        onClick: () => { closeAllDialogs(); generateKeyDialog(); },
      }),
      actionRow({
        label: t("ssh_key_import"),
        iconName: "ic_file_import",
        inPlace: true,
        onClick: () => { closeAllDialogs(); pickAndImportKeyFile(); },
      })),
    actions: [{ label: t("cancel"), onClick: () => false }],
  });
}

function generateKeyDialog() {
  let name = "";
  let typeIndex = 0;
  let passphrase = "";
  let busy = false;
  let confirmBtn = null;
  let submit = null;

  const syncConfirm = () => {
    if (confirmBtn) confirmBtn.disabled = busy || !name.trim();
  };

  dialog({
    title: t("ssh_key_generate"),
    body: (close) => {
      const nameInput = textInput({
        value: name,
        onInput: (v) => { name = v; syncConfirm(); },
        attrs: { autocomplete: "off" },
      });
      const typeWrap = h("div");
      const drawTypes = () => {
        typeWrap.replaceChildren(segmented(
          SSH_KEY_TYPES.map((item) => ({ label: item.label })),
          typeIndex,
          (index) => { typeIndex = index; drawTypes(); },
        ));
      };
      drawTypes();
      const passphraseInput = textInput({
        value: passphrase,
        type: "password",
        onInput: (v) => { passphrase = v; },
        attrs: { autocomplete: "new-password" },
      });

      const body = h("div", { class: "zt-dialog-body" },
        field({ label: t("ssh_key_name") }, nameInput),
        field({ label: t("ssh_key_type") }, typeWrap),
        field({ label: t("ssh_key_passphrase_optional"), help: t("ssh_key_passphrase_purpose") }, passphraseInput));

      queueMicrotask(() => {
        confirmBtn = body.closest(".dialog")?.querySelector(".dialog-actions .button-primary") ?? null;
        syncConfirm();
      });

      submit = async () => {
        const trimmed = name.trim();
        if (!trimmed || busy) return;
        busy = true;
        syncConfirm();
        try {
          await backend().saveSshKey({
            name: trimmed,
            type: SSH_KEY_TYPES[typeIndex].value,
            ...(passphrase ? { passphrase } : {}),
          });
          close();
          sshKeysPage();
        } catch (error) {
          busy = false;
          syncConfirm();
          toast(error?.message || t("err_generic"), { error: true });
        }
      };
      return body;
    },
    actions: [
      { label: t("cancel") },
      {
        label: t("ssh_key_generate_action"),
        primary: true,
        disabled: true,
        onClick: () => {
          submit?.();
          return false;
        },
      },
    ],
  });
}

function pickAndImportKeyFile() {
  const input = h("input", { type: "file", attrs: { accept: "*/*" } });
  input.addEventListener("change", async () => {
    const file = input.files?.[0];
    if (!file) return;
    let privateKey;
    try {
      privateKey = await file.text();
    } catch (error) {
      console.error(error);
      showImportError(t("ssh_key_import_unreadable"));
      return;
    }
    if (!privateKey) {
      showImportError(t("ssh_key_import_unreadable"));
      return;
    }
    const name = file.name.replace(/\.[^.]+$/, "").trim() || file.name.trim() || "imported-key";
    await attemptImportKey(name, privateKey, null, false);
  });
  input.click();
}

function importErrorKey(error) {
  const detail = String(error?.detail?.detail ?? error?.message ?? "").toLowerCase();
  if (detail.includes("passphrase")) return "passphrase";
  if (detail.includes("curve")) return "ssh_key_import_ecdsa_only";
  if (detail.includes("unsupported ssh key type")) return "ssh_key_import_unsupported";
  if (detail.includes("could not read private key")) return "ssh_key_import_unreadable";
  return null;
}

async function attemptImportKey(name, privateKey, passphrase, wrongPassphrase) {
  try {
    await backend().saveSshKey({
      name,
      privateKey,
      ...(passphrase ? { passphrase } : {}),
    });
    sshKeysPage();
  } catch (error) {
    const mapped = importErrorKey(error);
    if (mapped === "passphrase") {
      importPassphraseDialog(name, privateKey, wrongPassphrase);
      return;
    }
    if (mapped) {
      showImportError(t(mapped));
      return;
    }
    toast(error?.message || t("err_generic"), { error: true });
  }
}

function importPassphraseDialog(name, privateKey, wrong) {
  let passphrase = "";
  let confirmBtn = null;
  let submit = null;

  const syncConfirm = () => {
    if (confirmBtn) confirmBtn.disabled = passphrase.length === 0;
  };

  dialog({
    title: t("ssh_passphrase_prompt"),
    body: (close) => {
      const input = textInput({
        value: passphrase,
        type: "password",
        onInput: (v) => { passphrase = v; syncConfirm(); },
        attrs: { autocomplete: "current-password" },
      });
      const body = h("div", { class: "zt-dialog-body" },
        field({
          label: t("ssh_passphrase_label"),
          help: wrong ? t("ssh_passphrase_wrong") : null,
        }, input));

      queueMicrotask(() => {
        confirmBtn = body.closest(".dialog")?.querySelector(".dialog-actions .button-primary") ?? null;
        syncConfirm();
      });

      submit = () => {
        if (!passphrase) return;
        const entered = passphrase;
        close();
        attemptImportKey(name, privateKey, entered, true);
      };
      return body;
    },
    actions: [
      { label: t("cancel") },
      {
        label: t("ssh_continue"),
        primary: true,
        disabled: true,
        onClick: () => {
          submit?.();
          return false;
        },
      },
    ],
  });
}

function showImportError(message) {
  dialog({
    body: h("p", { class: "zt-dialog-text", text: message }),
    actions: [{ label: t("close"), primary: true }],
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
        supports(backend(), "ssh/save-key") ? actionRow({ label: t("rename"), iconName: "ic_edit", inPlace: true, onClick: () => renameKey(key) }) : null,
        supports(backend(), "ssh/delete-key") ? actionRow({ label: t("ssh_key_delete"), iconName: "ic_delete", danger: true, inPlace: true, onClick: () => deleteKey(key, hostNames) }) : null));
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

// --- Sync: destination configuration, status, manual sync, auto-upload and key passphrase ---

const SYNC_METHODS = [
  ["webdav", "sync_webdav"],
  ["workers", "sync_workers"],
  ["sftp", "sync_sftp"],
];

const SYNC_PASSPHRASE_MIN_LENGTH = 8;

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
  secret_unreadable: "sync_secret_unreadable",
  worker_no_storage: "sync_fail_worker_no_storage",
  worker_no_token: "sync_fail_worker_no_token",
  worker_bad_token: "sync_fail_worker_bad_token",
  needs_input: "sync_fail_needs_input",
  remote_changed: "sync_fail_remote_changed",
  unsupported: "sync_fail_unsupported",
  write_denied: "sync_fail_write_denied",
};

const SYNC_NON_ERROR_OUTCOMES = new Set([
  "synced", "restored", "up_to_date", "canceled", "remote_newer", "conflicts",
]);

function syncOutcomeLabel(sync) {
  if (sync.keysSkippedForPassphrase) return t("sync_keys_skipped");
  const key = SYNC_OUTCOMES[String(sync.outcome ?? "").toLowerCase()] ?? "sync_fail_local";
  return t(key);
}

function syncOutcomeText(sync) {
  if (sync.running) return t("sync_running");
  if (!sync.at && !sync.outcome) return t("sync_last_never");
  const label = syncOutcomeLabel(sync);
  return sync.at ? facts(relativeTime(sync.at), label) : label;
}

function syncStatusDetailText(sync) {
  if (sync.running) return t("sync_running");
  if (!sync.outcome) return t("sync_last_never");
  const label = syncOutcomeLabel(sync);
  return sync.at ? facts(t("sync_last_sync"), relativeTime(sync.at), label) : label;
}

function syncOutcomeIsError(sync) {
  if (!sync || sync.running || !sync.outcome) return false;
  return !SYNC_NON_ERROR_OUTCOMES.has(String(sync.outcome).toLowerCase());
}

function syncAddressProblem(method, address) {
  const host = address.trim();
  if (!host) return null;
  if (method === "sftp") {
    return /[\s/@]/.test(host) ? "sync_host_invalid" : null;
  }
  let url;
  try {
    url = new URL(host);
  } catch {
    return "sync_url_invalid";
  }
  if (url.protocol.toLowerCase() !== "https:") return "sync_url_https_only";
  if (url.username || url.password) return "sync_url_credentials";
  if (!url.hostname) return "sync_url_invalid";
  return null;
}

function syncPortProblem(port) {
  const trimmed = port.trim();
  if (!trimmed) return null;
  if (!/^\d+$/.test(trimmed)) return "sync_port_invalid";
  const num = Number(trimmed);
  return num >= 1 && num <= 65535 ? null : "sync_port_invalid";
}

function syncUsernameProblem(username) {
  const trimmed = username.trim();
  if (!trimmed) return null;
  return /[\s@]/.test(trimmed) ? "sync_user_invalid" : null;
}

function syncDraftFromSettings(settings, method) {
  const prior = settings && settings.configured && settings.method === method ? settings : null;
  return {
    address: prior?.address ?? "",
    username: prior?.username ?? "",
    directory: prior?.directory ?? "",
    port: prior?.port != null ? String(prior.port) : "22",
    authMethod: prior?.authMethod ?? "password",
    keyId: prior?.keyId ?? null,
    webdavPassword: "",
    workersToken: "",
  };
}

function syncConfigEqual(method, draft, settings) {
  if (!settings || !settings.configured || settings.method !== method) return false;
  if (draft.address.trim() !== (settings.address ?? "")) return false;
  if (method === "workers") return true;
  if (draft.username.trim() !== (settings.username ?? "")) return false;
  if (draft.directory.trim() !== (settings.directory ?? "")) return false;
  if (method === "webdav") return true;
  const port = Number(draft.port.trim());
  if (port !== (settings.port ?? 22)) return false;
  if (draft.authMethod !== (settings.authMethod ?? "password")) return false;
  if (draft.authMethod === "key" && draft.keyId !== (settings.keyId ?? null)) return false;
  return true;
}

function syncConfigReady(method, draft, settings) {
  const host = draft.address.trim();
  if (!host || syncAddressProblem(method, host)) return false;
  if (method === "workers") {
    return draft.workersToken.trim().length > 0 || Boolean(settings?.workersTokenSet);
  }
  if (method === "sftp") {
    if (!draft.port.trim() || syncPortProblem(draft.port)) return false;
    if (!draft.username.trim() || syncUsernameProblem(draft.username)) return false;
    if (draft.authMethod === "key" && !draft.keyId) return false;
    return true;
  }
  return true;
}

function syncSecretField({ label, value, placeholder, unreadable, editable, showClear, onInput, onClear }) {
  const input = textInput({
    value,
    placeholder,
    type: "password",
    onInput,
    attrs: { autocomplete: "new-password" },
  });
  input.disabled = !editable;
  const errEl = unreadable
    ? h("div", { class: "field-help is-error", text: t("sync_secret_unreadable") })
    : null;
  const clearBtn = showClear
    ? h("div", { class: "zt-sync-inline-action" },
        textButton(t("sync_secret_clear"), onClear, { disabled: !editable }))
    : null;
  return { wrap: h("div", { class: "zt-sync-secret-wrap" }, field({ label }, input, errEl), clearBtn), input };
}

function openSyncPassphraseDialog({ changing, onSaved }) {
  let current = "";
  let passphrase = "";
  let confirm = "";
  let working = false;
  let errorText = null;

  const currentInput = changing
    ? textInput({
        value: "",
        type: "password",
        onInput: (val) => { current = val; errorText = null; sync(); },
        attrs: { autocomplete: "current-password" },
      })
    : null;

  const newInput = textInput({
    value: "",
    type: "password",
    onInput: (val) => { passphrase = val; errorText = null; sync(); },
    attrs: { autocomplete: "new-password" },
  });
  const minLengthEl = h("div", {
    class: "field-help",
    text: tp("sync_passphrase_min_length", SYNC_PASSPHRASE_MIN_LENGTH, SYNC_PASSPHRASE_MIN_LENGTH),
  });

  const confirmInput = textInput({
    value: "",
    type: "password",
    onInput: (val) => { confirm = val; errorText = null; sync(); },
    attrs: { autocomplete: "new-password" },
  });
  const mismatchEl = h("div", { class: "field-help is-error", hidden: true, text: t("sync_passphrase_mismatch") });
  const statusEl = h("div", { class: "field-help", hidden: true });

  const body = h("div", { class: "zt-dialog-body" },
    h("p", { class: "zt-dialog-text", text: t(changing ? "sync_passphrase_change_hint" : "sync_passphrase_hint") }),
    currentInput ? field({ label: t("sync_passphrase_current_label") }, currentInput) : null,
    field({ label: t(changing ? "sync_passphrase_new_label" : "sync_passphrase_label") }, newInput, minLengthEl),
    field({ label: t("sync_passphrase_confirm_label") }, confirmInput, mismatchEl),
    statusEl);

  let closeDialog = null;
  let saveBtn = null;
  let cancelBtn = null;

  function sync() {
    const len = Array.from(passphrase).length;
    const longEnough = len >= SYNC_PASSPHRASE_MIN_LENGTH;
    const tooShort = len > 0 && !longEnough;
    const mismatch = confirm.length > 0 && passphrase !== confirm;
    const ready = longEnough && passphrase === confirm && (!changing || current.length > 0);

    newInput.classList.toggle("is-error", tooShort);
    minLengthEl.classList.toggle("is-error", tooShort);
    confirmInput.classList.toggle("is-error", mismatch);
    mismatchEl.hidden = !mismatch;

    if (currentInput) currentInput.disabled = working;
    newInput.disabled = working;
    confirmInput.disabled = working;
    if (cancelBtn) cancelBtn.disabled = working;
    if (saveBtn) saveBtn.disabled = !ready || working;

    if (working) {
      statusEl.hidden = false;
      statusEl.className = "field-help";
      statusEl.textContent = t("sync_passphrase_checking");
    } else if (errorText) {
      statusEl.hidden = false;
      statusEl.className = "field-help is-error";
      statusEl.textContent = errorText;
    } else {
      statusEl.hidden = true;
      statusEl.textContent = "";
    }
  }

  dialog({
    title: t(changing ? "sync_passphrase_change_title" : "sync_passphrase_title"),
    wide: true,
    body: (close) => {
      closeDialog = close;
      return body;
    },
    actions: [
      { label: t("cancel") },
      {
        label: t("save"),
        primary: true,
        disabled: true,
        onClick: () => {
          if (working) return false;
          working = true;
          errorText = null;
          sync();
          (async () => {
            try {
              const patch = { passphrase };
              if (changing) patch.currentPassphrase = current;
              const updated = await backend().configureSync(patch);
              closeDialog?.();
              onSaved(updated);
            } catch (error) {
              errorText = error?.message || t("sync_fail_passphrase");
              working = false;
              sync();
            }
          })();
          return false;
        },
      },
    ],
  });

  const buttons = document.querySelectorAll("#dialogRegion .dialog-actions button");
  cancelBtn = buttons[0] ?? null;
  saveBtn = buttons[1] ?? null;
  sync();
}

function syncPage() {
  return mountPage(async () => {
    const b = backend();
    const canReadStatus = can(b, "sync") && supports(b, "sync/status");
    const canReadSettings = can(b, "settings") && supports(b, "sync/settings");
    const canConfigure = can(b, "settings", "operate") && supports(b, "sync/configure");
    const canRunSync = can(b, "sync", "operate") && supports(b, "sync/run");
    const canReadKeys = can(b, "ssh") && supports(b, "ssh/keys");

    const [initialSync, initialSettings, sshKeys] = await Promise.all([
      canReadStatus ? b.syncStatus() : null,
      canReadSettings ? b.syncSettings() : null,
      canReadKeys ? b.listSshKeys() : [],
    ]);

    frameTop();
    const container = h("div", { class: "zt-page zt-settings" });
    let sync = initialSync;
    let settings = initialSettings;
    let method = settings?.method ?? sync?.configuration?.method ?? "webdav";
    let draft = syncDraftFromSettings(settings, method);
    let saving = false;
    let runningSync = false;
    let animateFields = false;

    const refresh = async () => {
      const [nextSync, nextSettings] = await Promise.all([
        canReadStatus ? b.syncStatus() : sync,
        canReadSettings ? b.syncSettings() : settings,
      ]);
      sync = nextSync;
      settings = nextSettings;
    };

    const draw = () => {
      const children = [];

      if (settings) {
        children.push(
          groupHeading(t("sync_group_method")),
          h("div", { class: "zt-row-group", role: "radiogroup", attrs: { "aria-label": t("sync_group_method") } },
            SYNC_METHODS.map(([id, labelKey]) => choiceRow({
              label: t(labelKey),
              selected: method === id,
              disabled: !canConfigure || saving,
              onClick: () => {
                if (method === id) return;
                method = id;
                draft = syncDraftFromSettings(settings, method);
                animateFields = true;
                draw();
              },
            }))),
        );

        children.push(groupHeading(t("sync_group_connection")));

        const addressLabel = method === "webdav"
          ? "sync_webdav_url"
          : method === "workers"
            ? "sync_worker_url"
            : "ssh_address";
        const addressInput = textInput({
          value: draft.address,
          onInput: (val) => { draft.address = val; updateValidation(); },
          attrs: { autocomplete: "off", spellcheck: "false" },
        });
        addressInput.disabled = !canConfigure || saving;
        const addressErrEl = h("div", { class: "field-help is-error", hidden: true });

        let portInput = null;
        let portErrEl = null;
        let userInput = null;
        let userErrEl = null;
        let dirInput = null;
        let authNode = null;
        let secretNode = null;

        if (method === "sftp") {
          portInput = textInput({
            value: draft.port,
            onInput: (val) => { draft.port = val; updateValidation(); },
            attrs: { inputmode: "numeric" },
          });
          portInput.disabled = !canConfigure || saving;
          portErrEl = h("div", { class: "field-help is-error", hidden: true });
        }

        if (method !== "workers") {
          userInput = textInput({
            value: draft.username,
            onInput: (val) => { draft.username = val; updateValidation(); },
            attrs: { autocomplete: "off", spellcheck: "false" },
          });
          userInput.disabled = !canConfigure || saving;
          userErrEl = h("div", { class: "field-help is-error", hidden: true });

          dirInput = textInput({
            value: draft.directory,
            onInput: (val) => { draft.directory = val; updateValidation(); },
            attrs: { autocomplete: "off", spellcheck: "false" },
          });
          dirInput.disabled = !canConfigure || saving;
        }

        if (method === "workers") {
          secretNode = syncSecretField({
            label: t("sync_api_token"),
            value: draft.workersToken,
            placeholder: settings.workersTokenSet ? "••••••••••••" : "",
            unreadable: settings.workersTokenUnreadable,
            editable: canConfigure && !saving,
            showClear: settings.workersTokenSet || settings.workersTokenUnreadable,
            onInput: (val) => { draft.workersToken = val.trim(); updateValidation(); },
            onClear: async () => {
              try {
                settings = await b.configureSync({ workersToken: "" });
                draft.workersToken = "";
                animateFields = false;
                draw();
              } catch (error) {
                toast(error?.message || t("err_generic"), { error: true });
              }
            },
          }).wrap;
        } else if (method === "webdav") {
          secretNode = syncSecretField({
            label: t("sync_webdav_password"),
            value: draft.webdavPassword,
            placeholder: settings.webdavPasswordSet ? "••••••••••••" : "",
            unreadable: settings.webdavPasswordUnreadable,
            editable: canConfigure && !saving,
            showClear: settings.webdavPasswordSet || settings.webdavPasswordUnreadable,
            onInput: (val) => { draft.webdavPassword = val; updateValidation(); },
            onClear: async () => {
              try {
                settings = await b.configureSync({ webdavPassword: "" });
                draft.webdavPassword = "";
                animateFields = false;
                draw();
              } catch (error) {
                toast(error?.message || t("err_generic"), { error: true });
              }
            },
          }).wrap;
        } else if (method === "sftp") {
          const authChoices = h("div", { class: "zt-row-group zt-sync-auth-choices" },
            choiceRow({
              label: t("ssh_auth_password"),
              selected: draft.authMethod === "password",
              disabled: !canConfigure || saving,
              onClick: () => {
                draft.authMethod = "password";
                animateFields = false;
                draw();
              },
            }),
            choiceRow({
              label: t("ssh_auth_key"),
              selected: draft.authMethod === "key",
              disabled: !canConfigure || saving,
              onClick: () => {
                draft.authMethod = "key";
                if (!draft.keyId && sshKeys.length > 0) draft.keyId = sshKeys[0].id;
                animateFields = false;
                draw();
              },
            }));

          const keyList = draft.authMethod === "key"
            ? (sshKeys.length
              ? h("div", { class: "zt-row-group zt-sync-key-choices" },
                  sshKeys.map((key) => choiceRow({
                    label: key.name,
                    supporting: keyFacts(key),
                    selected: draft.keyId === key.id,
                    disabled: !canConfigure || saving,
                    onClick: () => {
                      draft.keyId = key.id;
                      animateFields = false;
                      draw();
                    },
                  })))
              : h("div", { class: "field-help", text: t("ssh_keys_none") }))
            : null;

          authNode = h("div", { class: "field" },
            h("div", { class: "field-label-text", text: t("ssh_authentication") }),
            authChoices,
            keyList);
        }

        const saveBtn = filledButton(t("save_sync_config"), async () => {
          if (saving) return;
          saving = true;
          updateValidation();
          try {
            const patch = {
              method,
              address: draft.address.trim(),
            };
            if (method === "workers") {
              if (draft.workersToken.trim()) patch.workersToken = draft.workersToken.trim();
            } else {
              patch.username = draft.username.trim();
              patch.directory = draft.directory.trim();
              if (method === "webdav") {
                if (draft.webdavPassword) patch.webdavPassword = draft.webdavPassword;
              } else {
                patch.port = Number(draft.port.trim());
                patch.authMethod = draft.authMethod;
                patch.keyId = draft.authMethod === "key" ? draft.keyId : null;
              }
            }
            settings = await b.configureSync(patch);
            draft.webdavPassword = "";
            draft.workersToken = "";
            if (canReadStatus) sync = await b.syncStatus();
            toast(t("sync_config_saved"));
          } catch (error) {
            toast(error?.message || t("err_generic"), { error: true });
          } finally {
            saving = false;
            animateFields = false;
            draw();
          }
        });

        function updateValidation() {
          const addrErr = syncAddressProblem(method, draft.address);
          addressInput.classList.toggle("is-error", Boolean(addrErr));
          addressErrEl.hidden = !addrErr;
          addressErrEl.textContent = addrErr ? t(addrErr) : "";

          if (portInput && portErrEl) {
            const portErr = syncPortProblem(draft.port);
            portInput.classList.toggle("is-error", Boolean(portErr));
            portErrEl.hidden = !portErr;
            portErrEl.textContent = portErr ? t(portErr) : "";
          }

          if (userInput && userErrEl) {
            const userErr = syncUsernameProblem(draft.username);
            userInput.classList.toggle("is-error", Boolean(userErr));
            userErrEl.hidden = !userErr;
            userErrEl.textContent = userErr ? t(userErr) : "";
          }

          const ready = syncConfigReady(method, draft, settings);
          const secretTyped = (method === "workers" && draft.workersToken.trim().length > 0)
            || (method === "webdav" && draft.webdavPassword.length > 0);
          const sameAsSaved = syncConfigEqual(method, draft, settings) && !secretTyped;

          saveBtn.textContent = t(ready && sameAsSaved ? "sync_config_saved" : "save_sync_config");
          saveBtn.disabled = !canConfigure || !ready || sameAsSaved || saving;
        }

        const fieldsWrap = h("div", { class: `zt-sync-fields ${animateFields ? "is-animating" : ""}`.trim() },
          field({ label: t(addressLabel) }, addressInput, addressErrEl),
          portInput ? field({ label: t("ssh_port") }, portInput, portErrEl) : null,
          userInput ? field({ label: t(method === "webdav" ? "sync_optional_user" : "ssh_username") }, userInput, userErrEl) : null,
          dirInput ? field({ label: t("sync_optional_directory") }, dirInput) : null,
          secretNode,
          authNode);

        updateValidation();

        children.push(
          h("div", { class: "zt-row-group zt-sync-form" },
            fieldsWrap,
            h("div", { class: "zt-ai-form-actions" }, saveBtn)),
        );
      }

      const isConfigured = Boolean(settings?.configured || sync?.configured);
      if (isConfigured && sync) {
        const isRunning = Boolean(sync.running || runningSync);
        const isFailed = syncOutcomeIsError(sync);
        const statusContent = isRunning
          ? h("div", { class: "zt-sync-status-running" },
              h("div", { class: "zt-sync-progress" }),
              h("div", { class: "zt-sync-status-text", text: t("sync_running") }))
          : h("div", {
              class: `zt-sync-status-text ${isFailed ? "is-error" : ""}`.trim(),
              text: syncStatusDetailText(sync),
            });

        const statusChildren = [statusContent];
        if (canRunSync) {
          statusChildren.push(
            h("div", { class: "zt-sync-status-actions" },
              filledButton(t("sync_now"), async () => {
                if (runningSync) return;
                runningSync = true;
                animateFields = false;
                draw();
                try {
                  sync = await b.runSync();
                } catch (error) {
                  toast(error?.message || t("err_generic"), { error: true });
                } finally {
                  runningSync = false;
                  await refresh();
                  animateFields = false;
                  draw();
                }
              }, { disabled: isRunning })),
          );
        }

        children.push(
          groupHeading(t("sync_group_status")),
          h("div", { class: "zt-row-group" },
            h("div", { class: "zt-sync-status-block" }, statusChildren),
            settings
              ? switchRow({
                  label: t("sync_auto"),
                  supporting: t("sync_auto_hint"),
                  checked: settings.autoSync,
                  disabled: !canConfigure,
                  onChange: async (on) => {
                    try {
                      settings = await b.configureSync({ autoSync: on });
                    } catch (error) {
                      toast(error?.message || t("err_generic"), { error: true });
                    }
                    animateFields = false;
                    draw();
                  },
                })
              : null),
        );
      } else if (!settings && sync && !sync.configured) {
        children.push(
          groupHeading(t("sync_group_status")),
          h("p", { class: "zt-dialog-text zt-settings-block", text: t("sync_not_configured") }),
        );
      }

      if (settings) {
        children.push(
          groupHeading(t("sync_key_sync")),
          h("div", { class: "zt-row-group zt-sync-key-block" },
            h("p", { class: "zt-sync-key-hint", text: t("sync_key_sync_hint") }),
            settings.keySyncEnabled
              ? h("div", { class: "zt-sync-key-row" },
                  h("span", { class: "zt-sync-key-state", text: t("sync_key_sync_set") }),
                  textButton(t("sync_key_sync_change"), () => {
                    openSyncPassphraseDialog({
                      changing: true,
                      onSaved: (updated) => {
                        settings = updated;
                        animateFields = false;
                        draw();
                      },
                    });
                  }, { disabled: !canConfigure }),
                  textButton(t("sync_key_sync_remove"), async () => {
                    const ok = await confirmDialog({
                      title: t("sync_key_sync_remove"),
                      body: t("sync_key_sync_hint"),
                      confirmLabel: t("sync_key_sync_remove"),
                      danger: true,
                    });
                    if (!ok) return;
                    try {
                      settings = await b.configureSync({ passphrase: "" });
                      animateFields = false;
                      draw();
                    } catch (error) {
                      toast(error?.message || t("err_generic"), { error: true });
                    }
                  }, { disabled: !canConfigure }))
              : h("div", { class: "zt-sync-key-row" },
                  textButton(t("sync_key_sync_enable"), () => {
                    openSyncPassphraseDialog({
                      changing: false,
                      onSaved: (updated) => {
                        settings = updated;
                        animateFields = false;
                        draw();
                      },
                    });
                  }, { disabled: !canConfigure }))),
        );
      }

      animateFields = false;
      container.replaceChildren(centeredList(children));
    };

    draw();
    return container;
  });
}

function frameTop() {
  setTopbarTitle(null);
  setTopbarActions(null);
  renderShell();
}

// --- Runtime profiles: grouped by runtime, with an editor dialog matching the phone ---

const ROOTFS_RUNTIMES = ["proot", "chroot-ng", "chroot"];

function profileDisplayName(profile) {
  return profile.builtIn || !profile.name ? t("runtime_profile_default") : profile.name;
}

function profileUsageText(count) {
  return count > 0 ? tp("runtime_profile_used_by", count, count) : null;
}

function computeProfileUsage(profiles, environments) {
  const usage = new Map();
  for (const env of environments) {
    if (!ROOTFS_RUNTIMES.includes(env.runtime)) continue;
    const match = profiles.find((p) => p.id === env.profileId && p.runtime === env.runtime)
      ?? profiles.find((p) => p.runtime === env.runtime && (p.builtIn || p.id === `default-${env.runtime}`));
    if (match) usage.set(match.id, (usage.get(match.id) ?? 0) + 1);
  }
  return usage;
}

function isIpv4Literal(token) {
  if (!/^\d{1,3}(\.\d{1,3}){3}$/.test(token)) return false;
  return token.split(".").every((part) => Number(part) <= 255);
}

function isIpv6Literal(token) {
  if (!token.includes(":") || !/^[0-9A-Fa-f:.]+$/.test(token)) return false;
  try {
    new URL(`http://[${token}]`);
    return true;
  } catch {
    return false;
  }
}

function parseDnsServers(text) {
  const tokens = text.split(/[,\s]+/).map((s) => s.trim()).filter(Boolean);
  return tokens.every((token) => isIpv4Literal(token) || isIpv6Literal(token)) ? tokens : null;
}

function isValidBindGuest(path) {
  return path.startsWith("/") && path !== "/";
}

function parsePositiveInt(text, min, max = Infinity) {
  const trimmed = text.trim();
  if (!trimmed) return { valid: true, value: null };
  if (!/^\d+$/.test(trimmed)) return { valid: false, value: null };
  const value = Number(trimmed);
  if (!Number.isSafeInteger(value) || value < min || value > max) return { valid: false, value: null };
  return { valid: true, value };
}

// The spellings Android gives the phone's shared storage; mirrors isSharedStoragePath in the app.
const SHARED_STORAGE_ROOTS = ["/sdcard", "/storage/emulated", "/storage/self", "/mnt/sdcard"];

function isSharedStoragePath(path) {
  const parts = [];
  for (const segment of path.split("/")) {
    if (segment === "" || segment === ".") continue;
    if (segment === "..") parts.pop();
    else parts.push(segment);
  }
  const normalized = "/" + parts.join("/");
  return SHARED_STORAGE_ROOTS.some((root) => normalized === root || normalized.startsWith(`${root}/`));
}

function openBindDialog(onAdd, storageUsable) {
  let host = "";
  let guest = "";
  let readOnly = false;
  let addButton = null;

  const guestHelp = h("span", { class: "field-help is-error" });
  const syncGuestHelp = () => {
    const trimmed = guest.trim();
    const showErr = trimmed.length > 0 && !isValidBindGuest(trimmed);
    guestHelp.textContent = showErr ? t("profile_bind_guest_invalid") : "";
  };
  // A directory in the phone's storage would be bound but unreadable without the grant.
  const hostUnreadable = () => !storageUsable && isSharedStoragePath(host.trim());
  const hostHelp = h("span", { class: "field-help is-error" });
  const syncHostHelp = () => {
    hostHelp.textContent = hostUnreadable() ? t("profile_bind_host_needs_storage") : "";
  };
  const syncAdd = () => {
    if (!addButton) return;
    addButton.disabled = !(host.trim().startsWith("/") && isValidBindGuest(guest.trim()) && !hostUnreadable());
  };

  dialog({
    title: t("profile_bind_add"),
    body: h("div", { class: "zt-dialog-body" },
      field({ label: t("profile_bind_host") }, textInput({
        value: host,
        placeholder: "/sdcard/Projects",
        onInput: (v) => { host = v; syncHostHelp(); syncAdd(); },
      }), hostHelp),
      field({ label: t("profile_bind_guest") }, textInput({
        value: guest,
        placeholder: "/root/projects",
        onInput: (v) => { guest = v; syncGuestHelp(); syncAdd(); },
      }), guestHelp),
      h("div", { class: "zt-row-group" },
        switchRow({
          label: t("profile_bind_read_only"),
          checked: readOnly,
          onChange: (checked) => { readOnly = checked; },
        }))),
    actions: [
      { label: t("cancel") },
      {
        label: t("add"),
        primary: true,
        disabled: true,
        onClick: () => {
          onAdd({ host: host.trim(), guest: guest.trim(), readOnly });
          return true;
        },
      },
    ],
  });
  addButton = document.getElementById("dialogRegion")?.lastElementChild?.querySelector(".dialog-actions .button-primary") ?? null;
}

function openProfileEditor(initial, { isNew, usedBy, editable, deletable }) {
  const draft = {
    id: initial.id ?? null,
    runtime: initial.runtime,
    name: initial.builtIn ? "" : (initial.name ?? ""),
    builtIn: Boolean(initial.builtIn),
    sharedStorage: initial.sharedStorage ?? true,
    binds: (initial.binds ?? []).map((b) => ({ host: b.host, guest: b.guest, readOnly: Boolean(b.readOnly) })),
    dns: [...(initial.dns ?? [])],
    fakeRoot: initial.fakeRoot ?? true,
    isolate: initial.isolate ?? false,
    memoryLimitMb: initial.memoryLimitMb ?? null,
    cpuLimitPercent: initial.cpuLimitPercent ?? null,
    hostname: initial.hostname ?? "",
    readOnlyRoot: initial.readOnlyRoot ?? false,
  };
  let dnsText = draft.dns.join(", ");
  let memoryText = draft.memoryLimitMb != null ? String(draft.memoryLimitMb) : "";
  let cpuText = draft.cpuLimitPercent != null ? String(draft.cpuLimitPercent) : "";
  let saving = false;
  let saveButton = null;

  const chroot = draft.runtime === "chroot";
  const proot = draft.runtime === "proot";
  // Without "All files access" PRoot and chroot-ng cannot read the phone's storage, so its switch
  // and the binds from it do not appear, as on the phone; the saved values stay in the payload.
  const storageUsable = initial.sharedStorageReadable !== false;

  const validation = () => {
    const dnsServers = parseDnsServers(dnsText);
    const memory = parsePositiveInt(memoryText, 1);
    const cpu = parsePositiveInt(cpuText, 1, 100);
    const nameValid = draft.builtIn || draft.name.trim().length > 0;
    return {
      dnsServers,
      memory,
      cpu,
      canSave: editable && !saving && nameValid && dnsServers !== null && memory.valid && cpu.valid,
    };
  };

  const syncSave = () => {
    if (!saveButton) return;
    saveButton.disabled = !validation().canSave;
  };

  const buildPayload = () => {
    const { dnsServers, memory, cpu } = validation();
    const payload = {
      runtime: draft.runtime,
      name: draft.builtIn ? null : draft.name.trim(),
      sharedStorage: Boolean(draft.sharedStorage),
      binds: draft.binds.map((b) => ({ host: b.host, guest: b.guest, readOnly: Boolean(b.readOnly) })),
      dns: dnsServers ?? [],
      fakeRoot: Boolean(draft.fakeRoot),
      isolate: Boolean(draft.isolate),
      memoryLimitMb: memory.value,
      cpuLimitPercent: cpu.value,
      // Hostname only applies when isolated into its own namespace.
      hostname: draft.isolate && draft.hostname.trim() ? draft.hostname.trim() : null,
      readOnlyRoot: Boolean(draft.readOnlyRoot),
    };
    if (!isNew && draft.id) payload.id = draft.id;
    return payload;
  };

  const dnsHelp = h("span", { class: "field-help is-error" });
  const syncDnsHelp = () => {
    const showErr = dnsText.trim().length > 0 && parseDnsServers(dnsText) === null;
    dnsHelp.textContent = showErr ? t("profile_dns_invalid") : "";
  };

  const container = h("div", { class: "zt-dialog-body" });
  const bindsGroup = h("div", { class: "zt-row-group" });
  const hostnameSlot = h("div");

  const renderBinds = () => {
    const rows = draft.binds.map((bind, index) => (!storageUsable && isSharedStoragePath(bind.host)) ? null : actionRow({
      label: bind.guest,
      supporting: facts(bind.host, bind.readOnly ? t("profile_bind_read_only") : null),
      trailing: editable
        ? textButton(t("delete"), () => {
            draft.binds.splice(index, 1);
            renderBinds();
          }, { tone: "danger", iconName: "ic_delete" })
        : h("span"),
    }));
    if (editable) {
      rows.push(actionRow({
        label: t("profile_bind_add"),
        iconName: "ic_add",
        inPlace: true,
        onClick: () => openBindDialog((newBind) => {
          draft.binds.push(newBind);
          renderBinds();
        }, storageUsable),
      }));
    }
    bindsGroup.replaceChildren(...rows.filter(Boolean));
  };

  const renderHostname = () => {
    if (!chroot || !draft.isolate) {
      hostnameSlot.replaceChildren();
      return;
    }
    hostnameSlot.replaceChildren(
      field({ label: t("profile_hostname") }, textInput({
        value: draft.hostname,
        placeholder: t("profile_hostname_hint"),
        attrs: editable ? {} : { disabled: "" },
        onInput: (v) => { draft.hostname = v; },
      })),
    );
  };

  let closeDialog = () => {};

  const buildBody = (close) => {
    closeDialog = close;
    const switches = storageUsable
      ? [
          switchRow({
            label: t("profile_storage"),
            supporting: t("profile_storage_body"),
            checked: draft.sharedStorage,
            disabled: !editable,
            onChange: (v) => { draft.sharedStorage = v; },
          }),
        ]
      : [];
    if (proot) {
      switches.push(switchRow({
        label: t("profile_fake_root"),
        supporting: t("profile_fake_root_body"),
        checked: draft.fakeRoot,
        disabled: !editable,
        onChange: (v) => { draft.fakeRoot = v; },
      }));
    }
    if (chroot) {
      switches.push(
        switchRow({
          label: t("profile_isolate"),
          supporting: t("profile_isolate_body"),
          checked: draft.isolate,
          disabled: !editable,
          onChange: (v) => {
            draft.isolate = v;
            renderHostname();
          },
        }),
        switchRow({
          label: t("profile_read_only_root"),
          supporting: t("profile_read_only_root_body"),
          checked: draft.readOnlyRoot,
          disabled: !editable,
          onChange: (v) => { draft.readOnlyRoot = v; },
        }),
      );
    }

    renderBinds();
    syncDnsHelp();
    renderHostname();

    const currentName = draft.name.trim() || t("runtime_profile_default");
    const children = [
      h("p", { class: "zt-dialog-text", text: runtimeLabel(draft.runtime) }),
      draft.builtIn
        ? h("p", { class: "zt-row-label", text: t("runtime_profile_default") })
        : field({ label: t("runtime_profile_name") }, textInput({
            value: draft.name,
            attrs: editable ? {} : { disabled: "" },
            onInput: (v) => { draft.name = v; syncSave(); },
          })),
      usedBy > 1 ? h("p", { class: "zt-dialog-text", text: tp("runtime_profile_shared", usedBy, usedBy) }) : null,
      switches.length > 0 ? h("div", { class: "zt-row-group" }, switches) : null,
      groupHeading(t("profile_binds")),
      bindsGroup,
      field({ label: t("profile_dns") }, textInput({
        value: dnsText,
        placeholder: t("profile_dns_hint"),
        attrs: editable ? {} : { disabled: "" },
        onInput: (v) => { dnsText = v; syncDnsHelp(); syncSave(); },
      }), dnsHelp),
      chroot
        ? [
            field({ label: t("profile_memory") }, textInput({
              value: memoryText,
              placeholder: t("profile_no_limit"),
              type: "number",
              attrs: { min: "1", step: "1", ...(editable ? {} : { disabled: "" }) },
              onInput: (v) => { memoryText = v; syncSave(); },
            })),
            field({ label: t("profile_cpu") }, textInput({
              value: cpuText,
              placeholder: t("profile_no_limit"),
              type: "number",
              attrs: { min: "1", max: "100", step: "1", ...(editable ? {} : { disabled: "" }) },
              onInput: (v) => { cpuText = v; syncSave(); },
            })),
            hostnameSlot,
          ]
        : null,
      !isNew && editable
        ? h("div", { class: "zt-row-group zt-manage" },
            actionRow({
              label: t("runtime_profile_copy"),
              iconName: "ic_copy",
              inPlace: true,
              onClick: () => {
                const base = buildPayload();
                closeDialog();
                openProfileEditor(
                  { ...base, id: null, builtIn: false, name: t("runtime_profile_copy_name", currentName) },
                  { isNew: true, usedBy: 0, editable, deletable },
                );
              },
            }),
            !draft.builtIn && deletable
              ? actionRow({
                  label: t("runtime_profile_delete"),
                  iconName: "ic_delete",
                  danger: true,
                  inPlace: true,
                  onClick: async () => {
                    const confirmed = await confirmDialog({
                      title: t("runtime_profile_delete_confirm", profileDisplayName(initial)),
                      body: t("runtime_profile_delete_body"),
                      confirmLabel: t("delete"),
                      danger: true,
                    });
                    if (!confirmed) return;
                    try {
                      await backend().deleteProfile(initial.id);
                      closeDialog();
                      profilesPage();
                    } catch (error) {
                      toast(error?.message || t("err_generic"), { error: true });
                    }
                  },
                })
              : null)
        : null,
    ];

    container.replaceChildren(...children.flat().filter(Boolean));
    return container;
  };

  const actions = [{ label: t(editable ? "cancel" : "close") }];
  if (editable) {
    actions.push({
      label: t("save"),
      primary: true,
      disabled: !validation().canSave,
      onClick: () => {
        if (!validation().canSave) return false;
        saving = true;
        syncSave();
        backend().saveProfile(buildPayload())
          .then(() => {
            closeDialog();
            profilesPage();
          })
          .catch((error) => {
            saving = false;
            syncSave();
            toast(error?.message || t("err_generic"), { error: true });
          });
        return false;
      },
    });
  }

  dialog({
    title: t(isNew ? "runtime_profile_new" : "runtime_profile_edit"),
    wide: true,
    body: buildBody,
    actions,
  });
  saveButton = document.getElementById("dialogRegion")?.lastElementChild?.querySelector(".dialog-actions .button-primary") ?? null;
  syncSave();
}

function profilesPage() {
  return mountPage(async () => {
    const b = backend();
    const [profiles, environments] = await Promise.all([
      b.listProfiles(),
      can(b, "environments") && supports(b, "environments/list")
        ? b.listEnvironments().catch(loggedFallback([]))
        : [],
    ]);
    frameTop();
    const usage = computeProfileUsage(profiles, environments);
    const editable = can(b, "profiles", "operate") && supports(b, "profiles/save");
    const deletable = can(b, "profiles", "manage") && supports(b, "profiles/delete");

    const sections = ROOTFS_RUNTIMES.map((runtime) => {
      const group = profiles.filter((p) => p.runtime === runtime);
      const rows = group.map((profile) => actionRow({
        label: profileDisplayName(profile),
        value: profileUsageText(usage.get(profile.id) ?? 0),
        inPlace: true,
        onClick: () => openProfileEditor(profile, {
          isNew: false,
          usedBy: usage.get(profile.id) ?? 0,
          editable,
          deletable,
        }),
      }));
      if (editable) {
        rows.push(actionRow({
          label: t("runtime_profile_new"),
          iconName: "ic_add",
          inPlace: true,
          onClick: () => openProfileEditor(
            {
              id: null, runtime, name: "", builtIn: false,
              sharedStorage: true, binds: [], dns: [], fakeRoot: true,
              isolate: false, memoryLimitMb: null, cpuLimitPercent: null,
              hostname: null, readOnlyRoot: false,
            },
            { isNew: true, usedBy: 0, editable, deletable },
          ),
        }));
      }
      return [
        groupHeading(runtimeLabel(runtime)),
        h("div", { class: "zt-row-group" }, rows),
      ];
    });

    return h("div", { class: "zt-page zt-settings" }, centeredList(sections.flat()));
  });
}

// --- AI assistant: switch, connection editor (format, address, model, write-only API key,
// optional context length), connection check and removal, and confirmation settings.

const APPROVALS = [
  ["read-only", "ai_approval_read_only"],
  ["every", "ai_approval_every"],
  ["none", "ai_approval_none"],
];

const AI_FORMATS = [
  { id: "openai", label: "ai_format_openai", description: "ai_format_openai_body", addressHint: "ai_address_hint_openai" },
  { id: "anthropic", label: "ai_format_anthropic", description: "ai_format_anthropic_body", addressHint: "ai_address_hint_anthropic" },
];

const AI_FAILURES = {
  no_key: "ai_check_no_key",
  key_unreadable: "ai_fail_key_unreadable",
  no_connection: "ai_fail_no_connection",
  unreachable: "ai_fail_unreachable",
  timeout: "ai_fail_timeout",
  unauthorized: "ai_fail_unauthorized",
  rate_limited: "ai_fail_rate_limited",
  rejected: "ai_fail_rejected",
  server: "ai_fail_server",
  malformed: "ai_fail_malformed",
  unexpected: "ai_fail_unexpected",
};

function isLocalNetworkHost(host) {
  const ipv4 = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(host);
  if (ipv4) {
    const octets = ipv4.slice(1).map(Number);
    if (octets.some((n) => n > 255)) return false;
    const [a, b] = octets;
    // 100.64.0.0/10 is carrier-grade NAT, where Tailscale and similar overlay networks address peers.
    return a === 127 || a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168) || (a === 169 && b === 254) ||
      (a === 100 && b >= 64 && b <= 127);
  }
  // Suffixes reserved for local or private networks, Tailscale MagicDNS included; mirrors the app.
  if ([".local", ".home.arpa", ".lan", ".internal", ".ts.net"].some((s) => host.endsWith(s) && host.length > s.length)) return true;
  if (!host.includes(":")) return false;
  const lower = host.toLowerCase();
  return lower === "::1" || lower === "0:0:0:0:0:0:0:1" || /^f[cd][0-9a-f]{2}:/.test(lower) || /^fe[89ab][0-9a-f]:/.test(lower);
}

function isValidAiAddress(address) {
  const trimmed = address.trim();
  if (!trimmed) return false;
  let url;
  try {
    url = new URL(trimmed);
  } catch {
    return false;
  }
  const host = url.hostname.replace(/^\[|\]$/g, "").replace(/\.$/, "").toLowerCase();
  if (!host) return false;
  if (url.protocol === "https:") return true;
  if (url.protocol === "http:") return host === "localhost" || isLocalNetworkHost(host);
  return false;
}

function renderCheckResult(container, state) {
  container.className = `zt-ai-check-result${state.kind === "none" ? " is-empty" : ""}`;
  if (state.kind === "none") {
    container.replaceChildren();
    return;
  }
  if (state.kind === "checking") {
    container.replaceChildren(h("span", { class: "zt-spinner" }), h("span", { text: t("ai_testing") }));
    return;
  }
  if (state.kind === "ok") {
    container.replaceChildren(
      h("span", { class: "zt-ai-check-dot" }),
      h("span", { text: t("ai_check_ok", state.latencyMs) }),
    );
    return;
  }
  const key = AI_FAILURES[state.failure] ?? "ai_fail_unexpected";
  container.replaceChildren(h("span", { class: "is-error", text: t(key) }));
}

function aiConnectionSummary({ connection, editable, checkable, onEdit, onRemoved }) {
  let checkState = { kind: "none" };
  const resultEl = h("div", { class: "zt-ai-check-result is-empty" });
  const testBtn = textButton(t("ai_test"), async () => {
    checkState = { kind: "checking" };
    renderCheckResult(resultEl, checkState);
    testBtn.disabled = true;
    try {
      const res = await backend().aiCheck();
      checkState = res?.ok
        ? { kind: "ok", latencyMs: res.latencyMs ?? 0 }
        : { kind: "failed", failure: res?.failure ?? "unexpected" };
    } catch (error) {
      toast(error?.message || t("err_generic"), { error: true });
      checkState = { kind: "none" };
    } finally {
      testBtn.disabled = !checkable;
      renderCheckResult(resultEl, checkState);
    }
  }, { disabled: !checkable });

  const removeBtn = textButton(t("ai_remove_connection"), async () => {
    const confirmed = await confirmDialog({
      title: t("ai_remove_title"),
      body: t("ai_remove_body"),
      confirmLabel: t("ai_remove_connection"),
      danger: true,
    });
    if (!confirmed) return;
    try {
      const next = await backend().aiModify({ connection: null });
      onRemoved(next);
    } catch (error) {
      toast(error?.message || t("err_generic"), { error: true });
    }
  }, { tone: "danger", disabled: !editable });

  const fmt = AI_FORMATS.find((f) => f.id === connection.format) ?? AI_FORMATS[0];
  const rows = [
    infoRow(t("ai_format"), t(fmt.label)),
    infoRow(t("ai_address"), connection.address ?? ""),
    infoRow(t("ai_model"), connection.model ?? ""),
    infoRow(t("ai_api_key"), t(connection.apiKeySet ? "ai_key_saved" : "ai_key_not_set")),
  ];
  if (connection.contextLength != null) {
    rows.push(infoRow(t("ai_context_length"), String(connection.contextLength)));
  }

  return h("div", { class: "zt-row-group" },
    h("div", { class: "zt-ai-summary-rows" }, rows),
    resultEl,
    h("div", { class: "zt-ai-summary-actions" },
      removeBtn,
      h("div", { class: "zt-ai-summary-right" },
        textButton(t("ai_edit_connection"), onEdit, { disabled: !editable }),
        testBtn)));
}

function aiConnectionForm({ saved, editable, checkable, canListModels, onCancel, onSaved }) {
  let format = saved?.format ?? AI_FORMATS[0].id;
  const priorFor = (fmt) => (saved && saved.format === fmt ? saved : null);
  let prior = priorFor(format);
  let address = prior?.address ?? "";
  let model = prior?.model ?? "";
  let apiKey = "";
  let contextText = prior?.contextLength != null ? String(prior.contextLength) : "";
  let showKey = false;
  let models = null;
  let loadingModels = false;
  let menuOpen = false;
  let testing = false;
  let saving = false;
  let checkState = { kind: "none" };

  const formatDescEl = h("p", { class: "field-help" });
  const formatSegmentWrap = h("div");

  const addressInput = textInput({
    value: address,
    type: "url",
    attrs: { autocomplete: "off", spellcheck: "false" },
    onInput: (v) => {
      address = v.trim();
      models = null;
      menuOpen = false;
      clearCheck();
      sync();
    },
  });
  const addressErrEl = h("span", { class: "field-help is-error", hidden: true });

  const modelInput = textInput({
    value: model,
    placeholder: t("ai_model_hint"),
    attrs: { autocomplete: "off", spellcheck: "false" },
    onInput: (v) => {
      model = v.trim();
      clearCheck();
      sync();
    },
  });
  const modelBtn = h("button", {
    class: "zt-ai-input-btn",
    type: "button",
    attrs: { "aria-label": t("ai_choose_model") },
  }, appIcon("ic_expand_more"));
  const modelMenu = h("div", { class: "zt-ai-model-menu", role: "listbox", hidden: true });

  const keyInput = textInput({
    value: apiKey,
    type: "password",
    attrs: { autocomplete: "off" },
    onInput: (v) => {
      apiKey = v.trim();
      clearCheck();
      sync();
    },
  });
  const keyToggleBtn = h("button", {
    class: "zt-ai-input-btn",
    type: "button",
    attrs: { "aria-label": t("ai_show_key") },
  }, appIcon("ic_visibility"));

  const contextInput = textInput({
    value: contextText,
    type: "number",
    attrs: { min: "1", step: "1", inputmode: "numeric" },
    onInput: (v) => {
      contextText = v.trim();
      sync();
    },
  });
  const contextErrEl = h("span", { class: "field-help is-error", hidden: true });

  const resultEl = h("div", { class: "zt-ai-check-result is-empty" });

  function clearCheck() {
    if (checkState.kind !== "none") {
      checkState = { kind: "none" };
      renderCheckResult(resultEl, checkState);
    }
  }

  function parseContextLength() {
    if (!contextText) return { valid: true, value: null };
    if (!/^[1-9]\d*$/.test(contextText)) return { valid: false, value: null };
    const n = Number(contextText);
    return Number.isSafeInteger(n) && n > 0 ? { valid: true, value: n } : { valid: false, value: null };
  }

  function renderFormat() {
    const idx = Math.max(0, AI_FORMATS.findIndex((f) => f.id === format));
    const fmt = AI_FORMATS[idx];
    formatSegmentWrap.replaceChildren(
      segmented(AI_FORMATS.map((f) => ({ label: t(f.label) })), idx, (nextIdx) => {
        const nextFormat = AI_FORMATS[nextIdx].id;
        if (nextFormat === format) return;
        format = nextFormat;
        prior = priorFor(format);
        address = prior?.address ?? "";
        model = prior?.model ?? "";
        apiKey = "";
        contextText = prior?.contextLength != null ? String(prior.contextLength) : "";
        models = null;
        menuOpen = false;
        addressInput.value = address;
        modelInput.value = model;
        keyInput.value = "";
        contextInput.value = contextText;
        clearCheck();
        renderFormat();
        sync();
      }),
    );
    formatDescEl.textContent = t(fmt.description);
    addressInput.placeholder = t(fmt.addressHint);
    keyInput.placeholder = prior?.apiKeySet ? "••••••••••••" : "";
  }

  function renderModelMenu() {
    modelMenu.hidden = !menuOpen;
    if (!menuOpen) {
      modelMenu.replaceChildren();
      return;
    }
    const items = (models ?? []).map((name) => {
      const selected = name === model;
      const btn = h("button", {
        class: `zt-ai-model-item${selected ? " is-selected" : ""}`,
        type: "button",
        role: "option",
        attrs: { "aria-selected": String(selected) },
      }, h("span", { text: name }), selected ? appIcon("ic_check", "zt-icon is-small") : null);
      btn.addEventListener("click", () => {
        model = name;
        modelInput.value = name;
        menuOpen = false;
        clearCheck();
        renderModelMenu();
        sync();
      });
      return btn;
    });
    modelMenu.replaceChildren(...items);
  }

  modelBtn.addEventListener("click", async () => {
    if (!isValidAiAddress(address) || !canListModels || loadingModels) return;
    if (models !== null) {
      menuOpen = !menuOpen;
      renderModelMenu();
      return;
    }
    loadingModels = true;
    const requestedFormat = format;
    const requestedAddress = address;
    const typedKey = apiKey || undefined;
    sync();
    try {
      const found = await backend().aiModels({
        format: requestedFormat,
        address: requestedAddress,
        ...(typedKey ? { apiKey: typedKey } : {}),
      });
      if (format === requestedFormat && address === requestedAddress) {
        models = Array.isArray(found) ? found : [];
        menuOpen = models.length > 0;
        renderModelMenu();
      }
    } catch (error) {
      toast(error?.message || t("err_generic"), { error: true });
    } finally {
      loadingModels = false;
      sync();
    }
  });

  keyToggleBtn.addEventListener("click", () => {
    showKey = !showKey;
    keyInput.type = showKey ? "text" : "password";
    keyToggleBtn.setAttribute("aria-label", t(showKey ? "ai_hide_key" : "ai_show_key"));
    keyToggleBtn.replaceChildren(appIcon(showKey ? "ic_visibility_off" : "ic_visibility"));
  });

  const testBtn = textButton(t("ai_test"), async () => {
    if (testing) return;
    testing = true;
    checkState = { kind: "checking" };
    renderCheckResult(resultEl, checkState);
    sync();
    try {
      const res = await backend().aiCheck({
        format,
        address,
        model,
        ...(apiKey ? { apiKey } : {}),
      });
      checkState = res?.ok
        ? { kind: "ok", latencyMs: res.latencyMs ?? 0 }
        : { kind: "failed", failure: res?.failure ?? "unexpected" };
    } catch (error) {
      toast(error?.message || t("err_generic"), { error: true });
      checkState = { kind: "none" };
    } finally {
      testing = false;
      renderCheckResult(resultEl, checkState);
      sync();
    }
  });

  const saveBtn = filledButton(t("ai_save"), async () => {
    if (saving) return;
    const ctx = parseContextLength();
    if (!ctx.valid) return;
    saving = true;
    sync();
    try {
      const conn = {
        format,
        address,
        model,
        contextLength: ctx.value,
        ...(apiKey ? { apiKey } : {}),
      };
      const next = await backend().aiModify({ connection: conn });
      onSaved(next);
    } catch (error) {
      toast(error?.message || t("err_generic"), { error: true });
      saving = false;
      sync();
    }
  });

  function sync() {
    const addressValid = isValidAiAddress(address);
    const showAddrErr = address.length > 0 && !addressValid;
    addressInput.classList.toggle("is-error", showAddrErr);
    addressErrEl.hidden = !showAddrErr;
    addressErrEl.textContent = showAddrErr ? t("ai_address_invalid") : "";

    const ctx = parseContextLength();
    contextInput.classList.toggle("is-error", !ctx.valid);
    contextErrEl.hidden = ctx.valid;
    contextErrEl.textContent = ctx.valid ? "" : t("ai_context_length_invalid");

    modelBtn.disabled = !addressValid || !canListModels || loadingModels;
    modelBtn.replaceChildren(loadingModels ? h("span", { class: "zt-spinner" }) : appIcon("ic_expand_more"));
    if (!addressValid && menuOpen) {
      menuOpen = false;
      renderModelMenu();
    }

    const hasKey = apiKey.length > 0 || prior?.apiKeySet === true;
    const ready = addressValid && model.length > 0 && hasKey;
    const changed = !saved
      || format !== saved.format
      || address !== saved.address
      || model !== saved.model
      || ctx.value !== (saved.contextLength ?? null)
      || apiKey.length > 0;

    testBtn.disabled = !ready || testing || !checkable;
    saveBtn.disabled = !editable || !ready || !ctx.valid || !changed || saving;
  }

  const modelBox = h("div", { class: "zt-ai-model-box" },
    h("div", { class: "zt-ai-input-wrap" }, modelInput, modelBtn),
    modelMenu);
  const onDocClick = (event) => {
    if (!menuOpen) return;
    if (!modelBox.isConnected) {
      document.removeEventListener("click", onDocClick);
      return;
    }
    if (!modelBox.contains(event.target)) {
      menuOpen = false;
      renderModelMenu();
    }
  };
  document.addEventListener("click", onDocClick);

  renderFormat();
  sync();

  return h("div", { class: "zt-row-group zt-ai-form" },
    h("div", { class: "zt-ai-format-wrap" },
      h("div", { class: "zt-field-label", text: t("ai_format") }),
      formatSegmentWrap,
      formatDescEl),
    field({ label: t("ai_address") }, addressInput, addressErrEl),
    field({ label: t("ai_model") }, modelBox),
    field({ label: t("ai_api_key") },
      h("div", { class: "zt-ai-input-wrap" }, keyInput, keyToggleBtn)),
    field({ label: t("ai_context_length_optional") }, contextInput, contextErrEl),
    resultEl,
    h("div", { class: "zt-ai-form-actions" },
      onCancel ? textButton(t("cancel"), onCancel) : null,
      testBtn,
      saveBtn));
}

function aiPage() {
  let editing = false;
  return mountPage(async () => {
    let ai = await backend().aiRead();
    frameTop();
    const container = h("div", { class: "zt-page zt-settings" });

    const draw = () => {
      const editable = supports(backend(), "ai/modify");
      const checkable = supports(backend(), "ai/check");
      const canListModels = supports(backend(), "ai/models");
      const update = async (patch) => {
        try {
          ai = await backend().aiModify(patch);
        } catch (error) {
          toast(error?.message || t("err_generic"), { error: true });
        }
        draw();
      };

      const children = [
        h("div", { class: "zt-row-group" },
          switchRow({
            label: t("ai_enable"),
            supporting: t("ai_enable_body"),
            checked: ai.enabled,
            disabled: !editable,
            onChange: (on) => update({ enabled: on }),
          })),
      ];

      if (ai.enabled) {
        children.push(groupHeading(t("ai_connection")));
        const showForm = editing || !ai.connection;
        if (showForm) {
          children.push(aiConnectionForm({
            saved: ai.connection,
            editable,
            checkable,
            canListModels,
            onCancel: ai.connection ? () => { editing = false; draw(); } : null,
            onSaved: (next) => { ai = next; editing = false; draw(); },
          }));
        } else {
          children.push(aiConnectionSummary({
            connection: ai.connection,
            editable,
            checkable,
            onEdit: () => { editing = true; draw(); },
            onRemoved: (next) => { ai = next; editing = false; draw(); },
          }));
        }

        children.push(groupHeading(t("ai_approval")), h("div", { class: "zt-row-group" },
          APPROVALS.map(([id, label]) => {
            // Running everything unasked is full access for the AI, marked and confirmed the
            // way full access is on the phone.
            const full = id === "none";
            const row = choiceRow({
              label: t(full ? "access_full_access" : label),
              selected: ai.approval === id,
              disabled: !editable,
              onClick: async () => {
                if (full && ai.approval !== id) {
                  const accepted = await confirmDialog({
                    title: t("access_full_access_risk_title"),
                    body: t("access_full_access_risk_body"),
                    confirmLabel: t("access_full_access_accept"),
                  });
                  if (!accepted) return;
                }
                update({ approval: id });
              },
            });
            if (full) row.append(h("span", { class: "zt-row-trail zt-access-warn-icon" }, appIcon("ic_warning", "zt-access-warn")));
            return row;
          })));

        children.push(groupHeading(t("ai_in_terminal")), h("div", { class: "zt-row-group" },
          switchRow({
            label: t("ai_send_context"),
            supporting: t("ai_send_context_body"),
            checked: ai.sendContext,
            disabled: !editable,
            onChange: (on) => update({ sendContext: on }),
          })));
      }

      container.replaceChildren(centeredList(children));
    };

    draw();
    return container;
  });
}

export const syncRoute = { title: () => t("sync"), parent: "/settings", render: syncPage };
export const profilesRoute = { title: () => t("runtime_profiles"), parent: "/settings", render: profilesPage };
export const aiRoute = { title: () => t("ai_assistant"), parent: "/settings", render: aiPage };
