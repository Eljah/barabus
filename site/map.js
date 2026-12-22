'use strict';
const $=id=>document.getElementById(id), params=new URLSearchParams(location.search);
let ROOT=location.pathname.startsWith('/yomgaq/')?'/barabus/':'./';
// Match the KICU road layer's screen-space palette and stroke widths.
const ROAD_STYLE=Object.freeze({ok:'#16824a',bad:'#861524',selectedOk:'#20d463',selectedBad:'#ff1736',width:4,offset:4,selectedWidth:7,clickedWidth:11,opacity:.94});
function roadColor(length,limit,selected=false){return length>limit?(selected?ROAD_STYLE.selectedBad:ROAD_STYLE.bad):(selected?ROAD_STYLE.selectedOk:ROAD_STYLE.ok)}
function stopRadius(z){return z<14?2.5:z<16?3.5:4.5}
// Join the precomputed pieces only when they are contiguous and belong to the same interval.
// Never bridge gaps in the eligible KICU road network.
function intervalRuns(pieces,limit){
 const within=[],outside=[],records=[];let id=-1,last=null,run=null,record=null;
 for(const p of pieces){
  const a=[p[1],p[0]],b=[p[3],p[2]],contiguous=last&&Math.abs(last[0]-a[0])<1e-9&&Math.abs(last[1]-a[1])<1e-9;
  if(p[4]!==id||!contiguous){
   run=[a,b];(p[5]>limit?outside:within).push(run);
   record={points:run,pieces:[],south:a[0],north:a[0],west:a[1],east:a[1]};records.push(record);
  }else run.push(b);
  record.pieces.push(p);record.south=Math.min(record.south,b[0]);record.north=Math.max(record.north,b[0]);
  record.west=Math.min(record.west,b[1]);record.east=Math.max(record.east,b[1]);id=p[4];last=b;
 }
 return {within,outside,records};
}
// Screen y increases downward: the right normal of (dx,dy) is (-dy,dx).
// Keep the original vertex count (even coincident vertices) and cap sharp-join miters.
function offsetPoints(points,offset=ROAD_STYLE.offset){
 const normals=[];
 for(let i=1;i<points.length;i++){const dx=points[i].x-points[i-1].x,dy=points[i].y-points[i-1].y,len=Math.hypot(dx,dy);normals.push(len>1e-9?{x:-dy/len,y:dx/len}:null)}
 const next=[];let n=null;
 for(let i=points.length-1;i>=0;i--){n=normals[i]||n;next[i]=n}
 let prev=null;
 return points.map((p,i)=>{
  prev=normals[i-1]||prev;const following=next[i],a=prev||following,b=following||prev;
  if(!a)return {x:p.x,y:p.y};
  const mx=a.x+b.x,my=a.y+b.y,len=Math.hypot(mx,my);
  if(len<1e-6)return {x:p.x+offset*b.x,y:p.y+offset*b.y};
  const ux=mx/len,uy=my/len,scale=offset/Math.max(.5,ux*b.x+uy*b.y);
  return {x:p.x+ux*scale,y:p.y+uy*scale};
 });
}
function distSeg(p,a,b){let dx=b.x-a.x,dy=b.y-a.y,q=((p.x-a.x)*dx+(p.y-a.y)*dy)/(dx*dx+dy*dy||1);q=Math.max(0,Math.min(1,q));return Math.hypot(p.x-a.x-dx*q,p.y-a.y-dy*q)}
// Use exactly the same shifted runs for hit-testing as for the visible strokes.
function nearestOffsetPiece(records,p,project,bounds,radius=15){
 let best=radius,found=null;
 for(const r of records){
  if(r.south>bounds.north||r.north<bounds.south||r.west>bounds.east||r.east<bounds.west)continue;
  const shifted=offsetPoints(r.points.map(project));
  for(let i=0;i<r.pieces.length;i++){
   const d=distSeg(p,shifted[i],shifted[i+1]),s=r.pieces[i];
   if(d<best-1e-6||(found&&Math.abs(d-best)<1e-6&&s[5]>found[5])){best=d;found=s}
  }
 }
 return found;
}

const LANGS={
tt:{nameSource:'Исем чыганагы',nameOsm:'OpenStreetMap (name:tt)',nameNavi:'Navi (русча исем)',nameNaviEn:'Navi (инглизчә транслитерация)',nameFallback:'Navi (татарча исем расланмаган)',subtitle:'Тукталышларга кадәр юл',access:'Барып җитү',spacing:'Тукталыш аралары',profile:'Юл челтәре',view:'Карта катламы',threshold:'Җәяү юл чиге',method:'Араларны исәпләү',intervalNorm:'Араның чиге',stops:'Гамәлдәге тукталышлар',opacity:'Катлам ачыклыгы',base:'Төп карта',none:'Төп картасыз',longest:'Иң озын аралар',methods:'Исәпләү ысуллары',projects:'YOMGAQ',loading:'Йөкләнә…',all:'Тротуар + юл кырые + туфрак',road:'Тротуар + юл кырые',soil:'Тротуар + туфрак',sidewalk:'Тротуар гына',car:'Автомобиль (чагыштыру)',catchment:'Иң якын тукталыш (төсләр)',distance:'Ераклык чиге (яшел / кызыл)',corridor:'Бер юнәлештәге барлык тукталышлар',route:'Һәр маршрут аерым',within:'Чик эчендә',outside:'Чиктән тыш',unreach:'Юл юк яки бәйләнмәгән',pt:'Тукталыш',sources:'OSM / Navi',weights:'Фатир-эквивалент',reachable:'Җитеп була',total:'Барлыгы',known:'Мәгълүм фатирлар',mean:'Уртача юл',connected:'Челтәрдә тукталыш',cat:'Йорт төре буенча норма',inter:'Маршрут аралары',bad:'Чиктән озынрак',metres:'м',pairs:'Тикшерелмәгән парлар',distanceNote:'Төсләр иң кыска юлның тукталыштан ераклыгын күрсәтә. Йорттагы авырлык подъездларга бүленә.',catchNote:'Бер төс — бер тукталыш. Калынлык — шул ботактан узучы фатир-эквивалентлар.',intervalNote:'Ара хәрәкәт юнәлеше буенча үлчәнә. Каршы юнәлешләр аерым сызыклар белән, хәрәкәтнең уң ягында күрсәтелә. Юллар КИЧҮ кагыйдәсе буенча сайлана. Кабатланган маршрутлар урам озынлыгы түгел.',carNote:'Автомобиль юлы — чагыштыру гына; җәяү нормасы кулланылмый.',loadFail:'Мәгълүматны йөкләп булмады',noData:'Бу урында исәпләнгән объект юк',house:'Йорт',door:'Керү',stop:'Тукталыш',from:'Башы',to:'Ахыры',length:'Ара',matched:'КИЧҮ юл өлеше',mode:'Маршрут',direction:'Юнәлеш',nearest:'Иң якын тукталыш',status:'Челтәргә бәйләнеш',withinNorm:'Чик эчендә',catalog:'Каталог',osm:'OSM',fallback:'Бер шартлы фатир',date:'OSM һәм транспорт срезы'},
ru:{nameSource:'Источник названия',nameOsm:'OpenStreetMap (name:tt)',nameNavi:'Navi (русское название)',nameNaviEn:'Navi (английская транслитерация)',nameFallback:'Navi (татарское название не подтверждено)',subtitle:'Доступность остановок',access:'До остановок',spacing:'Между остановками',profile:'Профиль сети',view:'Отображение',threshold:'Пешеходный порог',method:'Расчёт интервалов',intervalNorm:'Верхняя граница',stops:'Действующие остановки',opacity:'Прозрачность слоя',base:'Подложка',none:'Без подложки',longest:'Самые длинные интервалы',methods:'Методики',projects:'YOMGAQ',loading:'Загрузка…',all:'Тротуар + обочина + грунт',road:'Тротуар + обочина',soil:'Тротуар + грунт',sidewalk:'Только тротуар',car:'Автомобиль (сравнение)',catchment:'Ближайшая остановка (цвет)',distance:'Дальность пути (зелёный / красный)',corridor:'Все остановки попутного направления',route:'По каждому маршруту отдельно',within:'В пределах порога',outside:'Дальше порога',unreach:'Нет пути / не привязан',pt:'Остановка',sources:'OSM / Navi',weights:'Квартиро-эквиваленты',reachable:'Достижимы',total:'Всего',known:'Известный квартирный вес',mean:'Среднее расстояние',connected:'Привязанные остановки',cat:'В пределах порога по типу дома (оценка)',inter:'Интервалы на маршрутах',bad:'Длиннее порога',metres:'м',pairs:'Непроверенные пары',distanceNote:'Цвет участка меняется в точке достижения порога от остановки. Вес дома разделён между входами.',catchNote:'Один цвет — одна остановка. Толщина — квартирный вес, проходящий по ветви кратчайших путей.',intervalNote:'Длина вдоль направления движения. Встречные направления показаны раздельно, справа по ходу движения. Классы дорог как в КИЧҮ. Повторяющиеся интервалы разных линий не равны уникальной длине улиц.',carNote:'Автомобильный путь — только сравнение; пешеходные нормативы неприменимы.',loadFail:'Не удалось загрузить данные',noData:'Нет рассчитанного объекта поблизости',house:'Дом',door:'Вход',stop:'Остановка',from:'Начало',to:'Конец',length:'Длина интервала',matched:'Часть на дорогах КИЧҮ',mode:'Маршрут',direction:'Направление',nearest:'Ближайшая остановка',status:'Привязка к сети',withinNorm:'В пределах порога',catalog:'Кодификатор',osm:'OSM',fallback:'Одна условная квартира',date:'Срез OSM / транспорта'},
en:{nameSource:'Name source',nameOsm:'OpenStreetMap (name:tt)',nameNavi:'Navi (Russian name)',nameNaviEn:'Navi (Latin transliteration)',nameFallback:'Navi (Tatar name not confirmed)',subtitle:'Transit stop accessibility',access:'To stops',spacing:'Stop spacing',profile:'Network profile',view:'Map layer',threshold:'Walking limit',method:'Spacing model',intervalNorm:'Upper limit',stops:'Active stops',opacity:'Layer opacity',base:'Basemap',none:'No basemap',longest:'Longest intervals',methods:'Methodology',projects:'YOMGAQ',loading:'Loading…',all:'Sidewalk + verge + ground',road:'Sidewalk + verge',soil:'Sidewalk + ground',sidewalk:'Sidewalk only',car:'Car (comparison)',catchment:'Nearest stop (color)',distance:'Walking distance (green/red)',corridor:'All stops along travel direction',route:'Each route separately',within:'Within limit',outside:'Beyond limit',unreach:'Unreachable / unattached',pt:'Stop',sources:'OSM / Navi',weights:'Apartment equivalents',reachable:'Reachable',total:'Total',known:'Known flat weight',mean:'Mean distance',connected:'Connected stops',cat:'Within home-category limit (screening)',inter:'Route intervals',bad:'Above limit',metres:'m',pairs:'Unverified pairs',distanceNote:'A path changes color at the selected distance from its stop. Home weights are divided over entrances.',catchNote:'One color per stop; line width is apartment demand using the shortest-path branch.',intervalNote:'Length along the direction of travel. Opposing directions are separate strokes, offset to the right of travel. KICU road eligibility. Overlapping route intervals are not unique street length.',carNote:'Driving comparison only; walking standards do not apply.',loadFail:'Could not load data',noData:'No calculated object nearby',house:'House',door:'Entrance',stop:'Stop',from:'From',to:'To',length:'Interval length',matched:'On KICU roads',mode:'Route',direction:'Direction',nearest:'Nearest stop',status:'Network attachment',withinNorm:'Within limit',catalog:'Codificator',osm:'OSM',fallback:'One assumed flat',date:'OSM / transit snapshot'}
};
let spacingRuns=[];
let lang=LANGS[params.get('lang')]?params.get('lang'):'tt', mode=params.get('mode')==='spacing'?'spacing':'access', manifest, overlay, detail, selected, markerLayer=L.layerGroup(),highlight=L.layerGroup(), epoch=0;
const t=k=>LANGS[lang][k]||k;
const fmt=n=>Number(n).toLocaleString(lang==='tt'||lang==='ru'?'ru-RU':'en-US',{maximumFractionDigits:1});
const profiles=['all','road','soil','sidewalk','car'];
const thresholds=[150,200,250,300,400,500,600,700,800,1200];
const walkNorms=[[500,'СП 42.13330.2026 · 8.83 · МКД'],[800,'СП 42.13330.2026 · 8.83 · ИЖД'],[400,'СП 42.13330.2026 · 8.83 · climate scenario'],[700,'СП 42.13330.2026 · 8.83 · ИЖД climate scenario'],[300,'СП 42.13330.2016 · 11.24 · historical scenario'],[600,'СП 42.13330.2016 · low-rise scenario'],[150,'СП 42.13330.2026 · 8.83 · medical only']];
const gapNorms=[[400,'СП 396.1325800.2018 · 6.9 / ГОСТ Р 72912-2026 · 6.1 (300–400)'],[300,'СП 396 · 6.9 / ГОСТ Р 72912 · 6.1 (200–300)'],[600,'СП 42.13330.2026 · 8.85 / СП 396 · 6.9 / ГОСТ Р 72912 (400–600)'],[250,'СП 396 · 6.9 (250–300) · scenario'],[200,'ГОСТ Р 72912 · 6.1 (200–300) · scenario'],[800,'СП 42 · 8.85 (800–1200) · scenario'],[1200,'СП 42 · 8.85 (800–1200)']];

function opt(el,items,initial){let before=el.value;el.replaceChildren(...items.map(([v,s])=>{let o=document.createElement('option');o.value=v;o.textContent=s;return o}));el.value=[...el.options].some(o=>o.value===before)?before:initial}
function localize(){
 document.documentElement.lang=lang;$('lang').value=lang;for(const e of document.querySelectorAll('[data-t]'))e.textContent=t(e.dataset.t);
 opt($('profile'),profiles.map(p=>[p,t(p)]),params.get('profile')||'all');
 opt($('view'),[['catchment',t('catchment')],['distance',t('distance')]],params.get('view')||'distance');
 opt($('threshold'),walkNorms.map(([v,s])=>[v,v+' '+t('metres')+' · '+s]),'500');
 opt($('method'),[['corridor',t('corridor')],['route',t('route')]],'corridor');
 opt($('intervalNorm'),gapNorms.map(([v,s])=>[v,v+' '+t('metres')+' · '+s]),'400');
 $('methods').href='methods.html?lang='+lang;
}
const map=L.map('map',{zoomControl:false,minZoom:8,maxZoom:19,preferCanvas:true}).setView([55.795,49.125],12);
// Keep attribution text-only when the vendored Leaflet bundle is upgraded.
map.attributionControl.setPrefix('<a href="https://leafletjs.com" title="A JavaScript library for interactive maps">Leaflet</a>');
L.control.zoom({position:'topright'}).addTo(map);L.control.scale({imperial:false,position:'bottomright'}).addTo(map);
// Both modes use exactly the same ad-free OSM XYZ basemap as KICU.
const basemaps={xyz:L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png',{maxZoom:19,attribution:'© <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors'})};
let baseLayer=basemaps.xyz.addTo(map);
$('base').onchange=()=>{if(baseLayer)map.removeLayer(baseLayer);baseLayer=basemaps[$('base').value];if(baseLayer)baseLayer.addTo(map).bringToBack()};
const intervalPane=map.createPane('intervalPane');intervalPane.style.zIndex='420';intervalPane.style.pointerEvents='none';
const intervalRenderer=L.canvas({pane:'intervalPane'});
// Leaflet 1.9.4: project at full floating-point resolution, then offset in pixels.
// Extend bounds with the displaced points so clipping and canvas redraws stay correct.
function projectLayerPoint(latlng){return map.project(latlng,map.getZoom()).subtract(map.getPixelOrigin())}
const DirectionalPolyline=L.Polyline.extend({
 _projectLatlngs:function(latlngs,result,projectedBounds){
  if(!latlngs.length)return;
  if(latlngs[0] instanceof L.LatLng){
   const ring=offsetPoints(latlngs.map(projectLayerPoint)).map(p=>L.point(p.x,p.y));
   for(const p of ring)projectedBounds.extend(p);
   result.push(ring);
  }else for(const child of latlngs)this._projectLatlngs(child,result,projectedBounds);
 }
});
function directedPolyline(lines,options){return new DirectionalPolyline(lines,{...options,smoothFactor:0})}

const selectionPane=map.createPane('selectionPane');selectionPane.style.zIndex='550';selectionPane.style.pointerEvents='none';
const selectionRenderer=L.canvas({pane:'selectionPane'});
const stopPane=map.createPane('stopPane');stopPane.style.zIndex='560';const stopRenderer=L.svg({pane:'stopPane'});
markerLayer.addTo(map);highlight.addTo(map);
map.on('zoomend',()=>{if(mode==='spacing')markerLayer.eachLayer(m=>m.setRadius(stopRadius(map.getZoom())))});
map.on('popupclose',()=>highlight.clearLayers());
const cache=new Map(), indices=new Map(), details=new Map();
async function get(url){let r=await fetch(url);if(!r.ok)throw Error(r.status+' '+url);return r}
// Stop-name metadata is local to the frontend, not the computed tile/detail host.
let stopNames=Object.create(null);
function stopLabel(id,fallback){
 const entry=Object.hasOwn(stopNames,String(id))?stopNames[String(id)]:null;
 return entry?.[lang]||entry?.ru||fallback||'—';
}
function stopNameSource(id){
 const entry=Object.hasOwn(stopNames,String(id))?stopNames[String(id)]:null;
 if(lang==='tt')return entry?.tt?t('nameOsm'):t('nameFallback');
 if(lang==='en'&&entry?.en)return t('nameNaviEn');
 return t('nameNavi');
}
async function loadStopNames(){
 try{
   const data=await get('stop-names.json?v=2').then(r=>r.json());
   if(data.schema!==1||!data.stops||typeof data.stops!=='object')throw Error('Invalid stop-name dictionary');
   stopNames=data.stops;
 }catch(e){console.warn('Stop names unavailable, using original names',e)}
}
function buffered(url){if(!cache.has(url)){cache.set(url,get(url).then(r=>r.arrayBuffer()).catch(e=>{cache.delete(url);throw e}));if(cache.size>18)cache.delete(cache.keys().next().value)}return cache.get(url)}
function index(layer){if(!indices.has(layer))indices.set(layer,get(ROOT+'tiles/'+layer+'/index.json').then(r=>r.json()).catch(e=>{indices.delete(layer);throw e}));return indices.get(layer)}
async function zip(key){if(!details.has(key)){details.set(key,(async()=>{const paths=await get(ROOT+'details/'+key+'.parts.json').then(r=>r.json()), b=await Promise.all(paths.map(f=>get(ROOT+'details/'+f).then(r=>r.arrayBuffer())));const ds=new DecompressionStream('gzip');return new Response(new Blob(b).stream().pipeThrough(ds)).json()})().catch(e=>{details.delete(key);throw e}));if(details.size>3)details.delete(details.keys().next().value)}return details.get(key)}
function recolor(ctx,limit){
 const im=ctx.getImageData(0,0,256,256),a=im.data;
 for(let i=0;i<a.length;i+=4){if(!a[i+3])continue;let r=a[i],g=a[i+1],band=Math.round(r/16)-1;
  if(r>=235){a[i]=112;a[i+1]=114;a[i+2]=121;continue}
  if(r===0&&g===192){a[i]=24;a[i+1]=49;a[i+2]=57;continue}
  let ok=band>=0&&band<thresholds.length&&thresholds[band]<=limit;
  a[i]=ok?15:220;a[i+1]=ok?145:45;a[i+2]=ok?82:44;
 }ctx.putImageData(im,0,0)
}
const PackLayer=L.GridLayer.extend({initialize:function(layer,limit,options){this.layer=layer;this.limit=limit;L.GridLayer.prototype.initialize.call(this,options)},createTile:function(c,done){
 const canvas=document.createElement('canvas');canvas.width=canvas.height=256;
 (async()=>{let idx=await index(this.layer),e=idx.zooms[c.z]?.[c.x+'/'+c.y];if(!e){done(null,canvas);return}
 const [pack,off,len]=e,b=await buffered(ROOT+'tiles/'+this.layer+'/'+c.z+'-'+pack+'.bin');
 if(off+len>b.byteLength)throw Error('Corrupt tile index');
 const bitmap=await createImageBitmap(new Blob([b.slice(off,off+len)],{type:'image/png'}));let ctx=canvas.getContext('2d',{willReadFrequently:true});ctx.drawImage(bitmap,0,0);bitmap.close();if(this.limit!==null)recolor(ctx,this.limit);done(null,canvas)
 })().catch(e=>{console.error(e);done(e,canvas);$('status').textContent=t('loadFail')});return canvas}});
function label(col,name){return '<div class="key"><i style="background:'+col+'"></i>'+name+'</div>'}
function stat(k,n){return '<div class="stat"><span>'+t(k)+'</span><b>'+n+'</b></div>'}
function limit(){return Number($(mode==='access'?'threshold':'intervalNorm').value)}
function state(){
 const p=$('profile').value, norm=limit();
 $('access').setAttribute('aria-pressed',mode==='access');$('spacing').setAttribute('aria-pressed',mode==='spacing');
 $('accessControls').hidden=mode!=='access';$('intervalControls').hidden=mode!=='spacing';$('longest').hidden=mode!=='spacing';
 $('walkingNorm').hidden=p==='car';$('view').disabled=p==='car';
 if(p==='car')$('view').value='catchment';
 if(!manifest)return;
 $('date').textContent=t('date')+': '+(manifest.osmTimestamp||'')+' · '+(manifest.transportObservedAt||'');
 if(mode==='access'){
  const s=manifest.profiles[p];let within=0;for(let i=0;i<thresholds.length;i++)if(thresholds[i]<=norm)within+=s.bands[i];
  const good=s.weight?within/s.weight*100:0,bad=s.weight?(s.reachable-within)/s.weight*100:0,un=s.weight?s.unreachable/s.weight*100:0;
  $('legend').innerHTML=$('view').value==='distance'?label('#0f9152',t('within'))+label('#dc2d2c',t('outside'))+label('#777',t('unreach')):label('linear-gradient(90deg,#e97740,#3794ca,#8d62c1,#3fa571)',t('nearest'))+label('#777',t('unreach'));
  $('note').textContent=p==='car'?t('carNote'):$('view').value==='distance'?t('distanceNote'):t('catchNote');
  $('metrics').innerHTML=(p==='car'?'<div class="big">'+fmt(100*s.reachable/s.weight)+'%</div><div class="fine">'+t('reachable')+'</div>':'<div class="big">'+fmt(good)+'%</div><div class="fine">'+t('withinNorm')+' · '+norm+' '+t('metres')+'</div><div class="bar"><span style="width:'+good+'%;background:#0f9152"></span><span style="width:'+bad+'%;background:#dc2d2c"></span><span style="width:'+un+'%;background:#777"></span></div>')+stat('weights',fmt(s.weight))+stat('known',fmt(s.knownWeight))+stat('reachable',fmt(s.reachable))+stat('unreach',fmt(s.unreachable))+stat('mean',fmt(s.meanDistance)+' '+t('metres'))+stat('connected',s.connectedStops+' / '+s.stopCount)+(p==='car'?'':stat('cat',fmt(s.withinCategoryNorm)));
 } else {
  const s=manifest.intervals[$('method').value], v=s.limits.find(x=>x.m===norm);
  $('legend').innerHTML=label(ROAD_STYLE.ok,t('within'))+label(ROAD_STYLE.bad,t('outside'));
  $('note').textContent=t('intervalNote');
  $('metrics').innerHTML='<div class="big">'+fmt(v?.exceeding??0)+'</div><div class="fine">'+t('bad')+' · '+norm+' '+t('metres')+'</div>'+stat('inter',fmt(s.intervals))+stat('pairs',fmt(s.unmatchedStopPairs));
 }
}
function intervalOverlay(d){
 const runs=intervalRuns(d.pieces,limit()),style={pane:'intervalPane',renderer:intervalRenderer,interactive:false,weight:ROAD_STYLE.width,opacity:Number($('opacity').value),lineCap:'round',lineJoin:'round'};
 spacingRuns=runs.records;
 // Each travel direction has its own right-offset 4px stroke. Only coincident
 // same-direction violations override shorter intervals; opposite lanes remain distinct.
 return L.featureGroup([directedPolyline(runs.within,{...style,color:ROAD_STYLE.ok}),directedPolyline(runs.outside,{...style,color:ROAD_STYLE.bad})]).addTo(map);
}
function setOverlayOpacity(){const value=Number($('opacity').value);if(overlay?.setOpacity)overlay.setOpacity(value);else if(overlay?.setStyle)overlay.setStyle({opacity:value})}
async function refresh(){
 const tick=++epoch;highlight.clearLayers();selected=null;detail=null;spacingRuns=[];map.closePopup();state();if(!manifest)return;
 const p=$('profile').value,view=$('view').value,method=$('method').value,spacing=mode==='spacing';
 if(overlay){map.removeLayer(overlay);overlay=null}
 if(!spacing)overlay=new PackLayer(p+'-'+view,view==='distance'?limit():null,{maxNativeZoom:manifest.maxNativeZoom,maxZoom:19,minZoom:8,opacity:Number($('opacity').value),noWrap:true,zIndex:2}).addTo(map);
 $('status').textContent=t('loading');markerLayer.clearLayers();if(spacing)$('list').replaceChildren();
 try{
   const next=await zip(spacing?method+'-intervals':p);if(tick!==epoch)return;detail=next;
   if(spacing){overlay=intervalOverlay(next);listIntervals(next);if($('showStops').checked){const stops=await zip('all');if(tick!==epoch)return;createStops(stops.stops)}}
   else createStops(detail.stops);
   $('status').textContent='';
 }catch(e){if(tick===epoch){console.error(e);$('status').textContent=t('loadFail')}}
}
function content(title,rows){let div=document.createElement('div'),h=document.createElement('b');h.textContent=title;div.append(h);for(const [key,val] of rows){let line=document.createElement('div');line.textContent=t(key)+': '+val;div.append(line)}return div}
function createStops(stops){
 markerLayer.clearLayers();if(!$('showStops').checked)return;
 for(let i=0;i<stops.length;i++){let s=stops[i];let spacing=mode==='spacing',r=spacing?stopRadius(map.getZoom()):Math.max(3,Math.min(9,2+Math.log1p(s[5])/1.5));let m=L.circleMarker([s[3],s[2]],spacing?{pane:'stopPane',renderer:stopRenderer,radius:r,weight:1,color:'#604800',fillColor:'#ffdc00',fillOpacity:1,opacity:1}:{radius:r,weight:1.25,color:s[7]?'#103f3c':'#666',fillColor:s[7]?'#f5d151':'#bbb',fillOpacity:.88});
 m.bindPopup(()=>content(stopLabel(s[0],s[1]),[['nameSource',stopNameSource(s[0])],['mode',s[4].join(', ')],['weights',fmt(s[5])],['mean',s[6]<0?'—':fmt(s[6])+' '+t('metres')],['status',s[7]?t('reachable'):t('unreach')]]));m.addTo(markerLayer)
 }}
function listIntervals(d){$('list').replaceChildren(...d.intervals.map((v,i)=>({v,i})).sort((a,b)=>b.v.length-a.v.length).slice(0,25).map(({v,i})=>{let li=document.createElement('li'),b=document.createElement('button');b.textContent=fmt(v.length)+' '+t('metres')+' · '+stopLabel(v.fromId,v.from)+' – '+stopLabel(v.toId,v.to)+' · '+v.number;b.onclick=()=>selectInterval(i,true);li.append(b);return li}))}
function selectInterval(i,zoom=false,latlng,clicked){
 if(!detail?.intervals)return;let r=detail.intervals[i],pieces=detail.pieces.filter(p=>p[4]===i),runs=intervalRuns(pieces,limit()),lines=[...runs.within,...runs.outside];
 map.closePopup();highlight.clearLayers();if(!lines.length)return;
 const style={pane:'selectionPane',renderer:selectionRenderer,interactive:false,color:roadColor(r.length,limit(),true),weight:ROAD_STYLE.selectedWidth,opacity:1};
 let l=directedPolyline(lines,style).addTo(highlight);
 if(clicked)directedPolyline([[clicked[1],clicked[0]],[clicked[3],clicked[2]]],{...style,weight:ROAD_STYLE.clickedWidth}).addTo(highlight);
 if(zoom)map.fitBounds(l.getBounds(),{padding:[35,35],maxZoom:16});
 const p=latlng||l.getBounds().getCenter();L.popup().setLatLng(p).setContent(content(r.number+' · '+stopLabel(r.fromId,r.from)+' — '+stopLabel(r.toId,r.to),[['length',fmt(r.length)+' '+t('metres')],['matched',fmt(r.matchedLength)+' '+t('metres')],['direction',r.direction],['status',r.length<=limit()?t('within'):t('outside')],['from',r.fromId],['to',r.toId]])).openOn(map)
}
map.on('click',e=>{
 if(!detail)return;const p=map.latLngToContainerPoint(e.latlng);let best=15,found=null;
 if(mode==='access'&&detail.homes){for(const h of detail.homes){
  if(Math.abs(h[4]-e.latlng.lat)>.01||Math.abs(h[3]-e.latlng.lng)>.02)continue;let d=p.distanceTo(map.latLngToContainerPoint([h[4],h[3]]));if(d<best){best=d;found=h}}
  if(found){const h=found,s=detail.stops[h[7]];L.popup().setLatLng([h[4],h[3]]).setContent(content(h[2]||h[0],[['house',h[0]],['door',h[1]],['weights',fmt(h[5])+' · '+t(h[6]==='codificator'?'catalog':h[6])],['nearest',s?stopLabel(s[0],s[1]):'—'],['length',h[8]<0?t('unreach'):fmt(h[8])+' '+t('metres')],['status',h[8]<0?t('unreach'):$('profile').value==='car'?t('reachable'):h[8]<=limit()?t('within'):t('outside')]])).openOn(map);return}
 }else if(mode==='spacing'&&detail.pieces){
  const lp=e.layerPoint||projectLayerPoint(e.latlng),margin=15+2*ROAD_STYLE.offset;
  const nw=map.layerPointToLatLng(L.point(lp.x-margin,lp.y-margin)),se=map.layerPointToLatLng(L.point(lp.x+margin,lp.y+margin));
  found=nearestOffsetPiece(spacingRuns,lp,projectLayerPoint,{north:nw.lat,south:se.lat,west:nw.lng,east:se.lng});
  if(found){selectInterval(found[4],false,e.latlng,found);return}
 }
 $('probe').hidden=false;$('probe').textContent=t('noData');setTimeout(()=>$('probe').hidden=true,1800)
});
$('access').onclick=()=>{mode='access';refresh()};$('spacing').onclick=()=>{mode='spacing';refresh()};
for(const id of ['profile','view','threshold','method','intervalNorm'])$(id).onchange=refresh;
$('opacity').oninput=setOverlayOpacity;$('showStops').onchange=refresh;
$('lang').onchange=()=>{lang=$('lang').value;localize();state();refresh()};$('fold').onclick=()=>{$('controls').hidden=!$('controls').hidden;$('fold').textContent=$('controls').hidden?'+':'−';$('fold').setAttribute('aria-expanded',!$('controls').hidden)};
localize();state();
Promise.all([get(ROOT+'manifest.json').catch(()=>{ROOT='https://raw.githubusercontent.com/Eljah/barabus/gh-pages/';return get(ROOT+'manifest.json')}).then(r=>r.json()),loadStopNames()]).then(([m])=>{manifest=m;$('date').textContent=t('date')+': '+(m.osmTimestamp||'')+' · '+(m.transportObservedAt||'');refresh()}).catch(e=>{$('status').textContent=t('loadFail');console.error(e)});

