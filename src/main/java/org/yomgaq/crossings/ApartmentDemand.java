package org.yomgaq.crossings;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import static org.yomgaq.crossings.CrossingGaps.*;

/**
 * Apartment-equivalent demand at a precise position on the assessed road graph.
 * Household counts are not population or observed walking flows. A connector
 * is followed along the mapped pedestrian network to the first accessible
 * assessed street; no straight-line allocation to a distant carriageway.
 */
final class ApartmentDemand {
    static final String MODEL="apartment-access-v1";
    static final String PRIORITY_MODEL="crossing-priorities-apartments-v1";
    static final double WALK_STEP=10, ROAD_ACCESS=20, ENTRANCE_SNAP=25, HOUSE_SNAP=30, ENTRANCE_FOOTPRINT=6, MAX_WALK=500;
    static final double EPS=1e-5;
    record RoadPart(GEdge edge,P a,P b,double at){}
    record Anchor(int edgeId,long way,double at,P point,double offset){}
    record Link(WNode to,double length){}
    static final class WNode {
        final int id; final P p; final String layer; final List<Link> links=new ArrayList<>();
        Anchor anchor; double cost=Double.POSITIVE_INFINITY; WNode next;
        WNode(int id,P p,String layer){this.id=id;this.p=p;this.layer=layer;}
    }
    record WalkPart(long way,WNode a,WNode b){}
    record Label(WNode node,double cost){}
    record Connection(P origin,P snap,WNode via,double connector,double cost,long pedestrianWay,WalkPart part,double fraction){}
    record Access(long entranceId,double weight,String evidence,Anchor anchor,double metres,double connector,long pedestrianWay,List<P> path){}
    static final class House {
        final String buildingId; final double flats; final P center; final String rawGeometry; final List<List<P>> rings;
        final String geometryType; String status="pending"; final List<Access> accesses=new ArrayList<>();
        int knownEntrances;
        House(String buildingId,double flats,P center,String rawGeometry,String geometryType,List<List<P>> rings){
            this.buildingId=buildingId;this.flats=flats;this.center=center;this.rawGeometry=rawGeometry;this.geometryType=geometryType;this.rings=rings;
        }
        double assigned(){return accesses.stream().mapToDouble(Access::weight).sum();}
    }
    record Load(double at,double weight){}
    static final class Loads {
        final double[] at,prefix;
        Loads(List<Load> loads){
            loads.sort(Comparator.comparingDouble(Load::at));at=new double[loads.size()];prefix=new double[loads.size()+1];
            for(int i=0;i<at.length;i++){at[i]=loads.get(i).at;prefix[i+1]=prefix[i]+loads.get(i).weight;}
        }
        int first(double x){int l=0,r=at.length;while(l<r){int m=(l+r)>>>1;if(at[m]<x)l=m+1;else r=m;}return l;}
        double mass(double from,double to){return prefix[first(to)]-prefix[first(from)];}
        double total(){return prefix[at.length];}
    }
    final String sourceRef,sourceBlob,sourceSha256,stamp;
    final int sourceRecords,unknownFlats,unlocatedRecords;
    final double knownFlats,unlocatedFlats,networkLength,assigned;
    final List<House> houses;
    final Map<Integer,Loads> byEdge;
    ApartmentDemand(String sourceRef,String sourceBlob,String sourceSha256,String stamp,int sourceRecords,int unknownFlats,int unlocatedRecords,
                    double knownFlats,double unlocatedFlats,double networkLength,List<House> houses,Map<Integer,Loads> byEdge){
        this.sourceRef=sourceRef;this.sourceBlob=sourceBlob;this.sourceSha256=sourceSha256;this.stamp=stamp;
        this.sourceRecords=sourceRecords;this.unknownFlats=unknownFlats;this.unlocatedRecords=unlocatedRecords;
        this.knownFlats=knownFlats;this.unlocatedFlats=unlocatedFlats;this.networkLength=networkLength;this.houses=houses;this.byEdge=byEdge;
        assigned=byEdge.values().stream().mapToDouble(Loads::total).sum();
    }
    // Intervals are half-open. The source anchor is clamped just inside its
    // original edge, and a split exactly on the anchor assigns it to the
    // increasing-offset side. No mass is duplicated or smeared over length.
    double mass(int originalEdge,Gap g){
        Loads w=byEdge.get(originalEdge);return w==null?0:w.mass(g.sourceFrom,g.sourceTo);
    }
    double baselineDensity(){return networkLength>0?assigned/networkLength:0;}
    static String f6(double x){return String.format(Locale.ROOT,"%.6f",x);}
    static String sha(byte[] data,String alg){try{return HexFormat.of().formatHex(MessageDigest.getInstance(alg).digest(data));}catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}}
    static String gitBlob(byte[] data){
        try{MessageDigest md=MessageDigest.getInstance("SHA-1");md.update(("blob "+data.length+"\0").getBytes(StandardCharsets.UTF_8));return HexFormat.of().formatHex(md.digest(data));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }

    /** Tiny strict JSON reader: input is the public codificator array and its encoded geometry strings. */
    static final class Json {
        final String s;int i;
        Json(String s){this.s=s;}
        static Object parse(String text){Json j=new Json(text);Object v=j.value();j.ws();if(j.i!=text.length())throw j.error();return v;}
        IllegalArgumentException error(){return new IllegalArgumentException("Invalid JSON near character "+i);}
        void ws(){while(i<s.length()&&Character.isWhitespace(s.charAt(i)))i++;}
        boolean take(char c){ws();if(i<s.length()&&s.charAt(i)==c){i++;return true;}return false;}
        Object value(){
            ws();if(i>=s.length())throw error();char c=s.charAt(i);
            if(c=='"')return string();
            if(c=='{'){i++;Map<String,Object> m=new LinkedHashMap<>();if(take('}'))return m;do{ws();String k=string();if(!take(':'))throw error();m.put(k,value());}while(take(','));if(!take('}'))throw error();return m;}
            if(c=='['){i++;List<Object> l=new ArrayList<>();if(take(']'))return l;do{l.add(value());}while(take(','));if(!take(']'))throw error();return l;}
            for(String x:List.of("null","true","false"))if(s.startsWith(x,i)){i+=x.length();return x.equals("null")?null:x.equals("true");}
            int begin=i;while(i<s.length()&&"-+0123456789.eE".indexOf(s.charAt(i))>=0)i++;
            if(begin==i)throw error();try{return Double.parseDouble(s.substring(begin,i));}catch(NumberFormatException e){throw error();}
        }
        String string(){
            if(i>=s.length()||s.charAt(i++)!='"')throw error();StringBuilder b=new StringBuilder();
            while(i<s.length()){char c=s.charAt(i++);if(c=='"')return b.toString();if(c!='\\'){if(c<32)throw error();b.append(c);continue;}
                if(i==s.length())throw error();c=s.charAt(i++);
                switch(c){case '"','\\','/'->b.append(c);case 'b'->b.append('\b');case 'f'->b.append('\f');case 'n'->b.append('\n');case 'r'->b.append('\r');case 't'->b.append('\t');case 'u'->{if(i+4>s.length())throw error();b.append((char)Integer.parseInt(s.substring(i,i+4),16));i+=4;}default->throw error();}
            }throw error();
        }
    }
    static double number(Object o){return o instanceof Number n?n.doubleValue():Double.NaN;}
    static String string(Object o){return o instanceof String s?s:"";}
    // The public calculation input uses anonymous IDs. Legacy test/raw input
    // may use addresses internally for uniqueness, but never exports them.
    static String sourceId(Map<?,?> m){String id=string(m.get("buildingId"));return id.isBlank()?string(m.get("address")):id;}
    static List<?> list(Object o){return o instanceof List<?> a?a:List.of();}
    static P geoPoint(Object o){List<?> a=list(o);if(a.size()<2)return null;double lon=number(a.get(0)),lat=number(a.get(1));return Double.isFinite(lon)&&Double.isFinite(lat)?P.of(lat,lon):null;}
    static List<P> ring(Object o){List<P> out=new ArrayList<>();for(Object p:list(o)){P q=geoPoint(p);if(q!=null)out.add(q);}return out;}
    static boolean inside(P p){return p.lat()>=MIN_LAT&&p.lat()<=MAX_LAT&&p.lon()>=MIN_LON&&p.lon()<=MAX_LON;}
    static House house(Map<?,?> m,double flats,P center,String buildingId){
        String raw=string(m.get("houseGeomGeoJson"));String type="";List<List<P>> rings=new ArrayList<>();
        try{Object decoded=Json.parse(raw);if(decoded instanceof Map<?,?> geo){type=string(geo.get("type"));Object cs=geo.get("coordinates");
            if(type.equals("Polygon")){List<?> a=list(cs);if(!a.isEmpty())rings.add(ring(a.get(0)));}
            else if(type.equals("MultiPolygon"))for(Object poly:list(cs)){List<?> a=list(poly);if(!a.isEmpty())rings.add(ring(a.get(0)));}
            else if(type.equals("Point")){P p=geoPoint(cs);if(p!=null)rings.add(List.of(p));}
        }}catch(RuntimeException ignored){}
        return new House(buildingId,flats,center,raw,type,rings);
    }
    static boolean validBuilding(House h){
        if(!Set.of("Polygon","MultiPolygon","Point").contains(h.geometryType)||h.rings.isEmpty())return false;
        for(List<P> ring:h.rings){
            if(ring.size()<(h.geometryType.equals("Point")?1:4))return false;
            for(P p:ring)if(p.dist(h.center)>250)return false;
        }
        return true;
    }
    static List<P> boundarySamples(House h){
        List<P> points=new ArrayList<>();for(List<P> r:h.rings){
            if(r.size()==1){points.add(r.get(0));continue;}
            for(int i=1;i<r.size();i++){P a=r.get(i-1),b=r.get(i);int n=Math.max(1,(int)Math.ceil(a.dist(b)/5));
                for(int j=0;j<n;j++)points.add(a.at(b,j/(double)n));}
        }
        return points;
    }
    static double boundaryDistance(P p,House h){
        double best=Double.POSITIVE_INFINITY;
        for(List<P> r:h.rings){if(r.size()==1)best=Math.min(best,p.dist(r.get(0)));else for(int i=1;i<r.size();i++)best=Math.min(best,project(p,r.get(i-1),r.get(i)).distance());}
        return best;
    }

    interface WalkGuard { boolean allowed(Way w,P a,P b); }
    static final class Network {
        final Grid<RoadPart> roads=new Grid<>();final Grid<WalkPart> walk=new Grid<>();final List<WNode> vertices=new ArrayList<>();
        final Map<String,WNode> shared=new HashMap<>();final Map<Integer,GEdge> edgeById=new HashMap<>();
        Network(Data data,List<GEdge> edges){this(data,edges,null);}
        // A separate guarded graph is used for existing-crossing catchments.
        // The original frontage graph and its allocation remain unchanged.
        Network(Data data,List<GEdge> edges,WalkGuard guard){
            Set<Long> assessed=new HashSet<>();
            for(GEdge e:edges){
                edgeById.put(e.g.id,e);assessed.addAll(e.g.ways);
                double at=e.g.sourceFrom;
                for(int i=1;i<e.g.line.size();i++){P a=e.g.line.get(i-1),b=e.g.line.get(i);if(a.dist(b)>EPS)roads.add(new RoadPart(e,a,b,at),a,b);at+=a.dist(b);}
            }
            for(Way w:data.ways()){
                if(!walking(w,assessed))continue;
                for(int i=1;i<w.v.size();i++){
                    V a=w.v.get(i-1),b=w.v.get(i);double len=a.p().dist(b.p());if(len<EPS||clipSegment(a.p(),b.p())==null)continue;
                    // Shared OSM nodes are connected, but different levels do
                    // not merge merely from overlapping coordinates.
                    WNode prev=shared(w,a);
                    int n=Math.max(1,(int)Math.ceil(len/WALK_STEP));
                    for(int j=1;j<=n;j++){
                        WNode next=j==n?shared(w,b):node(a.p().at(b.p(),j/(double)n),w.layer());
                        double l=prev.p.dist(next.p);if(l<EPS){prev=next;continue;}
                        if(guard==null||guard.allowed(w,prev.p,next.p)){
                            prev.links.add(new Link(next,l));next.links.add(new Link(prev,l));walk.add(new WalkPart(w.id,prev,next),prev.p,next.p);
                            if(guard==null){consider(prev,a.p(),b.p());consider(next,a.p(),b.p());}
                        }prev=next;
                    }
                }
            }
            if(guard==null)dijkstra();
        }
        static boolean walking(Way w,Set<Long> assessed){
            if(w.restricted()||w.stationInterior()||w.tag("area").equals("yes"))return false;
            if(w.foot())return true;
            if(w.klass().equals("cycleway")&&w.tag("foot").matches("yes|designated|permissive"))return true;
            return !assessed.contains(w.id)&&w.publicMotorRoad()&&!w.gradeOnly()&&!w.tag("expressway").equals("yes")
                &&Set.of("service","residential","living_street").contains(w.klass());
        }
        WNode node(P p,String layer){WNode n=new WNode(vertices.size(),p,layer);vertices.add(n);return n;}
        WNode shared(Way w,V v){return shared.computeIfAbsent(w.layer()+"\0"+vertex(v),k->node(v.p(),w.layer()));}
        static int compareAnchor(Anchor a,Anchor b){int d=Integer.compare(a.edgeId,b.edgeId);return d!=0?d:Double.compare(a.at,b.at);}
        void consider(WNode n,P a,P b){
            if(!inside(n.p))return;
            for(RoadPart p:roads.query(n.p,n.p,ROAD_ACCESS)){
                Gap g=p.edge.g;Way w=g.sourceRoad.w;
                if(g.gradeOnly||w.grade()||w.tag("expressway").equals("yes")||w.klass().endsWith("_link")||!w.layer().equals(n.layer))continue;
                double t=rawProjection(n.p,p.a,p.b);if(!Double.isFinite(t)||t<0||t>1)continue;
                P q=p.a.at(p.b,t);double offset=n.p.dist(q);
                if(offset>ROAD_ACCESS||offset>3&&sin(a,b,p.a,p.b)>.5)continue;
                // Offset is a cost-of-association proxy, not a permission to
                // cross the road. Do not jump over another assessed axis.
                if(blocked(n.p,q,p.edge.g.id))continue;
                double at=Math.max(g.sourceFrom+EPS,Math.min(g.sourceTo-EPS,p.at+p.a.dist(p.b)*t));
                Anchor anchor=new Anchor(g.id,w.id,at,q,offset);
                if(n.anchor==null||offset<n.cost-EPS||Math.abs(offset-n.cost)<=EPS&&compareAnchor(anchor,n.anchor)<0){n.cost=offset;n.anchor=anchor;}
            }
        }
        boolean blocked(P a,P b,int targetEdge){
            if(a.dist(b)<.05)return false;
            for(RoadPart x:roads.query(a,b,0)){
                if(x.edge.g.id==targetEdge||!x.edge.g.sourceRoad.w.layer().equals("0"))continue;
                double t=intersect(a,b,x.a,x.b);if(Double.isFinite(t)&&t>.001&&t<.999)return true;
            }
            return false;
        }
        void dijkstra(){
            PriorityQueue<Label> q=new PriorityQueue<>(Comparator.comparingDouble(Label::cost).thenComparingInt(x->x.node.id));
            for(WNode n:vertices)if(n.anchor!=null)q.add(new Label(n,n.cost));
            while(!q.isEmpty()){
                Label l=q.remove();WNode n=l.node;if(l.cost>n.cost+EPS||n.cost>MAX_WALK)continue;
                for(Link k:n.links){
                    WNode m=k.to;double c=n.cost+k.length;if(c>MAX_WALK)continue;
                    if(c<m.cost-EPS||Math.abs(c-m.cost)<=EPS&&m.anchor!=null&&compareAnchor(n.anchor,m.anchor)<0){m.cost=c;m.anchor=n.anchor;m.next=n;q.add(new Label(m,c));}
                }
            }
        }
        // Nearest physically mapped local connector first, then follow the
        // network. Do not leap over a nearer disconnected route to a more
        // distant route simply because the latter reaches a major street.
        Connection nearest(P p,double radius){
            WalkPart best=null;P snap=null;double distance=Double.POSITIVE_INFINITY,bt=0;
            for(WalkPart w:walk.query(p,p,radius)){
                if(!w.a.layer.equals("0"))continue;
                Projection pr=project(p,w.a.p,w.b.p);if(pr.distance()>radius)continue;
                P x=w.a.p.at(w.b.p,pr.t());if(blocked(p,x,-1))continue;
                if(pr.distance()<distance-EPS||Math.abs(pr.distance()-distance)<=EPS&&(best==null||w.way<best.way||w.way==best.way&&w.a.id<best.a.id)){best=w;snap=x;distance=pr.distance();bt=pr.t();}
            }
            if(best==null)return null;
            double len=best.a.p.dist(best.b.p);double x=best.a.cost+bt*len,y=best.b.cost+(1-bt)*len;
            WNode via=x<=y?best.a:best.b;double cost=distance+Math.min(x,y);
            return new Connection(p,snap,via,distance,cost,best.way,best,bt);
        }
        Connection nearestBoundary(House h){
            Connection best=null;for(P p:boundarySamples(h)){
                Connection c=nearest(p,HOUSE_SNAP);if(c==null)continue;
                if(best==null||c.connector<best.connector-EPS||Math.abs(c.connector-best.connector)<=EPS&&c.cost<best.cost)best=c;
            }
            return best;
        }
        Access access(Connection c,long entrance,double weight,String evidence){
            if(c==null||c.via.anchor==null||!Double.isFinite(c.cost)||c.cost>MAX_WALK)return null;
            List<P> path=new ArrayList<>();path.add(c.origin);if(c.origin.dist(c.snap)>EPS)path.add(c.snap);
            WNode n=c.via;int limit=vertices.size()+1;
            while(n!=null){if(path.get(path.size()-1).dist(n.p)>EPS)path.add(n.p);if(--limit==0)throw new IllegalStateException("Pedestrian predecessor cycle");n=n.next;}
            Anchor anchor=c.via.anchor;if(path.get(path.size()-1).dist(anchor.point)>EPS)path.add(anchor.point);
            if(path.size()==1)path.add(anchor.point);
            return new Access(entrance,weight,evidence,anchor,c.cost,c.connector,c.pedestrianWay,List.copyOf(path));
        }
    }

    static ApartmentDemand build(Data data,List<GEdge> edges,Path source,String ref)throws IOException{
        byte[] raw=Files.readAllBytes(source);
        List<?> rows=list(Json.parse(new String(raw,StandardCharsets.UTF_8)));if(rows.isEmpty())throw new IOException("Empty apartment source");
        List<House> houses=new ArrayList<>();Set<String> addresses=new HashSet<>();Map<String,Integer> geoms=new HashMap<>();
        int unknown=0,unlocated=0,rowNumber=0;double known=0,unlocatedFlats=0;
        for(Object row:rows){rowNumber++;if(!(row instanceof Map<?,?> m))throw new IOException("Invalid codificator record");
            double flats=number(m.get("flats"));if(!Double.isFinite(flats)||flats<=0){unknown++;continue;}
            String id=sourceId(m);if(id.isBlank()||!addresses.add(id))throw new IOException("Missing or duplicate codificator building identifier at row "+rowNumber);
            known+=flats;double lat=number(m.get("lat")),lon=number(m.get("lon"));
            if(!Double.isFinite(lat)||!Double.isFinite(lon)||!inside(P.of(lat,lon))){unlocated++;unlocatedFlats+=flats;continue;}
            House h=house(m,flats,P.of(lat,lon),String.format(Locale.ROOT,"KZN-%05d",rowNumber));houses.add(h);geoms.merge(h.rawGeometry,1,Integer::sum);
        }
        Network net=new Network(data,edges);
        Grid<Entrance> ent=new Grid<>();for(Entrance e:data.entrances())ent.add(e,e.p(),e.p());
        Map<Integer,List<Load>> all=new HashMap<>();
        for(House h:houses){
            if(!validBuilding(h)){h.status="unreliable_geocode";continue;}
            // Repeated street / locality centroid or identical footprint
            // across distinct addresses is deliberately not assumed to be a house.
            if(geoms.getOrDefault(h.rawGeometry,0)>1){h.status="ambiguous_geocode";continue;}
            List<Entrance> entrances=new ArrayList<>();
            if(!h.geometryType.equals("Point"))for(Entrance e:ent.query(h.center,h.center,256))
                if(boundaryDistance(e.p(),h)<=ENTRANCE_FOOTPRINT)entrances.add(e);
            entrances.sort(Comparator.comparingLong(Entrance::id));h.knownEntrances=entrances.size();
            if(entrances.isEmpty()){
                Access x=net.access(net.nearestBoundary(h),0,h.flats,h.geometryType.equals("Point")?"geocoded_point":"footprint_connector");
                if(x!=null)h.accesses.add(x);
            }else{
                double each=h.flats/entrances.size();
                for(Entrance e:entrances){Access x=net.access(net.nearest(e.p(),ENTRANCE_SNAP),e.id(),each,"mapped_entrance");if(x!=null)h.accesses.add(x);}
            }
            h.status=h.accesses.isEmpty()?"no_connected_access":h.assigned()<h.flats-EPS?"partially_connected":"connected";
            for(Access x:h.accesses)all.computeIfAbsent(x.anchor.edgeId,k->new ArrayList<>()).add(new Load(x.anchor.at,x.weight));
        }
        Map<Integer,Loads> loads=new TreeMap<>();for(var e:all.entrySet())loads.put(e.getKey(),new Loads(e.getValue()));
        ApartmentDemand d=new ApartmentDemand(ref,gitBlob(raw),sha(raw,"SHA-256"),data.stamp(),rows.size(),unknown,unlocated,known,unlocatedFlats,
                edges.stream().mapToDouble(e->e.g.length).sum(),List.copyOf(houses),Collections.unmodifiableMap(loads));
        if(d.assigned<=0||d.assigned>known+EPS)throw new IOException("Invalid apartment allocation "+d.assigned+" / "+known);
        System.out.printf(Locale.ROOT,"Apartment source %d records, %.0f known flats, %d OSM entrances; %.2f flats linked (%.2f%%), %d road edges, %d pedestrian vertices%n",
            rows.size(),known,data.entrances().size(),d.assigned,100*d.assigned/known,loads.size(),net.vertices.size());
        for(String status:List.of("connected","partially_connected","no_connected_access","unreliable_geocode","ambiguous_geocode")){
            List<House> hs=houses.stream().filter(h->h.status.equals(status)).toList();
            System.out.printf(Locale.ROOT,"Apartments %s: %d addresses, %.2f flats, %.2f linked%n",status,hs.size(),hs.stream().mapToDouble(h->h.flats).sum(),hs.stream().mapToDouble(House::assigned).sum());
        }
        return d;
    }
    String metadata(){
        return "\"weightModel\":"+q(MODEL)+",\"weightSourceRef\":"+q(sourceRef)+",\"weightSourceBlob\":"+q(sourceBlob)+",\"weightSourceSha256\":"+q(sourceSha256)+
            ",\"weightTotal\":"+f6(assigned)+",\"knownFlats\":"+f6(knownFlats)+",\"unlocatedFlats\":"+f6(unlocatedFlats)+",\"sourceRecords\":"+sourceRecords+
            ",\"unknownFlatsRecords\":"+unknownFlats+",\"unlocatedRecords\":"+unlocatedRecords;
    }
    void write(Path dest)throws IOException{
        try(BufferedWriter out=Files.newBufferedWriter(dest,StandardCharsets.UTF_8)){
            out.write("{\"type\":\"FeatureCollection\",\"model\":"+q(MODEL)+",\"baseModel\":"+q(GRAPH_MODEL)+",\"osmTimestamp\":"+q(stamp)+
                ",\"networkLength\":"+fmt(networkLength)+","+metadata()+",\"edgeWeights\":{");
            boolean first=true;for(var entry:byEdge.entrySet()){if(!first)out.write(",");first=false;out.write(q(entry.getKey().toString())+":"+f6(entry.getValue().total()));}
            out.write("},\"features\":[");first=true;
            for(House h:houses){
                if(!first)out.write(",");first=false;
                out.write("{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":"+coord(h.center)+"},\"properties\":{\"buildingId\":"+q(h.buildingId)+
                    ",\"flats\":"+f6(h.flats)+",\"assignedWeight\":"+f6(h.assigned())+",\"status\":"+q(h.status)+",\"geometryType\":"+q(h.geometryType)+",\"knownEntrances\":"+h.knownEntrances+",\"accesses\":[");
                boolean fa=true;for(Access a:h.accesses){if(!fa)out.write(",");fa=false;
                    out.write("{\"entranceId\":"+a.entranceId+",\"weight\":"+f6(a.weight)+",\"evidence\":"+q(a.evidence)+",\"edgeId\":"+a.anchor.edgeId+
                        ",\"way\":"+a.anchor.way+",\"sourceAt\":"+f6(a.anchor.at)+",\"networkDistance\":"+fmt(a.metres)+",\"connectorMetres\":"+fmt(a.connector)+
                        ",\"pedestrianWay\":"+a.pedestrianWay+",\"coordinates\":["+String.join(",",a.path.stream().map(CrossingGaps::coord).toList())+"]}");
                }out.write("]}}");
            }out.write("]}\n");
        }
    }
    static String pointRow(String address,double flats,P p){
        return "{\"address\":"+q(address)+",\"flats\":"+flats+",\"lat\":"+p.lat()+",\"lon\":"+p.lon()+
            ",\"houseGeomGeoJson\":"+q("{\"type\":\"Point\",\"coordinates\":"+coord(p)+"}")+"}";
    }
    static void regression(){
        Path file=null;try{
            P a=new P(5000,5000),b=new P(6000,5000);
            V va=new V(9201,a),vb=new V(9202,b);
            Way road=testWay(9200,"Apartment test","secondary",true,va,vb);
            Way foot=testWay(9203,"","footway",false,new V(9204,new P(5000,5010)),new V(9205,new P(6000,5010)));foot.tags.put("footway","sidewalk");
            Way desire=testWay(9206,"","footway",false,new V(9207,new P(5500,4990)),new V(9208,new P(5500,5005)));
            // This transverse path spans the axis, but is not a mapped existing crossing.
            Data data=new Data(List.of(road,foot,desire),List.of(new Crossing(va.id(),a,Map.of()),new Crossing(vb.id(),b,Map.of())),"test",
                List.of(new Entrance(9210,new P(5100,5015)),new Entrance(9211,new P(5110,5015))));
            P c=new P(5105,5020);String ring="["+String.join(",",List.of(new P(5095,5015),new P(5115,5015),new P(5115,5025),new P(5095,5025),new P(5095,5015)).stream().map(CrossingGaps::coord).toList())+"]";
            String polygon="{\"address\":\"First\",\"flats\":20,\"lat\":"+c.lat()+",\"lon\":"+c.lon()+",\"houseGeomGeoJson\":"+q("{\"type\":\"Polygon\",\"coordinates\":["+ring+"]}")+"}";
            // The third home is geometrically close but across the assessed
            // road, with no mapped approach on its own side.
            file=Files.createTempFile("kicu-apartment-regression",".json");
            Files.writeString(file,"["+polygon+","+pointRow("Second",90,new P(5900,5015))+","+pointRow("Blocked",30,new P(5900,4990))+"]",StandardCharsets.UTF_8);
            List<GEdge> edges=calculateEdges(data,true);
            ApartmentDemand d=build(data,edges,file,"fixture");
            check(Math.abs(d.knownFlats-140)<.001&&Math.abs(d.assigned-110)<.001,"Only accessible apartment mass allocated");
            check(d.houses.get(0).knownEntrances==2&&d.houses.get(0).accesses.size()==2&&d.houses.get(0).accesses.stream().allMatch(x->Math.abs(x.weight-10)<.001),"Split flat count between mapped entrances without double counting");
            check(d.houses.get(2).accesses.isEmpty(),"Do not connect a house across an assessed road");
            var cs=PriorityAnalysis.find(data,edges);check(cs.size()==1,"Apartment counterfactual fixture candidate");
            var state=new PriorityAnalysis.State(edges,d);var t=PriorityAnalysis.trial(state,cs.get(0),5);
            check(Math.abs(t.gain()[5]-110)<.001&&Math.abs(t.physicalGain()[5]-1000)<.001,"Apartment and length reductions use distinct units");
            double[] masses=t.sim().edges().stream().mapToDouble(e->d.mass(t.sim().originals().get(e.g.id).id,e.g)).sorted().toArray();
            check(masses.length==2&&Math.abs(masses[0]-20)<.001&&Math.abs(masses[1]-90)<.001,"Crossing cut preserves exact side assignments instead of prorating by road length");
            check(Math.abs(t.penaltyDensity()-.11)<.001&&Math.abs(t.sim().metrics().total()-110)<.001,"Penalty density and apartment mass conservation");
            check(Math.abs(PriorityAnalysis.trial(new PriorityAnalysis.State(edges),cs.get(0),5).gain()[5]-1000)<.001,"The unweighted plan is preserved");
            System.out.println("Apartment-demand regressions passed");
        }catch(IOException e){throw new IllegalStateException(e);}finally{if(file!=null)try{Files.deleteIfExists(file);}catch(IOException ignored){}}
    }

}
