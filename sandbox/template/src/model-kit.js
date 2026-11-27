// Model kit: ready-made 3D characters and props (CC0 KayKit packs) for games that want a polished look. Characters
// are rigged with dozens of animations (attacks, spellcasting, hits, dodges, deaths), so every action can be seen.
//
//   1. See what exists:  /opt/assets/CATALOG.md  (names, sizes, animation clips)
//   2. Copy what you use: node scripts/add-assets.mjs Mage Skeleton_Minion wall floor_tile_large torch_mounted
//      (files land in public/models/ and ship with the build; copy only what the game uses)
//   3. Use them with the voxel kit's stage (camera, lights, shadows, screenshots at full quality):
//
//   import { createStage } from './voxel-kit.js';
//   import { preload, prop, character } from './model-kit.js';
//   const stage = createStage({ canvas, projection: 'perspective', view: 9, tiltShift: false, background: '#151019' });
//   await preload(['Mage', 'Skeleton_Minion', 'wall', 'floor_tile_large']);   // before the game starts
//   stage.scene.add(prop('floor_tile_large', { x: 0, z: 0 }));                 // dungeon pieces snap to 4 units
//   const hero = character('Mage');  stage.scene.add(hero.object);
//   hero.play('Spellcast_Shoot', { once: true, then: 'Idle' });               // an attack, then back to idle
//   function frame(dt) { hero.update(dt); stage.render(); }
//
// Characters face +z (toward the camera) at rotation 0: turn one to walk direction (dx, dz) with
// object.rotation.y = Math.atan2(dx, dz). Load everything with preload() first; prop()/character() are synchronous.
import * as THREE from 'three';
import { GLTFLoader } from 'three/examples/jsm/loaders/GLTFLoader.js';
import { clone as cloneSkinned } from 'three/examples/jsm/utils/SkeletonUtils.js';

const loader = new GLTFLoader();
const loaded = new Map(); // name -> gltf

/** Loads models from public/models/<name>.glb (relative to the page, so it works under any sub-path). */
export async function preload(names) {
  await Promise.all(names.filter((n) => !loaded.has(n)).map((n) => new Promise((resolve, reject) => {
    loader.load(`./models/${n}.glb`, (g) => { loaded.set(n, g); resolve(); },
      undefined, () => reject(new Error(`model ${n} not found: run node scripts/add-assets.mjs ${n}`)));
  })));
}

function gltf(name) {
  const g = loaded.get(name);
  if (!g) throw new Error(`model ${name} is not loaded: await preload(['${name}']) first`);
  return g;
}

const withShadows = (o, cast = true) => {
  o.traverse((m) => { if (m.isMesh) { m.castShadow = cast; m.receiveShadow = true; } });
  return o;
};

/** A copy of a static model (wall, floor tile, barrel...) placed at x, y, z, turned by rotY radians. */
export function prop(name, { x = 0, y = 0, z = 0, rotY = 0, scale = 1, castShadow = true } = {}) {
  const o = withShadows(gltf(name).scene.clone(), castShadow);
  o.position.set(x, y, z);
  o.rotation.y = rotY;
  o.scale.setScalar(scale);
  return o;
}

/**
 * An animated character. Returns:
 *   object                 the Group to add to the scene, move and rotate
 *   clips                  names of its animations
 *   play(name, opts)       cross-fade to an animation. opts: { once: true } plays it a single time and holds the
 *                          last frame (deaths); { once: true, then: 'Idle' } returns to 'Idle' afterwards (attacks,
 *                          hits); { fade: 0.15 } seconds of blending; { speed: 1.5 } playback speed. Playing the clip
 *                          that is already running (a loop such as 'Running_A') does not restart it.
 *   current                name of the animation playing
 *   flash(color, seconds)  a hit flash: the whole character glows in color (default white) and fades back
 *   tint(color, amount)    recolour it for good (0..1 of the way to color): a boss, an elite, a poisoned foe
 *   update(dt)             advance its animations and flash (call every frame)
 * Each character has its own copy of its materials, so flashing or tinting one never changes the others. Do not
 * edit its materials by hand for hits: a colour left set by a missed reset stays on every frame (whole enemies
 * once turned into flat pink silhouettes that way).
 */
export function character(name, { idle = 'Idle', scale = 1 } = {}) {
  const g = gltf(name);
  const object = withShadows(cloneSkinned(g.scene));
  object.scale.setScalar(scale);
  // Own materials (clones share the loaded ones), remembering their colours for flash() and tint().
  const mats = [];
  object.traverse((m) => {
    if (!m.isMesh) return;
    m.material = Array.isArray(m.material) ? m.material.map((x) => x.clone()) : m.material.clone();
    for (const mat of [].concat(m.material)) {
      if (mat.emissive) mats.push({ mat, emissive: mat.emissive.clone(), intensity: mat.emissiveIntensity ?? 1 });
    }
  });
  const flashColor = new THREE.Color();
  let flashT = 0;
  let flashLen = 0;
  const mixer = new THREE.AnimationMixer(object);
  const clips = g.animations.map((a) => a.name);
  let action = null;
  let after = null;
  const self = {
    object,
    clips,
    current: null,
    play(clip, { once = false, then = null, fade = 0.15, speed = 1 } = {}) {
      if (!once && self.current === clip) return self;
      const c = THREE.AnimationClip.findByName(g.animations, clip);
      if (!c) throw new Error(`${name} has no animation ${clip}`);
      const next = mixer.clipAction(c);
      next.reset();
      next.setEffectiveTimeScale(speed);
      next.setEffectiveWeight(1);
      next.setLoop(once ? THREE.LoopOnce : THREE.LoopRepeat, Infinity);
      next.clampWhenFinished = once;
      if (action && action !== next) next.crossFadeFrom(action, fade, false);
      next.play();
      action = next;
      after = once ? then : null;
      self.current = clip;
      return self;
    },
    flash(color = '#ffffff', seconds = 0.15) {
      flashColor.set(color);
      flashT = flashLen = Math.max(0.01, seconds);
      return self;
    },
    tint(color, amount = 0.6) {
      const c = new THREE.Color(color);
      for (const { mat } of mats) if (mat.color) mat.color.lerp(c, amount);
      return self;
    },
    update(dt) {
      mixer.update(dt);
      if (flashT > 0 || flashLen > 0) {
        flashT = Math.max(0, flashT - dt);
        const k = flashT / flashLen; // 1 at the hit, 0 when it has faded
        for (const m of mats) {
          m.mat.emissive.copy(m.emissive).lerp(flashColor, k);
          m.mat.emissiveIntensity = m.intensity + k * 1.5;
        }
        if (flashT === 0) flashLen = 0;
      }
    },
  };
  mixer.addEventListener('finished', (e) => {
    if (e.action === action && after) self.play(after);
  });
  if (clips.includes(idle)) self.play(idle);
  return self;
}
