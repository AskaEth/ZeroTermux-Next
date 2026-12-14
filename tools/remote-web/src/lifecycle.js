// Page-leave cleanup registry. Pages that hold sockets, terminals or timers
// register a disposer here; app.js runs them before rendering the next page so
// a terminal never keeps streaming after the user navigates away.

const cleanups = new Set();

export function onPageLeave(dispose) {
  cleanups.add(dispose);
  return () => cleanups.delete(dispose);
}

export function runPageCleanups() {
  for (const dispose of [...cleanups]) {
    cleanups.delete(dispose);
    try {
      dispose();
    } catch (error) {
      console.error("page cleanup failed", error);
    }
  }
}
