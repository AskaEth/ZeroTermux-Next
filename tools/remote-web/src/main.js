// Remote web entry point: boots i18n, the web-local theme, the backend
// transport (mock scenario / tools / REST) and the hash router, then maps
// routes onto the page modules under pages/. Pages own their topbar title
// and actions; the shell only frames them.

import "../styles/foundation.css";
import "../styles/surfaces.css";
import "../styles/overrides.css";
import "../styles/remote.css";
import "../styles/zt.css";
import "@xterm/xterm/css/xterm.css";

import { initI18n, t } from "./i18n.js";
import { initTheme } from "./theme.js";
import { initClock, store, wirePush } from "./store.js";
import { initBackend } from "./backend.js";
import { register, start, navigate } from "./router.js";
import { renderShell } from "./shell.js";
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

function onRender(route) {
  // Unpaired: only the pairing card; the shell's frame hides with its contents.
  document.getElementById("app")?.classList.toggle("is-unpaired", !store.paired);
  // Like the phone's terminal page: a full page with a back arrow and no bottom bar.
  document.getElementById("app")?.classList.toggle("is-terminal", route?.pattern === "/terminal/:key");
  if (!store.paired) {
    document.getElementById("sidebar")?.replaceChildren();
    document.getElementById("bottomNav")?.replaceChildren();
    document.querySelector(".topbar")?.replaceChildren();
    pairPage();
    return;
  }
  renderShell();
  if (!route.page) {
    notFound(route.path);
    return;
  }
  try {
    route.page.render(route.params);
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
