package org.yomgaq.osm;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;
import org.yomgaq.geo.Boundary;

import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPOutputStream;

/** Extracts local objects and their dependencies, without clipping OSM ways or relation members. */
public final class CityExtractor {
    private CityExtractor() {}

    public static OsmData extract(OsmData source, Boundary boundary) {
        long start = System.nanoTime();
        LongOpenHashSet localNodes = new LongOpenHashSet();
        for (OsmData.Node node : source.nodes.values()) if (boundary.contains(node.lon(), node.lat())) localNodes.add(node.id());
        LongOpenHashSet localWays = new LongOpenHashSet();
        int incompleteGeometryCandidates = 0;
        Envelope regionEnvelope = boundary.envelope();
        for (OsmData.Way way : source.ways.values()) {
            boolean inside = false, missing = false;
            Envelope envelope = new Envelope();
            for (long nodeId : way.nodes()) {
                if (localNodes.contains(nodeId)) { inside = true; break; }
                OsmData.Node node = source.nodes.get(nodeId);
                if (node != null) envelope.expandToInclude(node.lon(), node.lat());
                else missing = true;
            }
            if (inside) localWays.add(way.id());
            else if (envelope.intersects(regionEnvelope)) {
                if (missing) {
                    // Retain the candidate; never silently assert its incomplete geometry is valid.
                    localWays.add(way.id());
                    incompleteGeometryCandidates++;
                } else if (intersects(source, way, boundary)) localWays.add(way.id());
            }
        }

        LongOpenHashSet boundaryIds = new LongOpenHashSet();
        boundaryIds.add(boundary.relationId());
        boundaryIds.addAll(boundary.subareaIds());
        LongOpenHashSet selectedRelations = new LongOpenHashSet(boundaryIds);
        LongOpenHashSet excludedAdministrativeParents = new LongOpenHashSet();
        // Seeds use the original geographic selection, not nodes imported as remote
        // dependencies. Otherwise routes sharing distant members expand the whole region.
        for (OsmData.Relation relation : source.relations.values()) {
            boolean touches = false;
            for (OsmData.Member member : relation.members()) {
                if (("node".equals(member.type()) && localNodes.contains(member.ref())) ||
                        ("way".equals(member.type()) && localWays.contains(member.ref()))) { touches = true; break; }
            }
            if (touches) {
                if (excludedAdministrativeBoundary(relation, boundaryIds)) excludedAdministrativeParents.add(relation.id());
                else selectedRelations.add(relation.id());
            }
        }
        boolean changed;
        do {
            changed = false;
            for (OsmData.Relation relation : source.relations.values()) {
                if (selectedRelations.contains(relation.id())) continue;
                boolean parent = relation.members().stream().anyMatch(m -> "relation".equals(m.type()) && selectedRelations.contains(m.ref()));
                if (!parent) continue;
                if (excludedAdministrativeBoundary(relation, boundaryIds)) excludedAdministrativeParents.add(relation.id());
                else changed |= selectedRelations.add(relation.id());
            }
        } while (changed);
        int relationSeeds = selectedRelations.size();
        LongOpenHashSet selectedWays = new LongOpenHashSet(localWays);
        LongOpenHashSet selectedNodes = new LongOpenHashSet(localNodes);
        LongArrayFIFOQueue relationQueue = new LongArrayFIFOQueue();
        for (long id : selectedRelations) relationQueue.enqueue(id);
        while (!relationQueue.isEmpty()) {
            long id = relationQueue.dequeueLong();
            OsmData.Relation relation = source.relations.get(id);
            if (relation == null) continue;
            for (OsmData.Member member : relation.members()) {
                switch (member.type()) {
                    case "node" -> selectedNodes.add(member.ref());
                    case "way" -> selectedWays.add(member.ref());
                    case "relation" -> {
                        if (selectedRelations.add(member.ref())) relationQueue.enqueue(member.ref());
                    }
                    default -> {}
                }
            }
        }
        for (long wayId : selectedWays) {
            OsmData.Way way = source.ways.get(wayId);
            if (way != null) for (long nodeId : way.nodes()) selectedNodes.add(nodeId);
        }
        OsmData result = new OsmData();
        for (long id : selectedNodes) { var n = source.nodes.get(id); if (n != null) result.nodes.put(id, n); }
        for (long id : selectedWays) { var w = source.ways.get(id); if (w != null) result.ways.put(id, w); }
        for (long id : selectedRelations) { var r = source.relations.get(id); if (r != null) result.relations.put(id, r); }
        result.metadata.putAll(source.metadata);
        result.metadata.put("extractedAt", Instant.now().toString());
        result.metadata.put("boundaryRelation", boundary.relationId());
        result.metadata.put("boundaryName", boundary.name());
        result.metadata.put("boundaryGeometry", geoJson(boundary.geometry()));
        result.metadata.put("districtRelationIds", boundary.subareaIds());
        result.metadata.put("geographicNodes", localNodes.size());
        result.metadata.put("geographicWays", localWays.size());
        result.metadata.put("seedRelations", relationSeeds);
        result.metadata.put("extractedNodes", result.nodes.size());
        result.metadata.put("extractedWays", result.ways.size());
        result.metadata.put("extractedRelations", result.relations.size());
        result.metadata.put("dependencyNodesOutsideBoundary", result.nodes.size() - localNodes.size());
        result.metadata.put("incompleteGeometryCandidates", incompleteGeometryCandidates);
        int incompleteLocalWays = 0;
        for (long id : localWays) {
            OsmData.Way way = source.ways.get(id);
            for (long nodeId : way.nodes()) if (!source.nodes.containsKey(nodeId)) { incompleteLocalWays++; break; }
        }
        result.metadata.put("geographicWaysWithMissingNodes", incompleteLocalWays);
        long[] excluded = excludedAdministrativeParents.toLongArray();
        Arrays.sort(excluded);
        result.metadata.put("excludedAdministrativeParentRelations", excluded);
        result.metadata.put("extractionPolicy", "All nodes covered by the municipal polygon, intersecting/enclosing ways, local relations and recursive member dependencies; broad administrative parent relations are excluded. Complete geometry can extend outside the city. Missing upstream references remain explicitly reported.");
        result.metadata.put("references", checkReferences(result));
        result.metadata.put("extractionSeconds", (System.nanoTime() - start) / 1_000_000_000.0);
        System.out.printf("Extracted %s: %,d geographic nodes; %,d nodes, %,d ways, %,d relations with dependencies (%.1f s)%n",
                boundary.name(), localNodes.size(), result.nodes.size(), result.ways.size(), result.relations.size(), result.metadata.get("extractionSeconds"));
        return result;
    }

    private static boolean excludedAdministrativeBoundary(OsmData.Relation relation, LongOpenHashSet localBoundaryIds) {
        return "administrative".equals(relation.tags().get("boundary")) && !localBoundaryIds.contains(relation.id());
    }

    private static boolean intersects(OsmData data, OsmData.Way way, Boundary boundary) {
        Coordinate[] coordinates;
        try { coordinates = Boundary.coordinates(data, way); }
        catch (IllegalArgumentException ex) { return false; }
        if (coordinates.length < 2) return coordinates.length == 1 && boundary.contains(coordinates[0].x, coordinates[0].y);
        LineString line = Boundary.WGS84.createLineString(coordinates);
        if (boundary.intersects(line)) return true;
        // A closed area can cover the complete target without any vertex inside it.
        if (line.isClosed() && line.getNumPoints() >= 4 && !"no".equals(way.tags().get("area"))) {
            Polygon polygon = Boundary.WGS84.createPolygon(coordinates);
            return polygon.isValid() && boundary.intersects(polygon);
        }
        return false;
    }

    public static Map<String, Object> checkReferences(OsmData data) {
        LongOpenHashSet missingNodes = new LongOpenHashSet(), missingWays = new LongOpenHashSet(), missingRelations = new LongOpenHashSet();
        LongOpenHashSet missingWayNodes = new LongOpenHashSet();
        int incompleteWays = 0;
        List<Map<String, Object>> incompleteWayExamples = new ArrayList<>();
        Map<String, Integer> incompleteRelationCategories = new TreeMap<>();
        for (OsmData.Way way : data.ways.values()) {
            boolean incomplete = false;
            for (long id : way.nodes()) if (!data.nodes.containsKey(id)) { missingNodes.add(id); missingWayNodes.add(id); incomplete = true; }
            if (incomplete) {
                incompleteWays++;
                if (incompleteWayExamples.size() < 20) incompleteWayExamples.add(Map.of("id", way.id(), "name", way.tags().getOrDefault("name", ""),
                        "highway", way.tags().getOrDefault("highway", ""), "railway", way.tags().getOrDefault("railway", ""),
                        "waterway", way.tags().getOrDefault("waterway", "")));
            }
        }
        for (OsmData.Relation relation : data.relations.values()) {
            boolean incomplete = false;
            for (OsmData.Member member : relation.members()) {
                switch (member.type()) {
                    case "node" -> { if (!data.nodes.containsKey(member.ref())) { missingNodes.add(member.ref()); incomplete = true; } }
                    case "way" -> { if (!data.ways.containsKey(member.ref())) { missingWays.add(member.ref()); incomplete = true; } }
                    case "relation" -> { if (!data.relations.containsKey(member.ref())) { missingRelations.add(member.ref()); incomplete = true; } }
                    default -> {}
                }
            }
            if (incomplete) incompleteRelationCategories.merge(relation.tags().getOrDefault("type", "unknown") + ":" +
                    relation.tags().getOrDefault("route", relation.tags().containsKey("building") ? "building" : ""), 1, Integer::sum);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("complete", missingNodes.isEmpty() && missingWays.isEmpty() && missingRelations.isEmpty());
        result.put("missingNodes", missingNodes.size());
        result.put("missingWays", missingWays.size());
        result.put("missingRelations", missingRelations.size());
        result.put("waysWithMissingNodes", incompleteWays);
        incompleteWayExamples.sort(java.util.Comparator.comparingLong(example -> (Long) example.get("id")));
        result.put("incompleteWayExamples", incompleteWayExamples);
        result.put("missingWayNodes", missingWayNodes.size());
        result.put("wayGeometryReferencesComplete", missingWayNodes.isEmpty());
        result.put("incompleteRelationsByCategory", incompleteRelationCategories);
        result.put("missingNodeIdExamples", examples(missingNodes));
        result.put("missingWayIdExamples", examples(missingWays));
        result.put("missingRelationIdExamples", examples(missingRelations));
        return result;
    }

    private static long[] examples(LongOpenHashSet ids) {
        long[] sorted = ids.toLongArray();
        Arrays.sort(sorted);
        return Arrays.copyOf(sorted, Math.min(20, sorted.length));
    }

    /** Deterministic OSM XML export plus a readable JSON provenance/quality sidecar. */
    public static void writeOsmGz(OsmData data, Path target) throws IOException {
        Files.createDirectories(target.toAbsolutePath().getParent());
        Path part = target.resolveSibling(target.getFileName() + ".part");
        try {
            try (var output = new GZIPOutputStream(new BufferedOutputStream(Files.newOutputStream(part), 1024 * 1024), 1024 * 1024)) {
                XMLStreamWriter xml = XMLOutputFactory.newFactory().createXMLStreamWriter(output, "UTF-8");
                xml.writeStartDocument("UTF-8", "1.0");
                xml.writeStartElement("osm");
                xml.writeAttribute("version", "0.6");
                xml.writeAttribute("generator", "yomgaq/0.1");
                xml.writeStartElement("note");
                xml.writeCharacters("Contains information from OpenStreetMap contributors, licensed under ODbL. Member references are preserved; see the .metadata.json sidecar for completeness and source timestamp.");
                xml.writeEndElement();
                if (data.metadata.get("osmTimestamp") instanceof String timestamp && !timestamp.equals("unknown")) {
                    xml.writeEmptyElement("meta"); xml.writeAttribute("osm_base", timestamp);
                }
                long[] nodes = data.nodes.keySet().toLongArray(); Arrays.sort(nodes);
                long[] ways = data.ways.keySet().toLongArray(); Arrays.sort(ways);
                long[] relations = data.relations.keySet().toLongArray(); Arrays.sort(relations);
                for (long id : nodes) {
                    OsmData.Node node = data.nodes.get(id);
                    xml.writeStartElement("node");
                    xml.writeAttribute("id", Long.toString(id));
                    xml.writeAttribute("lat", Double.toString(node.lat()));
                    xml.writeAttribute("lon", Double.toString(node.lon()));
                    tags(xml, node.tags());
                    xml.writeEndElement();
                }
                for (long id : ways) {
                    OsmData.Way way = data.ways.get(id);
                    xml.writeStartElement("way"); xml.writeAttribute("id", Long.toString(id));
                    for (long ref : way.nodes()) { xml.writeEmptyElement("nd"); xml.writeAttribute("ref", Long.toString(ref)); }
                    tags(xml, way.tags());
                    xml.writeEndElement();
                }
                for (long id : relations) {
                    OsmData.Relation relation = data.relations.get(id);
                    xml.writeStartElement("relation"); xml.writeAttribute("id", Long.toString(id));
                    for (OsmData.Member member : relation.members()) {
                        xml.writeEmptyElement("member");
                        xml.writeAttribute("type", member.type());
                        xml.writeAttribute("ref", Long.toString(member.ref()));
                        xml.writeAttribute("role", member.role());
                    }
                    tags(xml, relation.tags());
                    xml.writeEndElement();
                }
                xml.writeEndElement();
                xml.writeEndDocument();
                xml.close();
            }
            Fetcher.atomicMove(part, target);
            data.metadata.put("references", checkReferences(data));
            Path sidecar = target.resolveSibling(target.getFileName() + ".metadata.json");
            Path metadataPart = sidecar.resolveSibling(sidecar.getFileName() + ".part");
            new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(metadataPart.toFile(), data.metadata);
            Fetcher.atomicMove(metadataPart, sidecar);
            System.out.printf("Wrote city extract: %s (%,d compressed bytes)%n", target.getFileName(), Files.size(target));
        } catch (XMLStreamException ex) {
            throw new IOException("Cannot write OSM XML extract", ex);
        } finally { Files.deleteIfExists(part); }
    }

    private static void tags(XMLStreamWriter xml, Map<String, String> tags) throws XMLStreamException {
        for (var tag : new TreeMap<>(tags).entrySet()) {
            xml.writeEmptyElement("tag"); xml.writeAttribute("k", tag.getKey()); xml.writeAttribute("v", tag.getValue());
        }
    }

    private static Map<String, Object> geoJson(Geometry geometry) {
        if (geometry instanceof Polygon polygon) return Map.of("type", "Polygon", "coordinates", polygonCoordinates(polygon));
        List<Object> polygons = new ArrayList<>();
        for (int i = 0; i < geometry.getNumGeometries(); i++) polygons.add(polygonCoordinates((Polygon) geometry.getGeometryN(i)));
        return Map.of("type", "MultiPolygon", "coordinates", polygons);
    }

    private static List<Object> polygonCoordinates(Polygon polygon) {
        List<Object> rings = new ArrayList<>();
        rings.add(lineCoordinates(polygon.getExteriorRing()));
        for (int i = 0; i < polygon.getNumInteriorRing(); i++) rings.add(lineCoordinates(polygon.getInteriorRingN(i)));
        return rings;
    }

    private static List<double[]> lineCoordinates(LineString line) {
        List<double[]> coordinates = new ArrayList<>();
        for (Coordinate coordinate : line.getCoordinates()) coordinates.add(new double[]{coordinate.x, coordinate.y});
        return coordinates;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) throw new IllegalArgumentException("Usage: CityExtractor input.pbf output.osm.gz [boundary-relation-id]");
        OsmData city = DataLoader.loadCity(Path.of(args[0]), args.length > 2 ? Long.parseLong(args[2]) : Boundary.KAZAN_RELATION);
        writeOsmGz(city, Path.of(args[1]));
        System.out.println(new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(city.metadata.get("references")));
    }
}
