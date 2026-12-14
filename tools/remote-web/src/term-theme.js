// Terminal color resolution, a web port of terminal/BuiltInSchemes.kt: the
// default dark palette is the emulator's own, the rest are the builtin extras,
// plugin-contributed schemes (via pluginContributions().colorSchemes) and the
// person's custom colors — all stored web-locally in theme.js.

import { appearance } from "./theme.js";

const toHex = (argb) => {
  const n = Number(argb) >>> 0;
  return `#${((n >> 16) & 0xff).toString(16).padStart(2, "0")}${((n >> 8) & 0xff).toString(16).padStart(2, "0")}${(n & 0xff).toString(16).padStart(2, "0")}`;
};
const hex = (s) => {
  const m = /^#?([0-9a-f]{6})$/i.exec(String(s ?? "").trim());
  return m ? `#${m[1].toLowerCase()}` : null;
};

const DARK_ANSI = [
  0x1d1f26, 0xcc6666, 0x7fd493, 0xe6c07b, 0x8ab4f8, 0xb4a5ff, 0x56b6c2, 0xe4e4ea,
  0x9a9aa6, 0xf2889b, 0xa9dc76, 0xe5c07b, 0x7aa2f7, 0xbb9af7, 0x7dcfff, 0xffffff,
].map(toHex);

export const BUILTIN_SCHEMES = {
  dark: {
    name: "Default dark",
    colors: {
      foreground: "#e4e4ea", background: "#15161b", cursor: "#e4e4ea",
      selectionBackground: "#3a3d47", ansi: DARK_ANSI,
    },
  },
  "builtin/light": {
    name: "Light",
    colors: {
      foreground: "#1f2328", background: "#fafafa", cursor: "#1f2328",
      selectionBackground: "#b6c2cf", ansi: [
        "#24292f", "#cf222e", "#116329", "#7d4e00", "#0969da", "#8250df", "#1b7c83", "#6e7781",
        "#57606a", "#a40e26", "#1a7f37", "#633c01", "#218bff", "#a475f9", "#3192aa", "#8c959f",
      ],
    },
  },
  "builtin/solarized-dark": {
    name: "Solarized Dark",
    colors: {
      foreground: "#839496", background: "#002b36", cursor: "#93a1a1",
      selectionBackground: "#073642", ansi: [
        "#073642", "#dc322f", "#859900", "#b58900", "#268bd2", "#d33682", "#2aa198", "#eee8d5",
        "#002b36", "#cb4b16", "#586e75", "#657b83", "#839496", "#6c71c4", "#93a1a1", "#fdf6e3",
      ],
    },
  },
  "builtin/solarized-light": {
    name: "Solarized Light",
    colors: {
      foreground: "#657b83", background: "#fdf6e3", cursor: "#586e75",
      selectionBackground: "#eee8d5", ansi: [
        "#073642", "#dc322f", "#859900", "#b58900", "#268bd2", "#d33682", "#2aa198", "#eee8d5",
        "#002b36", "#cb4b16", "#586e75", "#657b83", "#839496", "#6c71c4", "#93a1a1", "#fdf6e3",
      ],
    },
  },
  "builtin/nord": {
    name: "Nord",
    colors: {
      foreground: "#d8dee9", background: "#2e3440", cursor: "#d8dee9",
      selectionBackground: "#4c566a", ansi: [
        "#3b4252", "#bf616a", "#a3be8c", "#ebcb8b", "#81a1c1", "#b48ead", "#88c0d0", "#e5e9f0",
        "#4c566a", "#bf616a", "#a3be8c", "#ebcb8b", "#81a1c1", "#b48ead", "#8fbcbb", "#eceff4",
      ],
    },
  },
  "builtin/dracula": {
    name: "Dracula",
    colors: {
      foreground: "#f8f8f2", background: "#282a36", cursor: "#f8f8f2",
      selectionBackground: "#44475a", ansi: [
        "#21222c", "#ff5555", "#50fa7b", "#f1fa8c", "#bd93f9", "#ff79c6", "#8be9fd", "#f8f8f2",
        "#6272a4", "#ff6e6e", "#69ff94", "#ffffa5", "#d6acff", "#ff92df", "#a4ffff", "#ffffff",
      ],
    },
  },
  "builtin/one-dark": {
    name: "One Dark",
    colors: {
      foreground: "#abb2bf", background: "#282c34", cursor: "#528bff",
      selectionBackground: "#3e4451", ansi: [
        "#282c34", "#e06c75", "#98c379", "#e5c07b", "#61afef", "#c678dd", "#56b6c2", "#abb2bf",
        "#5c6370", "#e06c75", "#98c379", "#e5c07b", "#61afef", "#c678dd", "#56b6c2", "#ffffff",
      ],
    },
  },
};

export const BUILTIN_SCHEME_KEYS = Object.keys(BUILTIN_SCHEMES);
export const CUSTOM_SCHEME_KEY = "builtin/custom";

/** The scheme entries the appearance page lists: builtin first, then plugins. */
export function schemeEntries(pluginSchemes = []) {
  const out = BUILTIN_SCHEME_KEYS.map((key) => ({
    key, name: BUILTIN_SCHEMES[key].name, builtin: true, plugin: null,
  }));
  for (const scheme of pluginSchemes ?? []) {
    out.push({ key: scheme.key, name: scheme.name, builtin: false, plugin: scheme.pluginId ?? null });
  }
  out.push({ key: CUSTOM_SCHEME_KEY, name: "Custom", builtin: true, plugin: null });
  return out;
}

function customColors() {
  const custom = appearance().terminalCustom;
  if (!custom?.foreground || !custom?.background) return null;
  const ansi = (custom.ansi ?? []).map(hex);
  if (ansi.length !== 16 || ansi.some((c) => !c)) return null;
  return {
    foreground: hex(custom.foreground), background: hex(custom.background),
    cursor: hex(custom.cursor) ?? hex(custom.foreground),
    selectionBackground: hex(custom.selectionBackground) ?? "#3a3d47",
    ansi,
  };
}

/**
 * resolve(): selection key → {foreground,background,cursor,selectionBackground,
 * ansi:[16]}. Unknown plugin keys fall back to the dark default, like the phone.
 */
export function resolveColors(selection, pluginSchemes = []) {
  if (selection === CUSTOM_SCHEME_KEY) return customColors() ?? BUILTIN_SCHEMES.dark.colors;
  if (BUILTIN_SCHEMES[selection]) return BUILTIN_SCHEMES[selection].colors;
  const plugin = (pluginSchemes ?? []).find((s) => s.key === selection);
  if (plugin?.colors) {
    const c = plugin.colors;
    const ansi = (c.ansi ?? []).map((v) => (typeof v === "number" ? toHex(v) : hex(v)));
    if (ansi.length === 16 && ansi.every(Boolean) && hex(c.foreground) && hex(c.background)) {
      return {
        foreground: hex(c.foreground), background: hex(c.background),
        cursor: hex(c.cursor) ?? hex(c.foreground),
        selectionBackground: hex(c.selectionBackground) ?? "#3a3d47",
        ansi,
      };
    }
  }
  return BUILTIN_SCHEMES.dark.colors;
}

/** ITheme for xterm.js from a resolved palette. */
export function xtermTheme(colors) {
  const [black, red, green, yellow, blue, magenta, cyan, white,
    brightBlack, brightRed, brightGreen, brightYellow, brightBlue, brightMagenta, brightCyan, brightWhite] = colors.ansi;
  return {
    foreground: colors.foreground,
    background: colors.background,
    cursor: colors.cursor,
    cursorAccent: colors.background,
    selectionBackground: colors.selectionBackground,
    black, red, green, yellow, blue, magenta, cyan, white,
    brightBlack, brightRed, brightGreen, brightYellow, brightBlue, brightMagenta, brightCyan, brightWhite,
  };
}
