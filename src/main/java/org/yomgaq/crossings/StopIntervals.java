package org.yomgaq.crossings;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.index.strtree.STRtree;
import org.yomgaq.osm.*;
import java.nio.file.*;
import java.util.*;
import static org.yomgaq.crossings.CrossingGaps.*;

/** Directed ordered official transport traces, KICU-v10 road eligibility and shared stops. */
public final class StopIntervals {
 static final ObjectMapper J=new ObjectMapper();
 static final int STEP_M=12;
 static final double MATCH=25,STOP_MATCH=60;
 record Axis(long way,String name,String roadClass,P a,P b){}
 record Shape(P a,P b,double start,double length){}
 record Piece(P a,P b,double start,double end,Axis axis){}
 record Stop(String id,String name,P p){}
 record Break(double at,Stop stop,Axis axis,P heading){}
 record Race(String route,String number,String mode,String direction,List<Piece> pieces,List<Break> breaks,int totalStops,double fullLength){}
 record Interval(String id,String route,String number,String mode,String direction,String fromId,String from,String toId,String to,double length,double matchedLength,List<Long> ways){}
 static P delta(P a,P b){return new P(b.x()-a.x(),b.y()-a.y());}
 static double norm(P a){return Math.hypot(a.x(),a.y());}
 static double cosine(P a,P b){return (a.x()*b.x()+a.y()*b.y())/Math.max(1e-12,norm(a)*norm(b));}
 static double frac(P p,P a,P b){P d=delta(a,b),q=delta(a,p);return Math.max(0,Math.min(1,(d.x()*q.x()+d.y()*q.y())/Math.max(1e-12,d.x()*d.x()+d.y()*d.y())));}
 static Envelope env(P a,P b,double d){return new Envelope(Math.min(a.x(),b.x())-d,Math.max(a.x(),b.x())+d,Math.min(a.y(),b.y())-d,Math.max(a.y(),b.y())+d);}
 static P coord(JsonNode n,String lat,String lon){return P.of(n.path(lat).asDouble(),n.path(lon).asDouble());}
 static STRtree eligible(OsmData osm){
   List<Way> ways=new ArrayList<>();List<Crossing> crossings=new ArrayList<>();
   for(var n:osm.nodes.values())if("crossing".equals(n.tags().get("highway"))&&!Set.of("no","informal").contains(n.tags().getOrDefault("crossing",""))&&!"no".equals(n.tags().get("foot")))crossings.add(new Crossing(n.id(),P.of(n.lat(),n.lon()),n.tags()));
   for(var w:osm.ways.values())if(w.tags().containsKey("highway")){
     Way way=new Way(w.id());way.tags.putAll(w.tags());for(long id:w.nodes()){var n=osm.nodes.get(id);if(n!=null)way.v.add(new V(id,P.of(n.lat(),n.lon())));else{way.v.clear();break;}}
     if(way.v.size()>1){way.init();if(way.len()>0.01)ways.add(way);}
   }
   Data data=new Data(ways,crossings,""); classifyResidential(data);Set<Way> residential=residentialContinuations(ways);
   for(Way w:residential)w.continuedResidential=!w.residentialStreet();classifyServiceCorridors(data,residential);
   STRtree tree=new STRtree();int included=0;
   for(Way w:ways)if(w.major(residential.contains(w)))for(Way part:clip(w)){
     included++;for(int i=1;i<part.v.size();i++){P a=part.v.get(i-1).p(),b=part.v.get(i).p();if(a.dist(b)>0.01)tree.insert(env(a,b,0),new Axis(w.id,w.name(),w.klass(),a,b));}
   }
   tree.build();System.out.println("Exact KICU eligible clipped ways: "+included);return tree;
 }
 static Axis match(P a,P b,STRtree tree){
   P m=a.at(b,.5),heading=delta(a,b);Axis best=null;double score=Double.POSITIVE_INFINITY;
   for(Object raw:tree.query(env(m,m,MATCH))){Axis e=(Axis)raw;double align=Math.abs(cosine(heading,delta(e.a,e.b)));if(align<.70)continue;
     double d=m.dist(e.a.at(e.b,frac(m,e.a,e.b)));if(d>MATCH)continue;
     double s=d+8*(1-align);if(s<score||s==score&&best!=null&&e.way<best.way){score=s;best=e;}
   }return best;
 }
 static Race race(JsonNode route,JsonNode dir,STRtree road){
   List<Shape> shapes=new ArrayList<>();P last=null;double total=0;
   for(JsonNode c:dir.path("coordList")){
     P p=coord(c,"rd_lat","rd_long");if(last!=null){double d=last.dist(p);if(d>.01){shapes.add(new Shape(last,p,total,d));total+=d;}}last=p;
   }
   if(shapes.isEmpty())return null;
   List<Piece> pieces=new ArrayList<>();
   for(Shape s:shapes){int n=Math.max(1,(int)Math.ceil(s.length/STEP_M));for(int k=0;k<n;k++){
     P a=s.a.at(s.b,(double)k/n),b=s.a.at(s.b,(double)(k+1)/n);pieces.add(new Piece(a,b,s.start+s.length*k/n,s.start+s.length*(k+1)/n,match(a,b,road)));
   }}
   List<Break> breaks=new ArrayList<>();double prev=-1;int idx=0,n=dir.path("stopList").size();
   for(JsonNode stop:dir.path("stopList")){
     Stop st=new Stop(stop.path("st_id").asText(),stop.path("st_title").asText(),coord(stop,"st_lat","st_long"));
     double best=Double.POSITIVE_INFINITY,bestAt=-1;Shape nearest=null;
     for(Shape s:shapes){
       if(s.start+s.length<prev+.01)continue;
       double f=frac(st.p,s.a,s.b),at=s.start+f*s.length;if(at<prev+.01)continue;
       double distance=st.p.dist(s.a.at(s.b,f));if(distance>STOP_MATCH)continue;
       // Prefer first viable occurrence, but the terminal on closed routes belongs to the end.
       double score=distance+(idx==n-1?(total-at)*.0001:at*.00001);
       if(score<best){best=score;bestAt=at;nearest=s;}
     }
     if(nearest==null){breaks.add(new Break(-1,st,null,null));idx++;continue;}
     P heading=delta(nearest.a,nearest.b);double at=bestAt;
     Axis axis=null;double min=Double.POSITIVE_INFINITY;
     for(Piece p:pieces)if(p.axis!=null&&at>=p.start-15&&at<=p.end+15){double d=Math.abs((p.start+p.end)/2-at);if(d<min){min=d;axis=p.axis;}}
     breaks.add(new Break(at,st,axis,heading));prev=at;idx++;
   }
   return new Race(route.path("mr_id").asText(),route.path("mr_num").asText(),route.path("tt_id").asText(),dir.path("rl_id").asText(),pieces,breaks,n,total);
 }
 static ArrayNode row(Object... values){ArrayNode a=J.createArrayNode();for(Object v:values)a.add(J.valueToTree(v));return a;}
 static Break otherEvent(Piece p,Break st){
   if(p.axis==null||st.axis==null||p.axis.way!=st.axis.way||cosine(delta(p.a,p.b),st.heading)<.8)return null;
   double f=frac(st.stop.p,p.a,p.b);P q=p.a.at(p.b,f);if(q.dist(st.stop.p)>22)return null;
   // Reject parallel carriageways and ambiguous opposite sides; the same way and directed trace are required.
   return new Break(p.start+(p.end-p.start)*f,st.stop,p.axis,delta(p.a,p.b));
 }
 static void emit(Race race,Break a,Break b,String kind,int id,ArrayNode intervals,ArrayNode pieces){
   if(a.at<0||b.at<=a.at+.01)return;Set<Long> ways=new TreeSet<>();double matched=0;int start=pieces.size();
   for(Piece p:race.pieces)if(p.axis!=null&&p.end>a.at&&p.start<b.at){
     double lo=Math.max(a.at,p.start),hi=Math.min(b.at,p.end);if(hi-lo<.01)continue;
     P x=p.a.at(p.b,(lo-p.start)/(p.end-p.start)),y=p.a.at(p.b,(hi-p.start)/(p.end-p.start));
     ways.add(p.axis.way);matched+=hi-lo;
     // matched observed trace is retained rather than inventing straight chords between stops.
     pieces.add(row(x.lon(),x.lat(),y.lon(),y.lat(),id,b.at-a.at,p.axis.way,p.axis.name,p.axis.roadClass,race.mode));
   }
   if(pieces.size()==start)return;
   intervals.add(J.valueToTree(new Interval(kind+"-"+id,race.route,race.number,race.mode,race.direction,a.stop.id,a.stop.name,b.stop.id,b.stop.name,b.at-a.at,matched,List.copyOf(ways))));
 }
 static ObjectNode scenario(List<Race> races,boolean shared){
   Map<Long,List<Break>> byWay=new HashMap<>();
   for(Race r:races)for(Break b:r.breaks)if(b.axis!=null)byWay.computeIfAbsent(b.axis.way,x->new ArrayList<>()).add(b);
   ObjectNode out=J.createObjectNode();ArrayNode intervals=out.putArray("intervals"),pieces=out.putArray("pieces");
   int rejected=0;
   for(Race r:races)for(int i=1;i<r.breaks.size();i++){
     Break a=r.breaks.get(i-1),b=r.breaks.get(i);if(a.at<0||b.at<=a.at){rejected++;continue;}
     List<Break> split=new ArrayList<>();split.add(a);split.add(b);
     if(shared){
       Map<String,Break> extra=new HashMap<>();
       for(Piece p:r.pieces)if(p.axis!=null&&p.end>a.at&&p.start<b.at)for(Break st:byWay.getOrDefault(p.axis.way,List.of())){
         if(st.stop.id.equals(a.stop.id)||st.stop.id.equals(b.stop.id))continue;Break e=otherEvent(p,st);
         if(e!=null&&e.at>a.at+12&&e.at<b.at-12)extra.merge(e.stop.id,e,(x,y)->x.at<y.at?x:y);
       }
       split.addAll(extra.values());
     }
     split.sort(Comparator.comparingDouble(Break::at).thenComparing(x->x.stop.id));
     List<Break> unique=new ArrayList<>();for(Break e:split)if(unique.isEmpty()||e.at-unique.get(unique.size()-1).at>12||e==b)unique.add(e);
     for(int k=1;k<unique.size();k++)emit(r,unique.get(k-1),unique.get(k),shared?"corridor":"route",intervals.size(),intervals,pieces);
   }
   out.put("unmatchedStopPairs",rejected);out.put("raceCount",races.size());out.put("intervalCount",intervals.size());return out;
 }
 public static void run(Path osmFile,Path routeFile,Path out)throws Exception{
   Files.createDirectories(out);OsmData osm=DataLoader.load(osmFile);STRtree axis=eligible(osm);osm=null;System.gc();
   List<Race> races=new ArrayList<>();
   for(JsonNode route:J.readTree(routeFile.toFile()).path("routes")){
     if(!Set.of("vehicle-observed","schedule-confirmed-today").contains(route.path("evidence").asText()))continue;
     for(JsonNode dir:route.path("races")){Race r=race(route,dir,axis);if(r!=null)races.add(r);}
   }
   if(races.isEmpty())throw new IllegalStateException("No active route shapes");
   for(boolean shared:new boolean[]{false,true}){
     ObjectNode scenario=scenario(races,shared);String key=shared?"corridor":"route";J.writeValue(out.resolve(key+"-intervals.json").toFile(),scenario);
     System.out.println(key+" intervals "+scenario.path("intervalCount")+" unmatched pairs "+scenario.path("unmatchedStopPairs"));
   }
 }
}
