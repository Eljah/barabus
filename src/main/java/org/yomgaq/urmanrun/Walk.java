package org.yomgaq.urmanrun;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;
import java.util.zip.*;
import javax.xml.stream.*;

/** Java 17. Profile bits: all, walking with roads, walking with ground, sidewalks, driving. */
public class Walk {
  static final int ALL = 15, ROAD = 3, SOIL = 5;
  static final double R = 6371008.8, RAD = Math.PI / 180, STEP = 20;
  static final Set<String> ROADS =
      Set.of(
          "service",
          "residential",
          "tertiary",
          "secondary",
          "primary",
          "unclassified",
          "living_street",
          "road",
          "tertiary_link",
          "primary_link",
          "secondary_link",
          "trunk",
          "trunk_link",
          "motorway",
          "motorway_link");
  static final Set<String> WALKS =
      Set.of(
          "path",
          "footway",
          "steps",
          "pedestrian",
          "track",
          "living_street",
          "cycleway",
          "bridleway");
  // Only low-order two-way streets are modelled as shared space. A
  // sidewalk tag is not inferred or written back to the map.
  static final Set<String> LOCAL = Set.of("service", "residential", "living_street");
  static final Set<String> SOFT =
      Set.of("dirt", "ground", "earth", "sand", "grass", "mud", "soil", "grass_paver:soil");

  static boolean banned(String v) {
    return v.equals("no")
        || v.equals("private")
        || v.equals("customers")
        || v.equals("permit")
        || v.equals("agricultural")
        || v.equals("forestry")
        || v.equals("use_sidepath");
  }

  static boolean allowed(Map<String, String> t) {
    return !banned(t.getOrDefault("foot", t.getOrDefault("access", "")));
  }

  static int mask(Map<String, String> t) {
    String h = t.getOrDefault("highway", ""),
        f = t.getOrDefault("foot", ""),
        w = t.getOrDefault("footway", ""),
        s = t.getOrDefault("surface", "");
    if (!allowed(t) || "yes".equals(t.get("area")) || (!ROADS.contains(h) && !WALKS.contains(h)))
      return 0;
    if ((h.startsWith("motorway")
            || h.startsWith("trunk")
            || h.equals("cycleway")
            || h.equals("bridleway")
            || "yes".equals(t.get("motorroad")))
        && !Set.of("yes", "designated", "permissive").contains(f)) return 0;
    if (w.equals("sidewalk") || w.equals("crossing") || h.equals("steps")) return ALL;
    boolean trail = h.equals("path") || h.equals("track");
    boolean loose =
        SOFT.contains(s)
            || (trail
                && (s.isEmpty() || s.equals("unpaved"))
                && !"grade1".equals(t.get("tracktype")));
    if (!ROADS.contains(h)) return loose ? SOIL : ALL;
    boolean motor = banned(t.getOrDefault("motor_vehicle", t.getOrDefault("vehicle", "")));
    boolean unpaved = loose || s.equals("unpaved");
    int mask = LOCAL.contains(h) && direction(t) == 0
        ? (unpaved ? SOIL : ALL)
        : (unpaved ? 1 : ROAD);
    return motor || unpaved ? mask : mask | 16;
  }

  // Motor traffic determines which physical verge exists, never the direction of walking.
  static int direction(Map<String,String> t) {
    String d = t.getOrDefault("oneway:motorcar", t.getOrDefault("oneway:motor_vehicle",
        t.getOrDefault("oneway:vehicle", t.getOrDefault("oneway", ""))));
    return switch (d) {
      case "-1", "reverse" -> -1;
      case "yes", "1", "true" -> 1;
      case "" -> "roundabout".equals(t.get("junction")) || "motorway".equals(t.get("highway")) ? 1 : 0;
      default -> 0;
    };
  }

  static boolean side(Map<String, String> t, String side) {
    String s =
        t.getOrDefault(
            "sidewalk:" + side, t.getOrDefault("sidewalk:both", t.getOrDefault("sidewalk", "")));
    return s.equals("yes") || s.equals("both") || s.equals(side);
  }

  static class V {
    double lat, lon, x, y, z, weight;
    int id = -1, bits;
    long osmId;
    boolean stop, cross, noCross, noInference, axis, barrier, filtered;

    V(double a, double b) {
      lat = a;
      lon = b;
      double c = R * Math.cos(a * RAD);
      x = c * Math.cos(b * RAD);
      y = c * Math.sin(b * RAD);
      z = R * Math.sin(a * RAD);
    }

    int index() {
      if (id < 0) {
        id = vs.size();
        vs.add(this);
      }
      return id;
    }
  }

  static double chord(V a, V b) {
    double x = a.x - b.x, y = a.y - b.y, z = a.z - b.z;
    return Math.sqrt(x * x + y * y + z * z);
  }

  static double dist(V a, V b) {
    return 2 * R * Math.asin(chord(a, b) / (2 * R));
  }

  record Link(int a, int b, double len, int bits, long osmWay) {}
  static long currentWay;
  static final Map<Integer,Long> osmWays=new HashMap<>();

  static ArrayList<V> vs = new ArrayList<>();
  static ArrayList<Link> links = new ArrayList<>();

  static void edge(V a, V b, double d, int bits) {
    if (a == b || bits == 0) return;
    a.bits |= bits & 31;
    b.bits |= bits & 31;
    links.add(new Link(a.index(), b.index(), d, bits, currentWay));
  }

  // Midpoint quadrature. Each target represents its actual interval length, including short ends.
  static void segment(V a, V b, int bits) {
    double d = dist(a, b);
    if (d < .01) {
      edge(a, b, d, bits);
      return;
    }
    int n = (int) Math.ceil(d / STEP);
    double step = d / n;
    V last = a;
    for (int i = 0; i < n; i++) {
      double k = (i + .5) / n;
      V q = new V(a.lat + k * (b.lat - a.lat), a.lon + k * (b.lon - a.lon));
      q.weight = step;
      edge(last, q, i == 0 ? step / 2 : step, bits);
      last = q;
    }
    edge(last, b, step / 2, bits);
  }

  record Part(V a, V b, int mask, int way, boolean road, int dir) {}

  static ArrayList<Part> parts = new ArrayList<>();

  record Side(V point, double x, double y) {}

  static HashMap<V, List<Side>> sides = new LinkedHashMap<>();

  static V offset(V a, V b, int sign) {
    double dx = (b.lon - a.lon) * Math.cos(a.lat * RAD), dy = b.lat - a.lat, d = Math.hypot(dx, dy);
    double x = -sign * dy / d, y = sign * dx / d;
    V v = ArchiveBox.offset(a.lat + 3 * y / R / RAD, a.lon + 3 * x / R / RAD / Math.cos(a.lat * RAD));
    List<Side> list = sides.computeIfAbsent(a, k -> new ArrayList<>());
    for (Side s : list) if (s.x * x + s.y * y > 0) return s.point;
    list.add(new Side(v, x, y));
    return v;
  }

  static int roads, ways, virt, missing;
  static final int ROAD_EDGE = 32, TURN = 64;
  static final Map<Integer, String> names = new HashMap<>(), types = new HashMap<>();
  static int straightLinks, secondExits;
  static int axisSegments, reverseSegments;
  static final Map<V, Map<Integer, V>> separated = new HashMap<>();

  static void way(List<V> p, Map<String, String> t) {
    int bits = mask(t);
    String h = t.getOrDefault("highway", "");
    boolean virtual =
        ROADS.contains(h)
            && !h.startsWith("motorway")
            && !"yes".equals(t.get("area"))
            && (!banned(t.getOrDefault("access", "")) || allowed(t))
            && (side(t, "left") || side(t, "right"));
    // A filtered motor branch must not turn an X into an apparent T, or an
    // intersection with a larger road into a service-only driveway.
    if (ROADS.contains(h) && bits == 0)
      for (V node : p) if (node != null) node.filtered = true;
    if (bits == 0 && !virtual) return;
    ways++;
    osmWays.put(ways,currentWay);
    boolean road = ROADS.contains(h);
    int dir = road ? direction(t) : 0;
    names.put(ways, t.getOrDefault("name", "").trim().toLowerCase(Locale.ROOT));
    types.put(ways, h);
    if (dir != 0) Divided.register(ways,t);
    if (virtual) virt++;
    if ((bits & 8) == 0) roads++;
    for (int i = 1; i < p.size(); i++) {
      V a = p.get(i - 1), b = p.get(i);
      if (a == null || b == null) {
        if (!ArchiveBox.enabled) missing++;
        continue;
      }
      if (a.stop || b.stop || a == b || chord(a, b) < .01) continue;
      if (Industrial.closed(a,b)) {
        restrictedSegments++;
        continue;
      }
      if ("crossing".equals(t.get("footway"))) {
        a.cross = !a.noCross;
        b.cross = !b.noCross;
      }
      if (bits != 0) {
        if (road && dir == 0) {
          a.axis = b.axis = true;
          axisSegments++;
        }
        if (dir < 0) reverseSegments++;
        // Reverse the road only. left/right sidewalk tags below refer to the OSM way.
        parts.add(dir < 0 ? new Part(b, a, bits, ways, road, dir)
                          : new Part(a, b, bits, ways, road, dir));
      }
      if (virtual)
        for (int sign : new int[] {1, -1})
          if (side(t, sign == 1 ? "left" : "right"))
            segment(offset(a, b, sign), offset(b, a, -sign), ALL);
    }
  }

  static final double OFFSET = 1.5;

  static double angle(V a, V b) {
    return Math.atan2(b.lat - a.lat, (b.lon - a.lon) * Math.cos(a.lat * RAD));
  }

  static double positive(double angle) {
    return angle < 0 ? angle + 2 * Math.PI : angle;
  }

  static V shift(V v, double az, double metres) {
    return ArchiveBox.offset(
        v.lat + metres * Math.sin(az) / R / RAD,
        v.lon + metres * Math.cos(az) / R / RAD / Math.cos(v.lat * RAD));
  }

  // Rays point away from the junction. The right verge borders the sector
  // clockwise of an outgoing ray, counterclockwise of an incoming ray.
  static class Arm {
    final boolean incoming;
    final double az;
    final int bits, way;
    final V port;
    // The second verge is a mirrored arm along the same ray, not another
    // ray in the angular ordering. This keeps the two sides disconnected.
    Arm left;
    Arm ccw() { return incoming ? this : left; }
    Arm cw() { return incoming ? left : this; }

    Arm(V a, V b, boolean in, int mask, int wayId) {
      incoming = in;
      az = angle(a, b);
      bits = mask;
      way = wayId;
      port = shift(a, az + (in ? 1 : -1) * Math.PI / 2, OFFSET);
    }
  }

  record Road(Arm start, Arm end, int bits) {}

  static Map<V, List<Arm>> arms = new LinkedHashMap<>();
  static Map<Arm, V> sectors = new HashMap<>();
  static ArrayList<Road> carriageways = new ArrayList<>();
  static int marked, linked, blocked, restrictedSegments;

  static Arm addArm(V a, V b, boolean incoming, int bits, int way) {
    Arm arm = new Arm(a, b, incoming, bits, way);
    arms.computeIfAbsent(a, k -> new ArrayList<>()).add(arm);
    return arm;
  }

  static void join(V a, V b, int bits) {
    if (a != b && bits != 0) edge(a, b, dist(a, b), bits);
  }

  static boolean compatible(Arm a, Arm b) {
    if (!a.incoming || b.incoming) return false;
    double span = positive(b.az - a.az);
    return span > 1e-8 && (span <= Math.PI + 1e-8 || a.way == b.way && span < Math.PI * 1.75);
  }

  // The direction of motor traffic determines the verge. It is walkable both ways.
  static double bend(Arm a, Arm b) {
    return Math.abs(positive(b.az - a.az) - Math.PI);
  }

  static double score(Arm a, Arm b) {
    if (a.incoming == b.incoming) return Double.POSITIVE_INFINITY;
    double delta = Math.toDegrees(bend(a, b));
    if (a.way == b.way && delta < 135) return delta;
    String x = names.getOrDefault(a.way, ""), y = names.getOrDefault(b.way, "");
    boolean same = !x.isEmpty() && x.equals(y);
    boolean type = Objects.equals(types.get(a.way), types.get(b.way));
    if (same && delta <= 45) return 200 + delta;
    if (type && (x.isEmpty() || y.isEmpty()) && delta <= 20) return 300 + delta;
    if (delta <= 8) return 400 + delta;
    return Double.POSITIVE_INFINITY;
  }

  static Arm continuation(Arm a, List<Arm> arms) {
    double best = Double.POSITIVE_INFINITY;
    Arm next = null;
    for (Arm b : arms) {
      double rank = score(a, b);
      if (rank < best) {
        best = rank;
        next = b;
      } else if (rank == best) next = null;
    }
    return next;
  }

  static void turn(Arm a, Arm b) {
    int bits = a.bits & b.bits;
    if (bits != 0) join(a.port, b.port, bits | TURN);
  }

  // At a T the two ports of a through verge are already mutually connected.
  // Reaching one of them from a side street ends in the departure state. Give
  // that street a direct turn to the other port of the SAME verge instead of
  // allowing a second turn in place. Keep the same physical verge.
  static void secondExit(V center, List<Arm> list, Arm in, Arm out) {
    if (list.size() != 3 || center.noCross || center.stop || center.noInference || center.filtered
        || bend(in, out) > 30 * RAD) return;
    for (Arm branch : list) {
      if (branch == in || branch == out) continue;
      // The branch must lie on the right of BOTH oriented through segments.
      // The existing corner is in -> branch or branch -> out, respectively.
      if (Math.sin(branch.az - in.az) <= 1e-8 || Math.sin(out.az - branch.az) <= 1e-8)
        return;
      if (!(branch.incoming ? compatible(branch, out) : compatible(in, branch))) return;
      int bits = in.bits & out.bits & branch.bits & ROAD;
      if (bits == 0) return;
      join(branch.port, (branch.incoming ? in : out).port, bits | TURN);
      secondExits++;
    }
  }

  static void junction(V center, List<Arm> list) {
    list.sort(Comparator.comparingDouble(h -> h.az));
    if (center.cross) {
      marked++;
      for (Arm h : list) {
        join(center, h.port, h.bits);
        if (h.left!=null) join(center,h.left.port,h.left.bits);
      }
      for (Side side : sides.getOrDefault(center, List.of())) join(center, side.point, ALL);
      return;
    }
    if (list.size() < 2) return;
    for (int i = 0; i < list.size(); i++) {
      Arm left = list.get(i), right = list.get((i + 1) % list.size());
      if (left.incoming) {
        Arm through = continuation(left, list);
        if (through != null && continuation(through, list) == left) {
          turn(left, through);
          if (left.left!=null && through.left!=null) turn(left.left,through.left);
          secondExit(center, list, left, through);
          straightLinks++;
        } else through = null;
        if (right != through && compatible(left, right)) {
          turn(left, right);
          linked++;
        } else if (through == null) blocked++;
      }
      Arm u=left.ccw(), v=right.cw();
      if (u!=null && v!=null && (u!=left || v!=right) && compatible(u,v)
          && !center.noCross && !center.noInference && !center.filtered
          && !(u==left.left && v==right.left && continuation(right,list)==left
               && continuation(left,list)==right)) {
        turn(u,v);
        linked++;
      }
    }
  }

  static V sector(V a, double az, boolean road) {
    var list = arms.get(a);
    if (list == null || a.cross) return a;
    int n = list.size(), i = 0;
    while (i < n && list.get(i).az < az) i++;
    Arm prev = list.get((i + n - 1) % n), next = list.get(i % n);
    if (n == 1) {
      if (Math.sin(az - prev.az) < 0) prev = null;
      else next = null;
    }
    boolean straight = n>1 && continuation(prev,list)==next && continuation(next,list)==prev;
    Arm key = prev == null ? next : prev;
    boolean rightPrev = prev != null && prev.incoming, rightNext = next != null && !next.incoming;
    if (prev!=null) prev=prev.ccw();
    if (next!=null) next=next.cw();
    boolean first=prev!=null, second=next!=null;
    // A reflex sector is not a shortcut between two incompatible verges.
    if (first
        && second
        && (compatible(prev, next) || straight)) {
      // Foot access to either direction of the same corner. These links
      // are not part of the roads-only graph.
      V found = sectors.get(prev);
      if (found != null) return found;
      V entry = new V((prev.port.lat + next.port.lat) / 2, (prev.port.lon + next.port.lon) / 2);
      join(prev.port, entry, prev.bits & ROAD);
      join(next.port, entry, next.bits & ROAD);
      sectors.put(prev, entry);
      return entry;
    }
    if (first && second) {
      // At a fork with incompatible edges, retain the existing right-verge
      // connection of a two-way road. Never join the two candidate edges.
      if (road && rightPrev != rightNext) return rightPrev ? prev.port : next.port;
      if (positive(az - prev.az) <= positive(next.az - az)) second = false;
      else first = false;
    }
    if (first) return prev.port;
    if (second) return next.port;
    V old = sectors.get(key);
    if (old != null) return old;
    V v = new V(a.lat, a.lon);
    sectors.put(key, v);
    return v;
  }

  // Use a shared OSM vertex on a two-way road. Where a one-way road also
  // touches that node, keep approaches in their own angular sector.
  static V endpoint(Part part, V a, V b) {
    if (a.cross) return a;
    List<Arm> oneWay = arms.get(a);
    if (oneWay != null) {
      double az = angle(a, b);
      if (part.road && oneWay.size() == 1 && !a.noCross && !a.noInference
          && Math.cos(az - oneWay.get(0).az) <= -Math.cos(30 * RAD))
        return oneWay.get(0).port;
      return sector(a, az, part.road);
    }
    if (!a.axis) return attach(a, b, part.mask);
    if (!a.noCross && !a.barrier && !a.noInference) return a;
    // Do not infer a junction through a barrier. Allow longitudinal passage
    // on the same permitted way, except a path crossing a no-crossing node.
    if (!part.road) return new V(a.lat, a.lon);
    return separated.computeIfAbsent(a, k -> new HashMap<>())
        .computeIfAbsent(part.way, k -> new V(a.lat, a.lon));
  }

  static void build() {
    Divided.classify();
    int both=0;
    for (Part p : parts)
      if (p.dir != 0) {
        Arm start = addArm(p.a, p.b, false, p.mask, p.way),
            end = addArm(p.b, p.a, true, p.mask, p.way);
        carriageways.add(new Road(start, end, p.mask));
        if(!Divided.onlyRight(p)) {
          start.left=new Arm(p.a,p.b,true,p.mask,p.way);
          end.left=new Arm(p.b,p.a,false,p.mask,p.way);
          carriageways.add(new Road(end.left,start.left,p.mask));
          both++;
        }
      }
    Divided.clear(both);
    arms.forEach(Walk::junction);
    System.out.println("Through connections " + straightLinks);
    System.out.println("Additional same-verge T turns " + secondExits);
    for (Road r : carriageways) { currentWay=osmWays.getOrDefault(r.start.way,0L); segment(r.start.port, r.end.port, r.bits | ROAD_EDGE); }
    currentWay=0;
    for (var entry : sides.entrySet()) {
      V a = entry.getKey();
      if (!arms.containsKey(a)) {
        if (a.axis && (a.cross || (!a.barrier && !a.noCross)))
          for (Side side : entry.getValue()) join(a, side.point, a.cross ? ALL : ROAD);
        continue;
      }
      if (a.cross) continue;
      for (Side side : entry.getValue()) {
        V v = sector(a, angle(a, side.point), false);
        join(v, side.point, ROAD);
      }
    }
    // Footways and two-way roads use the same endpoint rules; their
    // eligibility and surface masks remain distinct. No proximity snapping.
    for (Part p : parts) {
      if (p.dir != 0) continue;
      V start = endpoint(p, p.a, p.b), finish = endpoint(p, p.b, p.a);
      currentWay=osmWays.getOrDefault(p.way,0L); segment(start, finish, p.mask);
      currentWay=0;
    }
    Approaches.connect();
    System.out.printf("restricted segments %d%n",restrictedSegments);
    System.out.printf("centreline %d one-way verges %d reverse %d%n",
        axisSegments, carriageways.size(), reverseSegments);
    separated.clear();
    System.out.printf(
        "road edges %d junctions %d crossings %d connected sectors %d blocked sectors %d%n",
        carriageways.size(), arms.size(), marked, linked, blocked);
    sectors.clear();
    arms.clear();
    carriageways.clear();
  }

  static V attach(V a, V b, int bits) {
    var list = sides.get(a);
    if (list == null || a.cross || (bits & 2) != 0 && bits != ALL) return a;
    double dx = (b.lon - a.lon) * Math.cos(a.lat * RAD), dy = b.lat - a.lat, best = 0;
    V result = a;
    for (Side s : list) {
      double dot = s.x * dx + s.y * dy;
      if (dot > best) {
        best = dot;
        result = s.point;
      }
    }
    return result;
  }

  static void parse(String path) throws Exception {
    var nodes = new HashMap<Long, V>();
    var points = new ArrayList<V>();
    var tags = new HashMap<String, String>();
    var f = XMLInputFactory.newFactory();
    f.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    f.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
    var xml =
        f.createXMLStreamReader(new GZIPInputStream(Files.newInputStream(Path.of(path)), 65536));
    V v = null;
    // Defer highway creation until industrial polygons and relation holes are known.
    record Input(long id,List<V> points, Map<String,String> tags) {}
    List<Input> input=new ArrayList<>();
    boolean way = false, relation = false;
    long id=0;
    List<Long> outer=new ArrayList<>(),inner=new ArrayList<>();
    while (xml.hasNext()) {
      int ev = xml.next();
      if (ev == 1)
        switch (xml.getLocalName()) {
          case "node" -> {
            tags.clear();
            v =
                new V(
                    Double.parseDouble(xml.getAttributeValue(null, "lat")),
                    Double.parseDouble(xml.getAttributeValue(null, "lon")));
            v.osmId=Long.parseLong(xml.getAttributeValue(null,"id"));
            nodes.put(v.osmId,v);
          }
          case "way" -> {
            way = true;
            id=Long.parseLong(xml.getAttributeValue(null,"id"));
            points.clear();
            tags.clear();
          }
          case "relation" -> {
            relation=true;
            id=Long.parseLong(xml.getAttributeValue(null,"id"));
            outer.clear(); inner.clear(); tags.clear();
          }
          case "member" -> {
            if(relation && "way".equals(xml.getAttributeValue(null,"type"))) {
              String role=xml.getAttributeValue(null,"role");
              long ref=Long.parseLong(xml.getAttributeValue(null,"ref"));
              if ("inner".equals(role)) inner.add(ref);
              else if (role==null || role.isEmpty() || role.equals("outer")) outer.add(ref);
            }
          }
          case "nd" -> {
            if (way) points.add(nodes.get(Long.parseLong(xml.getAttributeValue(null, "ref"))));
          }
          case "tag" -> {
            if (way || relation || v != null)
              tags.put(xml.getAttributeValue(null, "k"), xml.getAttributeValue(null, "v"));
          }
        }
      if (ev == 2)
        switch (xml.getLocalName()) {
          case "node" -> {
            v.stop =
                !allowed(tags)
                    || Set.of("wall", "fence", "retaining_wall", "hedge")
                        .contains(tags.getOrDefault("barrier", ""));
            v.noCross = "no".equals(tags.get("crossing"));
            v.barrier = v.noInference = tags.containsKey("barrier") && !"no".equals(tags.get("barrier"));
            v.cross = "crossing".equals(tags.get("highway")) && !v.noCross;
            if(!tags.isEmpty()) {
              Industrial.node(v,tags);
              Approaches.node(v,tags);
            }
            v = null;
          }
          case "way" -> {
            List<V> local = tags.containsKey("highway") ? ArchiveBox.clip(points) : points;
            Industrial.way(id,local,tags);
            Approaches.way(id,points,tags);
            if(tags.containsKey("highway") && !local.isEmpty()) input.add(new Input(id,new ArrayList<>(local),Map.copyOf(tags)));
            way = false;
          }
          case "relation" -> {
            Industrial.relation(id,outer,inner,tags);
            relation=false;
          }
        }
    }
    xml.close();
    nodes.clear();
    Industrial.finish();
    Industrial.write();
    for(Input entry:input) { currentWay=entry.id; way(entry.points,entry.tags); }
    currentWay=0;
    input.clear();
    build();
    System.out.printf(
        "ways %d virtual %d missing %d vertices %d links %d%n",
        ways, virt, missing, vs.size(), links.size());
    parts.clear();
    sides.clear();
  }

  static int n;
  static V[] v;
  static int sizePhysical;
  static int[] twin;
  static int[] physical;

  static boolean driving;

  static boolean active(int p) {
    return driving ? (p == 0 || p == 4) : p < 4;
  }

  // Each road sample has a state for each direction. At an end the primary
  // state is arrival; its twin is departure. A turn goes arrival -> departure.
  // Duplicates have no destination mass and are never written to the map.
  static void expand() {
    sizePhysical = vs.size();
    twin = new int[sizePhysical];
    for (int i = 0; i < sizePhysical; i++) twin[i] = i;
    for (Link e : links)
      if ((e.bits & ROAD_EDGE) != 0) {
        for (int i : new int[] {e.a, e.b})
          if (twin[i] == i) {
            V old = vs.get(i);
            V other = new V(old.lat, old.lon);
            other.bits = old.bits;
            twin[i] = other.index();
          }
      }
    physical = new int[vs.size()];
    for (int i = 0; i < sizePhysical; i++) {
      physical[i] = i;
      physical[twin[i]] = i;
    }
  }

  static int tail(Link e, int from) {
    if ((e.bits & TURN) != 0) return from;
    if ((e.bits & ROAD_EDGE) == 0) return from;
    return vs.get(from).weight == 0 || from == e.b ? twin[from] : from;
  }

  static int head(Link e, int dest) {
    if ((e.bits & ROAD_EDGE) == 0) return twin[dest];
    return vs.get(dest).weight > 0 && dest == e.a ? twin[dest] : dest;
  }

  static boolean compatibleComponent(int[] c, int a, int b) {
    return c[b] != 0
        && (c[b] == c[a] || c[b] == c[twin[a]] || c[twin[b]] == c[a] || c[twin[b]] == c[twin[a]]);
  }

  static int[] row, to, flag;
  static double[] len;
  static int[][] comp;
  static int[][] near;

  static int gx(V p) {
    return (int) Math.floor((p.lon - 49) * 60);
  }

  static int gy(V p) {
    return (int) Math.floor((p.lat - 55) * 110);
  }

  static void init() {
    expand();
    v = vs.toArray(V[]::new);
    n = v.length;
    row = new int[n + 1];
    for (Link e : links)
      for (int from : new int[] {e.a, e.b}) {
        int dest = from == e.a ? e.b : e.a;
        row[tail(e, from) + 1]++;
        row[head(e, dest) + 1]++;
      }
    for (int i = 1; i <= n; i++) row[i] += row[i - 1];
    int[] ptr = row.clone();
    to = new int[row[n]];
    len = new double[row[n]];
    flag = new int[row[n]];
    for (Link e : links)
      for (int from : new int[] {e.a, e.b}) {
        int dest = from == e.a ? e.b : e.a;
        int u = tail(e, from), w = head(e, dest);
        int j = ptr[u]++;
        to[j] = w;
        len[j] = e.len;
        flag[j] = e.bits & 31;
        // Keep the symmetric ordering graph separate from directed costs.
        j = ptr[w]++;
        to[j] = u;
        len[j] = Double.POSITIVE_INFINITY;
        flag[j] = e.bits & 31;
      }
    indexGraph();
  }

  static void indexGraph() {
    comp = new int[5][n];
    int[] q = new int[n];
    for (int p = 0; p < 5; p++) {
      if (!active(p)) continue;
      int b = 1 << p, k = 0, max = 0, active = 0;
      int[] c = comp[p];
      double sum = 0;
      for (int i = 0; i < n; i++)
        if ((v[i].bits & b) != 0) {
          active++;
          sum += v[i].weight;
          if (c[i] != 0) continue;
          c[i] = ++k;
          q[0] = i;
          int r = 1;
          for (int l = 0; l < r; l++)
            for (int j = row[q[l]]; j < row[q[l] + 1]; j++)
              if ((flag[j] & b) != 0 && c[to[j]] == 0) {
                c[to[j]] = k;
                q[r++] = to[j];
              }
          max = Math.max(max, r);
        }
      System.out.printf(
          "profile %d active %d length %.3f km components %d largest %d%n",
          p, active, sum / 1000, k, max);
    }
    var grid = new HashMap<Integer, List<Integer>>();
    for (V a : v)
      if (a.weight > 0)
        grid.computeIfAbsent(gx(a) * 10000 + gy(a), k -> new ArrayList<>()).add(a.id);
    near = new int[n][];
    var index = new HashMap<Integer, int[]>();
    for (V a : v)
      if (a.id < sizePhysical)
        near[a.id] =
            index.computeIfAbsent(
                gx(a) * 10000 + gy(a),
                k -> {
                  var list = new ArrayList<Integer>();
                  for (int x = -1; x <= 1; x++)
                    for (int y = -1; y <= 1; y++)
                      list.addAll(grid.getOrDefault(k + x * 10000 + y, List.of()));
                  return list.stream().mapToInt(Integer::intValue).toArray();
                });
  }

  // The original 22 fields are followed by the weighted mean of
  // route distance minus the direct chord, one value for each profile.
  static final int DIRECT_EXTRA = 22, F = DIRECT_EXTRA + 5;
  static float[] data;

  // Exact elimination with a depth penalty to balance the search tree. On removal, add every
  // shortcut via u between its remaining neighbours. Store just the upward arcs.
  static class Up {
    int[] start = new int[n], end = new int[n], next = new int[3 * n];
    double[] cost = new double[3 * n], reverse = new double[3 * n];

    Up(int bits) {
      @SuppressWarnings("unchecked")
      HashMap<Integer, Double>[] g = new HashMap[n];
      // Penalise depth even for degree-one chains. Otherwise a long run
      // of centreline samples can form one linear elimination chain.
      int[] depth = new int[n];
      int height = 0;
      PriorityQueue<Long> order = new PriorityQueue<>();
      for (int a = 0; a < n; a++)
        if ((v[a].bits & bits) != 0) {
          var map = g[a] = new HashMap<>(6);
          for (int j = row[a]; j < row[a + 1]; j++)
            if ((flag[j] & bits) != 0) map.merge(to[j], len[j], Math::min);
          order.add(((long) map.size() * 6 + depth[a]) * n + a);
        }
      int m = 0, max = 0;
      while (!order.isEmpty()) {
        long key = order.poll();
        int u = (int) (key % n);
        var adj = g[u];
        if (adj == null || adj.size() * 6L + depth[u] != key / n) continue;
        height = Math.max(height, depth[u]);
        max = Math.max(max, adj.size());
        start[u] = m;
        for (var e : adj.entrySet()) {
          if (m == next.length) {
            next = Arrays.copyOf(next, m * 2);
            cost = Arrays.copyOf(cost, m * 2);
            reverse = Arrays.copyOf(reverse, m * 2);
          }
          next[m] = e.getKey();
          reverse[m] = g[next[m]].get(u);
          cost[m++] = e.getValue();
        }
        end[u] = m;
        g[u] = null;
        for (int i = start[u]; i < m; i++) {
          int a = next[i];
          var map = g[a];
          int before = map.size();
          map.remove(u);
          for (int j = start[u]; j < m; j++)
            if (j != i) {
              int b = next[j];
              double alt = reverse[i] + cost[j];
              Double was = map.get(b);
              if (was == null || was > alt) map.put(b, alt);
            }
          if (before != map.size() || depth[a] <= depth[u]) {
            depth[a] = Math.max(depth[a], depth[u] + 1);
            order.add(((long) map.size() * 6 + depth[a]) * n + a);
          }
        }
      }
      System.out.println("Up " + bits + " arcs " + m + " width " + max + " depth " + height);
    }
  }

  static Up[] graphs = new Up[5];

  static class Search {
    int[] finalStamp = new int[v.length];
    Up up;

    // Reuse a DFS stack per worker, independent of JVM stack limits.
    int[] path = new int[128], cursor = new int[128];

    double query(int a) {
      if (finalStamp[a] == stamp) return d[a];
      int top = 0;
      path[0] = a;
      cursor[0] = up.start[a];
      if (seen[a] != stamp) d[a] = Double.POSITIVE_INFINITY;
      while (top >= 0) {
        int u = path[top], j = cursor[top];
        if (j == up.end[u]) {
          finalStamp[u] = stamp;
          top--;
          continue;
        }
        int child = up.next[j];
        if (Double.isFinite(up.reverse[j]) && finalStamp[child] != stamp) {
          if (++top == path.length) {
            path = Arrays.copyOf(path, 2 * top);
            cursor = Arrays.copyOf(cursor, 2 * top);
          }
          path[top] = child;
          cursor[top] = up.start[child];
          if (seen[child] != stamp) d[child] = Double.POSITIVE_INFINITY;
          continue;
        }
        if (Double.isFinite(up.reverse[j])) d[u] = Math.min(d[u], up.reverse[j] + d[child]);
        cursor[top]++;
      }
      return d[a];
    }

    double[] d = new double[v.length], direct = new double[n], original = new double[n];
    int[] seen = new int[v.length],
        pos = new int[v.length],
        heap = new int[v.length + 1],
        targets = new int[n];
    int size, stamp;

    void put(int a, double value) {
      int j = seen[a] == stamp ? pos[a] : ++size;
      seen[a] = stamp;
      d[a] = value;
      while (j > 1 && d[heap[j / 2]] > value) {
        heap[j] = heap[j / 2];
        pos[heap[j]] = j;
        j /= 2;
      }
      heap[j] = a;
      pos[a] = j;
    }

    int pop() {
      int a = heap[1], r = heap[size--], i = 1;
      while (i * 2 <= size) {
        int j = 2 * i;
        if (j < size && d[heap[j + 1]] < d[heap[j]]) j++;
        if (d[heap[j]] >= d[r]) break;
        heap[i] = heap[j];
        pos[heap[i]] = i;
        i = j;
      }
      heap[i] = r;
      pos[r] = i;
      return a;
    }

    void run(int a) {
      int count = 0;
      double total = 0;
      V start = v[a];
      for (int b : near[a]) {
        double distance = chord(start, v[b]);
        if (distance < .01 || distance > 1000) continue;
        direct[b] = distance;
        targets[count++] = b;
        total += v[b].weight;
      }
      int at = a * F;
      data[at++] = (float) total;
      data[at++] = count;
      for (int p = 0; p < 5; p++, at += 4) {
        int bit = 1 << p;
        if (!active(p) || (start.bits & bit) == 0) {
          data[at] = -1;
          continue;
        }
        int[] c = comp[p];

        stamp++;
        size = 0;
        up = graphs[p];
        put(a, 0);
        if (twin[a] != a) put(twin[a], 0);
        while (size > 0) {
          int u = pop();
          for (int j = up.start[u]; j < up.end[u]; j++) {
            int b = up.next[j];
            double alt = d[u] + up.cost[j];
            if (Double.isFinite(alt) && (seen[b] != stamp || alt < d[b])) put(b, alt);
          }
        }
        double sum = 0, w = 0, ratio = 0, extra = 0, directExtra = 0;
        for (int j = 0; j < count; j++) {
          int u = targets[j];
          if (!compatibleComponent(c, a, u)) continue;
          double distance = Math.min(query(u), query(twin[u]));
          if (p == 0) original[u] = distance;
          if (!Double.isFinite(distance)) continue;
          if (!Double.isFinite(original[u])) throw new AssertionError();
          if (distance + 1e-5 < original[u]) throw new AssertionError("nonmonotonic");
          double mass = v[u].weight;
          w += mass;
          sum += distance * mass;
          ratio += distance / direct[u] * mass;
          directExtra += Math.max(0, distance - direct[u]) * mass;
          extra += Math.max(0, distance - original[u]) * mass;
        }
        data[at] = (float) w;
        if (w > 0) {
          data[at + 1] = (float) (sum / w);
          data[at + 2] = (float) (ratio / w);
          data[at + 3] = (float) (extra / w);
          data[a * F + DIRECT_EXTRA + p] = (float) (directExtra / w);
        }
      }
    }
  }

  public static void main(String[] args) throws Exception {
    ArchiveBox.enabled = true;
    parse(args[0]);
    ArchiveBox.verify(vs);
    init();
    compute("fast.bin");
  }

  static void compute(String output) throws Exception {
    for (int p = 0; p < 5; p++) if (active(p)) graphs[p] = new Up(1 << p);
    n = sizePhysical;
    data = new float[n * F];
    int[] order =
        IntStream.range(0, n)
            .boxed()
            .sorted(
                Comparator.comparingLong(
                    i -> (long) (v[i].lat * 500) * 1000000 + (int) (v[i].lon * 300)))
            .mapToInt(i -> i)
            .toArray();
    var jobs = new java.util.concurrent.atomic.AtomicInteger();
    var done = new java.util.concurrent.atomic.AtomicInteger();
    long t = System.nanoTime();
    var pool = Executors.newFixedThreadPool(8);
    var tasks = new ArrayList<Future<?>>();
    for (int i = 0; i < 8; i++)
      tasks.add(
          pool.submit(
              () -> {
                Search s = new Search();
                for (int k; (k = jobs.getAndAdd(32)) < n; ) {
                  for (int a = k; a < Math.min(n, k + 32); a++) s.run(order[a]);
                  int num = done.addAndGet(32);
                  if (num % 16000 == 0)
                    System.out.println(
                        num + " / " + n + " " + (System.nanoTime() - t) / 1e9 + " s");
                }
              }));
    pool.shutdown();
    for (var task : tasks) task.get();
    try (var out =
        new DataOutputStream(
            new BufferedOutputStream(Files.newOutputStream(Path.of(output))))) {
      out.writeInt(n);
      for (V a : v)
        if (a.id < sizePhysical) {
          out.writeDouble(a.lat);
          out.writeDouble(a.lon);
          out.writeFloat((float) a.weight);
          out.writeByte(a.bits);
        }
      for (float f : data) out.writeFloat(f);
      out.writeInt(links.size());
      for (Link e : links) {
        out.writeInt(e.a);
        out.writeInt(e.b);
        out.writeByte(e.bits);
      }
    }
  }
}
