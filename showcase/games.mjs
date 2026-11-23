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

/**
 * Merges one `--add` export into the existing games.json data. With `baseline` (the single-agent control run of the
 * same request, `--baseline`), the control goes into `baselines` keyed by id — never into the games list — and the
 * game records `baseline: <id>`. Refreshing a game without `--baseline` keeps the baseline it already had.
 * Returns new objects; the input is not modified.
 */
export function mergeExport(existing, game, baseline) {
  const games = (existing?.games ?? []).filter((g) => !baseline || g.id !== baseline.id);
  const baselines = { ...(existing?.baselines ?? {}) };
  const previous = games.find((g) => g.id === game.id);
  let entry = game;
  if (baseline) {
    baselines[baseline.id] = baseline;
    entry = { ...game, baseline: baseline.id };
  } else if (previous?.baseline && game.baseline == null) {
    entry = { ...game, baseline: previous.baseline };
  }
  return { games: mergeGame(games, entry), baselines };
}
