// Run: node firestick-app/tests/addon-text.test.cjs
// Text from an addon must never run as code or become markup.
const fs = require('fs'), path = require('path'), assert = require('assert');
const src = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/www/index.html'), 'utf8');
const slice = (a, b) => { const i = src.indexOf(a), j = src.indexOf(b, i); assert(i > 0 && j > i, a); return src.slice(i, j); };
const { esc, swapForText, getSeasonsMap } = new Function(`${slice('const esc = ', 'const IS_NATIVE_FIRESTICK')}
  ${slice('function getSeasonsMap(', '// Where the remote enters')}
  return { esc, swapForText, getSeasonsMap };`)();

// What the browser does with onerror="…": undo the escaping, then run it
const unesc = s => s.replace(/&quot;/g, '"').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&');
for (const name of ["Schitt's Creek", `'+(globalThis.hacked=1)+'`, `"+(globalThis.hacked=1)+"`, `\\"+(globalThis.hacked=1)+"`, '<img src=x onerror=hacked()>']) {
  const attr = swapForText('div class=hero-logo-text', name);
  assert(!attr.includes('"'), 'stays inside the attribute');
  const img = {};
  new Function(unesc(attr)).call(img);
  assert.strictEqual(img.outerHTML, `<div class=hero-logo-text>${esc(name)}</div>`);
}
assert.strictEqual(globalThis.hacked, undefined, 'a title ran as code');
assert(!/on\w+="[^"\n]*'[^'"\n]*\$\{esc\((?!fallbackSrc|posterFallback)/.test(src), 'esc() is not enough inside an onerror string: use swapForText');

const eps = getSeasonsMap({ videos: [{ season: 1, episode: '2' }, { season: 1, episode: '<img src=x onerror=hacked()>' }] }).get(1);
assert.deepStrictEqual(eps.map(v => v.episode), [0, 2]);
console.log('ok');
