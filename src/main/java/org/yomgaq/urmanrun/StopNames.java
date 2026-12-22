package org.yomgaq.urmanrun;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.yomgaq.geo.Geo;
import org.yomgaq.osm.DataLoader;
import org.yomgaq.osm.OsmData;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Display-only stop names. Matching never changes a Navi stop ID, location or route. */
public final class StopNames {
    static final double MAX_METRES = 150;
    private static final Pattern STREET = Pattern.compile("(?iu)^(?:улица\\s+|ул\\.\\s*|ул\\s+)");
    private static final Pattern SQUARE = Pattern.compile("(?iu)^(?:площадь\\s+|пл\\.\\s*|пл\\s+)");
    private static final Pattern AVENUE = Pattern.compile("(?iu)^(?:проспект\\s+|просп\\.\\s*|просп\\s+)");
    private static final Pattern STREET_END = Pattern.compile("(?iu)\\s+(?:улица|ул\\.?)$");
    private static final Pattern SQUARE_END = Pattern.compile("(?iu)\\s+(?:площадь|пл\\.?)$");
    private static final Pattern AVENUE_END = Pattern.compile("(?iu)\\s+(?:проспект|просп\\.?)$");
    // Navi sometimes includes "ул." only inside a location qualifier, e.g. Магазин (ул. Песочная).
    private static final Pattern QUALIFIER_STREET = Pattern.compile("(?iu)(\\(\\s*)(?:улица\\s+|ул\\.\\s*|ул\\s+)");
    private static final Pattern SUFFIX = Pattern.compile("\\s*[-–]\\s*([12])\\s*$");

    record NameKey(String key, String kind) {}
    record Feature(String type, long id, double lon, double lat, String ru, String tt) {}
    record Candidate(Feature feature, double distance) {}
    record Match(String status, String display, Candidate selected, List<Candidate> conflicts) {}

    static NameKey nameKey(String text) {
        String s = Normalizer.normalize(text, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT).replace('ё', 'е');
        s = QUALIFIER_STREET.matcher(s).replaceAll("$1");
        String kind = "";
        if (STREET.matcher(s).find()) { kind = "street"; s = STREET.matcher(s).replaceFirst(""); }
        else if (SQUARE.matcher(s).find()) { kind = "square"; s = SQUARE.matcher(s).replaceFirst(""); }
        else if (AVENUE.matcher(s).find()) { kind = "avenue"; s = AVENUE.matcher(s).replaceFirst(""); }
        if (kind.isEmpty()) {
            if (STREET_END.matcher(s).find()) { kind = "street"; s = STREET_END.matcher(s).replaceFirst(""); }
            else if (SQUARE_END.matcher(s).find()) { kind = "square"; s = SQUARE_END.matcher(s).replaceFirst(""); }
            else if (AVENUE_END.matcher(s).find()) { kind = "avenue"; s = AVENUE_END.matcher(s).replaceFirst(""); }
        }
        return new NameKey(s.replaceAll("[^\\p{L}\\p{N}]", ""), kind);
    }

    static boolean stopFeature(Map<String, String> tags) {
        return Set.of("platform", "stop_position").contains(tags.getOrDefault("public_transport", ""))
                || "bus_stop".equals(tags.get("highway"))
                || Set.of("tram_stop", "platform").contains(tags.getOrDefault("railway", ""))
                || "bus_station".equals(tags.get("amenity"));
    }

    static void add(Map<String, List<Feature>> index, String type, long id, double lon, double lat, Map<String, String> tags) {
        String tt = tags.getOrDefault("name:tt", "").strip();
        if (tt.isEmpty() || !stopFeature(tags)) return;
        Set<String> names = new TreeSet<>();
        for (String key : List.of("name", "name:ru")) {
            String ru = tags.getOrDefault(key, "").strip();
            if (!ru.isEmpty()) names.add(ru);
        }
        for (String ru : names) {
            NameKey key = nameKey(ru);
            if (!key.key().isEmpty()) index.computeIfAbsent(key.key(), ignore -> new ArrayList<>())
                    .add(new Feature(type, id, lon, lat, ru, tt));
        }
    }

    static Map<String, List<Feature>> index(OsmData osm) {
        Map<String, List<Feature>> out = new HashMap<>();
        for (OsmData.Node n : osm.nodes.values()) add(out, "node", n.id(), n.lon(), n.lat(), n.tags());
        for (OsmData.Way w : osm.ways.values()) {
            if (!stopFeature(w.tags()) || !w.tags().containsKey("name:tt")) continue;
            double lon = 0, lat = 0;
            int n = 0;
            for (long id : w.nodes()) {
                OsmData.Node p = osm.nodes.get(id);
                if (p == null) continue;
                lon += p.lon(); lat += p.lat(); n++;
            }
            if (n != 0) add(out, "way", w.id(), lon/n, lat/n, w.tags());
        }
        return out;
    }

    static List<Candidate> candidates(Map<String, List<Feature>> index, String name, double lon, double lat) {
        NameKey key = nameKey(name);
        List<Candidate> out = new ArrayList<>();
        for (Feature f : index.getOrDefault(key.key(), List.of())) {
            NameKey other = nameKey(f.ru());
            // Do not confuse such pairs as a square and a street of the same name.
            if (!key.kind().isEmpty() && !other.kind().isEmpty() && !key.kind().equals(other.kind())) continue;
            double distance = Geo.distance(lon, lat, f.lon(), f.lat());
            if (distance <= MAX_METRES) out.add(new Candidate(f, distance));
        }
        out.sort(Comparator.comparingDouble(Candidate::distance)
                .thenComparing(c -> c.feature().type()).thenComparingLong(c -> c.feature().id())
                .thenComparing(c -> c.feature().ru()));
        return out;
    }

    static Match match(Map<String, List<Feature>> index, String name, double lon, double lat) {
        List<Candidate> found = candidates(index, name, lon, lat);
        String status = "exact";
        var suffix = SUFFIX.matcher(name);
        String number = suffix.find() ? suffix.group(1) : "";
        if (found.isEmpty() && !number.isEmpty()) {
            found = candidates(index, SUFFIX.matcher(name).replaceFirst(""), lon, lat);
            status = "base-name";
        }
        if (found.isEmpty()) return new Match("unmatched", null, null, List.of());
        Set<String> labels = new TreeSet<>();
        for (Candidate c : found) labels.add(c.feature().tt());
        if (labels.size() != 1) return new Match("ambiguous", null, null, found);
        Candidate selected = found.get(0);
        String tt = selected.feature().tt();
        if (!number.isEmpty()) {
            var existing = SUFFIX.matcher(tt);
            if (existing.find()) {
                if (!existing.group(1).equals(number)) return new Match("ambiguous", null, null, found);
            } else tt += "-" + number;
        }
        return new Match(status, tt, selected, List.of());
    }

    static ObjectNode evidence(Candidate c) {
        Feature f = c.feature();
        ObjectNode o = Barabus.J.createObjectNode();
        o.put("type", f.type()); o.put("id", f.id()); o.put("name", f.ru()); o.put("nameTt", f.tt());
        o.put("distanceM", Math.round(c.distance() * 10) / 10.0);
        return o;
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(path)) {
            byte[] b = new byte[65536];
            for (int n; (n = in.read(b)) != -1;) md.update(b, 0, n);
        }
        return HexFormat.of().formatHex(md.digest());
    }

    public static void run(Path pbf, Path routes, Path output) throws Exception {
        // Start with the exact same 1:1 positions as the accessibility generator.
        Map<String, Barabus.Stop> stops = new TreeMap<>();
        for (Barabus.Stop s : Barabus.stops(routes)) stops.put(s.id(), s);
        Set<String> studyIds = Set.copyOf(stops.keySet());
        JsonNode routeData = Barabus.J.readTree(routes.toFile());
        Map<String, String> en = new HashMap<>();
        // The same confirmation and transport type conditions as Barabus.stops.
        for (JsonNode r : routeData.path("routes")) {
            if (!Set.of("vehicle-observed", "schedule-confirmed-today").contains(r.path("evidence").asText())
                    || !Set.of("1", "2", "3").contains(r.path("tt_id").asText())) continue;
            for (JsonNode race : r.path("races")) for (JsonNode s : race.path("stopList")) {
                String latin = s.path("st_title_en").asText("").strip();
                String id = s.path("st_id").asText();
                if (!latin.isEmpty()) en.putIfAbsent(id, latin);
                // The spacing analysis may display endpoints outside the walking bounding box.
                double lon = s.path("st_long").asDouble(Double.NaN), lat = s.path("st_lat").asDouble(Double.NaN);
                if (id.isBlank() || !Double.isFinite(lon) || !Double.isFinite(lat)) continue;
                if (!studyIds.contains(id)) {
                    Barabus.Stop prior = stops.putIfAbsent(id, new Barabus.Stop(id,s.path("st_title").asText(),lon,lat,new TreeSet<>()));
                    if (prior != null && Geo.distance(prior.lon(),prior.lat(),lon,lat)>50)
                        throw new java.io.IOException("Conflicting stop ID "+id);
                }
            }
        }
        Map<String, List<Feature>> index = index(DataLoader.load(pbf));
        ObjectNode root = Barabus.J.createObjectNode();
        root.put("schema", 1);
        ObjectNode provenance = root.putObject("sources");
        provenance.put("ru", "Navi st_title");
        provenance.put("en", "Navi st_title_en");
        provenance.put("tt", "OpenStreetMap name:tt (ODbL), matched by name and location");
        provenance.put("osmSha256", sha256(pbf)); provenance.put("routesSha256", sha256(routes));
        provenance.put("transportObservedAt", routeData.path("observedAt").asText());
        provenance.put("maxDistanceMetres", MAX_METRES);
        ObjectNode names = root.putObject("stops");
        Map<String, Integer> counts = new TreeMap<>();
        int english = 0, studyEnglish = 0, studyTatar = 0;
        for (Barabus.Stop s : stops.values()) {
            ObjectNode o = names.putObject(s.id());
            o.put("ru", s.name());
            boolean inStudy = studyIds.contains(s.id());
            if (!inStudy) o.put("outsideStudyArea", true);
            String latin = en.get(s.id());
            if (latin != null) { o.put("en", latin); english++; if (inStudy) studyEnglish++; }
            Match m = match(index, s.name(), s.lon(), s.lat());
            o.put("match", m.status());
            counts.merge(m.status(), 1, Integer::sum);
            if (m.display() != null) {
                o.put("tt", m.display());
                if (inStudy) studyTatar++;
                o.set("osm", evidence(m.selected()));
            } else if (!m.conflicts().isEmpty()) {
                // Record alternatives but never publish them as an assigned Tatar name.
                var alternatives = o.putArray("alternatives");
                for (Candidate c : m.conflicts()) alternatives.add(evidence(c));
            }
        }
        ObjectNode stats = root.putObject("stats");
        stats.put("stops", stops.size()); stats.put("en", english);
        stats.put("studyAreaStops", studyIds.size()); stats.put("studyAreaEn", studyEnglish); stats.put("studyAreaTt", studyTatar);
        for (String key : List.of("exact","base-name","ambiguous","unmatched")) stats.put(key, counts.getOrDefault(key, 0));
        stats.put("tt", counts.getOrDefault("exact", 0) + counts.getOrDefault("base-name", 0));
        Files.createDirectories(output.toAbsolutePath().getParent());
        Barabus.J.writeValue(output.toFile(), root);
        System.out.println("Stop-name dictionary: " + stats);
    }

    private StopNames() {}
}
