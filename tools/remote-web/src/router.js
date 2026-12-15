// Hash router. Routes mirror the phone's Navigation.kt destinations and page
// stack: every page has a shareable #/… address (query allowed, e.g.
// #/terminal/3?from=env:1), browser back is app back, and refresh stays on the
// same page. `parent` maps each route to where its back button leads, matching
// the phone's parent() relations; it may be a string or (params) => string.

const pages = new Map(); // pattern → {match, render, title, parent}
let current = null;
let depth = 0;

function compile(pattern) {
  const keys = [];
  const regex = new RegExp(
    "^" +
      pattern
        .split("/")
        .map((seg) => {
          if (seg.startsWith(":")) {
            keys.push(seg.slice(1));
            return "([^/]+)";
          }
          return seg.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
        })
        .join("\\/") +
      "$",
  );
  return { regex, keys };
}

/**
 * register("/environments/:id", { title, parent, render(params, mount) })
 * Patterns are hash paths without the leading '#'. `params.query` carries the
 * ?key=value pairs; `params.*` the path segments.
 */
export function register(pattern, page) {
  const { regex, keys } = compile(pattern);
  // Inherit rather than copy: a route may compute title or parent from the current width
  // through getters, and a copy would freeze them at registration.
  pages.set(pattern, Object.assign(Object.create(page), { regex, keys }));
}

export function navigate(path, { replace = false } = {}) {
  const hash = path.startsWith("#") ? path : `#${path}`;
  if (location.hash === hash) {
    render(true);
    return;
  }
  if (replace) {
    history.replaceState({ ztDepth: depth }, "", hash);
  } else {
    depth += 1;
    history.pushState({ ztDepth: depth }, "", hash);
  }
  render();
}

export function back() {
  const parent = resolveParent(current);
  if (history.state?.ztDepth > 0) {
    history.back();
    return;
  }
  navigate(parent ?? "/environments", { replace: true });
}

function resolveParent(route) {
  const parent = route?.page?.parent;
  if (parent == null) return null;
  if (typeof parent === "function") return parent(route.params);
  return parent;
}

export function currentRoute() {
  return current;
}

/**
 * Renders the route for the current hash. pushState fires no hashchange, so
 * navigate() calls it directly; start() installs the real renderer.
 */
let render = () => {};

export function start(onRender) {
  // Browser back fires popstate and then hashchange for the same address; render once.
  let shown = null;
  render = (force = false) => {
    if (!force && location.hash === shown) return;
    shown = location.hash;
    renderRoute(onRender);
  };
  window.addEventListener("hashchange", () => render());
  window.addEventListener("popstate", () => render());
  render(true);
}

function renderRoute(onRender) {
  {
    const hash = location.hash.replace(/^#/, "") || "/";
    const [pathPart, queryPart] = hash.split("?");
    const path = pathPart === "" ? "/" : pathPart;
    const query = {};
    if (queryPart) {
      for (const pair of queryPart.split("&")) {
        const [k, v = ""] = pair.split("=");
        if (k) query[decodeURIComponent(k)] = decodeURIComponent(v);
      }
    }
    for (const [pattern, page] of pages) {
      const match = page.regex.exec(path);
      if (!match) continue;
      const params = { query };
      page.keys.forEach((key, i) => {
        params[key] = decodeURIComponent(match[i + 1]);
      });
      current = { pattern, path, params, page, query };
      onRender(current);
      return;
    }
    current = { pattern: null, path, params: { query }, page: null, query };
    onRender(current);
  }
}
