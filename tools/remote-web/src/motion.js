// Motion helpers. Every state change that moves runs through one view transition at a
// time; its kind (data-vt on <html>) picks the choreography in app.css. Under
// prefers-reduced-motion, or where the browser has no view transitions, the change
// simply happens.

const root = document.documentElement;

export function calm() {
  return root.dataset.motion === "off" || matchMedia("(prefers-reduced-motion: reduce)").matches;
}

/**
 * Runs `update` (which may return a promise) inside a view transition of `kind`.
 * Returns the transition, or null when the change ran without one.
 */
export function transition(kind, update) {
  if (!document.startViewTransition || calm()) {
    update();
    return null;
  }
  root.dataset.vt = kind;
  const t = document.startViewTransition(update);
  t.finished.finally(() => {
    if (root.dataset.vt === kind) delete root.dataset.vt;
  });
  return t;
}

/** Names an element for the next transition; an empty name clears it. */
export function named(element, name) {
  if (element) element.style.viewTransitionName = name;
}

/** Resolves after `ms`, so a slow page load never holds a transition frozen for long. */
export function within(promise, ms) {
  return Promise.race([promise, new Promise((resolve) => setTimeout(resolve, ms))]);
}
