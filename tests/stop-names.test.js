'use strict';
const assert=require('node:assert/strict'), fs=require('node:fs'), vm=require('node:vm'), path=require('node:path');
const dir=path.join(__dirname,'../site');
const map=fs.readFileSync(path.join(dir,'map.js'),'utf8');
const d=JSON.parse(fs.readFileSync(path.join(dir,'stop-names.json'),'utf8'));
assert.equal(d.schema,1);
assert.equal(Object.keys(d.stops).length,d.stats.stops);
assert.equal(Object.values(d.stops).filter(x=>x.tt).length,d.stats.tt);
assert.equal(Object.values(d.stops).filter(x=>x.en).length,d.stats.en);
assert.equal(Object.values(d.stops).filter(x=>!x.outsideStudyArea).length,d.stats.studyAreaStops);
assert.equal(Object.values(d.stops).filter(x=>x.tt&&!x.outsideStudyArea).length,d.stats.studyAreaTt);
for(const id of ['1639','1644'])assert.ok(d.stops[id].outsideStudyArea&&d.stops[id].en,'outside interval endpoint '+id);
assert.equal(d.stats.exact+d.stats['base-name']+d.stats.ambiguous+d.stats.unmatched,d.stats.stops);
for(const [id,s] of Object.entries(d.stops)){
 assert.ok(id&&s.ru);
 if(s.tt){assert.ok(['exact','base-name'].includes(s.match));assert.ok(s.osm.nameTt);assert.ok(s.osm.distanceM<=d.sources.maxDistanceMetres);}
 else assert.ok(['unmatched','ambiguous'].includes(s.match));
}
const ctx=vm.createContext({stopNames:d.stops,lang:'tt',t:key=>key});
vm.runInContext(map.slice(map.indexOf('function stopLabel('),map.indexOf('async function loadStopNames(')),ctx);
assert.equal(ctx.stopLabel('297','fallback'),'Серов урамы');
assert.equal(ctx.stopNameSource('297'),'nameOsm');
const noTatar=Object.entries(d.stops).find(([,x])=>!x.tt);
assert.ok(noTatar);
assert.equal(ctx.stopLabel(noTatar[0],'fallback'),noTatar[1].ru);
assert.equal(ctx.stopNameSource(noTatar[0]),'nameFallback');
assert.equal(ctx.stopLabel('unlisted','fallback'),'fallback');
assert.equal(ctx.stopLabel(null,null),'—');
ctx.lang='en';
assert.equal(ctx.stopLabel(297,'fallback'),d.stops['297'].en);
assert.equal(ctx.stopNameSource(297),'nameNaviEn');
ctx.lang='ru';
assert.equal(ctx.stopLabel(297,'fallback'),d.stops['297'].ru);
assert.equal(ctx.stopNameSource(297),'nameNavi');
ctx.stopNames={};
assert.equal(ctx.stopLabel(297,'fallback'),'fallback');
assert.ok(map.includes("get('stop-names.json?v=2')"));
for(const fragment of ['stopLabel(s[0],s[1])','stopLabel(v.fromId,v.from)','stopLabel(v.toId,v.to)','stopLabel(r.fromId,r.from)','stopLabel(r.toId,r.to)']){
 assert.ok(map.includes(fragment),fragment);
}
assert.equal(map.split('stopLabel(s[0],s[1])').length-1,2,'stop marker and nearest-stop popup');
console.log('Static stop dictionary, provenance, language selection and fallbacks verified:',d.stats);
