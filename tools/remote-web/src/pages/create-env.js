// Create-environment wizard — mirrors environment/ui/CreateEnvironmentScreen.kt:
// sources (cloud catalog / local file / Termux default) → pick → review
// (name, runtime method, size) → create. The phone's per-file manifest preview
// and install progress live on the environment detail page after creation.

import {
  h, actionRow, appIcon, centeredList, groupHeading, sectionHeading,
  textInput, field, choiceRow, segmented, filledButton, toast, emptyPanel,
} from "../ui.js";
import { t, facts, formatBytes } from "../i18n.js";
import { store } from "../store.js";
import { can, supports } from "../backend.js";
import { navigate } from "../router.js";
import { setTopbarTitle, setTopbarActions, renderShell } from "../shell.js";
import { mountPage, distributionIcon, distributionLabel, runtimeChoice, loggedFallback } from "./common.js";

const backend = () => store.backend;

const ORIGIN_FILTERS = [
  { key: "all", label: () => t("filter_all") },
  { key: "official", label: () => t("origin_official") },
  { key: "community", label: () => t("origin_community") },
];


export function createEnvPage() {
  return mountPage(async () => {
    const b = backend();
    if (!can(b, "environments", "manage") || !supports(b, "environments/create")) {
      const err = new Error(t("err_permission_denied"));
      err.kind = "permission_denied";
      throw err;
    }
    setTopbarTitle(t("create_environment_title"));
    setTopbarActions(null);
    renderShell();
    // The runtimes come from the device, as on the phone: AVF, chroot and plugin runtimes
    // only appear where they can run.
    const [catalog, envs, runtimes] = await Promise.all([
      supports(b, "environments/catalog") ? b.environmentCatalog().catch(loggedFallback([])) : Promise.resolve([]),
      b.listEnvironments().catch(loggedFallback([])),
      supports(b, "environments/runtimes") ? b.environmentRuntimes() : Promise.resolve([]),
    ]);
    return wizard({ catalog: Array.isArray(catalog) ? catalog : catalog?.entries ?? [], envs, runtimes });
  });
}

function wizard({ catalog, envs, runtimes }) {
  let stage = "sources";
  let selected = null;
  let originFilter = 0;
  let query = "";
  let name = "";
  const firstAvailable = () => runtimes.find((r) => runtimeChoice(r).available) ?? null;
  let runtime = firstAvailable();
  let busy = false;

  const page = h("div", { class: "zt-page zt-create" });
  const body = h("div", { class: "zt-create-body" });
  page.append(body);

  function existingNames() {
    return new Set(envs.map((e) => String(e.name ?? "").trim().toLowerCase()));
  }

  function uniqueName(base) {
    const taken = existingNames();
    let candidate = base || t("environment_name");
    let i = 2;
    while (taken.has(candidate.trim().toLowerCase())) {
      candidate = `${base} ${i}`;
      i += 1;
    }
    return candidate;
  }

  function go(stageName) {
    stage = stageName;
    render();
  }

  async function create(spec) {
    if (busy) return;
    busy = true;
    render();
    try {
      const id = await backend().createEnvironment(spec);
      toast(t("environment_created"));
      navigate(`/environments/${encodeURIComponent(id)}`);
    } catch (error) {
      busy = false;
      toast(error?.message || t("err_generic"), { error: true });
      render();
    }
  }

  function render() {
    body.replaceChildren();
    if (stage === "sources") renderSources();
    else if (stage === "cloud") renderCloud();
    else if (stage === "local") renderLocal();
    else if (stage === "review") renderReview();
  }

  // --- sources ----------------------------------------------------------------
  function renderSources() {
    setTopbarTitle(t("create_environment_title"));
    // The top bar already names the page; the sources list goes straight under it, as on the phone.
    body.append(centeredList([
      h("div", { class: "zt-group" },
        action(t("from_cloud"), t("from_cloud_body"), "ic_cloud_download", () => go("cloud")),
        supports(backend(), "environments/import-upload")
          ? action(t("from_local"), t("from_local_body"), "ic_file_import", () => go("local"))
          : null,
        action(t("termux_default_environment"), t("termux_default_body"), "ic_terminal", () =>
          create({ distribution: "termux", name: "Termux", runtime: "termux" }))),
    ]));
  }

  function action(label, supporting, iconName, onClick) {
    return actionRow({ label, supporting, iconName, onClick });
  }

  // --- cloud catalog ----------------------------------------------------------
  function renderCloud() {
    setTopbarTitle(t("from_cloud"));
    const children = [
      field({}, (() => {
        const input = textInput({ placeholder: t("distribution_search"), attrs: { type: "search" } });
        input.addEventListener("input", () => { query = input.value; renderList(); });
        return input;
      })()),
      h("div", { class: "zt-filter-row" },
        segmented(ORIGIN_FILTERS.map((f) => ({ label: f.label() })), originFilter, (i) => {
          originFilter = i;
          render();
        })),
      h("div", { id: "catalogList" }),
    ];
    body.append(centeredList(children));
    renderList();
  }

  function renderList() {
    const list = body.querySelector("#catalogList");
    if (!list) return;
    const needle = query.trim().toLowerCase();
    const origin = ORIGIN_FILTERS[originFilter].key;
    const entries = catalog.filter((entry) => {
      if (origin !== "all" && entry.origin !== origin) return false;
      if (!needle) return true;
      return [entry.name, entry.distribution, entry.summary, entry.release]
        .some((v) => String(v ?? "").toLowerCase().includes(needle));
    });
    list.replaceChildren();
    if (!entries.length) {
      list.append(emptyPanel({
        iconName: "ic_search",
        title: t("catalog_empty"),
        message: t("catalog_empty"),
      }));
      return;
    }
    const wrap = h("div", { class: "zt-group" });
    entries.forEach((entry, i) => {
      wrap.append(catalogRow(entry, i === 0, i === entries.length - 1));
    });
    list.append(wrap);
  }

  function catalogRow(entry, first, last) {
    const size = entry.sizeBytes != null ? formatBytes(entry.sizeBytes) : null;
    const row = h("div", {
      class: `zt-env-row zt-catalog-row ${first ? "is-first" : ""} ${last ? "is-last" : ""}`,
      role: "button", tabindex: 0,
    },
      distributionIcon(entry.distribution),
      h("div", { class: "zt-env-row-main" },
        h("div", { class: "zt-env-row-name" },
          entry.name ?? distributionLabel(entry.distribution),
          entry.recommended ? h("span", { class: "zt-tag", text: t("recommended") }) : null,
          entry.origin === "official" ? h("span", { class: "zt-tag", text: t("origin_official") }) : null),
        entry.summary ? h("div", { class: "zt-env-row-meta", text: entry.summary }) : null,
        h("div", { class: "zt-env-row-meta", text: facts(entry.release ? `${entry.release}` : null, size) })),
      h("span", { class: "zt-row-chevron" }, appIcon("ic_chevron")));
    row.addEventListener("click", () => {
      selected = entry;
      name = uniqueName(entry.name ?? distributionLabel(entry.distribution));
      runtime = firstAvailable();
      go("review");
    });
    return h("div", { class: "zt-env-row-wrap" }, row);
  }

  // --- local file ---------------------------------------------------------------
  function renderLocal() {
    setTopbarTitle(t("from_local"));
    // The browser's own file control stays hidden; the page shows the phone's button and,
    // once a file is picked, the file itself.
    const fileInput = h("input", { type: "file", class: "zt-file-input", attrs: { "aria-hidden": "true", tabindex: -1 } });
    const chosen = h("div", { class: "zt-env-row-meta" });
    const nameInput = textInput({ value: name, attrs: { autocomplete: "off" } });
    let picked = null;
    const importButton = filledButton(t("start_import"), async () => {
      importButton.disabled = true;
      try {
        const id = await backend().importEnvironmentFile(picked, { name: uniqueName(name.trim()) });
        toast(t("environment_created"));
        navigate(`/environments/${encodeURIComponent(id)}`);
      } catch (error) {
        toast(error?.message || t("err_generic"), { error: true });
        syncImport();
      }
    }, { disabled: true });
    const syncImport = () => { importButton.disabled = busy || !picked || !name.trim(); };
    nameInput.addEventListener("input", () => { name = nameInput.value; syncImport(); });

    fileInput.addEventListener("change", () => {
      picked = fileInput.files?.[0] ?? null;
      chosen.textContent = picked ? facts(picked.name, formatBytes(picked.size)) : "";
      // A picked backup names the environment after itself until the user types one.
      if (picked && !name.trim()) {
        name = picked.name.replace(/\.(tar\.(gz|xz|zst)|tgz|zip|ztbackup)$/i, "");
        nameInput.value = name;
      }
      syncImport();
    });

    body.append(centeredList([
      h("div", { class: "zt-group" },
        h("div", { class: "zt-row" },
          h("span", { class: "zt-row-icon" }, appIcon("ic_file_import")),
          h("span", { class: "zt-row-main" },
            h("span", { class: "zt-row-label", text: t("choose_rootfs_file") }),
            h("span", { class: "zt-row-support", text: t("from_local_body") }),
            chosen),
          filledButton(t("choose_file"), () => fileInput.click()),
          fileInput),
        field({ label: t("environment_name") }, nameInput),
        h("div", { class: "zt-create-actions" }, importButton)),
    ]));
  }

  // --- review -------------------------------------------------------------------
  function renderReview() {
    setTopbarTitle(t("confirm_environment"));
    const entry = selected;
    const nameInput = textInput({ value: name, attrs: { autocomplete: "off" } });
    nameInput.addEventListener("input", () => { name = nameInput.value; });

    const sizeBits = [
      entry?.sizeBytes != null ? t("preview_download_size", formatBytes(entry.sizeBytes)) : null,
      entry?.installedSizeBytes != null ? t("install_size", formatBytes(entry.installedSizeBytes)) : null,
    ].filter(Boolean);

    const summaryRow = h("div", { class: "zt-env-row zt-catalog-row is-first" },
      distributionIcon(entry?.distribution),
      h("div", { class: "zt-env-row-main" },
        h("div", { class: "zt-env-row-name", text: entry?.name ?? distributionLabel(entry?.distribution) }),
        h("div", { class: "zt-env-row-meta", text: facts(entry?.release, sizeBits.join(" · ") || null) })));

    const runtimeGroup = h("div", { class: "zt-group is-choices" },
      ...runtimes.map((rt) => {
        const c = runtimeChoice(rt);
        return choiceRow({
          label: c.label,
          supporting: c.supporting,
          tag: c.tag,
          selected: runtime === rt,
          disabled: !c.available,
          onClick: () => { runtime = rt; render(); },
        });
      }));

    const actions = h("div", { class: "zt-create-actions" },
      filledButton(t("start_download"), () => {
        const finalName = uniqueName(name.trim() || entry?.name || distributionLabel(entry?.distribution));
        create({
          distribution: entry?.distribution ?? entry?.id,
          name: finalName,
          runtime: runtime?.runtime,
          pluginRuntime: runtime?.ref,
          rootfsItemId: entry?.id,
        });
      }, { disabled: busy || !name.trim() || !runtime }));

    body.append(centeredList([
      groupHeading(entry?.name ?? distributionLabel(entry?.distribution)),
      h("div", { class: "zt-group" },
        summaryRow,
        field({ label: t("environment_name") }, nameInput),
        sectionHeading(t("runtime_method"), { small: true }),
        runtimeGroup,
        actions),
    ]));
  }

  render();
  return page;
}

export const createEnvRoute = {
  title: () => t("create_environment_title"),
  parent: "/environments",
  render: createEnvPage,
};
