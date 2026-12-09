// Run: node firestick-app/tests/later-arcs.test.cjs
// "Show - Arc Name - 18" must not be taken for season 1, episode 18.
const fs = require('fs'), path = require('path'), assert = require('assert');
const src = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/www/index.html'), 'utf8');
const fn = n => { const i = src.search(new RegExp(`^function ${n}\\(`, 'm')); assert(i > 0, n); return src.slice(i, src.indexOf('\n}\n', i) + 3); };
const line = a => { const i = src.indexOf(a); assert(i > 0, a); return src.slice(i, src.indexOf('\n', i)); };
const { verifyStreamMatch, rejectLaterArcs } = new Function(`${line('const TITLE_STOP_WORDS')}\n${line('const NOT_ARC_WORDS')}
  ${['extractTitleTokens', 'wordsAfterTitle', 'rejectLaterArcs', 'stripTechNoise', 'verifyStreamMatch'].map(fn).join('\n')}
  return { verifyStreamMatch, rejectLaterArcs };`)();
const kept = (name, season, episode, files) => {
  const list = files.map(f => ({ f, ...verifyStreamMatch({ fileName: f, rawDesc: f }, { type: 'series', name }, season, episode, season === 1 ? episode : null) }));
  rejectLaterArcs(list);
  return list.filter(s => !s.isWrongEpisode).map(s => s.f);
};
const sao = ['[K] Sword Art Online - 18 - To the World Tree.mkv', 'Sword.Art.Online.S01E18.1080p.mkv'];
assert.deepEqual(kept('Sword Art Online', 1, 18, ['[K] Sword Art Online - Alicization War of Underworld - 18 - Memories.mkv', '[A] Sword Art Online II - 18.mkv', ...sao]), sao);
// A longer official name that S01 sources also use is not a later season
const ds = ['Demon.Slayer.Kimetsu.no.Yaiba.S01E05.mkv', '[X] Demon Slayer - Kimetsu no Yaiba - 05.mkv', '[X] Kimetsu no Yaiba - 05.mkv'];
assert.deepEqual(kept('Demon Slayer', 1, 5, ds), ds);
// Later seasons do carry the arc's name, and a lone source is never thrown out on a guess
assert.deepEqual(kept('Sword Art Online', 3, 18, ['[A] Sword Art Online - Alicization - 18.mkv', 'Sword.Art.Online.S03E18.mkv']).length, 2);
assert.equal(kept('Sword Art Online', 1, 18, ['[A] Sword Art Online - Alicization - 18.mkv']).length, 1);
// A recap numbered 18.5 is not episode 18
assert.equal(verifyStreamMatch({ fileName: '[A] Sword Art Online - 18.5.mkv' }, { type: 'series', name: 'Sword Art Online' }, 1, 18, 18).verifiedMatch, false);
console.log('ok');
