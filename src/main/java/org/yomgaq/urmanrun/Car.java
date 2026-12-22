package org.yomgaq.urmanrun;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import javax.xml.stream.*;

/** Separate motorcar network. Profile 0 here is its own undirected reference, never the foot map. */
public class Car extends Walk {
  static final int BASE = 1, DRIVE = 16, BOTH = BASE | DRIVE;
  static final Set<String> FORBIDDEN = Set.of(
      "no", "private", "permit", "customers", "agricultural", "forestry", "delivery",
      "emergency", "military", "use_sidepath", "bus", "psv");
  static final Set<String> SOLID = Set.of("wall", "block", "bollard", "cycle_barrier", "bus_trap",
      "fence", "hedge", "retaining_wall", "jersey_barrier", "stile", "chain", "ditch", "turnstile");

  static String access(Map<String,String> t) {
    return t.getOrDefault("motorcar", t.getOrDefault("motor_vehicle",
        t.getOrDefault("vehicle", t.getOrDefault("access", ""))));
  }

  static boolean closed(Map<String,String> t) {
    return FORBIDDEN.contains(access(t)) || "yes".equals(t.get("locked"))
        || (SOLID.contains(t.getOrDefault("barrier", ""))
            && !Set.of("yes", "permissive", "designated").contains(access(t)));
  }

  record Section(long way, int first, int end, int dir) {}
  record Rule(long from, long to, String value) {}
  record Port(long way, int arm, int vertex) {}
  static class Junction {
    final List<Rule> rules = new ArrayList<>();
    final List<Port> in = new ArrayList<>(), out = new ArrayList<>();

    boolean permits(Port a, Port b) {
      boolean only = false, permitted = false;
      for (Rule r : rules) {
        if (a.way != r.from) continue;
        boolean same = r.to == b.way;
        if (r.from == r.to)
          same &= r.value.endsWith("u_turn") == (a.arm == b.arm);
        if (r.value.startsWith("only_")) {
          only = true;
          permitted |= same;
        } else if (same) return false;
      }
      return !only || permitted;
    }
  }

  static List<Section> sections = new ArrayList<>();
  static Map<Integer,Junction> restrictions = new LinkedHashMap<>();
  static int skipped, rules, fixedWays;

  static void road(long way, List<V> path, Map<String,String> t) {
    if (path.size()<2 || !ROADS.contains(t.getOrDefault("highway", "")) || "yes".equals(t.get("area"))
        || closed(t) || "yes".equals(t.get("construction"))) return;
    int dir = direction(t);
    if (dir != 0) fixedWays++;
    for (int i = 1; i < path.size(); i++) {
      V a = path.get(i - 1), b = path.get(i);
      if (a == null || b == null || a == b || a.stop || b.stop) continue;
      int first = links.size();
      segment(a, b, BOTH);
      sections.add(new Section(way, first, links.size(), dir));
    }
  }

  static void read(String path) throws Exception {
    Map<Long,V> nodes = new HashMap<>();
    List<V> pts = new ArrayList<>();
    Map<String,String> tags = new HashMap<>();
    var f = XMLInputFactory.newFactory();
    f.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    f.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
    long id = 0, from = 0, dest = 0, via = 0;
    int vias = 0;
    try (var in = new GZIPInputStream(Files.newInputStream(Path.of(path)), 65536)) {
      var xml = f.createXMLStreamReader(in);
      while (xml.hasNext()) {
        int ev = xml.next();
        if (ev == 1) switch (xml.getLocalName()) {
          case "node", "way", "relation" -> {
            tags.clear();
            pts.clear();
            from = dest = via = vias = 0;
            id = Long.parseLong(xml.getAttributeValue(null, "id"));
            if ("node".equals(xml.getLocalName()))
              nodes.put(id, new V(Double.parseDouble(xml.getAttributeValue(null, "lat")),
                                  Double.parseDouble(xml.getAttributeValue(null, "lon"))));
          }
          case "nd" -> pts.add(nodes.get(Long.parseLong(xml.getAttributeValue(null, "ref"))));
          case "tag" -> tags.put(xml.getAttributeValue(null, "k"), xml.getAttributeValue(null, "v"));
          case "member" -> {
            long ref = Long.parseLong(xml.getAttributeValue(null, "ref"));
            String type = xml.getAttributeValue(null, "type");
            switch (String.valueOf(xml.getAttributeValue(null, "role"))) {
              case "via" -> { vias++; if ("node".equals(type)) via = ref; }
              case "from" -> { if ("way".equals(type)) from = ref; }
              case "to" -> { if ("way".equals(type)) dest = ref; }
            }
          }
        }
        if (ev == 2) switch (xml.getLocalName()) {
          case "node" -> nodes.get(id).stop = closed(tags);
          case "way" -> { if (tags.containsKey("highway")) road(id, ArchiveBox.clip(pts), tags); }
          case "relation" -> {
            if (!"restriction".equals(tags.get("type"))) break;
            String value = tags.getOrDefault("restriction:motorcar",
                tags.getOrDefault("restriction:motor_vehicle", tags.getOrDefault("restriction", "")));
            V center = nodes.get(via);
            if (vias != 1 || from == 0 || dest == 0 || center == null || center.id < 0
                || !(value.startsWith("only_") || value.startsWith("no_"))
                || tags.getOrDefault("except", "").matches(".*\\b(motorcar|motor_vehicle|vehicle)\\b.*")) {
              skipped++;
              break;
            }
            restrictions.computeIfAbsent(center.id, k -> new Junction()).rules.add(new Rule(from, dest, value));
            rules++;
          }
        }
      }
      xml.close();
    }
    System.out.printf("motorcar vertices %d links %d one-way ways %d rules %d skipped %d%n",
        vs.size(), links.size(), fixedWays, rules, skipped);
  }

  // Non-physical arrival/departure states never add target weight or change the denominator.
  static List<Link> arcs = new ArrayList<>();
  static List<Integer> original = new ArrayList<>();

  static int copy(int i) {
    V p = vs.get(i), q = new V(p.lat, p.lon);
    q.bits = DRIVE;
    original.add(i);
    return q.index();
  }

  static int port(int i, Section s, boolean entering) {
    Junction j = restrictions.get(i);
    if (j == null) return i;
    int k = copy(i);
    (entering ? j.in : j.out).add(new Port(s.way, s.first, k));
    // An origin can depart in any legal direction. A sink has no through traffic.
    if (entering) arcs.add(new Link(k, i, 0, DRIVE, 0L));
    else arcs.add(new Link(twin[i], k, 0, DRIVE, 0L));
    return k;
  }

  static void trace(Section s, boolean rev) {
    int first = rev ? s.end - 1 : s.first, last = rev ? s.first : s.end - 1;
    Link begin = links.get(first);
    int at = port(rev ? begin.b() : begin.a(), s, false);
    for (int k = first; ; k += rev ? -1 : 1) {
      Link e = links.get(k);
      int b = rev ? e.a() : e.b();
      int dest = k == last ? port(b, s, true) : rev ? twin[b] : b;
      arcs.add(new Link(at, dest, e.len(), DRIVE, 0L));
      at = dest;
      if (k == last) break;
    }
  }

  static void initCar() {
    driving = true;
    sizePhysical = vs.size();
    twin = new int[sizePhysical];
    Arrays.setAll(twin, i -> i);
    for (int i : restrictions.keySet()) twin[i] = copy(i);
    for (Section s : sections) {
      boolean special = restrictions.containsKey(links.get(s.first).a())
          || restrictions.containsKey(links.get(s.end - 1).b());
      // Do not allow a synthetic U-turn at a quadrature point to bypass a forbidden turn.
      if (special && s.dir == 0)
        for (int k = s.first; k < s.end - 1; k++) {
          int b = links.get(k).b();
          twin[b] = copy(b);
        }
      if (s.dir >= 0) trace(s, false);
      if (s.dir <= 0) trace(s, true);
    }
    int rejected = 0;
    for (Junction j : restrictions.values())
      for (Port i : j.in)
        for (Port o : j.out)
          if (j.permits(i, o)) arcs.add(new Link(i.vertex, o.vertex, 0, DRIVE, 0L));
          else rejected++;
    System.out.println("Forbidden turn pairs " + rejected);
    sections.clear();
    v = vs.toArray(V[]::new);
    n = v.length;
    physical = new int[n];
    Arrays.setAll(physical, i -> i < sizePhysical ? i : original.get(i - sizePhysical));

  }

}

