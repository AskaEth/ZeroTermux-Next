// Backend facade: one semantic surface every page calls. Three transports:
//  - "tools": the paired server's /api/tools/call + /api/events (the r5-web-backend
//    wiring; preferred whenever the server answers tools/list);
//  - "rest": the existing remote REST contract (environments, sessions, pairing,
//    terminal WebSocket) for servers that predate tools/call;
//  - "mock": an in-page fake for `?mock=<scenario>` previews and node tests.
//
// Every transport returns the same normalized shapes documented on each normalizer.
// Operations a transport cannot do throw {kind:"unsupported"}; pages hide entries
// whose zone level is "unavailable" — the same rule as tools/list filtering.

import { callTool, listTools, pair as pairRequest, subscribeEvents } from "./api.js";
import { t } from "./i18n.js";

export const LEVELS = ["unavailable", "readonly", "operate", "manage"];
const LEVEL_RANK = { unavailable: 0, readonly: 1, operate: 2, manage: 3 };

export function levelAtLeast(have, need) {
  return (LEVEL_RANK[have] ?? 0) >= (LEVEL_RANK[need] ?? 0);
}

// --- normalization -----------------------------------------------------------
// Canonical shapes (camelCase, enum values lowercase wire names):
//
// Environment { id:number, name, distribution, distributionId?, runtime:"avf"|"proot"|
//   "chroot-ng"|"chroot"|"termux"|"plugin", runtimeLabel?, status:"running"|"stopped"|
//   "ready"|"starting"|"failed", storage:string, profileId:string|null,
//   install:{state:"installing"|"interrupted"|"failed",phase:string|null}|null,
//   failure:string|null, filesReady:boolean, startedAt:number|null, lastUsedAt:number|null,
//   sessionCount:number }
// EnvironmentDetails = Environment + { declaredRuntimes:string[], osId, osPrettyName,
//   loginShell, availableShells:string[]|null, exportable:boolean,
//   sessions:[{id:number|string,number,title,runningProgram}], }
// CatalogEntry { id, name, summary, distribution, release, sizeBytes, installedSizeBytes,
//   recommended, origin }
// Session { key:string, kind:"environment"|"ssh", environmentId:number|null,
//   sshHostId:string|null, number, directory, title, lastCommand, runningProgram,
//   exitCode, connection, openedAt, lastActiveAt }
// SshHost { id, name, address, username, port, systemPrettyName, lastConnectedAt }
// Plugin { id, name, version, summary, enabled, capabilities:string[], environments:number[],
//   tampered, outdatedSchema, developer }
// CatalogState { state:"ready"|"loading"|"unavailable"|"failed", entries:[{id,name,version,
//   summary,sizeBytes,installed?:Plugin}] }
// SyncStatus { configured, running, outcome, at, keysSkippedForPassphrase, configuration }
// RuntimeProfile { id, runtime, name, builtIn, sharedStorage, binds, dns, fakeRoot,
//   isolate, memoryLimitMb, cpuLimitPercent, hostname, readOnlyRoot }
// AppSettings = the McpAppSettings fields (appearanceMode, appearanceColor, startPage,
//   homeShowLocal, homeShowSsh, homeSshFirst, language, bellVibrate, keyVibrate,
//   gestureMode, motionScale)
// AccessTemplate { id, builtin:boolean, name:string|null, permission:PermissionShape }
// PermissionShape { fullAccess:boolean, zones:{zone:level}, environments:"all"|[ids],
//   sshHosts:"all"|[ids], approval:"read-only"|"every"|"none" }
// AccessInfo { enabled, port, certificateSource, certificate:{fingerprint,subject,issuer,
//   notBefore,notAfter}|null, pairedBrowsers:[{id,name,pairedAt,lastAccessAt}] }
//
// Web-only / later-ticket ops (each transport answers unsupported until wired):
// AiCheck { ok:true, latencyMs } | { ok:false, failure }
// AiChat { entries:[{kind:"human"|"ai"|"command"|"compacted"|"model"|"failed", ...}],
//   status:"idle"|"thinking"|"awaiting"|"compacting", awaiting:{command}|null }
// PluginContributions { pages:[{pluginId,id,title,components}], panels:[...],
//   keyLayouts:[{pluginId,key,name,rows}], colorSchemes:[{pluginId,key,name,colors}],
//   terminalActions:[{pluginId,id,title}] }
// PluginUiOpen { components:[...], values:{id:value}, items:{id:[PanelItem]}, status, progress }
// PluginUiResult { ok, message?, updates:{values?,options?,items?,page?,close?,progress?,apply?} }
// SshConnectState { status:"connecting"|"hostkey"|"auth"|"questions"|"connected"|"failed"|
//   "canceled"|"timedout", key?, step?, prompt?, methods?, failure?, session? }
// TermuxConfigReport { keysFrom?, colorsFrom?, skipped:[[file,name]], errors:[[file,line]], unreadable }

const ENV_STATUS = { Running: "running", Stopped: "stopped", Ready: "ready", Starting: "starting", Failed: "failed" };
const INSTALL_STATE = { Installing: "installing", Interrupted: "interrupted", Failed: "failed" };
const RUNTIME_NAMES = {
  avf: "avf", proot: "proot", "chroot-ng": "chroot-ng", chrootng: "chroot-ng",
  chroot: "chroot", termux: "termux", plugin: "plugin",
};

export function normRuntime(raw) {
  if (raw === null || raw === undefined) return "proot";
  const key = String(raw).toLowerCase().replace(/_/g, "-");
  return RUNTIME_NAMES[key] ?? "plugin";
}

export function normEnvironment(raw) {
  if (!raw || typeof raw !== "object") return raw;
  // REST sends install as {state, phase}; the MCP layer sends a bare state word.
  const install = raw.install == null ? null
    : typeof raw.install === "string"
      ? { state: INSTALL_STATE[raw.install] ?? raw.install.toLowerCase(), phase: null }
      : typeof raw.install === "object"
        ? {
            state: INSTALL_STATE[raw.install.state] ?? String(raw.install.state ?? "").toLowerCase(),
            phase: raw.install.phase ?? null,
          }
        : null;
  return {
    ...raw,
    runtime: normRuntime(raw.runtime),
    status: ENV_STATUS[raw.status] ?? String(raw.status ?? "").toLowerCase(),
    install,
    sessionCount: raw.sessionCount ?? 0,
  };
}

export function normSession(raw) {
  if (!raw || typeof raw !== "object") return raw;
  const kind = raw.kind === "ssh" ? "ssh" : "environment";
  const numeric = typeof raw.id === "number" ? raw.id : null;
  return {
    ...raw,
    kind,
    // A transport that already names the session key keeps it; REST sessions key on
    // the numeric id and MCP SSH sessions on their string session key.
    key: String(raw.key ?? (kind === "ssh" ? raw.id ?? raw.sessionKey : raw.id ?? numeric) ?? ""),
    environmentId: raw.environmentId ?? null,
    sshHostId: raw.sshHostId ?? null,
    directory: raw.directory ?? null,
    title: raw.title ?? null,
    lastCommand: raw.lastCommand ?? null,
    runningProgram: raw.runningProgram ?? null,
    exitCode: raw.exitCode ?? null,
    connection: raw.connection ?? null,
    openedAt: raw.openedAt ?? null,
    lastActiveAt: raw.lastActiveAt ?? null,
  };
}

export function normSshHost(raw) {
  if (!raw) return raw;
  return { ...raw, systemPrettyName: raw.systemPrettyName ?? null, lastConnectedAt: raw.lastConnectedAt ?? null };
}

export function normPlugin(raw) {
  if (!raw) return raw;
  return {
    ...raw,
    summary: raw.summary ?? null,
    capabilities: raw.capabilities ?? [],
    environments: raw.environments ?? [],
    tampered: raw.tampered ?? false,
    outdatedSchema: raw.outdatedSchema ?? false,
    developer: raw.developer ?? null,
  };
}

function normPermission(raw) {
  if (!raw || typeof raw !== "object") return raw;
  const zones = {};
  for (const [zone, level] of Object.entries(raw.zones ?? {})) {
    zones[zone] = LEVELS.includes(level) ? level : String(level).toLowerCase();
  }
  const scope = (value) => (Array.isArray(value) ? value : value === "all" || value === undefined ? "all" : value);
  return {
    fullAccess: raw.fullAccess === true,
    zones,
    environments: scope(raw.environments),
    sshHosts: scope(raw.sshHosts),
    approval: raw.approval ?? "read-only",
    templateId: raw.templateId ?? null,
    basedOnTemplateId: raw.basedOnTemplateId ?? null,
    basedOnName: raw.basedOnName ?? null,
  };
}

function normTemplate(raw) {
  if (!raw) return raw;
  return {
    ...raw,
    builtin: raw.builtin ?? raw.id?.startsWith?.("builtin-") ?? false,
    name: raw.name ?? null,
    permission: normPermission(raw.permission),
  };
}

function unsupported(what) {
  const err = new Error(`unsupported: ${what}`);
  err.kind = "unsupported";
  return err;
}

// --- transport selection -----------------------------------------------------

function mockScenario() {
  const params = new URLSearchParams(window.location.search);
  const fromUrl = params.get("mock");
  if (fromUrl !== null) {
    try { sessionStorage.setItem("zt-mock", fromUrl || "normal"); } catch (_) { /* ignore */ }
    return fromUrl || "normal";
  }
  try {
    const stored = sessionStorage.getItem("zt-mock");
    if (stored !== null) return stored || "normal";
  } catch (_) { /* ignore */ }
  return null;
}

/**
 * Picks the transport. Order: explicit ?mock → tools/call probe → legacy REST.
 * Returns {backend, paired, browser} — paired=false routes to the pairing page.
 */
export async function initBackend() {
  const scenario = mockScenario();
  if (scenario !== null) {
    const { createMockBackend } = await import("./backend-mock.js");
    const backend = createMockBackend(scenario);
    return { backend, paired: await backend.pairingState() };
  }

  const { createToolsBackend } = await import("./backend-tools.js");
  const toolsBackend = createToolsBackend();
  try {
    const tools = await listTools();
    if (tools.length > 0) {
      toolsBackend.setTools(tools);
      return { backend: toolsBackend, paired: true };
    }
  } catch (error) {
    if (error?.status === 401 || error?.kind === "auth.required") {
      return { backend: toolsBackend, paired: false };
    }
    // tools/call missing entirely → fall through to REST.
  }

  const { createRestBackend } = await import("./backend-rest.js");
  const restBackend = createRestBackend();
  try {
    await restBackend.listEnvironments();
    return { backend: restBackend, paired: true };
  } catch (error) {
    if (error?.status === 401 || error?.kind === "auth.required") {
      return { backend: restBackend, paired: false };
    }
    throw error;
  }
}

/**
 * Whether the transport can serve one operation, named like its tool
 * ("environments/delete", "plugins/ui", "ssh/delete"). The tools transport
 * answers from the tools/list set — the same filter that hides denied entries;
 * REST answers only for its fixed endpoint surface; the mock answers for what
 * it implements. Pages hide entries whose op is unsupported.
 */
export function supports(backend, op) {
  if (typeof backend?.supports === "function") return backend.supports(op);
  return true; // unknown transport: show the entry, let the server answer
}

/** What the current transport can do, for capability gating in the UI. */
export function zoneLevel(backend, zone) {
  const levels = backend.levels?.();
  if (!levels) return null; // unknown — show entries, let the server answer 403
  return levels[zone] ?? "unavailable";
}

export function can(backend, zone, need = "readonly") {
  const level = zoneLevel(backend, zone);
  return level === null ? true : levelAtLeast(level, need);
}

export { unsupported, normPermission, normTemplate };
