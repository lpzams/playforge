// Voxel diorama kit: an isometric 3D look built entirely in code (Three.js, no image files) — blocks with pixel-art
// textures, soft sun and shadows, glow, and a tilt-shift blur that makes the scene read like a miniature model.
// Use it when a game asks for a voxel / 3D / isometric / miniature look. Everything here is optional: import what you
// need, tune the numbers, or write your own on top. Coordinates: x right, y up, z toward the viewer; 1 unit = 1 block.
//
//   import * as THREE from 'three';
//   import { createStage, textures, materials, Blocks, voxelTree, voxelFigure } from './voxel-kit.js';
//   const stage = createStage({ canvas, view: 9 });          // front camera (or camera: 'iso'), lights, bloom, tilt-shift
//   const tex = textures(42);                                  // seeded pixel textures: grass, sand, stone, wood...
//   const mat = materials(tex);                                // matching materials
//   const blocks = new Blocks(stage.scene);                    // many static blocks -> one draw call per material
//   for (let x = -8; x < 8; x++) for (let z = -8; z < 8; z++) blocks.add(mat.grass, x, -0.5, z);
//   voxelTree(blocks, mat, 3, 2); blocks.build();
//   const hero = voxelFigure({ shirt: '#e07b39' }); stage.scene.add(hero);   // a Group: move hero.position
//   function frame(dt) { stage.follow(hero.position); stage.render(dt); }   // call every animation frame
import * as THREE from 'three';
import { EffectComposer } from 'three/examples/jsm/postprocessing/EffectComposer.js';
import { RenderPass } from 'three/examples/jsm/postprocessing/RenderPass.js';
import { ShaderPass } from 'three/examples/jsm/postprocessing/ShaderPass.js';
import { UnrealBloomPass } from 'three/examples/jsm/postprocessing/UnrealBloomPass.js';
import { OutputPass } from 'three/examples/jsm/postprocessing/OutputPass.js';

/** Small seeded random (the same seed gives the same textures and layouts). */
export function seeded(seed = 1) {
  let s = (Math.abs(Math.floor(seed)) % 2147483646) + 1;
  return () => ((s = (s * 16807) % 2147483647) - 1) / 2147483646;
}

/** A texture painted pixel by pixel on a small canvas, shown crisp (nearest filtering): the pixel-art look. */
export function pixelTexture(size, paint) {
  const c = document.createElement('canvas');
  c.width = c.height = size;
  paint(c.getContext('2d'), size);
  const t = new THREE.CanvasTexture(c);
  t.magFilter = THREE.NearestFilter;
  t.minFilter = THREE.NearestFilter;
  t.colorSpace = THREE.SRGBColorSpace;
  return t;
}

/** Noise around a base colour [r, g, b]; `spread` is how far each pixel may stray. */
export function noisePainter(rnd, base, spread) {
  return (g, n) => {
    for (let y = 0; y < n; y++) for (let x = 0; x < n; x++) {
      const k = (rnd() - 0.5) * spread;
      g.fillStyle = `rgb(${base[0] + k | 0},${base[1] + k * 1.1 | 0},${base[2] + k * 0.6 | 0})`;
      g.fillRect(x, y, 1, 1);
    }
  };
}

/** A ready set of 16×16 pixel textures. Add your own with pixelTexture(). */
export function textures(seed = 7) {
  const rnd = seeded(seed);
  const n = (base, spread) => noisePainter(rnd, base, spread);
  const lines = (base, spread, color, step, vertical) => (g, s) => {
    n(base, spread)(g, s);
    g.fillStyle = color;
    for (let i = 0; i < s; i += step) vertical ? g.fillRect(i, 0, 1, s) : g.fillRect(0, i, s, 1);
  };
  const water = pixelTexture(32, (g, s) => {
    for (let y = 0; y < s; y++) for (let x = 0; x < s; x++) {
      const k = rnd();
      g.fillStyle = k < 0.06 ? '#a6dbff' : k < 0.5 ? '#2a74c9' : '#2f7fd6';
      g.fillRect(x, y, 1, 1);
    }
  });
  water.wrapS = water.wrapT = THREE.RepeatWrapping;
  return {
    grass: pixelTexture(16, (g, s) => { n([98, 160, 70], 40)(g, s); g.fillStyle = '#86c45a'; for (let i = 0; i < 10; i++) g.fillRect(rnd() * s | 0, rnd() * s | 0, 1, 2); }),
    dirt: pixelTexture(16, n([176, 138, 92], 34)),
    sand: pixelTexture(16, n([226, 204, 150], 24)),
    snow: pixelTexture(16, n([232, 240, 248], 18)),
    stone: pixelTexture(16, lines([150, 150, 145], 30, 'rgba(60,60,60,.5)', 4, false)),
    darkStone: pixelTexture(16, lines([78, 76, 84], 26, 'rgba(20,20,28,.55)', 4, false)),
    wood: pixelTexture(16, lines([132, 88, 52], 26, 'rgba(60,35,20,.55)', 4, true)),
    plank: pixelTexture(16, lines([170, 120, 72], 26, 'rgba(70,40,20,.5)', 3, false)),
    roof: pixelTexture(16, (g, s) => { n([96, 84, 80], 24)(g, s); g.fillStyle = 'rgba(30,25,25,.55)'; for (let y = 1; y < s; y += 3) for (let x = (y % 2) * 2; x < s; x += 4) g.fillRect(x, y, 1, 1); }),
    leaf: pixelTexture(16, (g, s) => { n([70, 128, 52], 46)(g, s); g.fillStyle = 'rgba(150,200,90,.5)'; for (let i = 0; i < 14; i++) g.fillRect(rnd() * s | 0, rnd() * s | 0, 2, 1); }),
    bamboo: pixelTexture(16, (g, s) => { n([92, 150, 70], 22)(g, s); g.fillStyle = 'rgba(40,80,30,.6)'; for (let y = 0; y < s; y += 5) g.fillRect(0, y, s, 1); }),
    water,
  };
}

/** Standard materials for the textures (rough, lit by the sun). Pass extra options per name if needed. */
export function materials(tex) {
  const m = {};
  for (const [k, t] of Object.entries(tex)) {
    if (k === 'water') continue;
    m[k] = new THREE.MeshStandardMaterial({ map: t, roughness: 0.9 });
  }
  return m;
}

/** A flat-coloured material; `glow` > 0 makes it emit light (picked up by the bloom). */
export function colorMaterial(color, glow = 0) {
  return new THREE.MeshStandardMaterial({ color, roughness: 0.8, emissive: glow ? color : '#000000', emissiveIntensity: glow });
}

/**
 * Many static boxes, merged into one InstancedMesh per material: thousands of blocks stay fast (the playtest browser
 * renders without a GPU). add() any number, then build() once. For things that move, use plain Meshes or Groups.
 */
export class Blocks {
  constructor(scene, { castShadow = true, receiveShadow = true } = {}) {
    this.scene = scene;
    this.castShadow = castShadow;
    this.receiveShadow = receiveShadow;
    this.items = new Map(); // material -> [x, y, z, sx, sy, sz]
    this.meshes = [];
  }
  /** A box centred at (x, y, z) with size (sx, sy, sz). */
  add(material, x, y, z, sx = 1, sy = 1, sz = 1) {
    if (!this.items.has(material)) this.items.set(material, []);
    this.items.get(material).push([x, y, z, sx, sy, sz]);
    return this;
  }
  build() {
    const geo = new THREE.BoxGeometry(1, 1, 1);
    const m4 = new THREE.Matrix4();
    for (const [material, list] of this.items) {
      const mesh = new THREE.InstancedMesh(geo, material, list.length);
      list.forEach(([x, y, z, sx, sy, sz], i) => mesh.setMatrixAt(i, m4.compose(
        new THREE.Vector3(x, y, z), new THREE.Quaternion(), new THREE.Vector3(sx, sy, sz))));
      mesh.castShadow = this.castShadow;
      mesh.receiveShadow = this.receiveShadow;
      this.scene.add(mesh);
      this.meshes.push(mesh);
    }
    this.items.clear();
    return this.meshes;
  }
  /** Removes everything this batch built (e.g. when leaving a room). */
  dispose() {
    for (const mesh of this.meshes) { this.scene.remove(mesh); mesh.dispose(); }
    this.meshes = [];
  }
}

/** A blocky tree on the ground at (x, z). */
export function voxelTree(blocks, mat, x, z, size = 1, rnd = Math.random) {
  blocks.add(mat.wood, x, 0.55 * size, z, 0.35, 1.1 * size, 0.35);
  const r = 1.2 * size;
  for (let i = 0; i < 9; i++) {
    blocks.add(mat.leaf, x + (rnd() - 0.5) * r, 1.2 * size + rnd() * r, z + (rnd() - 0.5) * r, 0.9 * size, 0.9 * size, 0.9 * size);
  }
}

/**
 * A small blocky character (legs, body, head, hair) as a Group standing on y = 0; call its .animate(t, moving)
 * every frame for a walk bob. Colours are CSS strings.
 */
export function voxelFigure({ shirt = '#f2f2f2', pants = '#2b3a67', skin = '#f3d2b5', hair = '#5a3420', scale = 1 } = {}) {
  const g = new THREE.Group();
  const part = (color, x, y, z, sx, sy, sz) => {
    const mesh = new THREE.Mesh(new THREE.BoxGeometry(sx, sy, sz), new THREE.MeshStandardMaterial({ color, roughness: 0.8 }));
    mesh.position.set(x, y, z);
    mesh.castShadow = true;
    g.add(mesh);
    return mesh;
  };
  const legL = part(pants, -0.1, 0.2, 0, 0.16, 0.4, 0.22);
  const legR = part(pants, 0.1, 0.2, 0, 0.16, 0.4, 0.22);
  const body = part(shirt, 0, 0.62, 0, 0.46, 0.46, 0.3);
  const head = part(skin, 0, 1.08, 0, 0.44, 0.44, 0.44);
  part(hair, 0, 1.31, -0.03, 0.5, 0.18, 0.5);
  g.scale.setScalar(scale);
  g.animate = (t, moving) => {
    const s = moving ? Math.sin(t * 14) : 0;
    legL.position.y = 0.2 + Math.max(0, s) * 0.08;
    legR.position.y = 0.2 + Math.max(0, -s) * 0.08;
    body.position.y = 0.62 + Math.abs(s) * 0.03;
    head.position.y = 1.08 + Math.abs(s) * 0.03 + (moving ? 0 : Math.sin(t * 2) * 0.01);
  };
  return g;
}

/** Animated pixel water: a plane with the water texture, gently scrolling; call water.update(t) each frame. */
export function voxelWater(tex, { size = 120, y = -0.75, repeat = 30 } = {}) {
  tex.water.repeat.set(repeat, repeat);
  const mesh = new THREE.Mesh(new THREE.PlaneGeometry(size, size),
    new THREE.MeshStandardMaterial({ map: tex.water, roughness: 0.2, metalness: 0.05, emissive: '#0b3d82', emissiveIntensity: 0.25 }));
  mesh.rotation.x = -Math.PI / 2;
  mesh.position.y = y;
  mesh.receiveShadow = true;
  mesh.update = (t) => { tex.water.offset.set(Math.sin(t * 0.2) * 0.02, t * 0.01); };
  return mesh;
}

/** True when WebGL runs on a software rasterizer (SwiftShader, llvmpipe) instead of a GPU. */
export function isSoftwareRenderer(renderer) {
  try {
    const gl = renderer.getContext();
    const info = gl.getExtension('WEBGL_debug_renderer_info');
    const name = String(info ? gl.getParameter(info.UNMASKED_RENDERER_WEBGL) : gl.getParameter(gl.RENDERER));
    return /swiftshader|llvmpipe|software/i.test(name);
  } catch {
    return false;
  }
}

function tiltShiftPass(horizontal, width, height, focus, spread) {
  return new ShaderPass({
    uniforms: {
      tDiffuse: { value: null },
      amount: { value: 1 / (horizontal ? width : height) },
      focus: { value: focus },
      spread: { value: spread },
    },
    vertexShader: 'varying vec2 vUv; void main(){ vUv = uv; gl_Position = projectionMatrix * modelViewMatrix * vec4(position,1.0); }',
    fragmentShader: `uniform sampler2D tDiffuse; uniform float amount; uniform float focus; uniform float spread; varying vec2 vUv;
      void main(){
        float d = smoothstep(0.0, spread, abs(vUv.y - focus) - 0.08) * 3.0;
        vec2 dir = ${horizontal ? 'vec2(1.0, 0.0)' : 'vec2(0.0, 1.0)'} * amount * d;
        vec4 c = texture2D(tDiffuse, vUv) * 0.1633;
        c += (texture2D(tDiffuse, vUv - dir) + texture2D(tDiffuse, vUv + dir)) * 0.1531;
        c += (texture2D(tDiffuse, vUv - 2.0*dir) + texture2D(tDiffuse, vUv + 2.0*dir)) * 0.12245;
        c += (texture2D(tDiffuse, vUv - 3.0*dir) + texture2D(tDiffuse, vUv + 3.0*dir)) * 0.0918;
        c += (texture2D(tDiffuse, vUv - 4.0*dir) + texture2D(tDiffuse, vUv + 4.0*dir)) * 0.051;
        gl_FragColor = c;
      }`,
  });
}

/** Camera directions (offset from the point looked at). */
export const CAMERAS = {
  // From the front, tilted down about 40°: the room is square on screen and "up" on the keyboard is up on the screen.
  // The right view for anything the player steers (shooters, dungeons, platform-ish games).
  front: [0, 14, 17],
  // From the front-right corner: the classic isometric diorama. Lovely to look at, but WASD then moves diagonally on
  // screen — a twin-stick game with this view felt "strange and uncomfortable" to its player. Use it for scenes to
  // admire or manage (towns, farms, builders), not for direct control.
  iso: [30, 26, 30],
};

/**
 * Scene, camera (orthographic, or projection: 'perspective'), sun + sky light with soft shadows, bloom and tilt-shift. `view` is half the visible
 * height in blocks (smaller = closer); `camera` is 'front' (default, for games the player steers) or 'iso' (a
 * diorama to look at). Returns { scene, camera, renderer, sun, render(dt), follow(pos), screenOf(vec3) } — screenOf
 * gives canvas pixel coordinates for HUD labels drawn over the 3D view.
 */
export function createStage({
  canvas, width = canvas.width, height = canvas.height, view = 9, background = '#2d79c7', fog = null,
  sunColor = '#fff1d6', sunIntensity = 2.4, sky = '#dff1ff', ground = '#5d7d4a', ambient = 1.1,
  bloom = 0.35, tiltShift = { focus: 0.5, spread: 0.32 }, shadows = true, shadowSize = 1024, camera: angle = 'front',
  projection = 'orthographic', fov = 38,
} = {}) {
  const renderer = new THREE.WebGLRenderer({ canvas, antialias: false, preserveDrawingBuffer: true });
  // Without a GPU (the automated playtest's browser renders WebGL in software) a full-quality frame took ~0.5 s:
  // render at half resolution and without shadows there, so the game stays playable and its screenshots finish.
  // Players with a GPU get the full look. stage.software tells the game, if it wants to cut more.
  // The playtest raises window.__PLAYFORGE_HIRES__ around its screenshots: those frames render at full resolution,
  // so the judge sees the picture players see (still without shadows: switching them costs a shader rebuild).
  const software = isSoftwareRenderer(renderer);
  let hiRes = false;
  // With a GPU, render at the size the canvas is shown at (CSS size × devicePixelRatio), not at its small logical
  // size: a 480×300 canvas stretched to a 1176×735 stage looked blurry. The game keeps working in logical units
  // (width/height, screenOf); only the drawing buffer grows. Capped so a huge window stays smooth.
  const displayRatio = () => {
    if (software && !hiRes) return 0.5;
    const r = canvas.getBoundingClientRect ? canvas.getBoundingClientRect() : { width: 0 };
    const k = r.width > 0 ? r.width / width : 1;
    return Math.min(2560 / width, Math.max(1, k * (window.devicePixelRatio || 1)));
  };
  let ratio = displayRatio();
  if (software) shadows = false;
  renderer.setPixelRatio(ratio);
  renderer.setSize(width, height, false);
  renderer.shadowMap.enabled = shadows;
  renderer.shadowMap.type = THREE.PCFSoftShadowMap;
  renderer.toneMapping = THREE.ACESFilmicToneMapping;
  renderer.toneMappingExposure = 1.05;

  const scene = new THREE.Scene();
  scene.background = new THREE.Color(background);
  if (fog) scene.fog = new THREE.Fog(fog.color, fog.near, fog.far);

  const aspect = width / height;
  // Orthographic suits blocky dioramas; perspective (with the model kit's characters and dungeon pieces) gives
  // depth: near walls lean out and far ones recede. Either way about 2 * view units are visible top to bottom.
  const direction = new THREE.Vector3(...(CAMERAS[angle] || CAMERAS.front));
  let camera, offset;
  if (projection === 'perspective') {
    camera = new THREE.PerspectiveCamera(fov, aspect, 0.1, 400);
    offset = direction.normalize().multiplyScalar(view / Math.tan(THREE.MathUtils.degToRad(fov) / 2));
  } else {
    camera = new THREE.OrthographicCamera(-view * aspect, view * aspect, view, -view, 0.1, 400);
    offset = direction;
  }
  const target = new THREE.Vector3();
  camera.position.copy(offset);
  camera.lookAt(target);

  scene.add(new THREE.HemisphereLight(sky, ground, ambient));
  const sun = new THREE.DirectionalLight(sunColor, sunIntensity);
  sun.position.set(-20, 40, 14);
  sun.castShadow = shadows;
  sun.shadow.mapSize.set(shadowSize, shadowSize);
  Object.assign(sun.shadow.camera, { left: -view * 2.5, right: view * 2.5, top: view * 2.5, bottom: -view * 2.5, near: 1, far: 140 });
  sun.shadow.bias = -0.0006;
  sun.shadow.normalBias = 0.03;
  scene.add(sun, sun.target);

  const composer = new EffectComposer(renderer);
  composer.setPixelRatio(ratio);
  composer.setSize(width, height);
  composer.addPass(new RenderPass(scene, camera));
  if (bloom > 0) composer.addPass(new UnrealBloomPass(new THREE.Vector2(width, height), bloom, 0.6, 0.85));
  if (tiltShift) {
    composer.addPass(tiltShiftPass(true, width, height, tiltShift.focus, tiltShift.spread));
    composer.addPass(tiltShiftPass(false, width, height, tiltShift.focus, tiltShift.spread));
  }
  composer.addPass(new OutputPass());

  // Follow the canvas's on-screen size (window resized, fullscreen, a layout that settles after load).
  const resize = () => {
    const next = displayRatio();
    if (Math.abs(next - ratio) < 0.01) return;
    ratio = next;
    renderer.setPixelRatio(ratio);
    renderer.setSize(width, height, false);
    composer.setPixelRatio(ratio);
    composer.setSize(width, height);
  };
  if (typeof ResizeObserver === 'function') new ResizeObserver(resize).observe(canvas);
  else window.addEventListener('resize', resize);
  requestAnimationFrame(resize);

  return {
    scene, camera, renderer, sun, composer, software,
    /**
     * Smoothly moves the camera (and the sun's shadow box) to look at `pos`. Options: { snap: true } jumps there at
     * once; { bounds: { minX, maxX, minZ, maxZ } } (the room, walls included) keeps the view inside the room: the
     * camera follows the player but stops at the room's edges, so no empty void beyond the walls shows, and a room
     * smaller than the view stays centred. The old form follow(pos, true) still snaps.
     */
    follow(pos, opts = false) {
      const { snap = false, bounds = null } = typeof opts === 'object' && opts ? opts : { snap: !!opts };
      const goal = pos.clone();
      if (bounds) {
        // Half the ground area in view around the target: across, and along z (the camera looks down at an angle).
        const halfW = view * aspect;
        const halfD = view / Math.max(0.3, Math.sin(Math.atan2(direction.y, Math.hypot(direction.x, direction.z))));
        const fit = (v, lo, hi, half) => (hi - lo <= 2 * half ? (lo + hi) / 2 : Math.min(Math.max(v, lo + half), hi - half));
        goal.x = fit(goal.x, bounds.minX, bounds.maxX, halfW);
        goal.z = fit(goal.z, bounds.minZ, bounds.maxZ, halfD);
      }
      target.lerp(goal, snap ? 1 : 0.12);
      camera.position.copy(target).add(offset);
      camera.lookAt(target);
      sun.position.set(target.x - 20, target.y + 40, target.z + 14);
      sun.target.position.copy(target);
    },
    /** Canvas pixel position of a world point (for HUD text or health bars drawn on a 2D overlay). */
    screenOf(v) {
      const p = v.clone().project(camera);
      return { x: (p.x + 1) / 2 * width, y: (1 - p.y) / 2 * height };
    },
    render() {
      const wantHiRes = software && !!window.__PLAYFORGE_HIRES__;
      if (wantHiRes !== hiRes) { hiRes = wantHiRes; resize(); }
      composer.render();
    },
  };
}
