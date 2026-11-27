// A small game built the way the prompt asks for 3D games with characters: the template's stage (voxel-kit, perspective)
// plus models from the library (model-kit). Used by the integration test that builds it inside the sandbox image:
// it proves the library is installed, add-assets copies models, they load from public/models/ and play animations.
import * as THREE from 'three';
import { installProbe } from './probe-sdk.js';
import { createStage } from './voxel-kit.js';
import { preload, prop, character } from './model-kit.js';

const canvas = document.getElementById('game');
const stage = createStage({ canvas, projection: 'perspective', view: 7, tiltShift: false, background: '#151019' });
const state = { status: 'loading', score: 0, bolts: [] };
const keys = new Set();
let hero;
let foe;

addEventListener('keydown', (e) => {
  keys.add(e.code);
  if (e.code === 'Space' && state.status === 'ready') state.status = 'playing';
  if (e.code === 'KeyJ' && state.status === 'playing') {
    hero.play('Spellcast_Shoot', { once: true, then: 'Idle' });
    state.bolts.push({ id: `b${Date.now()}`, x: hero.object.position.x, z: hero.object.position.z, t: 0.6 });
    foe.play('Hit_A', { once: true, then: 'Idle' }).flash();
  }
});
addEventListener('keyup', (e) => keys.delete(e.code));

// The probe goes in first: the playtest sees 'loading' while the models download.
installProbe({
  getState: () => ({
    status: state.status,
    score: Math.floor(state.score),
    anim: hero ? hero.current : null,
    entities: hero ? [
      { id: 'hero', type: 'player', x: hero.object.position.x, y: hero.object.position.z },
      { id: 'foe', type: 'enemy', x: foe.object.position.x, y: foe.object.position.z },
      ...state.bolts.map((b) => ({ id: b.id, type: 'bolt', x: b.x, y: b.z })),
    ] : [],
  }),
  actions: [
    { name: 'left', keys: ['ArrowLeft'] },
    { name: 'right', keys: ['ArrowRight'] },
    { name: 'cast', keys: ['KeyJ'] },
  ],
  start: () => { if (state.status === 'ready') state.status = 'playing'; },
  restart: () => { state.status = 'ready'; state.score = 0; if (hero) hero.object.position.x = 0; },
});

await preload(['Mage', 'Skeleton_Minion', 'floor_tile_large', 'wall', 'torch_mounted']);
for (let x = -4; x <= 4; x += 4) for (let z = -4; z <= 4; z += 4) stage.scene.add(prop('floor_tile_large', { x, z }));
for (let x = -4; x <= 4; x += 4) stage.scene.add(prop('wall', { x, z: -6 }));
stage.scene.add(prop('torch_mounted', { x: 0, z: -5.6 }));
const torch = new THREE.PointLight('#ff9a3c', 12, 9, 1.6);
torch.position.set(0, 2.5, -5);
stage.scene.add(torch);
hero = character('Mage');
hero.object.position.set(0, 0, 2);
foe = character('Skeleton_Minion');
foe.object.position.set(0, 0, -3);
const elite = character('Skeleton_Minion').tint('#7b2cff');
elite.object.position.set(3, 0, -3);
stage.scene.add(hero.object, foe.object, elite.object);
// Characters own their materials: tinting the elite must leave the other skeleton's colours alone.
const colourOf = (c) => { let col = null; c.object.traverse((m) => { if (m.isMesh && !col) col = m.material.color.getHexString(); }); return col; };
if (colourOf(foe) === colourOf(elite)) throw new Error('tint() leaked into another character');
// The room (12 wide) is narrower than the view: following a hero near its wall must keep the room centred.
const ROOM = { minX: -6, maxX: 6, minZ: -6, maxZ: 2 };
stage.follow(new THREE.Vector3(5, 0, 0), { snap: true, bounds: ROOM });
if (Math.abs(stage.camera.position.x) > 0.01) throw new Error(`follow() left the room centre: camera x ${stage.camera.position.x}`);
state.status = 'ready';

let last = performance.now();
function frame(now) {
  const dt = Math.min((now - last) / 1000, 0.05);
  last = now;
  if (state.status === 'playing') {
    const dx = (keys.has('ArrowRight') ? 1 : 0) - (keys.has('ArrowLeft') ? 1 : 0);
    hero.object.position.x = THREE.MathUtils.clamp(hero.object.position.x + dx * 4 * dt, -5, 5);
    if (dx) { hero.object.rotation.y = Math.atan2(dx, 0); hero.play('Running_A'); }
    else if (hero.current === 'Running_A') hero.play('Idle');
    state.score += dt;
  }
  for (const b of state.bolts) b.t -= dt;
  state.bolts = state.bolts.filter((b) => b.t > 0);
  hero.update(dt);
  foe.update(dt);
  elite.update(dt);
  stage.follow(hero.object.position, { bounds: ROOM });
  stage.render();
  requestAnimationFrame(frame);
}
requestAnimationFrame(frame);
