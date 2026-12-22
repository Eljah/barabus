package org.yomgaq.urmanrun;
import java.util.*;

/** Which one-way carriageways only have an outer walking edge?
 * Positions refer to motor traffic direction, including oneway=-1.
 * Neighbouring parallel streets must not be merged into one road. */
final class Divided extends Walk {
  private record Type(String ref, String level, boolean outer, boolean single) {}
  private static final Map<Integer,Type> tags = new HashMap<>();
  private static final Map<Long,List<Part>> grid = new HashMap<>();
  private static final Set<Part> paired = new HashSet<>();
  private static final Set<String> JUNCTIONS = Set.of("roundabout","circular");
  private static int fixed;
  static void register(int way,Map<String,String> t) {
    String h=t.get("highway");
    boolean ramp=h.endsWith("_link") || "motorway".equals(h) || "trunk".equals(h)
        || JUNCTIONS.contains(t.getOrDefault("junction","")) || "yes".equals(t.get("motorroad"))
        || "yes".equals(t.get("dual_carriageway")) || "yes".equals(t.get("expressway"));
    tags.put(way,new Type(t.getOrDefault("ref",""), t.getOrDefault("layer","0"),
        ramp,"no".equals(t.get("dual_carriageway"))));
  }
  // Bins are at least 55 m wide in the study area.
  private static int x(double lon) {return (int)Math.floor(lon*1000);}
  private static int y(double lat) {return (int)Math.floor(lat*1800);}
  private static long cell(int x,int y) {return ((long)x<<32)^(y&0xffffffffL);}
  private static void index(Part p) {
    V a=p.a(),b=p.b();
    for(int i=x(Math.min(a.lon,b.lon));i<=x(Math.max(a.lon,b.lon));i++)
      for(int j=y(Math.min(a.lat,b.lat));j<=y(Math.max(a.lat,b.lat));j++)
        grid.computeIfAbsent(cell(i,j), k->new ArrayList<>()).add(p);
  }
  private static boolean opposite(Part p,Part q,double lat,double lon,double az) {
    if (q.way()==p.way()) return false;
    Type t=tags.get(p.way()),u=tags.get(q.way());
    if (!u.level.equals(t.level) || u.single || types.get(q.way()).endsWith("_link")) return false;
    String n=names.get(p.way()),m=names.get(q.way());
    boolean named=!n.isEmpty() && n.equals(m) || !t.ref.isBlank() && t.ref.equals(u.ref);
    if (!named && (!n.isEmpty() && !m.isEmpty() || !types.get(p.way()).equals(types.get(q.way())))) return false;
    double bx=(q.b().lon-q.a().lon)*Math.cos(lat*RAD),by=q.b().lat-q.a().lat;
    double len=Math.hypot(bx,by);
    double dx=bx/len,dy=by/len;
    double ex=Math.cos(az),ey=Math.sin(az);
    if (dx*ex+dy*ey > -Math.cos(30*RAD)) return false;
    double vx=(q.a().lon-lon)*Math.cos(lat*RAD),vy=q.a().lat-lat;
    double along=-(vx*dx+vy*dy);
    // Require overlapping projections and a median to the left of both traffic streams.
    if (along < -1e-10 || along > len+1e-10) return false;
    double distance=(dy*vx-dx*vy)*RAD*R;
    return distance>=1 && distance<=(named?40:22) && ex*(vy+along*dy)-ey*(vx+along*dx)>0;
  }
  private static boolean near(Part p,double f) {
    V a=p.a(),b=p.b();
    double lat=a.lat+(b.lat-a.lat)*f, lon=a.lon+(b.lon-a.lon)*f, az=angle(a,b);
    for(int i=x(lon)-1;i<=x(lon)+1;i++) for(int j=y(lat)-1;j<=y(lat)+1;j++) {
      List<Part> others=grid.get(cell(i,j));
      if(others!=null) for(Part q:others) if(opposite(p,q,lat,lon,az)) return true;
    }
    return false;
  }
  static void classify() {
    fixed=0;
    for(Part p:parts) if(p.dir()!=0) index(p);
    for(Part p:parts) if(p.dir()!=0) {
      Type t=tags.get(p.way());
      if(t.outer) fixed++;
      else if(!t.single && (near(p,.5) || near(p,.2) || near(p,.8))) paired.add(p);
    }
    grid.clear();
  }
  static boolean onlyRight(Part p) {return tags.get(p.way()).outer || paired.contains(p);}
  static void clear(int both) {
    if (!tags.isEmpty()) System.out.printf("Single road both verges %d outer only by type %d by geometry %d%n",
        both, fixed, paired.size());
    tags.clear(); paired.clear();
  }
}
