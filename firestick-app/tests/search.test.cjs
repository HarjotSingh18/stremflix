// Run: node firestick-app/tests/search.test.cjs
// Search should put the title you meant first, despite typos, missing spaces and short forms.
const fs = require('fs'), path = require('path'), assert = require('assert');
const src = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/www/index.html'), 'utf8');
const fn = n => { const i = src.search(new RegExp(`^function ${n}\\(`, 'm')); assert(i > 0, n); return src.slice(i, src.indexOf('\n}\n', i) + 3); };
const line = a => { const i = src.indexOf(a); assert(i > 0, a); return src.slice(i, src.indexOf('\n', i)); };
const profile = { prog: {}, list: {} };
const { titleMatchScore, rankSearchResults, searchNorm, SEARCH_SHORT_FORMS } = new Function('activeProfile', 'isKidFriendly',
  `${line('const SEARCH_SHORT_FORMS')}\n${line('const searchNorm')}\n${['editDistance', 'titleMatchScore', 'rankSearchResults'].map(fn).join('\n')}
  return { titleMatchScore, rankSearchResults, searchNorm, SEARCH_SHORT_FORMS };`)(profile, () => true);
const t = (name, id = name) => ({ id, name, poster: 'p' });
const first = (q, lists, guesses) => rankSearchResults([q], lists, guesses).items[0]?.name;

// Every typed word found, typos, swapped letters, half-typed last word, missing space
for (const [q, title] of [['braking bad', 'Breaking Bad'], ['swrod art online', 'Sword Art Online'], ['the walking ded', 'The Walking Dead'], ['stranger th', 'Stranger Things'], ['spiderman', 'Spider-Man']])
  assert(titleMatchScore(searchNorm(q), title) >= 40, q);
assert(titleMatchScore(searchNorm('breaking bad'), 'El Camino') < 40);
assert.equal(SEARCH_SHORT_FORMS.lotr, 'lord of the rings');

// Movies no longer all come before shows: the addon's own first pick of each list leads, a closer title wins the tie
assert.equal(first('breaking bad', [[t('El Camino'), t('Ismo: Breaking Bad English')], [t('Breaking Bad')]]), 'Breaking Bad');
assert.equal(first('squid', [[t('The Squid and the Whale')], [t('Squid Game')]]), 'Squid Game');
// A typo the addons miss is caught from titles already loaded on the home screen
assert.equal(first('the ofice', [[t('Oficer')]], [t('The Office')]), 'The Office');
// Something you watch goes first
profile.prog.x = { item: t('Bluey', 'x') };
assert.equal(first('blue', [[t('Blue Beetle'), t('Bluey', 'x')]]), 'Bluey');
// Titles that match nothing are dropped once something does match
assert.deepEqual(rankSearchResults(['jjk'], [[t('Dog and Cat')], [t('Jujutsu Kaisen')]]).items.length, 2); // no match at all: keep what the addon sent
assert.deepEqual(rankSearchResults(['dune'], [[t('Dog and Cat'), t('Dune')]]).items.map(m => m.name), ['Dune']);
console.log('ok');
