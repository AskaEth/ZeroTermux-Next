// App shell: wide screens get a left sidebar (Environments / Sessions /
// Plugins on top, Settings pinned to the bottom); narrow screens get the
// phone's bottom tab bar plus a settings gear in the top bar — the same
// affordance ZeroTermuxApp.kt uses. The top bar never shows the host address.

import { h, appIcon } from "./ui.js";
import { t } from "./i18n.js";
import { currentRoute, back, navigate } from "./router.js";
import { store } from "./store.js";
import { can } from "./backend.js";

// A tab appears only when this user may see what it lists: Environments also lists SSH
// hosts, so either right shows it.
const DESTINATIONS = [
  { path: "/environments", icon: "ic_layers", label: () => t("environments"), match: ["/environments"],
    visible: (b) => can(b, "environments") || can(b, "ssh") },
  { path: "/sessions", icon: "ic_terminal", label: () => t("sessions"), match: ["/sessions"],
    visible: (b) => can(b, "sessions") },
  { path: "/plugins", icon: "ic_plugins", label: () => t("plugins"), match: ["/plugins"],
    visible: (b) => can(b, "plugins") },
];

function visibleDestinations() {
  return store.backend ? DESTINATIONS.filter((d) => d.visible(store.backend)) : DESTINATIONS;
}

let topbarActions = null;
// A page's own title belongs to the route that set it, never to the page navigated to next.
let topbarTitleOverride = null;
let topbarTitleRoute = null;

/** A page may replace the topbar title (e.g. the selection count on home). */
export function setTopbarTitle(text) {
  topbarTitleOverride = text;
  topbarTitleRoute = location.hash;
  // A page switching stages (create environment, plugin settings) changes the title
  // without a new route, so the visible title follows at once.
  const shown = document.querySelector(".zt-topbar-title");
  if (shown) shown.textContent = text;
}

function destinationActive(match) {
  const route = currentRoute();
  if (!route?.pattern) return false;
  return match.some((prefix) => route.pattern === prefix || route.pattern?.startsWith(prefix + "/"));
}

function navItem({ path, icon, label, active, onClick }) {
  const a = h(
    "a",
    {
      class: `zt-nav-item ${active ? "is-active" : ""}`,
      href: `#${path}`,
      attrs: { "aria-current": active ? "page" : null },
    },
    appIcon(icon),
    h("span", { text: label }),
  );
  a.addEventListener("click", (event) => {
    event.preventDefault();
    onClick?.();
    navigate(path);
  });
  return a;
}

function settingsItem(active, onClick) {
  return navItem({
    path: "/settings",
    icon: "ic_settings",
    label: t("settings"),
    active,
    onClick,
  });
}

export function renderShell() {
  const sidebar = document.getElementById("sidebar");
  const bottomNav = document.getElementById("bottomNav");
  const topbar = document.querySelector(".topbar");
  if (!sidebar || !bottomNav || !topbar) return;

  const route = currentRoute();
  const isMain = !route?.page?.parent;
  const destinations = visibleDestinations();
  // A link straight to a tab this user cannot see lands on the first tab they can.
  const hidden = DESTINATIONS.find((d) => !destinations.includes(d) && destinationActive(d.match));
  if (hidden) {
    navigate(destinations[0]?.path ?? "/settings", { replace: true });
    return;
  }

  // --- sidebar (wide) ---
  sidebar.replaceChildren(
    h("div", { class: "zt-brand" }, h("strong", { text: "ZeroTermux" })),
    h("nav", { class: "zt-sidebar-nav", attrs: { "aria-label": t("environments") } },
      destinations.map((d) =>
        navItem({ path: d.path, icon: d.icon, label: d.label(), active: destinationActive(d.match) }))),
    h("div", { class: "zt-sidebar-bottom" },
      settingsItem(destinationActive(["/settings"]))),
  );

  // --- bottom nav (narrow) ---
  bottomNav.replaceChildren(
    ...destinations.map((d) =>
      navItem({ path: d.path, icon: d.icon, label: d.label(), active: destinationActive(d.match) })),
  );

  // --- topbar ---
  const backBtn = h("button", {
    class: "icon-button zt-topbar-back",
    type: "button",
    attrs: { "aria-label": t("back") },
  }, appIcon("ic_back"));
  backBtn.addEventListener("click", back);
  // Settings is a destination in the wide sidebar, but on narrow screens it opens from the
  // top bar's gear like a sub-page: there it gets a back arrow and no gear of its own.
  const isSettings = route?.pattern === "/settings";
  if (isSettings) backBtn.classList.add("mobile-only");
  backBtn.style.display = route?.page?.parent || isSettings ? "" : "none";

  const titleEl = h("h1", { class: "zt-topbar-title" });
  const routeTitle = typeof route?.page?.title === "function" ? route.page.title(route.params) : route?.page?.title;
  const override = topbarTitleRoute === location.hash ? topbarTitleOverride : null;
  titleEl.textContent = override ?? routeTitle ?? "";

  const actionsEl = h("div", { class: "zt-topbar-actions" });
  if (topbarActions) {
    actionsEl.append(topbarActions);
    topbarActions = null;
  }

  const gear = h("button", {
    class: "icon-button zt-topbar-settings mobile-only",
    type: "button",
    attrs: { "aria-label": t("settings") },
  }, appIcon("ic_settings"));
  gear.addEventListener("click", () => navigate("/settings"));
  gear.style.display = isMain && !isSettings ? "" : "none";

  topbar.replaceChildren(backBtn, titleEl, actionsEl, gear);
}

/** Lets a page put controls in the top bar (e.g. the terminal's session switcher). */
export function setTopbarActions(node) {
  topbarActions = node;
}
