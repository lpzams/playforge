// Writes the model library's catalog: /opt/assets/catalog.json (read by the template's add-assets script) and
// /opt/assets/CATALOG.md (read by the coding agent). For every .glb: its size in world units and, for characters,
// its animation clips. Usage: node catalog.mjs /opt/assets
import fs from 'node:fs';
import path from 'node:path';

const root = process.argv[2] || '/opt/assets';

function gltfJson(file) {
  const b = fs.readFileSync(file);
  return JSON.parse(b.subarray(20, 20 + b.readUInt32LE(12)).toString('utf8'));
}

// 4x4 column-major matrices, enough to place each mesh's bounding box in the scene.
const identity = () => [1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1];
function mul(a, b) {
  const o = new Array(16).fill(0);
  for (let c = 0; c < 4; c++) for (let r = 0; r < 4; r++) for (let k = 0; k < 4; k++) o[c * 4 + r] += a[k * 4 + r] * b[c * 4 + k];
  return o;
}
function local(n) {
  if (n.matrix) return n.matrix;
  const [x, y, z, w] = n.rotation || [0, 0, 0, 1];
  const [sx, sy, sz] = n.scale || [1, 1, 1];
  const [tx, ty, tz] = n.translation || [0, 0, 0];
  return [
    (1 - 2 * (y * y + z * z)) * sx, 2 * (x * y + z * w) * sx, 2 * (x * z - y * w) * sx, 0,
    2 * (x * y - z * w) * sy, (1 - 2 * (x * x + z * z)) * sy, 2 * (y * z + x * w) * sy, 0,
    2 * (x * z + y * w) * sz, 2 * (y * z - x * w) * sz, (1 - 2 * (x * x + y * y)) * sz, 0,
    tx, ty, tz, 1,
  ];
}

function bounds(g) {
  const min = [Infinity, Infinity, Infinity];
  const max = [-Infinity, -Infinity, -Infinity];
  const visit = (i, parent) => {
    const n = g.nodes[i];
    const m = mul(parent, local(n));
    if (n.mesh !== undefined) {
      for (const p of g.meshes[n.mesh].primitives) {
        const a = g.accessors[p.attributes.POSITION];
        if (!a || !a.min) continue;
        for (let k = 0; k < 8; k++) {
          const v = [k & 1 ? a.max[0] : a.min[0], k & 2 ? a.max[1] : a.min[1], k & 4 ? a.max[2] : a.min[2]];
          for (let d = 0; d < 3; d++) {
            const w = m[d] * v[0] + m[4 + d] * v[1] + m[8 + d] * v[2] + m[12 + d];
            min[d] = Math.min(min[d], w);
            max[d] = Math.max(max[d], w);
          }
        }
      }
    }
    for (const c of n.children || []) visit(c, m);
  };
  for (const i of g.scenes[g.scene || 0].nodes) visit(i, identity());
  return max.map((v, d) => Math.round((v - min[d]) * 100) / 100);
}

const catalog = {};
for (const group of ['characters', 'dungeon']) {
  const dir = path.join(root, group);
  for (const f of fs.readdirSync(dir).filter((x) => x.endsWith('.glb')).sort()) {
    const g = gltfJson(path.join(dir, f));
    catalog[path.basename(f, '.glb')] = {
      group,
      file: `${group}/${f}`,
      size: bounds(g),
      animations: (g.animations || []).map((a) => a.name),
    };
  }
}
fs.writeFileSync(path.join(root, 'catalog.json'), JSON.stringify(catalog, null, 1));

const fmt = (s) => s.map((v) => v.toFixed(1)).join(' x ');
const names = (group) => Object.entries(catalog).filter(([, v]) => v.group === group);
const chars = names('characters');
const shared = chars.length ? chars.map(([, v]) => v.animations).reduce((a, b) => a.filter((x) => b.includes(x))) : [];
let md = `# 3D model library (CC0, KayKit by Kay Lousberg)

Copy what the game uses into public/models/ with \`node scripts/add-assets.mjs <name> [<name>...]\` and load it with
src/model-kit.js. Sizes are width x height x depth in world units (1 unit ~ 1 m; a character is about 2.5 units tall
and dungeon pieces snap to a 4-unit grid: a wall or a large floor tile is 4 wide).

## Characters (rigged and animated)

`;
for (const [n, v] of chars) {
  const extra = v.animations.filter((a) => !shared.includes(a));
  md += `- ${n} (${fmt(v.size)})${extra.length ? ` — also: ${extra.join(', ')}` : ''}\n`;
}
md += `\nAnimations every character has: ${shared.join(', ')}\n\n## Dungeon pieces and props\n\n`;
for (const [n, v] of names('dungeon')) md += `- ${n} (${fmt(v.size)})\n`;
fs.writeFileSync(path.join(root, 'CATALOG.md'), md);
console.log(`catalog: ${chars.length} characters, ${names('dungeon').length} dungeon pieces`);
