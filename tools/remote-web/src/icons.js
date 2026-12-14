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
export function icon(name, className = "zt-icon") {
  const node = svgFor(name);
  if (!node) return document.createTextNode("");
  const existing = node.getAttribute("class");
  node.setAttribute("class", [existing, className].filter(Boolean).join(" ") || "zt-icon");
  node.setAttribute("aria-hidden", "true");
  node.setAttribute("focusable", "false");
  return node;
}

export function hasIcon(name) {
  return name in ICONS;
}
