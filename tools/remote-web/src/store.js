// Shared app state: the chosen backend, paired-browser identity, domain
// invalidation from server pushes, and the 30 s clock tick the phone's
// rememberNow mirrors.

import { onNowTick, startNowTicker } from "./i18n.js";

export const store = {
  backend: null,
  paired: false,
  browser: null, // PairedBrowser record when the pairing response carries it
  /** domains → Set<callback>; "all" fans out to every domain. */
  listeners: new Map(),
};

export function onInvalidate(domains, callback) {
  for (const domain of Array.isArray(domains) ? domains : [domains]) {
    if (!store.listeners.has(domain)) store.listeners.set(domain, new Set());
    store.listeners.get(domain).add(callback);
  }
  const off = () => {
    for (const domain of Array.isArray(domains) ? domains : [domains]) {
      store.listeners.get(domain)?.delete(callback);
    }
  };
  return off;
}

export function invalidate(...domains) {
  const flat = domains.flat();
  const targets = new Set(flat.includes("all") ? ["all", ...store.listeners.keys()] : flat);
  for (const domain of targets) {
    for (const cb of store.listeners.get(domain) ?? []) {
      try {
        cb(domain);
      } catch (_) {
        // A page's refresh must never take the others down.
      }
    }
  }
}

export function wirePush(backend) {
  return backend.subscribeDomains((domains) => invalidate(domains));
}

export function initClock() {
  startNowTicker();
}

export { onNowTick };
