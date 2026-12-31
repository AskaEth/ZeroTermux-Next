// App shell. Wide screens (1180 px and up) get a sidebar with the destinations on top and
// settings plus appearance at the bottom; 720–1179 px the same sidebar shows icons only;
// phone widths get a floating dock and the settings gear in the top bar, the affordance
// ZeroTermuxApp.kt uses. The top bar never shows the host address.

import { h, appIcon } from "./ui.js";
import { t } from "./i18n.js";
import { icon } from "./icons.js";
import { currentRoute, back, navigate } from "./router.js";
import { store } from "./store.js";
import { can } from "./backend.js";
import { APPEARANCE_MODES, appearance, setAppearance } from "./theme.js";
import { calm, transition } from "./motion.js";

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
  if (shown) shown.textContent = text ?? routeTitle(currentRoute()) ?? "";
}

function routeTitle(route) {
  return typeof route?.page?.title === "function" ? route.page.title(route.params) : route?.page?.title;
}

function destinationActive(match) {
  const route = currentRoute();
  if (!route?.pattern) return false;
  return match.some((prefix) => route.pattern === prefix || route.pattern?.startsWith(prefix + "/"));
}

function navItem({ path, icon: iconName, label, active }) {
  const a = h(
    "a",
    {
      class: `zt-nav-item ${active ? "is-active" : ""}`,
      href: `#${path}`,
      title: label,
      attrs: { "aria-current": active ? "page" : null },
    },
    appIcon(iconName),
    h("span", { text: label }),
  );
  a.addEventListener("click", (event) => {
    event.preventDefault();
    navigate(path);
  });
  return a;
}

function brandMark() {
  return h("span", { class: "zt-mark" }, icon("ic_launcher_foreground", ""));
}

// --- appearance menu ---------------------------------------------------------

function modeIcon() {
  return APPEARANCE_MODES.find((m) => m.mode === appearance().mode)?.icon ?? "ic_theme_system";
}

/** The appearance button: its icon is the mode in effect; it opens a three-way menu. */
function themeButton() {
  const btn = h("button", {
    class: "zt-theme-button",
    type: "button",
    title: t("appearance"),
    attrs: { "aria-label": t("appearance"), "aria-haspopup": "menu", "aria-expanded": "false" },
  }, appIcon(modeIcon()));
  btn.addEventListener("click", (event) => {
    if (openMenu?.anchor === btn) closeMenu();
    else showThemeMenu(btn, event.detail === 0);
  });
  return btn;
}

let openMenu = null;

function closeMenu() {
  const current = openMenu;
  if (!current) return;
  openMenu = null;
  current.anchor.setAttribute("aria-expanded", "false");
  if (calm()) {
    current.menu.remove();
    return;
  }
  current.menu.classList.add("is-closing");
  current.menu.addEventListener("animationend", () => current.menu.remove(), { once: true });
}

function showThemeMenu(anchor, fromKeyboard) {
  closeMenu();
  const mode = appearance().mode;
  const menu = h("div", { class: "zt-menu", role: "menu", attrs: { "aria-label": t("appearance") } },
    APPEARANCE_MODES.map(({ mode: value, icon: iconName, label }) => {
      const item = h("button", {
        type: "button",
        role: "menuitemradio",
        attrs: { "aria-checked": String(value === mode) },
      }, appIcon(iconName), h("span", { text: t(label) }), appIcon("ic_check", "zt-icon zt-menu-check"));
      item.addEventListener("click", () => {
        closeMenu();
        if (value !== appearance().mode) transition("theme", () => setAppearance({ mode: value }));
      });
      return item;
    }));
  document.body.append(menu);
  // Opens toward the free half of the screen, right-aligned with its button.
  const r = anchor.getBoundingClientRect();
  const w = menu.offsetWidth;
  const hgt = menu.offsetHeight;
  const up = r.top > innerHeight / 2;
  const left = Math.min(Math.max(8, r.right - w), innerWidth - w - 8);
  menu.style.left = `${left}px`;
  menu.style.top = `${up ? r.top - hgt - 6 : r.bottom + 6}px`;
  menu.style.setProperty("--origin", `${r.left + r.width / 2 - left}px ${up ? "bottom" : "top"}`);
  anchor.setAttribute("aria-expanded", "true");
  openMenu = { menu, anchor };
  if (fromKeyboard) menu.querySelector('[aria-checked="true"]')?.focus();
}

document.addEventListener("click", (event) => {
  if (!openMenu) return;
  if (event.target.closest(".zt-menu") || event.target.closest(".zt-theme-button") === openMenu.anchor) return;
  closeMenu();
});
document.addEventListener("keydown", (event) => {
  if (event.key !== "Escape" || !openMenu) return;
  const anchor = openMenu.anchor;
  closeMenu();
  anchor.focus();
});
addEventListener("resize", () => closeMenu());

// --- shell -------------------------------------------------------------------

export function renderShell() {
  const app = document.getElementById("app");
  const sidebar = document.getElementById("sidebar");
  const bottomNav = document.getElementById("bottomNav");
  const topbar = document.querySelector(".topbar");
  if (!app || !sidebar || !bottomNav || !topbar) return;
  closeMenu();

  const route = currentRoute();
  const isMain = !route?.page?.parent;
  const destinations = visibleDestinations();
  // A link straight to a tab this user cannot see lands on the first tab they can.
  const hidden = DESTINATIONS.find((d) => !destinations.includes(d) && destinationActive(d.match));
  if (hidden) {
    navigate(destinations[0]?.path ?? "/settings", { replace: true });
    return;
  }
  // Sub-pages on a phone get the whole screen; the dock belongs to the destinations.
  app.classList.toggle("has-sub", !isMain);

  sidebar.replaceChildren(
    h("div", { class: "zt-brand" }, brandMark(), h("strong", { text: "ZeroTermux" })),
    h("nav", { class: "zt-sidebar-nav", attrs: { "aria-label": "ZeroTermux" } },
      destinations.map((d) =>
        navItem({ path: d.path, icon: d.icon, label: d.label(), active: destinationActive(d.match) }))),
    h("div", { class: "zt-sidebar-bottom" },
      h("div", { class: "zt-sidebar-foot" },
        navItem({ path: "/settings", icon: "ic_settings", label: t("settings"), active: destinationActive(["/settings"]) }),
        themeButton())),
  );

  bottomNav.replaceChildren(
    ...destinations.map((d) =>
      navItem({ path: d.path, icon: d.icon, label: d.label(), active: destinationActive(d.match) })),
  );

  // A live page can update the title and actions in place. Reparenting the same
  // controls would drop keyboard focus on every server notification.
  if (topbarActions && topbar.contains(topbarActions)) {
    topbarActions = null;
    return;
  }

  const backBtn = h("button", {
    class: "icon-button zt-topbar-back",
    type: "button",
    attrs: { "aria-label": t("back") },
  }, appIcon("ic_back"));
  backBtn.addEventListener("click", back);
  // Settings is a destination in the sidebar, but on phones it opens from the top bar's
  // gear like a sub-page: there it gets a back arrow and no gear of its own.
  const isSettings = route?.pattern === "/settings";
  if (isSettings) backBtn.classList.add("mobile-only");
  if (!route?.page?.parent && !isSettings) backBtn.classList.add("hidden");

  const titleEl = h("h1", { class: "zt-topbar-title" });
  const override = topbarTitleRoute === location.hash ? topbarTitleOverride : null;
  titleEl.textContent = override ?? routeTitle(route) ?? "";

  const actionsEl = h("div", { class: "zt-topbar-actions" });
  if (topbarActions) {
    actionsEl.append(topbarActions);
    topbarActions = null;
  }

  const phoneExtras = [];
  if (isMain && !isSettings) {
    const theme = themeButton();
    theme.classList.add("mobile-only");
    const gear = h("button", {
      class: "icon-button zt-topbar-settings mobile-only",
      type: "button",
      attrs: { "aria-label": t("settings") },
    }, appIcon("ic_settings"));
    gear.addEventListener("click", () => navigate("/settings"));
    phoneExtras.push(theme, gear);
  }

  topbar.replaceChildren(backBtn, titleEl, actionsEl, ...phoneExtras);
}

/** Lets a page put controls in the top bar (e.g. the terminal's session switcher). */
export function setTopbarActions(node) {
  topbarActions = node;
}
