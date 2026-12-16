// DOM helpers and the shared components, named after common/CommonUi.kt so the
// web pages read like the phone screens they mirror.

import { t } from "./i18n.js";
import { icon } from "./icons.js";
import { calm } from "./motion.js";

/** h("div", {class:"x", onclick:fn, text:"hi"}, child, "raw text") */
export function h(tag, attrs = {}, ...children) {
  const el = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs)) {
    if (value === null || value === undefined || value === false) continue;
    if (key === "class") el.className = value;
    else if (key === "text") el.textContent = value;
    else if (key === "html") el.innerHTML = value;
    else if (key === "dataset") Object.assign(el.dataset, value);
    else if (key === "style" && typeof value === "object") Object.assign(el.style, value);
    else if (key.startsWith("on") && typeof value === "function") {
      el.addEventListener(key.slice(2).toLowerCase(), value);
    } else if (key === "attrs") {
      for (const [k, v] of Object.entries(value)) el.setAttribute(k, v);
    } else {
      el.setAttribute(key, value === true ? "" : String(value));
    }
  }
  for (const child of children.flat(Infinity)) {
    if (child === null || child === undefined || child === false) continue;
    el.append(child instanceof Node ? child : document.createTextNode(String(child)));
  }
  return el;
}

/** CenteredList: content column capped at 720 px like the phone's list. */
export function centeredList(children, className = "") {
  return h("div", { class: `zt-list ${className}`.trim() }, children);
}

/** HomeGroupHeading / SectionHeading. */
export function groupHeading(text, className = "") {
  return h("h2", { class: `zt-group-heading ${className}`.trim(), text });
}

export function sectionHeading(text, { small = false, className = "" } = {}) {
  return h("h3", {
    class: `zt-section-heading ${small ? "is-small" : ""} ${className}`.trim(),
    text,
  });
}

/** AppIcon: a named drawable at icon size. */
export function appIcon(name, className = "") {
  return icon(name, `zt-icon ${className}`.trim());
}

/** Badge tones matching the app's status colors. */
export function badge(tone, label) {
  return h("span", { class: `badge ${tone}`, text: label });
}

/** SelectionCircle / SelectionMark: null = not selecting, bool = checked state. */
export function selectionMark(state) {
  if (state === null || state === undefined) return h("span", { class: "zt-select-space" });
  return h("span", {
    class: `zt-select ${state ? "is-checked" : ""}`,
    attrs: { role: "checkbox", "aria-checked": String(state) },
  }, state ? appIcon("ic_check", "zt-icon is-small") : "");
}

/**
 * AppActionRow: a list row — optional leading icon, label, optional value,
 * trailing chevron. Used for settings entries and menu-like rows.
 */
/**
 * A tappable row. The chevron means "opens the next page"; a row that acts where it is (opens a
 * dialog, exports, deletes) passes `inPlace` and has none, as on the phone.
 */
export function actionRow({ label, value, supporting, iconName, onClick, danger = false, disabled = false, className = "", trailing, inPlace = false } = {}) {
  const row = h(
    "div",
    {
      class: `zt-row zt-action-row ${danger ? "is-danger" : ""} ${disabled ? "is-disabled" : ""} ${onClick ? "" : "is-static"} ${className}`.trim(),
      // A row without an action is information, not a control.
      role: onClick ? "button" : null,
      tabindex: onClick && !disabled ? 0 : null,
      attrs: { "aria-disabled": disabled ? "true" : null },
    },
    iconName ? h("span", { class: "zt-row-icon" }, appIcon(iconName)) : h("span", { class: "zt-row-icon is-empty" }),
    h("span", { class: "zt-row-main" },
      h("span", { class: "zt-row-label", text: label }),
      supporting ? h("span", { class: "zt-row-support", text: supporting }) : null,
      value ? h("span", { class: "zt-row-value", text: value }) : null),
    trailing ?? (inPlace ? null : h("span", { class: "zt-row-chevron" }, appIcon("ic_chevron"))),
  );
  if (!disabled && onClick) {
    row.addEventListener("click", onClick);
  }
  return row;
}

/**
 * The page's main action where the phone uses a filled Button (create, install), drawn
 * like a dialog's confirm button.
 */
export function filledButton(label, onClick, { disabled = false } = {}) {
  const btn = h("button", { class: "button button-primary", type: "button", disabled }, label);
  if (onClick) btn.addEventListener("click", onClick);
  return btn;
}

export function textButton(label, onClick, { tone = "primary", iconName, disabled = false, className = "" } = {}) {
  const tones = { primary: "", danger: "is-danger", muted: "is-muted" };
  const btn = h(
    "button",
    {
      class: `zt-text-button ${tones[tone] ?? ""} ${className}`.trim(),
      type: "button",
      disabled,
    },
    iconName ? appIcon(iconName) : null,
    label,
  );
  if (onClick) btn.addEventListener("click", onClick);
  return btn;
}

/** SwitchRow: label + supporting text + switch. */
export function switchRow({ label, supporting, checked, onChange, disabled = false } = {}) {
  const input = h("input", {
    type: "checkbox",
    checked,
    disabled,
    attrs: { role: "switch", "aria-checked": String(checked) },
  });
  input.addEventListener("change", () => onChange?.(input.checked));
  return h(
    "label",
    { class: `zt-row zt-switch-row ${disabled ? "is-disabled" : ""}` },
    h("span", { class: "zt-row-main" },
      h("span", { class: "zt-row-label", text: label }),
      supporting ? h("span", { class: "zt-row-support", text: supporting }) : null),
    h("span", { class: "zt-switch" }, input, h("span", { class: "zt-switch-track" })),
  );
}

/** ChoiceRow: radio-style option row with optional supporting text and tag. */
export function choiceRow({ label, supporting, tag, selected, onClick, disabled = false, trailing = null } = {}) {
  const row = h(
    "div",
    {
      class: `zt-row zt-choice-row ${selected ? "is-selected" : ""} ${disabled ? "is-disabled" : ""}`,
      role: "radio",
      attrs: { "aria-checked": String(selected), tabindex: disabled ? -1 : 0 },
    },
    h("span", { class: `zt-radio ${selected ? "is-checked" : ""}` }),
    h("span", { class: "zt-row-main" },
      h("span", { class: "zt-row-label", text: label }),
      supporting ? h("span", { class: "zt-row-support", text: supporting }) : null),
    tag ? h("span", { class: "zt-tag", text: tag }) : null,
    trailing,
  );
  if (!disabled && onClick) {
    row.addEventListener("click", onClick);
  }
  return row;
}

/** SegmentedChoice: one segmented control; options [{label, icon, compactLabel}]. */
export function segmented(options, selected, onSelect, { className = "" } = {}) {
  const group = h("div", { class: `zt-segmented ${className}`.trim(), role: "radiogroup" });
  options.forEach((option, index) => {
    const btn = h(
      "button",
      {
        class: `zt-segment ${index === selected ? "is-active" : ""}`,
        type: "button",
        role: "radio",
        attrs: { "aria-checked": String(index === selected) },
      },
      option.icon ? appIcon(option.icon) : null,
      h("span", { text: option.label }),
    );
    btn.addEventListener("click", () => onSelect(index));
    group.append(btn);
  });
  return group;
}

/** InfoRow / facts line inside detail pages. */
export function infoRow(label, value) {
  return h("div", { class: "zt-info-row" },
    h("span", { class: "zt-info-label", text: label }),
    h("span", { class: "zt-info-value", text: value ?? "—" }));
}

/** EmptyPanel: centered icon + title + message + optional action. */
export function emptyPanel({ iconName = "ic_layers", title, message, action } = {}) {
  return h("div", { class: "zt-empty" },
    h("span", { class: "zt-empty-icon" }, appIcon(iconName, "zt-icon is-large")),
    h("h2", { class: "zt-empty-title", text: title }),
    h("p", { class: "zt-empty-body", text: message }),
    action ? h("div", { class: "zt-empty-action" }, action) : null);
}

/** StoredDataUnreadableNotice: records failed to decode; must be reported. */
export function unreadableNotice({ title, body, onReport } = {}) {
  return h("div", { class: "zt-alert is-error zt-unreadable" },
    h("strong", { text: title }),
    h("p", { text: body }),
    onReport ? textButton(t("problem_report_entry"), onReport, { tone: "muted" }) : null);
}

/** Modal dialog; resolves when closed. */
export function dialog({ title, body, actions = [], wide = false, onClose } = {}) {
  const region = document.getElementById("dialogRegion");
  if (!region) return Promise.resolve();
  return new Promise((resolve) => {
    let closed = false;
    const close = () => {
      if (closed) return;
      closed = true;
      document.removeEventListener("keydown", onKey);
      leave(backdrop);
      resolve();
    };
    const onKey = (event) => {
      if (event.key === "Escape") close();
    };
    const actionButtons = actions.map((a) => {
      const btn = h("button", {
        class: `zt-text-button ${a.primary ? "button-primary" : a.danger ? "is-danger button-danger" : "is-muted button-ghost"}`,
        type: "button",
        disabled: a.disabled,
      }, a.label);
      btn.addEventListener("click", () => {
        const result = a.onClick?.();
        if (result !== false) close();
      });
      return btn;
    });
    const backdrop = h("div", { class: "dialog-backdrop", role: "presentation" },
      h("div", {
        class: `dialog zt-dialog ${wide ? "is-wide" : ""}`,
        role: "dialog",
        tabindex: -1,
        attrs: { "aria-modal": "true", "aria-label": title ?? "" },
      },
        title ? h("div", { class: "dialog-heading" }, h("h2", { text: title })) : null,
        typeof body === "function" ? body(close) : h("div", { class: "zt-dialog-body" }, body),
        h("div", { class: "dialog-actions" }, actionButtons)));
    backdrop.addEventListener("click", (event) => {
      if (event.target === backdrop) close();
    });
    document.addEventListener("keydown", onKey);
    region.append(backdrop);
    // A field takes focus; otherwise the dialog itself does, so Tab starts inside it.
    (backdrop.querySelector("input, textarea, select") ?? backdrop.querySelector(".dialog"))?.focus();
  });
}

/**
 * Confirm dialog helper; resolves true when the confirm action ran, false when
 * the dialog closed any other way (cancel, backdrop, Escape).
 */
export function confirmDialog({ title, body, confirmLabel, danger = false, onConfirm } = {}) {
  return new Promise((resolve) => {
    let confirmed = false;
    dialog({
      title,
      body: typeof body === "string" ? h("p", { class: "zt-dialog-text", text: body }) : body,
      actions: [
        { label: t("cancel"), onClick: () => false },
        {
          label: confirmLabel ?? t("web_confirm"),
          primary: !danger,
          danger,
          onClick: () => {
            confirmed = true;
            onConfirm?.();
            return true;
          },
        },
      ],
    }).then(() => resolve(confirmed));
  });
}

/** Bottom sheet for narrow screens (phone parity). */
export function sheet({ title, body, actions = [] } = {}) {
  const region = document.getElementById("dialogRegion");
  if (!region) return Promise.resolve();
  return new Promise((resolve) => {
    let closed = false;
    const close = () => {
      if (closed) return;
      closed = true;
      leave(backdrop);
      resolve();
    };
    const backdrop = h("div", { class: "zt-sheet-backdrop", role: "presentation" },
      h("div", {
        class: "zt-sheet",
        role: "dialog",
        attrs: { "aria-modal": "true", "aria-label": title ?? "" },
      },
        h("div", { class: "zt-sheet-grip" }),
        title ? h("h2", { class: "zt-sheet-title", text: title }) : null,
        typeof body === "function" ? body(close) : body,
        actions.length
          ? h("div", { class: "zt-sheet-actions" }, actions.map((a) => {
              const btn = h("button", {
                class: `button ${a.primary ? "button-primary" : a.danger ? "button-danger" : ""}`,
                type: "button",
              }, a.label);
              btn.addEventListener("click", () => {
                const result = a.onClick?.();
                if (result !== false) close();
              });
              return btn;
            }))
          : null));
    backdrop.addEventListener("click", (event) => {
      if (event.target === backdrop) close();
    });
    region.append(backdrop);
  });
}

/** Plays an overlay's exit, then removes it; without motion it goes at once. */
function leave(node) {
  if (calm()) {
    node.remove();
    return;
  }
  node.classList.add("is-closing");
  node.style.pointerEvents = "none";
  const done = () => node.remove();
  node.addEventListener("animationend", (event) => {
    if (event.target === node.firstElementChild || event.target === node) done();
  });
  setTimeout(done, 400);
}

/** Field helpers: labeled text input / textarea / select wrappers. */
export function field({ label, help, forId } = {}, ...children) {
  return h("div", { class: "field" },
    label ? h("label", { class: "field-label-text", text: label, attrs: forId ? { for: forId } : {} }) : null,
    ...children,
    help ? h("span", { class: "field-help", text: help }) : null);
}

export function textInput({ value = "", placeholder, type = "text", onInput, attrs = {} } = {}) {
  const input = h("input", {
    class: "field-input",
    type,
    value,
    placeholder,
    attrs,
  });
  if (onInput) input.addEventListener("input", () => onInput(input.value));
  return input;
}

/**
 * Rows and cards drawn as role="button" or role="radio" act on Enter and Space like a native
 * button, through their click handler. One listener for the whole page, so no row needs its
 * own (and none can fire twice).
 */
export function installKeyboardActivation() {
  document.addEventListener("keydown", (event) => {
    if (event.key !== "Enter" && event.key !== " ") return;
    const target = event.target;
    if (!(target instanceof HTMLElement) || target.matches("button, a, input, select, textarea")) return;
    if (!target.matches('[role="button"], [role="radio"]') || target.getAttribute("aria-disabled") === "true") return;
    event.preventDefault();
    target.click();
  });
}

/** Toast feedback (existing regions in index.html). */
export function toast(message, { error = false } = {}) {
  const region = document.getElementById(error ? "errorToastRegion" : "toastRegion");
  if (!region) return;
  const item = h("div", { class: `toast ${error ? "toast-error" : ""}`, text: message });
  region.append(item);
  setTimeout(() => {
    if (calm()) { item.remove(); return; }
    item.classList.add("is-leaving");
    item.addEventListener("animationend", () => item.remove(), { once: true });
  }, 4200);
}
