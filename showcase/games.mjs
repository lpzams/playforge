// Pure helpers for showcase/export.mjs (kept separate so they can be unit-tested without a backend).

/**
 * Puts `game` into the showcase list: an existing entry with the same id is replaced in place (so it keeps
 * its position), a new one is appended. Returns a new array; the input is not modified.
 */
export function mergeGame(games, game) {
  const list = [...(games ?? [])];
  const i = list.findIndex((g) => g.id === game.id);
  if (i >= 0) list[i] = game;
  else list.push(game);
  return list;
}
