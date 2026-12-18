// In-page mock backend for `?mock=<scenario>` previews and node tests. It
// implements the whole facade surface with realistic ZeroTermux data and
// simulates mutations, so every page can be exercised without a phone.
// Scenarios: normal (default), readonly (everything read-only),
// no_env_perm / no_session_perm (zone unavailable), unpaired, no_storage (the phone has not
// granted "All files access", so PRoot and chroot-ng profiles cannot read its storage).

import {
  LEVELS,
  normEnvironment,
  normPermission,
  normSession,
} from "./backend.js";

const NOW = Date.now();
const MIN = 60_000;
const HOUR = 3_600_000;
const DAY = 86_400_000;

function env(partial) {
  return {
    id: 0, name: "", distribution: "Debian", runtime: "proot", status: "stopped",
    storage: "0 B", profileId: null, install: null, failure: null,
    filesReady: true, startedAt: null, lastUsedAt: null, sessionCount: 0,
    ...partial,
  };
}

function session(partial) {
  return {
    key: "", kind: "environment", environmentId: null, sshHostId: null,
    number: 1, directory: "/root", title: null, lastCommand: null,
    runningProgram: null, exitCode: null, connection: null,
    openedAt: NOW - 2 * HOUR, lastActiveAt: NOW - 5 * MIN,
    ...partial,
  };
}

function seedState() {
  const state = {
    environments: [
      env({
        id: 1, name: "Debian", distribution: "Debian", runtime: "proot",
        status: "running", storage: "1.8 GB", startedAt: NOW - 3 * HOUR,
        lastUsedAt: NOW - 2 * MIN, sessionCount: 2,
      }),
      env({
        id: 2, name: "Alpine", distribution: "Alpine", runtime: "chroot-ng",
        status: "ready", storage: "640 MB", lastUsedAt: NOW - DAY,
        sessionCount: 0,
      }),
      env({
        id: 3, name: "Ubuntu dev", distribution: "Ubuntu", runtime: "avf",
        status: "failed", storage: "4.2 GB", lastUsedAt: NOW - 2 * DAY,
        failure: "RuntimeCheck", filesReady: true, sessionCount: 0,
      }),
      env({
        id: 4, name: "Kali", distribution: "Kali", runtime: "termux",
        status: "running", storage: "980 MB", startedAt: NOW - 26 * HOUR,
        lastUsedAt: NOW - HOUR, sessionCount: 1,
      }),
      env({
        id: 5, name: "Arch", distribution: "Arch", runtime: "proot",
        status: "starting", storage: "2.1 GB", install: null,
        lastUsedAt: NOW - 3 * DAY, sessionCount: 0, filesReady: false,
      }),
      env({
        id: 6, name: "Fedora server", distribution: "Fedora", runtime: "plugin",
        status: "stopped", storage: "3.3 GB", profileId: "prof-fedora",
        lastUsedAt: null, sessionCount: 0,
      }),
    ],
    sessions: [
      session({
        key: "1", kind: "environment", environmentId: 1, number: 1,
        directory: "/root", title: "vim notes.md", lastCommand: "vim notes.md",
        runningProgram: "vim", openedAt: NOW - 3 * HOUR, lastActiveAt: NOW - MIN,
      }),
      session({
        key: "2", kind: "environment", environmentId: 1, number: 2,
        directory: "/root/projects/app", title: null, lastCommand: "git status",
        runningProgram: null, openedAt: NOW - HOUR, lastActiveAt: NOW - 4 * MIN,
      }),
      session({
        key: "3", kind: "environment", environmentId: 4, number: 1,
        directory: "/data/data/com.termux/files/home", title: null,
        lastCommand: "pkg upgrade", runningProgram: null,
        openedAt: NOW - 20 * HOUR, lastActiveAt: NOW - HOUR,
      }),
      session({
        key: "ssh-1", kind: "ssh", sshHostId: "host-nas", number: 1,
        directory: "/volume1/homes/admin", title: null, lastCommand: "df -h",
        runningProgram: null, connection: "connected",
        openedAt: NOW - DAY, lastActiveAt: NOW - 6 * HOUR,
      }),
      session({
        key: "ssh-2", kind: "ssh", sshHostId: "host-vps", number: 1,
        directory: "/root", title: null, lastCommand: "tail -f /var/log/syslog",
        runningProgram: "tail", connection: "connected",
        openedAt: NOW - 2 * DAY, lastActiveAt: NOW - 30 * MIN,
      }),
      session({
        key: "4", kind: "environment", environmentId: 1, number: 3,
        directory: "/root", title: "AI: fix the build", lastCommand: null,
        runningProgram: null, connection: "ai",
        openedAt: NOW - 15 * MIN, lastActiveAt: NOW - 3 * MIN,
      }),
    ],
    sshHosts: [
      {
        id: "host-nas", name: "Home NAS", address: "192.168.1.20",
        username: "admin", port: 22, authMethod: "password", keyId: null,
        systemPrettyName: "Synology DSM", lastConnectedAt: NOW - 6 * HOUR,
      },
      {
        id: "host-vps", name: "", address: "203.0.113.10",
        username: "deploy", port: 2222, authMethod: "key", keyId: "key-laptop",
        systemPrettyName: "Ubuntu 24.04", lastConnectedAt: NOW - 30 * MIN,
      },
    ],
    sshKeys: [
      {
        id: "key-laptop", name: "Laptop key", type: "ed25519", hasPassphrase: false, hasPin: false, usedBy: ["host-vps"],
        publicKey: "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMockLaptopKeyForThePreviewOnly0123456789 zerotermux",
        fingerprint: "SHA256:mockLaptopFingerprint0123456789abcdefABCDEF",
      },
      // A key whose public half is not stored: the detail page shows no public key block.
      { id: "key-old", name: "Old phone", type: "rsa", hasPassphrase: true, hasPin: false, usedBy: [] },
    ],
    plugins: [
      {
        id: "termux-api", name: "Termux:API", version: "0.51.0",
        summary: "Access Android APIs such as SMS, battery and location from the terminal.",
        environments: ["termux"], runtimes: null,
        capabilities: ["terminal-action", "environment-action"],
        installed: { version: "0.51.0", enabled: true, environments: [4], tampered: false, outdatedSchema: false, previousVersion: null },
        developer: "ZeroTermux-Plugin",
      },
      {
        id: "backup", name: "Backup & Restore", version: "1.4.2",
        summary: "Daily or weekly backups, keeps the latest copies, and shows the last backup time in environment details.",
        environments: null, runtimes: null,
        capabilities: ["page", "panel", "environment-action"],
        installed: { version: "1.4.2", enabled: true, environments: null, tampered: false, outdatedSchema: false, previousVersion: null },
        developer: "ZeroTermux-Plugin",
      },
      {
        id: "colors", name: "Terminal Colors", version: "2.0.1",
        summary: "40 terminal color schemes, set per environment.",
        environments: null, runtimes: null, dataOnly: true,
        capabilities: ["page", "settings"],
        installed: { version: "2.0.0", enabled: false, environments: null, tampered: false, outdatedSchema: true, previousVersion: "1.9.0" },
        developer: "Community",
      },
      {
        id: "extra-keys", name: "Extra Keys", version: "1.2.0",
        summary: "Edit the extra keys row under the terminal visually.",
        environments: null, runtimes: null, dataOnly: true,
        capabilities: ["page", "settings"],
        installed: { version: "1.2.0", enabled: true, environments: null, tampered: false, outdatedSchema: false, previousVersion: null },
        developer: "ZeroTermux-Plugin",
      },
    ],
    pluginCatalog: {
      state: "ready",
      entries: [
        { id: "termux-api", name: "Termux:API", version: "0.51.0", summary: "Access Android APIs such as SMS, battery and location from the terminal.", sizeBytes: 1_240_000 },
        { id: "backup", name: "Backup & Restore", version: "1.4.2", summary: "Daily or weekly backups, keeps the latest copies, and shows the last backup time in environment details.", sizeBytes: 86_000 },
        { id: "colors", name: "Terminal Colors", version: "2.0.1", summary: "40 terminal color schemes, set per environment.", sizeBytes: 42_000 },
        { id: "extra-keys", name: "Extra Keys", version: "1.2.0", summary: "Edit the extra keys row under the terminal visually.", sizeBytes: 58_000 },
        { id: "mirror", name: "Mirror Switch", version: "1.1.0", summary: "Lists nearby mirrors with measured speed, rewrites the configuration after you choose, and can restore the original.", sizeBytes: 310_000 },
        { id: "prootkit", name: "PRoot Kit", version: "0.9.3", summary: "A set of system tools that depend on PRoot's path handling.", sizeBytes: 4_800_000 },
      ],
    },
    sync: {
      configured: true, running: false, outcome: "synced", at: NOW - DAY,
      keysSkippedForPassphrase: false,
      configuration: { method: "webdav", address: "https://dav.example.com/zt", username: "me", directory: "/", port: 443 },
    },
    syncSettings: {
      configured: true,
      method: "webdav",
      address: "https://dav.example.com/zt",
      username: "me",
      directory: "/",
      port: 443,
      authMethod: "password",
      keyId: null,
      autoSync: false,
      keySyncEnabled: false,
      webdavPasswordSet: true,
      webdavPasswordUnreadable: false,
      workersTokenSet: false,
      workersTokenUnreadable: false,
    },
    profiles: [
      {
        id: "default-proot", runtime: "proot", name: null, builtIn: true,
        sharedStorage: true, binds: [], dns: [], fakeRoot: true,
        isolate: false, memoryLimitMb: null, cpuLimitPercent: null,
        hostname: null, readOnlyRoot: false,
      },
      {
        id: "prof-proot-work", runtime: "proot", name: "Work", builtIn: false,
        sharedStorage: true,
        binds: [{ host: "/sdcard/Projects", guest: "/root/projects", readOnly: false }],
        dns: ["1.1.1.1", "8.8.8.8"], fakeRoot: true, isolate: false,
        memoryLimitMb: null, cpuLimitPercent: null, hostname: null,
        readOnlyRoot: false,
      },
      {
        id: "default-chroot-ng", runtime: "chroot-ng", name: null, builtIn: true,
        sharedStorage: true, binds: [], dns: [], fakeRoot: true,
        isolate: false, memoryLimitMb: null, cpuLimitPercent: null,
        hostname: null, readOnlyRoot: false,
      },
      {
        id: "default-chroot", runtime: "chroot", name: null, builtIn: true,
        sharedStorage: true, binds: [], dns: [], fakeRoot: true,
        isolate: false, memoryLimitMb: null, cpuLimitPercent: null,
        hostname: null, readOnlyRoot: false,
      },
      {
        id: "prof-chroot-isolated", runtime: "chroot", name: "Isolated box", builtIn: false,
        sharedStorage: false,
        binds: [{ host: "/sdcard/Download", guest: "/mnt/download", readOnly: true }],
        dns: ["9.9.9.9"], fakeRoot: false, isolate: true,
        memoryLimitMb: 2048, cpuLimitPercent: 75, hostname: "box.local",
        readOnlyRoot: true,
      },
      {
        id: "prof-fedora", runtime: "plugin", name: "Fedora server", builtIn: false,
        sharedStorage: false,
        binds: [{ host: "/sdcard/Download", guest: "/mnt/download", readOnly: false }],
        dns: ["1.1.1.1", "8.8.8.8"], fakeRoot: true, isolate: true,
        memoryLimitMb: 2048, cpuLimitPercent: 80, hostname: "fedora.local",
        readOnlyRoot: true,
      },
    ],
    settings: {
      appearanceMode: "system", appearanceColor: "blue", startPage: "environments",
      homeShowLocal: true, homeShowSsh: true, homeSshFirst: false,
      language: "system", bellVibrate: true, keyVibrate: false,
      gestureMode: false, motionScale: 1.0,
    },
    ai: {
      enabled: true, sendContext: true, approval: "read-only",
      connection: { format: "openai", address: "https://api.example.com/v1", model: "gpt-5", apiKeySet: true, contextLength: 128000 },
    },
    services: [
      {
        id: "svc-claude", name: "Claude Desktop", pathSegment: "claude",
        disabled: false, tokenStatus: "set",
        permission: { templateId: "builtin-everyday", basedOnName: "Everyday" },
      },
      {
        id: "svc-status", name: "Status board", pathSegment: "status",
        disabled: false, tokenStatus: "none",
        permission: {
          fullAccess: false,
          zones: { environments: "readonly", sessions: "readonly", files: "readonly", ssh: "unavailable", plugins: "unavailable", sync: "unavailable", profiles: "unavailable", settings: "unavailable" },
          environments: "all", sshHosts: "all", approval: "read-only",
        },
      },
    ],
    templates: [
      {
        id: "builtin-read-only", builtin: true, name: null,
        permission: {
          fullAccess: false,
          zones: Object.fromEntries(ZONES.map((z) => [z, "readonly"])),
          environments: "all", sshHosts: "all", approval: "read-only",
        },
      },
      {
        id: "builtin-everyday", builtin: true, name: null,
        permission: {
          fullAccess: false,
          zones: {
            environments: "operate", sessions: "operate",
            files: "readonly", ssh: "readonly", plugins: "readonly",
            sync: "readonly", profiles: "readonly", settings: "readonly",
          },
          environments: "all", sshHosts: "all", approval: "every",
        },
      },
      {
        id: "builtin-full-access", builtin: true, name: null,
        permission: { fullAccess: true, zones: {}, environments: "all", sshHosts: "all", approval: "none" },
      },
      {
        id: "tpl-team", builtin: false, name: "Team view",
        permission: {
          fullAccess: false,
          zones: { environments: "readonly", sessions: "operate", files: "readonly" },
          environments: [1, 2], sshHosts: "all", approval: "read-only",
        },
      },
    ],
    accessInfo: {
      enabled: true, port: 8443, certificateSource: "generated",
      certificate: {
        fingerprint: "SHA-256:AbCdEf1234567890GhIjKlMnOpQrStUvWxYz0123456789",
        subject: "ZeroTermux remote access", issuer: "ZeroTermux remote access",
        notBefore: NOW - 60 * DAY, notAfter: NOW + 300 * DAY,
      },
      pairedBrowsers: [
        { id: "br-1", name: "Chrome on Windows", pairedAt: NOW - 12 * DAY, lastAccessAt: NOW - 2 * MIN },
        { id: "br-2", name: "Safari on iPad", pairedAt: NOW - 30 * DAY, lastAccessAt: NOW - DAY },
      ],
    },
    catalog: [
      { id: "debian", name: "Debian", summary: "A small and lightweight Linux distribution.", distribution: "Debian", release: "13", sizeBytes: 320_000_000, installedSizeBytes: 900_000_000, recommended: true, origin: "community" },
      { id: "ubuntu", name: "Ubuntu", summary: "A friendly Linux distribution for desktop and server.", distribution: "Ubuntu", release: "24.04", sizeBytes: 680_000_000, installedSizeBytes: 1_800_000_000, recommended: false, origin: "community" },
      { id: "alpine", name: "Alpine Linux", summary: "Security-oriented, lightweight Linux distribution.", distribution: "Alpine", release: "3.21", sizeBytes: 60_000_000, installedSizeBytes: 250_000_000, recommended: false, origin: "community" },
      { id: "arch", name: "Arch Linux", summary: "A lightweight and flexible Linux distribution.", distribution: "Arch", release: "rolling", sizeBytes: 720_000_000, installedSizeBytes: 1_500_000_000, recommended: false, origin: "community" },
      { id: "fedora", name: "Fedora", summary: "A polished, upstream-focused Linux distribution.", distribution: "Fedora", release: "42", sizeBytes: 650_000_000, installedSizeBytes: 1_700_000_000, recommended: false, origin: "community" },
      { id: "kali", name: "Kali Linux", summary: "Penetration testing and security auditing distribution.", distribution: "Kali", release: "2025.3", sizeBytes: 4_100_000_000, installedSizeBytes: 9_000_000_000, recommended: false, origin: "community" },
      { id: "opensuse", name: "openSUSE", summary: "A stable, enterprise-ready Linux distribution.", distribution: "OpenSuse", release: "Leap 16", sizeBytes: 900_000_000, installedSizeBytes: 2_400_000_000, recommended: false, origin: "community" },
      { id: "rocky", name: "Rocky Linux", summary: "Community enterprise OS downstream of RHEL.", distribution: "Rocky", release: "10", sizeBytes: 850_000_000, installedSizeBytes: 2_200_000_000, recommended: false, origin: "community" },
      { id: "openeuler", name: "openEuler", summary: "Enterprise Linux distribution from the openEuler community.", distribution: "OpenEuler", release: "24.03", sizeBytes: 780_000_000, installedSizeBytes: 2_000_000_000, recommended: false, origin: "community" },
      { id: "void", name: "Void Linux", summary: "A general-purpose runit or s6 Linux distribution.", distribution: "Void", release: "rolling", sizeBytes: 140_000_000, installedSizeBytes: 400_000_000, recommended: false, origin: "community" },
    ],
  };

  // Catalog detail fields the market page shows; keep them realistic for shots.
  const detail = {
    "termux-api": { about: "Calls Android APIs from the terminal: SMS, battery, location, sensors and more.", verified: true, installs: "58k", license: "MIT", sourceUrl: "https://github.com/ixcmstudio/ZeroTermux-Plugin", whatsNew: "Added battery temperature and network type queries." },
    backup: { about: "Schedules backups of every environment and restores them later, with the last backup time shown in environment details.", verified: true, installs: "21k", license: "GPL-3.0", sourceUrl: "https://github.com/ixcmstudio/ZeroTermux-Plugin", whatsNew: "Weekly copies and a restore preview." },
    colors: { about: "Ships 40 terminal color schemes and a custom color editor; each environment picks its own.", verified: false, installs: "12k", license: "MIT", sourceUrl: "https://github.com/ixcmstudio/ZeroTermux-Plugin", whatsNew: "Two new schemes and per-environment selection." },
    "extra-keys": { about: "Edit the extra keys row under the terminal visually: reorder, rename and resize keys.", verified: true, installs: "34k", license: "MIT", sourceUrl: "https://github.com/ixcmstudio/ZeroTermux-Plugin", whatsNew: "Drag to reorder; changes apply to new sessions." },
    mirror: { about: "Lists nearby mirrors with measured speed, rewrites the package configuration after you choose, and can restore the original.", verified: false, installs: "8k", license: "Apache-2.0", sourceUrl: "https://github.com/ixcmstudio/ZeroTermux-Plugin", whatsNew: "Speed test before applying." },
    prootkit: { about: "System tools that depend on PRoot's path handling, packaged for PRoot environments.", verified: false, installs: "3k", license: "GPL-3.0", sourceUrl: "https://github.com/ixcmstudio/ZeroTermux-Plugin", whatsNew: null },
  };
  state.pluginCatalog.entries = state.pluginCatalog.entries.map((e) => ({
    ...detail[e.id], uiChanges: [], execChanges: [], dataOnly: false,
    environments: null, runtimes: null, icon: null, feedbackUrl: null,
    origin: "community",
    sharedBy: "community member",
    ...e,
  }));
  state.plugins = state.plugins.map((p) => ({
    about: detail[p.id]?.about ?? null,
    verified: detail[p.id]?.verified ?? false,
    installs: detail[p.id]?.installs ?? null,
    license: detail[p.id]?.license ?? null,
    sourceUrl: detail[p.id]?.sourceUrl ?? null,
    feedbackUrl: detail[p.id]?.feedbackUrl ?? null,
    icon: null, runtimes: p.runtimes ?? null, uiChanges: [], execChanges: [],
    whatsNew: detail[p.id]?.whatsNew ?? null,
    origin: "official", sharedBy: null,
    ...p,
    dataOnly: p.dataOnly ?? false,
  }));
  return state;
}

function clone(value) {
  return JSON.parse(JSON.stringify(value));
}

// Fill the PluginEntry fields the market/detail pages read; sources that lack
// them get null so the page hides the row, exactly like the phone's mapping.
function pluginEntryShape(entry) {
  return {
    about: entry.about ?? null,
    verified: entry.verified ?? false,
    installs: entry.installs ?? null,
    license: entry.license ?? null,
    sourceUrl: entry.sourceUrl ?? null,
    feedbackUrl: entry.feedbackUrl ?? null,
    icon: entry.icon ?? null,
    runtimes: entry.runtimes ?? null,
    uiChanges: entry.uiChanges ?? [],
    execChanges: entry.execChanges ?? [],
    whatsNew: entry.whatsNew ?? null,
    origin: entry.origin ?? null,
    sharedBy: entry.sharedBy ?? null,
    dataOnly: entry.dataOnly ?? false,
    updateAvailable: entry.updateAvailable ?? false,
    ...entry,
  };
}

const ZONES = ["environments", "sessions", "files", "ssh", "plugins", "sync", "profiles", "settings"];
const LEVEL_RANK_M = { unavailable: 0, readonly: 1, operate: 2, manage: 3 };

function levelsFor(scenario) {
  if (scenario === "readonly") {
    return Object.fromEntries(ZONES.map((z) => [z, "readonly"]));
  }
  const levels = Object.fromEntries(ZONES.map((z) => [z, "manage"]));
  if (scenario === "no_env_perm") levels.environments = "unavailable";
  if (scenario === "no_session_perm") levels.sessions = "unavailable";
  return levels;
}

function scenarioPermission(scenario) {
  const zones = {};
  for (const [zone, level] of Object.entries(levelsFor(scenario))) {
    if (level !== "unavailable") zones[zone] = level;
  }
  return {
    fullAccess: false,
    zones,
    environments: "all",
    sshHosts: "all",
    approval: "read-only",
  };
}

let sessionCounter = 100;

export function createMockBackend(scenario = "normal") {
  const state = seedState();
  let paired = scenario !== "unpaired";
  const listeners = new Set();

  function emit(...domains) {
    for (const cb of listeners) cb(domains);
  }

  function findEnv(id) {
    return state.environments.find((e) => e.id === Number(id));
  }

  function envSessions(envId) {
    return state.sessions.filter((s) => s.environmentId === Number(envId) && s.kind === "environment");
  }

  function syncEnvCounts() {
    for (const e of state.environments) {
      e.sessionCount = envSessions(e.id).length;
      e.lastUsedAt = envSessions(e.id).reduce((acc, s) => Math.max(acc, s.lastActiveAt ?? 0), e.lastUsedAt ?? 0) || e.lastUsedAt;
    }
  }

  function newSessionRecord(environmentId) {
    const env_ = findEnv(environmentId);
    const number = envSessions(environmentId).length + 1;
    return session({
      key: `s${++sessionCounter}`, kind: "environment", environmentId: Number(environmentId),
      number, directory: env_?.runtime === "termux" ? "/data/data/com.termux/files/home" : "/root",
      openedAt: NOW, lastActiveAt: NOW,
    });
  }

  const api = {
    kind: "mock",
    scenario,

    levels() {
      return levelsFor(scenario);
    },

    // The mock implements the whole facade surface, including the ops the
    // tools catalog does not have yet, so previews exercise every page.
    supports() {
      return true;
    },

    ownPermission() {
      return scenarioPermission(scenario);
    },

    async pairingState() {
      return paired;
    },

    async pair(code) {
      if (paired) {
        const err = new Error("already paired");
        err.kind = "pairing.already_paired";
        throw err;
      }
      if (code !== "123456") {
        const err = new Error("wrong code");
        err.kind = "pairing.wrong_code";
        err.attemptsLeft = 4;
        throw err;
      }
      paired = true;
      emit("all");
      return { credential: "mock-credential", browser: { id: "br-mock", name: "Mock browser", pairedAt: NOW, lastAccessAt: null } };
    },

    // --- environments ---------------------------------------------------------
    async listEnvironments() {
      syncEnvCounts();
      return clone(state.environments).map(normEnvironment);
    },

    async environmentDetails(id) {
      const found = findEnv(id);
      if (!found) return null;
      return {
        ...normEnvironment(clone(found)),
        declaredRuntimes: found.runtime === "plugin" ? ["plugin"] : ["proot", "chroot-ng", "chroot"],
        osId: found.distribution.toLowerCase(),
        osPrettyName: `${found.distribution} GNU/Linux`,
        loginShell: "/bin/bash",
        availableShells: ["/bin/bash", "/bin/sh"],
        exportable: found.runtime !== "avf" && found.runtime !== "plugin",
        sessions: envSessions(found.id).map((s) => ({ id: s.key, number: s.number, title: s.title, runningProgram: s.runningProgram })),
      };
    },

    async environmentCatalog() {
      return clone(state.catalog);
    },

    // A rooted phone whose root manager still needs a grant, with one plugin runtime.
    async environmentRuntimes() {
      return [
        { runtime: "proot", support: "supported" },
        { runtime: "chroot-ng", support: "supported" },
        { runtime: "chroot", support: "grant_required", managerName: "Magisk" },
        { runtime: "plugin", ref: "fedora-vm/qemu", name: "QEMU", pluginName: "Fedora VM" },
      ];
    },

    async createEnvironment(spec) {
      const entry = state.catalog.find((c) => c.id === spec.distribution || c.distribution === spec.distribution);
      const created = env({
        id: Math.max(...state.environments.map((e) => e.id)) + 1,
        name: spec.name || entry?.name || spec.distribution,
        distribution: entry?.distribution ?? spec.distribution,
        runtime: spec.runtime ?? "proot",
        status: "ready", storage: "0 B", profileId: spec.profileId ?? null,
        filesReady: false, install: { state: "installing", phase: "download" },
      });
      state.environments.push(created);
      emit("environments");
      return created.id;
    },

    async startEnvironment(id) {
      const found = findEnv(id);
      if (!found) return;
      found.status = "running";
      found.startedAt = NOW;
      found.failure = null;
      found.filesReady = true;
      if (found.install) found.install = null;
      emit("environments", "sessions");
    },

    async stopEnvironment(id) {
      const found = findEnv(id);
      if (!found) return;
      found.status = "stopped";
      found.startedAt = null;
      // Stopping ends the environment's sessions.
      state.sessions = state.sessions.filter((s) => !(s.environmentId === Number(id) && s.kind === "environment"));
      emit("environments", "sessions");
    },

    async repairEnvironment(id) {
      const found = findEnv(id);
      if (found) {
        found.failure = null;
        found.status = "ready";
        emit("environments");
      }
    },

    async installEnvironment(id) {
      const found = findEnv(id);
      if (found) {
        found.install = { state: "installing", phase: "download" };
        found.status = "starting";
        found.filesReady = false;
        emit("environments");
      }
    },

    async cancelInstall(id) {
      const found = findEnv(id);
      if (found?.install) {
        found.install = null;
        found.status = "stopped";
        emit("environments");
      }
    },

    async editEnvironment(id, patch) {
      const found = findEnv(id);
      if (!found) return;
      if (patch.name !== undefined) found.name = patch.name;
      if (patch.runtime !== undefined) found.runtime = patch.runtime;
      if (patch.profileId !== undefined) found.profileId = patch.profileId;
      emit("environments");
    },

    async exportEnvironment(id) {
      const found = findEnv(id);
      if (!found) return null;
      return { fileName: `${found.name.toLowerCase().replace(/\s+/g, "-")}.ztbackup`, sizeBytes: 1_800_000_000, download: true };
    },

    async importEnvironment(source) {
      const created = env({
        id: Math.max(...state.environments.map((e) => e.id)) + 1,
        name: source?.name || "Imported environment",
        distribution: "Debian", runtime: "proot", status: "ready",
        storage: "1.2 GB", filesReady: true,
      });
      state.environments.push(created);
      emit("environments");
      return created.id;
    },

    async cloneEnvironment(id, name) {
      const found = findEnv(id);
      if (!found) return null;
      const created = env({ ...clone(found), id: Math.max(...state.environments.map((e) => e.id)) + 1, name: name || `${found.name} copy`, status: "stopped", startedAt: null, sessionCount: 0 });
      state.environments.push(created);
      emit("environments");
      return created.id;
    },

    async deleteEnvironment(id) {
      state.environments = state.environments.filter((e) => e.id !== Number(id));
      state.sessions = state.sessions.filter((s) => !(s.environmentId === Number(id) && s.kind === "environment"));
      emit("environments", "sessions");
    },

    async deleteAllEnvironments(ids) {
      const set = new Set((ids ?? []).map(Number));
      state.environments = state.environments.filter((e) => !set.has(e.id));
      state.sessions = state.sessions.filter((s) => !(s.environmentId != null && set.has(s.environmentId) && s.kind === "environment"));
      emit("environments", "sessions");
    },

    // --- sessions ---------------------------------------------------------------
    async listSessions() {
      syncEnvCounts();
      return clone(state.sessions).map(normSession);
    },

    async openSession(environmentId, { fresh = false, title } = {}) {
      if (!fresh) {
        const existing = state.sessions
          .filter((s) => s.environmentId === Number(environmentId) && s.kind === "environment")
          .sort((a, b) => (b.lastActiveAt ?? 0) - (a.lastActiveAt ?? 0))[0];
        if (existing) return normSession(clone(existing));
      }
      const record = newSessionRecord(environmentId);
      if (title) record.title = title;
      state.sessions.push(record);
      syncEnvCounts();
      emit("sessions", "environments");
      return normSession(clone(record));
    },

    async closeSession(sessionKey) {
      state.sessions = state.sessions.filter((s) => s.key !== String(sessionKey));
      syncEnvCounts();
      emit("sessions", "environments");
    },

    async sessionScreen(sessionKey) {
      const found = state.sessions.find((s) => s.key === String(sessionKey));
      return found ? `$ echo hello\nhello\n${found.directory} # ` : "";
    },

    async sendKeys() {},
    async runCommand() {
      return { exitCode: 0, output: ["ok"], timedOut: false };
    },

    // --- ssh ---------------------------------------------------------------------
    async listSshHosts() {
      return clone(state.sshHosts);
    },

    async connectSsh(hostId) {
      const host = state.sshHosts.find((h) => h.id === hostId);
      if (!host) {
        const err = new Error("host not found");
        err.kind = "not_found";
        throw err;
      }
      const record = session({
        key: `ssh-${++sessionCounter}`, kind: "ssh", sshHostId: host.id, number: 1,
        directory: "/", connection: "connected", openedAt: NOW, lastActiveAt: NOW,
      });
      state.sessions.push(record);
      emit("sessions");
      return { sessionKey: record.key, hostId: host.id, number: 1, connection: "connected", openedAt: NOW };
    },

    async listSshKeys() {
      return clone(state.sshKeys);
    },

    async saveSshHost(draft) {
      const index = state.sshHosts.findIndex((host) => host.id === draft.id);
      const authMethod = draft.authMethod === "key" ? "key" : "password";
      const keyId = authMethod === "key" ? (draft.keyId ?? null) : null;
      const host = {
        id: draft.id ?? `host-${++sessionCounter}`,
        name: draft.name ?? "",
        address: draft.address,
        username: draft.username ?? "root",
        port: draft.port ?? 22,
        authMethod,
        keyId,
        systemPrettyName: draft.systemPrettyName ?? null,
        lastConnectedAt: null,
      };
      if (index >= 0) state.sshHosts[index] = { ...state.sshHosts[index], ...host };
      else state.sshHosts.push(host);
      for (const key of state.sshKeys) {
        const used = new Set(key.usedBy ?? []);
        if (keyId === key.id) used.add(host.id);
        else used.delete(host.id);
        key.usedBy = [...used];
      }
      emit("ssh");
      return host.id;
    },

    async deleteSshHost(hostId) {
      state.sshHosts = state.sshHosts.filter((host) => host.id !== hostId);
      state.sessions = state.sessions.filter((s) => !(s.kind === "ssh" && s.sshHostId === hostId));
      emit("ssh", "sessions");
    },

    // --- plugins -------------------------------------------------------------------
    async listPlugins() {
      return clone(state.plugins).map((p) => pluginEntryShape({
        ...p,
        summary: p.summary ?? null,
        capabilities: p.capabilities ?? [],
        environments: p.environments ?? [],
        tampered: p.tampered ?? false,
        outdatedSchema: p.outdatedSchema ?? false,
        developer: p.developer ?? null,
      }));
    },

    async pluginCatalog() {
      const catalog = clone(state.pluginCatalog);
      catalog.entries = (catalog.entries ?? []).map((e) => pluginEntryShape({
        ...e,
        installed: state.plugins.find((p) => p.id === e.id)?.installed ?? null,
      }));
      return catalog;
    },

    async installPlugin(pluginId, options = {}) {
      const entry = state.pluginCatalog.entries.find((e) => e.id === pluginId);
      if (!entry) {
        const err = new Error("plugin not found");
        err.kind = "not_found";
        throw err;
      }
      const scope = options.environments ?? null;
      const plugin = pluginEntryShape({
        ...entry,
        installed: null,
      });
      plugin.installed = {
        version: entry.version, enabled: true,
        environments: scope, tampered: false, outdatedSchema: false,
        previousVersion: entry.version,
      };
      state.plugins = state.plugins.filter((p) => p.id !== pluginId);
      state.plugins.push(plugin);
      emit("plugins");
      return { pluginId, name: plugin.name, message: null };
    },

    async setPluginEnabled(pluginId, enabled) {
      const found = state.plugins.find((p) => p.id === pluginId);
      if (found?.installed) {
        found.installed.enabled = enabled;
        emit("plugins");
      }
    },

    async setPluginScope(pluginId, environments) {
      const found = state.plugins.find((p) => p.id === pluginId);
      if (found?.installed) {
        found.installed.environments = environments ?? null;
        emit("plugins");
      }
    },

    async rollbackPlugin(pluginId) {
      const found = state.plugins.find((p) => p.id === pluginId);
      const previous = found?.installed?.previousVersion;
      if (!found || !previous) {
        const err = new Error("no previous version");
        err.kind = "not_found";
        throw err;
      }
      found.installed.previousVersion = found.installed.version;
      found.installed.version = previous;
      found.installed.outdatedSchema = false;
      emit("plugins");
    },

    async uninstallPlugin(pluginId) {
      state.plugins = state.plugins.filter((p) => p.id !== pluginId);
      emit("plugins");
    },

    async runPlugin(pluginId, contributionId, environmentId, values) {
      return { status: "ok", message: null, sessionKey: null, page: pluginPageFor(pluginId, contributionId) };
    },

    async pluginUi(pluginId, contributionId) {
      return pluginPageFor(pluginId, contributionId);
    },

    // --- sync / profiles / settings / ai --------------------------------------------
    async syncStatus() {
      return clone(state.sync);
    },

    async runSync() {
      state.sync = { ...state.sync, running: true, outcome: null };
      emit("sync");
      state.sync = { ...state.sync, running: false, outcome: "synced", at: NOW, keysSkippedForPassphrase: false };
      emit("sync");
      return clone(state.sync);
    },

    async syncSettings() {
      return clone(state.syncSettings);
    },

    async configureSync(patch = {}) {
      const next = { ...state.syncSettings };
      if (patch.method !== undefined) next.method = patch.method;
      if (patch.address !== undefined) next.address = patch.address;
      if (patch.username !== undefined) next.username = patch.username;
      if (patch.directory !== undefined) next.directory = patch.directory;
      if (patch.port !== undefined) next.port = patch.port;
      if (patch.authMethod !== undefined) next.authMethod = patch.authMethod;
      if ("keyId" in patch) next.keyId = patch.keyId || null;
      if (patch.autoSync !== undefined) next.autoSync = Boolean(patch.autoSync);
      if ("webdavPassword" in patch) {
        next.webdavPasswordSet = Boolean(patch.webdavPassword);
        next.webdavPasswordUnreadable = false;
      }
      if ("workersToken" in patch) {
        next.workersTokenSet = Boolean(patch.workersToken && String(patch.workersToken).trim());
        next.workersTokenUnreadable = false;
      }
      if ("passphrase" in patch) {
        const value = patch.passphrase ?? "";
        if (value.length > 0 && Array.from(value).length < 8) {
          const err = new Error("passphrase must be at least 8 characters");
          err.kind = "failed.invalid-argument";
          throw err;
        }
        next.keySyncEnabled = value.length > 0;
      }
      if (next.method && next.address) {
        next.configured = true;
        state.sync = {
          ...state.sync,
          configured: true,
          configuration: {
            method: next.method,
            address: next.address,
            username: next.username ?? "",
            directory: next.directory ?? "",
            port: next.port ?? 22,
          },
        };
      }
      state.syncSettings = next;
      emit("sync");
      emit("settings");
      return clone(state.syncSettings);
    },

    async listProfiles() {
      return clone(state.profiles).map((profile) => ({
        ...profile,
        sharedStorageReadable: scenario !== "no_storage" || !["proot", "chroot-ng"].includes(profile.runtime),
      }));
    },

    async saveProfile(profile) {
      const trimmedId = (profile.id ?? "").trim();
      const id = trimmedId || `prof-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`;
      const index = state.profiles.findIndex((p) => p.id === id);
      const existing = index >= 0 ? state.profiles[index] : null;
      if (existing && existing.runtime !== profile.runtime) {
        const err = new Error("profile runtime cannot be changed");
        err.kind = "invalid-argument";
        throw err;
      }
      const builtIn = Boolean(existing?.builtIn);
      const saved = {
        ...clone(profile),
        id,
        builtIn,
        name: builtIn ? null : profile.name,
      };
      if (index >= 0) state.profiles[index] = saved;
      else state.profiles.push(saved);
      emit("profiles");
      return clone(saved);
    },

    async deleteProfile(profileId) {
      const index = state.profiles.findIndex((p) => p.id === profileId);
      if (index < 0) {
        const err = new Error(`profile ${profileId} not found`);
        err.kind = "not_found";
        throw err;
      }
      if (state.profiles[index].builtIn) {
        const err = new Error("built-in default profiles cannot be deleted");
        err.kind = "invalid-argument";
        throw err;
      }
      state.profiles.splice(index, 1);
      let touchedEnvs = false;
      for (const env of state.environments) {
        if (env.profileId === profileId) {
          env.profileId = null;
          touchedEnvs = true;
        }
      }
      emit("profiles");
      if (touchedEnvs) emit("environments");
    },

    async readSettings() {
      return clone(state.settings);
    },

    async modifySettings(patch) {
      state.settings = { ...state.settings, ...clone(patch) };
      emit("settings");
      return clone(state.settings);
    },

    async aiRead() {
      return clone(state.ai);
    },

    async aiModify(patch) {
      const next = { ...state.ai, ...clone(patch) };
      if (patch.connection === null) {
        next.connection = null;
      } else if (patch.connection) {
        const prev = state.ai.connection ?? {};
        const { apiKey, ...rest } = clone(patch.connection);
        const hasNewKey = typeof apiKey === "string" && apiKey.trim().length > 0;
        next.connection = {
          format: rest.format ?? prev.format ?? "openai",
          address: rest.address ?? prev.address ?? "",
          model: rest.model ?? prev.model ?? "",
          apiKeySet: prev.apiKeySet === true || hasNewKey,
          contextLength: "contextLength" in rest ? (rest.contextLength ?? null) : (prev.contextLength ?? null),
        };
      }
      state.ai = next;
      emit("ai");
      return clone(state.ai);
    },

    // --- access ----------------------------------------------------------------------
    async listServices() {
      return clone(state.services).map((s) => ({ ...s, permission: normPermission(s.permission) }));
    },

    async listTemplates() {
      return clone(state.templates).map(normPermissionSafe);
    },

    async saveTemplate(template) {
      const id = template.id && template.id.trim() ? template.id.trim() : `tpl-${Date.now()}`;
      const saved = { ...clone(template), id, builtin: false };
      const index = state.templates.findIndex((tpl) => tpl.id === id);
      if (index >= 0) state.templates[index] = saved;
      else state.templates.push(saved);
      emit("access");
      return normPermissionSafe(clone(saved));
    },

    async deleteTemplate(templateId) {
      state.templates = state.templates.filter((tpl) => tpl.builtin || tpl.id !== templateId);
      emit("access");
    },

    async setServiceDisabled(serviceId, disabled) {
      const found = state.services.find((s) => s.id === serviceId);
      if (found) {
        found.disabled = Boolean(disabled);
        emit("access");
      }
    },

    async deleteService(serviceId) {
      state.services = state.services.filter((s) => s.id !== serviceId);
      emit("access");
    },

    async updateServicePermission(serviceId, permission) {
      // The web cannot hand out full access: strip it like the phone does.
      const clean = normPermission({ ...permission, fullAccess: false });
      const found = state.services.find((s) => s.id === serviceId);
      if (found) {
        found.permission = clean.templateId ? { templateId: clean.templateId } : clean;
        emit("access");
      }
    },

    async accessInfo() {
      return clone(state.accessInfo);
    },

    subscribeDomains(onInvalidate) {
      listeners.add(onInvalidate);
      return () => listeners.delete(onInvalidate);
    },

    // --- web-only ops the tools catalog does not have yet -------------------------
    // The mock implements them so previews exercise every page; the real wiring is
    // the r5-web-backend ticket's job (see the delivery notes).

    async exportDownloadUrl(id) {
      return `/api/environments/${encodeURIComponent(id)}/export`;
    },

    async importEnvironmentFile(file, { name }) {
      const created = env({
        id: Math.max(...state.environments.map((e) => e.id)) + 1,
        name, distribution: "Debian", runtime: "proot", status: "ready",
        storage: "1.2 GB", filesReady: true,
      });
      state.environments.push(created);
      emit("environments");
      return created.id;
    },

    // --- ai ---------------------------------------------------------------------
    async aiCheck(connection) {
      await new Promise((resolve) => setTimeout(resolve, 250));
      const conn = connection ?? state.ai.connection;
      if (!conn?.address) return { ok: false, failure: "no_connection" };
      const hasKey = Boolean(connection?.apiKey?.trim()) || state.ai.connection?.apiKeySet === true;
      if (!hasKey) return { ok: false, failure: "no_key" };
      if (conn.address.includes("invalid")) return { ok: false, failure: "unreachable" };
      if (conn.address.includes("unauthorized")) return { ok: false, failure: "unauthorized" };
      return { ok: true, latencyMs: 180 };
    },

    async aiModels(connection) {
      await new Promise((resolve) => setTimeout(resolve, 200));
      const conn = connection ?? state.ai.connection;
      if (conn?.format === "anthropic") {
        return ["claude-sonnet-4-5", "claude-haiku-4-5", "claude-opus-4-1"];
      }
      return ["gpt-5", "gpt-5-mini", "o4-mini"];
    },

    aiChats: new Map(),

    async aiChatHistory(sessionKey) {
      const chat = api.aiChats.get(String(sessionKey)) ?? { entries: [], status: "idle", awaiting: null };
      return clone(chat);
    },

    async aiChatSend(sessionKey, text) {
      const key = String(sessionKey);
      const chat = api.aiChats.get(key) ?? { entries: [], status: "idle", awaiting: null };
      chat.entries.push({ kind: "human", text });
      chat.status = "thinking";
      chat.awaiting = null;
      api.aiChats.set(key, chat);
      emit("ai");
      // Simulated agent turn: a mutating request asks first under read-only approval.
      await new Promise((resolve) => setTimeout(resolve, 500));
      const wantsChange = /install|delete|remove|upgrade|write/i.test(text);
      if (wantsChange && state.ai.approval !== "none") {
        chat.status = "awaiting";
        chat.awaiting = {
          command: "pkg install -y example-package",
          description: "Install the example package",
        };
      } else {
        chat.entries.push({
          kind: "ai",
          text: `Mock assistant reply to: ${text}\n\nRun \`uname -a\` to check the system.`,
        });
        chat.status = "idle";
      }
      emit("ai");
      return clone(chat);
    },

    async aiChatAnswer(sessionKey, approved) {
      const key = String(sessionKey);
      const chat = api.aiChats.get(key);
      if (!chat?.awaiting) return clone(chat ?? { entries: [], status: "idle", awaiting: null });
      const step = chat.awaiting;
      chat.awaiting = null;
      chat.status = "thinking";
      emit("ai");
      await new Promise((resolve) => setTimeout(resolve, 400));
      if (approved) {
        chat.entries.push({ kind: "command", step, ran: true, output: ["Setting up example-package… done."] });
        chat.entries.push({ kind: "ai", text: "Done — the package is installed." });
      } else {
        chat.entries.push({ kind: "command", step, ran: false, output: [] });
        chat.entries.push({ kind: "ai", text: "Okay, I skipped that step." });
      }
      chat.status = "idle";
      emit("ai");
      return clone(chat);
    },

    // --- plugin ui ---------------------------------------------------------------
    pluginContributions() {
      const out = { pages: [], panels: [], keyLayouts: [], colorSchemes: [], terminalActions: [] };
      for (const plugin of state.plugins) {
        if (!plugin.installed?.enabled) continue;
        const pages = pluginPagesFor(plugin.id);
        for (const page of pages) {
          out.pages.push({ pluginId: plugin.id, ...page });
        }
        if (plugin.id === "extra-keys") {
          out.keyLayouts.push({
            pluginId: plugin.id, key: "extra-keys", name: "Extra Keys",
            rows: [["ESC", "/", "-", "HOME", "↑", "END", "PGUP"], ["TAB", "CTRL", "ALT", "←", "↓", "→", "PGDN"]],
          });
        }
        if (plugin.id === "colors") {
          out.colorSchemes.push({
            pluginId: plugin.id, key: "solarized", name: "Solarized",
            colors: {
              background: "#002b36", foreground: "#839496",
              ansi: ["#073642", "#dc322f", "#859900", "#b58900", "#268bd2", "#d33682", "#2aa198", "#eee8d5",
                "#002b36", "#cb4b16", "#586e75", "#657b83", "#839496", "#6c71c4", "#93a1a1", "#fdf6e3"],
            },
          });
        }
        for (const cap of plugin.capabilities ?? []) {
          if (cap === "terminal-action") {
            out.terminalActions.push({
              pluginId: plugin.id,
              pluginName: plugin.name,
              contributionId: `term-action-${plugin.id}`,
              title: `${plugin.name}: run`,
            });
          }
        }
      }
      return out;
    },

    async pluginUiOpen(pluginId, targetId) {
      const pages = pluginPagesFor(pluginId);
      const page = pages.find((p) => p.id === targetId) ?? pages.find((p) => p.id === "main");
      if (page) {
        return {
          title: page.title ?? null, info: page.info ?? null,
          components: page.components, values: {}, items: {}, options: {},
          status: "ready", progress: null, message: null,
        };
      }
      // Panels share the same component model once mapped; the mock answers
      // them from the same per-plugin page descriptions.
      const panel = pluginPageFor(pluginId, targetId);
      if (panel?.components) {
        return {
          title: panel.title ?? null, info: null,
          components: panel.components, values: {}, items: {}, options: {},
          status: "ready", progress: null, message: null,
        };
      }
      const err = new Error("no such page");
      err.kind = "not_found";
      throw err;
    },

    async pluginUiSubmit(pluginId, targetId, component, values) {
      // The mock echoes the submitted values back and applies terminal settings when asked.
      const updates = { values: { ...(values ?? {}) } };
      if (pluginId === "colors" && values?.scheme === "solarized") {
        updates.apply = { kind: "colorScheme", scheme: "solarized" };
      }
      return { ok: true, message: null, updates };
    },

    // --- ssh connect flow ---------------------------------------------------------
    async sshConnect(hostId, input = {}) {
      const host = state.sshHosts.find((h) => h.id === hostId);
      if (!host) {
        const err = new Error("host not found");
        err.kind = "not_found";
        throw err;
      }
      if (input.cancel) return { status: "canceled" };
      const flowKey = `flow-${hostId}`;
      const step = sshFlows.get(flowKey) ?? 0;
      // host-vps signs in with a stored key; host-nas asks for the host key then a password.
      if (host.id === "host-nas") {
        if (step === 0) {
          sshFlows.set(flowKey, 1);
          return {
            status: "hostkey",
            key: { algorithm: "ssh-ed25519", fingerprint: "SHA256:nas0examplefingerprint0123456789abcdef" },
            changed: false,
          };
        }
        if (step === 1) {
          if (!input.trustHostKey) return { status: "canceled" };
          sshFlows.set(flowKey, 2);
          return {
            status: "auth", step: "password",
            prompt: { user: host.username, host: host.address },
            methods: ["password", "key"], wrongSecret: false,
          };
        }
        if (step === 2) {
          if (input.secret === "wrong") {
            return { status: "auth", step: "password", prompt: { user: host.username, host: host.address }, methods: ["password", "key"], wrongSecret: true };
          }
          if (input.skipSecret) return { status: "failed", failure: "auth_failed" };
          sshFlows.delete(flowKey);
          return connectSession(host);
        }
      }
      sshFlows.delete(flowKey);
      return connectSession(host);
    },

    async saveSshKey(draft) {
      if (draft.id) {
        const index = state.sshKeys.findIndex((k) => k.id === draft.id);
        if (index < 0) {
          const err = new Error(`key ${draft.id} not found`);
          err.kind = "not_found";
          throw err;
        }
        const nextName = (draft.name ?? "").trim();
        if (!nextName) {
          const err = new Error("name is required");
          err.kind = "failed.invalid_argument";
          throw err;
        }
        state.sshKeys[index] = { ...state.sshKeys[index], name: nextName };
        emit("ssh");
        return state.sshKeys[index].id;
      }

      if (draft.privateKey !== undefined && draft.privateKey !== null) {
        const text = String(draft.privateKey);
        if (!text.includes("PRIVATE KEY")) {
          const err = new Error("could not read private key");
          err.kind = "failed.invalid_argument";
          throw err;
        }
        const encrypted = text.includes("ENCRYPTED") || text.includes("bcrypt");
        if (encrypted && (!draft.passphrase || draft.passphrase === "wrong")) {
          const err = new Error("passphrase is required or incorrect");
          err.kind = "failed.invalid_argument";
          throw err;
        }
        const inferredType = text.includes("RSA PRIVATE KEY") ? "rsa"
          : text.includes("EC PRIVATE KEY") ? "ecdsa-p384"
          : "ed25519";
        const id = `key-${++sessionCounter}`;
        const key = {
          id,
          name: (draft.name ?? "SSH key").trim() || "SSH key",
          type: inferredType,
          origin: "imported",
          hasPassphrase: Boolean(draft.passphrase),
          hasPin: false,
          publicKey: `ssh-${inferredType === "rsa" ? "rsa" : inferredType === "ecdsa-p384" ? "ecdsa-sha2-nistp384" : "ed25519"} AAAA${id} mock-imported-key`,
          fingerprint: `SHA256:mockimported${sessionCounter}`,
          usedBy: [],
          createdAt: NOW,
        };
        state.sshKeys.push(key);
        emit("ssh");
        return key.id;
      }

      const keyType = draft.type ?? "ed25519";
      const prefix = keyType === "ecdsa-p384"
        ? "ecdsa-sha2-nistp384"
        : keyType === "rsa"
          ? "ssh-rsa"
          : "ssh-ed25519";
      const id = `key-${++sessionCounter}`;
      const key = {
        id,
        name: (draft.name ?? "SSH key").trim() || "SSH key",
        type: keyType,
        origin: "generated",
        hasPassphrase: Boolean(draft.passphrase),
        hasPin: false,
        publicKey: draft.publicKey ?? `${prefix} AAAA${id} mock-public-key`,
        fingerprint: draft.fingerprint ?? `SHA256:mockfingerprint${sessionCounter}`,
        usedBy: draft.usedBy ?? [],
        createdAt: NOW,
      };
      state.sshKeys.push(key);
      emit("ssh");
      return key.id;
    },

    async deleteSshKey(keyId) {
      state.sshKeys = state.sshKeys.filter((k) => k.id !== keyId);
      emit("ssh");
    },

    /** Mock terminal feed for previews: a tiny scripted shell. */
    terminalScript(key) {
      const found = state.sessions.find((s) => s.key === String(key));
      const dir = found?.directory ?? "/root";
      return {
        motd: [
          `Welcome to ${found?.kind === "ssh" ? "SSH session" : "ZeroTermux"}`,
          `${dir} #`,
        ],
        respond(input) {
          const cmd = input.trim();
          if (!cmd) return [`${dir} #`];
          if (cmd === "help") return ["Available: ls, pwd, echo, uname, exit", `${dir} #`];
          if (cmd === "ls") return ["bin  etc  home  usr  var", `${dir} #`];
          if (cmd === "pwd") return [dir, `${dir} #`];
          if (cmd === "uname") return ["Linux localhost 6.1.0-android14 #1 SMP aarch64 GNU/Linux", `${dir} #`];
          if (cmd === "exit") return [`logout`, "__EXIT__"];
          if (cmd.startsWith("echo ")) return [cmd.slice(5), `${dir} #`];
          return [`sh: ${cmd.split(" ")[0]}: command not found`, `${dir} #`];
        },
      };
    },
  };

  const sshFlows = new Map();

  function connectSession(host) {
    const record = session({
      key: `ssh-${++sessionCounter}`, kind: "ssh", sshHostId: host.id, number: 1,
      directory: "/", connection: "connected", openedAt: NOW, lastActiveAt: NOW,
    });
    state.sessions.push(record);
    host.lastConnectedAt = NOW;
    emit("sessions", "ssh");
    return {
      status: "connected",
      session: { sessionKey: record.key, hostId: host.id, number: 1, connection: "connected", openedAt: NOW },
    };
  }

  return api;
}

// Plugin page descriptors in the PluginPage component-model wire shape — the same
// JSON the app's PluginPages parser accepts (see plugins/data/PluginPages.kt).
function pluginPagesFor(pluginId) {
  const pages = {
    backup: [{
      id: "main", title: { en: "Backup", zh: "备份" },
      components: [
        { type: "heading", id: "h1", text: { en: "Backup schedule", zh: "备份计划" } },
        { type: "info", id: "last", label: { en: "Last backup", zh: "上次备份" }, value: { en: "Yesterday, 03:00", zh: "昨天 03:00" } },
        { type: "toggle", id: "daily", label: { en: "Back up daily", zh: "每天备份" }, value: true },
        { type: "toggle", id: "weekly", label: { en: "Also keep weekly copies", zh: "同时保留每周副本" }, value: false },
        { type: "action", id: "run", title: { en: "Back up now", zh: "立即备份" }, action: { type: "submit" } },
      ],
    }],
    colors: [{
      id: "main", title: { en: "Terminal colors", zh: "终端配色" },
      components: [
        { type: "heading", id: "h1", text: { en: "Color scheme", zh: "配色方案" } },
        { type: "radio", id: "scheme", label: { en: "Scheme", zh: "配色方案" }, options: [
          { value: "dark", label: { en: "Dark", zh: "深色" } },
          { value: "light", label: { en: "Light", zh: "浅色" } },
          { value: "solarized", label: { en: "Solarized", zh: "Solarized" } },
        ], value: "dark" },
        { type: "action", id: "apply", title: { en: "Apply", zh: "应用" }, action: { type: "submit" } },
      ],
    }],
    "extra-keys": [{
      id: "main", title: { en: "Extra keys", zh: "扩展按键" },
      components: [
        { type: "heading", id: "h1", text: { en: "Extra keys row", zh: "扩展按键栏" } },
        { type: "info", id: "note", label: { en: "Note", zh: "说明" }, value: { en: "Drag to reorder; changes apply to new sessions.", zh: "拖动排序；更改对新会话生效。" } },
        { type: "action", id: "edit", title: { en: "Edit layout", zh: "编辑布局" }, action: { type: "submit" } },
      ],
    }],
    "termux-api": [],
    mirror: [{
      id: "main", title: { en: "Mirror Switch", zh: "镜像切换" },
      components: [
        { type: "heading", id: "h1", text: { en: "Mirrors", zh: "镜像站" } },
        { type: "info", id: "current", label: { en: "Current mirror", zh: "当前镜像" }, value: { en: "TUNA", zh: "清华 TUNA" } },
        { type: "list", id: "mirrors", title: { en: "Available", zh: "可用镜像" } },
        { type: "buttons", id: "actions", buttons: [
          { label: { en: "Test speed", zh: "测速" }, action: { type: "submit" } },
          { label: { en: "Apply best", zh: "应用最快" }, action: { type: "submit" } },
        ]},
      ],
    }],
  };
  return pages[pluginId] ?? [];
}

function normPermissionSafe(template) {
  return { ...template, permission: normPermission(template.permission) };
}

// Plugin page/panel descriptions in the PluginPage component-model wire shape.
// The backend ticket supplies these per contribution; the mock returns the same
// JSON the app's PluginPage parser accepts (see plugins/PluginPage.kt).
function pluginPageFor(pluginId, contributionId) {
  const pages = {
    backup: {
      title: "Backup",
      components: [
        { type: "heading", id: "h1", text: { en: "Backup schedule", zh: "备份计划" } },
        { type: "info", id: "last", label: { en: "Last backup", zh: "上次备份" }, value: { en: "Yesterday, 03:00", zh: "昨天 03:00" } },
        { type: "toggle", id: "daily", label: { en: "Back up daily", zh: "每天备份" }, value: true },
        { type: "toggle", id: "weekly", label: { en: "Also keep weekly copies", zh: "同时保留每周副本" }, value: false },
        { type: "action", id: "run", title: { en: "Back up now", zh: "立即备份" }, action: { type: "run", contribution: "backup-now" } },
      ],
    },
    colors: {
      title: "Terminal colors",
      components: [
        { type: "heading", id: "h1", text: { en: "Color scheme", zh: "配色方案" } },
        { type: "radio", id: "scheme", label: { en: "Scheme", zh: "配色方案" }, options: [
          { value: "dark", label: { en: "Dark", zh: "深色" } },
          { value: "light", label: { en: "Light", zh: "浅色" } },
          { value: "solarized", label: { en: "Solarized", zh: "Solarized" } },
        ], value: "dark" },
        { type: "action", id: "apply", title: { en: "Apply", zh: "应用" }, action: { type: "apply" } },
      ],
    },
    "extra-keys": {
      title: "Extra keys",
      components: [
        { type: "heading", id: "h1", text: { en: "Extra keys row", zh: "扩展按键栏" } },
        { type: "info", id: "note", label: { en: "Note", zh: "说明" }, value: { en: "Drag to reorder; changes apply to new sessions.", zh: "拖动排序；更改对新会话生效。" } },
        { type: "action", id: "edit", title: { en: "Edit layout", zh: "编辑布局" }, action: { type: "run", contribution: "edit-layout" } },
      ],
    },
  };
  return pages[pluginId] ?? null;
}

export const MOCK_LEVELS = LEVELS;
export const mockScenarioNames = ["normal", "readonly", "no_env_perm", "no_session_perm", "unpaired", "no_storage"];
