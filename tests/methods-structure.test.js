// Static regression test: all three methodology editions must stay structurally equivalent.
const {readFileSync} = require('node:fs');
const assert = require('node:assert/strict');
const {join} = require('node:path');
const html = readFileSync(join(__dirname, '../site/methods.html'), 'utf8');
const languages = ['tt','en','ru'];
const expectedSections = ['scope','sources','houses','transit','graph','routing','walking-norms','roads','intervals','results','limits'];
const ids = [...html.matchAll(/\bid="([^"]+)"/g)].map(m => m[1]);
assert.equal(ids.length,new Set(ids).size);
let reference;
for (const lang of languages) {
  const article = html.match(new RegExp('<article lang="'+lang+'"[^>]*>([\\s\\S]*?)</article>'));
  assert.ok(article, lang);
  const body = article[1];
  assert.deepEqual([...body.matchAll(/data-section="([^"]+)"/g)].map(m=>m[1]), expectedSections);
  const tables = [...body.matchAll(/<table>([\s\S]*?)<\/table>/g)].map(m=>[...m[1].matchAll(/<tbody>([\s\S]*?)<\/tbody>/g)][0][1].match(/<tr>/g).length);
  assert.equal(tables.length,6);
  const formulas = [...body.matchAll(/<div class="equation" role="math">([\s\S]*?)<\/div>/g)].map(m=>m[1]);
  assert.equal(formulas.length,8);
  const links = [...body.matchAll(/href="(https:[^"]+)"/g)].map(m=>m[1]);
  const toc = [...body.matchAll(/href="#([^"]+)"/g)].map(m=>m[1]);
  assert.deepEqual(toc, expectedSections.map(s=>lang+'-'+s));
  for(const id of toc)assert.ok(ids.includes(id));
  const paragraphs=(body.match(/<p>/g)||[]).length;
  const signature={tables,formulas,links,paragraphs};
  if(reference)assert.deepEqual(signature,reference,lang+' content parity');
  else reference=signature;
  assert.equal(article[0].startsWith('<article lang="'+lang+'" id="article-'+lang+'" hidden'),lang!=='tt');
  assert.ok(html.includes('href="?lang='+lang+'"'));
}
assert.ok(!html.includes('[['));
console.log('BARABUS methodology: language parity, 11 sections, 6 tables, 8 equations, source links and anchors verified.');
