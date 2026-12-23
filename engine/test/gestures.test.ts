import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  disableIsolation,
  enableIsolation,
  isIsolationActive,
} from '../src/gestures.js';

function touchEvent(type: string, x: number, y: number): Event {
  const event = new Event(type, { bubbles: true, cancelable: true });
  Object.defineProperty(event, 'touches', {
    value: [{ clientX: x, clientY: y }],
  });
  return event;
}

describe('isolated player gestures', () => {
  afterEach(() => {
    disableIsolation();
    vi.clearAllTimers();
    vi.useRealTimers();
  });

  it('blocks vertical swipes without navigating on its own', () => {
    vi.useFakeTimers();
    const onAdvance = vi.fn();
    enableIsolation({ onAdvance, threshold: 24 });

    document.dispatchEvent(touchEvent('touchstart', 100, 100));
    const move = touchEvent('touchmove', 102, 150);
    document.dispatchEvent(move);

    expect(move.defaultPrevented).toBe(true);
    expect(onAdvance).toHaveBeenCalledTimes(1);
  });

  it('allows horizontal movement for video scrubbing', () => {
    const onAdvance = vi.fn();
    enableIsolation({ onAdvance, threshold: 24 });

    document.dispatchEvent(touchEvent('touchstart', 100, 100));
    const move = touchEvent('touchmove', 150, 102);
    document.dispatchEvent(move);

    expect(move.defaultPrevented).toBe(false);
    expect(onAdvance).not.toHaveBeenCalled();
  });

  it('does not block small touch movements', () => {
    const onAdvance = vi.fn();
    enableIsolation({ onAdvance, threshold: 24 });

    document.dispatchEvent(touchEvent('touchstart', 100, 100));
    const move = touchEvent('touchmove', 105, 110);
    document.dispatchEvent(move);

    expect(move.defaultPrevented).toBe(false);
    expect(onAdvance).not.toHaveBeenCalled();
  });

  it('keeps the space key available for video controls', () => {
    const onAdvance = vi.fn();
    enableIsolation({ onAdvance });

    const space = new KeyboardEvent('keydown', {
      key: ' ',
      bubbles: true,
      cancelable: true,
    });
    document.dispatchEvent(space);

    expect(space.defaultPrevented).toBe(false);
    expect(onAdvance).not.toHaveBeenCalled();
  });

  it('blocks keyboard navigation keys', () => {
    vi.useFakeTimers();
    const onAdvance = vi.fn();
    enableIsolation({ onAdvance });

    const arrow = new KeyboardEvent('keydown', {
      key: 'ArrowDown',
      bubbles: true,
      cancelable: true,
    });
    document.dispatchEvent(arrow);

    expect(arrow.defaultPrevented).toBe(true);
    expect(onAdvance).toHaveBeenCalledTimes(1);
  });

  it('cleans up isolation when disabled', () => {
    enableIsolation({ onAdvance: vi.fn() });

    expect(isIsolationActive()).toBe(true);
    expect(document.querySelector('style[data-noscroll="isolation"]')).not.toBeNull();

    disableIsolation();

    expect(isIsolationActive()).toBe(false);
    expect(document.querySelector('style[data-noscroll="isolation"]')).toBeNull();
  });
});
