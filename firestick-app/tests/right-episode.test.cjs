// Run: node firestick-app/tests/right-episode.test.cjs
// A play button must never start the stream of another episode.
const fs = require('fs'), path = require('path'), assert = require('assert');
const src = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/www/index.html'), 'utf8');
const slice = (a, b, from = 0) => { const i = src.indexOf(a, from), j = src.indexOf(b, i); assert(i > 0 && j > i, a); return src.slice(i, j); };

const buttons = src.indexOf('Smooth rolling 4-row menu'); // the TV title page's own buttons
const page = new Function(`
  const show = { id: 'tt1', type: 'series', videos: [1, 2].flatMap(season => [1, 2].map(episode => ({ season, episode }))) };
  const activeProfile = { prog: { tt1: { s: 2, ep: 1, t: 600 } } }, played = [], prepared = [];
  let openModalItem = show, openModalFullMeta = show, openModalSeason = 2, item = show;
  let currentModalStreams = [], currentModalStreamsFor = '', currentModalLoadingStreams = true;
  const fetchStreams = async (m, s, e) => [{ url: s + 'x' + e }], patchModalStreamBadges = () => {}, prepareLink = l => prepared.push(l[0].url);
  const playItem = (m, s, e, t, stream) => played.push({ at: s + 'x' + e, t, stream: stream && stream.url });
  const els = { '#dm-play': {}, '#dm-play-start': {} }, $ = k => els[k];
  ${slice('function getSeasonsMap(', '// Where the remote enters')}
  ${slice('function modalTarget(', 'async function openDetailModal(')}
  ${slice("$('#dm-play').onclick", "if ($('#dm-episodes-btn'))", buttons)}
  return { load: () => loadModalStreams(show), play: () => els['#dm-play'].onclick(), start: () => els['#dm-play-start'].onclick(),
    prog: p => { activeProfile.prog = p ? { tt1: p } : {}; }, season: n => { openModalSeason = n; }, played, prepared };`)();

(async () => {
  const last = () => page.played.at(-1);
  await page.load();
  page.play();
  assert.deepStrictEqual(last(), { at: '2x1', t: 600, stream: '2x1' });
  page.start();
  assert.deepStrictEqual(last(), { at: '1x1', t: 0, stream: null }, 'from the beginning: looks up episode 1');

  page.prog({ s: 2, ep: 2, t: 30 }); // autoplay moved on to the next episode
  page.play();
  assert.deepStrictEqual(last(), { at: '2x2', t: 30, stream: null });
  await page.load();
  page.play();
  assert.strictEqual(last().stream, '2x2');

  page.prog(null); page.season(1); // another season, nothing watched yet
  page.play();
  assert.deepStrictEqual(last(), { at: '1x1', t: 0, stream: null });

  const slow = page.load(); page.season(2); await Promise.all([slow, page.load()]);
  assert.strictEqual(page.prepared.at(-1), '2x1');
  assert(!page.prepared.includes('1x1'), 'an answer for the season just left is ignored');
  console.log('ok');
})();
