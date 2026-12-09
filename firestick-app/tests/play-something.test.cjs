// Run: node firestick-app/tests/play-something.test.cjs
// Checks what Play Something asks TMDB for (no network: the requests are captured).
const fs = require('fs'), path = require('path'), assert = require('assert');
const src = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/www/index.html'), 'utf8');
const slice = (a, b) => { const i = src.indexOf(a), j = src.indexOf(b, i); assert(i > 0 && j > i, a); return src.slice(i, j); };
const urls = [];
const env = { state: { tmdbApiKey: 'k' }, activeProfile: { kid: false }, stremioFetch: async u => { urls.push(new URL(u)); return { ok: true, json: async () => ({ results: [] }) }; } };
const { SURPRISE_PRESETS, fetchTmdbSurprisePool } = new Function(...Object.keys(env), `${slice('const SURPRISE_PRESETS', 'let __recentSurpriseIds')}
  ${slice('const TMDB_MOVIE_GENRES', 'function openSurpriseMeModal')}
  ${slice('async function fetchTmdbSurprisePool(', 'async function runSurpriseRoll(')}
  return { SURPRISE_PRESETS, fetchTmdbSurprisePool };`)(...Object.values(env));
const ask = async label => { urls.length = 0; const p = SURPRISE_PRESETS.find(x => x.label === label); await fetchTmdbSurprisePool(p.type, p.genre, p.queryHint, p.minRating); return urls.map(u => Object.fromEntries(u.searchParams)); };

(async () => {
  for (const q of await ask('Disney')) assert(q.with_companies === '2|6125' && q.without_companies === '3', 'Disney leaves out Pixar');
  for (const q of await ask('Pixar')) assert(q.with_companies === '3' && q['with_runtime.gte'] === '60', 'Pixar features, no shorts');
  for (const q of await ask('Binge-Worthy TV')) assert(/10764/.test(q.without_genres) && /10767/.test(q.without_genres), 'no reality or talk shows');
  const movies = await ask('Action & Thriller');
  assert(movies.length && urls.every(u => u.pathname.endsWith('/movie')), 'a movie preset asks for movies only');
  assert(movies.every(q => q['primary_release_date.lte'] < new Date(Date.now() - 80 * 864e5).toISOString()), 'nothing still in cinemas');
  assert(new Set(movies.map(q => q.sort_by)).size === 2, 'popular now and well known');
  const horror = await ask('Late-Night Horror');
  assert(horror.some(q => q.with_keywords === '315058'), 'horror shows by keyword, not the mystery genre');
  console.log('ok');
})().catch(e => { console.error(e); process.exit(1); });
