package org.yomgaq.urmanrun;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Closed industrial premises in the walking graph only. Coordinates are OSM lon/lat. */
final class Industrial {
  // OpenStreetMap access overrides for walking take priority over vehicle or site access.
  private static final Set<String> RESTRICTED = Set.of("private", "no", "permit");
  private static final Set<String> OPEN = Set.of("yes", "permissive", "designated", "official");
  private static final Set<String> FENCE = Set.of("wall", "fence", "retaining_wall");
  private static final Map<Long,Walk.V[]> ways = new HashMap<>();
  private static final Set<Walk.V> restrictedNodes = new HashSet<>(), privateRoads = new HashSet<>();
  private record Pair(Walk.V a, Walk.V b) {}
  private static final Set<Pair> publicEdges = new HashSet<>();
  private static final List<Site> candidates = new ArrayList<>(), closedSites = new ArrayList<>();
  private static final Map<Long,List<Site>> grid = new HashMap<>();
  private static int rejected;
  private static String access(Map<String,String> t) {
    return t.getOrDefault("foot", t.getOrDefault("access",""));
  }
  static void node(Walk.V v, Map<String,String> t) {
    if (RESTRICTED.contains(access(t))) restrictedNodes.add(v);
  }

  static void way(long id, List<Walk.V> pts, Map<String,String> t) {
    if (pts.size() < 2) return;
    Walk.V[] path = pts.toArray(Walk.V[]::new);
    ways.put(id, path); // industrial relation membership is only known after the ways
    String h = t.getOrDefault("highway", "");
    if (Walk.ROADS.contains(h) || Walk.WALKS.contains(h)) {
      if (RESTRICTED.contains(access(t))) {
        for (Walk.V p : path) if (p != null) privateRoads.add(p);
      } else if (OPEN.contains(access(t)) || Walk.ROADS.contains(h) && !h.equals("service")
          || !"no".equals(t.getOrDefault("bridge","no")) || !"no".equals(t.getOrDefault("tunnel","no"))) {
        // Keep public streets, explicit public foot access and grade-separated through routes.
        for (int i=1; i<path.length; i++) if (path[i-1]!=null && path[i]!=null)
          publicEdges.add(new Pair(path[i-1],path[i]));
      }
    }
    if (candidate(t)) add(id, false, List.of(id), List.of(), t);
  }

  static void relation(long id, List<Long> outer, List<Long> inner, Map<String,String> t) {
    if (candidate(t) && "multipolygon".equals(t.get("type"))) add(id,true,outer,inner,t);
  }

  private static boolean candidate(Map<String,String> t) {
    return "industrial".equals(t.get("landuse")) && !OPEN.contains(access(t))
        && (RESTRICTED.contains(access(t)) || FENCE.contains(t.getOrDefault("barrier","")));
  }

  // Assemble only complete rings, accepting reversed way orientation. Never close a gap by distance.
  private static List<List<Walk.V>> rings(List<Long> ids) {
    List<Walk.V[]> rest = new ArrayList<>();
    for (long id : ids) {
      Walk.V[] p = ways.get(id);
      if (p == null) return null;
      for (Walk.V v : p) if (v == null) return null;
      rest.add(p);
    }
    List<List<Walk.V>> result = new ArrayList<>();
    while (!rest.isEmpty()) {
      var ring = new ArrayList<>(Arrays.asList(rest.remove(rest.size()-1)));
      while (ring.get(0) != ring.get(ring.size()-1)) {
        Walk.V end = ring.get(ring.size()-1);
        int i=0;
        while (i<rest.size()) {
          Walk.V[] p = rest.get(i);
          if (p[0]==end || p[p.length-1]==end) break;
          i++;
        }
        if (i == rest.size()) return null;
        Walk.V[] p = rest.remove(i);
        if (p[0]==end) for (int j=1; j<p.length; j++) ring.add(p[j]);
        else for (int j=p.length-2; j>=0; j--) ring.add(p[j]);
      }
      if (ring.size()<4) return null;
      result.add(ring);
    }
    return result;
  }
  private static void add(long id, boolean relation, List<Long> outer, List<Long> inner, Map<String,String> t) {
    var shells=rings(outer);
    var holes=rings(inner);
    if (shells==null || shells.isEmpty() || holes==null) { rejected++; return; }
    List<Site> parts = new ArrayList<>();
    for (var ring : shells) parts.add(new Site(id,relation,RESTRICTED.contains(access(t)),t.getOrDefault("name",""),ring));
    for (var hole : holes) {
      Walk.V point = hole.get(0);
      Site owner = null;
      for (Site s : parts) if (s.contains(point.lon,point.lat)) { owner=s; break; }
      if (owner==null) { rejected++; return; }
      owner.add(hole);
    }
    candidates.addAll(parts);
  }
  private static class Site {
    final long id;
    final boolean relation, explicit;
    final String name;
    final List<List<Walk.V>> rings = new ArrayList<>();
    final Path2D.Double path = new Path2D.Double(Path2D.WIND_EVEN_ODD);
    Site(long id, boolean rel, boolean explicit, String name, List<Walk.V> ring) {
      this.id=id; this.relation=rel; this.explicit=explicit; this.name=name; add(ring);
    }
    void add(List<Walk.V> ring) {
      rings.add(ring);
      path.moveTo(ring.get(0).lon,ring.get(0).lat);
      for (int i=1;i<ring.size();i++) path.lineTo(ring.get(i).lon,ring.get(i).lat);
      path.closePath();
    }
    boolean contains(double x, double y) {
      if (!path.contains(x,y)) return false;
      // Path2D includes part of its boundary. A street along the fence remains outside.
      for (var ring : rings) for (int j=1;j<ring.size();j++) {
        Walk.V a=ring.get(j-1),b=ring.get(j);
        if (Line2D.ptSegDistSq(a.lon,a.lat,b.lon,b.lat,x,y)<1e-18) return false;
      }
      return true;
    }
    boolean restricted() {
      if (explicit) return true;
      // A fence alone or a vehicle-only ban is insufficient. Look for a restricted
      // gate or a private road sharing an actual OSM node with the perimeter.
      for (Walk.V v : rings.get(0))
        if (restrictedNodes.contains(v) || privateRoads.contains(v)) return true;
      return false;
    }
  }
  private static int cell(double x) { return (int)Math.floor(100*x); }
  private static long key(int x,int y) { return ((long)x<<32) ^ (y&0xffffffffL); }

  static void finish() {
    grid.clear();
    closedSites.clear();
    for (Site site : candidates) if (site.restricted()) {
      closedSites.add(site);
      var r=site.path.getBounds2D();
      for (int x=cell(r.getMinX());x<=cell(r.getMaxX());x++)
        for (int y=cell(r.getMinY());y<=cell(r.getMaxY());y++)
          grid.computeIfAbsent(key(x,y),ignored->new ArrayList<>()).add(site);
    }
    System.out.printf("industrial candidates %d restricted %d incomplete %d%n",
        candidates.size(),closedSites.size(),rejected);
    candidates.clear();
    ways.clear();
    restrictedNodes.clear();
    privateRoads.clear();
  }
  private static boolean inside(double lon,double lat) {
    var sites=grid.get(key(cell(lon),cell(lat)));
    if (sites!=null) for (Site s:sites) if (s.contains(lon,lat)) return true;
    return false;
  }
  static boolean inside(Walk.V p) { return inside(p.lon,p.lat); }
  static boolean closed(Walk.V a,Walk.V b) {
    if (!inside((a.lon+b.lon)*.5,(a.lat+b.lat)*.5)) return false;
    return !publicEdges.contains(new Pair(a,b)) && !publicEdges.contains(new Pair(b,a));
  }
  private static String escape(String s) {
    // Escape JSON delimiters and control characters, including those from XML entities.
    return s.replace("\\","\\\\").replace("\"","\\\"").replaceAll("[\\x00-\\x1f]"," ");
  }
  static void write() throws IOException {
    StringJoiner features = new StringJoiner(",","{\"type\":\"FeatureCollection\",\"features\":[","]}");
    for (Site s:closedSites) {
      StringJoiner coords = new StringJoiner(",","[","]");
      for (var ring : s.rings) {
        StringJoiner row = new StringJoiner(",","[","]");
        for (Walk.V p:ring) row.add("["+p.lon+","+p.lat+"]");
        coords.add(row.toString());
      }
      features.add("{\"type\":\"Feature\",\"properties\":{\"osm\":\""
          +(s.relation?"relation/":"way/")+s.id+"\",\"name\":\""+escape(s.name)+"\",\"evidence\":\""
          +(s.explicit?"access":"perimeter")+"\"},\"geometry\":{\"type\":\"Polygon\",\"coordinates\":"+coords+"}}");
    }
    Files.writeString(Path.of("restricted14.json"),features.toString());
  }
}
