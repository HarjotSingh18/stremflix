// Run: node firestick-app/tests/cloud-sync.test.cjs
// Two devices on one Stremio account: what is watched on one shows up on the other, and nothing is lost on the way.
const fs = require('fs'), path = require('path'), assert = require('assert');
const src = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/www/index.html'), 'utf8');
const slice = (a, b) => { const i = src.indexOf(a), j = src.indexOf(b, i); assert(i > 0 && j > i, a); return src.slice(i, j); };

const cloud = { docs: new Map(), online: true, session: true };
const stremioFetch = async (url, { body }) => {
  await null;
  if (!cloud.online) throw new Error('offline');
  const q = JSON.parse(body), reply = r => ({ ok: true, json: async () => structuredClone(r) });
  if (!cloud.session) return reply({ error: { code: 1, message: 'Session does not exist' } });
  if (url.endsWith('datastorePut')) { q.changes.forEach(d => cloud.docs.set(d._id, d)); return reply({ result: { success: true } }); }
  return reply({ result: q.all ? [...cloud.docs.values()] : q.ids.map(id => cloud.docs.get(id)).filter(Boolean) });
};
const device = () => new Function('stremioFetch', 'setTimeout', `
  const profile = { id: 'p', prog: {}, seen: {}, list: {} }, state = { stremioAccount: { authKey: 'k' }, profiles: [profile] }, toasts = [], shown = [];
  let activeProfile = profile, homeNeedsRefresh = false, activeTab = 'home', openModalItem = null, launchPending = false;
  const window = {}, document = { querySelectorAll: () => [row] }, row = { __isContinue: true }, IS_NATIVE_FIRESTICK = false;
  const populateShelfSlot = (sec, items) => shown.push(items.map(i => i.id)), toast = t => toasts.push(t), save = () => {}, saveNow = save, renderView = save;
  const upsertTasteItem = save, recordWatchEngagement = save, $ = () => ({ classList: { contains: () => true } });
  ${slice('let lastCloudLibraryPullAt', 'async function addCustomAddon(')}
  ${slice('const compactItem = ', '// The player also saves its position natively')}
  ${slice('const runtimeSec = ', '// Native Firestick ExoPlayer calls this')}
  return { profile, toasts, shown, pull: () => pullStremioLibrarySync(true), push: (item, c) => pushStremioLibraryItem(profile, item, c), sent: () => cloudPushes,
    watch: (item, s, ep, t, dur, at) => { recordProgress(profile, item, s, ep, t, dur, at); return cloudPushes; },
    external: (...a) => { window.__onExternalProgress(...a); return cloudPushes; } };`)(stremioFetch, fn => setImmediate(fn));

(async () => {
  const tv = device(), mac = device(), show = { id: 'tt1', type: 'series', name: 'Show' }, film = { id: 'tt2', type: 'movie', name: 'Film', runtime: '2h 0min' };
  const t0 = Date.now() - 3_600_000;

  await tv.watch(show, 2, 3, 900, 2700, t0);
  await mac.pull();
  assert.deepStrictEqual([mac.profile.prog.tt1.s, mac.profile.prog.tt1.ep, mac.profile.prog.tt1.t], [2, 3, 900]);
  assert.deepStrictEqual(mac.shown, [['tt1']], 'Continue Watching is redrawn at once');
  await mac.pull();
  assert.strictEqual(mac.shown.length, 1, 'nothing new, nothing redrawn');

  // Stremio's own fields survive, and watching something does not take it out of the library
  Object.assign(cloud.docs.get('tt1'), { removed: false, temp: false }).state.watched = 'bitfield';
  await tv.watch(show, 2, 3, 1200, 2700, t0 + 60_000);
  assert.strictEqual(cloud.docs.get('tt1').state.watched, 'bitfield');
  assert.strictEqual(cloud.docs.get('tt1').removed, false);

  // Opening it on the Mac without having synced must not wipe the TV's position
  mac.push(show, { season: 2, episode: 3, posSec: 0, durSec: 3600, started: true }); await mac.sent();
  assert.strictEqual(cloud.docs.get('tt1').state.timeOffset, 1_200_000);
  await tv.pull();
  assert.strictEqual(tv.profile.prog.tt1.t, 1200);

  // The Mac's player reports where it stopped; an older report from the TV does not win over it
  mac.profile.prog.tt1 = { item: show, s: 2, ep: 3, t: 1200, dur: 2700, updatedAt: Date.now() };
  await mac.external('tt1', 2, 3, 2000, 0, Date.now() + 5000);
  await tv.watch(show, 2, 3, 1300, 2700, t0 + 90_000);
  assert.strictEqual(cloud.docs.get('tt1').state.timeOffset, 2_000_000);
  await tv.pull();
  assert.strictEqual(tv.profile.prog.tt1.t, 2000);

  // Watched while offline: sent with the next sync
  cloud.online = false;
  await tv.watch(film, null, null, 600, 7200);
  assert(!cloud.docs.has('tt2'));
  cloud.online = true;
  await tv.pull(); await tv.sent();
  await mac.pull();
  assert.strictEqual(mac.profile.prog.tt2.t, 600);

  // Removing from Continue Watching, finishing, and My List reach the other device
  mac.push(film, { clearedProgress: true, at: Date.now() + 5000 }); await mac.sent();
  await tv.pull();
  assert(!tv.profile.prog.tt2);
  await tv.watch(show, 2, 3, 2690, 2700, Date.now() + 9000);
  await mac.pull();
  assert(!mac.profile.prog.tt1 && mac.profile.seen.tt1['2-3'].t === 2690);
  tv.push(film, { inList: true }); await tv.sent(); await mac.pull();
  assert(mac.profile.list.tt2);
  tv.push(film, { inList: false }); await tv.sent(); await mac.pull();
  assert(!mac.profile.list.tt2);

  // An unknown length is guessed from the title, and never counts as finished
  await mac.external('tt9', 1, 1, 5000, 0, Date.now()); // not a title it knows
  mac.profile.prog.tt3 = { item: { ...show, id: 'tt3' }, s: 1, ep: 1, t: 0, dur: 3600, updatedAt: 1 };
  await mac.external('tt3', 1, 1, 5000, 0, Date.now());
  assert.strictEqual(mac.profile.prog.tt3.t, 5000);

  cloud.session = false;
  assert.strictEqual(await mac.pull(), false);
  assert.match(mac.toasts.at(-1), /sign-in has expired/);
  console.log('ok');
})().catch(e => { console.error(e); process.exit(1); });
