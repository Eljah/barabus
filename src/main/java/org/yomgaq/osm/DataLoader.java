package org.yomgaq.osm;

import crosby.binary.osmosis.OsmosisReader;
import org.openstreetmap.osmosis.core.container.v0_6.EntityContainer;
import org.openstreetmap.osmosis.core.domain.v0_6.RelationMember;
import org.openstreetmap.osmosis.core.domain.v0_6.Tag;
import org.openstreetmap.osmosis.core.task.v0_6.Sink;
import org.yomgaq.geo.Boundary;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.zip.GZIPInputStream;

/** Streaming OSM PBF and XML readers; all OSM tags, IDs and relation order are kept. */
public final class DataLoader {
    private DataLoader() {}

    public static OsmData load(Path file) throws IOException {
        if (!Files.isRegularFile(file)) throw new IOException("OSM input not found: " + file);
        long started = System.nanoTime();
        OsmData data = new OsmData();
        String filename = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (filename.endsWith(".pbf")) readPbf(file, data);
        else if (filename.endsWith(".osm") || filename.endsWith(".xml") || filename.endsWith(".osm.gz") || filename.endsWith(".xml.gz")) readXml(file, data);
        else throw new IOException("Unsupported OSM input format: " + file.getFileName() + "; expected .pbf, .osm, .xml or .osm.gz");
        data.metadata.put("sourceFile", file.getFileName().toString());
        data.metadata.put("sourceBytes", Files.size(file));
        data.metadata.put("sourceFormat", filename.endsWith(".pbf") ? "PBF" : "OSM_XML");
        data.metadata.put("loadedAt", Instant.now().toString());
        data.metadata.put("sourceNodes", data.nodes.size());
        data.metadata.put("sourceWays", data.ways.size());
        data.metadata.put("sourceRelations", data.relations.size());
        data.metadata.put("loadSeconds", (System.nanoTime() - started) / 1_000_000_000.0);
        readProvenance(file, data);
        System.out.printf("Loaded OSM: %,d nodes, %,d ways, %,d relations (%.1f s)%n", data.nodes.size(), data.ways.size(), data.relations.size(), data.metadata.get("loadSeconds"));
        return data;
    }

    public static OsmData loadCity(Path file, long relationId) throws IOException {
        OsmData source = load(file);
        return CityExtractor.extract(source, Boundary.build(source, relationId));
    }

    private static void readProvenance(Path file, OsmData data) throws IOException {
        Path manifest = file.toAbsolutePath().getParent().resolve("fetch-manifest.properties");
        if (Files.isRegularFile(manifest) && file.getFileName().toString().equals(Fetcher.LOCAL_NAME)) {
            Properties p = new Properties();
            try (var in = Files.newInputStream(manifest)) { p.load(in); }
            Map<String, String> source = new LinkedHashMap<>();
            p.stringPropertyNames().stream().sorted().forEach(k -> source.put(k, p.getProperty(k)));
            data.metadata.put("sourceProvenance", source);
            data.metadata.put("osmTimestamp", p.getProperty("osmTimestamp", "unknown"));
        }
        Path sidecar = file.resolveSibling(file.getFileName() + ".metadata.json");
        if (Files.isRegularFile(sidecar)) {
            Map<?, ?> metadata = new com.fasterxml.jackson.databind.ObjectMapper().readValue(sidecar.toFile(), Map.class);
            for (var entry : metadata.entrySet()) if (entry.getKey() instanceof String key) data.metadata.put(key, entry.getValue());
            data.metadata.put("loadedFile", file.getFileName().toString());
        }
    }

    private static void readPbf(Path file, OsmData data) throws IOException {
        Strings strings = new Strings();
        try {
            OsmosisReader reader = new OsmosisReader(file.toFile());
            reader.setSink(new Sink() {
                @Override public void initialize(Map<String, Object> metaData) {
                    if (metaData != null && !metaData.isEmpty()) {
                        Map<String, String> header = new LinkedHashMap<>();
                        metaData.forEach((k, v) -> header.put(k, String.valueOf(v)));
                        data.metadata.put("pbfHeader", header);
                    }
                }

                @Override public void process(EntityContainer container) {
                    var e = container.getEntity();
                    Map<String, String> tags = strings.tags(e.getTags());
                    if (e instanceof org.openstreetmap.osmosis.core.domain.v0_6.Node n) {
                        data.nodes.put(n.getId(), new OsmData.Node(n.getId(), n.getLatitude(), n.getLongitude(), tags));
                    } else if (e instanceof org.openstreetmap.osmosis.core.domain.v0_6.Way w) {
                        long[] refs = new long[w.getWayNodes().size()];
                        for (int i = 0; i < refs.length; i++) refs[i] = w.getWayNodes().get(i).getNodeId();
                        data.ways.put(w.getId(), new OsmData.Way(w.getId(), refs, tags));
                    } else if (e instanceof org.openstreetmap.osmosis.core.domain.v0_6.Relation r) {
                        List<OsmData.Member> members = new ArrayList<>(r.getMembers().size());
                        for (RelationMember m : r.getMembers()) {
                            members.add(new OsmData.Member(strings.value(m.getMemberType().name().toLowerCase(Locale.ROOT)), m.getMemberId(), strings.value(m.getMemberRole())));
                        }
                        data.relations.put(r.getId(), new OsmData.Relation(r.getId(), List.copyOf(members), tags));
                    }
                }

                @Override public void complete() {}
                @Override public void close() {}
            });
            reader.run();
        } catch (RuntimeException ex) {
            throw new IOException("Cannot parse PBF: " + file.getFileName(), ex);
        }
    }

    private static void readXml(Path file, OsmData data) throws IOException {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
        factory.setProperty(XMLInputFactory.IS_COALESCING, true);
        Strings strings = new Strings();
        try (InputStream raw = new BufferedInputStream(Files.newInputStream(file), 1024 * 1024);
             InputStream stream = file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gz") ? new GZIPInputStream(raw, 1024 * 1024) : raw) {
            var xml = factory.createXMLStreamReader(stream);
            long id = 0;
            double lat = 0, lon = 0;
            boolean visible = true, rootSeen = false;
            String entityType = null;
            Map<String, String> tags = new LinkedHashMap<>();
            it.unimi.dsi.fastutil.longs.LongArrayList refs = new it.unimi.dsi.fastutil.longs.LongArrayList();
            List<OsmData.Member> members = new ArrayList<>();
            while (xml.hasNext()) {
                int event = xml.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String name = xml.getLocalName();
                    if (!rootSeen) {
                        if (!"osm".equals(name)) throw new IOException("Expected an OSM XML root, found " + name);
                        rootSeen = true;
                    }
                    switch (name) {
                        case "node", "way", "relation" -> {
                            entityType = name;
                            id = Long.parseLong(required(xml, "id"));
                            visible = !"false".equals(xml.getAttributeValue(null, "visible"));
                            tags.clear(); refs.clear(); members.clear();
                            if ("node".equals(name) && visible) {
                                lat = Double.parseDouble(required(xml, "lat"));
                                lon = Double.parseDouble(required(xml, "lon"));
                                if (!Double.isFinite(lat) || !Double.isFinite(lon) || Math.abs(lat) > 90 || Math.abs(lon) > 180) throw new IOException("Invalid coordinates for OSM node " + id);
                            }
                        }
                        case "tag" -> {
                            if (entityType != null) tags.put(strings.value(required(xml, "k")), strings.value(required(xml, "v")));
                        }
                        case "nd" -> { if ("way".equals(entityType)) refs.add(Long.parseLong(required(xml, "ref"))); }
                        case "member" -> {
                            if ("relation".equals(entityType)) {
                                String type = required(xml, "type");
                                if (!List.of("node", "way", "relation").contains(type)) throw new IOException("Invalid relation member type: " + type);
                                String role = xml.getAttributeValue(null, "role");
                                members.add(new OsmData.Member(strings.value(type), Long.parseLong(required(xml, "ref")), strings.value(role == null ? "" : role)));
                            }
                        }
                        case "meta" -> {
                            String base = xml.getAttributeValue(null, "osm_base");
                            if (base != null) data.metadata.put("osmTimestamp", base);
                        }
                        default -> {}
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT && entityType != null && entityType.equals(xml.getLocalName())) {
                    if (visible) {
                        Map<String, String> frozen = tags.isEmpty() ? Map.of() : Map.copyOf(tags);
                        switch (entityType) {
                            case "node" -> data.nodes.put(id, new OsmData.Node(id, lat, lon, frozen));
                            case "way" -> data.ways.put(id, new OsmData.Way(id, refs.toLongArray(), frozen));
                            case "relation" -> data.relations.put(id, new OsmData.Relation(id, List.copyOf(members), frozen));
                        }
                    }
                    entityType = null;
                }
            }
            xml.close();
            if (!rootSeen) throw new IOException("Empty OSM XML document");
        } catch (XMLStreamException | NumberFormatException ex) {
            throw new IOException("Cannot parse OSM XML: " + file.getFileName(), ex);
        }
    }

    private static String required(javax.xml.stream.XMLStreamReader xml, String name) throws IOException {
        String value = xml.getAttributeValue(null, name);
        if (value == null) throw new IOException("Missing XML attribute " + name + " on " + xml.getLocalName());
        return value;
    }

    /** Bounded interning reduces repeated PBF tag strings without retaining unbounded data. */
    private static final class Strings {
        private final HashMap<String, String> pool = new HashMap<>();
        String value(String value) {
            String known = pool.get(value);
            if (known != null) return known;
            if (pool.size() < 200_000 && value.length() <= 128) pool.put(value, value);
            return value;
        }
        Map<String, String> tags(Collection<Tag> source) {
            if (source.isEmpty()) return Map.of();
            Map<String, String> result = new HashMap<>();
            for (Tag tag : source) result.put(value(tag.getKey()), value(tag.getValue()));
            return Map.copyOf(result);
        }
    }
}
