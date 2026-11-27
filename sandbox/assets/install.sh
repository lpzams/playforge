#!/bin/sh
# Builds the 3D model library at /opt/assets from CC0 packs, pinned to exact commits (runs in a throwaway build stage).
# Only the self-contained .glb models (textures embedded) and each pack's license are kept: no FBX/OBJ/Godot files.
#   characters/  rigged and animated (attack, cast, hit, death, walk...)
#   dungeon/     walls, floors, doors, props
set -eu
OUT=/opt/assets
mkdir -p "$OUT/characters" "$OUT/dungeon" "$OUT/licenses" /tmp/packs
fetch() { # repo commit
  git init -q "/tmp/packs/$1"
  git -C "/tmp/packs/$1" fetch -q --depth 1 "https://github.com/KayKit-Game-Assets/$1.git" "$2"
  git -C "/tmp/packs/$1" checkout -q FETCH_HEAD
  cp "/tmp/packs/$1/LICENSE.txt" "$OUT/licenses/$1.txt"
}
fetch KayKit-Character-Pack-Adventures-1.0 672074b73ba276876a19e8816ecdc5241817ab47
fetch KayKit-Character-Pack-Skeletons-1.0 15b62b9bad122f72926c10fb14d622c73819fa54
fetch KayKit-Dungeon-Remastered-1.0 b0ca9bd96a8072ab36a3a5464f00ed1e06a16d07

cp /tmp/packs/KayKit-Character-Pack-Adventures-1.0/addons/kaykit_character_pack_adventures/Characters/gltf/*.glb "$OUT/characters/"
cp /tmp/packs/KayKit-Character-Pack-Skeletons-1.0/addons/kaykit_character_pack_skeletons/Characters/gltf/*.glb "$OUT/characters/"
for f in /tmp/packs/KayKit-Dungeon-Remastered-1.0/addons/kaykit_dungeon_remastered/Assets/gltf/*.glb; do
  # Most are named x.gltf.glb, a few x.glb: keep x.glb either way.
  n=$(basename "$f" .glb); cp "$f" "$OUT/dungeon/${n%.gltf}.glb"
done
rm -rf /tmp/packs
