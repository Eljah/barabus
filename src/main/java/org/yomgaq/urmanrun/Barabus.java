package org.yomgaq.urmanrun;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.locationtech.jts.geom.*;
import org.locationtech.jts.index.strtree.STRtree;
import org.locationtech.jts.operation.distance.DistanceOp;
import org.yomgaq.analysis.*;
import org.yomgaq.geo.*;
import org.yomgaq.osm.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;

/** Exact upstream walking profiles, reverse multi-source shortest paths, entrance demand. */
public final class Barabus {
 static final ObjectMapper J=new ObjectMapper();
 static final String[] PROFILE={"all","road","soil","sidewalk","car"};
 static final int[] LIMITS={150,200,250,300,400,500,600,700,800,1200};
 static final Envelope BOX=new Envelope(ArchiveBox.W,ArchiveBox.E,ArchiveBox.S,ArchiveBox.N);
 static final double MAX_ATTACH=30;
 record Catalog(int flats, Geometry geom){}
 record Origin(String house,String door,String address,Geometry origin,Geometry own,double lon,double lat,double weight,String weightSource,boolean individual){}
 record Stop(String id,String name,double lon,double lat,SortedSet<String> routes){}
 record Inputs(List<Origin> origins,List<Stop> stops,STRtree obstacles,int houses,int catalogMatched,double weight,double knownWeight){}
 record Arc(int from,int to,double m,int mask){}
 record Snap(int vertex,double m,double lon,double lat){}
 record Seed(int vertex,double d,int root){}
 record State(int v,double d,int root){}
 record Result(double[] d,int[] parent,int[] root,int[] order,int settled){}
 static long micro(double x){return Math.round(x*1e6);}
 static double round(double d){return Math.round(d*100.0)/100.0;}
 static Geometry geom(JsonNode g){
   JsonNode c=g.path("coordinates"); if(g.path("type").asText().equals("Polygon"))return polygon(c);
   if(g.path("type").asText().equals("MultiPolygon")){Polygon[] p=new Polygon[c.size()];for(int i=0;i<p.length;i++)p[i]=polygon(c.get(i));return Geo.GF.createMultiPolygon(p);}return null;
 }
 static LinearRing ring(JsonNode n){Coordinate[] c=new Coordinate[n.size()];for(int i=0;i<c.length;i++)c[i]=new Coordinate(n.get(i).get(0).asDouble(),n.get(i).get(1).asDouble());return Geo.GF.createLinearRing(c);}
 static Polygon polygon(JsonNode n){LinearRing[] h=new LinearRing[n.size()-1];for(int i=0;i<h.length;i++)h[i]=ring(n.get(i+1));return Geo.GF.createPolygon(ring(n.get(0)),h);}
 static boolean residential(Map<String,String> t){return Set.of("apartments","residential","house","detached","terrace","semidetached_house","dormitory").contains(t.getOrDefault("building",""))||t.containsKey("building:flats")||("yes".equals(t.get("building"))&&t.containsKey("addr:housenumber"));}
 static int osmFlats(Place.Building b){for(String k:List.of("building:flats","addr:flats","flats"))try{int n=Integer.parseInt(b.tags.getOrDefault(k,"0"));if(n>0)return n;}catch(NumberFormatException ex){}return 0;}
 // Identical unique-centroid/unique-catalogue match to UrmanRun; no double counting a record.
 static Map<String,Integer> weights(List<Place.Building> homes,Path file)throws Exception{
   STRtree idx=new STRtree();
   for(JsonNode row:J.readTree(file.toFile())){int n=row.path("flats").asInt();if(n<=0)continue;try{Geometry g=geom(J.readTree(row.path("houseGeomGeoJson").asText()));if(g!=null&&!g.isEmpty()&&g.isValid()){Catalog c=new Catalog(n,g);idx.insert(g.getEnvelopeInternal(),c);}}catch(Exception ignored){}}
   idx.build();Map<String,Catalog> match=new HashMap<>();Map<Catalog,Integer> count=new IdentityHashMap<>();
   for(var h:homes){Point p=h.geometry.getCentroid();Catalog one=null;int n=0;for(Object raw:idx.query(p.getEnvelopeInternal())){Catalog c=(Catalog)raw;if(c.geom.contains(p)){n++;one=c;}}if(n==1){match.put(h.id,one);count.merge(one,1,Integer::sum);}}
   Map<String,Integer> out=new HashMap<>();match.forEach((id,c)->{if(count.get(c)==1)out.put(id,c.flats);});return out;
 }
 static List<Stop> stops(Path file)throws Exception{
   JsonNode data=J.readTree(file.toFile());Map<String,Stop> stops=new TreeMap<>();
   for(JsonNode route:data.path("routes")){
     String evidence=route.path("evidence").asText();if(!Set.of("vehicle-observed","schedule-confirmed-today").contains(evidence))continue;
     String mode=route.path("tt_id").asText();if(!Set.of("1","2","3").contains(mode))continue;
     String label=(mode.equals("1")?"bus":mode.equals("2")?"trolleybus":"tram")+" "+route.path("mr_num").asText();
     for(JsonNode race:route.path("races"))for(JsonNode s:race.path("stopList")){
       String id=s.path("st_id").asText();double lon=s.path("st_long").asDouble(Double.NaN),lat=s.path("st_lat").asDouble(Double.NaN);
       if(id.isBlank()||!Double.isFinite(lon)||!Double.isFinite(lat)||!BOX.contains(lon,lat))continue;
       Stop old=stops.get(id);if(old==null){old=new Stop(id,s.path("st_title").asText(),lon,lat,new TreeSet<>());stops.put(id,old);}
       if(Geo.distance(old.lon,old.lat,lon,lat)>50)throw new IOException("Conflicting stop ID "+id);old.routes.add(label);
     }
   }
   if(stops.isEmpty())throw new IOException("No currently verified stops");return List.copyOf(stops.values());
 }
 static Inputs inputs(Path pbf,Path catalog,Path routes)throws Exception{
   OsmData osm=DataLoader.load(pbf);Boundary boundary=new Boundary(0,"Archive box",Geo.GF.toGeometry(BOX));Buildings buildings=new Buildings(osm,boundary);
   List<Place.Building> homes=buildings.buildings.stream().filter(b->residential(b.tags)).toList();
   Map<String,Integer> weights=weights(homes,catalog);Map<String,Place.Entrance> doors=new HashMap<>();for(var e:buildings.entrances)doors.put(e.id,e);
   STRtree obstacles=new STRtree();for(var b:buildings.buildings)obstacles.insert(b.geometry.getEnvelopeInternal(),b.geometry);
   // Prevent connector shortcuts through railway lines, fenced areas and major-road axes.
   for(var w:osm.ways.values()){
     var t=w.tags();String h=t.getOrDefault("highway",""),rail=t.getOrDefault("railway",""),bar=t.getOrDefault("barrier","");
     boolean atGrade=Set.of("","no").contains(t.getOrDefault("bridge",""))&&Set.of("","no","building_passage").contains(t.getOrDefault("tunnel",""));
     if(atGrade&&(Set.of("rail","light_rail","subway","tram","narrow_gauge").contains(rail)||Set.of("fence","wall","hedge","retaining_wall").contains(bar)||Set.of("primary","secondary","tertiary","trunk","motorway","primary_link","secondary_link","tertiary_link","trunk_link","motorway_link").contains(h))){
       try{LineString l=Geo.line(osm,w);if(l!=null&&!l.isEmpty())obstacles.insert(l.getEnvelopeInternal(),l);}catch(Exception ignored){}
     }
   }
   obstacles.build();List<Origin> origins=new ArrayList<>();double total=0,known=0;
   for(var h:homes){
      int w=weights.getOrDefault(h.id,0);String source="codificator";if(w<=0){w=osmFlats(h);source="osm";}if(w<=0){w=1;source="fallback";}
      total+=w;if(!source.equals("fallback"))known+=w;
      boolean individual=Set.of("house","detached","terrace","semidetached_house").contains(h.tags.getOrDefault("building",""))&&w<=1;
      if(h.entrances.isEmpty()){
        Coordinate p=h.geometry.getInteriorPoint().getCoordinate();origins.add(new Origin(h.id,"boundary",Buildings.address(h.tags),h.geometry.getBoundary(),h.geometry,p.x,p.y,w,source,individual));
      }else{
        double each=(double)w/h.entrances.size();
        for(String id:h.entrances){var door=doors.get(id);if(door==null){
          Coordinate p=h.geometry.getInteriorPoint().getCoordinate();origins.add(new Origin(h.id,id,Buildings.address(h.tags),null,h.geometry,p.x,p.y,each,source,individual));
        }else{var nd=door.node;origins.add(new Origin(h.id,id,Buildings.address(h.tags),Geo.point(nd.lon(),nd.lat()),h.geometry,nd.lon(),nd.lat(),each,source,individual));}}
      }
   }
   System.out.printf(Locale.ROOT,"Homes %d entrances/origins %d catalog %d weight %.2f known %.2f%n",homes.size(),origins.size(),weights.size(),total,known);
   return new Inputs(origins,stops(routes),obstacles,homes.size(),weights.size(),total,known);
 }
 static boolean clear(Coordinate start,Coordinate target,Geometry own,STRtree obstacles){
   if(start.distance(target)<1e-10)return true;LineString l=Geo.line(start,target);
   for(Object o:obstacles.query(l.getEnvelopeInternal())){
     Geometry a=(Geometry)o;if(a==own||!a.intersects(l))continue;
     try{
       Geometry c=a.intersection(l);
       if(c.isEmpty())continue;
       if(a.getDimension()==2){if(c.getLength()>1e-6)return false;}
       else{for(Coordinate p:c.getCoordinates())if(p.distance(start)>1e-7&&p.distance(target)>1e-7)return false;if(c.getLength()>1e-6)return false;}
     }catch(Exception e){return false;}
   }
   return true;
 }
 static final class Network{
   final int n;final Walk.V[] v; final int[] row,to,mask,incident,outgoing;final double[] len;
   final int physicalCount;final int[] physical;final List<int[]> states;final STRtree spatial=new STRtree();
   Network(List<Arc> arcs,int physicalCount,int[] physical){
     this.v=Walk.vs.toArray(Walk.V[]::new);n=v.length;this.physicalCount=physicalCount;this.physical=physical;
     row=new int[n+1];incident=new int[n];outgoing=new int[n];
     for(Arc a:arcs){row[a.to+1]++;incident[a.to]|=a.mask;outgoing[a.from]|=a.mask;}
     for(int i=1;i<=n;i++)row[i]+=row[i-1];int[] ptr=row.clone();to=new int[arcs.size()];mask=new int[arcs.size()];len=new double[arcs.size()];
     for(Arc a:arcs){int i=ptr[a.to]++;to[i]=a.from;mask[i]=a.mask;len[i]=a.m;}
     int[] counts=new int[physicalCount];for(int i=0;i<n;i++)counts[physical[i]]++;
     states=new ArrayList<>(physicalCount);for(int c:counts)states.add(new int[c]);Arrays.fill(counts,0);
     for(int i=0;i<n;i++)states.get(physical[i])[counts[physical[i]]++]=i;
     for(int i=0;i<physicalCount;i++){Walk.V p=v[i];if((incident[i]|outgoing[i])!=0||states.get(i).length>1)spatial.insert(new Envelope(p.lon,p.lon,p.lat,p.lat),i);}
     spatial.build();
   }
   List<Snap> snap(Geometry g,Geometry own,STRtree barriers,boolean stop){
     if(g==null)return List.of();Envelope env=new Envelope(g.getEnvelopeInternal());env.expandBy(.00055,.00030);
     Snap[] best=new Snap[5];
     for(Object raw:spatial.query(env)){int i=(Integer)raw;Walk.V p=v[i];int usable=0;
       for(int state:states.get(i))usable|=stop?incident[state]:outgoing[state];if(usable==0)continue;
       Coordinate target=new Coordinate(p.lon,p.lat),q=DistanceOp.nearestPoints(g,Geo.point(p.lon,p.lat))[0];double d=Geo.distance(q.x,q.y,p.lon,p.lat);
       if(d>MAX_ATTACH)continue;int improve=0;
       for(int k=0;k<5;k++)if((usable&(1<<k))!=0&&(best[k]==null||d<best[k].m||d==best[k].m&&i<best[k].vertex))improve|=1<<k;
       if(improve==0||!clear(q,target,own,barriers))continue;
       Snap candidate=new Snap(i,d,q.x,q.y);for(int k=0;k<5;k++)if((improve&(1<<k))!=0)best[k]=candidate;
     }return Arrays.stream(best).filter(Objects::nonNull).distinct().toList();
   }
   Result search(List<Seed> seeds,int bit){
     double[] d=new double[n];Arrays.fill(d,Double.POSITIVE_INFINITY);int[] parent=new int[n],root=new int[n],order=new int[n];Arrays.fill(parent,-1);Arrays.fill(root,-1);
     PriorityQueue<State> q=new PriorityQueue<>(Comparator.comparingDouble(State::d).thenComparingInt(State::root).thenComparingInt(State::v));
     for(Seed s:seeds)if((incident[s.vertex]&bit)!=0&&(s.d<d[s.vertex]||s.d==d[s.vertex]&&s.root<root[s.vertex])){d[s.vertex]=s.d;root[s.vertex]=s.root;q.add(new State(s.vertex,s.d,s.root));}
     int count=0;boolean[] settled=new boolean[n];
     while(!q.isEmpty()){
       State x=q.poll();int v=x.v;if(settled[v]||x.d!=d[v]||x.root!=root[v])continue;settled[v]=true;order[count++]=v;
       for(int i=row[v];i<row[v+1];i++){int u=to[i];if((mask[i]&bit)==0||settled[u])continue;double nd=d[v]+len[i];if(nd<d[u]||nd==d[u]&&root[v]<root[u]){d[u]=nd;root[u]=root[v];parent[u]=v;q.add(new State(u,nd,root[u]));}}
     }
     return new Result(d,parent,root,order,count);
   }
 }
 static Network walking(Path xml)throws Exception{
   ArchiveBox.enabled=true;Walk.parse(xml.toString());Walk.expand();List<Arc> arcs=new ArrayList<>(Walk.links.size()*2);
   for(Walk.Link e:Walk.links){int bit=e.bits()&15;if(bit==0)continue;for(int from:new int[]{e.a(),e.b()}){int dest=from==e.a()?e.b():e.a();arcs.add(new Arc(Walk.tail(e,from),Walk.head(e,dest),e.len(),bit));}}
   Network g=new Network(arcs,Walk.sizePhysical,Walk.physical);Walk.links.clear();return g;
 }
 static Network car(Path xml)throws Exception{
   ArchiveBox.enabled=true;Car.read(xml.toString());Car.initCar();
   List<Arc> arcs=new ArrayList<>(Car.arcs.size());for(Walk.Link e:Car.arcs)arcs.add(new Arc(e.a(),e.b(),e.len(),16));
   Network g=new Network(arcs,Walk.sizePhysical,Walk.physical);Walk.links.clear();Car.arcs.clear();return g;
 }
 static int bucket(double m){for(int i=0;i<LIMITS.length;i++)if(m<=LIMITS[i]+1e-7)return i;return LIMITS.length;}
 static ArrayNode arr(Object... v){ArrayNode a=J.createArrayNode();for(Object x:v)a.add(J.valueToTree(x));return a;}
 // Compact data for reusable tile generator and click inspection. Distance is always from the same assigned source.
 static ObjectNode calculate(Inputs data,Network g, int profile,List<Snap>[] homeSnap,List<Snap>[] stopSnap,Path out)throws Exception{
   int bit=1<<profile;List<Seed> seeds=new ArrayList<>();
   for(int i=0;i<stopSnap.length;i++)for(Snap s:stopSnap[i]){for(int v:g.states.get(s.vertex))seeds.add(new Seed(v,s.m,i));}
   Result r=g.search(seeds,bit);double[] load=new double[g.n],stopWeight=new double[data.stops.size()],stopDistance=new double[data.stops.size()],unreachableBySource=new double[3],bins=new double[LIMITS.length+1];
   double reachable=0,unattached=0,weightedDistance=0,legal=0;int reached=0,unreachable=0;
   ObjectNode info=J.createObjectNode();ArrayNode homes=info.putArray("homes"), edges=info.putArray("edges"),stops=info.putArray("stops");
   for(int i=0;i<data.origins.size();i++){
     Origin h=data.origins.get(i);Snap s=null;boolean attached=false;int best=-1;double d=Double.POSITIVE_INFINITY;
     for(Snap candidate:homeSnap[i])for(int v:g.states.get(candidate.vertex))if((g.outgoing[v]&bit)!=0){attached=true;if(r.root[v]>=0&&(r.d[v]+candidate.m<d||r.d[v]+candidate.m==d&&(best<0||r.root[v]<r.root[best]))){d=r.d[v]+candidate.m;best=v;s=candidate;}}
     if(best<0){
       unreachable++;if(!attached)unattached+=h.weight;
       unreachableBySource[h.weightSource.equals("codificator")?0:h.weightSource.equals("osm")?1:2]+=h.weight;
       homes.add(arr(h.house,h.door,h.address,round(h.lon*1e5)/1e5,round(h.lat*1e5)/1e5,round(h.weight),h.weightSource,-1,-1,h.individual,!attached?"unattached":"disconnected"));continue;
     }
     int rt=r.root[best];load[best]+=h.weight;stopWeight[rt]+=h.weight;stopDistance[rt]+=h.weight*d;
     reachable+=h.weight;weightedDistance+=h.weight*d;bins[bucket(d)]+=h.weight;reached++;if(d<=(h.individual?800:500))legal+=h.weight;
     homes.add(arr(h.house,h.door,h.address,round(h.lon*1e5)/1e5,round(h.lat*1e5)/1e5,round(h.weight),h.weightSource,rt,round(d),h.individual,"reachable"));
     Walk.V at=g.v[best];if(s.m>0.02)edges.add(arr(s.lon,s.lat,at.lon,at.lat,rt,round(d),round(r.d[best]),round(h.weight)));
   }
   for(int k=r.settled-1;k>=0;k--){
     int v=r.order[k];if(load[v]<=1e-9)continue;int p=r.parent[v],rt=r.root[v];Walk.V a=g.v[v];double x,y,dist;
     if(p>=0){Walk.V b=g.v[p];x=b.lon;y=b.lat;dist=r.d[p];load[p]+=load[v];}else{Stop t=data.stops.get(rt);x=t.lon;y=t.lat;dist=0;}
     if(Math.abs(a.lon-x)+Math.abs(a.lat-y)>1e-10)edges.add(arr(a.lon,a.lat,x,y,rt,round(r.d[v]),round(dist),round(load[v])));
   }
   double checked=Arrays.stream(stopWeight).sum();if(Math.abs(checked-reachable)>1e-5||reachable>data.weight+1e-5||Math.abs(reachable+Arrays.stream(unreachableBySource).sum()-data.weight)>1e-4)throw new AssertionError("Demand is not conserved");
   int attachedStops=0;
   for(int i=0;i<data.stops.size();i++){Stop t=data.stops.get(i);Snap s=null;boolean connected=false;for(Snap candidate:stopSnap[i])for(int v:g.states.get(candidate.vertex))if((g.incident[v]&bit)!=0){connected=true;if(s==null||candidate.m<s.m)s=candidate;}if(connected)attachedStops++;
     stops.add(arr(t.id,t.name,t.lon,t.lat,J.valueToTree(t.routes),round(stopWeight[i]),stopWeight[i]>0?round(stopDistance[i]/stopWeight[i]):-1,connected,s==null?-1:round(s.m)));
   }
   ObjectNode summary=info.putObject("summary");summary.put("profile",PROFILE[profile]);summary.put("houses",data.houses);summary.put("originCount",data.origins.size());summary.put("catalogMatched",data.catalogMatched);summary.put("weight",round(data.weight));summary.put("knownWeight",round(data.knownWeight));summary.put("reachable",round(reachable));summary.put("unreachable",round(data.weight-reachable));summary.put("unattached",round(unattached));summary.put("meanDistance",reachable>0?round(weightedDistance/reachable):-1);summary.put("withinCategoryNorm",profile==4?-1:round(legal));summary.put("connectedStops",attachedStops);summary.put("stopCount",data.stops.size());summary.put("reachedOrigins",reached);summary.put("unreachableOrigins",unreachable);summary.put("vertices",g.n);summary.put("graphArcs",g.to.length);summary.set("limits",J.valueToTree(LIMITS));summary.set("bands",J.valueToTree(Arrays.stream(bins).map(Barabus::round).toArray()));summary.put("pathSegments",edges.size());
   J.writeValue(out.resolve(PROFILE[profile]+".json").toFile(),info);J.writeValue(out.resolve(PROFILE[profile]+"-summary.json").toFile(),summary);
   System.out.printf(Locale.ROOT,"%s reached %.1f / %.1f, stops %d/%d, path segments %d%n",PROFILE[profile],reachable,data.weight,attachedStops,data.stops.size(),edges.size());
   return summary;
 }
 public static void main(String[] a)throws Exception{
   if(a.length==1&&a[0].equals("--self-test")){SelfTest.run();return;}
   if(a.length==4&&a[0].equals("stop-names")){StopNames.run(Path.of(a[1]),Path.of(a[2]),Path.of(a[3]));return;}
   if(a.length>0&&a[0].equals("routes")){Navi.fetch(Path.of(a[1]));return;}
   if(a.length>0&&a[0].equals("intervals")){org.yomgaq.crossings.StopIntervals.run(Path.of(a[1]),Path.of(a[2]),Path.of(a[3]));return;}
   if(a.length>0&&a[0].equals("tiles")){Tiles.run(Path.of(a[1]),Path.of(a[2]),Integer.parseInt(a[3]));return;}
   if(a.length!=6||!Set.of("walk","car").contains(a[0]))throw new IllegalArgumentException("walk|car extract.pbf extract.osm.gz codificator.json active-routes.json output");
   Path out=Path.of(a[5]);Files.createDirectories(out);
   Inputs data=inputs(Path.of(a[1]),Path.of(a[3]),Path.of(a[4]));System.gc();
   boolean car=a[0].equals("car");Network g=car?car(Path.of(a[2])):walking(Path.of(a[2]));
   List<Snap>[] homes=new List[data.origins.size()],stops=new List[data.stops.size()];
   for(int i=0;i<homes.length;i++){Origin h=data.origins.get(i);homes[i]=g.snap(h.origin,h.own,data.obstacles,false);}
   for(int i=0;i<stops.length;i++){Stop s=data.stops.get(i);stops[i]=g.snap(Geo.point(s.lon,s.lat),null,data.obstacles,true);}
   for(int profile=car?4:0;profile<(car?5:4);profile++)calculate(data,g,profile,homes,stops,out);
 }
}
