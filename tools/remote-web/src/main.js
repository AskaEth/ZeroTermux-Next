// Remote web entry point: boots i18n, the web-local theme, the backend transport and
// the hash router, then maps routes onto the page modules under pages/. Pages own their
// topbar title and actions; the shell only frames them. Every route change runs as one
// view transition whose kind follows where the person went (motion.js, app.css).

import "@xterm/xterm/css/xterm.css";
import "../styles/app.css";

import { initI18n, t } from "./i18n.js";
import { initTheme } from "./theme.js";
import { initClock, store, wirePush } from "./store.js";
import { initBackend } from "./backend.js";
import { register, start, navigate } from "./router.js";
import { renderShell } from "./shell.js";
import { runPageCleanups } from "./lifecycle.js";
import { transition, named, within } from "./motion.js";
import { h, centeredList, emptyPanel, textButton, installKeyboardActivation } from "./ui.js";
import { pairPage } from "./pages/pair.js";
import { homePage } from "./pages/home.js";
import { sessionsRoute } from "./pages/sessions.js";
import { pluginsRoute, pluginDetailRoute, pluginPageRouteDef } from "./pages/plugins.js";
import { createEnvRoute } from "./pages/create-env.js";
import { envDetailRoute } from "./pages/env-detail.js";
import { sshConnectRoute } from "./pages/ssh-connect.js";
import { terminalRoute } from "./pages/terminal.js";
import { settingsRoute, appearanceRoute, aboutRoute, licensesRoute, sshKeysRoute, sshKeyDetailRoute, syncRoute, profilesRoute, aiRoute } from "./pages/settings.js";
import { mcpRoute, mcpServiceRoute, mcpServicePermissionRoute, accessTemplatesRoute, accessTemplateDetailRoute } from "./pages/access.js";

// Specific patterns first: "/environments/new" would otherwise match
// "/environments/:id".
register("/", { title: () => t("environments"), parent: null, render: startPage });
register("/environments/new", createEnvRoute);
register("/environments", homePage);
register("/environments/:id", envDetailRoute);
register("/sessions", sessionsRoute);
register("/plugins", pluginsRoute);
register("/plugins/:id/page/:pageId", pluginPageRouteDef);
register("/plugins/:id", pluginDetailRoute);
register("/terminal/:key", terminalRoute);
register("/ssh/connect/:hostId", sshConnectRoute);
register("/settings", settingsRoute);
register("/settings/appearance", appearanceRoute);
register("/settings/about", aboutRoute);
register("/settings/sync", syncRoute);
register("/settings/profiles", profilesRoute);
register("/settings/ai", aiRoute);
register("/settings/mcp/:id/permission", mcpServicePermissionRoute);
register("/settings/mcp/:id", mcpServiceRoute);
register("/settings/mcp", mcpRoute);
register("/settings/templates/:id", accessTemplateDetailRoute);
register("/settings/templates", accessTemplatesRoute);
register("/settings/ssh-keys/:id", sshKeyDetailRoute);
register("/settings/ssh-keys", sshKeysRoute);
register("/settings/licenses", licensesRoute);

const START_PAGES = {
  environments: "/environments",
  sessions: "/sessions",
  plugins: "/plugins",
};

/** "/" resolves to the configured start page, like the phone's AppNavigation. */
async function startPage() {
  const view = document.getElementById("view");
  view.replaceChildren(h("div", { class: "zt-page is-loading" }, h("span", { class: "zt-spinner is-large" })));
  let target = "/environments";
  try {
    const settings = await store.backend.readSettings();
    target = START_PAGES[settings?.startPage] ?? target;
  } catch (_) {
    // Settings may be unavailable on older transports; the default stands.
  }
  navigate(target, { replace: true });
}

function notFound(path) {
  const view = document.getElementById("view");
  view.replaceChildren(centeredList([
    emptyPanel({
      iconName: "ic_info",
      title: t("web_not_found_title"),
      message: path,
      action: textButton(t("back"), () => navigate("/environments", { replace: true }), { tone: "primary" }),
    }),
  ], "zt-page"));
}

// The element the person last pressed: a terminal opened from it grows out of it.
let lastPressed = null;
document.addEventListener("pointerdown", (event) => {
  lastPressed = event.target.closest?.("[data-term-key], .zt-row, .zt-env-row, .zt-continue, button, a") ?? null;
}, true);

let previous = null;

const isTerminal = (route) => route?.pattern === "/terminal/:key";
const depthOf = (route) => (route?.path ?? "/").split("/").filter(Boolean).length;

/** Which choreography a route change gets; null for the first paint. */
function kindFor(from, to) {
  if (!from || from.path === to.path) return null;
  if (isTerminal(to)) return "term";
  if (isTerminal(from)) return "term-back";
  const a = depthOf(from);
  const b = depthOf(to);
  if (b > a) return "forward";
  if (b < a) return "back";
  return "switch";
}

function onRender(route) {
  const from = previous;
  previous = route;
  const kind = kindFor(from, route);
  // The split view swaps only its detail pane between environments; home handles that.
  if (route.page?.inPlace?.(from, route)) {
    route.page.render(route.params, from);
    return;
  }
  if (!kind) {
    paint(route);
    return;
  }
  if (kind === "term") named(lastPressed?.isConnected ? lastPressed : null, "term");
  const workspace = document.querySelector(".workspace");
  if (kind === "term-back") named(workspace, "term");
  const t = transition(kind, () => {
    named(lastPressed, "");
    named(workspace, "");
    const painted = paint(route);
    // The terminal takes the whole workspace, top bar included.
    if (kind === "term") named(workspace, "term");
    // A slow load never holds the transition frozen; the loading state shows instead.
    return within(Promise.resolve(painted).then(() => {
      if (kind === "term-back") {
        const key = from.params?.key;
        named(key ? document.querySelector(`[data-term-key="${CSS.escape(key)}"]`) : null, "term");
      }
    }), 350);
  });
  t?.finished.finally(() => {
    for (const el of document.querySelectorAll("[style*='view-transition-name']")) {
      if (!el.matches(".sidebar, .bottom-nav")) el.style.viewTransitionName = "";
    }
  });
}

function paint(route) {
  runPageCleanups();
  // Unpaired: only the pairing card; the shell's frame hides with its contents.
  document.getElementById("app")?.classList.toggle("is-unpaired", !store.paired);
  // Like the phone's terminal page: a full page with a back arrow and no bottom bar.
  document.getElementById("app")?.classList.toggle("is-terminal", route?.pattern === "/terminal/:key");
  if (!store.paired) {
    document.getElementById("sidebar")?.replaceChildren();
    document.getElementById("bottomNav")?.replaceChildren();
    document.querySelector(".topbar")?.replaceChildren();
    return pairPage();
  }
  renderShell();
  if (!route.page) {
    notFound(route.path);
    return;
  }
  try {
    return route.page.render(route.params, null);
  } catch (error) {
    console.error(error);
    notFound(route.path);
  }
}

async function boot() {
  await initI18n();
  initTheme();
  installKeyboardActivation();
  initClock();
  const { backend, paired, browser } = await initBackend();
  store.backend = backend;
  store.paired = paired;
  store.browser = browser ?? null;
  wirePush(backend);
  // Pairing can also complete in another tab; re-check on focus.
  window.addEventListener("focus", async () => {
    try {
      if (!store.paired && (await backend.pairingState())) {
        store.paired = true;
        location.hash = "#/environments";
      }
    } catch (_) { /* ignore */ }
  });
  start(onRender);
}

boot().catch((error) => {
  console.error(error);
  const view = document.getElementById("view");
  if (view) {
    view.textContent = "";
    view.append(centeredList([
      emptyPanel({ iconName: "ic_info", title: t("web_error_title"), message: error?.message ?? "" }),
    ], "zt-page"));
  }
});
