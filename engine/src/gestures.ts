/**
 * Gesture suppression for the isolated player.
 *
 * A single video can be watched, but navigation to another item is blocked.
 */

export interface IsolateOptions {
  onAdvance: () => void;
  /** px of movement before a touch counts as an advance attempt */
  threshold?: number;
}

const ADVANCE_KEYS = new Set([
  'ArrowDown',
  'ArrowUp',
  'PageDown',
  'PageUp',
  'j',
  'k',
]);

let teardown: Array<() => void> = [];
let active = false;

function stop(e: Event): void {
  e.preventDefault();
  e.stopPropagation();
}

export function isIsolationActive(): boolean {
  return active;
}

export function enableIsolation(opts: IsolateOptions): void {
  if (active) return;
  active = true;

  const threshold = opts.threshold ?? 24;
  let startX = 0;
  let startY = 0;
  let fired = false;

  const fire = () => {
    if (fired) return;
    fired = true;
    setTimeout(() => {
      fired = false;
    }, 800);
    opts.onAdvance();
  };

  const onTouchStart = (e: TouchEvent) => {
    startX = e.touches[0]?.clientX ?? 0;
    startY = e.touches[0]?.clientY ?? 0;
    fired = false;
  };

  const onTouchMove = (e: TouchEvent) => {
    const touch = e.touches[0];
    if (!touch) return;

    const deltaX = Math.abs(touch.clientX - startX);
    const deltaY = Math.abs(touch.clientY - startY);

    // Only intercept deliberate vertical swipes. Horizontal movement remains
    // available for video seeking and other player controls.
    if (deltaY > threshold && deltaY > deltaX) {
      stop(e);
      fire();
    }
  };

  const onWheel = (e: WheelEvent) => {
    if (Math.abs(e.deltaY) <= 4) return;
    stop(e);
    fire();
  };

  const onKey = (e: KeyboardEvent) => {
    if (!ADVANCE_KEYS.has(e.key)) return;
    stop(e);
    fire();
  };

  const add = <K extends keyof DocumentEventMap>(
    type: K,
    fn: (e: DocumentEventMap[K]) => void,
  ) => {
    const wrapped = fn as EventListener;
    document.addEventListener(type, wrapped, { capture: true, passive: false });
    teardown.push(() => document.removeEventListener(type, wrapped, { capture: true }));
  };

  add('touchstart', onTouchStart);
  add('touchmove', onTouchMove);
  add('wheel', onWheel);
  add('keydown', onKey);

  const style = document.createElement('style');
  style.setAttribute('data-noscroll', 'isolation');
  style.textContent = `
    html, body { overflow: hidden !important; overscroll-behavior: none !important; }
    * { scroll-snap-type: none !important; }
  `;
  document.documentElement.appendChild(style);
  teardown.push(() => style.remove());

  const killPrefetch = () => {
    document
      .querySelectorAll('link[rel="prefetch"],link[rel="preload"][as="video"],link[rel="next"]')
      .forEach((n) => n.remove());
  };
  killPrefetch();
  const iv = setInterval(killPrefetch, 1000);
  teardown.push(() => clearInterval(iv));
}

export function disableIsolation(): void {
  if (!active) return;
  active = false;
  for (const fn of teardown) {
    try {
      fn();
    } catch {
      /* teardown must always complete */
    }
  }
  teardown = [];
}
