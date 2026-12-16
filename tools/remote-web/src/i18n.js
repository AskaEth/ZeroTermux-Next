// Runtime i18n for the remote web pages. Language packs are generated from
// app/src/main/res/values*/strings.xml by export_i18n.py and loaded lazily, so
// only English plus the browser's language ship in the initial bundle path.

import GLOSSARY from "./i18n-data/glossary.js";

const PACK_LOADERS = {
  en: () => import("./i18n-data/en.js"),
  zh: () => import("./i18n-data/zh.js"),
  fr: () => import("./i18n-data/fr.js"),
  id: () => import("./i18n-data/id.js"),
  ja: () => import("./i18n-data/ja.js"),
  ko: () => import("./i18n-data/ko.js"),
};

// Web language -> BCP-47 tag used for Intl formatting and <html lang>.
const INTL_TAGS = { en: "en", zh: "zh-CN", fr: "fr", id: "id", ja: "ja", ko: "ko" };

let lang = "en";
let pack = {};
let enPack = {};
let pluralRules = null;
let intlTag = "en";
let nowTickers = new Set();

function detectLanguage() {
  const tags = navigator.languages?.length ? navigator.languages : [navigator.language || "en"];
  for (const tag of tags) {
    const base = tag.toLowerCase().split("-")[0];
    if (base === "zh") return "zh";
    if (PACK_LOADERS[base]) return base;
  }
  return "en";
}

export async function initI18n() {
  lang = detectLanguage();
  intlTag = INTL_TAGS[lang];
  pluralRules = new Intl.PluralRules(intlTag);
  const [en, localized] = await Promise.all([PACK_LOADERS.en(), PACK_LOADERS[lang]()]);
  enPack = en.default;
  pack = lang === "en" ? enPack : localized.default;
  document.documentElement.lang = intlTag;
}

export function currentLanguage() {
  return lang;
}

export function intlLocale() {
  return intlTag;
}

function normalizeArgs(args) {
  if (args === undefined) return [];
  if (args.length === 1 && Array.isArray(args[0])) return args[0];
  return args;
}

function interpolate(text, args) {
  return text.replace(/\{(\d+)\}/g, (_, n) => {
    const value = args[Number(n) - 1];
    if (value === undefined || value === null) return "";
    return typeof value === "string" ? `${ARGUMENT_START}${value}${ARGUMENT_END}` : String(value);
  });
}

/*
 * The phone's stringResource() in common/TextWrapping.kt, step for step. Chinese templates put a
 * space around an inserted value, as Chinese does next to Latin letters; when the value is itself
 * Chinese that space sits between two Han characters and goes. Inserted text is marked while the
 * template is filled, the only place both sides of the boundary are known.
 */
const ARGUMENT_START = "\ue000";
const ARGUMENT_END = "\ue001";
const SPACE_BEFORE_HAN_ARGUMENT = /(\p{Script=Han}) \ue000(?=\p{Script=Han})/gu;
const SPACE_AFTER_HAN_ARGUMENT = /(?<=\p{Script=Han})\ue001 (\p{Script=Han})/gu;

function joinHanArguments(text) {
  return text.replace(SPACE_BEFORE_HAN_ARGUMENT, "$1\ue000")
    .replace(SPACE_AFTER_HAN_ARGUMENT, "\ue001$1")
    .replaceAll(ARGUMENT_START, "")
    .replaceAll(ARGUMENT_END, "");
}

/*
 * Browsers break Chinese between any two characters, which splits words such as "插件" across
 * lines. Each multi-character word found by the browser's own word segmenter gets a word joiner
 * between its characters, and the phone's glossary keeps product terms whole that the segmenter
 * would split. Results are cached: the set of distinct strings on screen stays small.
 */
const HAN = /\p{Script=Han}/u;
const HAN_WORD_JOINER = "\u2060";
let wordSegmenter = null;
const segmented = new Map();
const glossaryPatterns = GLOSSARY.map((term) => [
  new RegExp([...term].map((c) => c.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")).join(`${HAN_WORD_JOINER}?`), "g"),
  [...term].join(HAN_WORD_JOINER),
]);

function keepWordsTogether(text) {
  if (!HAN.test(text)) return text;
  const cached = segmented.get(text);
  if (cached !== undefined) return cached;
  wordSegmenter ??= new Intl.Segmenter("zh", { granularity: "word" });
  let joined = "";
  let previous = "";
  for (const { segment } of wordSegmenter.segment(text)) {
    // A one-character word ("用", "在") never ends a line alone: it stays with the Chinese word
    // after it, so "用插件" is not split into "用" and "插件".
    if (previous.length === 1 && HAN.test(previous) && HAN.test(segment[0])) joined += HAN_WORD_JOINER;
    joined += segment.length > 1 && HAN.test(segment) ? [...segment].join(HAN_WORD_JOINER) : segment;
    previous = segment;
  }
  for (const [pattern, whole] of glossaryPatterns) joined = joined.replace(pattern, whole);
  if (segmented.size > 2048) segmented.clear();
  segmented.set(text, joined);
  return joined;
}

function wrapText(text) {
  return keepWordsTogether(joinHanArguments(text));
}

function pluralCategory(count) {
  try {
    return pluralRules.select(count);
  } catch (_) {
    return "other";
  }
}

function lookupPlural(entry, count) {
  const wanted = pluralCategory(count);
  const pick = (table) => table?.[wanted] ?? table?.other ?? table?.one;
  const localized = pick(entry);
  if (localized !== undefined) return localized;
  return null;
}

/** t("key", ...args) — plain string; positional {n} placeholders filled from args. */
export function t(key, ...args) {
  let value = pack[key];
  if (value === undefined) value = enPack[key];
  if (value === undefined) return key;
  const list = normalizeArgs(args);
  if (typeof value === "object" && value !== null) {
    // A plural reached through t(): pick by vars.count-style last arg or 0.
    const count = Number(list.find((v) => typeof v === "number") ?? 0);
    value = lookupPlural(value, count) ?? key;
    if (typeof value !== "string") return key;
  }
  return wrapText(interpolate(value, list));
}

/** tp("key", count, ...args) — plural; count picks the quantity form. */
export function tp(key, count, ...args) {
  let entry = pack[key];
  if (entry === undefined) entry = enPack[key];
  if (entry === undefined) return key;
  let text = null;
  if (typeof entry === "object" && entry !== null) {
    text = lookupPlural(entry, count);
    if (text === null && entry !== enPack[key]) {
      text = lookupPlural(enPack[key], count);
    }
  } else {
    text = entry;
  }
  if (text === null || text === undefined) return key;
  return wrapText(interpolate(text, normalizeArgs(args)));
}

/** Epoch millis → localized relative time, matching CommonUi.relativeTime. */
const MINUTE = 60_000;
const HOUR = 3_600_000;
const DAY = 86_400_000;

export function relativeTime(time, now = Date.now()) {
  const elapsed = Math.max(0, now - time);
  if (elapsed < MINUTE) return t("just_now");
  if (elapsed < HOUR) {
    const n = Math.floor(elapsed / MINUTE);
    return tp("minutes_ago", n, n);
  }
  if (elapsed < DAY) {
    const n = Math.floor(elapsed / HOUR);
    return tp("hours_ago", n, n);
  }
  const n = Math.floor(elapsed / DAY);
  return tp("days_ago", n, n);
}

/** Duration in minutes/hours, matching CommonUi.durationText. */
export function durationText(millis) {
  const minutes = Math.max(1, Math.floor(millis / MINUTE));
  if (minutes < 60) return tp("duration_minutes", minutes, minutes);
  return tp("duration_hours", Math.floor(minutes / 60), Math.floor(minutes / 60));
}

/**
 * Join short facts with " · ", like CommonUi.facts. Each fact stays whole ("980 MB",
 * "3 个会话"): its own spaces become no-break spaces, so a narrow row wraps only
 * between facts, never inside one.
 */
const FACT_SEPARATOR = " · ";
const NO_BREAK_SPACE = "\u00a0";
const WORD_JOINER = "\u2060";
const BREAKS_BETWEEN_CHARACTERS = /[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}]/u;
/** Up to three words, such as a number with its unit or "3 days ago", stay together. */
const SHORT_FACT_SPACES = 2;

/**
 * Keeps one fact on one line when it fits, the same rule as the phone's keepTogether():
 * Chinese and Japanese may break between any two characters, so a word joiner goes between
 * every character and spaces become no-break spaces; in languages that separate words with
 * spaces a short fact is bound with no-break spaces and a longer one may wrap between words.
 */
export function keepTogether(fact) {
  // Parts that arrive bound (a plural's "1 min") are bound again with the rest; the
  // phone's keepTogether() follows the same rule. A list may still wrap after ", " or "、".
  const chars = [...fact.replaceAll(WORD_JOINER, "")];
  const breakable = (i) => i > 0 && LIST_SEPARATORS.has(chars[i - 1]);
  if (chars.some((c) => BREAKS_BETWEEN_CHARACTERS.test(c))) {
    const breakBefore = (i) => breakable(i) || (chars[i - 1] === " " && breakable(i - 1));
    return chars.map((c, i) => (i > 0 && !breakBefore(i) ? WORD_JOINER : "")
      + (c === " " && !breakable(i) ? NO_BREAK_SPACE : c)).join("");
  }
  const gaps = chars.filter((c, i) => (c === " " || c === NO_BREAK_SPACE) && !breakable(i)).length;
  if (gaps > SHORT_FACT_SPACES) return chars.join("");
  return chars.map((c, i) => (c === " " && !breakable(i) ? NO_BREAK_SPACE : c)).join("");
}

/** After these a list inside a fact may wrap: the comma of ", " and the Chinese and Japanese "、". */
const LIST_SEPARATORS = new Set([",", "，", "、", ";", "；"]);

/** Joins short facts with " · "; a line breaks only between facts, never inside one. */
export function facts(...parts) {
  return parts
    .filter((p) => p !== null && p !== undefined && p !== "")
    .flatMap((p) => String(p).split(FACT_SEPARATOR))
    .map(keepTogether)
    // As on the phone: a full-width closing bracket carries its own space, so no second one.
    .reduce((joined, fact, index, all) =>
      index === 0 ? fact : joined + (all[index - 1].endsWith("）") ? "· " : FACT_SEPARATOR) + fact, "");
}

/** Bytes → "1.8 GB" style, matching the app's storage formatting. */
export function formatBytes(bytes) {
  if (bytes === null || bytes === undefined || Number.isNaN(bytes)) return "";
  const units = ["B", "KB", "MB", "GB", "TB"];
  let value = bytes;
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit += 1;
  }
  const rounded = unit === 0 ? Math.round(value) : Math.round(value * 10) / 10;
  return `${rounded} ${units[unit]}`;
}

/** Re-render callback registry for the 30 s relative-time tick (rememberNow). */
export function onNowTick(callback) {
  nowTickers.add(callback);
  return () => nowTickers.delete(callback);
}

export function startNowTicker() {
  setInterval(() => {
    for (const cb of nowTickers) cb(Date.now());
  }, 30_000);
}
