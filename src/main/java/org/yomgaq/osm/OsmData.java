package org.yomgaq.osm;

import java.util.*;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

/** OSM topology is keyed by original IDs, never by rounded coordinates. */
public final class OsmData {
    public record Node(long id, double lat, double lon, Map<String,String> tags) {}
    public record Way(long id, long[] nodes, Map<String,String> tags) {}
    public record Member(String type, long ref, String role) {}
    public record Relation(long id, List<Member> members, Map<String,String> tags) {}
    public final Long2ObjectOpenHashMap<Node> nodes = new Long2ObjectOpenHashMap<>();
    public final Long2ObjectOpenHashMap<Way> ways = new Long2ObjectOpenHashMap<>();
    public final Long2ObjectOpenHashMap<Relation> relations = new Long2ObjectOpenHashMap<>();
    public final Map<String,Object> metadata = new LinkedHashMap<>();
}
