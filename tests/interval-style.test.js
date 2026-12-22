'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const code = fs.readFileSync(path.join(__dirname, '../site/map.js'), 'utf8');
const ctx = vm.createContext({});
vm.runInContext(code.slice(code.indexOf('const ROAD_STYLE'), code.indexOf('const LANGS')) +
  ';globalThis.roadColor=roadColor;globalThis.intervalRuns=intervalRuns;globalThis.style=ROAD_STYLE;', ctx);
assert.equal(ctx.roadColor(400,400),'#16824a');
assert.equal(ctx.roadColor(401,400),'#861524');
assert.equal(ctx.roadColor(401,400,true),'#ff1736');
assert.equal(ctx.roadColor(400,400,true),'#20d463');
assert.equal(ctx.style.width,4);
assert.equal(ctx.style.selectedWidth,7);
assert.equal(ctx.style.clickedWidth,11);
const fixture = [[49,55,49.001,55,0,400],[49.001,55,49.002,55,0,400],
 [49.003,55,49.004,55,0,400],[49.004,55,49.005,55,1,401]];
const result = ctx.intervalRuns(fixture,400);
assert.equal(result.within.length,2); // gap must stay open
assert.equal(result.within[0].length,3);
assert.equal(result.outside.length,1);
for (const file of process.argv.slice(2)) {
 const d = JSON.parse(fs.readFileSync(file,'utf8'));
 for (const limit of [200,250,300,400,600,800,1200]) {
  const runs = ctx.intervalRuns(d.pieces,limit);
  assert.equal([...runs.within,...runs.outside].reduce((n,r)=>n+r.length-1,0),d.pieces.length);
  assert.equal(runs.outside.reduce((n,r)=>n+r.length-1,0),d.pieces.filter(p=>p[5]>limit).length);
 }
}
console.log('KICU interval display checks passed.');
