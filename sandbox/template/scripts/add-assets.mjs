// Copies models from the sandbox's 3D model library (/opt/assets, CC0) into public/models/, so they ship with the
// build and load offline. Only copy what the game uses: every file adds to the download.
//   node scripts/add-assets.mjs --list [text]          list models (optionally only names containing text)
//   node scripts/add-assets.mjs Mage wall torch_lit     copy models by name
// The full catalog with sizes and animation names is /opt/assets/CATALOG.md.
import fs from 'node:fs';
import path from 'node:path';

const LIB = process.env.PLAYFORGE_ASSETS || '/opt/assets';
const OUT = path.resolve('public/models');

let catalog;
try {
  catalog = JSON.parse(fs.readFileSync(path.join(LIB, 'catalog.json'), 'utf8'));
} catch {
  console.error(`No model library at ${LIB} (catalog.json missing).`);
  process.exit(1);
}

const args = process.argv.slice(2);
if (args.length === 0 || args[0] === '--list') {
  const filter = (args[1] || '').toLowerCase();
  for (const [name, m] of Object.entries(catalog)) {
    if (!name.toLowerCase().includes(filter)) continue;
    console.log(`${name.padEnd(36)} ${m.group.padEnd(11)} ${m.size.join(' x ')}${m.animations.length ? `  (${m.animations.length} animations)` : ''}`);
  }
  process.exit(0);
}

const unknown = args.filter((n) => !catalog[n]);
if (unknown.length) {
  console.error(`Unknown model(s): ${unknown.join(', ')}. See node scripts/add-assets.mjs --list or ${LIB}/CATALOG.md`);
  process.exit(1);
}
fs.mkdirSync(OUT, { recursive: true });
for (const name of args) {
  fs.copyFileSync(path.join(LIB, catalog[name].file), path.join(OUT, `${name}.glb`));
  console.log(`public/models/${name}.glb`);
}
fs.writeFileSync(path.join(OUT, 'CREDITS.txt'),
  '3D models: KayKit by Kay Lousberg (www.kaylousberg.com), CC0 1.0 — https://creativecommons.org/publicdomain/zero/1.0/\n');
