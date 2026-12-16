// Web-local appearance: mode, accent color, terminal scheme and terminal font
// size live in the browser (localStorage), not on the phone — the design doc
// keeps the app's own appearance settings phone-side.

const STORAGE_KEY = "zt-web-appearance";

const DEFAULTS = {
  mode: "system", // system | light | dark
  color: "blue", // blue | green | terracotta
  terminalScheme: "dark", // builtin key or plugin scheme key or "builtin/custom"
  terminalCustom: null, // {foreground,background,cursor,selectionBackground,ansi:[16]}
  fontSize: 14, // px
  fontFamily: "",
  cursorBlink: true,
  scrollback: 1000,
  keyLayout: "builtin", // "builtin" or a plugin keyLayout key
  motionScale: 1, // 0..1 like the phone's MotionScale steps
};

let state = { ...DEFAULTS };
const listeners = new Set();

function load() {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (raw) state = { ...DEFAULTS, ...JSON.parse(raw) };
  } catch (_) {
    state = { ...DEFAULTS };
  }
}

function persist() {
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(state));
  } catch (_) {
    // Storage may be unavailable (private mode); the theme still applies in-memory.
  }
}

function systemDark() {
  return window.matchMedia?.("(prefers-color-scheme: dark)").matches ?? false;
}

/**
 * The three appearance modes in the order the phone lists them, with their label and icon. The
 * top bar's menu and the settings page both read this one table, so they never disagree.
 */
export const APPEARANCE_MODES = [
  { mode: "system", label: "system_theme", icon: "ic_theme_system" },
  { mode: "light", label: "light_theme", icon: "ic_theme_light" },
  { mode: "dark", label: "dark_theme", icon: "ic_theme_dark" },
];

export function resolvedMode() {
  if (state.mode === "system") return systemDark() ? "dark" : "light";
  return state.mode;
}

export function appearance() {
  return { ...state };
}

export function setAppearance(patch) {
  state = { ...state, ...patch };
  persist();
  apply();
  for (const cb of listeners) cb(state);
}

export function onAppearanceChange(cb) {
  listeners.add(cb);
  return () => listeners.delete(cb);
}

export function apply() {
  const root = document.documentElement;
  root.dataset.theme = resolvedMode();
  root.dataset.color = state.color;
  root.dataset.termScheme = state.terminalScheme;
  root.style.setProperty("--zt-term-font-size", `${state.fontSize}px`);
}

export function initTheme() {
  load();
  apply();
  window.matchMedia?.("(prefers-color-scheme: dark)").addEventListener?.("change", () => {
    if (state.mode === "system") apply();
  });
}
