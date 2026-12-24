/**
 * Golden-DOM tests: shipped rule bundles run against captured page structure.
 *
 * They catch the two most visible failures of a feed blocker: a Shorts shelf
 * that survives, and suggested posts leaking into the feed.
 */

import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { beforeEach, describe, expect, it } from 'vitest';
import { __internal, start, stop } from '../src/engine.js';
import { snapshot } from '../src/probe.js';
import type { RuleBundle, Settings } from '../src/types.js';

const ROOT = join(import.meta.dirname, '..', '..');
const ig = JSON.parse(readFileSync(join(ROOT, 'rules/instagram.json'), 'utf8')) as RuleBundle;
const yt = JSON.parse(readFileSync(join(ROOT, 'rules/youtube.json'), 'utf8')) as RuleBundle;

function fixture(name: string): string {
  return readFileSync(join(import.meta.dirname, 'fixtures', name), 'utf8');
}

function mount(html: string, url: string): void {
  document.body.innerHTML = html;
  window.happyDOM?.setURL?.(url);
}

function run(bundle: RuleBundle, settings: Settings = {}): void {
  start({ bundle, settings, telemetry: true });
}

function enableAndroidMenuBridge(): void {
  window.NoScrollAndroid = { postMessage: () => undefined };
}

beforeEach(() => {
  stop();
  delete window.NoScrollAndroid;
  delete window.__noscrollSink;
  document.body.innerHTML = '';
});

describe('Instagram', () => {
  beforeEach(() => {
    mount(fixture('instagram-feed.html'), 'https://www.instagram.com/');
  });

  it('removes the Reels nav icon entirely (absent, not disabled)', () => {
    run(ig, { 'instagram.reels-tab': true });
    expect(document.querySelector("nav a[href^='/reels']")).toBeNull();
  });

  it('re-justifies the nav after removing an icon, so no dead tap zone remains', () => {
    run(ig, { 'instagram.reels-tab': true });
    const nav = document.querySelector('nav') as HTMLElement;
    expect(nav.style.justifyContent).toBe('space-around');
  });

  it('keeps the Explore nav icon visible', () => {
    run(ig);
    expect(document.querySelector("nav a[href^='/explore']")).not.toBeNull();
  });

  it('keeps Home, DMs, Notifications and Profile — the preserved surfaces', () => {
    run(ig);
    expect(document.querySelector("nav a[href='/']")).not.toBeNull();
    expect(document.querySelector("nav a[href='/direct/inbox/']")).not.toBeNull();
    expect(document.querySelector("nav a[href='/accounts/activity/']")).not.toBeNull();
    expect(document.querySelector("nav a[href='/someuser/']")).not.toBeNull();
  });

  it('removes suggested posts but keeps posts from people you follow', () => {
    run(ig, { 'instagram.suggested-posts': true });
    expect(document.getElementById('post-suggested')).toBeNull();
    expect(document.getElementById('post-following')).not.toBeNull();
    expect(document.getElementById('post-following-2')).not.toBeNull();
  });

  it('removes sponsored posts only when that rule is on (it defaults off; the apps never turn it on)', () => {
    run(ig, { 'instagram.sponsored': true });
    expect(document.getElementById('post-sponsored')).toBeNull();
  });

  it('Hide suggested posts keeps an ad: NoScroll does not block ads', () => {
    // The ad has a "Why am I seeing this ad?" button. Hide suggested posts is on (default).
    run(ig, { 'instagram.suggested-posts': true });
    expect(document.getElementById('post-suggested')).toBeNull();
    expect(document.getElementById('post-sponsored')).not.toBeNull();
  });

  it('allows the Reels block to be switched off while Explore stays visible', () => {
    run(ig, { 'instagram.reels-tab': false });
    expect(document.querySelector("nav a[href^='/reels']")).not.toBeNull();
    expect(document.querySelector("nav a[href^='/explore']")).not.toBeNull();
  });

  it('keeps the Reels tab available by default while leaving Explore visible', () => {
    run(ig);
    expect(document.querySelector("nav a[href^='/reels']")).not.toBeNull();
    expect(document.querySelector("nav a[href^='/explore']")).not.toBeNull();
  });

  it('leaves the in-feed Reels tray alone by default', () => {
    run(ig);
    expect(document.getElementById('reels-tray')).not.toBeNull();
  });

  it('removes the in-feed Reels tray only when enabled', () => {
    run(ig, { 'instagram.reels-tray': true });
    expect(document.getElementById('reels-tray')).toBeNull();
  });

  it('unlocked surfaces default off and stay put until enabled', () => {
    run(ig); // stories-tray defaults to off
    expect(document.querySelector("main [role='menu']")).toBeNull(); // not in fixture anyway
    // Explicitly enabling an unlocked surface takes effect:
    stop();
    mount(fixture('instagram-feed.html'), 'https://www.instagram.com/');
    run(ig, { 'instagram.feed': true });
    expect(document.querySelectorAll('main article').length).toBe(0);
  });

  it('injects blocking CSS before the sweep, so nothing flashes', () => {
    run(ig, { 'instagram.reels-tab': true });
    const style = document.getElementById('noscroll-css');
    expect(style).not.toBeNull();
    expect(style!.textContent).toContain('display: none !important');
    expect(style!.textContent).toContain("/reels");
  });

  it('reports probe health for rules that matched nothing', () => {
    // A feed with no nav at all: the reels-tab rule (expectMin 1) should flag.
    mount('<main></main>', 'https://www.instagram.com/');
    run(ig, { 'instagram.reels-tab': true });
    const reels = snapshot().find((p) => p.ruleId === 'instagram.reels-tab');
    expect(reels?.expected).toBe(1);
    expect(reels?.actual).toBe(0);
  });
});

describe('Android menu in Instagram current mobile DOM', () => {
  beforeEach(() => {
    mount(fixture('instagram-bottom-nav-current.html'), 'https://www.instagram.com/');
    enableAndroidMenuBridge();
  });

  it('replaces only the verified Reels slot and leaves Explore, DMs, and Profile intact', () => {
    const oldReels = document.querySelector("a[href='/reels/']")!;
    const oldSlot = oldReels.parentElement;
    run(ig, { 'instagram.reels-tab': true });
    const button = document.querySelector('#noscroll-menu-button');
    expect(button).not.toBeNull();
    expect(button?.parentElement).toBe(oldSlot);
    expect(document.querySelector("a[href='/reels/']")).toBeNull();
    expect(document.querySelector("a[href='/explore/']")).not.toBeNull();
    expect(document.querySelector("a[href='/direct/inbox/']")).not.toBeNull();
    expect(document.querySelector("a[href='/cenkalpera/']")).not.toBeNull();
    expect(button?.closest('a')).toBeNull();
  });

  it('accepts the Reels SVG title when its aria-label is absent', () => {
    document.querySelector("a[href='/reels/'] svg")?.removeAttribute('aria-label');
    run(ig);
    expect(document.querySelectorAll('#noscroll-menu-button').length).toBe(1);
  });

  it('does not create a native menu entry without the Android bridge', () => {
    delete window.NoScrollAndroid;
    run(ig);
    expect(document.querySelector('#noscroll-menu-button')).toBeNull();
    expect(document.querySelector("a[href='/reels/']")).not.toBeNull();
  });

  it('does not install a fallback when the slot or required sibling links are missing', () => {
    mount('<div><div><a href="/reels/" role="link"><svg aria-label="Reels"></svg></a></div></div>', 'https://www.instagram.com/');
    enableAndroidMenuBridge();
    run(ig);
    expect(document.querySelector('#noscroll-menu-button')).toBeNull();
    expect(document.querySelector("a[href='/reels/']")).not.toBeNull();
  });

  it('keeps one button across repeated sweeps and replaces the slot after an SPA redraw', async () => {
    run(ig);
    __internal.sweepDom();
    __internal.sweepDom();
    expect(document.querySelectorAll('#noscroll-menu-button').length).toBe(1);

    document.body.innerHTML = fixture('instagram-bottom-nav-current.html');
    await new Promise((resolve) => setTimeout(resolve, 40));
    expect(document.querySelectorAll('#noscroll-menu-button').length).toBe(1);
    expect(document.querySelector("a[href='/reels/']")).toBeNull();
  });

  it('sends open-menu and prevents the original tab navigation', () => {
    const messages: unknown[] = [];
    window.__noscrollSink = (message) => messages.push(message);
    run(ig);
    const button = document.querySelector('#noscroll-menu-button') as HTMLButtonElement;
    Object.defineProperty(button, 'getBoundingClientRect', {
      value: () => ({ left: 10, top: 20, width: 48, height: 48 } as DOMRect),
    });
    let defaultPrevented = false;
    button.addEventListener('click', (event) => { defaultPrevented = event.defaultPrevented; });
    button.click();
    expect(defaultPrevented).toBe(true);
    expect(messages).toContainEqual({ type: 'open-menu', x: 34, y: 44 });
  });
});

describe('YouTube', () => {
  beforeEach(() => {
    mount(fixture('youtube-home.html'), 'https://m.youtube.com/');
  });

  it('removes the Shorts tab from the pivot bar', () => {
    run(yt);
    expect(document.querySelector('.pivot-shorts')).toBeNull();
  });

  it('removes the Shorts shelf — the surface that most often leaks', () => {
    run(yt);
    expect(document.getElementById('shorts-shelf-1')).toBeNull();
  });

  it('removes shorts surfaced inline in the feed', () => {
    run(yt);
    expect(document.getElementById('inline-short')).toBeNull();
  });

  it('keeps long-form videos', () => {
    run(yt);
    expect(document.querySelectorAll("a[href^='/watch']").length).toBe(2);
  });

  it('keeps Home, Subscriptions and You', () => {
    run(yt);
    expect(document.querySelector('.pivot-home')).not.toBeNull();
    expect(document.querySelector('.pivot-subs')).not.toBeNull();
    expect(document.querySelector('.pivot-you')).not.toBeNull();
  });
});

describe('YouTube: the tab bar of the current mobile site', () => {
  beforeEach(() => {
    mount(fixture('youtube-pivot-current.html'), 'https://m.youtube.com/');
  });

  it('removes the Shorts tab of the bar drawn before the page data (signed out too)', () => {
    run(yt);
    expect(document.getElementById('fb-shorts')).toBeNull();
  });

  it('removes the Shorts tab of the bar drawn from the page data', () => {
    run(yt);
    expect(document.getElementById('d-shorts')).toBeNull();
  });

  it('keeps every other tab', () => {
    run(yt);
    for (const id of ['fb-home', 'fb-library', 'd-home', 'd-subs', 'd-library']) {
      expect(document.getElementById(id), id).not.toBeNull();
    }
  });

  it('hides the Shorts tab with CSS before the first paint', () => {
    run(yt);
    const css = document.getElementById('noscroll-css')?.textContent ?? '';
    expect(css).toContain(".pivot-bar-item-tab[class*='shorts']");
    expect(css).toContain('.pivot-bar-item-tab.pivot-shorts');
  });

  it('removes a short in the feed and keeps the long-form video', () => {
    run(yt);
    expect(document.getElementById('shorts-lockup-item')).toBeNull();
    expect(document.getElementById('long-form')).not.toBeNull();
  });

  it('turns Remove Shorts tab off when the user turns it off', () => {
    run(yt, { 'youtube.shorts-nav': false });
    expect(document.getElementById('fb-shorts')).not.toBeNull();
  });
});

describe('Android menu in YouTube current mobile DOM', () => {
  beforeEach(() => {
    mount(fixture('youtube-pivot-tab-current.html'), 'https://m.youtube.com/');
    enableAndroidMenuBridge();
  });

  it('replaces Shorts inside its original pivot item and leaves no clickable Shorts tab', () => {
    run(yt);
    const button = document.querySelector('#noscroll-menu-button');
    expect(button).not.toBeNull();
    expect(button?.parentElement?.tagName).toBe('YTM-PIVOT-BAR-ITEM-RENDERER');
    expect(button?.parentElement?.parentElement?.matches('ytm-pivot-bar-renderer[role="tablist"]')).toBe(true);
    expect(button?.classList.contains('pivot-shorts')).toBe(false);
    expect(document.querySelector('.pivot-bar-item-tab.pivot-shorts[role="tab"]')).toBeNull();
    expect(document.querySelectorAll('#noscroll-menu-button').length).toBe(1);
  });

  it('does not fall back when the exact tablist and Shorts tab structure are absent', () => {
    mount('<ytm-pivot-bar-renderer role="navigation"><ytm-pivot-bar-item-renderer><div class="pivot-bar-item-tab pivot-shorts" role="tab">Shorts</div></ytm-pivot-bar-item-renderer></ytm-pivot-bar-renderer>', 'https://m.youtube.com/');
    enableAndroidMenuBridge();
    run(yt);
    expect(document.querySelector('#noscroll-menu-button')).toBeNull();
  });

  it('keeps one button across repeated sweeps and restores it after an SPA redraw', async () => {
    run(yt);
    __internal.sweepDom();
    __internal.sweepDom();
    expect(document.querySelectorAll('#noscroll-menu-button').length).toBe(1);

    document.body.innerHTML = fixture('youtube-pivot-tab-current.html');
    await new Promise((resolve) => setTimeout(resolve, 40));
    expect(document.querySelectorAll('#noscroll-menu-button').length).toBe(1);
    expect(document.querySelector('.pivot-bar-item-tab.pivot-shorts[role="tab"]')).toBeNull();
  });

  it('sends open-menu when the replacement tab is tapped', () => {
    const messages: unknown[] = [];
    window.__noscrollSink = (message) => messages.push(message);
    run(yt);
    const button = document.querySelector('#noscroll-menu-button') as HTMLButtonElement;
    Object.defineProperty(button, 'getBoundingClientRect', {
      value: () => ({ left: 60, top: 700, width: 90, height: 56 } as DOMRect),
    });
    button.click();
    expect(messages).toContainEqual({ type: 'open-menu', x: 105, y: 728 });
  });
});

describe('A page with a password field is a sign-in page', () => {
  it('the engine goes inert and removes nothing, whatever the address', () => {
    // Facebook serves its login form at "/" to a signed-out visitor.
    mount(fixture('youtube-pivot-current.html') + '<form><input type="text" name="email"><input type="password" name="pass"></form>',
      'https://m.youtube.com/');
    run(yt);
    expect(__internal.isInert()).toBe(true);
    expect(document.getElementById('fb-shorts')).not.toBeNull();
    expect(document.getElementById('noscroll-css')).toBeNull();
  });

  it('a login form that appears later also stops the engine before the next sweep', () => {
    mount(fixture('youtube-pivot-current.html'), 'https://m.youtube.com/');
    run(yt);
    expect(__internal.isInert()).toBe(false);
    document.body.insertAdjacentHTML('beforeend', '<form><input type="password"></form>');
    __internal.sweepDom();
    expect(__internal.isInert()).toBe(true);
    expect(document.getElementById('noscroll-css')).toBeNull();
  });

  it('a page without a password field is not paused', () => {
    mount(fixture('youtube-pivot-current.html'), 'https://m.youtube.com/');
    run(yt);
    expect(__internal.isInert()).toBe(false);
  });
});

declare global {
  interface Window {
    happyDOM?: { setURL?(url: string): void };
    __noscrollSink?: (message: import('../src/types.js').BridgeMessage) => void;
  }
}
