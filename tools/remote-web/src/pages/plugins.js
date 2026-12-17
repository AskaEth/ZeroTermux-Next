// Plugins destination — mirrors plugins/ui/PluginScreens.kt (market + detail)
// and plugins/ui/PluginPageSheet.kt (the component-model page renderer). The
// page stack rides the hash router: OpenPage pushes a route, Back/close pops
// it, and each entry keeps its values while it stays on the stack.

import {
  h, appIcon, centeredList, sectionHeading, actionRow, textButton,
  choiceRow, switchRow, confirmDialog, dialog, toast, field, textInput, infoRow,
} from "../ui.js";
import { t, facts, currentLanguage } from "../i18n.js";
import { store } from "../store.js";
import { can, supports } from "../backend.js";
import { navigate } from "../router.js";
import { setTopbarTitle, setTopbarActions, renderShell } from "../shell.js";
import { mountPage, distributionIcon, loggedFallback } from "./common.js";

const backend = () => store.backend;
const REPOSITORY_URL = "https://github.com/ixcmstudio/ZeroTermux-Plugin";
const SCRIPT_HOST_RUNTIMES = new Set(["termux", "proot", "chroot-ng", "chroot", "plugin"]);

// --- shared plugin helpers ----------------------------------------------------

/** LocalizedText.resolve(): full tag → language part → en → first value. */
export function localized(text) {
  if (text == null) return "";
  if (typeof text === "string") return text;
  if (typeof text !== "object") return String(text);
  const lang = currentLanguage();
  const tag = document.documentElement.lang || lang;
  return text[tag] ?? text[tag.split("-")[0]] ?? text[lang] ?? text.en ?? Object.values(text)[0] ?? "";
}

/** compareVersions: semantic-version order; unparseable versions compare equal. */
export function compareVersions(a, b) {
  const parse = (v) => {
    const m = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$/.exec(String(v ?? ""));
    return m ? { core: [m[1], m[2], m[3]].map(Number), pre: m[4] ? m[4].split(".") : [] } : null;
  };
  const va = parse(a), vb = parse(b);
  if (!va || !vb) return 0;
  for (let i = 0; i < 3; i++) {
    if (va.core[i] !== vb.core[i]) return va.core[i] < vb.core[i] ? -1 : 1;
  }
  if (va.pre.length === 0 && vb.pre.length === 0) return 0;
  if (va.pre.length === 0) return 1;
  if (vb.pre.length === 0) return -1;
  for (let i = 0; i < Math.min(va.pre.length, vb.pre.length); i++) {
    const x = va.pre[i], y = vb.pre[i];
    const xn = /^\d+$/.test(x), yn = /^\d+$/.test(y);
    if (xn && yn) {
      const d = Number(x) - Number(y);
      if (d) return d < 0 ? -1 : 1;
    } else if (xn !== yn) return xn ? -1 : 1;
    else if (x !== y) return x < y ? -1 : 1;
  }
  return va.pre.length === vb.pre.length ? 0 : va.pre.length < vb.pre.length ? -1 : 1;
}

export function updateAvailable(entry) {
  const install = entry.installed;
  return install != null && compareVersions(install.version, entry.version) < 0;
}

function envWords(env) {
  const words = new Set();
  const dist = String(env.distribution ?? "").toLowerCase().replace(/[^a-z]/g, "");
  if (dist) words.add(dist === "opensuse" ? "opensuse" : dist);
  if (env.runtime === "termux") words.add("termux");
  if (env.osId) words.add(String(env.osId).toLowerCase());
  return words;
}

/** PluginEntry.appliesTo: os-release words, runtimes, and a script host unless data-only. */
export function pluginAppliesToEnv(entry, env) {
  if (entry.environments != null) {
    const words = envWords(env);
    const declared = new Set(entry.environments.map((w) => String(w).toLowerCase()));
    let matched = false;
    for (const word of words) if (declared.has(word)) { matched = true; break; }
    // "termux" also covers the native environment's runtime.
    if (!matched && !(env.runtime === "termux" && declared.has("termux"))) return false;
  }
  if (entry.runtimes != null && !entry.runtimes.includes(env.runtime)) return false;
  return entry.dataOnly === true || SCRIPT_HOST_RUNTIMES.has(env.runtime);
}

/** The user's install scope: null = every applicable environment. */
export function pluginScopeAllows(entry, env) {
  const scope = entry.installed?.environments;
  return scope == null || scope.includes(env.id);
}

/** worksInText(): only the restrictions the plugin declares are named. */
function worksInText(entry) {
  const parts = [];
  if (entry.environments != null && entry.environments.length) {
    parts.push(entry.environments.map(envWordLabel).join(t("list_separator")));
  }
  if (entry.runtimes != null && entry.runtimes.length) {
    parts.push(entry.runtimes.map(runtimeShort).join(t("list_separator")));
  }
  return parts.length ? facts(...parts) : t("all_environments");
}

const ENV_WORD_KEYS = new Set([
  "debian", "ubuntu", "alpine", "kali", "arch", "fedora", "rocky",
  "opensuse", "openeuler", "void",
]);

function envWordLabel(word) {
  const w = String(word).toLowerCase();
  if (w === "termux") return t("native_environment");
  if (ENV_WORD_KEYS.has(w)) {
    const value = t(`distro_${w}`);
    return value === `distro_${w}` ? w : value;
  }
  return w;
}

function runtimeShort(runtime) {
  const key = `runtime_${String(runtime).replace(/-/g, "_")}_short`;
  const value = t(key);
  return value === key ? String(runtime) : value;
}

/** PluginIcon: accent letter tile; a named icon renders when the wire provides one. */
export function pluginIcon(entry, size = 44) {
  const wrap = h("span", {
    class: "zt-plugin-icon",
    style: { width: `${size}px`, height: `${size}px` },
  });
  const name = localized(entry.name) || entry.id || "?";
  if (entry.icon) {
    wrap.append(appIcon(`ic_${entry.icon}`, "zt-plugin-icon-glyph"));
  } else {
    wrap.append(h("span", { class: "zt-plugin-icon-letter", text: name.slice(0, 1).toUpperCase() }));
  }
  return wrap;
}

function originTag(origin) {
  if (origin === "official") return t("origin_official");
  if (origin === "community") return t("origin_community");
  return null;
}

// --- market -------------------------------------------------------------------

const FILTERS = [
  ["all", () => t("filter_all")],
  ["installed", () => t("filter_installed")],
  ["updates", () => t("filter_updates")],
];

export function pluginsPage() {
  return mountPage(async () => {
    const b = backend();
    const [catalog, installed, envs] = await Promise.all([
      can(b, "plugins") ? b.pluginCatalog().catch(loggedFallback(null)) : Promise.resolve(null),
      can(b, "plugins") ? b.listPlugins().catch(loggedFallback([])) : Promise.resolve([]),
      can(b, "environments") ? b.listEnvironments().catch(loggedFallback([])) : Promise.resolve([]),
    ]);
    return marketView({ catalog, installed, envs });
  });
}

// Which top-bar card is open; like the phone, none until one is chosen, and the same
// button closes it again. Kept across re-renders of the market.
let openMarketCard = null;

function marketView({ catalog, installed, envs }) {
  setTopbarTitle(null);
  const cardSlots = new Map();
  const toggleCard = (id) => {
    openMarketCard = openMarketCard === id ? null : id;
    cardSlots.forEach((slot, key) => slot.classList.toggle("is-open", key === openMarketCard));
    toggles.forEach((btn, key) => btn.setAttribute("aria-pressed", String(key === openMarketCard)));
  };
  const toggles = new Map();
  const toggleButton = (id, iconName, label) => {
    const btn = h("button", {
      class: "icon-button", type: "button",
      attrs: { "aria-label": label, "aria-pressed": String(openMarketCard === id), title: label },
    }, appIcon(iconName));
    btn.addEventListener("click", () => toggleCard(id));
    toggles.set(id, btn);
    return btn;
  };
  const actions = h("div", { class: "zt-topbar-actions-inner" });
  if (supports(backend(), "plugins/install-file")) actions.append(toggleButton("install", "ic_add", t("plugin_add")));
  actions.append(toggleButton("upload", "ic_cloud_upload", t("plugin_upload")));
  setTopbarActions(actions);
  renderShell();
  // A card folds open under the top bar instead of always taking the first screen.
  const cardSlot = (id, card) => {
    const slot = h("div", { class: `zt-market-slot ${openMarketCard === id ? "is-open" : ""}` }, h("div", {}, card));
    cardSlots.set(id, slot);
    return slot;
  };

  const state = catalog?.state ?? "ready";
  const entries = catalog?.entries ?? [];
  const installById = new Map(installed.map((p) => [p.id, p.installed ?? p]));
  // Entries the catalog lacks still show when installed (local plugins).
  const merged = [...entries];
  const seen = new Set(merged.map((e) => e.id));
  for (const p of installed) {
    if (!seen.has(p.id)) merged.push({ ...p, installed: p.installed ?? null });
  }

  let query = "";
  let filter = "all";
  let mineOnly = false;
  const listEl = h("div", { class: "zt-plugin-list" });

  function renderList() {
    const q = query.trim().toLowerCase();
    const shown = merged.filter((entry) => {
      const install = installById.get(entry.id) ?? entry.installed;
      const matchesFilter = filter === "all" ? true
        : filter === "installed" ? install != null
        : install != null && updateAvailable({ ...entry, installed: install });
      const matchesMine = !mineOnly || envs.some((env) => pluginAppliesToEnv(entry, env) && pluginScopeAllows({ ...entry, installed: install }, env));
      const haystack = `${localized(entry.name)} ${localized(entry.summary)}`.toLowerCase();
      return matchesFilter && matchesMine && (!q || haystack.includes(q));
    });
    listEl.replaceChildren();
    if (shown.length === 0) {
      listEl.append(h("p", { class: "zt-plugin-empty-note", text: t("plugin_no_results") }));
      return;
    }
    shown.forEach((entry, i) => {
      listEl.append(pluginRow(entry, installById.get(entry.id) ?? entry.installed, i === shown.length - 1));
    });
  }

  // Search field.
  const search = h("input", {
    class: "field-input zt-plugin-search", type: "search",
    placeholder: t("plugin_search"), attrs: { "aria-label": t("plugin_search") },
  });
  search.addEventListener("input", () => { query = search.value; renderList(); });

  // Filter chips.
  const chips = h("div", { class: "zt-plugin-chips" });
  const chipButtons = [];
  for (const [id, label] of FILTERS) {
    const btn = h("button", { class: "zt-chip", type: "button", text: label() });
    btn.addEventListener("click", () => {
      filter = id;
      chipButtons.forEach(([fid, el]) => el.classList.toggle("is-active", fid === id));
      mineChip.classList.toggle("is-active", mineOnly);
      renderList();
    });
    chipButtons.push([id, btn]);
    chips.append(btn);
  }
  const mineChip = h("button", { class: "zt-chip", type: "button", text: t("plugin_for_my_environments") });
  mineChip.addEventListener("click", () => {
    mineOnly = !mineOnly;
    mineChip.classList.toggle("is-active", mineOnly);
    renderList();
  });
  chips.append(mineChip);
  chipButtons[0][1].classList.add("is-active");

  const children = [];

  // Top-bar cards: install from file (browser upload) and upload steps.
  if (supports(backend(), "plugins/install-file")) {
    children.push(cardSlot("install", marketCard({
      iconName: "ic_file_import",
      title: t("plugin_install_from_file"),
      body: t("plugin_install_from_file_body"),
      onClick: () => {
        const input = h("input", { type: "file", attrs: { accept: "*/*" } });
        input.addEventListener("change", async () => {
          const file = input.files?.[0];
          if (!file) return;
          try {
            const result = await backend().installPluginFile(file);
            toast(result?.name ? t("plugin_installed_toast", localized(result.name) ?? result.name) : t("plugin_done"));
            pluginsPage();
          } catch (error) {
            toast(error?.message || t("err_generic"), { error: true });
          }
        });
        input.click();
      },
    })));
  }
  children.push(cardSlot("upload", marketCard({
    iconName: "ic_cloud_upload",
    title: t("plugin_upload"),
    body: t("plugin_upload_body"),
    onClick: () => dialog({
      title: t("plugin_upload"),
      body: h("div", { class: "zt-dialog-body" },
        h("p", { class: "zt-dialog-text", text: t("plugin_upload_steps") }),
        h("a", { class: "zt-link", href: REPOSITORY_URL, target: "_blank", rel: "noopener", text: t("plugin_open_repository") })),
      actions: [{ label: t("close") }],
    }),
  })));

  // Catalog state lines.
  if (state === "unreachable" || state === "failed" || catalog == null && can(backend(), "plugins")) {
    children.push(h("div", { class: "zt-plugin-catalog-note is-error" },
      h("span", { text: t("catalog_unreachable") }),
      textButton(t("retry"), () => pluginsPage(), { tone: "muted" })));
  } else if (state === "loading") {
    children.push(h("div", { class: "zt-plugin-catalog-note" }, h("span", { class: "zt-spinner" }), h("span", { text: t("plugin_panel_loading") })));
  } else if (catalog?.cachedAt) {
    children.push(h("p", {
      class: "zt-plugin-catalog-note",
      text: t("catalog_cached", new Date(catalog.cachedAt).toLocaleString()),
    }));
  }

  children.push(h("div", { class: "zt-plugin-filters" }, search));
  children.push(chips);
  children.push(listEl);
  renderList();

  return h("div", { class: "zt-page zt-plugins" }, centeredList(children));
}

function marketCard({ iconName, title, body, onClick }) {
  const card = h("div", { class: "zt-row zt-row-link zt-market-card", role: "button", tabindex: 0 },
    h("span", { class: "zt-row-icon zt-market-card-icon" }, appIcon(iconName)),
    h("span", { class: "zt-row-main" },
      h("span", { class: "zt-row-label", text: title }),
      h("span", { class: "zt-row-support", text: body })),
    h("span", { class: "zt-row-chevron" }, appIcon("ic_chevron")));
  card.addEventListener("click", onClick);
  return card;
}

function pluginRow(entry, install, last) {
  const updatable = updateAvailable({ ...entry, installed: install });
  const tampered = install?.tampered === true;
  const status = !install ? null
    : tampered ? t("plugin_tampered")
    : updatable ? t("plugin_update_available")
    : install.enabled === false ? t("plugin_disabled")
    : t("plugin_installed");
  const tag = originTag(entry.origin);
  const row = h("div", {
    class: `zt-row zt-row-link zt-plugin-row ${last ? "is-last" : ""}`,
    role: "button", tabindex: 0,
  },
    pluginIcon(entry),
    h("span", { class: "zt-row-main" },
      h("span", { class: "zt-row-label" },
        localized(entry.name),
        tag ? h("span", { class: "zt-tag", text: tag }) : null),
      h("span", { class: "zt-row-support", text: localized(entry.summary) }),
      h("span", { class: "zt-row-support zt-plugin-meta" },
        facts(entry.developer, entry.installs ? t("plugin_installs", entry.installs) : null,
          entry.sharedBy ? t("package_shared_by", entry.sharedBy) : null)),
      h("span", { class: "zt-row-support", text: worksInText(entry) })),
    h("span", { class: "zt-row-trail" },
      status ? h("span", { class: `zt-plugin-status ${updatable ? "is-update" : ""}`, text: status }) : null));
  row.addEventListener("click", () => navigate(`/plugins/${encodeURIComponent(entry.id)}`));
  return h("div", { class: "zt-plugin-row-wrap" }, row);
}

// --- detail -------------------------------------------------------------------

export function pluginDetailPage(params) {
  return mountPage(async () => {
    const b = backend();
    const id = decodeURIComponent(params.id);
    const [catalog, installed, envs, contributions] = await Promise.all([
      can(b, "plugins") ? b.pluginCatalog().catch(loggedFallback(null)) : Promise.resolve(null),
      can(b, "plugins") ? b.listPlugins().catch(loggedFallback([])) : Promise.resolve([]),
      can(b, "environments") ? b.listEnvironments().catch(loggedFallback([])) : Promise.resolve([]),
      supports(b, "plugins/ui")
        // The page still opens without contributions; the failure goes to the console, not lost.
        ? Promise.resolve().then(() => b.pluginContributions()).catch((error) => { console.error(error); return null; })
        : Promise.resolve(null),
    ]);
    const entry = (catalog?.entries ?? []).find((e) => e.id === id)
      ?? installed.find((p) => p.id === id);
    if (!entry) throw Object.assign(new Error(t("plugin_not_found")), { kind: "not_found" });
    const install = entry.installed ?? installed.find((p) => p.id === id)?.installed ?? null;
    const merged = { ...entry, installed: install };
    merged.pluginPages = (contributions?.pages ?? []).filter((p) => p.pluginId === id);
    merged.pluginPanels = (contributions?.panels ?? []).filter((p) => p.pluginId === id);
    return detailView(merged, envs, () => pluginDetailPage(params));
  });
}

function detailView(entry, envs, reload) {
  setTopbarTitle(null);
  setTopbarActions(null);
  renderShell();
  const b = backend();
  // Installing, switching and removing need manage rights; without them the page only informs.
  const manage = can(b, "plugins", "manage");
  const install = entry.installed;
  const tampered = install?.tampered === true;
  const name = localized(entry.name);
  const children = [];

  // Identity block.
  children.push(h("div", { class: "zt-plugin-hero" },
    pluginIcon(entry, 56),
    h("div", { class: "zt-plugin-hero-main" },
      sectionHeading(name, { className: "zt-plugin-title" }),
      h("div", { class: "zt-plugin-dev" },
        h("span", { text: entry.developer ?? "" }),
        entry.verified ? appIcon("ic_verified", "zt-icon is-small zt-verified") : null),
      h("div", { class: "zt-row-support", text: facts(
        t("plugin_version", install?.version ?? entry.version),
        entry.installs ? t("plugin_installs", entry.installs) : null,
      ) }))));

  // Install state / actions.
  const actionBox = h("div", { class: "zt-plugin-actions" });
  children.push(actionBox);

  const targets = envs.filter((env) => pluginAppliesToEnv(entry, env));
  const scopeMatters = entry.dataOnly !== true;
  const needsChoice = scopeMatters && (entry.environments != null || entry.runtimes != null);
  const isReal = install != null;

  function requestInstall() {
    if (needsChoice && targets.length) {
      scopeDialog(entry, envs, targets, install, reload);
    } else {
      doInstall(null);
    }
  }

  async function doInstall(scope) {
    try {
      await b.installPlugin(entry.id, scope != null ? { environments: scope } : {});
      reload();
    } catch (error) {
      toast(error?.message || t("err_generic"), { error: true });
    }
  }

  function installedNames() {
    const chosen = install.environments;
    return chosen == null
      ? t("all_environments")
      : envs.filter((e) => chosen.includes(e.id)).map((e) => e.name).join(t("list_separator"));
  }

  function renderInstallState() {
    actionBox.replaceChildren();
    if (!manage) {
      if (install && scopeMatters && isReal) actionBox.append(actionRow({ label: t("plugin_installed_in"), value: installedNames(), trailing: h("span") }));
      return;
    }
    if (!install) {
      const btn = h("button", { class: "button button-primary zt-plugin-install-btn", type: "button", text: t("install") });
      btn.disabled = needsChoice && targets.length === 0;
      btn.addEventListener("click", requestInstall);
      actionBox.append(btn);
      if (needsChoice && targets.length === 0) {
        actionBox.append(h("p", { class: "zt-row-support", text: t("plugin_no_target", worksInText(entry)) }));
      }
      return;
    }
    if (updateAvailable(entry)) {
      const btn = h("button", { class: "button button-primary zt-plugin-install-btn", type: "button", text: t("update_to", entry.version) });
      btn.addEventListener("click", () => doInstall(install.environments));
      actionBox.append(btn);
    }
    if (scopeMatters && isReal) {
      actionBox.append(actionRow({
        label: t("plugin_installed_in"), value: installedNames(),
        onClick: () => scopeDialog(entry, envs, targets, install, reload),
      }));
    }
    if (!tampered && supports(b, "plugins/set-enabled")) {
      actionBox.append(switchRow({
        label: t("plugin_enabled"),
        checked: install.enabled !== false,
        onChange: async (on) => {
          try {
            await b.setPluginEnabled(entry.id, on);
            reload();
          } catch (error) {
            toast(error?.message || t("err_generic"), { error: true });
          }
        },
      }));
    }
  }
  renderInstallState();

  // Sections, same order as PluginDetail.
  const section = (title, ...content) => {
    if (!content.length) return;
    children.push(h("div", { class: "zt-plugin-section" },
      sectionHeading(title), ...content));
  };

  if (tampered) {
    section(t("plugin_tampered_title"),
      h("p", { class: "zt-plugin-body", text: t("plugin_tampered_body") }));
  }
  section(t("plugin_works_in"), h("p", { class: "zt-plugin-body", text: worksInText(entry) }));

  if (envs.some((env) => env.distribution === "Termux" && pluginAppliesToEnv(entry, env))) {
    section(t("plugin_termux_access"),
      h("p", { class: "zt-plugin-body", text: t("plugin_termux_access_body") }));
  }

  if ((entry.uiChanges?.length ?? 0) || (entry.execChanges?.length ?? 0)) {
    const changeItems = [];
    if (entry.uiChanges?.length) changeItems.push(changeGroup(t("plugin_changes_ui"), entry.uiChanges));
    if (entry.execChanges?.length) changeItems.push(changeGroup(t("plugin_changes_exec"), entry.execChanges));
    section(t("plugin_changes"),
      h("p", { class: "zt-row-support", text: t("plugin_changes_note") }),
      ...changeItems);
  }

  if (entry.about) {
    section(t("plugin_about"), h("p", { class: "zt-plugin-body", text: localized(entry.about) }));
  }
  if (entry.whatsNew) {
    section(t("plugin_changelog"), h("p", { class: "zt-plugin-body", text: localized(entry.whatsNew) }));
  }

  const sourceRows = h("div", { class: "zt-row-group" });
  if (entry.sourceUrl) {
    sourceRows.append(infoRow(t("source_code"), entry.sourceUrl));
    const link = sourceRows.lastElementChild?.querySelector(".zt-info-value");
    if (link) {
      const a = h("a", { class: "zt-link", href: entry.sourceUrl, target: "_blank", rel: "noopener", text: entry.sourceUrl });
      link.replaceWith(a);
    }
  }
  if (entry.feedbackUrl) {
    const row = h("div", { class: "zt-info-row" },
      h("span", { class: "zt-info-label", text: t("plugin_feedback") }),
      h("a", { class: "zt-info-value zt-link", href: entry.feedbackUrl, target: "_blank", rel: "noopener", text: entry.feedbackUrl }));
    sourceRows.append(row);
  }
  if (entry.license) sourceRows.append(infoRow(t("plugin_license"), entry.license));
  if (sourceRows.childElementCount) section(t("plugin_source"), sourceRows);

  // Plugin pages and panels the contribution declares open the component-model renderer.
  const uiTargets = [
    ...(entry.pluginPages ?? []).map((p) => ({ id: p.id, title: p.title })),
    ...(entry.pluginPanels ?? []).map((p) => ({ id: p.id, title: p.title })),
  ];
  if (uiTargets.length) {
    section(t("plugin_kind_page"), h("div", { class: "zt-row-group" },
      uiTargets.map((p) => actionRow({
        label: localized(p.title) || p.id,
        iconName: "ic_plugins",
        onClick: () => navigate(`/plugins/${encodeURIComponent(entry.id)}/page/${encodeURIComponent(p.id)}`),
      }))));
  }

  if (install && manage) {
    children.push(h("div", { class: "zt-plugin-manage" },
      install.previousVersion && supports(b, "plugins/rollback")
        ? actionRow({
            label: t("plugin_rollback"), value: install.previousVersion, iconName: "ic_history", inPlace: true,
            onClick: async () => {
              try { await b.rollbackPlugin(entry.id); reload(); }
              catch (error) { toast(error?.message || t("err_generic"), { error: true }); }
            },
          })
        : null,
      supports(b, "plugins/uninstall")
        ? actionRow({
            label: t("uninstall"), iconName: "ic_delete", danger: true, inPlace: true,
            onClick: () => confirmDialog({
              title: t("uninstall_confirm", name),
              body: h("p", { class: "zt-dialog-text", text: t("uninstall_body") }),
              confirmLabel: t("uninstall"), danger: true,
              onConfirm: async () => {
                try { await b.uninstallPlugin(entry.id); navigate("/plugins", { replace: true }); }
                catch (error) { toast(error?.message || t("err_generic"), { error: true }); }
              },
            }),
          })
        : null));
  }

  return h("div", { class: "zt-page zt-plugin-detail" }, centeredList(children));
}

function changeGroup(title, items) {
  return h("div", { class: "zt-plugin-change-group" },
    h("div", { class: "zt-row-support zt-plugin-change-title", text: title }),
    h("ul", { class: "zt-plugin-change-list" },
      items.map((item) => h("li", { text: localized(item) || String(item) }))));
}

function scopeDialog(entry, envs, targets, install, reload) {
  const targetIds = new Set(targets.map((e) => e.id));
  const initial = install?.environments ?? [...targetIds];
  let chosen = new Set(initial.filter((id) => targetIds.has(id)));
  const list = h("div", { class: "zt-scope-list" });
  for (const env of targets) {
    const cb = h("input", { type: "checkbox", checked: chosen.has(env.id) });
    cb.addEventListener("change", () => {
      if (cb.checked) chosen.add(env.id); else chosen.delete(env.id);
    });
    const row = h("label", { class: "zt-scope-row" },
      distributionIcon(env.distribution, { size: 32 }),
      h("span", { class: "zt-row-main" },
        h("span", { class: "zt-row-label", text: env.name }),
        h("span", { class: "zt-row-support", text: worksInText(entry) })),
      h("span", { class: "zt-switch" }, cb, h("span", { class: "zt-switch-track" })));
    list.append(row);
  }
  const isReal = install != null;
  const body = () => h("div", { class: "zt-dialog-body" },
    h("p", { class: "zt-dialog-text", text: t("plugin_install_to_body") }),
    list);
  dialog({
    title: t("plugin_install_to"),
    body,
    actions: [
      { label: t("cancel"), onClick: () => false },
      {
        label: t(isReal ? "save" : "install"), primary: true,
        onClick: async () => {
          if (chosen.size === 0) return false;
          const scope = chosen.size === targetIds.size ? null : [...chosen];
          try {
            if (isReal && supports(backend(), "plugins/set-scope")) {
              await backend().setPluginScope(entry.id, scope);
            } else {
              await backend().installPlugin(entry.id, { environments: scope });
            }
            reload();
          } catch (error) {
            toast(error?.message || t("err_generic"), { error: true });
          }
        },
      },
    ],
  });
}

// --- component-model page -----------------------------------------------------
// Port of PluginPageSheet.kt: a stack of page entries, each with its own values,
// items, options and status. The hash route carries the stack position; entries
// stay alive in `pageStack` so going back restores inputs exactly.

const pageStack = []; // {pluginId, targetId, title, info, state, values, submitting, message, work}

function stackKey(pluginId, targetId) {
  return `${pluginId}/${targetId}`;
}

function findEntry(pluginId, targetId) {
  return pageStack.find((e) => e.pluginId === pluginId && e.targetId === targetId);
}

/** Called when the route leaves a plugin's pages: drop entries of other plugins. */
function pruneStack(pluginId) {
  for (let i = pageStack.length - 1; i >= 0; i--) {
    if (pageStack[i].pluginId !== pluginId) pageStack.splice(i, 1);
  }
}

async function openEntry(entry) {
  entry.state = { kind: "loading" };
  try {
    const opened = await backend().pluginUiOpen(entry.pluginId, entry.targetId);
    const page = { components: opened.components ?? [], title: opened.title };
    entry.page = page;
    entry.title = opened.title ? localized(opened.title) : entry.title;
    entry.info = opened.info ?? entry.info;
    entry.state = {
      kind: "ready",
      options: opened.options ?? {},
      items: opened.items ?? {},
    };
    entry.values = initialValues(page, opened.values ?? {});
    entry.message = opened.message ? { kind: "update", text: opened.message } : null;
    if (opened.status === "unsupported") entry.state = { kind: "unsupported" };
    if (opened.progress != null) entry.work = { status: opened.statusText, fraction: opened.progress };
  } catch (error) {
    if (error?.kind === "unsupported") entry.state = { kind: "unsupported" };
    else entry.state = { kind: "failed", message: error?.message ?? null, failure: error?.failure ?? null };
  }
}

/** initialPluginPageValues: component defaults merged under the script's loaded values. */
function initialValues(page, loaded) {
  const staticValues = {};
  for (const c of page.components ?? []) {
    let value = null;
    switch (c.type) {
      case "text": value = c.value ?? ""; break;
      case "number": value = c.value != null ? numberText(c.value) : ""; break;
      case "toggle": value = c.value === true; break;
      case "radio": value = c.value ?? null; break;
      case "multiselect": value = Array.isArray(c.value) ? [...c.value] : []; break;
      case "slider": value = clampNumber(c.value ?? c.min, c.min, c.max); break;
      case "progress": value = c.value ?? null; break;
      default: break;
    }
    if (value !== null && value !== undefined) staticValues[c.id] = value;
  }
  return mergeValues(page, staticValues, loaded);
}

/** mergePluginPageValues: script updates applied component by component. */
function mergeValues(page, current, update) {
  if (!update || typeof update !== "object") return current;
  const merged = { ...current };
  for (const c of page.components ?? []) {
    if (!(c.id in update)) continue;
    const raw = update[c.id];
    let value;
    switch (c.type) {
      case "text": value = raw == null ? null : String(raw); break;
      case "number": value = typeof raw === "number" ? numberText(raw) : typeof raw === "string" ? raw : null; break;
      case "toggle": value = typeof raw === "boolean" ? raw : typeof raw === "string" ? raw.toLowerCase() === "true" : null; break;
      case "radio": value = typeof raw === "string" ? raw : null; break;
      case "multiselect": value = Array.isArray(raw) ? raw.filter((v) => typeof v === "string") : null; break;
      case "slider": value = numberOf(raw) != null ? clampNumber(numberOf(raw), c.min, c.max) : null; break;
      case "progress":
        if (raw == null) { merged[c.id] = null; continue; }
        value = numberOf(raw) != null ? clampNumber(numberOf(raw), 0, 1) : null;
        break;
      case "info": value = raw == null ? null : String(raw); break;
      default: continue;
    }
    if (value !== null && value !== undefined) merged[c.id] = value;
  }
  return merged;
}

function numberOf(raw) {
  if (typeof raw === "number") return raw;
  if (typeof raw === "string") { const n = Number(raw.trim()); return Number.isNaN(n) ? null : n; }
  return null;
}

function clampNumber(value, min, max) {
  let n = Number(value);
  if (Number.isNaN(n)) n = Number(min ?? 0);
  if (min != null && n < min) n = min;
  if (max != null && n > max) n = max;
  return n;
}

function numberText(value) {
  const n = Number(value);
  return Number.isInteger(n) && Math.abs(n) < 1e15 ? String(n) : String(n);
}

/** submittedPluginPageValues: input components only; numbers as numbers or null. */
function submittedValues(page, values) {
  const out = {};
  for (const c of page.components ?? []) {
    switch (c.type) {
      case "text": case "toggle": case "radio": case "multiselect": case "slider":
        out[c.id] = values[c.id] ?? null;
        break;
      case "number": {
        const text = String(values[c.id] ?? "").trim();
        out[c.id] = text === "" ? null : Number(text);
        break;
      }
      default: break;
    }
  }
  return out;
}

function numberProblem(field, text) {
  const trimmed = String(text ?? "").trim();
  if (trimmed === "") return null;
  const n = Number(trimmed);
  if (Number.isNaN(n)) return "invalid";
  const below = field.min != null && n < field.min;
  const above = field.max != null && n > field.max;
  if (!below && !above) return null;
  if (field.min != null && field.max != null) return "range";
  return below ? "min" : "max";
}

function numberProblemText(field, problem) {
  switch (problem) {
    case "invalid": return t("plugin_page_number_invalid");
    case "range": return t("plugin_page_number_range", numberText(field.min ?? 0), numberText(field.max ?? 0));
    case "min": return t("plugin_page_number_min", numberText(field.min ?? 0));
    case "max": return t("plugin_page_number_max", numberText(field.max ?? 0));
    default: return "";
  }
}

function itemsFor(entry, componentId) {
  const raw = entry.state?.items;
  if (Array.isArray(raw)) return panelItems(raw);
  if (raw && typeof raw === "object") return panelItems(raw[componentId]);
  return [];
}

function panelItems(raw) {
  if (!Array.isArray(raw)) return [];
  let selectedSeen = false;
  return raw.map((item, index) => {
    if (!item || typeof item !== "object") return null;
    const text = (key) => {
      const v = item[key];
      return typeof v === "string" && v.trim() !== "" ? v : null;
    };
    const title = text("title") ?? text("name") ?? text("label") ?? text("id");
    if (!title) return null;
    const flagged = item.selected === true && !selectedSeen;
    selectedSeen = selectedSeen || flagged;
    return {
      id: text("id") ?? String(index),
      title,
      subtitle: text("subtitle") ?? text("summary") ?? text("description"),
      selected: flagged,
    };
  }).filter(Boolean);
}

function optionsFor(entry, component) {
  const dynamic = entry.state?.options?.[component.id];
  if (Array.isArray(dynamic) && dynamic.length) {
    return dynamic.map((o) => ({
      value: typeof o === "string" ? o : o?.value,
      label: typeof o === "string" ? o : localized(o?.label ?? o?.value),
    })).filter((o) => o.value != null);
  }
  return (component.options ?? []).map((o) => ({
    value: o.value,
    label: localized(o.label ?? o.value),
  }));
}

export function pluginPageRoute(params) {
  const pluginId = decodeURIComponent(params.id);
  const targetId = decodeURIComponent(params.pageId ?? params.target ?? "main");
  return mountPage(async () => {
    pruneStack(pluginId);
    let entry = findEntry(pluginId, targetId);
    if (!entry) {
      entry = {
        pluginId, targetId,
        title: "",
        info: null,
        state: { kind: "loading" },
        values: {},
        submitting: false,
        message: null,
        work: null,
      };
      pageStack.push(entry);
      await openEntry(entry);
    } else if (entry.state?.kind !== "ready" && entry.state?.kind !== "loading") {
      await openEntry(entry);
    } else if (entry.state?.kind === "loading") {
      // A previous open is still in flight; wait for it by polling the entry.
      await new Promise((resolve) => {
        const check = () => {
          if (entry.state?.kind !== "loading") resolve();
          else setTimeout(check, 60);
        };
        check();
      });
    }
    return pluginPageView(entry, pluginId);
  });
}

function pluginPageView(entry, pluginId) {
  setTopbarTitle(entry.title || null);
  setTopbarActions(null);
  renderShell();

  const page = entry.page ?? { components: [] };
  const children = [];

  // Title + info button (PluginPageSheet.PageTitle).
  const titleRow = h("div", { class: "zt-plugin-page-title" },
    h("h2", { class: "zt-plugin-page-heading", text: entry.title || "" }));
  if (entry.info) {
    const infoBtn = h("button", {
      class: "icon-button", type: "button",
      attrs: { "aria-label": t("plugin_page_info") },
    }, appIcon("ic_info"));
    infoBtn.addEventListener("click", () => dialog({
      title: entry.title,
      body: h("p", { class: "zt-dialog-text", text: localized(entry.info) }),
      actions: [{ label: t("close") }],
    }));
    titleRow.append(infoBtn);
  }
  children.push(titleRow);

  // Status line: work in progress or the latest message (PageStatus).
  const statusBox = h("div", { class: "zt-plugin-page-status" });
  children.push(statusBox);
  renderStatus(entry, statusBox, pluginId);

  // Components.
  const componentsBox = h("div", { class: "zt-plugin-page-components" });
  children.push(componentsBox);
  renderComponents(entry, componentsBox, pluginId);

  const wrap = h("div", { class: "zt-page zt-plugin-page" }, centeredList(children));
  return wrap;
}

function renderStatus(entry, box, pluginId) {
  box.replaceChildren();
  const work = entry.work;
  const shown = work ?? entry.message;
  if (!shown) return;
  if (work) {
    box.append(h("div", { class: "zt-plugin-work" },
      h("span", { class: "zt-row-support", text: work.status || t("plugin_page_working") }),
      work.fraction == null
        ? h("span", { class: "zt-progress is-indeterminate" })
        : h("span", { class: "zt-progress" }, h("span", { class: "zt-progress-fill", style: { width: `${Math.round(work.fraction * 100)}%` } }))));
    return;
  }
  const msg = entry.message;
  const text = msg.kind === "update" ? msg.text
    : msg.kind === "missing" ? t("plugin_page_failed")
    : pluginResultText(msg.result);
  const failed = msg.kind === "result" && isFailureResult(msg.result);
  box.append(h("p", { class: `zt-plugin-note ${failed ? "is-error" : ""}`, text }));
  if (msg.kind === "result" && msg.result?.failure && supports(backend(), "problem-report")) {
    box.append(textButton(t("problem_report_entry"), () => navigate(`/settings/report?failure=${encodeURIComponent(msg.result.failure)}`), { tone: "muted" }));
  }
}

function isFailureResult(result) {
  if (!result || typeof result !== "object") return false;
  if (result.failed === true || result.ok === false) return true;
  return result.kind === "failed" || result.kind === "unsupported";
}

function pluginResultText(result) {
  if (!result || typeof result !== "object") return t("plugin_done");
  if (result.ok === false) return result.error || result.message || t("plugin_script_failed");
  const text = result.message ?? result.text;
  return text || t("plugin_done");
}

function renderComponents(entry, box, pluginId) {
  box.replaceChildren();
  const state = entry.state;
  if (state?.kind === "loading") {
    box.append(h("div", { class: "zt-plugin-note" }, h("span", { class: "zt-spinner" }), h("span", { text: t("plugin_panel_loading") })));
    return;
  }
  if (state?.kind === "unsupported") {
    box.append(h("p", { class: "zt-plugin-note", text: t("plugin_script_unsupported") }));
    return;
  }
  if (state?.kind === "failed") {
    box.append(h("p", { class: "zt-plugin-note is-error", text: state.message || t("plugin_page_failed") }));
    const actions = [textButton(t("close"), () => navigate(`/plugins/${encodeURIComponent(pluginId)}`), { tone: "primary" })];
    if (state.failure && supports(backend(), "problem-report")) {
      actions.push(textButton(t("problem_report_entry"), () => navigate(`/settings/report?failure=${encodeURIComponent(state.failure)}`), { tone: "muted" }));
    }
    box.append(h("div", { class: "zt-plugin-note-actions" }, actions));
    return;
  }
  const page = entry.page ?? { components: [] };
  const values = entry.values ?? {};
  const hasLists = page.components.some((c) => c.type === "list");
  const listsEmpty = hasLists && Object.values(state?.items ?? {}).every((v) => !Array.isArray(v) || v.length === 0);
  const ownEmpty = page.components.some((c) => c.type === "empty");
  const blocked = page.components.some((c) => c.type === "number" && numberProblem(c, values[c.id]) != null);

  const setValue = (id, value) => {
    entry.values = { ...entry.values, [id]: value };
  };

  for (const component of page.components ?? []) {
    const node = renderComponent(entry, component, values, setValue, blocked, listsEmpty, ownEmpty, pluginId);
    if (node) box.append(node);
  }
}

function pageBlocked(entry) {
  const page = entry.page ?? { components: [] };
  const values = entry.values ?? {};
  // An unanswered choice would send nothing for it, as on the phone.
  return page.components.some((c) =>
    (c.type === "number" && numberProblem(c, values[c.id]) != null) ||
    (c.type === "radio" && (values[c.id] ?? null) === null));
}

function usable(entry, action) {
  const blocked = pageBlocked(entry);
  if (action?.type === "submit") return !entry.submitting && !blocked;
  if (action?.type === "confirm") return usable(entry, action.action);
  return true;
}

function performAction(entry, action, componentId, row, pluginId) {
  if (!action || !usable(entry, action)) return;
  switch (action.type) {
    case "back":
      history.back();
      return;
    case "page": {
      const target = action.page ?? action.id;
      if (!target) { entry.message = { kind: "missing" }; rerenderPage(entry); return; }
      navigate(`/plugins/${encodeURIComponent(pluginId)}/page/${encodeURIComponent(target)}`);
      return;
    }
    case "confirm": {
      const text = localized(action.text ?? action.confirm ?? "") || t("plugin_page_confirm");
      const shown = row ? text.replace("{title}", row.title) : text;
      confirmDialog({
        title: "",
        body: h("p", { class: "zt-dialog-text", text: shown }),
        confirmLabel: t("plugin_page_confirm"),
        onConfirm: () => performAction(entry, action.action, componentId, row, pluginId),
      });
      return;
    }
    case "submit":
      submitEntry(entry, componentId, row, pluginId);
      return;
    default:
      // "run"/"apply"-style actions the script understands go through submit too.
      submitEntry(entry, componentId, row, pluginId);
  }
}

async function submitEntry(entry, componentId, row, pluginId) {
  if (entry.submitting) return;
  entry.submitting = true;
  entry.message = null;
  entry.work = null;
  rerenderPage(entry);
  try {
    const values = submittedValues(entry.page ?? { components: [] }, entry.values ?? {});
    const result = await backend().pluginUiSubmit(pluginId, entry.targetId, componentId, values, row ?? null);
    applySubmitResult(entry, result, pluginId);
  } catch (error) {
    entry.message = { kind: "result", result: { ok: false, error: error?.message || t("err_generic") } };
  } finally {
    entry.submitting = false;
    entry.work = null;
    rerenderPage(entry);
  }
}

function applySubmitResult(entry, result, pluginId) {
  const updates = result?.updates ?? result ?? {};
  const page = entry.page ?? { components: [] };
  if (updates.values && typeof updates.values === "object") {
    entry.values = mergeValues(page, entry.values ?? {}, updates.values);
  }
  if (updates.items != null) {
    entry.state = { ...(entry.state ?? {}), items: normalizeItems(updates.items) };
  }
  if (updates.options != null) {
    entry.state = { ...(entry.state ?? {}), options: { ...(entry.state?.options ?? {}), ...normalizeOptions(updates.options) } };
  }
  if (updates.progress != null) {
    entry.work = { status: updates.statusText, fraction: updates.progress };
  }
  handleApply(entry, updates.apply);
  if (updates.close === true) {
    // Leave the whole plugin stack: back to the detail page.
    navigate(`/plugins/${encodeURIComponent(pluginId)}`, { replace: true });
    return;
  }
  if (updates.page) {
    navigate(`/plugins/${encodeURIComponent(pluginId)}/page/${encodeURIComponent(updates.page)}`, { replace: true });
    return;
  }
  const visible = updates.values != null || updates.page != null || updates.apply != null;
  if (result?.message != null || !visible) {
    entry.message = { kind: "result", result };
  }
}

function normalizeItems(raw) {
  // Accept {componentId: [...]} or a flat [...].
  if (Array.isArray(raw)) return { "": raw };
  const out = {};
  for (const [k, v] of Object.entries(raw ?? {})) out[k] = v;
  return out;
}

function normalizeOptions(raw) {
  const out = {};
  for (const [k, v] of Object.entries(raw ?? {})) {
    out[k] = Array.isArray(v) ? v.map((o) => ({
      value: typeof o === "string" ? o : o?.value,
      label: typeof o === "string" ? o : localized(o?.label ?? o?.value),
    })) : v;
  }
  return out;
}

async function handleApply(entry, apply) {
  if (!apply || typeof apply !== "object") return;
  const kind = apply.kind;
  if (kind === "colorScheme" || kind === "color-scheme") {
    const confirmed = await confirmDialog({
      title: t("plugin_apply_title"),
      body: h("p", { class: "zt-dialog-text", text: t("plugin_apply_body") }),
      confirmLabel: t("plugin_page_confirm"),
    });
    if (confirmed && apply.scheme) {
      const { setAppearance } = await import("../theme.js");
      setAppearance({ terminalScheme: apply.scheme });
    }
  } else {
    toast(t("plugin_done"));
  }
}

function rerenderPage(entry) {
  // Re-render only this page's dynamic regions in place.
  if (!location.hash.includes("/page/")) return;
  const view = document.getElementById("view");
  if (view && entry.pluginId) view.replaceChildren(pluginPageView(entry, entry.pluginId));
}

function renderComponent(entry, component, values, setValue, blocked, listsEmpty, ownEmpty, pluginId) {
  const c = component;
  const value = values[c.id];
  switch (c.type) {
    case "heading":
      return h("div", { class: "zt-plugin-comp-heading" }, sectionHeading(localized(c.text)));
    case "info": {
      const shown = value ?? localized(c.value);
      return h("div", { class: "zt-row zt-plugin-info" },
        h("span", { class: "zt-row-main" },
          h("span", { class: "zt-row-label", text: localized(c.label) }),
          shown ? h("span", { class: "zt-row-support", text: String(shown) }) : null));
    }
    case "action":
      // The script's `false` hides a conditional row, as on the phone.
      if (value === false) return null;
      return actionRow({
        label: localized(c.title),
        // A string or number from the script is the row's trailing text, else the static value.
        value: typeof value === "string" || typeof value === "number" ? String(value) : (c.value ? localized(c.value) : undefined),
        iconName: c.icon ? `ic_${c.icon}` : null,
        onClick: () => performAction(entry, c.action, c.id, null, pluginId),
      });
    case "text": {
      const input = h(c.multiline ? "textarea" : "input", {
        class: "field-input zt-plugin-input",
        type: c.password ? "password" : c.multiline ? undefined : "text",
        value: value ?? "",
        placeholder: localized(c.placeholder) || undefined,
        attrs: c.multiline ? { rows: "3" } : {},
      });
      input.addEventListener("input", () => setValue(c.id, input.value));
      return field({ label: localized(c.label) }, input);
    }
    case "number": {
      const input = textInput({
        value: value ?? "",
        type: "text",
        attrs: { inputmode: "decimal" },
        onInput: (v) => setValue(c.id, v),
      });
      const problem = numberProblem(c, value);
      const wrap = h("div", { class: "field" },
        h("label", { class: "field-label-text", text: localized(c.label) }),
        input);
      if (problem) wrap.append(h("span", { class: "field-help is-error", text: numberProblemText(c, problem) }));
      return wrap;
    }
    case "toggle":
      return switchRow({
        label: localized(c.label),
        checked: value === true,
        onChange: (on) => setValue(c.id, on),
      });
    case "radio": {
      const wrap = h("div", { class: "zt-plugin-choice-group" },
        h("div", { class: "zt-row-support zt-plugin-choice-label", text: localized(c.label) }));
      for (const option of optionsFor(entry, c)) {
        wrap.append(choiceRow({
          label: option.label,
          selected: value === option.value,
          onClick: () => setValue(c.id, option.value),
        }));
      }
      return wrap;
    }
    case "multiselect": {
      const selected = Array.isArray(value) ? value : [];
      const wrap = h("div", { class: "zt-plugin-choice-group" },
        h("div", { class: "zt-row-support zt-plugin-choice-label", text: localized(c.label) }));
      for (const option of optionsFor(entry, c)) {
        const checked = selected.includes(option.value);
        const row = h("label", { class: `zt-row zt-multiselect-row ${checked ? "is-selected" : ""}` },
          h("input", { type: "checkbox", checked }),
          h("span", { class: "zt-row-main" }, h("span", { class: "zt-row-label", text: option.label })));
        row.querySelector("input").addEventListener("change", (e) => {
          const next = e.target.checked
            ? [...selected, option.value]
            : selected.filter((v) => v !== option.value);
          setValue(c.id, next);
          row.classList.toggle("is-selected", e.target.checked);
        });
        wrap.append(row);
      }
      return wrap;
    }
    case "slider": {
      const min = Number(c.min ?? 0), max = Number(c.max ?? 1), step = Number(c.step ?? 1);
      const current = Number(value ?? c.min ?? min);
      const input = h("input", {
        class: "zt-plugin-slider", type: "range",
        min, max, step: step > 0 ? step : 1, value: current,
      });
      input.addEventListener("input", () => setValue(c.id, Number(input.value)));
      return h("div", { class: "field zt-plugin-slider-field" },
        h("label", { class: "field-label-text" },
          localized(c.label),
          h("span", { class: "zt-row-support", text: numberText(current) })),
        input);
    }
    case "list": {
      const items = itemsFor(entry, c.id);
      if (items.length === 0) {
        if (!ownEmpty) return h("p", { class: "zt-plugin-note", text: t("plugin_panel_empty") });
        return null;
      }
      const wrap = h("div", { class: "zt-plugin-list-comp" });
      if (c.title) wrap.append(h("div", { class: "zt-plugin-comp-heading" }, sectionHeading(localized(c.title))));
      const group = h("div", { class: "zt-row-group" });
      for (const item of items) {
        const current = item.selected ? t("plugin_item_current") : null;
        if (c.action) {
          const row = h("div", { class: "zt-row zt-row-link", role: "button", tabindex: 0 },
            h("span", { class: "zt-row-main" },
              h("span", { class: "zt-row-label", text: item.title }),
              item.subtitle ? h("span", { class: "zt-row-support", text: item.subtitle }) : null),
            current ? h("span", { class: "zt-plugin-current", text: current }) : h("span", { class: "zt-row-chevron" }, appIcon("ic_chevron")));
          row.addEventListener("click", () => performAction(entry, c.action, c.id, item, pluginId));
          group.append(row);
        } else {
          group.append(h("div", { class: "zt-row zt-plugin-info" },
            h("span", { class: "zt-row-main" },
              h("span", { class: "zt-row-label", text: item.title }),
              item.subtitle ? h("span", { class: "zt-row-support", text: item.subtitle }) : null),
            current ? h("span", { class: "zt-plugin-current", text: current }) : null));
        }
      }
      wrap.append(group);
      return wrap;
    }
    case "buttons": {
      // A button row the script marks `false` cannot do anything now and does not appear.
      if (value === false) return null;
      const wrap = h("div", { class: "zt-plugin-buttons" });
      (c.buttons ?? []).forEach((button, index) => {
        const btn = h("button", {
          class: `button ${index === 0 ? "button-primary" : ""}`,
          type: "button",
          disabled: !usable(entry, button.action),
        },
          button.icon ? appIcon(`ic_${button.icon}`) : null,
          localized(button.label) || t("plugin_panel_submit"));
        btn.addEventListener("click", () => performAction(entry, button.action, c.id, null, pluginId));
        wrap.append(btn);
      });
      return wrap;
    }
    case "progress": {
      const fraction = value;
      return h("div", { class: "field zt-plugin-progress" },
        c.label ? h("label", { class: "field-label-text", text: localized(c.label) }) : null,
        fraction == null
          ? h("span", { class: "zt-progress is-indeterminate" })
          : h("span", { class: "zt-progress" }, h("span", { class: "zt-progress-fill", style: { width: `${Math.round(Number(fraction) * 100)}%` } })));
    }
    case "empty":
      // Shown only while a list on the page has no items and the page has no own empty text.
      return listsEmpty && !ownEmpty ? h("p", { class: "zt-plugin-note", text: localized(c.text) }) : null;
    default:
      return null;
  }
}

export const pluginsRoute = {
  title: () => t("plugins"),
  parent: null,
  render: pluginsPage,
};

export const pluginDetailRoute = {
  // Same title as the phone; the plugin's id is an internal name and never shown.
  title: () => t("plugin_details"),
  parent: "/plugins",
  render: pluginDetailPage,
};

export const pluginPageRouteDef = {
  title: (params) => params?.pageId ?? t("plugins"),
  parent: (params) => `/plugins/${encodeURIComponent(params.id)}`,
  render: pluginPageRoute,
};
