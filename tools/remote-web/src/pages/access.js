// MCP services and permission templates — mirrors access/ui/AccessServicePages.kt,
// AccessTemplatePages.kt and AccessPermissionEditor.kt. Tokens and granting full access
// stay on the phone: the web shows no tokens, and full-access switches/choices are read-only.

import { t, tp, facts } from "../i18n.js";
import {
  h, appIcon, centeredList, groupHeading, sectionHeading, actionRow,
  switchRow, choiceRow, segmented, dialog, confirmDialog, toast,
  field, textInput, emptyPanel,
} from "../ui.js";
import { navigate } from "../router.js";
import { store } from "../store.js";
import { can, supports } from "../backend.js";
import { setTopbarTitle, setTopbarActions, renderShell } from "../shell.js";
import { mountPage } from "./common.js";

const backend = () => store.backend;

const ZONES = [
  ["environments", "access_zone_environments"],
  ["sessions", "access_zone_sessions"],
  ["files", "access_zone_files"],
  ["ssh", "access_zone_ssh"],
  ["plugins", "access_zone_plugins"],
  ["sync", "access_zone_sync"],
  ["profiles", "access_zone_profiles"],
  ["settings", "access_zone_settings"],
];

const LEVELS = [
  ["unavailable", "access_level_none"],
  ["readonly", "access_level_read"],
  ["operate", "access_level_operate"],
  ["manage", "access_level_manage"],
];

const APPROVALS = [
  ["read-only", "ai_approval_read_only"],
  ["every", "ai_approval_every"],
  ["none", "ai_approval_none"],
];

const BUILTIN_NAMES = {
  "builtin-read-only": "access_template_read_only",
  "builtin-everyday": "access_template_everyday",
  "builtin-full-access": "access_full_access",
};

export function templateDisplayName(template) {
  const key = BUILTIN_NAMES[template?.id];
  if (key) return t(key);
  return template?.name || template?.id || "";
}

function resolvePermission(permission, templates) {
  if (!permission) return null;
  if (permission.templateId) {
    return templates.find((tpl) => tpl.id === permission.templateId)?.permission ?? null;
  }
  return permission;
}

function servicePermissionLabel(permission, templates) {
  if (!permission) return t("access_custom");
  if (permission.templateId) {
    const tpl = templates.find((item) => item.id === permission.templateId);
    return tpl ? templateDisplayName(tpl) : t("access_template_missing");
  }
  const baseTpl = permission.basedOnTemplateId
    ? templates.find((item) => item.id === permission.basedOnTemplateId)
    : null;
  const base = (baseTpl ? templateDisplayName(baseTpl) : null) ?? permission.basedOnName;
  return base ? t("access_based_on", base) : t("access_custom");
}

function accessSummary(permission) {
  if (!permission) return "";
  if (permission.fullAccess) return t("access_full_access_summary");
  const values = Object.values(permission.zones ?? {});
  const usable = values.filter((lvl) => lvl === "operate" || lvl === "manage").length;
  const viewable = values.filter((lvl) => lvl === "readonly").length;
  const approval = permission.approval ?? "read-only";
  const approvalKey = APPROVALS.find(([id]) => id === approval)?.[1] ?? "ai_approval_read_only";
  return facts(
    usable > 0 ? tp("access_summary_usable", usable, usable) : null,
    viewable > 0 ? tp("access_summary_viewable", viewable, viewable) : null,
    t(approvalKey),
  );
}

function toWirePermission(perm) {
  return {
    fullAccess: Boolean(perm?.fullAccess),
    zones: { ...(perm?.zones ?? {}) },
    environments: Array.isArray(perm?.environments) ? [...perm.environments] : "all",
    sshHosts: Array.isArray(perm?.sshHosts) ? [...perm.sshHosts] : "all",
    approval: perm?.approval ?? "read-only",
  };
}

function toWireServicePermission(perm) {
  if (perm?.templateId) return { templateId: perm.templateId };
  const out = toWirePermission(perm);
  if (perm?.basedOnTemplateId) out.basedOnTemplateId = perm.basedOnTemplateId;
  if (perm?.basedOnName) out.basedOnName = perm.basedOnName;
  return out;
}

function frame(children, actions = null) {
  setTopbarTitle(null);
  setTopbarActions(actions);
  renderShell();
  return h("div", { class: "zt-page zt-settings" }, centeredList(children));
}

function warningIcon(className = "zt-access-warn") {
  return appIcon("ic_warning", className);
}

/** Adds an optional warning icon to a row's supporting line, matching ServicePermissionLine. */
function setSupportLine(row, label, fullAccess) {
  const main = row.querySelector(".zt-row-main");
  if (!main) return row;
  row.querySelector(".zt-row-support")?.remove();
  const support = h(
    "span",
    { class: `zt-row-support zt-access-perm-line ${fullAccess ? "is-full-access" : ""}`.trim() },
    fullAccess ? warningIcon("zt-access-warn is-small") : null,
    h("span", { text: label }),
  );
  main.append(support);
  return row;
}

/** Appends an inline warning icon beside a template row's name when full access is enabled. */
function markFullAccessName(row, fullAccess) {
  if (!fullAccess) return row;
  const labelEl = row.querySelector(".zt-row-label");
  if (!labelEl) return row;
  labelEl.classList.add("zt-access-name");
  labelEl.append(warningIcon("zt-access-warn is-small"));
  return row;
}

function nameDialog({ title, fieldLabel, initial = "", confirmLabel, onConfirm }) {
  const input = textInput({ value: initial, placeholder: fieldLabel });
  let submitBtn = null;
  const submit = () => {
    const trimmed = input.value.trim();
    if (!trimmed) return false;
    onConfirm(trimmed);
    return true;
  };
  input.addEventListener("input", () => {
    if (submitBtn) submitBtn.disabled = !input.value.trim();
  });
  input.addEventListener("keydown", (event) => {
    if (event.key === "Enter" && input.value.trim()) {
      event.preventDefault();
      submitBtn?.click();
    }
  });
  dialog({
    title,
    body: field(fieldLabel, input),
    actions: [
      { label: t("cancel") },
      { label: confirmLabel, primary: true, disabled: !initial.trim(), onClick: submit },
    ],
  });
  const btns = document.querySelectorAll("#dialogRegion .dialog-actions .button-primary");
  submitBtn = btns[btns.length - 1] ?? null;
  setTimeout(() => input.focus(), 0);
}

// --- Shared permission editor (AccessPermissionEditor.kt) ---------------------

function fullAccessRow(checked) {
  const row = switchRow({
    label: t("access_full_access"),
    supporting: t("access_full_access_summary"),
    checked,
    disabled: true,
  });
  row.classList.add("zt-access-full-row");
  const iconWrap = h("span", { class: "zt-row-icon zt-access-warn-icon" }, warningIcon());
  row.prepend(iconWrap);
  return row;
}

function checkboxRow({ label, checked, disabled, onChange }) {
  const row = h(
    "div",
    {
      class: `zt-row zt-choice-row zt-scope-item ${checked ? "is-checked" : ""} ${disabled ? "is-disabled" : ""}`.trim(),
      role: "checkbox",
      tabindex: disabled ? -1 : 0,
      attrs: { "aria-checked": String(checked), "aria-disabled": disabled ? "true" : null },
    },
    h("span", { class: `zt-select ${checked ? "is-checked" : ""}` }, checked ? appIcon("ic_check", "zt-icon is-small") : ""),
    h("span", { class: "zt-row-main" }, h("span", { class: "zt-row-label", text: label })),
  );
  if (!disabled && onChange) {
    row.addEventListener("click", () => onChange(!checked));
  }
  return row;
}

function scopeSection({ scope, objects, allLabel, locked, onChange }) {
  const isAll = scope === "all" || !Array.isArray(scope);
  const selectedIds = new Set(Array.isArray(scope) ? scope : []);
  const nodes = [
    choiceRow({
      label: allLabel,
      selected: isAll,
      disabled: locked,
      onClick: () => { if (!locked && !isAll) onChange("all"); },
    }),
    choiceRow({
      label: t("access_scope_selected"),
      selected: !isAll,
      disabled: locked,
      onClick: () => { if (!locked && isAll) onChange([]); },
    }),
  ];
  if (!isAll) {
    for (const item of objects) {
      const checked = selectedIds.has(item.id);
      nodes.push(checkboxRow({
        label: item.name,
        checked,
        disabled: locked,
        onChange: (next) => {
          if (locked) return;
          const nextSet = new Set(selectedIds);
          if (next) nextSet.add(item.id);
          else nextSet.delete(item.id);
          onChange([...nextSet]);
        },
      }));
    }
  }
  return h("div", { class: "zt-row-group zt-scope-group" }, nodes);
}

function permissionEditor(permission, environments, sshHosts, { enabled, onChange }) {
  const fullAccess = Boolean(permission?.fullAccess);
  const locked = fullAccess || !enabled;
  const nodes = [
    h("div", { class: "zt-row-group" }, fullAccessRow(fullAccess)),
  ];

  for (const [zoneId, zoneLabel] of ZONES) {
    const level = fullAccess ? "manage" : (permission?.zones?.[zoneId] ?? "unavailable");
    const selectedIdx = Math.max(0, LEVELS.findIndex(([id]) => id === level));
    const seg = segmented(
      LEVELS.map(([, label]) => ({ label: t(label) })),
      selectedIdx,
      (index) => {
        if (locked) return;
        const nextLevel = LEVELS[index][0];
        onChange({
          ...permission,
          zones: { ...(permission?.zones ?? {}), [zoneId]: nextLevel },
        });
      },
      { className: locked ? "is-disabled" : "" },
    );
    const zoneChildren = [
      groupHeading(t(zoneLabel)),
      h("div", { class: `zt-settings-block ${locked ? "is-locked" : ""}`.trim() }, seg),
    ];
    if (level !== "unavailable") {
      if (zoneId === "environments") {
        zoneChildren.push(scopeSection({
          scope: fullAccess ? "all" : permission.environments,
          objects: environments,
          allLabel: t("access_scope_all_environments"),
          locked,
          onChange: (environmentsScope) => onChange({ ...permission, environments: environmentsScope }),
        }));
      } else if (zoneId === "ssh") {
        zoneChildren.push(scopeSection({
          scope: fullAccess ? "all" : permission.sshHosts,
          objects: sshHosts,
          allLabel: t("access_scope_all_hosts"),
          locked,
          onChange: (sshScope) => onChange({ ...permission, sshHosts: sshScope }),
        }));
      }
    }
    nodes.push(h("div", { class: `zt-access-zone ${locked ? "is-locked" : ""}`.trim() }, zoneChildren));
  }

  const approval = permission?.approval ?? "read-only";
  nodes.push(
    groupHeading(t("access_approval")),
    h(
      "div",
      { class: `zt-row-group ${locked ? "is-locked" : ""}`.trim() },
      APPROVALS.map(([id, label]) => choiceRow({
        label: t(label),
        selected: approval === id,
        disabled: locked,
        onClick: () => { if (!locked) onChange({ ...permission, approval: id }); },
      })),
    ),
  );

  return nodes;
}

// --- MCP pages ---------------------------------------------------------------

function mcpPage() {
  return mountPage(async () => {
    const b = backend();
    const [services, templates] = await Promise.all([
      b.listServices(),
      supports(b, "access/templates") ? b.listTemplates() : Promise.resolve([]),
    ]);
    const children = [groupHeading(t("mcp_services"))];
    if (!services.length) {
      children.push(h("p", { class: "zt-dialog-text zt-settings-block", text: t("mcp_services_empty") }));
    } else {
      children.push(h(
        "div",
        { class: "zt-row-group" },
        services.map((service) => {
          const resolved = resolvePermission(service.permission, templates);
          const permLabel = servicePermissionLabel(service.permission, templates);
          const supportText = service.disabled ? facts(permLabel, t("mcp_service_disabled")) : permLabel;
          const row = actionRow({
            label: service.name,
            supporting: supportText,
            onClick: () => navigate(`/settings/mcp/${encodeURIComponent(service.id)}`),
          });
          return setSupportLine(row, supportText, resolved?.fullAccess === true);
        }),
      ));
    }
    return frame(children);
  });
}

function mcpServicePage(params) {
  return mountPage(async () => {
    const b = backend();
    const [services, templates] = await Promise.all([
      b.listServices(),
      supports(b, "access/templates") ? b.listTemplates() : Promise.resolve([]),
    ]);
    const service = services.find((s) => s.id === params.id);
    if (!service) {
      return frame([
        emptyPanel({
          iconName: "ic_info",
          title: t("web_not_found_title"),
          message: params.id,
        }),
      ]);
    }

    const resolved = resolvePermission(service.permission, templates);
    const permLabel = servicePermissionLabel(service.permission, templates);
    const address = `/mcp/${service.pathSegment}`;
    const copyTrail = h("span", { class: "zt-row-trail" }, appIcon("ic_copy"));
    const addressRow = actionRow({
      label: address,
      inPlace: true,
      trailing: copyTrail,
      onClick: async () => {
        try {
          await navigator.clipboard?.writeText(address);
          copyTrail.replaceChildren(appIcon("ic_check"));
          toast(t("copied"));
        } catch (_) {
          toast(t("err_generic"), { error: true });
        }
      },
    });

    const permRow = actionRow({
      label: t("access_permission"),
      supporting: permLabel,
      onClick: () => navigate(`/settings/mcp/${encodeURIComponent(service.id)}/permission`),
    });
    setSupportLine(permRow, permLabel, resolved?.fullAccess === true);

    const actionRows = [permRow];
    if (supports(b, "access/services/set-disabled") && can(b, "settings", "operate")) {
      actionRows.push(switchRow({
        label: t("mcp_service_on"),
        supporting: t("mcp_service_on_note"),
        checked: !service.disabled,
        onChange: async (on) => {
          try {
            await b.setServiceDisabled(service.id, !on);
          } catch (error) {
            toast(error?.message || t("err_generic"), { error: true });
          }
          mcpServicePage(params);
        },
      }));
    }
    if (supports(b, "access/services/delete") && can(b, "settings", "manage")) {
      actionRows.push(actionRow({
        label: t("mcp_service_delete"),
        iconName: "ic_delete",
        danger: true,
        inPlace: true,
        onClick: async () => {
          const ok = await confirmDialog({
            message: t("mcp_service_delete_confirm", service.name),
            confirmLabel: t("delete"),
            danger: true,
          });
          if (!ok) return;
          try {
            await b.deleteService(service.id);
            navigate("/settings/mcp", { replace: true });
          } catch (error) {
            toast(error?.message || t("err_generic"), { error: true });
          }
        },
      }));
    }

    return frame([
      h("div", { class: "zt-access-identity" }, sectionHeading(service.name)),
      groupHeading(t("access_address")),
      h("div", { class: "zt-row-group" }, addressRow),
      h("div", { class: "zt-row-group" }, actionRows),
    ]);
  });
}

function mcpServicePermissionPage(params) {
  return mountPage(async () => {
    const b = backend();
    const [services, templates, environments, sshHosts] = await Promise.all([
      b.listServices(),
      supports(b, "access/templates") ? b.listTemplates() : Promise.resolve([]),
      can(b, "environments") && supports(b, "environments/list") ? b.listEnvironments() : Promise.resolve([]),
      can(b, "ssh") && supports(b, "ssh/list") ? b.listSshHosts() : Promise.resolve([]),
    ]);
    const service = services.find((s) => s.id === params.id);
    if (!service) {
      return frame([
        emptyPanel({ iconName: "ic_info", title: t("web_not_found_title"), message: params.id }),
      ]);
    }

    const editable = can(b, "settings", "operate") && supports(b, "access/services/permission");
    const permission = service.permission;
    const isCustom = !permission?.templateId;
    const resolved = resolvePermission(permission, templates);

    const applyPermission = async (nextPerm) => {
      try {
        await b.updateServicePermission(service.id, toWireServicePermission(nextPerm));
      } catch (error) {
        toast(error?.message || t("err_generic"), { error: true });
      }
      mcpServicePermissionPage(params);
    };

    const choiceRows = templates.map((tpl) => {
      const isFull = tpl.permission?.fullAccess === true;
      const name = templateDisplayName(tpl);
      // The trailing button opens the template itself; it stops the click so the row does not also select it.
      const openButton = h("button", {
        class: "icon-button",
        type: "button",
        attrs: { "aria-label": tpl.builtin ? t("access_template_view_named", name) : t("access_template_edit_named", name) },
        title: tpl.builtin ? t("access_template_view_named", name) : t("access_template_edit_named", name),
        onClick: (event) => {
          event.stopPropagation();
          navigate(`/settings/templates/${encodeURIComponent(tpl.id)}`);
        },
      }, appIcon(tpl.builtin ? "ic_visibility" : "ic_edit"));
      const row = choiceRow({
        label: name,
        selected: !isCustom && permission?.templateId === tpl.id,
        disabled: !editable || isFull,
        trailing: openButton,
        onClick: () => {
          if (editable && !isFull) applyPermission({ templateId: tpl.id });
        },
      });
      if (isFull) row.append(h("span", { class: "zt-row-trail zt-access-warn-icon" }, warningIcon()));
      return row;
    });

    choiceRows.push(choiceRow({
      label: isCustom ? servicePermissionLabel(permission, templates) : t("access_custom"),
      selected: isCustom,
      disabled: !editable || (resolved?.fullAccess === true && !isCustom),
      onClick: () => {
        if (!editable || isCustom || !resolved || resolved.fullAccess) return;
        const baseId = permission?.templateId ?? null;
        const baseTpl = baseId ? templates.find((item) => item.id === baseId) : null;
        applyPermission({
          ...resolved,
          basedOnTemplateId: baseId,
          basedOnName: baseTpl ? templateDisplayName(baseTpl) : null,
        });
      },
    }));

    const children = [
      groupHeading(t("access_follow_template")),
      h("div", { class: "zt-row-group" }, choiceRows),
    ];

    if (isCustom) {
      children.push(...permissionEditor(permission, environments, sshHosts, {
        enabled: editable,
        onChange: (edited) => applyPermission({
          ...edited,
          basedOnTemplateId: permission.basedOnTemplateId ?? null,
          basedOnName: permission.basedOnName ?? null,
        }),
      }));
      if (editable && supports(b, "access/templates/save") && !permission.fullAccess) {
        const defaultCopy = permission.basedOnName
          ? t("access_template_copy_name", permission.basedOnName)
          : "";
        children.push(h(
          "div",
          { class: "zt-row-group" },
          actionRow({
            label: t("access_save_as_template"),
            iconName: "ic_copy",
            inPlace: true,
            onClick: () => nameDialog({
              title: t("access_save_as_template"),
              fieldLabel: t("access_template_name"),
              initial: defaultCopy,
              confirmLabel: t("access_template_create"),
              onConfirm: async (name) => {
                try {
                  await b.saveTemplate({
                    id: "",
                    builtin: false,
                    name,
                    permission: toWirePermission(permission),
                  });
                  toast(name);
                } catch (error) {
                  toast(error?.message || t("err_generic"), { error: true });
                }
              },
            }),
          }),
        ));
      }
    }

    return frame(children);
  });
}

// --- Permission templates pages ----------------------------------------------

function newTemplateDialog(templates) {
  let name = "";
  const selectable = templates.filter((tpl) => !tpl.permission?.fullAccess);
  let fromId = selectable.find((tpl) => tpl.id === "builtin-everyday")?.id ?? selectable[0]?.id ?? "";
  let submitBtn = null;

  const nameInput = textInput({ value: "", placeholder: t("access_template_name") });
  nameInput.addEventListener("input", () => {
    name = nameInput.value;
    if (submitBtn) submitBtn.disabled = !name.trim() || !fromId;
  });

  const listWrap = h("div", { class: "zt-choice-list zt-dialog-choices" });
  const renderChoices = () => {
    listWrap.replaceChildren(
      ...templates.map((tpl) => {
        const isFull = tpl.permission?.fullAccess === true;
        const row = choiceRow({
          label: templateDisplayName(tpl),
          selected: fromId === tpl.id,
          disabled: isFull,
          onClick: () => {
            if (isFull) return;
            fromId = tpl.id;
            renderChoices();
          },
        });
        if (isFull) row.append(h("span", { class: "zt-row-trail zt-access-warn-icon" }, warningIcon()));
        return row;
      }),
    );
  };
  renderChoices();

  dialog({
    title: t("access_template_new"),
    body: h(
      "div",
      { class: "zt-dialog-stack" },
      field(t("access_template_name"), nameInput),
      h("div", { class: "zt-field-label", text: t("access_template_based_on") }),
      listWrap,
    ),
    actions: [
      { label: t("cancel") },
      {
        label: t("access_template_create"),
        primary: true,
        disabled: true,
        onClick: async () => {
          const trimmed = name.trim();
          const base = templates.find((tpl) => tpl.id === fromId);
          if (!trimmed || !base || base.permission?.fullAccess) return false;
          try {
            const saved = await backend().saveTemplate({
              id: "",
              builtin: false,
              name: trimmed,
              permission: toWirePermission(base.permission),
            });
            if (saved?.id) navigate(`/settings/templates/${encodeURIComponent(saved.id)}`);
            else accessTemplatesPage();
          } catch (error) {
            toast(error?.message || t("err_generic"), { error: true });
          }
          return true;
        },
      },
    ],
  });
  const btns = document.querySelectorAll("#dialogRegion .dialog-actions .button-primary");
  submitBtn = btns[btns.length - 1] ?? null;
  setTimeout(() => nameInput.focus(), 0);
}

function accessTemplatesPage() {
  return mountPage(async () => {
    const b = backend();
    const templates = await b.listTemplates();
    const canCreate = can(b, "settings", "operate") && supports(b, "access/templates/save");
    const actions = canCreate ? h(
      "button",
      {
        class: "icon-button",
        type: "button",
        title: t("access_template_new"),
        attrs: { "aria-label": t("access_template_new") },
        onClick: () => newTemplateDialog(templates),
      },
      appIcon("ic_add"),
    ) : null;

    const children = [];
    for (const builtin of [true, false]) {
      const group = templates.filter((tpl) => Boolean(tpl.builtin) === builtin);
      if (!group.length) continue;
      children.push(
        groupHeading(t(builtin ? "access_templates_builtin" : "access_templates_mine")),
        h(
          "div",
          { class: "zt-row-group" },
          group.map((tpl) => {
            const row = actionRow({
              label: templateDisplayName(tpl),
              supporting: accessSummary(tpl.permission),
              onClick: () => navigate(`/settings/templates/${encodeURIComponent(tpl.id)}`),
            });
            return markFullAccessName(row, tpl.permission?.fullAccess === true);
          }),
        ),
      );
    }
    return frame(children, actions);
  });
}

function builtinTemplateSummary(permission) {
  const full = Boolean(permission?.fullAccess);
  const rows = ZONES.map(([zoneId, zoneLabel]) => {
    const level = full ? "manage" : (permission?.zones?.[zoneId] ?? "unavailable");
    const levelKey = LEVELS.find(([id]) => id === level)?.[1] ?? "access_level_none";
    return actionRow({ label: t(zoneLabel), value: t(levelKey), inPlace: true });
  });
  const approval = full ? "none" : (permission?.approval ?? "read-only");
  const approvalKey = APPROVALS.find(([id]) => id === approval)?.[1] ?? "ai_approval_read_only";
  rows.push(actionRow({ label: t("access_approval"), value: t(approvalKey), inPlace: true }));
  return h("div", { class: "zt-row-group" }, rows);
}

function accessTemplateDetailPage(params) {
  return mountPage(async () => {
    const b = backend();
    const [templates, services, environments, sshHosts] = await Promise.all([
      b.listTemplates(),
      supports(b, "access/services") ? b.listServices() : Promise.resolve([]),
      can(b, "environments") && supports(b, "environments/list") ? b.listEnvironments() : Promise.resolve([]),
      can(b, "ssh") && supports(b, "ssh/list") ? b.listSshHosts() : Promise.resolve([]),
    ]);
    const template = templates.find((tpl) => tpl.id === params.id);
    if (!template) {
      return frame([
        emptyPanel({ iconName: "ic_info", title: t("web_not_found_title"), message: params.id }),
      ]);
    }

    const name = templateDisplayName(template);
    const canSave = can(b, "settings", "operate") && supports(b, "access/templates/save");
    const canDelete = can(b, "settings", "manage") && supports(b, "access/templates/delete");
    const editable = !template.builtin && canSave;

    const duplicateRow = actionRow({
      label: t("access_template_duplicate"),
      iconName: "ic_copy",
      inPlace: true,
      disabled: !canSave || template.permission?.fullAccess === true,
      onClick: () => {
        if (!canSave || template.permission?.fullAccess) return;
        nameDialog({
          title: t("access_template_duplicate"),
          fieldLabel: t("access_template_name"),
          initial: t("access_template_copy_name", name),
          confirmLabel: t("access_template_create"),
          onConfirm: async (newName) => {
            try {
              const saved = await b.saveTemplate({
                id: "",
                builtin: false,
                name: newName,
                permission: toWirePermission(template.permission),
              });
              if (saved?.id) navigate(`/settings/templates/${encodeURIComponent(saved.id)}`);
              else navigate("/settings/templates");
            } catch (error) {
              toast(error?.message || t("err_generic"), { error: true });
            }
          },
        });
      },
    });

    const headerRow = h(
      "div",
      { class: "zt-access-identity zt-access-detail-head" },
      h(
        "div",
        { class: "zt-access-detail-title" },
        sectionHeading(name),
        h("p", {
          class: "zt-row-support",
          text: t(template.builtin ? "access_template_builtin_note" : "access_template_mine_note"),
        }),
      ),
      editable ? h(
        "button",
        {
          class: "icon-button",
          type: "button",
          title: t("rename"),
          attrs: { "aria-label": t("rename") },
          onClick: () => nameDialog({
            title: t("rename"),
            fieldLabel: t("access_template_name"),
            initial: name,
            confirmLabel: t("save"),
            onConfirm: async (nextName) => {
              try {
                await b.saveTemplate({
                  id: template.id,
                  builtin: false,
                  name: nextName,
                  permission: toWirePermission(template.permission),
                });
                accessTemplateDetailPage(params);
              } catch (error) {
                toast(error?.message || t("err_generic"), { error: true });
              }
            },
          }),
        },
        appIcon("ic_edit"),
      ) : null,
    );

    const children = [headerRow];
    if (template.builtin) {
      // Built-in templates show a read-only level summary and "Copy as new template" at the top.
      children.push(
        h("div", { class: "zt-row-group" }, duplicateRow),
        builtinTemplateSummary(template.permission),
      );
    } else {
      children.push(...permissionEditor(template.permission, environments, sshHosts, {
        enabled: editable,
        onChange: async (nextPerm) => {
          try {
            await b.saveTemplate({
              id: template.id,
              builtin: false,
              name: template.name,
              permission: toWirePermission(nextPerm),
            });
          } catch (error) {
            toast(error?.message || t("err_generic"), { error: true });
          }
          accessTemplateDetailPage(params);
        },
      }));

      const bottomActions = [];
      if (canSave) bottomActions.push(duplicateRow);
      if (canDelete) {
        bottomActions.push(actionRow({
          label: t("access_template_delete"),
          iconName: "ic_delete",
          danger: true,
          inPlace: true,
          onClick: async () => {
            const users = services.filter((s) => s.permission?.templateId === template.id);
            if (users.length) {
              dialog({
                title: t("access_template_in_use_title"),
                body: h(
                  "div",
                  { class: "zt-dialog-stack" },
                  h("p", { class: "zt-dialog-text", text: t("access_template_in_use_body") }),
                  users.map((u) => h("div", { class: "zt-row-label", text: u.name })),
                ),
                actions: [{ label: t("close"), primary: true }],
              });
              return;
            }
            const ok = await confirmDialog({
              message: t("access_template_delete_confirm", name),
              confirmLabel: t("delete"),
              danger: true,
            });
            if (!ok) return;
            try {
              await b.deleteTemplate(template.id);
              navigate("/settings/templates", { replace: true });
            } catch (error) {
              toast(error?.message || t("err_generic"), { error: true });
            }
          },
        }));
      }
      if (bottomActions.length) children.push(h("div", { class: "zt-row-group" }, bottomActions));
    }

    return frame(children);
  });
}

export const mcpRoute = {
  title: () => t("mcp"),
  parent: "/settings",
  render: mcpPage,
};

export const mcpServiceRoute = {
  title: () => t("mcp"),
  parent: "/settings/mcp",
  render: mcpServicePage,
};

export const mcpServicePermissionRoute = {
  title: () => t("access_permission"),
  parent: (params) => `/settings/mcp/${encodeURIComponent(params?.id ?? "")}`,
  render: mcpServicePermissionPage,
};

export const accessTemplatesRoute = {
  title: () => t("access_templates"),
  parent: "/settings",
  render: accessTemplatesPage,
};

export const accessTemplateDetailRoute = {
  title: () => t("access_templates"),
  parent: "/settings/templates",
  render: accessTemplateDetailPage,
};
