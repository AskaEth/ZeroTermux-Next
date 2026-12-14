// Create-environment wizard — mirrors environment/ui/CreateEnvironmentScreen.kt:
// sources (cloud catalog / local file / Termux default) → pick → review
// (name, runtime method, size) → create. The phone's per-file manifest preview
// and install progress live on the environment detail page after creation.

import {
  h, appIcon, centeredList, groupHeading, sectionHeading, textButton,
  textInput, field, choiceRow, switchRow, segmented, toast, emptyPanel,
} from "../ui.js";
import { t, facts, formatBytes } from "../i18n.js";
import { store } from "../store.js";
import { can, supports } from "../backend.js";
import { navigate } from "../router.js";
import { setTopbarTitle, setTopbarActions, renderShell } from "../shell.js";
import { mountPage, distributionIcon, distributionLabel, runtimeLabel } from "./common.js";

const backend = () => store.backend;

const ORIGIN_FILTERS = [
  { key: "all", label: () => t("filter_all") },
  { key: "official", label: () => t("origin_official") },
  { key: "community", label: () => t("origin_community") },
];

const RUNTIME_CHOICES = ["avf", "proot", "chroot-ng", "termux"];

export function createEnvPage() {
  mountPage(async () => {
    const b = backend();
    if (!can(b, "environments", "manage") || !supports(b, "environments/create")) {
      const err = new Error(t("err_permission_denied"));
      err.kind = "permission_denied";
      throw err;
    }
    setTopbarTitle(t("create_environment_title"));
    setTopbarActions(null);
    renderShell();
    const [catalog, envs] = await Promise.all([
      supports(b, "environments/catalog") ? b.environmentCatalog().catch(() => []) : Promise.resolve([]),
      b.listEnvironments().catch(() => []),
    ]);
    return wizard({ catalog: Array.isArray(catalog) ? catalog : catalog?.entries ?? [], envs });
  });
}

function wizard({ catalog, envs }) {
  let stage = "sources";
  let selected = null;
  let originFilter = 0;
  let query = "";
  let name = "";
  let runtime = "proot";
  let importTermux = false;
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
    body.append(centeredList([
      groupHeading(t("new_environment")),
      h("div", { class: "zt-group" },
        action(t("from_cloud"), t("from_cloud_body"), "ic_cloud_download", () => go("cloud")),
        action(t("from_local"), t("from_local_body"), "ic_file_import", () => go("local")),
        action(t("termux_default_environment"), t("termux_default_body"), "ic_terminal", () =>
          create({ distribution: "termux", name: "Termux", runtime: "termux" }))),
    ]));
  }

  function action(label, supporting, iconName, onClick) {
    const row = h("div", { class: "zt-row zt-action-row", role: "button", tabindex: 0 },
      h("span", { class: "zt-row-icon" }, appIcon(iconName)),
      h("span", { class: "zt-row-main" },
        h("span", { class: "zt-row-label", text: label }),
        h("span", { class: "zt-row-support", text: supporting })),
      h("span", { class: "zt-row-chevron" }, appIcon("ic_chevron")));
    row.addEventListener("click", onClick);
    row.addEventListener("keydown", (e) => { if (e.key === "Enter") onClick(); });
    return row;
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
        message: t("catalog_empty_body"),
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
      class: `zt-env-row ${first ? "is-first" : ""} ${last ? "is-last" : ""}`,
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
      runtime = "proot";
      importTermux = false;
      go("review");
    });
    row.addEventListener("keydown", (e) => {
      if (e.key === "Enter") row.click();
    });
    return h("div", { class: "zt-env-row-wrap" }, row);
  }

  // --- local file ---------------------------------------------------------------
  function renderLocal() {
    setTopbarTitle(t("from_local"));
    const fileInput = h("input", { type: "file", class: "zt-file-input", attrs: { "aria-label": t("choose_file") } });
    const status = h("p", { class: "zt-connect-status" });
    const nameInput = textInput({ placeholder: t("environment_name"), value: name });
    nameInput.addEventListener("input", () => { name = nameInput.value; });
    let picked = null;

    fileInput.addEventListener("change", () => {
      picked = fileInput.files?.[0] ?? null;
      status.textContent = picked ? facts(picked.name, formatBytes(picked.size)) : "";
      status.className = picked ? "zt-connect-status" : "zt-connect-status is-error";
    });

    body.append(centeredList([
      groupHeading(t("from_local")),
      h("div", { class: "zt-group" },
        h("div", { class: "zt-row" },
          h("span", { class: "zt-row-icon" }, appIcon("ic_file_import")),
          h("span", { class: "zt-row-main" },
            h("span", { class: "zt-row-label", text: t("choose_rootfs_file") }),
            h("span", { class: "zt-row-support", text: t("from_local_body") })),
          h("label", { class: "zt-file-button" },
            t("choose_file"), fileInput)),
        status,
        field({ label: t("environment_name") }, nameInput),
        h("div", { class: "zt-create-actions" },
          textButton(t("cancel"), () => go("sources"), { tone: "muted" }),
          textButton(t("start_import"), async () => {
            if (!picked) {
              status.textContent = t("choose_file_first");
              status.className = "zt-connect-status is-error";
              return;
            }
            try {
              const id = await backend().importEnvironmentFile(picked);
              toast(t("environment_created"));
              navigate(`/environments/${encodeURIComponent(id)}`);
            } catch (error) {
              toast(error?.message || t("err_generic"), { error: true });
            }
          }, { tone: "primary", disabled: busy }))),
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
      entry?.installedSizeBytes != null ? t("installed_size", formatBytes(entry.installedSizeBytes)) : null,
    ].filter(Boolean);

    const summaryRow = h("div", { class: "zt-env-row is-first" },
      distributionIcon(entry?.distribution),
      h("div", { class: "zt-env-row-main" },
        h("div", { class: "zt-env-row-name", text: entry?.name ?? distributionLabel(entry?.distribution) }),
        h("div", { class: "zt-env-row-meta", text: facts(entry?.release, sizeBits.join(" · ") || null) })));

    const runtimeGroup = h("div", { class: "zt-group is-choices" },
      ...RUNTIME_CHOICES.map((rt) => choiceRow({
        label: runtimeLabel(rt),
        supporting: rt === "termux" ? t("runtime_termux_body") : null,
        selected: runtime === rt,
        onClick: () => { runtime = rt; render(); },
      })));

    const actions = h("div", { class: "zt-create-actions" },
      textButton(t("back"), () => go("cloud"), { tone: "muted" }),
      textButton(t("start_download"), () => {
        const finalName = uniqueName(name.trim() || entry?.name || distributionLabel(entry?.distribution));
        create({
          distribution: entry?.distribution ?? entry?.id,
          name: finalName,
          runtime,
          rootfsItemId: entry?.id,
          importTermuxHome: importTermux || undefined,
        });
      }, { tone: "primary", disabled: busy || !name.trim() }));

    body.append(centeredList([
      groupHeading(entry?.name ?? distributionLabel(entry?.distribution)),
      h("div", { class: "zt-group" },
        summaryRow,
        field({ label: t("environment_name") }, nameInput),
        sectionHeading(t("runtime_method"), { small: true }),
        runtimeGroup,
        switchRow({
          label: t("import_termux_along"),
          supporting: t("import_termux_along_body"),
          checked: importTermux,
          onChange: (v) => { importTermux = v; },
        }),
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
