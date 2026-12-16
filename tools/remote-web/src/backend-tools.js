// tools/call transport: every app operation goes through the server's MCP-shaped
// tool catalog (POST /api/tools/{list,call} in the JSON-RPC dialect
// McpRequestHandler speaks), state changes arrive over GET /api/events
// (SSE), and the terminal keeps its WebSocket at /api/terminal/{key}. Which
// tools this caller may see comes from tools/list — the same filter the MCP
// dispatcher applies — so denied entries never reach the page.

import { callTool, listTools, pair as pairRequest, subscribeEvents, uploadBackup } from "./api.js";
import { t } from "./i18n.js";
import {
  normEnvironment,
  normPermission,
  normPlugin,
  normSession,
  normSshHost,
  normSshKey,
  normTemplate,
} from "./backend.js";

// tool name → [zone, level it proves]. Levels derive the caller's permission:
// the strongest tool a zone exposes is the zone's effective level.
const TOOL_LEVELS = {
  "environments/list": ["environments", "readonly"],
  "environments/details": ["environments", "readonly"],
  "environments/catalog": ["environments", "readonly"],
  "environments/create": ["environments", "operate"],
  "environments/start": ["environments", "operate"],
  "environments/stop": ["environments", "operate"],
  "environments/repair": ["environments", "operate"],
  "environments/install": ["environments", "operate"],
  "environments/cancel-install": ["environments", "operate"],
  "environments/edit": ["environments", "operate"],
  "environments/export": ["environments", "manage"],
  "environments/import": ["environments", "manage"],
  "environments/clone": ["environments", "operate"],
  "environments/delete": ["environments", "manage"],
  "environments/delete-all": ["environments", "manage"],
  "sessions/list": ["sessions", "readonly"],
  "sessions/new": ["sessions", "operate"],
  "sessions/close": ["sessions", "operate"],
  "sessions/screen": ["sessions", "readonly"],
  "sessions/send-keys": ["sessions", "operate"],
  "sessions/run-command": ["sessions", "operate"],
  "files/list": ["files", "readonly"],
  "files/read": ["files", "readonly"],
  "files/write": ["files", "operate"],
  "files/delete": ["files", "manage"],
  "ssh/list": ["ssh", "readonly"],
  "ssh/connect": ["ssh", "operate"],
  "ssh/save": ["ssh", "operate"],
  "ssh/delete": ["ssh", "manage"],
  "ssh/keys": ["ssh", "readonly"],
  "ssh/save-key": ["ssh", "operate"],
  "ssh/delete-key": ["ssh", "manage"],
  "plugins/list": ["plugins", "readonly"],
  "plugins/catalog": ["plugins", "readonly"],
  "plugins/install": ["plugins", "operate"],
  "plugins/set-enabled": ["plugins", "operate"],
  "plugins/uninstall": ["plugins", "manage"],
  "plugins/run": ["plugins", "operate"],
  "plugins/contributions": ["plugins", "readonly"],
  "plugins/ui-open": ["plugins", "readonly"],
  "plugins/ui-submit": ["plugins", "operate"],
  "sync/status": ["sync", "readonly"],
  "sync/run": ["sync", "operate"],
  "sync/settings": ["settings", "readonly"],
  "sync/configure": ["settings", "operate"],
  "profiles/list": ["profiles", "readonly"],
  "profiles/save": ["profiles", "operate"],
  "profiles/delete": ["profiles", "manage"],
  "settings/read": ["settings", "readonly"],
  "settings/modify": ["settings", "manage"],
  "access/templates": ["settings", "readonly"],
  "access/templates/save": ["settings", "operate"],
  "access/templates/delete": ["settings", "manage"],
  "access/services": ["settings", "readonly"],
  "access/services/permission": ["settings", "operate"],
  "access/info": ["settings", "readonly"],
  "ai/read": ["settings", "readonly"],
  "ai/modify": ["settings", "operate"],
  "ai/check": ["settings", "readonly"],
  "ai/models": ["settings", "readonly"],
  "ai/chat-history": ["sessions", "readonly"],
  "ai/chat-send": ["sessions", "operate"],
  "ai/chat-answer": ["sessions", "operate"],
};

// Zones the tools catalog can express. The access and ai areas have no zone of their own
// on the device (their tools sit under settings and sessions), so their levels come from
// which of their tools the catalog offers.
const ZONE_NAMES = [
  "environments", "sessions", "files", "ssh", "plugins",
  "sync", "profiles", "settings",
];

const RANK = { unavailable: 0, readonly: 1, operate: 2, manage: 3 };

// Page-level op names that differ from the catalog tool serving them; every other
// op is named exactly like its tool, so supports() can ask the tools/list set directly.
const OP_TO_TOOL = {
  "sessions/open": "sessions/new",
  "environments/import-upload": "environments/import",
  "plugins/ui": "plugins/contributions",
  "ai/chat": "ai/chat-history",
};

async function tool(name, args) {
  const { result } = await callTool(name, args);
  return result;
}

function unsupportedOp(what) {
  return () => Promise.reject(Object.assign(new Error(`unsupported: ${what}`), { kind: "unsupported" }));
}

export function createToolsBackend() {
  let tools = new Set();

  function has(name) {
    return tools.has(name);
  }

  function requireTool(name) {
    if (!has(name)) {
      const err = new Error(`unsupported: ${name}`);
      err.kind = "unsupported";
      throw err;
    }
  }

  return {
    kind: "tools",

    setTools(names) {
      tools = new Set(names);
    },

    levels() {
      const zones = {};
      for (const name of tools) {
        const entry = TOOL_LEVELS[name];
        if (!entry) continue;
        const [zone, level] = entry;
        if ((RANK[level] ?? 0) > (RANK[zones[zone]] ?? 0)) zones[zone] = level;
      }
      const out = {};
      for (const zone of ZONE_NAMES) out[zone] = zones[zone] ?? "unavailable";
      const levelOf = (prefix) => {
        let best = "unavailable";
        for (const name of tools) {
          const level = name.startsWith(prefix) ? TOOL_LEVELS[name]?.[1] : null;
          if (level && (RANK[level] ?? 0) > (RANK[best] ?? 0)) best = level;
        }
        return best;
      };
      out.access = levelOf("access/");
      out.ai = levelOf("ai/");
      return out;
    },

    // An unpaired page has no tool list (tools/list answers 401), so the catalog that decides
    // what the page shows is read again the moment pairing succeeds, here or in another tab.
    pairingState: () => listTools().then((names) => {
      tools = new Set(names);
      return true;
    }),

    async pair(code) {
      const result = await pairRequest(code);
      tools = new Set(await listTools());
      return result;
    },

    supports(op) {
      // The terminal rides its own WebSocket, not a tool; the file browser has no
      // catalog tool yet.
      if (op === "terminal" || op === "pairing") return true;
      if (
        op === "files/browse"
      ) {
        return false;
      }
      return has(OP_TO_TOOL[op] ?? op);
    },

    // --- environments -------------------------------------------------------
    async listEnvironments() {
      requireTool("environments/list");
      const result = await tool("environments/list");
      return (result?.environments ?? []).map(normEnvironment);
    },

    async environmentDetails(id) {
      requireTool("environments/details");
      const result = await tool("environments/details", { environmentId: id });
      const env = normEnvironment(result?.environment);
      if (!env) return null;
      return {
        ...env,
        startedAt: result.startedAt ?? null,
        declaredRuntimes: result.declaredRuntimes ?? [],
        osId: result.osId ?? null,
        osPrettyName: result.osPrettyName ?? null,
        loginShell: result.loginShell ?? null,
        availableShells: result.availableShells ?? null,
        exportable: result.exportable ?? true,
        sessions: (result.sessions ?? []).map((s) => ({
          id: s.id, number: s.number, title: s.title ?? null, runningProgram: s.runningProgram ?? null,
        })),
      };
    },

    // The create page's runtime rows, as the phone checks them on this device:
    // { runtime: "proot" | "chroot-ng" | "chroot", support, managerName? } with support one of
    // supported, checking, unasked, root_refused, root_failed, not_rooted, grant_required,
    // device_unsupported; then { runtime: "plugin", ref, name, pluginName } per plugin runtime.
    async environmentRuntimes() {
      requireTool("environments/runtimes");
      const result = await tool("environments/runtimes");
      return result?.runtimes ?? [];
    },

    async environmentCatalog() {
      requireTool("environments/catalog");
      const result = await tool("environments/catalog");
      return result?.entries ?? [];
    },

    async createEnvironment(spec) {
      requireTool("environments/create");
      // environments/create takes the spec fields flat, not wrapped.
      const result = await tool("environments/create", {
        distribution: spec.distribution,
        name: spec.name,
        runtime: spec.runtime,
        profileId: spec.profileId,
        pluginRuntime: spec.pluginRuntime,
        rootfsItemId: spec.rootfsItemId ?? spec.rootfsItemID,
      });
      return result?.environmentId;
    },

    async startEnvironment(id) {
      requireTool("environments/start");
      await tool("environments/start", { environmentId: id });
    },

    async stopEnvironment(id) {
      requireTool("environments/stop");
      await tool("environments/stop", { environmentId: id });
    },

    async repairEnvironment(id) {
      requireTool("environments/repair");
      await tool("environments/repair", { environmentId: id });
    },

    async installEnvironment(id) {
      requireTool("environments/install");
      await tool("environments/install", { environmentId: id });
    },

    async cancelInstall(id) {
      requireTool("environments/cancel-install");
      await tool("environments/cancel-install", { environmentId: id });
    },

    async editEnvironment(id, patch) {
      requireTool("environments/edit");
      const args = { environmentId: id };
      if (patch.name !== undefined) args.name = patch.name;
      if (patch.runtime !== undefined) args.runtime = patch.runtime;
      if (patch.profileId !== undefined) args.profileId = patch.profileId;
      await tool("environments/edit", args);
    },

    async exportEnvironment(id) {
      requireTool("environments/export");
      // {fileName, sizeBytes} — the bytes themselves are fetched through a
      // server download endpoint the backend ticket adds.
      return tool("environments/export", { environmentId: id });
    },

    async importEnvironment(source) {
      requireTool("environments/import");
      const result = await tool("environments/import", { path: source?.path ?? source });
      return result?.environmentId;
    },

    async cloneEnvironment(id, name) {
      requireTool("environments/clone");
      const args = { environmentId: id };
      if (name) args.name = name;
      const result = await tool("environments/clone", args);
      return result?.environmentId;
    },

    async deleteEnvironment(id) {
      requireTool("environments/delete");
      await tool("environments/delete", { environmentId: id });
    },

    async deleteAllEnvironments(ids) {
      requireTool("environments/delete-all");
      await tool("environments/delete-all", { environmentIds: (ids ?? []).map(Number) });
    },

    // --- sessions -------------------------------------------------------------
    async listSessions() {
      requireTool("sessions/list");
      const result = await tool("sessions/list");
      return (result?.sessions ?? []).map(normSession);
    },

    async openSession(environmentId, { fresh = false, title } = {}) {
      requireTool("sessions/new");
      if (!fresh) {
        // "Continue": reuse the environment's most recent session when one is
        // open, exactly like the phone's openSession; only create when none.
        const existing = (await this.listSessions())
          .filter((s) => s.environmentId === environmentId && s.kind === "environment")
          .sort((a, b) => (b.lastActiveAt ?? 0) - (a.lastActiveAt ?? 0))[0];
        if (existing) return existing;
      }
      const args = { environmentId };
      if (title) args.title = title;
      const result = await tool("sessions/new", args);
      return normSession(result);
    },

    async closeSession(sessionKey) {
      requireTool("sessions/close");
      await tool("sessions/close", { sessionId: sessionKey });
    },

    async sessionScreen(sessionKey, lines) {
      requireTool("sessions/screen");
      const args = { sessionId: sessionKey };
      if (lines != null) args.lines = lines;
      const result = await tool("sessions/screen", args);
      return result?.text ?? "";
    },

    async sendKeys(sessionKey, strokes) {
      requireTool("sessions/send-keys");
      await tool("sessions/send-keys", { sessionId: sessionKey, keys: strokes });
    },

    async runCommand(sessionKey, command, { timeoutSeconds, source } = {}) {
      requireTool("sessions/run-command");
      const args = { sessionId: sessionKey, command };
      if (timeoutSeconds != null) args.timeoutSeconds = timeoutSeconds;
      return tool("sessions/run-command", args);
    },

    // --- ssh -------------------------------------------------------------------
    async listSshHosts() {
      requireTool("ssh/list");
      const result = await tool("ssh/list");
      return (result?.hosts ?? []).map(normSshHost);
    },

    async connectSsh(hostId) {
      requireTool("ssh/connect");
      const result = await tool("ssh/connect", { hostId });
      return result; // McpSshSession {sessionKey, hostId, number, connection, openedAt}
    },

    async listSshKeys() {
      requireTool("ssh/keys");
      const result = await tool("ssh/keys");
      return (result?.keys ?? []).map(normSshKey);
    },

    async deleteSshHost(hostId) {
      requireTool("ssh/delete");
      await tool("ssh/delete", { hostId });
    },

    async saveSshHost(draft) {
      requireTool("ssh/save");
      const args = {
        address: draft.address,
        username: draft.username,
        port: draft.port ?? 22,
      };
      if (draft.id) args.id = draft.id;
      if (draft.name !== undefined && draft.name !== null) args.name = draft.name;
      if (draft.authMethod !== undefined && draft.authMethod !== null) args.authMethod = draft.authMethod;
      if (draft.keyId !== undefined && draft.keyId !== null) args.keyId = draft.keyId;
      const result = await tool("ssh/save", args);
      return result?.id;
    },

    // --- plugins -----------------------------------------------------------------
    async listPlugins() {
      requireTool("plugins/list");
      const result = await tool("plugins/list");
      return (result?.plugins ?? []).map(normPlugin);
    },

    async pluginCatalog() {
      requireTool("plugins/catalog");
      const result = await tool("plugins/catalog");
      // McpPluginCatalogState: {state:"ready",entries:[...]} or {state:"loading"|"unavailable"}.
      if (Array.isArray(result)) return { state: "ready", entries: result };
      return { state: result?.state ?? "ready", entries: result?.entries ?? [] };
    },

    async installPlugin(pluginId, options = {}) {
      requireTool("plugins/install");
      return tool("plugins/install", { pluginId, ...options });
    },

    async setPluginEnabled(pluginId, enabled) {
      requireTool("plugins/set-enabled");
      await tool("plugins/set-enabled", { pluginId, enabled });
    },

    async uninstallPlugin(pluginId) {
      requireTool("plugins/uninstall");
      await tool("plugins/uninstall", { pluginId });
    },

    async runPlugin(pluginId, contributionId, environmentId, values) {
      requireTool("plugins/run");
      return tool("plugins/run", { pluginId, contributionId, environmentId, values });
    },

    async pluginContributions() {
      requireTool("plugins/contributions");
      const result = await tool("plugins/contributions");
      return {
        pages: result?.pages ?? [],
        panels: result?.panels ?? [],
        keyLayouts: result?.keyLayouts ?? [],
        colorSchemes: result?.colorSchemes ?? [],
        terminalActions: result?.terminalActions ?? [],
      };
    },

    async pluginUiOpen(pluginId, targetId, environmentId = null) {
      requireTool("plugins/ui-open");
      let envId = environmentId;
      if (envId == null && has("environments/list")) {
        const envs = await tool("environments/list");
        envId = envs?.environments?.[0]?.id ?? null;
      }
      return tool("plugins/ui-open", { pluginId, targetId, environmentId: envId });
    },

    async pluginUiSubmit(pluginId, targetId, component, values, row = null, environmentId = null) {
      requireTool("plugins/ui-submit");
      let envId = environmentId;
      if (envId == null && has("environments/list")) {
        const envs = await tool("environments/list");
        envId = envs?.environments?.[0]?.id ?? null;
      }
      const rowId = typeof row === "string" ? row : (row?.id ?? null);
      return tool("plugins/ui-submit", {
        pluginId,
        targetId,
        environmentId: envId,
        component,
        values: values ?? {},
        ...(rowId != null ? { rowId } : {}),
      });
    },

    // --- sync / profiles / settings ------------------------------------------------
    async syncStatus() {
      requireTool("sync/status");
      return tool("sync/status");
    },

    async runSync() {
      requireTool("sync/run");
      return tool("sync/run");
    },

    async syncSettings() {
      requireTool("sync/settings");
      return tool("sync/settings");
    },

    async configureSync(patch) {
      requireTool("sync/configure");
      return tool("sync/configure", patch ?? {});
    },

    async listProfiles() {
      requireTool("profiles/list");
      const result = await tool("profiles/list");
      return result?.profiles ?? [];
    },

    async saveProfile(profile) {
      requireTool("profiles/save");
      const result = await tool("profiles/save", { profile });
      return result?.profile ?? result;
    },

    async deleteProfile(profileId) {
      requireTool("profiles/delete");
      await tool("profiles/delete", { profileId });
    },

    async readSettings() {
      requireTool("settings/read");
      return tool("settings/read");
    },

    async modifySettings(patch) {
      requireTool("settings/modify");
      // settings/modify takes the patch fields as top-level arguments.
      return tool("settings/modify", patch);
    },

    // --- access --------------------------------------------------------------------
    async listServices() {
      requireTool("access/services");
      const result = await tool("access/services");
      return (result?.services ?? []).map((s) => ({ ...s, permission: normPermission(s.permission) }));
    },

    async listTemplates() {
      requireTool("access/templates");
      const result = await tool("access/templates");
      return (result?.templates ?? []).map(normTemplate);
    },

    async saveTemplate(template) {
      requireTool("access/templates/save");
      await tool("access/templates/save", { template });
    },

    async deleteTemplate(templateId) {
      requireTool("access/templates/delete");
      await tool("access/templates/delete", { templateId });
    },

    async updateServicePermission(serviceId, permission) {
      requireTool("access/services/permission");
      await tool("access/services/permission", { serviceId, permission });
    },

    async accessInfo() {
      requireTool("access/info");
      return tool("access/info");
    },

    // --- ai: no catalog tools yet --------------------------------------------------
    aiRead: unsupportedOp("ai/read"),
    aiModify: unsupportedOp("ai/modify"),

    // --- web-only ops: no catalog tools yet ---------------------------------------
    exportDownloadUrl: (id) => Promise.resolve(`/api/environments/${encodeURIComponent(id)}/export`),

    async importEnvironmentFile(file, { name } = {}) {
      requireTool("environments/import");
      if (!file) {
        const err = new Error(t("err_generic"));
        err.kind = "failed.invalid_argument";
        throw err;
      }
      const path = await uploadBackup(file);
      const args = { path };
      const trimmed = typeof name === "string" ? name.trim() : "";
      if (trimmed) args.name = trimmed;
      const result = await tool("environments/import", args);
      return result?.environmentId;
    },
    aiCheck: unsupportedOp("ai/check"),
    aiModels: unsupportedOp("ai/models"),
    aiChatHistory: unsupportedOp("ai/chat"),
    aiChatSend: unsupportedOp("ai/chat"),
    aiChatAnswer: unsupportedOp("ai/chat"),
    async saveSshKey(draft) {
      requireTool("ssh/save-key");
      const args = { name: draft.name };
      if (draft.id) args.id = draft.id;
      if (draft.type) args.type = draft.type;
      if (draft.privateKey !== undefined && draft.privateKey !== null) args.privateKey = draft.privateKey;
      if (draft.passphrase !== undefined && draft.passphrase !== null) args.passphrase = draft.passphrase;
      const result = await tool("ssh/save-key", args);
      return result?.id;
    },

    async deleteSshKey(keyId) {
      requireTool("ssh/delete-key");
      await tool("ssh/delete-key", { keyId });
    },
    // --- ai -------------------------------------------------------------------------
    async aiRead() {
      requireTool("ai/read");
      return tool("ai/read");
    },

    async aiModify(patch) {
      requireTool("ai/modify");
      return tool("ai/modify", patch);
    },

    async aiCheck(connection) {
      requireTool("ai/check");
      return tool("ai/check", connection ? { connection } : {});
    },

    async aiModels(connection) {
      requireTool("ai/models");
      const result = await tool("ai/models", connection ? { connection } : {});
      return result?.models ?? [];
    },

    async aiChatHistory(sessionKey) {
      requireTool("ai/chat-history");
      return tool("ai/chat-history", { sessionId: String(sessionKey) });
    },

    async aiChatSend(sessionKey, text) {
      requireTool("ai/chat-send");
      return tool("ai/chat-send", { sessionId: String(sessionKey), text });
    },

    async aiChatAnswer(sessionKey, approved) {
      requireTool("ai/chat-answer");
      return tool("ai/chat-answer", { sessionId: String(sessionKey), approved: Boolean(approved) });
    },

    // --- access: no catalog tools yet -----------------------------------------------
    listServices: unsupportedOp("access/services"),
    listTemplates: unsupportedOp("access/templates"),
    saveTemplate: unsupportedOp("access/templates/save"),
    deleteTemplate: unsupportedOp("access/templates/delete"),
    updateServicePermission: unsupportedOp("access/services/permission"),
    accessInfo: unsupportedOp("access/info"),

    // --- web-only ops: no catalog tools yet ---------------------------------------
    exportDownloadUrl: (id) => Promise.resolve(`/api/environments/${encodeURIComponent(id)}/export`),
    importEnvironmentFile: unsupportedOp("environments/import-upload"),
    pluginContributions: unsupportedOp("plugins/ui"),
    pluginUiOpen: unsupportedOp("plugins/ui"),
    pluginUiSubmit: unsupportedOp("plugins/ui"),
    saveSshKey: unsupportedOp("ssh/save-key"),
    deleteSshKey: unsupportedOp("ssh/delete-key"),

    // The interactive connect flow rides the same ssh/connect tool; the backend
    // ticket defines the state-carrying response. A bare session result means
    // the host needed no questions and connected outright.
    async sshConnect(hostId, input = {}) {
      requireTool("ssh/connect");
      const result = await tool("ssh/connect", { hostId, ...input });
      if (result?.status) return result;
      if (result?.sessionKey || result?.session) {
        return { status: "connected", session: result.session ?? result };
      }
      return { status: "connected", session: result };
    },

    subscribeDomains(onInvalidate) {
      return subscribeEvents(onInvalidate);
    },

    terminalUrl(sessionKey) {
      const proto = location.protocol === "https:" ? "wss:" : "ws:";
      return `${proto}//${location.host}/api/terminal/${encodeURIComponent(sessionKey)}`;
    },
  };
}
