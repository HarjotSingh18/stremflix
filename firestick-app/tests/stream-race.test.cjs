// Run: node firestick-app/tests/stream-race.test.cjs
// Play must not wait for a slow addon once another has a stream that is ready.
const fs = require('fs'), path = require('path'), assert = require('assert');
const src = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/www/index.html'), 'utf8');
const slice = (a, b) => { const i = src.indexOf(a), j = src.indexOf(b, i); assert(i > 0 && j > i, a); return src.slice(i, j); };

async function race(addons) { // [{ tor, ready, after }] -> how long until Play has its list, and what is in it
  const env = {
    state: { addons: addons.map((a, i) => ({ enabled: true, transportUrl: String(i), manifest: {} })) },
    stremioFetch: async url => {
      const a = addons[Number(url[0])];
      await new Promise(r => setTimeout(r, a.after));
      return { ok: true, json: async () => ({ streams: Array(a.ready).fill({ tor: a.tor }) }) };
    }
  };
  const fetchStreams = new Function('state', 'stremioFetch', `
    const cacheStreams = new Map(), inflight = new Map(), activeProfile = null, activeLangOverride = null;
    const dedupAsync = (k, fn) => fn(), isAnimeItem = () => false, addonHasResource = () => true, addonBaseUrl = u => u;
    const computeAbsoluteEpisode = () => null, verifyStreamMatch = () => ({}), capMap = () => {}, rankAndFilterStreams = l => l;
    const parseStream = s => ({ isDirectUrl: true, isReady: true, resRank: 1080, isTorrentio: s.tor });
    ${slice('async function fetchStreams(', 'function parseStream(')}
    return fetchStreams;`)(env.state, env.stremioFetch);
  const t = Date.now();
  const streams = await fetchStreams({ type: 'movie', id: 'tt1' });
  return { ms: Date.now() - t, n: streams.length };
}
const near = (r, ms, n) => { assert(r.ms >= ms - 10 && r.ms < ms + 150, `${r.ms}ms, wanted ~${ms}`); assert.strictEqual(r.n, n); };

(async () => {
  const slow = { tor: false, ready: 0, after: 2000 };
  const [two, one, pair, upgraded, alone] = await Promise.all([
    race([{ tor: true, ready: 2, after: 50 }, slow]),
    race([{ tor: false, ready: 1, after: 50 }, slow]),
    race([{ tor: false, ready: 1, after: 50 }, { tor: false, ready: 1, after: 100 }, slow]),
    race([{ tor: false, ready: 1, after: 50 }, { tor: true, ready: 2, after: 300 }, slow]),
    race([{ tor: false, ready: 1, after: 50 }])
  ]);
  near(two, 50, 2);
  near(one, 1050, 1);
  near(pair, 350, 2);
  near(upgraded, 300, 3);
  near(alone, 50, 1);
  console.log('ok');
})();
