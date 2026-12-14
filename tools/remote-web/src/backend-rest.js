// Legacy REST transport: the remote API contract in doc/remote-access.md —
// environments, sessions, pairing and the terminal WebSocket. Everything else
// answers unsupported so pages hide those entries until r5-web-backend lands.

import { apiRequest, pair as pairRequest } from "./api.js";
import {
  normEnvironment,
  normSession,
  unsupported,
} from "./backend.js";

export function createRestBackend() {
  const get = (path) => apiRequest(path);
  const post = (path, body) =>
    apiRequest(path, { method: "POST", body: JSON.stringify(body ?? {}) });

  return {
    kind: "rest",

    // REST exposes no permission introspection; the server filters lists and
    // answers 403 on denied operations, so levels stay unknown (null).
    levels() {
      return null;
    },

    pairingState: () => get("/api/environments").then(() => true),

    // The REST surface is exactly environments, sessions, pairing and the
    // terminal socket; every other op hides its entry in the UI.
    supports(op) {
      return op === "environments/list" || op === "environments/details" ||
        op === "environments/start" || op === "environments/stop" ||
        op === "sessions/list" || op === "sessions/open" ||
        op === "terminal";
    },

    pair: (code) => pairRequest(code),

    // --- environments -------------------------------------------------------
    async listEnvironments() {
      const payload = await get("/api/environments");
      return (payload?.environments ?? []).map(normEnvironment);
    },

    async environmentDetails(id) {
      const env = await get(`/api/environments/${encodeURIComponent(id)}`);
      return normEnvironment(env);
    },

    environmentCatalog: () => Promise.reject(unsupported("environments/catalog")),
    environmentRuntimes: () => Promise.reject(unsupported("environments/runtimes")),
    createEnvironment: () => Promise.reject(unsupported("environments/create")),
    repairEnvironment: () => Promise.reject(unsupported("environments/repair")),
    installEnvironment: () => Promise.reject(unsupported("environments/install")),
    cancelInstall: () => Promise.reject(unsupported("environments/cancel-install")),
    editEnvironment: () => Promise.reject(unsupported("environments/edit")),
    exportEnvironment: () => Promise.reject(unsupported("environments/export")),
    importEnvironment: () => Promise.reject(unsupported("environments/import")),
    cloneEnvironment: () => Promise.reject(unsupported("environments/clone")),
    deleteEnvironment: () => Promise.reject(unsupported("environments/delete")),
    deleteAllEnvironments: () => Promise.reject(unsupported("environments/delete-all")),

    async startEnvironment(id) {
      const env = await post(`/api/environments/${encodeURIComponent(id)}/start`);
      return normEnvironment(env);
    },

    async stopEnvironment(id) {
      const env = await post(`/api/environments/${encodeURIComponent(id)}/stop`);
      return normEnvironment(env);
    },

    // --- sessions -------------------------------------------------------------
    async listSessions() {
      const payload = await get("/api/sessions");
      return (payload?.sessions ?? []).map(normSession);
    },

    async openSession(environmentId, { fresh = false } = {}) {
      const payload = await post("/api/sessions", { environmentId, new: fresh });
      return normSession(payload?.session);
    },

    closeSession: () => Promise.reject(unsupported("sessions/close")),
    sessionScreen: () => Promise.reject(unsupported("sessions/screen")),
    sendKeys: () => Promise.reject(unsupported("sessions/send-keys")),
    runCommand: () => Promise.reject(unsupported("sessions/run-command")),

    // --- ssh / plugins / sync / profiles / settings / access ------------------
    listSshHosts: () => Promise.reject(unsupported("ssh/list")),
    connectSsh: () => Promise.reject(unsupported("ssh/connect")),
    listSshKeys: () => Promise.reject(unsupported("ssh/keys")),
    saveSshHost: () => Promise.reject(unsupported("ssh/save")),
    deleteSshHost: () => Promise.reject(unsupported("ssh/delete")),
    listPlugins: () => Promise.reject(unsupported("plugins/list")),
    pluginCatalog: () => Promise.reject(unsupported("plugins/catalog")),
    installPlugin: () => Promise.reject(unsupported("plugins/install")),
    setPluginEnabled: () => Promise.reject(unsupported("plugins/set-enabled")),
    uninstallPlugin: () => Promise.reject(unsupported("plugins/uninstall")),
    runPlugin: () => Promise.reject(unsupported("plugins/run")),
    pluginUi: () => Promise.reject(unsupported("plugins/ui")),
    syncStatus: () => Promise.reject(unsupported("sync/status")),
    runSync: () => Promise.reject(unsupported("sync/run")),
    listProfiles: () => Promise.reject(unsupported("profiles/list")),
    saveProfile: () => Promise.reject(unsupported("profiles/save")),
    readSettings: () => Promise.reject(unsupported("settings/read")),
    modifySettings: () => Promise.reject(unsupported("settings/modify")),
    aiRead: () => Promise.reject(unsupported("ai/read")),
    aiModify: () => Promise.reject(unsupported("ai/modify")),
    listServices: () => Promise.reject(unsupported("access/services")),
    listTemplates: () => Promise.reject(unsupported("access/templates")),
    saveTemplate: () => Promise.reject(unsupported("access/templates/save")),
    deleteTemplate: () => Promise.reject(unsupported("access/templates/delete")),
    updateServicePermission: () => Promise.reject(unsupported("access/services/permission")),
    accessInfo: () => Promise.reject(unsupported("access/info")),

    // The export download follows the REST resource naming; the import upload
    // endpoint is part of the r5-web-backend contract (see the delivery notes).
    exportDownloadUrl: (id) => Promise.resolve(`/api/environments/${encodeURIComponent(id)}/export`),
    importEnvironmentFile: () => Promise.reject(unsupported("environments/import-upload")),
    termuxConfigPresent: () => Promise.reject(unsupported("environments/termux-config")),
    loadTermuxConfig: () => Promise.reject(unsupported("environments/termux-config")),
    loginShells: () => Promise.reject(unsupported("environments/login-shells")),
    setLoginShell: () => Promise.reject(unsupported("environments/login-shell")),
    aiCheck: () => Promise.reject(unsupported("ai/check")),
    aiModels: () => Promise.reject(unsupported("ai/models")),
    aiChatHistory: () => Promise.reject(unsupported("ai/chat")),
    aiChatSend: () => Promise.reject(unsupported("ai/chat")),
    aiChatAnswer: () => Promise.reject(unsupported("ai/chat")),
    pluginContributions: () => Promise.reject(unsupported("plugins/ui")),
    pluginUiOpen: () => Promise.reject(unsupported("plugins/ui")),
    pluginUiSubmit: () => Promise.reject(unsupported("plugins/ui")),
    saveSshKey: () => Promise.reject(unsupported("ssh/save-key")),
    deleteSshKey: () => Promise.reject(unsupported("ssh/delete-key")),
    sshConnect: () => Promise.reject(unsupported("ssh/connect")),

    // No push channel on REST: pages refresh on navigation, focus and after
    // their own mutations. The design's no-polling rule still holds.
    subscribeDomains() {
      const onFocus = () => window.dispatchEvent(new CustomEvent("zt:invalidate", { detail: ["all"] }));
      window.addEventListener("focus", onFocus);
      return () => window.removeEventListener("focus", onFocus);
    },

    terminalUrl(sessionKey) {
      const proto = location.protocol === "https:" ? "wss:" : "ws:";
      return `${proto}//${location.host}/api/terminal/${encodeURIComponent(sessionKey)}`;
    },
  };
}
