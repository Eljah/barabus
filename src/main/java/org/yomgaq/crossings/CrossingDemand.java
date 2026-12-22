package org.yomgaq.crossings;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import static org.yomgaq.crossings.CrossingGaps.*;
import static org.yomgaq.crossings.ApartmentDemand.*;

/**
 * Existing mapped crossing accessibility, distinct from frontage weights.
 * Each home entrance contributes a fraction of its building's apartment count.
 * Catchments overlap; nearest-crossing weights partition the covered mass.
 */
final class CrossingDemand {
    static final String MODEL="existing-crossing-apartments-v1";
    static final int[] RADII={200,400,500,800};
    static final double MAX=RADII[RADII.length-1], CROSSING_SNAP=20, CROSSING_TOLERANCE=3, TIE=1e-5;
    static final Set<String> EXISTING=Set.of("node","snap","marked_way");
    record Arm(P other,String layer){}
    static final class Point {
        final String key;final P p;final Set<String> kinds=new TreeSet<>();final Set<Long> nodeIds=new TreeSet<>(),wayIds=new TreeSet<>();
        final List<Arm> arms=new ArrayList<>();final Set<String> layers=new HashSet<>();
        final double[] reachable=new double[RADII.length],nearest=new double[RADII.length];
        final int[] homes=new int[RADII.length],ports=new int[RADII.length],nearestHomes=new int[RADII.length];
        int id,approaches;
        Point(String key,P p){this.key=key;this.p=p;}
    }
    static List<Point> points(List<GEdge> edges){
        Map<String,Point> points=new TreeMap<>();
        for(GEdge e:edges){
            List<P> line=e.g.line;if(line.size()<2)continue;
            for(int i=0;i<2;i++){
                GNode node=i==0?e.a:e.b;if(!EXISTING.contains(node.kind))continue;
                P p=i==0?line.get(0):line.get(line.size()-1),other=i==0?line.get(1):line.get(line.size()-2);
                if(!inside(p))continue;
                Point c=points.computeIfAbsent(coord(p),k->new Point(k,p));
                c.kinds.add(node.kind);String layer=e.g.sourceRoad.w.layer();c.layers.add(layer);c.arms.add(new Arm(other,layer));
                if(node.osmCrossingId>0){if(node.kind.equals("marked_way"))c.wayIds.add(node.osmCrossingId);else c.nodeIds.add(node.osmCrossingId);}
            }
        }
        List<Point> result=new ArrayList<>(points.values());for(int i=0;i<result.size();i++)result.get(i).id=i+1;
        return result;
    }

    record Axis(P a,P b,String layer){}
    static final class Guard implements WalkGuard {
        final Grid<Axis> axes=new Grid<>();final Grid<Point> crossings=new Grid<>();
        Guard(List<GEdge> edges,List<Point> points){
            for(GEdge e:edges){List<P> line=e.g.line;for(int i=1;i<line.size();i++){
                P a=line.get(i-1),b=line.get(i);if(a.dist(b)>EPS)axes.add(new Axis(a,b,e.g.sourceRoad.w.layer()),a,b);
            }}
            for(Point c:points)crossings.add(c,c.p,c.p);
        }
        boolean mapped(P p,String layer){
            for(Point c:crossings.query(p,p,CROSSING_TOLERANCE))if(c.layers.contains(layer)&&c.p.dist(p)<=CROSSING_TOLERANCE)return true;return false;
        }
        @Override public boolean allowed(Way w,P a,P b){
            if(!inside(a)||!inside(b))return false;
            // Even a shared OSM node on an assessed road is not permission
            // to cross it. Drop links touching an unmarked same-level axis;
            // never join overlapping lines merely by geometry.
            for(Axis axis:axes.query(a,b,0)){
                if(!w.layer().equals(axis.layer))continue;
                double t=intersect(a,b,axis.a,axis.b);
                if(Double.isFinite(t)&&!mapped(a.at(b,t),axis.layer))return false;
            }
            return true;
        }
        boolean connectorBlocked(P a,P b,String layer){
            if(a.dist(b)<.05)return false;
            for(Axis axis:axes.query(a,b,0)){
                if(!layer.equals(axis.layer))continue;double t=intersect(a,b,axis.a,axis.b);
                // The origin is the known crossing point; touching that axis
                // at the origin is intended. Crossing an additional axis is not.
                if(Double.isFinite(t)&&t>.001&&t<.999)return true;
            }
            return false;
        }
    }
    record Seed(WalkPart part,double fraction,double connector){}
    static List<Seed> seeds(Point c,Network network,Guard guard){
        List<Seed> result=new ArrayList<>();
        for(WalkPart w:network.walk.query(c.p,c.p,CROSSING_SNAP)){
            String layer=w.a().layer;if(!c.layers.contains(layer))continue;
            Projection pr=project(c.p,w.a().p,w.b().p);if(pr.distance()>CROSSING_SNAP)continue;
            P snap=w.a().p.at(w.b().p,pr.t());if(guard.connectorBlocked(c.p,snap,layer))continue;
            // An already mapped path virtually touching the crossing may be
            // used directly. Otherwise a short curb connection must point
            // transversely to one of the corresponding road arms.
            boolean transverse=pr.distance()<=CROSSING_TOLERANCE;
            if(!transverse)for(Arm a:c.arms)if(a.layer.equals(layer)&&sin(c.p,snap,c.p,a.other)>=.5){transverse=true;break;}
            if(transverse)result.add(new Seed(w,pr.t(),pr.distance()));
        }
        // A deterministic order makes equal shortest distances reproducible.
        result.sort(Comparator.comparingInt((Seed s)->s.part.a().id).thenComparingInt(s->s.part.b().id).thenComparingLong(s->s.part.way()));
        return result;
    }
    record Port(int id,String home,long entranceId,double weight,Connection c){}
    record PortLink(int id,double cost){}
    record SearchLabel(int id,double cost){}
    static int firstRadius(double distance){for(int i=0;i<RADII.length;i++)if(distance<=RADII[i]+EPS)return i;return RADII.length;}
    static String f(double d){return ApartmentDemand.f6(d);}
    static final class Search {
        final Network net;final List<Port> ports;final Map<Integer,List<PortLink>> byVertex=new HashMap<>();
        final Map<WalkPart,List<Port>> byPart=new IdentityHashMap<>();
        final int[] marks;final double[] dist,bestDistance;final int[] bestCrossing;int generation;
        final PriorityQueue<SearchLabel> queue=new PriorityQueue<>(Comparator.comparingDouble(SearchLabel::cost).thenComparingInt(SearchLabel::id));
        Search(Network net,List<Port> ports){
            this.net=net;this.ports=ports;marks=new int[net.vertices.size()];dist=new double[marks.length];
            bestDistance=new double[ports.size()];Arrays.fill(bestDistance,Double.POSITIVE_INFINITY);bestCrossing=new int[ports.size()];Arrays.fill(bestCrossing,-1);
            for(Port p:ports){Connection c=p.c;WalkPart w=c.part();double len=w.a().p.dist(w.b().p);
                byVertex.computeIfAbsent(w.a().id,k->new ArrayList<>()).add(new PortLink(p.id,c.connector()+c.fraction()*len));
                byVertex.computeIfAbsent(w.b().id,k->new ArrayList<>()).add(new PortLink(p.id,c.connector()+(1-c.fraction())*len));
                byPart.computeIfAbsent(w,k->new ArrayList<>()).add(p);
            }
        }
        void offer(int id,double d){
            if(d>MAX+EPS||marks[id]==generation&&d>=dist[id]-EPS)return;
            marks[id]=generation;dist[id]=d;queue.add(new SearchLabel(id,d));
        }
        static void portDistance(Map<Integer,Double> reached,int id,double d){if(d<=MAX+EPS)reached.merge(id,d,Math::min);}
        Map<Integer,Double> distances(List<Seed> seeds){
            generation++;queue.clear();Map<Integer,Double> reached=new HashMap<>();
            for(Seed s:seeds){
                WalkPart w=s.part;double len=w.a().p.dist(w.b().p);
                offer(w.a().id,s.connector+s.fraction*len);offer(w.b().id,s.connector+(1-s.fraction)*len);
                // Both projections may lie inside the same ten-metre segment:
                // compare their direct along-segment distance as well.
                for(Port p:byPart.getOrDefault(w,List.of()))portDistance(reached,p.id,s.connector+Math.abs(s.fraction-p.c.fraction())*len+p.c.connector());
            }
            while(!queue.isEmpty()){
                SearchLabel q=queue.remove();if(q.cost>dist[q.id]+EPS)continue;
                for(PortLink l:byVertex.getOrDefault(q.id,List.of()))portDistance(reached,l.id,q.cost+l.cost);
                for(Link l:net.vertices.get(q.id).links)offer(l.to().id,q.cost+l.length());
            }
            return reached;
        }
        void nearest(int point,int port,double distance){
            if(distance<bestDistance[port]-TIE||Math.abs(distance-bestDistance[port])<=TIE&&(bestCrossing[port]<0||point<bestCrossing[port])){
                bestDistance[port]=distance;bestCrossing[port]=point;
            }
        }
    }
    static List<Port> ports(Data data,ApartmentDemand demand,Network network){
        List<Port> ports=new ArrayList<>();Grid<Entrance> ent=new Grid<>();for(Entrance e:data.entrances())ent.add(e,e.p(),e.p());
        for(House h:demand.houses){
            if(h.status.equals("unreliable_geocode")||h.status.equals("ambiguous_geocode"))continue;
            List<Entrance> entrances=new ArrayList<>();
            if(!h.geometryType.equals("Point"))for(Entrance e:ent.query(h.center,h.center,256))
                if(boundaryDistance(e.p(),h)<=ENTRANCE_FOOTPRINT)entrances.add(e);
            entrances.sort(Comparator.comparingLong(Entrance::id));
            if(entrances.isEmpty()){
                Connection c=network.nearestBoundary(h);if(c!=null)ports.add(new Port(ports.size(),h.buildingId,0,h.flats,c));
            }else{
                double weight=h.flats/entrances.size();for(Entrance e:entrances){Connection c=network.nearest(e.p(),ENTRANCE_SNAP);
                    if(c!=null)ports.add(new Port(ports.size(),h.buildingId,e.id(),weight,c));}
            }
        }
        return ports;
    }
    static String doubles(double[] a){return "["+String.join(",",Arrays.stream(a).mapToObj(CrossingDemand::f).toList())+"]";}
    static void calculate(Data data,List<GEdge> edges,ApartmentDemand demand,Path folder)throws IOException{
        List<Point> points=points(edges);if(points.isEmpty())throw new IOException("No mapped existing crossings");
        Guard guard=new Guard(edges,points);Network net=new Network(data,edges,guard);
        List<Port> ports=ports(data,demand,net);Search search=new Search(net,ports);double connected=ports.stream().mapToDouble(Port::weight).sum();
        if(connected<=0||connected>demand.knownFlats+EPS)throw new IOException("Invalid existing-crossing input household weight");
        Path audit=folder.resolve("crossing-apartment-access.csv.gz");
        long rows=0;int connectedCrossings=0;
        try(BufferedWriter out=new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(audit)),StandardCharsets.UTF_8))){
            out.write("crossingId,buildingId,entranceId,weight,networkMetres\n");
            for(Point c:points){
                List<Seed> seeds=seeds(c,net,guard);c.approaches=seeds.size();if(!seeds.isEmpty())connectedCrossings++;
                Map<Integer,Double> reached=search.distances(seeds);
                List<Set<String>> homes=new ArrayList<>();for(int i:RADII)homes.add(new HashSet<>());
                for(int id:reached.keySet().stream().sorted().toList()){
                    Port p=ports.get(id);double d=reached.get(id);int j=firstRadius(d);if(j==RADII.length)continue;
                    for(int i=j;i<RADII.length;i++){c.reachable[i]+=p.weight;c.ports[i]++;homes.get(i).add(p.home);}
                    search.nearest(c.id-1,id,d);
                    out.write(c.id+","+p.home+","+p.entranceId+","+f(p.weight)+","+f(d)+"\n");rows++;
                }
                for(int i=0;i<RADII.length;i++)c.homes[i]=homes.get(i).size();
            }
        }
        double[] covered=new double[RADII.length];List<Set<String>> coveredHomes=new ArrayList<>();for(int r:RADII)coveredHomes.add(new HashSet<>());
        // Each entrance belongs to at most one crossing; ties use the stable
        // coordinate-sorted crossing ID. Its whole weight is conserved.
        Map<Integer,List<Set<String>>> nearestByPoint=new HashMap<>();
        for(Port p:ports){
            int id=search.bestCrossing[p.id];if(id<0)continue;Point c=points.get(id);
            List<Set<String>> hs=nearestByPoint.computeIfAbsent(id,k->{List<Set<String>> l=new ArrayList<>();for(int r:RADII)l.add(new HashSet<>());return l;});
            for(int i=firstRadius(search.bestDistance[p.id]);i<RADII.length;i++){c.nearest[i]+=p.weight;covered[i]+=p.weight;hs.get(i).add(p.home);coveredHomes.get(i).add(p.home);}
        }
        for(var e:nearestByPoint.entrySet())for(int i=0;i<RADII.length;i++)points.get(e.getKey()).nearestHomes[i]=e.getValue().get(i).size();
        if(covered[0]>connected+EPS||covered[RADII.length-1]>connected+EPS)throw new IOException("Crossing mass not conserved");
        int[] coveredBuildings=coveredHomes.stream().mapToInt(Set::size).toArray();
        try(BufferedWriter out=Files.newBufferedWriter(folder.resolve("crossing-apartments.geojson"),StandardCharsets.UTF_8)){
            out.write("{\"type\":\"FeatureCollection\",\"model\":"+q(MODEL)+",\"baseModel\":"+q(GRAPH_MODEL)+",\"osmTimestamp\":"+q(data.stamp())+
                ",\"weightSourceRef\":"+q(demand.sourceRef)+",\"weightSourceBlob\":"+q(demand.sourceBlob)+",\"weightSourceSha256\":"+q(demand.sourceSha256)+
                ",\"knownFlats\":"+f(demand.knownFlats)+",\"pedestrianLinkedWeight\":"+f(connected)+",\"radii\":"+Arrays.toString(RADII)+
                ",\"defaultRadius\":500,\"crossingSnapMetres\":"+f(CROSSING_SNAP)+",\"entranceSnapMetres\":"+f(ENTRANCE_SNAP)+",\"buildingSnapMetres\":"+f(HOUSE_SNAP)+
                ",\"coveredWeight\":"+doubles(covered)+",\"coveredBuildings\":"+Arrays.toString(coveredBuildings)+",\"pedestrianVertices\":"+net.vertices.size()+",\"crossingsWithApproaches\":"+connectedCrossings+",\"auditRows\":"+rows+",\"features\":[");
            boolean first=true;for(Point c:points){if(!first)out.write(",");first=false;
                out.write("{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":"+c.key+"},\"properties\":{\"id\":"+c.id+
                    ",\"kinds\":["+String.join(",",c.kinds.stream().map(CrossingGaps::q).toList())+"],\"nodeIds\":"+c.nodeIds+",\"wayIds\":"+c.wayIds+
                    ",\"approaches\":"+c.approaches+",\"reachableWeight\":"+doubles(c.reachable)+",\"reachableBuildings\":"+Arrays.toString(c.homes)+
                    ",\"reachableEntrances\":"+Arrays.toString(c.ports)+",\"nearestWeight\":"+doubles(c.nearest)+",\"nearestBuildings\":"+Arrays.toString(c.nearestHomes)+"}}");
            }out.write("]}\n");
        }
        System.out.printf(Locale.ROOT,"Existing crossing catchments: %,d mapped points, %,d with approach, %,d linked ports, %,d audit rows, covered %s of %.2f apartments%n",
            points.size(),connectedCrossings,ports.size(),rows,Arrays.toString(covered),demand.knownFlats);
    }

    static void regression(){
        Path folder=null;try{
            folder=Files.createTempDirectory("kicu-crossing-demand");
            P a=new P(5000,5000),b=new P(5400,5000);
            V va=new V(9901,a),vb=new V(9902,b);
            Way road=testWay(9900,"Fixture","secondary",true,va,vb);
            Way sidewalk=testWay(9903,"","footway",false,new V(9904,new P(5000,5010)),new V(9905,new P(5400,5010)));sidewalk.tags.put("footway","sidewalk");
            Way unmapped=testWay(9906,"","footway",false,new V(9907,new P(5200,4970)),new V(9908,new P(5200,5010)));
            // Explicit topology joins the sidewalk at this end. The assessed
            // road crosses the transverse footway at an unmarked point.
            sidewalk.v=new ArrayList<>(List.of(sidewalk.v.get(0),unmapped.v.get(1),sidewalk.v.get(1)));sidewalk.init();
            Data data=new Data(List.of(road,sidewalk,unmapped),List.of(new Crossing(va.id(),a,Map.of()),new Crossing(vb.id(),b,Map.of())),"fixture");
            Path src=folder.resolve("apartments.json");Files.writeString(src,"["+pointRow("A",100,new P(5200,5010))+","+pointRow("B",50,new P(5200,4970))+"]");
            List<GEdge> edges=calculateEdges(data,true);ApartmentDemand demand=ApartmentDemand.build(data,edges,src,"fixture");
            calculate(data,edges,demand,folder);
            Map<?,?> out=(Map<?,?>)Json.parse(Files.readString(folder.resolve("crossing-apartments.geojson")));
            List<?> features=list(out.get("features"));check(features.size()==2,"Only existing crossing points in catchment layer");
            double nearest=0;for(Object f:features){Map<?,?> p=(Map<?,?>)((Map<?,?>)f).get("properties");List<?> w=list(p.get("reachableWeight"));
                check(Math.abs(number(w.get(0)))<.001&&Math.abs(number(w.get(1))-100)<.001,"Network radius and unmarked axis protection");
                nearest+=number(list(p.get("nearestWeight")).get(1));
            }check(Math.abs(nearest-100)<.001,"Overlapping catchments may not duplicate nearest apartment weights");
            System.out.println("Existing-crossing catchment regressions passed");
        }catch(IOException e){throw new IllegalStateException(e);}finally{if(folder!=null)try(var paths=Files.walk(folder)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}catch(IOException ignored){}}
    }
}
