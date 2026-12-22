package org.yomgaq.urmanrun;
import java.awt.geom.Line2D;
import java.util.*;

/** Infer short, at-grade approaches to explicitly marked OSM crossings only. */
final class Approaches extends Walk {
  static final double LIMIT = 15;
  private record End(V point, V inner) {}
  private record Boundary(V a, V b, boolean road) {}
  private static final List<End> ends = new ArrayList<>();
  private static final Set<V> positive = new LinkedHashSet<>(), negative = new HashSet<>(),
      onCrossing = new HashSet<>(), forbidden = new HashSet<>(), junction = new HashSet<>();
  private static final Map<V, Integer> eligible = new LinkedHashMap<>(), incidence = new HashMap<>();
  private static final List<Boundary> obstacles = new ArrayList<>();
  private static final Map<Long, List<Boundary>> grid = new HashMap<>();
  private static final Map<Long, List<V>> candidates = new HashMap<>();
  private static final Set<V> pedestrian = new HashSet<>();
  static int added;

  private static boolean yes(Map<String,String> tags, String key) {
    return tags.containsKey(key) && !"no".equals(tags.get(key));
  }

  private static boolean grade(Map<String,String> t) {
    return "0".equals(t.getOrDefault("layer", "0")) && "0".equals(t.getOrDefault("level", "0"))
        && !yes(t,"bridge") && !yes(t,"tunnel") && !yes(t,"indoor") && !yes(t,"covered")
        && !yes(t,"ford") && !"steps".equals(t.get("highway"));
  }

  private static boolean unmarked(Map<String,String> t) {
    return Set.of("no","unmarked","informal").contains(t.getOrDefault("crossing",""))
        || "no".equals(t.get("crossing:markings"));
  }

  private static boolean markedCrossing(Map<String,String> t) {
    String marking = t.getOrDefault("crossing:markings", "");
    return marking.equals("yes") || marking.startsWith("zebra")
        || Set.of("marked","zebra").contains(t.getOrDefault("crossing",""));
  }

  static void node(V v, Map<String,String> t) {
    if (unmarked(t)) negative.add(v);
    if (v.cross && markedCrossing(t)) positive.add(v);
    if (!grade(t) || v.stop || v.noInference || v.noCross || v.barrier || !allowed(t)
        || "yes".equals(t.get("locked")) || yes(t,"barrier")) {
      forbidden.add(v);
      obstacles.add(new Boundary(v, v, false));
    }
  }

  static void way(long id, List<V> path, Map<String,String> t) {
    if (path.size() < 2) return;
    String h = t.getOrDefault("highway","");
    boolean road = ROADS.contains(h), foot = !road && WALKS.contains(h);
    boolean passable = grade(t) && allowed(t) && !"yes".equals(t.get("area"))
        && !"construction".equals(h) && !yes(t,"construction");
    boolean obstacle = yes(t,"barrier") || yes(t,"building") || yes(t,"building:part")
        || yes(t,"railway") || yes(t,"waterway") || yes(t,"water")
        || Set.of("water","cliff","coastline","wetland").contains(t.getOrDefault("natural",""))
        || !allowed(t) || !passable && !h.isEmpty();
    if (!(road || foot || obstacle)) return;
    boolean zebra = foot && "crossing".equals(t.get("footway"));
    boolean local = road && LOCAL.contains(h) && direction(t) == 0;
    int bits = passable && !obstacle && (local || foot) && !zebra ? mask(t) & ALL : 0;
    boolean marked = markedCrossing(t), rejected = unmarked(t);
    V previous = null;
    for (V v : path) {
      if (v == null) { rejected = true; previous = null; continue; }
      if (obstacle) forbidden.add(v);
      if (road) junction.add(v);
      if (bits != 0) {
        eligible.merge(v, bits, (x,y) -> x|y);
        if (foot) pedestrian.add(v);
      }
      if (zebra) {
        marked |= positive.contains(v);
        rejected |= negative.contains(v) || denied(v);
        onCrossing.add(v);
      }
      if (previous != null) {
        if (road || obstacle) obstacles.add(new Boundary(previous, v, road && !obstacle));
        if (!h.isEmpty()) {
          incidence.merge(v,1,Integer::sum);
          incidence.merge(previous,1,Integer::sum);
        }
      }
      previous = v;
    }
    if (zebra && passable && !obstacle && marked && !rejected && mask(t)!=0) {
      int last = path.size()-1;
      ends.add(new End(path.get(0),path.get(1)));
      ends.add(new End(path.get(last),path.get(last-1)));
    }
  }

  private static boolean denied(V v) {
    return v.stop || v.noCross || v.noInference || v.barrier || v.filtered || forbidden.contains(v);
  }

  // Cells are ~44 x 42 m in Kazan. A query checks its own and eight adjoining cells.
  private static int x(V v) { return (int)Math.floor(v.lon*1500); }
  private static int y(V v) { return (int)Math.floor(v.lat*2500); }
  private static long cell(int x,int y) { return ((long)x<<32) | (y & 0xffffffffL); }

  private static boolean blocks(Boundary s, V a, V b) {
    V u=s.a, v=s.b;
    if (u==v) {
      double scale=Math.cos(a.lat*RAD);
      return Line2D.ptSegDist(a.lon*scale,a.lat,b.lon*scale,b.lat,u.lon*scale,u.lat)*RAD*R<=.75;
    }
    if (s.road && (a==u || a==v || b==u || b==v)) {
      // Approach incident roads from the side, never follow an axis as a shortcut.
      V common = a==u || a==v ? a : b;
      return Math.cos(angle(common,common==u?v:u)-angle(common,common==a?b:a))>.94;
    }
    return Line2D.linesIntersect(a.lon,a.lat,b.lon,b.lat,u.lon,u.lat,v.lon,v.lat);
  }

  private static boolean clear(V a,V b) {
    if (Industrial.closed(a,b)) return false;
    for(int i=x(a)-1;i<=x(a)+1;i++) for(int j=y(a)-1;j<=y(a)+1;j++) {
      List<Boundary> around=grid.get(cell(i,j));
      if(around!=null) for(Boundary wall:around) if(blocks(wall,a,b)) return false;
    }
    return true;
  }

  private static void connect(End source) {
    V a=source.point;
    boolean nodeOnly=source.inner==null;
    if (a.id<0 || denied(a) || !a.cross || Industrial.inside(a)) return;
    // A point crossing on an existing footway already has an approach.
    if (nodeOnly ? !junction.contains(a) || onCrossing.contains(a) || pedestrian.contains(a)
                 : incidence.getOrDefault(a,0)!=1) return;
    V nearest=null;
    double best=LIMIT;
    for(int i=x(a)-1;i<=x(a)+1;i++) for(int j=y(a)-1;j<=y(a)+1;j++) {
      List<V> near=candidates.get(cell(i,j));
      if (near==null) continue;
      for(V b:near) {
        if(b==a || (a.bits & b.bits & eligible.get(b) & ALL)==0) continue;
        if(nodeOnly && (!pedestrian.contains(b) || incidence.getOrDefault(b,0)!=1)) continue;
        double d=dist(a,b);
        if (d<.05 || d>best) continue;
        // Do not double back from the tip of a crossing towards the carriageway.
        if(!nodeOnly && Math.cos(angle(a,b)-angle(a,source.inner))>.20) continue;
        if (Industrial.inside(b) || !clear(a,b)) continue;
        nearest=b;
        best=d;
      }
    }
    if(nearest!=null) {
      int bits=a.bits & nearest.bits & eligible.get(nearest) & ALL;
      join(a,nearest,bits);
      added++;
      if(Boolean.getBoolean("walk.approaches"))
        System.out.printf(Locale.ROOT,"Approach %.7f,%.7f to %.7f,%.7f %.2f m mask %d%n",
            a.lat,a.lon,nearest.lat,nearest.lon,best,bits);
    }
  }

  static void connect() {
    added=0;
    for(V a:positive) if(!onCrossing.contains(a)) ends.add(new End(a,null));
    for(End end:ends) {
      V a=end.point;
      for(int i=x(a)-1;i<=x(a)+1;i++) for(int j=y(a)-1;j<=y(a)+1;j++)
        grid.computeIfAbsent(cell(i,j),k->new ArrayList<>());
    }
    for(Boundary wall:obstacles) {
      int ax=x(wall.a),bx=x(wall.b),ay=y(wall.a),by=y(wall.b);
      for(int i=Math.min(ax,bx);i<=Math.max(ax,bx);i++)
        for(int j=Math.min(ay,by);j<=Math.max(ay,by);j++) {
          var bucket=grid.get(cell(i,j));
          if(bucket!=null) bucket.add(wall);
        }
    }
    for(V b:eligible.keySet()) {
      if(b.id<0 || denied(b) || b.cross || onCrossing.contains(b)) continue;
      long key=cell(x(b),y(b));
      if(grid.containsKey(key)) candidates.computeIfAbsent(key,k->new ArrayList<>()).add(b);
    }
    for(End end:ends) connect(end);
    if(!ends.isEmpty()) System.out.println("Marked crossing approaches "+added);
    ends.clear(); positive.clear(); negative.clear(); forbidden.clear(); junction.clear();
    eligible.clear(); incidence.clear(); obstacles.clear(); grid.clear(); candidates.clear();
    onCrossing.clear(); pedestrian.clear();
  }
}
