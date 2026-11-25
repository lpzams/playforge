// The showcase/preview hi-DPI shim (public/hidpi.js): 2D canvases get a bigger backing store behind their logical
// size; a WebGL canvas must be handed back untouched (a 3D game drew into one corner of an enlarged buffer).
import { beforeEach, describe, expect, it } from 'vitest';
import shim from '../public/hidpi.js?raw';

const realWidth = Object.getOwnPropertyDescriptor(HTMLCanvasElement.prototype, 'width')!;

function load(html: string) {
  document.body.innerHTML = html;
  // jsdom has no canvas implementation: give the shim the 2D context type it patches.
  (globalThis as any).CanvasRenderingContext2D ??= class { setTransform() {} };
  // eslint-disable-next-line no-new-func
  new Function(shim)();
}

describe('hidpi shim', () => {
  beforeEach(() => { delete (HTMLCanvasElement.prototype as any).__patched; });

  it('takes over a 2D canvas: the game keeps seeing its logical size', () => {
    load('<canvas id="a" width="480" height="300"></canvas>');
    const c = document.getElementById('a') as HTMLCanvasElement;
    expect(c.width).toBe(480);
    expect(Object.getOwnPropertyDescriptor(c, 'width')).toBeDefined(); // the shim's own accessor
  });

  it('hands a WebGL canvas back untouched: real width, no own accessors, the inline size it had', () => {
    load('<canvas id="g" width="480" height="300" style="width: 100%"></canvas><canvas id="h" width="480" height="300"></canvas>');
    const g = document.getElementById('g') as HTMLCanvasElement;
    g.getContext('webgl2');
    expect(Object.getOwnPropertyDescriptor(g, 'width')).toBeUndefined();
    expect(realWidth.get!.call(g)).toBe(480);
    expect(g.width).toBe(480);
    expect(g.style.width).toBe('100%');
    // The 2D HUD layered over it keeps the game's layout: no window-fitted inline size.
    const h = document.getElementById('h') as HTMLCanvasElement;
    expect(h.style.width).toBe('');
  });
});
