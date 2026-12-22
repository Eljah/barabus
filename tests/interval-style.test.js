'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const code = fs.readFileSync(path.join(__dirname, '../site/map.js'), 'utf8');
const ctx = vm.createContext({});
vm.runInContext(code.slice(code.indexOf('const ROAD_STYLE'), code.indexOf('const LANGS')) +
  ';globalThis.roadColor=roadColor;globalThis.intervalRuns=intervalRuns;globalThis.style=ROAD_STYLE;globalThis.offsetPoints=offsetPoints;globalThis.nearestOffsetPiece=nearestOffsetPiece;', ctx);
assert.equal(ctx.roadColor(400,400),'#16824a');
assert.equal(ctx.roadColor(401,400),'#861524');
assert.equal(ctx.roadColor(401,400,true),'#ff1736');
assert.equal(ctx.roadColor(400,400,true),'#20d463');
assert.equal(ctx.style.width,4);
assert.equal(ctx.style.offset,4);
assert.equal(ctx.style.selectedWidth,7);
assert.equal(ctx.style.clickedWidth,11);
const fixture = [[49,55,49.001,55,0,400],[49.001,55,49.002,55,0,400],
 [49.003,55,49.004,55,0,400],[49.004,55,49.005,55,1,401]];
const result = ctx.intervalRuns(fixture,400);
assert.equal(result.within.length,2); // gap must stay open
assert.equal(result.within[0].length,3);
assert.equal(result.outside.length,1);
// A westbound long interval and two independently classified eastbound intervals.
const point=(x,y)=>({x,y});
const directional=[[10,0,0,0,0,650],[0,0,5,0,1,250],[5,0,10,0,2,350]];
const directionalRuns=ctx.intervalRuns(directional,400);
const project=([lat,lon])=>point(lon,lat);
const bounds={south:-100,north:100,west:-100,east:100};
const near=p=>ctx.nearestOffsetPiece(directionalRuns.records,p,project,bounds);
assert.equal(near(point(2,-4))[4],0);
assert.equal(near(point(2,4))[4],1);
assert.equal(near(point(8,4))[4],2);
const east=ctx.offsetPoints([point(0,0),point(10,0)]);
const west=ctx.offsetPoints([point(10,0),point(0,0)]);
assert.equal(east[0].y,4);assert.equal(west[0].y,-4);
assert.equal(ctx.offsetPoints([point(0,0),point(0,-10)])[0].x,4);
assert.equal(ctx.offsetPoints([point(0,0),point(0,10)])[0].x,-4);
const corner=ctx.offsetPoints([point(0,0),point(10,0),point(10,10)]);
assert.ok(Math.abs(corner[1].x-6)<1e-9&&Math.abs(corner[1].y-4)<1e-9);
for(const points of [[point(0,0),point(0,0)],[point(0,0),point(0,0),point(10,0)],[point(0,0),point(10,0),point(0,0)]]){
 const shifted=ctx.offsetPoints(points);assert.equal(shifted.length,points.length);
 shifted.forEach((p,i)=>assert.ok(Number.isFinite(p.x)&&Number.isFinite(p.y)&&Math.hypot(p.x-points[i].x,p.y-points[i].y)<=8+1e-9));
}
for (const file of process.argv.slice(2)) {
 const d = JSON.parse(fs.readFileSync(file,'utf8'));
 const records=ctx.intervalRuns(d.pieces,400).records;
 // Regression: both real routes have direction A without stop 206 and B with it.
 for(const route of ['15','4']){
  const pairs=d.intervals.filter(v=>v.route===route);
  assert.ok(pairs.some(v=>v.direction===route+'A'&&v.fromId==='183'&&v.toId==='185'&&Math.abs(v.length-613.7265)<.01));
  assert.ok(pairs.some(v=>v.direction===route+'B'&&v.fromId==='203'&&v.toId==='206'));
  assert.ok(pairs.some(v=>v.direction===route+'B'&&v.fromId==='206'&&v.toId==='1817'));
  assert.ok(!pairs.some(v=>v.direction===route+'A'&&(v.fromId==='206'||v.toId==='206')));
 }
 // Project the actual road to z16 Web Mercator; the centers of the two
 // visible lanes must return intervals in their own travel directions.
 const scale=256*2**16;
 const merc=([lat,lon])=>point((lon+180)/360*scale,(1-Math.asinh(Math.tan(lat*Math.PI/180))/Math.PI)/2*scale);
 const testBounds={south:55.79,north:55.81,west:49.01,east:49.04};
 for(const [direction,from,to] of [['15A','183','185'],['15B','206','1817']]){
  const idx=d.intervals.findIndex(v=>v.direction===direction&&v.fromId===from&&v.toId===to);
  const record=records.find(r=>r.pieces[0][4]===idx);
  const line=ctx.offsetPoints(record.points.map(merc));const j=Math.floor(line.length/2);
  const midpoint=point((line[j-1].x+line[j].x)/2,(line[j-1].y+line[j].y)/2);
  const match=ctx.nearestOffsetPiece(records,midpoint,merc,testBounds);
  assert.ok(match);const interval=d.intervals[match[4]];
  assert.equal(interval.direction.slice(-1),direction.slice(-1));
  assert.equal(interval.fromId,from);assert.equal(interval.toId,to);
 }
 for (const limit of [200,250,300,400,600,800,1200]) {
  const runs = ctx.intervalRuns(d.pieces,limit);
  assert.equal([...runs.within,...runs.outside].reduce((n,r)=>n+r.length-1,0),d.pieces.length);
  assert.equal(runs.outside.reduce((n,r)=>n+r.length-1,0),d.pieces.filter(p=>p[5]>limit).length);
 }
}
console.log('KICU directed interval display and hit-testing checks passed.');

