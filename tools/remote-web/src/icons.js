// Icon helper: Android drawables exported by export_icons.py become inline
// SVG. currentColor fills follow the text color, matching how the app tints
// its icons with the content color.

import { ICONS } from "./icons.gen.js";

const parsed = new Map();

function svgFor(name) {
  let node = parsed.get(name);
  if (node === undefined) {
    const markup = ICONS[name];
    if (!markup) {
      parsed.set(name, null);
      return null;
    }
    const template = document.createElement("template");
    template.innerHTML = markup;
    node = template.content.firstElementChild;
    parsed.set(name, node);
  }
  return node ? node.cloneNode(true) : null;
}

/**
 * icon("ic_terminal") → SVGElement sized by CSS (.zt-icon default 24px).
 * Unknown names render nothing; callers that need a fallback pass one.
 */
let copies = 0;

export function icon(name, className = "zt-icon") {
  const node = svgFor(name);
  if (!node) return document.createTextNode("");
  // A page resolves url(#g1) to the first element with that id, which may sit inside a
  // hidden copy and then paints nothing; every copy gets ids of its own.
  const owned = node.querySelectorAll("[id]");
  if (owned.length) {
    const suffix = `-${++copies}`;
    for (const el of owned) el.id += suffix;
    for (const el of node.querySelectorAll("[fill^='url(#'], [stroke^='url(#']")) {
      for (const attr of ["fill", "stroke"]) {
        const value = el.getAttribute(attr);
        if (value?.startsWith("url(#")) el.setAttribute(attr, value.replace(/\)$/, `${suffix})`));
      }
    }
  }
  const existing = node.getAttribute("class");
  node.setAttribute("class", [existing, className].filter(Boolean).join(" ") || "zt-icon");
  node.setAttribute("aria-hidden", "true");
  node.setAttribute("focusable", "false");
  return node;
}

export function hasIcon(name) {
  return name in ICONS;
}
