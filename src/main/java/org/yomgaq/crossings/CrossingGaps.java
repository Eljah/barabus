package org.yomgaq.crossings;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import javax.xml.stream.*;

/** Geometry screening, not a legal classification of roads. All distances in ground metres. */
public final class CrossingGaps {
    static final double MIN_LAT=55.5569494, MIN_LON=48.7235616, MAX_LAT=55.9538704, MAX_LON=49.4521040;
    static final String BOX=MIN_LAT+","+MIN_LON+","+MAX_LAT+","+MAX_LON;
    static final double Y=111195.08, X=Y*Math.cos(Math.toRadians((MIN_LAT+MAX_LAT)/2));
    static final Set<String> SHARED_LOCAL=Set.of("service","residential","living_street");
    static final Set<String> MOTOR=Set.of("motorway","trunk","primary","secondary","tertiary","residential","unclassified","living_street","service","primary_link","secondary_link","tertiary_link","trunk_link","motorway_link");
    static final Set<String> PED=Set.of("footway","path","pedestrian","steps");
    static final double SNAP=3, DEDUP=5, SIDEWALK=20, STEP=10;
    static final String GRAPH_MODEL="crossing-route-graph-v10";
    // Conservative, auditable inference of a separately mapped sidewalk.
    static final double SW_STEP=5, SW_MIN_OFFSET=1.5, SW_MAX_OFFSET=20, SW_SIN=.5, SW_COMPETE=2;
    record SideEvidence(double length,double tagged,double taggedRun,double inferred,double inferredRun,
                        boolean crossing,boolean taggedQualified,boolean inferredQualified,List<Long> ways){
        static SideEvidence none(double length){return new SideEvidence(length,0,0,0,0,false,false,false,List.of());}
        boolean qualified(){return taggedQualified||inferredQualified;}
    }
    // A service road can share a sidewalk with an already assessed, higher
    // status street. Record the exclusion and its actual geometric evidence.
    static final double SERVICE_SHARED_FRACTION=.60, SERVICE_SHARED_RUN=20;
    static final Set<String> ACCESS_ONLY_SERVICE=Set.of("parking_aisle","driveway","drive-through","emergency_access");
    record ServiceExclusion(String reason,double shared,double longest,List<Long> sidewalks,List<Long> mainRoads){}
    record P(double x,double y) {
        static P of(double lat,double lon){return new P((lon-MIN_LON)*X,(lat-MIN_LAT)*Y);}
        double lat(){return y/Y+MIN_LAT;} double lon(){return x/X+MIN_LON;}
        double dist(P p){return Math.hypot(x-p.x,y-p.y);}
        P at(P p,double t){return new P(x+(p.x-x)*t,y+(p.y-y)*t);}
    }
    record V(long id,P p) {}
    static final class Way {
        long id; List<V> v=new ArrayList<>(); Map<String,String> tags=new HashMap<>(); double[] cum;
        SideEvidence geometry;boolean continuedResidential;ServiceExclusion serviceExclusion;
        Way(long id){this.id=id;}
        String tag(String k){return tags.getOrDefault(k,"");}
        String name(){return tag("name").strip();}
        String klass(){return tag("highway");}
        String layer(){if(tags.containsKey("layer"))return tag("layer");if(tag("bridge").matches("yes|viaduct|movable|boardwalk"))return "1";if(tag("tunnel").equals("yes"))return "-1";return "0";}
        boolean restricted(){return Set.of("no","private").contains(tag("foot"))||(!tag("foot").matches("yes|designated|permissive")&&Set.of("no","private").contains(tag("access")));}
        boolean gradeOnly(){return klass().matches("motorway(_link)?")||tag("motorroad").equals("yes");}
        boolean publicMotorRoad(){
            if(!MOTOR.contains(klass())||tag("area").equals("yes")||stationInterior())return false;
            String motorAccess=tag("motorcar");if(motorAccess.isEmpty())motorAccess=tag("motor_vehicle");if(motorAccess.isEmpty())motorAccess=tag("vehicle");if(motorAccess.isEmpty())motorAccess=tag("access");
            return !Set.of("no","private").contains(motorAccess);
        }
        boolean residentialCandidate(){
            // A local street is not automatically shared space. Explicit living
            // street / very-low-speed evidence is excluded from this extension.
            return klass().equals("residential")&&publicMotorRoad()
                &&!tag("living_street").equals("yes")
                &&!tag("zone:traffic").contains("living_street")
                &&!tag("maxspeed").matches("RU:living_street|[0-9]|1[0-9]|20");
        }
        boolean urbanSpeed(){return List.of("maxspeed","maxspeed:forward","maxspeed:backward").stream()
            .map(this::tag).anyMatch(s->s.matches("RU:urban|[3-9][0-9]|[1-9][0-9][0-9]"));}
        List<String> residentialEvidence(){
            List<String> evidence=new ArrayList<>();
            if(!residentialCandidate())return evidence;
            if(tag("lanes").matches("[2-9][0-9]*"))evidence.add("lanes");
            if(side())evidence.add("sidewalk_tag");
            if(urbanSpeed())evidence.add("urban_speed");
            if(geometry!=null&&geometry.taggedQualified)evidence.add("sidewalk_geometry_tagged");
            if(geometry!=null&&geometry.inferredQualified)evidence.add("sidewalk_geometry_inferred");
            if(continuedResidential&&evidence.isEmpty())evidence.add("connected_street");
            return evidence;
        }
        boolean residentialStreet(){
            if(!residentialCandidate())return false;
            return tag("lanes").matches("[2-9][0-9]*")||side()||urbanSpeed()||geometry!=null&&geometry.qualified();
        }
        boolean major(){return major(false);}
        boolean major(boolean sameStreetContinuation){
            return baseMajor(sameStreetContinuation)&&serviceExclusion==null&&!accessOnlyService()&&!explicitSharedService();
        }
        boolean accessOnlyService(){return klass().equals("service")&&ACCESS_ONLY_SERVICE.contains(tag("service"));}
        boolean explicitSharedService(){
            if(!klass().equals("service")||Set.of("no","private").contains(tag("foot"))||gradeOnly()
                ||tag("expressway").equals("yes")||tag("dual_carriageway").equals("yes"))return false;
            return tag("living_street").equals("yes")||tag("zone:traffic").contains("living_street")
                ||tag("maxspeed").matches("RU:living_street|[0-9]|1[0-9]|20");
        }
        boolean baseMajor(boolean sameStreetContinuation){
            if(!publicMotorRoad())return false;
            // Keep the existing explicit access/direction exceptions, but also
            // include ordinary two-way residential streets with street evidence.
            // Service-access and shared-corridor filtering is applied by major().
            boolean explicitlyRestricted=Set.of("no","private").contains(tag("foot"))||gradeOnly()||tag("expressway").equals("yes")||tag("dual_carriageway").equals("yes");
            return !SHARED_LOCAL.contains(klass())||one()||tag("junction").matches("roundabout|circular")||explicitlyRestricted||residentialStreet()||sameStreetContinuation&&residentialCandidate();
        }
        String chainKey(){return !name().isEmpty()?"name:"+name():!tag("ref").isBlank()?"ref:"+tag("ref"):"class:"+klass();}
        boolean stationInterior(){return tag("railway").matches("subway|platform|station|halt")||tag("public_transport").matches("platform|station|stop_position")||tag("indoor").matches("yes|corridor|room|area")||tag("subway").equals("yes");}
        boolean foot(){return PED.contains(klass())&&!restricted()&&!stationInterior();}
        boolean grade(){return (!tag("bridge").isEmpty()&&!tag("bridge").equals("no"))||(!tag("tunnel").isEmpty()&&!Set.of("no","building_passage","culvert").contains(tag("tunnel")));}
        boolean explicit(){return !Set.of("no","informal").contains(tag("crossing"))&&(tag("footway").equals("crossing")||(!tag("crossing").isEmpty()));}
        boolean side(){for(String k:List.of("sidewalk","sidewalk:left","sidewalk:right","sidewalk:both"))if(tag(k).matches("yes|left|right|both|separate"))return true;return false;}
        boolean one(){return tag("oneway").matches("yes|1|-1|true");}
        void init(){cum=new double[v.size()];for(int i=1;i<v.size();i++)cum[i]=cum[i-1]+v.get(i).p.dist(v.get(i-1).p);}
        double len(){return cum[cum.length-1];}
    }
    record Crossing(long id,P p,Map<String,String> tags) {}
    record Entrance(long id,P p) {}
    record Data(List<Way> ways,List<Crossing> crossings,String stamp,List<Entrance> entrances) {
        Data(List<Way> ways,List<Crossing> crossings,String stamp){this(ways,crossings,stamp,List.of());}
    }
    static String attr(XMLStreamReader r,String name){return r.getAttributeValue(null,name);}
    static Data read(Path path) throws Exception {
        XMLInputFactory f=XMLInputFactory.newFactory();f.setProperty(XMLInputFactory.SUPPORT_DTD,false);f.setProperty("javax.xml.stream.isSupportingExternalEntities",false);
        List<Way> ways=new ArrayList<>();List<Crossing> crossings=new ArrayList<>();Map<Long,Entrance> entrances=new TreeMap<>();Map<Long,P> nodes=new HashMap<>();String stamp="";
        try(InputStream in=Files.newInputStream(path)){
            XMLStreamReader r=f.createXMLStreamReader(in);Way w=null;Crossing n=null;
            while(r.hasNext()){
                int e=r.next();
                if(e==XMLStreamConstants.START_ELEMENT){
                    switch(r.getLocalName()){
                        case "meta" -> {String s=attr(r,"osm_base");if(s!=null)stamp=s;}
                        case "remark" -> throw new IOException("Overpass error: "+r.getElementText());
                        case "way" -> w=new Way(Long.parseLong(attr(r,"id")));
                        case "node" -> {n=new Crossing(Long.parseLong(attr(r,"id")),P.of(Double.parseDouble(attr(r,"lat")),Double.parseDouble(attr(r,"lon"))),new HashMap<>());nodes.put(n.id,n.p);}
                        case "nd" -> {if(w!=null){String lat=attr(r,"lat"),lon=attr(r,"lon"),ref=attr(r,"ref");if(lat!=null&&lon!=null)w.v.add(new V(ref==null?0:Long.parseLong(ref),P.of(Double.parseDouble(lat),Double.parseDouble(lon))));else if(ref!=null&&nodes.containsKey(Long.parseLong(ref)))w.v.add(new V(Long.parseLong(ref),nodes.get(Long.parseLong(ref))));else throw new IOException("Missing way geometry");}}
                        case "tag" -> {String k=attr(r,"k"),v=attr(r,"v");if(w!=null)w.tags.put(k,v);else if(n!=null)n.tags.put(k,v);}
                    }
                }else if(e==XMLStreamConstants.END_ELEMENT){
                    if(r.getLocalName().equals("way")&&w!=null){if(w.v.size()>1&&w.tags.containsKey("highway")){w.init();if(w.len()>0.01)ways.add(w);}w=null;}
                    if(r.getLocalName().equals("node")&&n!=null){
                        if("crossing".equals(n.tags.get("highway"))&&!Set.of("no","informal").contains(n.tags.getOrDefault("crossing",""))&&!"no".equals(n.tags.get("foot")))crossings.add(n);
                        String entrance=n.tags.getOrDefault("entrance","");
                        if(!entrance.isBlank()&&!Set.of("no","emergency","exit","service","garage").contains(entrance))entrances.put(n.id,new Entrance(n.id,n.p));
                        n=null;
                    }
                }
            }
            r.close();
        }
        return new Data(ways,crossings,stamp,List.copyOf(entrances.values()));
    }
    static void validate(Data d,boolean fresh) throws IOException {
        if(d.ways.size()<10000||d.crossings.size()<1000)throw new IOException("Incomplete Kazan extract: "+d.ways.size()+" ways, "+d.crossings.size()+" crossings");
        Instant t;try{t=Instant.parse(d.stamp);}catch(Exception e){throw new IOException("Missing OSM timestamp",e);}
        if(fresh&&(t.isBefore(Instant.now().minus(Duration.ofDays(7)))||t.isAfter(Instant.now().plus(Duration.ofDays(1)))))throw new IOException("Not a fresh OSM snapshot: "+t);
    }
    static void download(Path dest) throws Exception {
        String query="[out:xml][timeout:180];(way[highway]("+BOX+");node[highway=crossing]("+BOX+");node[entrance]("+BOX+"););out body geom;";
        List<String> urls=new ArrayList<>();String custom=System.getenv("OVERPASS_URL");if(custom!=null&&!custom.isBlank())urls.add(custom);
        urls.addAll(List.of("https://overpass-api.de/api/interpreter","https://overpass.kumi.systems/api/interpreter","https://overpass.private.coffee/api/interpreter"));
        HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NORMAL).build();
        Path tmp=dest.resolveSibling(dest.getFileName()+".tmp");
        for(String url:urls)for(String method:List.of("GET","POST")){try{
            System.out.println("Downloading "+method+" "+url+" bbox "+BOX);
            String encoded="data="+URLEncoder.encode(query,StandardCharsets.UTF_8);HttpRequest.Builder builder=HttpRequest.newBuilder(URI.create(method.equals("GET")?url+"?"+encoded:url)).timeout(Duration.ofMinutes(3)).header("User-Agent","KICU-crossing-gaps/1.1 (+https://github.com/Eljah/yomgaq)");HttpRequest req=(method.equals("GET")?builder.GET():builder.header("Content-Type","application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(encoded))).build();
            HttpResponse<Path> resp=http.send(req,HttpResponse.BodyHandlers.ofFile(tmp));
            if(resp.statusCode()!=200)throw new IOException("HTTP "+resp.statusCode());
            Data d=read(tmp);validate(d,true);Files.move(tmp,dest,StandardCopyOption.REPLACE_EXISTING);System.out.println("OSM "+d.stamp+" "+d.ways.size()+" ways / "+d.crossings.size()+" crossings");return;
        }catch(Exception ex){System.err.println(url+": "+ex.getMessage());Files.deleteIfExists(tmp);}}
        throw new IOException("Fresh OSM download failed on every endpoint; existing published data must be preserved");
    }
    record Projection(double distance,double t){}
    static Projection project(P p,P a,P b){double dx=b.x-a.x,dy=b.y-a.y,den=dx*dx+dy*dy;double t=den==0?0:Math.max(0,Math.min(1,((p.x-a.x)*dx+(p.y-a.y)*dy)/den));return new Projection(p.dist(a.at(b,t)),t);}
    static double sin(P a,P b,P c,P d){double x=b.x-a.x,y=b.y-a.y,u=d.x-c.x,v=d.y-c.y;return Math.abs(x*v-y*u)/(Math.hypot(x,y)*Math.hypot(u,v)+1e-15);}
    static double intersect(P a,P b,P c,P d){double x=b.x-a.x,y=b.y-a.y,u=d.x-c.x,v=d.y-c.y,den=x*v-y*u;if(Math.abs(den)<1e-8)return Double.NaN;double h=c.x-a.x,k=c.y-a.y,t=(h*v-k*u)/den,s=(h*y-k*x)/den;return t>=-1e-7&&t<=1+1e-7&&s>=-1e-7&&s<=1+1e-7?Math.max(0,Math.min(1,t)):Double.NaN;}
    static final class Grid<T> {
        final Map<Long,List<T>> map=new HashMap<>(); final double size=80;
        long key(int x,int y){return ((long)x<<32)^(y&0xffffffffL);}
        int floor(double a){return (int)Math.floor(a/size);}
        void add(T item,P a,P b){for(int x=floor(Math.min(a.x,b.x));x<=floor(Math.max(a.x,b.x));x++)for(int y=floor(Math.min(a.y,b.y));y<=floor(Math.max(a.y,b.y));y++)map.computeIfAbsent(key(x,y),k->new ArrayList<>()).add(item);}
        Set<T> query(P a,P b,double pad){Set<T> r=Collections.newSetFromMap(new IdentityHashMap<>());for(int x=floor(Math.min(a.x,b.x)-pad);x<=floor(Math.max(a.x,b.x)+pad);x++)for(int y=floor(Math.min(a.y,b.y)-pad);y<=floor(Math.max(a.y,b.y)+pad);y++)r.addAll(map.getOrDefault(key(x,y),List.of()));return r;}
    }
    record Seg(Way w,P a,P b,int i){}
    record Event(double at,String kind,long id){}
    record Sample(double at,double metres,boolean supported){}
    static final class Road {
        final Way w; final List<Event> events=new ArrayList<>();final List<Sample> samples=new ArrayList<>(); final List<Double> junctions=new ArrayList<>();
        Road(Way w){this.w=w;}
    }
    static String vertex(V v){return v.id!=0?"n"+v.id:"p"+Math.round(v.p.x*100)+":"+Math.round(v.p.y*100);}
    static String endpoint(Way w,int rev){return w.chainKey()+"\u0000"+vertex(w.v.get(rev==0?0:w.v.size()-1));}
    static boolean sameLevel(Way a,Way b){return a.layer().equals(b.layer());}
    static final class Hit {
        final Road r;final double pos,dist;Hit(Road r,double pos,double dist){this.r=r;this.pos=pos;this.dist=dist;}
    }
    static double[] clipSegment(P a,P b){
        double dx=b.x-a.x,dy=b.y-a.y,t0=0,t1=1;
        double[] ps={-dx,dx,-dy,dy},qs={a.x,(MAX_LON-MIN_LON)*X-a.x,a.y,(MAX_LAT-MIN_LAT)*Y-a.y};
        for(int i=0;i<4;i++){if(Math.abs(ps[i])<1e-12){if(qs[i]<0)return null;}else{double r=qs[i]/ps[i];if(ps[i]<0)t0=Math.max(t0,r);else t1=Math.min(t1,r);if(t0>t1)return null;}}
        return t1-t0<1e-12?null:new double[]{t0,t1};
    }
    static List<Way> clip(Way w){
        List<Way> out=new ArrayList<>();Way cur=null;
        for(int i=1;i<w.v.size();i++){V a=w.v.get(i-1),b=w.v.get(i);double[] t=clipSegment(a.p,b.p);
            if(t==null){if(cur!=null){cur.init();out.add(cur);cur=null;}continue;}
            V u=t[0]<1e-10?a:new V(0,a.p.at(b.p,t[0]));V v=t[1]>1-1e-10?b:new V(0,a.p.at(b.p,t[1]));
            if(cur==null||cur.v.get(cur.v.size()-1).p.dist(u.p)>1e-5){if(cur!=null){cur.init();out.add(cur);}cur=new Way(w.id);cur.tags.putAll(w.tags);cur.geometry=w.geometry;cur.continuedResidential=w.continuedResidential;cur.v.add(u);}
            cur.v.add(v);
            if(t[1]<1-1e-10){cur.init();out.add(cur);cur=null;}
        }
        if(cur!=null){cur.init();out.add(cur);}return out;
    }
    static boolean separateFootway(Way w){
        return w.foot()&&w.klass().equals("footway")&&!w.tag("area").equals("yes")&&!w.grade()&&!w.explicit()
            &&w.tag("crossing").isEmpty()&&(w.tag("footway").isEmpty()||w.tag("footway").equals("sidewalk"));
    }
    // True projection onto a segment, not a clamped endpoint: this avoids
    // inventing several metres of sidewalk past a short perpendicular branch.
    static double rawProjection(P p,P a,P b){
        double dx=b.x-a.x,dy=b.y-a.y,den=dx*dx+dy*dy;
        return den<1e-9?Double.NaN:((p.x-a.x)*dx+(p.y-a.y)*dy)/den;
    }
    static boolean belongsToRoad(Way w,Seg foot,P q,double offset,Grid<Seg> motor){
        // Prefer the closest parallel public motor axis. A sidewalk along an
        // adjacent road must not qualify this road merely through proximity.
        for(Seg other:motor.query(q,q,SW_MAX_OFFSET)){
            if(other.w.id==w.id||!sameLevel(w,other.w)||other.w.grade()||sin(foot.a,foot.b,other.a,other.b)>SW_SIN)continue;
            double t=rawProjection(q,other.a,other.b);
            if(!Double.isNaN(t)&&t>=0&&t<=1&&q.dist(other.a.at(other.b,t))+SW_COMPETE<offset)return false;
        }
        return true;
    }
    static SideEvidence longitudinalSidewalk(Way w,Grid<Seg> foot,Grid<Seg> motor,Set<Long> crossingNodes){
        double length=w.len();
        boolean crossing=w.v.stream().anyMatch(v->crossingNodes.contains(v.id));
        if(!w.residentialCandidate()||w.grade()||w.tag("sidewalk").equals("no"))return SideEvidence.none(length);
        double tagged=0,all=0,tagRun=0,allRun=0,maxTag=0,maxAll=0;
        Set<Long> matched=new TreeSet<>();
        for(int i=1;i<w.v.size();i++){
            P a=w.v.get(i-1).p,b=w.v.get(i).p;double len=a.dist(b);if(len<1e-6)continue;
            Set<Seg> nearby=foot.query(a,b,SW_MAX_OFFSET);int n=Math.max(1,(int)Math.ceil(len/SW_STEP));double piece=len/n;
            for(int j=0;j<n;j++){
                P p=a.at(b,(j+.5)/n);boolean explicit=false,any=false;
                for(Seg f:nearby){
                    if(!sameLevel(w,f.w)||sin(a,b,f.a,f.b)>SW_SIN)continue;
                    double t=rawProjection(p,f.a,f.b);if(Double.isNaN(t)||t<0||t>1)continue;
                    P q=f.a.at(f.b,t);double offset=p.dist(q);
                    if(offset<SW_MIN_OFFSET||offset>SW_MAX_OFFSET||!belongsToRoad(w,f,q,offset,motor))continue;
                    any=true;explicit|=f.w.tag("footway").equals("sidewalk");matched.add(f.w.id);
                }
                if(explicit){tagged+=piece;tagRun+=piece;maxTag=Math.max(maxTag,tagRun);}else tagRun=0;
                if(any){all+=piece;allRun+=piece;maxAll=Math.max(maxAll,allRun);}else allRun=0;
            }
        }
        double taggedNeed=Math.max(5,Math.min(20,.30*length));
        boolean tq=tagged>=taggedNeed-1e-6&&maxTag>=taggedNeed-1e-6;
        // An untagged footway is weaker evidence. Require a substantial section
        // and either an actual crossing on this road or majority-long sidewalk geometry.
        boolean iq=!tq&&all>=Math.max(25,.30*length)-1e-6&&maxAll>=25-1e-6
            &&(crossing||all>=.60*length-1e-6&&maxAll>=30-1e-6);
        return new SideEvidence(length,tagged,maxTag,all,maxAll,crossing,tq,iq,List.copyOf(matched));
    }
    static void classifyResidential(Data d){
        Grid<Seg> feet=new Grid<>(),motor=new Grid<>();
        for(Way w:d.ways){
            w.geometry=null;w.continuedResidential=false;
            boolean pedestrian=separateFootway(w),road=w.publicMotorRoad();
            if(!pedestrian&&!road)continue;
            for(int i=1;i<w.v.size();i++){
                P a=w.v.get(i-1).p,b=w.v.get(i).p;if(a.dist(b)<1e-6)continue;
                Seg seg=new Seg(w,a,b,i);if(pedestrian)feet.add(seg,a,b);if(road)motor.add(seg,a,b);
            }
        }
        Set<Long> crossings=new HashSet<>();for(Crossing c:d.crossings)crossings.add(c.id);
        for(Way w:d.ways)if(w.residentialCandidate())w.geometry=longitudinalSidewalk(w,feet,motor,crossings);
    }
    // OSM sometimes changes lane/speed/sidewalk tags mid-street. Propagate
    // qualifying evidence only along topologically connected residential ways
    // with the same nonempty name and level. Never bridge a shared/private way
    // or propagate the classification to unrelated streets at a junction.
    static Set<Way> residentialContinuations(List<Way> ways){
        Map<String,List<Way>> at=new HashMap<>();
        Set<Way> included=Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Way> queue=new ArrayDeque<>();
        for(Way w:ways)if(w.residentialCandidate()&&!w.name().isEmpty()){
            for(V v:w.v)at.computeIfAbsent(w.name()+"\u0000"+w.layer()+"\u0000"+vertex(v),k->new ArrayList<>()).add(w);
            if(w.residentialStreet()&&included.add(w))queue.add(w);
        }
        while(!queue.isEmpty()){
            Way w=queue.remove();
            for(V v:w.v){
                List<Way> touching=at.remove(w.name()+"\u0000"+w.layer()+"\u0000"+vertex(v));
                if(touching!=null)for(Way next:touching)if(included.add(next))queue.add(next);
            }
        }
        return included;
    }
    // Require longitudinal overlap of the SAME sidewalk at the SAME
    // sampled location on both road axes. Merely being near a junction or
    // having a major road somewhere nearby is insufficient.
    static ServiceExclusion sharedServiceCorridor(Way w,Grid<Seg> feet,Grid<Seg> superior){
        if(w.grade())return null;
        double covered=0,run=0,longest=0;
        Set<Long> sidewalks=new TreeSet<>(),mainRoads=new TreeSet<>();
        for(int i=1;i<w.v.size();i++){
            P a=w.v.get(i-1).p,b=w.v.get(i).p;double len=a.dist(b);if(len<1e-6)continue;
            Set<Seg> nearby=feet.query(a,b,SW_MAX_OFFSET);
            int n=Math.max(1,(int)Math.ceil(len/SW_STEP));double piece=len/n;
            for(int j=0;j<n;j++){
                P p=a.at(b,(j+.5)/n);boolean shared=false;
                for(Seg f:nearby){
                    if(!sameLevel(w,f.w)||sin(a,b,f.a,f.b)>SW_SIN)continue;
                    double t=rawProjection(p,f.a,f.b);if(Double.isNaN(t)||t<0||t>1)continue;
                    P q=f.a.at(f.b,t);double offset=p.dist(q);
                    if(offset<SW_MIN_OFFSET||offset>SW_MAX_OFFSET)continue;
                    for(Seg main:superior.query(q,q,SW_MAX_OFFSET)){
                        if(!sameLevel(w,main.w)||sin(f.a,f.b,main.a,main.b)>SW_SIN||sin(a,b,main.a,main.b)>SW_SIN)continue;
                        double u=rawProjection(q,main.a,main.b);if(Double.isNaN(u)||u<0||u>1)continue;
                        double dist=q.dist(main.a.at(main.b,u));
                        if(dist<SW_MIN_OFFSET||dist>SW_MAX_OFFSET)continue;
                        // The same local footway segment is parallel to both
                        // eligible road axes, within the normal sidewalk band.
                        shared=true;sidewalks.add(f.w.id);mainRoads.add(main.w.id);
                    }
                }
                if(shared){covered+=piece;run+=piece;longest=Math.max(longest,run);}else run=0;
            }
        }
        double need=SERVICE_SHARED_FRACTION*w.len();
        if(covered+1e-6<need||longest+1e-6<Math.min(SERVICE_SHARED_RUN,need))return null;
        return new ServiceExclusion("shared_sidewalk_with_higher_road",covered,longest,List.copyOf(sidewalks),List.copyOf(mainRoads));
    }
    static void classifyServiceCorridors(Data d,Set<Way> residential){
        Grid<Seg> feet=new Grid<>(),superior=new Grid<>();
        for(Way w:d.ways){
            w.serviceExclusion=null;
            boolean foot=separateFootway(w),main=!w.klass().equals("service")&&!w.klass().equals("living_street")
                &&!w.klass().endsWith("_link")&&!w.grade()&&w.baseMajor(residential.contains(w));
            if(!foot&&!main)continue;
            for(int i=1;i<w.v.size();i++){
                P a=w.v.get(i-1).p,b=w.v.get(i).p;if(a.dist(b)<1e-6)continue;
                Seg s=new Seg(w,a,b,i);if(foot)feet.add(s,a,b);if(main)superior.add(s,a,b);
            }
        }
        for(Way w:d.ways)if(w.klass().equals("service")&&w.baseMajor(false)){
            if(w.accessOnlyService())w.serviceExclusion=new ServiceExclusion("access_only_service",0,0,List.of(),List.of());
            else if(w.explicitSharedService())w.serviceExclusion=new ServiceExclusion("explicit_shared_service",0,0,List.of(),List.of());
            else w.serviceExclusion=sharedServiceCorridor(w,feet,superior);
        }
        if(d.ways.size()>10000)for(String reason:List.of("access_only_service","explicit_shared_service","shared_sidewalk_with_higher_road")){
            List<Way> excluded=d.ways.stream().filter(w->w.serviceExclusion!=null&&w.serviceExclusion.reason.equals(reason)).toList();
            double metres=excluded.stream().flatMap(w->clip(w).stream()).mapToDouble(Way::len).sum();
            System.out.printf(Locale.ROOT,"Service exclusions %s: %d source ways, %.2f m within box%n",reason,excluded.size(),metres);
        }
    }
    static List<Road> prepare(Data d) {
        Grid<Seg> feet=new Grid<>(), roadSegments=new Grid<>();Map<String,Set<String>> streetAt=new HashMap<>();
        Map<Long,List<Hit>> exact=new HashMap<>();List<Road> roads=new ArrayList<>();Map<Way,Road> rmap=new IdentityHashMap<>();
        classifyResidential(d);
        Set<Way> residential= residentialContinuations(d.ways);
        for(Way w:residential)w.continuedResidential=!w.residentialStreet();
        classifyServiceCorridors(d,residential);
        Set<Long> excludedServiceNodes=new HashSet<>();
        for(Way w:d.ways)if(w.serviceExclusion!=null||w.accessOnlyService()||w.explicitSharedService())
            for(V v:w.v)if(v.id!=0)excludedServiceNodes.add(v.id);
        long inferred=d.ways.stream().filter(w->w.geometry!=null&&w.geometry.qualified()).count();
        if(d.ways.size()>10000)System.out.println("Residential longitudinal-sidewalk evidence: "+inferred+" source ways; "+residential.size()+" directly supported/continued named ways");
        for(Way w:d.ways){
            if(MOTOR.contains(w.klass()))for(V v:w.v)streetAt.computeIfAbsent(vertex(v),k->new HashSet<>()).add(w.name().isEmpty()?"#"+w.id:w.name());
            if(w.foot())for(int i=1;i<w.v.size();i++)feet.add(new Seg(w,w.v.get(i-1).p,w.v.get(i).p,i),w.v.get(i-1).p,w.v.get(i).p);
            if(w.major(residential.contains(w)))for(Way part:clip(w)){
                Road r=new Road(part);roads.add(r);rmap.put(part,r);
                for(int i=0;i<part.v.size();i++){V v=part.v.get(i);if(v.id!=0)exact.computeIfAbsent(v.id,k->new ArrayList<>()).add(new Hit(r,part.cum[i],0));}
                for(int i=1;i<part.v.size();i++)roadSegments.add(new Seg(part,part.v.get(i-1).p,part.v.get(i).p,i),part.v.get(i-1).p,part.v.get(i).p);
            }
        }
        for(Crossing c:d.crossings){
            List<Hit> hits=exact.get(c.id);
            if(hits!=null&&!hits.isEmpty()){for(Hit h:hits)h.r.events.add(new Event(h.pos,"node",c.id));continue;}
            // A crossing explicitly attached to a removed parking/frontage
            // axis is not an unattached node on the neighbouring street.
            if(excludedServiceNodes.contains(c.id))continue;
            // Unattached nodes: only nearest road(s) within 3 metres; no 20 m blanket projection.
            Map<Way,Hit> near=new IdentityHashMap<>();double best=SNAP+0.001;
            for(Seg seg:roadSegments.query(c.p,c.p,SNAP)){
                if(!seg.w.layer().equals(c.tags.getOrDefault("layer","0")))continue;Projection p=project(c.p,seg.a,seg.b);if(p.distance>SNAP)continue;
                double pos=seg.w.cum[seg.i-1]+p.t*(seg.w.cum[seg.i]-seg.w.cum[seg.i-1]);Hit h=new Hit(rmap.get(seg.w),pos,p.distance);
                Hit prev=near.get(seg.w);if(prev==null||h.dist<prev.dist)near.put(seg.w,h);best=Math.min(best,h.dist);
            }
            for(Hit h:near.values())if(h.dist<=best+0.25)h.r.events.add(new Event(h.pos,"snap",c.id));
        }
        for(Road r:roads){Way w=r.w;for(int i=0;i<w.v.size();i++)if(streetAt.getOrDefault(vertex(w.v.get(i)),Set.of()).size()>1)r.junctions.add(w.cum[i]);
            for(int i=1;i<w.v.size();i++){P a=w.v.get(i-1).p,b=w.v.get(i).p;double L=a.dist(b),off=w.cum[i-1];if(L<1e-6)continue;Set<Seg> nearby=feet.query(a,b,SIDEWALK);
                for(Seg f:nearby){double t=intersect(a,b,f.a,f.b);if(Double.isNaN(t)||sin(a,b,f.a,f.b)<0.5||"no".equals(f.w.tag("crossing"))||"informal".equals(f.w.tag("crossing")))continue;
                    if(f.w.explicit()&&sameLevel(w,f.w))r.events.add(new Event(off+t*L,"marked_way",f.w.id));
                    else if(f.w.grade()&&!sameLevel(w,f.w))r.events.add(new Event(off+t*L,"grade_candidate",f.w.id));
                }
                int count=Math.max(1,(int)Math.ceil(L/STEP));double piece=L/count;
                for(int j=0;j<count;j++){P p=a.at(b,(j+0.5)/count);boolean supported=w.side();
                    if(!supported&&!w.tag("sidewalk").equals("no"))for(Seg f:nearby){if(f.w.explicit()||f.w.grade()||!sameLevel(f.w,w)||sin(a,b,f.a,f.b)>0.57)continue;if(project(p,f.a,f.b).distance<=SIDEWALK){supported=true;break;}}
                    r.samples.add(new Sample(off+(j+0.5)*piece,piece,supported));
                }
            }
        }
        return roads;
    }
    record Step(Road r,boolean reverse){}
    record End(Road r,boolean reverse){}
    static List<List<Step>> chains(List<Road> roads){
        Map<String,List<End>> ends=new HashMap<>();for(Road r:roads)for(int i=0;i<2;i++)ends.computeIfAbsent(endpoint(r.w,i),k->new ArrayList<>()).add(new End(r,i==1));
        Set<Road> used=Collections.newSetFromMap(new IdentityHashMap<>());List<List<Step>> out=new ArrayList<>();
        for(Road r:roads)for(int i=0;i<2;i++)if(!used.contains(r)&&ends.get(endpoint(r.w,i)).size()!=2)walk(new End(r,i==1),ends,used,out);
        for(Road r:roads)if(!used.contains(r))walk(new End(r,false),ends,used,out);return out;
    }
    static void walk(End e,Map<String,List<End>> ends,Set<Road> used,List<List<Step>> out){List<Step> chain=new ArrayList<>();while(used.add(e.r)){
        chain.add(new Step(e.r,e.reverse));List<End> next=ends.get(endpoint(e.r.w,e.reverse?0:1));if(next.size()!=2)break;
        End current=e;e=next.stream().filter(x->x.r!=current.r).findFirst().orElse(null);if(e==null)break;
        }out.add(chain);}
    static double at(double off,double len,double x,boolean rev){return off+(rev?len-x:x);}
    record PathPoint(P p,double at){}
    static P point(List<PathPoint> p,double pos){int i=Collections.binarySearch(p,new PathPoint(null,pos),Comparator.comparingDouble(PathPoint::at));if(i>=0)return p.get(i).p;int j=-i-1;if(j==0)return p.get(0).p;if(j>=p.size())return p.get(p.size()-1).p;PathPoint a=p.get(j-1),b=p.get(j);return a.p.at(b.p,(pos-a.at)/(b.at-a.at));}
    static List<P> subline(List<PathPoint> points,double a,double b){List<P> out=new ArrayList<>();out.add(point(points,a));for(PathPoint p:points)if(p.at>a+0.001&&p.at<b-0.001)out.add(p.p);out.add(point(points,b));return out;}
    static boolean nearBoundary(P p){return Math.min(Math.min(p.x,(MAX_LON-MIN_LON)*X-p.x),Math.min(p.y,(MAX_LAT-MIN_LAT)*Y-p.y))<=25;}
    static final class Gap {
        int id,group,component;String name,tt,klass,begin,end,chainKey,fromKind,toKind;double length,side,oneway,traffic;int junctions;double routeLength;boolean boundary,gradeOnly,searchLimited,roundabout;Road sourceRoad;double sourceFrom,sourceTo;List<PathPoint> sourcePoints;Route route;List<P> line;Set<Long> ways;List<Integer> oppositeEdges=List.of();boolean closed(){return route==null?!begin.equals("unknown")&&!end.equals("unknown"):isCrossingKind(begin)&&isCrossingKind(end)&&!route.sameCrossing;}
        boolean supported(){return side>=0.5;} boolean priority(){return closed()&&supported()&&!boundary&&!gradeOnly;} 
    }
    static List<Gap> calculate(Data d,boolean grade){
        List<Gap> gaps=new ArrayList<>();
        for(List<Step> chain:chains(prepare(d))){
            List<PathPoint> points=new ArrayList<>();List<Event> events=new ArrayList<>();List<Sample> samples=new ArrayList<>();List<Double> junctions=new ArrayList<>();List<double[]> ranges=new ArrayList<>();
            double off=0;for(Step step:chain){Road r=step.r;Way w=r.w;int n=w.v.size();for(int i=0;i<n;i++){int j=step.reverse?n-1-i:i;double p=at(off,w.len(),w.cum[j],step.reverse);if(points.isEmpty()||p>points.get(points.size()-1).at+1e-6)points.add(new PathPoint(w.v.get(j).p,p));}
                for(Event e:r.events)if(grade||!e.kind.equals("grade_candidate"))events.add(new Event(at(off,w.len(),e.at,step.reverse),e.kind,e.id));
                for(Sample s:r.samples)samples.add(new Sample(at(off,w.len(),s.at,step.reverse),s.metres,s.supported));
                for(double j:r.junctions)junctions.add(at(off,w.len(),j,step.reverse));
                ranges.add(new double[]{off,off+w.len()});off+=w.len();
            }
            if(off<=0.01)continue;
            events.sort(Comparator.comparingDouble(Event::at).thenComparingInt(e->rank(e.kind)));List<Event> unique=new ArrayList<>();
            for(Event e:events){if(unique.isEmpty()||e.at-unique.get(unique.size()-1).at>DEDUP)unique.add(e);else{Event old=unique.get(unique.size()-1);if(rank(e.kind)<rank(old.kind))unique.set(unique.size()-1,e);}}
            List<Event> bounds=new ArrayList<>();bounds.add(new Event(0,"unknown",0));bounds.addAll(unique);bounds.add(new Event(off,"unknown",0));
            for(int i=1;i<bounds.size();i++){Event a=bounds.get(i-1),b=bounds.get(i);double len=b.at-a.at;if(len<0.01)continue;
                Gap g=new Gap();g.name=chain.get(0).r.w.name();if(g.name.isEmpty())g.name=chain.get(0).r.w.tag("ref");g.chainKey=chain.get(0).r.w.chainKey();g.tt=chain.get(0).r.w.tag("name:tt");g.length=len;g.begin=a.kind;g.end=b.kind;g.line=subline(points,a.at,b.at);g.boundary=nearBoundary(g.line.get(0))||nearBoundary(g.line.get(g.line.size()-1));g.ways=new LinkedHashSet<>();
                double totalSide=0,one=0,traffic=0;for(Sample s:samples)if(s.supported)totalSide+=Math.max(0,Math.min(b.at,s.at+s.metres/2)-Math.max(a.at,s.at-s.metres/2));g.side=Math.min(1,totalSide/len);
                Map<String,Double> classes=new TreeMap<>();for(int j=0;j<chain.size();j++){double[] range=ranges.get(j);double n=Math.max(0,Math.min(b.at,range[1])-Math.max(a.at,range[0]));if(n<=0)continue;Way w=chain.get(j).r.w;classes.merge(w.klass(),n,Double::sum);if(w.gradeOnly())g.gradeOnly=true;if(w.one()){one+=n;traffic+=n*(chain.get(j).reverse?-1:1)*(w.tag("oneway").equals("-1")?-1:1);}g.ways.add(w.id);}
                g.klass=classes.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey();g.oneway=one/len;g.traffic=traffic/len;
                junctions.sort(Double::compare);double last=-1e9;for(double j:junctions)if(j>a.at+3&&j<b.at-3&&j-last>5){g.junctions++;last=j;}
                gaps.add(g);
            }
        }
        gaps.sort(Comparator.comparingDouble((Gap g)->g.length).reversed().thenComparing(g->g.name));for(int i=0;i<gaps.size();i++)gaps.get(i).id=i+1;
        group(gaps);return gaps;
    }
    // Graph model: physical edges split at shared OSM vertices and crossing events.
    // A crossing is a terminal port: a path can arrive there, never pass through it.
    static boolean isCrossingKind(String kind){return Set.of("node","snap","marked_way","grade_candidate").contains(kind);}
    static final class GNode {
        final int id; final String key; final P p; String kind="junction"; long osmCrossingId; final List<GEdge> edges=new ArrayList<>();
        GNode(int id,String key,P p){this.id=id;this.key=key;this.p=p;}
        boolean terminal(){return !kind.equals("junction");}
        boolean crossing(){return isCrossingKind(kind);}
    }
    static final class GEdge {
        GNode a,b; final Gap g; Route best;
        GEdge(GNode a,GNode b,Gap g){this.a=a;this.b=b;this.g=g;a.edges.add(this);b.edges.add(this);}
        GNode other(GNode v){return v==a?b:a;}
        void replace(GNode old,GNode fresh){if(a==old)a=fresh;if(b==old)b=fresh;fresh.edges.add(this);}
    }
    static final class Route {
        int id; final double length;final int[] edges;final String begin,end;final boolean boundary,limited,sameCrossing; final long beginOsmId,endOsmId;
        Route(double length,List<GEdge> path,GNode start,GNode end,boolean limited){
            this.length=length;this.edges=path.stream().mapToInt(e->e.g.id).toArray();this.begin=start.kind;this.end=end.kind;
            this.boundary=start.kind.equals("boundary")||end.kind.equals("boundary");this.limited=limited;this.sameCrossing=start.crossing()&&end.crossing()&&start.key.equals(end.key);this.beginOsmId=start.osmCrossingId;this.endOsmId=end.osmCrossingId;
        }
    }
    record Cut(double at,GNode node){}
    record Component(List<GNode> nodes,List<GEdge> edges){}
    static boolean onBoundary(P p){return Math.min(Math.min(p.x,(MAX_LON-MIN_LON)*X-p.x),Math.min(p.y,(MAX_LAT-MIN_LAT)*Y-p.y))<0.15;}
    static GNode graphNode(Map<String,GNode> map,String key,P p){return map.computeIfAbsent(key,k->new GNode(map.size(),k,p));}
    static Gap edgeGap(Road r,double a,double b,List<PathPoint> points){
        Way w=r.w;Gap g=new Gap();g.name=w.name().isBlank()?w.tag("ref"):w.name();g.tt=w.tag("name:tt");g.klass=w.klass();g.chainKey=w.chainKey();
        g.length=b-a;g.line=subline(points,a,b);g.ways=new LinkedHashSet<>(List.of(w.id));g.oneway=w.one()?1:0;g.traffic=w.one()?(w.tag("oneway").equals("-1")?-1:1):0;g.gradeOnly=w.gradeOnly();g.roundabout=w.tag("junction").matches("roundabout|circular");g.sourceRoad=r;g.sourceFrom=a;g.sourceTo=b;g.sourcePoints=points;
        double side=0;for(Sample s:r.samples)if(s.supported)side+=Math.max(0,Math.min(b,s.at+s.metres/2)-Math.max(a,s.at-s.metres/2));g.side=Math.min(1,side/g.length);
        return g;
    }
    static List<GEdge> buildGraph(Data d,boolean grade){
        List<Road> roads=prepare(d);Map<String,Integer> uses=new HashMap<>();Map<String,GNode> nodes=new LinkedHashMap<>();List<GEdge> edges=new ArrayList<>();
        for(Road r:roads)for(V v:r.w.v)uses.merge(vertex(v),1,Integer::sum);
        int roadId=0;
        for(Road r:roads){
            Way w=r.w;roadId++;TreeMap<Double,GNode> cuts=new TreeMap<>();List<PathPoint> points=new ArrayList<>();
            for(int i=0;i<w.v.size();i++){V v=w.v.get(i);double at=w.cum[i];String key=vertex(v);points.add(new PathPoint(v.p,at));
                if(i==0||i==w.v.size()-1||uses.getOrDefault(key,0)>1)cuts.put(at,graphNode(nodes,key,v.p));}
            List<Event> events=new ArrayList<>(r.events);events.sort(Comparator.comparingDouble(Event::at).thenComparingInt(e->rank(e.kind)));List<Event> unique=new ArrayList<>();
            for(Event e:events){if(!grade&&e.kind.equals("grade_candidate"))continue;
                if(unique.isEmpty()||e.at-unique.get(unique.size()-1).at>DEDUP)unique.add(e);
                else if(rank(e.kind)<rank(unique.get(unique.size()-1).kind))unique.set(unique.size()-1,e);}
            for(Event e:unique){double at=Math.max(0,Math.min(w.len(),e.at));Map.Entry<Double,GNode> lo=cuts.floorEntry(at),hi=cuts.ceilingEntry(at);GNode v=null;
                if(lo!=null&&at-lo.getKey()<0.02)v=lo.getValue();else if(hi!=null&&hi.getKey()-at<0.02)v=hi.getValue();
                if(v==null){v=graphNode(nodes,"event:"+roadId+":"+at,point(points,at));cuts.put(at,v);}
                if(!v.crossing()||rank(e.kind)<rank(v.kind)){v.kind=e.kind;v.osmCrossingId=e.id;}
            }
            // A closed way without intermediate cuts still needs two physical edges.
            if(cuts.size()==2&&cuts.firstEntry().getValue()==cuts.lastEntry().getValue()){
                double at=w.len()/2;cuts.put(at,graphNode(nodes,"loop:"+roadId,point(points,at)));
            }
            Map.Entry<Double,GNode> prev=null;
            for(var cut:cuts.entrySet()){if(prev!=null&&cut.getKey()-prev.getKey()>=0.01){double from=prev.getKey(),to=cut.getKey();
                if(prev.getValue()==cut.getValue()){
                    double mid=(from+to)/2;
                    GNode loop=graphNode(nodes,"self-loop:"+roadId+":"+mid,point(points,mid));
                    Gap left=edgeGap(r,from,mid,points);left.id=edges.size()+1;edges.add(new GEdge(prev.getValue(),loop,left));
                    Gap right=edgeGap(r,mid,to,points);right.id=edges.size()+1;edges.add(new GEdge(loop,cut.getValue(),right));
                }else{Gap g=edgeGap(r,from,to,points);g.id=edges.size()+1;edges.add(new GEdge(prev.getValue(),cut.getValue(),g));}}prev=cut;}
        }
        // Boundary nodes and real crossing nodes are never transit vertices.
        for(GNode n:new ArrayList<>(nodes.values())){
            if(!n.crossing()){if(onBoundary(n.p))n.kind="boundary";else if(n.edges.size()==1)n.kind="network_end";}
            if(n.terminal()&&n.edges.size()>1){int i=0;for(GEdge e:new ArrayList<>(n.edges)){
                GNode port=new GNode(nodes.size()+i++,n.key,n.p);port.kind=n.kind;port.osmCrossingId=n.osmCrossingId;e.replace(n,port);
            }n.edges.clear();}
        }
        return edges;
    }
    static List<Component> components(List<GEdge> edges){
        Set<GNode> seen=Collections.newSetFromMap(new IdentityHashMap<>());List<Component> all=new ArrayList<>();
        for(GEdge e:edges)if(seen.add(e.a)){List<GNode> ns=new ArrayList<>();Set<GEdge> es=new LinkedHashSet<>();ArrayDeque<GNode> q=new ArrayDeque<>();q.add(e.a);
            while(!q.isEmpty()){GNode n=q.remove();ns.add(n);for(GEdge x:n.edges){es.add(x);GNode v=x.other(n);if(seen.add(v))q.add(v);}}
            all.add(new Component(ns,new ArrayList<>(es)));}
        return all;
    }
    // Local shortcut constraint for mapped roundabouts. Ordinary blocks of a city
    // are NOT shortest-path filtered. A ring's nodes are connected only by
    // crossing-free roundabout edges (plus direct connectors between its nodes).
    // Any subpath between two nodes of the same ring must be no longer than
    // that local shortest connection, even if it leaves and re-enters the ring.
    static final class RingGuard {
        static final double EPS=0.00001;
        static final class Ring {
            final Set<GNode> nodes=Collections.newSetFromMap(new IdentityHashMap<>());
            final IdentityHashMap<GNode,IdentityHashMap<GNode,Double>> distances=new IdentityHashMap<>();
        }
        record Distance(GNode node,double metres){}
        final IdentityHashMap<GNode,Ring> ringAt=new IdentityHashMap<>();
        int count;
        RingGuard(Component c){
            for(GEdge seed:c.edges){
                if(!seed.g.roundabout||ringAt.containsKey(seed.a))continue;
                Ring ring=new Ring();count++;
                ArrayDeque<GNode> q=new ArrayDeque<>();q.add(seed.a);ring.nodes.add(seed.a);ringAt.put(seed.a,ring);
                while(!q.isEmpty()){
                    GNode v=q.remove();
                    for(GEdge e:v.edges)if(e.g.roundabout){
                        GNode n=e.other(v);if(ring.nodes.add(n)){ringAt.put(n,ring);q.add(n);}
                    }
                }
                for(GNode start:ring.nodes){
                    IdentityHashMap<GNode,Double> dist=new IdentityHashMap<>();ring.distances.put(start,dist);
                    PriorityQueue<Distance> todo=new PriorityQueue<>(Comparator.comparingDouble(Distance::metres));
                    dist.put(start,0.0);todo.add(new Distance(start,0.0));
                    while(!todo.isEmpty()){
                        Distance state=todo.poll();GNode v=state.node;double len=state.metres;
                        if(len>dist.get(v)+EPS)continue;
                        // Both endpoints are in this ring: includes ordinary direct bypass links.
                        for(GEdge e:v.edges){GNode n=e.other(v);if(!ring.nodes.contains(n))continue;
                            double d=len+e.g.length;if(d+EPS<dist.getOrDefault(n,Double.POSITIVE_INFINITY)){
                                dist.put(n,d);todo.add(new Distance(n,d));
                            }
                        }
                    }
                }
            }
        }
        boolean dominated(GEdge e){
            Ring r=ringAt.get(e.a);
            return r!=null&&r==ringAt.get(e.b)&&e.g.length>r.distances.get(e.a).get(e.b)+EPS;
        }
        boolean allowed(GNode next,double len,GNode[] vertices,double[] lengths,int count){
            Ring r=ringAt.get(next);if(r==null)return true;
            Map<GNode,Double> dist=r.distances.get(next);
            for(int i=0;i<count;i++){
                Double d=dist.get(vertices[i]);
                if(d!=null&&len-lengths[i]>d+EPS)return false;
            }
            return true;
        }
    }
    // If an entire physical edge is longer than a local shortcut, retain it as
    // two individually measurable halves, instead of silently dropping it.
    // The full traversal is still rejected by the ring test. In a ring-only
    // graph each half is shortest between its old endpoint and the midpoint.
    static List<GEdge> splitDominatedRingEdges(List<GEdge> edges){
        Set<GEdge> split=Collections.newSetFromMap(new IdentityHashMap<>());
        int rings=0;
        for(Component c:components(edges)){
            RingGuard guard=new RingGuard(c);rings+=guard.count;
            for(GEdge e:c.edges)if(guard.dominated(e))split.add(e);
        }
        System.out.printf("Ring guard: %d crossing-free tagged ring groups, %d dominated physical edges split%n",rings,split.size());
        if(split.isEmpty())return edges;
        List<GEdge> result=new ArrayList<>();
        for(GEdge e:edges){
            if(!split.contains(e)){result.add(e);continue;}
            Gap g=e.g;
            double mid=(g.sourceFrom+g.sourceTo)/2;
            GNode m=new GNode(-1,"ring-mid:"+g.id,point(g.sourcePoints,mid));
            e.a.edges.remove(e);e.b.edges.remove(e);
            result.add(new GEdge(e.a,m,edgeGap(g.sourceRoad,g.sourceFrom,mid,g.sourcePoints)));
            result.add(new GEdge(m,e.b,edgeGap(g.sourceRoad,mid,g.sourceTo,g.sourcePoints)));
        }
        for(int i=0;i<result.size();i++)result.get(i).g.id=i+1;
        return result;
    }

    // Two separate, opposing carriageways of one street must not contribute
    // the same longitudinal part twice to one route. Keep the actual physical
    // graph (including crossing ports): do not merge nodes across the median.
    static final class CarriagewayGuard {
        static final double MAX_SEPARATION=35, MIN_OVERLAP=8, MAX_REQUIRED_OVERLAP=24, MIN_OPPOSITE_COS=.85;
        final IdentityHashMap<GEdge,Integer> index=new IdentityHashMap<>();
        final BitSet[] conflicts;
        int pairs;
        CarriagewayGuard(Component c){this(c,null);}
        CarriagewayGuard(Component c,Map<Integer,Gap> originals){
            conflicts=new BitSet[c.edges.size()];
            Map<String,List<GEdge>> sameStreet=new HashMap<>();
            for(int i=0;i<c.edges.size();i++){
                GEdge e=c.edges.get(i);index.put(e,i);conflicts[i]=new BitSet();
                if(candidate(e.g))sameStreet.computeIfAbsent(e.g.chainKey,k->new ArrayList<>()).add(e);
            }
            for(List<GEdge> group:sameStreet.values())for(int i=0;i<group.size();i++)for(int j=i+1;j<group.size();j++){
                GEdge a=group.get(i),b=group.get(j);
                if(originals==null?!opposingOverlap(a.g,b.g):!originals.get(a.g.id).oppositeEdges.contains(originals.get(b.g.id).id))continue;
                conflicts[index.get(a)].set(index.get(b));conflicts[index.get(b)].set(index.get(a));pairs++;
            }
        }
        static boolean candidate(Gap g){
            return g.name!=null&&!g.name.isBlank()&&g.chainKey!=null&&g.line!=null
                &&g.oneway>.8&&Math.abs(g.traffic)>.8&&!g.roundabout;
        }
        static boolean opposingOverlap(Gap a,Gap b){
            if(!candidate(a)||!candidate(b)||!a.chainKey.equals(b.chainKey)||a.ways.equals(b.ways))return false;
            if(a.sourceRoad!=null&&b.sourceRoad!=null&&!sameLevel(a.sourceRoad.w,b.sourceRoad.w))return false;
            double required=Math.max(MIN_OVERLAP,Math.min(MAX_REQUIRED_OVERLAP,.6*Math.min(a.length,b.length)));
            if(Math.min(a.length,b.length)<required)return false;
            // Exact interval union on each straight polyline piece. Merely
            // approaching the other's endpoint is not longitudinal overlap:
            // the orthogonal projection must lie inside the other piece.
            return overlap(a,b)>=required-1e-6&&overlap(b,a)>=required-1e-6;
        }
        static double overlap(Gap a,Gap b){
            double total=0;
            for(int i=1;i<a.line.size();i++){
                P u=a.line.get(i-1),v=a.line.get(i);double len=u.dist(v);if(len<=1e-7)continue;
                double dx=(v.x-u.x)/len,dy=(v.y-u.y)/len;
                List<double[]> intervals=new ArrayList<>();
                for(int j=1;j<b.line.size();j++){
                    P p=b.line.get(j-1),q=b.line.get(j);double other=p.dist(q);if(other<=1e-7)continue;
                    if(Math.max(u.x,v.x)+MAX_SEPARATION<Math.min(p.x,q.x)||Math.max(p.x,q.x)+MAX_SEPARATION<Math.min(u.x,v.x)
                     ||Math.max(u.y,v.y)+MAX_SEPARATION<Math.min(p.y,q.y)||Math.max(p.y,q.y)+MAX_SEPARATION<Math.min(u.y,v.y))continue;
                    double ex=(q.x-p.x)/other,ey=(q.y-p.y)/other,cos=dx*ex+dy*ey;
                    if(cos*a.traffic*b.traffic>-MIN_OPPOSITE_COS)continue;
                    // Parameter s in metres along u->v. The projection and
                    // signed lateral separation must both satisfy their bounds.
                    double ax=u.x-p.x,ay=u.y-p.y,proj=ax*ex+ay*ey,lat=ax*ey-ay*ex;
                    double lateralSlope=dx*ey-dy*ex;double[] r={0,len};
                    if(clipLinear(r,proj,cos,0,other)&&clipLinear(r,lat,lateralSlope,-MAX_SEPARATION,MAX_SEPARATION)&&r[1]>r[0])intervals.add(r);
                }
                intervals.sort(Comparator.comparingDouble(x->x[0]));
                double end=-1;
                for(double[] r:intervals){if(r[1]>end){total+=r[1]-Math.max(r[0],end);end=r[1];}}
            }
            return total;
        }
        static boolean clipLinear(double[] range,double intercept,double slope,double min,double max){
            if(Math.abs(slope)<1e-10)return intercept>=min-1e-8&&intercept<=max+1e-8;
            double a=(min-intercept)/slope,b=(max-intercept)/slope;
            range[0]=Math.max(range[0],Math.min(a,b));range[1]=Math.min(range[1],Math.max(a,b));
            return range[1]>=range[0];
        }
        BitSet conflicts(GEdge e){return conflicts[index.get(e)];}
        boolean allowed(GEdge e,BitSet used){return !conflicts(e).intersects(used);}
        void export(Component c){
            for(GEdge e:c.edges){
                e.g.oppositeEdges=conflicts(e).stream().mapToObj(i->c.edges.get(i).g.id).sorted().toList();
            }
        }
    }

    static final class Search {
        long states;boolean limited;final boolean cyclic;final Set<GNode> seen=Collections.newSetFromMap(new IdentityHashMap<>());final Set<Long> usedWays=new HashSet<>();final List<GEdge> path=new ArrayList<>();
        final RingGuard guard;final CarriagewayGuard carriageways;final BitSet usedEdges=new BitSet();final GNode[] vertices;final double[] lengths;
        Search(boolean cyclic,Component c){this(cyclic,c,new CarriagewayGuard(c));}
        Search(boolean cyclic,Component c,CarriagewayGuard carriageways){this.cyclic=cyclic;this.carriageways=carriageways;guard=new RingGuard(c);vertices=new GNode[c.nodes.size()+1];lengths=new double[vertices.length];}
        void record(GNode begin,GNode end,double len,boolean truncated){
            if(path.isEmpty())return;
            // Same physical crossing at both ends is a loop, not two consecutive crossings.
            // A loop may reach a different port of the same crossing; do not discard its length.
            boolean better=false;for(GEdge e:path)if(e.best==null||len>e.best.length+0.0001){better=true;break;}if(!better)return;
            Route route=new Route(len,path,begin,end,truncated);
            for(GEdge e:path)if(e.best==null||len>e.best.length+0.0001)e.best=route;
        }
        void dfs(GNode start,GNode cur,double len){
            states++;
            if(states%10000000==0)System.out.printf("Explored %,d states%n",states);
            if(cur!=start){record(start,cur,len,false);if(cur.terminal())return;}
            
            boolean any=false;
            for(GEdge e:cur.edges){
                GNode next=e.other(cur);if(seen.contains(next)||!guard.allowed(next,len+e.g.length,vertices,lengths,path.size()+1)||!carriageways.allowed(e,usedEdges))continue;
                long way=e.g.ways.iterator().next();boolean continuation=!path.isEmpty()&&path.get(path.size()-1).g.ways.contains(way);
                if(!continuation&&usedWays.contains(way))continue;
                boolean added=usedWays.add(way);
                int edgeIndex=carriageways.index.get(e);usedEdges.set(edgeIndex);
                any=true;seen.add(next);path.add(e);vertices[path.size()]=next;lengths[path.size()]=len+e.g.length;dfs(start,next,len+e.g.length);path.remove(path.size()-1);seen.remove(next);usedEdges.clear(edgeIndex);if(added)usedWays.remove(way);
            }
            // A maximal simple path in a loop with no crossing/terminal is still a measurable lower bound.
            if(!any)record(start,cur,len,false);
        }
        void start(GNode n){seen.clear();usedWays.clear();usedEdges.clear();seen.add(n);path.clear();vertices[0]=n;lengths[0]=0;dfs(n,n,0);}
    }
    // Exact decomposition into biconnected blocks. A simple route visits blocks
    // along a unique branch of the block-cut tree; it cannot return through an articulation.
    // Shared OSM way IDs are carried across blocks to enforce the no-reentry rule.
    static final class ExactSolver {
        final Component comp;final RingGuard guard;final CarriagewayGuard carriageways;
        final IdentityHashMap<GNode,List<Block>> at=new IdentityHashMap<>();
        final IdentityHashMap<GNode,Integer> disc=new IdentityHashMap<>(),low=new IdentityHashMap<>();
        final ArrayDeque<GEdge> stack=new ArrayDeque<>();
        final List<Block> blocks=new ArrayList<>();
        final Map<Long,Integer> shared=new HashMap<>();
        final IdentityHashMap<GEdge,Integer> ei=new IdentityHashMap<>();
        final IdentityHashMap<GEdge,Block> edgeBlock=new IdentityHashMap<>();
        final BitSet[] external;
        int clock; long localStates;
        static final class Block {
            final List<GEdge> edges; final Set<GNode> nodes=Collections.newSetFromMap(new IdentityHashMap<>());
            final BitSet mask=new BitSet(), conflictMask=new BitSet(); final IdentityHashMap<GNode,Map<GNode,Map<Sig,Best>>> cache=new IdentityHashMap<>();
            Block(List<GEdge> edges){this.edges=edges;for(GEdge e:edges){nodes.add(e.a);nodes.add(e.b);}}
        }
        record Sig(BitSet used,int first,int last,BitSet conflictUsed,BitSet forbidden){}
        record State(BitSet used,int last,BitSet forbidden){}
        record Future(BitSet ways,BitSet conflicts){}
        static final class Path {
            final double len; final GNode start,end; final GEdge[] direct; final Path left,right;
            Path(double len,GNode start,GNode end,GEdge[] direct){this.len=len;this.start=start;this.end=end;this.direct=direct;left=right=null;}
            Path(Path a,Path b){len=a.len+b.len;start=a.start;end=b.end;direct=null;left=a;right=b;}
            void append(List<GEdge> p){if(direct!=null)Collections.addAll(p,direct);else{left.append(p);right.append(p);}}
        }
        static final class Best {
            Path overall; final Map<Integer,Path> contains=new HashMap<>();
            void local(Path p,int[] edgeIds,int n){if(overall==null||p.len>overall.len)overall=p;for(int i=0;i<n;i++){int id=edgeIds[i];Path old=contains.get(id);if(old==null||p.len>old.len)contains.put(id,p);}}
            void merge(Best other){
                if(overall==null||other.overall.len>overall.len)overall=other.overall;
                other.contains.forEach((i,p)->{Path old=contains.get(i);if(old==null||p.len>old.len)contains.put(i,p);});
            }
            void concat(Best a,Best b){
                double d=a.overall.len+b.overall.len;if(overall==null||d>overall.len)overall=new Path(a.overall,b.overall);
                a.contains.forEach((i,p)->{Path old=contains.get(i);if(old==null||p.len+b.overall.len>old.len)contains.put(i,new Path(p,b.overall));});
                b.contains.forEach((i,p)->{Path old=contains.get(i);if(old==null||a.overall.len+p.len>old.len)contains.put(i,new Path(a.overall,p));});
            }
        }
        ExactSolver(Component c){this(c,new CarriagewayGuard(c));}
        ExactSolver(Component c,CarriagewayGuard carriageways){
            comp=c;this.carriageways=carriageways;guard=new RingGuard(c);for(int i=0;i<c.edges.size();i++)ei.put(c.edges.get(i),i);
            external=new BitSet[c.edges.size()];
            decompose(c.nodes.get(0),null);
            Map<Long,Integer> occurrences=new HashMap<>();
            for(Block b:blocks){Set<Long> ways=new HashSet<>();for(GEdge e:b.edges)ways.add(way(e));for(long w:ways)occurrences.merge(w,1,Integer::sum);for(GNode n:b.nodes)at.computeIfAbsent(n,k->new ArrayList<>()).add(b);}
            occurrences.forEach((w,n)->{if(n>1)shared.put(w,shared.size());});
            for(Block b:blocks)for(GEdge e:b.edges){int id=shared.getOrDefault(way(e),-1);if(id>=0)b.mask.set(id);edgeBlock.put(e,b);}
            // Within-block conflicts can be checked during enumeration. Only
            // edges incompatible with a different block enter the DP signature.
            for(Block b:blocks)for(GEdge e:b.edges){
                int id=ei.get(e);BitSet ext=(BitSet)carriageways.conflicts(e).clone();
                for(int k=ext.nextSetBit(0);k>=0;k=ext.nextSetBit(k+1))if(edgeBlock.get(c.edges.get(k))==b)ext.clear(k);
                external[id]=ext;
                if(!ext.isEmpty())b.conflictMask.set(id);
            }
        }
        long way(GEdge e){return e.g.ways.iterator().next();}
        void decompose(GNode n,GEdge parent){
            int d=++clock;disc.put(n,d);low.put(n,d);
            for(GEdge e:n.edges){if(e==parent)continue;GNode v=e.other(n);Integer vd=disc.get(v);
                if(vd==null){stack.push(e);decompose(v,e);low.put(n,Math.min(low.get(n),low.get(v)));
                    if(low.get(v)>=d){List<GEdge> es=new ArrayList<>();GEdge x;do{x=stack.pop();es.add(x);}while(x!=e);blocks.add(new Block(es));}
                }else if(vd<d){stack.push(e);low.put(n,Math.min(low.get(n),vd));}
            }
        }
        final class Local {
            final Block b; final GNode start;
            final Map<GNode,Map<Sig,Best>> results=new IdentityHashMap<>();
            final Set<GNode> seen=Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<Long> used=new HashSet<>();
            final Set<GEdge> members=Collections.newSetFromMap(new IdentityHashMap<>());
            final GEdge[] path;final int[] ids;final GNode[] vertices;final double[] lengths;
            final BitSet mask=new BitSet(), usedEdges=new BitSet(), conflictUsed=new BitSet();
            Local(Block b,GNode n){this.b=b;start=n;members.addAll(b.edges);path=new GEdge[b.edges.size()];ids=new int[path.length];vertices=new GNode[path.length+1];lengths=new double[vertices.length];seen.add(n);vertices[0]=n;}
            void dfs(GNode cur,int depth,double len,long last,int firstShared,int lastShared,BitSet forbidden){
                localStates++;
                if(depth>0){
                    // Compress paths having the same cross-block compatibility.
                    Sig key=new Sig((BitSet)mask.clone(),firstShared,lastShared,(BitSet)conflictUsed.clone(),forbidden);
                    Best best=results.computeIfAbsent(cur,k->new HashMap<>()).computeIfAbsent(key,k->new Best());
                    boolean better=best.overall==null||len>best.overall.len;
                    if(!better)for(int i=0;i<depth;i++){Path prior=best.contains.get(ids[i]);if(prior==null||len>prior.len){better=true;break;}}
                    if(better)best.local(new Path(len,start,cur,Arrays.copyOf(path,depth)),ids,depth);
                    if(cur.terminal())return;
                }
                for(GEdge e:cur.edges){if(!members.contains(e))continue;GNode v=e.other(cur);if(seen.contains(v)||!guard.allowed(v,len+e.g.length,vertices,lengths,depth+1)||!carriageways.allowed(e,usedEdges))continue;long w=way(e);
                    if(depth>0&&w!=last&&used.contains(w))continue;boolean added=used.add(w);int sh=shared.getOrDefault(w,-1);if(added&&sh>=0)mask.set(sh);
                    int id=ei.get(e);usedEdges.set(id);BitSet nextForbidden=forbidden;
                    if(!external[id].isEmpty()){conflictUsed.set(id);nextForbidden=(BitSet)forbidden.clone();nextForbidden.or(external[id]);}
                    seen.add(v);path[depth]=e;ids[depth]=id;vertices[depth+1]=v;lengths[depth+1]=len+e.g.length;
                    dfs(v,depth+1,len+e.g.length,w,depth==0?sh:firstShared,sh,nextForbidden);
                    seen.remove(v);usedEdges.clear(id);conflictUsed.clear(id);if(added){used.remove(w);if(sh>=0)mask.clear(sh);}
                }
            }
        }
        Map<GNode,Map<Sig,Best>> local(Block b,GNode n){return b.cache.computeIfAbsent(n,k->{Local l=new Local(b,n);l.dfs(n,0,0,Long.MIN_VALUE,-1,-1,new BitSet());return l.results;});}
        // Only way IDs and prohibited edges occurring ahead can affect compatibility.
        Future subtree(Block b,GNode entry){
            BitSet mask=(BitSet)b.mask.clone(),conflicts=(BitSet)b.conflictMask.clone();
            for(GNode n:b.nodes)if(n!=entry)for(Block next:at.get(n))if(next!=b){Future f=subtree(next,n);mask.or(f.ways);conflicts.or(f.conflicts);}
            return new Future(mask,conflicts);
        }
        Map<State,Best> trim(Map<State,Best> states,Future future){
            Map<State,Best> out=new HashMap<>();
            states.forEach((k,v)->{BitSet m=(BitSet)k.used.clone();m.and(future.ways);BitSet f=(BitSet)k.forbidden.clone();f.and(future.conflicts);State key=new State(m,k.last>=0&&future.ways.get(k.last)?k.last:-1,f);out.computeIfAbsent(key,z->new Best()).merge(v);});
            return out;
        }
        void record(Best best){
            // Share Route instances across the edges for which this path is the best witness.
            IdentityHashMap<Path,Route> routes=new IdentityHashMap<>();
            best.contains.forEach((i,p)->{GEdge e=comp.edges.get(i);if(e.best==null||p.len>e.best.length+0.0001){Route r=routes.computeIfAbsent(p,k->{List<GEdge> es=new ArrayList<>();p.append(es);return new Route(p.len,es,p.start,p.end,false);});e.best=r;}});
        }
        void visit(Block b,GNode entry,Map<State,Best> input){
            input=trim(input,subtree(b,entry));
            for(var exit:local(b,entry).entrySet()){
                Map<State,Best> output=new HashMap<>();
                for(var x:input.entrySet())for(var y:exit.getValue().entrySet()){
                    State a=x.getKey();Sig s=y.getKey();if(a.forbidden.intersects(s.conflictUsed))continue;BitSet overlap=(BitSet)a.used.clone();overlap.and(s.used);
                    if(!overlap.isEmpty()&&(overlap.cardinality()!=1||a.last<0||a.last!=s.first||!overlap.get(a.last)))continue;
                    BitSet union=(BitSet)a.used.clone();union.or(s.used);BitSet prohibited=(BitSet)a.forbidden.clone();prohibited.or(s.forbidden);State key=new State(union,s.last,prohibited);
                    output.computeIfAbsent(key,k->new Best()).concat(x.getValue(),y.getValue());
                }
                for(Best best:output.values())record(best);
                GNode n=exit.getKey();if(!n.terminal()&&!output.isEmpty())for(Block next:at.get(n))if(next!=b)visit(next,n,output);
            }
        }
        void start(GNode n){Best init=new Best();init.overall=new Path(0,n,n,new GEdge[0]);Map<State,Best> st=Map.of(new State(new BitSet(),-1,new BitSet()),init);for(Block b:at.get(n))visit(b,n,st);}
        void solve(){
            List<GNode> starts=comp.nodes.stream().filter(GNode::terminal).toList();if(starts.isEmpty())starts=comp.nodes;
            for(GNode n:starts)start(n);
            // A terminal can be unreachable under the no-reentry constraint. Enumerate
            // from uncovered edge endpoints as well, not an approximate fallback.
            for(GEdge e:comp.edges)if(e.best==null){start(e.a);start(e.b);}
            for(GEdge e:comp.edges)if(e.best==null)throw new IllegalStateException("Uncovered edge "+e.g.id);
            if(comp.edges.size()>50)System.out.printf("Exact blocks: %d edges, %d blocks, %,d local states, %d shared ways%n",comp.edges.size(),blocks.size(),localStates,shared.size());
        }
    }

    static List<GEdge> calculateEdges(Data d,boolean grade){
        List<GEdge> edges=splitDominatedRingEdges(buildGraph(d,grade));List<Component> comps=components(edges);int limited=0,cyclic=0,maxEdges=0,component=0,pairedEdges=0,pairedComponents=0;
        for(Component c:comps){component++;boolean cycle=c.edges.size()>=c.nodes.size();if(cycle)cyclic++;maxEdges=Math.max(maxEdges,c.edges.size());CarriagewayGuard carriageways=new CarriagewayGuard(c);carriageways.export(c);
            pairedEdges+=carriageways.pairs;if(carriageways.pairs>0)pairedComponents++;
            Search search=new Search(cycle,c,carriageways);
            List<GNode> starts=c.nodes.stream().filter(GNode::terminal).toList();if(starts.isEmpty())starts=c.nodes;
            // Long branches first helps cover the physical network before budget is reached.
            if(c.edges.size()>50 && cycle) new ExactSolver(c,carriageways).solve();
            else {
                for(GNode n:starts)search.start(n);
                for(GEdge e:c.edges)if(e.best==null){search.start(e.a);search.start(e.b);}
                for(GEdge e:c.edges)if(e.best==null)throw new IllegalStateException("Uncovered edge "+e.g.id);
            }
            if(search.limited)limited++;
            if(c.edges.size()>100)System.out.printf("Completed %d edges, %,d states, limited=%s%n",c.edges.size(),search.states,search.limited);
            for(GEdge e:c.edges){Gap g=e.g;g.component=component;Route r=e.best;g.route=r;g.routeLength=r.length;g.begin=r.begin;g.end=r.end;g.boundary=r.boundary;g.searchLimited=search.limited||r.limited;g.fromKind=e.a.kind;g.toKind=e.b.kind;g.junctions=0;}
        }
        List<Gap> result=edges.stream().map(e->e.g).toList();
        Map<Route,Integer> ids=new IdentityHashMap<>();int id=0;for(Gap g:result){if(!ids.containsKey(g.route)){ids.put(g.route,++id);g.route.id=id;}}
        System.out.printf(Locale.ROOT,"Opposite-carriageway guard: %d conflicting pairs in %d components%n",pairedEdges,pairedComponents);
        System.out.printf(Locale.ROOT,"Graph: %d edges, %d components (%d cyclic, %d limited); largest component %d edges; %d distinct witness routes%n",edges.size(),comps.size(),cyclic,limited,maxEdges,id);
        return edges;
    }
    static List<Gap> calculateGraph(Data d,boolean grade){return calculateEdges(d,grade).stream().map(e->e.g).toList();}

    static int rank(String k){return switch(k){case "node"->0;case "marked_way"->1;case "snap"->2;case "grade_candidate"->3;default->4;};}
    static double distance(P p,List<P> line){double best=Double.POSITIVE_INFINITY;for(int i=1;i<line.size();i++)best=Math.min(best,project(p,line.get(i-1),line.get(i)).distance);return best;}
    static boolean pair(Gap x,Gap y){
        if(x.name.isBlank()||!x.chainKey.equals(y.chainKey)||x.oneway<.8||y.oneway<.8||x.closed()!=y.closed()||Math.min(x.length,y.length)/Math.max(x.length,y.length)<.8)return false;
        P a=x.line.get(0),b=x.line.get(x.line.size()-1),c=y.line.get(0),d=y.line.get(y.line.size()-1);
        double direct=Math.max(a.dist(c),b.dist(d)),reverse=Math.max(a.dist(d),b.dist(c));if(Math.min(direct,reverse)>60||Math.abs(x.traffic)<.8||Math.abs(y.traffic)<.8)return false; if(x.traffic*y.traffic*(direct<=reverse?1:-1)>=0)return false;
        // Close, parallel traces over most of both geometries, not just nearby endpoints.
        for(List<P> line:List.of(x.line,y.line)){List<P> other=line==x.line?y.line:x.line;int near=0,n=0;for(int i=1;i<line.size();i++){P u=line.get(i-1),v=line.get(i);int pieces=Math.max(1,(int)Math.ceil(u.dist(v)/30));for(int j=0;j<pieces;j++){n++;if(distance(u.at(v,(j+.5)/pieces),other)<=35)near++;}}if(near<.85*n)return false;}
        return true;
    }
    static void group(List<Gap> gaps){int group=0;Map<String,List<Gap>> by=new HashMap<>();for(Gap g:gaps)by.computeIfAbsent(g.chainKey,k->new ArrayList<>()).add(g);for(Gap g:gaps)if(g.group==0){g.group=++group;if(g.name.isBlank())continue;for(Gap other:by.get(g.chainKey))if(other!=g&&other.group==0&&pair(g,other)){other.group=g.group;break;}}}
    static String q(String s){StringBuilder b=new StringBuilder("\"");for(char c:s.toCharArray()){switch(c){case '"'->b.append("\\\"");case '\\'->b.append("\\\\");case '\n'->b.append("\\n");case '\r'->b.append("\\r");case '\t'->b.append("\\t");default->{if(c<32)b.append(String.format("\\u%04x",(int)c));else b.append(c);}}}return b.append('"').toString();}
    static String fmt(double n){return String.format(Locale.ROOT,"%.2f",n);}
    static String coord(P p){return String.format(Locale.ROOT,"[%.7f,%.7f]",p.lon(),p.lat());}
    static void output(Data d,List<Gap> gaps,Path path) throws IOException{
        try(BufferedWriter out=Files.newBufferedWriter(path,StandardCharsets.UTF_8)){
            out.write("{\"type\":\"FeatureCollection\",\"osmTimestamp\":"+q(d.stamp)+",\"bbox\":["+MIN_LON+","+MIN_LAT+","+MAX_LON+","+MAX_LAT+"],\"ways\":"+d.ways.size()+",\"crossingNodes\":"+d.crossings.size()+",\"model\":"+q(GRAPH_MODEL)+",\"networkLength\":"+fmt(gaps.stream().mapToDouble(g->g.length).sum())+",\"serviceExclusions\":[");
            boolean firstExclusion=true;
            for(Way w:d.ways.stream().filter(w->w.serviceExclusion!=null).sorted(Comparator.comparingLong(w->w.id)).toList()){
                double inBox=clip(w).stream().mapToDouble(Way::len).sum();if(inBox<.01)continue;
                ServiceExclusion e=w.serviceExclusion;
                if(!firstExclusion)out.write(",");firstExclusion=false;
                out.write("{\"way\":"+w.id+",\"service\":"+q(w.tag("service"))+
                    ",\"maxspeed\":"+q(w.tag("maxspeed"))+",\"livingStreet\":"+q(w.tag("living_street"))+
                    ",\"trafficZone\":"+q(w.tag("zone:traffic"))+",\"footAccess\":"+q(w.tag("foot"))+",\"reason\":"+q(e.reason)+",\"sourceWayLength\":"+fmt(w.len())+
                    ",\"lengthInBox\":"+fmt(inBox)+",\"sharedMetres\":"+fmt(e.shared)+",\"longestSharedMetres\":"+fmt(e.longest)+
                    ",\"sidewalkWays\":"+e.sidewalks+",\"higherRoadWays\":"+e.mainRoads+"}");
            }
            out.write("],\"features\":[");
            boolean first=true;for(Gap g:gaps){if(g.length<0.01)continue;if(!first)out.write(",");first=false;
                out.write("{\"type\":\"Feature\",\"properties\":{\"id\":"+g.id+",\"component\":"+g.component+",\"group\":"+g.group+",\"name\":"+q(g.name)+",\"tt\":"+q(g.tt)+",\"class\":"+q(g.klass)+",\"length\":"+fmt(g.length)+",\"routeLength\":"+fmt(g.routeLength)+",\"routeId\":"+(g.route==null?0:g.route.id)+",\"searchLimited\":"+g.searchLimited+",\"fromKind\":"+q(g.fromKind==null?"":g.fromKind)+",\"toKind\":"+q(g.toKind==null?"":g.toKind)+",\"sidewalk\":"+fmt(g.side*100)+",\"begin\":"+q(g.begin)+",\"end\":"+q(g.end)+",\"closed\":"+g.closed()+",\"priority\":"+g.priority()+",\"edge\":"+g.boundary+",\"roundabout\":"+g.roundabout+",\"gradeOnly\":"+g.gradeOnly+",\"junctions\":"+g.junctions+",\"ways\":"+g.ways+",\"oppositeEdges\":"+g.oppositeEdges);
                if(g.sourceRoad!=null&&g.klass.equals("residential")){
                    Way w=g.sourceRoad.w;SideEvidence ev=w.geometry;
                    out.write(",\"residentialEvidence\":["+String.join(",",w.residentialEvidence().stream().map(CrossingGaps::q).toList())+"]");
                    if(ev!=null&&ev.qualified())out.write(",\"longitudinalSidewalk\":{\"sourceWayLength\":"+fmt(ev.length)+",\"taggedMetres\":"+fmt(ev.tagged)+",\"taggedLongest\":"+fmt(ev.taggedRun)+",\"supportedMetres\":"+fmt(ev.inferred)+",\"longest\":"+fmt(ev.inferredRun)+",\"crossingCorroboration\":"+ev.crossing+",\"ways\":"+ev.ways+"}");
                }
                out.write("},\"geometry\":{\"type\":\"LineString\",\"coordinates\":[");
                for(int i=0;i<g.line.size();i++){if(i>0)out.write(",");out.write(coord(g.line.get(i)));}out.write("]}}");
            }out.write("],\"routes\":[");Set<Integer> emitted=new HashSet<>();boolean firstRoute=true;
            for(Gap g:gaps)if(g.route!=null&&emitted.add(g.route.id)){Route r=g.route;if(!firstRoute)out.write(",");firstRoute=false;out.write("{\"id\":"+r.id+",\"length\":"+fmt(r.length)+",\"begin\":"+q(r.begin)+",\"end\":"+q(r.end)+",\"sameCrossing\":"+r.sameCrossing+",\"beginOsmId\":"+r.beginOsmId+",\"endOsmId\":"+r.endOsmId+",\"edgeIds\":"+Arrays.toString(r.edges)+"}");}
            out.write("]}\n");
        }
    }
    static void report(List<Gap> gaps){for(int limit:new int[]{150,200,250,300,400,500}){List<Gap> p=gaps.stream().filter(g->g.routeLength>limit).toList();long witnesses=p.stream().map(g->g.route.id).distinct().count();
        System.out.printf(Locale.ROOT,"%d m: %,d physical edges / %.2f km; %,d distinct witness routes%n",limit,p.size(),p.stream().mapToDouble(g->g.length).sum()/1000,witnesses);}}

    static Way testWay(long id,String name,String type,boolean sidewalk,V... points){
        Way w=new Way(id);w.v.addAll(List.of(points));w.tags.put("name",name);w.tags.put("highway",type);if(sidewalk)w.tags.put("sidewalk","both");w.init();return w;
    }
    static void check(boolean b,String message){if(!b)throw new AssertionError(message);}
    static void decompositionTest(){
        Random rng=new Random(131);
        for(int trial=0;trial<400;trial++){
            int n=5+rng.nextInt(6);
            List<GNode> nodes=new ArrayList<>();List<GEdge> edges=new ArrayList<>();
            for(int i=0;i<n;i++)nodes.add(new GNode(i,"test:"+i,new P(i,0)));
            for(int i=1;i<n;i++){Gap g=new Gap();g.id=edges.size()+1;g.length=trial<200?1+rng.nextInt(60):20;g.roundabout=trial>=200&&rng.nextBoolean();g.ways=Set.of((long)rng.nextInt(6));edges.add(new GEdge(nodes.get(i),nodes.get(rng.nextInt(i)),g));}
            for(int i=0;i<5;i++){int a=rng.nextInt(n),b=rng.nextInt(n);if(a==b)continue;Gap g=new Gap();g.id=edges.size()+1;g.length=trial<200?1+rng.nextInt(60):20;g.roundabout=trial>=200&&rng.nextBoolean();g.ways=Set.of((long)rng.nextInt(6));edges.add(new GEdge(nodes.get(a),nodes.get(b),g));}
            for(GNode v:nodes)if(v.edges.size()==1)v.kind="network_end";
            Component c=new Component(nodes,edges);CarriagewayGuard carriageways=new CarriagewayGuard(c);
            // Exercise conflicts spanning different blocks as well as conflicts
            // within a block, independently of geometric matching.
            if(trial%2==1)for(int k=0;k<4;k++){
                int x=rng.nextInt(edges.size()),y=rng.nextInt(edges.size());if(x==y)continue;
                carriageways.conflicts[x].set(y);carriageways.conflicts[y].set(x);
            }
            Search brute=new Search(true,c,carriageways);List<GNode> starts=nodes.stream().filter(GNode::terminal).toList();if(starts.isEmpty())starts=nodes;
            for(GNode v:starts)brute.start(v);for(GEdge e:edges)if(e.best==null){brute.start(e.a);brute.start(e.b);}
            double[] expected=edges.stream().mapToDouble(e->e.best.length).toArray();for(GEdge e:edges)e.best=null;
            new ExactSolver(c,carriageways).solve();
            for(int i=0;i<edges.size();i++)check(Math.abs(expected[i]-edges.get(i).best.length)<0.001,"Exact block search differs from exhaustive search, trial "+trial+", edge "+i);
        }
        System.out.println("400 randomized block decomposition comparisons passed (200 with ring guards, 200 with cross-edge conflicts)");
    }
    static GEdge regressionEdge(List<GEdge> es,GNode[] ns,int a,int b,long osm,double length,boolean ring){
        Gap g=new Gap();g.id=es.size()+1;g.ways=Set.of(osm);g.length=length;g.roundabout=ring;
        GEdge e=new GEdge(ns[a],ns[b],g);es.add(e);return e;
    }
    static void solveSmall(Component c){
        Search search=new Search(c.edges.size()>=c.nodes.size(),c);
        List<GNode> starts=c.nodes.stream().filter(GNode::terminal).toList();if(starts.isEmpty())starts=c.nodes;
        for(GNode n:starts)search.start(n);
        for(GEdge e:c.edges)if(e.best==null){search.start(e.a);search.start(e.b);}
        for(GEdge e:c.edges)check(e.best!=null,"Uncovered edge in regression");
    }
    static void ringRegression(){
        // Real 2026-12-19 OSM component 176, Kulakhmetova / Serova.
        // Lengths rounded to two decimals as in the published v4 GeoJSON.
        // 0=N, 1=A, 2=B, 3=C, 4=D, 5=E, 6=F, 7..11=crossing ports.
        GNode[] ns=new GNode[12];
        for(int i=0;i<ns.length;i++){ns[i]=new GNode(i,"ring-regression:"+i,new P(i,0));if(i>=7)ns[i].kind="node";}
        List<GEdge> es=new ArrayList<>();
        regressionEdge(es,ns,0,2,35070671,46.38,false);
        regressionEdge(es,ns,7,6,58199705,68.99,false);
        regressionEdge(es,ns,0,8,58199706,69.51,false);
        regressionEdge(es,ns,3,4,58939714,40.50,false);
        regressionEdge(es,ns,5,9,75280846,52.74,false);
        regressionEdge(es,ns,2,3,83808977,57.29,false);
        regressionEdge(es,ns,5,6,83808978,51.28,false);
        regressionEdge(es,ns,1,0,83808979,53.44,false);
        GEdge reported=regressionEdge(es,ns,1,2,83808981,40.91,false);
        regressionEdge(es,ns,3,10,83808983,32.06,false);
        regressionEdge(es,ns,4,5,83808985,25.76,false);
        regressionEdge(es,ns,6,1,83808987,5.98,false);
        regressionEdge(es,ns,11,4,87349300,31.07,false);
        Component c=new Component(List.of(ns),es);solveSmall(c);
        check(Math.abs(reported.best.length-407.67)<.05,"Reproduce old ring detour");
        for(int i:new int[]{3,5,6,8,10,11})es.get(i).g.roundabout=true;
        for(GEdge e:es)e.best=null;
        solveSmall(c);
        double[] expected=es.stream().mapToDouble(e->e.best.length).toArray();
        check(Math.abs(reported.best.length-266.80)<.05,"Kazan ring detour must not inflate 400 m result");
        check(Arrays.stream(expected).max().orElseThrow()<400,"No spurious red edges on component 176");
        for(GEdge e:es)e.best=null;new ExactSolver(c).solve();
        for(int i=0;i<es.size();i++)check(Math.abs(es.get(i).best.length-expected[i])<.0001,"Ring regression block/direct agreement");
        // A shorter arc that itself contains a crossing is NOT an available
        // crossing-free shortcut. Distinct terminal ports must remain separated.
        GNode[] cut=new GNode[4];for(int i=0;i<4;i++)cut[i]=new GNode(i,"cut:"+i,new P(i,0));
        cut[2].kind=cut[3].kind="node";List<GEdge> ce=new ArrayList<>();
        GEdge longArc=regressionEdge(ce,cut,0,1,101,300,true);
        regressionEdge(ce,cut,0,2,102,10,true);regressionEdge(ce,cut,1,3,103,10,true);
        Component cc=new Component(List.of(cut),ce);solveSmall(cc);
        check(Math.abs(longArc.best.length-320)<.001,"Do not shortcut across a crossing");
        // A single mapped arc may be longer than its alternate arc. Keep its
        // physical geometry, including both halves, without treating the long arc
        // as a detour between the junction entrances.
        P a=P.of(55.75,49.10),b=new P(a.x+40,a.y);
        V va=new V(201,a),vb=new V(202,b);
        Way shortArc=testWay(501,"","secondary",false,va,vb);
        Way longer=testWay(502,"","secondary",false,va,new V(203,new P(a.x+20,a.y+100)),vb);
        shortArc.tags.put("junction","roundabout");longer.tags.put("junction","roundabout");
        List<Gap> split=calculateGraph(new Data(List.of(shortArc,longer),List.of(),""),true);
        check(split.size()==3&&split.stream().filter(g->g.ways.contains(502L)).count()==2,"Retain dominated physical edge in two slices");
        check(Math.abs(split.stream().mapToDouble(g->g.length).sum()-shortArc.len()-longer.len())<.001,"No loss of ring road length");
        System.out.println("Ring regressions passed: actual Kazan route, crossing on short arc, full physical coverage");
    }

    static void carriagewayRegression(){
        P a=P.of(55.77,49.10),b=new P(a.x+400,a.y),c=new P(b.x,b.y+15),d=new P(a.x,a.y+15);
        V va=new V(9001,a),vb=new V(9002,b),vc=new V(9003,c),vd=new V(9004,d);
        Way left=testWay(9001,"Dual street","secondary",true,va,vb);
        Way connector=testWay(9002,"","secondary",false,vb,vc);
        Way right=testWay(9003,"Dual street","secondary",true,vc,vd);
        left.tags.put("oneway","yes");right.tags.put("oneway","yes");
        List<Crossing> crossings=List.of(new Crossing(va.id,va.p,Map.of()),new Crossing(vd.id,vd.p,Map.of()));
        Data fixture=new Data(List.of(left,connector,right),crossings,"");
        List<GEdge> es=buildGraph(fixture,true);Component comp=components(es).get(0);
        CarriagewayGuard guard=new CarriagewayGuard(comp);
        check(guard.pairs==1,"Match parallel opposing carriageways with longitudinal overlap");
        solveSmall(comp);
        double[] expected=comp.edges.stream().mapToDouble(e->e.best.length).toArray();
        for(double len:expected)check(Math.abs(len-415)<.01,"No 815 m out-and-back on a 400 m divided street");
        for(GEdge e:es)e.best=null;new ExactSolver(comp,guard).solve();
        for(int i=0;i<expected.length;i++)check(Math.abs(comp.edges.get(i).best.length-expected[i])<.001,"Carriageway conflict across articulation / block boundary");
        List<Gap> result=calculateGraph(fixture,true);
        check(result.size()==3&&Math.abs(result.stream().mapToDouble(g->g.length).sum()-815)<.01,"Retain every physical carriageway and connector");
        check(result.stream().filter(g->!g.oppositeEdges.isEmpty()).count()==2,"Expose symmetric conflict metadata");
        right.tags.put("oneway","-1");
        result=calculateGraph(fixture,true);
        check(result.stream().allMatch(g->Math.abs(g.routeLength-815)<.01),"Parallel same-direction roads are not suppressed");
        right.tags.put("oneway","yes");right.tags.put("name","Other street");
        result=calculateGraph(fixture,true);
        check(result.stream().allMatch(g->Math.abs(g.routeLength-815)<.01),"Different streets are not suppressed");
        right.tags.put("name","Dual street");right.tags.put("layer","1");
        result=calculateGraph(fixture,true);
        check(result.stream().allMatch(g->Math.abs(g.routeLength-815)<.01),"Different levels are not treated as a divided street");
        // Adjacent longitudinal intervals (but no projection overlap) may be
        // traversed successively even when the one-way tags differ.
        Way ahead=testWay(9004,"Dual street","secondary",true,new V(9005,new P(c.x+400,c.y)),vc);
        ahead.tags.put("oneway","yes");
        result=calculateGraph(new Data(List.of(left,connector,ahead),List.of(new Crossing(va.id,va.p,Map.of()),new Crossing(9005,ahead.v.get(0).p,Map.of())),""),true);
        check(result.stream().allMatch(g->Math.abs(g.routeLength-815)<.01),"Keep non-overlapping portions of the same street");
        System.out.println("Opposite-carriageway regressions passed");
    }
    static void selfTest(){
        P a=P.of(55.75,49.10),b=new P(a.x+300,a.y),c=new P(a.x+650,a.y);
        V va=new V(100,a),vb=new V(101,b),vc=new V(102,c);
        Way w1=testWay(1,"Test","primary",true,va,vb),w2=testWay(2,"Test","primary",true,vb,vc);
        Way turn=testWay(3,"Other","secondary",true,vb,new V(103,new P(b.x,b.y+150)));
        Way unmarked=testWay(4,"","footway",false,new V(104,new P(a.x+200,a.y-30)),new V(105,new P(a.x+200,a.y+30)));
        Crossing ca=new Crossing(100,a,Map.of("highway","crossing")),cc=new Crossing(102,c,Map.of("highway","crossing"));
        Data d=new Data(List.of(w1,w2,turn,unmarked),List.of(ca,cc),"2025-08-21T00:00:00Z");
        List<Gap> g=calculate(d,true);Gap longGap=g.stream().filter(x->x.name.equals("Test")&&x.closed()).findFirst().orElseThrow();
        check(Math.abs(longGap.length-650)<.01&&longGap.priority()&&longGap.junctions==1,"Connect same street, no turn or phantom crossing");
        unmarked.tags.put("footway","crossing");g=calculate(d,true);check(g.stream().filter(x->x.name.equals("Test")&&x.closed()).count()==2,"Explicit crossing splits street");
        unmarked.tags.remove("footway");unmarked.tags.put("bridge","yes");g=calculate(d,true);check(g.stream().anyMatch(x->x.begin.equals("grade_candidate")||x.end.equals("grade_candidate")),"Pedestrian bridge is explicitly labelled potential");
        check(calculate(d,false).stream().anyMatch(x->x.name.equals("Test")&&Math.abs(x.length-650)<.01),"Grade-free sensitivity");
        Way p1=testWay(6,"Dual","primary",true,new V(201,a),new V(202,c));p1.tags.put("oneway","yes");
        P d0=new P(a.x,a.y+15),d1=new P(c.x,c.y+15);Way p2=testWay(7,"Dual","primary",true,new V(203,d1),new V(204,d0));p2.tags.put("oneway","yes");
        Data dd=new Data(List.of(p1,p2),List.of(new Crossing(201,a,Map.of()),new Crossing(202,c,Map.of()),new Crossing(203,d1,Map.of()),new Crossing(204,d0,Map.of())),"");
        List<Gap> dual=calculate(dd,true);check(dual.size()==2&&dual.get(0).group==dual.get(1).group,"Opposite carriageways match");
        p2.tags.put("oneway","-1");dual=calculate(dd,true);check(dual.get(0).group!=dual.get(1).group,"Same-direction carriageways stay separate");
        Way local=testWay(8,"Local","residential",false,va,vb);
        check(!local.major(),"Unclassified shared-space assumption retained without ordinary street evidence");
        local.tags.put("lanes","2");check(local.major(),"Two-lane residential street included");
        local.tags.remove("lanes");local.tags.put("maxspeed","RU:urban");check(local.major(),"Urban-speed residential street included");
        local.tags.remove("maxspeed");local.tags.put("sidewalk","both");check(local.major(),"Residential with sidewalk included");
        local.tags.remove("sidewalk");local.tags.put("maxspeed:forward","40");check(local.major(),"Directional street speed included");
        local.tags.put("maxspeed","RU:living_street");check(!local.major(),"Explicit living street not included by residential extension");
        local.tags.remove("maxspeed");local.tags.remove("maxspeed:forward");local.tags.put("oneway","yes");check(local.major(),"One-way local not shared");
        local.tags.remove("oneway");local.tags.put("lanes","2");local.tags.put("access","private");check(!local.major(),"Private residential still excluded");local.tags.remove("access");
        Way continuation=testWay(81,"Local","residential",false,vb,vc);
        Way other=testWay(82,"Other","residential",false,vb,new V(199,new P(b.x,b.y+100)));
        Way isolated=testWay(83,"Local","residential",false,new V(801,new P(a.x,a.y+200)),new V(802,new P(b.x,b.y+200)));
        Way shared=testWay(84,"Local","residential",false,vc,new V(803,new P(c.x+100,c.y)));shared.tags.put("maxspeed","20");
        Set<Way> additions=residentialContinuations(List.of(local,continuation,other,isolated,shared));
        check(additions.contains(local)&&additions.contains(continuation)&&!additions.contains(other)&&!additions.contains(isolated)&&!additions.contains(shared),"Propagate ordinary street evidence along the connected same named street only");
        List<Gap> residentialGraph=calculateGraph(new Data(List.of(local,continuation,other,isolated,shared),List.of(ca,cc),""),true);
        check(residentialGraph.size()==2&&residentialGraph.stream().allMatch(x->Math.abs(x.routeLength-650)<.01),"Include the full two-way residential chain");
        // Residential geometry selection is independent of street names.
        V ga=new V(850,new P(8000,8000)),gb=new V(851,new P(8100,8000));
        Way geom=testWay(852,"","residential",false,ga,gb);
        Way walkway=testWay(853,"","footway",false,new V(854,new P(8000,8008)),new V(855,new P(8045,8008)));
        Crossing cross=new Crossing(ga.id,ga.p,Map.of("highway","crossing"));
        Data weak=new Data(List.of(geom,walkway),List.of(),"");
        classifyResidential(weak);check(!geom.major(),"Untagged partial footway without corroboration is not enough");
        Data corroborated=new Data(List.of(geom,walkway),List.of(cross),"");
        classifyResidential(corroborated);check(geom.major()&&geom.geometry.inferredQualified&&!geom.geometry.taggedQualified,"Longitudinal footway plus actual crossing qualifies unnamed residential");
        check(calculateGraph(corroborated,true).stream().anyMatch(x->x.ways.contains(geom.id)),"Geometrically supported unnamed residential reaches the graph");
        walkway.tags.put("footway","sidewalk");classifyResidential(weak);
        check(geom.major()&&geom.geometry.taggedQualified&&!geom.geometry.inferredQualified,"Separate tagged sidewalk qualifies without crossing");
        geom.tags.put("sidewalk","no");classifyResidential(weak);check(!geom.major(),"Explicit sidewalk=no blocks geometric inference");geom.tags.remove("sidewalk");
        geom.tags.put("maxspeed","20");classifyResidential(weak);check(!geom.major(),"Explicit low-speed shared street stays excluded");geom.tags.remove("maxspeed");
        walkway.tags.put("access","private");classifyResidential(weak);check(!geom.major(),"Private footway is not evidence");walkway.tags.remove("access");
        walkway.tags.put("area","yes");classifyResidential(weak);check(!geom.major(),"Footway area perimeter is not a sidewalk centerline");walkway.tags.remove("area");
        walkway.tags.put("layer","1");classifyResidential(weak);check(!geom.major(),"Different-level footway does not qualify road");walkway.tags.remove("layer");
        Way closer=testWay(856,"Other","service",false,new V(857,new P(8000,8006)),new V(858,new P(8100,8006)));
        classifyResidential(new Data(List.of(geom,walkway,closer),List.of(),""));check(!geom.major(),"Sidewalk belonging to nearer parallel road does not qualify target");
        Way acrossWalk=testWay(859,"","footway",false,new V(860,new P(8050,7990)),new V(861,new P(8050,8010)));
        acrossWalk.tags.put("footway","sidewalk");classifyResidential(new Data(List.of(geom,acrossWalk),List.of(cross),""));
        check(!geom.major(),"Perpendicular footway or crossing is not longitudinal sidewalk evidence");
        Way longWalk=testWay(862,"","footway",false,new V(863,new P(8000,8008)),new V(864,new P(8080,8008)));
        classifyResidential(new Data(List.of(geom,longWalk),List.of(),""));check(geom.major()&&geom.geometry.inferredQualified,"Long untagged parallel footway can qualify without mapped crossing");
        System.out.println("Residential v8: separate sidewalk, crossing corroboration, closest axis, private/grade/shared and unnamed regressions passed");
        Way service=testWay(85,"Drive","service",true,va,vb);service.tags.put("lanes","2");check(!service.major(),"Two-way service still treated as shared");
        service.tags.put("oneway","yes");service.tags.put("service","parking_aisle");
        check(!service.major(),"One-way parking aisle is not an assessed street");
        service.tags.remove("service");service.tags.put("living_street","yes");
        check(!service.major(),"One-way service in a marked living street is not an assessed street");
        service.tags.remove("living_street");service.tags.put("maxspeed","5");
        check(!service.major(),"One-way 5 km/h service remains shared");
        service.tags.put("foot","no");check(service.major(),"An explicit foot prohibition overrides the low-speed shared-space inference");
        service.tags.remove("foot");service.tags.remove("maxspeed");
        // Model the same footway serving a local access road and a higher
        // road, with the main road actually included in the graph.
        Way frontage=testWay(870,"","service",true,new V(871,new P(8200,8200)),new V(872,new P(8300,8200)));
        frontage.tags.put("oneway","yes");
        Way sharedWalk=testWay(873,"","footway",false,new V(874,new P(8200,8205)),new V(875,new P(8300,8205)));
        sharedWalk.tags.put("footway","sidewalk");
        Way higher=testWay(876,"","tertiary",false,new V(877,new P(8200,8216)),new V(878,new P(8300,8216)));
        Data sharedCorridor=new Data(List.of(frontage,sharedWalk,higher),List.of(),"");
        List<Gap> sharedGraph=calculateGraph(sharedCorridor,true);
        check(sharedGraph.size()==1&&sharedGraph.get(0).ways.contains(higher.id)&&frontage.serviceExclusion!=null
            &&frontage.serviceExclusion.mainRoads.equals(List.of(higher.id)),"Exclude shared sidewalk frontage road, retain independent higher road");
        Data independent=new Data(List.of(frontage,sharedWalk),List.of(),"");
        check(calculateGraph(independent,true).stream().anyMatch(x->x.ways.contains(frontage.id))&&frontage.serviceExclusion==null,
            "Keep independent service axis with no included parallel higher road");
        higher.tags.put("layer","1");
        check(calculateGraph(sharedCorridor,true).stream().anyMatch(x->x.ways.contains(frontage.id)),"Different-level higher road cannot duplicate a service sidewalk");
        higher.tags.remove("layer");higher.tags.put("access","private");
        check(calculateGraph(sharedCorridor,true).stream().anyMatch(x->x.ways.contains(frontage.id)),"Non-assessed private road cannot duplicate the service axis");
        higher.tags.remove("access");
        Way shortMain=testWay(879,"","tertiary",false,new V(880,new P(8240,8216)),new V(881,new P(8260,8216)));
        check(calculateGraph(new Data(List.of(frontage,sharedWalk,shortMain),List.of(),""),true).stream().anyMatch(x->x.ways.contains(frontage.id)),
           "A short local parallel overlap cannot remove the entire service way");
        Way transverse=testWay(882,"","tertiary",false,new V(883,new P(8250,8180)),new V(884,new P(8250,8230)));
        check(calculateGraph(new Data(List.of(frontage,sharedWalk,transverse),List.of(),""),true).stream().anyMatch(x->x.ways.contains(frontage.id)),
            "Perpendicular nearby road does not share the longitudinal sidewalk");
        // A real through pedestrian path crossing an excluded parking aisle
        // should not be promoted to a missing crossing on the parking aisle.
        Way lot=testWay(885,"","service",false,new V(886,new P(8250,8180)),new V(887,new P(8250,8205)),new V(888,new P(8250,8230)));
        lot.tags.put("service","parking_aisle");lot.tags.put("oneway","yes");
        Way lotPath=testWay(889,"","footway",false,sharedWalk.v.get(0),lot.v.get(1),sharedWalk.v.get(1));
        Data lotData=new Data(List.of(lot,lotPath,higher),List.of(),"");
        List<GEdge> lotEdges=calculateEdges(lotData,true);
        check(lotEdges.stream().noneMatch(x->x.g.ways.contains(lot.id))
            &&PriorityAnalysis.find(lotData,lotEdges).stream().noneMatch(x->x.base.g.ways.contains(lot.id)),
            "Parking aisle is absent from graph and proposal queue");
        Way nearbyMain=testWay(890,"","tertiary",false,new V(891,new P(8400,8400)),new V(892,new P(8500,8400)));
        nearbyMain.tags.put("oneway","yes");
        Way parkingParallel=testWay(893,"","service",false,new V(894,new P(8400,8410)),new V(895,new P(8500,8410)));
        parkingParallel.tags.put("service","parking_aisle");parkingParallel.tags.put("oneway","yes");
        Way transverseWalk=testWay(896,"","footway",false,new V(897,new P(8450,8395)),new V(898,new P(8450,8405)));
        Data mainCrossing=new Data(List.of(nearbyMain,parkingParallel,transverseWalk),List.of(),"");
        check(PriorityAnalysis.find(mainCrossing,calculateEdges(mainCrossing,true)).size()==1,
            "Excluded parallel parking aisle does not masquerade as an opposing main carriageway");
        V parkingCross=new V(899,new P(8450,8402));
        Way nearParking=testWay(900,"","service",false,new V(901,new P(8400,8402)),parkingCross,new V(902,new P(8500,8402)));
        nearParking.tags.put("service","parking_aisle");nearParking.tags.put("oneway","yes");
        Data noSnap=new Data(List.of(nearbyMain,nearParking),List.of(new Crossing(parkingCross.id,parkingCross.p,Map.of())),"");
        check(calculateGraph(noSnap,true).size()==1&&calculateGraph(noSnap,true).get(0).length>99.99,
            "A crossing tagged on a removed service axis cannot snap to the adjacent main street");
        System.out.println("Service v10: access-only, explicit shared regime and shared-sidewalk corridor regressions passed");
        Way unclassified=testWay(9,"","unclassified",false,va,vb);check(unclassified.major(),"Unnamed unclassified included");
        Way restricted=testWay(10,"","motorway",false,va,vb);restricted.tags.put("foot","no");check(restricted.major(),"Walking restriction is not a reason to drop road");
        Way boundary=testWay(11,"Boundary","primary",true,new V(301,new P(-30,100)),new V(302,new P(40,100)));
        List<Gap> clipped=calculate(new Data(List.of(boundary),List.of(),""),true);check(clipped.size()==1&&Math.abs(clipped.get(0).length-40)<.01&&clipped.get(0).boundary,"Clip to exact sidewalk box");
        Way side=testWay(12,"Side","secondary",true,va,vb);
        Way main=testWay(13,"Main","primary",true,vb,new V(401,new P(b.x,b.y+500)));
        V dest=main.v.get(1);Data turnData=new Data(List.of(side,main),List.of(ca,new Crossing(dest.id,dest.p,Map.of())),"");
        List<Gap> graph=calculateGraph(turnData,true);check(graph.size()==2&&graph.stream().allMatch(x->Math.abs(x.routeLength-800)<.01),"300 m side street + 500 m main street = 800 m");
        Data stopData=new Data(List.of(side,main),List.of(ca,new Crossing(vb.id,vb.p,Map.of()),new Crossing(dest.id,dest.p,Map.of())),"");
        graph=calculateGraph(stopData,true);check(graph.stream().noneMatch(x->x.routeLength>500.01),"Stop at first crossing, including at shared junction");
        Data noCross=new Data(List.of(side,main),List.of(),"");graph=calculateGraph(noCross,true);check(graph.stream().allMatch(x->Math.abs(x.routeLength-800)<.01&&!x.boundary),"No crossing: measure full reachable chain");
        ringRegression();carriagewayRegression();decompositionTest();PriorityAnalysis.regression();ApartmentDemand.regression();CrossingDemand.regression();
        System.out.println("КИЧҮ self-test passed");
    }
    public static void main(String[] args) throws Exception{
        if(args.length==1&&args[0].equals("--self-test")){selfTest();return;}
        if(args.length==2&&args[0].equals("--download")){download(Path.of(args[1]));return;}
        if(args.length<2)throw new IllegalArgumentException("Usage: --download extract.osm | extract.osm crossings.geojson [--archive|--test|--snapshot-time=...] [--priorities=priorities.geojson] [--budget=30]");
        boolean test=false,archive=false;String stamp=null,priorities=null,apartments=null,apartmentsRef="unspecified";int budget=200;boolean scenarios=false,crossingApartmentsOnly=false;Integer apartmentObjective=null;
        for(int i=2;i<args.length;i++){
            String arg=args[i];
            if(arg.equals("--test"))test=true;else if(arg.equals("--archive"))archive=true;
            else if(arg.startsWith("--snapshot-time="))stamp=arg.substring("--snapshot-time=".length());
            else if(arg.startsWith("--priorities="))priorities=arg.substring("--priorities=".length());
            else if(arg.equals("--priority-scenarios"))scenarios=true;
            else if(arg.equals("--crossing-apartments-only"))crossingApartmentsOnly=true;
            else if(arg.startsWith("--apartments="))apartments=arg.substring("--apartments=".length());
            else if(arg.startsWith("--apartment-source-ref="))apartmentsRef=arg.substring("--apartment-source-ref=".length());
            else if(arg.startsWith("--apartment-objective="))apartmentObjective=Integer.valueOf(arg.substring("--apartment-objective=".length()));
            else if(arg.startsWith("--budget="))budget=Integer.parseInt(arg.substring("--budget=".length()));
            else throw new IllegalArgumentException("Unknown option "+arg);
        }
        Data d=read(Path.of(args[0]));if(stamp!=null){if(!d.stamp.isBlank())throw new IOException("Input already has a snapshot timestamp");d=new Data(d.ways,d.crossings,stamp,d.entrances);}if(!test)validate(d,!archive);
        List<GEdge> edges=calculateEdges(d,true);List<Gap> gaps=edges.stream().map(e->e.g).toList();
        if(!test&&gaps.size()<100)throw new IOException("Insufficient result coverage");output(d,gaps,Path.of(args[1]));report(gaps);
        ApartmentDemand demand=null;
        if(apartments!=null){demand=ApartmentDemand.build(d,edges,Path.of(apartments),apartmentsRef);demand.write(Path.of(args[1]).resolveSibling("apartment-weights.geojson"));
            CrossingDemand.calculate(d,edges,demand,Path.of(args[1]).toAbsolutePath().getParent());}
        if(crossingApartmentsOnly){if(demand==null)throw new IllegalArgumentException("--crossing-apartments-only requires --apartments");return;}
        if(priorities!=null){
            Path dest=Path.of(priorities);
            PriorityAnalysis.run(d,edges,dest,budget,-1);
            if(scenarios)for(int i=0;i<PriorityAnalysis.LIMITS.length;i++){
                String name=dest.getFileName().toString().replaceFirst("\\.geojson$","");
                PriorityAnalysis.run(d,edges,dest.resolveSibling(name+"-"+PriorityAnalysis.LIMITS[i]+".geojson"),budget,i);
            }
        }
        if(demand!=null){
            Path dest=Path.of(args[1]).resolveSibling("priorities-apartments.geojson");
            if(apartmentObjective==null||apartmentObjective==0)PriorityAnalysis.run(d,edges,dest,budget,-1,demand);
            if(scenarios||apartmentObjective!=null&&apartmentObjective!=0)for(int i=0;i<PriorityAnalysis.LIMITS.length;i++){
                int limit=PriorityAnalysis.LIMITS[i];if(apartmentObjective!=null&&apartmentObjective!=limit)continue;
                PriorityAnalysis.run(d,edges,dest.resolveSibling("priorities-apartments-"+limit+".geojson"),budget,i,demand);
            }
        }
    }
    /** Counterfactual crossing priorities on exactly the current road graph. */
    static final class PriorityAnalysis {
        static final int[] LIMITS={150,200,250,300,400,500};
        static final double MIN_CUT=2, MAX_APPROACH=22, NEAR_JUNCTION=40, EXISTING=25, SERVED_JUNCTION=25, SEPARATION=30;
        // Endpoint look-back and ray tolerance are geometry-screening parameters,
        // not design standards or an assertion of feasibility.
        static final double LOOKBACK=5, MIN_TANGENT=2, MAX_RAY=25, MAX_SHIFT=8;
        static final String MODEL="crossing-priorities-v8";
        record Approach(double at,double lateral,long way,long node,P point,double rayMetres,double angle,String kind,JunctionHit junction){}
        record Arm(Way way,P from,P to){}
        record Junction(double at,long node,long way,String highway,P from,P to){}
        record JunctionHit(Junction junction,double distance){}
        record FootNeighbour(Way way,P point){}
        record Terminal(Way way,V vertex,P back,List<FootNeighbour> neighbours,boolean terminal){}
        static String levelVertex(Way w,V v){return w.layer()+"\u0000"+vertex(v);}
        static boolean streetArm(Way w){
            // A public street arm, not a driveway, parking aisle, track, link,
            // ramp, or a different-level geometric intersection.
            return w.publicMotorRoad()&&!w.grade()&&!w.gradeOnly()
                &&!w.klass().equals("service")&&!w.klass().endsWith("_link")
                &&!w.tag("service").matches("driveway|parking_aisle|alley|drive-through|emergency_access")
                &&!w.tag("junction").matches("roundabout|circular");
        }
        static boolean sameNamedStreet(Way a,Way b){
            return !a.name().isEmpty()&&a.name().equals(b.name())
                ||!a.tag("ref").isBlank()&&a.tag("ref").equals(b.tag("ref"));
        }
        static boolean footSegment(Way w){return w.foot()&&!w.grade()&&!w.explicit()&&!w.tag("crossing").equals("no");}
        static Map<String,List<Arm>> streetArms(Data d){
            Map<String,List<Arm>> map=new HashMap<>();
            for(Way w:d.ways)if(streetArm(w))for(int i=1;i<w.v.size();i++){
                V a=w.v.get(i-1),b=w.v.get(i);
                if(a.p.dist(b.p)<.01)continue;
                map.computeIfAbsent(levelVertex(w,a),k->new ArrayList<>()).add(new Arm(w,a.p,b.p));
                map.computeIfAbsent(levelVertex(w,b),k->new ArrayList<>()).add(new Arm(w,b.p,a.p));
            }
            return map;
        }
        static List<Junction> streetJunctions(Way road,Map<String,List<Arm>> arms){
            List<Junction> result=new ArrayList<>();
            for(int i=0;i<road.v.size();i++){
                V v=road.v.get(i);if(v.id==0)continue;
                for(Arm arm:arms.getOrDefault(levelVertex(road,v),List.of())){
                    if(arm.way.id==road.id||sameNamedStreet(road,arm.way))continue;
                    boolean transverse=false;
                    if(i>0)transverse|=sin(v.p,road.v.get(i-1).p,arm.from,arm.to)>=.5;
                    if(i+1<road.v.size())transverse|=sin(v.p,road.v.get(i+1).p,arm.from,arm.to)>=.5;
                    if(transverse)result.add(new Junction(road.cum[i],v.id,arm.way.id,arm.way.klass(),arm.from,arm.to));
                }
            }
            result.sort(Comparator.comparingDouble(Junction::at).thenComparingLong(Junction::node).thenComparingLong(Junction::way));
            return result;
        }
        static JunctionHit nearStreetJunction(List<Junction> list,double at){
            JunctionHit best=null;for(Junction j:list){double d=Math.abs(j.at-at);if(d<=NEAR_JUNCTION&&(best==null||d<best.distance))best=new JunctionHit(j,d);}
            return best;
        }
        static List<Terminal> pedestrianTerminals(Data d){
            // Network degree (including crossing lines), not "end of OSM way".
            // A nonterminal can qualify only as a real street-corner/branch:
            // its incoming sidewalk branch must align with the other street
            // and another mapped sidewalk must follow the target road.
            Map<String,Map<String,FootNeighbour>> neighbours=new HashMap<>();
            for(Way w:d.ways)if(w.foot()&&!w.grade())for(int i=1;i<w.v.size();i++){
                V a=w.v.get(i-1),b=w.v.get(i);if(a.p.dist(b.p)<.01)continue;
                String ka=levelVertex(w,a),kb=levelVertex(w,b);
                addNeighbour(neighbours,ka,kb,new FootNeighbour(w,b.p));
                addNeighbour(neighbours,kb,ka,new FootNeighbour(w,a.p));
            }
            List<Terminal> out=new ArrayList<>();
            for(Way w:d.ways)if(footSegment(w))for(int index=0;index<w.v.size();index++){
                V v=w.v.get(index);String key=levelVertex(w,v);
                if(v.id==0||nearBoundary(v.p))continue;
                List<FootNeighbour> adjacent=new ArrayList<>(neighbours.getOrDefault(key,Map.of()).values());
                if(adjacent.isEmpty())continue;
                boolean terminal=adjacent.size()==1;
                if(terminal&&index!=0&&index!=w.v.size()-1)continue;
                for(int step:new int[]{-1,1}){
                    if(index+step<0||index+step>=w.v.size())continue;
                    P back=v.p;double walked=0;
                    for(int i=index;i+step>=0&&i+step<w.v.size();i+=step){
                        P a=w.v.get(i).p,b=w.v.get(i+step).p;double len=a.dist(b);
                        if(walked+len>=LOOKBACK){back=a.at(b,(LOOKBACK-walked)/len);break;}
                        walked+=len;back=b;
                    }
                    if(v.p.dist(back)<MIN_TANGENT)continue;
                    out.add(new Terminal(w,v,back,adjacent,terminal));
                }
            }
            return out;
        }
        static void addNeighbour(Map<String,Map<String,FootNeighbour>> map,String a,String b,FootNeighbour n){
            Map<String,FootNeighbour> adjacent=map.computeIfAbsent(a,k->new HashMap<>());
            FootNeighbour old=adjacent.get(b);
            if(old==null||n.way.tag("footway").equals("sidewalk")&&!old.way.tag("footway").equals("sidewalk"))adjacent.put(b,n);
        }
        static JunctionHit supportingJunction(Terminal t,List<Junction> junctions,double at,P a,P b,double lateral){
            if(t.terminal)return nearStreetJunction(junctions,at);
            // Real corner rather than an ordinary bend: one branch heads away
            // from the other street toward this axis; a distinct tangent follows
            // a separately mapped sidewalk along the target axis. No continuing
            // transverse branch toward the road (which is not a crossing mouth).
            double dx=b.x-a.x,dy=b.y-a.y,len=Math.hypot(dx,dy);
            boolean parallelSidewalk=false;
            for(FootNeighbour n:t.neighbours){
                P p=t.vertex.p,q=n.point;double distance=p.dist(q);if(distance<.01)continue;
                double cross=(dx*(q.y-p.y)-dy*(q.x-p.x))/len/distance;
                if(n.way.tag("footway").equals("sidewalk")&&Math.abs(cross)<=.35)parallelSidewalk=true;
                if(Math.abs(cross)>.5&&cross*lateral<0)return null;
            }
            if(!parallelSidewalk)return null;
            JunctionHit best=null;
            for(Junction j:junctions){
                double d=Math.abs(j.at-at);if(d>NEAR_JUNCTION)continue;
                // Side-street arm must be on the same side as the approach,
                // close to its corner, and aligned with its incoming tangent.
                double sx=j.to.x-j.from.x,sy=j.to.y-j.from.y;
                double side=(dx*sy-dy*sx)/len;
                if(side*lateral<=0||project(t.vertex.p,j.from,j.to).distance>MAX_APPROACH)continue;
                if(sin(t.back,t.vertex.p,j.from,j.to)>.5)continue;
                if((t.vertex.p.x-t.back.x)*sx+(t.vertex.p.y-t.back.y)*sy>=0)continue;
                if(best==null||d<best.distance)best=new JunctionHit(j,d);
            }
            return best;
        }
        static Approach directedApproach(Terminal t,P a,P b,double off,List<Junction> junctions){
            P p=t.vertex.p,back=t.back;double dx=b.x-a.x,dy=b.y-a.y,len=Math.hypot(dx,dy);
            if(len<.001)return null;
            double longitudinal=((p.x-a.x)*dx+(p.y-a.y)*dy)/len;
            double lateral=(dx*(p.y-a.y)-dy*(p.x-a.x))/len;
            if(longitudinal<0||longitudinal>len||Math.abs(lateral)<1||Math.abs(lateral)>MAX_APPROACH)return null;
            double vx=p.x-back.x,vy=p.y-back.y,vl=Math.hypot(vx,vy);
            double across=(dx*vy-dy*vx)/len/vl;
            // Extend the incoming terminal tangent forward; it must move
            // toward the road, not away or simply along it.
            if(Math.abs(across)<.5||across*lateral>=0)return null;
            double ray=-lateral/across;
            if(ray>MAX_RAY)return null;
            double along=ray*(vx*dx+vy*dy)/vl/len,hit=longitudinal+along;
            if(Math.abs(along)>MAX_SHIFT||hit<0||hit>len)return null;
            JunctionHit j= supportingJunction(t,junctions,off+hit,a,b,lateral);if(j==null)return null;
            return new Approach(off+hit,lateral,t.way.id,t.vertex.id,p,ray,Math.toDegrees(Math.asin(Math.min(1,Math.abs(across)))),
                t.terminal?"terminal":t.neighbours.size()==2?"street_corner":"street_branch",j);
        }
        static final class Candidate {
            final GEdge base; final double at; final P p; final long left,right; final String evidence;
            int id,rank; double[] reduction,after,deficitReduction,splitLengths,pressureLengths,splitPenalty,adjustedGain;double beforeRouteLength,objectiveScore;
            String splitRoutes,status="pending";Trial finalTrial;double finalBefore;double[] physicalReduction,physicalAfter;double penaltyDensity=1;
            List<Long> approachNodes=List.of();List<String> approachKinds=List.of();double[] approachMetres=new double[0],approachAngles=new double[0];JunctionHit junction;
            Candidate geometry(JunctionHit j,List<Long> nodes,double[] metres,double[] angles,String... kinds){
                junction=j;approachNodes=nodes;approachKinds=List.of(kinds);approachMetres=metres;approachAngles=angles;return this;
            }
            Candidate(GEdge e,double at,long left,long right,String evidence){
                base=e;this.at=at;p=point(e.g.sourcePoints,at);this.left=left;this.right=right;this.evidence=evidence;
            }
        }
        record Metrics(double[] red,double[] deficit,double total){
            static Metrics of(List<GEdge> edges){return of(edges,null,null);}
            static Metrics of(List<GEdge> edges,Map<Integer,Gap> originals,ApartmentDemand demand){
                double[] red=new double[LIMITS.length],deficit=new double[LIMITS.length];double total=0;
                for(GEdge e:edges){double l=demand==null?e.g.length:demand.mass(originals==null?e.g.id:originals.get(e.g.id).id,e.g),r=e.best.length;total+=l;
                    for(int i=0;i<LIMITS.length;i++)if(r>LIMITS[i]){red[i]+=l;deficit[i]+=l*(1-LIMITS[i]/r);}
                }
                return new Metrics(red,deficit,total);
            }
        }
        record Simulation(List<GEdge> edges,Map<Integer,Gap> originals,Metrics metrics,Metrics physical){}
        static final class State {
            final List<GEdge> base; final List<Candidate> candidates=new ArrayList<>(),selected=new ArrayList<>(); final ApartmentDemand demand;
            Simulation current; final Map<Candidate,Trial> cache=new IdentityHashMap<>();
            State(List<GEdge> edges){this(edges,null);}
            State(List<GEdge> edges,ApartmentDemand demand){
                base=edges;this.demand=demand;Map<Integer,Gap> original=new HashMap<>();for(GEdge e:edges)original.put(e.g.id,e.g);
                Metrics physical=Metrics.of(edges);current=new Simulation(edges,original,demand==null?physical:Metrics.of(edges,original,demand),physical);
            }
        }
        record Trial(Candidate candidate,Simulation sim,double[] gain,double[] severity,double[] sides,double[] pressure,double before,double[] penalty,double[] adjusted,double score,double severityScore,double[] physicalGain,double penaltyDensity){}
        record Bound(State state,Candidate candidate,double red,double severity){}
        static double sum(double[] a){return Arrays.stream(a).sum();}
        static double[] diff(double[] a,double[] b){double[] d=new double[a.length];for(int i=0;i<d.length;i++)d[i]=a[i]-b[i];return d;}
        static double[] plus(double[] a,double[] b){double[] d=a.clone();for(int i=0;i<d.length;i++)d[i]+=b[i];return d;}
        static String arr(double[] a){return "["+String.join(",",Arrays.stream(a).mapToObj(CrossingGaps::fmt).toList())+"]";}
        static boolean nearExisting(GEdge e,double at){
            Gap g=e.g;for(Event ev:g.sourceRoad.events)if(Math.abs(at-ev.at)<EXISTING)return true;
            return e.a.crossing()&&at-g.sourceFrom<EXISTING||e.b.crossing()&&g.sourceTo-at<EXISTING;
        }
        record AxisVisit(GNode node,double metres){}
        // Check the same connected road across OSM way boundaries, not merely
        // events stored on the candidate's source way. Do not follow side streets.
        static double crossingDistanceAlongAxis(Way axis,List<AxisVisit> starts,double radius,String ignoreKey){
            PriorityQueue<AxisVisit> queue=new PriorityQueue<>(Comparator.comparingDouble(AxisVisit::metres));
            Set<GNode> visited=Collections.newSetFromMap(new IdentityHashMap<>());
            queue.addAll(starts);
            while(!queue.isEmpty()){
                AxisVisit visit=queue.remove();GNode node=visit.node;
                if(visit.metres>=radius)break;
                if(!visited.add(node))continue;
                if(node.crossing()&&!node.key.equals(ignoreKey))return visit.metres;
                if(node.terminal())continue;
                for(GEdge other:node.edges){
                    Way w=other.g.sourceRoad.w;
                    if(w!=axis&&(!sameNamedStreet(axis,w)||!sameLevel(axis,w)))continue;
                    queue.add(new AxisVisit(other.other(node),visit.metres+other.g.length));
                }
            }
            return Double.POSITIVE_INFINITY;
        }
        static boolean crossingAlongAxis(GEdge edge,double at,double radius){
            return crossingDistanceAlongAxis(edge.g.sourceRoad.w,List.of(new AxisVisit(edge.a,at-edge.g.sourceFrom),new AxisVisit(edge.b,edge.g.sourceTo-at)),radius,"")<radius;
        }
        static boolean allowed(GEdge e,double at){
            Gap g=e.g;return at-g.sourceFrom>=MIN_CUT&&g.sourceTo-at>=MIN_CUT&&!nearExisting(e,at)
                &&!crossingAlongAxis(e,at,EXISTING)&&!nearBoundary(point(g.sourcePoints,at));
        }
        static boolean servedJunction(Approach approach,List<GEdge> roadEdges){
            double at=approach.junction.junction.at;
            for(GEdge edge:roadEdges)if(at>=edge.g.sourceFrom-.001&&at<=edge.g.sourceTo+.001
                &&crossingAlongAxis(edge,Math.max(edge.g.sourceFrom,Math.min(edge.g.sourceTo,at)),SERVED_JUNCTION))return true;
            return false;
        }
        static boolean singleAxis(Way road,P a,P b,P center,Grid<Seg> roads){
            // Do not estimate a full-width crossing on just one carriageway of a divided road.
            for(Seg s:roads.query(center,center,35)){
                if(s.w.id==road.id||s.w.accessOnlyService()||s.w.explicitSharedService()||s.w.serviceExclusion!=null||!sameLevel(road,s.w)||!s.w.one()||!road.one())continue;
                if(sin(a,b,s.a,s.b)>.35)continue;
                Projection q=project(center,s.a,s.b);
                if(q.distance>=4&&q.distance<=35&&q.t>0.02&&q.t<.98)return false;
            }
            return true;
        }
        static int approachRank(Candidate c){return (int)c.approachKinds.stream().filter(k->!k.equals("terminal")&&!k.equals("shared_node")).count();}
        static int evidenceRank(String e){return switch(e){case "unmarked_path"->0;case "paired_approaches"->1;default->2;};}
        // A transverse pedestrian path can be digitised as two segments meeting
        // exactly on the road axis. Test the connected pedestrian topology at
        // that vertex rather than asking either segment alone to span both sides.
        static double lateral(P a,P b,P p){
            return ((b.x-a.x)*(p.y-a.y)-(b.y-a.y)*(p.x-a.x))/a.dist(b);
        }
        static List<Candidate> vertexCrossings(GEdge e,double at,P a,P b,Seg f,
                                               Map<String,List<Seg>> pedestrianAt){
            List<Candidate> result=new ArrayList<>();
            P center=point(e.g.sourcePoints,at);
            for(int index:new int[]{f.i-1,f.i}){
                V vertex=f.w.v.get(index);
                if(vertex.id==0||vertex.p.dist(center)>.03)continue;
                P far=f.w.v.get(index==f.i?f.i-1:f.i).p;
                double side=lateral(a,b,far);
                if(Math.abs(side)<.5)continue;
                for(Seg other:pedestrianAt.getOrDefault(levelVertex(f.w,vertex),List.of())){
                    if(other==f||!sameLevel(e.g.sourceRoad.w,other.w))continue;
                    P opposite=other.a.dist(vertex.p)<.03?other.b:other.a;
                    double oppositeSide=lateral(a,b,opposite),angle=sin(a,b,vertex.p,opposite);
                    if(side*oppositeSide>=0||Math.abs(oppositeSide)<.5||angle<.5)continue;
                    result.add(new Candidate(e,at,f.w.id,other.w.id,"unmarked_path").geometry(null,List.of(vertex.id),
                        new double[]{Math.abs(side),Math.abs(oppositeSide)},
                        new double[]{Math.toDegrees(Math.asin(Math.min(1,sin(a,b,vertex.p,far)))),Math.toDegrees(Math.asin(Math.min(1,angle)))},
                        "shared_node"));
                }
            }
            return result;
        }
        static List<Candidate> find(Data d,List<GEdge> edges){
            Grid<Seg> feet=new Grid<>(),roads=new Grid<>();Grid<Terminal> ends=new Grid<>();
            Map<String,List<Arm>> arms=streetArms(d);Map<Way,List<Junction>> junctions=new IdentityHashMap<>();
            Map<String,List<Seg>> pedestrianAt=new HashMap<>();
            for(Terminal end:pedestrianTerminals(d))ends.add(end,end.vertex.p,end.vertex.p);
            for(Way w:d.ways)for(int i=1;i<w.v.size();i++){
                P a=w.v.get(i-1).p,b=w.v.get(i).p;
                if(footSegment(w)){
                    Seg f=new Seg(w,a,b,i);feet.add(f,a,b);
                    pedestrianAt.computeIfAbsent(levelVertex(w,w.v.get(i-1)),k->new ArrayList<>()).add(f);
                    pedestrianAt.computeIfAbsent(levelVertex(w,w.v.get(i)),k->new ArrayList<>()).add(f);
                }
                if(w.publicMotorRoad())roads.add(new Seg(w,a,b,i),a,b);
            }
            List<Candidate> out=new ArrayList<>();
            Map<Way,List<GEdge>> byRoad=new IdentityHashMap<>();
            for(GEdge e:edges)byRoad.computeIfAbsent(e.g.sourceRoad.w,k->new ArrayList<>()).add(e);
            for(GEdge e:edges){
                Gap g=e.g;Way w=g.sourceRoad.w;
                if(g.gradeOnly||g.roundabout||w.grade()||w.tag("expressway").equals("yes")||w.klass().endsWith("_link")||!g.oppositeEdges.isEmpty()||g.length<2*MIN_CUT||
                    w.tag("maxspeed").matches("[89][0-9]|[1-9][0-9][0-9]"))continue;
                // Do not change a ring guard's local shortest links.
                if(e.a.edges.stream().anyMatch(x->x.g.roundabout)&&e.b.edges.stream().anyMatch(x->x.g.roundabout))continue;
                List<Candidate> local=new ArrayList<>();List<Approach> approaches=new ArrayList<>();
                List<Junction> roadJunctions=junctions.computeIfAbsent(w,k->streetJunctions(w,arms));
                double off=g.sourceFrom;
                for(int i=1;i<g.line.size();i++){
                    P a=g.line.get(i-1),b=g.line.get(i);double len=a.dist(b);
                    if(len<.001)continue;
                    for(Seg f:feet.query(a,b,MAX_APPROACH)){
                        if(!sameLevel(w,f.w)||sin(a,b,f.a,f.b)<.5)continue;
                        double t=intersect(a,b,f.a,f.b);
                        if(!Double.isNaN(t)){
                            double at=off+t*len;
                            // Demand line really extends to both sides of the axis, or
                            // it will be handled as paired approaches below.
                            double lat1=((b.x-a.x)*(f.a.y-a.y)-(b.y-a.y)*(f.a.x-a.x))/len;
                            double lat2=((b.x-a.x)*(f.b.y-a.y)-(b.y-a.y)*(f.b.x-a.x))/len;
                            if(allowed(e,at)&&singleAxis(w,a,b,point(g.sourcePoints,at),roads)){
                                if(lat1*lat2<0&&Math.min(Math.abs(lat1),Math.abs(lat2))>=.5)
                                    local.add(new Candidate(e,at,f.w.id,f.w.id,"unmarked_path").geometry(null,List.of(),
                                        new double[]{Math.abs(lat1),Math.abs(lat2)},new double[]{Math.toDegrees(Math.asin(Math.min(1,sin(a,b,f.a,f.b))))}));
                                else if(Math.min(Math.abs(lat1),Math.abs(lat2))<=.03)
                                    local.addAll(vertexCrossings(e,at,a,b,f,pedestrianAt));
                            }
                        }
                    }
                    for(Terminal terminal:ends.query(a,b,MAX_APPROACH)){
                        if(!sameLevel(w,terminal.way))continue;
                        Approach approach=directedApproach(terminal,a,b,off,roadJunctions);
                        if(approach!=null)approaches.add(approach);
                    }
                    off+=len;
                }
                approaches.sort(Comparator.comparingDouble(Approach::at).thenComparingLong(Approach::way).thenComparingLong(Approach::node));
                for(int i=0;i<approaches.size();i++)for(int j=i+1;j<approaches.size();j++){
                    Approach a=approaches.get(i),b=approaches.get(j);if(b.at-a.at>12)break;
                    if(a.lateral*b.lateral>=0||a.node==b.node||a.junction.junction.node!=b.junction.junction.node)continue;
                    double at=(a.at+b.at)/2;
                    JunctionHit jh=new JunctionHit(a.junction.junction,Math.abs(a.junction.junction.at-at));if(!allowed(e,at)||jh.distance>NEAR_JUNCTION)continue;
                    P p=point(g.sourcePoints,at),u=point(g.sourcePoints,Math.max(g.sourceFrom,at-2)),v=point(g.sourcePoints,Math.min(g.sourceTo,at+2));
                    if(!singleAxis(w,u,v,p,roads))continue;
                    local.add(new Candidate(e,at,a.way,b.way,"paired_approaches").geometry(jh,List.of(a.node,b.node),
                        new double[]{a.rayMetres,b.rayMetres},new double[]{a.angle,b.angle},a.kind,b.kind));
                }
                // A mapped perpendicular approach can also face an existing
                // longitudinal sidewalk. Require actual sidewalk geometry on the
                // opposite side, not a bare highway tag or a guessed driveway.
                for(Approach a:approaches){
                    double at=a.at;JunctionHit jh=a.junction;if(!allowed(e,at))continue;
                    // A branch joining a longitudinal sidewalk is weak evidence:
                    // do not invent a second crossing at an already served junction.
                    // Explicit transverse desire lines and two facing approaches
                    // are screened separately rather than discarded by this rule.
                    if(!a.kind.equals("terminal")&&servedJunction(a,byRoad.get(w)))continue;
                    P p=point(g.sourcePoints,at),u=point(g.sourcePoints,Math.max(g.sourceFrom,at-2)),v=point(g.sourcePoints,Math.min(g.sourceTo,at+2));
                    double len=u.dist(v);if(len<.1||!singleAxis(w,u,v,p,roads))continue;
                    for(Seg f:feet.query(p,p,MAX_APPROACH)){
                        if(f.w.id==a.way||!sameLevel(w,f.w)||!f.w.tag("footway").equals("sidewalk")||sin(u,v,f.a,f.b)>.5)continue;
                        Projection pr=project(p,f.a,f.b);if(pr.distance<1||pr.distance>MAX_APPROACH)continue;
                        P q=f.a.at(f.b,pr.t);
                        double side=((v.x-u.x)*(q.y-p.y)-(v.y-u.y)*(q.x-p.x))/len;
                        double along=((v.x-u.x)*(q.x-p.x)+(v.y-u.y)*(q.y-p.y))/len;
                        if(side*a.lateral>=0||Math.abs(along)>8)continue;
                        local.add(new Candidate(e,at,a.way,f.w.id,"approach_to_sidewalk").geometry(jh,List.of(a.node),
                            new double[]{a.rayMetres,pr.distance},new double[]{a.angle},a.kind));
                    }
                }
                // Prefer explicit geometric desire lines; deterministic spatial thinning.
                local.sort(Comparator.comparingInt((Candidate c)->evidenceRank(c.evidence)).thenComparingInt(PriorityAnalysis::approachRank).thenComparingDouble(c->c.at).thenComparingDouble(c->Arrays.stream(c.approachMetres).sum())
                    .thenComparingLong(c->c.left).thenComparingLong(c->c.right).thenComparing(c->c.approachNodes.toString())
                    .thenComparing(c->Arrays.toString(c.approachMetres)).thenComparing(c->Arrays.toString(c.approachAngles)));
                List<Candidate> kept=new ArrayList<>();
                for(Candidate c:local)if(kept.stream().noneMatch(x->Math.abs(x.at-c.at)<SEPARATION))kept.add(c);
                out.addAll(kept);
            }
            // Nearby approaches on consecutive mapped road ways can describe the same crossing.
            out.sort(Comparator.comparingInt((Candidate c)->evidenceRank(c.evidence)).thenComparingInt(PriorityAnalysis::approachRank).thenComparingInt(c->c.base.g.id).thenComparingDouble(c->c.at));
            Grid<Candidate> retained=new Grid<>();List<Candidate> result=new ArrayList<>();
            for(Candidate c:out){
                if(retained.query(c.p,c.p,20).stream().anyMatch(x->x.base.g.chainKey.equals(c.base.g.chainKey)&&x.p.dist(c.p)<20))continue;
                retained.add(c,c.p,c.p);c.id=result.size()+1;result.add(c);
            }
            return result;
        }
        static GNode cloneNode(GNode n,Map<GNode,GNode> nodes){
            return nodes.computeIfAbsent(n,x->{GNode v=new GNode(nodes.size(),x.key,x.p);v.kind=x.kind;v.osmCrossingId=x.osmCrossingId;return v;});
        }
        static Simulation simulate(State s,Candidate added){
            Map<Integer,List<Candidate>> cuts=new HashMap<>();
            for(Candidate c:s.selected)cuts.computeIfAbsent(c.base.g.id,k->new ArrayList<>()).add(c);
            cuts.computeIfAbsent(added.base.g.id,k->new ArrayList<>()).add(added);
            List<GEdge> edges=new ArrayList<>();Map<GNode,GNode> nodes=new IdentityHashMap<>();Map<Integer,Gap> originals=new HashMap<>();
            for(GEdge e:s.base){
                Gap g=e.g;GNode start=cloneNode(e.a,nodes);double from=g.sourceFrom;
                List<Candidate> at=cuts.getOrDefault(g.id,List.of()).stream().sorted(Comparator.comparingDouble(c->c.at)).toList();
                for(int i=0;i<=at.size();i++){
                    Candidate c=i<at.size()?at.get(i):null;double to=c==null?g.sourceTo:c.at;
                    GNode end=c==null?cloneNode(e.b,nodes):new GNode(-1,"proposal:"+c.id,c.p);
                    if(c!=null)end.kind="node";
                    Gap h=edgeGap(g.sourceRoad,from,to,g.sourcePoints);h.id=edges.size()+1;h.component=g.component;
                    originals.put(h.id,g);edges.add(new GEdge(start,end,h));
                    if(c!=null){start=new GNode(-1,"proposal:"+c.id,c.p);start.kind="node";from=to;}
                }
            }
            for(Component cc:components(edges)){
                boolean cyclic=cc.edges.size()>=cc.nodes.size();CarriagewayGuard guard=new CarriagewayGuard(cc,originals);
                if(cyclic&&cc.edges.size()>50)new ExactSolver(cc,guard).solve();
                else{
                    Search search=new Search(cyclic,cc,guard);
                    List<GNode> starts=cc.nodes.stream().filter(GNode::terminal).toList();if(starts.isEmpty())starts=cc.nodes;
                    for(GNode n:starts)search.start(n);
                    for(GEdge e:cc.edges)if(e.best==null){search.start(e.a);search.start(e.b);}
                }
                for(GEdge e:cc.edges)if(e.best==null)throw new IllegalStateException("Uncovered proposal edge");
            }
            Metrics physical=Metrics.of(edges),m=s.demand==null?physical:Metrics.of(edges,originals,s.demand);
            if(Math.abs(physical.total-s.current.physical.total)>.001)throw new IllegalStateException("Proposal changed network length!");
            if(Math.abs(m.total-s.current.metrics.total)>.001)throw new IllegalStateException("Proposal changed apartment mass!");
            return new Simulation(edges,originals,m,physical);
        }
        static double splitPenalty(double left,double right,double target){
            double dl=Math.max(0,target-left),dr=Math.max(0,target-right);
            // Units are equivalent metres. Coefficient 2 makes a balanced cut
            // of an interval just above T marginally worthwhile, while a tiny
            // sliver next to an existing crossing carries a substantial cost.
            return 2*(dl*dl+dr*dr)/target;
        }
        static GEdge currentEdge(State s,Candidate c){
            return s.current.edges.stream().filter(e->s.current.originals.get(e.g.id).id==c.base.g.id&&c.at>e.g.sourceFrom&&c.at<e.g.sourceTo).findFirst().orElseThrow();
        }
        static Trial trial(State s,Candidate c,int objective){
            Simulation sim=simulate(s,c);double[] gain=diff(s.current.metrics.red,sim.metrics.red),severity=diff(s.current.metrics.deficit,sim.metrics.deficit);
            GEdge beforeEdge=currentEdge(s,c);double before=beforeEdge.best.length;
            double[] physicalGain=diff(s.current.physical.red,sim.physical.red);
            double density=1;
            if(s.demand!=null){
                Set<Integer> witness=new HashSet<>();for(int id:beforeEdge.best.edges)witness.add(id);
                double localMass=0;for(GEdge e:s.current.edges)if(witness.contains(e.g.id))localMass+=s.demand.mass(s.current.originals.get(e.g.id).id,e.g);
                density=localMass>0?localMass/before:s.demand.baselineDensity();
            }
            double[] sides={-1,-1},pressure={-1,-1};String key="proposal:"+c.id;
            for(GEdge edge:sim.edges){
                int i=edge.b.key.equals(key)?0:edge.a.key.equals(key)?1:-1;
                if(i<0)continue;
                sides[i]=edge.best.length;
                // A long witness can turn at a junction even when the next
                // crossing straight along this street is very close. Cap each
                // pressure length by that actual same-axis crossing distance.
                GNode away=i==0?edge.a:edge.b;
                double axisDistance=crossingDistanceAlongAxis(edge.g.sourceRoad.w,List.of(new AxisVisit(away,edge.g.length)),LIMITS[LIMITS.length-1],key);
                pressure[i]=Math.min(sides[i],axisDistance);
            }
            if(sides[0]<=0||sides[1]<=0)throw new IllegalStateException("Missing crossing split side");
            double[] penalty=new double[LIMITS.length],adjusted=new double[LIMITS.length];
            for(int i=0;i<LIMITS.length;i++){
                int target=LIMITS[i];
                // Do not reward or penalise a cut for scenarios where the
                // affected edge was already compliant before this step.
                if(before>target){penalty[i]=splitPenalty(pressure[0],pressure[1],target)*density;adjusted[i]=gain[i]-penalty[i];}
            }
            return new Trial(c,sim,gain,severity,sides,pressure,before,penalty,adjusted,objective<0?sum(adjusted):adjusted[objective],objective<0?sum(severity):severity[objective],physicalGain,density);
        }
        static String redMask(double length){
            return "["+String.join(",",Arrays.stream(LIMITS).mapToObj(t->Boolean.toString(length>t)).toList())+"]";
        }
        // Record the real counterfactual witnesses from the two new terminal
        // ports, not a straight line or a client-side interpolation of the old
        // witness. Each physical piece also has its own maximum witness and
        // binary status, which can differ where alternate routes overlap.
        static String splitRoutes(Simulation sim,Candidate c){
            Map<Integer,GEdge> byId=new HashMap<>();GEdge[] ports=new GEdge[2];
            String key="proposal:"+c.id;
            for(GEdge e:sim.edges){
                byId.put(e.g.id,e);
                if(e.b.key.equals(key))ports[0]=e;
                if(e.a.key.equals(key))ports[1]=e;
            }
            StringJoiner sides=new StringJoiner(",","[","]");
            for(GEdge port:ports){
                if(port==null)throw new IllegalStateException("Missing split route");
                Route r=port.best;
                StringJoiner segments=new StringJoiner(",","[","]");
                for(int id:r.edges){
                    GEdge e=byId.get(id);
                    if(e==null)throw new IllegalStateException("Missing witness geometry");
                    String coordinates="["+String.join(",",e.g.line.stream().map(CrossingGaps::coord).toList())+"]";
                    segments.add("{\"simulationEdgeId\":"+id+",\"originalEdgeId\":"+sim.originals.get(id).id+
                        ",\"length\":"+fmt(e.g.length)+",\"routeLength\":"+fmt(e.best.length)+
                        ",\"redAt\":"+redMask(e.best.length)+",\"adjacent\":"+(e==port)+",\"coordinates\":"+coordinates+"}");
                }
                sides.add("{\"length\":"+fmt(r.length)+",\"redAt\":"+redMask(r.length)+",\"begin\":"+q(r.begin)+",\"end\":"+q(r.end)+",\"segments\":"+segments+"}");
            }
            return sides.toString();
        }
        // Optimistic improvement bound: an edge with an intact maximum witness
        // cannot become green merely because another part of the graph was cut.
        static List<Bound> bounds(State s,int objective){
            Map<Integer,double[]> weights=new HashMap<>();
            Map<Integer,BitSet[]> covering=new HashMap<>();
            Set<Route> routes=Collections.newSetFromMap(new IdentityHashMap<>());
            for(GEdge e:s.current.edges)routes.add(e.best);
            // Intersect ALL stored witnesses exceeding each threshold. A candidate
            // cannot turn an edge green if even one such witness survives.
            for(Route r:routes){
                BitSet path=new BitSet();for(int id:r.edges)path.set(id);
                for(int id:r.edges){
                    BitSet[] hit=covering.computeIfAbsent(id,k->new BitSet[LIMITS.length]);
                    for(int i=0;i<LIMITS.length;i++)if(r.length>LIMITS[i]){
                        if(hit[i]==null)hit[i]=(BitSet)path.clone();else hit[i].and(path);
                    }
                }
            }
            for(GEdge e:s.current.edges){
                double sev=0;for(int i=0;i<LIMITS.length;i++)if((objective<0||i==objective)&&e.best.length>LIMITS[i])sev+=e.g.length*(1-LIMITS[i]/e.best.length);
                if(sev>0)for(int id:e.best.edges)weights.computeIfAbsent(id,k->new double[2])[1]+=sev;
                BitSet[] hit=covering.get(e.g.id);
                if(hit==null)continue;
                for(int i=0;i<LIMITS.length;i++)if((objective<0||i==objective)&&hit[i]!=null&&e.best.length>LIMITS[i]){
                    for(int id=hit[i].nextSetBit(0);id>=0;id=hit[i].nextSetBit(id+1))
                        weights.computeIfAbsent(id,k->new double[2])[0]+=e.g.length;
                }
            }
            List<Bound> result=new ArrayList<>();
            Map<Integer,List<GEdge>> byOriginal=new HashMap<>();for(GEdge e:s.current.edges)byOriginal.computeIfAbsent(s.current.originals.get(e.g.id).id,k->new ArrayList<>()).add(e);
            for(Candidate c:s.candidates)if(c.rank==0){
                for(GEdge e:byOriginal.get(c.base.g.id))if(c.at>e.g.sourceFrom&&c.at<e.g.sourceTo){
                    if(objective>=0&&e.best.length<=LIMITS[objective])break;
                    double[] w=weights.getOrDefault(e.g.id,new double[2]);result.add(new Bound(s,c,w[0],w[1]));break;
                }
            }
            return result;
        }
        static void regression(){
            P a=new P(5000,5000),b=new P(6000,5000);
            V va=new V(801,a),vb=new V(802,b);
            Way road=testWay(800,"Priority regression","secondary",true,va,vb);
            Way desire=testWay(803,"","footway",false,new V(804,new P(5500,4990)),new V(805,new P(5500,5010)));
            Data d=new Data(List.of(road,desire),List.of(new Crossing(va.id,va.p,Map.of()),new Crossing(vb.id,vb.p,Map.of())),"");
            List<GEdge> edges=calculateEdges(d,true);List<Candidate> cs=find(d,edges);
            check(cs.size()==1,"Detect single unmarked approach crossing");
            // A real transverse footway may share an ordinary road node,
            // either within one way or at the boundary of two pedestrian ways.
            V onAxis=new V(806,new P(5500,5000));
            Way nodeRoad=testWay(807,"Node axis","secondary",true,va,onAxis,vb);
            Way leftPath=testWay(808,"","footway",false,desire.v.get(0),onAxis);
            Way rightPath=testWay(809,"","footway",false,onAxis,desire.v.get(1));
            Way through=testWay(852,"","footway",false,desire.v.get(0),onAxis,desire.v.get(1));
            for(List<Way> crossingWays:List.of(List.of(nodeRoad,through),List.of(nodeRoad,leftPath,rightPath))){
                Data nodeData=new Data(crossingWays,d.crossings,"");
                List<Candidate> proposed=find(nodeData,calculateEdges(nodeData,true));
                check(proposed.size()==1&&proposed.get(0).approachNodes.equals(List.of(onAxis.id))
                    &&proposed.get(0).approachKinds.equals(List.of("shared_node")),"Transverse footway connected at axis node qualifies");
            }
            Data onlyTouches=new Data(List.of(nodeRoad,leftPath),d.crossings,"");
            check(find(onlyTouches,calculateEdges(onlyTouches,true)).isEmpty(),"Touching axis without a transverse continuation is not a candidate");
            Way sameSide=testWay(853,"","footway",false,onAxis,new V(854,new P(5503,4990)));
            Data vBend=new Data(List.of(nodeRoad,leftPath,sameSide),d.crossings,"");
            check(find(vBend,calculateEdges(vBend,true)).isEmpty(),"Two branches on the same side do not cross");
            List<Crossing> already=new ArrayList<>(d.crossings);already.add(new Crossing(onAxis.id,onAxis.p,Map.of()));
            Data existingNode=new Data(List.of(nodeRoad,through),already,"");
            check(find(existingNode,calculateEdges(existingNode,true)).isEmpty(),"Existing tagged crossing at shared node is not proposed again");
            rightPath.tags.put("layer","1");
            Data otherLevel=new Data(List.of(nodeRoad,leftPath,rightPath),d.crossings,"");
            check(find(otherLevel,calculateEdges(otherLevel,true)).isEmpty(),"Different-level continuation does not cross at shared node");
            State s=new State(edges);s.candidates.addAll(cs);Trial t=trial(s,cs.get(0),-1);
            check(Math.abs(t.sim.metrics.total-1000)<.001,"Preserve physical length after candidate cut");
            check(Math.abs(t.gain[5]-1000)<.001&&Math.abs(t.gain[4])<.001,"1000m interval split into two 500m intervals");
            Bound bound=bounds(s,-1).get(0);check(bound.red+1e-6>=t.score,"Witness red bound dominates simulated gain");
            check(Math.abs(t.sim.metrics.deficit[5])<.001,"500m severity after split");
            check(Math.abs(t.sides[0]-500)<.001&&Math.abs(t.sides[1]-500)<.001&&t.penalty[5]==0,"Balanced target-sized split has no penalty");
            String preview=splitRoutes(t.sim,cs.get(0));
            check(preview.contains("\"adjacent\":true")&&preview.contains("\"redAt\":[true,true,true,true,true,false]"),"Split preview records true counterfactual geometry and threshold statuses");
            check(splitPenalty(30,230,250)>splitPenalty(130,130,250),"Two-sided pressure favours balanced cuts of the same interval");
            check(30-splitPenalty(30,600,400)<0,"Tiny slice rejected even if its own red length disappears");
            check(401-splitPenalty(200.5,200.5,400)>0,"Balanced split just over target remains worthwhile");
            check(splitPenalty(400,800,400)==0,"Long intervals remain available for later cuts");
            GNode cutNode=new GNode(901,"proposal:901",new P(5000,5000));cutNode.kind="node";
            GNode ordinary=new GNode(902,"ordinary",new P(5010,5000));
            Gap dummy=new Gap();dummy.length=10;dummy.sourceRoad=edges.get(0).g.sourceRoad;
            new GEdge(cutNode,ordinary,dummy);
            check(Double.isInfinite(crossingDistanceAlongAxis(dummy.sourceRoad.w,List.of(new AxisVisit(ordinary,10)),500,cutNode.key)),"Pressure search must not return to the very crossing being proposed");

            // Genuine terminal approaches at a shared public-street node.
            V ja=new V(810,new P(5500,5000));
            Way axis=testWay(811,"Axis","secondary",true,va,ja,vb);
            Way street=testWay(812,"Side street","residential",false,ja,new V(813,new P(5500,5100)));
            Way driveway=testWay(814,"","service",false,ja,new V(815,new P(5500,5100)));
            Way approach=testWay(816,"","footway",false,new V(817,new P(5485,4960)),new V(818,new P(5485,4988)));
            Way across=testWay(819,"","footway",false,new V(820,new P(5450,5012)),new V(821,new P(5520,5012)));
            across.tags.put("footway","sidewalk");
            List<Crossing> termini=List.of(new Crossing(va.id,va.p,Map.of()),new Crossing(vb.id,vb.p,Map.of()));
            Data positive=new Data(List.of(axis,street,approach,across),termini,"");
            List<Candidate> valid=find(positive,calculateEdges(positive,true));
            check(valid.size()==1&&valid.get(0).evidence.equals("approach_to_sidewalk")&&valid.get(0).approachNodes.equals(List.of(818L))&&valid.get(0).junction.junction.node==810,
                "A real curb-facing terminal and a public street junction qualify");
            Data serviceOnly=new Data(List.of(axis,driveway,approach,across),termini,"");
            check(find(serviceOnly,calculateEdges(serviceOnly,true)).isEmpty(),"Driveway alone cannot justify a candidate");
            Way bend=testWay(822,"","footway",false,new V(823,new P(5485,4960)),new V(824,new P(5485,4988)),new V(825,new P(5530,4988)));
            Data bendOnly=new Data(List.of(axis,street,bend,across),termini,"");
            check(find(bendOnly,calculateEdges(bendOnly,true)).isEmpty(),"Interior sidewalk bend is not an approach");
            Way split=testWay(826,"","footway",false,approach.v.get(1),new V(827,new P(5530,4988)));
            Data splitOnly=new Data(List.of(axis,street,approach,split,across),termini,"");
            check(find(splitOnly,calculateEdges(splitOnly,true)).isEmpty(),"OSM way split does not create a pedestrian-network terminal");
            Way wrong=testWay(828,"","footway",false,new V(829,new P(5485,4995)),new V(830,new P(5485,4988)));
            // Continue the near-road end along a sidewalk, so the only free end points away.
            Way parallel=testWay(831,"","footway",false,wrong.v.get(0),new V(832,new P(5450,4995)));
            Data backwards=new Data(List.of(axis,street,wrong,parallel,across),termini,"");
            check(find(backwards,calculateEdges(backwards,true)).isEmpty(),"An endpoint pointing away from the road is rejected");
            Way other=testWay(833,"","footway",false,new V(834,new P(5487,5040)),new V(835,new P(5487,5012)));
            Data paired=new Data(List.of(axis,street,approach,other),termini,"");
            List<Candidate> pair=find(paired,calculateEdges(paired,true));
            check(pair.size()==1&&pair.get(0).evidence.equals("paired_approaches")&&pair.get(0).approachNodes.size()==2,
                "Two opposing terminal rays remain valid");
            Way gradeStreet=testWay(836,"Different level","residential",false,ja,new V(837,new P(5500,5100)));
            gradeStreet.tags.put("layer","1");
            Data gradeJunction=new Data(List.of(axis,gradeStreet,approach,across),termini,"");
            check(find(gradeJunction,calculateEdges(gradeJunction,true)).isEmpty(),"Different-level intersection does not justify a candidate");
            Way skew=testWay(838,"","footway",false,new V(839,new P(5472,4975)),new V(840,new P(5485,4985)));
            Data oblique=new Data(List.of(axis,street,skew,across),termini,"");
            check(find(oblique,calculateEdges(oblique,true)).isEmpty(),"Ray displaced far from its perpendicular road projection is rejected");
            Way south=testWay(841,"South street","residential",false,ja,new V(842,new P(5500,4900)));
            Way corner=testWay(843,"","footway",false,new V(844,new P(5490,4960)),new V(845,new P(5490,4988)),new V(846,new P(5440,4988)));
            corner.tags.put("footway","sidewalk");
            Data cornerData=new Data(List.of(axis,south,corner,across),termini,"");
            List<Candidate> corners=find(cornerData,calculateEdges(cornerData,true));
            check(corners.size()==1&&corners.get(0).approachKinds.equals(List.of("street_corner")),"A corner aligned with a real same-side street and a longitudinal sidewalk remains eligible");
            // Same junction, crossing on the other flank: the candidate is
            // 32 m away (outside EXISTING), but the intersection is already served.
            V existing=new V(847,new P(5522,5000));
            Way axisSplitA=testWay(848,"Axis","secondary",true,va,ja);
            Way axisSplitB=testWay(849,"Axis","secondary",true,ja,existing,vb);
            List<Crossing> served=List.of(new Crossing(va.id,va.p,Map.of()),new Crossing(vb.id,vb.p,Map.of()),new Crossing(existing.id,existing.p,Map.of()));
            Data servedCorner=new Data(List.of(axisSplitA,axisSplitB,south,corner,across),served,"");
            check(find(servedCorner,calculateEdges(servedCorner,true)).isEmpty(),"Weak corner at an already served intersection rejected across way boundary");
            V close=new V(850,new P(5508,5000));
            Way nearSplit=testWay(851,"Axis","secondary",true,ja,close,vb);
            List<Crossing> nearby=List.of(new Crossing(va.id,va.p,Map.of()),new Crossing(vb.id,vb.p,Map.of()),new Crossing(close.id,close.p,Map.of()));
            Data nearbyPair=new Data(List.of(axisSplitA,nearSplit,street,approach,other),nearby,"");
            check(find(nearbyPair,calculateEdges(nearbyPair,true)).isEmpty(),"Nearby existing crossing across OSM way boundary rejects duplicate even for paired approaches");
            Data falseCorner=new Data(List.of(axis,driveway,corner,across),termini,"");
            check(find(falseCorner,calculateEdges(falseCorner,true)).isEmpty(),"Corner at a driveway remains rejected");
            Data wrongSide=new Data(List.of(axis,street,corner,across),termini,"");
            check(find(wrongSide,calculateEdges(wrongSide,true)).isEmpty(),"Opposite-side street arm cannot validate a sidewalk bend");
            System.out.println("Priority v4: geometry, served junction and two-sided split pressure regressions passed");
            System.out.println("Priority candidate and counterfactual regression passed");
        }
        static void run(Data d,List<GEdge> edges,Path dest,int budget,int objective)throws IOException{
            run(d,edges,dest,budget,objective,null);
        }
        static void run(Data d,List<GEdge> edges,Path dest,int budget,int objective,ApartmentDemand demand)throws IOException{
            if(budget<1)throw new IllegalArgumentException("Positive budget required");
            List<Candidate> candidates=find(d,edges);
            Map<Integer,State> states=new LinkedHashMap<>();Map<Integer,List<GEdge>> grouped=new LinkedHashMap<>();
            for(GEdge e:edges)grouped.computeIfAbsent(e.g.component,k->new ArrayList<>()).add(e);
            for(Candidate c:candidates)states.computeIfAbsent(c.base.g.component,k->new State(grouped.get(k),demand)).candidates.add(c);
            Metrics physicalBaseline=Metrics.of(edges),baseline=demand==null?physicalBaseline:Metrics.of(edges,null,demand);
            double[] red=baseline.red.clone(),deficit=baseline.deficit.clone(),physicalRed=physicalBaseline.red.clone();
            System.out.printf("Priority candidates: %d in %d components (budget %d, objective %d)%n",candidates.size(),states.size(),budget,objective<0?0:LIMITS[objective]);
            List<Candidate> order=new ArrayList<>();int evaluations=0;
            for(int step=0;step<budget;step++){
                Trial best=null;State bestState=null;int tested=0;
                // The candidate set is small. Evaluate EVERY currently relevant
                // unranked candidate; do not rely on a pruning bound or time cap.
                // Reuse exact simulations only while that component is unchanged.
                for(Candidate candidate:candidates){
                    if(candidate.rank>0)continue;
                    State state=states.get(candidate.base.g.component);
                    if(currentEdge(state,candidate).best.length<=LIMITS[objective<0?0:objective])continue;
                    Trial t=state.cache.get(candidate);
                    if(t==null){
                        t=trial(state,candidate,objective);
                        state.cache.put(candidate,new Trial(t.candidate,null,t.gain,t.severity,t.sides,t.pressure,t.before,t.penalty,t.adjusted,t.score,t.severityScore,t.physicalGain,t.penaltyDensity));evaluations++;tested++;
                    }
                    // A new cut must not worsen any of the six binary metrics.
                    if(Arrays.stream(t.gain).anyMatch(x->x<-.01)||Arrays.stream(t.physicalGain).anyMatch(x->x<-.01)||t.score<-.001)continue;
                    if(best==null||t.score>best.score+.001||Math.abs(t.score-best.score)<=.001&&(t.severityScore>best.severityScore+.001||Math.abs(t.severityScore-best.severityScore)<=.001&&t.candidate.id<best.candidate.id)){
                        best=t;bestState=state;
                    }
                }
                if(best==null||best.score<=.001&&best.severityScore<=.001)break;
                Simulation sim=best.sim==null?simulate(bestState,best.candidate):best.sim;
                Candidate c=best.candidate;c.rank=order.size()+1;c.reduction=best.gain;c.deficitReduction=best.severity;c.splitLengths=best.sides;c.pressureLengths=best.pressure;c.beforeRouteLength=best.before;c.splitPenalty=best.penalty;c.adjustedGain=best.adjusted;c.objectiveScore=best.score;
                c.splitRoutes=splitRoutes(sim,c);c.status="ranked";
                red=diff(red,best.gain);deficit=diff(deficit,best.severity);c.after=red.clone();
                physicalRed=diff(physicalRed,best.physicalGain);c.physicalReduction=best.physicalGain;c.physicalAfter=physicalRed.clone();c.penaltyDensity=best.penaltyDensity;
                order.add(c);bestState.selected.add(c);bestState.current=sim;bestState.cache.clear();
                System.out.printf(Locale.ROOT,"Priority %d: %s OSM %d, avg adjusted score %.2f %s, candidate trials %d%n",c.rank,c.base.g.name,c.base.g.sourceRoad.w.id,best.score/(objective<0?LIMITS.length:1),demand==null?"m":"apt-eq",tested);
                save(d,dest,baseline,red,deficit,candidates,order,budget,evaluations,false,objective,"running",demand,physicalBaseline,physicalRed);
            }
            String stop=order.size()==candidates.size()?"all_candidates_ranked":order.size()==budget?"plan_budget_reached":"no_positive_candidate";
            for(Candidate c:candidates)if(c.rank==0){
                State state=states.get(c.base.g.component);c.finalBefore=currentEdge(state,c).best.length;
                if(c.finalBefore<=LIMITS[objective<0?0:objective])c.status="already_within_threshold";
                else{
                    Trial t=state.cache.get(c);
                    if(t==null){t=trial(state,c,objective);evaluations++;}
                    c.finalTrial=new Trial(t.candidate,null,t.gain,t.severity,t.sides,t.pressure,t.before,t.penalty,t.adjusted,t.score,t.severityScore,t.physicalGain,t.penaltyDensity);
                    c.status=Arrays.stream(t.gain).anyMatch(x->x<-.01)||Arrays.stream(t.physicalGain).anyMatch(x->x<-.01)?"worsens_other_threshold":t.score<-.001?"negative_score":t.score<=.001&&t.severityScore<=.001?"no_positive_effect":"plan_budget_reached";
                    if(!stop.equals("plan_budget_reached")&&c.status.equals("plan_budget_reached"))throw new IllegalStateException("Positive unranked candidate after exhaustive search");
                }
            }
            save(d,dest,baseline,red,deficit,candidates,order,budget,evaluations,true,objective,stop,demand,physicalBaseline,physicalRed);
        }
        static void save(Data d,Path dest,Metrics base,double[] red,double[] deficit,List<Candidate> candidates,List<Candidate> order,int budget,int evaluations,boolean complete,int objective,String stop,ApartmentDemand demand,Metrics physicalBaseline,double[] physicalRed)throws IOException{
            Path tmp=dest.resolveSibling(dest.getFileName()+".tmp");
            try(BufferedWriter out=Files.newBufferedWriter(tmp,StandardCharsets.UTF_8)){
                out.write("{\"type\":\"FeatureCollection\",\"model\":"+q(demand==null?MODEL:ApartmentDemand.PRIORITY_MODEL)+",\"baseModel\":"+q(GRAPH_MODEL)+",\"osmTimestamp\":"+q(d.stamp)+",\"bbox\":["+MIN_LON+","+MIN_LAT+","+MAX_LON+","+MAX_LAT+"],\"limits\":"+Arrays.toString(LIMITS)+",\"networkLength\":"+fmt(physicalBaseline.total)+(demand==null?"":","+demand.metadata()+",\"baselinePhysicalRed\":"+arr(physicalBaseline.red)+",\"finalPhysicalRed\":"+arr(physicalRed))+",\"baselineRed\":"+arr(base.red)+",\"baselineDeficit\":"+arr(base.deficit)+",\"finalRed\":"+arr(red)+",\"finalDeficit\":"+arr(deficit) +",\"objective\":"+(objective<0?0:LIMITS[objective])+",\"budget\":"+budget+",\"evaluations\":"+evaluations+",\"complete\":"+complete+",\"stopReason\":"+q(stop)+",\"ranked\":"+order.size()+",\"features\":[");
                boolean first=true;for(Candidate c:candidates){
                    if(!first)out.write(",");first=false;Gap g=c.base.g;
                    out.write("{\"type\":\"Feature\",\"properties\":{\"id\":"+c.id+",\"rank\":"+c.rank+",\"edgeId\":"+g.id+",\"component\":"+g.component+",\"name\":"+q(g.name)+",\"tt\":"+q(g.tt)+",\"class\":"+q(g.klass)+",\"way\":"+g.sourceRoad.w.id+",\"evidence\":"+q(c.evidence)+",\"approachWays\":["+c.left+","+c.right+"]");
                    out.write(",\"siteVerification\":\"not_surveyed\",\"approachNodes\":"+c.approachNodes+",\"approachKinds\":["+String.join(",",c.approachKinds.stream().map(CrossingGaps::q).toList())+"],\"approachMetres\":"+arr(c.approachMetres)+",\"approachAngles\":"+arr(c.approachAngles));
                    if(c.junction!=null){Junction j=c.junction.junction;out.write(",\"junction\":{\"node\":"+j.node+",\"way\":"+j.way+",\"highway\":"+q(j.highway)+",\"distance\":"+fmt(c.junction.distance)+"}");}
                    out.write(",\"status\":"+q(c.status));
                    if(c.rank==0&&complete){
                        out.write(",\"finalAssessment\":{\"beforeRouteLength\":"+fmt(c.finalBefore));
                        if(c.finalTrial!=null){Trial t=c.finalTrial;out.write(",\"score\":"+fmt(t.score)+",\"redReduction\":"+arr(t.gain)+",\"deficitReduction\":"+arr(t.severity)+",\"splitLengths\":"+arr(t.sides)+",\"pressureLengths\":"+arr(t.pressure)+",\"splitPenalty\":"+arr(t.penalty)+",\"adjustedGain\":"+arr(t.adjusted));
                            if(demand!=null)out.write(",\"physicalRedReduction\":"+arr(t.physicalGain)+",\"penaltyDensity\":"+ApartmentDemand.f6(t.penaltyDensity));}
                        out.write("}");
                    }
                    if(c.rank>0)out.write(",\"redReduction\":"+arr(c.reduction)+",\"deficitReduction\":"+arr(c.deficitReduction)+",\"cityRedAfter\":"+arr(c.after)+",\"beforeRouteLength\":"+fmt(c.beforeRouteLength)+",\"splitLengths\":"+arr(c.splitLengths)+",\"pressureLengths\":"+arr(c.pressureLengths)+",\"splitPenalty\":"+arr(c.splitPenalty)+",\"adjustedGain\":"+arr(c.adjustedGain)+",\"objectiveScore\":"+fmt(c.objectiveScore)+",\"splitRoutes\":"+c.splitRoutes);
                    if(demand!=null&&c.rank>0)out.write(",\"physicalRedReduction\":"+arr(c.physicalReduction)+",\"cityPhysicalRedAfter\":"+arr(c.physicalAfter)+",\"penaltyDensity\":"+ApartmentDemand.f6(c.penaltyDensity));
                    out.write("},\"geometry\":{\"type\":\"Point\",\"coordinates\":"+coord(c.p)+"}}");
                }
                out.write("]}");
            }
            Files.move(tmp,dest,StandardCopyOption.REPLACE_EXISTING);
        }
    }

}
