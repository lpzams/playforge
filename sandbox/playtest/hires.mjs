// Screenshots at full quality. Without a GPU (this browser renders WebGL in software) the voxel kit draws 3D games at
// half resolution so they stay playable; a judge looking at those frames kept calling the game "blurry", which is not
// what players with a GPU see. Before a screenshot the harness raises window.__PLAYFORGE_HIRES__: a kit that knows
// the flag renders at full resolution while it is up. Games that don't know it are shot as they are.

/** How long to wait for the full-resolution frames (a software frame can take about a second). */
const HIRES_WAIT_MS = 8_000;

/** Takes `shoot()` with the flag raised for two animation frames first, and always lowers it afterwards. */
export async function hiResShot(page, shoot) {
  await page.evaluate((ms) => new Promise((done) => {
    window.__PLAYFORGE_HIRES__ = true;
    setTimeout(done, ms);
    let frames = 0;
    const tick = () => (++frames >= 2 ? done() : requestAnimationFrame(tick));
    requestAnimationFrame(tick);
  }), HIRES_WAIT_MS).catch(() => {});
  try {
    return await shoot();
  } finally {
    await page.evaluate(() => { window.__PLAYFORGE_HIRES__ = false; }).catch(() => {});
  }
}
