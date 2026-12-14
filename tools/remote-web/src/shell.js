// App shell: wide screens get a left sidebar (Environments / Sessions /
// Plugins on top, Settings pinned to the bottom); narrow screens get the
// phone's bottom tab bar plus a settings gear in the top bar — the same
// affordance ZeroTermuxApp.kt uses. The top bar never shows the host address.

import { h, appIcon } from "./ui.js";
import { t } from "./i18n.js";
import { currentRoute, back, navigate } from "./router.js";

const DESTINATIONS = [
  { path: "/environments", icon: "ic_layers", label: () => t("environments"), match: ["/environments"] },
  { path: "/sessions", icon: "ic_terminal", label: () => t("sessions"), match: ["/sessions"] },
  { path: "/plugins", icon: "ic_plugins", label: () => t("plugins"), match: ["/plugins"] },
];

let topbarActions = null;
let topbarTitleOverride = null;

/** A page may replace the topbar title (e.g. the selection count on home). */
export function setTopbarTitle(text) {
  topbarTitleOverride = text;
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

  // --- sidebar (wide) ---
  sidebar.replaceChildren(
    h("div", { class: "zt-brand" },
      h("strong", { text: "ZeroTermux" }),
      h("span", { text: t("remote_web_subtitle") })),
    h("nav", { class: "zt-sidebar-nav", attrs: { "aria-label": t("environments") } },
      DESTINATIONS.map((d) =>
        navItem({ path: d.path, icon: d.icon, label: d.label(), active: destinationActive(d.match) }))),
    h("div", { class: "zt-sidebar-bottom" },
      settingsItem(destinationActive(["/settings"]))),
  );

  // --- bottom nav (narrow) ---
  bottomNav.replaceChildren(
    ...DESTINATIONS.map((d) =>
      navItem({ path: d.path, icon: d.icon, label: d.label(), active: destinationActive(d.match) })),
  );

  // --- topbar ---
  const backBtn = h("button", {
    class: "icon-button zt-topbar-back",
    type: "button",
    attrs: { "aria-label": t("back") },
  }, appIcon("ic_back"));
  backBtn.addEventListener("click", back);
  backBtn.style.display = route?.page?.parent ? "" : "none";

  const titleEl = h("h1", { class: "zt-topbar-title" });
  const routeTitle = typeof route?.page?.title === "function" ? route.page.title(route.params) : route?.page?.title;
  titleEl.textContent = topbarTitleOverride ?? routeTitle ?? "";
  topbarTitleOverride = null;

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
  gear.style.display = isMain ? "" : "none";

  topbar.replaceChildren(backBtn, titleEl, actionsEl, gear);
}

/** Lets a page put controls in the top bar (e.g. the terminal's session switcher). */
export function setTopbarActions(node) {
  topbarActions = node;
}
